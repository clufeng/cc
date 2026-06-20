package com.hb.cc.s20;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.List;
import java.util.Map;

/**
 * s17: autonomous teammate helpers — idle polling and task-board
 * auto-claim.
 *
 * <p>The {@link #idlePoll(String, List, MessageBus, TaskStore)} function
 * is called between the teammate's WORK phases. It loops up to
 * {@link #IDLE_TIMEOUT_SECONDS} seconds (default 60s), checking every
 * {@link #IDLE_POLL_INTERVAL_SECONDS} seconds (default 5s):
 * <ol>
 *   <li><b>Inbox first</b> — if a {@code shutdown_request} arrives, send a
 *       {@code shutdown_response} ack and return {@code "shutdown"}. If any
 *       other message arrives, inject it as a {@code <inbox>...</inbox>}
 *       user message and return {@code "work"}.</li>
 *   <li><b>Task board second</b> — if no inbox message but
 *       {@link TaskStore#scanUnclaimed()} returns tasks, claim the first
 *       one and inject a {@code <auto-claimed>...</auto-claimed>} message,
 *       then return {@code "work"}.</li>
 *   <li>Otherwise return {@code "timeout"} when the full budget is exhausted.</li>
 * </ol>
 *
 * <p>Concurrency: this class is stateless — all state lives in
 * {@link MessageBus}, {@link TaskStore}, and the caller's {@code history}
 * list. The teaching version uses sleep-poll; real CC uses
 * {@code idle_notification} + 500ms mailbox polling + fs.watch task list.
 */
public final class AutonomousAgent {

    /** Sleep between inbox/board checks. 5 seconds matches the Python. */
    public static final int IDLE_POLL_INTERVAL_SECONDS = 5;

    /** Total idle budget. After this, idle_poll returns "timeout". */
    public static final int IDLE_TIMEOUT_SECONDS = 60;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private AutonomousAgent() {}

    /**
     * Run the IDLE phase for {@code name}. Uses the production poll
     * interval ({@link #IDLE_POLL_INTERVAL_SECONDS}).
     */
    public static String idlePoll(String name, List<ChatMessage> history,
                                  MessageBus bus, TaskStore taskStore) {
        return idlePoll(name, history, bus, taskStore, IDLE_POLL_INTERVAL_SECONDS);
    }

    /**
     * Run the IDLE phase for {@code name} with a configurable poll
     * interval.
     *
     * @param name              the teammate's agent name (used to read its mailbox)
     * @param history           the teammate's conversation history (mutated to
     *                          append injected inbox / auto-claimed messages)
     * @param bus               the message bus
     * @param taskStore         the task store (for {@link TaskStore#scanUnclaimed()})
     * @param pollIntervalSec   seconds to sleep between inbox/board checks.
     *                          Use {@code 0} for tests (busy-poll) — the loop
     *                          will then run for a 3-iteration budget.
     * @return {@code "work"} if a new message or unclaimed task was found
     *         (history mutated), {@code "shutdown"} if a shutdown_request
     *         arrived (history NOT mutated), or {@code "timeout"} if the
     *         full budget was exhausted.
     */
    public static String idlePoll(String name, List<ChatMessage> history,
                                  MessageBus bus, TaskStore taskStore,
                                  int pollIntervalSec) {
        int iterations = pollIntervalSec > 0
                ? IDLE_TIMEOUT_SECONDS / pollIntervalSec
                : 3;  // for tests: busy-poll with a 3-iteration budget
        for (int i = 0; i < iterations
                && !Thread.currentThread().isInterrupted(); i++) {
            if (pollIntervalSec > 0) {
                try {
                    Thread.sleep(pollIntervalSec * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return "timeout";
                }
            }

            // ① Inbox check first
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
                            + " approved shutdown in idle ("
                            + (reqId.isEmpty() ? "?" : reqId) + ")");
                    return "shutdown";
                }
            }
            if (!inbox.isEmpty()) {
                String json;
                try {
                    json = MAPPER.writeValueAsString(inbox);
                } catch (Exception e) {
                    json = "[]";
                }
                history.add(UserMessage.from("<inbox>" + json + "</inbox>"));
                System.out.println("[idle] " + name
                        + " found inbox messages");
                return "work";
            }

            // ② Task board scan
            try {
                List<Task> unclaimed = taskStore.scanUnclaimed();
                if (!unclaimed.isEmpty()) {
                    Task task = unclaimed.get(0);
                    String result = taskStore.claim(task.id(), name);
                    if (result.startsWith("Claimed")) {
                        history.add(UserMessage.from(
                                "<auto-claimed>Task " + task.id() + ": "
                                        + task.subject() + "</auto-claimed>"));
                        System.out.println("[idle] " + name
                                + " auto-claimed: " + task.subject());
                        return "work";
                    }
                    System.out.println("[idle] " + name
                            + " claim failed: " + result);
                }
            } catch (Exception e) {
                // scanUnclaimed can fail if .tasks/ is corrupt or
                // permissions changed. Log and continue — the timeout
                // budget will eventually expire.
                System.err.println("[idle] " + name
                        + " board scan error: " + e.getMessage());
            }
        }
        System.out.println("[idle] " + name
                + " timeout (" + IDLE_TIMEOUT_SECONDS + "s)");
        return "timeout";
    }

    /**
     * Test-only convenience: idle-poll without sleeping. Same as
     * {@code idlePoll(name, history, bus, store, 0)} but reads more
     * obviously at call sites.
     */
    public static String idlePollNoSleep(String name, List<ChatMessage> history,
                                          MessageBus bus, TaskStore taskStore) {
        return idlePoll(name, history, bus, taskStore, 0);
    }

    private static String extractRequestId(Message m) {
        Map<String, Object> meta = m.metadata();
        if (meta == null) return "";
        Object reqIdObj = meta.get("request_id");
        return reqIdObj == null ? "" : reqIdObj.toString();
    }
}
