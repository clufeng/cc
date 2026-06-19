package com.hb.cc.s13;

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
