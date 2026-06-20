package com.hb.cc.s20;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.FileSystems;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.FileVisitOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * s10's three core tool implementations + dispatch map, extended in
 * s20 with {@code edit_file}, {@code glob}, {@code compact},
 * {@code todo_write}, {@code load_skill}, and {@code task}.
 *
 * <p>The Python teaching example reduces the tool set to focus on prompt
 * assembly: just bash, read_file, write_file. The Java port follows
 * the same minimalism through s19, then expands in s20 to match the
 * Python's full Lead tool set.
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
        String todoWrite(java.util.List<java.util.Map<String, Object>> todos);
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
     * s18: run a bash command in {@code cwd} (typically the worktree
     * directory of a teammate's claimed task, or the workdir when no
     * worktree is bound). {@code workdir} is the path-safety base
     * (the {@code workdir} for the Lead; the original workdir for
     * teammates — both should be the same in practice).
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

    /**
     * s18: read a file with the path resolved against {@code cwd}.
     */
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

    /**
     * s18: write a file with the path resolved against {@code cwd}.
     */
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

    /** s20: replace exact text in a file once. */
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

    /** s20: find files matching a glob pattern. */
    public static String runGlob(Path workdir, String pattern) {
        try {
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher(
                    "glob:" + pattern);
            List<String> results = new ArrayList<>();
            try (var stream = Files.walk(workdir, FileVisitOption.FOLLOW_LINKS)) {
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
    //  Tool specifications
    // ═══════════════════════════════════════════════════════════

    public static List<ToolSpecification> specifications() {
        ToolSpecification bash = ToolSpecification.builder()
                .name("bash")
                .description("Run a shell command. Set run_in_background=true to dispatch "
                        + "slow commands (install/build/test/etc.) to a worker thread; "
                        + "the result arrives as a <task_notification> in a later turn.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("command", "Shell command to execute")
                        .addBooleanProperty("run_in_background",
                                "If true, dispatch to a background thread; placeholder returned "
                                        + "immediately, real output arrives in a future <task_notification>.")
                        .required("command")
                        .build())
                .build();

        ToolSpecification readFile = ToolSpecification.builder()
                .name("read_file")
                .description("Read file contents.")
                .parameters(JsonObjectSchema.builder()
                        .addProperty("path", new JsonStringSchema())
                        .addProperty("limit", JsonIntegerSchema.builder()
                                .description("Optional cap on the number of lines returned")
                                .build())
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

        ToolSpecification editFile = ToolSpecification.builder()
                .name("edit_file")
                .description("Replace exact text in a file once. Returns an error if the old_text is not found.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path")
                        .addStringProperty("old_text")
                        .addStringProperty("new_text")
                        .required("path", "old_text", "new_text")
                        .build())
                .build();

        ToolSpecification glob = ToolSpecification.builder()
                .name("glob")
                .description("Find files matching a glob pattern. Returns matching paths, one per line.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("pattern", "Glob pattern (e.g. '*.java', 'src/**/*.txt')")
                        .required("pattern")
                        .build())
                .build();

        ToolSpecification compact = ToolSpecification.builder()
                .name("compact")
                .description("Compact the conversation history. Use this proactively when "
                        + "you have done a lot of work and want to free up context.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("focus", "Optional focus hint for the summary")
                        .build())
                .build();

        ToolSpecification todoWrite = ToolSpecification.builder()
                .name("todo_write")
                .description("Update the session todo list. Each todo has 'content' and 'status' "
                        + "(pending | in_progress | completed). Use to track your plan.")
                .parameters(JsonObjectSchema.builder()
                        .addProperty("todos", new dev.langchain4j.model.chat.request.json.JsonArraySchema.Builder()
                                .items(new JsonObjectSchema.Builder()
                                        .addStringProperty("content")
                                        .addStringProperty("status")
                                        .required("content", "status")
                                        .build())
                                .description("List of todo items")
                                .build())
                        .required("todos")
                        .build())
                .build();

        ToolSpecification loadSkill = ToolSpecification.builder()
                .name("load_skill")
                .description("Load the full content of a skill by name. Use after identifying a relevant skill from the catalog.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("name", "Skill name (see Skills catalog in system prompt)")
                        .required("name")
                        .build())
                .build();

        ToolSpecification task = ToolSpecification.builder()
                .name("task")
                .description("Launch a focused sub-agent. Returns only its final summary. Use for "
                        + "narrow, well-defined work that does not need the full Lead context.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("description", "What the sub-agent should do")
                        .required("description")
                        .build())
                .build();

        return List.of(bash, readFile, writeFile, editFile, glob, compact, todoWrite, loadSkill, task);
    }

    /**
     * Build the 3 cron tool specs. The handlers live in
     * {@link CronTools} so the cron scheduler is wired explicitly
     * by the caller (this keeps {@link Tools} independent of
     * cron-specific dependencies).
     */
    public static List<ToolSpecification> cronSpecifications() {
        ToolSpecification scheduleCron = ToolSpecification.builder()
                .name("schedule_cron")
                .description("Schedule a cron job. cron is a 5-field expression: "
                        + "minute hour day-of-month month day-of-week. "
                        + "When the expression matches the current time, the prompt is "
                        + "injected as a [Scheduled] user message in the next turn. "
                        + "Set recurring=false for one-shot; durable=true to persist.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("cron", "5-field cron expression (e.g. '0 9 * * *')")
                        .addStringProperty("prompt", "Message to inject when the job fires")
                        .addBooleanProperty("recurring",
                                "True=recurring (default), False=one-shot (auto-removed after fire)")
                        .addBooleanProperty("durable",
                                "True=persist to .scheduled_tasks.json (default), "
                                        + "False=session-only")
                        .required("cron", "prompt")
                        .build())
                .build();

        ToolSpecification listCrons = ToolSpecification.builder()
                .name("list_crons")
                .description("List all registered cron jobs.")
                .parameters(JsonObjectSchema.builder().build())
                .build();

        ToolSpecification cancelCron = ToolSpecification.builder()
                .name("cancel_cron")
                .description("Cancel a cron job by ID. Returns a confirmation string.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("job_id", "Cron job ID to cancel")
                        .required("job_id")
                        .build())
                .build();

        return List.of(scheduleCron, listCrons, cancelCron);
    }

    // ═══════════════════════════════════════════════════════════
    //  Dispatch map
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

        // s20: compact, todo_write, load_skill, task are delegate-based
        // (they need state — Compactor, TodoTracker, SkillRegistry, model).
        // The delegate is set once at startup; if not set, the tool returns
        // an explanatory error.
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

    /**
     * Build the 3 cron handlers. Wires them to the given scheduler.
     */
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
