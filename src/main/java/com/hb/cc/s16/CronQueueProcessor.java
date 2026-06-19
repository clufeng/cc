package com.hb.cc.s16;

import dev.langchain4j.data.message.ChatMessage;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Independent daemon thread that wakes the agent when cron work is
 * queued AND the agent is idle. Mirrors the Python's
 * {@code queue_processor_loop}.
 *
 * <p>The processor polls every {@link #DEFAULT_POLL_MS} ms. On each
 * tick it:
 * <ol>
 *   <li>Checks {@link CronScheduler#hasWork()}. If false, returns.</li>
 *   <li>Tries {@code agentLock.tryLock()}. If the agent is busy
 *       (REPL handling user input), returns.</li>
 *   <li>Re-checks {@code hasWork()} (in case the queue was drained
 *       between steps 1 and 2).</li>
 *   <li>Invokes the on-drain consumer with the current history list
 *       (fetched via the {@code historySupplier}). The consumer drains
 *       the queue, injects the fired jobs as user messages, and calls
 *       {@code agent.run(history)}.</li>
 * </ol>
 *
 * <p>The history is supplied lazily because the REPL holds the
 * reference and the list mutates over time.
 */
public final class CronQueueProcessor {

    /** Default processor poll interval. */
    public static final long DEFAULT_POLL_MS = 200L;

    private final CronScheduler scheduler;
    private final ReentrantLock agentLock;
    private final Supplier<List<ChatMessage>> historySupplier;
    private final Consumer<List<ChatMessage>> onDrain;
    private volatile boolean shutdown = false;
    private Thread thread;

    public CronQueueProcessor(CronScheduler scheduler,
                              ReentrantLock agentLock,
                              Supplier<List<ChatMessage>> historySupplier,
                              Consumer<List<ChatMessage>> onDrain) {
        if (scheduler == null) throw new IllegalArgumentException("scheduler");
        if (agentLock == null) throw new IllegalArgumentException("agentLock");
        if (historySupplier == null) throw new IllegalArgumentException("historySupplier");
        if (onDrain == null) throw new IllegalArgumentException("onDrain");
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
        if (thread != null) {
            thread.interrupt();
        }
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

    /**
     * One iteration of the processor body -- check queue + idle
     * lock, drain into the on-drain consumer if both conditions hold.
     * No sleep. Public for deterministic testing.
     */
    public void processOnce() {
        if (!scheduler.hasWork()) return;
        if (!agentLock.tryLock()) return;  // agent busy
        try {
            if (!scheduler.hasWork()) return;  // drained by another path
            List<ChatMessage> history = historySupplier.get();
            if (history == null) return;  // no history yet
            onDrain.accept(history);
        } finally {
            agentLock.unlock();
        }
    }
}
