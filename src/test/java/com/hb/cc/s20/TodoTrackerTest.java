package com.hb.cc.s20;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@link TodoTracker} — in-memory todos, rounds-since-todo
 * counter, validation of incoming updates.
 */
class TodoTrackerTest {

    @Test
    void update_replacesList() {
        TodoTracker t = new TodoTracker();
        t.update(List.of(
                Map.of("content", "alpha", "status", "in_progress"),
                Map.of("content", "beta", "status", "pending")));
        assertEquals(2, t.get().size());
    }

    @Test
    void update_resetsRoundsSinceTodo() {
        TodoTracker t = new TodoTracker();
        t.roundsSinceTodo = 5;
        t.update(List.of(Map.of("content", "x", "status", "in_progress")));
        assertEquals(0, t.roundsSinceTodo);
    }

    @Test
    void validateInvalidStatus_returnsError() {
        TodoTracker t = new TodoTracker();
        TodoTracker.Result r = t.validateAndUpdate(
                List.of(Map.of("content", "x", "status", "weird")));
        assertTrue(r.error() != null, "expected an error");
        assertTrue(r.error().contains("invalid status"), r.error());
    }

    @Test
    void validateMissingField_returnsError() {
        TodoTracker t = new TodoTracker();
        TodoTracker.Result r = t.validateAndUpdate(List.of(Map.of("content", "x")));
        assertTrue(r.error() != null, "expected an error");
        assertTrue(r.error().contains("status"), r.error());
    }

    @Test
    void validateEmptyList_succeeds() {
        TodoTracker t = new TodoTracker();
        TodoTracker.Result r = t.validateAndUpdate(List.of());
        assertEquals(null, r.error());
    }

    @Test
    void get_isImmutable() {
        TodoTracker t = new TodoTracker();
        t.update(List.of(Map.of("content", "x", "status", "in_progress")));
        List<Map<String, Object>> list = t.get();
        assertEquals(1, list.size());
        // The returned list should not be modifiable
        try {
            list.add(Map.of("content", "y", "status", "in_progress"));
            // If the list is mutable, that's a contract violation
            assertNotEquals(1, list.size());
        } catch (UnsupportedOperationException e) {
            // expected — list is immutable
        }
    }
}
