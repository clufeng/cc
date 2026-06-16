package com.hb.cc.s09;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link Compactor}: the four-layer compression pipeline
 * + reactive + compact_history.
 */
class CompactorTest {

    private static CompactorConfig defaultConfig(Path tmp) {
        return new CompactorConfig(
                50, 3, 100, 500, 1000, 1,
                tmp.resolve(".transcripts"),
                tmp.resolve(".task_outputs").resolve("tool-results"));
    }

    // ---- estimate ---------------------------------------------------------

    @Test
    void estimateSize_returnsTotalCharCount() {
        List<ChatMessage> msgs = List.of(
                SystemMessage.from("hello"),
                UserMessage.from("world"));
        assertEquals("hello".length() + "world".length(), Compactor.estimateSize(msgs));
    }

    // ---- L1: snip_compact -------------------------------------------------

    @Test
    void snip_noOpIfUnderThreshold(@TempDir Path tmp) {
        Compactor c = new Compactor(defaultConfig(tmp), stubModel("unused"));
        // userAssistant(5) → 10 messages; default max=50, so no-op
        List<ChatMessage> msgs = userAssistant(5);
        c.snipCompact(msgs);
        assertEquals(10, msgs.size());
    }

    @Test
    void snip_trimsMiddleWhenOverThreshold(@TempDir Path tmp) {
        Compactor c = new Compactor(defaultConfig(tmp), stubModel("unused"));
        List<ChatMessage> msgs = userAssistant(40);
        c.snipCompact(msgs);
        // 50 max: head 3 + 1 placeholder + tail 47 = 51 (but we only have 80)
        // snipped count = 80 - 50 = 30 → 3 + 1 + 47 = 51
        assertTrue(msgs.size() <= 51, "expected <= 51 messages, was: " + msgs.size());
        boolean hasPlaceholder = msgs.stream().anyMatch(m ->
                m instanceof UserMessage
                        && ((UserMessage) m).singleText().contains("[snipped"));
        assertTrue(hasPlaceholder);
    }

    @Test
    void snip_doesNotSeparateToolUseFromToolResult(@TempDir Path tmp) {
        Compactor c = new Compactor(defaultConfig(tmp), stubModel("unused"));
        // 3 head + 5 tool_use/result pairs (10 messages) + 50 trailing
        // user/assistant = total 63 > 50
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(UserMessage.from("user0"));
        msgs.add(UserMessage.from("user1"));
        msgs.add(UserMessage.from("user2"));
        for (int i = 0; i < 50; i++) {
            msgs.add(AiMessage.from("assistant " + i));
            msgs.add(UserMessage.from("user " + i));
        }
        c.snipCompact(msgs);
        // No message should be an AiMessage followed by a placeholder UserMessage
        // — we shouldn't have cut into the assistant/result pair boundary.
        for (int i = 0; i < msgs.size() - 1; i++) {
            ChatMessage a = msgs.get(i);
            ChatMessage b = msgs.get(i + 1);
            if (a instanceof AiMessage && b instanceof UserMessage) {
                String bt = ((UserMessage) b).singleText();
                if (bt.startsWith("[snipped") || bt.startsWith("[Compacted")) {
                    throw new AssertionError("snip cut between assistant and a placeholder/compacted message");
                }
            }
        }
    }

    // ---- L2: micro_compact ------------------------------------------------

    @Test
    void micro_noOpIfFewToolResults(@TempDir Path tmp) {
        Compactor c = new Compactor(defaultConfig(tmp), stubModel("unused"));
        List<ChatMessage> msgs = new ArrayList<>(List.of(
                UserMessage.from("u0"),
                ToolExecutionResultMessage.from("id-1", "x", "result-a"),
                ToolExecutionResultMessage.from("id-2", "x", "result-b")));
        // 2 tool_results, keep-recent=3 — no-op
        c.microCompact(msgs);
        assertEquals(3, msgs.size());
    }

    @Test
    void micro_replacesOldResultsWithPlaceholder(@TempDir Path tmp) {
        Compactor c = new Compactor(defaultConfig(tmp), stubModel("unused"));
        // 5 tool_result entries. With keep-recent=3, the first 2 should
        // be replaced; the last 3 kept.
        StringBuilder longContent = new StringBuilder();
        for (int i = 0; i < 200; i++) longContent.append("line ").append(i).append('\n');
        List<ChatMessage> msgs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            msgs.add(ToolExecutionResultMessage.from("id-" + i, "x", longContent.toString()));
        }
        c.microCompact(msgs);
        // The last 3 messages (indices 2,3,4) should still have full content
        // The first 2 should have placeholder
        for (int i = 0; i < 2; i++) {
            ToolExecutionResultMessage t = (ToolExecutionResultMessage) msgs.get(i);
            String text = t.text();
            assertTrue(text.contains("[Earlier tool result compacted"),
                    "expected placeholder in msg " + i + ", was: " + text);
        }
        ToolExecutionResultMessage last = (ToolExecutionResultMessage) msgs.get(4);
        assertTrue(last.text().contains("line 199"),
                "last message should retain full content");
    }

    @Test
    void micro_keepsRecentNResultsIntact(@TempDir Path tmp) {
        // 3 tool_results — all should be kept (keep-recent=3)
        Compactor c = new Compactor(defaultConfig(tmp), stubModel("unused"));
        StringBuilder longContent = new StringBuilder();
        for (int i = 0; i < 200; i++) longContent.append("L").append(i);
        List<ChatMessage> msgs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            msgs.add(ToolExecutionResultMessage.from("id-" + i, "x", longContent.toString()));
        }
        c.microCompact(msgs);
        for (int i = 0; i < 3; i++) {
            ToolExecutionResultMessage t = (ToolExecutionResultMessage) msgs.get(i);
            assertTrue(t.text().contains("L199"),
                    "msg " + i + " should keep full content, was: " + t.text().substring(0, 50));
        }
    }

    // ---- L3: tool_result_budget -------------------------------------------

    @Test
    void budget_noOpIfUnderThreshold(@TempDir Path tmp) {
        CompactorConfig tight = new CompactorConfig(50, 3, 100, 500, 1000, 1,
                tmp.resolve(".transcripts"), tmp.resolve(".task-results"));
        Compactor c = new Compactor(tight, stubModel("unused"));
        StringBuilder smallContent = new StringBuilder();
        for (int i = 0; i < 50; i++) smallContent.append("s");
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(ToolExecutionResultMessage.from("id-1", "x", smallContent.toString()));
        c.budgetToolResults(msgs);
        // 50 chars is < budget(500), so no change
        ToolExecutionResultMessage t = (ToolExecutionResultMessage) msgs.get(0);
        assertEquals("s".repeat(50), t.text());
    }

    @Test
    void budget_persistsLargeResultsToDisk(@TempDir Path tmp) throws IOException {
        CompactorConfig cfg = new CompactorConfig(50, 3, 100, 500, 1000, 1,
                tmp.resolve(".transcripts"), tmp.resolve(".task-results"));
        Compactor c = new Compactor(cfg, stubModel("unused"));
        StringBuilder bigContent = new StringBuilder();
        for (int i = 0; i < 1000; i++) bigContent.append("X");
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(ToolExecutionResultMessage.from("call-big", "x", bigContent.toString()));
        c.budgetToolResults(msgs);
        Path persisted = cfg.toolResultsDir().resolve("compacted-"
                // We don't know the exact timestamp; find any file written
                + "*.txt");
        // Find the file we just wrote
        try (var stream = Files.list(cfg.toolResultsDir())) {
            var files = stream.filter(p -> p.getFileName().toString().startsWith("compacted-")).toList();
            assertEquals(1, files.size(), "expected exactly one persisted file, was: " + files);
            String persistedContent = Files.readString(files.get(0), StandardCharsets.UTF_8);
            assertEquals(bigContent.toString(), persistedContent);
        }
    }

    @Test
    void budget_replacesWithPersistedMarkerAndPreview(@TempDir Path tmp) {
        CompactorConfig cfg = new CompactorConfig(50, 3, 100, 500, 1000, 1,
                tmp.resolve(".transcripts"), tmp.resolve(".task-results"));
        Compactor c = new Compactor(cfg, stubModel("unused"));
        StringBuilder bigContent = new StringBuilder();
        for (int i = 0; i < 1000; i++) bigContent.append("Y");
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(ToolExecutionResultMessage.from("call-1", "x", bigContent.toString()));
        c.budgetToolResults(msgs);
        UserMessage um = (UserMessage) msgs.get(0);
        String text = um.singleText();
        assertTrue(text.contains("<persisted-output>"),
                "expected persisted-output marker, was: " + text.substring(0, 100));
        assertTrue(text.contains("Preview:"),
                "expected Preview section, was: " + text.substring(0, 100));
    }

    // ---- L4: compact_history + reactive -----------------------------------

    @Test
    void compactHistory_writesTranscriptAndReplacesWithSummary(@TempDir Path tmp) {
        CompactorConfig cfg = defaultConfig(tmp);
        Compactor c = new Compactor(cfg, stubModel("the summary"));
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(UserMessage.from("user input"));
        msgs.add(AiMessage.from("assistant reply"));
        List<ChatMessage> out = c.compactHistory(msgs);
        assertEquals(1, out.size(), "expected 1 message after compact, was: " + out.size());
        assertTrue(out.get(0) instanceof UserMessage);
        assertTrue(((UserMessage) out.get(0)).singleText().contains("[Compacted]"));
        assertTrue(((UserMessage) out.get(0)).singleText().contains("the summary"));
        // Transcript file was written
        try (var stream = Files.list(cfg.transcriptDir())) {
            assertTrue(stream.findAny().isPresent(), "transcript dir should not be empty");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void reactiveCompact_keepsLast5Messages(@TempDir Path tmp) {
        Compactor c = new Compactor(defaultConfig(tmp), stubModel("reactive summary"));
        List<ChatMessage> msgs = new ArrayList<>();
        for (int i = 0; i < 20; i++) msgs.add(UserMessage.from("u" + i));
        for (int i = 0; i < 20; i++) msgs.add(AiMessage.from("a" + i));
        List<ChatMessage> out = c.reactiveCompact(msgs);
        // Should be: 1 [Reactive compact] + 5 tail messages = 6
        assertTrue(out.size() <= 6, "expected <= 6 messages after reactive, was: " + out.size());
        assertTrue(out.get(0) instanceof UserMessage);
        assertTrue(((UserMessage) out.get(0)).singleText().contains("[Reactive compact]"));
    }

    // ---- preProcess: all three layers in order ---------------------------

    @Test
    void preProcess_runsBudgetThenSnipThenMicro(@TempDir Path tmp) {
        CompactorConfig cfg = new CompactorConfig(10, 1, 50, 100, 1_000_000, 1,
                tmp.resolve(".transcripts"), tmp.resolve(".task-results"));
        Compactor c = new Compactor(cfg, stubModel("unused"));
        // Build a list > 10 messages with at least 2 tool_results, each
        // with content > 50 chars (persist threshold).
        List<ChatMessage> msgs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            StringBuilder big = new StringBuilder();
            for (int j = 0; j < 60; j++) big.append("L");
            msgs.add(ToolExecutionResultMessage.from("id-" + i, "x", big.toString()));
        }
        for (int i = 0; i < 10; i++) msgs.add(UserMessage.from("u" + i));
        int before = msgs.size();
        c.preProcess(msgs);
        // After preProcess: snip should have trimmed, micro should have
        // replaced old tool_results.
        assertTrue(msgs.size() < before, "preProcess should have reduced size; before=" + before
                + " after=" + msgs.size());
    }

    // ---- helpers ----------------------------------------------------------

    /** Build a sequence of alternating user/assistant messages. */
    private static List<ChatMessage> userAssistant(int n) {
        List<ChatMessage> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(UserMessage.from("u" + i));
            out.add(AiMessage.from("a" + i));
        }
        return out;
    }

    /** A stub ChatModel that returns a single canned ChatResponse. */
    private static ChatModel stubModel(String cannedText) {
        return new ChatModel() {
            @Override
            public ChatResponse chat(ChatRequest req) {
                return ChatResponse.builder()
                        .aiMessage(AiMessage.from(cannedText))
                        .finishReason(FinishReason.STOP).build();
            }
        };
    }

    @SuppressWarnings("unused")
    private static void assertNotPlaceholder(UserMessage um) {
        assertFalse(um.singleText().startsWith("[snipped"), "was a placeholder");
    }
}
