package com.hb.cc.s19;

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
 * s10's three core tool implementations + dispatch map.
 *
 * <p>The Python teaching example reduces the tool set to focus on prompt
 * assembly: just bash, read_file, write_file. The Java port follows
 * the same minimalism — subagent, skills, memory, compactor, hooks are
 * not present in s10.
 */
public final class Tools {

    private static final int BASH_TIMEOUT_SECONDS = 120;
    private static final int BASH_MAX_OUTPUT = 50_000;

    private Tools() {}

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

        return List.of(bash, readFile, writeFile);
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
