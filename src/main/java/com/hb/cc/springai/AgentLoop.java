package com.hb.cc.springai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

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
    private static final String RESET = ESC + "[0m";

    private final ChatModel model;
    private final SystemPromptBuilder promptBuilder;
    private final Path workdir;
    private List<ToolDefinition> toolSpecs;
    private Map<String, ToolHandler> handlers;

    /** Optional todo tracker for round-nudge logic. */
    private TodoTracker todoTracker;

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
    @SuppressWarnings("unchecked")
    public AssistantMessage run(List history) {
        if (todoTracker != null) {
            todoTracker.roundsSinceTodo = 0;
        }
        while (true) {
            injectTodoReminder(history);
            ChatResponse response;
            try {
                response = callOnce(history);
            } catch (Throwable e) {
                Throwable cause = unwrap(e);
                String name = cause.getClass().getSimpleName();
                String msg = String.valueOf(cause.getMessage());
                System.out.println(RED + "[unrecoverable] " + name + RESET);
                AssistantMessage err = new AssistantMessage("[Error] " + name + ": " + msg);
                history.add(err);
                return err;
            }
            AssistantMessage ai = extractAssistant(response);
            history.add(ai);
            if (ai.getToolCalls() == null || ai.getToolCalls().isEmpty()) {
                return ai;
            }
            // Tool execution
            List toolResults = executeRequests(ai, history);
            history.addAll(toolResults);
        }
    }

    @SuppressWarnings("unchecked")
    private void injectTodoReminder(List history) {
        if (todoTracker == null) return;
        if (todoTracker.roundsSinceTodo >= 3) {
            history.add(UserMessage.builder()
                    .text("<reminder>Update your todos.</reminder>")
                    .build());
            todoTracker.roundsSinceTodo = 0;
        }
    }

    @SuppressWarnings("unchecked")
    private ChatResponse callOnce(List history) {
        Prompt prompt = buildPrompt(history);
        return model.call(prompt);
    }

    @SuppressWarnings("unchecked")
    private Prompt buildPrompt(List history) {
        Map<String, Object> context = SystemPromptBuilder.buildContext(
                workdir,
                List.copyOf(handlers.keySet()),
                workdir.resolve(".memory").resolve("MEMORY.md"));
        String systemText = promptBuilder != null
                ? promptBuilder.get(context)
                : "You are a coding agent. Act, don't explain.";
        List messages = new ArrayList();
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
                .build());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseSchema(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private List executeRequests(AssistantMessage ai, List history) {
        List<AssistantMessage.ToolCall> calls = ai.getToolCalls();
        if (calls == null || calls.isEmpty()) return Collections.emptyList();
        List results = new ArrayList<>(calls.size());
        boolean compactedNow = false;
        for (AssistantMessage.ToolCall call : calls) {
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
                compactedNow = true;
                break;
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
        if (compactedNow) {
            // history was already mutated by the compact handler.
        }
        return results;
    }

    private String dispatchSync(String name, Map<String, Object> args) {
        ToolHandler handler = handlers.get(name);
        if (handler == null) {
            return "Unknown tool: " + name;
        }
        try {
            return handler.execute(args);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static AssistantMessage extractAssistant(ChatResponse response) {
        Generation g = response.getResult();
        if (g == null) return new AssistantMessage("");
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

    @SuppressWarnings("unchecked")
    public AssistantMessage ask(List history, String userText) {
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
}
