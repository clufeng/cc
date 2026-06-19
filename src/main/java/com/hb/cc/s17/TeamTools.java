package com.hb.cc.s17;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Three team-related tools for the Lead agent:
 * <ul>
 *   <li>{@code spawn_teammate} -- start a teammate in a daemon thread.</li>
 *   <li>{@code send_message} -- append a message to a teammate's mailbox.</li>
 *   <li>{@code check_inbox} -- read the Lead's own inbox.</li>
 * </ul>
 *
 * <p>Mirrors the Python teaching example's three Lead-only tools
 * (added in s15). The {@code spawn_teammate} handler is the only
 * one that actually starts a thread; the other two are simple
 * mailbox operations.
 *
 * <p>Concurrency: the {@code spawn_teammate} handler synchronizes
 * a check-then-act on the registry's {@link TeammateRegistry#isActive}
 * so two concurrent spawns of the same name can't both pass the
 * check and end up with two threads.
 */
public final class TeamTools {

    public static final String SPAWN = "spawn_teammate";
    public static final String SEND = "send_message";
    public static final String CHECK = "check_inbox";

    /** How many lines of the inbox dump to show in {@code check_inbox}. */
    public static final int INBOX_PREVIEW_CHARS = 200;

    private TeamTools() {}

    // ═══════════════════════════════════════════════════════════
    //  Tool specifications
    // ═══════════════════════════════════════════════════════════

    public static List<ToolSpecification> specifications() {
        ToolSpecification spawn = ToolSpecification.builder()
                .name(SPAWN)
                .description("Spawn a teammate agent in a background thread. "
                        + "The teammate has a simplified tool set "
                        + "(bash, read_file, write_file, send_message, submit_plan) "
                        + "and idles (sleep-polls its inbox) after each model turn. "
                        + "When the teammate shuts down, it sends a final summary "
                        + "to the Lead's inbox.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("name", "Unique teammate name (used as mailbox id)")
                        .addStringProperty("role", "Short role description (e.g. 'backend dev')")
                        .addStringProperty("prompt", "Initial task message for the teammate")
                        .required("name", "role", "prompt")
                        .build())
                .build();

        ToolSpecification send = ToolSpecification.builder()
                .name(SEND)
                .description("Send a message to another agent's mailbox. "
                        + "Use this to coordinate with teammates between turns.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("to", "Recipient agent name (use 'lead' for the Lead)")
                        .addStringProperty("content", "Message text")
                        .required("to", "content")
                        .build())
                .build();

        ToolSpecification check = ToolSpecification.builder()
                .name(CHECK)
                .description("Read the Lead's inbox for messages from teammates. "
                        + "Returns a formatted list of all unread messages; "
                        + "inbox is cleared after reading.")
                .parameters(JsonObjectSchema.builder().build())
                .build();

        return List.of(spawn, send, check);
    }

    // ═══════════════════════════════════════════════════════════
    //  Dispatch map
    // ═══════════════════════════════════════════════════════════

    /**
     * Build the 3-team-tool handler map. The handlers are bound to
     * the given model, workdir, bus, registry, and lead name. The
     * {@code spawn_teammate} handler creates a {@link TeammateRunner}
     * with the same model and workdir, so the teammate uses the
     * same Anthropic configuration as the Lead.
     */
    public static Map<String, ToolHandler> handlers(
            StreamingChatModel model,
            Path workdir,
            MessageBus bus,
            TeammateRegistry registry,
            String leadName) {

        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put(SPAWN, args -> {
            String name = asString(args, "name");
            String role = asString(args, "role");
            String prompt = asString(args, "prompt");
            if (name == null || name.isBlank()) {
                return "Error: 'name' is required";
            }
            if (role == null || role.isBlank()) {
                return "Error: 'role' is required";
            }
            if (prompt == null || prompt.isBlank()) {
                return "Error: 'prompt' is required";
            }
            // Synchronize check-then-act on the registry object so
            // two concurrent spawns of the same name can't both pass.
            synchronized (registry) {
                if (registry.isActive(name)) {
                    return "Error: Teammate '" + name + "' already exists";
                }
                // Reserve the name with a placeholder thread; the
                // actual Thread starts below and the registry
                // already has the entry. If start fails, we clean up.
                Thread thread = new Thread(() -> {}, "teammate-" + name);
                thread.setDaemon(true);
                registry.register(name, thread);

                try {
                    // Build the runner that does the real work.
                    // The runner calls registry.unregister(name)
                    // when done, so the placeholder Thread is
                    // replaced by the actually-running thread via
                    // the constructor's register call.
                    TeammateRunner runner = new TeammateRunner(
                            model, workdir, bus, registry, name);
                    // Replace the placeholder thread with the real
                    // thread that runs the runner.
                    Thread realThread = new Thread(
                            () -> runner.run(role, prompt),
                            "teammate-" + name);
                    realThread.setDaemon(true);
                    registry.register(name, realThread);
                    realThread.start();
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
            if (to == null || to.isBlank()) {
                return "Error: 'to' is required";
            }
            if (content == null) content = "";
            bus.send(leadName, to, content);
            return "Sent to " + to;
        });

        map.put(CHECK, args -> {
            List<Message> inbox = bus.readInbox(leadName);
            if (inbox.isEmpty()) return "(inbox empty)";
            StringBuilder sb = new StringBuilder();
            for (Message m : inbox) {
                String preview = m.content();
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

    // ----- argument coercion helper ---------------------------------------

    private static String asString(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return v == null ? null : v.toString();
    }
}
