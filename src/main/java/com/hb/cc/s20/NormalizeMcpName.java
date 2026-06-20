package com.hb.cc.s20;

import java.util.regex.Pattern;

/**
 * s19: normalize an MCP server or tool name to a safe slug.
 *
 * <p>Replaces every character outside {@code [a-zA-Z0-9_-]} with
 * {@code _}. This protects the {@code mcp__<server>__<tool>} prefix
 * format from injection (e.g. a server name containing
 * {@code __mcp__fake__tool} that would let a tool impersonate
 * another server's namespace) and from colliding with langchain4j
 * tool-name regex rules.
 *
 * <p>Mirrors the Python's
 * {@code _DISALLOWED_CHARS = re.compile(r'[^a-zA-Z0-9_-]')} rule.
 */
public final class NormalizeMcpName {

    private static final Pattern DISALLOWED = Pattern.compile("[^a-zA-Z0-9_-]");

    private NormalizeMcpName() {}

    public static String normalize(String name) {
        if (name == null || name.isEmpty()) return "";
        return DISALLOWED.matcher(name).replaceAll("_");
    }
}