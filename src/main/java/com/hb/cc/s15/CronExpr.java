package com.hb.cc.s15;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * Parsed 5-field cron expression with standard matching semantics.
 *
 * <p>Field order: {@code minute hour day-of-month month day-of-week}.
 * <p>Standard cron rule (per {@code man 5 crontab}):
 * <ul>
 *   <li>minute, hour, month must all match</li>
 *   <li>DOM and DOW use OR semantics: if both fields are constrained
 *       (i.e., neither is {@code *}), either matching is enough;
 *       if only one is constrained, that one must match</li>
 * </ul>
 *
 * <p>Weekday convention: Java's {@code DayOfWeek} is
 * {@code MONDAY=1..SUNDAY=7}; cron uses {@code SUNDAY=0..SATURDAY=6}.
 * The conversion is {@code (dt.getDayOfWeek().getValue() % 7)} which
 * yields {@code MON=1, TUE=2, ..., SAT=6, SUN=0}.
 */
public record CronExpr(String expr, String minute, String hour,
                       String dom, String month, String dow) {

    public CronExpr {
        Objects.requireNonNull(expr, "expr");
        Objects.requireNonNull(minute, "minute");
        Objects.requireNonNull(hour, "hour");
        Objects.requireNonNull(dom, "dom");
        Objects.requireNonNull(month, "month");
        Objects.requireNonNull(dow, "dow");
    }

    /**
     * Parse a 5-field cron expression. Throws
     * {@link IllegalArgumentException} with a field-specific message
     * on any validation failure.
     */
    public static CronExpr parse(String expr) {
        if (expr == null || expr.isBlank()) {
            throw new IllegalArgumentException("Cron expression is empty");
        }
        String[] fields = expr.trim().split("\\s+");
        if (fields.length != 5) {
            throw new IllegalArgumentException(
                    "Expected 5 fields, got " + fields.length);
        }
        String minute = fields[0];
        String hour = fields[1];
        String dom = fields[2];
        String month = fields[3];
        String dow = fields[4];

        // bounds: minute 0-59, hour 0-23, dom 1-31, month 1-12, dow 0-6
        int[][] bounds = {{0, 59}, {0, 23}, {1, 31}, {1, 12}, {0, 6}};
        String[] names = {"minute", "hour", "day-of-month", "month", "day-of-week"};
        String[] values = {minute, hour, dom, month, dow};
        for (int i = 0; i < 5; i++) {
            try {
                validateField(values[i], bounds[i][0], bounds[i][1]);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(names[i] + ": " + e.getMessage(), e);
            }
        }
        return new CronExpr(expr.trim(), minute, hour, dom, month, dow);
    }

    private static void validateField(String field, int lo, int hi) {
        // Run a probe with value=lo to catch syntax errors and bounds
        // errors via the matcher. The actual match result is irrelevant.
        CronFieldMatcher.matches(field, lo, lo, hi);
        // Also catch out-of-bounds literals: a bare "60" in minute
        // (bounds 0-59) should fail.
        if (field.matches("\\d+")) {
            int n = Integer.parseInt(field);
            if (n < lo || n > hi) {
                throw new IllegalArgumentException("Value " + n + " out of bounds ["
                        + lo + "-" + hi + "]");
            }
        }
    }

    /**
     * True if this expression matches the given local datetime.
     * Standard cron semantics: minute/hour/month AND (DOM OR DOW).
     */
    public boolean matches(LocalDateTime dt) {
        if (dt == null) {
            return false;
        }
        int dowVal = dt.getDayOfWeek().getValue() % 7;  // Java MON=1..SUN=7 -> cron 1..0
        boolean m = CronFieldMatcher.matches(minute, dt.getMinute(), 0, 59);
        boolean h = CronFieldMatcher.matches(hour, dt.getHour(), 0, 23);
        boolean domOk = CronFieldMatcher.matches(dom, dt.getDayOfMonth(), 1, 31);
        boolean monthOk = CronFieldMatcher.matches(month, dt.getMonthValue(), 1, 12);
        boolean dowOk = CronFieldMatcher.matches(dow, dowVal, 0, 6);
        if (!(m && h && monthOk)) {
            return false;
        }
        boolean domUnconstrained = "*".equals(dom.trim());
        boolean dowUnconstrained = "*".equals(dow.trim());
        if (domUnconstrained && dowUnconstrained) return true;
        if (domUnconstrained) return dowOk;
        if (dowUnconstrained) return domOk;
        return domOk || dowOk;
    }
}
