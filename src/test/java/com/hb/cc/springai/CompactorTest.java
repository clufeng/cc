package com.hb.cc.springai;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the layered compaction helpers for the Spring AI port.
 * Mirrors the s20 langchain4j port's behavior, but uses Spring AI's
 * message types and the synthetic tool-result format
 * {@code [tool_result id=...] ...}.
 */
class CompactorTest {

    private static UserMessage toolResult(String id, String content) {
        return UserMessage.builder()
                .text("[tool_result id=" + id + "] " + content)
                .build();
    }

    @Test
    void microCompact_replacesOldToolResults_keepsRecent() {
        List<org.springframework.ai.chat.messages.Message> msgs = new ArrayList<>();
        msgs.add(UserMessage.builder().text("u1").build());
        msgs.add(new AssistantMessage("a1"));
        for (int i = 0; i < 5; i++) {
            msgs.add(toolResult("id_" + i, "long content " + i + " ".repeat(200)));
            msgs.add(new AssistantMessage("a_after_" + i));
        }
        List<org.springframework.ai.chat.messages.Message> out = Compactor.microCompact(msgs);
        long replaced = 0;
        for (Object m : out) {
            if (Compactor.isToolResultMessage(m)) {
                String t = (String) Compactor.toolResultText(m);
                if (t.contains("[Earlier tool result compacted. Re-run if needed.]")) {
                    replaced++;
                }
            }
        }
        // 5 tool results, KEEP_RECENT_TOOL_RESULTS=3 → 2 replaced
        assertEquals(2, replaced);
    }

    @Test
    void microCompact_doesNothing_whenFewerThanKeepRecent() {
        List<org.springframework.ai.chat.messages.Message> msgs = new ArrayList<>();
        msgs.add(UserMessage.builder().text("u1").build());
        msgs.add(toolResult("id1", "x".repeat(200)));
        List<org.springframework.ai.chat.messages.Message> out = Compactor.microCompact(msgs);
        assertEquals(2, out.size());
    }

    @Test
    void snipCompact_noOp_whenUnderMax() {
        List<org.springframework.ai.chat.messages.Message> msgs = List.of(
                UserMessage.builder().text("a").build(),
                UserMessage.builder().text("b").build(),
                UserMessage.builder().text("c").build());
        List<org.springframework.ai.chat.messages.Message> out = Compactor.snipCompact(msgs, 10);
        assertEquals(3, out.size());
    }

    @Test
    void snipCompact_dropsMiddleRange() {
        List<org.springframework.ai.chat.messages.Message> msgs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            msgs.add(UserMessage.builder().text("msg_" + i).build());
        }
        List<org.springframework.ai.chat.messages.Message> out = Compactor.snipCompact(msgs, 10);
        // head(3) + snip marker + tail(7) = 11 messages
        assertEquals(11, out.size());
        Object mid = out.get(3);
        assertTrue(mid instanceof UserMessage);
        assertTrue(((UserMessage) mid).getText().contains("[snipped"));
    }

    @Test
    void snipCompact_keepsHeadAndTail() {
        List<org.springframework.ai.chat.messages.Message> msgs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            msgs.add(UserMessage.builder().text("msg_" + i).build());
        }
        List<org.springframework.ai.chat.messages.Message> out = Compactor.snipCompact(msgs, 10);
        assertEquals("msg_0", ((UserMessage) out.get(0)).getText());
        assertEquals("msg_2", ((UserMessage) out.get(2)).getText());
        // tail_start = 20 - 7 = 13
        assertEquals("msg_13", ((UserMessage) out.get(4)).getText());
        assertEquals("msg_19", ((UserMessage) out.get(10)).getText());
    }

    @Test
    void estimateSize_returnsStringLength() {
        List<org.springframework.ai.chat.messages.Message> msgs = List.of(
                UserMessage.builder().text("hello").build(),
                UserMessage.builder().text("world").build());
        int size = Compactor.estimateSize(msgs);
        assertTrue(size > 0);
        assertTrue(size > 10);
    }
}