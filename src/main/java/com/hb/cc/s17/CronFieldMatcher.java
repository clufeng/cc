package com.hb.cc.s17;

/**
 * Single-field matching primitive for cron expressions.
 *
 * <p>Field syntax (matches the Python's {@code _cron_field_matches}):
 * <pre>
 *   star            any
 *   star-slash-N    value % N == 0
 *   a,b,c           any matches
 *   a-b             lo &lt;= value &lt;= hi
 *   N               value == N
 * </pre>
 *
 * <p>Validation is delegated to {@link CronExpr#parse(String)} for
 * cross-field concerns; this class only enforces single-field shape.
 * Out-of-bounds {@code value} returns false (doesn't throw).
 */
public final class CronFieldMatcher {

    private CronFieldMatcher() {}

    public static boolean matches(String field, int value, int lo, int hi) {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("Field is empty");
        }
        String f = field.trim();

        // wildcard
        if ("*".equals(f)) {
            return value >= lo && value <= hi;
        }

        // step: */N
        if (f.startsWith("*/")) {
            String stepStr = f.substring(2);
            if (!stepStr.matches("\\d+")) {
                throw new IllegalArgumentException("Invalid step: " + field);
            }
            int step = Integer.parseInt(stepStr);
            if (step <= 0) {
                throw new IllegalArgumentException("Step must be > 0: " + field);
            }
            return value >= lo && value <= hi && value % step == 0;
        }

        // list: a,b,c
        if (f.contains(",")) {
            for (String part : f.split(",")) {
                if (matches(part.trim(), value, lo, hi)) {
                    return true;
                }
            }
            return false;
        }

        // range: a-b
        if (f.contains("-")) {
            String[] parts = f.split("-", 2);
            if (!parts[0].matches("\\d+") || !parts[1].matches("\\d+")) {
                throw new IllegalArgumentException("Invalid range: " + field);
            }
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            if (a > b) {
                throw new IllegalArgumentException("Range start > end: " + field);
            }
            return value >= a && value <= b;
        }

        // exact: N
        if (!f.matches("\\d+")) {
            throw new IllegalArgumentException("Invalid field: " + field);
        }
        int n = Integer.parseInt(f);
        return n == value;
    }
}
