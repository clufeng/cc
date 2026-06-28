package com.hb.cc.springai;

/**
 * Single-field matching primitive for cron expressions.
 *
 * <p>Field syntax:
 * <pre>
 *   star            any
 *   N            value % N == 0
 *   a,b,c           any matches
 *   a-b             lo &lt;= value &lt;= hi
 *   N               value == N
 * </pre>
 */
public final class CronFieldMatcher {

    private CronFieldMatcher() {}

    public static boolean matches(String field, int value, int lo, int hi) {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("Field is empty");
        }
        String f = field.trim();

        if ("*".equals(f)) {
            return value >= lo && value <= hi;
        }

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

        if (f.contains(",")) {
            for (String part : f.split(",")) {
                if (matches(part.trim(), value, lo, hi)) return true;
            }
            return false;
        }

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

        if (!f.matches("\\d+")) {
            throw new IllegalArgumentException("Invalid field: " + field);
        }
        return Integer.parseInt(f) == value;
    }
}
