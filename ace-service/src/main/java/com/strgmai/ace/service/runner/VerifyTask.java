package com.strgmai.ace.service.runner;

import com.strgmai.ace.service.oracle.checks.StructureChecks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static java.lang.Integer.parseInt;
import static java.lang.Math.min;
import static java.lang.Math.round;
import static java.lang.System.getenv;
import static java.lang.System.nanoTime;
import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;

/** Port of run_bench.py's verify_task (M-1): the harness runs the tests itself after every task —
 *  the truthful record of where the code stands, independent of what the model wrote in
 *  PROGRESS.md. Uses the agent's wrapper when present, else the host gradle; no Docker needed.
 *  THREE-valued: green TRUE (tests ran, none failed), FALSE (tests ran and failed), None = COULD
 *  NOT RUN (exit != 0 with 0 tests executed: a toolchain/environment failure, never the agent's
 *  RED — R4 C-2). Uses the SAME gradle roots the oracle builds (R5 C-24). */
public final class VerifyTask {
    private VerifyTask() {}

    private static final Logger log = LoggerFactory.getLogger(VerifyTask.class);

    // compiled ONCE: firstError runs this per output line, and Pattern.compile per line re-parses the regex every time
    private static final Pattern ERROR_PATTERN = Pattern.compile("error:|FAILED|What went wrong|cannot find symbol|requires JVM");

    public static Map<String, Object> verify(
            final Path ws,
            final Map<String, Object> cfg,
            final Path logPath
    ) {
        final List<Path> roots = StructureChecks.gradleRoots(ws);
        if (roots.isEmpty()) return Map.of("ran", false, "reason", "no gradle project");
        final int timeoutSec = cfg.get("verify_timeout_sec") instanceof Number n ? n.intValue() : 600;
        for (Path x : StructureChecks.glob(ws, "**/build/test-results/**/*.xml")) {
            // a stale result file that survives this delete gets double-counted into THIS run's
            // executed/failed totals below - worth knowing about, not just "couldn't delete"
            try { Files.deleteIfExists(x); } catch (IOException e) { log.warn("could not delete stale test-result file {}: {}", x, e.toString()); }
        }
        final Map<String, Object> res = new LinkedHashMap<>();
        res.put("ran", true);
        res.put("roots", new ArrayList<String>());
        res.put("executed", 0);
        res.put("failed", 0);
        res.put("rc", new ArrayList<Integer>());
        res.put("seconds", 0.0);
        res.put("first_error", "");
        final long t0 = nanoTime();
        boolean ioAborted = false;
        try {
            java.io.Writer verifyLog = null;
            try {
                // Found live: nothing ever created the results dir's own verify/ subdirectory before
                // this - Reviews.java's own pre-review call happened to paper over it there (it
                // creates its OWN logPath's parent directly), but every call site in RunBench.java
                // (a task's own verify, a wave's, FIX/rescue, INTEGRATION) passed a bare
                // rd.resolve("verify/...") straight into Files.newBufferedWriter with CREATE - which
                // creates the FILE, never missing PARENT directories. On a genuinely fresh run,
                // T1's own verify() is the first call of either kind, so it hit this every time:
                // NoSuchFileException, caught below as ioAborted, degrading silently to "could not
                // run" instead of ever executing the real test suite - for every task, for the whole
                // run, with no crash to signal it. Creating it HERE, once, covers every caller.
                if (logPath != null) Files.createDirectories(logPath.getParent());
                verifyLog = logPath == null ? null : Files.newBufferedWriter(logPath, CREATE, APPEND);
                // one factory for the whole glob: newInstance() per XML file re-ran security/feature setup every time
                final var docFactory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
                for (Path r : roots) {
                    // #680, found live (job c965a635, T1): a real Gradle wrapper script cannot run at
                    // all without its own gradle-wrapper.jar sitting next to it - a wrapper that
                    // "works" (exits 0) without one is structural proof it is not a real wrapper, not
                    // just a heuristic guess (confirmed: the agent had written a 4-line stub that
                    // echoed a canned "Gradle 8.5" and exited 0 for ANY argument - this trusted it
                    // anyway, so every later task's own "truthful record" silently inherited the SAME
                    // fake result for the rest of the run). Requiring the jar costs nothing against a
                    // genuine wrapper, which always has one.
                    String cmd0 = Files.isRegularFile(r.resolve("gradlew")) && r.resolve("gradlew").toFile().canExecute()
                            && Files.isRegularFile(r.resolve("gradle/wrapper/gradle-wrapper.jar"))
                            ? r.resolve("gradlew").toString() : "gradle";
                    List<String> cmd = List.of(cmd0, "test", "-q", "--console=plain", "--warning-mode=none", "--no-daemon");
                    int rc;
                    String out;
                    try {
                        // #293, found live: this used to start from System.getenv() - the REAL
                        // operator environment of the ace-service JVM itself (provider API keys for
                        // external reviewers, cloud credentials, an SSH agent socket, whatever the
                        // shell/launchd job that started this service happens to have set) - not
                        // even the run's own scrubbed env, let alone a credential-stripped one.
                        // Every OTHER place this harness runs code it does not control (the agent's
                        // bash tool, the agent's own sessions via RunBenchSupport.scrubbedEnv) goes
                        // through that scrubbing; this was the one place that was missed, for a
                        // gradle invocation that runs the agent's own generated test suite after
                        // EVERY task. cfg's own "_agent_env" is the SAME scrubbed env the run's
                        // sessions already use (null only in a bare unit-test context that never
                        // went through RunBench.runOnce()'s own setup - falls back to an empty map,
                        // matching ReferenceAgent.toolEnv()'s identical null-context convention,
                        // never to the raw operator environment).
                        Map<String, String> env = cfg.get("_agent_env") instanceof Map<?, ?> ae
                                ? new java.util.LinkedHashMap<>((Map<String, String>) ae) : new java.util.LinkedHashMap<>();
                        env.putIfAbsent("PATH", getenv().getOrDefault("PATH", "/usr/bin:/bin"));
                        env.put("CI", "1");
                        env.put("GRADLE_OPTS", "-Dorg.gradle.daemon=false");
                        if (cfg.get("java_home") != null) { env.put("JAVA_HOME", String.valueOf(cfg.get("java_home"))); env.put("PATH", cfg.get("java_home") + "/bin:" + env.getOrDefault("PATH", "")); }
                        final var r2 = com.strgmai.ace.service.docker.DockerService.proc(timeoutSec, r, env, cmd.toArray(String[]::new));
                        rc = r2.rc();
                        out = r2.out() + r2.err();
                    } catch (Exception e) { rc = 127; out = String.valueOf(e); }
                    ((List<Integer>) res.get("rc")).add(rc);
                    ((List<String>) res.get("roots")).add(ws.relativize(r).toString());
                    if (verifyLog != null) verifyLog.write("### root=" + ws.relativize(r) + " cmd=" + String.join(" ", cmd) + " rc=" + rc + "\n" + out + "\n");
                    if (rc != 0 && String.valueOf(res.get("first_error")).isEmpty())
                        res.put("first_error", firstError(out));
                    for (Path x : StructureChecks.glob(r, "**/build/test-results/**/*.xml")) {
                        try {
                            final var doc = docFactory.newDocumentBuilder().parse(x.toFile());
                            final var root = doc.getDocumentElement();
                            if (root.getTagName().equals("testsuite")) {
                                res.merge("executed", parseInt(root.getAttribute("tests").isEmpty() ? "0" : root.getAttribute("tests")), (a, b) -> (int) a + (int) b);
                                res.merge("failed", parseInt(root.getAttribute("failures").isEmpty() ? "0" : root.getAttribute("failures"))
                                                + parseInt(root.getAttribute("errors").isEmpty() ? "0" : root.getAttribute("errors")), (a, b) -> (int) a + (int) b);
                            }
                        } catch (Exception e) {
                            // silently dropping this file's counts from executed/failed can flip a
                            // real run's green/red verdict with zero trace - this is the harness's
                            // own "truthful record" the class javadoc promises, so log it
                            log.warn("could not parse JUnit XML result {}: {}", x, e.toString());
                        }
                        }
                    }
            } finally {
                // an IOException mid-loop must still reach the close, or the file descriptor leaks
                if (verifyLog != null) { try { verifyLog.flush(); verifyLog.close(); } catch (IOException e) { log.warn("failed to close verify log {}: {}", logPath, e.toString()); } }
            }
        } catch (IOException e) {
            // res already has "ran": true with whatever counters accumulated so far - left alone,
            // an infra failure here (disk full, bad logPath) would report as a legitimate RED
            // instead of "could not run", which the class's own javadoc says an infra failure never is
            log.warn("verify() aborted by an I/O failure, treating as could-not-run: {}", e.toString());
            ioAborted = true;
        }
        res.put("seconds", round((nanoTime() - t0) / 1e8) / 10.0);
        final List<Integer> rcs = (List<Integer>) res.get("rc");
        // #680-followup3, found live (job d6d9868c, T2): the class's OWN javadoc defines FALSE as
        // "tests ran AND failed" - that requires executed>0, same as TRUE does. This used to only
        // treat "nothing executed" as inconclusive when the build ALSO exited non-zero; an early
        // task whose own job has nothing to test yet (e.g. "add build dependencies") produces a
        // perfectly clean "NO-SOURCE" gradle test run - executed:0, failed:0, rc:[0] - which fell
        // through to the else branch and came back green:false purely because executed==0, not
        // because anything ran and failed. Harmless before #680 gave this a real consequence
        // (retry-then-fail): a task with nothing to test can never produce a nonzero executed count
        // no matter how many times it is retried, so this used to silently exhaust every retry and
        // fail the whole run on a task that did nothing wrong. "Nothing executed" is inconclusive
        // regardless of exit code now - matching the documented contract.
        if (ioAborted || ((int) res.get("executed")) == 0) {
            res.put("green", null);   // inconclusive: nothing was executed, win or lose
            res.put("could_not_run", true);
        } else {
            res.put("green", rcs.stream()
                    .allMatch(rc -> rc == 0) && ((int) res.get("failed")) == 0);
        }
        return res;
    }

    static String firstError(final String out) {
        for (String line : out.split("\n")) {
            final String l = line.strip();
            if (ERROR_PATTERN.matcher(l).find())
                return l.substring(0, min(160, l.length()));
        }
        final String[] lines = Arrays.stream(out.split("\n")).filter(x -> !x.isBlank()).toArray(String[]::new);
        return lines.length == 0 ? "" : lines[lines.length - 1].substring(0, min(160, lines[lines.length - 1].length()));
    }

    public static String verifyText(final Map<String, Object> v) {
        if (v == null || !Boolean.TRUE.equals(v.get("ran"))) return "(no Gradle project to verify yet)";
        if (v.get("green") == null)
            return "`gradle test` run by the harness could NOT run (build failed before any test executed; rc=" + v.get("rc") + ")"
                    + (String.valueOf(v.get("first_error")).isEmpty() ? "" : "; first error: " + v.get("first_error")) + " — fix the build first.";
        return "`gradle test` run by the harness: " + (Boolean.TRUE.equals(v.get("green")) ? "GREEN" : "RED") + " — " + v.get("executed")
                + " tests, " + v.get("failed") + " failed, rc=" + v.get("rc")
                + (String.valueOf(v.get("first_error")).isEmpty() ? "" : "; first error: " + v.get("first_error"));
    }

    /** True = claimed done AND harness green; False = claimed done and harness red, or not claimed
     *  done; None = claimed done but the verification could not run (inconclusive, R4 C-2).
     *
     *  #680-followup2, found live (job be96af63, T1): "ran:false" (no gradle project found AT ALL)
     *  is NOT the same kind of inconclusive signal R4 C-2 was written for - that principle protects
     *  against a REAL project existing but something else (disk full, a daemon crash) stopping the
     *  test run, never the agent's own fault. "Claims done, but there is nothing here to even
     *  attempt building" is the opposite: direct, structural proof the claim is false, not a
     *  toolchain hiccup. T1 claimed "done - ./gradlew wrapper created..." and had committed nothing
     *  beyond its own status line; verdict() alone mapped that straight to null (never held against
     *  it), so the retry-then-fail mechanism (#680) never saw it. verdict() itself is left
     *  unchanged (every other caller - verifyText()'s own display text included - still treats
     *  "ran:false" as "nothing to verify yet", which is still the right wording there). */
    public static Boolean doneVerified(final String reported, final Map<String, Object> v) {
        if (!"done".equals(reported)) return false;
        if (v != null && Boolean.FALSE.equals(v.get("ran"))) return false;
        return verdict(v);
    }

    public static Boolean verdict(final Map<String, Object> v) {
        if (v == null || !Boolean.TRUE.equals(v.get("ran"))) return null;
        final Object g = v.get("green");
        final List<Integer> rcs = v.get("rc") instanceof List<?> l ? (List<Integer>) l : List.of(1);
        final int executed = v.get("executed") instanceof Number n ? n.intValue() : 0;
        if (g == null || (Boolean.FALSE.equals(g) && executed == 0 && rcs.stream()
                .anyMatch(rc -> rc != 0))) return null;
        return (Boolean) g;
    }
}
