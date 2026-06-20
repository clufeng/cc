package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * s18: three Lead-only worktree tools:
 * <ul>
 *   <li>{@code create_worktree} — make a new git worktree (optionally bound to a task).</li>
 *   <li>{@code remove_worktree} — remove a worktree. Refuses if it has uncommitted changes
 *       unless {@code discard_changes=true}.</li>
 *   <li>{@code keep_worktree} — keep a worktree for manual review (branch preserved).</li>
 * </ul>
 *
 * <p>Mirrors the Python teaching example's
 * {@code run_create_worktree}, {@code run_remove_worktree},
 * {@code run_keep_worktree}.
 *
 * <p>Wiring: {@code WorktreeTools.handlers(registry, store)} returns
 * a map of tool name → handler. The Lead agent loop wires these
 * into its 20-tool list. TaskStore is passed in so
 * {@code create_worktree} can {@code bindTaskToWorktree} the task
 * in a single call.
 */
public final class WorktreeTools {

    public static final String CREATE = "create_worktree";
    public static final String REMOVE = "remove_worktree";
    public static final String KEEP = "keep_worktree";

    private WorktreeTools() {}

    // ═══════════════════════════════════════════════════════════
    //  Tool specifications
    // ═══════════════════════════════════════════════════════════

    public static List<ToolSpecification> specifications() {
        ToolSpecification create = ToolSpecification.builder()
                .name(CREATE)
                .description("Create an isolated git worktree with its own branch "
                        + "(wt/<name>). Optionally bind to a task — the task stays "
                        + "PENDING until a teammate auto-claims it. When the teammate "
                        + "claims the task, its bash/read/write tools run in the worktree "
                        + "directory.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("name", "Worktree name (slug: [A-Za-z0-9._-]{1,64})")
                        .addStringProperty("task_id",
                                "Optional task ID to bind the worktree to")
                        .required("name")
                        .build())
                .build();

        ToolSpecification remove = ToolSpecification.builder()
                .name(REMOVE)
                .description("Remove a worktree. Refuses if the worktree has "
                        + "uncommitted files or unpushed commits unless "
                        + "discard_changes=true. Use keep_worktree to preserve "
                        + "the branch for review.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("name", "Worktree name to remove")
                        .addProperty("discard_changes", JsonBooleanSchema.builder()
                                .description("If true, force-remove even with uncommitted changes")
                                .build())
                        .required("name")
                        .build())
                .build();

        ToolSpecification keep = ToolSpecification.builder()
                .name(KEEP)
                .description("Keep a worktree for manual review. Branch is "
                        + "preserved at wt/<name> so it can be inspected or "
                        + "merged later.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("name", "Worktree name to keep")
                        .required("name")
                        .build())
                .build();

        return List.of(create, remove, keep);
    }

    // ═══════════════════════════════════════════════════════════
    //  Dispatch map
    // ═══════════════════════════════════════════════════════════

    public static Map<String, ToolHandler> handlers(WorktreeRegistry registry,
                                                    TaskStore store) {
        Map<String, ToolHandler> map = new LinkedHashMap<>();
        map.put(CREATE, args -> runCreate(registry, store, args));
        map.put(REMOVE, args -> runRemove(registry, args));
        map.put(KEEP, args -> runKeep(registry, args));
        return map;
    }

    // ═══════════════════════════════════════════════════════════
    //  Handlers
    // ═══════════════════════════════════════════════════════════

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

    private static String runRemove(WorktreeRegistry registry,
                                    Map<String, Object> args) {
        try {
            String name = asString(args, "name");
            boolean discard = Boolean.TRUE.equals(args.get("discard_changes"));
            return registry.remove(name, discard);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    private static String runKeep(WorktreeRegistry registry,
                                  Map<String, Object> args) {
        try {
            String name = asString(args, "name");
            return registry.keep(name);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    // ----- argument coercion helpers --------------------------------------

    private static String asString(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return v == null ? null : v.toString();
    }
}
