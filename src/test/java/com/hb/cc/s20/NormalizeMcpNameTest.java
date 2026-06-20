package com.hb.cc.s20;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins {@link NormalizeMcpName#normalize(String)} behavior — the
 * regex {@code [^a-zA-Z0-9_-]} → {@code _} rule that protects the
 * {@code mcp__<server>__<tool>} prefix format from injection or
 * collisions.
 */
class NormalizeMcpNameTest {

    @Test
    void ascii_passesThrough() {
        assertEquals("docs", NormalizeMcpName.normalize("docs"));
        assertEquals("my-server", NormalizeMcpName.normalize("my-server"));
        // Dots are NOT in [a-zA-Z0-9_-], so they get replaced.
        // The teaching version preserves the Python regex exactly.
        assertEquals("a_b_c-d", NormalizeMcpName.normalize("a_b.c-d"));
    }

    @Test
    void spaces_replacedWithUnderscore() {
        assertEquals("my_server", NormalizeMcpName.normalize("my server"));
        assertEquals("a__b", NormalizeMcpName.normalize("a  b"));
    }

    @Test
    void slashes_and_dots_replaced() {
        assertEquals("a_b_c", NormalizeMcpName.normalize("a/b.c"));
        assertEquals("___", NormalizeMcpName.normalize("///"));
    }

    @Test
    void nonAscii_replaced() {
        assertEquals("caf_", NormalizeMcpName.normalize("café"));
        assertEquals("na_ve", NormalizeMcpName.normalize("naïve"));
    }

    @Test
    void allSpecial_becomesUnderscores() {
        assertEquals("___", NormalizeMcpName.normalize("@@@"));
        assertEquals("", NormalizeMcpName.normalize(""));
    }
}