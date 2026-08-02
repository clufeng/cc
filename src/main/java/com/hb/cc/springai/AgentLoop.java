package com.hb.cc.springai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Spring AI port of s20's agent loop. Wires the
 * {@link Compactor}, {@link Recovery}, {@link TodoTracker}, and the
 * tool dispatch map into a single {@code run(history)} driver.
 *
 * <p>Tool dispatch uses the same {@code Map<String, ToolHandler>}
 * convention as s20's langchain4j port. Spring AI's
 * {@link ToolCallback} layer is used to pass the tool definitions to
 * the model on each call.
 *
 * <p>The {@code compact} tool short-circuits the rest of the batch
 * (matching s20's behavior): the loop appends a
 * {@code [Compacted. Continue with summarized context.]} user message
 * and discards the remaining tool calls in the same response.
 *
 * <p>Todo nudge: every 3 rounds without a {@code todo_write}, the
 * loop injects a {@code <reminder>Update your todos.</reminder>}
 * user message and resets the counter.
 */
public final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private static final String ESC = String.valueOf((char) 27);
    private static final String YELLOW = ESC + "[33m";
    private static final String RED = ESC + "[31m";
    private static final String DIM = ESC + "[2m";
    private static final String GRAY = ESC + "[90m";
    private static final String RESET = ESC + "[0m";

    private final ChatModel model;
    private final SystemPromptBuilder promptBuilder;
    private final Path workdir;
    private List<ToolDefinition> toolSpecs;
    private Map<String, ToolHandler> handlers;

    /** Optional todo tracker for round-nudge logic. */
    private TodoTracker todoTracker;
    /** Optional persistent memory system. */
    private Memory memory;

    public AgentLoop(ChatModel model,
                     SystemPromptBuilder promptBuilder,
                     Path workdir,
                     List<ToolDefinition> toolSpecs,
                     Map<String, ToolHandler> handlers) {
        this.model = model;
        this.promptBuilder = promptBuilder;
        this.workdir = workdir;
        this.toolSpecs = toolSpecs == null ? List.of() : toolSpecs;
        this.handlers = handlers == null ? Map.of() : handlers;
    }

    /**
     * Drive the conversation until the model stops requesting tools.
     * The {@code history} list is mutated in place.
     */
    public AssistantMessage run(List<org.springframework.ai.chat.messages.Message> history) {
        Span runSpan = Telemetry.startSpan("agent.run", SpanKind.INTERNAL,
                Attributes.of(Telemetry.GEN_AI_SYSTEM, "anthropic"));
        // Langfuse: set session/user attributes on the root span
        runSpan.setAttribute(Telemetry.LANGFUSE_SESSION_ID, Telemetry.sessionId());
        runSpan.setAttribute(Telemetry.LANGFUSE_USER_ID, "springai-user");
        if (!history.isEmpty()) {
            var lastMsg = history.get(history.size() - 1);
            if (lastMsg instanceof UserMessage um) {
                runSpan.setAttribute(Telemetry.LANGFUSE_OBSERVATION_INPUT, um.getText());
            }
        }
        try (Scope ignored = runSpan.makeCurrent()) {
            AssistantMessage result = doRun(history, runSpan);
            if (result != null && result.getText() != null) {
                runSpan.setAttribute(Telemetry.LANGFUSE_OBSERVATION_OUTPUT, result.getText());
            }
            return result;
        } catch (Throwable t) {
            Telemetry.recordError(runSpan, t);
            throw t;
        } finally {
            runSpan.end();
        }
    }

    private AssistantMessage doRun(List<org.springframework.ai.chat.messages.Message> history, Span runSpan) {
        if (todoTracker != null) {
            todoTracker.roundsSinceTodo = 0;
        }

        // Memory: save a pre-compression snapshot for extraction fidelity
        List<org.springframework.ai.chat.messages.Message> preCompressSnapshot = new ArrayList<>(history);

        // Memory: inject relevant memory content into the last user turn
        if (memory != null && !history.isEmpty()) {
            String memories = memory.loadMemories(history);
            if (!memories.isEmpty()) {
                for (int i = history.size() - 1; i >= 0; i--) {
                    if (history.get(i) instanceof UserMessage um) {
                        um.getText();
                        String text = um.getText();
                        history.set(i, UserMessage.builder()
                                .text(memories + "\n\n" + text)
                                .build());
                        break;
                    }
                }
            }
        }

        long round = 0;
        while (true) {
            round++;
            runSpan.setAttribute(Telemetry.AGENT_LOOP_ROUND, round);
            injectTodoReminder(history);
            ChatResponse response;
            try {
                response = callOnce(history);
            } catch (Throwable e) {
                Throwable cause = unwrap(e);
                String name = cause.getClass().getSimpleName();
                String msg = String.valueOf(cause.getMessage());
                System.out.println(RED + "[unrecoverable] " + name + RESET);
                runSpan.setStatus(StatusCode.ERROR, name);
                AssistantMessage err = new AssistantMessage("[Error] " + name + ": " + msg);
                history.add(err);
                return err;
            }
            AssistantMessage ai = extractAssistant(response);
            history.add(ai);
            if (ai.getToolCalls().isEmpty()) {
                // Memory: extract + consolidate after the loop ends
                if (memory != null) {
                    Span memSpan = Telemetry.startSpan("agent.memory", SpanKind.INTERNAL, null);
                    try (Scope ms = memSpan.makeCurrent()) {
                        int extracted = memory.extract(preCompressSnapshot);
                        if (extracted > 0) {
                            System.out.println("[Memory: extracted " + extracted + " new memories]");
                        }
                        int consolidated = memory.consolidate();
                        if (consolidated > 0) {
                            System.out.println("[Memory: consolidated -> " + consolidated + " memories]");
                        }
                        memSpan.setAttribute("memory.extracted", (long) extracted);
                        memSpan.setAttribute("memory.consolidated", (long) consolidated);
                    } catch (Throwable t) {
                        Telemetry.recordError(memSpan, t);
                        throw t;
                    } finally {
                        memSpan.end();
                    }
                }
                return ai;
            }
            // Tool execution
            runSpan.setAttribute(Telemetry.AGENT_TOOL_CALL_COUNT,
                    (long) ai.getToolCalls().size());
            List<org.springframework.ai.chat.messages.Message> toolResults = executeRequests(ai, history);
            history.addAll(toolResults);
        }
    }

    private void injectTodoReminder(List<org.springframework.ai.chat.messages.Message> history) {
        if (todoTracker == null) return;
        if (todoTracker.roundsSinceTodo >= 3) {
            history.add(UserMessage.builder()
                    .text("<reminder>Update your todos.</reminder>")
                    .build());
            todoTracker.roundsSinceTodo = 0;
        }
    }

    private ChatResponse callOnce(List<org.springframework.ai.chat.messages.Message> history) {
        Span llmSpan = Telemetry.startSpan("gen_ai.chat", SpanKind.CLIENT,
                Attributes.of(
                        Telemetry.GEN_AI_SYSTEM, "anthropic",
                        Telemetry.GEN_AI_OPERATION_NAME, "chat"));
        try (Scope ignored = llmSpan.makeCurrent()) {
            return doCallOnce(history, llmSpan);
        } catch (Throwable t) {
            Telemetry.recordError(llmSpan, t);
            throw t;
        } finally {
            llmSpan.end();
        }
    }

    private ChatResponse doCallOnce(List<org.springframework.ai.chat.messages.Message> history, Span llmSpan) {
        Prompt prompt = buildPrompt(history);
        llmSpan.setAttribute(Telemetry.GEN_AI_REQUEST_MODEL,
                prompt.getOptions() != null ? String.valueOf(prompt.getOptions().getModel()) : "unknown");
        Flux<ChatResponse> flux = model.stream(prompt);

        StringBuilder textBuf = new StringBuilder();
        List<AssistantMessage.ToolCall> toolCalls = new ArrayList<>();
        AtomicReference<ChatResponse> lastRef = new AtomicReference<>();
        AtomicReference<Throwable> errRef = new AtomicReference<>();
        boolean[] inThinking = {false};
        CountDownLatch latch = new CountDownLatch(1);

        flux.subscribe(
            chunk -> {
                lastRef.set(chunk);
                List<Generation> gens = chunk.getResults();
                for (Generation gen : gens) {
                    if (gen == null) continue;
                    AssistantMessage out = gen.getOutput();
                    Map<String, Object> props = out.getMetadata();
                    boolean isThinking = props.containsKey("signature");
                    String content = out.getText();
                    List<AssistantMessage.ToolCall> chunkCalls = out.getToolCalls();
                    if (content == null || content.isEmpty()) {
                        // might carry tool calls only
                        toolCalls.addAll(chunkCalls);
                        continue;
                    }
                    if (isThinking) {
                        if (!inThinking[0]) {
                            System.out.print(DIM + GRAY);
                            inThinking[0] = true;
                        }
                        System.out.print(content);
                    } else {
                        if (inThinking[0]) {
                            System.out.print(RESET + "\n");
                            inThinking[0] = false;
                        }
                        System.out.print(content);
                        textBuf.append(content);
                    }
                    toolCalls.addAll(chunkCalls);
                }
            },
            err -> { errRef.set(err); latch.countDown(); },
                latch::countDown
        );

        try { latch.await(); } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Streaming interrupted", ie);
        }
        if (inThinking[0]) {
            System.out.print(RESET + "\n");
        }
        if (errRef.get() != null) {
            throw new RuntimeException(errRef.get());
        }

        // Build aggregated response (deduplicate tool calls by id — some models repeat them across chunks)
        List<AssistantMessage.ToolCall> uniqueCalls = new ArrayList<>();
        Set<String> seenCallIds = new HashSet<>();
        for (AssistantMessage.ToolCall tc : toolCalls) {
            if (tc.id() == null || seenCallIds.add(tc.id())) {
                uniqueCalls.add(tc);
            }
        }
        AssistantMessage aggregated;
        if (!uniqueCalls.isEmpty()) {
            aggregated = AssistantMessage.builder()
                    .content(textBuf.toString())
                    .toolCalls(uniqueCalls)
                    .build();
        } else {
            aggregated = new AssistantMessage(textBuf.toString());
        }
        ChatResponse last = lastRef.get();
        if (last != null && last.getResult() != null
                && last.getResult().getMetadata() != null) {
            return new ChatResponse(List.of(new Generation(aggregated,
                    last.getResult().getMetadata())));
        }
        return new ChatResponse(List.of(new Generation(aggregated)));
    }

    private Prompt buildPrompt(List<org.springframework.ai.chat.messages.Message> history) {
        Map<String, Object> context = SystemPromptBuilder.buildContext(
                workdir,
                List.copyOf(handlers.keySet()),
                workdir.resolve(".memory").resolve("MEMORY.md"));
        String systemText = promptBuilder != null
                ? promptBuilder.get(context)
                : "You are a coding agent. Act, don't explain.";
        List<org.springframework.ai.chat.messages.Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(systemText));
        messages.addAll(history);
        List<ToolCallback> callbacks = new ArrayList<>();
        for (ToolDefinition spec : toolSpecs) {
            ToolHandler handler = handlers.get(spec.name());
            if (handler == null) continue;
            Map<String, Object> schema = parseSchema(spec.inputSchema());
            callbacks.add(Tools.callback(spec.name(), spec.description(), schema, handler));
        }
        return new Prompt(messages, ToolCallingChatOptions.builder()
                .toolCallbacks(callbacks)
                .internalToolExecutionEnabled(false)  // let our agent loop handle tool calls
                .build());
    }

    private static Map<String, Object> parseSchema(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private List<org.springframework.ai.chat.messages.Message> executeRequests(AssistantMessage ai, List<org.springframework.ai.chat.messages.Message> history) {
        List<AssistantMessage.ToolCall> calls = ai.getToolCalls();
        if (calls.isEmpty()) {
            return Collections.emptyList();
        }
        List<org.springframework.ai.chat.messages.Message> results = new ArrayList<>(calls.size());
        Set<String> seenIds = new HashSet<>();  // deduplicate repeated tool_call ids
        for (AssistantMessage.ToolCall call : calls) {
            // Skip duplicate tool_call ids (some models emit the same id twice)
            if (call.id() != null && !seenIds.add(call.id())) {
                continue;
            }
            String name = call.name();
            String raw = call.arguments();
            Map<String, Object> args = parseArguments(raw);
            System.out.println(YELLOW + "> " + name + RESET);

            // s20: 'compact' short-circuits the rest of the batch.
            if ("compact".equals(name)) {
                String output = dispatchSync(name, args);
                history.add(UserMessage.builder()
                        .text("[Compacted. Continue with summarized context.]")
                        .build());
                results.add(UserMessage.builder()
                        .text(toolResultText(call.id(), output))
                        .build());
                break; // history was already mutated by the compact handler.
            }

            String output = dispatchSync(name, args);

            // s20: track rounds-since-todo.
            if (todoTracker != null) {
                if ("todo_write".equals(name)) {
                    todoTracker.roundsSinceTodo = 0;
                } else {
                    todoTracker.roundsSinceTodo++;
                }
            }

            String preview = output.length() > 200 ? output.substring(0, 200) + "..." : output;
            System.out.println(preview);

            results.add(UserMessage.builder()
                    .text(toolResultText(call.id(), output))
                    .build());
        }
        return results;
    }

    private String dispatchSync(String name, Map<String, Object> args) {
        Span toolSpan = Telemetry.startSpan("agent.tool." + name, SpanKind.INTERNAL,
                Attributes.of(Telemetry.GEN_AI_TOOL_NAME, name));
        // Langfuse: explicit observation type + JSON input/output
        toolSpan.setAttribute(Telemetry.LANGFUSE_OBSERVATION_TYPE, "span");
        toolSpan.setAttribute(Telemetry.LANGFUSE_OBSERVATION_INPUT, toJson(args));
        try (Scope ignored = toolSpan.makeCurrent()) {
            ToolHandler handler = handlers.get(name);
            if (handler == null) {
                toolSpan.setStatus(StatusCode.ERROR, "unknown tool");
                toolSpan.setAttribute(Telemetry.LANGFUSE_OBSERVATION_OUTPUT,
                        toJson(Map.of("error", "Unknown tool: " + name)));
                return "Unknown tool: " + name;
            }
            String result = handler.execute(args);
            toolSpan.setAttribute("tool.result.length", (long) result.length());
            String truncated = result.length() > 4000 ? result.substring(0, 4000) + "..." : result;
            toolSpan.setAttribute(Telemetry.LANGFUSE_OBSERVATION_OUTPUT, toJson(truncated));
            return result;
        } catch (Exception e) {
            Telemetry.recordError(toolSpan, e);
            toolSpan.setAttribute(Telemetry.LANGFUSE_OBSERVATION_OUTPUT,
                    toJson(Map.of("error", String.valueOf(e.getMessage()))));
            return "Error: " + e.getMessage();
        } finally {
            toolSpan.end();
        }
    }

    /** Serialize a value as a JSON string for Langfuse observation attributes. */
    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return "\"" + String.valueOf(value).replace("\"", "\\\"") + "\"";
        }
    }

    private static AssistantMessage extractAssistant(ChatResponse response) {
        Generation g = response.getResult();
        return g.getOutput();
    }

    private static String toolResultText(String id, String output) {
        return "[tool_result id=" + id + "] " + output;
    }

    private static Map<String, Object> parseArguments(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, ARGS_TYPE);
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot parse tool arguments: " + json, e);
        }
    }

    private static Throwable unwrap(Throwable e) {
        if (e instanceof java.util.concurrent.CompletionException && e.getCause() != null) {
            return e.getCause();
        }
        return e;
    }

    public AssistantMessage ask(List<org.springframework.ai.chat.messages.Message> history, String userText) {
        history.add(UserMessage.builder().text(userText).build());
        return run(history);
    }

    public void setToolSpecs(List<ToolDefinition> specs) {
        this.toolSpecs = specs == null ? List.of() : specs;
    }

    public void setHandlers(Map<String, ToolHandler> handlers) {
        this.handlers = handlers == null ? Map.of() : handlers;
    }

    public void setTodoTracker(TodoTracker t) {
        this.todoTracker = t;
    }

    public TodoTracker getTodoTracker() {
        return todoTracker;
    }

    /** Inject a Memory. If null, no memory operations happen. */
    public void setMemory(Memory memory) {
        this.memory = memory;
    }

    public Memory getMemory() {
        return memory;
    }
}
