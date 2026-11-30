package com.strgmai.ace.service.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Port of record_proxy.py's parse_sse_chunks: reassemble a streamed chat completion —
 *  content, reasoning, tool_calls (arguments concatenated per index), finish, usage. */
public final class SseAssembler {
    private static final Logger log = LoggerFactory.getLogger(SseAssembler.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private SseAssembler() {}

    public record Assembled(
            String content,
            String reasoning,
            List<Map<String, Object>> toolCalls,
            String finishReason,
            JsonNode usage,
            String error
    ) {}

    /** #415: a top-level `"error"` key - the OpenAI-API shape an upstream can send even on a 200
     *  streamed response (distinct from a transport-level failure, RecordingProxy's own
     *  `upstream_error` flag) - was never read anywhere in this file before: parse() only ever
     *  checked `usage`/`choices`, so an upstream error chunk parsed as valid JSON, contributed
     *  nothing, and was silently dropped. Found live (2026-10-18) investigating a T19 stall whose
     *  real cause (oMLX's own memory-pressure abort, "process memory limit exceeded...") lived only
     *  in oMLX's own local server.log, invisible to this journal - this is the fix. Handles both
     *  the nested OpenAI shape ({"error": {"message": "...", ...}}) and a bare string one
     *  defensively, in case a provider sends the simpler form. */
    public static String errorText(final JsonNode node) {
        final JsonNode err = node.path("error");
        if (err.isMissingNode() || err.isNull()) return null;
        return err.isTextual() ? err.asText() : err.path("message").asText(err.toString());
    }

    public static Assembled parse(final List<byte[]> chunks) {
        final StringBuilder text = new StringBuilder(), reasoning = new StringBuilder();
        final Map<Integer, Map<String, Object>> tools = new TreeMap<>();
        String finish = null; JsonNode usage = null; String error = null;
        for (byte[] raw : chunks) {
            for (String line : new String(raw, UTF_8).split("\n")) {
                if (!line.startsWith("data:")) continue;
                final String data = line.substring(5).strip();
                if (data.equals("[DONE]")) continue;
                JsonNode obj;
                // a dropped chunk here can silently produce an incomplete content/tool_calls
                // assembly - and this feeds the journal, which is later treated as ground truth
                try { obj = JSON.readTree(data); }
                catch (Exception e) { log.warn("could not parse SSE data chunk, dropping it: {}", e.toString()); continue; }
                if (obj.hasNonNull("usage")) usage = obj.get("usage");
                final String chunkError = errorText(obj);
                if (chunkError != null) error = chunkError;
                for (JsonNode ch : obj.path("choices")) {
                    final JsonNode d = ch.path("delta");
                    if (!d.path("content").isMissingNode() && !d.path("content").isNull() && !d.path("content").asText("").isEmpty()) text.append(d.path("content").asText());
                    if (!d.path("reasoning_content").isMissingNode() && !d.path("reasoning_content").isNull()) reasoning.append(d.path("reasoning_content").asText());
                    if (!d.path("reasoning").isMissingNode() && d.path("reasoning").isTextual()) reasoning.append(d.path("reasoning").asText());
                    for (JsonNode tc : d.path("tool_calls")) {
                        final int i = tc.path("index").asInt(0);
                        final Map<String, Object> t = tools.computeIfAbsent(i, x -> new LinkedHashMap<>());
                        if (tc.path("id").isTextual()) t.put("id", tc.path("id").asText());
                        final JsonNode fn = tc.path("function");
                        if (fn.path("name").isTextual()) t.put("name", fn.path("name").asText());
                        if (fn.path("arguments").isTextual()) t.put("arguments", t.getOrDefault("arguments", "") + fn.path("arguments").asText());
                    }
                    if (!ch.path("finish_reason").isMissingNode() && !ch.path("finish_reason").isNull() && !ch.path("finish_reason").asText("").isEmpty()) finish = ch.path("finish_reason").asText();
                }
            }
        }
        return new Assembled(text.toString(), reasoning.toString(), new ArrayList<>(tools.values()), finish, usage, error);
    }
}
