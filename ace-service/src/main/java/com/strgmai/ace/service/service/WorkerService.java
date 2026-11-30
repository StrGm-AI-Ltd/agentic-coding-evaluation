package com.strgmai.ace.service.service;

import com.strgmai.ace.service.config.BenchProperties;
import com.strgmai.ace.service.runner.ContextProbe;
import com.strgmai.ace.service.runner.JobDockerSidecar;
import com.strgmai.ace.service.runner.RecordingProxyFactory;
import com.strgmai.ace.service.runner.RunBench;
import com.strgmai.ace.service.runner.RunRetention;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.lang.System.currentTimeMillis;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;
import static java.time.Instant.now;
import static java.util.stream.Collectors.toSet;

/** Port of service/worker.py: runs queued benchmark jobs ONE AT A TIME (two would share the model
 *  server and fight over Docker), reconciles orphaned 'running' rows at startup, and imports the
 *  finished results. The Python original spawns run_bench.py as a subprocess; the Java port runs
 *  RunBench in-process on a single-threaded executor — the guard (one run at a time), the cancel
 *  flag and the post-run import carry over unchanged. */
@Service
public class WorkerService {
    private static final Logger log = LoggerFactory.getLogger(WorkerService.class);
    private final JobQueue queue;
    private final RunBench runBench;
    private final ImporterService importer;
    private final BenchProperties props;
    private final ExecutorService runner = Executors.newSingleThreadExecutor(r -> {
        final var t = new Thread(r, "bench-runner");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean busy = new AtomicBoolean();

    private final ExperimentsService experiments;
    private final Preflight preflight;
    private final TreatmentPin pin;
    private final ContextProbe probe;
    private final RecordingProxyFactory proxies;
    private final RunRetention retention;
    private final JobDockerSidecar dockerSidecar;

    public WorkerService(
            JobQueue queue,
            RunBench runBench,
            ImporterService importer,
            ExperimentsService experiments,
            Preflight preflight,
            TreatmentPin pin,
            BenchProperties props,
            ContextProbe probe,
            RecordingProxyFactory proxies,
            RunRetention retention,
            JobDockerSidecar dockerSidecar
    ) {
        this.queue = queue; this.runBench = runBench; this.importer = importer; this.experiments = experiments;
        this.preflight = preflight; this.pin = pin; this.props = props; this.probe = probe; this.proxies = proxies;
        this.retention = retention; this.dockerSidecar = dockerSidecar;
        reconcile();
    }

    /** port of worker.finish()'s RESULT line: scored+exit-0 succeeds, oracle.json is the verdict */
    static String resultLine(Path runDir) {
        final boolean scored = Files.isRegularFile(runDir.resolve("oracle.json"));
        return "RESULT " + runDir.getFileName() + (scored ? " scored" : " unscored");
    }

    /** #576, found live: startup reconciliation used to check ProcessHandle.of(pid).isAlive() - a
     *  real orphan-detection test back when the Python original spawned run_bench.py as a genuinely
     *  separate OS child process (see this class's own javadoc) and "pid" identified THAT process.
     *  This Java port runs RunBench IN-PROCESS instead (started() below writes
     *  ProcessHandle.current().pid() - the SERVICE's own pid, not a separate child), and a
     *  container's main process is conventionally always pid 1 - so that check was really asking
     *  "is my own process alive", trivially true on every restart, for every job. A job still
     *  "running" when reconcile() runs (once, at startup, before this JVM's own single-threaded
     *  runner has claimed anything) is BY DEFINITION orphaned - nothing is driving it - so every
     *  such row goes back to queued unconditionally now; there is no "pid" left to meaningfully
     *  check in this architecture. Confirmed live: the old check silently stranded a mid-run job in
     *  "running" forever across a routine redeploy, with zero error anywhere - claim() (JobQueue)
     *  only ever re-picks "queued"/"waiting_lock" rows, so nothing short of this fix (or a manual
     *  DB edit) could ever resume it. */
    void reconcile() {
        final List<Map<String, Object>> jobs = queue.list();
        for (Map<String, Object> job : jobs) {
            if (!"running".equals(job.get("status"))) continue;
            log.info("job {}: was still 'running' at startup - no in-process worker survives a restart, requeuing", job.get("id"));
            queue.setStatus((UUID) job.get("id"), "queued", null);
        }
        // #696: the exact same reasoning as the loop above - a dind-<runId> sidecar for a run id
        // that is no longer queued/running/waiting_lock/blocked/paused was left behind by a crash
        // (ace-service itself being killed before its own cleanup ran is exactly how this started)
        // and is safe to remove. Paused jobs are deliberately kept alive here (not terminal).
        final Set<String> live = jobs.stream()
                .filter(j -> !RunSpec.TERMINAL.contains(j.get("status")))
                .map(j -> String.valueOf(j.get("run_id")))
                .collect(toSet());
        for (String runId : dockerSidecar.orphaned(live)) dockerSidecar.destroy(runId);
    }

    private java.nio.channels.FileChannel runLock;
    private volatile boolean cancelCurrent;
    private volatile boolean pauseCurrent;
    private volatile Future<?> currentJobFuture;
    // #593: the currently-running job's own results dir and start time - StuckWorkerWatchdog reads
    // these (never writes) to tell "genuinely still working" apart from "wedged", without needing
    // any deeper wiring into RunBench itself.
    private volatile Path currentRunDir;
    private volatile Instant currentJobStartedAt;

    /** port of worker.py guard(): the run lock (waiting_lock) and preflight for the model THIS job
     *  will request - all before the budget is spent. #247: a treatment-pin mismatch used to block
     *  here outright; now it's a genuine experimental hazard the operator is warned about, not a
     *  reason to stall a run that would otherwise finish fine. */
    String guard(JobQueue.Job job) {
        // #247: the arms of an experiment may now straddle a redeploy - warn, but let the job run;
        // an operator reading the logs can judge for themselves whether the result is still comparable
        if (job.pinnedRunnerSha() != null && !job.pinnedRunnerSha().equals(pin.current()))
            log.warn("job {}: treatment-pin mismatch - enqueued against build {}, this build is {}; running anyway",
                    job.id(), job.pinnedRunnerSha(), pin.current());
        try {
            if (runLock == null) {
                // the SAME lock file the Python service uses: "one benchmark run at a time" is an invariant
                // over the shared model server at :9191, so both services must contend for one lock
                final java.nio.file.Path lockPath = java.nio.file.Path.of(System.getProperty("user.home"), ".cache/agentbench/run.lock");
                java.nio.file.Files.createDirectories(lockPath.getParent());
                runLock = java.nio.channels.FileChannel.open(lockPath,
                        CREATE, WRITE);
                if (runLock.tryLock() == null) { runLock.close(); runLock = null; return "run.lock is held by another benchmark run"; }
            }
        } catch (Exception e) { return "run.lock: " + e; }
        final Preflight.Report pf = preflight.check(flag(job.argv(), "--model"));
        if (pf.blocked())
            return "preflight: " + pf.checks().stream()
                    .filter(c -> c.fatal() && !c.ok())
                    .findFirst()
                    .map(Preflight.Check::detail)
                    .orElse("");
        return null;
    }

    @Scheduled(fixedDelayString = "${ace.poll-sec:10}000", initialDelay = 5000)
    public void poll() {
        if (busy.get()) return;
        final JobQueue.Job job = queue.claim();
        if (job == null) return;
        if (Boolean.TRUE.equals(queue.get(job.id()).get("cancel_requested"))) {
            queue.finish(job.id(), "cancelled", null, null);
            if (job.experimentId() != null) experiments.finalizeIfDone(job.experimentId());
            return;
        }
        if (Boolean.TRUE.equals(queue.get(job.id()).get("pause_requested"))) {
            // not a terminal outcome for the arm - no finalizeIfDone, unlike cancel just above
            queue.paused(job.id());
            return;
        }
        final String refusal = guard(job);
        if (refusal != null) {   // waiting_lock/blocked: the job stays, it is retried when the cause clears
            // blocked = a cause the job cannot outwait (claim() only re-picks queued/waiting_lock rows):
            // a fatal preflight needs an operator. The lock clears on its own.
            queue.setStatus(job.id(), refusal.startsWith("preflight") ? "blocked" : "waiting_lock", refusal);
            return;
        }
        busy.set(true);
        cancelCurrent = false;
        pauseCurrent = false;
        Thread cancelWatch = new Thread(() -> {   // worker.py supervise(): poll cancel_requested, kill the run
            while (busy.get()) {
                final Map<String, Object> row = queue.get(job.id());
                // interrupt the worker thread: a blocking model-server call or Thread.sleep must
                // unwind NOW, not wait out the rest of the run's budget for the flag to be noticed.
                // interrupt() alone does not reach a blocking HttpResponseInputStream.read() (R14,
                // same class of bug as RecordingProxy pre-R12) - probe.abortInflight() closes it
                // directly, and proxies.abortAllInflight() does the same for every currently-active
                // task session's own connection (found live on T17, #396-adjacent: without this,
                // currentJobFuture.cancel(true) only interrupts the WAITING thread blocked in
                // runBounded()'s future.get() - the WORKING thread actually streaming the model's
                // response can still be stuck in that same non-interruptible read, so the job's own
                // status flips to "paused" via the finally block below while real turns are still
                // being written to the session file underneath it).
                // Found live: a single one-shot abort here only closes whatever request happens to
                // be in flight AT THAT INSTANT. ContextProbe.askRetry() opens a brand new request
                // right after an aborted one fails (so does probe()'s own loop across context
                // sizes), and this thread used to stop watching immediately after its first
                // reaction (the old loop condition was `!cancelCurrent`, true forever once set) -
                // the job sat "running" indefinitely past cancellation, blocked on that new,
                // never-aborted request. Keep polling and re-aborting every cycle instead, until
                // the job itself actually finishes. Pause reacts the exact same way - the only
                // difference is what the finally block below does with cancelCurrent vs pauseCurrent.
                if (Boolean.TRUE.equals(row.get("cancel_requested"))) {
                    cancelCurrent = true;
                    if (currentJobFuture != null) currentJobFuture.cancel(true);
                    probe.abortInflight();
                    proxies.abortAllInflight("cancelled");
                } else if (Boolean.TRUE.equals(row.get("pause_requested"))) {
                    pauseCurrent = true;
                    if (currentJobFuture != null) currentJobFuture.cancel(true);
                    probe.abortInflight();
                    proxies.abortAllInflight("paused");
                }
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
            }
        }, "cancel-watch-" + job.id());
        cancelWatch.setDaemon(true);
        cancelWatch.start();
        currentJobFuture = runner.submit(() -> {
            try {
                queue.started(job.id(), (int) ProcessHandle.current().pid(), null);
                log.info("job {}: started {} ({})", job.id(), job.runId(), job.argv());
                currentRunDir = Path.of(props.resultsDir(), job.runId());
                currentJobStartedAt = now();
                final Map<String, Object> cfg = JobCfgFactory.build(job.argv(), props, job.taskOverrides());
                final String mode = flag(job.argv(), "--mode") != null ? flag(job.argv(), "--mode") : "monolithic";
                final String planSource = flag(job.argv(), "--plan-source") != null ? flag(job.argv(), "--plan-source") : "agent";
                final String task = flag(job.argv(), "--task") == null ? "L7_full_platform" : flag(job.argv(), "--task");
                runBench.runOnce(cfg, job.runId(), task, mode, planSource);
                queue.finish(job.id(), "succeeded", 0, resultLine(Path.of(props.resultsDir(), job.runId())));
                importer.importRun(Path.of(props.resultsDir(), job.runId()), job.kind().equals("run") ? job.id() : null);
                if (job.experimentId() != null) experiments.finalizeIfDone(job.experimentId());   // the missing call site
                // #692: a genuinely terminal state now exists for this task - demote every earlier
                // run of it down to source-only, keeping binaries only for the one that is now the
                // most recent valid result.
                retention.pruneStaleBinaries(task, job.runId());
                dockerSidecar.destroy(job.runId());   // #696: a genuinely terminal state, same reasoning as retention above
            } catch (Throwable e) {
                // #289/#273: Future.cancel(true) reliably makes the interrupted runOnce() throw,
                // landing here even for a deliberate, operator-requested cancel/pause - previously
                // logged at ERROR with a full stack trace indistinguishable from a real crash
                // (the single most common way a run ends during interactive use), AND called
                // finish(..., "failed", ...) unconditionally. That second part became an actual
                // regression once JobQueue.finish() started refusing to overwrite an already-
                // terminal status (#273): this write happens FIRST, wins the race, and then the
                // finally block's own cancelled/paused handling below finds the job already
                // terminal ("failed") and skips - a genuinely cancelled job got stuck on "failed"
                // instead of "cancelled". The finally block (cancel) and queue.paused() (pause)
                // are the ones that resolve the real terminal status for a deliberate stop; this
                // catch block must stay out of their way entirely when that's what happened.
                //
                // Found live (job 25b8828c, T21, 2026-10-19): a `catch (Exception e)` here let
                // something OTHER than an Exception - an Error (OutOfMemoryError is the live
                // suspect: interactions.jsonl had grown to 454MB by then, and several JournalFacts
                // lookups scan it whole) - escape uncaught. The job's own status never left
                // "running" and nothing was ever logged (an Error matches neither this catch nor
                // anything above it), while `finally` below still ran (busy.set(false)), so poll()
                // kept working and quietly orphaned this one job forever - no live thread, no
                // crash, no trace, status stuck "running" with no way to tell apart from a job that
                // is still genuinely progressing. `catch (Throwable e)` closes that gap: an Error
                // now lands exactly where an Exception already did, logged and marked failed
                // instead of vanishing.
                if (cancelCurrent || pauseCurrent) {
                    log.info("job {} interrupted by a {} request", job.id(), cancelCurrent ? "cancel" : "pause");
                } else {
                    log.error("job {} failed", job.id(), e);
                    queue.finish(job.id(), "failed", 1, e.toString());
                    if (job.experimentId() != null) experiments.finalizeIfDone(job.experimentId());   // a failed arm is still terminal
                    // #692: a hard failure is also a genuinely terminal state - this run was never
                    // going to be the task's own keeper, so it (and every other now-redundant run
                    // of the same task) gets pruned down to source-only too.
                    final String failedTask = flag(job.argv(), "--task") == null ? "L7_full_platform" : flag(job.argv(), "--task");
                    retention.pruneStaleBinaries(failedTask, job.runId());
                    dockerSidecar.destroy(job.runId());   // #696: a hard failure is also a genuinely terminal state
                }
            } finally {
                busy.set(false);
                currentRunDir = null;
                currentJobStartedAt = null;
                // #273: cancelCurrent is set by the separate cancel-watch thread the moment it OBSERVES
                // cancel_requested, regardless of whether anything actually stopped - the try-block
                // above may have already run to completion (queue.finish(..., "succeeded"/"failed", ...))
                // microseconds earlier. Re-checking the job's own current status here is the only way
                // to tell "genuinely cancelled mid-run" apart from "finished right as a now-moot cancel
                // request arrived" - the latter must never have its results directory moved aside (the
                // already-inserted RUNS.RESULTS_DIR would then point at a path that no longer exists).
                final boolean genuinelyCancelled = cancelCurrent && !RunSpec.TERMINAL.contains(queue.get(job.id()).get("status"));
                if (genuinelyCancelled) {   // move_aside: an aborted run's files must never mix into a re-run
                    final java.nio.file.Path runDir = java.nio.file.Path.of(props.resultsDir(), job.runId());
                    if (java.nio.file.Files.isDirectory(runDir) && !"score_only".equals(job.kind())) {
                        try {
                            final java.nio.file.Path aborted = java.nio.file.Path.of(props.resultsDir(), "_aborted");
                            java.nio.file.Files.createDirectories(aborted);
                            java.nio.file.Files.move(runDir, aborted.resolve(job.runId() + "-" + currentTimeMillis() / 1000));
                        } catch (Exception e) {
                            // a failed move here is exactly the "must never mix into a re-run" case
                            // this code exists to prevent - the run dir stays in place, unmoved
                            log.warn("could not move aside aborted run {}: {}", runDir, e.toString());
                        }
                    }
                    queue.finish(job.id(), "cancelled", null, "cancelled mid-run");
                    if (job.experimentId() != null) experiments.finalizeIfDone(job.experimentId());
                    dockerSidecar.destroy(job.runId());   // #696: genuinely terminal, same as the results-dir move above
                } else if (pauseCurrent) {
                    // the gentle half of the same interrupt: unlike cancelCurrent above, the results
                    // dir and workspace are left exactly where they are - 'paused' is resumable via
                    // Requeue (R18's own git-tag resume mechanism picks up right where this left off),
                    // not a terminal outcome, so no finalizeIfDone either. The docker sidecar (#696)
                    // is left running for the exact same reason - nothing is lost on a pause.
                    queue.paused(job.id());
                }
            }
        });
    }

    static String flag(final List<String> argv, final String name) {
        return argv.stream()
                .filter(a -> a.startsWith(name + "="))
                .map(a -> a.substring(name.length() + 1))
                .findFirst()
                .orElse(null);
    }

    public boolean busyNow() { return busy.get(); }
    public Instant idleSince() { return null; }

    /** #593: the currently-running job's own results dir, or null when idle - read by
     *  StuckWorkerWatchdog, which has no other way to know what the single worker thread is
     *  currently supposed to be writing to. */
    public Path currentRunDir() { return currentRunDir; }

    /** #593: when the currently-running job started, or null when idle - StuckWorkerWatchdog's
     *  fallback reference point before the job's first request has landed (currentRunDir may exist
     *  with nothing written under it yet). */
    public Instant currentJobStartedAt() { return currentJobStartedAt; }
}
