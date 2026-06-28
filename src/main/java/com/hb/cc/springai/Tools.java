package com.hb.cc.springai;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * s20's core tool implementations + dispatch map, ported to the
 * Spring AI package. The Spring AI port uses the
 * {@link ToolHandler} functional interface for the dispatch map;
 * the {@link AgentLoop} converts Spring AI tool definitions
 * (via {@link org.springframework.ai.tool.definition.ToolDefinition})
 * to {@code ToolHandler} entries on the fly.
 *
 * <p>Includes the s20 additions: {@code edit_file}, {@code glob},
 * {@code compact}, {@code todo_write}, {@code load_skill}, and
 * {@code task}.
 */
public final class Tools {

    private static final int BASH_TIMEOUT_SECONDS = 120;
    private static final int BASH_MAX_OUTPUT = 50_000;

    /** Holder for the {@code compact} / {@code todo_write} / {@code load_skill} / {@code task}
     *  delegate instances. Set once at startup. We keep these as static
     *  fields because the Lead tool spec list is built once in
     *  {@link Main#main(String[])} and the dispatch map is read
     *  fresh each turn. */
    private static volatile CompactDelegate COMPACT;
    private static volatile TodoDelegate TODO;
    private static volatile SkillDelegate SKILL;
    private static volatile TaskDelegate TASK;

    private Tools() {}

    /** Hook the {@code compact} tool to a delegate. Called from {@link Main}. */
    public static void setCompactDelegate(CompactDelegate d) { COMPACT = d; }
    /** Hook the {@code todo_write} tool to a delegate. */
    public static void setTodoDelegate(TodoDelegate d) { TODO = d; }
    /** Hook the {@code load_skill} tool to a delegate. */
    public static void setSkillDelegate(SkillDelegate d) { SKILL = d; }
    /** Hook the {@code task} tool to a delegate. */
    public static void setTaskDelegate(TaskDelegate d) { TASK = d; }

    /** Functional interface: {@code compact(focus)} → summary text. */
    @FunctionalInterface public interface CompactDelegate {
        String compact(String focus);
    }
    /** Functional interface: {@code todo_write(todos)} → status text. */
    @FunctionalInterface public interface TodoDelegate {
        String todoWrite(List<Map<String, Object>> todos);
    }
    /** Functional interface: {@code load_skill(name)} → skill text. */
    @FunctionalInterface public interface SkillDelegate {
        String loadSkill(String name);
    }
    /** Functional interface: {@code task(description)} → final text. */
    @FunctionalInterface public interface TaskDelegate {
        String task(String description);
    }

    // ═══════════════════════════════════════════════════════════
    //  Tool implementations
    // ═══════════════════════════════════════════════════════════

    public static String runBash(Path workdir, String command) {
        return runBash(workdir, workdir, command);
    }

    /**
     * Run a bash command in {@code cwd} (typically the worktree
     * directory of a teammate's claimed task, or the workdir when no
     * worktree is bound). {@code workdir} is the path-safety base.
     */
    public static String runBash(Path workdir, Path cwd, String command) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", command)
                    .directory(cwd.toFile())
                    .redirectErrorStream(true);
            Process p = pb.start();
            if (!p.waitFor(BASH_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return "Error: Timeout (" + BASH_TIMEOUT_SECONDS + "s)";
            }
            String out;
            try (var in = p.getInputStream()) {
                out = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
            }
            if (out.isEmpty()) return "(no output)";
            return out.length() > BASH_MAX_OUTPUT ? out.substring(0, BASH_MAX_OUTPUT) : out;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return "Error: Interrupted";
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    public static String runRead(Path workdir, String path, Integer limit) {
        return runRead(workdir, workdir, path, limit);
    }

    /** Read a file with the path resolved against {@code cwd}. */
    public static String runRead(Path workdir, Path cwd, String path, Integer limit) {
        try {
            Path file = PathSafety.safePath(cwd, path);
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            if (limit != null && limit > 0 && limit < lines.size()) {
                List<String> trimmed = new ArrayList<>(lines.subList(0, limit));
                trimmed.add("... (" + (lines.size() - limit) + " more lines)");
                lines = trimmed;
            }
            return String.join("\n", lines);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    public static String runWrite(Path workdir, String path, String content) {
        return runWrite(workdir, workdir, path, content);
    }

    /** Write a file with the path resolved against {@code cwd}. */
    public static String runWrite(Path workdir, Path cwd, String path, String content) {
        try {
            Path file = PathSafety.safePath(cwd, path);
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            Files.write(file, bytes);
            return "Wrote " + bytes.length + " bytes to " + path;
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /** Replace exact text in a file once. */
    public static String runEdit(Path workdir, String path, String oldText, String newText) {
        return runEdit(workdir, workdir, path, oldText, newText);
    }

    public static String runEdit(Path workdir, Path cwd, String path, String oldText, String newText) {
        try {
            Path file = PathSafety.safePath(cwd, path);
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int idx = text.indexOf(oldText);
            if (idx < 0) {
                return "Error: text not found in " + path;
            }
            String updated = text.substring(0, idx) + newText + text.substring(idx + oldText.length());
            Files.writeString(file, updated, StandardCharsets.UTF_8);
            return "Edited " + path;
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /** Find files matching a glob pattern. */
    public static String runGlob(Path workdir, String pattern) {
        try {
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
            List<String> results = new ArrayList<>();
            try (Stream<Path> stream = Files.walk(workdir, FileVisitOption.FOLLOW_LINKS)) {
                stream.filter(Files::isRegularFile).forEach(p -> {
                    Path rel = workdir.relativize(p);
                    if (matcher.matches(rel)) {
                        String s = rel.toString();
                        if (PathSafety.safePath(workdir, s).startsWith(workdir.toAbsolutePath())) {
                            results.add(s);
                        }
                    }
                });
            }
            return results.isEmpty() ? "(no matches)" : String.join("\n", results);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  Tool specifications (Spring AI JSON Schema)
    // ═══════════════════════════════════════════════════════════

    /** Build a Spring AI {@code ToolDefinition} for a single tool. */
    public static org.springframework.ai.tool.definition.ToolDefinition spec(
            String name, String description, Map<String, Object> inputSchema) {
        String schemaJson;
        try {
            schemaJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(inputSchema);
        } catch (Exception e) {
            schemaJson = "{\"type\":\"object\"}";
        }
        return org.springframework.ai.tool.definition.ToolDefinition.builder()
                .name(name)
                .description(description)
                .inputSchema(schemaJson)
                .build();
    }

    /** Wrap a {@link ToolHandler} as a Spring AI {@code ToolCallback}. */
    public static org.springframework.ai.tool.function.FunctionToolCallback callback(
            String name, String description, Map<String, Object> inputSchema, ToolHandler handler) {
        return org.springframework.ai.tool.function.FunctionToolCallback
                .<Map<String, Object>, String>builder(name, args -> {
                    try {
                        return handler.execute(args);
                    } catch (Throwable t) {
                        return "Error: " + t.getMessage();
                    }
                })
                .description(description)
                .inputSchema(toJson(inputSchema))
                .inputType(Map.class)
                .build();
    }

    private static String toJson(Map<String, Object> schema) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(schema);
        } catch (Exception e) {
            return "{\"type\":\"object\"}";
        }
    }

    public static List<org.springframework.ai.tool.definition.ToolDefinition> specifications() {
        List<org.springframework.ai.tool.definition.ToolDefinition> out = new ArrayList<>();

        out.add(spec("bash",
                "Run a shell command. Set run_in_background=true to dispatch "
                        + "slow commands (install/build/test/etc.) to a worker thread; "
                        + "the result arrives as a <task_notification> in a later turn.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "command", Map.of("type", "string",
                                        "description", "Shell command to execute"),
                                "run_in_background", Map.of("type", "boolean",
                                        "description", "If true, dispatch to a background thread")),
                        "required", List.of("command"))));

        out.add(spec("read_file",
                "Read file contents.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "path", Map.of("type", "string"),
                                "limit", Map.of("type", "integer",
                                        "description", "Optional cap on the number of lines returned")),
                        "required", List.of("path"))));

        out.add(spec("write_file",
                "Write content to a file.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "path", Map.of("type", "string"),
                                "content", Map.of("type", "string")),
                        "required", List.of("path", "content"))));

        out.add(spec("edit_file",
                "Replace exact text in a file once. Returns an error if the old_text is not found.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "path", Map.of("type", "string"),
                                "old_text", Map.of("type", "string"),
                                "new_text", Map.of("type", "string")),
                        "required", List.of("path", "old_text", "new_text"))));

        out.add(spec("glob",
                "Find files matching a glob pattern. Returns matching paths, one per line.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "pattern", Map.of("type", "string",
                                        "description", "Glob pattern (e.g. '*.java', 'src/**/*.txt')")),
                        "required", List.of("pattern"))));

        out.add(spec("compact",
                "Compact the conversation history. Use this proactively when "
                        + "you have done a lot of work and want to free up context.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "focus", Map.of("type", "string",
                                        "description", "Optional focus hint for the summary")))));

        out.add(spec("todo_write",
                "Update the session todo list. Each todo has 'content' and 'status' "
                        + "(pending | in_progress | completed). Use to track your plan.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "todos", Map.of("type", "array",
                                        "description", "List of todo items",
                                        "items", Map.of("type", "object",
                                                "properties", Map.of(
                                                        "content", Map.of("type", "string"),
                                                        "status", Map.of("type", "string",
                                                                "enum", List.of("pending", "in_progress", "completed"))),
                                                "required", List.of("content", "status")))),
                        "required", List.of("todos"))));

        out.add(spec("load_skill",
                "Load the full content of a skill by name. Use after identifying a relevant skill from the catalog.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "name", Map.of("type", "string",
                                        "description", "Skill name (see Skills catalog in system prompt)")),
                        "required", List.of("name"))));

        out.add(spec("task",
                "Launch a focused sub-agent. Returns only its final summary. Use for "
                        + "narrow, well-defined work that does not need the full Lead context.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "description", Map.of("type", "string",
                                        "description", "What the sub-agent should do")),
                        "required", List.of("description"))));

        return out;
    }

    // ═══════════════════════════════════════════════════════════
    //  Cron tool specs and handlers
    // ═══════════════════════════════════════════════════════════

    public static List<org.springframework.ai.tool.definition.ToolDefinition> cronSpecifications() {
        List<org.springframework.ai.tool.definition.ToolDefinition> out = new ArrayList<>();
        out.add(spec("schedule_cron",
                "Schedule a cron job. cron is a 5-field expression: "
                        + "minute hour day-of-month month day-of-week. "
                        + "When the expression matches the current time, the prompt is "
                        + "injected as a [Scheduled] user message in the next turn. "
                        + "Set recurring=false for one-shot; durable=true to persist.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "cron", Map.of("type", "string",
                                        "description", "5-field cron expression (e.g. '0 9 * * *')"),
                                "prompt", Map.of("type", "string",
                                        "description", "Message to inject when the job fires"),
                                "recurring", Map.of("type", "boolean",
                                        "description", "True=recurring (default), False=one-shot"),
                                "durable", Map.of("type", "boolean",
                                        "description", "True=persist to .scheduled_tasks.json (default)")),
                        "required", List.of("cron", "prompt"))));
        out.add(spec("list_crons",
                "List all registered cron jobs.",
                Map.of("type", "object", "properties", Map.of())));
        out.add(spec("cancel_cron",
                "Cancel a cron job by ID.",
                Map.of("type", "object",
                        "properties", Map.of(
                                "job_id", Map.of("type", "string",
                                        "description", "Cron job ID to cancel")),
                        "required", List.of("job_id"))));
        return out;
    }

    public static Map<String, ToolHandler> cronHandlers(CronScheduler scheduler) {
        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put("schedule_cron", args -> {
            String cron = asString(args, "cron");
            String prompt = asString(args, "prompt");
            boolean recurring = !Boolean.FALSE.equals(args.get("recurring"));
            boolean durable = !Boolean.FALSE.equals(args.get("durable"));
            Object result = scheduler.schedule(cron, prompt, recurring, durable);
            if (result instanceof String err) {
                return "Error: " + err;
            }
            CronJob job = (CronJob) result;
            return "Scheduled " + job.id() + ": '" + cron + "' -> " + prompt;
        });

        map.put("list_crons", args -> {
            List<CronJob> jobs = scheduler.list();
            if (jobs.isEmpty()) {
                return "No cron jobs. Use schedule_cron to add one.";
            }
            StringBuilder sb = new StringBuilder();
            for (CronJob j : jobs) {
                String tag = j.recurring() ? "recurring" : "one-shot";
                String dur = j.durable() ? "durable" : "session";
                sb.append("  ").append(j.id()).append(": '").append(j.cron())
                        .append("' -> ").append(j.prompt().length() > 40
                                ? j.prompt().substring(0, 40) : j.prompt())
                        .append(" [").append(tag).append(", ").append(dur).append("]\n");
            }
            return sb.toString().stripTrailing();
        });

        map.put("cancel_cron", args -> {
            String jobId = asString(args, "job_id");
            return scheduler.cancel(jobId);
        });

        return map;
    }

    // ═══════════════════════════════════════════════════════════
    //  Dispatch map (Spring AI ToolCallback providers)
    // ═══════════════════════════════════════════════════════════

    public static Map<String, ToolHandler> handlers(Path workdir) {
        Map<String, ToolHandler> map = new LinkedHashMap<>();

        map.put("bash", args ->
                runBash(workdir, asString(args, "command")));

        map.put("read_file", args ->
                runRead(workdir, asString(args, "path"), asInteger(args, "limit")));

        map.put("write_file", args ->
                runWrite(workdir, asString(args, "path"), asString(args, "content")));

        map.put("edit_file", args ->
                runEdit(workdir, asString(args, "path"),
                        asString(args, "old_text"), asString(args, "new_text")));

        map.put("glob", args ->
                runGlob(workdir, asString(args, "pattern")));

        // s20: compact, todo_write, load_skill, task are delegate-based.
        map.put("compact", args -> {
            CompactDelegate d = COMPACT;
            if (d == null) return "Error: compact tool not wired";
            return d.compact(asString(args, "focus"));
        });

        map.put("todo_write", args -> {
            TodoDelegate d = TODO;
            if (d == null) return "Error: todo_write tool not wired";
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> todos = (List<Map<String, Object>>) args.get("todos");
            return d.todoWrite(todos);
        });

        map.put("load_skill", args -> {
            SkillDelegate d = SKILL;
            if (d == null) return "Error: load_skill tool not wired";
            return d.loadSkill(asString(args, "name"));
        });

        map.put("task", args -> {
            TaskDelegate d = TASK;
            if (d == null) return "Error: task tool not wired";
            return d.task(asString(args, "description"));
        });

        return map;
    }

    // ----- argument coercion helpers --------------------------------------

    private static String asString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? null : v.toString();
    }

    private static Integer asInteger(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(v.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
