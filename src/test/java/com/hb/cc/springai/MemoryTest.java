package com.hb.cc.springai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link Memory} (Spring AI port): storage, index,
 * selection, extraction, consolidation.
 */
class MemoryTest {

    private static MemoryConfig config(Path tmp) {
        return new MemoryConfig(tmp.resolve(".memory"), 5, 10);
    }

    /** A ChatModel stub that always returns the canned text. */
    private static ChatModel stubModel(String canned) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return new ChatResponse(List.of(
                        new Generation(new AssistantMessage(canned))));
            }
        };
    }

    /** A ChatModel stub that always throws. */
    private static ChatModel failingModel() {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                throw new RuntimeException("simulated LLM failure");
            }
        };
    }

    // ---- scan + index -----------------------------------------------------

    @Test
    void scan_emptyDirReturnsEmptyIndex(@TempDir Path tmp) throws Exception {
        Files.createDirectory(tmp.resolve(".memory"));
        Memory m = new Memory(config(tmp), stubModel(""));
        m.scan();
        assertEquals("", m.readIndex());
    }

    @Test
    void writeMemory_createsFileAndRebuildsIndex(@TempDir Path tmp) {
        Memory m = new Memory(config(tmp), failingModel());
        m.writeMemory("user-preference-tabs", "user",
                "User prefers tabs for indentation",
                "User prefers using tabs, not spaces, for indentation.");
        String index = m.readIndex();
        assertTrue(index.contains("user-preference-tabs"),
                "index should contain the memory name, was: " + index);
        assertTrue(index.contains("User prefers tabs"),
                "index should contain the description, was: " + index);
        assertTrue(Files.exists(tmp.resolve(".memory/user-preference-tabs.md")),
                "memory file should exist");
    }

    @Test
    void writeMemory_slugifiesName(@TempDir Path tmp) {
        Memory m = new Memory(config(tmp), failingModel());
        m.writeMemory("User Preference Tabs", "user", "x", "y");
        assertTrue(Files.exists(tmp.resolve(".memory/user-preference-tabs.md")),
                "expected kebab-case file");
    }

    @Test
    void listAll_returnsAllMemoryEntries(@TempDir Path tmp) {
        Memory m = new Memory(config(tmp), failingModel());
        m.writeMemory("a", "user", "first memory", "body a");
        m.writeMemory("b", "feedback", "second memory", "body b");
        List<Memory.MemoryEntry> all = m.listAll();
        assertEquals(2, all.size());
        assertTrue(all.stream().anyMatch(e -> "a".equals(e.name())));
        assertTrue(all.stream().anyMatch(e -> "b".equals(e.name())));
    }

    @Test
    void readContent_returnsFullFile(@TempDir Path tmp) {
        Memory m = new Memory(config(tmp), failingModel());
        m.writeMemory("x", "user", "desc", "the body");
        String content = m.readContent("x.md");
        assertNotNull(content);
        assertTrue(content.contains("the body"));
    }

    // ---- select + load ----------------------------------------------------

    @Test
    void selectRelevant_fallsBackToKeywordMatch(@TempDir Path tmp) {
        Memory m = new Memory(config(tmp), failingModel());
        m.writeMemory("user-preference-tabs", "user",
                "User prefers tabs for indentation", "body");
        m.writeMemory("auth-rewrite-context", "project",
                "Auth rewrite is compliance-driven", "body");
        List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>();
        history.add(UserMessage.builder().text("I want to use tabs for code style").build());
        List<String> selected = m.selectRelevant(history);
        assertTrue(selected.contains("user-preference-tabs.md"),
                "expected user-preference-tabs in selection, was: " + selected);
        assertTrue(!selected.contains("auth-rewrite-context.md"),
                "auth-rewrite shouldn't be selected for tabs query");
    }

    @Test
    void selectRelevant_emptyHistoryReturnsEmptyList(@TempDir Path tmp) throws Exception {
        Files.createDirectory(tmp.resolve(".memory"));
        Memory m = new Memory(config(tmp), failingModel());
        assertEquals(0, m.selectRelevant(new ArrayList<>()).size());
    }

    @Test
    void loadMemories_buildsRelevantMemoriesBlock(@TempDir Path tmp) {
        Memory m = new Memory(config(tmp), failingModel());
        m.writeMemory("user-preference-tabs", "user",
                "User prefers tabs", "use tabs, not spaces");
        List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>();
        history.add(UserMessage.builder().text("let's write some code with tabs").build());
        String block = m.loadMemories(history);
        assertTrue(block.contains("<relevant_memories>"),
                "expected opening tag, was: " + block);
        assertTrue(block.contains("</relevant_memories>"),
                "expected closing tag, was: " + block);
        assertTrue(block.contains("use tabs, not spaces"),
                "expected memory body in block, was: " + block);
    }

    // ---- extract ----------------------------------------------------------

    @Test
    void extract_writesNewMemories(@TempDir Path tmp) {
        Memory m = new Memory(config(tmp), stubModel(
                "[{\"name\":\"user-likes-java\",\"type\":\"user\","
                + "\"description\":\"User likes Java\",\"body\":\"Prefers Java over Kotlin.\"}]"));
        List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>();
        history.add(UserMessage.builder().text("I really like Java for backend").build());
        history.add(new AssistantMessage("Noted! Java is great for backend."));
        int n = m.extract(history);
        assertEquals(1, n);
        assertTrue(Files.exists(tmp.resolve(".memory/user-likes-java.md")));
    }

    @Test
    void extract_returnsZeroOnEmptyArray(@TempDir Path tmp) {
        Memory m = new Memory(config(tmp), stubModel("[]"));
        List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>();
        history.add(UserMessage.builder().text("hello").build());
        int n = m.extract(history);
        assertEquals(0, n);
    }

    // ---- consolidate ------------------------------------------------------

    @Test
    void consolidate_noOpBelowThreshold(@TempDir Path tmp) {
        MemoryConfig cfg = new MemoryConfig(tmp.resolve(".memory"), 5, 10);
        Memory m = new Memory(cfg, stubModel("[]"));
        m.writeMemory("a", "user", "x", "y");
        m.writeMemory("b", "user", "x", "y");
        int n = m.consolidate();
        assertEquals(0, n, "no files should be touched below threshold");
        assertEquals(2, m.listAll().size());
    }

    @Test
    void consolidate_runsAboveThreshold(@TempDir Path tmp) {
        MemoryConfig cfg = new MemoryConfig(tmp.resolve(".memory"), 5, 10);
        Memory m = new Memory(cfg, stubModel(
                "[{\"name\":\"merged\",\"type\":\"user\","
                + "\"description\":\"merged memory\",\"body\":\"merged body\"}]"));
        for (int i = 0; i < 10; i++) {
            m.writeMemory("mem-" + i, "user", "desc " + i, "body " + i);
        }
        int n = m.consolidate();
        assertEquals(1, n, "expected 1 memory after consolidation, was: " + n);
        assertEquals(1, m.listAll().size());
    }

    // ---- frontmatter parsing ----------------------------------------------

    @Test
    void parseFrontmatter_extractsKeyValuePairs() {
        String text = "---\nname: test-mem\ntype: project\ndescription: A test\n---\nBody here";
        var meta = Memory.parseFrontmatter(text);
        assertEquals("test-mem", meta.get("name"));
        assertEquals("project", meta.get("type"));
        assertEquals("A test", meta.get("description"));
    }

    @Test
    void stripFrontmatter_returnsBody() {
        String text = "---\nname: x\n---\nThe body content";
        assertEquals("The body content", Memory.stripFrontmatter(text));
    }
}
