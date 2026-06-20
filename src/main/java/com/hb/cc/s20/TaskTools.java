package com.hb.cc.s20;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Five task-system tools: {@code create_task}, {@code list_tasks},
 * {@code get_task}, {@code claim_task}, {@code complete_task}.
 *
 * <p>Mirrors the Python teaching example's tool list:
 * <pre>
 * TOOL_HANDLERS = {
 *     "create_task": run_create_task,
 *     "list_tasks": run_list_tasks,
 *     "get_task": run_get_task,
 *     "claim_task": run_claim_task,
 *     "complete_task": run_complete_task,
 * }
 * </pre>
 *
 * <p>Each tool handler delegates to {@link TaskStore} for the actual
 * persistence / state-machine work. The handler's job is just argument
 * coercion and user-facing message formatting.
 */
public final class TaskTools {

    public static final String CREATE = "create_task";
    public static final String LIST = "list_tasks";
    public static final String GET = "get_task";
    public static final String CLAIM = "claim_task";
    public static final String COMPLETE = "complete_task";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private TaskTools() {}

    // ═══════════════════════════════════════════════════════════
    //  Tool specifications
    // ═══════════════════════════════════════════════════════════

    public static List<ToolSpecification> specifications() {
        ToolSpecification create = ToolSpecification.builder()
                .name(CREATE)
                .description("Create a new task with optional blockedBy dependencies.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("subject", "Short title of the task")
                        .addStringProperty("description", "Detailed description of the task")
                        .addProperty("blockedBy", JsonArraySchema.builder()
                                .description("List of task IDs that must be completed first")
                                .items(new JsonStringSchema())
                                .build())
                        .required("subject")
                        .build())
                .build();

        ToolSpecification list = ToolSpecification.builder()
                .name(LIST)
                .description("List all tasks with status, owner, and dependencies.")
                .parameters(JsonObjectSchema.builder()
                        .build())
                .build();

        ToolSpecification get = ToolSpecification.builder()
                .name(GET)
                .description("Get full details of a specific task by ID.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("task_id", "The task ID to look up")
                        .required("task_id")
                        .build())
                .build();

        ToolSpecification claim = ToolSpecification.builder()
                .name(CLAIM)
                .description("Claim a pending task. Sets owner, changes status to in_progress.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("task_id", "The task ID to claim")
                        .required("task_id")
                        .build())
                .build();

        ToolSpecification complete = ToolSpecification.builder()
                .name(COMPLETE)
                .description("Complete an in-progress task. Reports unblocked downstream tasks.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("task_id", "The task ID to mark complete")
                        .required("task_id")
                        .build())
                .build();

        return List.of(create, list, get, claim, complete);
    }

    // ═══════════════════════════════════════════════════════════
    //  Dispatch map
    // ═══════════════════════════════════════════════════════════

    public static Map<String, ToolHandler> handlers(TaskStore store) {
        Map<String, ToolHandler> map = new LinkedHashMap<>();
        map.put(CREATE, args -> runCreate(store, args));
        map.put(LIST, args -> runList(store));
        map.put(GET, args -> runGet(store, asString(args, "task_id")));
        map.put(CLAIM, args -> runClaim(store, asString(args, "task_id")));
        map.put(COMPLETE, args -> runComplete(store, asString(args, "task_id")));
        return map;
    }

    /**
     * s17: teammate-facing list_tasks handler. Delegates to the same
     * formatting as the Lead's {@code list_tasks} tool. Exposed as a
     * static so {@link TeammateRunner#subHandlers()} can wire it
     * without re-implementing the formatting.
     */
    public static String runListForTeammate(TaskStore store) {
        return runList(store);
    }

    // ═══════════════════════════════════════════════════════════
    //  Handlers
    // ═══════════════════════════════════════════════════════════

    private static String runCreate(TaskStore store, Map<String, Object> args) {
        try {
            String subject = asString(args, "subject");
            String description = asString(args, "description");
            if (description == null) description = "";
            List<String> blockedBy = asStringList(args, "blockedBy");
            Task task = store.create(subject, description, blockedBy);
            StringBuilder msg = new StringBuilder();
            msg.append("Created ").append(task.id()).append(": ").append(task.subject());
            if (!task.blockedBy().isEmpty()) {
                msg.append(" (blockedBy: ").append(String.join(", ", task.blockedBy())).append(")");
            }
            return msg.toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runList(TaskStore store) {
        try {
            List<Task> tasks = store.list();
            if (tasks.isEmpty()) {
                return "No tasks. Use create_task to add some.";
            }
            StringBuilder out = new StringBuilder();
            for (Task t : tasks) {
                char icon = switch (t.status()) {
                    case PENDING -> '○';
                    case IN_PROGRESS -> '●';
                    case COMPLETED -> '✓';
                };
                StringBuilder line = new StringBuilder();
                line.append("  ").append(icon).append(' ')
                        .append(t.id()).append(": ").append(t.subject())
                        .append(" [").append(lower(t.status())).append("]");
                if (t.owner() != null) {
                    line.append(" [").append(t.owner()).append("]");
                }
                if (!t.blockedBy().isEmpty()) {
                    line.append(" (blockedBy: ").append(String.join(", ", t.blockedBy())).append(")");
                }
                if (out.length() > 0) out.append('\n');
                out.append(line);
            }
            return out.toString();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runGet(TaskStore store, String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return "Error: task_id is required";
        }
        try {
            Task task = store.load(taskId);
            try {
                return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(task);
            } catch (JsonProcessingException jpe) {
                return "Error: " + jpe.getMessage();
            }
        } catch (IOException e) {
            return "Error: Task " + taskId + " not found";
        }
    }

    private static String runClaim(TaskStore store, String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return "Error: task_id is required";
        }
        try {
            return store.claim(taskId, "agent");
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runComplete(TaskStore store, String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return "Error: task_id is required";
        }
        try {
            return store.complete(taskId);
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    // ----- argument coercion helpers --------------------------------------

    @SuppressWarnings("unchecked")
    private static List<String> asStringList(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return List.of();
        if (v instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(item == null ? null : item.toString());
            }
            return out;
        }
        return List.of();
    }

    private static String asString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? null : v.toString();
    }

    private static String lower(Task.Status status) {
        return status.name().toLowerCase();
    }
}
