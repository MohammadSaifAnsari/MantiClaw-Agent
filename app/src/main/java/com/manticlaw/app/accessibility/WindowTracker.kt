package com.manticlaw.app.accessibility

import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tracks the current window state — which package is in the foreground,
 * whether a dialog or keyboard is visible, and whether the notification
 * shade is pulled down.
 *
 * The [ManticlawAccessibilityService] feeds events to this tracker via
 * [onEvent]; the [AccessibilityExecutor] reads the current state via
 * [current] before dispatching actions so it can apply window-specific
 * strategies (e.g. press BACK to dismiss a dialog before tapping).
 *
 * Thread safety: all mutable state is backed by [AtomicReference], so reads
 * from the agent loop (Dispatchers.Default) and writes from the a11y service
 * main looper are race-free.
 */
@Singleton
class WindowTracker @Inject constructor() {

    data class WindowState(
        val foregroundPackage: String?,
        val foregroundActivity: String?,
        val isDialogVisible: Boolean,
        val isKeyboardVisible: Boolean,
        val isNotificationShadeVisible: Boolean,
        val isPictureInPictureVisible: Boolean,
        val activeWindowTitles: List<String>,
        val lastEventTime: Long,
        val lastEventType: Int,
        // STALE-FLAG FIX: the dialog/keyboard flags are sticky (set by
        // heuristic events, cleared only by a later WINDOW_STATE_CHANGED).
        // If the clearing event never arrives (OEM quirk, event dropped,
        // app that doesn't fire state changes), the flag stays true forever
        // and the executor presses BACK before EVERY action — changing the
        // screen under the gesture and causing every device_action to be
        // cancelled ("dispatch rejected"). These timestamps record when each
        // sticky flag was last confirmed by a fresh event, so callers can
        // treat stale flags as cleared. The shade/PiP flags get the same
        // treatment: they are also one-shot heuristics with unreliable
        // clearing events.
        val dialogVisibleAt: Long = 0L,
        val keyboardVisibleAt: Long = 0L,
        val shadeVisibleAt: Long = 0L,
        val pipVisibleAt: Long = 0L,
    ) {
        companion object {
            val EMPTY = WindowState(
                foregroundPackage = null,
                foregroundActivity = null,
                isDialogVisible = false,
                isKeyboardVisible = false,
                isNotificationShadeVisible = false,
                isPictureInPictureVisible = false,
                activeWindowTitles = emptyList(),
                lastEventTime = 0L,
                lastEventType = 0,
            )
        }

        /**
         * Returns a copy with sticky dialog/keyboard flags older than
         * [maxAgeMs] cleared. A flag is "fresh" only while events keep
         * confirming it; once it goes quiet for [maxAgeMs] with no new
         * confirming event, it's treated as stale (the overlay is gone) so
         * callers don't act on phantom dialogs/keyboards.
         */
        fun withoutStaleFlags(now: Long = System.currentTimeMillis(), maxAgeMs: Long = 2000L): WindowState {
            val dialogStale = isDialogVisible && dialogVisibleAt > 0 && now - dialogVisibleAt > maxAgeMs
            val keyboardStale = isKeyboardVisible && keyboardVisibleAt > 0 && now - keyboardVisibleAt > maxAgeMs
            val shadeStale = isNotificationShadeVisible && shadeVisibleAt > 0 && now - shadeVisibleAt > maxAgeMs
            val pipStale = isPictureInPictureVisible && pipVisibleAt > 0 && now - pipVisibleAt > maxAgeMs
            if (!dialogStale && !keyboardStale && !shadeStale && !pipStale) return this
            return copy(
                isDialogVisible = isDialogVisible && !dialogStale,
                isKeyboardVisible = isKeyboardVisible && !keyboardStale,
                isNotificationShadeVisible = isNotificationShadeVisible && !shadeStale,
                isPictureInPictureVisible = isPictureInPictureVisible && !pipStale,
                dialogVisibleAt = if (dialogStale) 0L else dialogVisibleAt,
                keyboardVisibleAt = if (keyboardStale) 0L else keyboardVisibleAt,
                shadeVisibleAt = if (shadeStale) 0L else shadeVisibleAt,
                pipVisibleAt = if (pipStale) 0L else pipVisibleAt,
            )
        }
    }

    private val stateRef = AtomicReference(WindowState.EMPTY)

    /** Current window state — safe to read from any thread. */
    val current: WindowState get() = stateRef.get()

    /**
     * Called by the accessibility service on every [AccessibilityEvent].
     * Extracts window state and atomically updates [current].
     */
    fun onEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        val className = event.className?.toString()
        val type = event.eventType
        val now = System.currentTimeMillis()

        // Heuristic detection of special window states.
        val isKeyboard = type == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            pkg != null && pkg in KEYBOARD_PACKAGES
        // Only WINDOW_STATE_CHANGED counts as the shade itself: heads-up
        // notifications and other SystemUI chatter (TYPE_NOTIFICATION_STATE_CHANGED,
        // TYPE_WINDOW_CONTENT_CHANGED) also carry StatusBar/Shade class names
        // and previously flipped the flag for a false positive that — being
        // sticky — never recovered.
        val isShade = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg == SYSTEM_UI_PACKAGE && (
                className?.contains("StatusBar", ignoreCase = true) == true ||
                    className?.contains("NotificationShade", ignoreCase = true) == true ||
                    className?.contains("Shade", ignoreCase = true) == true
                )
        val isDialog = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            (className?.endsWith("Dialog") == true || className?.endsWith("AlertDialog") == true)
        // PiP detection: AccessibilityEvent.getParcelableData() is deprecated since
        // API 33 and was rarely populated, so the old heuristic never fired. Instead,
        // detect the PiP window via its class name / window title on the event itself
        // (the a11y service surfaces PiP frames whose class/title contains
        // "PictureInPicture"; see AccessibilityService.windows / TYPE_PICTURE_IN_PICTURE).
        val isPip = type == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            (
                className?.contains("PictureInPicture", ignoreCase = true) == true ||
                    event.text?.any { it?.contains("PictureInPicture", ignoreCase = true) == true } == true
                )

        val titles = mutableListOf<String>()
        runCatching {
            event.text?.forEach { t -> if (t.isNotBlank()) titles.add(t.toString()) }
        }

        // S-H2: do the entire read-modify-write inside a single atomic
        // updateAndGet so concurrent events can't interleave (e.g. the sticky
        // dialog/keyboard flags would otherwise race with the post-update
        // clearing pass below). Reads `prev` inside the lambda — never the
        // externally-visible `current`.
        stateRef.updateAndGet { prev ->
            val newActivity = if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && className != null && !className.startsWith("android.widget.") && !className.startsWith("android.view.")) {
                className
            } else {
                prev.foregroundActivity
            }
            // FOREGROUND-PACKAGE FIX: while the soft keyboard is up, the
            // WINDOWS_CHANGED events the keyboard heuristic keys on arrive
            // from the IME package (and the shade/pip events from SystemUI).
            // Recording those as `foregroundPackage` would make the
            // AppGuardrail and app-profile lookups see the IME instead of the
            val pkgChanged = pkg != null && pkg != prev.foregroundPackage && pkg !in KEYBOARD_PACKAGES && pkg != SYSTEM_UI_PACKAGE
            val dialogClosed = pkgChanged || (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && newActivity != prev.foregroundActivity && !isDialog)
            val keyboardClosed = pkgChanged
            val fgPkg = if (pkgChanged) pkg else prev.foregroundPackage
            WindowState(
                foregroundPackage = fgPkg,
                foregroundActivity = newActivity,
                isDialogVisible = if (isDialog) true else (if (dialogClosed) false else prev.isDialogVisible),
                isKeyboardVisible = if (isKeyboard) true else (if (keyboardClosed) false else prev.isKeyboardVisible),
                isNotificationShadeVisible = if (isShade) true else (if (pkgChanged) false else prev.isNotificationShadeVisible),
                isPictureInPictureVisible = if (isPip) true else (if (pkgChanged) false else prev.isPictureInPictureVisible),
                activeWindowTitles = titles,
                lastEventTime = now,
                lastEventType = type,
                dialogVisibleAt = when {
                    isDialog -> now
                    dialogClosed -> 0L
                    else -> prev.dialogVisibleAt
                },
                keyboardVisibleAt = when {
                    isKeyboard -> now
                    keyboardClosed -> 0L
                    else -> prev.keyboardVisibleAt
                },
                shadeVisibleAt = when {
                    isShade -> now
                    pkgChanged -> 0L
                    else -> prev.shadeVisibleAt
                },
                pipVisibleAt = when {
                    isPip -> now
                    pkgChanged -> 0L
                    else -> prev.pipVisibleAt
                },
            )
        }
    }

    /** Manually clear the keyboard-visible flag (e.g. after a BACK press). */
    fun clearKeyboard() {
        stateRef.updateAndGet { it.copy(isKeyboardVisible = false, keyboardVisibleAt = 0L) }
    }

    /** Manually clear the dialog-visible flag. */
    fun clearDialog() {
        stateRef.updateAndGet { it.copy(isDialogVisible = false, dialogVisibleAt = 0L) }
    }

    /** Manually clear the notification-shade flag (e.g. after the agent closed it). */
    fun clearShade() {
        stateRef.updateAndGet { it.copy(isNotificationShadeVisible = false, shadeVisibleAt = 0L) }
    }

    /** True if [packageName] is the current foreground package. */
    fun isForeground(packageName: String): Boolean =
        current.foregroundPackage == packageName

    /** True if any special window (dialog, keyboard, shade, PiP) is visible.
     * Stale flags are cleared first so a dropped clearing event can't keep
     * this true forever. */
    fun hasOverlayWindow(): Boolean {
        val s = current.withoutStaleFlags()
        return s.isDialogVisible || s.isKeyboardVisible ||
            s.isNotificationShadeVisible || s.isPictureInPictureVisible
    }

    companion object {
        private val KEYBOARD_PACKAGES = setOf(
            "com.google.android.inputmethod.latin", // Gboard
            "com.android.inputmethod.latin",
            "com.iflytek.inputmethod",
            "com.sohu.inputmethod.sogou",
            "com.baidu.input",
            "com.tencent.qqpinyin",
            "com.samsung.android.honeyboard", // Samsung One UI keyboard
            "com.samsung.android.honeyboard.sdkview",
            "com.touchtype.swiftkey", // SwiftKey (pre-Microsoft)
            "com.microsoft.swiftkey", // SwiftKey (Microsoft era)
            "com.foresightmobile.quicktype.standalone",
        )
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    }
}
