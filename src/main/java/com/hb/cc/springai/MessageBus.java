package com.hb.cc.springai;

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
 * File-based message bus. Each agent has a {@code .mailboxes/<name>.jsonl} file.
 * {@code send} appends a JSON line; {@code readInbox} reads and deletes it.
 */
public final class MessageBus {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<Message>> MSG_TYPE = new TypeReference<>() {};

    private final Path mailboxDir;
    private final ReentrantLock lock = new ReentrantLock();

    public MessageBus(Path mailboxDir) {
        this.mailboxDir = mailboxDir;
        try {
            Files.createDirectories(mailboxDir);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create mailbox dir: " + mailboxDir, e);
        }
    }

    public void send(String from, String to, String content) {
        send(from, to, content, Message.TYPE_MESSAGE, Collections.emptyMap());
    }

    public void send(String from, String to, String content, String type) {
        send(from, to, content, type, Collections.emptyMap());
    }

    public void send(String from, String to, String content, String type, Map<String, Object> metadata) {
        Message msg = new Message(from, to, content, type, nowSeconds(),
                metadata == null ? Collections.emptyMap() : metadata);
        Path file = mailboxFile(to);
        try {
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
            throw new IllegalStateException("Cannot append to mailbox: " + file, e);
        }
    }

    public List<Message> readInbox(String agent) {
        Path file = mailboxFile(agent);
        lock.lock();
        try {
            if (!Files.exists(file)) return Collections.emptyList();
            try {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                List<Message> out = new ArrayList<>();
                for (String line : lines) {
                    if (line.isBlank()) continue;
                    try {
                        out.add(MAPPER.readValue(line, Message.class));
                    } catch (IOException parseErr) {
                        System.err.println("[bus] skipping malformed line in " + file + ": " + parseErr.getMessage());
                    }
                }
                Files.delete(file);
                return out;
            } catch (IOException e) {
                throw new IllegalStateException("Cannot read inbox: " + file, e);
            }
        } finally {
            lock.unlock();
        }
    }

    public boolean hasMailbox(String agent) {
        return Files.exists(mailboxFile(agent));
    }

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
