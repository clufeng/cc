package com.hb.cc.s08;

/**
 * A loaded skill — a {@code SKILL.md} file scanned from a skills/ directory
 * and parsed into its frontmatter metadata plus the full content body.
 *
 * <p>The {@link #name} comes from the frontmatter, or falls back to the
 * directory name. The {@link #description} comes from the frontmatter,
 * or falls back to the first heading line. The {@link #content} is the
 * raw {@code SKILL.md} file (frontmatter and body).
 */
public record Skill(String name, String description, String content) {
}
