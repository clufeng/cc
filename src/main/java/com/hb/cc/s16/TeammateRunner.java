package com.hb.cc.s16;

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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs one teammate in the calling thread.
 *
 * <p>s16's runner uses an <b>idle loop</b>: after the model returns
 * STOP (no more tool calls), the runner does NOT exit. Instead it
 * polls its inbox for new messages, dispatching any it finds:
 * <ul>
 *   <li>{@code shutdown_request} -- send a {@code shutdown_response}
 *       ack and exit the loop.</li>
 *   <li>{@code plan_approval_response} -- inject a
 *       {@code [Plan approved]} or {@code [Plan rejected]} message
 *       into the teammate's history and continue.</li>
 *   <li>Other types -- bundle as a {@code <inbox>...</inbox>} user
 *       message and continue.</li>
 * </ul>
 *
 * <p>The poll cadence is 1 second (matching the Python teaching
 * example). Real CC uses {@code idle_notification} to actively
 * wake teammates on new messages, but the teaching version uses
 * sleep-poll to avoid protocol complexity.
 *
 * <p>Sub-tools (5): {@code bash, read_file, write_file, send_message,
 * submit_plan}. The runner owns its own {@link ProtocolRegistry}
 * instance so the teammate can call {@code submit_plan} and have
 * the request_id registered -- though in real usage the registry
 * lives on the Lead side. For simplicity, the teaching example
 * shares the registry via the {@link #subHandlers()} closure.
 */
public final class TeammateRunner {

    /** Idle-loop poll cadence in seconds, matching the Python teaching example. */
    public static final int IDLE_POLL_SECONDS = 1;

    /** Cap on the last-assistant text returned as a summary. */
    public static final int SUMMARY_MAX_CHARS = 500;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private final StreamingChatModel model;
    private final Path workdir;
    private final MessageBus bus;
    private final TeammateRegistry registry;
    /** s16: shared registry so submit_plan can register a request_id. */
    private final ProtocolRegistry protocolRegistry;
    private final String name;
    /** Idle-poll cadence (overridable for tests). 0 = poll-loop without sleeping. */
    private final int idlePollSeconds;

    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name) {
        this(model, workdir, bus, registry, name, new ProtocolRegistry(),
                IDLE_POLL_SECONDS);
    }

    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name,
                          ProtocolRegistry protocolRegistry) {
        this(model, workdir, bus, registry, name, protocolRegistry,
                IDLE_POLL_SECONDS);
    }

    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name,
                          ProtocolRegistry protocolRegistry,
                          int idlePollSeconds) {
        this.model = model;
        this.workdir = workdir;
        this.bus = bus;
        this.registry = registry;
        this.name = name;
        this.protocolRegistry = protocolRegistry;
        this.idlePollSeconds = idlePollSeconds;
    }

    // ═══════════════════════════════════════════════════════════
    //  Sub-tool specs and handlers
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

        return List.of(bash, readFile, writeFile, sendMessage, submitPlan);
    }

    public Map<String, ToolHandler> subHandlers() {
        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put("bash", args ->
                Tools.runBash(workdir, asString(args, "command")));

        map.put("read_file", args -> {
            Object limitObj = args.get("limit");
            Integer limit = null;
            if (limitObj instanceof Number n) limit = n.intValue();
            else if (limitObj instanceof String s) {
                try { limit = Integer.parseInt(s); } catch (NumberFormatException ignored) {}
            }
            return Tools.runRead(workdir, asString(args, "path"), limit);
        });

        map.put("write_file", args ->
                Tools.runWrite(workdir, asString(args, "path"), asString(args, "content")));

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

        return map;
    }

    // ═══════════════════════════════════════════════════════════
    //  Idle loop
    // ═══════════════════════════════════════════════════════════

    /**
     * Run the sub-agent loop with an idle wait between model turns.
     * Returns the final summary text (last assistant message before
     * shutdown). Sends that summary to Lead via the {@link MessageBus}
     * and unregisters from the {@link TeammateRegistry}.
     */
    public String run(String role, String prompt) {
        String systemText = "You are '" + name + "', a " + role + ". "
                + "Use tools to complete tasks. "
                + "Send results via send_message to 'lead'. "
                + "Use submit_plan when you have a plan to propose.";
        SystemMessage system = SystemMessage.from(systemText);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from(prompt));

        List<ToolSpecification> subSpecs = subSpecifications();
        Map<String, ToolHandler> subHandlers = subHandlers();

        boolean shutdownRequested = false;
        String lastSummary = "Done.";

        try {
            while (!shutdownRequested) {
                // 1) Read inbox BEFORE the next model call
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
                        shutdownRequested = true;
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

                if (shutdownRequested) break;

                if (!nonProtocol.isEmpty()) {
                    try {
                        String json = MAPPER.writeValueAsString(nonProtocol);
                        history.add(UserMessage.from("<inbox>" + json + "</inbox>"));
                    } catch (Exception ignored) {
                        // Best-effort serialization -- fall through
                    }
                }

                // 2) Call the model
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
                    lastSummary = "Error: " + t.getClass().getSimpleName()
                            + ": " + t.getMessage();
                    break;
                }

                AiMessage aiMessage = response.aiMessage();
                FinishReason finish = response.metadata().finishReason();
                history.add(aiMessage);

                if (finish != FinishReason.TOOL_EXECUTION) {
                    // Model is done -- capture text as summary, then
                    // enter idle loop until a new message or shutdown.
                    lastSummary = extractText(aiMessage);
                    if (!idleWaitForInbox()) {
                        // Idle loop exited without new inbox messages
                        // (timeout reached or test mode). Treat as done.
                        break;
                    }
                    // After the idle wait, the next iteration's inbox
                    // read will pick up any new messages (or shutdown).
                    continue;
                }

                // 3) Tool dispatch
                List<ToolExecutionRequest> requests = aiMessage.toolExecutionRequests();
                if (requests == null || requests.isEmpty()) {
                    lastSummary = extractText(aiMessage);
                    continue;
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
        } finally {
            finish(lastSummary);
        }
        return lastSummary;
    }

    /**
     * Sleep-poll the teammate's inbox. Returns true if a new message
     * arrived, false if the idle budget was exhausted (used by tests
     * to exit cleanly when no message is expected). Real production
     * uses a long timeout (effectively forever) since the teammate
     * exits only on shutdown_request.
     */
    private boolean idleWaitForInbox() {
        // Budget = 3 polls. For tests with idlePollSeconds=0 this
        // returns false after one poll cycle; for production
        // idlePollSeconds=1 the budget is 3 seconds (effectively
        // "long enough for any single response"). A teammate that
        // idles for hours would need a larger budget.
        int budget = 3;
        while (budget-- > 0 && !Thread.currentThread().isInterrupted()) {
            // 0 means "busy-poll without sleeping" (used in tests).
            if (idlePollSeconds > 0) {
                try {
                    Thread.sleep(idlePollSeconds * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            // Re-check inbox -- bus.readInbox is destructive, so we
            // can't peek. The dispatch logic at the top of run() handles
            // whatever arrives; here we just break out of the wait so
            // the next iteration can dispatch.
            if (bus.hasMailbox(name)) {
                return true;
            }
        }
        return false;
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