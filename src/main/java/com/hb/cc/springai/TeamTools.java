package com.hb.cc.springai;

import org.springframework.ai.chat.model.ChatModel;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Three team-related Lead tools: spawn_teammate,
 * send_message, check_inbox.
 */
public final class TeamTools {

    public static final String SPAWN = "spawn_teammate";
    public static final String SEND = "send_message";
    public static final String CHECK = "check_inbox";
    public static final int INBOX_PREVIEW_CHARS = 200;

    private TeamTools() {}

    public static List<org.springframework.ai.tool.definition.ToolDefinition> specifications() {
        return List.of(
                Tools.spec(SPAWN,
                        "Spawn a teammate agent in a background thread.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "name", Map.of("type", "string"),
                                        "role", Map.of("type", "string"),
                                        "prompt", Map.of("type", "string")),
                                "required", List.of("name", "role", "prompt"))),
                Tools.spec(SEND,
                        "Send a message to another agent's mailbox.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "to", Map.of("type", "string"),
                                        "content", Map.of("type", "string")),
                                "required", List.of("to", "content"))),
                Tools.spec(CHECK,
                        "Read the Lead's inbox for messages from teammates.",
                        Map.of("type", "object", "properties", Map.of())));
    }

    public static Map<String, ToolHandler> handlers(
            ChatModel model,
            Path workdir,
            MessageBus bus,
            TeammateRegistry registry,
            String leadName) {

        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put(SPAWN, args -> {
            String name = asString(args, "name");
            String role = asString(args, "role");
            String prompt = asString(args, "prompt");
            if (name == null || name.isBlank()) return "Error: 'name' is required";
            if (role == null || role.isBlank()) return "Error: 'role' is required";
            if (prompt == null || prompt.isBlank()) return "Error: 'prompt' is required";
            synchronized (registry) {
                if (registry.isActive(name)) {
                    return "Error: Teammate '" + name + "' already exists";
                }
                Thread placeholder = new Thread(() -> {}, "teammate-" + name);
                placeholder.setDaemon(true);
                registry.register(name, placeholder);
                try {
                    TeammateRunner runner = new TeammateRunner(
                            model, workdir, bus, registry, name);
                    Thread real = new Thread(
                            () -> runner.run(role, prompt),
                            "teammate-" + name);
                    real.setDaemon(true);
                    registry.register(name, real);
                    real.start();
                } catch (Throwable t) {
                    registry.unregister(name);
                    return "Error: failed to spawn teammate: " + t.getMessage();
                }
            }
            return "Teammate '" + name + "' spawned as " + role;
        });

        map.put(SEND, args -> {
            String to = asString(args, "to");
            String content = asString(args, "content");
            if (to == null || to.isBlank()) return "Error: 'to' is required";
            if (content == null) content = "";
            bus.send(leadName, to, content);
            return "Sent to " + to;
        });

        map.put(CHECK, args -> {
            List<Message> inbox = bus.readInbox(leadName);
            if (inbox.isEmpty()) return "(inbox empty)";
            StringBuilder sb = new StringBuilder();
            for (Message m : inbox) {
                String preview = m.content() == null ? "" : m.content();
                if (preview.length() > INBOX_PREVIEW_CHARS) {
                    preview = preview.substring(0, INBOX_PREVIEW_CHARS) + "...";
                }
                sb.append("  [").append(m.from()).append("] ")
                        .append(preview).append("\n");
            }
            return sb.toString().stripTrailing();
        });

        return map;
    }

    private static String asString(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return v == null ? null : v.toString();
    }
}
