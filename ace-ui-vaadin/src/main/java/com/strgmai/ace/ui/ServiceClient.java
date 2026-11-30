package com.strgmai.ace.ui;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.MediaType.APPLICATION_JSON;

/**
 * Thin typed client for ace-service's JSON API. Blocking calls are
 * fine here: it is a local, single-operator service — but they are always bounded
 * by the configured connect/read timeouts (S-1), never unbounded.
 *
 * Serializable (V-3): the wire handle is transient and rebuilt on deserialization
 * from the properties, so a Vaadin UI session can be persisted and restored without
 * leaving views holding a dead/null client.
 */
@Component
public class ServiceClient implements Serializable {

    private static final long serialVersionUID = 1L;

    private final ServiceProperties properties;
    private final String baseUrl;
    private transient RestClient http;
    // #178: preflight() alone needs a much longer read timeout (a real gradle build+test, not a
    // fast REST round-trip) - a separate client, built the same way but with its own timeout,
    // rather than letting one slow endpoint's budget apply to every other call too.
    private transient RestClient preflightHttp;
    private transient HttpClient sseClient;

    /** Production constructor: Boot's auto-configured RestClient.Builder is injected. */
    public ServiceClient(final ServiceProperties properties, final RestClient.Builder builder) {
        this.properties = properties;
        this.baseUrl = properties.baseUrl();
        this.http = build(properties, properties.readTimeout(), builder);
        this.preflightHttp = build(properties, properties.preflightReadTimeout(), builder);
        this.sseClient = HttpClient.newBuilder() // no read timeout: SSE is long-lived
                .connectTimeout(properties.connectTimeout())
                .build();
    }

    private static RestClient build(
            final ServiceProperties properties,
            final Duration readTimeout,
            final RestClient.Builder builder
    ) {
        final var jdk = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .build();
        final var factory = new JdkClientHttpRequestFactory(jdk);
        factory.setReadTimeout(readTimeout);
        return builder.clone() // never mutate the injected prototype (mock/test seam stays intact)
                .baseUrl(properties.baseUrl())
                .requestFactory(factory)
                .messageConverters(cs -> {
                    // C-9: one shared mapper for the whole app — replace the framework-default
                    // Jackson converter so the lenient null-to-primitive setting applies here.
                    cs.removeIf(c -> c instanceof JacksonJsonHttpMessageConverter);
                    cs.add(new JacksonJsonHttpMessageConverter(Json.MAPPER)); // appended, so text/plain converters keep winning for String targets
                })
                .build();
    }

    private void readObject(final ObjectInputStream in) throws IOException, ClassNotFoundException {
        in.defaultReadObject();
        http = build(properties, properties.readTimeout(), RestClient.builder());
        preflightHttp = build(properties, properties.preflightReadTimeout(), RestClient.builder());
        sseClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .build();
    }

    public String baseUrl() {
        return baseUrl;
    }

    public List<Api.Run> runs(
            final String task,
            final String model,
            final String mode,
            final String valid,
            final String poolable
    ) {
        return http.get()
                .uri(b -> b.path("/api/runs")
                        .queryParamIfPresent("task", blankToNone(task))
                        .queryParamIfPresent("model", blankToNone(model))
                        .queryParamIfPresent("mode", blankToNone(mode))
                        .queryParamIfPresent("valid", blankToNone(valid))
                        .queryParamIfPresent("poolable", blankToNone(poolable))
                        .build())
                .retrieve()
                .body(new ParameterizedTypeReference<List<Api.Run>>() {
                });
    }

    public Api.Run run(final String runId) {
        return http.get().uri("/api/runs/{id}", runId).retrieve().body(Api.Run.class);
    }

    /** #270: the run's own file list, served through the API instead of FilesBrowser reading the
     *  filesystem directly (which assumed ace-ui-vaadin is colocated with ace-service). */
    public List<Api.RunFile> runFiles(final String runId) {
        return http.get().uri("/api/runs/{id}/files", runId).retrieve().body(new ParameterizedTypeReference<List<Api.RunFile>>() {
        });
    }

    /** Whatever the model server currently serves, per GET /api/models — an empty list (not an
     *  error) when the model server is unreachable, the same fallback the endpoint itself uses. */
    public List<String> models() {
        return http.get().uri("/api/models").retrieve().body(new ParameterizedTypeReference<List<String>>() {
        });
    }

    /** Every rung tasks/ladder.json declares, per GET /api/tasks - every valid --task value, not
     *  just ones a run has already used. */
    public List<String> tasks() {
        return http.get().uri("/api/tasks").retrieve().body(new ParameterizedTypeReference<List<String>>() {
        });
    }

    /** Every rung's own description/budget/denominator/checks, per GET /api/tasks/details - lets
     *  the New Job form show what a rung actually tests once picked. */
    public List<Api.RungDetail> taskDetails() {
        return http.get().uri("/api/tasks/details").retrieve().body(new ParameterizedTypeReference<List<Api.RungDetail>>() {
        });
    }

    public Api.GroupResponse groups() {
        return http.get().uri("/api/groups").retrieve().body(Api.GroupResponse.class);
    }

    public List<Api.Provider> providers() {
        return http.get().uri("/api/providers").retrieve().body(new ParameterizedTypeReference<List<Api.Provider>>() {
        });
    }

    /** `apiKey` null means "leave it unchanged" on an update, blank means "clear it" - the LLM
     *  Providers edit dialog's own API-key field always starts blank, so it has no third way to
     *  say "I didn't touch this field" versus "I want it cleared" without that distinction. */
    public Api.Provider createProvider(
            final String name,
            final String providerKey,
            final String baseUrl,
            final String apiKey,
            final String defaultModel
    ) {
        final var body = new java.util.LinkedHashMap<String, Object>();
        body.put("name", name);
        body.put("provider_key", providerKey);
        body.put("base_url", baseUrl);
        body.put("api_key", apiKey);
        body.put("default_model", defaultModel);
        return http.post().uri("/api/providers")
                .contentType(APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(Api.Provider.class);
    }

    public Api.Provider updateProvider(
            final String id,
            final String name,
            final String providerKey,
            final String baseUrl,
            final String apiKey,
            final String defaultModel
    ) {
        final var body = new java.util.LinkedHashMap<String, Object>();
        body.put("name", name);
        body.put("provider_key", providerKey);
        body.put("base_url", baseUrl);
        if (apiKey != null) body.put("api_key", apiKey);   // omitted entirely, not just null, when unchanged
        body.put("default_model", defaultModel);
        return http.put().uri("/api/providers/{id}", id)
                .contentType(APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(Api.Provider.class);
    }

    public void deleteProvider(final String id) {
        http.delete().uri("/api/providers/{id}", id).retrieve().toBodilessEntity();
    }

    /** Live model list for one registered provider, per GET /api/providers/{id}/models. Throws
     *  (not an empty-list fallback) on failure - the model server's own models() call above treats
     *  "unreachable" as empty because that's its one, expected failure mode; an external provider
     *  can fail for many different reasons (no/bad key, unsupported endpoint), each worth showing
     *  to the operator via errorText() rather than collapsing into the same silent empty list. */
    public List<String> providerModels(final String providerId) {
        return http.get().uri("/api/providers/{id}/models", providerId)
                .retrieve().body(new ParameterizedTypeReference<List<String>>() {
                });
    }

    public Api.CompareResponse compare(final Api.CompareRequest request) {
        return http.post().uri("/api/compare")
                .contentType(APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(Api.CompareResponse.class);
    }

    public Api.MatchTasksResponse matchTasks(
            final String a,
            final String b,
            final Api.MatchTasksRequest request
    ) {
        return http.post().uri("/api/runs/{a}/compare/{b}/match-tasks", a, b)
                .contentType(APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(Api.MatchTasksResponse.class);
    }

    public Api.ImportResult importAll() {
        return http.post().uri("/api/import").retrieve().body(Api.ImportResult.class);
    }

    public List<Api.Job> jobs() {
        return http.get().uri("/api/jobs").retrieve().body(new ParameterizedTypeReference<List<Api.Job>>() {
        });
    }

    public Api.Job job(final String jobId) {
        return http.get().uri("/api/jobs/{id}", jobId).retrieve().body(Api.Job.class);
    }

    public Api.Job cancel(final String jobId) {
        return http.post().uri("/api/jobs/{id}/cancel", jobId).retrieve().body(Api.Job.class);
    }

    public Api.Job pause(final String jobId) {
        return http.post().uri("/api/jobs/{id}/pause", jobId).retrieve().body(Api.Job.class);
    }

    /** The gentler alternative to pause() above: for a running job, the pause only takes effect
     *  once the task currently in progress actually finishes, rather than immediately - which can
     *  discard real, in-progress agent work. */
    public Api.Job pauseAfterTask(final String jobId) {
        return http.post().uri("/api/jobs/{id}/pause-after-task", jobId).retrieve().body(Api.Job.class);
    }

    public Api.PlanResponse jobPlan(final String jobId) {
        return http.get().uri("/api/jobs/{id}/plan", jobId).retrieve().body(Api.PlanResponse.class);
    }

    public Api.TaskPrompt taskPrompt(final String jobId, final String taskId) {
        return http.get().uri("/api/jobs/{id}/tasks/{taskId}/prompt", jobId, taskId).retrieve().body(Api.TaskPrompt.class);
    }

    public Api.TaskDiff taskDiff(final String jobId, final String taskId) {
        return http.get().uri("/api/jobs/{id}/tasks/{taskId}/diff", jobId, taskId).retrieve().body(Api.TaskDiff.class);
    }

    public List<Api.TaskAttempt> taskAttempts(final String jobId, final String taskId) {
        return http.get().uri("/api/jobs/{id}/tasks/{taskId}/attempts", jobId, taskId)
                .retrieve().body(new ParameterizedTypeReference<List<Api.TaskAttempt>>() {
                });
    }

    public List<Api.JudgeCheckpoint> taskJudge(final String jobId, final String taskId) {
        return http.get().uri("/api/jobs/{id}/tasks/{taskId}/judge", jobId, taskId)
                .retrieve().body(new ParameterizedTypeReference<List<Api.JudgeCheckpoint>>() {
                });
    }

    /** #355: the Stats tab's own data - a heterogeneous bag of mostly-optional fields (verification/
     *  wrap-up/rescue/handoff only when they actually fired, check_score/compaction_overhead only
     *  once the whole run is scored), read as a raw tree rather than a large, mostly-null record -
     *  same reasoning Api.Run.metrics() already follows for the same kind of response shape. */
    public JsonNode taskStats(final String jobId, final String taskId) {
        return http.get().uri("/api/jobs/{id}/tasks/{taskId}/stats", jobId, taskId).retrieve().body(JsonNode.class);
    }

    /** #472/#475: the finished-run counterparts of the six taskXxx() methods above, hitting
     *  BenchController's own /api/runs/{runId}/tasks/{taskId}/... siblings - used by RunTaskDialog
     *  so a finished run's own per-task dialog gets the same prompt/diff/history/judge/stats/
     *  transcript detail the live job page already has, with no job UUID involved at all. */
    public Api.TaskPrompt runTaskPrompt(final String runId, final String taskId) {
        return http.get().uri("/api/runs/{runId}/tasks/{taskId}/prompt", runId, taskId).retrieve().body(Api.TaskPrompt.class);
    }

    public Api.TaskDiff runTaskDiff(final String runId, final String taskId) {
        return http.get().uri("/api/runs/{runId}/tasks/{taskId}/diff", runId, taskId).retrieve().body(Api.TaskDiff.class);
    }

    public List<Api.TaskAttempt> runTaskAttempts(final String runId, final String taskId) {
        return http.get().uri("/api/runs/{runId}/tasks/{taskId}/attempts", runId, taskId)
                .retrieve().body(new ParameterizedTypeReference<List<Api.TaskAttempt>>() {
                });
    }

    public List<Api.JudgeCheckpoint> runTaskJudge(final String runId, final String taskId) {
        return http.get().uri("/api/runs/{runId}/tasks/{taskId}/judge", runId, taskId)
                .retrieve().body(new ParameterizedTypeReference<List<Api.JudgeCheckpoint>>() {
                });
    }

    public JsonNode runTaskStats(final String runId, final String taskId) {
        return http.get().uri("/api/runs/{runId}/tasks/{taskId}/stats", runId, taskId).retrieve().body(JsonNode.class);
    }

    public Api.TaskTranscript runTaskTranscript(final String runId, final String taskId) {
        return http.get().uri("/api/runs/{runId}/tasks/{taskId}/transcript", runId, taskId).retrieve().body(Api.TaskTranscript.class);
    }

    /** Sends an operator's own steering message for this task - queued, delivered at the agent's
     *  own next turn boundary (see BenchController.intervene()/RunBench.buildJudgeCheckpoint()). */
    public void sendIntervention(final String jobId, final String taskId, final String text) {
        http.post().uri("/api/jobs/{id}/tasks/{taskId}/intervene", jobId, taskId)
                .contentType(APPLICATION_JSON)
                .body(Map.of("text", text))
                .retrieve()
                .toBodilessEntity();
    }

    /** #263: prepares a paused job to redo taskId (and every task after it) on its next resume -
     *  the caller still has to POST requeue() afterward, same split as pause()/requeue() already
     *  have server-side. */
    public Api.Job restartTask(
            final String jobId,
            final String taskId,
            final Map<String, Object> overrides
    ) {
        return http.post().uri("/api/jobs/{id}/tasks/{taskId}/restart", jobId, taskId)
                .contentType(APPLICATION_JSON)
                .body(Map.of("overrides", overrides))
                .retrieve()
                .body(Api.Job.class);
    }

    /** #321: the pre-run counterpart of restartTask() - for a task that hasn't started yet, so
     *  there is nothing to discard and no requeue() needed to make it "take" on this same attempt
     *  (it already hasn't run). */
    public Api.Job setPendingTaskOverride(
            final String jobId,
            final String taskId,
            final Map<String, Object> overrides
    ) {
        return http.post().uri("/api/jobs/{id}/tasks/{taskId}/override", jobId, taskId)
                .contentType(APPLICATION_JSON)
                .body(Map.of("overrides", overrides))
                .retrieve()
                .body(Api.Job.class);
    }

    /** #264: the phase-session counterpart of taskPrompt()/taskDiff()/restartTask() - Definition/
     *  Plan/Parallel plan have no task id, scoped to the Live sessions table's own click-through
     *  dialog instead of the plan table's. */
    public Api.TaskPrompt sessionPrompt(final String jobId, final String name) {
        return http.get().uri("/api/jobs/{id}/sessions/{name}/prompt", jobId, name).retrieve().body(Api.TaskPrompt.class);
    }

    public Api.TaskDiff sessionDiff(final String jobId, final String name) {
        return http.get().uri("/api/jobs/{id}/sessions/{name}/diff", jobId, name).retrieve().body(Api.TaskDiff.class);
    }

    public Api.Job restartSession(
            final String jobId,
            final String name,
            final Map<String, Object> overrides
    ) {
        return http.post().uri("/api/jobs/{id}/sessions/{name}/restart", jobId, name)
                .contentType(APPLICATION_JSON)
                .body(Map.of("overrides", overrides))
                .retrieve()
                .body(Api.Job.class);
    }

    /** POST /api/jobs — enqueue a run; spec maps 1:1 onto the service's RunSpec (snake_case flags). */
    public Api.Job enqueueJob(final Map<String, Object> spec, final int priority) {
        return http.post().uri("/api/jobs")
                .contentType(APPLICATION_JSON)
                .body(Map.of("spec", spec, "priority", priority))
                .retrieve()
                .body(Api.Job.class);
    }

    public Api.Job requeue(final String jobId) {
        return http.post().uri("/api/jobs/{id}/requeue", jobId).retrieve().body(Api.Job.class);
    }

    public Api.Job setPriority(final String jobId, final int priority) {
        // #108: BenchController only exposes POST /api/jobs/{id}/priority, not PATCH /api/jobs/{id}
        return http.post().uri("/api/jobs/{id}/priority", jobId)
                .contentType(APPLICATION_JSON)
                .body(Map.of("priority", priority))
                .retrieve()
                .body(Api.Job.class);
    }

    public List<Api.Experiment> experiments() {
        return http.get().uri("/api/experiments").retrieve().body(new ParameterizedTypeReference<List<Api.Experiment>>() {
        });
    }

    public Api.Experiment experiment(final String experimentId) {
        return http.get().uri("/api/experiments/{id}", experimentId).retrieve().body(Api.Experiment.class);
    }

    /** POST /api/experiments — enqueue a whole experiment; params per template (experiments.py TEMPLATE_PARAMS). */
    public Api.Experiment createExperiment(
            final String name,
            final String template,
            final Map<String, Object> params,
            final int k
    ) {
        final var body = new java.util.LinkedHashMap<String, Object>();
        body.put("name", name);
        body.put("template", template);
        body.put("params", params);
        body.put("k", k);
        return http.post().uri("/api/experiments")
                .contentType(APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(Api.Experiment.class);
    }

    /** GET /api/preflight — synchronous: runs every check and returns the final result in one
     *  call. Uses preflightHttp's own longer read timeout (#178), not the ordinary one. */
    public Api.PreflightState preflight() {
        return preflightHttp.get().uri("/api/preflight").retrieve().body(Api.PreflightState.class);
    }

    /**
     * GET /api/runs/{runId}/files/{path} — raw file content from the run's results dir.
     * Each path segment is URL-encoded (J-1), so spaces, %, and non-ASCII are safe.
     */
    public String runFileText(final String runId, final String relativePath) {
        if (relativePath.matches(".*[?#].*") || relativePath.contains("..")) {
            throw new IllegalArgumentException("unsafe file path: " + relativePath);
        }
        final var uri = URI.create(baseUrl + "/api/runs/" + encodeSegment(runId) + "/files/"
                + encodePath(relativePath));
        // RestClient's body(String.class) returns null (not "") for a genuinely empty response body -
        // a 0-byte run file is a real, valid case (e.g. a verify log with nothing to report), and every
        // caller downstream (FileViewerView.format() included) assumes a non-null String
        final String body = http.get().uri(uri).retrieve().body(String.class);
        return body == null ? "" : body;
    }

    static String encodePath(final String relativePath) {
        final var sb = new StringBuilder();
        for (final var segment : relativePath.split("/")) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(encodeSegment(segment));
        }
        return sb.toString();
    }

    static String encodeSegment(final String segment) {
        return java.net.URLEncoder.encode(segment, UTF_8)
                .replace("+", "%20");
    }

    /**
     * Blocking consumption of the service's SSE stream (/api/jobs/{id}/events — the Java
     * port of the endpoint the Jinja page's EventSource uses). Each parsed event is handed to {@code onEvent};
     * returns when the server ends the stream (terminal job). Throwing from {@code onEvent}
     * aborts the connection — that is the page's detach path.
     */
    public void streamJobEvents(
            final String jobId,
            final Consumer<SseEvent> onEvent
    ) throws IOException, InterruptedException {
        streamSse(baseUrl + "/api/jobs/" + jobId + "/events", onEvent);
    }

    /**
     * Blocking consumption of a task's own live transcript stream
     * (/api/jobs/{id}/tasks/{taskId}/transcript) - the operator-facing "Live" tab's data
     * source. Same shape/semantics as {@link #streamJobEvents}, just scoped to one task.
     */
    public void streamTaskTranscript(
            final String jobId,
            final String taskId,
            final Consumer<SseEvent> onEvent
    ) throws IOException, InterruptedException {
        streamSse(baseUrl + "/api/jobs/" + jobId + "/tasks/" + encodeSegment(taskId) + "/transcript", onEvent);
    }

    private void streamSse(
            final String url,
            final Consumer<SseEvent> onEvent
    ) throws IOException, InterruptedException {
        final var request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        final var response = sseClient.send(request, HttpResponse.BodyHandlers.ofLines());
        try (var lines = response.body()) {
            final var parser = new SseParser();
            lines.forEach(line -> {
                final var event = parser.accept(line);
                if (event != null) {
                    onEvent.accept(event); // a RuntimeException here aborts the stream/connection
                }
            });
        }
    }

    /** Human-readable text for anything the client throws. */
    public String errorText(final Exception e) {
        if (e instanceof RestClientResponseException responseException) {
            try {
                final var body = Json.MAPPER.readTree(responseException.getResponseBodyAsString());
                // #108: ApiExceptionHandler (the Spring backend) always returns "detail" as a plain
                // string - the pydantic-array shape this used to also handle was the pre-port
                // Python/FastAPI service's contract, which this backend never produces
                if (body.has("detail") && body.get("detail").isTextual()) {
                    return body.get("detail").asText();
                }
            } catch (final Exception ignored) {
                // fall through to the raw body
            }
            return responseException.getStatusCode() + ": " + responseException.getResponseBodyAsString();
        }
        if (e instanceof ResourceAccessException) {
            return "Cannot reach ace-service at " + baseUrl
                    + " — is it running? (from the repo root: ./gradlew :ace-service:bootRun)";
        }
        if (e instanceof RestClientException restClientException) {
            // a failed conversion carries the interesting text in its cause chain
            // (e.g. "Error while extracting response … — JsonMappingException: …"), not the wrapper
            final var text = new StringBuilder(restClientException.getMessage() != null
                    ? restClientException.getMessage() : restClientException.toString());
            var cause = restClientException.getCause();   // reassigned below - not final
            while (cause != null) {
                text.append(" — ").append(cause.getMessage() != null ? cause.getMessage() : cause.toString());
                cause = cause.getCause();
            }
            return text.toString();
        }
        return e.getMessage() != null ? e.getMessage() : e.toString();
    }

    private static Optional<String> blankToNone(final String value) {
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
    }
}
