package com.hb.cc.s15;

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
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs one teammate in the calling thread. The teammate has a
 * stripped-down tool set (4 tools: bash, read_file, write_file,
 * send_message), a fresh message history, and a small round limit
 * (default 10). When the loop exits -- either because the model
 * returned STOP or because the round limit was hit -- the runner
 * sends a final summary to the Lead via the {@link MessageBus} and
 * unregisters from the {@link TeammateRegistry}.
 *
 * <p>This class is the Java port of the Python teaching example's
 * {@code spawn_teammate_thread} inner function. The Python uses a
 * daemon thread; the Java port is invoked synchronously by
 * {@link TeamTools#spawn_teammate} which DOES wrap it in a
 * {@code Thread} so the Lead doesn't block on the teammate.
 *
 * <p>Per the Python: "教学版限 10 轮: 防止队友无限循环. Real CC uses
 * an idle loop: 跑完一轮后发 idle_notification, 等 inbox 消息, 收到后
 * 继续, 直到 shutdown_request 才退出." The teaching cap of 10
 * rounds is enforced by {@link #maxRounds}.
 *
 * <p>Public API:
 * <ul>
 *   <li>{@link #run(String, String)} -- runs the loop, returns the
 *       final summary text, sends it to Lead, unregisters.</li>
 * </ul>
 */
public final class TeammateRunner {

    /** Default round limit per teammate, matching the Python teaching example. */
    public static final int DEFAULT_MAX_ROUNDS = 10;

    /** Cap on the last-assistant text returned as a summary. */
    public static final int SUMMARY_MAX_CHARS = 500;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> ARGS_TYPE = new TypeReference<>() {};

    private final StreamingChatModel model;
    private final Path workdir;
    private final MessageBus bus;
    private final TeammateRegistry registry;
    private final String name;
    private final int maxRounds;

    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name) {
        this(model, workdir, bus, registry, name, DEFAULT_MAX_ROUNDS);
    }

    public TeammateRunner(StreamingChatModel model,
                          Path workdir,
                          MessageBus bus,
                          TeammateRegistry registry,
                          String name,
                          int maxRounds) {
        this.model = model;
        this.workdir = workdir;
        this.bus = bus;
        this.registry = registry;
        this.name = name;
        this.maxRounds = maxRounds;
    }

    /**
     * Build the 4-tool spec list (bash, read_file, write_file,
     * send_message). Exposed for testing.
     */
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
                        .addProperty("path", new JsonStringSchema())
                        .addStringProperty("limit", "Optional cap on the number of lines returned")
                        .required("path")
                        .build())
                .build();

        ToolSpecification writeFile = ToolSpecification.builder()
                .name("write_file")
                .description("Write content to a file.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path")
                        .addStringProperty("content")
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

        return List.of(bash, readFile, writeFile, sendMessage);
    }

    /**
     * Build the 4-tool handler map (bash, read_file, write_file,
     * send_message). The send_message handler captures
     * {@link #name} so the {@code from} field is the teammate.
     * Exposed for testing.
     */
    public Map<String, ToolHandler> subHandlers() {
        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put("bash", args ->
                Tools.runBash(workdir, asString(args, "command")));

        map.put("read_file", args -> {
            // Accept limit as Integer or String (langchain4j sometimes
            // returns String for integer params)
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

        return map;
    }

    /**
     * Run the sub-agent loop. Sends a final summary to Lead via
     * the {@link MessageBus} when done. Unregisters from the
     * {@link TeammateRegistry}. Returns the final summary text.
     */
    public String run(String role, String prompt) {
        String systemText = "You are '" + name + "', a " + role + ". "
                + "Use tools to complete tasks. "
                + "Send results via send_message to 'lead'.";
        SystemMessage system = SystemMessage.from(systemText);

        List<ChatMessage> history = new ArrayList<>();
        history.add(UserMessage.from(prompt));

        List<ToolSpecification> subSpecs = subSpecifications();
        Map<String, ToolHandler> subHandlers = subHandlers();

        for (int round = 0; round < maxRounds; round++) {
            // Check inbox before each round -- the Lead may have sent
            // us new instructions
            List<Message> inbox = bus.readInbox(name);
            if (!inbox.isEmpty()) {
                history.add(UserMessage.from(
                        "<inbox>" + MAPPER.valueToTree(inbox).toString() + "</inbox>"));
            }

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
                String summary = "Error: " + t.getClass().getSimpleName()
                        + ": " + t.getMessage();
                finish(summary);
                return summary;
            }

            AiMessage aiMessage = response.aiMessage();
            FinishReason finish = response.metadata().finishReason();
            history.add(aiMessage);

            if (finish != FinishReason.TOOL_EXECUTION) {
                // Model is done -- return the last text as summary
                String summary = extractText(aiMessage);
                finish(summary);
                return summary;
            }

            // Tool dispatch
            List<ToolExecutionRequest> requests = aiMessage.toolExecutionRequests();
            if (requests == null || requests.isEmpty()) {
                // TOOL_EXECUTION with no requests -- treat as done
                String summary = extractText(aiMessage);
                finish(summary);
                return summary;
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
            // ToolExecutionResultMessage is a ChatMessage, so addAll works
            history.addAll(results);
        }

        // Round cap hit -- return a stub summary
        String summary = "Reached max rounds (" + maxRounds + ")";
        finish(summary);
        return summary;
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
