package com.hb.cc.s20;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link CronFieldMatcher#matches(String, int, int, int)} -- the
 * single-field matching primitive used by {@link CronExpr}.
 *
 * <p>Field syntax:
 * <pre>
 *   star            any
 *   star-slash-N    value % N == 0
 *   a,b,c           any matches
 *   a-b             lo &lt;= value &lt;= hi
 *   N               value == N
 * </pre>
 */
class CronFieldMatcherTest {

    // -- wildcard --

    @Test
    void wildcard_matchesAnything() {
        assertTrue(CronFieldMatcher.matches("*", 0, 0, 59));
        assertTrue(CronFieldMatcher.matches("*", 30, 0, 59));
        assertTrue(CronFieldMatcher.matches("*", 59, 0, 59));
    }

    // -- step--

    @Test
    void stepEvery5_matchesMultiplesOf5() {
        assertTrue(CronFieldMatcher.matches("*/5", 0, 0, 59));
        assertTrue(CronFieldMatcher.matches("*/5", 5, 0, 59));
        assertTrue(CronFieldMatcher.matches("*/5", 30, 0, 59));
        assertTrue(CronFieldMatcher.matches("*/5", 55, 0, 59));
        assertFalse(CronFieldMatcher.matches("*/5", 1, 0, 59));
        assertFalse(CronFieldMatcher.matches("*/5", 7, 0, 59));
        assertFalse(CronFieldMatcher.matches("*/5", 31, 0, 59));
    }

    @Test
    void stepEvery15_matchesMultiplesOf15() {
        assertTrue(CronFieldMatcher.matches("*/15", 0, 0, 59));
        assertTrue(CronFieldMatcher.matches("*/15", 15, 0, 59));
        assertTrue(CronFieldMatcher.matches("*/15", 30, 0, 59));
        assertTrue(CronFieldMatcher.matches("*/15", 45, 0, 59));
        assertFalse(CronFieldMatcher.matches("*/15", 7, 0, 59));
        assertFalse(CronFieldMatcher.matches("*/15", 22, 0, 59));
    }

    // -- list--

    @Test
    void list_matchesAnyOfTheListed() {
        assertTrue(CronFieldMatcher.matches("1,15,45", 1, 0, 59));
        assertTrue(CronFieldMatcher.matches("1,15,45", 15, 0, 59));
        assertTrue(CronFieldMatcher.matches("1,15,45", 45, 0, 59));
        assertFalse(CronFieldMatcher.matches("1,15,45", 0, 0, 59));
        assertFalse(CronFieldMatcher.matches("1,15,45", 30, 0, 59));
    }

    @Test
    void listWithSpaces_toleratesLeadingTrailing() {
        assertTrue(CronFieldMatcher.matches("1, 15, 45", 15, 0, 59));
        assertTrue(CronFieldMatcher.matches(" 1,15", 1, 0, 59));
    }

    // -- range--

    @Test
    void range_matchesInclusiveBounds() {
        assertTrue(CronFieldMatcher.matches("1-5", 1, 0, 59));
        assertTrue(CronFieldMatcher.matches("1-5", 3, 0, 59));
        assertTrue(CronFieldMatcher.matches("1-5", 5, 0, 59));
        assertFalse(CronFieldMatcher.matches("1-5", 0, 0, 59));
        assertFalse(CronFieldMatcher.matches("1-5", 6, 0, 59));
    }

    // -- exact--

    @Test
    void exact_matchesOnlyThatValue() {
        assertTrue(CronFieldMatcher.matches("42", 42, 0, 59));
        assertFalse(CronFieldMatcher.matches("42", 41, 0, 59));
        assertFalse(CronFieldMatcher.matches("42", 43, 0, 59));
    }

    // -- out of bounds--

    @Test
    void valueOutOfBounds_returnsFalse() {
        // value above hi
        assertFalse(CronFieldMatcher.matches("5", 10, 0, 5));
        // value below lo
        assertFalse(CronFieldMatcher.matches("5", 0, 1, 5));
    }

    // -- invalid syntax--

    @Test
    void emptyField_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronFieldMatcher.matches("", 0, 0, 59));
    }

    @Test
    void blankField_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronFieldMatcher.matches("   ", 0, 0, 59));
    }

    @Test
    void stepWithNonDigit_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronFieldMatcher.matches("*/abc", 0, 0, 59));
    }

    @Test
    void rangeReversed_throws() {
        // a-b where a > b -- the matcher delegates validation to CronExpr;
        // the field-level matcher should still throw on "5-1"
        assertThrows(IllegalArgumentException.class,
                () -> CronFieldMatcher.matches("5-1", 3, 0, 59));
    }

    @Test
    void rangeWithNonDigit_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronFieldMatcher.matches("1-abc", 0, 0, 59));
    }

    @Test
    void nonNumericExact_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronFieldMatcher.matches("hello", 0, 0, 59));
    }
}
