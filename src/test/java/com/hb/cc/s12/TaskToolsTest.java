package com.hb.cc.s12;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives {@link TaskTools}: 5 handler functions and 5 tool specifications.
 */
class TaskToolsTest {

    // ── specifications ──

    @Test
    void specifications_countIs5() {
        assertEquals(5, TaskTools.specifications().size());
    }

    @Test
    void specifications_containAllRequiredNames() {
        Set<String> names = new HashSet<>();
        for (ToolSpecification spec : TaskTools.specifications()) {
            names.add(spec.name());
        }
        assertEquals(Set.of("create_task", "list_tasks", "get_task", "claim_task", "complete_task"), names);
    }

    @Test
    void specifications_haveDescriptions() {
        for (ToolSpecification spec : TaskTools.specifications()) {
            assertNotNull(spec.description(), "missing description on " + spec.name());
            assertTrue(spec.description().length() > 5, "description too short on " + spec.name());
        }
    }

    // ── handlers ──

    @Test
    void handlers_containAll5() throws IOException {
        Map<String, ToolHandler> handlers = TaskTools.handlers(new TaskStore(java.nio.file.Files.createTempDirectory("tt-")));
        assertEquals(5, handlers.size());
        assertTrue(handlers.containsKey("create_task"));
        assertTrue(handlers.containsKey("list_tasks"));
        assertTrue(handlers.containsKey("get_task"));
        assertTrue(handlers.containsKey("claim_task"));
        assertTrue(handlers.containsKey("complete_task"));
    }

    @Test
    void create_handler_createsAndReturnsMessage(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        ToolHandler h = TaskTools.handlers(store).get("create_task");
        String out = h.execute(Map.of(
                "subject", "alpha",
                "description", "the first task"));
        assertTrue(out.contains("alpha"), "msg should mention subject, was: " + out);
        assertTrue(out.contains("Created"), "msg should say Created, was: " + out);
        // File actually created on disk
        assertEquals(1, store.list().size());
    }

    @Test
    void create_handler_acceptsBlockedByList(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        Task parent = store.create("parent", "", List.of());
        ToolHandler h = TaskTools.handlers(store).get("create_task");
        String out = h.execute(Map.of(
                "subject", "child",
                "blockedBy", List.of(parent.id())));
        assertTrue(out.contains("blockedBy"), "msg should mention blockedBy, was: " + out);
        assertTrue(out.contains(parent.id()), "msg should list parent id, was: " + out);
    }

    @Test
    void list_handler_formatsWithStatusIcons(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        store.create("pending task", "", List.of());
        store.create("done task", "", List.of());
        // Mark the second as done
        List<Task> ts = store.list();
        store.save(new Task(ts.get(1).id(), ts.get(1).subject(), ts.get(1).description(),
                Task.Status.COMPLETED, "x", ts.get(1).blockedBy()));

        ToolHandler h = TaskTools.handlers(store).get("list_tasks");
        String out = h.execute(Map.of());
        assertTrue(out.contains("○"), "should show ○ for pending, was: " + out);
        assertTrue(out.contains("✓"), "should show ✓ for completed, was: " + out);
        assertTrue(out.contains("pending task"));
        assertTrue(out.contains("done task"));
    }

    @Test
    void list_handler_emptyStore_returnsFriendlyMessage(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        ToolHandler h = TaskTools.handlers(store).get("list_tasks");
        String out = h.execute(Map.of());
        assertTrue(out.contains("No tasks") || out.toLowerCase().contains("no tasks"),
                "should say no tasks, was: " + out);
    }

    @Test
    void get_handler_returnsPrettyJson(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        Task t = store.create("alpha", "the description", List.of());
        ToolHandler h = TaskTools.handlers(store).get("get_task");
        String out = h.execute(Map.of("task_id", t.id()));
        assertTrue(out.contains(t.id()), "should contain id, was: " + out);
        assertTrue(out.contains("alpha"));
        assertTrue(out.contains("the description"));
        assertTrue(out.contains("PENDING"), "status should be PENDING, was: " + out);
    }

    @Test
    void get_handler_unknownId_returnsErrorMessage(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        ToolHandler h = TaskTools.handlers(store).get("get_task");
        String out = h.execute(Map.of("task_id", "nonexistent"));
        assertTrue(out.contains("Error") || out.contains("not found"),
                "should report error, was: " + out);
    }

    @Test
    void claim_handler_claimsTaskAndReturnsMessage(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        Task t = store.create("solo", "", List.of());
        ToolHandler h = TaskTools.handlers(store).get("claim_task");
        String out = h.execute(Map.of("task_id", t.id()));
        assertTrue(out.contains("Claimed"), "msg should say Claimed, was: " + out);
        Task after = store.load(t.id());
        assertEquals(Task.Status.IN_PROGRESS, after.status());
    }

    @Test
    void claim_handler_blockedTask_returnsBlockedMessage(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        Task dep = store.create("dep", "", List.of());
        Task t = store.create("child", "", List.of(dep.id()));
        ToolHandler h = TaskTools.handlers(store).get("claim_task");
        String out = h.execute(Map.of("task_id", t.id()));
        assertTrue(out.contains("Blocked"), "should report blocked, was: " + out);
    }

    @Test
    void complete_handler_completesAndReportsUnblocked(@TempDir Path tmp) throws IOException {
        TaskStore store = new TaskStore(tmp);
        Task schema = store.create("schema", "", List.of());
        Task tests = store.create("tests", "", List.of(schema.id()));
        store.claim(schema.id(), "alice");
        ToolHandler h = TaskTools.handlers(store).get("complete_task");
        String out = h.execute(Map.of("task_id", schema.id()));
        assertTrue(out.contains("Completed"), "msg should say Completed, was: " + out);
        assertTrue(out.contains("Unblocked"), "msg should report unblocked, was: " + out);
        assertTrue(out.contains("tests"), "msg should mention tests, was: " + out);
    }
}
