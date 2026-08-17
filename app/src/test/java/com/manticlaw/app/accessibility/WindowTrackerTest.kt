package com.manticlaw.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [WindowTracker] — window-state tracking from a11y events.
 *
 * Uses fake [AccessibilityEvent]s (we can't construct real ones in unit tests,
 * so we test the [WindowState] data class + the heuristics directly).
 */
class WindowTrackerTest {

    @Test
    fun `initial state is EMPTY`() {
        val t = WindowTracker()
        assertEquals(WindowTracker.WindowState.EMPTY, t.current)
        assertFalse(t.hasOverlayWindow())
    }

    @Test
    fun `isForeground checks foregroundPackage`() {
        val t = WindowTracker()
        assertTrue(!t.isForeground("com.example"))
    }

    @Test
    fun `clearKeyboard clears the keyboard flag`() {
        val t = WindowTracker()
        t.clearKeyboard()
        assertFalse(t.current.isKeyboardVisible)
    }

    @Test
    fun `clearDialog clears the dialog flag`() {
        val t = WindowTracker()
        t.clearDialog()
        assertFalse(t.current.isDialogVisible)
    }

    @Test
    fun `hasOverlayWindow false when no overlays`() {
        val t = WindowTracker()
        assertFalse(t.hasOverlayWindow())
    }

    @Test
    fun `fresh dialog flag survives staleness filter`() {
        val now = 1_000_000L
        val state = WindowTracker.WindowState.EMPTY.copy(
            isDialogVisible = true,
            dialogVisibleAt = now,
        )
        val effective = state.withoutStaleFlags(now = now + 1_000L, maxAgeMs = 2_000L)
        assertTrue(effective.isDialogVisible)
    }

    @Test
    fun `stale dialog flag is cleared`() {
        val now = 1_000_000L
        val state = WindowTracker.WindowState.EMPTY.copy(
            isDialogVisible = true,
            dialogVisibleAt = now,
        )
        val effective = state.withoutStaleFlags(now = now + 3_000L, maxAgeMs = 2_000L)
        assertFalse(effective.isDialogVisible)
        assertEquals(0L, effective.dialogVisibleAt)
    }

    @Test
    fun `stale keyboard flag is cleared independently of dialog`() {
        val now = 1_000_000L
        val state = WindowTracker.WindowState.EMPTY.copy(
            isDialogVisible = true,
            dialogVisibleAt = now,
            isKeyboardVisible = true,
            keyboardVisibleAt = now,
        )
        val effective = state.withoutStaleFlags(now = now + 3_000L, maxAgeMs = 2_000L)
        // Both flags are old -> both cleared.
        assertFalse(effective.isDialogVisible)
        assertFalse(effective.isKeyboardVisible)
    }

    @Test
    fun `fresh keyboard flag with stale dialog keeps only keyboard`() {
        val now = 1_000_000L
        val state = WindowTracker.WindowState.EMPTY.copy(
            isDialogVisible = true,
            dialogVisibleAt = now,
            isKeyboardVisible = true,
            keyboardVisibleAt = now + 3_000L,
        )
        val effective = state.withoutStaleFlags(now = now + 3_000L, maxAgeMs = 2_000L)
        assertFalse(effective.isDialogVisible)
        assertTrue(effective.isKeyboardVisible)
    }

    @Test
    fun `stale flag with zero timestamp is not cleared`() {
        // dialogVisibleAt == 0 means "never confirmed by a fresh event" —
        // keep the flag as-is (the tracker sets it to 0 when cleared).
        val state = WindowTracker.WindowState.EMPTY.copy(
            isDialogVisible = true,
            dialogVisibleAt = 0L,
        )
        val effective = state.withoutStaleFlags(now = 1_000_000L, maxAgeMs = 2_000L)
        assertTrue(effective.isDialogVisible)
    }

    @Test
    fun `no flags means no copy churn`() {
        val state = WindowTracker.WindowState.EMPTY
        val effective = state.withoutStaleFlags(now = 1_000_000L, maxAgeMs = 2_000L)
        assertEquals(state, effective)
    }
}
