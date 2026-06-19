package com.hb.cc.s11;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * s11's agent loop — wraps every LLM call in the three recovery paths:
 * <ol>
 *   <li>Path 1: {@code max_tokens} → escalate 8K → 64K once, then
 *       inject a continuation prompt up to 3 times.</li>
 *   <li>Path 2: {@code prompt_too_long} → reactive compact once, then
 *       exit with an {@code [Error]} message.</li>
 *   <li>Path 3: 429 / 529 → exponential backoff with jitter up to
 *       {@link RetryPolicy#MAX_RETRIES} attempts; on 3 consecutive 529,
 *       switch to the fallback model.</li>
 * </ol>
 *
 * <p>Mirrors the Python teaching example's {@code agent_loop} exactly.
 */
public final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private static final String ESC = String.valueOf((char) 27);
    private static final String YELLOW = ESC + "[33m";
    private static final String RED = ESC + "[31m";
    private static final String RESET = ESC + "[0m";

    /** Default starting max_tokens for the first request. */
    public static final int DEFAULT_MAX_TOKENS = 8000;
    /** After the first truncation we bump to this. */
    public static final int ESCALATED_MAX_TOKENS = 64_000;
    /** Maximum continuation-prompt retries after escalation. */
    public static final int MAX_CONTINUATIONS = 3;
    /** Number of consecutive 529 errors before switching fallback. */
    public static final int MAX_CONSECUTIVE_529 = 3;

    static final String CONTINUATION_PROMPT =
            "Output token limit hit. Resume directly — "
                    + "no apology, no recap. Pick up mid-thought.";

    private final StreamingChatModel model;
    private final SystemPromptBuilder promptBuilder;
    private final Path workdir;
    private final List<ToolSpecification> toolSpecs;
    private final Map<String, ToolHandler> handlers;
    private final String fallbackModelId;
    private final int initialMaxTokens;

    public AgentLoop(StreamingChatModel model,
                     SystemPromptBuilder promptBuilder,
                     Path workdir,
                     List<ToolSpecification> toolSpecs,
                     Map<String, ToolHandler> handlers,
                     String fallbackModelId,
                     int maxTokens) {
        this.model = model;
        this.promptBuilder = promptBuilder;
        this.workdir = workdir;
        this.toolSpecs = toolSpecs;
        this.handlers = handlers;
        this.fallbackModelId = fallbackModelId;
        this.initialMaxTokens = maxTokens;
    }

    /**
     * Drive the conversation until the model stops requesting tools or
     * the loop exits via an unrecoverable error.
     *
     * <p>The {@code history} list is mutated in place. The caller can
     * continue using it after {@code run} returns.
     */
    public AiMessage run(List<ChatMessage> history) {
        String primary = model.getClass().getSimpleName();
        RecoveryState state = new RecoveryState(primary);
        int maxTokens = initialMaxTokens;

        while (true) {
            // Build context from real state + assemble (or cache-hit) the prompt
            Map<String, Object> context = SystemPromptBuilder.buildContext(
                    workdir,
                    List.copyOf(handlers.keySet()),
                    workdir.resolve(".memory").resolve("MEMORY.md"));
            String systemText = promptBuilder != null
                    ? promptBuilder.get(context)
                    : "You are a coding agent. Act, don't explain.";
            SystemMessage system = SystemMessage.from(systemText);

            List<ChatMessage> messages = new ArrayList<>();
            messages.add(system);
            messages.addAll(history);

            ChatRequest request = ChatRequest.builder()
                    .messages(messages)
                    .toolSpecifications(toolSpecs)
                    .build();

            StreamingPrinter printer = new StreamingPrinter();
            ChatResponse response;
            try {
                response = callWithRetry(request, printer, state);
            } catch (Throwable e) {
                // Unwrap CompletionException so RetryPolicy sees the real cause
                Throwable cause = (e instanceof java.util.concurrent.CompletionException && e.getCause() != null)
                        ? e.getCause() : e;

                // Path 2: prompt_too_long → reactive compact + retry, once
                if (RetryPolicy.isPromptTooLong(cause) && !state.hasAttemptedReactiveCompact) {
                    System.out.println(RED + "[reactive compact] trimming to last "
                            + ReactiveCompact.TAIL + " messages" + RESET);
                    List<ChatMessage> compacted = ReactiveCompact.apply(new ArrayList<>(history));
                    history.clear();
                    history.addAll(compacted);
                    state.hasAttemptedReactiveCompact = true;
                    continue;
                }
                // Unrecoverable: append [Error] assistant message + return
                String name = cause.getClass().getSimpleName();
                String msg = String.valueOf(cause.getMessage());
                String text = RetryPolicy.isPromptTooLong(cause)
                        ? "[Error] Context too large, cannot continue."
                        : "[Error] " + name + ": " + msg;
                System.out.println(RED + "[unrecoverable] " + name + RESET);
                AiMessage errMsg = AiMessage.from(text);
                history.add(errMsg);
                return errMsg;
            }

            AiMessage aiMessage = response.aiMessage();
            FinishReason finish = response.metadata().finishReason();

            // ── Path 1: max_tokens ──
            if (finish == FinishReason.LENGTH) {
                if (!state.hasEscalated) {
                    // First escalation: drop truncated output, retry same request.
                    System.out.println(YELLOW + "[max_tokens] escalating "
                            + initialMaxTokens + " -> " + ESCALATED_MAX_TOKENS + RESET);
                    maxTokens = ESCALATED_MAX_TOKENS;
                    state.hasEscalated = true;
                    continue;
                }
                // 64K still truncated: append truncated output + continuation prompt
                history.add(aiMessage);
                if (state.recoveryCount < MAX_CONTINUATIONS) {
                    history.add(UserMessage.from(CONTINUATION_PROMPT));
                    state.recoveryCount++;
                    System.out.println(YELLOW + "[max_tokens] continuation "
                            + state.recoveryCount + "/" + MAX_CONTINUATIONS + RESET);
                    continue;
                }
                System.out.println(RED + "[max_tokens] recovery limit reached" + RESET);
                return aiMessage;
            }

            // Normal completion: append assistant response
            history.add(aiMessage);

            if (finish != FinishReason.TOOL_EXECUTION) {
                return aiMessage;
            }

            // Tool execution (unchanged from s10)
            List<ToolExecutionResultMessage> results = executeRequests(aiMessage.toolExecutionRequests());
            history.addAll(results);
        }
    }

    /**
     * Call the streaming chat, wrapping it with Path 3 retry logic:
     * exponential backoff with jitter for 429/529, fallback model
     * switch after {@link #MAX_CONSECUTIVE_529} consecutive 529s.
     * Non-transient exceptions are re-thrown for the outer handler.
     */
    ChatResponse callWithRetry(ChatRequest request,
                               StreamingPrinter printer,
                               RecoveryState state) throws Throwable {
        Throwable last = null;
        for (int attempt = 0; attempt < RetryPolicy.MAX_RETRIES; attempt++) {
            try {
                ChatResponse r = callOnce(request, printer);
                state.consecutive529 = 0;
                return r;
            } catch (Throwable e) {
                Throwable cause = (e instanceof java.util.concurrent.CompletionException && e.getCause() != null)
                        ? e.getCause() : e;
                last = cause;
                if (!RetryPolicy.isTransient(cause)) {
                    throw cause;
                }
                if (RetryPolicy.isOverloaded(cause)) {
                    state.consecutive529++;
                    if (state.switchToFallback(fallbackModelId, MAX_CONSECUTIVE_529)) {
                        System.out.println(RED + "[529 x" + MAX_CONSECUTIVE_529
                                + "] switching to " + state.currentModel + RESET);
                    }
                }
                double delay = RetryPolicy.retryDelay(attempt);
                String kind = RetryPolicy.isOverloaded(cause) ? "529 overloaded" : "429 rate limit";
                System.out.println(YELLOW + "[" + kind + "] retry "
                        + (attempt + 1) + "/" + RetryPolicy.MAX_RETRIES
                        + ", wait " + String.format("%.1f", delay) + "s" + RESET);
                sleep(delay);
            }
        }
        if (last != null) throw last;
        throw new RuntimeException("withRetry exhausted with no recorded exception");
    }

    /** Single attempt — re-builds a fresh StreamingPrinter each time. */
    private ChatResponse callOnce(ChatRequest request, StreamingPrinter printer) {
        StreamingPrinter p = new StreamingPrinter();
        model.chat(request, p);
        return p.future().join();
    }

    /** Sleep helper — separate method so tests can replace it. */
    void sleep(double seconds) {
        try {
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private List<ToolExecutionResultMessage> executeRequests(List<ToolExecutionRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            return Collections.emptyList();
        }
        List<ToolExecutionResultMessage> results = new ArrayList<>(requests.size());
        for (ToolExecutionRequest req : requests) {
            System.out.println(YELLOW + "> " + req.name() + RESET);

            Map<String, Object> args = parseArguments(req.arguments());

            String output;
            ToolHandler handler = handlers.get(req.name());
            if (handler == null) {
                output = "Unknown tool: " + req.name();
            } else {
                try {
                    output = handler.execute(args);
                } catch (Exception e) {
                    output = "Error: " + e.getMessage();
                }
            }

            String preview = output.length() > 200 ? output.substring(0, 200) + "..." : output;
            System.out.println(preview);

            results.add(ToolExecutionResultMessage.from(req, output));
        }
        return results;
    }

    private static Map<String, Object> parseArguments(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, ARGS_TYPE);
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot parse tool arguments: " + json, e);
        }
    }

    /**
     * Convenience: append a user turn to {@code history} and run one round.
     */
    public AiMessage ask(List<ChatMessage> history, String userText) {
        history.add(UserMessage.from(userText));
        return run(history);
    }
}