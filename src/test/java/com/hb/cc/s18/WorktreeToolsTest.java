package com.hb.cc.s18;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins {@link WorktreeTools} — the 3 Lead tool specs and handlers.
 *
 * <p>The handlers delegate to {@link WorktreeRegistry} and
 * {@link TaskStore}; this test asserts only the tool surface
 * (count, names, dispatch wiring, error paths).
 */
class WorktreeToolsTest {

    @Test
    void specifications_returnsThreeTools() {
        List<ToolSpecification> specs = WorktreeTools.specifications();
        assertEquals(3, specs.size(), "expected create/remove/keep");
    }

    @Test
    void specifications_containsExpectedNames() {
        List<String> names = WorktreeTools.specifications().stream()
                .map(ToolSpecification::name)
                .toList();
        assertTrue(names.contains("create_worktree"), names.toString());
        assertTrue(names.contains("remove_worktree"), names.toString());
        assertTrue(names.contains("keep_worktree"), names.toString());
    }

    @Test
    void handlers_containThreeEntries(@TempDir Path tmp) throws IOException {
        WorktreeRegistry r = new WorktreeRegistry(tmp);
        TaskStore s = new TaskStore(tmp);
        Map<String, ToolHandler> handlers = WorktreeTools.handlers(r, s);
        assertEquals(3, handlers.size());
        assertNotNull(handlers.get("create_worktree"));
        assertNotNull(handlers.get("remove_worktree"));
        assertNotNull(handlers.get("keep_worktree"));
    }

    @Test
    void createWorktreeHandler_invalidName_returnsErrorString(
            @TempDir Path tmp) throws IOException {
        WorktreeRegistry r = new WorktreeRegistry(tmp);
        TaskStore s = new TaskStore(tmp);
        Map<String, ToolHandler> handlers = WorktreeTools.handlers(r, s);

        String out = handlers.get("create_worktree").execute(
                java.util.Map.of("name", ""));
        assertTrue(out.startsWith("Error:"), out);
    }

    @Test
    void removeWorktreeHandler_nonExistent_returnsNotFound(
            @TempDir Path tmp) throws IOException {
        WorktreeRegistry r = new WorktreeRegistry(tmp);
        TaskStore s = new TaskStore(tmp);
        Map<String, ToolHandler> handlers = WorktreeTools.handlers(r, s);

        String out = handlers.get("remove_worktree").execute(
                java.util.Map.of("name", "nope"));
        assertTrue(out.contains("not found"), out);
    }

    @Test
    void keepWorktreeHandler_invalidName_returnsError(
            @TempDir Path tmp) throws IOException {
        WorktreeRegistry r = new WorktreeRegistry(tmp);
        TaskStore s = new TaskStore(tmp);
        Map<String, ToolHandler> handlers = WorktreeTools.handlers(r, s);

        String out = handlers.get("keep_worktree").execute(
                java.util.Map.of("name", ""));
        assertTrue(out.startsWith("Error:"), out);
    }
}
