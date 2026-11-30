package com.strgmai.ace.service.runner;

import com.strgmai.ace.service.agent.ReferenceAgent;
import com.strgmai.ace.service.config.BenchProperties;
import com.strgmai.ace.service.docker.DockerService;
import com.strgmai.ace.service.metrics.Trajectory;
import com.strgmai.ace.service.pack.Packs;
import com.strgmai.ace.service.plan.PlanTask;
import com.strgmai.ace.service.proxy.RecordingProxy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static java.lang.Math.min;
import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;

/** Port of run_bench.py's self_review + trajectory_review: end-of-run reviews by a reviewer model
 *  (the run's own model by default, or any provider/model LangChain4j can reach). The reviewer's
 *  opinion is scored for CALIBRATION against the oracle — it never replaces it. The code is
 *  frozen: anything the reviewer changed outside review/ is reverted and recorded. The trajectory
 *  review first renders the journal into trajectory/TRAJECTORY.md + summary.json (the raw journal
 *  is megabytes), then runs a fresh reviewer session against the harness-computed objective index. */
@Component
public class Reviews {
    private static final Logger log = LoggerFactory.getLogger(Reviews.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final BenchProperties props;
    private final ReferenceAgent agent;
    private final Intervene intervene;
    private final com.strgmai.ace.service.agent.ProviderStore providerStore;
    private final com.strgmai.ace.service.backend.LocalModelBackend backend;

    public Reviews(
            BenchProperties props,
            ReferenceAgent agent,
            Intervene intervene,
            com.strgmai.ace.service.agent.ProviderStore providerStore,
            com.strgmai.ace.service.backend.LocalModelBackend backend
    ) {
        this.props = props; this.agent = agent; this.intervene = intervene; this.providerStore = providerStore; this.backend = backend;
    }

    /** files `git status` reports as changed, minus build artefacts and the given prefixes (a
     *  reviewer that runs the tests changes build/test-results, which is not code — R4 C-11) */
    static List<String> changedSources(final Path ws, final String... excludePrefixes) {
        final List<String> out = new ArrayList<>();
        final DockerService.Sh st = DockerService.sh(20, "git", "-C", ws.toString(), "status", "--porcelain");
        for (String l : st.out().split("\n")) {
            if (l.isBlank()) continue;
            final String path = l.length() > 3 ? l.substring(3).strip().replaceAll("^\"|\"$", "") : "";
            final boolean excluded = Arrays.stream(excludePrefixes).anyMatch(path::startsWith);
            // segment membership (like BuildChecks) instead of "/dir/": a file directly under a TOP-LEVEL
            // skip dir (build/Foo.java) has no leading slash and would be wrongly reported as code
            final boolean skipDir = java.util.Arrays.stream(path.split("/")).anyMatch(com.strgmai.ace.service.oracle.checks.BuildChecks.SKIP_DIRS::contains);
            if (excluded || skipDir) continue;
            if (List.of(".jar", ".class", ".war").stream()
                    .anyMatch(path::endsWith)) continue;
            out.add(path);
        }
        return out;
    }

    public record ReviewOutcome(
            Map<String, Object> manifestFields,
            double seconds,
            String model,
            boolean external,
            boolean blind
    ) {}

    /** self-review: end-of-run code review session producing review/self_review.json; the harness
     *  records the score, categories and severity-ranked findings, restores any code the reviewer
     *  touched, and later scores the reviewer's CALIBRATION against the oracle. */
    public Map<String, Object> selfReview(
            Map<String, Object> cfg,
            Path ws,
            Path rd,
            Map<String, Object> manifest,
            List<PlanTask> tasks,
            String promptText,
            RecordingProxyFactory proxies,
            String reviewerModel,
            boolean blind
    ) throws Exception {
        final String localPrefix = backend.providerKey() + "/";
        String reviewer = providerStore.resolveModel(reviewerModel, localPrefix + cfg.getOrDefault("model", props.model()));
        final boolean external = !reviewer.startsWith(localPrefix);
        // only one local model fits: a second local reviewer falls back to the run's own model
        if (!external && !reviewer.equals(localPrefix + cfg.getOrDefault("model", props.model()))) reviewer = localPrefix + cfg.getOrDefault("model", props.model());
        manifestMap(manifest, "review_config").putAll(Map.of("model", reviewer, "external", external, "blind", blind));
        // unset -> Collect's own 0.1 default; only present when the run actually pinned a weight
        if (cfg.get("review") instanceof Map<?, ?> rc && rc.get("weight") instanceof Number w)
            manifestMap(manifest, "review_config").put("weight", w.doubleValue());
        // #628, found live: a requeue/restart that re-enters runOnce() after self-review already
        // completed used to call runReviewerSession() again regardless - continueSession=true plus
        // the deterministic session id meant this RESUMED the already-settled session via
        // --continue rather than skipping it (every task in RunBench's own main loop already
        // guards this with an identical tagExists check) - confirmed live: a review session that
        // should have been one bounded pass instead ran ~2 hours across several restarts and
        // finally ended on a forced length cutoff instead of stopping cleanly.
        if (RunBenchSupport.tagExists(ws, "phase/review")) {
            log.info("run {}: phase/review already completed in a prior attempt, resuming past it", manifest.get("run_id"));
            return resumedSelfReview(ws, rd, manifest, reviewer, external, blind);
        }
        final var pre = Path.of(RunBenchSupport.snapshot(ws, "phase/pre-review"));
        manifestMap(manifest, "snapshots").put("pre-review", pre.toString());
        final Path verifyLog = rd.resolve("verify/pre-review.log");
        Files.createDirectories(verifyLog.getParent());
        final String verified = VerifyTask.verifyText(VerifyTask.verify(ws, cfg, verifyLog));
        final Path sysPath = rd.resolve("packs/review_system.md");
        Files.createDirectories(sysPath.getParent());
        Files.writeString(sysPath, Packs.reviewSystem(promptText));
        final Path packPath = rd.resolve("packs/REVIEW.md");
        Files.writeString(packPath, Packs.reviewPack(ws, tasks, verified, blind));
        Files.createDirectories(ws.resolve("review"));
        final ReferenceAgent.SessionResult rec = runReviewerSession(cfg, "REVIEW", packPath, sysPath, reviewer, external, ws, rd, manifest, proxies, rd.resolve("review.log"));
        // the code is frozen: anything the reviewer changed outside review/ is reverted and recorded
        final List<String> changed = changedSources(ws, "review/");
        if (!changed.isEmpty()) {
            DockerService.sh(60, "git", "-C", ws.toString(), "checkout", pre.toString(), "--", ".");
            DockerService.sh(60, "git", "-C", ws.toString(), "clean", "-fdq", "-e", "review/", "-e", "build/", "-e", ".gradle/");
        }
        final Map<String, Object> parsed = Packs.parseSelfReview(ws.resolve("review/self_review.json"));
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("reviewer_model", reviewer);
        out.put("external", external);
        out.put("blind", blind);
        out.put("seconds", rec.seconds());
        out.put("rc", rec.rc());
        out.put("over_budget", rec.rc() == 124);
        final Map<String, Long> usage = com.strgmai.ace.service.agent.AgentSession.usage(rec.sessionFile());
        out.put("usage", usage);   // the only token source for an external reviewer
        // #328: real $ spend for a paid external reviewer - local oMLX calls cost the operator
        // nothing, so this is deliberately external-only (see ModelPricing's own "don't guess" rule
        // for a model with no known rate - null, not zero, so it reads as "unpriced" not "free").
        if (external) out.put("cost_usd", com.strgmai.ace.service.agent.ModelPricing.costUsd(reviewer.substring(reviewer.indexOf('/') + 1), usage));
        if (!external) {   // the in-journal requests + budget refusals of the reviewer's window
            Map<String, Object> rf = com.strgmai.ace.service.runner.JournalFacts.facts(rd.resolve("interactions.jsonl").toString(),
                    rec.start().toString(), rec.end().toString(), null, null, null);
            out.put("requests", rf.get("requests"));
            out.put("token_budget_exhausted", ((Number) rf.getOrDefault("budget_refusals", 0)).intValue() > 0);
        }
        out.put("parse_ok", parsed != null);
        out.put("modified_code", !changed.isEmpty());
        out.put("modified_paths", changed.subList(0, min(10, changed.size())));
        out.put("md_present", Files.isRegularFile(ws.resolve("review/SELF_REVIEW.md")));
        if (parsed != null) out.putAll(parsed);
        manifestCompute(manifest, "review_windows").add(List.of(rec.start().toString(), rec.end().toString()));
        for (String f : List.of("SELF_REVIEW.md", "self_review.json")) {
            final Path src = ws.resolve("review").resolve(f);
            if (Files.isRegularFile(src)) Files.copy(src, rd.resolve(f), StandardCopyOption.REPLACE_EXISTING);
        }
        manifestMap(manifest, "snapshots").put("review", RunBenchSupport.snapshot(ws, "phase/review"));
        return out;
    }

    /** #628: ws/review/self_review.json and the session file behind the deterministic REVIEW
     *  session id both survive a restart (ws is the run's own git repo; AgentSession.write() is
     *  unbuffered) - rebuilds the same shape selfReview() itself returns from those, instead of
     *  re-invoking an already-settled reviewer session via --continue. */
    private Map<String, Object> resumedSelfReview(
            final Path ws,
            final Path rd,
            final Map<String, Object> manifest,
            final String reviewer,
            final boolean external,
            final boolean blind
    ) throws Exception {
        final String runId = String.valueOf(manifest.get("run_id"));
        final var sessionId = UUID.nameUUIDFromBytes(("agentbench/" + runId + "/REVIEW").getBytes());
        final Path sessionFile = RunBenchSupport.findSessionFile(rd.resolve("sessions"), sessionId.toString());
        final var span = com.strgmai.ace.service.agent.AgentSession.span(sessionFile);
        manifestMap(manifest, "snapshots").put("pre-review", RunBenchSupport.gitOut(ws, "rev-parse", "phase/pre-review"));
        manifestMap(manifest, "snapshots").put("review", RunBenchSupport.gitOut(ws, "rev-parse", "phase/review"));
        final List<String> changed = changedSources(ws, "review/");
        final Map<String, Object> parsed = Packs.parseSelfReview(ws.resolve("review/self_review.json"));
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("reviewer_model", reviewer);
        out.put("external", external);
        out.put("blind", blind);
        out.put("seconds", span == null ? 0.0 : (double) Duration.between(span.start(), span.end()).getSeconds());
        out.put("rc", 0);
        out.put("over_budget", false);
        final Map<String, Long> usage = com.strgmai.ace.service.agent.AgentSession.usage(sessionFile);
        out.put("usage", usage);
        if (external) out.put("cost_usd", com.strgmai.ace.service.agent.ModelPricing.costUsd(reviewer.substring(reviewer.indexOf('/') + 1), usage));
        if (!external && span != null) {
            Map<String, Object> rf = com.strgmai.ace.service.runner.JournalFacts.facts(rd.resolve("interactions.jsonl").toString(),
                    span.start().toString(), span.end().toString(), null, null, null);
            out.put("requests", rf.get("requests"));
            out.put("token_budget_exhausted", ((Number) rf.getOrDefault("budget_refusals", 0)).intValue() > 0);
        }
        out.put("parse_ok", parsed != null);
        out.put("modified_code", !changed.isEmpty());
        out.put("modified_paths", changed.subList(0, min(10, changed.size())));
        out.put("md_present", Files.isRegularFile(ws.resolve("review/SELF_REVIEW.md")));
        if (parsed != null) out.putAll(parsed);
        if (span != null) manifestCompute(manifest, "review_windows").add(List.of(span.start().toString(), span.end().toString()));
        for (String f : List.of("SELF_REVIEW.md", "self_review.json")) {
            final Path src = ws.resolve("review").resolve(f);
            if (Files.isRegularFile(src)) Files.copy(src, rd.resolve(f), StandardCopyOption.REPLACE_EXISTING);
        }
        return out;
    }

    /** trajectory review: render the journal first (before the reviewer adds its own requests),
     *  then review the agent's process against the objective index. */
    public Map<String, Object> trajectoryReview(
            Map<String, Object> cfg,
            Path ws,
            Path rd,
            Map<String, Object> manifest,
            String reviewerModel,
            RecordingProxyFactory proxies
    ) throws Exception {
        final String localPrefix = backend.providerKey() + "/";
        String reviewer = providerStore.resolveModel(reviewerModel, localPrefix + cfg.getOrDefault("model", props.model()));
        final boolean external = !reviewer.startsWith(localPrefix);
        if (!external && !reviewer.equals(localPrefix + cfg.getOrDefault("model", props.model()))) reviewer = localPrefix + cfg.getOrDefault("model", props.model());
        // Collect.java reads this same shape (model/external/weight) for review_config already -
        // this was never written at all before, so trajectory's blend weight and "use" mode (see
        // below) silently fell back to Collect's own defaults on every run
        final Map<String, Object> trajConfig = new LinkedHashMap<>(Map.of("model", reviewer, "external", external));
        if (cfg.get("trajectory_review") instanceof Map<?, ?> tc) {
            if (tc.get("weight") instanceof Number w) trajConfig.put("weight", w.doubleValue());
            if (tc.get("use") instanceof String u && !u.isBlank()) trajConfig.put("use", u);
        }
        manifestMap(manifest, "trajectory_review_config").putAll(trajConfig);
        // #628: see selfReview()'s identical guard/comment - trajectoryReview() had the same gap
        // (and, until this fix, never even wrote its own "phase/trajectory_review" completion tag
        // at all, so there was nothing a guard could have checked against).
        if (RunBenchSupport.tagExists(ws, "phase/trajectory_review")) {
            log.info("run {}: phase/trajectory_review already completed in a prior attempt, resuming past it", manifest.get("run_id"));
            return resumedTrajectoryReview(ws, rd, manifest, reviewer, external);
        }
        final Path tdir = ws.resolve("trajectory");
        Files.createDirectories(tdir);
        // render the trajectory as of now (before the reviewer adds its own requests to the journal)
        Files.writeString(rd.resolve("manifest.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(manifest));
        final Map<String, Object> summary = renderTrajectory(rd, manifest);
        Files.writeString(tdir.resolve("summary.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(summary));
        // renderTrajectory() writes TRAJECTORY.md into rd (the permanent results dir), never ws - but
        // the reviewer's own tools only ever see ws, so without this copy it can never find the
        // transcript the pack tells it is there (confirmed live: a reviewer session burned its whole
        // budget rediscovering this exact gap turn after turn instead of ever reviewing anything)
        final Path rdTraj = rd.resolve("trajectory/TRAJECTORY.md");
        if (Files.isRegularFile(rdTraj)) Files.copy(rdTraj, tdir.resolve("TRAJECTORY.md"), StandardCopyOption.REPLACE_EXISTING);
        final String head = Files.isRegularFile(tdir.resolve("TRAJECTORY.md")) ? Files.readString(tdir.resolve("TRAJECTORY.md")) : "";
        final Path packPath = rd.resolve("packs/TRAJECTORY_REVIEW.md");
        Files.writeString(packPath, Packs.trajectoryReviewPack(summary, head));
        final Path sysPath = rd.resolve("packs/trajectory_review_system.md");
        Files.writeString(sysPath, Packs.TRAJ_ROLE);
        Files.createDirectories(ws.resolve("review"));
        final var pre = Path.of(RunBenchSupport.snapshot(ws, "phase/pre-trajectory-review"));
        final ReferenceAgent.SessionResult rec = runReviewerSession(cfg, "TRAJECTORY_REVIEW", packPath, sysPath, reviewer, external, ws, rd, manifest, proxies, rd.resolve("review.log"));
        manifestCompute(manifest, "review_windows").add(List.of(rec.start().toString(), rec.end().toString()));
        final List<String> changed = changedSources(ws, "review/", "trajectory/");
        if (!changed.isEmpty()) {
            DockerService.sh(60, "git", "-C", ws.toString(), "checkout", pre.toString(), "--", ".");
            DockerService.sh(60, "git", "-C", ws.toString(), "clean", "-fdq", "-e", "review/", "-e", "trajectory/", "-e", "build/", "-e", ".gradle/");
        }
        final Map<String, Object> parsed = Packs.parseTrajectoryReview(ws.resolve("review/trajectory_review.json"));
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("reviewer_model", reviewer);
        out.put("external", external);
        out.put("seconds", rec.seconds());
        out.put("rc", rec.rc());
        out.put("over_budget", rec.rc() == 124);
        final Map<String, Long> usage = com.strgmai.ace.service.agent.AgentSession.usage(rec.sessionFile());
        out.put("usage", usage);
        // #328: see selfReview()'s identical comment - external-only, null (not zero) for an
        // unpriced model.
        if (external) out.put("cost_usd", com.strgmai.ace.service.agent.ModelPricing.costUsd(reviewer.substring(reviewer.indexOf('/') + 1), usage));
        if (!external) {
            Map<String, Object> rf = com.strgmai.ace.service.runner.JournalFacts.facts(rd.resolve("interactions.jsonl").toString(),
                    rec.start().toString(), rec.end().toString(), null, null, null);
            out.put("requests", rf.get("requests"));
            out.put("token_budget_exhausted", ((Number) rf.getOrDefault("budget_refusals", 0)).intValue() > 0);
        }
        out.put("parse_ok", parsed != null);
        out.put("modified_files", !changed.isEmpty());
        out.put("objective_index_pct", summary.get("harness_trajectory_pct"));
        out.put("objective_penalties", summary.get("harness_trajectory_penalties"));
        out.put("md_present", Files.isRegularFile(ws.resolve("review/TRAJECTORY_REVIEW.md")));
        if (parsed != null) out.putAll(parsed);
        for (String f : List.of("TRAJECTORY_REVIEW.md", "trajectory_review.json")) {
            final Path src = ws.resolve("review").resolve(f);
            if (Files.isRegularFile(src)) Files.copy(src, rd.resolve(f), StandardCopyOption.REPLACE_EXISTING);
        }
        // #628: previously missing entirely - selfReview()'s own "phase/review" is what
        // resumedSelfReview()'s tagExists check needs to find; trajectoryReview() needs its own
        // completion tag the identical way, for resumedTrajectoryReview() below to find.
        manifestMap(manifest, "snapshots").put("trajectory_review", RunBenchSupport.snapshot(ws, "phase/trajectory_review"));
        return out;
    }

    /** #628: ws/review/trajectory_review.json and the session file behind the deterministic
     *  TRAJECTORY_REVIEW session id both survive a restart - rebuilds the same shape
     *  trajectoryReview() itself returns from those (plus a freshly-recomputed trajectory
     *  summary - cheap, pure analysis, no LLM call), instead of re-invoking an already-settled
     *  reviewer session via --continue. */
    private Map<String, Object> resumedTrajectoryReview(
            final Path ws,
            final Path rd,
            final Map<String, Object> manifest,
            final String reviewer,
            final boolean external
    ) throws Exception {
        final String runId = String.valueOf(manifest.get("run_id"));
        final var sessionId = UUID.nameUUIDFromBytes(("agentbench/" + runId + "/TRAJECTORY_REVIEW").getBytes());
        final Path sessionFile = RunBenchSupport.findSessionFile(rd.resolve("sessions"), sessionId.toString());
        final var span = com.strgmai.ace.service.agent.AgentSession.span(sessionFile);
        final Map<String, Object> summary = renderTrajectory(rd, manifest);
        manifestMap(manifest, "snapshots").put("pre-trajectory-review", RunBenchSupport.gitOut(ws, "rev-parse", "phase/pre-trajectory-review"));
        manifestMap(manifest, "snapshots").put("trajectory_review", RunBenchSupport.gitOut(ws, "rev-parse", "phase/trajectory_review"));
        final List<String> changed = changedSources(ws, "review/", "trajectory/");
        final Map<String, Object> parsed = Packs.parseTrajectoryReview(ws.resolve("review/trajectory_review.json"));
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("reviewer_model", reviewer);
        out.put("external", external);
        out.put("seconds", span == null ? 0.0 : (double) Duration.between(span.start(), span.end()).getSeconds());
        out.put("rc", 0);
        out.put("over_budget", false);
        final Map<String, Long> usage = com.strgmai.ace.service.agent.AgentSession.usage(sessionFile);
        out.put("usage", usage);
        if (external) out.put("cost_usd", com.strgmai.ace.service.agent.ModelPricing.costUsd(reviewer.substring(reviewer.indexOf('/') + 1), usage));
        if (!external && span != null) {
            Map<String, Object> rf = com.strgmai.ace.service.runner.JournalFacts.facts(rd.resolve("interactions.jsonl").toString(),
                    span.start().toString(), span.end().toString(), null, null, null);
            out.put("requests", rf.get("requests"));
            out.put("token_budget_exhausted", ((Number) rf.getOrDefault("budget_refusals", 0)).intValue() > 0);
        }
        out.put("parse_ok", parsed != null);
        out.put("modified_files", !changed.isEmpty());
        out.put("objective_index_pct", summary.get("harness_trajectory_pct"));
        out.put("objective_penalties", summary.get("harness_trajectory_penalties"));
        out.put("md_present", Files.isRegularFile(ws.resolve("review/TRAJECTORY_REVIEW.md")));
        if (parsed != null) out.putAll(parsed);
        if (span != null) manifestCompute(manifest, "review_windows").add(List.of(span.start().toString(), span.end().toString()));
        for (String f : List.of("TRAJECTORY_REVIEW.md", "trajectory_review.json")) {
            final Path src = ws.resolve("review").resolve(f);
            if (Files.isRegularFile(src)) Files.copy(src, rd.resolve(f), StandardCopyOption.REPLACE_EXISTING);
        }
        return out;
    }

    /** render the journal into trajectory/TRAJECTORY.md + the summary (the raw journal is megabytes) */
    @SuppressWarnings("unchecked")
    public Map<String, Object> renderTrajectory(
            final Path rd,
            final Map<String, Object> manifest
    ) throws Exception {
        final Path journal = rd.resolve("interactions.jsonl");
        final List<Map<String, Object>> recs = new ArrayList<>();
        if (Files.isRegularFile(journal))
            for (String line : Files.readAllLines(journal)) {
                if (line.isBlank()) continue;
                try { recs.add(JSON.readValue(line, Map.class)); }
                catch (Exception e) { log.debug("could not parse journal line for the trajectory render, dropping it: {}", e.toString()); }
            }
        final List<Trajectory.Turn> turns = Trajectory.turnsFromProxy(recs, backend);
        final Map<String, Object> derived = manifest.get("derived") instanceof Map<?, ?> d ? (Map<String, Object>) d : Map.of();
        final List<Map<String, Object>> dockerWindows = manifest.get("docker_windows") instanceof List<?> l ? (List<Map<String, Object>>) l : null;
        // exclude review sessions from the agent's trajectory (they are the reviewer's, not the agent's) BEFORE any analysis
        List<Trajectory.Turn> agentTurns = turns;
        if (manifest.get("review_windows") instanceof List<?> rw && !rw.isEmpty()) {
            agentTurns = new ArrayList<>();
            for (Trajectory.Turn t : turns) {
                boolean inReview = false;
                if (t.ts() != null) {
                    final OffsetDateTimeHolder ts = parseTs(t.ts());
                    for (Object w0 : rw) {
                        final List<String> w = (List<String>) w0;
                        if (!ts.v.isBefore(parseTs(w.get(0)).v) && !ts.v.isAfter(parseTs(w.get(1)).v)) { inReview = true; break; }
                    }
                }
                if (!inReview) agentTurns.add(t);
            }
        }
        // one analysis over the correct (possibly filtered) turn list - analyzing all turns first was double work
        // over a megabyte-sized journal for the only case that mattered (review windows present)
        final Map<String, Object> s = Trajectory.analyze(agentTurns, derived, dockerWindows);
        final var idx = Trajectory.objectiveIndex(s, manifest);
        s.put("harness_trajectory_pct", idx.getKey());
        s.put("harness_trajectory_penalties", idx.getValue());
        // #327: WHY a tool call failed, not just the one flat isError bit analyze() above already
        // reports via tool_profile/identical_calls_repeated - read straight from the session files
        // (see toolFailuresByCategory()'s own javadoc for why that data can't come from the proxy
        // journal turns/analyze() already work from).
        s.put("tool_failures_by_category", Trajectory.toolFailuresByCategory(rd.resolve("sessions")));
        final Path traj = rd.resolve("trajectory/TRAJECTORY.md");
        Files.createDirectories(traj.getParent());
        final Map<String, String[]> windows = new LinkedHashMap<>();
        if (manifest.get("tasks") instanceof List<?> tasks)
            for (Object t0 : tasks) {
                final Map<String, Object> t = (Map<String, Object>) t0;
                if (t.get("start_iso") != null && t.get("end_iso") != null) windows.put(String.valueOf(t.get("id")), new String[]{String.valueOf(t.get("start_iso")), String.valueOf(t.get("end_iso"))});
            }
        Files.writeString(traj, Trajectory.transcript(recs, turns, windows.isEmpty() ? null : windows));
        Files.writeString(rd.resolve("trajectory.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("schema_version", 3, "summary", s, "turns", turns)));
        return s;
    }

    record OffsetDateTimeHolder(java.time.OffsetDateTime v) {}
    static OffsetDateTimeHolder parseTs(String s) { return new OffsetDateTimeHolder(java.time.OffsetDateTime.parse(s.replace("Z", "+00:00"))); }

    /** one reviewer session; external reviewers' credentials pass through for this session only */
    ReferenceAgent.SessionResult runReviewerSession(
            Map<String, Object> cfg,
            String name,
            Path packPath,
            Path sysPath,
            String reviewer,
            boolean external,
            Path ws,
            Path rd,
            Map<String, Object> manifest,
            RecordingProxyFactory proxies,
            Path log
    ) throws Exception {
        // #90 (self/trajectory review): 0 means unlimited (the system-wide "0 = no budget"
        // convention) - was a flat, non-configurable 12000/900 with no --review-tokens flag at all
        final Map<String, Object> reviewCfg = cfg.get("review") instanceof Map<?, ?> r ? (Map<String, Object>) r : Map.of();
        final long tokens = ((Number) reviewCfg.getOrDefault("tokens", 0)).longValue();
        final String localPrefix = backend.providerKey() + "/";
        final String model = reviewer.startsWith(localPrefix) ? reviewer.substring(localPrefix.length()) : reviewer.substring(reviewer.indexOf('/') + 1);
        final RecordingProxyFactory.ProxySession proxy = external ? null
                : proxies.start(rd.resolve("interactions.jsonl"), tokens, null, (RecordingProxy.SamplerOverrides) cfg.get("_sampler_overrides"));
        final Map<String, String> extraEnv = external ? externalCredentials() : null;
        final long firstTokenTimeoutMs = cfg.get("first_token_timeout_ms") instanceof Number n ? n.longValue() : 0L;
        final int compactionTrigger = cfg.get("compaction_trigger") instanceof Number ct ? ct.intValue() : props.compactionTrigger();
        final int maxTurns = cfg.get("max_turns") instanceof Number mt ? mt.intValue() : ReferenceAgent.DEFAULT_MAX_TURNS;
        final String runId = String.valueOf(manifest.get("run_id"));
        try {
            final long wallSec = ((Number) reviewCfg.getOrDefault("wall_sec", 0)).longValue();
            final String reviewSid = UUID.nameUUIDFromBytes(("agentbench/" + runId + "/" + name).getBytes()).toString();
            final var abort = proxy == null ? (java.util.function.Consumer<String>) reason -> {} : proxy.abort();
            // found live (2026-10-20): hardcoded `false` here meant a job paused/interrupted mid-
            // review and later resumed silently started a BRAND NEW review session from scratch,
            // discarding however many hours of real investigation it had already done - see
            // RunBench.sessionWithPolicy()'s own identical fix for the full reasoning (same
            // AgentSession.exists() fallback makes `true` safe for a genuine first attempt too).
            // Also, same request: an operator's own live steering message (Intervene) now reaches a
            // review session the exact same way it already reaches a task's own main session (see
            // RunBench.buildJudgeCheckpoint()) - review never gets an LLM-driven Judge of its own,
            // only this operator channel, so the lambda is just the poll, nothing else.
            final ReferenceAgent.JudgeCheckpoint operatorChannel = (turn, trajectory) -> intervene.poll(runId, name);
            // found live (2026-10-20, the SAME resume this fix is part of): a review's own
            // instruction is a freshly-rebuilt pack (Packs.reviewPack(), not the capped single-task
            // pack a real task gets), so reconstructing a long prior history via continueSession=true
            // above and then appending that fresh instruction on top can overflow the context window
            // on the very first post-resume request - confirmed live (a 279-turn review resume died
            // instantly, rc=4/ContextWindowExceeded). compactOnLoadKeepRecentTurns (see its own
            // javadoc on ReferenceAgent.run()) shrinks the reconstructed history down first; a no-op
            // for a genuine first attempt (continueSession's own session.exists() check), same
            // reasoning as RunBench.runAgentSession()'s identical fix.
            ReferenceAgent.SessionResult res = RunBenchSupport.runBounded(wallSec, name, rd.resolve("sessions"), reviewSid, abort,
                    () -> agent.run(name, Files.readString(packPath) + "\n\n" + (name.equals("REVIEW") ? Packs.REVIEW_INSTRUCTION : Packs.TRAJ_INSTRUCTION),
                            wallSec, tokens, rd.resolve("sessions"), reviewSid, true, sysPath.toString(), ws.toString(),
                            proxy == null ? externalBase(reviewer, cfg) : proxy.base(), abort, firstTokenTimeoutMs, compactionTrigger, maxTurns, model, extraEnv,
                            operatorChannel, false, null, props.keepRecentTurns()));
            // both self-review and trajectory-review write to the SAME log path - append, or the
            // second review's line silently replaces the first's (default writeString() truncates)
            if (log != null) Files.writeString(log, "review session " + name + " rc=" + res.rc() + " turns=" + res.turns() + "\n",
                    CREATE, APPEND);
            return res;
        } finally {
            if (proxy != null) proxy.stop();
            // mirrors RunBench's own task-loop finally block: a message sent too late (or
            // mistargeted) must not leak into a later, unrelated review attempt
            intervene.clear(runId, name);
        }
    }

    /** #106/LLM-Providers: was its own copy of the provider table (duplicated across Reviews/Judge/
     *  TaskMatcher); now a direct call into the shared registry. `reviewCfg`'s own "credential_env"
     *  override was never wired to any real config path (JobCfgFactory/RunSpec never set it - only
     *  this class's own tests exercised it directly) and had no equivalent once credentials became
     *  real stored values rather than env-var names to re-read, so it is gone, not reimplemented. */
    Map<String, String> externalCredentials() {
        return providerStore.allCredentials();
    }

    /** external providers bypass the proxy (their credentials and endpoints are their own) */
    String externalBase(String reviewer, Map<String, Object> cfg) {
        // #295: a reviewer-model override with no "provider/" prefix at all (a plausible operator
        // mistake - the run's own --model flag everywhere else is a bare name) made indexOf('/')
        // return -1, and substring(0, -1) threw StringIndexOutOfBoundsException with nothing here
        // to catch it, failing review/trajectory-review's entire (optional, calibration-only) step
        // AND the whole run around it. No "/" at all is just an unrecognised provider, same as any
        // other unknown provider name - fall back to the configured endpoint instead of crashing.
        final int slash = reviewer.indexOf('/');
        final String provider = slash < 0 ? "" : reviewer.substring(0, slash);
        final var known = providerStore.byKey(provider);
        return known != null ? known.baseUrl() : String.valueOf(cfg.getOrDefault("endpoint", props.endpoint()));
    }

    @SuppressWarnings("unchecked")
    static <K, V> Map<K, V> manifestMap(final Map<String, Object> manifest, final String key) {
        if (!(manifest.get(key) instanceof Map<?, ?>)) manifest.put(key, new LinkedHashMap<K, V>());
        return (Map<K, V>) manifest.get(key);
    }

    @SuppressWarnings("unchecked")
    static <T> List<T> manifestCompute(final Map<String, Object> manifest, final String key) {
        if (!(manifest.get(key) instanceof List<?>)) manifest.put(key, new ArrayList<T>());
        return (List<T>) manifest.get(key);
    }
}
