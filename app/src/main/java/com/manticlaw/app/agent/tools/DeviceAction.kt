package com.manticlaw.app.agent.tools

/**
 * Atomic Android device actions the agent can dispatch.
 *
 * Each variant maps 1:1 to a path in [com.manticlaw.app.accessibility.AccessibilityExecutor.dispatch].
 *
 * [Scroll] is a high-level, direction-based scroll that computes its swipe
 * coordinates from the real screen dimensions at dispatch time. This is
 * preferred over [Swipe] for scrolling because the LLM can say "scroll down"
 * without knowing the exact pixel coordinates of the viewport — which makes
 * it robust across screen sizes, orientations, and multi-window layouts.
 */
sealed class DeviceAction {
    data object NoOp : DeviceAction()
    data class Tap(val x: Int, val y: Int) : DeviceAction()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : DeviceAction()

    /**
     * Drag (long-press then move). Used for drag-and-drop scenarios where a
     * simple swipe isn't enough — the element needs to be "picked up" first.
     * Dispatches a long-press at (x1,y1), holds, moves to (x2,y2), then releases.
     */
    data class Drag(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : DeviceAction()

    /**
     * Directional scroll. [direction] is one of "up"/"down"/"left"/"right"
     * (case-insensitive). [amount] is a fraction of the screen dimension to
     * travel (0.1–0.5); default 0.35 scrolls ~one third of the viewport.
     * [durationSeconds] > 0 executes continuous scrolling for that duration.
     * [intervalSeconds] specifies delay between continuous scrolls (default 2.5s).
     */
    data class Scroll(
        val direction: String,
        val amount: Float = 0.35f,
        val durationSeconds: Int = 0,
        val intervalSeconds: Float = 2.5f,
    ) : DeviceAction()

    data class Type(val text: String) : DeviceAction()

    /**
     * Tap an element by text/description. [index] disambiguates repeated
     * labels (two "OK" buttons): when multiple nodes match [query] the
     * executor refuses to guess and returns the candidate list; the model
     * retries with the 1-based [index] of the intended candidate.
     */
    data class TapElement(val query: String, val index: Int? = null) : DeviceAction()

    /**
     * Press-and-hold. Provide coordinates, or [element] (text/description)
     * which is resolved to the node's center at dispatch time.
     */
    data class LongPress(val x: Int = -1, val y: Int = -1, val element: String? = null) : DeviceAction()

    /** Pause before the next action (spinner, load, animation). Clamped 250..10000ms. */
    data class Wait(val ms: Long) : DeviceAction()

    /** Press Enter on the focused field (IME action), falling back to tapping send/search/go/submit. */
    data object PressEnter : DeviceAction()

    /** Open the recents/app-switcher overview. */
    data object Recents : DeviceAction()

    /** Pull down the notification shade. */
    data object Notifications : DeviceAction()

    /** Open the quick settings panel. */
    data object QuickSettings : DeviceAction()

    data class Launch(val packageName: String) : DeviceAction()
    data object Back : DeviceAction()
    data object Home : DeviceAction()
    data object Screenshot : DeviceAction()
}
