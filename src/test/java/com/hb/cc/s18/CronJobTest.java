package com.hb.cc.s18;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link CronJob} record shape -- accessors, equality, and the
 * two boolean flags used by the scheduler.
 */
class CronJobTest {

    @Test
    void recordAccessors_returnConstructorArgs() {
        CronJob job = new CronJob("cron_000001", "0 9 * * *", "run tests", true, true);
        assertEquals("cron_000001", job.id());
        assertEquals("0 9 * * *", job.cron());
        assertEquals("run tests", job.prompt());
        assertTrue(job.recurring());
        assertTrue(job.durable());
    }

    @Test
    void recordEquality_basedOnAllFields() {
        CronJob a = new CronJob("cron_000001", "0 9 * * *", "run tests", true, true);
        CronJob b = new CronJob("cron_000001", "0 9 * * *", "run tests", true, true);
        CronJob c = new CronJob("cron_000001", "0 9 * * *", "different", true, true);
        assertEquals(a, b);
        assertNotEquals(a, c);
    }

    @Test
    void oneShotJob_recurringIsFalse() {
        CronJob job = new CronJob("cron_x", "* * * * *", "ping", false, false);
        assertEquals(false, job.recurring());
        assertEquals(false, job.durable());
    }

    @Test
    void toString_includesAllFields() {
        CronJob job = new CronJob("cron_000001", "0 9 * * *", "run tests", true, true);
        String s = job.toString();
        assertTrue(s.contains("cron_000001"));
        assertTrue(s.contains("0 9 * * *"));
        assertTrue(s.contains("run tests"));
    }
}
