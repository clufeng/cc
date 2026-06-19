package com.hb.cc.s18;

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
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs one teammate in the calling thread.
 *
 * <p><b>s17 lifecycle (WORK → IDLE → SHUTDOWN):</b>
 * <pre>
 *   while !exit:
 *     identity-reinject if history shrank (≤ 3 messages)
 *     WORK phase (≤ 10 rounds):
 *        inbox read → dispatch protocol (shutdown_request → ack & exit;
 *                       plan_approval_response → inject)
 *        non-protocol → &lt;inbox&gt; injection
 *        LLM call (sub-tools: bash, read, write, send_message, submit_plan,
 *                  list_tasks, claim_task, complete_task)
 *        if stop_reason != tool_use: break WORK
 *     if shutdown during WORK: break outer loop
 *     IDLE phase: AutonomousAgent.idlePoll(name, history, bus, taskStore)
 *        if "work": continue outer loop (history now has new inbox/auto-claim)
 *        if "shutdown" or "timeout": break outer loop
 *   bus.send(name, "lead", summary, type="result")
 *   registry.unregister(name)
 * </pre>
 *
 * <p>Sub-tools (8): {@code bash, read_file, write_file, send_message,
 * submit_plan, list_tasks, claim_task, complete_task}. The last 3
 * are new in s17 — they let teammates read the task board and
 * self-claim/complete work.
 *
 * <p>Identity re-injection: after {@code autoCompact} (s08) shrinks
 * the history, the model may have lost its sense of who it is. If
 * {@code history.size() <= 3} at WORK entry, we prepend a
 * {@code <identity>...</identity>} message so the teammate
 * remembers its name and role. Real CC preserves the system prompt
 * across compaction; this is a teaching-version workaround.
 *
 * <p>Concurrency: runs in the calling thread for testability; the
 * production {@code TeamTools.spawn_teammate} handler wraps this in
 * a daemon thread.
 */
public final class TeammateRunner {

    /** Cap on the last-assistant text returned as a summary. */
    public static final int SUMMARY_MAX_CHARS = 500;

    /** Max rounds per WORK phase (matches the Python's `for _ in range(10)`). */
    public static final int MAX_WORK_ROUNDS = 10;

    /** Threshold below which identity is re-injected at WORK entry. */
    public static final int IDENTITY_REINJECT_THRESHOLD = 3;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private final StreamingChatModel model;
    private final Path workdir;
    private final MessageBus bus;
    private final TeammateRegistry registry;
    /** s16: shared registry so submit_plan can register a request_id. */
    private final ProtocolRegistry protocolRegistry;
    /** s17: shared task store so the teammate can list/claim/complete tasks. */
    private final TaskStore taskStore;
    private final String name;
    /** Idle-loop poll cadence (overridable for tests). 0 = busy-poll without sleeping. */
    private final int idlePollSeconds;
    /**
     * s18: per-instance mutable worktree cwd. {@code null} means
     * "use {@link #workdir}". Set by the {@code claim_task}
     * sub-handler when the claimed task has a {@code worktree}
     * binding; cleared by {@code complete_task}. Held in a
     * 1-element array so the inner WORK phase can update it
     * without a setter method (records/fields are final).
     */
    private final String[] wtCtx = new String[]{null};

    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name) {
        this(model, workdir, bus, registry, name, new ProtocolRegistry(),
                1, safeStore(workdir));
    }

    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name,
                          ProtocolRegistry protocolRegistry) {
        this(model, workdir, bus, registry, name, protocolRegistry,
                1, safeStore(workdir));
    }

    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name,
                          ProtocolRegistry protocolRegistry,
                          int idlePollSeconds) {
        this(model, workdir, bus, registry, name, protocolRegistry,
                idlePollSeconds, safeStore(workdir));
    }

    /** s17: full constructor — includes TaskStore for auto-claim. */
    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name,
                          ProtocolRegistry protocolRegistry,
                          int idlePollSeconds,
                          TaskStore taskStore) {
        this.model = model;
        this.workdir = workdir;
        this.bus = bus;
        this.registry = registry;
        this.name = name;
        this.protocolRegistry = protocolRegistry;
        this.idlePollSeconds = idlePollSeconds;
        this.taskStore = taskStore;
    }

    private static TaskStore safeStore(Path workdir) {
        try {
            return new TaskStore(workdir);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Cannot create TaskStore for workdir: " + workdir, e);
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  Sub-tool specs and handlers (8 tools)
    // ═══════════════════════════════════════════════════════════

    public static List<ToolSpecification> subSpecifications() {
        ToolSpecification bash = ToolSpecification.builder()
                .name("bash")
                .description("Run a shell command.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("command", "Shell command to execute")
                        .required("command")
                        .build())
                .build();

        ToolSpecification readFile = ToolSpecification.builder()
                .name("read_file")
                .description("Read file contents.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path", "File path to read")
                        .addStringProperty("limit", "Optional cap on the number of lines returned")
                        .required("path")
                        .build())
                .build();

        ToolSpecification writeFile = ToolSpecification.builder()
                .name("write_file")
                .description("Write content to a file.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path", "File path to write")
                        .addStringProperty("content", "Content to write")
                        .required("path", "content")
                        .build())
                .build();

        ToolSpecification sendMessage = ToolSpecification.builder()
                .name("send_message")
                .description("Send a message to another agent's mailbox.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("to", "Recipient agent name (use 'lead' for the Lead)")
                        .addStringProperty("content", "Message text")
                        .required("to", "content")
                        .build())
                .build();

        ToolSpecification submitPlan = ToolSpecification.builder()
                .name("submit_plan")
                .description("Submit a plan for Lead approval. The plan is sent "
                        + "as a plan_approval_request with a request_id; the "
                        + "Lead will respond with a plan_approval_response.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("plan", "The plan text to submit")
                        .required("plan")
                        .build())
                .build();

        // s17 NEW: teammates can list, claim, and complete tasks
        ToolSpecification listTasks = ToolSpecification.builder()
                .name("list_tasks")
                .description("List all tasks on the board with status, owner, and dependencies.")
                .parameters(JsonObjectSchema.builder()
                        .build())
                .build();

        ToolSpecification claimTask = ToolSpecification.builder()
                .name("claim_task")
                .description("Claim a pending task. Sets owner to you and status to in_progress.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("task_id", "The task ID to claim")
                        .required("task_id")
                        .build())
                .build();

        ToolSpecification completeTask = ToolSpecification.builder()
                .name("complete_task")
                .description("Mark an in-progress task as completed. Reports newly unblocked downstream tasks.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("task_id", "The task ID to mark complete")
                        .required("task_id")
                        .build())
                .build();

        return List.of(bash, readFile, writeFile, sendMessage, submitPlan,
                listTasks, claimTask, completeTask);
    }

    public Map<String, ToolHandler> subHandlers() {
        Map<String, ToolHandler> map = new LinkedHashMap<>();

        // s18: bash/read_file/write_file resolve cwd = wtCtx ?? workdir.
        // The "lambda inside method" pattern captures `this` and the
        // current wtCtx at call time, so subsequent updates to wtCtx
        // are visible.
        map.put("bash", args ->
                Tools.runBash(workdir, currentCwd(), asString(args, "command")));

        map.put("read_file", args -> {
            Object limitObj = args.get("limit");
            Integer limit = null;
            if (limitObj instanceof Number n) limit = n.intValue();
            else if (limitObj instanceof String s) {
                try { limit = Integer.parseInt(s); } catch (NumberFormatException ignored) {}
            }
            return Tools.runRead(workdir, currentCwd(), asString(args, "path"), limit);
        });

        map.put("write_file", args ->
                Tools.runWrite(workdir, currentCwd(), asString(args, "path"), asString(args, "content")));

        map.put("send_message", args -> {
            String to = asString(args, "to");
            String content = asString(args, "content");
            if (to == null || to.isBlank()) return "Error: 'to' is required";
            if (content == null) content = "";
            bus.send(name, to, content);
            return "Sent to " + to;
        });

        map.put("submit_plan", args -> {
            String plan = asString(args, "plan");
            if (plan == null || plan.isBlank()) {
                return "Error: 'plan' is required";
            }
            String reqId = ProtocolTools.teammateSubmitPlan(
                    protocolRegistry, bus, name, plan);
            return "Plan submitted (" + reqId + "). Waiting for approval...";
        });

        // s17 NEW: task board sub-tools
        map.put("list_tasks", args -> TaskTools.runListForTeammate(taskStore));
        // s18: claim_task also sets the worktree cwd if the task is bound.
        map.put("claim_task", args -> {
            String taskId = asString(args, "task_id");
            if (taskId == null || taskId.isBlank()) {
                return "Error: 'task_id' is required";
            }
            try {
                String result = taskStore.claim(taskId, name);
                if (result.startsWith("Claimed")) {
                    Task claimed = taskStore.load(taskId);
                    if (claimed.worktree() != null) {
                        wtCtx[0] = workdir.resolve(".worktrees")
                                .resolve(claimed.worktree()).toString();
                    } else {
                        wtCtx[0] = null;
                    }
                }
                return result;
            } catch (Exception e) {
                return "Error: " + e.getMessage();
            }
        });
        // s18: complete_task also clears the worktree cwd and
        // unbinds the worktree from the task.
        map.put("complete_task", args -> {
            String taskId = asString(args, "task_id");
            if (taskId == null || taskId.isBlank()) {
                return "Error: 'task_id' is required";
            }
            try {
                String result = taskStore.complete(taskId);
                // Clear the worktree binding on the task and reset
                // the teammate's cwd.
                try { taskStore.clearWorktree(taskId); } catch (Exception ignored) {}
                wtCtx[0] = null;
                return result;
            } catch (Exception e) {
                return "Error: " + e.getMessage();
            }
        });

        return map;
    }

    /** s18: return the teammate's current working directory
     *  (worktree if bound, otherwise the workdir). */
    private Path currentCwd() {
        return wtCtx[0] == null ? workdir : java.nio.file.Paths.get(wtCtx[0]);
    }

    // ═══════════════════════════════════════════════════════════
    //  Outer WORK/IDLE loop
    // ═══════════════════════════════════════════════════════════

    /**
     * Run the sub-agent loop with WORK → IDLE → SHUTDOWN lifecycle.
     * Returns the final summary text (last assistant message before
     * shutdown). Sends that summary to Lead via the {@link MessageBus}
     * and unregisters from the {@link TeammateRegistry}.
     */
    public String run(String role, String prompt) {
        String systemText = "You are '" + name + "', a " + role + ". "
                + "Use tools to complete tasks. "
                + "Send results via send_message to 'lead'. "
                + "Use list_tasks to read the board, claim_task to take work, "
                + "complete_task when done. "
                + "Use submit_plan when you have a plan to propose.";
        SystemMessage system = SystemMessage.from(systemText);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from(prompt));

        List<ToolSpecification> subSpecs = subSpecifications();
        Map<String, ToolHandler> subHandlers = subHandlers();

        boolean exit = false;
        String[] lastSummary = new String[]{"Done."};

        try {
            while (!exit) {
                // Identity re-injection if history shrank (post-compaction)
                reinjectIdentityIfNeeded(history, role);

                // WORK phase: up to MAX_WORK_ROUNDS
                boolean shutdownDuringWork = runWorkPhase(
                        system, history, subSpecs, subHandlers, lastSummary);
                if (shutdownDuringWork) break;

                // IDLE phase: poll for new work or shutdown.
                // Production uses IDLE_POLL_INTERVAL_SECONDS=5; tests use
                // idlePollSeconds=0 to busy-poll (3-iteration budget).
                String idleResult = AutonomousAgent.idlePoll(
                        name, history, bus, taskStore, idlePollSeconds);
                if ("work".equals(idleResult)) {
                    continue;  // back to outer loop; history has new msg
                }
                break;  // "shutdown" or "timeout"
            }
        } finally {
            finish(lastSummary[0]);
        }
        return lastSummary[0];
    }

    /**
     * WORK phase: read inbox, dispatch protocol messages, call model,
     * dispatch tools, repeat up to {@link #MAX_WORK_ROUNDS} times or
     * until the model returns a non-{@code TOOL_EXECUTION} finish.
     *
     * @param lastSummary 1-element array used as a mutable holder for
     *                    the latest summary text (so WORK can update
     *                    what the outer {@code run} returns).
     * @return true if a {@code shutdown_request} arrived during WORK
     *         (outer loop should exit immediately).
     */
    private boolean runWorkPhase(SystemMessage system,
                                 List<ChatMessage> history,
                                 List<ToolSpecification> subSpecs,
                                 Map<String, ToolHandler> subHandlers,
                                 String[] lastSummary) {
        boolean shutdownDuringWork = false;
        for (int round = 0; round < MAX_WORK_ROUNDS; round++) {
            // Read inbox BEFORE the next model call
            List<Message> inbox = bus.readInbox(name);
            List<Message> nonProtocol = new ArrayList<>();

            for (Message m : inbox) {
                String type = m.type();
                if (Message.TYPE_SHUTDOWN_REQUEST.equals(type)) {
                    // Acknowledge shutdown and exit. The shutdown_response
                    // message has metadata.request_id so the Lead's
                    // matchResponse can correlate.
                    Map<String, Object> meta = m.metadata();
                    String reqId = meta != null && meta.get("request_id") != null
                            ? meta.get("request_id").toString() : "";
                    Map<String, Object> responseMeta = reqId.isEmpty()
                            ? Collections.emptyMap()
                            : Map.of("request_id", reqId, "approve", true);
                    bus.send(name, "lead", "Shutting down gracefully.",
                            Message.TYPE_SHUTDOWN_RESPONSE, responseMeta);
                    System.out.println("[protocol] " + name
                            + " approved shutdown ("
                            + (reqId.isEmpty() ? "?" : reqId) + ")");
                    shutdownDuringWork = true;
                    break;
                }
                if (Message.TYPE_PLAN_RESPONSE.equals(type)) {
                    Map<String, Object> meta = m.metadata();
                    boolean approve = meta != null
                            && Boolean.TRUE.equals(meta.get("approve"));
                    String content = m.content();
                    String label = approve
                            ? "[Plan approved] Proceed with the task."
                            : "[Plan rejected] Feedback: " + content;
                    history.add(UserMessage.from(label));
                } else {
                    nonProtocol.add(m);
                }
            }

            if (shutdownDuringWork) break;

            if (!nonProtocol.isEmpty()) {
                try {
                    String json = MAPPER.writeValueAsString(nonProtocol);
                    history.add(UserMessage.from("<inbox>" + json + "</inbox>"));
                } catch (Exception ignored) {
                    // Best-effort serialization -- fall through
                }
            }

            // Call the model
            ChatRequest request = ChatRequest.builder()
                    .messages(concat(system, history))
                    .toolSpecifications(subSpecs)
                    .build();

            ChatResponse response;
            try {
                StreamingPrinter printer = new StreamingPrinter();
                model.chat(request, printer);
                response = printer.future().join();
            } catch (Throwable t) {
                // Network/API failure -- abort with a stub summary
                lastSummary[0] = "Error: " + t.getClass().getSimpleName()
                        + ": " + t.getMessage();
                return false;
            }

            AiMessage aiMessage = response.aiMessage();
            FinishReason finish = response.metadata().finishReason();
            history.add(aiMessage);

            if (finish != FinishReason.TOOL_EXECUTION) {
                // Model is done -- capture text as summary. WORK phase
                // ends here; outer loop will decide whether to go IDLE.
                lastSummary[0] = extractText(aiMessage);
                break;
            }

            // Tool dispatch
            List<ToolExecutionRequest> requests = aiMessage.toolExecutionRequests();
            if (requests == null || requests.isEmpty()) {
                lastSummary[0] = extractText(aiMessage);
                break;
            }
            List<ToolExecutionResultMessage> results = new ArrayList<>();
            for (ToolExecutionRequest req : requests) {
                ToolHandler h = subHandlers.get(req.name());
                String output;
                if (h == null) {
                    output = "Unknown tool: " + req.name();
                } else {
                    try {
                        Map<String, Object> args = parseArguments(req.arguments());
                        output = h.execute(args);
                    } catch (Exception e) {
                        output = "Error: " + e.getMessage();
                    }
                }
                results.add(ToolExecutionResultMessage.from(req, output));
            }
            history.addAll(results);
        }
        return shutdownDuringWork;
    }

    /**
     * Prepend a {@code <identity>...</identity>} message if the
     * history is suspiciously short. This is the s17 fix for the
     * "autoCompact forgets who I am" problem.
     */
    private void reinjectIdentityIfNeeded(List<ChatMessage> history, String role) {
        if (history.size() > IDENTITY_REINJECT_THRESHOLD) return;
        String identity = "<identity>You are '" + name + "', role: " + role
                + ". Continue your work.</identity>";
        history.add(0, UserMessage.from(identity));
    }

    // ----- helpers ------------------------------------------------------

    private void finish(String summary) {
        bus.send(name, "lead", summary, Message.TYPE_RESULT);
        registry.unregister(name);
    }

    private static List<ChatMessage> concat(SystemMessage system, List<ChatMessage> history) {
        List<ChatMessage> all = new ArrayList<>(history.size() + 1);
        all.add(system);
        all.addAll(history);
        return all;
    }

    private static String extractText(AiMessage msg) {
        String text = msg.text();
        if (text == null) return "Done.";
        if (text.length() > SUMMARY_MAX_CHARS) {
            return text.substring(0, SUMMARY_MAX_CHARS);
        }
        return text;
    }

    private static Map<String, Object> parseArguments(String json) {
        if (json == null || json.isBlank()) return Collections.emptyMap();
        try {
            return MAPPER.readValue(json, ARGS_TYPE);
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot parse tool arguments: " + json, e);
        }
    }

    private static String asString(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return v == null ? null : v.toString();
    }
}
