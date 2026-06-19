package com.hb.cc.s11;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Emergency compact path triggered when the LLM rejects the request as
 * too long even after s08's compaction layers have run.
 *
 * <p>The teaching version keeps the last {@link #TAIL} messages and
 * prepends a synthetic user prompt. Real CC generates an LLM summary;
 * we don't.
 */
public final class ReactiveCompact {

    public static final int TAIL = 5;
    public static final String SYNTHETIC_USER =
            "[Reactive compact] Earlier conversation trimmed. Continue from where you left off.";

    private ReactiveCompact() {}

    /**
     * Return a new list: synthetic user prompt + the last TAIL
     * messages from {@code messages}. The input list is not mutated.
     */
    public static List<ChatMessage> apply(List<ChatMessage> messages) {
        List<ChatMessage> out = new ArrayList<>(TAIL + 1);
        out.add(UserMessage.from(SYNTHETIC_USER));
        if (messages != null && !messages.isEmpty()) {
            int from = Math.max(0, messages.size() - TAIL);
            out.addAll(messages.subList(from, messages.size()));
        }
        return Collections.unmodifiableList(out);
    }
}