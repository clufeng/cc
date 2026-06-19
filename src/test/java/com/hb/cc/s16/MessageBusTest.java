package com.hb.cc.s16;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link MessageBus} behavior -- file-based mailboxes.
 *
 * <p>Each agent has a {@code .mailboxes/<name>.jsonl} file. {@code send}
 * appends one JSON line; {@code readInbox} reads the whole file then
 * deletes it (consume-once semantics).
 *
 * <p>This is the same destructive read pattern as the Python teaching
 * example -- "if two threads read the same inbox at the same time,
 * one of them might delete the file before the other reads it". The
 * Java port adds an internal lock around read+delete to make the
 * single-process case race-free.
 */
class MessageBusTest {

    @Test
    void send_then_readInbox_returnsTheMessage(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "bob", "hello bob", "message");
        List<Message> inbox = bus.readInbox("bob");
        assertEquals(1, inbox.size());
        Message m = inbox.get(0);
        assertEquals("alice", m.from());
        assertEquals("bob", m.to());
        assertEquals("hello bob", m.content());
        assertEquals("message", m.type());
        assertTrue(m.ts() > 0, "timestamp should be positive, was: " + m.ts());
    }

    @Test
    void send_multipleMessages_returnsInOrder(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "bob", "first");
        bus.send("alice", "bob", "second");
        bus.send("alice", "bob", "third");
        List<Message> inbox = bus.readInbox("bob");
        assertEquals(3, inbox.size());
        assertEquals("first", inbox.get(0).content());
        assertEquals("second", inbox.get(1).content());
        assertEquals("third", inbox.get(2).content());
    }

    @Test
    void readInbox_isDestructive_deletesTheFile(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "bob", "hi");
        List<Message> first = bus.readInbox("bob");
        assertEquals(1, first.size());
        // Second read should be empty (file deleted)
        List<Message> second = bus.readInbox("bob");
        assertTrue(second.isEmpty(),
                "expected empty inbox after destructive read, got: " + second);
    }

    @Test
    void readInbox_unknownAgent_returnsEmptyList(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        List<Message> inbox = bus.readInbox("nonexistent");
        assertNotNull(inbox);
        assertTrue(inbox.isEmpty());
    }

    @Test
    void send_differentRecipients_keepsMailboxesSeparate(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "bob", "for bob");
        bus.send("alice", "carol", "for carol");
        List<Message> bobInbox = bus.readInbox("bob");
        List<Message> carolInbox = bus.readInbox("carol");
        assertEquals(1, bobInbox.size());
        assertEquals(1, carolInbox.size());
        assertEquals("for bob", bobInbox.get(0).content());
        assertEquals("for carol", carolInbox.get(0).content());
    }

    @Test
    void send_defaultTypeIsMessage(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "bob", "hi");
        List<Message> inbox = bus.readInbox("bob");
        assertEquals("message", inbox.get(0).type());
    }

    @Test
    void hasMailbox_trueAfterSend_falseAfterRead(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        assertFalse(bus.hasMailbox("bob"));
        bus.send("alice", "bob", "hi");
        assertTrue(bus.hasMailbox("bob"));
        bus.readInbox("bob");
        assertFalse(bus.hasMailbox("bob"),
                "mailbox file should be deleted after read");
    }

    // ── s16: metadata overload ─────────────────────────────────

    @Test
    void send_withMetadata_overload_includesMetadataOnRead(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        Map<String, Object> meta = Map.of("request_id", "req_1", "approve", true);
        bus.send("lead", "alice", "shut down", "shutdown_request", meta);
        List<Message> inbox = bus.readInbox("alice");
        assertEquals(1, inbox.size());
        Message m = inbox.get(0);
        assertEquals("shutdown_request", m.type());
        assertNotNull(m.metadata(), "metadata should round-trip through JSONL");
        assertEquals("req_1", m.metadata().get("request_id"));
        assertEquals(true, m.metadata().get("approve"));
    }

    @Test
    void send_withoutMetadata_messageHasEmptyOrNullMetadata(@TempDir Path tmp) {
        MessageBus bus = new MessageBus(tmp);
        bus.send("alice", "bob", "hi");
        List<Message> inbox = bus.readInbox("bob");
        Message m = inbox.get(0);
        // Acceptable: metadata is null OR an empty map
        if (m.metadata() != null) {
            assertTrue(m.metadata().isEmpty(),
                    "metadata should be empty when no metadata sent, was: " + m.metadata());
        }
    }
}
