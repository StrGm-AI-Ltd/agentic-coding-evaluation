package com.strgmai.ace.service.metrics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

import static java.lang.Math.abs;
import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.lang.Math.round;
import static java.util.Comparator.comparingDouble;

/** Port of metrics/collect.py: cost/efficiency metrics for ONE run, from the run's OWN journal.
 *  Leaderboard block: functional (primary), composite, wall, completion tokens, tokens/wall per
 *  FUNCTIONAL point - the last two only for full-denominator runs. agent_result_pct = composite x
 *  (1-wc-wt-wp-we) + wc x (100 - |review score - functional|) + wt x trajectory term + wp x
 *  parallelisation term + we x efficiency term. Steps block: definition/plan/each task (its
 *  attributed oracle checks at the final state)/integration/review/trajectory terms. */
public final class Collect {
    private Collect() {}
    static final ObjectMapper JSON = new ObjectMapper();

    public static Map<String, Object> collect(
            final Path runDir,
            final Map<String, Object> manifest
    ) throws Exception {
        final var journal = Path.of(String.valueOf(manifest.getOrDefault("interactions", runDir.resolve("interactions.jsonl").toString())));
        final Map<String, Object> jf = (Map<String, Object>) manifest.getOrDefault("journal_facts", Map.of());
        final Map<String, Object> out = new LinkedHashMap<>();
        out.put("schema_version", com.strgmai.ace.service.config.BenchProperties.RESULT_SCHEMA);
        final Map<String, Object> leaderboard = new LinkedHashMap<>();
        out.put("leaderboard", leaderboard);

        // ---- per-phase attribution by timestamp window (the journal is the ground truth) ----
        final Map<String, Object> phases = new LinkedHashMap<>();
        long totalSec = 0;
        for (Map<String, Object> ph : (List<Map<String, Object>>) manifest.getOrDefault("phases", List.of())) {
            // #250: found live - String.valueOf(null) returns the literal string "null", not a real
            // null, so a resumed phase (R18: skipped this attempt, never recorded a real start/end
            // timestamp) sailed straight past JournalFacts.facts()'s "sinceIso == null" guard and
            // crashed OffsetDateTime.parse("null") AFTER oracle.json had already scored successfully
            // - the run's real result was silently thrown away behind a "failed" status.
            final String a = Objects.toString(ph.get("start_iso"), null), b = Objects.toString(ph.get("end_iso"), null);
            final Map<String, Object> f = com.strgmai.ace.service.runner.JournalFacts.facts(journal.toString(), a, b, null, null, null);
            final long sec = ph.get("seconds") instanceof Number n ? round(n.doubleValue()) : 0;
            totalSec += sec;
            phases.put(String.valueOf(ph.get("id")), Map.of("seconds", sec, "requests", f.get("requests"),
                    "completion_tokens", f.get("completion_tokens"), "over_budget", Boolean.TRUE.equals(ph.get("over_budget"))));
        }
        out.put("phases", phases);
        // manifest.phases only ever holds p0_definition/p1_plan - EVERY task's actual execution
        // time (sequential tasks, INTEGRATION, parallel waves) lives in manifest.tasks/
        // manifest.waves instead, which this never read: every orchestrated run's reported wall
        // time was 0. A wave-task entry in manifest.tasks (tagged "parallel_wave") is skipped here
        // and counted via its wave's own wall-clock "seconds" below instead - its constituent
        // tasks run concurrently, so summing their individual durations would double-count real time.
        for (Map<String, Object> t : (List<Map<String, Object>>) manifest.getOrDefault("tasks", List.of()))
            if (!t.containsKey("parallel_wave"))
                totalSec += t.get("seconds") instanceof Number n ? round(n.doubleValue()) : 0;
        for (Map<String, Object> w : (List<Map<String, Object>>) manifest.getOrDefault("waves", List.of()))
            totalSec += w.get("seconds") instanceof Number n ? round(n.doubleValue()) : 0;
        leaderboard.put("total_wall_sec", totalSec);
        leaderboard.put("completion_tokens", jf.get("completion_tokens"));
        leaderboard.put("avg_latency_sec", jf.get("avg_latency_sec"));
        leaderboard.put("avg_first_byte_ms", jf.get("avg_first_byte_ms"));

        // oracle.json powers the scores
        final JsonNode o = JSON.readTree(runDir.resolve("oracle.json").toFile());
        final Double functional = o.path("functional_score_pct").isNumber() ? o.path("functional_score_pct").asDouble() : null;
        final Double composite = o.path("weighted_score_pct").isNumber() ? o.path("weighted_score_pct").asDouble() : null;
        final Double partial = o.path("partial_score_pct").isNumber() ? o.path("partial_score_pct").asDouble() : null;
        leaderboard.put("functional_score_pct", functional);
        leaderboard.put("weighted_score_pct", composite);
        leaderboard.put("partial_score_pct", partial);
        final int fGot = o.path("functional_points_got").asInt(0);
        if (fGot > 0 && totalSec > 0) {   // tokens per FUNCTIONAL point - only for full-denominator runs
            leaderboard.put("wall_sec_per_functional_point", round1(totalSec / (double) fGot));
            leaderboard.put("completion_tokens_per_functional_point", round1(((Number) jf.getOrDefault("completion_tokens", 0)).longValue() / (double) fGot));
        }
        final Double efficiencyPct = efficiencyPct(manifest, totalSec);
        if (efficiencyPct != null) leaderboard.put("efficiency_pct", efficiencyPct);

        // #337: a visible effort signal at the run level - how many distinct tasks needed more than
        // one attempt, and how many of those were rescued mid-session, so a run that one-shot every
        // task and one that needed costly retries/rescues don't report identically here either.
        final Map<String, Object> effort = taskEffortCounts(runDir);
        leaderboard.put("tasks_with_retries", effort.get("tasks_with_retries"));
        leaderboard.put("tasks_rescued", effort.get("tasks_rescued"));

        // #353: compaction exists to keep decode speed up by keeping context size down - found
        // live on T7 (#351) that it can do the opposite (51 compactions ate ~half its 9h wall
        // budget on cold re-prefills). compactionOverhead() turns that from something only found
        // by hand into a real, visible figure; the full per-event timeline (not just the total)
        // is what RunDetailView's own chart plots.
        final Map<String, Object> compaction = compactionOverhead(runDir);
        leaderboard.put("compaction_overhead_sec", compaction.get("total_sec"));
        out.put("compaction_overhead", compaction);

        // ---- agent_result_pct: the composite blended with the calibration terms ----
        final Map<String, Object> review = (Map<String, Object>) manifest.getOrDefault("review_config", Map.of());
        final Map<String, Object> traj = (Map<String, Object>) manifest.getOrDefault("trajectory_review_config", Map.of());
        final Map<String, Object> par = (Map<String, Object>) manifest.getOrDefault("parallel_plan_config", Map.of());
        // efficiency is NOT like the three terms above: those are optional FEATURES an operator opts
        // into per run (self-review, trajectory-review, the parallelisation step), each already
        // defaulting to a 0.1 weight even when unused (missing -> term scores 0, still docking the
        // blend by that weight). Efficiency is measurable on EVERY run, with no opt-in mechanism to
        // gate it - defaulting it to 0.1 the same way would silently change agent_result_pct for
        // every run ever computed, existing tests included. It defaults to 0: purely opt-in via
        // --efficiency-weight, so nothing changes unless an operator explicitly asks for it.
        final Map<String, Object> eff = (Map<String, Object>) manifest.getOrDefault("efficiency_config", Map.of());
        final double wc = num(review.getOrDefault("weight", 0.1)), wt = num(traj.getOrDefault("weight", 0.1)), wp = num(par.getOrDefault("weight", 0.1)),
                we = num(eff.getOrDefault("weight", 0.0));
        final Map<String, Object> sr = (Map<String, Object>) manifest.getOrDefault("self_review", Map.of());
        final Map<String, Object> tr = (Map<String, Object>) manifest.getOrDefault("trajectory_review", Map.of());
        final Map<String, Object> pp = (Map<String, Object>) manifest.getOrDefault("parallel_plan", Map.of());
        if (sr.get("score") instanceof Number s) {
            // LinkedHashMap: calibration_gap may legitimately be null (functional pct absent), and Map.of would NPE
            final Map<String, Object> e = new LinkedHashMap<>();
            e.put("score", s.doubleValue());
            e.put("calibration_gap", functional == null ? null : round1(abs(s.doubleValue() - functional)));
            leaderboard.put("self_review", e);
        }
        if (tr.get("score") instanceof Number s) {
            // instanceof guard (not a bare cast): a non-Map trajectory_review degrades gracefully;
            // LinkedHashMap because the calibration_gap may be null, which Map.of would reject
            final boolean hasObj = manifest.get("trajectory_review") instanceof Map<?, ?> tm && tm.get("objective_index_pct") instanceof Number oi;
            final Map<String, Object> e = new LinkedHashMap<>();
            e.put("score", s.doubleValue());
            e.put("calibration_gap", hasObj ? round1(abs(s.doubleValue() - ((Number) ((Map<?, ?>) manifest.get("trajectory_review")).get("objective_index_pct")).doubleValue())) : null);
            leaderboard.put("trajectory_review", e);
        }
        if (pp.get("evaluation") instanceof Map<?, ?> ev) leaderboard.put("parallel_plan", Map.of("term", parallelTerm(manifest)));
        if (composite != null) {
            final double base = composite * (1 - wc - wt - wp - we);
            double codeTerm = sr.get("score") instanceof Number s && functional != null
                    ? wc * (100 - abs(s.doubleValue() - functional)) : 0;   // a missing/unparseable review scores 0 at full weight
            // "direct": the reviewer's own score IS the term (judged as a quality signal on its own
            // terms). "calibration" (default): rewarded for AGREEING with the harness's own objective
            // trajectory index, not for the raw score - guard with instanceof (a raw cast would CCE
            // on a non-Map, NPE on a missing key) before fetching
            final boolean trajDirect = "direct".equals(traj.get("use"));
            double trajTerm = 0;
            if (tr.get("score") instanceof Number s) {
                if (trajDirect) trajTerm = wt * s.doubleValue();
                else if (tr.get("objective_index_pct") instanceof Number oi) trajTerm = wt * (100 - abs(s.doubleValue() - oi.doubleValue()));
            }
            final double parTerm = wp * parallelTerm(manifest);
            final double effTerm = we * (efficiencyPct == null ? 0 : efficiencyPct);   // no budget_sec to compare against -> 0, same convention as the other terms above
            leaderboard.put("agent_result_pct", round1(base + codeTerm + trajTerm + parTerm + effTerm));
            leaderboard.put("agent_result_terms", Map.of("base", round1(base), "code", round1(codeTerm), "trajectory", round1(trajTerm), "parallel", round1(parTerm), "efficiency", round1(effTerm)));
        }
        out.put("steps", steps(manifest, o));
        // how prefill/decode speed depends on context size, bucketed by JournalFacts over the whole
        // run - a chart data blob, not a leaderboard scalar, so it lives alongside "steps"
        out.put("speed_by_context", jf.getOrDefault("speed_by_context", List.of()));
        // #472/#475/#501 follow-up: RunDetailView's own "Plan tasks" table
        out.put("per_task", perTask(runDir, journal, (List<Map<String, Object>>) manifest.getOrDefault("tasks", List.of())));
        return out;
    }

    /** #472/#475/#501 follow-up: the finished-run "Plan tasks" table's own per-task rows
     *  (RunDetailView.perTaskRows()). A task that ran within THIS invocation has everything on its
     *  own manifest.tasks[] entry directly - used as-is, the authoritative, directly-observed
     *  figures. A task resumed past on a later attempt (RunBench finds its phase/&lt;id&gt; tag
     *  already committed and skips re-running it - see BenchController.taskStatsForRun()'s own
     *  javadoc) gets a bare {id, rc, resumed} entry instead, missing reported/requests/seconds/
     *  start_iso/end_iso entirely - #501, found live: on a once-resumed run (l2-gran-fine-4) that
     *  left MOST of its own Plan tasks grid blank, not just a task or two. Falls back to that
     *  task_id's own LATEST entry in task_attempts.jsonl (reported_status/seconds/attempt_started/
     *  attempt_ended/done_verified - written for every attempt regardless of which invocation ran
     *  it, unlike the manifest's own per-invocation snapshot) for everything that entry carries;
     *  done_verified was found live to NOT be one of them (RunBench.logTaskAttempt() never wrote
     *  it) - fixed there alongside this, so only a run resumed before that fix still shows "–" for
     *  it, same graceful fallback as every other genuinely-missing field.
     *  completion_tokens/max_prompt (never on either source directly) are read from the journal's
     *  own per-task time window - the same windowed mechanism this class already uses for phases
     *  above - using whichever window (manifest's or the attempt's own) was actually found.
     *  files_changed comes from a real `git diff --name-only` against the task's own phase/&lt;id&gt;
     *  tag, run against a throwaway clone of runDir/workspace.bundle (bundleWorkspace() already
     *  writes this durable git-bundle copy of the FULL run history, tags included, into the results
     *  directory itself - no dependency on the live workspace, which may be long gone by the time
     *  this runs again for an older run). Absent (not zero) when the bundle doesn't exist (a run
     *  from before #306) or the clone/diff itself fails - never a false "0 files changed". */
    static Map<String, Object> perTask(
            final Path runDir,
            final Path journal,
            final List<Map<String, Object>> tasks
    ) {
        final Map<String, Map<String, Object>> latestAttempt = latestTaskAttempts(runDir);
        final Path filesChangedRepo = cloneBundleForDiffing(runDir);
        try {
            final Map<String, Object> out = new LinkedHashMap<>();
            for (final Map<String, Object> t : tasks) {
                final String id = String.valueOf(t.get("id"));
                final Map<String, Object> attempt = latestAttempt.get(id);
                final String startIso = t.get("start_iso") != null ? Objects.toString(t.get("start_iso"))
                        : attempt == null ? null : Objects.toString(attempt.get("attempt_started"), null);
                final String endIso = t.get("end_iso") != null ? Objects.toString(t.get("end_iso"))
                        : attempt == null ? null : Objects.toString(attempt.get("attempt_ended"), null);

                final Map<String, Object> row = new LinkedHashMap<>();
                row.put("reported", t.get("reported") != null ? t.get("reported") : attempt == null ? null : attempt.get("reported_status"));
                row.put("done_verified", t.get("done_verified") != null ? t.get("done_verified") : attempt == null ? null : attempt.get("done_verified"));
                row.put("task_wall_sec", t.get("seconds") != null ? t.get("seconds") : attempt == null ? null : attempt.get("seconds"));
                row.put("over_budget", Integer.valueOf(124).equals(t.get("rc")));
                if (t.get("requests") != null) row.put("requests", t.get("requests"));
                if (startIso != null && endIso != null) {
                    final Map<String, Object> f = com.strgmai.ace.service.runner.JournalFacts.facts(journal.toString(), startIso, endIso, null, null, null);
                    row.putIfAbsent("requests", f.get("requests"));
                    row.put("completion_tokens", f.get("completion_tokens"));
                    if (f.containsKey("max_prompt_tokens")) row.put("max_prompt", f.get("max_prompt_tokens"));
                }
                if (filesChangedRepo != null) {
                    final Integer filesChanged = filesChanged(filesChangedRepo, id);
                    if (filesChanged != null) row.put("files_changed", filesChanged);
                }
                out.put(id, row);
            }
            return out;
        } finally {
            if (filesChangedRepo != null) deleteRecursively(filesChangedRepo.getParent());
        }
    }

    /** task_attempts.jsonl grouped by task_id, keeping only each id's LATEST (last-written, file is
     *  append-only chronological) entry - the real outcome of whichever attempt actually finished
     *  this task, whether that happened in this invocation or an earlier one this run was resumed
     *  from. Empty on any read failure, same best-effort convention as taskEffortCounts() above. */
    private static Map<String, Map<String, Object>> latestTaskAttempts(final Path runDir) {
        final Map<String, Map<String, Object>> latest = new LinkedHashMap<>();
        final Path file = runDir.resolve("task_attempts.jsonl");
        if (!Files.isRegularFile(file)) return latest;
        try {
            for (final String line : Files.readAllLines(file)) {
                if (line.isBlank()) continue;
                final Map<String, Object> entry = JSON.readValue(line, Map.class);
                if (entry.get("task_id") != null) latest.put(String.valueOf(entry.get("task_id")), entry);
            }
        } catch (final Exception e) { /* best effort - a task_attempts-dependent fallback simply has nothing to fall back to */ }
        return latest;
    }

    /** A plain (non-bare) clone of runDir/workspace.bundle, so every phase/* tag (and the ordinary
     *  git plumbing filesChanged() below needs - tagExists()'s own .git-subdirectory check among
     *  them) is available with no dependency on the run's live workspace. null when the bundle
     *  doesn't exist (a run from before #306 started writing it) or the clone itself fails - the
     *  caller's own files_changed then stays absent, never a false zero. Caller must delete the
     *  returned path's PARENT once done (the clone lives in parent/repo/). */
    private static Path cloneBundleForDiffing(final Path runDir) {
        final Path bundle = runDir.resolve("workspace.bundle");
        if (!Files.isRegularFile(bundle)) return null;
        try {
            final Path parent = Files.createTempDirectory("ace-per-task-files-changed-");
            com.strgmai.ace.service.runner.RunBenchSupport.gitOut(parent, "clone", "--quiet", bundle.toString(), "repo");
            return parent.resolve("repo");
        } catch (final Exception e) {
            return null;
        }
    }

    /** The task's own net file count - `git diff --name-only` between the nearest ancestor phase/*
     *  tag and the task's own phase/&lt;id&gt; tag, same before/after boundary convention
     *  BenchController.diffAgainstTagForRun() already uses for the Changes tab, with the same
     *  vendored-path exclusions (diffArgs()'s own reasoning: a vendored toolchain/build dir would
     *  otherwise dwarf the agent's own real file count). null (not zero) when the task's own tag
     *  doesn't exist in this bundle, or anything about the diff itself fails. */
    private static Integer filesChanged(final Path repo, final String taskId) {
        final String tag = "phase/" + taskId;
        try {
            if (!com.strgmai.ace.service.runner.RunBenchSupport.tagExists(repo, tag)) return null;
            final String after = com.strgmai.ace.service.runner.RunBenchSupport.gitOut(repo, "rev-parse", tag);
            final String before = com.strgmai.ace.service.runner.RunBenchSupport.nearestPhaseTagSha(repo, tag + "^");
            final var args = new ArrayList<String>(List.of("diff", "--name-only", before, after, "--", "."));
            for (final String vendored : com.strgmai.ace.service.runner.RunBenchSupport.VENDORED_PATHS) args.add(":!" + vendored + "**");
            final String diffOut = com.strgmai.ace.service.runner.RunBenchSupport.gitOut(repo, args.toArray(new String[0]));
            return diffOut.isBlank() ? 0 : (int) diffOut.lines().count();
        } catch (final Exception e) {
            return null;
        }
    }

    private static void deleteRecursively(final Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.delete(p); } catch (final Exception ignored) { /* best-effort cleanup of a scratch temp dir */ }
            });
        } catch (final Exception ignored) { /* best-effort cleanup of a scratch temp dir */ }
    }

    /** #337: groups runDir/task_attempts.jsonl by task_id - tasks_with_retries counts task ids with
     *  more than one logged attempt, tasks_rescued counts task ids where any attempt's
     *  rescue_succeeded is true (see RunBench.logTaskAttempt()). Missing/unreadable file reads as
     *  all-zero (a run too old to have the file, or one with no retries/rescues at all look the
     *  same here - both correctly report "no extra effort"). */
    static Map<String, Object> taskEffortCounts(final Path runDir) {
        final Path file = runDir.resolve("task_attempts.jsonl");
        if (!Files.isRegularFile(file)) return Map.of("tasks_with_retries", 0, "tasks_rescued", 0);
        try {
            final Map<String, List<JsonNode>> byTask = new LinkedHashMap<>();
            for (final String line : Files.readAllLines(file)) {
                if (line.isBlank()) continue;
                final JsonNode e = JSON.readTree(line);
                byTask.computeIfAbsent(e.path("task_id").asText(""), k -> new ArrayList<>()).add(e);
            }
            final long withRetries = byTask.values().stream()
                    .filter(l -> l.size() > 1)
                    .count();
            final long rescued = byTask.values().stream()
                    .filter(l -> l.stream()
                            .anyMatch(e -> e.path("rescue_succeeded").asBoolean(false)))
                    .count();
            return Map.of("tasks_with_retries", (int) withRetries, "tasks_rescued", (int) rescued);
        } catch (Exception e) { return Map.of("tasks_with_retries", 0, "tasks_rescued", 0); }
    }

    /** #353: per-task, per-run compaction overhead - the EXCESS wall-clock time a compaction's own
     *  cold re-prefill cost, beyond what a normal (non-post-compaction) turn in the SAME session
     *  took. Found live on T7 (#351): 51 compactions ate ~half its 9h wall budget. Computed
     *  directly from each task's own session file (compaction markers + per-message timestamps
     *  AgentSession already records) - no new instrumentation needed. A task's own session file is
     *  found by its JSONL header's "label" field (written once, on the task's first - non-continued
     *  - session; a later wrap-up/rescue continuation reuses the SAME file via continueSession=true
     *  and never rewrites the header), not by recomputing RunBench's own session-id UUID scheme
     *  from a different package. Best-effort: a missing/unreadable/malformed session reads as zero
     *  overhead for that task, never throws - same convention as taskEffortCounts() above.
     *
     *  "overhead" per compaction = max(0, the very next assistant turn's own wall-clock gap - the
     *  session's own baseline gap, i.e. the median gap of every OTHER (non-post-compaction) turn in
     *  the same session). Only a session with at least one "normal" gap to compare against counts -
     *  one compacting on literally every turn has no baseline of its own and reads as zero overhead,
     *  not a crash. The `timeline` series (every task's compaction events, pooled and sorted by
     *  absolute timestamp, with a running cumulative sum) is what RunDetailView's own chart plots -
     *  see its addCompactionOverheadChart(). */
    static Map<String, Object> compactionOverhead(final Path runDir) {
        final Map<String, Object> empty = Map.of("total_sec", 0.0, "tasks", Map.of(), "timeline", List.of());
        final Path dir = runDir.resolve("sessions");
        if (!Files.isDirectory(dir)) return empty;
        try {
            final Map<String, double[]> taskAcc = new LinkedHashMap<>();   // label -> [overheadSec, events], summed across every file sharing that label
            final List<double[]> events = new ArrayList<>();   // [epochMillis, overheadSec]
            double total = 0.0;
            try (var stream = Files.list(dir)) {
                for (final Path f : stream.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList()) {
                    final List<JsonNode> lines = new ArrayList<>();
                    for (final String line : Files.readAllLines(f)) {
                        if (line.isBlank()) continue;
                        try { lines.add(JSON.readTree(line)); } catch (Exception ignore) { /* one bad line must not sink the whole file */ }
                    }
                    if (lines.isEmpty()) continue;
                    final String label = lines.get(0).path("label").asText(null);
                    if (label == null) continue;
                    final List<Long> turnMs = new ArrayList<>();            // epoch millis, one per assistant turn, in file order
                    final Set<Integer> compactedBeforeTurn = new HashSet<>();   // turnMs indices a compaction immediately preceded
                    boolean pendingCompaction = false;
                    for (final JsonNode e : lines) {
                        final String type = e.path("type").asText("");
                        if ("compaction".equals(type)) { pendingCompaction = true; continue; }
                        if (!"message".equals(type) || !"assistant".equals(e.path("message").path("role").asText(""))) continue;
                        if (pendingCompaction) compactedBeforeTurn.add(turnMs.size());
                        turnMs.add(Instant.parse(e.path("ts").asText()).toEpochMilli());
                        pendingCompaction = false;
                    }
                    if (turnMs.size() < 2) continue;
                    // gaps.get(i) is the wall-clock time between turn i and turn i+1; a compaction
                    // "before turn i+1" means gaps.get(i) is the post-compaction one
                    final List<Double> gaps = new ArrayList<>();
                    final Set<Integer> postCompactionGapIdx = new HashSet<>();
                    for (int i = 1; i < turnMs.size(); i++) {
                        gaps.add((turnMs.get(i) - turnMs.get(i - 1)) / 1000.0);
                        if (compactedBeforeTurn.contains(i)) postCompactionGapIdx.add(i - 1);
                    }
                    final List<Double> normalGaps = new ArrayList<>();
                    for (int i = 0; i < gaps.size(); i++) if (!postCompactionGapIdx.contains(i)) normalGaps.add(gaps.get(i));
                    if (normalGaps.isEmpty()) continue;   // nothing to compare the post-compaction gaps against
                    Collections.sort(normalGaps);
                    final double baseline = normalGaps.get(normalGaps.size() / 2);   // median
                    double taskTotal = 0.0; int taskEvents = 0;
                    for (final int gi : postCompactionGapIdx) {
                        final double overhead = gaps.get(gi) - baseline;
                        if (overhead <= 0) continue;
                        taskTotal += overhead;
                        taskEvents++;
                        events.add(new double[]{turnMs.get(gi + 1), overhead});
                    }
                    if (taskEvents > 0) {
                        final double[] acc = taskAcc.computeIfAbsent(label, k -> new double[2]);
                        acc[0] += taskTotal;
                        acc[1] += taskEvents;
                        total += taskTotal;
                    }
                }
            }
            if (events.isEmpty()) return empty;
            events.sort(comparingDouble(ev -> ev[0]));
            final long startMs = (long) events.get(0)[0];
            final List<Map<String, Object>> timeline = new ArrayList<>();
            double cumulative = 0.0;
            for (final double[] ev : events) {
                cumulative += ev[1];
                timeline.add(Map.of("elapsed_sec", round((ev[0] - startMs) / 1000.0), "cumulative_sec", round1(cumulative)));
            }
            final Map<String, Object> tasks = new LinkedHashMap<>();
            taskAcc.forEach((label, acc) -> tasks.put(label, Map.of("overhead_sec", round1(acc[0]), "events", (int) acc[1])));
            return Map.of("total_sec", round1(total), "tasks", tasks, "timeline", timeline);
        } catch (Exception e) { return empty; }
    }

    /** How much of the rung's own declared wall-clock budget (ladder.json's budget_sec - the SAME
     *  figure already shown to operators as a rung's "budget" on the New Job form) was left unused:
     *  100 when the run finished instantly, 0 at or over budget. null when the rung declares no
     *  budget_sec at all (nothing to compare against) - the efficiency term then contributes 0, the
     *  same convention as every other optional term above when its mechanism never ran. */
    static Double efficiencyPct(final Map<String, Object> manifest, final long totalSec) {
        final int budgetSec = budgetSecFor(String.valueOf(manifest.get("task")));
        if (budgetSec <= 0) return null;
        return round1(100 * max(0, min(1, 1 - totalSec / (double) budgetSec)));
    }

    private static int budgetSecFor(final String task) {
        try (InputStream in = Collect.class.getResourceAsStream("/tasks/ladder.json")) {
            return in == null ? 0 : JSON.readTree(in).path(task).path("budget_sec").asInt(0);
        } catch (Exception e) {
            return 0;
        }
    }

    /** the parallelisation term: 0.3 x validity + 0.3 x parallelism captured + 0.4 x (1 - friction) */
    static double parallelTerm(final Map<String, Object> manifest) {
        final Map<String, Object> pp = (Map<String, Object>) manifest.get("parallel_plan");
        if (pp == null) return 0;
        final Map<String, Object> ev = (Map<String, Object>) pp.get("evaluation");
        if (ev == null || !Boolean.TRUE.equals(ev.get("valid"))) return 0;
        final double parallelism = num(ev.get("parallelism_pct"));
        final List<Map<String, Object>> waves = (List<Map<String, Object>>) manifest.getOrDefault("waves", List.of());
        final double fixTokens = waves.stream()
                .mapToDouble(w -> num(w.get("fix_tokens")))
                .sum();
        final double allTokens = ((List<?>) manifest.getOrDefault("tasks", List.of())).stream()
                .mapToDouble(t -> num(((Map<String, Object>) t).get("token_budget")))
                .sum();
        final double friction = 0.4 * (allTokens > 0 ? fixTokens / allTokens : 0);
        // closed form of 0.3 x validity(=100, guaranteed by the valid check above) + 0.3 x parallelism + 0.4 x (100 x (1-friction))
        return 30 + 0.3 * parallelism + 0.4 * (100 * (1 - friction));
    }

    /** per-step scores: definition/plan from their oracle checks, each task from its attributed
     *  `checks` at the final state, INTEGRATION = the unclaimed implementation checks */
    static Map<String, Object> steps(final Map<String, Object> manifest, final JsonNode oracle) {
        final Map<String, Object> steps = new LinkedHashMap<>();
        final Map<String, Double> byCheck = new LinkedHashMap<>();
        for (JsonNode r : oracle.path("results"))
            if (r.path("status").asText("").equals("PASS")) byCheck.put(r.path("id").asText(), 1.0);
            else byCheck.put(r.path("id").asText(), 0.0);
        for (Map<String, Object> ph : (List<Map<String, Object>>) manifest.getOrDefault("phases", List.of())) {
            final String id = String.valueOf(ph.get("id"));
            if (id.startsWith("p0")) steps.put("definition", scoreOf(byCheck, List.of("P1")) ? 100.0 : 0.0);
            if (id.startsWith("p1")) steps.put("plan", scoreOf(byCheck, List.of("P2")) ? 100.0 : 0.0);
        }
        final Set<String> claimed = new LinkedHashSet<>();
        List<Map<String, Object>> planTasks = manifest.get("plan") instanceof Map<?, ?> pl && pl.get("tasks") instanceof List<?> tl
                ? (List<Map<String, Object>>) tl : List.of();
        for (Map<String, Object> t : planTasks) {
            final List<String> checks = (List<String>) t.get("checks");
            if (checks == null || checks.isEmpty()) continue;
            claimed.addAll(checks);
            steps.put(String.valueOf(t.get("id")), Map.of("score_pct", round1(100.0 * checks.stream()
                    .filter(c -> byCheck.getOrDefault(c, 0.0) > 0)
                    .count() / checks.size()),
                    "points", List.of(checks.stream()
                            .filter(c -> byCheck.getOrDefault(c, 0.0) > 0)
                            .count(), checks.size())));
        }
        final List<String> rest = byCheck.keySet().stream()
                .filter(c -> c.matches("[SBM].*") && !claimed.contains(c))
                .toList();
        if (!rest.isEmpty()) steps.put("INTEGRATION", Map.of("score_pct", round1(100.0 * rest.stream()
                .filter(c -> byCheck.get(c) > 0)
                .count() / rest.size()),
                "points", List.of(rest.stream()
                        .filter(c -> byCheck.get(c) > 0)
                        .count(), rest.size())));
        return steps;
    }

    static boolean scoreOf(final Map<String, Double> byCheck, final List<String> ids) {
        return ids.stream()
                .allMatch(c -> byCheck.getOrDefault(c, 0.0) > 0);
    }

    static double num(Object o) { return o instanceof Number n ? n.doubleValue() : 0; }
    static double round1(double x) { return java.math.BigDecimal.valueOf(x).setScale(1, java.math.RoundingMode.HALF_EVEN).doubleValue(); }
}
