package com.manticlaw.app.accessibility

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Extension functions for [AccessibilityNodeInfo] that handle the deprecation
 * of [AccessibilityNodeInfo.recycle] on Android API 33+ (Android 13).
 *
 * Starting with API 33, the Android framework manages [AccessibilityNodeInfo]
 * object lifecycles automatically and [recycle] is a no-op that emits a
 * deprecation warning. On API < 33, [recycle] still needs to be called to
 * release the underlying native resource.
 *
 * Usage: replace all `runCatching { node.recycle() }` call sites with
 * `node.safeRecycle()` (or `node?.safeRecycle()` for nullable refs) to
 * eliminate deprecation warnings while preserving correct behavior across
 * all supported API levels.
 */

/**
 * Recycle this node only on API levels where it is still required (< 33).
 *
 * On API 33+ ([Build.VERSION_CODES.TIRAMISU] and above), this is a no-op
 * because the framework manages node lifecycle automatically.
 * Never throws — any recycling error is silently swallowed.
 *
 * For nullable references use Kotlin's safe-call: `node?.safeRecycle()`.
 */
@Suppress("DEPRECATION")
fun AccessibilityNodeInfo.safeRecycle() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        runCatching { this.recycle() }
    }
}
