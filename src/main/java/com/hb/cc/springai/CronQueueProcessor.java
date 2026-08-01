package com.hb.cc.springai;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Independent daemon thread that wakes the agent when cron work is
 * queued AND the agent is idle.
 *
 * <p>The processor polls every {@link #DEFAULT_POLL_MS} ms:
 * <ol>
 *   <li>Checks {@code scheduler.hasWork()}. If false, returns.</li>
 *   <li>Tries {@code agentLock.tryLock()}. If agent is busy, returns.</li>
 *   <li>Re-checks {@code hasWork()} (in case drained by another path).</li>
 *   <li>Invokes the on-drain consumer with the current history list.</li>
 * </ol>
 */
public final class CronQueueProcessor {

    public static final long DEFAULT_POLL_MS = 200L;

    private final CronScheduler scheduler;
    private final ReentrantLock agentLock;
    private final Supplier<List<org.springframework.ai.chat.messages.Message>> historySupplier;
    private final Consumer<List<org.springframework.ai.chat.messages.Message>> onDrain;
    private volatile boolean shutdown = false;
    private Thread thread;

    public CronQueueProcessor(CronScheduler scheduler,
                              ReentrantLock agentLock,
                              Supplier<List<org.springframework.ai.chat.messages.Message>> historySupplier,
                              Consumer<List<org.springframework.ai.chat.messages.Message>> onDrain) {
        this.scheduler = scheduler;
        this.agentLock = agentLock;
        this.historySupplier = historySupplier;
        this.onDrain = onDrain;
    }

    public synchronized void start() {
        if (thread != null && thread.isAlive()) return;
        shutdown = false;
        thread = new Thread(this::run, "cron-queue-processor");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void shutdown() {
        shutdown = true;
        if (thread != null) thread.interrupt();
    }

    private void run() {
        while (!shutdown && !Thread.currentThread().isInterrupted()) {
            try {
                processOnce();
                Thread.sleep(DEFAULT_POLL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                System.err.println("[queue processor error] " + t.getMessage());
            }
        }
    }

    public void processOnce() {
        if (!scheduler.hasWork()) return;
        if (!agentLock.tryLock()) return;
        try {
            if (!scheduler.hasWork()) return;
            List<org.springframework.ai.chat.messages.Message> history = historySupplier.get();
            if (history == null) return;
            onDrain.accept(history);
        } finally {
            agentLock.unlock();
        }
    }
}
