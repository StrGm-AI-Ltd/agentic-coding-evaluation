package com.strgmai.ace.ui;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.concurrent.Executors;

import static java.lang.System.nanoTime;
import static java.lang.Thread.currentThread;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire tests against an in-process stub of the FastAPI service (zero extra
 * dependencies). Every endpoint, both POST body shapes, the 422/404 paths and
 * the read-timeout budget are covered — with no live service required.
 */
class ServiceClientWireTest {

    private record Captured(String method, String uri, String body) {
    }

    private static final String RUN_LIST_JSON = """
            [
              {"run_id":"r1","task":"L3p_point_in_time","mode":"orchestrated","model":"qwen","harness":"ref",
               "schema_version":3,"poolable":true,
               "functional_score_pct":95.0,"functional_points_got":19,"functional_denominator":20,
               "functional_ids":["F1","F2"],
               "weighted_score_pct":90.0,"points_got":65,"denominator":77,
               "valid":true,"validity_reasons":[],"contended":false,
               "wall_sec":1234.5,"completion_tokens":45678,"started":"2026-09-15T23:57:00Z"},
              {"run_id":"r2","task":"L2_one_endpoint","poolable":false,"valid":null},
              {"run_id":"r3","poolable":null}
            ]""";

    private static final String RUN_DETAIL_JSON = """
            {"run_id":"r1","results_dir":"/tmp/r1","task":"L3p_point_in_time","poolable":true,
             "manifest":{"provenance":{"model":"qwen","java_version":"21"},"usable_context":32000},
             "oracle":{"functional_ids":["F1"]},
             "metrics":{"per_task":{"T1":{"reported":"ok","done_verified":true,"requests":10,
                     "completion_tokens":100,"max_prompt":2000,"task_wall_sec":61.0,
                       "files_changed":2,"over_budget":false}},
                        "steps":{"plan":{"score_pct":100.0,"measured":true}}},
             "checks":[
               {"check_id":"F1","category":"functional","weight":1.0,"status":"pass","detail":null,"description":"F1 scenario"},
               {"check_id":"B1","category":"build","weight":4.0,"status":"fail","detail":"compile error","description":"gradle build"}
             ]}""";

    private static final String JOB_JSON = """
            {"id":"5","experiment_id":null,"arm":null,"repeat":null,"kind":"run","run_id":"r1",
             "argv":["--task=L1"],"status":"queued","blocked_reason":null,"priority":0,
             "pid":null,"exit_code":null,"cancel_requested":false,"stdout_path":"/tmp/x.log",
             "result_line":null,"enqueued_at":"2026-09-15 23:57:00","started_at":null,"finished_at":null}""";

    private static final String GROUPS_JSON = """
            {"ranked":[{"task":"L7_full_platform","model":"qwen","key_hash":"abc","mode":"orchestrated",
                        "run_ids":["r1","r2"],
                        "summary":{"k":6,"functional":{"mean":80.0,"ci90":[75.0,85.0],"n":6},
                                   "matrix":{"F1":{"pass_k":true,"pass_rate":1.0},"B1":{"pass_k":false,"pass_rate":0.4}}},
                        "printed":"k=6","refused":null}],
             "indicative":[]}""";

    private static final String EXPERIMENT_JSON = """
            {"id":"7","name":"he test","tag":"20260916-0000","template":"harness_effect",
             "params":{"arms":["orch","mono"]},"k":3,"status":"queued","comparison":null,
             "created_at":"2026-09-15 23:57:00","pinned_runner_sha":null,"pinned_oracle_sha":null,
             "jobs":[{"id":"5","arm":"orch","repeat":1,"run_id":"r1","status":"queued","result_line":null},
                     {"id":"6","arm":"mono","repeat":1,"run_id":"r2","status":"queued","result_line":null}]}""";

    private static final String PROVIDER_JSON = """
            {"id":"p1","name":"Nebius","provider_key":"nebius",
             "base_url":"https://api.tokenfactory.us-central1.nebius.com/v1",
             "default_model":"zai-org/GLM-5.3-Flash","has_api_key":true}""";

    // #108: the REAL shape BenchController.preflight() returns - the old async
    // {running, started_at, finished_at, results, error} fixture was the pre-port Python/FastAPI
    // service's contract, which this backend never implemented (masking that the client's DTO
    // and this fixture had quietly drifted from ace-service's actual response)
    private static final String PREFLIGHT_JSON = """
            {"checks":[{"check":"docker daemon","ok":true,"detail":"28.x","fatal":false},
                       {"check":"pinned JDK 21","ok":false,"detail":"none found","fatal":true}],
             "blocked":true,"verdict":"BLOCKED"}""";

    private static HttpServer server;
    private static ServiceClient client;
    private static final List<Captured> captured = new ArrayList<>();

    @BeforeAll
    static void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newFixedThreadPool(4));
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String uri = exchange.getRequestURI().toString();
            String body = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
            captured.add(new Captured(method, uri, body));

            switch (method + " " + uri) {
                // #108: ApiExceptionHandler's real shape - plain string detail, never a pydantic
                // array (that was the pre-port Python/FastAPI service's 422 validation-error shape,
                // which this backend's IllegalArgumentException -> 400 mapping never produces)
                case "GET /api/runs/bad400" -> respond(exchange, 400, "{\"detail\":\"harness must be ref or pi\"}");
                case "GET /api/runs/missing" -> respond(exchange, 404, "{\"detail\":\"run missing is not imported\"}");
                case "GET /api/jobs/30/events" -> respond(exchange, 200, """
                        event: step_started
                        data: {"type": "step_started", "step": "T1", "continuation": false, "source": "packs"}

                        event: session_started
                        data: {"session_id": "755478fc-aaaa-bbbb-cccc-1a5b10584e41", "reasoning_effort": "high"}

                        event: request
                        data: {"type": "request", "seq": 1, "ts": "t1", "status": 200, "latency_sec": 1.5, "ttft_sec": 0.5, "budget_spent_completion_tokens": 557, "client_aborted": false}

                        event: status
                        data: {"status": "succeeded", "pid": 99, "result_line": "all done"}

                        """);
                case "GET /api/jobs/31/events" -> respond(exchange, 200, """
                        event: broken
                        data: {not json

                        event: status
                        data: {"status": "running", "pid": 7}

                        """);
                case "GET /api/runs/r1/files/slow" -> {
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException e) {
                        currentThread().interrupt();
                    }
                    respond(exchange, 200, "late");
                }
                default -> respond(exchange, 200, route(method, uri, body));
            }
        });
        server.start();
        client = new ServiceClient(
                new ServiceProperties("http://127.0.0.1:" + server.getAddress().getPort(),
                        Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(1)),
                RestClient.builder());
    }

    /** The list endpoint never carries jobs — same experiment, jobs stripped. */
    private static String experimentListJson() {
        return "[" + EXPERIMENT_JSON.replaceFirst("(?s),\\s*\\\"jobs\\\".*$", "}") + "]";
    }

    /** Route → canned response for the happy paths. */
    private static String route(String method, String uri, String body) {
        if (uri.startsWith("/api/runs?") || "GET /api/runs".equals(method + " " + uri)) {
            return RUN_LIST_JSON;
        }
        if ("GET /api/runs/r1".equals(method + " " + uri)) return RUN_DETAIL_JSON;
        if ("GET /api/runs/r1/files/oracle.json".equals(method + " " + uri)) return "file content";
        if ("GET /api/runs/r1/files/a%20b.txt".equals(method + " " + uri)) return "spaced";
        if ("GET /api/runs/r1/files/empty.log".equals(method + " " + uri)) return "";
        if ("GET /api/jobs".equals(method + " " + uri)) return "[" + JOB_JSON + "]";
        if ("POST /api/jobs".equals(method + " " + uri)) return JOB_JSON;
        if ("POST /api/jobs/5/cancel".equals(method + " " + uri)) return JOB_JSON.replace("queued", "cancelled");
        if ("POST /api/jobs/5/requeue".equals(method + " " + uri)) return JOB_JSON;
        if ("POST /api/jobs/5/priority".equals(method + " " + uri)) return JOB_JSON;
        if ("GET /api/jobs/5".equals(method + " " + uri)) return JOB_JSON;
        if ("POST /api/jobs/5/pause".equals(method + " " + uri)) return JOB_JSON.replace("queued", "paused");
        if ("POST /api/jobs/5/pause-after-task".equals(method + " " + uri)) return JOB_JSON;
        if ("GET /api/jobs/5/plan".equals(method + " " + uri))
            return "{\"tasks\":[{\"order\":0,\"id\":\"T1\",\"title\":\"model the schema\",\"goal\":\"create the entities\","
                    + "\"deps\":[],\"implemented\":true,\"handoff_done\":false,\"reported_status\":\"partial\","
                    + "\"reported_detail\":\"schema done, validation still missing\"}],\"error\":null}";
        if ("GET /api/jobs/5/tasks/T1/prompt".equals(method + " " + uri))
            return "{\"started\":true,\"text\":\"Implement task T1 only.\\n\\n## Frozen API contract\"}";
        if ("GET /api/jobs/5/tasks/T1/diff".equals(method + " " + uri))
            return "{\"started\":true,\"finished\":true,\"before_sha\":\"aaa111\",\"after_sha\":\"bbb222\","
                    + "\"diff\":\"--- a/App.java\\n+++ b/App.java\\n+class App {}\",\"diff_truncated\":false,"
                    + "\"new_files\":[{\"path\":\"NewThing.java\",\"content\":\"class NewThing {}\",\"truncated\":false}],"
                    + "\"new_files_truncated\":false,\"error\":null}";
        if ("GET /api/jobs/5/tasks/T1/attempts".equals(method + " " + uri))
            return "[{\"task_id\":\"T1\",\"attempt_started\":\"2026-10-06T04:21:47Z\",\"attempt_ended\":\"2026-10-06T05:43:31Z\","
                    + "\"params\":{\"task_wall_sec\":20000,\"task_tokens\":0,\"max_turns\":400},\"overridden\":false,"
                    + "\"rc\":0,\"seconds\":4904.3,\"reported_status\":\"unfinished\",\"reported_detail\":\"budget exhausted\"}]";
        if ("POST /api/jobs/5/tasks/T1/restart".equals(method + " " + uri)) return JOB_JSON.replace("queued", "paused");
        if ("POST /api/jobs/5/tasks/T9/override".equals(method + " " + uri)) return JOB_JSON.replace("queued", "paused");
        if ("GET /api/jobs/5/sessions/p1_plan/prompt".equals(method + " " + uri))
            return "{\"started\":true,\"text\":\"Read task/PROMPT.md and docs/TASK_DEFINITION.md.\"}";
        if ("GET /api/jobs/5/sessions/p1_plan/diff".equals(method + " " + uri))
            return "{\"started\":true,\"finished\":false,\"before_sha\":\"ccc333\",\"after_sha\":\"\","
                    + "\"diff\":\"\",\"diff_truncated\":false,\"new_files\":[],\"new_files_truncated\":false,\"error\":null}";
        if ("POST /api/jobs/5/sessions/p1_plan/restart".equals(method + " " + uri)) return JOB_JSON.replace("queued", "paused");
        if ("GET /api/groups".equals(method + " " + uri)) return GROUPS_JSON;
        if ("POST /api/compare".equals(method + " " + uri)) {
            return body.contains("\"include_invalid\":true")
                    ? "{\"result\":null,\"printed\":\"refuse\",\"refused\":\"k < 5\"}"
                    : "{\"result\":{\"p\":0.4},\"printed\":\"Mann-Whitney\",\"refused\":null}";
        }
        if ("POST /api/import".equals(method + " " + uri)) {
            // the REAL shape: importer.import_all returns run-id lists, not counts
            return "{\"imported\":[\"r1\",\"r3\"],\"skipped\":[\"r2\"]}";
        }
        if ("POST /api/experiments".equals(method + " " + uri)) return EXPERIMENT_JSON;
        if ("GET /api/experiments/7".equals(method + " " + uri)) return EXPERIMENT_JSON;
        if (uri.equals("/api/experiments")) return experimentListJson();
        if (uri.equals("/api/preflight")) return PREFLIGHT_JSON;
        if (uri.equals("/api/models")) return "[\"Qwen3.6-27B-graft\",\"Qwen3.8-27B-graft\"]";
        if ("GET /api/providers".equals(method + " " + uri)) return "[" + PROVIDER_JSON + "]";
        if ("POST /api/providers".equals(method + " " + uri)) return PROVIDER_JSON;
        if ("PUT /api/providers/p1".equals(method + " " + uri)) return PROVIDER_JSON;
        if ("DELETE /api/providers/p1".equals(method + " " + uri)) return "";
        throw new IllegalStateException("unexpected " + method + " " + uri);
    }

    private static void respond(
            com.sun.net.httpserver.HttpExchange exchange,
            int status,
            String body
    ) throws IOException {
        byte[] bytes = body.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static Captured last() {
        return captured.get(captured.size() - 1);
    }

    @Test
    void runs_omitsBlankFiltersAndMapsSnakeCase() {
        List<Api.Run> runs = client.runs(null, null, null, null, null);
        assertEquals("/api/runs", last().uri(), "blank filters must produce no query string");
        assertEquals(3, runs.size());
        Api.Run first = runs.get(0);
        assertEquals("r1", first.run_id());
        assertEquals("L3p_point_in_time", first.task());
        assertTrue(first.poolable());
        assertEquals(95.0, first.functional_score_pct());
        assertEquals(List.of("F1", "F2"), first.functional_ids());
        assertNull(first.checks(), "the list endpoint carries no checks");
        Api.Run second = runs.get(1);
        assertNull(second.valid());
        // the service answers null when it cannot decide — must map to false, not fail the list
        assertFalse(runs.get(2).poolable());
    }

    @Test
    void runs_sendsEachFilterWhenSet() {
        client.runs("L7_full_platform", "qwen", "orchestrated", "true", "false");
        String uri = last().uri();
        assertTrue(uri.startsWith("/api/runs?"));
        for (String expected : new String[]{"task=L7_full_platform", "model=qwen", "mode=orchestrated",
                "valid=true", "poolable=false"}) {
            assertTrue(uri.contains(expected), uri + " must contain " + expected);
        }
    }

    @Test
    void runDetail_mapsChecksManifestOracleMetrics() {
        Api.Run run = client.run("r1");
        assertEquals(2, run.checks().size());
        assertEquals("F1", run.checks().get(0).check_id());
        assertNull(run.checks().get(0).detail());
        assertEquals("compile error", run.checks().get(1).detail());
        assertEquals("qwen", run.manifest().get("provenance").get("model").asText());
        assertTrue(run.oracle().has("functional_ids"));
        assertEquals(10, run.metrics().get("per_task").get("T1").get("requests").asInt());
        assertEquals(32000, run.manifest().get("usable_context").asInt());
    }

    @Test
    void enqueueJob_bodyShapeMatchesJobRequest() {
        Api.Job job = client.enqueueJob(Map.of("task", "L1", "handoff_notes", true, "model", "qwen"), 2);
        assertEquals("POST", last().method());
        assertEquals("/api/jobs", last().uri());
        JsonNode body = Json.MAPPER.readTree(last().body());
        assertEquals("L1", body.path("spec").path("task").asText());
        assertEquals("qwen", body.path("spec").path("model").asText());
        assertTrue(body.path("spec").path("handoff_notes").asBoolean());
        assertEquals(2, body.path("priority").asInt());
        assertEquals(3, body.path("spec").size(), "only the keys we sent travel the wire");
        assertEquals("5", job.id());
    }

    @Test
    void createExperiment_bodyShapeMatchesExperimentRequest() {
        Api.Experiment experiment = client.createExperiment("he test", "harness_effect",
                Map.of("model", "qwen", "arms", List.of("orch"), "parallel", 3), 3);
        assertEquals("POST", last().method());
        assertEquals("/api/experiments", last().uri());
        JsonNode body = Json.MAPPER.readTree(last().body());
        assertEquals("he test", body.path("name").asText());
        assertEquals("harness_effect", body.path("template").asText());
        assertEquals("qwen", body.path("params").path("model").asText());
        assertEquals("orch", body.path("params").path("arms").get(0).asText());
        assertEquals(3, body.path("params").path("parallel").asInt());
        assertEquals(3, body.path("k").asInt());
        assertEquals("7", experiment.id());
        assertEquals(2, experiment.jobs().size());
        assertEquals("orch", experiment.jobs().get(0).arm());
    }

    @Test
    void setPriority_postsToTheDedicatedPriorityPath() {
        Api.Job job = client.setPriority("5", 2);
        assertEquals("POST", last().method());
        assertEquals("/api/jobs/5/priority", last().uri());
        assertEquals(2, Json.MAPPER.readTree(last().body()).path("priority").asInt());
        assertEquals("5", job.id());
    }

    @Test
    void cancelAndRequeue_postCorrectPaths() {
        assertEquals("cancelled", client.cancel("5").status());
        assertEquals("POST /api/jobs/5/cancel", last().method() + " " + last().uri());
        assertEquals("queued", client.requeue("5").status());
        assertEquals("POST /api/jobs/5/requeue", last().method() + " " + last().uri());
    }

    @Test
    void pause_postsToTheDedicatedPausePath() {
        assertEquals("paused", client.pause("5").status());
        assertEquals("POST /api/jobs/5/pause", last().method() + " " + last().uri());
    }

    @Test
    void pauseAfterTask_postsToItsOwnDedicatedPath() {
        client.pauseAfterTask("5");
        assertEquals("POST /api/jobs/5/pause-after-task", last().method() + " " + last().uri());
    }

    @Test
    void jobPlan_mapsOrderedTasksWithGoalAndDeps() {
        final var plan = client.jobPlan("5");
        assertEquals("GET /api/jobs/5/plan", last().method() + " " + last().uri());
        assertEquals(1, plan.tasks().size());
        assertEquals("T1", plan.tasks().get(0).id());
        assertEquals("create the entities", plan.tasks().get(0).goal());
        assertTrue(plan.tasks().get(0).implemented());
        assertFalse(plan.tasks().get(0).handoff_done());
        assertEquals("partial", plan.tasks().get(0).reported_status());
        assertEquals("schema done, validation still missing", plan.tasks().get(0).reported_detail());
    }

    @Test
    void taskPrompt_mapsStartedAndText() {
        final var prompt = client.taskPrompt("5", "T1");
        assertEquals("GET /api/jobs/5/tasks/T1/prompt", last().method() + " " + last().uri());
        assertTrue(prompt.started());
        assertTrue(prompt.text().contains("Frozen API contract"));
    }

    @Test
    void taskDiff_mapsFinishedShasDiffAndNewFiles() {
        final var diff = client.taskDiff("5", "T1");
        assertEquals("GET /api/jobs/5/tasks/T1/diff", last().method() + " " + last().uri());
        assertTrue(diff.started());
        assertTrue(diff.finished());
        assertEquals("aaa111", diff.before_sha());
        assertEquals("bbb222", diff.after_sha());
        assertTrue(diff.diff().contains("+class App {}"));
        assertEquals(1, diff.new_files().size());
        assertEquals("NewThing.java", diff.new_files().get(0).path());
        assertTrue(diff.new_files().get(0).content().contains("class NewThing"));
    }

    @Test
    void taskAttempts_mapsParamsAndOutcomePerAttempt() {
        final var attempts = client.taskAttempts("5", "T1");
        assertEquals("GET /api/jobs/5/tasks/T1/attempts", last().method() + " " + last().uri());
        assertEquals(1, attempts.size());
        final var a = attempts.get(0);
        assertEquals("T1", a.task_id());
        assertEquals(20000, ((Number) a.params().get("task_wall_sec")).intValue());
        assertFalse(a.overridden());
        assertEquals(0, a.rc());
        assertEquals("unfinished", a.reported_status());
        assertEquals("budget exhausted", a.reported_detail());
    }

    @Test
    void restartTask_postsOverridesAndReturnsTheUpdatedJob() {
        final var job = client.restartTask("5", "T1", Map.of("task_wall_sec", 40000));
        assertEquals("POST /api/jobs/5/tasks/T1/restart", last().method() + " " + last().uri());
        assertEquals(40000, Json.MAPPER.readTree(last().body()).path("overrides").path("task_wall_sec").asInt());
        assertEquals("paused", job.status());
    }

    @Test
    void setPendingTaskOverride_postsOverridesToTheOverridePathNotRestart() {
        final var job = client.setPendingTaskOverride("5", "T9", Map.of("judge_enabled", true, "budget_rescue_enabled", true));
        assertEquals("POST /api/jobs/5/tasks/T9/override", last().method() + " " + last().uri());
        assertTrue(Json.MAPPER.readTree(last().body()).path("overrides").path("judge_enabled").asBoolean());
        assertTrue(Json.MAPPER.readTree(last().body()).path("overrides").path("budget_rescue_enabled").asBoolean());
        assertEquals("paused", job.status());
    }

    @Test
    void sessionPrompt_hitsTheSessionsPathNotTheTasksOne() {
        final var prompt = client.sessionPrompt("5", "p1_plan");
        assertEquals("GET /api/jobs/5/sessions/p1_plan/prompt", last().method() + " " + last().uri());
        assertTrue(prompt.started());
        assertTrue(prompt.text().contains("TASK_DEFINITION.md"));
    }

    @Test
    void sessionDiff_mapsTheInProgressShape() {
        final var diff = client.sessionDiff("5", "p1_plan");
        assertEquals("GET /api/jobs/5/sessions/p1_plan/diff", last().method() + " " + last().uri());
        assertTrue(diff.started());
        assertFalse(diff.finished());
        assertEquals("ccc333", diff.before_sha());
    }

    @Test
    void restartSession_postsOverridesAndReturnsTheUpdatedJob() {
        final var job = client.restartSession("5", "p1_plan", Map.of("max_turns", 600));
        assertEquals("POST /api/jobs/5/sessions/p1_plan/restart", last().method() + " " + last().uri());
        assertEquals(600, Json.MAPPER.readTree(last().body()).path("overrides").path("max_turns").asInt());
        assertEquals("paused", job.status());
    }

    @Test
    void groups_mapsRankedIndicativeAndSummary() {
        Api.GroupResponse groups = client.groups();
        assertEquals(1, groups.ranked().size());
        assertEquals(0, groups.indicative().size());
        Api.Group group = groups.ranked().get(0);
        assertEquals(6, group.summary().k());
        assertEquals(80.0, group.summary().functional().mean());
        assertEquals(75.0, group.summary().functional().ci90().get(0));
        assertTrue(group.summary().matrix().get("F1").pass_k());
        assertEquals(0.4, group.summary().matrix().get("B1").pass_rate());
        assertEquals(List.of("r1", "r2"), group.run_ids());
        assertNull(group.refused());
    }

    @Test
    void compare_postsSpecAndMapsBothOutcomes() {
        Api.CompareResponse response = client.compare(new Api.CompareRequest(
                List.of("r1"), List.of("r2"), "functional", false, false, false, false));
        JsonNode body = Json.MAPPER.readTree(last().body());
        assertEquals("r1", body.path("a").get(0).asText());
        assertEquals("r2", body.path("b").get(0).asText());
        assertEquals("functional", body.path("metric").asText());
        assertFalse(body.path("model_ab").asBoolean());
        assertFalse(body.path("allow_partial").asBoolean());
        assertFalse(body.path("include_invalid").asBoolean());
        assertFalse(body.path("allow_budget_mismatch").asBoolean());
        assertEquals("Mann-Whitney", response.printed());
        assertNull(response.refused());
        assertEquals(0.4, response.result().path("p").asDouble());

        Api.CompareResponse refused = client.compare(new Api.CompareRequest(
                List.of("r1"), List.of("r2"), "functional", false, false, true, false));
        assertEquals("k < 5", refused.refused());
        assertTrue(refused.result() == null || refused.result().isNull(),
                "a JSON null JsonNode deserializes to NullNode, not Java null");
    }

    @Test
    void importAll_mapsRunIdListsNotCounts() {
        Api.ImportResult result = client.importAll();
        assertEquals("POST /api/import", last().method() + " " + last().uri());
        assertEquals(List.of("r1", "r3"), result.imported(),
                "importer.import_all returns the run-id lists, not counts — the 2026-09-16 rescan bug");
        assertEquals(List.of("r2"), result.skipped());
    }

    @Test
    void jobs_listAndDetailMapStatusFields() {
        List<Api.Job> jobs = client.jobs();
        assertEquals(1, jobs.size());
        assertEquals(List.of("--task=L1"), jobs.get(0).argv());
        assertFalse(jobs.get(0).cancel_requested());
        assertEquals("queued", client.job("5").status());
    }

    @Test
    void experiments_listAndDetail() {
        List<Api.Experiment> experiments = client.experiments();
        assertEquals(1, experiments.size());
        assertNull(experiments.get(0).jobs(), "the list endpoint carries no jobs");
        Api.Experiment detail = client.experiment("7");
        assertEquals("7", detail.id());
        assertEquals(2, detail.jobs().size());
        assertEquals("mono", detail.jobs().get(1).arm());
    }

    @Test
    void models_mapsTheModelServerList() {
        assertEquals(List.of("Qwen3.6-27B-graft", "Qwen3.8-27B-graft"), client.models());
        assertEquals("GET /api/models", last().method() + " " + last().uri());
    }

    @Test
    void preflight_isOneSynchronousGetCall() {
        Api.PreflightState state = client.preflight();
        assertEquals("GET /api/preflight", last().method() + " " + last().uri());
        assertTrue(state.blocked());
        assertEquals("BLOCKED", state.verdict());
        assertEquals(2, state.checks().size());
        assertEquals("docker daemon", state.checks().get(0).check());
        assertTrue(state.checks().get(0).ok());
        assertFalse(state.checks().get(1).ok());
        assertTrue(state.checks().get(1).fatal());
    }

    /** #178: preflight() drives a real gradle build+test and must survive well past the ORDINARY
     *  read timeout every other call is bound by - a dedicated client/server pair, not the shared
     *  one above, so this doesn't have to slow down every other test in this class. */
    @Test
    void preflight_survivesPastTheOrdinaryReadTimeoutUnderItsOwnLongerBudget() throws IOException {
        final var slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowServer.setExecutor(Executors.newFixedThreadPool(2));
        slowServer.createContext("/api/preflight", exchange -> {
            try {
                Thread.sleep(1500);   // longer than the 500ms ordinary readTimeout below
            } catch (InterruptedException e) {
                currentThread().interrupt();
            }
            respond(exchange, 200, PREFLIGHT_JSON);
        });
        slowServer.start();
        try {
            final var slowClient = new ServiceClient(
                    new ServiceProperties("http://127.0.0.1:" + slowServer.getAddress().getPort(),
                            Duration.ofSeconds(1), Duration.ofMillis(500), Duration.ofSeconds(3)),
                    RestClient.builder());
            final var state = slowClient.preflight();   // must not throw a read-timeout
            assertTrue(state.blocked());
        } finally {
            slowServer.stop(0);
        }
    }

    /** The converse of the test above: confirms the 1.5s delay really would have failed under the
     *  ordinary 500ms budget, so the success above is evidence of the longer timeout actually
     *  applying - not of the delay being too short to matter either way. */
    @Test
    void preflight_wouldHaveTimedOutUnderTheOrdinaryReadTimeoutBudget() throws IOException {
        final var slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowServer.setExecutor(Executors.newFixedThreadPool(2));
        slowServer.createContext("/api/preflight", exchange -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                currentThread().interrupt();
            }
            respond(exchange, 200, PREFLIGHT_JSON);
        });
        slowServer.start();
        try {
            final var shortClient = new ServiceClient(
                    new ServiceProperties("http://127.0.0.1:" + slowServer.getAddress().getPort(),
                            Duration.ofSeconds(1), Duration.ofMillis(500), Duration.ofMillis(500)),
                    RestClient.builder());
            assertThrows(ResourceAccessException.class, shortClient::preflight);
        } finally {
            slowServer.stop(0);
        }
    }

    @Test
    void runFileText_fetchesContentAndEncodesSegments() {
        assertEquals("file content", client.runFileText("r1", "oracle.json"));
        assertEquals("/api/runs/r1/files/oracle.json", last().uri());
        assertEquals("spaced", client.runFileText("r1", "a b.txt"));
        assertEquals("/api/runs/r1/files/a%20b.txt", last().uri(), "spaces are %20-encoded per segment");
    }

    @Test
    void runFileText_returnsEmptyStringNotNullForAGenuinelyEmptyFile() {
        // RestClient.body(String.class) returns null, not "", for a 0-byte response body - a
        // real, valid case for a run file (e.g. a verify log with nothing to report) that every
        // caller (FileViewerView.format() included) needs as a non-null String
        assertEquals("", client.runFileText("r1", "empty.log"));
    }

    @Test
    void http400_surfacesTheDetailStringThroughErrorText() {
        RestClientResponseException e = assertThrows(RestClientResponseException.class,
                () -> client.run("bad400"));
        assertEquals("harness must be ref or pi", client.errorText(e));
    }

    @Test
    void http404_surfacesJobErrorDetailString() {
        RestClientResponseException e = assertThrows(RestClientResponseException.class,
                () -> client.run("missing"));
        assertEquals("run missing is not imported", client.errorText(e));
    }

    @Test
    void readTimeout_failsFastWithinBudget() {
        long start = nanoTime();
        assertThrows(ResourceAccessException.class, () -> client.runFileText("r1", "slow"));
        long elapsedMs = (nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 2500, "must fail within the 1s read timeout, took " + elapsedMs + "ms");
    }

    /** The live panel's transport: the SSE stream the Jinja page's EventSource uses. */
    @Test
    void streamJobEvents_deliversParsedEventsUntilStreamEnd() throws Exception {
        List<SseEvent> received = new java.util.ArrayList<>();
        client.streamJobEvents("30", received::add); // returns when the stub stream ends
        assertEquals(4, received.size());
        assertEquals("step_started", received.get(0).type());
        assertEquals("T1", received.get(0).data().path("step").asText());
        assertEquals("session_started", received.get(1).type());
        assertEquals("request", received.get(2).type());
        assertEquals(557, received.get(2).data().path("budget_spent_completion_tokens").intValue());
        assertEquals("status", received.get(3).type());
        assertEquals("all done", received.get(3).data().path("result_line").asText());
    }

    @Test
    void streamJobEvents_throwingFromTheConsumerAbortsTheConnection() {
        List<SseEvent> seen = new java.util.ArrayList<>();
        assertThrows(RuntimeException.class, () -> client.streamJobEvents("30", event -> {
            seen.add(event);
            throw new IllegalStateException("view detached");
        }));
        assertEquals(1, seen.size(), "the abort happens on the first delivered event");
    }

    /** A malformed block mid-stream is skipped, not fatal — the stream continues. */
    @Test
    void streamJobEvents_skipsMalformedBlockInsideStream() throws Exception {
        List<SseEvent> received = new java.util.ArrayList<>();
        client.streamJobEvents("31", received::add);
        assertEquals(1, received.size(), "only the well-formed block is delivered");
        assertEquals("status", received.get(0).type());
        assertEquals(7, received.get(0).data().path("pid").intValue());
    }

    @Test
    void providers_parsesTheListResponse() {
        List<Api.Provider> providers = client.providers();
        assertEquals("GET", last().method());
        assertEquals("/api/providers", last().uri());
        assertEquals(1, providers.size());
        assertEquals("nebius", providers.get(0).provider_key());
        assertEquals("zai-org/GLM-5.3-Flash", providers.get(0).default_model());
        assertTrue(providers.get(0).has_api_key());
    }

    @Test
    void createProvider_bodyShapeMatchesRequest() {
        Api.Provider provider = client.createProvider("Nebius", "nebius",
                "https://api.tokenfactory.us-central1.nebius.com/v1", "sk-test", "zai-org/GLM-5.3-Flash");
        assertEquals("POST", last().method());
        assertEquals("/api/providers", last().uri());
        JsonNode body = Json.MAPPER.readTree(last().body());
        assertEquals("Nebius", body.path("name").asText());
        assertEquals("nebius", body.path("provider_key").asText());
        assertEquals("sk-test", body.path("api_key").asText());
        assertEquals("zai-org/GLM-5.3-Flash", body.path("default_model").asText());
        assertEquals("p1", provider.id());
    }

    /** The one invariant the whole "apiKey == null means leave unchanged" convention depends on:
     *  a null apiKey must not even APPEAR in the request body, or the backend could not tell
     *  "unchanged" apart from "explicitly set to null/blank" on its own end. */
    @Test
    void updateProvider_omitsApiKeyFieldEntirelyWhenNull() {
        client.updateProvider("p1", "Nebius", "nebius", "https://api.tokenfactory.us-central1.nebius.com/v1", null, "zai-org/GLM-5.3-Flash");
        assertEquals("PUT", last().method());
        assertEquals("/api/providers/p1", last().uri());
        JsonNode body = Json.MAPPER.readTree(last().body());
        assertFalse(body.has("api_key"), "a null apiKey must be omitted from the body, not sent as JSON null");
    }

    @Test
    void updateProvider_sendsABlankApiKeyToClearIt() {
        client.updateProvider("p1", "Nebius", "nebius", "https://api.tokenfactory.us-central1.nebius.com/v1", "", "zai-org/GLM-5.3-Flash");
        JsonNode body = Json.MAPPER.readTree(last().body());
        assertEquals("", body.path("api_key").asText());
    }

    @Test
    void deleteProvider_sendsADeleteToTheProvidersPath() {
        client.deleteProvider("p1");
        assertEquals("DELETE", last().method());
        assertEquals("/api/providers/p1", last().uri());
    }
}
