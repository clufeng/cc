package com.hb.cc.s05;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The s03 three-gate permission pipeline.
 *
 * <ol>
 *   <li><b>Hard deny list</b> — substring match on bash commands. On hit: DENY.</li>
 *   <li><b>Rule match</b> — context-dependent checks per tool. On hit: continue to gate 3.</li>
 *   <li><b>User approval</b> — prompt the user. On 'y'/'yes': ALLOW, otherwise DENY.</li>
 * </ol>
 *
 * <p>None of the three gates match → ALLOW (most routine operations take this path).
 */
public final class Permission implements Hooks.PreToolUseHook {

    public enum Decision { ALLOW, DENY }

    /** Gate 1 — hard deny list (bash command substring match). */
    public static final List<String> DEFAULT_DENY_LIST = List.of(
            "rm -rf /", "sudo", "shutdown", "reboot", "mkfs", "dd if=", "> /dev/sda");

    private final Path workdir;
    private final InputStream in;
    private final PrintStream out;
    private final List<String> denyList;
    private final List<Rule> rules;

    public Permission(Path workdir) {
        this(workdir, System.in, System.out, DEFAULT_DENY_LIST, defaultRules(workdir));
    }

    public Permission(Path workdir, InputStream in, PrintStream out) {
        this(workdir, in, out, DEFAULT_DENY_LIST, defaultRules(workdir));
    }

    public Permission(Path workdir, InputStream in, PrintStream out,
                      List<String> denyList, List<Rule> rules) {
        this.workdir = workdir;
        this.in = in;
        this.out = out;
        this.denyList = List.copyOf(denyList);
        this.rules = List.copyOf(rules);
    }

    /** Expose the rules list so tests can verify the count and behaviour. */
    public List<Rule> rules() {
        return rules;
    }

    // ═══════════════════════════════════════════════════════════
    //  Gate 1
    // ═══════════════════════════════════════════════════════════

    /**
     * Returns a denial reason if {@code command} contains any deny-list
     * substring. The command is only inspected for the bash tool — but this
     * method itself is unconditional so the {@link #check} pipeline can
     * short-circuit uniformly.
     */
    public Optional<String> checkDenyList(String command) {
        if (command == null) return Optional.empty();
        for (String pattern : denyList) {
            if (command.contains(pattern)) {
                return Optional.of("Blocked: '" + pattern + "' is on the deny list");
            }
        }
        return Optional.empty();
    }

    // ═══════════════════════════════════════════════════════════
    //  Gate 2
    // ═══════════════════════════════════════════════════════════

    /**
     * Returns a rule's message if any rule whose {@code tools} contain
     * {@code toolName} fires on {@code args}.
     */
    public Optional<String> checkRules(String toolName, Map<String, Object> args) {
        for (Rule rule : rules) {
            if (!rule.tools().contains(toolName)) continue;
            if (rule.check().test(args)) {
                return Optional.of(rule.message());
            }
        }
        return Optional.empty();
    }

    // ═══════════════════════════════════════════════════════════
    //  Gate 3
    // ═══════════════════════════════════════════════════════════

    /**
     * Prompt the user on {@code out} and read the answer from {@code in}.
     * Returns true on "y" or "yes" (case-insensitive), false otherwise.
     */
    public boolean askUser(String toolName, Map<String, Object> args, String reason) {
        out.println();
        out.println("⚠  " + reason);
        out.println("   Tool: " + toolName + "(" + args + ")");
        out.print("   Allow? [y/N] ");
        out.flush();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (line == null) return false;
            String answer = line.strip().toLowerCase();
            return answer.equals("y") || answer.equals("yes");
        } catch (Exception e) {
            return false;
        }
    }

    // ═══════════════════════════════════════════════════════════
    //  Pipeline
    // ═══════════════════════════════════════════════════════════

    /**
     * Run all three gates in order.
     * <ul>
     *   <li>Gate 1 (deny list) — only applied to the bash tool's command</li>
     *   <li>Gate 2 (rules) — applied to every tool</li>
     *   <li>Gate 3 (user) — only if a rule fired</li>
     * </ul>
     *
     * <p>Returns a {@link Decision} (used by s03 direct callers) — in s04
     * the {@link #beforeTool(String, Map)} hook method below is the
     * preferred entry point.
     */
    public Decision check(String toolName, Map<String, Object> args) {
        // Gate 1: deny list applies only to bash commands
        if ("bash".equals(toolName)) {
            Object commandObj = args.get("command");
            String command = commandObj == null ? "" : commandObj.toString();
            Optional<String> denyReason = checkDenyList(command);
            if (denyReason.isPresent()) {
                out.println();
                out.println("⛔ " + denyReason.get());
                return Decision.DENY;
            }
        }

        // Gate 2: rules
        Optional<String> ruleReason = checkRules(toolName, args);
        if (ruleReason.isPresent()) {
            // Gate 3: user approval
            if (!askUser(toolName, args, ruleReason.get())) {
                return Decision.DENY;
            }
        }

        return Decision.ALLOW;
    }

    // ═══════════════════════════════════════════════════════════
    //  s04: PreToolUseHook implementation
    // ═══════════════════════════════════════════════════════════

    /**
     * Implements {@link Hooks.PreToolUseHook} so the s03 permission logic
     * can be registered in the s04 hook registry. Returns null to allow,
     * a non-null string to block (the string is sent back to the model).
     */
    @Override
    public String beforeTool(String toolName, Map<String, Object> args) {
        Decision d = check(toolName, args);
        return d == Decision.ALLOW ? null : "Permission denied by Permission pipeline";
    }

    // ═══════════════════════════════════════════════════════════
    //  Rule type + defaults
    // ═══════════════════════════════════════════════════════════

    /**
     * A context-dependent permission rule. {@code check} receives the tool's
     * args map and returns true to fire.
     */
    public record Rule(List<String> tools, Predicate<Map<String, Object>> check, String message) {
    }

    private static List<Rule> defaultRules(Path workdir) {
        List<Rule> out = new ArrayList<>();

        // Writes that escape the workspace
        out.add(new Rule(
                List.of("write_file", "edit_file"),
                args -> {
                    Object p = args.get("path");
                    if (p == null) return false;
                    try {
                        PathSafety.safePath(workdir, p.toString());
                        return false;
                    } catch (IllegalArgumentException ex) {
                        return true;
                    }
                },
                "Writing outside workspace"));

        // Destructive bash substrings
        out.add(new Rule(
                List.of("bash"),
                args -> {
                    Object c = args.get("command");
                    if (c == null) return false;
                    String s = c.toString();
                    return s.contains("rm ") || s.contains("> /etc/") || s.contains("chmod 777");
                },
                "Potentially destructive command"));

        return out;
    }
}
