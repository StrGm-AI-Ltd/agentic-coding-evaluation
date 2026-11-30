package com.strgmai.ace.ui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Locale;
import java.util.function.Function;

import static java.lang.Math.floor;
import static java.lang.Math.round;
import static java.util.Comparator.comparing;

/** Small formatting helpers mirroring the Jinja2 macros in the original UI (_macros.html). */
public final class Fmt {
    private static final Logger log = LoggerFactory.getLogger(Fmt.class);

    private Fmt() {
    }

    public static String pct(final Double value) {
        return value == null ? "–" : String.format(Locale.ROOT, "%.1f", value);
    }

    public static String points(final Integer got, final Integer denominator) {
        return (got == null ? "?" : got) + "/" + (denominator == null ? "?" : denominator);
    }

    public static String duration(final Double seconds) {
        if (seconds == null) {
            return "–";
        }
        final var total = seconds.longValue();
        // found live: every caller here (a per-task/per-session wall time, a job's own budget) can
        // legitimately be under a minute - a quick handoff, a fast judge turn, a task that finishes
        // almost immediately - and the old "{h}h{mm}m"-only format rendered every one of those as
        // the literal string "0h00m", indistinguishable from a genuine zero. One real run showed
        // this on 4 of its own 12 tasks (3.8s-50.4s each), reading as "this task took no time at
        // all" to an operator looking at the Plan tasks grid.
        if (total < 60) return total + "s";
        return (total / 3600) + "h" + String.format(Locale.ROOT, "%02d", (total % 3600) / 60) + "m";
    }

    /** e.g. "3d 22h 32m" (the day component omitted when zero) - for a span that, unlike a single
     *  session's own wall time, can run into multiple days: JobLiveState.totalActiveSeconds(). */
    public static String daysHoursMinutes(final double totalSeconds) {
        final var total = (long) totalSeconds;
        final var days = total / 86400;
        final var hours = (total % 86400) / 3600;
        final var minutes = (total % 3600) / 60;
        return (days > 0 ? days + "d " : "") + hours + "h " + minutes + "m";
    }

    public static String count(final Long value) {
        return value == null ? "–" : String.format(Locale.ROOT, "%,d", value);
    }

    /** e.g. "12.3s" for a request's latency_sec. */
    public static String seconds(final Double value) {
        return value == null ? "–" : String.format(Locale.ROOT, "%.1fs", value);
    }

    /** #328: a reviewer session's own $ spend (self_review.cost_usd/trajectory_review.cost_usd) -
     *  null means "unpriced" (ModelPricing has no rate for that model), not "free," so it reads the
     *  same as every other missing-value "–" here, never a misleading "$0.00". */
    public static String usd(final Double value) {
        return value == null ? "–" : String.format(Locale.ROOT, "$%.4f", value);
    }

    /** e.g. "340ms" or, once it crosses a second, "1.4s" — for a request's first_byte_ms (TTFT). */
    public static String millis(final Long value) {
        if (value == null) {
            return "–";
        }
        return value >= 1000 ? String.format(Locale.ROOT, "%.1fs", value / 1000.0) : value + "ms";
    }

    /** Compact "2026-09-15 23:57" from whatever string timestamp the service sent. */
    public static String when(final String timestamp) {
        if (timestamp == null) {
            return "–";
        }
        final var t = timestamp.replace('T', ' ').replace("Z", "");
        return t.length() > 16 ? t.substring(0, 16) : t;
    }

    /**
     * #60: a raw computed average (e.g. tok/s from summed doubles divided by a count) carries
     * floating-point noise Double.toString() prints in full ("292.20799999999997"). Rounding to 2
     * decimal places first removes the noise; toString() on THAT value still gives the shortest
     * clean form for an already-tidy input (3.5 stays "3.5", not "3.50").
     */
    public static String num(final Double value) {
        if (value == null) {
            return "–";
        }
        if (value == floor(value)) {
            return String.valueOf(value.longValue());
        }
        return String.valueOf(round(value * 100) / 100.0);
    }

    public static String json(final JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "–";
        }
        try {
            return Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (final Exception e) {
            return node.toString();
        }
    }

    /**
     * Jackson 3-safe node text: unlike Jackson 2, JsonNode.asText() THROWS on
     * non-textual nodes, so never call it blindly — textual nodes return their
     * text, other scalars/containers their JSON form, absent/null the fallback.
     */
    public static String textOr(final JsonNode node, final String fallback) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return fallback;
        }
        return node.isTextual() ? node.asText() : node.toString();
    }

    /**
     * Parses the service's timestamp shapes — ISO with offset ("2026-09-16T00:09:04.439132+01:00",
     * "…Z"), SQL-style ("2026-09-15 03:02:30[.frac][+off]", naive treated as UTC) — for sorting;
     * null/blank/unparseable yield null.
     */
    public static OffsetDateTime parseTime(final String timestamp) {
        if (timestamp == null || timestamp.isBlank()) {
            return null;
        }
        final var t = timestamp.trim().replace(' ', 'T').replaceAll("([+-]\\d{2})$", "$1:00");
        try {
            return OffsetDateTime.parse(t);
        } catch (final Exception ignored) {
            // fall through to the naive form
        }
        try {
            return LocalDateTime.parse(t).atOffset(ZoneOffset.UTC);
        } catch (final Exception e) {
            log.debug("could not parse '{}' as a timestamp in either known format: {}", timestamp, e.toString());
            return null;
        }
    }

    /** Sort comparator for a timestamp column: chronological across the service's formats, absent last. */
    public static <T> Comparator<T> comparingTime(final Function<T, String> timeGetter) {
        return comparing(timeGetter.andThen(Fmt::parseTime),
                Comparator.nullsLast(Comparator.naturalOrder()));
    }

    /** Sort comparator for any nullable comparable column value; absent values last. */
    public static <T, V extends Comparable<? super V>> Comparator<T> nullsLast(
            final Function<T, V> valueGetter
    ) {
        return comparing(valueGetter, Comparator.nullsLast(Comparator.naturalOrder()));
    }
}
