package com.hb.cc.s18;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * File-based message bus. Each agent has a {@code .mailboxes/<name>.jsonl}
 * file. {@link #send} appends a single JSON line; {@link #readInbox}
 * reads the whole file then deletes it (consume-once semantics).
 *
 * <p>Mirrors the Python teaching example exactly. The Python
 * acknowledges that "if two threads read the same inbox at the
 * same time, one of them might delete the file before the other
 * reads it — losing messages." This Java port adds a per-bus
 * intrinsic lock around the read+delete block to make the
 * single-process case race-free; cross-process races still exist
 * (and are an explicit teaching simplification).
 *
 * <p>Why files instead of an in-memory queue? Three reasons:
 * <ol>
 *   <li>Observable from the file system — useful for debugging.</li>
 *   <li>Cross-thread, cross-process, cross-machine (in principle).</li>
 *   <li>Matches what real CC does (it uses
 *       {@code ~/.claude/teams/<team>/inboxes/<name>.json}).</li>
 * </ol>
 */
public final class MessageBus {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<Message>> MSG_TYPE = new TypeReference<>() {};

    private final Path mailboxDir;
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * @param mailboxDir directory that will contain {@code <name>.jsonl}
     *                   files. Created if missing.
     */
    public MessageBus(Path mailboxDir) {
        this.mailboxDir = mailboxDir;
        try {
            Files.createDirectories(mailboxDir);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Cannot create mailbox dir: " + mailboxDir, e);
        }
    }

    /** Append a message to {@code to_agent}'s mailbox. */
    public void send(String from, String to, String content) {
        send(from, to, content, Message.TYPE_MESSAGE, Collections.emptyMap());
    }

    /** Append a message to {@code to_agent}'s mailbox with explicit type. */
    public void send(String from, String to, String content, String type) {
        send(from, to, content, type, Collections.emptyMap());
    }

    /**
     * Append a message with explicit type and metadata. The metadata
     * is used by protocol messages (s16) to carry {@code request_id},
     * {@code approve}, etc.
     */
    public void send(String from, String to, String content, String type,
                     Map<String, Object> metadata) {
        Message msg = new Message(from, to, content, type, nowSeconds(),
                metadata == null ? Collections.emptyMap() : metadata);
        Path file = mailboxFile(to);
        try {
            // Append as one line. We hold a brief lock so two sends
            // can't interleave their writes (the file would still
            // be valid JSONL, but line boundaries would still be
            // atomic without it -- this lock is just hygiene).
            lock.lock();
            try {
                String line = MAPPER.writeValueAsString(msg);
                Files.writeString(file, line + "\n",
                        StandardCharsets.UTF_8,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            } finally {
                lock.unlock();
            }
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Cannot append to mailbox: " + file, e);
        }
    }

    /**
     * Read and delete the agent's inbox. Returns the messages in
     * send-order. Returns an empty list if the mailbox doesn't exist.
     */
    public List<Message> readInbox(String agent) {
        Path file = mailboxFile(agent);
        // Destructive read -- read + delete under a lock so two
        // threads can't both get the same messages and have one
        // delete before the other reads.
        lock.lock();
        try {
            if (!Files.exists(file)) return Collections.emptyList();
            try {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                List<Message> out = new ArrayList<>(lines.size());
                for (String line : lines) {
                    if (line.isBlank()) continue;
                    try {
                        out.add(MAPPER.readValue(line, Message.class));
                    } catch (IOException parseErr) {
                        // Skip malformed line but keep going
                        System.err.println("[bus] skipping malformed line in "
                                + file + ": " + parseErr.getMessage());
                    }
                }
                Files.delete(file);
                return out;
            } catch (IOException e) {
                throw new IllegalStateException(
                        "Cannot read inbox: " + file, e);
            }
        } finally {
            lock.unlock();
        }
    }

    /** True if a mailbox file currently exists for {@code agent}. */
    public boolean hasMailbox(String agent) {
        return Files.exists(mailboxFile(agent));
    }

    /** Read-only view of the mailbox directory. */
    public Path mailboxDir() {
        return mailboxDir;
    }

    private Path mailboxFile(String agent) {
        return mailboxDir.resolve(agent + ".jsonl");
    }

    private static double nowSeconds() {
        return System.currentTimeMillis() / 1000.0;
    }
}
