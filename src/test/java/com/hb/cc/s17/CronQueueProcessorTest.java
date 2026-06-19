package com.hb.cc.s17;

import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link CronQueueProcessor} behavior -- wakes the agent only
 * when there is queued work AND the agent is idle.
 */
class CronQueueProcessorTest {

    /** A fixed clock that always matches {@code * * * * *}. */
    private static final LocalDateTime FIXED = LocalDateTime.of(2026, 6, 19, 9, 0, 0);

    @Test
    void processOnce_noWork_doesNothing() {
        // No jobs scheduled -> hasWork() is false -> processOnce skips
        CronScheduler s = new CronScheduler(null, () -> FIXED);
        ReentrantLock agentLock = new ReentrantLock();
        AtomicInteger callCount = new AtomicInteger();
        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        CronQueueProcessor p = new CronQueueProcessor(s, agentLock,
                () -> history, hist -> callCount.incrementAndGet());
        p.processOnce();
        assertEquals(0, callCount.get());
    }

    @Test
    void processOnce_hasWorkAndIdle_callsOnDrain() {
        CronScheduler s = new CronScheduler(null, () -> FIXED);
        s.schedule("* * * * *", "x", true, false);
        // Tick: the wildcard matches the fixed clock
        s.tickOnce();
        assertTrue(s.hasWork());

        ReentrantLock agentLock = new ReentrantLock();
        AtomicInteger callCount = new AtomicInteger();
        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        CronQueueProcessor p = new CronQueueProcessor(s, agentLock,
                () -> history, hist -> callCount.incrementAndGet());
        p.processOnce();
        assertEquals(1, callCount.get());
        // Note: the consumer in this test doesn't drain the queue --
        // the processor's contract is to call the consumer, not to
        // drain itself. The agent loop drains on its own.
    }

    @Test
    void processOnce_agentBusyFromOtherThread_doesNotCallOnDrain() throws Exception {
        CronScheduler s = new CronScheduler(null, () -> FIXED);
        s.schedule("* * * * *", "x", true, false);
        s.tickOnce();
        assertTrue(s.hasWork());

        ReentrantLock agentLock = new ReentrantLock();
        // Hold the lock from a separate thread so tryLock from this
        // thread (the test thread) cannot re-acquire it.
        java.util.concurrent.CountDownLatch lockHeld = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            agentLock.lock();
            try {
                lockHeld.countDown();
                release.await();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } finally {
                agentLock.unlock();
            }
        });
        holder.start();
        assertTrue(lockHeld.await(1, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(agentLock.isLocked());

        try {
            AtomicInteger callCount = new AtomicInteger();
            List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
            CronQueueProcessor p = new CronQueueProcessor(s, agentLock,
                    () -> history, hist -> callCount.incrementAndGet());
            p.processOnce();
            assertEquals(0, callCount.get(),
                    "expected no call when lock is held by another thread, got: "
                            + callCount.get());
            assertTrue(s.hasWork(),
                    "queue should still have work when consumer was not called");
        } finally {
            release.countDown();
            holder.join(2_000);
        }
    }

    @Test
    void processOnce_drainInjectsIntoHistory(@TempDir Path tmp) {
        CronScheduler s = new CronScheduler(tmp.resolve(".scheduled_tasks.json"),
                () -> FIXED);
        s.schedule("* * * * *", "wake up", true, false);
        s.tickOnce();

        ReentrantLock agentLock = new ReentrantLock();
        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        List<List<dev.langchain4j.data.message.ChatMessage>> seen = new ArrayList<>();
        CronQueueProcessor p = new CronQueueProcessor(s, agentLock,
                () -> history,
                hist -> {
                    // mimic AgentLoop: drain the queue, append UserMessages
                    List<CronJob> fired = s.drainQueue();
                    for (CronJob j : fired) {
                        hist.add(UserMessage.from("[Scheduled] " + j.prompt()));
                    }
                    seen.add(new ArrayList<>(hist));
                });
        p.processOnce();
        assertEquals(1, seen.size());
        // The history should contain a UserMessage with [Scheduled] wake up
        long scheduledCount = seen.get(0).stream()
                .filter(m -> m instanceof UserMessage um
                        && um.hasSingleText()
                        && um.singleText().contains("[Scheduled] wake up"))
                .count();
        assertEquals(1, scheduledCount);
    }
}
