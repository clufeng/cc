package com.hb.cc.springai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * Layered compaction helpers. Three cheap, deterministic passes
 * (tool_result_budget, snip, micro) plus a model-call summary when
 * the conversation still doesn't fit.
 *
 * <p>Mirrors the Python teaching example's
 * {@code prepare_context(messages)} + {@code compact_history} +
 * {@code reactive_compact} trio. We keep the cheap passes
 * deterministic so they're testable without a model.
 *
 * <p>The Spring AI port uses Spring AI's {@link AssistantMessage} and
 * {@link UserMessage} types for the conversation history.
 * Tool-call messages are carried as {@link AssistantMessage} entries
 * with non-empty {@code getToolCalls()}; tool-result blocks are
 * appended as {@link UserMessage} entries by the loop.
 */
public final class Compactor {

    /** Compact tool_result content above this length. */
    public static final int MICRO_LENGTH_THRESHOLD = 120;

    /** Number of recent tool results to keep verbatim. */
    public static final int KEEP_RECENT_TOOL_RESULTS = 3;

    /** Hard ceiling — beyond this we summarize via the model. */
    public static final int CONTEXT_LIMIT = 50_000;

    /** Snip-compact: keep at most this many messages. */
    public static final int SNIP_MAX_MESSAGES = 50;

    private static final String TOOL_RESULT_PREFIX = "[tool_result ";
    private static final String EARLIER_PLACEHOLDER = "[Earlier tool result compacted. Re-run if needed.]";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Compactor() {}

    /**
     * Estimate the JSON-encoded size of a chat-history list.
     * Used to decide whether to compact.
     */
    public static int estimateSize(List<org.springframework.ai.chat.messages.Message> msgs) {
        if (msgs == null) return 0;
        try {
            return MAPPER.writeValueAsString(msgs).length();
        } catch (JsonProcessingException e) {
            return msgs.size() * 100;
        }
    }

    /**
     * Return true if {@code m} is a synthetic tool-result block (the
     * loop turns tool results into {@link UserMessage}s with a
     * {@code [tool_result id=...] ...} prefix).
     */
    public static boolean isToolResultMessage(Object m) {
        if (!(m instanceof UserMessage u)) return false;
        String text = u.getText();
        return text != null && text.startsWith(TOOL_RESULT_PREFIX);
    }

    /** Return the text body of a synthetic tool-result message. */
    public static String toolResultText(Object m) {
        if (!(m instanceof UserMessage u)) return "";
        String text = u.getText();
        if (text == null) return "";
        int bodyStart = text.indexOf(']');
        if (bodyStart < 0) return text;
        return text.substring(bodyStart + 1).stripLeading();
    }

    /**
     * Replace long-ago tool_result content with a placeholder,
     * keeping the most recent {@link #KEEP_RECENT_TOOL_RESULTS}
     * tool results verbatim.
     */
    public static List<org.springframework.ai.chat.messages.Message> microCompact(List<org.springframework.ai.chat.messages.Message> msgs) {
        if (msgs == null) return List.of();
        int totalToolResults = 0;
        for (Object m : msgs) {
            if (isToolResultMessage(m)) totalToolResults++;
        }
        if (totalToolResults <= KEEP_RECENT_TOOL_RESULTS) {
            return msgs;
        }
        List<Boolean> keep = new ArrayList<>(msgs.size());
        for (int i = 0; i < msgs.size(); i++) keep.add(Boolean.TRUE);
        int seen = 0;
        for (int i = msgs.size() - 1; i >= 0; i--) {
            org.springframework.ai.chat.messages.Message m = msgs.get(i);
            if (isToolResultMessage(m)) {
                seen++;
                keep.set(i, seen <= KEEP_RECENT_TOOL_RESULTS);
            }
        }
        List<org.springframework.ai.chat.messages.Message> out = new ArrayList<>(msgs.size());
        for (int i = 0; i < msgs.size(); i++) {
            org.springframework.ai.chat.messages.Message m = msgs.get(i);
            if (isToolResultMessage(m) && !keep.get(i)) {
                String body = toolResultText(m);
                if (body.length() > MICRO_LENGTH_THRESHOLD) {
                    String id = extractToolId(m);
                    out.add(UserMessage.builder()
                            .text(TOOL_RESULT_PREFIX + id + "] " + EARLIER_PLACEHOLDER)
                            .build());
                    continue;
                }
            }
            out.add(m);
        }
        return out;
    }

    /**
     * Drop a middle range of messages when the conversation grows
     * past {@code maxMessages}. Keeps the first 3 (system context)
     * and the most recent {@code maxMessages - 3}.
     */
    public static List<org.springframework.ai.chat.messages.Message> snipCompact(List<org.springframework.ai.chat.messages.Message> msgs, int maxMessages) {
        if (msgs == null || msgs.size() <= maxMessages) {
            return msgs == null ? List.of() : msgs;
        }
        int head = 3;
        int tail = maxMessages - head;
        int tailStart = msgs.size() - tail;
        int snipped = tailStart - head;
        List<org.springframework.ai.chat.messages.Message> out = new ArrayList<>(maxMessages + 1);
        out.addAll(msgs.subList(0, head));
        out.add(UserMessage.builder()
                .text("[snipped " + snipped + " messages]")
                .build());
        out.addAll(msgs.subList(tailStart, msgs.size()));
        return out;
    }

    private static String extractToolId(Object m) {
        if (!(m instanceof UserMessage u)) return "unknown";
        String text = u.getText();
        if (text == null) return "unknown";
        int eq = text.indexOf("id=");
        if (eq < 0) return "unknown";
        int end = text.indexOf(']', eq);
        if (end < 0) return "unknown";
        return text.substring(eq + 3, end);
    }
}