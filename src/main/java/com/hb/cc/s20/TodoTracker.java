package com.hb.cc.s20;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * s20: in-memory todo list + the rounds-since-todo counter that
 * the agent loop uses to nudge the model every 3 dispatches.
 *
 * <p>Mirrors the Python teaching example's
 * {@code CURRENT_TODOS} list + {@code rounds_since_todo} counter
 * + {@code _normalize_todos} validator.
 */
public final class TodoTracker {

    private static final List<String> VALID_STATUSES = List.of("pending", "in_progress", "completed");

    private List<Map<String, Object>> todos = List.of();
    public int roundsSinceTodo = 0;

    public void update(List<Map<String, Object>> list) {
        if (list == null) {
            this.todos = List.of();
        } else {
            this.todos = List.copyOf(list);
        }
        this.roundsSinceTodo = 0;
    }

    public List<Map<String, Object>> get() {
        return todos;
    }

    /**
     * Validate and apply. Returns a {@link Result} with an error
     * string when validation fails; otherwise the list is updated
     * and {@link #roundsSinceTodo} is reset.
     */
    public Result validateAndUpdate(List<Map<String, Object>> list) {
        if (list == null) {
            return new Result("Error: todos is null", null);
        }
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> map)) {
                return new Result("Error: todos[" + i + "] must be an object", null);
            }
            Map<?, ?> m = (Map<?, ?>) item;
            if (!m.containsKey("content") || !m.containsKey("status")) {
                return new Result(
                        "Error: todos[" + i + "] missing 'content' or 'status'", null);
            }
            Object status = m.get("status");
            if (!(status instanceof String s) || !VALID_STATUSES.contains(s)) {
                return new Result(
                        "Error: todos[" + i + "] has invalid status '" + status + "'", null);
            }
        }
        // Normalize keys to String,Object
        List<Map<String, Object>> normalized = new ArrayList<>(list.size());
        for (Object item : list) {
            Map<?, ?> m = (Map<?, ?>) item;
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                copy.put(String.valueOf(e.getKey()), e.getValue());
            }
            normalized.add(Collections.unmodifiableMap(copy));
        }
        this.todos = Collections.unmodifiableList(normalized);
        this.roundsSinceTodo = 0;
        return new Result(null, this.todos);
    }

    /** Tuple of (error message, applied list). Exactly one is non-null. */
    public record Result(String error, List<Map<String, Object>> applied) {}

    /**
     * String-returning variant for use as a {@code TodoDelegate}.
     * Returns "Updated N todos" on success, or "Error: ..." on failure.
     */
    public String validateAndUpdateString(List<Map<String, Object>> list) {
        Result r = validateAndUpdate(list);
        if (r.error() != null) return r.error();
        return "Updated " + r.applied().size() + " todos";
    }
}
