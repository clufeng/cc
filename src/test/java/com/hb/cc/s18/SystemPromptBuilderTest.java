package com.hb.cc.s18;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link SystemPromptBuilder}: section assembly, cache,
 * buildContext.
 */
class SystemPromptBuilderTest {

    private static final Path WORKDIR = Path.of("/tmp");
    private static final Path MEMORY_INDEX = WORKDIR.resolve(".memory").resolve("MEMORY.md");

    private static SystemPromptBuilder defaultBuilder() {
        Map<String, String> sections = new java.util.LinkedHashMap<>();
        sections.put("identity", "You are a coding agent. Act, don't explain.");
        sections.put("tools", "Available tools: %s.");
        sections.put("workspace", "Working directory: %s");
        sections.put("memory", "Relevant memories:\n%s");
        return new SystemPromptBuilder(sections);
    }

    // ---- assemble ---------------------------------------------------------

    @Test
    void assemble_includesIdentityToolsAndWorkspace_always() {
        SystemPromptBuilder b = defaultBuilder();
        Map<String, Object> ctx = Map.of(
                "enabled_tools", List.of("bash", "read_file"),
                "workspace", "/tmp/work",
                "memories", "");
        String out = b.assemble(ctx);
        assertTrue(out.contains("You are a coding agent. Act, don't explain."),
                "identity section missing, was: " + out);
        assertTrue(out.contains("Available tools: bash, read_file"),
                "tools section missing, was: " + out);
        assertTrue(out.contains("Working directory: /tmp/work"),
                "workspace section missing, was: " + out);
    }

    @Test
    void assemble_includesMemorySectionWhenMemoriesPresent() {
        SystemPromptBuilder b = defaultBuilder();
        Map<String, Object> ctx = Map.of(
                "enabled_tools", List.of("bash"),
                "workspace", "/tmp",
                "memories", "user-preference-tabs");
        String out = b.assemble(ctx);
        assertTrue(out.contains("Relevant memories:"),
                "memory section header missing, was: " + out);
        assertTrue(out.contains("user-preference-tabs"),
                "memory content missing, was: " + out);
    }

    @Test
    void assemble_omitsMemorySectionWhenNoMemories() {
        SystemPromptBuilder b = defaultBuilder();
        Map<String, Object> ctx = Map.of(
                "enabled_tools", List.of("bash"),
                "workspace", "/tmp",
                "memories", "");
        String out = b.assemble(ctx);
        assertFalse(out.contains("Relevant memories"),
                "memory section should be omitted when no memories, was: " + out);
    }

    @Test
    void assemble_toolsSectionReflectsEnabledTools() {
        SystemPromptBuilder b = defaultBuilder();
        Map<String, Object> ctx = Map.of(
                "enabled_tools", List.of("bash", "read_file", "write_file"),
                "workspace", "/tmp",
                "memories", "");
        String out = b.assemble(ctx);
        assertTrue(out.contains("bash, read_file, write_file"),
                "tools section should reflect enabled_tools, was: " + out);
    }

    // ---- get / cache ------------------------------------------------------

    @Test
    void get_returnsSamePromptForSameContext() {
        SystemPromptBuilder b = defaultBuilder();
        Map<String, Object> ctx = Map.of(
                "enabled_tools", List.of("bash"),
                "workspace", "/tmp",
                "memories", "");
        String p1 = b.get(ctx);
        String p2 = b.get(ctx);
        assertEquals(p1, p2);
    }

    @Test
    void get_returnsNewPromptWhenContextChanges() {
        SystemPromptBuilder b = defaultBuilder();
        Map<String, Object> ctx1 = Map.of(
                "enabled_tools", List.of("bash"),
                "workspace", "/tmp/a",
                "memories", "");
        Map<String, Object> ctx2 = Map.of(
                "enabled_tools", List.of("bash"),
                "workspace", "/tmp/b",
                "memories", "");
        String p1 = b.get(ctx1);
        String p2 = b.get(ctx2);
        assertFalse(p1.equals(p2), "different context should produce different prompt");
    }

    @Test
    void get_handlesNestedMapInContext() {
        SystemPromptBuilder b = defaultBuilder();
        Map<String, Object> ctx = Map.of(
                "enabled_tools", List.of("bash"),
                "workspace", "/tmp",
                "memories", "",
                "nested", Map.of("key", "value"));
        // No exception thrown = test passes
        String p = b.get(ctx);
        assertTrue(p.contains("You are a coding agent"));
    }

    // ---- buildContext ----------------------------------------------------

    @Test
    void buildContext_includesEnabledToolsAndWorkdir() {
        Map<String, Object> ctx = SystemPromptBuilder.buildContext(
                Path.of("/tmp/work"),
                List.of("bash", "read_file"),
                Path.of("/tmp/work/.memory/MEMORY.md"));
        assertEquals(List.of("bash", "read_file"), ctx.get("enabled_tools"));
        assertEquals("/tmp/work", ctx.get("workspace"));
    }

    @Test
    void buildContext_includesMemoryWhenFileHasContent(@TempDir Path tmp) throws IOException {
        Path memDir = tmp.resolve(".memory");
        Files.createDirectories(memDir);
        Path memIdx = memDir.resolve("MEMORY.md");
        Files.writeString(memIdx, "- [test](test.md) -- a test memory", StandardCharsets.UTF_8);
        Map<String, Object> ctx = SystemPromptBuilder.buildContext(
                tmp, List.of("bash"), memIdx);
        assertEquals("- [test](test.md) -- a test memory", ctx.get("memories"));
    }

    @Test
    void buildContext_excludesMemoryWhenFileEmpty(@TempDir Path tmp) throws IOException {
        Path memDir = tmp.resolve(".memory");
        Files.createDirectories(memDir);
        Path memIdx = memDir.resolve("MEMORY.md");
        Files.writeString(memIdx, "   \n\n  ", StandardCharsets.UTF_8);
        Map<String, Object> ctx = SystemPromptBuilder.buildContext(
                tmp, List.of("bash"), memIdx);
        assertEquals("", ctx.get("memories"));
    }

    // -- s16 new: tools list grows to 17 (14 from s15 + 3 protocol) --

    @Test
    void buildContext_worksWithSeventeenToolNames() {
        // The agent now has 17 tools; the prompt builder must accept
        // a longer list without breaking the cache key or the
        // %s substitution in the tools section.
        List<String> tools = List.of(
                "bash", "read_file", "write_file",
                "create_task", "list_tasks", "get_task", "claim_task", "complete_task",
                "schedule_cron", "list_crons", "cancel_cron",
                "spawn_teammate", "send_message", "check_inbox",
                "request_shutdown", "request_plan", "review_plan");
        Map<String, Object> ctx = SystemPromptBuilder.buildContext(
                WORKDIR, tools, MEMORY_INDEX);
        assertEquals(tools, ctx.get("enabled_tools"));

        String prompt = defaultBuilder().get(ctx);
        assertTrue(prompt.contains("schedule_cron"));
        assertTrue(prompt.contains("list_crons"));
        assertTrue(prompt.contains("cancel_cron"));
        assertTrue(prompt.contains("spawn_teammate"));
        assertTrue(prompt.contains("send_message"));
        assertTrue(prompt.contains("check_inbox"));
        assertTrue(prompt.contains("request_shutdown"));
        assertTrue(prompt.contains("request_plan"));
        assertTrue(prompt.contains("review_plan"));
    }
}
