package com.strgmai.ace.service.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.strgmai.ace.service.config.BenchProperties;
import com.strgmai.ace.service.config.JsonColumns;
import com.strgmai.ace.service.jooq.tables.records.ExperimentsRecord;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.time.ZoneId;
import java.util.*;

import static com.strgmai.ace.service.jooq.Tables.EXPERIMENTS;
import static com.strgmai.ace.service.jooq.Tables.JOBS;
import static com.strgmai.ace.service.jooq.Tables.RUNS;
import static java.lang.Double.parseDouble;
import static java.lang.Integer.parseInt;
import static java.time.Instant.now;
import static java.util.UUID.randomUUID;

/** Port of service/experiments.py: arm -> argv construction for the batch experiment templates.
 *  The model_ab run ids carry the arm suffix — the fix from the Python review: two models whose
 *  names share their first 10 alphanumerics must not mint colliding run ids. */
@Service
public class ExperimentsService {
    private static final Logger log = LoggerFactory.getLogger(ExperimentsService.class);
    public static final String RUNG = "L3p_point_in_time";
    /** leaderboard fields compared alongside functional score, so an A/B experiment's comparison
     *  says whether one arm is faster, not just whether it scores differently (issue: model_ab's
     *  compare() previously only looked at functional score). */
    static final List<String> SPEED_METRICS = List.of(
            "avg_latency_sec", "avg_first_byte_ms", "total_wall_sec", "wall_sec_per_functional_point");

    private final DSLContext dsl;
    private final JobQueue queue;
    private final BenchProperties props;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final com.strgmai.ace.service.runner.ContextProbe probe;
    private final com.strgmai.ace.service.metrics.StatsService stats = new com.strgmai.ace.service.metrics.StatsService();
    // #83: was `new ObjectMapper()` per call (functional(), leaderboardValues(), fromJson(), toJson())
    // instead of one reused instance, inconsistent with ImporterService/JobQueue in the same package -
    // Jackson's own docs recommend treating ObjectMapper as a reusable, thread-safe singleton.
    private final ObjectMapper json = new ObjectMapper();

    public ExperimentsService(
            DSLContext dsl,
            JobQueue queue,
            BenchProperties props,
            org.springframework.transaction.support.TransactionTemplate tx,
            com.strgmai.ace.service.runner.ContextProbe probe
    ) {
        this.dsl = dsl; this.queue = queue; this.props = props; this.tx = tx; this.probe = probe;
    }

    public static String shortName(String model) {
        final var b = new StringBuilder();
        for (char c : model.toCharArray()) if (Character.isLetterOrDigit(c)) b.append(c);
        return b.length() > 10 ? b.substring(0, 10).toString() : b.toString();
    }

    public static String defaultTag() {   // SECOND resolution (the Python review fix): two experiments in one minute must not collide
        return DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault()).format(now());
    }

    public record ArmSpec(String arm, int repeat, RunSpec spec) {}

    /** #79: the per-run params shared identically by every plan() template, resolved once instead
     *  of the same ~14-line block copy-pasted into all three switch cases below. */
    private record CommonParams(
            Integer firstTokenTimeout,
            Integer compactionTrigger,
            Integer reviewWallSec,
            String reviewerModel,
            boolean noProbe,
            boolean blind,
            String trajReviewerModel,
            Double reviewWeight,
            Double trajectoryWeight,
            String trajectoryUse,
            Double temperature,
            Double topP,
            Integer topK,
            Double repetitionPenalty,
            Integer maxTokens,
            String reasoningEffort,
            Integer parallelPlanWall,
            Integer handoffWall,
            Integer wrapupWall,
            Integer maxTurns,
            Integer reviewTokens,
            Integer fixWall,
            Integer fixTokens,
            Integer parallelPlanTokens,
            Integer handoffTokens,
            Integer wrapupTokens,
            Double parallelWeight,
            Double efficiencyWeight,
            boolean judgeEnabled,
            Integer judgeEveryNTurns,
            String judgeModel,
            Integer judgeWallSec,
            Integer judgeTokens,
            boolean budgetRescueEnabled,
            Integer rescueWallSec,
            Integer rescueTokens,
            Integer rescueKeepRecentTurns
    ) {}

    private CommonParams resolveCommon(final Map<String, Object> params) {
        final String reviewerModel = str(params.get("reviewer_model"));
        return new CommonParams(
                firstTokenTimeout(params), compactionTrigger(params), reviewWallSec(params),
                reviewerModel, noContextProbe(params), reviewBlind(params), trajectoryReviewerModel(params, reviewerModel),
                reviewWeight(params), trajectoryWeight(params), trajectoryUse(params),
                temperature(params), topP(params), topK(params), repetitionPenalty(params),
                maxTokens(params), reasoningEffort(params),
                parallelPlanWall(params), handoffWall(params), wrapupWall(params), maxTurns(params),
                reviewTokens(params), fixWall(params), fixTokens(params),
                parallelPlanTokens(params), handoffTokens(params), wrapupTokens(params),
                parallelWeight(params), efficiencyWeight(params),
                judgeEnabled(params), judgeEveryNTurns(params), judgeModel(params), judgeWallSec(params), judgeTokens(params),
                budgetRescueEnabled(params), rescueWallSec(params), rescueTokens(params), rescueKeepRecentTurns(params));
    }

    public List<ArmSpec> plan(String template, Map<String, Object> params, final int k) {
        final String tag = defaultTag();
        final String task = task(params);
        final List<ArmSpec> specs = new ArrayList<>();
        switch (template) {
            case "harness_effect" -> {
                final String model = str(params.get("model"));
                // 0 means unlimited (the system-wide "0 = no budget" convention)
                final int wall = num(params.getOrDefault("task_wall", 0)), tokens = params.get("task_tokens") == null || "auto".equals(str(params.get("task_tokens"))) ? 0 : num(params.get("task_tokens"));
                final List<String> arms = params.get("arms") instanceof List<?> l ? (List<String>) l : List.of("orch", "mono");
                int n = taskCount(params);   // the monolithic impl budget = N x task budget from the reference plan (matched, P-1)
                final String parallel = params.get("parallel") == null ? "3" : str(params.get("parallel"));
                final Integer window = contextWindow(params, model);
                final var cp = resolveCommon(params);
                // opt-in, unlike model_ab: harness_effect's own comparison is functional score, so a
                // reviewer isn't forced on every arm - only when the form actually named one
                final boolean review = cp.reviewerModel() != null;
                for (int i = 1; i <= k; i++)
                    for (String arm : arms)
                        specs.add(new ArmSpec(arm, i, RunSpec.builder()
                                .task(task).model(model).mode("orchestrated".equals(armMode(arm)) ? "orchestrated" : "monolithic")
                                .planSource("reference").taskWall(wall).taskTokens(tokens)
                                // implWall/implTokens are validated as genuine capacities (RunSpec.positive()),
                                // not 0-means-unlimited budgets - wall/tokens==0 (the new "unlimited" default)
                                // must not multiply through into a rejected literal 0
                                .implWall(arm.contains("mono") && wall > 0 ? wall * n : null)
                                .implTokens(arm.contains("mono") && tokens > 0 ? tokens * n : null)
                                .parallel("par".equals(arm) ? parallel : null).systemRules("mono+rules".equals(arm))
                                .selfReview(review).trajectoryReview(review).reviewerModel(cp.reviewerModel())
                                .noContextProbe(cp.noProbe())
                                .contextWindow(window).firstTokenTimeout(cp.firstTokenTimeout()).compactionTrigger(cp.compactionTrigger()).reviewWallSec(cp.reviewWallSec()).reviewTokens(cp.reviewTokens())
                                .reviewBlind(cp.blind()).trajectoryReviewerModel(cp.trajReviewerModel()).reviewWeight(cp.reviewWeight()).trajectoryWeight(cp.trajectoryWeight())
                                .trajectoryUse(cp.trajectoryUse())
                                .runId("he-" + tag + "-" + shortName(model) + "-" + arm.replace("+", "") + "-r" + i)
                                .temperature(cp.temperature()).topP(cp.topP()).topK(cp.topK()).repetitionPenalty(cp.repetitionPenalty()).maxTokens(cp.maxTokens()).reasoningEffort(cp.reasoningEffort())
                                .parallelPlanWall(cp.parallelPlanWall()).handoffWall(cp.handoffWall()).wrapupWall(cp.wrapupWall())
                                .maxTurns(cp.maxTurns()).fixWall(cp.fixWall()).fixTokens(cp.fixTokens())
                            .parallelPlanTokens(cp.parallelPlanTokens()).handoffTokens(cp.handoffTokens()).wrapupTokens(cp.wrapupTokens()).parallelWeight(cp.parallelWeight()).efficiencyWeight(cp.efficiencyWeight()).judgeEnabled(cp.judgeEnabled()).judgeEveryNTurns(cp.judgeEveryNTurns()).judgeModel(cp.judgeModel()).judgeWallSec(cp.judgeWallSec()).judgeTokens(cp.judgeTokens()).budgetRescueEnabled(cp.budgetRescueEnabled()).rescueWallSec(cp.rescueWallSec()).rescueTokens(cp.rescueTokens()).rescueKeepRecentTurns(cp.rescueKeepRecentTurns())
                                .build()));
            }
            case "model_ab" -> {
                final String a = str(params.get("model_a")), b = str(params.get("model_b"));
                final int wall = num(params.getOrDefault("task_wall", 0));   // 0 = unlimited
                // #700-followup, found live: this template used to silently drop every one of these
                // fifteen fields the plain job-creation API (RunSpec.from()/the New Job form) already
                // reads - an operator comparing two models here got a materially different run than
                // the SAME params submitted as a one-off job would have produced (task_granularity
                // especially: it reshapes the whole plan's own task breakdown, not a minor knob).
                // Same reader convention RunSpec.from() itself uses for each; implWall/implTokens are
                // deliberately NOT read here - they only apply to monolithic mode (see harness_effect's
                // own identical "arm.contains(mono)" null-out above), and model_ab's mode is always
                // "orchestrated". runId is deliberately NOT overridable either - the experiment's own
                // deterministic per-arm/per-repeat id is load-bearing for comparing arms at all.
                final Integer taskTokens = params.get("task_tokens") == null ? null : num(params.get("task_tokens"));
                final String parallelPlan = str(params.get("parallel_plan"));
                final boolean systemRules = Boolean.TRUE.equals(params.get("system_rules"));
                final boolean handoffNotes = Boolean.TRUE.equals(params.get("handoff_notes"));
                final String taskGranularity = str(params.get("task_granularity"));
                final boolean lessonRecordingEnabled = !Boolean.FALSE.equals(params.get("lesson_recording_enabled"));
                final String harness = str(params.get("harness"));
                final String phases = str(params.get("phases"));
                final Integer planWall = params.get("plan_wall") == null ? null : num(params.get("plan_wall"));
                final Integer planTokens = params.get("plan_tokens") == null ? null : num(params.get("plan_tokens"));
                final Integer wallBudget = params.get("wall_budget") == null ? null : num(params.get("wall_budget"));
                final String parallel = str(params.get("parallel"));
                final boolean contextProbeFresh = Boolean.TRUE.equals(params.get("context_probe_fresh"));
                final String compactionStrategies = str(params.get("compaction_strategies"));
                final String javaHome = str(params.get("java_home"));
                // found live: plan_source itself was hardcoded "reference" with no override at all -
                // L2_one_endpoint has no vendored tasks/L2_one_endpoint/REFERENCE_PLAN.md (today only
                // L3p_point_in_time does - see RunBench's own "reference".equals(planSource) branch),
                // so "reference" silently degraded to the raw task prompt standing in for the plan -
                // ONE task, no breakdown at all - instead of each model authoring its own fine-grained
                // plan the way an ordinary "agent"-sourced job already does. An operator asking for
                // "the same params" as an existing agent-planned job got a structurally different,
                // much shallower comparison with no way to ask for the real thing. Defaults to
                // "reference" - today's existing, unchanged behavior - unless explicitly overridden.
                final String planSourceOverride = str(params.get("plan_source"));
                final String planSource = planSourceOverride != null ? planSourceOverride : "reference";
                // per arm: A and B can be different-sized models, so the window fallback must resolve per model
                final Integer windowA = contextWindow(params, a), windowB = contextWindow(params, b);
                final var cp = resolveCommon(params);
                for (int i = 1; i <= k; i++) {
                    // the arm suffix keeps A and B distinct; model-ab.sh always reviews both sides (self + trajectory)
                    specs.add(new ArmSpec("A", i, RunSpec.builder()
                            .task(task).model(a).mode("orchestrated").planSource(planSource).taskWall(wall).taskTokens(taskTokens)
                            .parallelPlan(parallelPlan).systemRules(systemRules).handoffNotes(handoffNotes)
                            .taskGranularity(taskGranularity).lessonRecordingEnabled(lessonRecordingEnabled)
                            .harness(harness).phases(phases).planWall(planWall).planTokens(planTokens)
                            .wallBudget(wallBudget).parallel(parallel).contextProbeFresh(contextProbeFresh)
                            .compactionStrategies(compactionStrategies).javaHome(javaHome)
                            .selfReview(true).trajectoryReview(true).reviewerModel(cp.reviewerModel())
                            .noContextProbe(cp.noProbe())
                            .contextWindow(windowA).firstTokenTimeout(cp.firstTokenTimeout()).compactionTrigger(cp.compactionTrigger()).reviewWallSec(cp.reviewWallSec()).reviewTokens(cp.reviewTokens())
                            .reviewBlind(cp.blind()).trajectoryReviewerModel(cp.trajReviewerModel()).reviewWeight(cp.reviewWeight()).trajectoryWeight(cp.trajectoryWeight())
                            .trajectoryUse(cp.trajectoryUse())
                            .runId("ab-" + tag + "-" + shortName(a) + "-a-r" + i)
                            .temperature(cp.temperature()).topP(cp.topP()).topK(cp.topK()).repetitionPenalty(cp.repetitionPenalty()).maxTokens(cp.maxTokens()).reasoningEffort(cp.reasoningEffort())
                            .parallelPlanWall(cp.parallelPlanWall()).handoffWall(cp.handoffWall()).wrapupWall(cp.wrapupWall())
                            .maxTurns(cp.maxTurns()).fixWall(cp.fixWall()).fixTokens(cp.fixTokens())
                            .parallelPlanTokens(cp.parallelPlanTokens()).handoffTokens(cp.handoffTokens()).wrapupTokens(cp.wrapupTokens()).parallelWeight(cp.parallelWeight()).efficiencyWeight(cp.efficiencyWeight()).judgeEnabled(cp.judgeEnabled()).judgeEveryNTurns(cp.judgeEveryNTurns()).judgeModel(cp.judgeModel()).judgeWallSec(cp.judgeWallSec()).judgeTokens(cp.judgeTokens()).budgetRescueEnabled(cp.budgetRescueEnabled()).rescueWallSec(cp.rescueWallSec()).rescueTokens(cp.rescueTokens()).rescueKeepRecentTurns(cp.rescueKeepRecentTurns())
                            .build()));
                    specs.add(new ArmSpec("B", i, RunSpec.builder()
                            .task(task).model(b).mode("orchestrated").planSource(planSource).taskWall(wall).taskTokens(taskTokens)
                            .parallelPlan(parallelPlan).systemRules(systemRules).handoffNotes(handoffNotes)
                            .taskGranularity(taskGranularity).lessonRecordingEnabled(lessonRecordingEnabled)
                            .harness(harness).phases(phases).planWall(planWall).planTokens(planTokens)
                            .wallBudget(wallBudget).parallel(parallel).contextProbeFresh(contextProbeFresh)
                            .compactionStrategies(compactionStrategies).javaHome(javaHome)
                            .selfReview(true).trajectoryReview(true).reviewerModel(cp.reviewerModel())
                            .noContextProbe(cp.noProbe())
                            .contextWindow(windowB).firstTokenTimeout(cp.firstTokenTimeout()).compactionTrigger(cp.compactionTrigger()).reviewWallSec(cp.reviewWallSec()).reviewTokens(cp.reviewTokens())
                            .reviewBlind(cp.blind()).trajectoryReviewerModel(cp.trajReviewerModel()).reviewWeight(cp.reviewWeight()).trajectoryWeight(cp.trajectoryWeight())
                            .trajectoryUse(cp.trajectoryUse())
                            .runId("ab-" + tag + "-" + shortName(b) + "-b-r" + i)
                            .temperature(cp.temperature()).topP(cp.topP()).topK(cp.topK()).repetitionPenalty(cp.repetitionPenalty()).maxTokens(cp.maxTokens()).reasoningEffort(cp.reasoningEffort())
                            .parallelPlanWall(cp.parallelPlanWall()).handoffWall(cp.handoffWall()).wrapupWall(cp.wrapupWall())
                            .maxTurns(cp.maxTurns()).fixWall(cp.fixWall()).fixTokens(cp.fixTokens())
                            .parallelPlanTokens(cp.parallelPlanTokens()).handoffTokens(cp.handoffTokens()).wrapupTokens(cp.wrapupTokens()).parallelWeight(cp.parallelWeight()).efficiencyWeight(cp.efficiencyWeight()).judgeEnabled(cp.judgeEnabled()).judgeEveryNTurns(cp.judgeEveryNTurns()).judgeModel(cp.judgeModel()).judgeWallSec(cp.judgeWallSec()).judgeTokens(cp.judgeTokens()).budgetRescueEnabled(cp.budgetRescueEnabled()).rescueWallSec(cp.rescueWallSec()).rescueTokens(cp.rescueTokens()).rescueKeepRecentTurns(cp.rescueKeepRecentTurns())
                            .build()));
                }
            }
            case "agent_ab" -> {
                final String model = str(params.get("model"));
                final int wall = num(params.getOrDefault("task_wall", 0));   // 0 = unlimited
                final String mode = params.get("mode") == null ? "orchestrated" : str(params.get("mode"));
                final Integer window = contextWindow(params, model);
                final var cp = resolveCommon(params);
                // opt-in, same reasoning as harness_effect: agent_ab's own comparison is ref vs pi, not review score
                final boolean review = cp.reviewerModel() != null;
                for (int i = 1; i <= k; i++)
                    for (String agent : List.of("ref", "pi"))   // --harness=ref|pi: the flag the comparison is ABOUT
                        specs.add(new ArmSpec(agent, i, RunSpec.builder()
                                .task(task).model(model).harness(agent).mode(mode).planSource("reference")
                                .taskWall("orchestrated".equals(mode) ? wall : null)
                                // implWall/implTokens are validated as genuine capacities (RunSpec.positive()),
                                // not 0-means-unlimited budgets - wall==0 (the new "unlimited" default) must not
                                // multiply through into a rejected literal 0 (RunBench reads impl_wall_sec back
                                // out of cfg since #173 - implTokens stays null here because agent_ab, unlike
                                // harness_effect, has no per-task token budget to multiply through)
                                .implWall("monolithic".equals(mode) && wall > 0 ? wall * taskCount(params) : null)
                                .implTokens(null)
                                .selfReview(review).trajectoryReview(review).reviewerModel(cp.reviewerModel())
                                .noContextProbe(cp.noProbe())
                                .contextWindow(window).firstTokenTimeout(cp.firstTokenTimeout()).compactionTrigger(cp.compactionTrigger()).reviewWallSec(cp.reviewWallSec()).reviewTokens(cp.reviewTokens())
                                .reviewBlind(cp.blind()).trajectoryReviewerModel(cp.trajReviewerModel()).reviewWeight(cp.reviewWeight()).trajectoryWeight(cp.trajectoryWeight())
                                .trajectoryUse(cp.trajectoryUse())
                                .runId("aa-" + tag + "-" + shortName(model) + "-" + agent + "-r" + i)
                                .temperature(cp.temperature()).topP(cp.topP()).topK(cp.topK()).repetitionPenalty(cp.repetitionPenalty()).maxTokens(cp.maxTokens()).reasoningEffort(cp.reasoningEffort())
                                .parallelPlanWall(cp.parallelPlanWall()).handoffWall(cp.handoffWall()).wrapupWall(cp.wrapupWall())
                                .maxTurns(cp.maxTurns()).fixWall(cp.fixWall()).fixTokens(cp.fixTokens())
                            .parallelPlanTokens(cp.parallelPlanTokens()).handoffTokens(cp.handoffTokens()).wrapupTokens(cp.wrapupTokens()).parallelWeight(cp.parallelWeight()).efficiencyWeight(cp.efficiencyWeight()).judgeEnabled(cp.judgeEnabled()).judgeEveryNTurns(cp.judgeEveryNTurns()).judgeModel(cp.judgeModel()).judgeWallSec(cp.judgeWallSec()).judgeTokens(cp.judgeTokens()).budgetRescueEnabled(cp.budgetRescueEnabled()).rescueWallSec(cp.rescueWallSec()).rescueTokens(cp.rescueTokens()).rescueKeepRecentTurns(cp.rescueKeepRecentTurns())
                                .build()));
            }
            default -> throw new IllegalArgumentException("unknown template " + template + "; known: harness_effect, model_ab, agent_ab");
        }
        final Set<String> ids = new HashSet<>();
        specs.forEach(s -> { if (!ids.add(s.spec().runId())) throw new IllegalArgumentException("duplicate run id " + s.spec().runId()); });
        return specs;
    }

    /** the window THIS arm's model runs with. An explicit params.context_window always wins; otherwise,
     *  if the model server currently serves `model`, its max_model_len (the model's spec ceiling, not a
     *  promise this machine's memory sustains it) is pinned so the run skips the step-0 probe. Unset when
     *  neither resolves, leaving the probe to measure the real, memory-safe window itself. Resolved per
     *  model, never once per experiment: model_ab's two arms can be different-sized models. */
    Integer contextWindow(Map<String, Object> params, String model) {
        if (params.get("context_window") != null) return num(params.get("context_window"));
        return localModelSpecs().get(model);
    }

    /** an explicit params.first_token_timeout wins; unset leaves the run on ReferenceAgent's own default (180s). */
    Integer firstTokenTimeout(Map<String, Object> params) {
        return params.get("first_token_timeout") == null ? null : num(params.get("first_token_timeout"));
    }

    /** an explicit params.compaction_trigger wins (0 disables compaction entirely); unset leaves the
     *  run on the operator's configured default (application.yml: ace.compaction-trigger, 28000). */
    Integer compactionTrigger(Map<String, Object> params) {
        return params.get("compaction_trigger") == null ? null : num(params.get("compaction_trigger"));
    }

    /** an explicit params.review_wall_sec wins; unset leaves reviewer sessions on Reviews' own
     *  default (0 = unlimited, the system-wide "0 = no budget" convention) */
    Integer reviewWallSec(Map<String, Object> params) {
        return params.get("review_wall_sec") == null ? null : num(params.get("review_wall_sec"));
    }

    /** an explicit params.review_tokens wins; unset leaves reviewer sessions on Reviews' own
     *  default (0 = unlimited) */
    Integer reviewTokens(Map<String, Object> params) {
        return params.get("review_tokens") == null ? null : num(params.get("review_tokens"));
    }

    static boolean noContextProbe(Map<String, Object> params) {
        return Boolean.TRUE.equals(params.get("no_context_probe"));
    }

    static boolean reviewBlind(Map<String, Object> params) {
        return Boolean.TRUE.equals(params.get("review_blind"));
    }

    /** an explicit params.trajectory_reviewer_model wins; unset defaults to the SAME reviewer as
     *  self-review, not Reviews' own silent fallback to the run's own local model - a run naming
     *  one reviewer presumably wants that reviewer for both jobs, not a divergent default for one of them. */
    static String trajectoryReviewerModel(Map<String, Object> params, String reviewerModel) {
        final String v = str(params.get("trajectory_reviewer_model"));
        return v != null ? v : reviewerModel;
    }

    /** an explicit params.review_weight wins; unset leaves Collect's own 0.1 default */
    Double reviewWeight(Map<String, Object> params) {
        return params.get("review_weight") == null ? null : numD(params.get("review_weight"));
    }

    /** an explicit params.trajectory_weight wins; unset leaves Collect's own 0.1 default */
    Double trajectoryWeight(Map<String, Object> params) {
        return params.get("trajectory_weight") == null ? null : numD(params.get("trajectory_weight"));
    }

    /** an explicit params.trajectory_use wins ("calibration" or "direct"); unset leaves Collect's
     *  own "calibration" default */
    static String trajectoryUse(Map<String, Object> params) {
        return str(params.get("trajectory_use"));
    }

    // sampler knobs (#72): an explicit params.* wins; unset leaves RecordingProxy on the
    // operator-wide ace.* default, or omits the field from the request entirely when there is
    // no such default (top_k/repetition_penalty/reasoning_effort) - same "explicit wins,
    // otherwise fall through to the existing default" shape as every helper above.
    Double temperature(Map<String, Object> params) {
        return params.get("temperature") == null ? null : numD(params.get("temperature"));
    }

    Double topP(Map<String, Object> params) {
        return params.get("top_p") == null ? null : numD(params.get("top_p"));
    }

    Integer topK(Map<String, Object> params) {
        return params.get("top_k") == null ? null : num(params.get("top_k"));
    }

    Double repetitionPenalty(Map<String, Object> params) {
        return params.get("repetition_penalty") == null ? null : numD(params.get("repetition_penalty"));
    }

    Integer maxTokens(Map<String, Object> params) {
        return params.get("max_tokens") == null ? null : num(params.get("max_tokens"));
    }

    static String reasoningEffort(Map<String, Object> params) {
        return str(params.get("reasoning_effort"));
    }

    // PARALLEL_PLAN/handoff/wrap-up walls (found live 2026-09-25): were fixed literals in
    // RunBench.java with no run-level control; explicit params.* wins, unset keeps that literal
    Integer parallelPlanWall(Map<String, Object> params) {
        return params.get("parallel_plan_wall") == null ? null : num(params.get("parallel_plan_wall"));
    }

    Integer handoffWall(Map<String, Object> params) {
        return params.get("handoff_wall") == null ? null : num(params.get("handoff_wall"));
    }

    Integer wrapupWall(Map<String, Object> params) {
        return params.get("wrapup_wall") == null ? null : num(params.get("wrapup_wall"));
    }

    // the FIX step (merge-conflict repair after a broken parallel wave): was a fixed literal
    // (900s/20000 tokens) with no run-level control; explicit params.* wins, unset keeps that literal
    Integer fixWall(Map<String, Object> params) {
        return params.get("fix_wall") == null ? null : num(params.get("fix_wall"));
    }

    Integer fixTokens(Map<String, Object> params) {
        return params.get("fix_tokens") == null ? null : num(params.get("fix_tokens"));
    }

    // PARALLEL_PLAN/handoff/wrap-up TOKEN budgets (found live 2026-09-27): were fixed literals
    // (8000/3000/2000) with no run-level control; explicit params.* wins, unset keeps that literal
    Integer parallelPlanTokens(Map<String, Object> params) {
        return params.get("parallel_plan_tokens") == null ? null : num(params.get("parallel_plan_tokens"));
    }

    Integer handoffTokens(Map<String, Object> params) {
        return params.get("handoff_tokens") == null ? null : num(params.get("handoff_tokens"));
    }

    Integer wrapupTokens(Map<String, Object> params) {
        return params.get("wrapup_tokens") == null ? null : num(params.get("wrapup_tokens"));
    }

    // found in the #236 audit: JobNewView already has both fields (a single ad-hoc job can set
    // them), but ExperimentsService never read either back out of an experiment's own params -
    // every multi-arm experiment silently ran with RunSpec's defaults regardless of what the
    // operator configured; explicit params.* wins, unset leaves those defaults in place
    Double parallelWeight(Map<String, Object> params) {
        return params.get("parallel_weight") == null ? null : numD(params.get("parallel_weight"));
    }

    Double efficiencyWeight(Map<String, Object> params) {
        return params.get("efficiency_weight") == null ? null : numD(params.get("efficiency_weight"));
    }

    // #259: the same bug class as parallelWeight/efficiencyWeight just above, recurred for the
    // newest feature added after that audit - JobNewView/RunSpec/JobCfgFactory all support the
    // mid-task judge, but ExperimentsService never resolved any of its five fields back out of an
    // experiment's own params, so the judge could never be enabled for an experiment arm at all -
    // only a single ad-hoc job could turn it on, defeating the feature for exactly the workflow
    // (batch A/B experiments) it matters most for.
    boolean judgeEnabled(Map<String, Object> params) {
        return Boolean.TRUE.equals(params.get("judge_enabled"));
    }

    Integer judgeEveryNTurns(Map<String, Object> params) {
        return params.get("judge_every_n_turns") == null ? null : num(params.get("judge_every_n_turns"));
    }

    String judgeModel(Map<String, Object> params) {
        return str(params.get("judge_model"));
    }

    Integer judgeWallSec(Map<String, Object> params) {
        return params.get("judge_wall_sec") == null ? null : num(params.get("judge_wall_sec"));
    }

    Integer judgeTokens(Map<String, Object> params) {
        return params.get("judge_tokens") == null ? null : num(params.get("judge_tokens"));
    }

    // #307: the budget-exhaustion rescue step - same resolution shape as judge's five fields above,
    // same reason: an experiment arm needs to be able to turn this on too, not just a single job
    boolean budgetRescueEnabled(Map<String, Object> params) {
        return Boolean.TRUE.equals(params.get("budget_rescue_enabled"));
    }

    Integer rescueWallSec(Map<String, Object> params) {
        return params.get("rescue_wall_sec") == null ? null : num(params.get("rescue_wall_sec"));
    }

    Integer rescueTokens(Map<String, Object> params) {
        return params.get("rescue_tokens") == null ? null : num(params.get("rescue_tokens"));
    }

    Integer rescueKeepRecentTurns(Map<String, Object> params) {
        return params.get("rescue_keep_recent_turns") == null ? null : num(params.get("rescue_keep_recent_turns"));
    }

    // #95: unlike every other phase/session budget, the turn cap used to be a hardcoded
    // ReferenceAgent-local constant with no run-level override; explicit params.* wins, unset
    // keeps ReferenceAgent.DEFAULT_MAX_TURNS
    Integer maxTurns(Map<String, Object> params) {
        return params.get("max_turns") == null ? null : num(params.get("max_turns"));
    }

    /** every template hardcoded RUNG with no way for an operator to run an experiment against any
     *  other rung; explicit params.task wins, unset keeps the RUNG default (every existing caller
     *  that never set this). */
    static String task(Map<String, Object> params) {
        final String v = str(params.get("task"));
        return v == null || v.isBlank() ? RUNG : v;
    }

    /** id -> max_model_len for whatever the model server currently serves — the same /v1/models query
     *  Preflight's "target model served" check makes. Best-effort: an unreachable server means an empty
     *  map (the probe owns the window), never a crash. */
    Map<String, Integer> localModelSpecs() {
        // #84: was `new ContextProbe()` inline instead of the Spring-managed bean (AceServiceApplication's
        // @Bean contextProbe()) already injected the same way into WorkerService - inconsistent DI
        // usage, and harder to unit-test/mock this class in isolation as a result.
        final Map<String, Integer> out = new LinkedHashMap<>();
        probe.models(props.endpoint(), props.apiKey() == null ? "" : props.apiKey())
                .forEach((id, m) -> { if (m.hasNonNull("max_model_len")) out.put(id, m.get("max_model_len").asInt()); });
        return out;
    }

    static String armMode(String arm) { return arm.startsWith("mono") ? "monolithic" : "orchestrated"; }

    /** tasks in the rung's reference plan + the fixed integration task (experiments.py task_count) */
    static int taskCount(final Map<String, Object> params) {
        try {
            var plan = com.strgmai.ace.service.plan.PlanParser.parseFile(java.nio.file.Path.of(
                    str(System.getProperty("ace.repo_root", ".")), "task/REFERENCE_PLAN.md"));
            return plan.size() + 1;
        } catch (Exception e) {
            // this feeds task_wall/task_tokens budget multipliers for every monolithic arm - a
            // silent wrong fallback here silently mis-budgets every experiment created. #90:
            // stamped onto params (the SAME map enqueue() stores as EXPERIMENTS.params), so the
            // operator sees it on the experiment they created, not only in a log line they have no
            // reason to go looking at. params can be the caller's own immutable Map.of() (e.g. a
            // request that omitted "params" entirely, or a direct plan() call in a test) - best
            // effort, never let surfacing the fallback crash the experiment it's warning about.
            log.warn("could not read/parse task/REFERENCE_PLAN.md, falling back to a task count of 8: {}", e.toString());
            try { params.put("task_count_fallback", true); } catch (UnsupportedOperationException ignore) {}
            return 8;
        }
    }
    static String str(Object o) { return o == null ? null : String.valueOf(o); }
    static int num(Object o) { return o instanceof Number n ? n.intValue() : parseInt(String.valueOf(o)); }
    static double numD(Object o) { return o instanceof Number n ? n.doubleValue() : parseDouble(String.valueOf(o)); }

    /** the experiment row and its arms are one unit: an arm that fails to enqueue (a colliding run id,
     *  a results dir already on disk) must not leave an experiment behind that can never finish, so the
     *  whole sequence runs in one transaction and rolls back together. */
    public Map<String, Object> enqueue(
            final String name,
            String template,
            Map<String, Object> params,
            final int k,
            final String resultsDir,
            final String runnerSha,
            final String oracleSha
    ) {
        final List<ArmSpec> specs = plan(template, params, k);
        return tx.execute(status -> {
            ExperimentsRecord rec = dsl.insertInto(EXPERIMENTS)
                    .set(EXPERIMENTS.ID, randomUUID())   // no AUTOINCREMENT on a UUID PK - assigned here
                    .set(EXPERIMENTS.NAME, name)
                    .set(EXPERIMENTS.TAG, defaultTag())
                    .set(EXPERIMENTS.TEMPLATE, template)
                    .set(EXPERIMENTS.PARAMS, toJson(params))
                    .set(EXPERIMENTS.K, k)
                    .set(EXPERIMENTS.PINNED_RUNNER_SHA, runnerSha)
                    .set(EXPERIMENTS.PINNED_ORACLE_SHA, oracleSha)
                    .returning()
                    .fetchOne();
            final UUID id = rec.getId();
            final List<Object> jobs = new ArrayList<>();
            for (ArmSpec s : specs)
                jobs.add(queue.enqueue(s.spec(), 0, resultsDir, runnerSha, oracleSha, id, s.arm(), s.repeat()));
            final Map<String, Object> out = JsonColumns.parse(rec.intoMap());
            out.put("jobs", jobs);
            return out;
        });
    }

    /** port of finalize_if_done: when every job of the experiment is terminal, compute the
     *  template's comparisons from the imported runs (the runs table is the source of truth) */
    public void finalizeIfDone(final UUID experimentId) {
        final ExperimentsRecord exp = dsl.selectFrom(EXPERIMENTS).where(EXPERIMENTS.ID.eq(experimentId)).fetchOne();
        if (exp == null || !"queued".equals(exp.getStatus())) return;
        var jobs = dsl.select(JOBS.ARM, JOBS.RUN_ID, JOBS.STATUS).from(JOBS)
                .where(JOBS.EXPERIMENT_ID.eq(experimentId)).orderBy(JOBS.REPEAT, JOBS.ARM).fetch();
        if (jobs.stream()
                .anyMatch(j -> !RunSpec.TERMINAL.contains(j.get(JOBS.STATUS)))) return;
        // issue #18: every job cancelled (none ever succeeded or failed) means there is nothing to
        // compare - the experiment itself is cancelled, not "finished" with an empty comparison
        if (jobs.stream()
                .allMatch(j -> "cancelled".equals(j.get(JOBS.STATUS)))) {
            dsl.update(EXPERIMENTS).set(EXPERIMENTS.STATUS, "cancelled").where(EXPERIMENTS.ID.eq(experimentId)).execute();
            return;
        }
        final Map<String, List<Path>> byArm = new LinkedHashMap<>();
        for (var j : jobs)
            if ("succeeded".equals(j.get(JOBS.STATUS)))
                Optional.ofNullable(dsl.select(RUNS.RESULTS_DIR).from(RUNS).where(RUNS.RUN_ID.eq(j.get(JOBS.RUN_ID))).fetchOne())
                        .ifPresent(r -> byArm.computeIfAbsent(j.get(JOBS.ARM), x -> new ArrayList<>()).add(Path.of(r.value1())));
        final Map<String, Object> params = exp.getParams() instanceof String ps ? fromJson(ps) : new LinkedHashMap<String, Object>();
        final String template = exp.getTemplate();
        final Map<String, Object> comparisons = new LinkedHashMap<>();
        for (String[] pair : templatePairs(template, params)) {
            final String label = pair[0] + "_vs_" + pair[1];
            final List<Path> a = byArm.getOrDefault(pair[0], List.of()), b = byArm.getOrDefault(pair[1], List.of());
            if (a.isEmpty() || b.isEmpty()) {
                comparisons.put(label, Map.of("error", "no succeeded, imported runs for arm " + (a.isEmpty() ? pair[0] : pair[1])));
                continue;
            }
            try {
                final List<Double> fa = functional(a), fb = functional(b);
                final Map<String, Object> entry = new LinkedHashMap<>();
                final var result = stats.compare(fa, fb, "functional");
                entry.put("result", result);
                final Map<String, Object> speed = new LinkedHashMap<>();
                for (String metric : SPEED_METRICS) {
                    try {
                        speed.put(metric, stats.compare(leaderboardValues(a, metric), leaderboardValues(b, metric), metric));
                    } catch (Exception e) {   // not every run has every speed metric yet - skip it, don't fail the whole comparison
                        log.debug("skipping speed metric {} for {}: {}", metric, label, e.toString());
                    }
                }
                final var printed = new StringBuilder(com.strgmai.ace.service.metrics.StatsService.printCompare(result));
                if (!speed.isEmpty()) {
                    entry.put("speed", speed);
                    for (var e : speed.entrySet())
                        printed.append("\n\nspeed (").append(e.getKey()).append("):\n")
                                .append(com.strgmai.ace.service.metrics.StatsService.printCompare((Map<String, Object>) e.getValue()));
                }
                entry.put("printed", printed.toString());
                comparisons.put(label, entry);
            } catch (Exception e) {   // stats refused (not comparable / nothing to pool): a result, not a crash
                comparisons.put(label, Map.of("refused", String.valueOf(e)));
            }
        }
        comparisons.put("arms", jobs.stream()
                .map(j -> Map.of("arm", j.get(JOBS.ARM), "status", j.get(JOBS.STATUS)))
                .toList());
        dsl.update(EXPERIMENTS).set(EXPERIMENTS.STATUS, "finished").set(EXPERIMENTS.COMPARISON, toJson(comparisons))
                .where(EXPERIMENTS.ID.eq(experimentId)).execute();
    }

    /** the template's arm pairs (experiments.py: TEMPLATE_COMPARISONS) */
    List<String[]> templatePairs(String template, Map<String, Object> params) {
        if ("model_ab".equals(template)) return List.<String[]>of(new String[]{"A", "B"});
        if ("agent_ab".equals(template))
            return List.<String[]>of(new String[]{String.valueOf(params.getOrDefault("agents_a", "ref")), String.valueOf(params.getOrDefault("agents_b", "pi"))});
        final List<String[]> pairs = new ArrayList<>(List.<String[]>of(new String[]{"orch", "mono"}));
        final List<String> arms = params.get("arms") instanceof List<?> l ? (List<String>) l : List.of("orch", "mono");
        if (arms.contains("par")) pairs.add(new String[]{"par", "orch"});
        if (arms.contains("mono+rules")) { pairs.add(new String[]{"mono+rules", "mono"}); pairs.add(new String[]{"orch", "mono+rules"}); }
        return pairs;
    }

    List<Double> functional(List<Path> dirs) {
        final List<Double> out = new ArrayList<>();
        for (Path d : dirs) {
            try {
                JsonNode v = json.readTree(d.resolve("oracle.json").toFile()).path("functional_score_pct");
                if (v.isNumber()) out.add(v.asDouble());
            } catch (Exception e) {
                // a run silently dropped here still lets the comparison "succeed", just on a
                // smaller/skewed sample - with no record anywhere that data was excluded
                log.warn("could not read functional_score_pct from {}/oracle.json, excluding it from the comparison: {}", d, e.toString());
            }
        }
        if (out.isEmpty()) throw new IllegalArgumentException("no functional scores on one side");
        return out;
    }

    /** the same shape as functional(), but for any metrics.json leaderboard field (e.g. the #32
     *  latency/TTFT stats) - not every run has every speed metric yet, so an empty side just skips
     *  that metric's comparison rather than failing the whole arm-pair comparison. */
    List<Double> leaderboardValues(List<Path> dirs, String leaderboardKey) {
        final List<Double> out = new ArrayList<>();
        for (Path d : dirs) {
            try {
                JsonNode v = json.readTree(d.resolve("metrics.json").toFile()).path("leaderboard").path(leaderboardKey);
                if (v.isNumber()) out.add(v.asDouble());
            } catch (Exception e) {
                log.warn("could not read leaderboard.{} from {}/metrics.json, excluding it from the comparison: {}", leaderboardKey, d, e.toString());
            }
        }
        if (out.isEmpty()) throw new IllegalArgumentException("no " + leaderboardKey + " values on one side");
        return out;
    }

    Map<String, Object> fromJson(String s) {
        try { return json.readValue(s, Map.class); }
        catch (Exception e) {
            // falling back to {} silently drops the experiment's own params (e.g. agents_a/agents_b
            // for agent_ab), which templatePairs() reads - a wrong comparison pairing with no trace
            log.warn("could not parse stored experiment params, treating as empty: {}", e.toString());
            return new LinkedHashMap<>();
        }
    }

    private String toJson(final Object o) {
        try { return json.writeValueAsString(o); }
        catch (Exception e) {
            // this stores the experiment's own comparison result - silently storing "{}" here loses
            // the actual A/B comparison the caller just computed
            log.warn("could not serialize {} for storage, storing as empty: {}", o, e.toString());
            return "{}";
        }
    }
}
