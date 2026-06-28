package com.hb.cc.springai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Five task-system tools: create_task, list_tasks, get_task,
 * claim_task, complete_task.
 */
public final class TaskTools {

    public static final String CREATE = "create_task";
    public static final String LIST = "list_tasks";
    public static final String GET = "get_task";
    public static final String CLAIM = "claim_task";
    public static final String COMPLETE = "complete_task";
    public static final String BIND = "bind_task_to_worktree";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private TaskTools() {}

    public static List<org.springframework.ai.tool.definition.ToolDefinition> specifications() {
        List<org.springframework.ai.tool.definition.ToolDefinition> out = new ArrayList<>();
        out.add(Tools.spec(CREATE,
                "Create a new task with optional blockedBy dependencies.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "subject", Map.of("type", "string", "description", "Short title of the task"),
                                "description", Map.of("type", "string", "description", "Detailed description"),
                                "blockedBy", Map.of("type", "array",
                                        "items", Map.of("type", "string"))),
                        "required", List.of("subject"))));
        out.add(Tools.spec(LIST,
                "List all tasks with status, owner, and dependencies.",
                Map.of("type", "object", "properties", Map.of())));
        out.add(Tools.spec(GET,
                "Get full details of a specific task by ID.",
                Map.of("type", "object",
                        "properties", Map.of("task_id", Map.of("type", "string", "description", "The task ID to look up")),
                        "required", List.of("task_id"))));
        out.add(Tools.spec(CLAIM,
                "Claim a pending task.",
                Map.of("type", "object",
                        "properties", Map.of("task_id", Map.of("type", "string")),
                        "required", List.of("task_id"))));
        out.add(Tools.spec(COMPLETE,
                "Complete an in-progress task.",
                Map.of("type", "object",
                        "properties", Map.of("task_id", Map.of("type", "string")),
                        "required", List.of("task_id"))));
        out.add(Tools.spec(BIND,
                "Bind a task to a worktree.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "task_id", Map.of("type", "string"),
                                "worktree", Map.of("type", "string")),
                        "required", List.of("task_id", "worktree"))));
        return out;
    }

    public static Map<String, ToolHandler> handlers(TaskStore store) {
        Map<String, ToolHandler> map = new LinkedHashMap<>();
        map.put(CREATE, args -> runCreate(store, args));
        map.put(LIST, args -> runList(store));
        map.put(GET, args -> runGet(store, asString(args, "task_id")));
        map.put(CLAIM, args -> runClaim(store, asString(args, "task_id")));
        map.put(COMPLETE, args -> runComplete(store, asString(args, "task_id")));
        map.put(BIND, args -> runBind(store, asString(args, "task_id"), asString(args, "worktree")));
        return map;
    }

    public static String runListForTeammate(TaskStore store) {
        return runList(store);
    }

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
            if (tasks.isEmpty()) return "No tasks. Use create_task to add some.";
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
                        .append(" [").append(t.status().name().toLowerCase()).append(']');
                if (t.owner() != null) {
                    line.append(" [").append(t.owner()).append(']');
                }
                if (!t.blockedBy().isEmpty()) {
                    line.append(" (blockedBy: ").append(String.join(", ", t.blockedBy())).append(')');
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
        if (taskId == null || taskId.isBlank()) return "Error: task_id is required";
        try {
            Task task = store.load(taskId);
            return MAPPER.writeValueAsString(task);
        } catch (IOException e) {
            return "Error: Task " + taskId + " not found";
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runClaim(TaskStore store, String taskId) {
        if (taskId == null || taskId.isBlank()) return "Error: task_id is required";
        try {
            return store.claim(taskId, "agent");
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runComplete(TaskStore store, String taskId) {
        if (taskId == null || taskId.isBlank()) return "Error: task_id is required";
        try {
            return store.complete(taskId);
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runBind(TaskStore store, String taskId, String worktree) {
        if (taskId == null || taskId.isBlank()) return "Error: task_id is required";
        if (worktree == null || worktree.isBlank()) return "Error: worktree is required";
        try {
            store.bindTaskToWorktree(taskId, worktree);
            return "Bound task " + taskId + " to worktree " + worktree;
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> asStringList(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return List.of();
        if (v instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object item : list) out.add(item == null ? null : item.toString());
            return out;
        }
        return List.of();
    }

    private static String asString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? null : v.toString();
    }
}
