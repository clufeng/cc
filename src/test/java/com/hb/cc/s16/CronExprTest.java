package com.hb.cc.s16;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


/**
 * Pins {@link CronExpr} parsing + matching behavior.
 *
 * <p>The matcher must implement standard cron semantics: minute, hour,
 * month must all match. For DOM and DOW, OR semantics apply when both
 * are constrained (per {@code man 5 crontab}).
 */
class CronExprTest {

    // -- parsing --

    @Test
    void parse_validExpression_returnsCronExpr() {
        CronExpr expr = CronExpr.parse("0 9 * * *");
        assertNotNull(expr);
        assertEquals("0 9 * * *", expr.expr());
    }

    @Test
    void parse_wrongFieldCount_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronExpr.parse("0 9 * *"));      // 4 fields
        assertThrows(IllegalArgumentException.class,
                () -> CronExpr.parse("0 9 * * * *"));   // 6 fields
    }

    @Test
    void parse_blankExpression_throws() {
        assertThrows(IllegalArgumentException.class, () -> CronExpr.parse(""));
        assertThrows(IllegalArgumentException.class, () -> CronExpr.parse("   "));
    }

    @Test
    void parse_outOfBoundsMinute_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronExpr.parse("60 9 * * *"));
    }

    @Test
    void parse_outOfBoundsHour_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronExpr.parse("0 24 * * *"));
    }

    @Test
    void parse_outOfBoundsMonth_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> CronExpr.parse("0 9 * 13 *"));
    }

    // -- matching --

    @Test
    void matches_everyMinuteAt9am() {
        CronExpr expr = CronExpr.parse("* 9 * * *");
        // 9:00, 9:30, 9:59 all match
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 0)));
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 30)));
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 59)));
        // 10:00 does not match
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 19, 10, 0)));
    }

    @Test
    void matches_specificMinuteAndHour() {
        CronExpr expr = CronExpr.parse("30 14 * * *");
        // 14:30 matches
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 14, 30)));
        // 14:31 does not
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 19, 14, 31)));
        // 15:30 does not
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 19, 15, 30)));
    }

    @Test
    void matches_specificDayOfMonth() {
        // 15th of every month at midnight
        CronExpr expr = CronExpr.parse("0 0 15 * *");
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 15, 0, 0)));
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 16, 0, 0)));
    }

    @Test
    void matches_specificDayOfWeek_sundayIsZero() {
        // Sundays at midnight (DOW=0)
        CronExpr expr = CronExpr.parse("0 0 * * 0");
        // 2026-06-21 is a Sunday
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 21, 0, 0)));
        // 2026-06-22 is a Monday
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 22, 0, 0)));
    }

    @Test
    void matches_domDowOrSemantics() {
        // "0 0 1 * 1" -- 1st of month OR Mondays at midnight
        CronExpr expr = CronExpr.parse("0 0 1 * 1");
        // 1st of any month: matches
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 1, 0, 0)));
        // 2026-06-22 is a Monday: matches (DOW branch)
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 22, 0, 0)));
        // 2026-06-23 is a Tuesday at midnight: no DOM, no DOW -> no match
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 23, 0, 0)));
    }

    @Test
    void matches_stepEvery5Minutes() {
        CronExpr expr = CronExpr.parse("*/5 * * * *");
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 0)));
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 5)));
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 55)));
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 3)));
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 7)));
    }

    @Test
    void matches_listOfMinutes() {
        CronExpr expr = CronExpr.parse("0,15,30,45 * * * *");
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 0)));
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 15)));
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 45)));
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 7)));
    }

    @Test
    void matches_rangeOfHours() {
        // 9am-5pm every day
        CronExpr expr = CronExpr.parse("0 9-17 * * *");
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 9, 0)));
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 12, 0)));
        assertTrue(expr.matches(LocalDateTime.of(2026, 6, 19, 17, 0)));
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 19, 8, 0)));
        assertFalse(expr.matches(LocalDateTime.of(2026, 6, 19, 18, 0)));
    }
}
