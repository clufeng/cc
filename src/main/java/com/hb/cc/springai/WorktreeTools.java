package com.hb.cc.springai;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Three Lead-only worktree tools:
 * create_worktree, remove_worktree, keep_worktree, list_worktrees.
 */
public final class WorktreeTools {

    public static final String CREATE = "create_worktree";
    public static final String REMOVE = "remove_worktree";
    public static final String KEEP = "keep_worktree";
    public static final String LIST = "list_worktrees";

    private WorktreeTools() {}

    public static List<org.springframework.ai.tool.definition.ToolDefinition> specifications() {
        return List.of(
                Tools.spec(CREATE,
                        "Create an isolated git worktree with its own branch (wt/<name>). "
                                + "Optionally bind to a task.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "name", Map.of("type", "string",
                                                "description", "Worktree name (slug: [A-Za-z0-9._-]{1,64})"),
                                        "task_id", Map.of("type", "string",
                                                "description", "Optional task ID to bind the worktree to")),
                                "required", List.of("name"))),
                Tools.spec(REMOVE,
                        "Remove a worktree. Refuses if it has uncommitted changes "
                                + "unless discard_changes=true.",
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "name", Map.of("type", "string"),
                                        "discard_changes", Map.of("type", "boolean",
                                                "description", "Force removal even with uncommitted changes")),
                                "required", List.of("name"))),
                Tools.spec(KEEP,
                        "Keep a worktree for manual review.",
                        Map.of("type", "object",
                                "properties", Map.of("name", Map.of("type", "string")),
                                "required", List.of("name"))),
                Tools.spec(LIST,
                        "List all worktrees.",
                        Map.of("type", "object", "properties", Map.of())));
    }

    public static Map<String, ToolHandler> handlers(WorktreeRegistry registry, TaskStore store) {
        Map<String, ToolHandler> map = new LinkedHashMap<>();
        map.put(CREATE, args -> runCreate(registry, store, args));
        map.put(REMOVE, args -> runRemove(registry, args));
        map.put(KEEP, args -> runKeep(registry, args));
        map.put(LIST, args -> runList(registry));
        return map;
    }

    private static String runCreate(WorktreeRegistry registry, TaskStore store,
                                  Map<String, Object> args) {
        try {
            String name = asString(args, "name");
            String taskId = asString(args, "task_id");
            return registry.create(name, taskId);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runRemove(WorktreeRegistry registry, Map<String, Object> args) {
        try {
            String name = asString(args, "name");
            boolean discard = Boolean.TRUE.equals(args.get("discard_changes"));
            return registry.remove(name, discard);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runKeep(WorktreeRegistry registry, Map<String, Object> args) {
        try {
            String name = asString(args, "name");
            return registry.keep(name);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runList(WorktreeRegistry registry) {
        try {
            List<String> names = registry.list();
            if (names.isEmpty()) return "No worktrees.";
            StringBuilder sb = new StringBuilder();
            for (String n : names) sb.append("  " + n + "\n");
            return sb.toString().stripTrailing();
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String asString(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return v == null ? null : v.toString();
    }
}
