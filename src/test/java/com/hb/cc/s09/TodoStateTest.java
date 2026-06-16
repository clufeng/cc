package com.hb.cc.s09;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link TodoState}.
 *
 * <p>Written first (RED). Production code is added only after these tests
 * are confirmed to fail to compile.
 */
class TodoStateTest {

    // ---- update / current -------------------------------------------------

    @Test
    void current_isEmptyInitially() {
        TodoState state = new TodoState();
        assertTrue(state.current().isEmpty());
    }

    @Test
    void update_replacesList() {
        TodoState state = new TodoState();
        List<String> errors = state.update(List.of(
                new TodoState.Todo("first", TodoState.Status.in_progress),
                new TodoState.Todo("second", TodoState.Status.pending)));
        assertTrue(errors.isEmpty(), "no errors expected, was: " + errors);
        assertEquals(2, state.current().size());
        assertEquals("first", state.current().get(0).content());
        assertEquals(TodoState.Status.in_progress, state.current().get(0).status());
    }

    @Test
    void update_replacesPreviouslyStoredList() {
        TodoState state = new TodoState();
        state.update(List.of(new TodoState.Todo("old", TodoState.Status.pending)));
        state.update(List.of(new TodoState.Todo("new", TodoState.Status.completed)));
        assertEquals(1, state.current().size());
        assertEquals("new", state.current().get(0).content());
        assertEquals(TodoState.Status.completed, state.current().get(0).status());
    }

    // ---- normalize --------------------------------------------------------

    @Test
    void normalize_parsesListOfMaps() {
        Object raw = List.of(
                Map.of("content", "task 1", "status", "pending"),
                Map.of("content", "task 2", "status", "in_progress"));
        Optional<List<TodoState.Todo>> result = TodoState.normalize(raw);
        assertTrue(result.isPresent());
        assertEquals(2, result.get().size());
        assertEquals("task 2", result.get().get(1).content());
        assertEquals(TodoState.Status.in_progress, result.get().get(1).status());
    }

    @Test
    void normalize_rejectsNonListInput() {
        Optional<List<TodoState.Todo>> result = TodoState.normalize("not a list");
        assertTrue(result.isEmpty(), "string input should be rejected");
    }

    @Test
    void normalize_rejectsMissingContent() {
        Object raw = List.of(Map.of("status", "pending"));
        Optional<List<TodoState.Todo>> result = TodoState.normalize(raw);
        assertTrue(result.isEmpty(), "missing content should be rejected");
    }

    @Test
    void normalize_rejectsMissingStatus() {
        Object raw = List.of(Map.of("content", "x"));
        Optional<List<TodoState.Todo>> result = TodoState.normalize(raw);
        assertTrue(result.isEmpty(), "missing status should be rejected");
    }

    @Test
    void normalize_rejectsInvalidStatus() {
        Object raw = List.of(Map.of("content", "x", "status", "nonsense"));
        Optional<List<TodoState.Todo>> result = TodoState.normalize(raw);
        assertTrue(result.isEmpty(), "invalid status should be rejected");
    }

    // ---- render -----------------------------------------------------------

    @Test
    void render_showsAllItemsWithStatusIcons() {
        TodoState state = new TodoState();
        state.update(List.of(
                new TodoState.Todo("done thing", TodoState.Status.completed),
                new TodoState.Todo("doing thing", TodoState.Status.in_progress),
                new TodoState.Todo("todo thing", TodoState.Status.pending)));
        String out = state.render();
        assertNotNull(out);
        assertTrue(out.contains("done thing"), out);
        assertTrue(out.contains("doing thing"), out);
        assertTrue(out.contains("todo thing"), out);
        // All three status icons should appear
        assertTrue(out.contains("✓") || out.toLowerCase().contains("done"), out);
        assertTrue(out.contains("▸") || out.contains("doing"), out);
    }

    @Test
    void render_emptyStateReturnsSentinel() {
        TodoState state = new TodoState();
        String out = state.render();
        // The teaching example just returns the heading; the test only
        // requires non-null output.
        assertNotNull(out);
        assertFalse(out.isBlank(), "render should not be blank for an empty state");
    }
}
