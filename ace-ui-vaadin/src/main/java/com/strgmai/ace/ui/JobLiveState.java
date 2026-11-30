package com.strgmai.ace.ui;

import tools.jackson.databind.JsonNode;

import java.io.Serializable;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The job page's live progress, accumulated from /jobs/{id}/events — the server-side
 * twin of the Jinja page's streaming JS: step list (with continuation marks), sessions,
 * request count and last completion tokens, every request seen so far (newest first),
 * and the log tail the status events carry.
 *
 * <p>Synchronized: events are applied on the SSE thread while the UI thread reads
 * snapshots, and the service emits request bursts — without the lock, a snapshot
 * mid-burst throws {@code ConcurrentModificationException} inside the UI render.
 */
public final class JobLiveState implements Serializable {

    /** One row of the recent-requests table. */
    public record RequestRow(
            String ts,
            Integer status,
            Double latencySec,
            Double ttftSec,
            Long tokens,
            boolean clientAborted,
            String abortReason
    ) implements Serializable {
    }

    /** One row of the sessions table: its short label, a human-readable description of what the
     *  session actually is (its stage/task, from the session file's own "label" field - "T2", "T2
     *  (handoff)", "Definition", "Self review", ...), the reason it finished (its own transcript's
     *  trailing {"type":"end","finish":...} line - null while still open), its average prefill/decode
     *  speed across the requests attributed to it (RecordingProxy tags each with the session's full id
     *  via the X-Ace-Session-Id header; both null until a request with real oMLX-reported
     *  usage.*_tokens_per_second lands), its wall time (its own transcript's start ts to its "end" ts -
     *  null until it ends; a still-running session's elapsed time isn't shown live, only its final
     *  duration), its total completion tokens (a running sum across its requests, visible live -
     *  unlike wall time, this doesn't need the session to have ended), and how much of that time was
     *  spent in prefill vs. decode (summed per request: ttft_sec IS the prefill wall time - the elapsed
     *  time before the first token arrives; latency_sec - ttft_sec is the decode wall time for
     *  everything after it - a request with no ttft_sec, e.g. non-streamed, contributes to neither
     *  rather than guessing the split). id is the full session id (correlation key) - label is the
     *  truncated display form. */
    public record SessionRow(
            String id,
            String label,
            String description,
            String endedStage,
            Double avgPrefillTokPerSec,
            Double avgDecodeTokPerSec,
            Double wallSec,
            Long totalTokens,
            Double prefillWallSec,
            Double decodeWallSec,
            String ts,
            String name,
            Long promptTokens
    ) implements Serializable {
    }

    private static final long serialVersionUID = 1L;

    /** #109: a bound on recentRequests, so a very long run's live view doesn't hold unbounded state
     *  in the Vaadin session's JVM heap for as long as the job page stays open. requestCount() is
     *  never capped, so the UI can still say how many requests happened in total even once the grid
     *  itself only shows the most recent window of them. */
    // TODO(#729): a setting under ace.ui, passed in from the job views
    static final int MAX_RECENT_REQUESTS = 500;

    private final List<String> steps = new ArrayList<>();
    private final List<SessionRow> sessions = new ArrayList<>();
    // session id -> [prefillSum, prefillN, decodeSum, decodeN], for the running averages in SessionRow
    private final Map<String, double[]> speedSums = new LinkedHashMap<>();
    private final Map<String, String> sessionStartTs = new LinkedHashMap<>();
    private final Map<String, Long> tokenTotals = new LinkedHashMap<>();
    private final Map<String, Long> promptTokenTotals = new LinkedHashMap<>();
    // session id -> [prefillWallSum, decodeWallSum], for the running totals in SessionRow
    private final Map<String, double[]> wallSums = new LinkedHashMap<>();
    // session id -> "path" ("sessions/<file>") of the attempt whose row is currently open/known for
    // that id - #301: Tailer is deliberately "stateless across connections" (every SSE reconnect
    // gets a fresh one that replays every session_started it finds, from the start of the run's own
    // session files, so a late-joining viewer still gets full history). Without this, a REPLAYED
    // session_started for a session that is genuinely still running (no "end" yet) looks identical
    // to a brand new retry, and closeAbandonedAttempt() stamps the previous sighting "interrupted"
    // even though nothing failed - found live when restarting ace-service/ace-ui-vaadin while a job
    // was running forced exactly this kind of reconnect.
    private final Map<String, String> lastSeenSessionPath = new LinkedHashMap<>();
    private final Deque<RequestRow> recentRequests = new ArrayDeque<>();
    // "session_id#seq" of every request event already folded into the totals below - #333: Tailer's
    // own deliberate full-replay-on-reconnect design (see lastSeenSessionPath's comment above) means
    // every "request" event is redelivered in full on every SSE reconnect, exactly like
    // session_started/session_done already correctly expect - but unlike those two, nothing here
    // guarded against re-folding a replayed request into requestCount/totalCompletionTokens/
    // totalPromptTokens/the per-session speed and wall-time sums, silently inflating every one of
    // them on every reconnect (routine: a late-joining viewer, any transient network blip, any
    // ace-service redeploy). seq alone isn't unique run-wide - RecordingProxy's own counter is a
    // per-proxy/per-session instance field, reset to 0 for every new session - so the key must pair
    // it with session_id, the one field that IS unique run-wide.
    private final java.util.Set<String> seenRequestKeys = new java.util.HashSet<>();
    private long requestCount;
    private Long lastTokens;
    private long totalCompletionTokens;
    private long totalPromptTokens;
    private String logTail;
    // the run's declared task waves (RunBench writes execution_order.json before any task session
    // starts) - one entry per wave, each a list of task ids; empty until that one-shot event lands
    private List<List<String>> executionOrder = List.of();
    // task id -> the rescue's own stated reason (RunBench.rescueReason()'s text) while a budget-
    // rescue attempt is in progress for that task; absent once rescue_done arrives. The only live
    // signal distinguishing "a rescue is genuinely still working" from "nothing is happening" when a
    // stray wrap-up sub-call's own "end" record already made the session look finished (see
    // JobDetailView.taskStatus()).
    private final Map<String, String> rescuingTasks = new LinkedHashMap<>();

    public synchronized void apply(final SseEvent event) {
        final var data = event.data();
        switch (event.payloadType()) {
            case "step_started" -> {
                var label = Fmt.textOr(data.path("step"), "?");   // reassigned below - not final
                if (data.path("continuation").asBoolean(false)) {
                    label += " (continued)";
                }
                steps.add(label);
            }
            case "session_started" -> {
                final var sessionId = Fmt.textOr(data.path("session_id"), "");
                final var path = Fmt.textOr(data.path("path"), null);
                // #301: a replayed delivery of an attempt already known (same path) - not a new one
                if (path == null || !path.equals(lastSeenSessionPath.get(sessionId))) {
                    final var startTs = Fmt.textOr(data.path("ts"), null);
                    if (startTs != null) sessionStartTs.put(sessionId, startTs);
                    closeAbandonedAttempt(sessionId);
                    sessions.add(new SessionRow(sessionId, sessionLabel(data), sessionDescription(data), null, null, null, null, null, null, null, startTs, Fmt.textOr(data.path("label"), null), null));
                    lastSeenSessionPath.put(sessionId, path);
                }
            }
            case "session_done" -> markSessionDone(data);
            case "execution_order" -> executionOrder = parseExecutionOrder(data);
            case "rescue_started" -> rescuingTasks.put(Fmt.textOr(data.path("task"), ""), Fmt.textOr(data.path("reason"), ""));
            case "rescue_done" -> rescuingTasks.remove(Fmt.textOr(data.path("task"), ""));
            case "request" -> {
                // #333: skip a replayed delivery of a request already folded in - see
                // seenRequestKeys' own field comment. A request with no session_id/seq (shouldn't
                // happen - Tailer always sets both) is never deduped, since wrongly dropping a real
                // request is worse than the rare risk of double-counting one with no key to catch it.
                final var sessionId = Fmt.textOr(data.path("session_id"), null);
                final var hasSeq = data.path("seq").isNumber();
                if (sessionId != null && hasSeq && !seenRequestKeys.add(sessionId + "#" + data.path("seq").asInt())) {
                    return;
                }
                requestCount += 1;
                if (data.hasNonNull("budget_spent_completion_tokens")) {
                    lastTokens = data.get("budget_spent_completion_tokens").longValue();
                }
                // every request for the life of the job's live view, up to MAX_RECENT_REQUESTS -
                // #new bug (2026-09): this used to cap at the 20 most recent and silently drop the
                // rest, with no indication in the grid that it was truncated and no way to scroll to
                // see more (the "requests: N" summary line was never capped, so it visibly disagreed
                // with what the grid showed underneath it). #109: an unbounded deque then replaced
                // that cap, which is honest but unbounded server-side Vaadin-session state for a
                // long-running job - capped again, but now with requestCount() (never capped) still
                // available so the UI can say "showing the most recent 500 of 3,241" instead of
                // either silently dropping rows or growing forever.
                recentRequests.addFirst(new RequestRow(
                        Fmt.textOr(data.path("ts"), null),
                        data.path("status").isNumber() ? data.path("status").intValue() : null,
                        data.path("latency_sec").isNumber() ? data.path("latency_sec").doubleValue() : null,
                        data.path("ttft_sec").isNumber() ? data.path("ttft_sec").doubleValue() : null,
                        data.hasNonNull("budget_spent_completion_tokens")
                                ? data.get("budget_spent_completion_tokens").longValue() : null,
                        data.path("client_aborted").asBoolean(false),
                        data.path("abort_reason").isTextual() ? data.path("abort_reason").asText() : null));
                if (recentRequests.size() > MAX_RECENT_REQUESTS) recentRequests.removeLast();
                accumulateSpeed(data);
                accumulateTokens(data);
                accumulateRequestWallTime(data);
            }
            case "status" -> {
                if (data.hasNonNull("result_line")) {
                    logTail = data.get("result_line").asText();
                }
            }
            default -> { // verification_ran etc. — not part of the live panel
            }
        }
    }

    /** waves is a JSON array of arrays of task ids, e.g. [["T1"],["T2","T4"],["T3"]] - a wave with
     *  more than one task ran one at a time (not concurrently) unless the job's argv actually enabled
     *  --parallel, but they're still a declared wave: neither depends on the other. */
    static List<List<String>> parseExecutionOrder(final JsonNode data) {
        final var waves = data.path("waves");
        if (!waves.isArray()) return List.of();
        final List<List<String>> out = new ArrayList<>();
        for (final var wave : waves) {
            final List<String> ids = new ArrayList<>();
            for (final var id : wave) if (id.isTextual()) ids.add(id.asText());
            out.add(ids);
        }
        return out;
    }

    private static String sessionLabel(final JsonNode data) {
        final var id = Fmt.textOr(data.path("session_id"), "");
        final var effort = Fmt.textOr(data.path("reasoning_effort"), null);
        final var shortId = id.isBlank() ? "?" : (id.length() > 8 ? id.substring(0, 8) : id);
        return effort == null || effort.isBlank() ? shortId : shortId + " (" + effort + ")";
    }

    private static final List<String> LABEL_SUFFIXES = List.of("-continue", "-wrapup", "-handoff", "-fix");

    /** RunBench names every session with the stage/task it's actually for - a plan phase
     *  ("p0_definition", "p1_plan"), a plan task id ("T1".."T4"), "PARALLEL_PLAN"/"INTEGRATION", a
     *  reviewer ("REVIEW"/"TRAJECTORY_REVIEW"), or one of those with a continuation suffix - turned
     *  human-readable here rather than showing the raw internal name verbatim. A plan task id also
     *  gets its own title appended (Tailer reads it straight from the task's own pack file - "Task
     *  T2" on its own says nothing about what T2 actually is) when one was found. */
    static String sessionDescription(final JsonNode data) {
        // package-private (not private): tested directly against the full label taxonomy, like
        // Tailer's own pure static helpers, rather than only indirectly via apply()
        final var label = Fmt.textOr(data.path("label"), "");
        if (label.isBlank()) return "";
        var base = label;
        var suffix = "";
        for (final var s : LABEL_SUFFIXES) {
            if (base.endsWith(s)) { suffix = " (" + s.substring(1) + ")"; base = base.substring(0, base.length() - s.length()); break; }
        }
        final var title = Fmt.textOr(data.path("task_title"), null);
        final var titleSuffix = title == null || title.isBlank() ? "" : " — " + title;
        return switch (base) {
            case "p0_definition" -> "Definition" + suffix;
            case "p1_plan" -> "Plan" + suffix;
            case "p2_implementation" -> "Implementation" + suffix;
            case "PARALLEL_PLAN" -> "Parallel plan" + suffix;
            case "INTEGRATION" -> "Integration" + suffix;
            case "REVIEW" -> "Self review" + suffix;
            case "TRAJECTORY_REVIEW" -> "Trajectory review" + suffix;
            default -> "Task " + base + suffix + titleSuffix;   // a plain plan-task id, e.g. "T2"
        };
    }

    /** Matched by the session's own real id (Tailer reads it straight from the session file's
     *  header) - correct even when sessions finish out of start order, unlike the earlier "guess the
     *  oldest still-open session" approach this replaced, which relied on a *.log file / DONE-regex
     *  mechanism that nothing in the Java runner ever actually wrote (every session stayed "running"
     *  forever in the live view, regardless of how long ago it had actually finished). */
    private void markSessionDone(final JsonNode data) {
        final var sessionId = Fmt.textOr(data.path("session_id"), null);
        if (sessionId == null || sessionId.isBlank()) return;
        final var finish = Fmt.textOr(data.path("finish"), "?");
        final var wallSec = wallSeconds(sessionStartTs.get(sessionId), Fmt.textOr(data.path("ts"), null));
        final int i = currentRowIndex(sessionId);
        if (i < 0) return;
        final var s = sessions.get(i);
        sessions.set(i, new SessionRow(s.id(), s.label(), s.description(), finish, s.avgPrefillTokPerSec(), s.avgDecodeTokPerSec(), wallSec, s.totalTokens(), s.prefillWallSec(), s.decodeWallSec(), s.ts(), s.name(), s.promptTokens()));
    }

    /** null if either timestamp is missing/unparseable (a degenerate payload, or the session started
     *  before this Tailer version began forwarding "ts") - never a wrong duration from a bad parse. */
    private static Double wallSeconds(final String startTs, final String endTs) {
        final var start = Fmt.parseTime(startTs);
        final var end = Fmt.parseTime(endTs);
        if (start == null || end == null) return null;
        return Duration.between(start, end).toMillis() / 1000.0;
    }

    /** Accumulates a request's prefill/decode speed (when it has them - not every request does,
     *  e.g. errors) into its session's running average, keyed by the full session id Tailer/
     *  RecordingProxy attach via X-Ace-Session-Id. A request with no session_id (no session open
     *  yet, or the agent path that predates this header) is silently not attributed to any session. */
    private void accumulateSpeed(final JsonNode data) {
        final var sessionId = Fmt.textOr(data.path("session_id"), null);
        if (sessionId == null || sessionId.isBlank()) return;
        final int i = currentRowIndex(sessionId);
        if (i < 0) return;
        final var s = sessions.get(i);
        final var sums = speedSums.computeIfAbsent(sessionId, k -> new double[4]);
        if (data.path("prefill_tok_per_sec").isNumber()) { sums[0] += data.path("prefill_tok_per_sec").asDouble(); sums[1]++; }
        if (data.path("decode_tok_per_sec").isNumber()) { sums[2] += data.path("decode_tok_per_sec").asDouble(); sums[3]++; }
        final Double avgPrefill = sums[1] > 0 ? sums[0] / sums[1] : null;
        final Double avgDecode = sums[3] > 0 ? sums[2] / sums[3] : null;
        sessions.set(i, new SessionRow(s.id(), s.label(), s.description(), s.endedStage(), avgPrefill, avgDecode, s.wallSec(), s.totalTokens(), s.prefillWallSec(), s.decodeWallSec(), s.ts(), s.name(), s.promptTokens()));
    }

    /** Sums a request's completion tokens (when present - not every request does, e.g. errors) into
     *  its session's running total. Visible live, unlike wall time - a session's token spend is known
     *  request by request, not just at the end. Also folds into totalCompletionTokens and
     *  totalPromptTokens, the run-wide totals across every session seen so far - unlike
     *  recentRequests/the sessions grid, neither of which is a reliable source for this (requests
     *  are capped at MAX_RECENT_REQUESTS, and a session row only reflects requests attributed to it,
     *  which this same guard clause below also requires). The two fields are accumulated
     *  independently - completion_tokens and prompt_tokens come from the same usage block in
     *  practice, but neither implies the other is present, so each is only added when it actually is. */
    private void accumulateTokens(final JsonNode data) {
        final var sessionId = Fmt.textOr(data.path("session_id"), null);
        if (sessionId == null || sessionId.isBlank()) return;
        final int i = currentRowIndex(sessionId);
        if (i < 0) return;
        final var s = sessions.get(i);
        var completionTotal = s.totalTokens();
        var promptTotal = s.promptTokens();
        boolean changed = false;
        if (data.path("prompt_tokens").isNumber()) {
            final var p = data.path("prompt_tokens").asLong();
            promptTotal = promptTokenTotals.merge(sessionId, p, Long::sum);
            totalPromptTokens += p;
            changed = true;
        }
        if (data.path("completion_tokens").isNumber()) {
            final var c = data.path("completion_tokens").asLong();
            completionTotal = tokenTotals.merge(sessionId, c, Long::sum);
            totalCompletionTokens += c;
            changed = true;
        }
        if (!changed) return;
        sessions.set(i, new SessionRow(s.id(), s.label(), s.description(), s.endedStage(), s.avgPrefillTokPerSec(), s.avgDecodeTokPerSec(), s.wallSec(), completionTotal, s.prefillWallSec(), s.decodeWallSec(), s.ts(), s.name(), promptTotal));
    }

    /** ttft_sec IS the prefill wall time for a request (the elapsed time before the first token
     *  arrives); latency_sec - ttft_sec is the decode wall time for everything after it. A request
     *  with no ttft_sec (not streamed, or a degenerate payload) contributes to neither sum rather than
     *  guessing the split - matching the "don't pollute an average/total with a guess" rule already
     *  applied to accumulateSpeed(). */
    private void accumulateRequestWallTime(final JsonNode data) {
        final var sessionId = Fmt.textOr(data.path("session_id"), null);
        if (sessionId == null || sessionId.isBlank()) return;
        if (!data.path("ttft_sec").isNumber() || !data.path("latency_sec").isNumber()) return;
        final int i = currentRowIndex(sessionId);
        if (i < 0) return;
        final var s = sessions.get(i);
        final var sums = wallSums.computeIfAbsent(sessionId, k -> new double[2]);
        final var ttft = data.path("ttft_sec").asDouble();
        sums[0] += ttft;
        sums[1] += data.path("latency_sec").asDouble() - ttft;
        sessions.set(i, new SessionRow(s.id(), s.label(), s.description(), s.endedStage(), s.avgPrefillTokPerSec(), s.avgDecodeTokPerSec(), s.wallSec(), s.totalTokens(), sums[0], sums[1], s.ts(), s.name(), s.promptTokens()));
    }

    /** the row a per-session event applies to: the MOST RECENTLY STARTED session with this id.
     *  closeAbandonedAttempt() ensures at most one row per id is ever "open" at a time, but a retry
     *  always gets its OWN new row (preserving the abandoned attempt's history rather than erasing
     *  it) - matching "the last one" is what correctly routes a live request/done event to the
     *  CURRENT attempt instead of an earlier interrupted one sharing the same canonical id. */
    private int currentRowIndex(final String sessionId) {
        for (int i = sessions.size() - 1; i >= 0; i--) if (sessionId.equals(sessions.get(i).id())) return i;
        return -1;
    }

    /** Found live 2026-09-28: when a phase gets retried after the harness's own process was
     *  interrupted mid-session (a host sleep/wake cycle killed ace-service in the case that
     *  surfaced this - see launchd's own log: "exited due to exit(1)" then "launching: inefficient"),
     *  its canonical session id gets a SECOND session_started event. Left alone, the abandoned first
     *  attempt's row never receives its own session_done (that event genuinely never happened) and
     *  sits showing "running" forever in the live view, alongside whatever is actually active now.
     *  Marks it "interrupted" instead - preserves the row (still useful: this phase WAS attempted
     *  before, and for how long, even though a later attempt is what actually finished it) rather
     *  than deleting it outright. */
    private void closeAbandonedAttempt(final String sessionId) {
        final int i = currentRowIndex(sessionId);
        if (i < 0) return;
        final var s = sessions.get(i);
        if (s.endedStage() != null) return;   // already resolved - nothing to close
        sessions.set(i, new SessionRow(s.id(), s.label(), s.description(), "interrupted", s.avgPrefillTokPerSec(), s.avgDecodeTokPerSec(), s.wallSec(), s.totalTokens(), s.prefillWallSec(), s.decodeWallSec(), s.ts(), s.name(), s.promptTokens()));
    }

    /** A snapshot copy — never the live list. */
    public synchronized List<String> steps() {
        return new ArrayList<>(steps);
    }

    public synchronized String currentStep() {
        return steps.isEmpty() ? null : steps.get(steps.size() - 1);
    }

    /** Null unless a budget-rescue attempt is currently in progress for this task id, in which case
     *  this is the rescue's own stated reason (RunBench.rescueReason()'s text, e.g. "ran out of
     *  context window space (its own conversation history grew too large to fit)"). */
    public synchronized String rescuingReason(final String taskId) {
        return rescuingTasks.get(taskId);
    }

    /** A snapshot copy — never the live list. */
    public synchronized List<SessionRow> sessions() {
        return new ArrayList<>(sessions);
    }

    /** The run's total elapsed time EXCLUDING any period it spent paused/stopped - the sum of each
     *  session's own wall-clock span (ended sessions via their recorded wallSec(); the one still
     *  running, if any, via now-minus-its-own-start). Unlike "now minus the run's first session",
     *  the gaps BETWEEN sessions (a pause+redeploy, or the harness process itself being down) are
     *  never inside any session and so are never summed in - no separate pause/resume audit trail
     *  exists to subtract explicitly (pause() never timestamps when it actually happened, only the
     *  job's current started_at, which requeue() overwrites on every resume anyway). A session
     *  abandoned mid-flight by an ungraceful stop (marked "interrupted", not a normal "end") never
     *  got a wallSec recorded for it either - its own partial, truly-active time before the abort is
     *  not counted, a known minor undercount for that rare path (an in-process pause() stops the
     *  worker cleanly; this only bites the harness process itself dying outright). */
    public synchronized double totalActiveSeconds() {
        var total = 0.0;
        for (final var s : sessions) {
            if (s.endedStage() != null) {
                if (s.wallSec() != null) total += s.wallSec();
            } else {
                final var start = Fmt.parseTime(s.ts());
                if (start != null) total += Duration.between(start, OffsetDateTime.now()).getSeconds();
            }
        }
        return total;
    }

    public synchronized long requestCount() {
        return requestCount;
    }

    public synchronized Long lastTokens() {
        return lastTokens;
    }

    /** The run-wide total of generated (completion) tokens across every session seen so far - not
     *  capped the way recentRequests/MAX_RECENT_REQUESTS is, so this stays accurate for the whole
     *  life of the run, not just its most recent window. */
    public synchronized long totalCompletionTokens() {
        return totalCompletionTokens;
    }

    /** The run-wide total of prompt (prefill) tokens across every session seen so far - the
     *  counterpart to totalCompletionTokens(). Typically dwarfs it: an uncompacted session resends
     *  its whole growing context as the prompt on every turn, so this is dominated by re-sent
     *  context, not new text the model actually read once. */
    public synchronized long totalPromptTokens() {
        return totalPromptTokens;
    }

    /** A snapshot copy — never the live deque. */
    public synchronized List<RequestRow> recentRequests() {
        return new ArrayList<>(recentRequests);
    }

    public synchronized String logTail() {
        return logTail;
    }

    /** The declared task waves - each entry replaced wholesale by the one-shot execution_order
     *  event, never mutated in place, so (unlike steps()/sessions()) no defensive copy is needed. */
    public synchronized List<List<String>> executionOrder() {
        return executionOrder;
    }
}
