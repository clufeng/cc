package com.hb.cc.springai;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs one teammate in a daemon thread.
 *
 * <p>WORK phase: up to 10 rounds of model calls. IDLE phase: poll for new messages.
 * SHUTDOWN phase: send result to lead and unregister.
 *
 * <p>Uses Spring AI ChatModel (non-streaming), springai ToolCallback/ToolDefinition,
 * springai ToolHandler dispatch map.
 */
public final class TeammateRunner {

    public static final int SUMMARY_MAX_CHARS = 500;
    public static final int MAX_WORK_ROUNDS = 10;
    public static final int IDENTITY_REINJECT_THRESHOLD = 3;

    private final ChatModel model;
    private final Path workdir;
    private final MessageBus bus;
    private final TeammateRegistry registry;
    private final String name;
    private final ProtocolRegistry protocolRegistry;
    private final TaskStore taskStore;
    private final int idlePollSeconds;
    private final String[] wtCtx = new String[]{null};

    public TeammateRunner(ChatModel model, Path workdir,
                          MessageBus bus, TeammateRegistry registry,
                          String name) {
        this(model, workdir, bus, registry, name,
                new ProtocolRegistry(), 1, createTaskStore(workdir));
    }

    public TeammateRunner(ChatModel model, Path workdir,
                          MessageBus bus, TeammateRegistry registry,
                          String name, ProtocolRegistry protocolRegistry) {
        this(model, workdir, bus, registry, name, protocolRegistry,
                1, createTaskStore(workdir));
    }

    public TeammateRunner(ChatModel model, Path workdir,
                          MessageBus bus, TeammateRegistry registry,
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

    private static TaskStore createTaskStore(Path workdir) {
        try {
            return new TaskStore(workdir);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create TaskStore: " + workdir, e);
        }
    }

    // ── Sub-tool specs ────────────────────────────────────────────────

    public List<ToolDefinition> subSpecifications() {
        List<ToolDefinition> out = new ArrayList<>();
        out.add(Tools.spec("bash", "Run a shell command.", bashSpec()));
        out.add(Tools.spec("read_file", "Read file contents.", readFileSpec()));
        out.add(Tools.spec("write_file", "Write content to a file.", writeFileSpec()));
        out.add(Tools.spec("send_message", "Send a message to another agent.", sendMessageSpec()));
        out.add(Tools.spec("submit_plan", "Submit a plan for Lead approval.", submitPlanSpec()));
        out.add(Tools.spec("list_tasks", "List all tasks.", listTasksSpec()));
        out.add(Tools.spec("claim_task", "Claim a pending task.", claimTaskSpec()));
        out.add(Tools.spec("complete_task", "Mark a task as completed.", completeTaskSpec()));
        return out;
    }

    private static Map<String, Object> bashSpec() {
        return Map.of("type", "object",
                "properties", Map.of("command", Map.of("type", "string")),
                "required", List.of("command"));
    }

    private static Map<String, Object> readFileSpec() {
        return Map.of("type", "object",
                "properties", Map.of(
                        "path", Map.of("type", "string"),
                        "limit", Map.of("type", "integer")),
                "required", List.of("path"));
    }

    private static Map<String, Object> writeFileSpec() {
        return Map.of("type", "object",
                "properties", Map.of(
                        "path", Map.of("type", "string"),
                        "content", Map.of("type", "string")),
                "required", List.of("path", "content"));
    }

    private static Map<String, Object> sendMessageSpec() {
        return Map.of("type", "object",
                "properties", Map.of(
                        "to", Map.of("type", "string"),
                        "content", Map.of("type", "string")),
                "required", List.of("to", "content"));
    }

    private static Map<String, Object> submitPlanSpec() {
        return Map.of("type", "object",
                "properties", Map.of("plan", Map.of("type", "string")),
                "required", List.of("plan"));
    }

    private static Map<String, Object> listTasksSpec() {
        return Map.of("type", "object", "properties", Map.of());
    }

    private static Map<String, Object> claimTaskSpec() {
        return Map.of("type", "object",
                "properties", Map.of("task_id", Map.of("type", "string")),
                "required", List.of("task_id"));
    }

    private static Map<String, Object> completeTaskSpec() {
        return Map.of("type", "object",
                "properties", Map.of("task_id", Map.of("type", "string")),
                "required", List.of("task_id"));
    }

    public Map<String, ToolHandler> subHandlers() {
        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put("bash", args ->
                Tools.runBash(workdir, currentCwd(), asString(args, "command")));

        map.put("read_file", args -> {
            Integer limit = asInteger(args, "limit");
            return Tools.runRead(workdir, currentCwd(), asString(args, "path"), limit);
        });

        map.put("write_file", args ->
                Tools.runWrite(workdir, currentCwd(), asString(args, "path"), asString(args, "content")));

        map.put("send_message", args -> {
            String to = asString(args, "to");
            String content = asString(args, "content");
            if (to == null || to.isBlank()) return "Error: 'to' is required";
            bus.send(name, to, content);
            return "Sent to " + to;
        });

        map.put("submit_plan", args -> {
            String plan = asString(args, "plan");
            if (plan == null || plan.isBlank()) return "Error: 'plan' is required";
            String reqId = ProtocolTools.teammateSubmitPlan(
                    protocolRegistry, bus, name, plan);
            return "Plan submitted (" + reqId + "). Waiting for approval...";
        });

        map.put("list_tasks", args -> TaskTools.runListForTeammate(taskStore));

        map.put("claim_task", args -> {
            String taskId = asString(args, "task_id");
            if (taskId == null || taskId.isBlank()) return "Error: 'task_id' is required";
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

        map.put("complete_task", args -> {
            String taskId = asString(args, "task_id");
            if (taskId == null || taskId.isBlank()) return "Error: 'task_id' is required";
            try {
                String result = taskStore.complete(taskId);
                try { taskStore.clearWorktree(taskId); } catch (Exception ignored) {}
                wtCtx[0] = null;
                return result;
            } catch (Exception e) {
                return "Error: " + e.getMessage();
            }
        });

        return map;
    }

    private Path currentCwd() {
        return wtCtx[0] == null ? workdir : java.nio.file.Paths.get(wtCtx[0]);
    }

    // ── Main loop ────────────────────────────────────────────────

    public String run(String role, String prompt) {
        String systemText = "You are '" + name + "', a " + role + ". "
                + "Use tools to complete tasks. "
                + "Send results via send_message to 'lead'. "
                + "Use list_tasks to read the board, claim_task to take work, "
                + "complete_task when done. "
                + "Use submit_plan when you have a plan to propose.";
        SystemMessage system = new SystemMessage(systemText);

        List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>();
        history.add(UserMessage.builder().text(prompt).build());

        List<ToolDefinition> subSpecs = subSpecifications();
        Map<String, ToolHandler> handlers = subHandlers();

        String[] lastSummary = {"Done."};
        boolean exit = false;

        try {
            while (!exit) {
                reinjectIdentityIfNeeded(history, role);
                boolean shutdown = runWorkPhase(system, history, subSpecs, handlers, lastSummary);
                if (shutdown) break;
                String idle = AutonomousAgent.idlePoll(
                        name, history, bus, taskStore, idlePollSeconds);
                if ("work".equals(idle)) continue;
                break;
            }
        } finally {
            finish(lastSummary[0]);
        }
        return lastSummary[0];
    }

    private boolean runWorkPhase(SystemMessage system,
                                List<org.springframework.ai.chat.messages.Message> history,
                                List<ToolDefinition> subSpecs,
                                Map<String, ToolHandler> handlers,
                                String[] lastSummary) {
        for (int round = 0; round < MAX_WORK_ROUNDS; round++) {
            List<Message> inbox = bus.readInbox(name);
            List<Message> nonProtocol = new ArrayList<>();

            for (Message m : inbox) {
                if (Message.TYPE_SHUTDOWN_REQUEST.equals(m.type())) {
                    String reqId = extractRequestId(m);
                    Map<String, Object> respMeta = reqId.isEmpty()
                            ? Collections.emptyMap()
                            : Map.of("request_id", reqId, "approve", true);
                    bus.send(name, "lead", "Shutting down gracefully.",
                            Message.TYPE_SHUTDOWN_RESPONSE, respMeta);
                    System.out.println("[protocol] " + name
                            + " approved shutdown (" + reqId + ")");
                    return true;
                }
                if (Message.TYPE_PLAN_RESPONSE.equals(m.type())) {
                    Boolean approve = Boolean.TRUE.equals(m.metadata() == null ? null
                            : (Boolean) m.metadata().get("approve"));
                    String label = Boolean.TRUE.equals(approve)
                            ? "[Plan approved] Proceed with the task."
                            : "[Plan rejected] Feedback: " + m.content();
                    history.add(UserMessage.builder().text(label).build());
                } else {
                    nonProtocol.add(m);
                }
            }

            if (!inbox.isEmpty() && !nonProtocol.isEmpty()) {
                history.add(UserMessage.builder()
                        .text("<inbox>" + nonProtocol + "</inbox>").build());
            }

            List<ToolCallback> callbacks = buildCallbacks(subSpecs, handlers);
            ToolCallingChatOptions opts = ToolCallingChatOptions.builder()
                            .toolCallbacks(callbacks)
                            .build();
            ChatResponse resp;
            try {
                resp = model.call(new Prompt(history, opts));
            } catch (Exception e) {
                lastSummary[0] = "Error: " + e.getClass().getSimpleName() + ": " + e.getMessage();
                return false;
            }

            AssistantMessage ai = resp.getResult() != null
                    ? resp.getResult().getOutput()
                    : new AssistantMessage("");
            history.add(ai);

            if (ai.getToolCalls() == null || ai.getToolCalls().isEmpty()) {
                lastSummary[0] = extractText(ai);
                return false;
            }

            for (AssistantMessage.ToolCall call : ai.getToolCalls()) {
                ToolHandler h = handlers.get(call.name());
                String output;
                if (h == null) {
                    output = "Unknown tool: " + call.name();
                } else {
                    try {
                        Map<String, Object> args = parseArgs(call.arguments());
                        output = h.execute(args);
                    } catch (Exception e) {
                        output = "Error: " + e.getMessage();
                    }
                }
                history.add(UserMessage.builder()
                        .text("[tool_result id=" + call.id() + "] " + output).build());
            }
        }
        return false;
    }

    private List<ToolCallback> buildCallbacks(List<ToolDefinition> specs,
                                              Map<String, ToolHandler> handlers) {
        List<ToolCallback> out = new ArrayList<>();
        for (ToolDefinition spec : specs) {
            ToolHandler h = handlers.get(spec.name());
            if (h == null) continue;
            Map<String, Object> schema = parseSchema(spec.inputSchema());
            out.add(Tools.callback(spec.name(), spec.description(), schema, h));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseSchema(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json,
                            new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private void reinjectIdentityIfNeeded(List<org.springframework.ai.chat.messages.Message> history, String role) {
        if (history.size() > IDENTITY_REINJECT_THRESHOLD) return;
        String identity = "<identity>You are '" + name + "', role: " + role
                + ". Continue your work.</identity>";
        history.add(0, UserMessage.builder().text(identity).build());
    }

    private void finish(String summary) {
        bus.send(name, "lead", summary, Message.TYPE_RESULT);
        registry.unregister(name);
    }

    private String extractText(AssistantMessage msg) {
        String t = msg.getText();
        if (t == null || t.isBlank()) return "Done.";
        return t.length() > SUMMARY_MAX_CHARS ? t.substring(0, SUMMARY_MAX_CHARS) : t;
    }

    private Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json,
                            new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String extractRequestId(Message m) {
        if (m.metadata() == null) return "";
        Object reqIdObj = m.metadata().get("request_id");
        return reqIdObj == null ? "" : reqIdObj.toString();
    }

    private String asString(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return v == null ? null : v.toString();
    }

    private Integer asInteger(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(v.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
