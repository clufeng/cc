package com.hb.cc.s08;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Tool implementations and the dispatch table.
 *
 * <p>Java port of the s02 Python module. The intent is to keep the structure
 * exactly parallel to the teaching example — there are five tool functions
 * ({@link #runBash}, {@link #runRead}, {@link #runWrite}, {@link #runEdit},
 * {@link #runGlob}) plus a {@code TOOL_HANDLERS} dispatch map ({@link #handlers}).
 *
 * <pre>
 * Adding a tool = add one entry to {@link #specifications()}
 *               + add one mapping to {@link #handlers(Path)}.
 * </pre>
 */
public final class Tools {

    /** Dangerous bash patterns blocked at the boundary, matching code.py. */
    private static final List<String> DANGEROUS_BASH = List.of(
            "rm -rf /", "sudo", "shutdown", "reboot", "> /dev/");

    private static final int BASH_TIMEOUT_SECONDS = 120;
    private static final int BASH_MAX_OUTPUT = 50_000;

    private Tools() {}

    // ═══════════════════════════════════════════════════════════
    //  FROM s01 (unchanged in spirit) — run_bash
    // ═══════════════════════════════════════════════════════════

    public static String runBash(Path workdir, String command) {
        for (String pattern : DANGEROUS_BASH) {
            if (command.contains(pattern)) {
                return "Error: Dangerous command blocked";
            }
        }
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", command)
                    .directory(workdir.toFile())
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
            if (out.isEmpty()) {
                return "(no output)";
            }
            return out.length() > BASH_MAX_OUTPUT ? out.substring(0, BASH_MAX_OUTPUT) : out;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return "Error: Interrupted";
        } catch (IOException e) {
            return "Error: " + e.getMessage();
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  NEW in s02 — file tools (read / write / edit) + glob
    // ═══════════════════════════════════════════════════════════

    public static String runRead(Path workdir, String path, Integer limit) {
        try {
            Path file = PathSafety.safePath(workdir, path);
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
        try {
            Path file = PathSafety.safePath(workdir, path);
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

    public static String runEdit(Path workdir, String path, String oldText, String newText) {
        try {
            Path file = PathSafety.safePath(workdir, path);
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int idx = text.indexOf(oldText);
            if (idx < 0) {
                return "Error: text not found in " + path;
            }
            String replaced = text.substring(0, idx) + newText + text.substring(idx + oldText.length());
            Files.writeString(file, replaced, StandardCharsets.UTF_8);
            return "Edited " + path;
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    public static String runGlob(Path workdir, String pattern) {
        try {
            List<String> matches = collectGlob(workdir, pattern);
            Collections.sort(matches);
            return matches.isEmpty() ? "(no matches)" : String.join("\n", matches);
        } catch (Exception e) {
            return "Error: " + e.getMessage();
        }
    }

    /**
     * Walk the workspace and return paths (relative to {@code workdir}) that
     * match the given glob. Mirrors Python's {@code glob.glob(pattern, root_dir=WORKDIR)}.
     */
    private static List<String> collectGlob(Path workdir, String pattern) throws IOException {
        PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
        boolean recursive = pattern.contains("**");

        if (!recursive && !pattern.contains("/")) {
            // Top-level only — cheap path
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(workdir)) {
                List<String> out = new ArrayList<>();
                for (Path entry : stream) {
                    Path rel = workdir.relativize(entry);
                    if (matcher.matches(rel)) {
                        out.add(rel.toString());
                    }
                }
                return out;
            }
        }

        try (Stream<Path> walk = Files.walk(workdir)) {
            return walk.filter(p -> !p.equals(workdir))
                    .map(workdir::relativize)
                    .filter(matcher::matches)
                    .map(Path::toString)
                    .collect(Collectors.toList());
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  NEW in s05: todo_write — plan only, no execution
    // ═══════════════════════════════════════════════════════════

    /**
     * Replace the in-memory TODO list with the given todos, print the
     * current state to stdout, and return a short confirmation string.
     * Invalid input returns an "Error: ..." string.
     */
    public static String runTodoWrite(TodoState state, Object rawTodos) {
        if (state == null) {
            return "Error: TodoState not initialised";
        }
        var normalized = TodoState.normalize(rawTodos);
        if (normalized.isEmpty()) {
            return "Error: todos must be a list of {content, status} objects";
        }
        state.update(normalized.get());
        System.out.print(state.render());
        return "Updated " + normalized.get().size() + " tasks";
    }

    // ═══════════════════════════════════════════════════════════
    //  NEW in s06: runTask + subSpecifications (5 tools, no task)
    // ═══════════════════════════════════════════════════════════

    /**
     * Sub-agent's tool spec — the 5 base file/shell tools, but NO {@code task}
     * (no recursion) and NO {@code todo_write} (keeps the sub-agent focused
     * on its one assigned subtask).
     */
    public static List<ToolSpecification> subSpecifications() {
        // The simplest correct implementation: build the full spec list
        // (6 entries) and drop the last two. The first 5 are the base tools
        // in registration order.
        List<ToolSpecification> all = specifications();
        return all.subList(0, 5);  // bash, read_file, write_file, edit_file, glob
    }

    /**
     * Run a sub-agent. Returns the sub-agent's final text summary.
     * Side effects: writes a `[Subagent spawned]` / `[Subagent done]` pair
     * to stdout (handled inside the Subagent itself).
     */
    public static String runTask(Subagent subagent, String description) {
        if (subagent == null) {
            return "Error: subagent not initialised";
        }
        if (description == null || description.isBlank()) {
            return "Error: empty description";
        }
        return subagent.run(description);
    }

    // ═══════════════════════════════════════════════════════════
    //  NEW in s07: load_skill — runtime full content loading
    // ═══════════════════════════════════════════════════════════

    /**
     * Load the full content of a skill by name. Returns
     * "Skill not found: &lt;name&gt;" if absent — never throws.
     */
    public static String runLoadSkill(SkillRegistry registry, String name) {
        if (registry == null) {
            return "Error: skill registry not initialised";
        }
        if (name == null || name.isBlank()) {
            return "Error: empty skill name";
        }
        Skill s = registry.get(name);
        if (s == null) {
            return "Skill not found: " + name;
        }
        return s.content();
    }

    // ═══════════════════════════════════════════════════════════
    //  Tool definitions — what the model sees (JSON schema)
    // ═══════════════════════════════════════════════════════════

    public static List<ToolSpecification> specifications() {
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
                .description("Replace exact text in a file once.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("path")
                        .addStringProperty("old_text")
                        .addStringProperty("new_text")
                        .required("path", "old_text", "new_text")
                        .build())
                .build();

        ToolSpecification glob = ToolSpecification.builder()
                .name("glob")
                .description("Find files matching a glob pattern.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("pattern", "Glob pattern, e.g. '**/*.java'")
                        .required("pattern")
                        .build())
                .build();

        ToolSpecification todoWrite = ToolSpecification.builder()
                .name("todo_write")
                .description("Create and manage a task list for your current coding session. " +
                        "Update status as you progress through the steps.")
                .parameters(JsonObjectSchema.builder()
                        .addProperty("todos", JsonObjectSchema.builder()
                                .description("List of tasks with content and status")
                                // Note: langchain4j 1.16 doesn't expose an array-of-objects
                                // schema helper in the same shape, so we describe the items
                                // via a free-form description; the tool's runTodoWrite normaliser
                                // validates shape at runtime.
                                .build())
                        .required("todos")
                        .build())
                .build();

        ToolSpecification task = ToolSpecification.builder()
                .name("task")
                .description("Launch a sub-agent to handle a complex subtask in a fresh " +
                        "context. Returns only the sub-agent's final conclusion; " +
                        "intermediate steps are not visible in the parent conversation.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("description",
                                "Plain-text description of the subtask the sub-agent should perform.")
                        .required("description")
                        .build())
                .build();

        ToolSpecification loadSkill = ToolSpecification.builder()
                .name("load_skill")
                .description("Load the full content of a skill by name. The SYSTEM " +
                        "prompt already lists the available skills as a catalog; " +
                        "use this tool when you need the full SKILL.md content.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("name", "Skill name from the catalog.")
                        .required("name")
                        .build())
                .build();

        ToolSpecification compact = ToolSpecification.builder()
                .name("compact")
                .description("Summarize the conversation so far to free context space. " +
                        "Use this when the context is getting long and you need to " +
                        "make room for more tool calls.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("focus",
                                "Optional hint for the summarizer about what to preserve.")
                        .build())
                .build();

        return List.of(bash, readFile, writeFile, editFile, glob, todoWrite, task, loadSkill, compact);
    }

    // ═══════════════════════════════════════════════════════════
    //  Dispatch map — the "add a tool, add just one line" idea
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
                runEdit(workdir,
                        asString(args, "path"),
                        asString(args, "old_text"),
                        asString(args, "new_text")));

        map.put("glob", args ->
                runGlob(workdir, asString(args, "pattern")));

        // s05: todo_write is wired up at the AgentLoop level because it
        // needs access to the shared TodoState. The Tools.handlers map
        // intentionally omits it so a tools-only caller can't get to it
        // without first constructing a TodoState.

        return map;
    }

    /**
     * Build a dispatch map that also routes {@code todo_write} to the
     * supplied {@link TodoState}. Use this from s05's {@code Main}.
     */
    public static Map<String, ToolHandler> handlers(Path workdir, TodoState todoState) {
        Map<String, ToolHandler> map = handlers(workdir);
        if (todoState != null) {
            map.put("todo_write", args -> runTodoWrite(todoState, args.get("todos")));
        }
        return map;
    }

    /**
     * Build a dispatch map that routes {@code todo_write} AND {@code task}.
     * Use this from s06's {@code Main}.
     */
    public static Map<String, ToolHandler> handlers(Path workdir, TodoState todoState, Subagent subagent) {
        Map<String, ToolHandler> map = handlers(workdir, todoState);
        if (subagent != null) {
            map.put("task", args -> runTask(subagent, asString(args, "description")));
        }
        return map;
    }

    /**
     * Build a dispatch map that routes {@code todo_write}, {@code task},
     * AND {@code load_skill}. Use this from s07's {@code Main}.
     */
    public static Map<String, ToolHandler> handlers(Path workdir, TodoState todoState,
                                                    Subagent subagent, SkillRegistry skillRegistry) {
        Map<String, ToolHandler> map = handlers(workdir, todoState, subagent);
        if (skillRegistry != null) {
            map.put("load_skill", args -> runLoadSkill(skillRegistry, asString(args, "name")));
        }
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
