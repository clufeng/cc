package com.hb.cc.s11;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins behaviour of {@link ReactiveCompact}.
 *
 * <p>The teaching version keeps the last N messages and prepends a
 * synthetic user prompt explaining the trim. Real CC generates an LLM
 * summary; we don't.
 */
class ReactiveCompactTest {

    @Test
    void apply_empty_returnsSyntheticPromptOnly() {
        List<ChatMessage> out = ReactiveCompact.apply(List.of());
        assertEquals(1, out.size());
        UserMessage u = assertInstanceOf(UserMessage.class, out.get(0));
        assertTrue(u.singleText().contains("Reactive compact"));
    }

    @Test
    void apply_shortInput_keepsAllOriginalMessages() {
        List<ChatMessage> in = List.of(
                UserMessage.from("u1"),
                AiMessage.from("a1"),
                UserMessage.from("u2")
        );
        List<ChatMessage> out = ReactiveCompact.apply(in);
        // 1 synthetic + 3 original = 4
        assertEquals(4, out.size());
        assertEquals("u1", ((UserMessage) out.get(1)).singleText());
        assertEquals("a1", ((AiMessage) out.get(2)).text());
        assertEquals("u2", ((UserMessage) out.get(3)).singleText());
    }

    @Test
    void apply_longInput_trimsToTail() {
        List<ChatMessage> in = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            in.add(UserMessage.from("u" + i));
        }
        List<ChatMessage> out = ReactiveCompact.apply(in);
        // 1 synthetic + last 5 = 6
        assertEquals(6, out.size());
        UserMessage u0 = assertInstanceOf(UserMessage.class, out.get(0));
        assertTrue(u0.singleText().contains("Reactive compact"));
        // tail starts at u15
        for (int i = 1; i <= 5; i++) {
            UserMessage ui = assertInstanceOf(UserMessage.class, out.get(i));
            assertEquals("u" + (14 + i), ui.singleText());
        }
    }

    @Test
    void apply_syntheticPromptIsFirst() {
        List<ChatMessage> in = List.of(UserMessage.from("only"));
        List<ChatMessage> out = ReactiveCompact.apply(in);
        assertEquals(2, out.size());
        UserMessage first = assertInstanceOf(UserMessage.class, out.get(0));
        assertTrue(first.singleText().startsWith("[Reactive compact]"));
    }
}