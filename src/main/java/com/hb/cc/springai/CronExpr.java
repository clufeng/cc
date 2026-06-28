package com.hb.cc.springai;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * Parsed 5-field cron expression with standard matching semantics.
 *
 * <p>Field order: {@code minute hour day-of-month month day-of-week}.
 * Standard cron rule: minute/hour/month must all match; DOM and DOW use OR
 * semantics (if both constrained, either matching is enough).
 *
 * <p>Weekday convention: Java's {@code DayOfWeek} is MON=1..SUN=7;
 * cron uses SUN=0..SAT=6. Conversion: {@code (dt.getDayOfWeek().getValue() % 7)}.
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
        CronFieldMatcher.matches(field, lo, lo, hi);
        if (field.matches("\\d+")) {
            int n = Integer.parseInt(field);
            if (n < lo || n > hi) {
                throw new IllegalArgumentException("Value " + n + " out of bounds ["
                        + lo + "-" + hi + "]");
            }
        }
    }

    public boolean matches(LocalDateTime dt) {
        if (dt == null) return false;
        int dowVal = dt.getDayOfWeek().getValue() % 7;
        boolean m = CronFieldMatcher.matches(minute, dt.getMinute(), 0, 59);
        boolean h = CronFieldMatcher.matches(hour, dt.getHour(), 0, 23);
        boolean domOk = CronFieldMatcher.matches(dom, dt.getDayOfMonth(), 1, 31);
        boolean monthOk = CronFieldMatcher.matches(month, dt.getMonthValue(), 1, 12);
        boolean dowOk = CronFieldMatcher.matches(dow, dowVal, 0, 6);
        if (!(m && h && monthOk)) return false;
        boolean domUnconstrained = "*".equals(dom.trim());
        boolean dowUnconstrained = "*".equals(dow.trim());
        if (domUnconstrained && dowUnconstrained) return true;
        if (domUnconstrained) return dowOk;
        if (dowUnconstrained) return domOk;
        return domOk || dowOk;
    }
}
