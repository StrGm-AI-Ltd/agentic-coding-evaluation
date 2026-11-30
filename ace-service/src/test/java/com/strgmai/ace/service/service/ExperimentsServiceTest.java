package com.strgmai.ace.service.service;

import com.strgmai.ace.service.backend.OmlxBackend;
import com.strgmai.ace.service.config.BenchProperties;
import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.strgmai.ace.service.jooq.Tables.EXPERIMENTS;
import static com.strgmai.ace.service.jooq.Tables.JOBS;
import static com.strgmai.ace.service.jooq.Tables.RUNS;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;

/** Golden tests for ExperimentsService.plan() (the exact RunSpec each template's arms construct,
 *  including #10's per-arm context-window resolution) plus a real-DB test locking down #3: a
 *  mid-loop enqueue failure must roll back the whole experiment, not leave orphans. */
class ExperimentsServiceTest {

    private static BenchProperties props(final String endpoint) {
        return new BenchProperties(null, endpoint, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
    }

    /** These tests exercise ExperimentsService, never the probe's own backend operations - a fresh
     *  temp dir per probe keeps them from touching the operator's real oMLX install. */
    private static com.strgmai.ace.service.runner.ContextProbe probe() {
        try { return new com.strgmai.ace.service.runner.ContextProbe(new OmlxBackend(java.nio.file.Files.createTempDirectory("omlx-test"))); }
        catch (java.io.IOException e) { throw new RuntimeException(e); }
    }

    private static ExperimentsService serviceWithUnreachableModelServer() {
        // port 1 refuses instantly: ContextProbe.models() catches the failure and returns {}, so
        // contextWindow() falls through to null - deterministic, no real network dependency
        return new ExperimentsService(null, null, props("http://127.0.0.1:1/v1"), null, probe());
    }

    @Test
    void harnessEffectDefaultArmsCarryTheMonolithicBudgetMultiplierAndNullContextWindow() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("harness_effect", Map.of("model", "modelX"), 1);

        assertEquals(2, specs.size());
        final ExperimentsService.ArmSpec orch = specs.stream()
                .filter(s -> s.arm().equals("orch"))
                .findFirst()
                .orElseThrow();
        final ExperimentsService.ArmSpec mono = specs.stream()
                .filter(s -> s.arm().equals("mono"))
                .findFirst()
                .orElseThrow();

        assertEquals("orchestrated", orch.spec().mode());
        assertNull(orch.spec().implWall());
        assertNull(orch.spec().implTokens());
        assertTrue(orch.spec().runId().matches("he-\\d{8}-\\d{6}-modelX-orch-r1"), orch.spec().runId());
        assertNull(orch.spec().contextWindow());

        // 0 (task_wall/task_tokens' new "unlimited" default, the system-wide "0 = no budget"
        // convention) must not multiply through into a rejected literal 0 for implWall/implTokens
        // (RunSpec.positive() fields, not 0-means-unlimited ones) - null, same as the orch arm
        assertEquals("monolithic", mono.spec().mode());
        assertNull(mono.spec().implWall());
        assertNull(mono.spec().implTokens());
        assertTrue(mono.spec().runId().matches("he-\\d{8}-\\d{6}-modelX-mono-r1"), mono.spec().runId());
        assertNull(mono.spec().contextWindow());
    }

    /** every template used to hardcode RUNG with no way for an operator to run an experiment
     *  against any other rung - an explicit params.task now wins. */
    @Test
    void explicitTaskOverridesTheHardcodedRungDefault() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("harness_effect",
                Map.of("model", "modelX", "task", "L1_migration_entity"), 1);

        assertTrue(specs.stream()
                .allMatch(s -> "L1_migration_entity".equals(s.spec().task())));
    }

    /** every existing caller that never set params.task must keep getting the same RUNG default
     *  as before - backward compatible with every experiment already created this way. */
    @Test
    void absentTaskFallsBackToTheRungDefault() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("harness_effect", Map.of("model", "modelX"), 1);

        assertTrue(specs.stream()
                .allMatch(s -> ExperimentsService.RUNG.equals(s.spec().task())));
    }

    /** with an explicit, positive task_wall/task_tokens the monolithic multiplier still applies -
     *  only the new 0-default (unlimited) skips it (implWall/implTokens reject a literal 0). */
    @Test
    void harnessEffectMonolithicMultiplierStillAppliesWithAnExplicitPositiveBudget() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final int n = ExperimentsService.taskCount(new java.util.LinkedHashMap<>());
        final List<ExperimentsService.ArmSpec> specs = svc.plan("harness_effect",
                Map.of("model", "modelX", "task_wall", 3600, "task_tokens", 60000), 1);

        final ExperimentsService.ArmSpec mono = specs.stream()
                .filter(s -> s.arm().equals("mono"))
                .findFirst()
                .orElseThrow();
        assertEquals(3600 * n, mono.spec().implWall());
        assertEquals(60000 * n, mono.spec().implTokens());
    }

    @Test
    void modelAbResolvesEachArmsContextWindowIndependently() throws Exception {
        // model_a and model_b are different-sized models on the same server: windowA must not leak into windowB
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", ex -> {
            byte[] body = ("{\"data\":[{\"id\":\"qwenmodel\",\"max_model_len\":32768}," +
                    "{\"id\":\"llamamodel\",\"max_model_len\":8192}]}").getBytes(UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (var os = ex.getResponseBody()) { os.write(body); }
        });
        server.start();
        try {
            ExperimentsService svc = new ExperimentsService(null, null,
                    props("http://127.0.0.1:" + server.getAddress().getPort() + "/v1"), null, probe());
            List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                    Map.of("model_a", "qwenmodel", "model_b", "llamamodel"), 1);

            assertEquals(2, specs.size());
            final ExperimentsService.ArmSpec a = specs.stream()
                    .filter(s -> s.arm().equals("A"))
                    .findFirst()
                    .orElseThrow();
            final ExperimentsService.ArmSpec b = specs.stream()
                    .filter(s -> s.arm().equals("B"))
                    .findFirst()
                    .orElseThrow();
            assertEquals(32768, a.spec().contextWindow());
            assertEquals(8192, b.spec().contextWindow());
            assertEquals("qwenmodel", a.spec().model());
            assertEquals("llamamodel", b.spec().model());
            assertTrue(a.spec().runId().matches("ab-\\d{8}-\\d{6}-qwenmodel-a-r1"), a.spec().runId());
            assertTrue(b.spec().runId().matches("ab-\\d{8}-\\d{6}-llamamodel-b-r1"), b.spec().runId());
            assertTrue(a.spec().selfReview() && a.spec().trajectoryReview());   // model-ab always reviews both sides
        } finally {
            server.stop(0);
        }
    }

    @Test
    void agentAbComparesHarnessFlagAtEqualBudget() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("agent_ab", Map.of("model", "modelX"), 1);

        assertEquals(2, specs.size());
        final ExperimentsService.ArmSpec ref = specs.stream()
                .filter(s -> s.arm().equals("ref"))
                .findFirst()
                .orElseThrow();
        final ExperimentsService.ArmSpec pi = specs.stream()
                .filter(s -> s.arm().equals("pi"))
                .findFirst()
                .orElseThrow();
        assertEquals("ref", ref.spec().harness());
        assertEquals("pi", pi.spec().harness());
        // 0 = unlimited (the system-wide "0 = no budget" convention), the new default
        assertEquals(0, ref.spec().taskWall());
        assertEquals(0, pi.spec().taskWall());              // --harness is the ONLY thing that differs
        assertTrue(ref.spec().runId().matches("aa-\\d{8}-\\d{6}-modelX-ref-r1"));
        assertTrue(pi.spec().runId().matches("aa-\\d{8}-\\d{6}-modelX-pi-r1"));
    }

    @Test
    void harnessEffectReviewsAreOptInOnAReviewerModelBeingSet() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> noReviewer = svc.plan("harness_effect", Map.of("model", "modelX"), 1);
        assertTrue(noReviewer.stream()
                .noneMatch(s -> s.spec().selfReview() || s.spec().trajectoryReview()), "no reviewer_model -> reviews off, unlike model_ab which always reviews");
        assertTrue(noReviewer.stream()
                .allMatch(s -> s.spec().reviewerModel() == null));

        final List<ExperimentsService.ArmSpec> withReviewer = svc.plan("harness_effect", Map.of("model", "modelX", "reviewer_model", "openai/gpt-5"), 1);
        assertTrue(withReviewer.stream()
                .allMatch(s -> s.spec().selfReview() && s.spec().trajectoryReview()));
        assertTrue(withReviewer.stream()
                .allMatch(s -> "openai/gpt-5".equals(s.spec().reviewerModel())));
    }

    @Test
    void agentAbReviewsAreOptInOnAReviewerModelBeingSet() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> noReviewer = svc.plan("agent_ab", Map.of("model", "modelX"), 1);
        assertTrue(noReviewer.stream()
                .noneMatch(s -> s.spec().selfReview() || s.spec().trajectoryReview()));

        final List<ExperimentsService.ArmSpec> withReviewer = svc.plan("agent_ab", Map.of("model", "modelX", "reviewer_model", "openai/gpt-5"), 1);
        assertTrue(withReviewer.stream()
                .allMatch(s -> s.spec().selfReview() && s.spec().trajectoryReview()));
        assertTrue(withReviewer.stream()
                .allMatch(s -> "openai/gpt-5".equals(s.spec().reviewerModel())));
    }

    @Test
    void noContextProbeFlowsThroughToEveryTemplateArm() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> off = svc.plan("harness_effect", Map.of("model", "modelX"), 1);
        assertTrue(off.stream()
                .noneMatch(s -> s.spec().noContextProbe()));

        final List<ExperimentsService.ArmSpec> on = svc.plan("harness_effect", Map.of("model", "modelX", "no_context_probe", true), 1);
        assertTrue(on.stream()
                .allMatch(s -> s.spec().noContextProbe()));
    }

    // --- issue #30: review_blind/trajectory_reviewer_model/review_weight/trajectory_weight/
    // trajectory_use were unused anywhere in the backend, for every template ----------------------

    @Test
    void reviewBlindAndTrajectoryReviewerModelFlowThroughToEveryTemplateArm() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final var params = Map.<String, Object>of("model", "modelX", "reviewer_model", "openai/gpt-5", "review_blind", true,
                "trajectory_reviewer_model", "openai/gpt-6");
        for (String template : List.of("harness_effect", "agent_ab")) {
            final List<ExperimentsService.ArmSpec> specs = svc.plan(template, params, 1);
            assertTrue(specs.stream()
                    .allMatch(s -> s.spec().reviewBlind()), template);
            assertTrue(specs.stream()
                    .allMatch(s -> "openai/gpt-6".equals(s.spec().trajectoryReviewerModel())), template);
        }
    }

    @Test
    void trajectoryReviewerModelDefaultsToReviewerModelWhenNotSetSeparately() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("harness_effect",
                Map.of("model", "modelX", "reviewer_model", "openai/gpt-5"), 1);
        // no trajectory_reviewer_model in params - a run naming one reviewer wants it for both jobs,
        // not a silent divergence to the run's own local model for trajectory specifically
        assertTrue(specs.stream()
                .allMatch(s -> "openai/gpt-5".equals(s.spec().trajectoryReviewerModel())));
    }

    @Test
    void reviewAndTrajectoryWeightsFlowThroughToRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("harness_effect",
                Map.<String, Object>of("model", "modelX", "review_weight", 0.3, "trajectory_weight", 0.2, "trajectory_use", "direct"), 1);
        assertTrue(specs.stream()
                .allMatch(s -> Double.valueOf(0.3).equals(s.spec().reviewWeight())));
        assertTrue(specs.stream()
                .allMatch(s -> Double.valueOf(0.2).equals(s.spec().trajectoryWeight())));
        assertTrue(specs.stream()
                .allMatch(s -> "direct".equals(s.spec().trajectoryUse())));
    }

    /** #72: the sampler knobs are shared across every template, same as review/trajectory weight. */
    @Test
    void samplerParamsFlowThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b", "temperature", 0.7, "top_p", 0.9,
                        "top_k", 40, "repetition_penalty", 1.1, "max_tokens", 2000, "reasoning_effort", "high"), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> Double.valueOf(0.7).equals(s.spec().temperature())));
        assertTrue(specs.stream()
                .allMatch(s -> Double.valueOf(0.9).equals(s.spec().topP())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(40).equals(s.spec().topK())));
        assertTrue(specs.stream()
                .allMatch(s -> Double.valueOf(1.1).equals(s.spec().repetitionPenalty())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(2000).equals(s.spec().maxTokens())));
        assertTrue(specs.stream()
                .allMatch(s -> "high".equals(s.spec().reasoningEffort())));
    }

    @Test
    void samplerParamsAreNullOnRunSpecWhenNotGiven() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab", Map.of("model_a", "a", "model_b", "b"), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> s.spec().temperature() == null && s.spec().topK() == null
                        && s.spec().reasoningEffort() == null));
    }

    /** Found live 2026-09-25: PARALLEL_PLAN/handoff/wrap-up walls were fixed literals in
     *  RunBench.java with no run-level control - shared by every template, same as the sampler knobs. */
    @Test
    void newWallParamsFlowThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b",
                        "parallel_plan_wall", 900, "handoff_wall", 450, "wrapup_wall", 600), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(900).equals(s.spec().parallelPlanWall())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(450).equals(s.spec().handoffWall())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(600).equals(s.spec().wrapupWall())));
    }

    /** #700-followup, found live: comparing two models via a real model_ab Experiment silently
     *  dropped six fields the plain job-creation API (RunSpec.from()) already reads -
     *  task_granularity especially reshapes the whole plan's own task breakdown, not a cosmetic
     *  knob, so an operator submitting "the same params" as a one-off job got a materially
     *  different run out of the Experiment template instead. */
    @Test
    void sixPreviouslyDroppedParamsFlowThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b",
                        "task_tokens", 100000, "parallel_plan", "on", "system_rules", true,
                        "handoff_notes", true, "task_granularity", "fine", "lesson_recording_enabled", false), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(100000).equals(s.spec().taskTokens())));
        assertTrue(specs.stream()
                .allMatch(s -> "on".equals(s.spec().parallelPlan())));
        assertTrue(specs.stream()
                .allMatch(s -> s.spec().systemRules()));
        assertTrue(specs.stream()
                .allMatch(s -> s.spec().handoffNotes()));
        assertTrue(specs.stream()
                .allMatch(s -> "fine".equals(s.spec().taskGranularity())));
        assertTrue(specs.stream()
                .allMatch(s -> !s.spec().lessonRecordingEnabled()));
    }

    /** #700-followup: the remaining nine New-Job-form fields model_ab was missing, beyond the six
     *  above - a full audit against every RunSpec field (excluding implWall/implTokens, meaningless
     *  in model_ab's always-"orchestrated" mode, and run_id, deliberately NOT overridable since the
     *  experiment's own deterministic per-arm id is load-bearing for comparing arms at all). */
    @Test
    void theRemainingNineNewJobFieldsFlowThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>ofEntries(
                        Map.entry("model_a", "a"), Map.entry("model_b", "b"),
                        Map.entry("harness", "pi"), Map.entry("phases", "p1_plan,p2_implementation"),
                        Map.entry("plan_wall", 1800), Map.entry("plan_tokens", 5000),
                        Map.entry("wall_budget", 100000), Map.entry("parallel", "2"),
                        Map.entry("context_probe_fresh", true), Map.entry("compaction_strategies", "tool_result_mask"),
                        Map.entry("java_home", "/opt/jdk-21")), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> "pi".equals(s.spec().harness())));
        assertTrue(specs.stream()
                .allMatch(s -> "p1_plan,p2_implementation".equals(s.spec().phases())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(1800).equals(s.spec().planWall())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(5000).equals(s.spec().planTokens())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(100000).equals(s.spec().wallBudget())));
        assertTrue(specs.stream()
                .allMatch(s -> "2".equals(s.spec().parallel())));
        assertTrue(specs.stream()
                .allMatch(s -> s.spec().contextProbeFresh()));
        assertTrue(specs.stream()
                .allMatch(s -> "tool_result_mask".equals(s.spec().compactionStrategies())));
        assertTrue(specs.stream()
                .allMatch(s -> "/opt/jdk-21".equals(s.spec().javaHome())));
    }

    /** found live: plan_source was hardcoded "reference" with no override - L2_one_endpoint has no
     *  vendored REFERENCE_PLAN.md (only L3p_point_in_time does), so "reference" silently degraded
     *  to the raw task prompt standing in for the plan (one task, no breakdown), instead of each
     *  model authoring its own fine-grained plan the way an ordinary "agent"-sourced job does. An
     *  operator must be able to ask for the real thing. */
    @Test
    void planSourceDefaultsToReferenceButCanBeOverriddenToAgent() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final var defaulted = svc.plan("model_ab", Map.of("model_a", "a", "model_b", "b"), 1);
        assertTrue(defaulted.stream()
                .allMatch(s -> "reference".equals(s.spec().planSource())));
        final var overridden = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b", "plan_source", "agent"), 1);
        assertTrue(overridden.stream()
                .allMatch(s -> "agent".equals(s.spec().planSource())));
    }

    /** lesson_recording_enabled defaults to true when omitted, same as RunSpec.from()'s own default
     *  for a one-off job - an experiment that never mentions it must not silently disable the
     *  cross-task "lessons learned" mechanism every ad-hoc job gets for free. */
    @Test
    void lessonRecordingDefaultsToEnabledWhenNotGiven() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab", Map.of("model_a", "a", "model_b", "b"), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> s.spec().lessonRecordingEnabled()));
    }

    /** #90: self-review's token budget was a Reviews.java-local hardcoded 12000 with no
     *  --review-tokens flag at all; experiments must be able to pin it per-arm too. */
    @Test
    void reviewTokensFlowsThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b", "review_tokens", 5000), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(5000).equals(s.spec().reviewTokens())));
    }

    /** Found live 2026-09-27: the FIX step (merge-conflict repair after a broken parallel wave) was
     *  a fixed literal (900s/20000 tokens) with no run-level control at all; experiments must be
     *  able to pin it per-arm too. */
    @Test
    void fixBudgetFlowsThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b", "fix_wall", 1200, "fix_tokens", 30000), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(1200).equals(s.spec().fixWall())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(30000).equals(s.spec().fixTokens())));
    }

    /** Found live 2026-09-27: the PARALLEL_PLAN/handoff/wrap-up TOKEN budgets (unlike their walls,
     *  fixed in PR #153) were still fixed literals (8000/3000/2000) with no run-level control;
     *  experiments must be able to pin them per-arm too. */
    @Test
    void newTokenBudgetsFlowThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b",
                        "parallel_plan_tokens", 9000, "handoff_tokens", 4000, "wrapup_tokens", 2500), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(9000).equals(s.spec().parallelPlanTokens())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(4000).equals(s.spec().handoffTokens())));
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(2500).equals(s.spec().wrapupTokens())));
    }

    /** Found in the #236 audit: parallel_weight/efficiency_weight exist on JobNewView (a single ad-
     *  hoc job can set them) but were never read back out of an experiment's own params - every
     *  multi-arm experiment silently ran with RunSpec's own defaults regardless of what was configured. */
    @Test
    void parallelAndEfficiencyWeightFlowThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b", "parallel_weight", 0.2, "efficiency_weight", 0.3), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> Double.valueOf(0.2).equals(s.spec().parallelWeight())));
        assertTrue(specs.stream()
                .allMatch(s -> Double.valueOf(0.3).equals(s.spec().efficiencyWeight())));
    }

    /** #259: the same bug class as the #236 audit just above, recurred for the judge feature -
     *  judge_* exist on JobNewView/RunSpec/JobCfgFactory but were never read back out of an
     *  experiment's own params, so the mid-task judge could never be enabled for an experiment
     *  arm - only a single ad-hoc job could turn it on. Covers all three templates, matching the
     *  issue's own claim that none of the three builder chains wired any of the five fields. */
    @Test
    void judgeFieldsFlowThroughToEveryArmsRunSpecAcrossAllThreeTemplates() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final Map<String, Object> judgeParams = Map.of("judge_enabled", true, "judge_every_n_turns", 7,
                "judge_model", "openai/gpt-4", "judge_wall_sec", 120, "judge_tokens", 4000);

        for (var e : Map.of(
                "harness_effect", Map.<String, Object>of("model", "m"),
                "model_ab", Map.<String, Object>of("model_a", "a", "model_b", "b"),
                "agent_ab", Map.<String, Object>of("model", "m")).entrySet()) {
            final Map<String, Object> params = new java.util.HashMap<>(e.getValue());
            params.putAll(judgeParams);
            final List<ExperimentsService.ArmSpec> specs = svc.plan(e.getKey(), params, 1);
            assertFalse(specs.isEmpty(), e.getKey());
            assertTrue(specs.stream()
                    .allMatch(s -> s.spec().judgeEnabled()), e.getKey() + ": judgeEnabled");
            assertTrue(specs.stream()
                    .allMatch(s -> Integer.valueOf(7).equals(s.spec().judgeEveryNTurns())), e.getKey() + ": judgeEveryNTurns");
            assertTrue(specs.stream()
                    .allMatch(s -> "openai/gpt-4".equals(s.spec().judgeModel())), e.getKey() + ": judgeModel");
            assertTrue(specs.stream()
                    .allMatch(s -> Integer.valueOf(120).equals(s.spec().judgeWallSec())), e.getKey() + ": judgeWallSec");
            assertTrue(specs.stream()
                    .allMatch(s -> Integer.valueOf(4000).equals(s.spec().judgeTokens())), e.getKey() + ": judgeTokens");
        }
    }

    /** #95: MAX_TURNS was a ReferenceAgent-local hardcoded constant with no run-level override;
     *  experiments must be able to pin it per-run the same way they pin every other budget. */
    @Test
    void maxTurnsFlowsThroughToEveryArmsRunSpec() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab",
                Map.<String, Object>of("model_a", "a", "model_b", "b", "max_turns", 50), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> Integer.valueOf(50).equals(s.spec().maxTurns())));
    }

    /** #90: taskCount()'s fallback used to be visible only via a WARN log an operator creating an
     *  experiment through the UI has no reason to ever see. */
    @Test
    void taskCountFallbackIsStampedOntoAMutableParamsMap() {
        // task/REFERENCE_PLAN.md doesn't exist relative to this test's working directory, so
        // taskCount() always falls back here - exactly the case this flag needs to surface
        final Map<String, Object> params = new java.util.LinkedHashMap<>(Map.of("model", "modelX"));
        ExperimentsService.taskCount(params);
        assertEquals(true, params.get("task_count_fallback"));
    }

    @Test
    void taskCountFallbackNeverCrashesOnAnImmutableParamsMap() {
        assertEquals(8, ExperimentsService.taskCount(Map.of("model", "modelX")));
    }

    @Test
    void maxTurnsIsNullOnRunSpecWhenNotGiven() {
        final ExperimentsService svc = serviceWithUnreachableModelServer();
        final List<ExperimentsService.ArmSpec> specs = svc.plan("model_ab", Map.of("model_a", "a", "model_b", "b"), 1);
        assertFalse(specs.isEmpty());
        assertTrue(specs.stream()
                .allMatch(s -> s.spec().maxTurns() == null));
    }

    // --- #3: enqueue() rolls back the whole experiment on a mid-loop failure ---------------------

    @Test
    void aMidLoopEnqueueFailureRollsBackTheWholeExperiment() throws Exception {
        final var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + Files.createTempFile("ace-experiments-test", ".db") + "?foreign_keys=on");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        // plain DSL.using(dataSource, dialect) grabs a FRESH connection per statement, so it never
        // sees the connection a TransactionTemplate-managed transaction is bound to - every JOOQ
        // write would auto-commit on its own connection and rollback would do nothing. Wrapping the
        // DataSource in a TransactionAwareDataSourceProxy (what spring-boot-starter-jooq's own
        // auto-configuration does for the real app's DSLContext bean) makes JOOQ hand back the
        // SAME connection the current Spring transaction owns.
        final var txAwareDs = new org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy(ds);
        final DSLContext db = DSL.using(new org.jooq.impl.DataSourceConnectionProvider(txAwareDs), SQLDialect.SQLITE);
        final var queue = new JobQueue(db);
        final var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        final var svc = new ExperimentsService(db, queue, props("http://127.0.0.1:1/v1"), tx, probe());
        final var params = Map.of("model", "modelX", "arms", List.of("orch"));

        // arm r2's run id is deterministic given the tag; plan()'s tag has second resolution, so peek
        // and the real enqueue() below must land in the same wall-clock second. Both calls are pure/fast
        // (no I/O beyond the already-failed-fast unreachable model server), so the gap is sub-millisecond;
        // retry the rare case where the clock ticks over between the two.
        for (int attempt = 0; attempt < 5; attempt++) {
            db.deleteFrom(JOBS).execute();
            db.deleteFrom(EXPERIMENTS).execute();
            String collideRunId = svc.plan("harness_effect", params, 2).get(1).spec().runId();   // r2
            db.insertInto(JOBS, JOBS.KIND, JOBS.RUN_ID, JOBS.ARGV).values("run", collideRunId, "[]").execute();

            IllegalArgumentException thrown = null;
            try {
                svc.enqueue("exp", "harness_effect", params, 2, "/tmp/ace-service-nonexistent", "r", "o");
            } catch (IllegalArgumentException e) {
                thrown = e;
            }
            if (thrown == null) continue;   // the tag ticked over between peek and enqueue(); retry
            assertTrue(thrown.getMessage().contains("already queued"), thrown.getMessage());

            assertEquals(0, db.fetchCount(EXPERIMENTS), "the experiment row must not survive a rolled-back arm");
            assertEquals(1, db.fetchCount(JOBS), "only the seed collision row should remain: arm r1's job must have rolled back too");
            return;
        }
        fail("could not get the collision to land in the same clock-second after 5 attempts");
    }

    // --- #18: an experiment whose runs were all cancelled must finalize as "cancelled", not "finished" ---

    private static DSLContext freshDb(final String name) throws Exception {
        final var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + Files.createTempFile(name, ".db") + "?foreign_keys=on");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        return DSL.using(ds, SQLDialect.SQLITE);
    }

    private static void job(
            final DSLContext db,
            final UUID experimentId,
            final String arm,
            final String status
    ) {
        db.insertInto(JOBS).set(JOBS.ID, randomUUID()).set(JOBS.EXPERIMENT_ID, experimentId).set(JOBS.ARM, arm)
                .set(JOBS.KIND, "run").set(JOBS.RUN_ID, "run-" + arm).set(JOBS.ARGV, "[]").set(JOBS.STATUS, status)
                .execute();
    }

    @Test
    void finalizeIfDoneMarksTheExperimentCancelledWhenEveryJobWasCancelled() throws Exception {
        final DSLContext db = freshDb("ace-experiments-allcancelled-test");
        final var svc = new ExperimentsService(db, null, props("http://127.0.0.1:1/v1"), null, probe());
        final UUID experimentId = randomUUID();
        db.insertInto(EXPERIMENTS).set(EXPERIMENTS.ID, experimentId).set(EXPERIMENTS.NAME, "exp").set(EXPERIMENTS.TAG, "t")
                .set(EXPERIMENTS.TEMPLATE, "harness_effect").set(EXPERIMENTS.PARAMS, "{}").set(EXPERIMENTS.K, 1).execute();
        job(db, experimentId, "orch", "cancelled");
        job(db, experimentId, "mono", "cancelled");

        svc.finalizeIfDone(experimentId);

        final var exp = db.selectFrom(EXPERIMENTS).where(EXPERIMENTS.ID.eq(experimentId)).fetchOne();
        assertEquals("cancelled", exp.getStatus());
        assertNull(exp.getComparison(), "an all-cancelled experiment has nothing to compare");
    }

    @Test
    void finalizeIfDoneLeavesTheExperimentQueuedWhileAJobIsStillPending() throws Exception {
        final DSLContext db = freshDb("ace-experiments-pending-test");
        final var svc = new ExperimentsService(db, null, props("http://127.0.0.1:1/v1"), null, probe());
        final UUID experimentId = randomUUID();
        db.insertInto(EXPERIMENTS).set(EXPERIMENTS.ID, experimentId).set(EXPERIMENTS.NAME, "exp").set(EXPERIMENTS.TAG, "t")
                .set(EXPERIMENTS.TEMPLATE, "harness_effect").set(EXPERIMENTS.PARAMS, "{}").set(EXPERIMENTS.K, 1).execute();
        job(db, experimentId, "orch", "cancelled");
        job(db, experimentId, "mono", "queued");   // still pending - not every job is terminal yet

        svc.finalizeIfDone(experimentId);

        final var exp = db.selectFrom(EXPERIMENTS).where(EXPERIMENTS.ID.eq(experimentId)).fetchOne();
        assertEquals("queued", exp.getStatus(), "a still-pending job means the experiment isn't done yet");
    }

    // --- comparing speed metrics alongside functional score ---

    private static void succeededRunWithResults(
            final DSLContext db,
            final UUID experimentId,
            final String arm,
            final Path resultsDir,
            final double functionalPct,
            final Double avgLatencySec
    ) throws Exception {
        final var runId = "run-" + arm;
        db.insertInto(JOBS).set(JOBS.ID, randomUUID()).set(JOBS.EXPERIMENT_ID, experimentId).set(JOBS.ARM, arm)
                .set(JOBS.KIND, "run").set(JOBS.RUN_ID, runId).set(JOBS.ARGV, "[]").set(JOBS.STATUS, "succeeded").execute();
        db.insertInto(RUNS).set(RUNS.RUN_ID, runId).set(RUNS.RESULTS_DIR, resultsDir.toString())
                .set(RUNS.POOLABLE, true).set(RUNS.ORACLE, "{}").execute();
        Files.writeString(resultsDir.resolve("oracle.json"), "{\"functional_score_pct\":" + functionalPct + "}");
        final String leaderboard = avgLatencySec == null ? "{}" : "{\"avg_latency_sec\":" + avgLatencySec + "}";
        Files.writeString(resultsDir.resolve("metrics.json"), "{\"leaderboard\":" + leaderboard + "}");
    }

    @Test
    void finalizeIfDoneComparesSpeedMetricsAlongsideFunctionalScore(
            @TempDir final Path tmp
    ) throws Exception {
        final DSLContext db = freshDb("ace-experiments-speed-test");
        final var svc = new ExperimentsService(db, null, props("http://127.0.0.1:1/v1"), null, probe());
        final UUID experimentId = randomUUID();
        db.insertInto(EXPERIMENTS).set(EXPERIMENTS.ID, experimentId).set(EXPERIMENTS.NAME, "exp").set(EXPERIMENTS.TAG, "t")
                .set(EXPERIMENTS.TEMPLATE, "model_ab").set(EXPERIMENTS.PARAMS, "{}").set(EXPERIMENTS.K, 1).execute();
        final var dirA = Files.createDirectory(tmp.resolve("a"));
        final var dirB = Files.createDirectory(tmp.resolve("b"));
        succeededRunWithResults(db, experimentId, "A", dirA, 100.0, 50.0);   // arm A: slower (no MTP)
        succeededRunWithResults(db, experimentId, "B", dirB, 100.0, 12.0);   // arm B: faster (MTP grafted)

        svc.finalizeIfDone(experimentId);

        final var exp = db.selectFrom(EXPERIMENTS).where(EXPERIMENTS.ID.eq(experimentId)).fetchOne();
        assertEquals("finished", exp.getStatus());
        final Map<String, Object> comparison = svc.fromJson(exp.getComparison());
        final Map<String, Object> pair = (Map<String, Object>) comparison.get("A_vs_B");
        final Map<String, Object> speed = (Map<String, Object>) pair.get("speed");
        assertTrue(speed.containsKey("avg_latency_sec"), "the one speed metric both sides have must be compared");
        final Map<String, Object> latency = (Map<String, Object>) speed.get("avg_latency_sec");
        assertEquals(38.0, ((Number) latency.get("diff")).doubleValue(), 0.001, "A (50.0) - B (12.0)");
        // other #32 leaderboard fields absent from both fixtures - must be skipped, not crash the comparison
        assertFalse(speed.containsKey("avg_first_byte_ms"));
        assertFalse(speed.containsKey("total_wall_sec"));
    }

    @Test
    void finalizeIfDoneSkipsASpeedMetricMissingOnOneSide(@TempDir final Path tmp) throws Exception {
        final DSLContext db = freshDb("ace-experiments-speed-missing-test");
        final var svc = new ExperimentsService(db, null, props("http://127.0.0.1:1/v1"), null, probe());
        final UUID experimentId = randomUUID();
        db.insertInto(EXPERIMENTS).set(EXPERIMENTS.ID, experimentId).set(EXPERIMENTS.NAME, "exp").set(EXPERIMENTS.TAG, "t")
                .set(EXPERIMENTS.TEMPLATE, "model_ab").set(EXPERIMENTS.PARAMS, "{}").set(EXPERIMENTS.K, 1).execute();
        final var dirA = Files.createDirectory(tmp.resolve("a"));
        final var dirB = Files.createDirectory(tmp.resolve("b"));
        succeededRunWithResults(db, experimentId, "A", dirA, 100.0, 50.0);
        succeededRunWithResults(db, experimentId, "B", dirB, 100.0, null);   // arm B never measured latency

        svc.finalizeIfDone(experimentId);

        final var exp = db.selectFrom(EXPERIMENTS).where(EXPERIMENTS.ID.eq(experimentId)).fetchOne();
        assertEquals("finished", exp.getStatus(), "one missing speed metric must not refuse the whole comparison");
        final Map<String, Object> comparison = svc.fromJson(exp.getComparison());
        final Map<String, Object> pair = (Map<String, Object>) comparison.get("A_vs_B");
        assertNotNull(pair.get("result"), "the functional comparison (both sides have it) still succeeds");
        assertFalse(pair.containsKey("speed"), "no speed metric had data on both sides - the whole block is omitted");
    }
}
