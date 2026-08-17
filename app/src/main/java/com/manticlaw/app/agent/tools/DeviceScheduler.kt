package com.manticlaw.app.agent.tools

import android.content.Context
import android.util.Log
import com.manticlaw.app.accessibility.AccessibilityExecutor
import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.service.ManticlawAccessibilityService
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Unified device-tool surface — one entry point for the agent loop to:
 *   - snapshot the current screen (accessibility tree or screenshot)
 *   - dispatch atomic Android actions (tap, swipe, type, launch, back, home)
 *
 * Delegates to [AccessibilityExecutor] for all operations. The executor
 * coordinates [com.manticlaw.app.accessibility.NodeSearchEngine],
 * [com.manticlaw.app.accessibility.GestureManager],
 * [com.manticlaw.app.accessibility.WindowTracker], and
 * [com.manticlaw.app.accessibility.AccessibilityMetrics] internally.
 *
 * If the a11y service is not connected, calls return gracefully so the
 * agent loop can still reason about screenshots-only fallback (per the
 * Manticlaw "vision fallback & dual-track decisions" feature).
 *
 * CRITICAL FIX (agent not performing tasks): Launch actions now work
 * WITHOUT the accessibility service by using the app Context's
 * PackageManager + startActivity. Previously, if the a11y service wasn't
 * connected, launch() returned false and the agent couldn't open ANY app.
 */
@Singleton
class DeviceScheduler @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val executor: AccessibilityExecutor,
    private val selfHealing: com.manticlaw.app.core.healing.SelfHealingEngine,
    private val visionTapper: com.manticlaw.app.vision.VisionGroundedTapper,
) {

    @Volatile
    var boundService: ManticlawAccessibilityService? = null
        set(value) {
            field = value
            // Keep the executor's service reference in sync so it can
            // dispatch gestures + read the tree.
            executor.service = value
        }

    /**
     * Structured outcome of the most recent dispatch (success + reason +
     * failure class). Replaces the old raw-string field so callers can branch
     * on the failure class (service disconnected vs launch not found vs VLM
     * miss) instead of pattern-matching free text.
     */
    @Volatile
    private var lastOutcome: DispatchOutcome = DispatchOutcome.SUCCESS

    init {
        // Register this scheduler with the executor so the executor can read
        // the bound service via the back-reference (handles the case where
        // the service connects before the executor is wired up).
        executor.deviceScheduler = this
    }

    /** Returns a flat text representation of the current UI tree. */
    suspend fun snapshot(): String {
        val svc = boundService ?: return "(accessibility service not connected)"
        return executor.snapshot()
    }

    /**
     * Synchronous snapshot for non-suspend callers (e.g. [SuccessMonitor.verifyLast]).
     *
     * Runs the snapshot on the accessibility service's main looper via
     * [ManticlawAccessibilityService.snapshotTree], which is already synchronous.
     * Does NOT benefit from the executor's retry / root-recovery logic —
     * callers that need those guarantees should use the suspend [snapshot].
     */
    fun snapshotBlocking(): String {
        val svc = boundService ?: return "(accessibility service not connected)"
        return svc.snapshotTree() ?: "(empty tree)"
    }

    /** Returns the raw bitmap bytes of the latest screenshot, or null. */
    suspend fun screenshot(): ByteArray? = executor.screenshot()

    /**
     * VLM-ANNOTATION WIRE-IN: clickable/focusable elements with screen-space
     * bounds, for overlaying bounding boxes on screenshots before a VLM call
     * (see [com.manticlaw.app.vision.VlmClient.describeWithAnnotation]).
     */
    suspend fun clickableElements(): List<com.manticlaw.app.vision.VlmClient.Annotation> =
        executor.clickableElements()

    /**
     * Tap a UI element by its text or content description — NO coordinates
     * required. Delegates to [AccessibilityExecutor.tapElementByText].
     * [index] disambiguates repeated labels (see the executor).
     * Returns true if a matching element was found and clicked.
     */
    suspend fun tapElementByText(query: String, index: Int? = null): Boolean {
        val svc = boundService ?: run {
            // OUTCOME-PARITY: record the disconnect so lastDispatchFailure()
            // doesn't return a stale failure from an earlier action.
            lastOutcome = DispatchOutcome.failure(
                "accessibility service not connected — enable it in Settings → Accessibility → Manticlaw",
                DispatchOutcome.FailureCategory.SERVICE_DISCONNECTED,
            )
            return false
        }
        // runCatchingCancellable (not runCatching): tapElementByText suspends
        // in waitForStabilization() after the click — a user-stop or step
        // timeout raised mid-wait must propagate, not be swallowed into a
        // false "element not found" result.
        val ok = runCatchingCancellable { executor.tapElementByText(query, index) }.getOrDefault(false)
        // Surface the executor's precise failure (ambiguous candidates,
        // index out of range, ...) to the tool-result layer.
        lastOutcome = if (ok) {
            DispatchOutcome.SUCCESS
        } else {
            DispatchOutcome.failure(executor.consumeLastDispatchFailure())
        }
        return ok
    }

    /**
     * Scroll until an element matching [query] is visible (nested containers
     * included). Returns true when the element is on screen.
     */
    suspend fun scrollToElement(query: String, direction: String = "down", maxSwipes: Int = 8): Boolean {
        val svc = boundService ?: run {
            lastOutcome = DispatchOutcome.failure(
                "accessibility service not connected — enable it in Settings → Accessibility → Manticlaw",
                DispatchOutcome.FailureCategory.SERVICE_DISCONNECTED,
            )
            return false
        }
        return runCatchingCancellable { executor.scrollToElement(query, direction, maxSwipes) }.getOrDefault(false)
    }

    /**
     * Check if a UI element matching [query] exists on the current screen.
     * Does NOT click it — just returns true if found. Used by wait_for_element.
     */
    suspend fun elementExists(query: String): Boolean {
        val svc = boundService ?: run {
            lastOutcome = DispatchOutcome.failure(
                "accessibility service not connected — enable it in Settings → Accessibility → Manticlaw",
                DispatchOutcome.FailureCategory.SERVICE_DISCONNECTED,
            )
            return false
        }
        return runCatching { executor.elementExists(query) }.getOrDefault(false)
    }

    /**
     * Find ALL elements matching [query]. Returns their metadata (text, bounds,
     * TAP coordinates, clickability) so the LLM can choose which to tap.
     */
    suspend fun findAllElements(query: String): List<AccessibilityExecutor.ElementInfo> {
        val svc = boundService ?: run {
            lastOutcome = DispatchOutcome.failure(
                "accessibility service not connected — enable it in Settings → Accessibility → Manticlaw",
                DispatchOutcome.FailureCategory.SERVICE_DISCONNECTED,
            )
            return emptyList()
        }
        return runCatching { executor.findAllElements(query) }.getOrDefault(emptyList())
    }

    /**
     * Get the current foreground package name. Used for app-specific skill profiles.
     */
    fun foregroundPackage(): String? {
        return runCatching { executor.foregroundPackage() }.getOrNull()
    }

    /**
     * Undo the last action — presses BACK to revert the last screen change.
     * If BACK doesn't work (e.g. on the home screen), dispatches HOME.
     */
    suspend fun undoLastAction(): Boolean {
        // Press BACK — this dismisses dialogs, closes keyboards, navigates back.
        val backOk = dispatch(DeviceAction.Back)
        if (backOk) return true
        // If BACK failed, try HOME as a last resort
        return dispatch(DeviceAction.Home)
    }

    /**
     * VLM-based tap: capture a screenshot, ask the vision model to locate
     * the element by description, then tap the returned coordinates.
     *
     * @param description natural-language description (e.g. "shutter button")
     * @param vlm the VLM client (injected by AgenticToolRegistry)
     * @return true if the VLM found the element and the tap landed
     */
    suspend fun tapElementVisual(description: String, vlm: com.manticlaw.app.vision.VlmClient): Boolean {
        val png = screenshot() ?: run {
            lastOutcome = DispatchOutcome.failure("VLM tap: screenshot unavailable")
            return false
        }
        // REAL display size (includes system bars) — app-usable
        // resources.displayMetrics is smaller than the screenshot the VLM
        // actually sees, so bounds checks and the coordinate space must use
        // realMetrics. The prompt also TELLS the VLM the dimensions so it
        // answers in the right space instead of guessing.
        val dm = android.util.DisplayMetrics()
        runCatching {
            @Suppress("DEPRECATION")
            (appContext.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager)
                .defaultDisplay.getRealMetrics(dm)
        }.onFailure { dm.setTo(appContext.resources.displayMetrics) }
        val prompt = "Look at this screenshot (${dm.widthPixels}x${dm.heightPixels} pixels). " +
            "Find the UI element described as: \"$description\". " +
            "Respond with ONLY the tap coordinates in that pixel range as JSON: {\"x\": <number>, \"y\": <number>}. " +
            "If you cannot find it, respond with {\"x\": -1, \"y\": -1}."
        // CANCELLATION-SAFE VLM CALL: the plain runCatching used to swallow
        // CancellationException — a user Stop during the VLM round-trip (the
        // slowest call in the whole agent loop) silently continued past the
        // stop request, so Stop appeared unresponsive. runCatchingCancellable
        // rethrows cancellation so the stop propagates immediately.
        val answer = runCatchingCancellable { vlm.describe(png, prompt) }.getOrNull() ?: run {
            lastOutcome = DispatchOutcome.failure(
                "VLM tap: vision model did not respond",
                DispatchOutcome.FailureCategory.VLM_NOT_FOUND,
            )
            return false
        }
        // Parse x,y from the VLM response
        val xMatch = Regex("\"x\"\\s*:\\s*(-?\\d+)").find(answer)
        val yMatch = Regex("\"y\"\\s*:\\s*(-?\\d+)").find(answer)
        val x = xMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return vlmGroundedFallback(png, description, dm)
        val y = yMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return vlmGroundedFallback(png, description, dm)
        // Strict bounds: valid pixels are 0..width-1 / 0..height-1 (off-by-one
        // was x > width, which let x == width through).
        if (x < 0 || y < 0 || x >= dm.widthPixels || y >= dm.heightPixels) {
            Log.w(
                "DeviceScheduler",
                "VLM returned out-of-bounds tap coordinates ($x, $y) for screen ${dm.widthPixels}x${dm.heightPixels}"
            )
            return vlmGroundedFallback(png, description, dm)
        }
        return dispatch(DeviceAction.Tap(x, y))
    }

    /**
     * VLM-GROUNDED-TAP WIRE-IN: when the VLM's JSON coordinate reply cannot
     * be parsed (or is out of bounds), retry via [VisionGroundedTapper]'s
     * natural-language coordinate protocol before giving up. Previously the
     * tapper had zero callers, so its entire fallback path was dead code.
     */
    private suspend fun vlmGroundedFallback(
        png: ByteArray,
        description: String,
        dm: android.util.DisplayMetrics,
    ): Boolean {
        val gm = executor.gestureManager() ?: return false
        val ok = runCatchingCancellable {
            visionTapper.tapByDescription(png, description, dm.widthPixels, dm.heightPixels, gm)
        }.getOrDefault(false)
        lastOutcome = if (ok) {
            DispatchOutcome.SUCCESS
        } else {
            DispatchOutcome.failure(
                "VLM-grounded tap fallback could not locate '$description'",
                DispatchOutcome.FailureCategory.VLM_NOT_FOUND,
            )
        }
        return ok
    }

    /**
     * Select text in the focused editable field. Uses ACTION_SET_SELECTION.
     */
    suspend fun selectText(start: Int, end: Int): Boolean {
        val svc = boundService ?: run {
            lastOutcome = DispatchOutcome.failure(
                "accessibility service not connected — enable it in Settings → Accessibility → Manticlaw",
                DispatchOutcome.FailureCategory.SERVICE_DISCONNECTED,
            )
            return false
        }
        return runCatching { executor.selectText(start, end) }.getOrDefault(false)
    }

    /**
     * Copy the current selection to the clipboard via ACTION_COPY.
     */
    suspend fun copySelection(): Boolean {
        val svc = boundService ?: run {
            lastOutcome = DispatchOutcome.failure(
                "accessibility service not connected — enable it in Settings → Accessibility → Manticlaw",
                DispatchOutcome.FailureCategory.SERVICE_DISCONNECTED,
            )
            return false
        }
        return runCatching { executor.copySelection() }.getOrDefault(false)
    }

    /**
     * Read the current clipboard text. Returns null if empty or inaccessible.
     */
    fun readClipboard(): String? {
        return runCatching {
            val cm = appContext.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            clip.getItemAt(0).coerceToText(appContext).toString()
        }.getOrNull()
    }

    /**
     * Verify whether the screen changed after an action. Delegates to
     * [AccessibilityExecutor.verifyScreenChanged].
     */
    suspend fun verifyScreenChanged(beforeFingerprint: String): AccessibilityExecutor.VerifyResult {
        return executor.verifyScreenChanged(beforeFingerprint)
    }

    suspend fun dispatch(action: DeviceAction): Boolean {
        // CRITICAL FIX (agent not performing tasks): Launch actions do NOT
        // require the accessibility service — they use PackageManager +
        // startActivity, which work from any Context. Previously, if the a11y
        // service wasn't connected, launch() returned false silently, and the
        // agent couldn't open ANY app — even though launch is the one action
        // that should always work. Now Launch works via the app Context even
        // when the a11y service is off.
        if (action is DeviceAction.Launch) {
            val svc = boundService
            if (svc != null) {
                // A11y service connected — use the executor (which has the
                // knownMap + launchableApps cache + diagnostics).
                return dispatchViaExecutor(action)
            }
            // A11y service NOT connected — use the app Context directly.
            val ok = launchWithoutA11y(action.packageName)
            lastOutcome = if (ok) {
                DispatchOutcome.SUCCESS
            } else {
                DispatchOutcome.failure(
                    "launch('${action.packageName}') failed: no launch intent or deep link found for that app (accessibility service off).",
                    DispatchOutcome.FailureCategory.LAUNCH_FAILED,
                )
            }
            return ok
        }

        val svc = boundService
        if (svc == null) {
            // CRITICAL FIX (agentic tasks not working): log when the a11y
            // service is not connected so the user/developer can see WHY
            // every action returns false. Previously this was a silent
            // return — the agent loop reported "error" to the LLM with no
            // diagnostic, and the user had no idea the accessibility
            // service needed to be enabled in system Settings.
            Log.w(
                "DeviceScheduler",
                "dispatch($action) FAILED: accessibility service not connected. Enable it in Settings → Accessibility → Manticlaw."
            )
            // SELF-HEALING WIRE-IN: surface the disconnect through
            // SelfHealingEngine so its status flow / diagnostics reflect the
            // real service state (previously only the mid-run verifier path
            // ever consulted it, so a cold-start disconnect went unreported).
            runCatching { selfHealing.checkAndHeal() }
            lastOutcome = DispatchOutcome.failure(
                "accessibility service not connected — enable it in Settings → Accessibility → Manticlaw",
                DispatchOutcome.FailureCategory.SERVICE_DISCONNECTED,
            )
            return false
        }
        return dispatchViaExecutor(action)
    }

    /**
     * Launch an app by NAME (e.g. "camera", "reddit", "youtube") or package
     * name, without involving the LLM. Resolves names via the known app map,
     * installed-app label search, and the persistent alias cache.
     *
     * Used by the agent loop's zero-LLM "open X" fast path. Works with or
     * without the accessibility service (launch only needs PackageManager).
     *
     * Returns true if the launch intent was dispatched.
     */
    suspend fun launchAppByName(appName: String): Boolean {
        val svc = boundService
        return if (svc != null) {
            executor.launchPackage(svc, appName)
        } else {
            launchWithoutA11y(appName)
        }
    }

    /**
     * Open a URL in the default browser via an ACTION_VIEW intent. Works
     * WITHOUT the accessibility service (plain startActivity) — this is the
     * backbone of "open this site in chrome and do this things" requests
     * that a structured tool call or a text ACTION line resolves to.
     * Returns false when the URL is invalid or no handler exists.
     */
    suspend fun openUrl(url: String): Boolean {
        val normalized = url.trim()
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            lastOutcome = DispatchOutcome.failure(
                "openUrl: '$url' is not an http(s) URL",
                DispatchOutcome.FailureCategory.UNKNOWN,
            )
            return false
        }
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setData(android.net.Uri.parse(normalized))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            appContext.startActivity(intent)
            lastOutcome = DispatchOutcome.SUCCESS
            true
        }.getOrElse { e ->
            Log.w("DeviceScheduler", "openUrl('$url') failed: ${e.message}")
            lastOutcome = DispatchOutcome.failure(
                "openUrl: no app can handle '$url' (${e.message ?: "no browser installed"})",
                DispatchOutcome.FailureCategory.LAUNCH_FAILED,
            )
            false
        }
    }

    /**
     * Dispatch through the [AccessibilityExecutor] and capture the specific
     * failure reason (gesture rejected, guardrail block, no editable node,
     * etc.) so [lastOutcome] can be surfaced to the LLM in the tool result —
     * the agent recovers intelligently instead of blindly repeating the same
     * doomed action.
     */
    private suspend fun dispatchViaExecutor(action: DeviceAction): Boolean {
        val ok = executor.dispatch(action)
        lastOutcome = if (ok) {
            DispatchOutcome.SUCCESS
        } else {
            DispatchOutcome.failure(executor.consumeLastDispatchFailure())
        }
        return ok
    }

    /** Human-readable reason for the most recent failed dispatch, or null if the last one succeeded. */
    fun lastDispatchFailure(): String? =
        lastOutcome.reason.takeUnless { lastOutcome.success }

    /** Structured outcome of the most recent dispatch (success + failure class). */
    fun lastDispatchOutcome(): DispatchOutcome = lastOutcome

    /**
     * Launch an app by package name WITHOUT requiring the accessibility service.
     * Uses the app Context's PackageManager + startActivity. This is the
     * fallback when the a11y service isn't connected yet (common on first
     * launch or after the user disabled/re-enabled it).
     *
     * CRITICAL FIX (agent not performing tasks): previously launch() required
     * the a11y service, so if the service wasn't connected, the agent couldn't
     * open ANY app — even though launch only needs PackageManager. Now launch
     * works even without the a11y service, so the agent can always open apps.
     * Tap/swipe/type still require the a11y service (they need gesture dispatch
     * + node access), but launch is the most common action and should always work.
     *
     * Returns true if the launch intent was successfully dispatched.
     */
    private fun launchWithoutA11y(packageNameOrAppName: String): Boolean {
        return AppPackageAliasCache.launchApp(appContext, packageNameOrAppName)
    }

    /**
     * Synchronous dispatch for non-suspend callers (BehaviorRecorder replay
     * legacy path). Prefer the suspend [dispatch] for new code.
     *
     * WARNING: This method uses runBlocking internally. DO NOT call from the
     * main/UI thread — it will block the UI and may cause ANR. Only use from
     * background threads (e.g., BehaviorRecorder replay worker).
     *
     * SCROLL NOTE: [DeviceAction.Scroll] is not supported here because it
     * requires the suspend [GestureManager.scroll] path (which reads display
     * metrics asynchronously). Callers using dispatchBlocking should emit
     * [DeviceAction.Swipe] instead with pre-computed coordinates.
     */
    fun dispatchBlocking(action: DeviceAction): Boolean {
        // Fail fast instead of proceeding: the a11y calls below interact with
        // the service's main looper, so runBlocking on the main thread can
        // ANR or outright deadlock — a log line would leave that landmine
        // armed for release builds.
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            "dispatchBlocking called from main thread — use suspend dispatch() instead"
        }
        val svc = boundService ?: run {
            lastOutcome = DispatchOutcome.failure(
                "accessibility service not connected — enable it in Settings → Accessibility → Manticlaw",
                DispatchOutcome.FailureCategory.SERVICE_DISCONNECTED,
            )
            return false
        }
        return when (action) {
            is DeviceAction.Tap -> kotlinx.coroutines.runBlocking { svc.tap(action.x, action.y) }
            is DeviceAction.TapElement -> kotlinx.coroutines.runBlocking {
                executor.tapElementByText(
                    action.query,
                    action.index
                )
            }
            is DeviceAction.Swipe -> kotlinx.coroutines.runBlocking {
                svc.swipe(
                    action.x1,
                    action.y1,
                    action.x2,
                    action.y2
                )
            }
            is DeviceAction.Type -> svc.type(action.text)
            is DeviceAction.Launch -> svc.launch(action.packageName)
            // Scroll and Drag need the suspend executor path (display metrics / gesture manager) — fall
            // back to a no-op here rather than crashing. BehaviorRecorder replay
            // is the only caller and it records Swipe, not Scroll/Drag.
            is DeviceAction.Scroll -> {
                Log.w("DeviceScheduler", "dispatchBlocking does not support Scroll; use dispatch() instead")
                false
            }
            is DeviceAction.Drag -> {
                Log.w("DeviceScheduler", "dispatchBlocking does not support Drag; use dispatch() instead")
                false
            }
            DeviceAction.Back -> svc.back()
            DeviceAction.Home -> svc.home()
            // New action types route through the suspend dispatch path —
            // dispatchBlocking callers are off-main by contract (checked at
            // entry), so a narrow runBlocking bridge is safe.
            is DeviceAction.LongPress,
            is DeviceAction.Wait,
            is DeviceAction.PressEnter,
            is DeviceAction.Recents,
            is DeviceAction.Notifications,
            is DeviceAction.QuickSettings -> kotlinx.coroutines.runBlocking { dispatch(action) }
            DeviceAction.Screenshot -> com.manticlaw.app.service.ScreenCaptureService.latestFrameBytes() != null
            DeviceAction.NoOp -> true
        }
    }

    /**
     * Structured result of a device-action dispatch. [success] mirrors the
     * Boolean return value; [reason] is a human-readable failure detail
     * (null on success); [category] classifies the failure so callers can
     * branch on it without parsing free text.
     */
    data class DispatchOutcome(
        val success: Boolean,
        val reason: String? = null,
        val category: FailureCategory =
            if (success) FailureCategory.SUCCESS else FailureCategory.UNKNOWN,
    ) {
        enum class FailureCategory {
            SUCCESS,
            SERVICE_DISCONNECTED,
            LAUNCH_FAILED,
            VLM_NOT_FOUND,
            UNKNOWN,
        }

        companion object {
            val SUCCESS = DispatchOutcome(success = true)

            fun failure(
                reason: String?,
                category: FailureCategory = FailureCategory.UNKNOWN,
            ) = DispatchOutcome(success = false, reason = reason, category = category)
        }
    }
}
