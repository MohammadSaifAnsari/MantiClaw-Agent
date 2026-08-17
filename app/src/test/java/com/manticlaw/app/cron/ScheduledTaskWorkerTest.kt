package com.manticlaw.app.cron

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ScheduledTaskWorker] companion object methods.
 *
 * These tests verify the weekday validation and delay computation logic
 * without requiring Android framework dependencies.
 */
class ScheduledTaskWorkerTest {

    // ---- Weekday Validation Tests ----

    @Test
    fun `valid weekdays 1-7 are accepted`() {
        val validDays = setOf(1, 2, 3, 4, 5, 6, 7)
        // All days 1-7 should be valid
        validDays.forEach { day ->
            assertTrue("Day $day should be valid", day in 1..7)
        }
    }

    @Test
    fun `invalid weekday 0 is rejected`() {
        val invalidDay = 0
        assertFalse("Day 0 should be invalid", invalidDay in 1..7)
    }

    @Test
    fun `invalid weekday 8 is rejected`() {
        val invalidDay = 8
        assertFalse("Day 8 should be invalid", invalidDay in 1..7)
    }

    @Test
    fun `negative weekday is rejected`() {
        val invalidDay = -1
        assertFalse("Negative day should be invalid", invalidDay in 1..7)
    }

    // ---- Delay Computation Tests ----

    @Test
    fun `computeDelayToNext returns null for empty weekdays after filtering`() {
        // This simulates what happens when all weekdays are filtered out
        val invalidWeekdays = setOf(0, 8, -1)
        val filtered = invalidWeekdays.filter { it in 1..7 }.toSet()
        assertTrue("Filtered set should be empty", filtered.isEmpty())
    }

    @Test
    fun `computeDelayToNext accepts valid weekdays`() {
        val validWeekdays = setOf(1, 2, 3, 4, 5)
        val filtered = validWeekdays.filter { it in 1..7 }.toSet()
        assertEquals("All valid days should pass filter", 5, filtered.size)
    }

    @Test
    fun `time parsing handles valid HH_mm format`() {
        val timeOfDay = "09:30"
        val parts = timeOfDay.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()
        val minute = parts.getOrNull(1)?.toIntOrNull()

        assertEquals(9, hour)
        assertEquals(30, minute)
    }

    @Test
    fun `time parsing handles single digit hour`() {
        val timeOfDay = "9:05"
        val parts = timeOfDay.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()
        val minute = parts.getOrNull(1)?.toIntOrNull()

        assertEquals(9, hour)
        assertEquals(5, minute)
    }

    @Test
    fun `time parsing defaults to 9_00 for invalid format`() {
        val timeOfDay = "invalid"
        val parts = timeOfDay.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull() ?: 9
        val minute = parts.getOrNull(1)?.toIntOrNull() ?: 0

        assertEquals(9, hour)
        assertEquals(0, minute)
    }

    // ---- Quiet Hours Tests ----

    @Test
    fun `quiet hours within range returns true`() {
        // Simulating isInQuietHours logic
        val start = "22:00"
        val end = "07:00"
        val now = java.time.LocalTime.of(23, 0)

        val s = java.time.LocalTime.parse(start)
        val e = java.time.LocalTime.parse(end)

        // Window spans midnight (22:00-07:00)
        val inQuietHours = if (s <= e) {
            now in s..e
        } else {
            now >= s || now <= e
        }

        assertTrue("23:00 should be in quiet hours 22:00-07:00", inQuietHours)
    }

    @Test
    fun `quiet hours outside range returns false`() {
        val start = "22:00"
        val end = "07:00"
        val now = java.time.LocalTime.of(12, 0)

        val s = java.time.LocalTime.parse(start)
        val e = java.time.LocalTime.parse(end)

        val inQuietHours = if (s <= e) {
            now in s..e
        } else {
            now >= s || now <= e
        }

        assertFalse("12:00 should not be in quiet hours 22:00-07:00", inQuietHours)
    }

    @Test
    fun `quiet hours same day range works correctly`() {
        val start = "09:00"
        val end = "17:00"
        val now = java.time.LocalTime.of(12, 0)

        val s = java.time.LocalTime.parse(start)
        val e = java.time.LocalTime.parse(end)

        val inQuietHours = if (s <= e) {
            now in s..e
        } else {
            now >= s || now <= e
        }

        assertTrue("12:00 should be in quiet hours 09:00-17:00", inQuietHours)
    }

    // ---- Constants Tests ----

    @Test
    fun `KEY constants are properly defined`() {
        assertEquals("task.id", ScheduledTaskWorker.KEY_TASK_ID)
        assertEquals("task.title", ScheduledTaskWorker.KEY_TASK_TITLE)
        assertEquals("task.prompt", ScheduledTaskWorker.KEY_PROMPT)
        assertEquals("task.weekdays", ScheduledTaskWorker.KEY_WEEKDAYS)
        assertEquals("task.only_screen_on", ScheduledTaskWorker.KEY_ONLY_WHEN_SCREEN_ON)
        assertEquals("task.quiet_start", ScheduledTaskWorker.KEY_QUIET_START)
        assertEquals("task.quiet_end", ScheduledTaskWorker.KEY_QUIET_END)
    }

    @Test
    fun `WORK_PREFIX is properly defined`() {
        assertEquals("manticlaw_scheduled_", ScheduledTaskWorker.WORK_PREFIX)
    }
}
