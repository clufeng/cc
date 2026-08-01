package com.hb.cc.springai;

import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

/**
 * Autonomous teammate helpers — idle polling and task-board
 * auto-claim.
 *
 * <p>{@link #idlePoll(String, List, MessageBus, TaskStore)} runs
 * the IDLE phase: polls inbox and task board every
 * {@link #IDLE_POLL_INTERVAL_SECONDS} seconds for up to
 * {@link #IDLE_TIMEOUT_SECONDS} total.
 */
public final class AutonomousAgent {

    public static final int IDLE_POLL_INTERVAL_SECONDS = 5;
    public static final int IDLE_TIMEOUT_SECONDS = 60;

    private AutonomousAgent() {}

    public static String idlePoll(String name, List<org.springframework.ai.chat.messages.Message> history,
                                  MessageBus bus, TaskStore taskStore) {
        return idlePoll(name, history, bus, taskStore, IDLE_POLL_INTERVAL_SECONDS);
    }

    public static String idlePoll(String name, List<org.springframework.ai.chat.messages.Message> history,
                                  MessageBus bus, TaskStore taskStore,
                                  int pollIntervalSec) {
        int iterations = pollIntervalSec > 0
                ? IDLE_TIMEOUT_SECONDS / pollIntervalSec
                : 3;
        for (int i = 0; i < iterations && !Thread.currentThread().isInterrupted(); i++) {
            if (pollIntervalSec > 0) {
                try {
                    Thread.sleep(pollIntervalSec * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return "timeout";
                }
            }

            List<Message> inbox = bus.readInbox(name);
            for (Message m : inbox) {
                if (Message.TYPE_SHUTDOWN_REQUEST.equals(m.type())) {
                    String reqId = extractRequestId(m);
                    Map<String, Object> ack = reqId.isEmpty()
                            ? Map.of("approve", true)
                            : Map.of("request_id", reqId, "approve", true);
                    bus.send(name, "lead", "Shutting down gracefully.",
                            Message.TYPE_SHUTDOWN_RESPONSE, ack);
                    System.out.println("[protocol] " + name
                            + " approved shutdown in idle (" + reqId + ")");
                    return "shutdown";
                }
            }
            if (!inbox.isEmpty()) {
                history.add(UserMessage.builder()
                        .text("<inbox>" + inbox + "</inbox>").build());
                System.out.println("[idle] " + name + " found inbox messages");
                return "work";
            }

            try {
                List<Task> unclaimed = taskStore.scanUnclaimed();
                if (!unclaimed.isEmpty()) {
                    Task task = unclaimed.get(0);
                    String result = taskStore.claim(task.id(), name);
                    if (result.startsWith("Claimed")) {
                        history.add(UserMessage.builder()
                                .text("<auto-claimed>Task " + task.id() + ": "
                                        + task.subject() + "</auto-claimed>").build());
                        System.out.println("[idle] " + name
                                + " auto-claimed: " + task.subject());
                        return "work";
                    }
                }
            } catch (Exception e) {
                System.err.println("[idle] " + name
                        + " board scan error: " + e.getMessage());
            }
        }
        System.out.println("[idle] " + name + " timeout (" + IDLE_TIMEOUT_SECONDS + "s)");
        return "timeout";
    }

    public static String idlePollNoSleep(String name,
                                        List<org.springframework.ai.chat.messages.Message> history,
                                        MessageBus bus, TaskStore taskStore) {
        return idlePoll(name, history, bus, taskStore, 0);
    }

    private static String extractRequestId(Message m) {
        if (m.metadata() == null) return "";
        Object reqIdObj = m.metadata().get("request_id");
        return reqIdObj == null ? "" : reqIdObj.toString();
    }
}
