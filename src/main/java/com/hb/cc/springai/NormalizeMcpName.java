package com.hb.cc.springai;

import java.util.regex.Pattern;

/**
 * Normalize an MCP server or tool name to a safe slug.
 *
 * <p>Replaces every character outside {@code [a-zA-Z0-9_-]} with
 * {@code _}. This protects the {@code mcp__<server>__<tool>} prefix
 * format from injection.
 */
public final class NormalizeMcpName {

    private static final Pattern DISALLOWED = Pattern.compile("[^a-zA-Z0-9_-]");

    private NormalizeMcpName() {}

    public static String normalize(String name) {
        if (name == null || name.isEmpty()) return "";
        return DISALLOWED.matcher(name).replaceAll("_");
    }
}
