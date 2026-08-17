package com.manticlaw.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.manticlaw.app.accessibility.AccessibilityDiagnostics
import com.manticlaw.app.accessibility.AccessibilityExecutor
import com.manticlaw.app.accessibility.WindowTracker
import com.manticlaw.app.accessibility.safeRecycle
import com.manticlaw.app.agent.tools.DeviceScheduler
import com.manticlaw.app.logging.AgentLogger
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import kotlin.coroutines.resume

/**
 * Manticlaw accessibility service.
 *
 * Implements the "Execution" layer of the Manticlaw four-layer closed loop:
 *   perceive -> plan -> act -> verify
 *
 * The agent loop dispatches all device actions (taps, swipes, text entry,
 * app launches, back/home) through this service via [DeviceScheduler],
 * which delegates to [AccessibilityExecutor].
 *
 * The service itself is intentionally thin — it owns the platform lifecycle
 * (connect/disconnect/event delivery) and exposes raw capabilities (root
 * node, screenshot). All higher-level logic (gesture retry, node search,
 * window tracking, metrics) lives in the executor + its collaborators.
 */
@AndroidEntryPoint
class ManticlawAccessibilityService : AccessibilityService(), AccessibilityExecutor.ManticlawA11yLike {

    @Inject lateinit var scheduler: DeviceScheduler

    @Inject lateinit var agentLogger: com.manticlaw.app.logging.AgentLogger

    @Inject lateinit var diagnostics: AccessibilityDiagnostics

    @Inject lateinit var windowTracker: WindowTracker

    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            instance = this
            scheduler.boundService = this
            if (screenshotExecutor.isShutdown) {
                screenshotExecutor = createScreenshotExecutor()
            }
            diagnostics.setState(AccessibilityDiagnostics.ServiceState.CONNECTED)
            Log.i(TAG, "ManticlawAccessibilityService connected.")
        }.onFailure { Log.e(TAG, "Error in onServiceConnected: ${it.message}", it) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        runCatching {
            windowTracker.onEvent(event)
        }.onFailure { Log.w(TAG, "Error processing accessibility event: ${it.message}") }
    }

    override fun onInterrupt() {
        runCatching {
            Log.w(TAG, "Accessibility interrupted.")
            diagnostics.log("lifecycle", "onInterrupt() called", AccessibilityDiagnostics.DiagnosticEvent.Severity.WARN)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        runCatching {
            if (instance === this) instance = null
            if (scheduler.boundService === this) scheduler.boundService = null
            diagnostics.setState(AccessibilityDiagnostics.ServiceState.DISCONNECTED)
            runCatching { shutdownScreenshotExecutor() }
        }
        return true // Request onRebind when reconnected
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        runCatching {
            instance = this
            scheduler.boundService = this
            if (screenshotExecutor.isShutdown) {
                screenshotExecutor = createScreenshotExecutor()
            }
            diagnostics.setState(AccessibilityDiagnostics.ServiceState.CONNECTED)
            Log.i(TAG, "ManticlawAccessibilityService rebound.")
        }.onFailure { Log.e(TAG, "Error in onRebind: ${it.message}", it) }
    }

    override fun onDestroy() {
        runCatching {
            if (instance === this) instance = null
            if (scheduler.boundService === this) scheduler.boundService = null
            diagnostics.setState(AccessibilityDiagnostics.ServiceState.DISCONNECTED)
            runCatching { shutdownScreenshotExecutor() }
        }
        super.onDestroy()
    }

    // ---- Raw capabilities exposed to AccessibilityExecutor ----
    // The executor calls these via the ManticlawA11yLike interface + direct casts.

    /** Build a flat text representation of the current accessibility tree. */
    fun snapshotTree(): String? {
        val root = rootInActiveWindow ?: return null
        try {
            val sb = StringBuilder()
            appendNode(sb, root, 0)
            return sb.toString()
        } finally {
            root.safeRecycle()
        }
    }

    private fun appendNode(sb: StringBuilder, node: AccessibilityNodeInfo?, depth: Int) {
        if (node == null || depth > 50) return

        // OPTIMIZATION: Prune non-interactive nodes early to reduce tree size
        // and improve performance on complex layouts.
        val isInteractive = runCatching {
            node.isClickable || node.isScrollable || node.isEditable ||
                node.isFocusable || node.isLongClickable
        }.getOrDefault(false)

        // Skip deep non-interactive nodes (depth > 30) unless they're interactive
        if (depth > 30 && !isInteractive) return

        // Stale-node guard: every AccessibilityNodeInfo field access can throw
        // NPE / IllegalStateException if the underlying window changes mid-
        // traversal (common during animations). Wrap each access in runCatching
        // and bail out gracefully if the node is gone.
        val pad = "  ".repeat(depth.coerceAtMost(8))
        val cls = runCatching { node.className?.toString()?.substringAfterLast('.') }.getOrNull() ?: "?"
        val rawText = runCatching { node.text?.toString().orEmpty() }.getOrNull().orEmpty()
        // PRIVACY: Filter sensitive fields before including in accessibility tree.
        // Password inputs, OTP fields, and other security-sensitive UI elements
        // should not be exposed to the agent or logged.
        val text = filterSensitiveText(rawText, node)
        val rawId = runCatching { node.viewIdResourceName }.getOrNull()
        val id = if (rawId != null) agentLogger.rebindRef(rawId, packageName) ?: rawId else ""
        sb.append("$pad- $cls")
        if (id.isNotBlank()) sb.append(" id=$id")
        if (text.isNotBlank()) sb.append(" text=\"$text\"")
        val clickable = runCatching { node.isClickable }.getOrDefault(false)
        val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
        if (clickable) sb.append(" [clickable]")
        if (scrollable) sb.append(" [scrollable]")
        if (clickable || scrollable) {
            val rect = Rect()
            runCatching { node.getBoundsInScreen(rect) }
            sb.append(" bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}]")
        }
        sb.appendLine()

        // OPTIMIZATION: Adaptive child capping based on depth and interactivity
        // shallower nodes get full treatment, deeper nodes get capped earlier
        val childCap = if (depth < 10) 200 else if (depth < 20) 100 else 50
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        val children = ArrayList<AccessibilityNodeInfo>(minOf(childCount, childCap))
        for (i in 0 until childCount) {
            if (children.size >= childCap) {
                sb.append("$pad  ... (${childCount - childCap} more children truncated)\n")
                break
            }
            runCatching { node.getChild(i) }.getOrNull()?.let { children.add(it) }
        }
        children.forEach { appendNode(sb, it, depth + 1) }
        children.forEach { it.safeRecycle() }
    }

    /**
     * Filter sensitive text from accessibility nodes.
     *
     * Detects password fields, OTP inputs, and other security-sensitive UI
     * elements by checking:
     * 1. Node class name (e.g., "AppCompatEditText" with password input type)
     * 2. View ID resource names containing "password", "pin", "otp", "secret"
     * 3. Content description hints like "password", "confirm", "verification"
     *
     * Returns "[FILTERED]" for sensitive content, preserving the tree structure
     * without exposing credentials to the agent or logs.
     */
    private fun filterSensitiveText(rawText: String, node: AccessibilityNodeInfo): String {
        if (rawText.isBlank()) return rawText

        try {
            // Check if this is a password/secret input field
            val isPasswordField = runCatching {
                val className = node.className?.toString().orEmpty()
                val viewId = node.viewIdResourceName.orEmpty()
                val contentDesc = node.contentDescription?.toString().orEmpty()

                // Direct password/secret indicators in view ID or content
                // description. Deliberately excludes generic words like
                // "auth" (matches author-name fields, login email fields)
                // and "confirm" (matches booking/confirmation note fields):
                // redacting those blanked large classes of legitimate
                // editable inputs from the agent's snapshots.
                val sensitiveKeywords = listOf(
                    "password", "passwd", "pin", "otp",
                    "secret", "credential", "token", "verification"
                )

                val hasSensitiveId = sensitiveKeywords.any { keyword ->
                    viewId.contains(keyword, ignoreCase = true) ||
                        contentDesc.lowercase().contains(keyword)
                }

                // EditText with password input type
                val isEditText = className.contains("EditText", ignoreCase = true) ||
                    className.contains("TextInput", ignoreCase = true)

                // S-H6: check isPassword independently of isEditText — a
                // non-EditText node (e.g. a TextView showing a masked OTP)
                // can still report isPassword=true, and we must redact it.
                val isPassword = runCatching { node.isPassword }.getOrDefault(false)
                val isPasswordField = isPassword || (isEditText && hasSensitiveId)

                isPasswordField
            }.getOrNull() ?: false

            if (isPasswordField) {
                return "[FILTERED]"
            }
        } catch (_: Exception) {
            // If we can't determine sensitivity, preserve the text
        }

        return rawText.take(80)
    }

    /**
     * Suspend tap — uses suspendCancellableCoroutine to avoid blocking the
     * calling thread. The GestureResultCallback resumes the continuation.
     *
     * S-M7: wrapped in a 800ms timeout so a stuck callback (e.g. service
     * lost the gesture mid-flight) doesn't hang the agent loop. Returns
     * false on timeout, matching the onCancelled semantics.
     */
    suspend fun tap(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 100)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return withTimeoutOrNull(800L) {
            suspendCancellableCoroutine { cont ->
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gesture: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }
                        override fun onCancelled(gesture: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    handler
                )
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    /**
     * Suspend swipe — uses suspendCancellableCoroutine to avoid blocking the
     * calling thread. The GestureResultCallback resumes the continuation.
     *
     * S-M7: wrapped in a 800ms timeout — see [tap] for rationale.
     */
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 250)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return withTimeoutOrNull(800L) {
            suspendCancellableCoroutine { cont ->
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gesture: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }
                        override fun onCancelled(gesture: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    handler
                )
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    fun type(text: String): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return false
        return try {
            var focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (focused == null) {
                focused = findFirstEditable(root)
                if (focused != null) {
                    runCatching { focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                }
            }
            if (focused == null) {
                runCatching { root.safeRecycle() }
                return false
            }
            val args = android.os.Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = runCatching {
                focused.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    args
                )
            }.getOrDefault(false)
            if (focused !== root) {
                runCatching { focused.safeRecycle() }
            }
            runCatching { root.safeRecycle() }
            ok
        } catch (e: Exception) {
            Log.w(TAG, "type('$text') failed: ${e.message}")
            runCatching { root.safeRecycle() }
            false
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 50) return null
        if (runCatching { node.isEditable }.getOrDefault(false)) return node
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val found = findFirstEditable(child, depth + 1)
            if (found != null) {
                // Recycle the child if it's not the found node.
                if (found !== child) child.safeRecycle()
                return found
            }
            child.safeRecycle()
        }
        return null
    }

    fun back(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun home(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun launch(packageName: String): Boolean {
        return try {
            val pm = packageManager
            val intent = pm.getLaunchIntentForPackage(packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "launch($packageName) failed: ${e.message}")
            false
        }
    }

    /**
     * Capture a screenshot as PNG bytes (suspend, via the a11y API).
     * Implements [AccessibilityExecutor.ManticlawA11yLike].
     */
    override suspend fun screenshot(): ByteArray? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext null
        withTimeoutOrNull(3_000) {
            suspendCancellableCoroutine { cont ->
                inFlightScreenshots.incrementAndGet()
                try {
                    takeScreenshot(
                        DisplayId,
                        screenshotExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                try {
                                    // Guard: caller may have cancelled the coroutine before
                                    // the callback fires. Resume only if still active.
                                    if (!cont.isActive) {
                                        return
                                    }
                                    val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                    if (hw != null) {
                                        val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
                                        hw.recycle()
                                        if (sw != null) {
                                            val out = java.io.ByteArrayOutputStream()
                                            sw.compress(Bitmap.CompressFormat.PNG, 100, out)
                                            sw.recycle()
                                            if (cont.isActive) cont.resume(out.toByteArray())
                                            return@onSuccess
                                        }
                                    }
                                    if (cont.isActive) cont.resume(null)
                                } finally {
                                    screenshot.hardwareBuffer.close()
                                    releaseScreenshotSlot()
                                }
                            }
                            override fun onFailure(errorCode: Int) {
                                Log.w(TAG, "takeScreenshot failed: errorCode=$errorCode")
                                releaseScreenshotSlot()
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                } catch (e: Throwable) {
                    Log.w(TAG, "takeScreenshot dispatch failed: ${e.message}")
                    releaseScreenshotSlot()
                    if (cont.isActive) cont.resume(null)
                }
                cont.invokeOnCancellation { /* nothing to clean up — the callback handles resources */ }
            }
        }
    }

    private fun createScreenshotExecutor(): java.util.concurrent.ExecutorService =
        java.util.concurrent.ThreadPoolExecutor(
            1,
            1,
            0L,
            java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.LinkedBlockingQueue(),
            { r -> Thread(r, "ManticlawA11yScreenshot").apply { isDaemon = true } },
        ) { _, _ ->
            // The framework dispatches screenshot callbacks through this
            // executor on a binder thread. If the pool is already shut down
            // when a late callback arrives, the default AbortPolicy would
            // throw RejectedExecutionException there and crash the process;
            // dropping it is safe because the caller's withTimeoutOrNull
            // resumes with null.
            Log.w(TAG, "Dropping late screenshot callback: executor already shut down")
        }

    private var screenshotExecutor = createScreenshotExecutor()

    // In-flight takeScreenshot requests: shutdown is deferred while any is
    // pending so the framework can still deliver its callback.
    private val inFlightScreenshots = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile private var screenshotShutdownPending = false

    private fun shutdownScreenshotExecutor() {
        if (inFlightScreenshots.get() == 0) {
            runCatching { shutdownScreenshotExecutor() }
        } else {
            screenshotShutdownPending = true
        }
    }

    private fun releaseScreenshotSlot() {
        if (inFlightScreenshots.decrementAndGet() == 0 && screenshotShutdownPending) {
            screenshotShutdownPending = false
            runCatching { shutdownScreenshotExecutor() }
        }
    }

    companion object {
        private const val TAG = "ManticlawA11y"
        private const val DisplayId = 0 // default display

        @Volatile
        var instance: ManticlawAccessibilityService? = null

        /** True if the user has enabled this service in system settings. */
        fun isEnabled(ctx: Context): Boolean {
            val enabled = android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val target = ctx.packageName + "/" + ManticlawAccessibilityService::class.java.name
            return enabled.split(":").any { it.equals(target, ignoreCase = true) }
        }

        fun openSettings(ctx: Context) {
            val i = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
        }
    }
}
