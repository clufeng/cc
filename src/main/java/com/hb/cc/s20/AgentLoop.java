package com.hb.cc.s20;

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
 * s16's agent loop — adds protocol routing to s15's Lead-inbox drain.
 *
 * <p>Mirrors s10's streaming + tool-dispatch loop, s12's task
 * wiring, s13's background-task dispatch, s14's cron-queue drain,
 * s15's Lead-inbox drain, and s16's protocol routing on inbox
 * read. Inbox draining is a public method called by {@link Main}
 * between user turns (NOT inside the {@code while(true)} loop,
 * matching the Python teaching example: "教学版在用户输入循环外注入").
 *
 * <p>The {@link #consumeInbox} method routes protocol responses
 * (anything with {@code request_id} metadata and a
 * {@code *_response} type) through the {@link ProtocolRegistry}
 * before formatting the remaining messages as a single
 * {@code [Inbox]} user message. This matches the Python's
 * {@code consume_lead_inbox(route_protocol=True)}.
 *
 * <p>s20: comprehensive additions — todo reminder, compact tool
 * short-circuit, and {@link Compactor} hooks for layered
 * compaction.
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
    private List<ToolSpecification> toolSpecs;
    private Map<String, ToolHandler> handlers;
    private final BackgroundTasks bgTasks;
    private final CronScheduler scheduler;
    @SuppressWarnings("unused")
    private final ReentrantLock agentLock;  // caller-managed
    /** s15: Lead's message bus. May be null in tests / pre-s15 callers. */
    private final MessageBus bus;
    /** s16: Lead's protocol registry. May be null in tests / pre-s16 callers. */
    private final ProtocolRegistry protocolRegistry;
    /** s15: name used to read the Lead's own inbox. */
    private final String leadName;
    /** s19: callback fired after a {@code connect_mcp} tool dispatch
     * so the caller can rebuild the tool pool (and any dependent
     * state) before the next model call. May be a no-op for
     * callers that don't need dynamic pools. */
    private final Runnable assembleHook;
    /** s20: todo tracker for round-nudge logic. Optional; may be null. */
    private TodoTracker todoTracker;
    /** s20: persistent memory system. Optional; may be null. */
    private Memory memory;

    public AgentLoop(StreamingChatModel model,
                     SystemPromptBuilder promptBuilder,
                     Path workdir,
                     List<ToolSpecification> toolSpecs,
                     Map<String, ToolHandler> handlers,
                     BackgroundTasks bgTasks,
                     CronScheduler scheduler,
                     ReentrantLock agentLock,
                     MessageBus bus,
                     String leadName) {
        this(model, promptBuilder, workdir, toolSpecs, handlers, bgTasks,
                scheduler, agentLock, bus, null, leadName, () -> {});
    }

    public AgentLoop(StreamingChatModel model,
                     SystemPromptBuilder promptBuilder,
                     Path workdir,
                     List<ToolSpecification> toolSpecs,
                     Map<String, ToolHandler> handlers,
                     BackgroundTasks bgTasks,
                     CronScheduler scheduler,
                     ReentrantLock agentLock,
                     MessageBus bus,
                     ProtocolRegistry protocolRegistry,
                     String leadName) {
        this(model, promptBuilder, workdir, toolSpecs, handlers, bgTasks,
                scheduler, agentLock, bus, protocolRegistry, leadName, () -> {});
    }

    public AgentLoop(StreamingChatModel model,
                     SystemPromptBuilder promptBuilder,
                     Path workdir,
                     List<ToolSpecification> toolSpecs,
                     Map<String, ToolHandler> handlers,
                     BackgroundTasks bgTasks,
                     CronScheduler scheduler,
                     ReentrantLock agentLock,
                     MessageBus bus,
                     ProtocolRegistry protocolRegistry,
                     String leadName,
                     Runnable assembleHook) {
        this.model = model;
        this.promptBuilder = promptBuilder;
        this.workdir = workdir;
        this.toolSpecs = toolSpecs;
        this.handlers = handlers;
        this.bgTasks = bgTasks;
        this.scheduler = scheduler;
        this.agentLock = agentLock;
        this.bus = bus;
        this.protocolRegistry = protocolRegistry;
        this.leadName = leadName == null ? "lead" : leadName;
        this.assembleHook = assembleHook == null ? () -> {} : assembleHook;
    }

    /**
     * Drive the conversation until the model stops requesting tools or
     * the loop exits via an unrecoverable error. The {@code history}
     * list is mutated in place.
     */
    public AiMessage run(List<ChatMessage> history) {
        // s20: reset the rounds-since-todo counter at the start of each
        // user turn. The loop body increments it on every non-todo_write
        // dispatch; after 3 rounds we inject a reminder.
        if (todoTracker != null) {
            todoTracker.roundsSinceTodo = 0;
        }

        // s20/memory: save a pre-compression snapshot for memory extraction fidelity
        List<ChatMessage> preCompressSnapshot = new ArrayList<>(history);

        // s20/memory: inject relevant memory content into the last user turn
        if (memory != null && !history.isEmpty()) {
            String memories = memory.loadMemories(history);
            if (!memories.isEmpty()) {
                for (int i = history.size() - 1; i >= 0; i--) {
                    if (history.get(i) instanceof UserMessage um) {
                        String text = um.singleText();
                        history.set(i, UserMessage.from(memories + "\n\n" + text));
                        break;
                    }
                }
            }
        }

        while (true) {
            // Inject fired cron jobs and completed background tasks BEFORE
            // the next model call. Both arrive asynchronously between
            // iterations; the model should see them in the next request.
            // Doing these at the start of the loop means notifications
            // land even on the final turn (where the model returns STOP
            // without any new tool calls).
            drainScheduledJobs(history);
            injectBackgroundNotifications(history);

            // s20: todo nudge — every 3 rounds without a todo_write, prompt
            // the model to refresh its plan.
            injectTodoReminder(history);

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
                // s20/memory: extract memories + consolidate after the loop ends
                // (using the pre-compression snapshot for full fidelity)
                if (memory != null) {
                    int extracted = memory.extract(preCompressSnapshot);
                    if (extracted > 0) {
                        System.out.println("[Memory: extracted " + extracted + " new memories]");
                    }
                    int consolidated = memory.consolidate();
                    if (consolidated > 0) {
                        System.out.println("[Memory: consolidated -> " + consolidated + " memories]");
                    }
                }
                return aiMessage;
            }

            // Tool execution
            List<ToolExecutionResultMessage> results = executeRequests(aiMessage.toolExecutionRequests(), history);
            history.addAll(results);
        }
    }

    /**
     * s20: every 3 rounds without a {@code todo_write}, inject
     * {@code <reminder>Update your todos.</reminder>}. The model
     * can call {@code todo_write} to reset the counter.
     */
    private void injectTodoReminder(List<ChatMessage> history) {
        if (todoTracker == null) return;
        if (todoTracker.roundsSinceTodo >= 3) {
            history.add(UserMessage.from("<reminder>Update your todos.</reminder>"));
            todoTracker.roundsSinceTodo = 0;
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

    /**
     * Drain the Lead's mailbox, route any protocol responses, and
     * inject the remainder as a single {@code [Inbox]} user message.
     *
     * <p>For each message with non-null {@code metadata.request_id}
     * and a {@code *_response} type, calls
     * {@link ProtocolRegistry#matchResponse}. Then formats all
     * messages into a {@code [Inbox]} user message and appends it
     * to {@code history}.
     *
     * <p>Called by {@link Main} between user turns (not inside the
     * {@code while(true)} loop). Replaces s15's {@link #drainInbox},
     * which is preserved as a backward-compat alias.
     *
     * <p>Format:
     * <pre>
     * [Inbox]
     *   [alice] I made the file
     *   [bob] I wrote the test
     * </pre>
     *
     * @return the consumed messages (empty list if bus is null or
     *         inbox was empty)
     */
    public List<Message> consumeInbox(List<ChatMessage> history) {
        if (bus == null) return List.of();
        List<Message> inbox = bus.readInbox(leadName);
        if (inbox.isEmpty()) return List.of();

        // Route protocol responses through the registry first.
        if (protocolRegistry != null) {
            for (Message m : inbox) {
                Map<String, Object> meta = m.metadata();
                if (meta == null) continue;
                Object reqIdObj = meta.get("request_id");
                if (reqIdObj == null) continue;
                String type = m.type();
                if (type != null && type.endsWith("_response")) {
                    boolean approve = Boolean.TRUE.equals(meta.get("approve"));
                    protocolRegistry.matchResponse(type, reqIdObj.toString(), approve);
                }
            }
        }

        // Format all messages (including protocol responses, so the
        // model sees teammate acks and can react accordingly).
        StringBuilder sb = new StringBuilder();
        sb.append("[Inbox]\n");
        for (Message m : inbox) {
            String content = m.content();
            if (content == null) content = "";
            sb.append("  [").append(m.from()).append("] ")
                    .append(content).append("\n");
        }
        String text = sb.toString().stripTrailing();
        history.add(UserMessage.from(text));
        System.out.println(PURPLE + "[inject inbox] " + inbox.size()
                + " message(s) from " + uniqueSenders(inbox) + RESET);
        return inbox;
    }

    /**
     * Backward-compat alias for {@link #consumeInbox}. Returns void
     * (s15 contract). New code should call {@link #consumeInbox}.
     */
    public void drainInbox(List<ChatMessage> history) {
        consumeInbox(history);
    }

    private static String uniqueSenders(List<Message> inbox) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        for (Message m : inbox) set.add(m.from());
        return String.join(",", set);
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

    private List<ToolExecutionResultMessage> executeRequests(List<ToolExecutionRequest> requests,
                                                              List<ChatMessage> history) {
        if (requests == null || requests.isEmpty()) {
            return Collections.emptyList();
        }
        List<ToolExecutionResultMessage> results = new ArrayList<>(requests.size());
        boolean poolChanged = false;
        boolean compactedNow = false;
        for (ToolExecutionRequest req : requests) {
            System.out.println(YELLOW + "> " + req.name() + RESET);

            Map<String, Object> args = parseArguments(req.arguments());

            // s20: 'compact' calls its handler (which performs the
            // actual Compactor.compactHistory work) and then we add
            // a continuation user message. The rest of the batch is
            // dropped — the next turn starts with the trimmed history.
            if ("compact".equals(req.name())) {
                String output = dispatchSync(req, args);
                history.add(UserMessage.from("[Compacted. Continue with summarized context.]"));
                results.add(ToolExecutionResultMessage.from(req, output));
                compactedNow = true;
                break;
            }

            String output;
            if (BackgroundTasks.shouldRunBackground(req.name(), args)) {
                output = dispatchBackground(req, args);
            } else {
                output = dispatchSync(req, args);
            }

            // s19: a connect_mcp dispatch grows the tool pool with
            // newly-discovered MCP tools. Fire the assemble hook so
            // the caller's Main rebuilds specs/handlers/system prompt
            // before the next model iteration.
            if ("connect_mcp".equals(req.name())) {
                poolChanged = true;
            }

            // s20: track rounds-since-todo.
            if (todoTracker != null) {
                if ("todo_write".equals(req.name())) {
                    todoTracker.roundsSinceTodo = 0;
                } else {
                    todoTracker.roundsSinceTodo++;
                }
            }

            String preview = output.length() > 200 ? output.substring(0, 200) + "..." : output;
            System.out.println(preview);

            results.add(ToolExecutionResultMessage.from(req, output));
        }
        if (poolChanged) {
            assembleHook.run();
        }
        // s20: history may have been modified by the compact handler.
        // The caller (AgentLoop.run) appends `results` to history next,
        // which is what we want: tool results come AFTER the
        // [Compacted. Continue...] user message we just added.
        if (compactedNow) {
            // No-op: history was already mutated. Caller appends results.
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

    // s19: replace the tool pool in place — used by the assembleHook
    // callback to grow the pool after connect_mcp. The next call to
    // buildRequest sees the new specs/handlers.

    /** Replace the tool spec list. Called by the assembleHook. */
    public void setToolSpecs(List<ToolSpecification> specs) {
        this.toolSpecs = specs == null ? List.of() : specs;
    }

    /** Replace the handler dispatch map. Called by the assembleHook. */
    public void setHandlers(Map<String, ToolHandler> handlers) {
        this.handlers = handlers == null ? Map.of() : handlers;
    }

    public List<ToolSpecification> getToolSpecs() {
        return toolSpecs;
    }

    public Map<String, ToolHandler> getHandlers() {
        return handlers;
    }

    /** s20: set the todo tracker for round-nudge logic. */
    public void setTodoTracker(TodoTracker t) {
        this.todoTracker = t;
    }

    public TodoTracker getTodoTracker() {
        return todoTracker;
    }

    /** s20: inject a Memory. If null, no memory operations happen. */
    public void setMemory(Memory memory) {
        this.memory = memory;
    }

    public Memory getMemory() {
        return memory;
    }
}
