package com.hb.cc.s20;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the layered compaction helpers:
 * <ul>
 *   <li>{@link Compactor#microCompact} — replace long-ago tool results</li>
 *   <li>{@link Compactor#snipCompact} — drop middle range of messages</li>
 * </ul>
 */
class CompactorTest {

    private static ToolExecutionResultMessage toolResult(String id, String content) {
        ToolExecutionRequest req = ToolExecutionRequest.builder()
                .id(id)
                .name("bash")
                .arguments("{}")
                .build();
        return ToolExecutionResultMessage.from(req, content);
    }

    @Test
    void microCompact_replacesOldToolResults_keepsRecent() {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(UserMessage.from("u1"));
        msgs.add(AiMessage.from("a1"));
        // 5 tool results — only the most recent 3 should keep their content
        for (int i = 0; i < 5; i++) {
            msgs.add(toolResult("id_" + i, "long content " + i + " ".repeat(200)));
            msgs.add(AiMessage.from("a_after_" + i));
        }
        List<ChatMessage> out = Compactor.microCompact(msgs);
        long replaced = out.stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> (ToolExecutionResultMessage) m)
                .filter(m -> "[Earlier tool result compacted. Re-run if needed.]".equals(m.text()))
                .count();
        // 5 tool results, KEEP_RECENT_TOOL_RESULTS=3 → 2 replaced
        assertEquals(2, replaced);
    }

    @Test
    void microCompact_doesNothing_whenFewerThanKeepRecent() {
        List<ChatMessage> msgs = new ArrayList<>();
        msgs.add(UserMessage.from("u1"));
        msgs.add(toolResult("id1", "x".repeat(200)));
        List<ChatMessage> out = Compactor.microCompact(msgs);
        // 2 messages in, 2 messages out — nothing compacted
        assertEquals(2, out.size());
        assertEquals("x".repeat(200), ((ToolExecutionResultMessage) out.get(1)).text());
    }

    @Test
    void snipCompact_noOp_whenUnderMax() {
        List<ChatMessage> msgs = List.of(
                UserMessage.from("a"),
                UserMessage.from("b"),
                UserMessage.from("c"));
        List<ChatMessage> out = Compactor.snipCompact(msgs, 10);
        assertEquals(3, out.size());
    }

    @Test
    void snipCompact_dropsMiddleRange() {
        List<ChatMessage> msgs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            msgs.add(UserMessage.from("msg_" + i));
        }
        List<ChatMessage> out = Compactor.snipCompact(msgs, 10);
        // head(3) + snip marker + tail(7) = 11 messages
        assertEquals(11, out.size());
        // The middle message should be the snip marker
        ChatMessage mid = out.get(3);
        assertTrue(mid instanceof UserMessage);
        assertTrue(((UserMessage) mid).singleText().contains("[snipped"));
    }

    @Test
    void snipCompact_keepsHeadAndTail() {
        List<ChatMessage> msgs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            msgs.add(UserMessage.from("msg_" + i));
        }
        List<ChatMessage> out = Compactor.snipCompact(msgs, 10);
        assertEquals("msg_0", ((UserMessage) out.get(0)).singleText());
        assertEquals("msg_2", ((UserMessage) out.get(2)).singleText());
        // tail_start = 20 - 7 = 13
        assertEquals("msg_13", ((UserMessage) out.get(4)).singleText());
        assertEquals("msg_19", ((UserMessage) out.get(10)).singleText());
    }

    @Test
    void estimateSize_returnsStringLength() {
        List<ChatMessage> msgs = List.of(
                UserMessage.from("hello"),
                UserMessage.from("world"));
        int size = Compactor.estimateSize(msgs);
        assertTrue(size > 0);
        assertTrue(size > 10);
    }
}
