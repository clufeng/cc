package com.hb.cc.s20;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * s20: layered compaction helpers. Three cheap, deterministic
 * passes (tool_result_budget, snip, micro) plus a model-call
 * summary when the conversation still doesn't fit.
 *
 * <p>Mirrors the Python teaching example's
 * {@code prepare_context(messages)} + {@code compact_history} +
 * {@code reactive_compact} trio. We keep the cheap passes
 * deterministic so they're testable without a model.
 */
public final class Compactor {

    /** Total character budget for the LATER tool_result blocks. */
    public static final int TOOL_RESULT_BUDGET = 200_000;

    /** Compact tool_result content above this length. */
    public static final int MICRO_LENGTH_THRESHOLD = 120;

    /** Number of recent tool results to keep verbatim. */
    public static final int KEEP_RECENT_TOOL_RESULTS = 3;

    /** Hard ceiling — beyond this we summarize via the model. */
    public static final int CONTEXT_LIMIT = 50_000;

    /** Snip-compact: keep at most this many messages. */
    public static final int SNIP_MAX_MESSAGES = 50;

    /** Persist tool results larger than this to disk. */
    public static final int PERSIST_THRESHOLD = 30_000;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Compactor() {}

    /**
     * Estimate the JSON-encoded size of a chat-history list.
     * Used to decide whether to compact.
     */
    public static int estimateSize(List<ChatMessage> msgs) {
        if (msgs == null) return 0;
        try {
            return MAPPER.writeValueAsString(msgs).length();
        } catch (JsonProcessingException e) {
            return msgs.size() * 100;  // rough fallback
        }
    }

    /**
     * Replace long-ago tool_result content with a placeholder,
     * keeping the most recent {@link #KEEP_RECENT_TOOL_RESULTS}
     * tool results verbatim.
     */
    public static List<ChatMessage> microCompact(List<ChatMessage> msgs) {
        if (msgs == null) return List.of();
        List<ToolExecutionResultMessage> all = new ArrayList<>();
        for (ChatMessage m : msgs) {
            if (m instanceof ToolExecutionResultMessage t) all.add(t);
        }
        if (all.size() <= KEEP_RECENT_TOOL_RESULTS) {
            return msgs;
        }
        List<ChatMessage> out = new ArrayList<>(msgs.size());
        // The "older" ones are all but the last KEEP_RECENT_TOOL_RESULTS.
        int keepFrom = all.size() - KEEP_RECENT_TOOL_RESULTS;
        // Convert older tool results in place by walking the list once.
        for (ChatMessage m : msgs) {
            if (m instanceof ToolExecutionResultMessage t
                    && all.indexOf(t) < keepFrom
                    && t.text() != null
                    && t.text().length() > MICRO_LENGTH_THRESHOLD) {
                out.add(ToolExecutionResultMessage.from(
                        t.id(), t.toolName(),
                        "[Earlier tool result compacted. Re-run if needed.]"));
            } else {
                out.add(m);
            }
        }
        return out;
    }

    /**
     * Drop a middle range of messages when the conversation grows
     * past {@code maxMessages}. Keeps the first 3 (system context)
     * and the most recent {@code maxMessages - 3}.
     */
    public static List<ChatMessage> snipCompact(List<ChatMessage> msgs, int maxMessages) {
        if (msgs == null || msgs.size() <= maxMessages) {
            return msgs == null ? List.of() : msgs;
        }
        int head = 3;
        int tail = maxMessages - head;
        int tailStart = msgs.size() - tail;
        int snipped = tailStart - head;
        List<ChatMessage> out = new ArrayList<>(maxMessages + 1);
        out.addAll(msgs.subList(0, head));
        out.add(UserMessage.from("[snipped " + snipped + " messages]"));
        out.addAll(msgs.subList(tailStart, msgs.size()));
        return out;
    }
}
