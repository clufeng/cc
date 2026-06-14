package com.hb.cc.s06;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Stateful TODO list for s05.
 *
 * <p>Mirrors the Python teaching example's {@code CURRENT_TODOS} global:
 * an in-memory list of items with a status, normalised on each update
 * and rendered for the terminal when the model calls {@code todo_write}.
 *
 * <p>Concurrency: not thread-safe — the agent loop is single-threaded.
 */
public final class TodoState {

    public enum Status { pending, in_progress, completed }

    /** A single todo item. */
    public record Todo(String content, Status status) {}

    private final List<Todo> current = new ArrayList<>();

    /** Read-only snapshot. */
    public List<Todo> current() {
        return Collections.unmodifiableList(current);
    }

    /**
     * Replace the current list with the given todos. Always succeeds —
     * the list has already been normalised by {@link #normalize} before
     * being passed in.
     */
    public List<String> update(List<Todo> todos) {
        current.clear();
        current.addAll(todos);
        return List.of();
    }

    // ═══════════════════════════════════════════════════════════
    //  Normalise — accept whatever the model's tool_use gives us
    // ═══════════════════════════════════════════════════════════

    /**
     * Convert the raw tool-args input (a {@code List<Map<String,Object>>})
     * into a list of {@link Todo} records. Returns {@link Optional#empty()}
     * if the input can't be parsed.
     */
    @SuppressWarnings("unchecked")
    public static Optional<List<Todo>> normalize(Object raw) {
        if (!(raw instanceof List<?> rawList)) {
            return Optional.empty();
        }
        List<Todo> out = new ArrayList<>(rawList.size());
        for (int i = 0; i < rawList.size(); i++) {
            Object item = rawList.get(i);
            if (!(item instanceof Map)) {
                return Optional.empty();
            }
            Map<String, Object> map = (Map<String, Object>) item;
            Object content = map.get("content");
            Object status = map.get("status");
            if (!(content instanceof String s) || s.isBlank()) {
                return Optional.empty();
            }
            if (!(status instanceof String st)) {
                return Optional.empty();
            }
            Status parsed = parseStatus(st);
            if (parsed == null) {
                return Optional.empty();
            }
            out.add(new Todo(s, parsed));
        }
        return Optional.of(Collections.unmodifiableList(out));
    }

    private static Status parseStatus(String s) {
        for (Status st : Status.values()) {
            if (st.name().equals(s)) return st;
        }
        return null;
    }

    // ═══════════════════════════════════════════════════════════
    //  Render — terminal display
    // ═══════════════════════════════════════════════════════════

    private static final String ESC = String.valueOf((char) 27);
    private static final String YELLOW = ESC + "[33m";
    private static final String CYAN = ESC + "[36m";
    private static final String GREEN = ESC + "[32m";
    private static final String RESET = ESC + "[0m";

    private static final Set<String> VALID_STATUSES = Set.of(
            "pending", "in_progress", "completed");

    /** Backward-compat: expose valid status names for tool spec generation. */
    public static java.util.Set<String> validStatuses() {
        return Collections.unmodifiableSet(VALID_STATUSES);
    }

    /**
     * Render a one-line-per-item display. ANSI colour codes mirror the
     * Python teaching example (yellow heading, cyan in-progress, green
     * completed, blank for pending).
     */
    public String render() {
        StringBuilder sb = new StringBuilder();
        sb.append('\n').append(YELLOW).append("## Current Tasks").append(RESET).append('\n');
        if (current.isEmpty()) {
            sb.append("  (no tasks)\n");
            return sb.toString();
        }
        for (Todo t : current) {
            String icon = switch (t.status()) {
                case pending     -> " ";
                case in_progress -> CYAN + "▸" + RESET;
                case completed   -> GREEN + "✓" + RESET;
            };
            sb.append("  [").append(icon).append("] ").append(t.content()).append('\n');
        }
        return sb.toString();
    }
}
