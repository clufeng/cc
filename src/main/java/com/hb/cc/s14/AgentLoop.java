package com.hb.cc.s14;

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
import java.util.concurrent.locks.ReentrantLock;

/**
 * s13's agent loop — adds background-task dispatch to the s12 loop.
 *
 * <p>Mirrors s10's streaming + tool-dispatch loop and s12's task
 * wiring, then layers in {@link BackgroundTasks}. The bash tool's
 * {@code run_in_background} parameter (and a keyword heuristic for
 * slow commands) routes slow operations to daemon threads; the loop
 * returns a placeholder immediately, and finished results arrive as
 * a {@code <task_notification>}-formatted user message on the next
 * iteration.
 *
 * <p>The teaching example strips s11's full error recovery (no
 * {@code RecoveryState}/{@code RetryPolicy}/{@code ReactiveCompact}/
 * escalation/continuation/retry). The three layers (recovery +
 * tasks + background) compose naturally in real CC; the teaching
 * example keeps them separate so the student focuses on one
 * concern per station.
 */
public final class AgentLoop {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private static final String ESC = String.valueOf((char) 27);
    private static final String YELLOW = ESC + "[33m";
    private static final String PURPLE = ESC + "[35m";
    private static final String RED = ESC + "[31m";
    private static final String RESET = ESC + "[0m";

    private final StreamingChatModel model;
    private final SystemPromptBuilder promptBuilder;
    private final Path workdir;
    private final List<ToolSpecification> toolSpecs;
    private final Map<String, ToolHandler> handlers;
    private final BackgroundTasks bgTasks;
    private final CronScheduler scheduler;
    @SuppressWarnings("unused")
    private final ReentrantLock agentLock;  // caller-managed

    public AgentLoop(StreamingChatModel model,
                     SystemPromptBuilder promptBuilder,
                     Path workdir,
                     List<ToolSpecification> toolSpecs,
                     Map<String, ToolHandler> handlers,
                     BackgroundTasks bgTasks,
                     CronScheduler scheduler,
                     ReentrantLock agentLock) {
        this.model = model;
        this.promptBuilder = promptBuilder;
        this.workdir = workdir;
        this.toolSpecs = toolSpecs;
        this.handlers = handlers;
        this.bgTasks = bgTasks;
        this.scheduler = scheduler;
        this.agentLock = agentLock;
    }

    /**
     * Drive the conversation until the model stops requesting tools or
     * the loop exits via an unrecoverable error. The {@code history}
     * list is mutated in place.
     */
    public AiMessage run(List<ChatMessage> history) {
        while (true) {
            // Inject fired cron jobs and completed background tasks BEFORE
            // the next model call. Both arrive asynchronously between
            // iterations; the model should see them in the next request.
            // Doing these at the start of the loop means notifications
            // land even on the final turn (where the model returns STOP
            // without any new tool calls).
            drainScheduledJobs(history);
            injectBackgroundNotifications(history);

            ChatRequest request = buildRequest(history);
            ChatResponse response;
            try {
                response = callOnce(request);
            } catch (Throwable e) {
                Throwable cause = (e instanceof java.util.concurrent.CompletionException && e.getCause() != null)
                        ? e.getCause() : e;
                String name = cause.getClass().getSimpleName();
                String msg = String.valueOf(cause.getMessage());
                System.out.println(RED + "[unrecoverable] " + name + RESET);
                AiMessage errMsg = AiMessage.from("[Error] " + name + ": " + msg);
                history.add(errMsg);
                return errMsg;
            }

            AiMessage aiMessage = response.aiMessage();
            FinishReason finish = response.metadata().finishReason();
            history.add(aiMessage);

            if (finish != FinishReason.TOOL_EXECUTION) {
                return aiMessage;
            }

            // Tool execution
            List<ToolExecutionResultMessage> results = executeRequests(aiMessage.toolExecutionRequests());
            history.addAll(results);
        }
    }

    private void injectBackgroundNotifications(List<ChatMessage> history) {
        List<String> notifications = bgTasks.collectCompleted();
        if (notifications.isEmpty()) return;
        String joined = String.join("\n\n", notifications);
        history.add(UserMessage.from(joined));
    }

    /**
     * Drain any fired cron jobs and inject each as a
     * {@code [Scheduled] {prompt}} user message. Format matches the
     * Python teaching example.
     */
    private void drainScheduledJobs(List<ChatMessage> history) {
        List<CronJob> fired = scheduler.drainQueue();
        for (CronJob j : fired) {
            String text = "[Scheduled] " + j.prompt();
            history.add(UserMessage.from(text));
            System.out.println(PURPLE + "[inject cron] " + j.prompt() + RESET);
        }
    }

    private ChatRequest buildRequest(List<ChatMessage> history) {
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

        return ChatRequest.builder()
                .messages(messages)
                .toolSpecifications(toolSpecs)
                .build();
    }

    /** Single streaming call — reuses the same StreamingPrinter only once. */
    private ChatResponse callOnce(ChatRequest request) {
        StreamingPrinter printer = new StreamingPrinter();
        model.chat(request, printer);
        return printer.future().join();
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
            if (BackgroundTasks.shouldRunBackground(req.name(), args)) {
                output = dispatchBackground(req, args);
            } else {
                output = dispatchSync(req, args);
            }

            String preview = output.length() > 200 ? output.substring(0, 200) + "..." : output;
            System.out.println(preview);

            results.add(ToolExecutionResultMessage.from(req, output));
        }
        return results;
    }

    /** Run the tool synchronously and return its output. */
    private String dispatchSync(ToolExecutionRequest req, Map<String, Object> args) {
        ToolHandler handler = handlers.get(req.name());
        if (handler == null) {
            return "Unknown tool: " + req.name();
        }
        try {
            return handler.execute(args);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /**
     * Dispatch the tool to a background thread; return a placeholder
     * so the model can move on. The real result arrives later as a
     * {@code <task_notification>} user message.
     */
    private String dispatchBackground(ToolExecutionRequest req, Map<String, Object> args) {
        ToolHandler handler = handlers.get(req.name());
        if (handler == null) {
            return "Unknown tool: " + req.name();
        }
        Object cmdObj = args.get("command");
        String cmd = cmdObj == null ? req.name() : cmdObj.toString();
        String bgId = bgTasks.start(req.id(), cmd, handler, args);
        return "[Background task " + bgId + " started] "
                + "Command: " + cmd + ". "
                + "Result will be available when complete.";
    }

    private static Map<String, Object> parseArguments(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return MAPPER.readValue(json, ARGS_TYPE);
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot parse tool arguments: " + json, e);
        }
    }

    /** Convenience: append a user turn to {@code history} and run one round. */
    public AiMessage ask(List<ChatMessage> history, String userText) {
        history.add(UserMessage.from(userText));
        return run(history);
    }
}
