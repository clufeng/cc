package com.hb.cc.s09;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * s08's four-layer context-compaction pipeline.
 *
 * <p>Each call to {@link #preProcess(List)} runs the three cheap
 * preprocessors in the CC source order:
 * <ol>
 *   <li>L3 {@code budgetToolResults} — persist large tool results to disk</li>
 *   <li>L1 {@code snipCompact} — trim middle messages when count exceeds max</li>
 *   <li>L2 {@code microCompact} — replace old tool_results with one-line placeholders</li>
 * </ol>
 * Then {@link #compactIfNeeded(List)} runs the expensive L4 LLM summary
 * if the size estimate is still over the threshold.
 *
 * <p>The {@code compact} tool calls {@link #compactHistory(List)} directly.
 * A {@code prompt_too_long} API error triggers {@link #reactiveCompact(List)}.
 */
public final class Compactor {

    private static final Logger log = LoggerFactory.getLogger(Compactor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicLong TRANSCRIPT_COUNTER = new AtomicLong();

    private final CompactorConfig config;
    private final ChatModel model;

    public Compactor(CompactorConfig config, ChatModel model) {
        this.config = config;
        this.model = model;
        try {
            Files.createDirectories(config.transcriptDir());
        } catch (IOException e) {
            // best-effort; we'll fail later if a write is needed
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  Public API
    // ═══════════════════════════════════════════════════════════

    /** Cheap-first: L3 → L1 → L2. Mutates {@code messages} in place. */
    public void preProcess(List<ChatMessage> messages) {
        budgetToolResults(messages);
        snipCompact(messages);
        microCompact(messages);
    }

    /** L4: if the size is still over the threshold, run the LLM summary. */
    public boolean compactIfNeeded(List<ChatMessage> messages) {
        if (estimateSize(messages) <= config.contextLimit()) {
            return false;
        }
        List<ChatMessage> summary = compactHistory(messages);
        messages.clear();
        messages.addAll(summary);
        return true;
    }

    /** L4 directly — used by the {@code compact} tool. */
    public List<ChatMessage> compactHistory(List<ChatMessage> messages) {
        Path transcript = writeTranscript(messages);
        log.info("transcript saved: {}", transcript);
        String summary = summarizeHistory(messages);
        return new ArrayList<>(List.of(UserMessage.from(
                "[Compacted]\n\n" + summary)));
    }

    /** Reactive — used when the API throws "prompt_too_long". Keeps last 5. */
    public List<ChatMessage> reactiveCompact(List<ChatMessage> messages) {
        Path transcript = writeTranscript(messages);
        log.info("reactive compact, transcript: {}", transcript);
        String summary = summarizeHistory(messages);
        List<ChatMessage> out = new ArrayList<>();
        out.add(UserMessage.from("[Reactive compact]\n\n" + summary));
        int tailStart = Math.max(0, messages.size() - 5);
        if (tailStart > 0 && tailStart < messages.size()
                && isToolResultMessage(messages.get(tailStart))
                && messageHasToolUse(messages.get(tailStart - 1))) {
            tailStart--;
        }
        for (int i = tailStart; i < messages.size(); i++) {
            out.add(messages.get(i));
        }
        return out;
    }

    /** Sum of char counts of all messages. */
    public static int estimateSize(List<ChatMessage> messages) {
        int total = 0;
        for (ChatMessage m : messages) {
            total += messageCharCount(m);
        }
        return total;
    }

    // ═══════════════════════════════════════════════════════════
    //  L1: snip_compact
    // ═══════════════════════════════════════════════════════════

    /**
     * If the history has more than {@code maxMessages} entries, keep the
     * first 3 and the last (max-3), with boundary guards: don't separate
     * {@code assistant(tool_use)} from the following
     * {@code user(tool_result)}. Mutates {@code messages} in place.
     */
    public void snipCompact(List<ChatMessage> messages) {
        if (messages.size() <= config.maxMessages()) {
            return;
        }
        int headEnd = 3;
        int tailStart = messages.size() - (config.maxMessages() - 3);

        if (headEnd > 0 && messageHasToolUse(messages.get(headEnd - 1))) {
            // Push the head boundary forward past any orphaned tool_result
            while (headEnd < messages.size() && isToolResultMessage(messages.get(headEnd))) {
                headEnd++;
            }
        }
        if (tailStart > 0 && tailStart < messages.size()
                && isToolResultMessage(messages.get(tailStart))
                && messageHasToolUse(messages.get(tailStart - 1))) {
            tailStart--;
        }
        if (headEnd >= tailStart) {
            return;
        }
        int snipped = tailStart - headEnd;
        List<ChatMessage> head = new ArrayList<>(messages.subList(0, headEnd));
        List<ChatMessage> tail = new ArrayList<>(messages.subList(tailStart, messages.size()));
        messages.clear();
        messages.addAll(head);
        messages.add(UserMessage.from("[snipped " + snipped + " messages]"));
        messages.addAll(tail);
    }

    // ═══════════════════════════════════════════════════════════
    //  L2: micro_compact
    // ═══════════════════════════════════════════════════════════

    /**
     * Replace all but the most recent {@code keepRecentToolResults}
     * tool_result blocks with a one-line placeholder. Mutates
     * {@code messages} in place.
     */
    public void microCompact(List<ChatMessage> messages) {
        List<int[]> blocks = collectToolResultBlocks(messages);
        if (blocks.size() <= config.keepRecentToolResults()) {
            return;
        }
        // Walk through from the OLDEST to the (keepRecent)-th-from-end,
        // replacing each with a placeholder.
        for (int i = 0; i < blocks.size() - config.keepRecentToolResults(); i++) {
            int[] idx = blocks.get(i);
            ChatMessage msg = messages.get(idx[0]);
            if (msg instanceof UserMessage um) {
                messages.set(idx[0], replaceToolResult(um, idx[1]));
            } else if (msg instanceof ToolExecutionResultMessage trm) {
                messages.set(idx[0], ToolExecutionResultMessage.from(
                        trm.id(), trm.toolName(),
                        "[Earlier tool result compacted. Re-run if needed.]"));
            }
        }
    }

    /** Build a placeholder tool result message with the standard text. */
    private static ToolExecutionResultMessage placeholderResult() {
        return ToolExecutionResultMessage.from(
                "compacted", "x", "[Earlier tool result compacted. Re-run if needed.]");
    }

    /**
     * Replace a single tool_result at index {@code blockIdx} in {@code original}
     * with a placeholder, returning a new UserMessage.
     */
    private static UserMessage replaceToolResult(UserMessage original, int blockIdx) {
        // langchain4j's UserMessage.text() returns a plain string only when
        // the content is a single string. The list form is opaque. To keep
        // this simple, return a fresh user message with the placeholder
        // content if the original was a single block, otherwise reconstruct
        // as a text representation.
        String origText = original.singleText();
        // We can't reliably reconstruct the list of blocks; instead, we
        // mark the entire message as compacted. This is conservative but
        // safe — the model knows the result is no longer in context.
        String text = origText.length() > 120
                ? "[Earlier tool result compacted. Re-run if needed.]"
                : origText;
        return UserMessage.from(text);
    }

    // ═══════════════════════════════════════════════════════════
    //  L3: tool_result_budget
    // ═══════════════════════════════════════════════════════════

    /**
     * For the last user message, sum the size of all tool_result blocks.
     * If over {@code toolResultBudget}, persist the largest blocks to
     * disk, replacing them with a {@code <persisted-output>} marker.
     * Mutates {@code messages} in place.
     */
    public void budgetToolResults(List<ChatMessage> messages) {
        if (messages.isEmpty()) return;
        ChatMessage last = messages.get(messages.size() - 1);
        String text = getText(last);
        if (text.length() <= config.toolResultBudget()) return;

        String toolUseId = "compacted-" + System.currentTimeMillis();
        String persisted = persistLargeOutput(toolUseId, text);
        messages.set(messages.size() - 1, UserMessage.from(persisted));
    }

    /** Write the content to {@code toolResultsDir/<id>.txt}; return a marker string. */
    private String persistLargeOutput(String toolUseId, String content) {
        if (content.length() <= config.persistThreshold()) {
            return content;
        }
        try {
            Files.createDirectories(config.toolResultsDir());
            Path file = config.toolResultsDir().resolve(toolUseId + ".txt");
            if (!Files.exists(file)) {
                Files.writeString(file, content, StandardCharsets.UTF_8);
            }
            String preview = content.length() > 2000 ? content.substring(0, 2000) : content;
            return "<persisted-output>\nFull output: " + file + "\nPreview:\n" + preview + "\n</persisted-output>";
        } catch (IOException e) {
            return "Error persisting large output: " + e.getMessage();
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  L4: compact_history (LLM summary)
    // ═══════════════════════════════════════════════════════════

    /** Write the full conversation to a transcript JSONL file. */
    private Path writeTranscript(List<ChatMessage> messages) {
        try {
            Files.createDirectories(config.transcriptDir());
            long stamp = System.currentTimeMillis() * 1000 + TRANSCRIPT_COUNTER.incrementAndGet() % 1000;
            Path path = config.transcriptDir().resolve("transcript_" + stamp + ".jsonl");
            try (var writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
                for (ChatMessage m : messages) {
                    writer.write(MAPPER.writeValueAsString(messageToMap(m)));
                    writer.newLine();
                }
            }
            return path;
        } catch (IOException e) {
            throw new RuntimeException("Failed to write transcript: " + e.getMessage(), e);
        }
    }

    /** Call the LLM to summarise the conversation. 1 API call. */
    private String summarizeHistory(List<ChatMessage> messages) {
        try {
            String conversation = serialize(messages);
            if (conversation.length() > 80_000) conversation = conversation.substring(0, 80_000);
            String prompt = "Summarize this coding-agent conversation so work can continue.\n"
                    + "Preserve: 1. current goal, 2. key findings/decisions, 3. files read/changed, "
                    + "4. remaining work, 5. user constraints.\n"
                    + "Be compact but concrete.\n\n" + conversation;
            ChatResponse response = model.chat(ChatRequest.builder()
                    .messages(UserMessage.from(prompt))
                    .build());
            return response.aiMessage().text();
        } catch (Exception e) {
            return "(empty summary — " + e.getMessage() + ")";
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  Helpers
    // ═══════════════════════════════════════════════════════════

    /** Collect (msgIdx) indices for every tool_result block across all messages. */
    private static List<int[]> collectToolResultBlocks(List<ChatMessage> messages) {
        // In langchain4j 1.16, ToolExecutionResultMessage is its own
        // class (not a UserMessage). Each ToolExecutionResultMessage is
        // one block. We treat the message index as the "block index".
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (m instanceof ToolExecutionResultMessage) {
                out.add(new int[]{i, 0});
            } else if (m instanceof UserMessage um) {
                String t = um.singleText();
                // Heuristic: a tool_result block typically has high byte
                // count. If the message's single text is over 120 chars,
                // assume it has at least one tool_result.
                if (t.length() > 120) {
                    out.add(new int[]{i, 0});
                }
            }
        }
        return out;
    }

    private static boolean messageHasToolUse(ChatMessage m) {
        if (!(m instanceof AiMessage ai)) return false;
        return ai.text() != null && !ai.text().isBlank();
    }

    private static boolean isToolResultMessage(ChatMessage m) {
        if (m instanceof ToolExecutionResultMessage) return true;
        if (m instanceof UserMessage um) return um.singleText().length() > 120;
        return false;
    }

    private static String getText(ChatMessage m) {
        if (m instanceof UserMessage um) return um.singleText();
        if (m instanceof AiMessage ai) return ai.text() == null ? "" : ai.text();
        if (m instanceof SystemMessage s) return s.text();
        if (m instanceof ToolExecutionResultMessage t) return t.text();
        return "";
    }

    private static int messageCharCount(ChatMessage m) {
        return getText(m).length();
    }

    private static String serialize(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : messages) {
            try {
                sb.append(MAPPER.writeValueAsString(messageToMap(m))).append('\n');
            } catch (Exception e) {
                sb.append(m.getClass().getSimpleName()).append('\n');
            }
        }
        return sb.toString();
    }

    private static java.util.Map<String, Object> messageToMap(ChatMessage m) {
        java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
        if (m instanceof UserMessage um) {
            map.put("role", "user");
            map.put("content", um.singleText());
        } else if (m instanceof AiMessage ai) {
            map.put("role", "assistant");
            map.put("content", ai.text() == null ? "" : ai.text());
        } else if (m instanceof SystemMessage s) {
            map.put("role", "system");
            map.put("content", s.text());
        } else if (m instanceof ToolExecutionResultMessage t) {
            map.put("role", "user");
            map.put("tool_use_id", t.id());
            map.put("content", t.text());
        } else {
            map.put("role", "unknown");
            map.put("type", m.getClass().getSimpleName());
        }
        return map;
    }
}
