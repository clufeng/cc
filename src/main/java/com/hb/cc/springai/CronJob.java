package com.hb.cc.springai;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A registered cron job -- five fields, all final.
 *
 * <p>Uses a process-wide atomic counter for unique ids.
 */
public record CronJob(String id, String cron, String prompt,
                      boolean recurring, boolean durable) {

    private static final AtomicLong COUNTER = new AtomicLong(0);

    public static CronJob of(String cron, String prompt, boolean recurring, boolean durable) {
        long n = COUNTER.incrementAndGet();
        return new CronJob(String.format("cron_%06d", n), cron, prompt, recurring, durable);
    }

    public CronJob {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(cron, "cron");
        Objects.requireNonNull(prompt, "prompt");
    }
}
