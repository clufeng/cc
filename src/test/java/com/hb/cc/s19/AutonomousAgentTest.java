package com.hb.cc.s19;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link AutonomousAgent#idlePoll(String, List, MessageBus, TaskStore)}.
 *
 * <p>The idle poll loop has three return values:
 * <ul>
 *   <li>{@code "shutdown"} — a {@code shutdown_request} arrived in the
 *       inbox; teammate acks and exits.</li>
 *   <li>{@code "work"} — either an ordinary inbox message arrived (injected
 *       as {@code <inbox>...</inbox>}) or an unclaimed task was found and
 *       auto-claimed (injected as {@code <auto-claimed>...</auto-claimed>}).</li>
 *   <li>{@code "timeout"} — both inbox and task board were quiet for the
 *       full budget.</li>
 * </ul>
 *
 * <p>Tests use {@code IDLE_POLL_INTERVAL_SECONDS = 0} (busy-poll) so they
 * don't hang. The full budget runs as fast as the loop can iterate.
 */
class AutonomousAgentTest {

    private MessageBus bus(Path tmp) {
        return new MessageBus(tmp.resolve(".mailboxes"));
    }

    private TaskStore store(Path tmp) throws IOException {
        return new TaskStore(tmp);
    }

    // ── shutdown_request handling ─────────────────────────────────

    @Test
    void idlePoll_shutdownRequestInInbox_returnsShutdown(@TempDir Path tmp)
            throws IOException {
        MessageBus bus = bus(tmp);
        bus.send("lead", "alice", "shut down",
                Message.TYPE_SHUTDOWN_REQUEST,
                Map.of("request_id", "req_1"));

        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        String result = AutonomousAgent.idlePollNoSleep("alice", history, bus, store(tmp));
        assertEquals("shutdown", result);

        // Alice sent a shutdown_response back to lead with the same request_id
        List<Message> leadInbox = bus.readInbox("lead");
        assertEquals(1, leadInbox.size());
        Message ack = leadInbox.get(0);
        assertEquals(Message.TYPE_SHUTDOWN_RESPONSE, ack.type());
        assertEquals("req_1", ack.metadata().get("request_id"));
        assertEquals(true, ack.metadata().get("approve"));
    }

    // ── inbox injection ───────────────────────────────────────────

    @Test
    void idlePoll_nonProtocolInboxMessage_returnsWorkAndInjectsInbox(
            @TempDir Path tmp) throws IOException {
        MessageBus bus = bus(tmp);
        bus.send("lead", "alice", "do something new");

        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        String result = AutonomousAgent.idlePollNoSleep("alice", history, bus, store(tmp));
        assertEquals("work", result);
        assertEquals(1, history.size(),
                "expected exactly one injected user message, got: " + history.size());
        String text = history.get(0).toString();
        assertTrue(text.contains("do something new"),
                "injected text should contain the inbox message, was: " + text);
        assertTrue(text.contains("<inbox>"),
                "injected text should be wrapped in <inbox> tags, was: " + text);
    }

    // ── task board auto-claim ─────────────────────────────────────

    @Test
    void idlePoll_unclaimedTask_claimsAndInjectsAutoClaimed(@TempDir Path tmp)
            throws IOException {
        MessageBus bus = bus(tmp);
        TaskStore s = store(tmp);
        s.create("do the schema", "", List.of());

        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        String result = AutonomousAgent.idlePollNoSleep("alice", history, bus, s);
        assertEquals("work", result);

        // Task is now claimed by alice
        List<Task> tasks = s.list();
        assertEquals(Task.Status.IN_PROGRESS, tasks.get(0).status());
        assertEquals("alice", tasks.get(0).owner());

        // History has the <auto-claimed> message
        assertEquals(1, history.size());
        String text = history.get(0).toString();
        assertTrue(text.contains("<auto-claimed>"),
                "should be wrapped in <auto-claimed> tags, was: " + text);
        assertTrue(text.contains("do the schema"),
                "should mention the subject, was: " + text);
    }

    @Test
    void idlePoll_skipsTasksWithOwner(@TempDir Path tmp) throws IOException {
        MessageBus bus = bus(tmp);
        TaskStore s = store(tmp);
        Task t = s.create("t", "", List.of());
        s.claim(t.id(), "bob");

        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        String result = AutonomousAgent.idlePollNoSleep("alice", history, bus, s);
        assertEquals("timeout", result,
                "alice should NOT auto-claim a task already owned by bob");

        // Bob still owns it
        Task after = s.load(t.id());
        assertEquals("bob", after.owner());
    }

    @Test
    void idlePoll_skipsTasksWithIncompleteDeps(@TempDir Path tmp)
            throws IOException {
        MessageBus bus = bus(tmp);
        TaskStore s = store(tmp);
        // Make `dep` IN_PROGRESS so it's not auto-claimable, and only
        // `child` (which is blocked by `dep`) is left. Then scanUnclaimed
        // must skip child because `dep` isn't completed yet.
        Task dep = s.create("dep", "", List.of());
        s.claim(dep.id(), "bob");
        s.create("child", "blocked by dep", List.of(dep.id()));

        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        String result = AutonomousAgent.idlePollNoSleep("alice", history, bus, s);
        assertEquals("timeout", result,
                "alice should NOT auto-claim a task with incomplete deps");

        // child is still pending, unclaimed
        List<Task> tasks = s.list();
        Task child = tasks.stream()
                .filter(t -> t.subject().equals("child"))
                .findFirst().orElseThrow();
        assertEquals(Task.Status.PENDING, child.status());
    }

    @Test
    void idlePoll_inboxTakesPrecedenceOverTaskBoard(@TempDir Path tmp)
            throws IOException {
        MessageBus bus = bus(tmp);
        TaskStore s = store(tmp);
        // Both inbox AND unclaimed task present; inbox wins (shutdown).
        bus.send("lead", "alice", "shut down",
                Message.TYPE_SHUTDOWN_REQUEST,
                Map.of("request_id", "req_x"));
        s.create("orphan", "", List.of());

        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        String result = AutonomousAgent.idlePollNoSleep("alice", history, bus, s);
        assertEquals("shutdown", result,
                "shutdown_request should be handled even when unclaimed tasks exist");

        // Orphan is still unclaimed — alice didn't get a chance to claim it
        List<Task> tasks = s.list();
        Task orphan = tasks.stream()
                .filter(t -> t.subject().equals("orphan"))
                .findFirst().orElseThrow();
        assertEquals(Task.Status.PENDING, orphan.status());
        assertNotNull(orphan);
    }

    // ── timeout ──────────────────────────────────────────────────

    @Test
    void idlePoll_quietInboxAndBoard_returnsTimeout(@TempDir Path tmp)
            throws IOException {
        MessageBus bus = bus(tmp);
        TaskStore s = store(tmp);

        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        String result = AutonomousAgent.idlePollNoSleep("alice", history, bus, s);
        assertEquals("timeout", result);
        // No history mutation on timeout
        assertEquals(0, history.size());
    }

    @Test
    void idlePoll_emptyTaskBoardAndInbox_returnsTimeout(@TempDir Path tmp)
            throws IOException {
        MessageBus bus = bus(tmp);
        // no .tasks/ at all — store() creates it; an empty store is fine
        TaskStore s = store(tmp);

        List<dev.langchain4j.data.message.ChatMessage> history = new ArrayList<>();
        String result = AutonomousAgent.idlePollNoSleep("alice", history, bus, s);
        assertEquals("timeout", result);
    }
}
