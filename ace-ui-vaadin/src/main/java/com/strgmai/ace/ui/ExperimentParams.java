package com.strgmai.ace.ui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Normalizes the experiment form's raw field values into a POST /api/experiments
 * params map, one shape per template (experiments.py TEMPLATE_PARAMS): harness_effect
 * (model, arms, parallel), model_ab (model_a, model_b), agent_ab (model, mode, agents),
 * plus the shared ReviewParams/ContextParams. Pure and unit-testable (C-1, J-3).
 */
public final class ExperimentParams {

    private ExperimentParams() {
    }

    /**
     * @param raw field values by param key; task_tokens as a String ("auto" or digits)
     * @return the params map for the template
     * @throws IllegalArgumentException with a user-presentable message on bad input
     */
    public static Map<String, Object> build(final String template, final Map<String, Object> raw) {
        if (template == null || template.isBlank()) {
            throw new IllegalArgumentException("unknown template: " + template);
        }
        // returned as Map<String, Object>; empty-diamond under var would infer <Object, Object>
        final Map<String, Object> params = new LinkedHashMap<>();
        // unset -> ExperimentsService's own RUNG default (every experiment used to be hardcoded to it)
        putIfPresent(params, raw, "task", String.class);
        params.put("task_wall", intOr(raw.get("task_wall"), 3600, "task_wall"));
        params.put("task_tokens", taskTokens(raw.get("task_tokens")));
        params.put("first_token_timeout", intOr(raw.get("first_token_timeout"), 180, "first_token_timeout"));
        if (raw.get("context_window") != null) {
            params.put("context_window", intOr(raw.get("context_window"), null, "context_window"));
        }
        // unset -> the operator's configured default (application.yml); 0 disables compaction entirely
        putIfPresent(params, raw, "compaction_trigger", Integer.class);
        // #417: unset/blank -> tool_result_mask alone, today's own behavior
        putIfPresent(params, raw, "compaction_strategies", String.class);
        // #398: unset/blank -> no explicit sizing guidance, today's own unconstrained behavior
        putIfPresent(params, raw, "task_granularity", String.class);
        // unset -> Reviews' own default (900s); shared by self-review and trajectory-review alike
        putIfPresent(params, raw, "review_wall_sec", Integer.class);
        putIfPresent(params, raw, "no_context_probe", Boolean.class);
        putIfPresent(params, raw, "reviewer_model", String.class);
        putIfPresent(params, raw, "review_weight", Double.class);
        putIfPresent(params, raw, "review_blind", Boolean.class);
        putIfPresent(params, raw, "trajectory_reviewer_model", String.class);
        putIfPresent(params, raw, "trajectory_weight", Double.class);
        putIfPresent(params, raw, "trajectory_use", String.class);
        // sampler knobs (#72): shared by every template, same as the review/context params above
        putIfPresent(params, raw, "temperature", Double.class);
        putIfPresent(params, raw, "top_p", Double.class);
        putIfPresent(params, raw, "top_k", Integer.class);
        putIfPresent(params, raw, "repetition_penalty", Double.class);
        putIfPresent(params, raw, "max_tokens", Integer.class);
        putIfPresent(params, raw, "max_output_fraction", Double.class);
        putIfPresent(params, raw, "reasoning_effort", String.class);
        // PARALLEL_PLAN/handoff/wrap-up walls (found live 2026-09-25): were fixed literals in
        // RunBench.java with no run-level control at all
        putIfPresent(params, raw, "parallel_plan_wall", Integer.class);
        putIfPresent(params, raw, "handoff_wall", Integer.class);
        putIfPresent(params, raw, "wrapup_wall", Integer.class);
        // same class of bug as the walls above, found in the same later audit: these 9 fields were
        // fully wired and tested on the backend but had no form field on either view at all - and
        // even once the field exists, this allowlist would silently drop it if not listed here too
        putIfPresent(params, raw, "review_tokens", Integer.class);
        putIfPresent(params, raw, "max_turns", Integer.class);
        putIfPresent(params, raw, "fix_wall", Integer.class);
        putIfPresent(params, raw, "fix_tokens", Integer.class);
        putIfPresent(params, raw, "parallel_plan_tokens", Integer.class);
        putIfPresent(params, raw, "handoff_tokens", Integer.class);
        putIfPresent(params, raw, "wrapup_tokens", Integer.class);

        switch (template) {
            case "harness_effect" -> {
                requireModel((String) raw.get("model"));
                params.put("model", raw.get("model"));
                // reassigned below to List.of(...) - cannot be final, and var would infer
                // ArrayList<Object> here, which that reassignment is not compatible with
                List<String> arms = new ArrayList<>();
                for (final var arm : (List<?>) raw.getOrDefault("arms", List.of())) {
                    arms.add(String.valueOf(arm));
                }
                if (arms.isEmpty()) { // the service defaults to orch+mono when nothing is checked
                    arms = List.of("orch", "mono");
                }
                params.put("arms", arms);
                params.put("parallel", intOr(raw.get("parallel"), 3, "parallel"));
            }
            case "model_ab" -> {
                if (blank(raw.get("model_a")) || blank(raw.get("model_b"))) {
                    throw new IllegalArgumentException("model_ab needs both model_a and model_b");
                }
                params.put("model_a", raw.get("model_a"));
                params.put("model_b", raw.get("model_b"));
            }
            case "agent_ab" -> {
                requireModel((String) raw.get("model"));
                params.put("model", raw.get("model"));
                params.put("mode", raw.get("mode") == null ? "orchestrated" : raw.get("mode"));
                final var agents = raw.get("agents");
                params.put("agents", agents == null ? List.of("ref", "pi") : agents);
            }
            default -> throw new IllegalArgumentException("unknown template: " + template);
        }
        return params;
    }

    /** "auto" (or blank) stays "auto"; digit strings become Integers; anything else is rejected. */
    static Object taskTokens(final Object value) {
        if (value == null || blank(value) || "auto".equals(value)) {
            return "auto";
        }
        if (value instanceof Integer number) {
            return number;
        }
        final var text = value.toString();
        if (text.matches("\\d+")) {
            try {
                return Integer.valueOf(text);
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException("task_tokens: enter a number up to 2147483647, or 'auto'");
            }
        }
        throw new IllegalArgumentException("task_tokens: enter a number, or 'auto'");
    }

    private static void requireModel(final String model) {
        if (blank(model)) {
            throw new IllegalArgumentException("a model is required for every template");
        }
    }

    private static boolean blank(final Object value) {
        return value == null || (value instanceof String text && text.isBlank());
    }

    private static Object intOr(final Object value, final Integer fallback, final String field) {
        if (value == null || blank(value)) {
            return fallback;
        }
        if (value instanceof Integer number) {
            return number;
        }
        try {
            return Integer.valueOf(value.toString());
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException(field + ": enter a whole number");
        }
    }

    private static void putIfPresent(
            final Map<String, Object> params,
            final Map<String, Object> raw,
            final String key,
            final Class<?> type
    ) {
        final var value = raw.get(key);
        if (value == null || blank(value)) {
            return;
        }
        if (type.isInstance(value)) {
            params.put(key, value);
            return;
        }
        // raw may carry Strings (Map<String, Object> contract): parse instead of casting,
        // and convert parse failures to IllegalArgumentException per the documented contract
        final var text = value.toString();
        final Object typed;   // assigned exactly once by the switch expression below; a legal blank final
        try {
            typed = switch (type.getName()) {
                case "java.lang.Boolean" -> {
                    if ("true".equalsIgnoreCase(text) || "false".equalsIgnoreCase(text)) {
                        yield Boolean.parseBoolean(text);
                    }
                    throw new IllegalArgumentException(key + ": expected true or false");
                }
                case "java.lang.Double" -> Double.valueOf(text);
                case "java.lang.Integer" -> Integer.valueOf(text);
                default -> text;
            };
        } catch (final NumberFormatException e) {
            throw new IllegalArgumentException(key + ": expected a number");
        }
        params.put(key, typed);
    }
}
