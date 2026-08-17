package com.manticlaw.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.manticlaw.app.agent.tools.DeviceAction
import com.manticlaw.app.agent.tools.DeviceScheduler
import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.guardrail.AppGuardrail
import com.manticlaw.app.logging.AgentLogger
import kotlinx.coroutines.delay
import javax.inject.Inject
import javax.inject.Singleton

/**
 * High-level executor for all accessibility operations.
 *
 * This is the production-grade replacement for the ad-hoc tap/swipe/type
 * methods that lived directly on [ManticlawAccessibilityService]. It coordinates:
 *
 *   - [NodeSearchEngine] for leak-safe, depth-bounded tree traversal.
 *   - [GestureManager] for reliable, retryable gesture dispatch.
 *   - [WindowTracker] for dialog/keyboard/shade awareness.
 *   - [AccessibilityDiagnostics] + [AccessibilityMetrics] for observability.
 *
 * The executor is a [Singleton] injected into [DeviceScheduler], which
 * delegates to it when the a11y service is connected. When the service is
 * NOT connected, the executor returns graceful failures so the agent loop
 * can fall back to vision.
 *
 * Every method:
 *   1. Checks window state (dismisses dialogs/keyboard if they'd block the action).
 *   2. Retries on transient failure per [AccessibilityRetryPolicy].
 *   3. Times the operation and records it in [AccessibilityMetrics].
 *   4. Logs diagnostic events to [AccessibilityDiagnostics].
 *   5. Never leaks [AccessibilityNodeInfo] objects — the [NodeSearchEngine]
 *      recycles every node it touches (except roots owned by the caller and
 *      returned targets owned by the caller).
 */
@Singleton
class AccessibilityExecutor @Inject constructor(
    private val diagnostics: AccessibilityDiagnostics,
    private val metrics: AccessibilityMetrics,
    private val windowTracker: WindowTracker,
    private val logger: AgentLogger,
    private val searchEngine: NodeSearchEngine,
) {

    /** The bound accessibility service, set by [DeviceScheduler] on connect. */
    @Volatile
    var service: AccessibilityService? = null

    /** The bound scheduler, used to read the `boundService` field. */
    @Volatile
    var deviceScheduler: DeviceScheduler? = null

    private fun svc(): AccessibilityService? = service ?: deviceScheduler?.boundService

    /**
     * Per-session failure reasons for the most recent dispatch, keyed by the
     * [com.manticlaw.app.agent.tools.DispatchSessionId] carried in the calling
     * coroutine's context. A single @Volatile field interleaved reasons
     * between two CONCURRENT sessions dispatching through this singleton
     * executor; keyed storage keeps each session's diagnostic its own.
     * Consumed by [DeviceScheduler] so the agent tool result can tell the
     * LLM exactly WHY an action was rejected (instead of the generic
     * dead-end "action rejected" message that made the agent blindly repeat
     * doomed gestures).
     */
    private val dispatchFailures = java.util.concurrent.ConcurrentHashMap<String, String>()

    private suspend fun failureKey(): String =
        kotlin.coroutines.coroutineContext[com.manticlaw.app.agent.tools.DispatchSessionId.Key]?.id ?: "global"

    /** Capture the failure reason for the current dispatch. */
    private suspend fun recordDispatchFailure(reason: String) {
        dispatchFailures[failureKey()] = reason
    }

    /** True when the current session already recorded a failure reason. */
    private suspend fun hasDispatchFailure(): Boolean = dispatchFailures.containsKey(failureKey())

    /** Clear the current session's failure reason (start of each dispatch). */
    private suspend fun clearDispatchFailure() {
        dispatchFailures.remove(failureKey())
    }

    /** Read and clear the failure reason for the calling session. */
    suspend fun consumeLastDispatchFailure(): String? =
        dispatchFailures.remove(failureKey())

    // S-L4: reuse a single GestureManager per bound service instance so the
    // totalGestures / successfulGestures / cancelledGestures / timedOutGestures
    // counters accumulate across dispatches instead of resetting to zero on
    // every tap/swipe. Re-creates the manager only when the underlying service
    // reference changes (connect/disconnect cycle).
    @Volatile private var gmForService: AccessibilityService? = null

    @Volatile private var gmCache: GestureManager? = null

    @Synchronized
    private fun gestureManager(svc: AccessibilityService): GestureManager {
        val cached = gmCache
        if (cached != null && gmForService === svc) return cached
        val gm = GestureManager(svc, policy = AccessibilityRetryPolicy.Default)
        gmForService = svc
        gmCache = gm
        return gm
    }

    /**
     * VLM-TAP WIRE-IN: expose the cached [GestureManager] for the bound
     * service so coordinate-based fallbacks (e.g.
     * [com.manticlaw.app.vision.VisionGroundedTapper]) can dispatch physical
     * gestures without re-creating a manager (which would reset its counters).
     */
    fun gestureManager(): GestureManager? {
        val svc = svc() ?: return null
        return gestureManager(svc)
    }

    /**
     * VLM-ANNOTATION WIRE-IN: collect clickable/focusable nodes from the
     * current screen with their screen-space bounds, for overlaying bounding
     * boxes on screenshots before a VLM call (see
     * [com.manticlaw.app.vision.VlmClient.describeWithAnnotation]). Best-effort
     * — returns at most [limit] annotations, empty list on any failure
     * (service disconnected, no root, no nodes).
     */
    suspend fun clickableElements(limit: Int = 20): List<com.manticlaw.app.vision.VlmClient.Annotation> {
        val svc = svc() ?: return emptyList()
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return emptyList()
        return runCatching {
            val nodes = searchEngine.findAll(root) { it.isClickable || it.isFocusable }
            try {
                nodes.asSequence()
                    .map { node ->
                        val bounds = android.graphics.Rect()
                        node.getBoundsInScreen(bounds)
                        com.manticlaw.app.vision.VlmClient.Annotation(
                            left = bounds.left,
                            top = bounds.top,
                            right = bounds.right,
                            bottom = bounds.bottom,
                            x = bounds.centerX(),
                            y = bounds.centerY(),
                            label = node.text?.toString()
                                ?: node.contentDescription?.toString()
                                ?: node.viewIdResourceName ?: "element",
                        )
                    }
                    .filter { it.right > it.left && it.bottom > it.top }
                    .take(limit)
                    .toList()
            } finally {
                searchEngine.recycleAll(nodes)
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Check if a UI element matching [query] exists on the current screen.
     * Does NOT click it — just returns true if found. Uses the same 5-pass
     * matching strategy as [tapElementByText].
     */
    suspend fun elementExists(query: String): Boolean {
        val svc = svc() as? AccessibilityService ?: return false
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        val target = try {
            findNodeByText(root, query)
        } finally {
            root.safeRecycle()
        }
        val exists = target != null
        if (target !== root) target?.safeRecycle()
        return exists
    }

    /**
     * Find ALL UI elements matching [query] and return their metadata as a
     * list of [ElementInfo]. Used by the find_elements tool so the LLM can
     * see all matching elements and choose which one to tap.
     *
     * Each [ElementInfo] includes: text, content-description, view ID,
     * bounds, center coordinates (TAP target), and whether it's clickable.
     */
    suspend fun findAllElements(query: String): List<ElementInfo> {
        val svc = svc() as? AccessibilityService ?: return emptyList()
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return emptyList()
        try {
            val q = query.trim().lowercase()
            if (q.isBlank()) return emptyList()
            val results = mutableListOf<ElementInfo>()
            val allNodes = searchEngine.findAll(root) { node ->
                runCatching {
                    val text = node.text?.toString().orEmpty()
                    val desc = node.contentDescription?.toString().orEmpty()
                    val id = node.viewIdResourceName.orEmpty()
                    text.lowercase().contains(q) ||
                        desc.lowercase().contains(q) ||
                        id.lowercase().contains(q)
                }.getOrDefault(false)
            }
            for (node in allNodes) {
                val rect = android.graphics.Rect()
                runCatching { node.getBoundsInScreen(rect) }
                val info = ElementInfo(
                    text = runCatching { node.text?.toString().orEmpty() }.getOrDefault(""),
                    contentDescription = runCatching { node.contentDescription?.toString().orEmpty() }.getOrDefault(""),
                    viewId = runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault(""),
                    bounds = intArrayOf(rect.left, rect.top, rect.right, rect.bottom),
                    centerX = (rect.left + rect.right) / 2,
                    centerY = (rect.top + rect.bottom) / 2,
                    isClickable = runCatching { node.isClickable }.getOrDefault(false),
                    isEditable = runCatching { node.isEditable }.getOrDefault(false),
                    isScrollable = runCatching { node.isScrollable }.getOrDefault(false),
                )
                results.add(info)
                node.safeRecycle()
            }
            return results
        } finally {
            root.safeRecycle()
        }
    }

    /** Metadata about a UI element, returned by [findAllElements]. */
    data class ElementInfo(
        val text: String,
        val contentDescription: String,
        val viewId: String,
        val bounds: IntArray,
        val centerX: Int,
        val centerY: Int,
        val isClickable: Boolean,
        val isEditable: Boolean,
        val isScrollable: Boolean,
    )

    /**
     * Get the current foreground package name. Used by app-specific skill
     * profiles to look up known view IDs for the active app.
     */
    fun foregroundPackage(): String? {
        val svc = svc() as? AccessibilityService ?: return null
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return null
        try {
            return root.packageName?.toString()
        } finally {
            root.safeRecycle()
        }
    }

    /**
     * Select text in the focused editable field. Uses ACTION_SET_SELECTION
     * with the given character range.
     */
    suspend fun selectText(start: Int, end: Int): Boolean {
        val svc = svc() as? AccessibilityService ?: return false
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        var target: AccessibilityNodeInfo? = null
        try {
            target = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (target == null) {
                target = searchEngine.findFirst(root, searchEngine.editable)
            }
            if (target == null) return false
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
            }
            return runCatching {
                target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
            }.getOrDefault(false)
        } finally {
            if (target !== root) target?.safeRecycle()
            root.safeRecycle()
        }
    }

    /**
     * Copy the current selection to the clipboard via ACTION_COPY on the
     * focused field.
     */
    suspend fun copySelection(): Boolean {
        val svc = svc() as? AccessibilityService ?: return false
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        var target: AccessibilityNodeInfo? = null
        try {
            target = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (target == null) {
                target = searchEngine.findFirst(root, searchEngine.editable)
            }
            if (target == null) return false
            // Select all first, then copy
            val selectAllArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, Int.MAX_VALUE)
            }
            runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectAllArgs) }
            return runCatching {
                target.performAction(AccessibilityNodeInfo.ACTION_COPY)
            }.getOrDefault(false)
        } finally {
            if (target !== root) target?.safeRecycle()
            root.safeRecycle()
        }
    }

    /**
     * Find a node by text/content-description/view-ID match. 5-pass matching:
     *   1. Exact text match (case-insensitive)
     *   2. Exact content-description match
     *   3. Text contains query
     *   4. Content-description contains query
     *   5. View ID resource name contains query (e.g. "shutter_btn" matches "shutter")
     * Returns the node (caller owns it) or null.
     */
    private fun findNodeByText(root: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        val q = query.trim().lowercase()
        if (q.isBlank()) return null
        val targetIndex = if (q.startsWith(
                "#"
            )
        ) {
            q.drop(
                1
            ).toIntOrNull()
        } else if (q.startsWith("[#") && q.endsWith("]")) {
            q.drop(
                2
            ).dropLast(1).toIntOrNull()
        } else {
            null
        }
        if (targetIndex != null && targetIndex > 0) {
            var currIndex = 0
            searchEngine.findFirst(root) { node ->
                val interactive = runCatching { node.isClickable || node.isEditable }.getOrDefault(false)
                if (interactive) {
                    currIndex++
                    currIndex == targetIndex
                } else {
                    false
                }
            }?.let { return it }
        }
        // Pass 1: exact text
        searchEngine.findFirst(root) { node ->
            runCatching { node.text?.toString()?.equals(query, ignoreCase = true) == true }.getOrDefault(false)
        }?.let { return it }
        // Pass 2: exact content-description
        searchEngine.findFirst(root) { node ->
            runCatching { node.contentDescription?.toString()?.equals(query, ignoreCase = true) == true }.getOrDefault(
                false
            )
        }?.let { return it }
        // Pass 3: text contains
        searchEngine.findFirst(root) { node ->
            runCatching { node.text?.toString()?.lowercase()?.contains(q) == true }.getOrDefault(false)
        }?.let { return it }
        // Pass 4: content-description contains
        searchEngine.findFirst(root) { node ->
            runCatching { node.contentDescription?.toString()?.lowercase()?.contains(q) == true }.getOrDefault(false)
        }?.let { return it }
        // Pass 5: view ID resource name contains (multi-language fallback)
        searchEngine.findFirst(root) { node ->
            runCatching {
                node.viewIdResourceName?.lowercase()?.contains(q) == true
            }.getOrDefault(false)
        }?.let { return it }
        return null
    }

    /**
     * Tap a UI element by its text or content description — NO coordinates
     * required.
     *
     * DISAMBIGUATION: when several nodes match [query] (two "OK" buttons),
     * the executor does NOT guess — it records the candidates and returns
     * false; the model retries with the 1-based [index] of the intended
     * candidate. Previously the DFS-first match silently tapped whatever came
     * first in tree order, which was frequently the wrong button.
     *
     * If a non-clickable node matches, we walk UP to the nearest clickable
     * ancestor and click that (common pattern: a TextView inside a clickable
     * FrameLayout).
     *
     * Returns true if a matching node was found AND clicked.
     */
    suspend fun tapElementByText(query: String, index: Int? = null): Boolean {
        val svc = svc() as? AccessibilityService ?: return false
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        try {
            if (query.isBlank()) return false
            // Clear any stale reason from a previous call, like dispatch()
            // does — otherwise a not-found failure could surface the
            // previous call's "index out of range" message.
            clearDispatchFailure()

            val matches = findMatchingNodes(root, query)
            if (matches.size > 1 && index == null) {
                val candidates = matches.take(5)
                    .mapIndexed { i, n -> describeCandidate(i + 1, n) }
                    .joinToString("; ")
                Log.w(TAG, "tap_element('$query') ambiguous — ${matches.size} matches, refusing to guess")
                recordDispatchFailure(
                    "tap_element('$query') is ambiguous: ${matches.size} elements match. " +
                        "Candidates (retry with 'index'): $candidates"
                )
                searchEngine.recycleAll(matches)
                return false
            }

            val picked: AccessibilityNodeInfo? = when {
                matches.isEmpty() -> null
                index != null -> matches.getOrNull(index - 1).also {
                    if (it == null) {
                        recordDispatchFailure(
                            "tap_element('$query'): index $index is out of range — ${matches.size} elements match. " +
                                "Candidates: " + matches.take(5).mapIndexed { i, n -> describeCandidate(i + 1, n) }.joinToString("; ")
                        )
                    }
                }
                else -> matches.first()
            }

            if (picked == null) {
                searchEngine.recycleAll(matches)
                // Out-of-range / zero / negative index: the reason is recorded
                // above and MUST fail — falling through to the legacy matcher
                // would silently tap the first match and report success.
                if (index != null) return false
                // No multi-match at all: the legacy single matcher additionally
                // handles '#N' snapshot-index addressing.
                val legacy = findNodeByText(root, query) ?: run {
                    Log.i(TAG, "tapElementByText('$query'): no matching node found")
                    return false
                }
                return clickNodeChain(svc, root, legacy)
            }

            val rest = matches.filter { it !== picked }
            val ok = clickNodeChain(svc, root, picked)
            searchEngine.recycleAll(rest)
            return ok
        } finally {
            root.safeRecycle()
        }
    }

    /**
     * All nodes matching [query] under the 5-pass priority (exact text →
     * exact desc → text contains → desc contains → viewId contains). Nodes
     * from the first non-empty pass only, in tree order. Caller owns the
     * returned nodes. '#N' index queries return empty (handled by
     * [findNodeByText]).
     */
    private fun findMatchingNodes(root: AccessibilityNodeInfo, query: String): List<AccessibilityNodeInfo> {
        val q = query.trim().lowercase()
        if (q.isBlank() || q.startsWith("#")) return emptyList()
        val passes: List<(AccessibilityNodeInfo) -> Boolean> = listOf(
            { node ->
                runCatching { node.text?.toString()?.equals(query, ignoreCase = true) == true }.getOrDefault(
                    false
                )
            },
            { node ->
                runCatching { node.contentDescription?.toString()?.equals(query, ignoreCase = true) == true }.getOrDefault(
                    false
                )
            },
            { node -> runCatching { node.text?.toString()?.lowercase()?.contains(q) == true }.getOrDefault(false) },
            { node ->
                runCatching { node.contentDescription?.toString()?.lowercase()?.contains(q) == true }.getOrDefault(
                    false
                )
            },
            { node -> runCatching { node.viewIdResourceName?.lowercase()?.contains(q) == true }.getOrDefault(false) },
        )
        for (pass in passes) {
            val found = searchEngine.findAll(root, pass)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    /** One-line candidate description for ambiguity messages. */
    private fun describeCandidate(position: Int, node: AccessibilityNodeInfo): String {
        val text = runCatching { node.text?.toString()?.take(40) }.getOrNull().orEmpty()
        val desc = runCatching { node.contentDescription?.toString()?.take(40) }.getOrNull().orEmpty()
        val label = text.ifBlank { desc }.ifBlank { runCatching { node.viewIdResourceName }.getOrNull().orEmpty() }
        val rect = android.graphics.Rect()
        runCatching { node.getBoundsInScreen(rect) }
        return "#$position '$label' bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}]"
    }

    /**
     * Click [node] (ownership transferred; recycled here unless it IS [root]).
     * Walks up to a clickable ancestor when the node itself isn't clickable,
     * then gestures at the node's center, falling back to focus+ACTION_CLICK.
     */
    private suspend fun clickNodeChain(
        svc: AccessibilityService,
        root: AccessibilityNodeInfo,
        node: AccessibilityNodeInfo,
    ): Boolean {
        var target = node
        if (!runCatching { target.isClickable }.getOrDefault(false)) {
            var ancestor = runCatching { target.parent }.getOrNull()
            var hops = 0
            while (ancestor != null && hops < 5) {
                val isClickable = runCatching { ancestor.isClickable }.getOrDefault(false)
                if (isClickable) {
                    // Guard: the matcher can theoretically hand back the
                    // window root, which the caller's finally owns.
                    if (node !== root) node.safeRecycle()
                    target = ancestor
                    break
                }
                val next = runCatching { ancestor.parent }.getOrNull()
                ancestor.safeRecycle()
                ancestor = next
                hops++
            }
            if (target !== ancestor) {
                ancestor?.safeRecycle()
            }
        }

        val bounds = android.graphics.Rect()
        runCatching { target.getBoundsInScreen(bounds) }
        val cx = bounds.centerX()
        val cy = bounds.centerY()

        val ok = if (cx > 0 && cy > 0) {
            val gestureOk = gestureManager(svc).tap(cx, cy)
            if (gestureOk) true else performClickWithFocus(target)
        } else {
            performClickWithFocus(target)
        }
        if (target !== root) target.safeRecycle()
        if (ok) {
            Log.i(TAG, "tapElementByText: clicked at ($cx,$cy)")
            waitForStabilization()
        }
        return ok
    }

    /** Center coordinates of the first node matching [query], or null. */
    private fun resolveElementCenter(svc: AccessibilityService, query: String): Pair<Int, Int>? {
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return null
        try {
            val node = findNodeByText(root, query) ?: return null
            val bounds = android.graphics.Rect()
            runCatching { node.getBoundsInScreen(bounds) }
            val center = bounds.centerX() to bounds.centerY()
            node.safeRecycle()
            return center.takeIf { it.first > 0 && it.second > 0 }
        } finally {
            root.safeRecycle()
        }
    }

    /**
     * Scroll until an element matching [query] is visible in the viewport.
     * Structure is search → scroll → re-search: virtualized containers
     * (RecyclerView / LazyColumn) don't materialize off-screen items in the
     * accessibility tree, so the FIRST search usually misses and the scroll
     * must happen anyway. Scrolls the element's nearest scrollable ANCESTOR
     * via ACTION_SCROLL_FORWARD/BACKWARD — unlike a blind centered fling this
     * hits nested lists, horizontal pagers and small scroll areas — with a
     * centered directional swipe as fallback. Returns true once the element
     * is on screen, false when the container's edge is reached first.
     */
    suspend fun scrollToElement(query: String, direction: String = "down", maxSwipes: Int = 8): Boolean {
        val svc = svc() as? AccessibilityService ?: return false
        val (sw, sh) = screenSize(svc)
        if (sw <= 0 || sh <= 0) return false
        val viewport = android.graphics.Rect(0, 0, sw, sh)

        repeat(maxSwipes.coerceIn(1, 20)) {
            val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
            try {
                val node = findNodeByText(root, query)
                var scrolled = false

                if (node != null) {
                    val bounds = android.graphics.Rect()
                    runCatching { node.getBoundsInScreen(bounds) }
                    val visible = bounds.height() > 0 && android.graphics.Rect.intersects(bounds, viewport)
                    if (visible) {
                        node.safeRecycle()
                        return true
                    }
                    // In the tree but off-screen: scroll its container.
                    var ancestor = runCatching { node.parent }.getOrNull()
                    while (ancestor != null) {
                        if (runCatching { ancestor.isScrollable }.getOrDefault(false)) {
                            val action = when (direction.lowercase()) {
                                "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                                else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                            }
                            scrolled = runCatching { ancestor.performAction(action) }.getOrDefault(false)
                            ancestor.safeRecycle()
                            break
                        }
                        val next = runCatching { ancestor.parent }.getOrNull()
                        ancestor.safeRecycle()
                        ancestor = next
                    }
                    node.safeRecycle()
                } else {
                    // NOT in the tree yet (virtualized list): scroll whatever
                    // scrollable container the screen exposes.
                    val scrollable = searchEngine.findFirst(root) { n ->
                        runCatching { n.isScrollable }.getOrDefault(false)
                    }
                    if (scrollable != null) {
                        val action = when (direction.lowercase()) {
                            "up", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                            else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        }
                        scrolled = runCatching { scrollable.performAction(action) }.getOrDefault(false)
                        scrollable.safeRecycle()
                    }
                }

                if (!scrolled) {
                    // Fallback: centered directional swipe.
                    val dir = parseScrollDirection(direction)
                    scrolled = dir != null && gestureManager(svc).scroll(dir, 0.35f)
                }
                if (!scrolled) return false // reached the edge without finding it
                waitForStabilization()
            } finally {
                root.safeRecycle()
            }
        }
        return false
    }

    /**
     * Check if the screen changed after the last action. Used by the agent
     * loop's verification step to give the LLM feedback on whether its action
     * had an effect.
     *
     * Returns a [VerifyResult] with the before/after fingerprints and whether
     * the screen changed.
     */
    suspend fun verifyScreenChanged(beforeFingerprint: String): VerifyResult {
        val after = quickFingerprint()
        val changed = after != beforeFingerprint && after.isNotBlank()
        return VerifyResult(changed = changed, beforeFingerprint = beforeFingerprint, afterFingerprint = after)
    }

    /** Result of a post-action verification check. */
    data class VerifyResult(
        val changed: Boolean,
        val beforeFingerprint: String,
        val afterFingerprint: String,
    )

    /**
     * Capture a flat text snapshot of the current accessibility tree.
     *
     * Recovers gracefully from null roots (waits up to 800ms with 3 retries,
     * re-querying `rootInActiveWindow` each time). Returns a sentinel string
     * if the service is disconnected or the root remains null after retries.
     *
     * SNAPSHOT FORMAT: each clickable/scrollable node includes an explicit
     * "tap here: (x,y)" hint with its screen-center coordinates, so the LLM
     * can read the exact tap target directly from the observation without
     * guessing from a screenshot. This dramatically improves tap accuracy.
     */
    suspend fun snapshot(): String {
        val s = svc()
        if (s == null) {
            metrics.recordSnapshot(0)
            return "(accessibility service not connected)"
        }
        // S-L5: removed the redundant `s !is AccessibilityService` check —
        // svc() already returns AccessibilityService?, so a non-null s is
        // guaranteed to be an AccessibilityService. The check was dead code.
        val start = System.currentTimeMillis()
        val result = snapshotWithRootRecovery(s)
        metrics.recordSnapshot(System.currentTimeMillis() - start)
        return result
    }

    private suspend fun snapshotWithRootRecovery(svc: AccessibilityService): String {
        val policy = AccessibilityRetryPolicy.Default
        for (attempt in 0 until policy.maxAttempts) {
            val root = runCatching { svc.rootInActiveWindow }.getOrNull()
            if (root != null) {
                try {
                    return buildPrioritizedSnapshot(root)
                } finally {
                    root.safeRecycle()
                }
            }
            diagnostics.recordNullRoot()
            // S-M6: honor the retry policy's backoff schedule instead of a
            // flat 50ms — matches GestureManager's behavior and lets the
            // root recover from a transient null (common mid-animation).
            delay(policy.delayForAttempt(attempt))
        }
        return "(empty tree — root null after ${policy.maxAttempts} retries)"
    }

    /**
     * IMPORTANCE-AWARE SNAPSHOT. Replaces the old positional first-6000-chars
     * cut, which silently dropped targets at the bottom of long lists:
     *   1. one WINDOW header line (foreground app + blocking overlays) so
     *      the model sees dialogs/keyboard proactively, not just in failure
     *      notes;
     *   2. INTERACTIVE ELEMENTS — flat list of clickable/scrollable/editable
     *      nodes with ids, text, state flags, bounds and TAP hints;
     *   3. TEXT CONTENT — condensed indented labels for reading context.
     *
     * [#N] indices are assigned in the same DFS order findNodeByText's index
     * matcher counts them, so element addressing stays consistent.
     */
    private fun buildPrioritizedSnapshot(root: AccessibilityNodeInfo): String {
        val header = buildString {
            val ws = windowTracker.current.withoutStaleFlags()
            append("WINDOW: ").append(ws.foregroundPackage ?: "unknown")
            if (!ws.foregroundActivity.isNullOrBlank()) {
                append(" / ").append(ws.foregroundActivity.substringAfterLast('.'))
            }
            val overlays = buildList {
                if (ws.isDialogVisible) add("dialog")
                if (ws.isKeyboardVisible) add("keyboard")
                if (ws.isNotificationShadeVisible) add("shade")
                if (ws.isPictureInPictureVisible) add("pip")
            }
            if (overlays.isNotEmpty()) append(" | overlays: ").append(overlays.joinToString())
            appendLine()
        }

        val interactiveSb = StringBuilder()
        val textSb = StringBuilder()
        walkNode(
            root,
            0,
            HashSet(),
            java.util.concurrent.atomic.AtomicInteger(8000),
            java.util.concurrent.atomic.AtomicInteger(1),
            interactiveSb,
            textSb,
        )

        val interactive = when {
            interactiveSb.isBlank() -> "(none visible — the screen may be a canvas/game or still loading)\n"
            interactiveSb.length > INTERACTIVE_MAX_CHARS ->
                interactiveSb.substring(0, INTERACTIVE_MAX_CHARS) +
                    "\n(... interactive list truncated at $INTERACTIVE_MAX_CHARS chars — scroll or find_elements for more ...)\n"
            else -> interactiveSb.toString()
        }
        val text = when {
            textSb.isBlank() -> ""
            textSb.length > TEXT_MAX_CHARS ->
                textSb.substring(0, TEXT_MAX_CHARS) + "\n(... text content truncated ...)\n"
            else -> textSb.toString()
        }

        return buildString {
            append(header)
            appendLine("=== INTERACTIVE ELEMENTS ===")
            append(interactive)
            appendLine("=== TEXT CONTENT ===")
            append(text)
        }
    }

    /**
     * Dispatch a [DeviceAction]. Returns true on success.
     *
     * Before dispatching, this clears any blocking overlay (dialog, keyboard)
     * that would intercept the action. After dispatching, it waits for the
     * screen to stabilize so the next snapshot reflects the post-action state.
     */
    suspend fun dispatch(action: DeviceAction): Boolean {
        // Clear any stale failure reason from a previous dispatch so the
        // caller can't mistake an old reason for this dispatch's outcome.
        clearDispatchFailure()
        val svc = svc() as? AccessibilityService ?: run {
            recordDispatchFailure("accessibility service not connected")
            return false
        }

        // ACTIVE FOREGROUND GUARDRAIL: Block actions if active foreground screen belongs to a protected app
        val fgPackage = windowTracker.current.foregroundPackage
            ?: quickFingerprint().substringBefore(':').takeIf { it.isNotBlank() }
            ?: runCatching {
                val rootNode = svc.rootInActiveWindow
                try {
                    rootNode?.packageName?.toString()
                } finally {
                    rootNode?.safeRecycle()
                }
            }.getOrNull()

        if (fgPackage != null && AppGuardrail.isBlocked(fgPackage) && action !is DeviceAction.Home) {
            Log.w(TAG, "dispatch($action) BLOCKED by AppGuardrail: active foreground app '$fgPackage' is protected.")
            AppGuardrail.notifyBlockedAndLog(svc, fgPackage, "Screen Action ($action)")
            recordDispatchFailure(
                "blocked by security guardrail: foreground app '$fgPackage' is a protected (finance/health) app"
            )
            return false
        }

        // Pre-action: dismiss dialogs / keyboard that would intercept — but
        // only when they would actually block this specific action (M-02).
        clearBlockingOverlays(svc, action)

        return when (action) {
            is DeviceAction.Tap -> {
                val start = System.currentTimeMillis()
                // BOUNDS CHECK: reject out-of-screen tap points up front —
                // a bogus coordinate would otherwise make the ±40px tolerance
                // fallback click an unrelated edge element (false success).
                val (sw, sh) = screenSize(svc)
                if (!boundsCheckOk(sw, sh, "tap(${action.x},${action.y})", action.x to action.y)) {
                    metrics.recordTap(0, false)
                    false
                } else {
                    // S-L4: reuse the cached GestureManager instead of building a
                    // fresh one per dispatch — otherwise the per-instance gesture
                    // stats reset to zero on every tap/swipe.
                    val gm = gestureManager(svc)
                    // TOUCH-EXPLORATION FIX: when touch exploration (TalkBack /
                    // Switch Access) is enabled, the platform CANCELLS injected
                    // gestures — dispatchGesture is rejected by the input pipeline
                    // by design. The previous code retried the doomed gesture 5
                    // times, then fell back to node-click. Now we detect it up
                    // front and go straight to the node-click path, which is the
                    // exact mechanism TalkBack itself uses for "activate" and
                    // works under touch exploration.
                    val touchExplorationOn = touchExplorationEnabled(svc)
                    if (touchExplorationOn) {
                        Log.i(TAG, "tap(${action.x},${action.y}): touch exploration ON — using ACTION_CLICK node path")
                        // Gestures are cancelled by the platform under touch
                        // exploration, so the node-click path is the ONLY
                        // mechanism — try the exact point, then the ±40px
                        // nearest-clickable fallback (the gesture path's "last
                        // resort" is unavailable here).
                        var clicked = tapNodeAt(svc, action.x, action.y)
                        if (!clicked) {
                            clicked = tapNodeAt(svc, action.x, action.y, tolerance = 40)
                        }
                        metrics.recordTap(System.currentTimeMillis() - start, clicked)
                        if (clicked) waitForStabilization()
                        if (!clicked) {
                            recordDispatchFailure(
                                "tap(${action.x},${action.y}) failed: touch exploration is enabled, ACTION_CLICK found no clickable node at that point (even within 40px). " + dispatchContext()
                            )
                        }
                        clicked
                    } else {
                        // PHYSICAL GESTURE FIRST: Dispatches real touch pointer event at (x,y).
                        // This triggers touch listeners, Compose pointerInput, Flutter, WebViews,
                        // and custom interactive views (e.g. Post button in X/Twitter) reliably.
                        var ok = gm.tap(action.x, action.y)
                        if (!ok) {
                            // Fallback 1: try exact accessibility node click
                            ok = tapNodeAt(svc, action.x, action.y)
                        }
                        if (!ok) {
                            // Fallback 2: nearest clickable node within ±40px
                            ok = tapNodeAt(svc, action.x, action.y, tolerance = 40)
                        }
                        metrics.recordTap(System.currentTimeMillis() - start, ok)
                        if (ok) waitForStabilization()
                        if (!ok) {
                            recordDispatchFailure(
                                "tap(${action.x},${action.y}) failed: touch gesture and node click rejected (${gm.stats().cancelled} cancelled, ${gm.stats().timedOut} timed out). " + dispatchContext()
                            )
                        }
                        ok
                    }
                }
            }
            is DeviceAction.Swipe -> {
                val start = System.currentTimeMillis()
                val (sw, sh) = screenSize(svc)
                if (!boundsCheckOk(
                        sw,
                        sh,
                        "swipe(${action.x1},${action.y1}->${action.x2},${action.y2})",
                        action.x1 to action.y1,
                        action.x2 to action.y2
                    )
                ) {
                    metrics.recordSwipe(0, false)
                    false
                } else {
                    val gm = gestureManager(svc)
                    val ok = gm.swipe(action.x1, action.y1, action.x2, action.y2)
                    metrics.recordSwipe(System.currentTimeMillis() - start, ok)
                    if (ok) waitForStabilization()
                    if (!ok) {
                        recordDispatchFailure(
                            "swipe(${action.x1},${action.y1}->${action.x2},${action.y2}) failed: gesture rejected " +
                                "(${gm.stats().cancelled} cancelled, ${gm.stats().timedOut} timed out). " + dispatchContext()
                        )
                    }
                    ok
                }
            }
            is DeviceAction.Drag -> {
                val start = System.currentTimeMillis()
                val (sw, sh) = screenSize(svc)
                if (!boundsCheckOk(
                        sw,
                        sh,
                        "drag(${action.x1},${action.y1}->${action.x2},${action.y2})",
                        action.x1 to action.y1,
                        action.x2 to action.y2
                    )
                ) {
                    metrics.recordSwipe(0, false)
                    false
                } else {
                    val gm = gestureManager(svc)
                    val ok = gm.drag(action.x1, action.y1, action.x2, action.y2)
                    metrics.recordSwipe(System.currentTimeMillis() - start, ok)
                    if (ok) waitForStabilization()
                    if (!ok) {
                        recordDispatchFailure(
                            "drag(${action.x1},${action.y1}->${action.x2},${action.y2}) failed: gesture rejected " +
                                "(${gm.stats().cancelled} cancelled, ${gm.stats().timedOut} timed out). " + dispatchContext()
                        )
                    }
                    ok
                }
            }
            // SCROLL: direction-based, screen-aware. Delegates to
            // GestureManager.scroll() which reads the real viewport size and
            // computes a swipe path that lands on scrollable content. This
            // replaces the old approach where the LLM had to emit exact pixel
            // coordinates for swipe() — which failed constantly because the
            // model either guessed wrong coordinates or used hardcoded values
            // that didn't match the actual screen size.
            is DeviceAction.Scroll -> {
                val start = System.currentTimeMillis()
                val gm = gestureManager(svc)
                val dir = parseScrollDirection(action.direction)
                if (dir == null) {
                    recordDispatchFailure("scroll(${action.direction}) failed: invalid direction. " + dispatchContext())
                    return false
                }
                if (action.durationSeconds > 0) {
                    val totalMs = (action.durationSeconds * 1000L).coerceIn(1000L, 600_000L)
                    val intervalMs = (action.intervalSeconds * 1000L).toLong().coerceIn(500L, 10_000L)
                    val deadline = System.currentTimeMillis() + totalMs
                    var count = 0
                    while (System.currentTimeMillis() < deadline) {
                        val ok = gm.scroll(dir, action.amount)
                        if (!ok) break
                        count++
                        val remaining = deadline - System.currentTimeMillis()
                        if (remaining > 0) {
                            val sleepMs = minOf(intervalMs, remaining)
                            kotlinx.coroutines.delay(sleepMs)
                        }
                    }
                    val ok = count > 0
                    metrics.recordSwipe(System.currentTimeMillis() - start, ok)
                    if (ok) waitForStabilization()
                    if (!ok) {
                        recordDispatchFailure(
                            "scroll(${action.direction}) failed: continuous scroll rejected after $count scrolls. " + dispatchContext()
                        )
                    }
                    ok
                } else {
                    val ok = gm.scroll(dir, action.amount)
                    metrics.recordSwipe(System.currentTimeMillis() - start, ok)
                    if (ok) waitForStabilization()
                    if (!ok) {
                        val reason = "scroll(${action.direction}) failed: gesture rejected " +
                            "(${gm.stats().cancelled} cancelled, ${gm.stats().timedOut} timed out)"
                        recordDispatchFailure("$reason. " + dispatchContext())
                    }
                    ok
                }
            }
            is DeviceAction.TapElement -> {
                val start = System.currentTimeMillis()
                val ok = tapElementByText(action.query, action.index)
                metrics.recordTap(System.currentTimeMillis() - start, ok)
                if (ok) waitForStabilization()
                if (!ok) {
                    // tapElementByText records a precise reason (ambiguous
                    // candidates / index out of range / not found) — only
                    // fall back to a generic message when it didn't.
                    if (!hasDispatchFailure()) {
                        recordDispatchFailure(
                            "tap_element('${action.query}') failed: no matching element found on screen. " + dispatchContext()
                        )
                    }
                }
                ok
            }
            is DeviceAction.LongPress -> {
                val start = System.currentTimeMillis()
                // Element form: resolve to the node's center at dispatch time.
                val (lx, ly) = if (action.element != null) {
                    val center = resolveElementCenter(svc, action.element)
                    if (center == null) {
                        recordDispatchFailure(
                            "long_press('${action.element}') failed: no matching element found. " + dispatchContext()
                        )
                        return false
                    }
                    center
                } else {
                    action.x to action.y
                }
                val (sw, sh) = screenSize(svc)
                var ok = false
                if (boundsCheckOk(sw, sh, "long_press($lx,$ly)", lx to ly)) {
                    ok = gestureManager(svc).longClick(lx, ly)
                }
                metrics.recordTap(System.currentTimeMillis() - start, ok)
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure("long_press($lx,$ly) failed: gesture rejected. " + dispatchContext())
                }
                ok
            }
            DeviceAction.PressEnter -> {
                // There is no public a11y API to inject the IME Enter key
                // (AccessibilityNodeInfo has no ACTION_IME_ENTER), so "enter"
                // resolves to the screen's submit affordance: the labeled
                // button most apps expose next to the field.
                var ok = false
                for (label in listOf("send", "search", "go", "submit", "next", "enter", "done")) {
                    if (tapElementByText(label)) {
                        ok = true
                        break
                    }
                }
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure(
                        "press_enter failed: no submit affordance found (tried send/search/go/submit/next/enter/done buttons). " +
                            "Locate the submit button in the screen observation and tap it directly. " + dispatchContext()
                    )
                }
                ok
            }
            is DeviceAction.Wait -> {
                // Clamped at parse time; re-clamp defensively.
                delay(action.ms.coerceIn(250L, 10_000L))
                true
            }
            DeviceAction.Recents -> {
                val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure(
                        "recents failed: performGlobalAction(GLOBAL_ACTION_RECENTS) was rejected by the system."
                    )
                }
                ok
            }
            DeviceAction.Notifications -> {
                val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure(
                        "notifications failed: performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS) was rejected by the system."
                    )
                }
                ok
            }
            DeviceAction.QuickSettings -> {
                val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure(
                        "quick_settings failed: performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS) was rejected by the system."
                    )
                }
                ok
            }
            is DeviceAction.Type -> {
                val ok = typeText(svc, action.text)
                metrics.recordType(ok)
                // Typing into a field usually opens the IME + triggers layout
                // shifts (suggestions bar appears, field scrolls into view).
                // Wait for stabilization so the next snapshot reflects the
                // post-type state — same rationale as tap/swipe/launch.
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure(
                        "type(\"${action.text.take(30)}\") failed: no editable text field is focused or present on screen. " + dispatchContext()
                    )
                }
                ok
            }
            is DeviceAction.Launch -> {
                val ok = launchPackage(svc, action.packageName)
                metrics.recordLaunch(ok)
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure(
                        "launch('${action.packageName}') failed: no launch intent or deep link found for that app. " + dispatchContext()
                    )
                }
                ok
            }
            DeviceAction.Back -> {
                val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                metrics.recordBack()
                windowTracker.clearKeyboard()
                windowTracker.clearDialog()
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure(
                        "back failed: performGlobalAction(GLOBAL_ACTION_BACK) was rejected by the system."
                    )
                }
                ok
            }
            DeviceAction.Home -> {
                val ok = svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                metrics.recordHome()
                if (ok) waitForStabilization()
                if (!ok) {
                    recordDispatchFailure(
                        "home failed: performGlobalAction(GLOBAL_ACTION_HOME) was rejected by the system."
                    )
                }
                ok
            }
            DeviceAction.Screenshot -> true // handled by the agent loop's vision path
            DeviceAction.NoOp -> true
        }
    }

    /**
     * True when the system currently has touch exploration (TalkBack /
     * Switch Access) enabled. Under touch exploration the platform CANCELLS
     * injected gestures by design, so the executor must use the ACTION_CLICK
     * node path instead. Reads [AccessibilityManager.isTouchExplorationEnabled]
     * (deprecated but functional on all versions; there is no replacement
     * API that reports the runtime touch-exploration state).
     */
    private fun touchExplorationEnabled(svc: AccessibilityService): Boolean = runCatching {
        val am = svc.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        @Suppress("DEPRECATION")
        am.isTouchExplorationEnabled
    }.getOrDefault(false)

    /**
     * Compact snapshot of window state + gesture health, appended to failure
     * reasons so the LLM (and the user) can see WHY an action was rejected
     * instead of the old generic "action rejected" dead-end message.
     */
    private fun dispatchContext(): String {
        val ws = windowTracker.current.withoutStaleFlags()
        val svc = svc() as? AccessibilityService
        val gm = if (svc != null) gestureManager(svc).stats() else null
        val gmInfo = gm?.let {
            "gestures: ${it.successful} ok, ${it.cancelled} cancelled, ${it.timedOut} timed out"
        } ?: "gestures: n/a"
        return "windowState: dialog=${ws.isDialogVisible}, keyboard=${ws.isKeyboardVisible}, fg=${ws.foregroundPackage}. $gmInfo"
    }

    /**
     * Real viewport size in pixels, or (0, 0) if unavailable. Used to reject
     * out-of-bounds coordinates from the LLM before dispatch — a bogus tap
     * point would otherwise send the tolerance fallback clicking an unrelated
     * edge element and report a false success.
     */
    private fun screenSize(svc: AccessibilityService): Pair<Int, Int> = runCatching {
        val wm = svc.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }.getOrDefault(0 to 0)

    /** True if every (x, y) pair is inside the screen bounds [w]x[h]. */
    private fun coordsInBounds(w: Int, h: Int, vararg points: Pair<Int, Int>): Boolean =
        w > 0 && h > 0 && points.all { (x, y) -> x in 0 until w && y in 0 until h }

    /**
     * Validate a gesture's coordinates against the screen size. On failure,
     * records the failure reason (surfaced to the LLM) and returns false so
     * the caller reports a clean "out of bounds" error instead of dispatching
     * a bogus gesture (whose ±40px tolerance fallback would click an
     * unrelated edge element and report a false success). When the screen
     * size is unknown (0x0), validation is skipped.
     */
    private suspend fun boundsCheckOk(
        sw: Int,
        sh: Int,
        describe: String,
        vararg points: Pair<Int, Int>,
    ): Boolean {
        if (sw <= 0 && sh <= 0) return true
        if (coordsInBounds(sw, sh, *points)) return true
        val reason = "$describe out of bounds: screen is ${sw}x$sh. Pick coordinates from the screen observation."
        recordDispatchFailure(reason)
        Log.w(TAG, reason)
        return false
    }

    /**
     * Map a direction string ("up"/"down"/"left"/"right", case-insensitive)
     * to a [GestureManager.ScrollDirection]. Returns null for unrecognized
     * strings so the caller can surface a parse error instead of dispatching
     * a bogus scroll.
     */
    private fun parseScrollDirection(s: String): GestureManager.ScrollDirection? =
        when (s.lowercase().trim()) {
            "up" -> GestureManager.ScrollDirection.UP
            "down" -> GestureManager.ScrollDirection.DOWN
            "left" -> GestureManager.ScrollDirection.LEFT
            "right" -> GestureManager.ScrollDirection.RIGHT
            else -> null
        }

    /**
     * Fallback tap mechanism: find the clickable (or focusable) accessibility
     * node whose screen bounds contain (x, y) and dispatch [ACTION_CLICK] on
     * it directly, bypassing the gesture pipeline.
     *
     * This is used when [GestureManager.tap] fails (all retries cancelled) —
     * a common situation on OEMs with aggressive gesture interception, during
     * activity transitions, or when a system overlay briefly steals focus.
     * The node-click path uses the same accessibility action that TalkBack
     * uses for "activate" gestures, so it works even when dispatchGesture is
     * being cancelled.
     *
     * Walks the tree from the active root, finds the deepest node whose
     * bounds contain (x, y) and which is clickable (or, failing that, the
     * nearest focusable ancestor). Clicks it, then recycles every node it
     * touched. Returns true if a node was found AND the click action returned
     * true; false otherwise.
     *
     * If no clickable node is at the exact point, we also try the nearest
     * clickable node within a small tolerance radius (±40px) — handles cases
     * where the LLM's coordinates are slightly off-center on a small button.
     */
    private suspend fun tapNodeAt(svc: AccessibilityService, x: Int, y: Int, tolerance: Int = 0): Boolean {
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        try {
            // Find the clickable node to click. tolerance == 0 means the node
            // must exactly contain (x, y) (deepest match wins so we click the
            // actual button, not its container); tolerance > 0 means the
            // nearest clickable node within that many pixels (handles
            // LLM coordinates that are slightly off-center on small targets).
            val node = if (tolerance <= 0) {
                findDeepestNodeContaining(root, x, y, requireClickable = true)
            } else {
                findNearestClickableNear(root, x, y, tolerance = tolerance)
            }
            if (node != null) {
                val clicked = performClickWithFocus(node)
                // Root is caller-owned (recycled in the finally below) — never
                // recycle it here too. Depth-0 candidates are skipped by the
                // searches, so this is defensive only.
                if (node !== root) node.safeRecycle()
                if (clicked) {
                    Log.i(
                        TAG,
                        "tapNodeAt($x,$y${if (tolerance > 0) ", tol=$tolerance" else ""}) succeeded via ACTION_CLICK"
                    )
                    return true
                }
            }
            return false
        } finally {
            root.safeRecycle()
        }
    }

    /**
     * Perform a click on [node] with a focus-first strategy.
     *
     * Some views (EditText, CheckBox, custom views) require focus before
     * ACTION_CLICK works. We try:
     *   1. ACTION_FOCUS (best-effort — ignored if the node isn't focusable)
     *   2. ACTION_CLICK
     *   3. If ACTION_CLICK fails, try ACTION_LONG_CLICK (some views only
     *      respond to long-click)
     *   4. If all fail, try dispatching ACTION_CLICK on the node's parent
     *      (some click handlers are on the parent, not the leaf)
     *
     * Returns true if any action succeeded.
     */
    private fun performClickWithFocus(node: AccessibilityNodeInfo): Boolean {
        // Step 1: focus the node (best-effort).
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        // Step 2: try ACTION_CLICK.
        val clicked = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        if (clicked) return true
        // Step 3: try ACTION_LONG_CLICK (rare, but some views only respond to it).
        val longClicked = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        }.getOrDefault(false)
        if (longClicked) return true
        // Step 4: try clicking the parent (some click handlers are on the
        // parent container, not the leaf node).
        val parent = runCatching { node.parent }.getOrNull()
        if (parent != null) {
            val parentClicked = runCatching {
                parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            parent.safeRecycle()
            if (parentClicked) return true
        }
        return false
    }

    /**
     * Find the deepest node in [root]'s subtree whose screen bounds contain
     * (x, y). When [requireClickable] is true, only returns nodes that report
     * [AccessibilityNodeInfo.isClickable] — so we don't accidentally "click"
     * a plain TextView (which has no click handler and the action is a no-op).
     *
     * Iterative DFS with explicit (node, depth) frames, depth-capped at 50,
     * node-count-capped at 2000 to avoid pathological trees. Collects every
     * node it opens so they can be recycled in a single pass at the end
     * (except the returned match, which the caller owns, and the root, which
     * the caller also owns).
     */
    private fun findDeepestNodeContaining(
        root: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        requireClickable: Boolean,
    ): AccessibilityNodeInfo? {
        data class Frame(val node: AccessibilityNodeInfo, val depth: Int)
        val stack = ArrayDeque<Frame>()
        val visited = HashSet<Int>(256)
        // Every node we obtain via getChild() is owned by this search and must
        // be recycled. The root is caller-owned (NOT in this list).
        val opened = ArrayList<AccessibilityNodeInfo>(128)
        var best: AccessibilityNodeInfo? = null
        var bestDepth = -1
        var nodesVisited = 0
        stack.addLast(Frame(root, 0))
        visited.add(System.identityHashCode(root))
        try {
            while (stack.isNotEmpty()) {
                if (nodesVisited >= 2000) break
                val (node, depth) = stack.removeLast()
                nodesVisited++
                val alive = runCatching { node.className != null }.getOrDefault(false)
                if (!alive) continue
                val rect = android.graphics.Rect()
                val hasBounds = runCatching {
                    node.getBoundsInScreen(rect)
                    true
                }.getOrDefault(false)
                if (hasBounds && rect.contains(x, y)) {
                    val clickable = runCatching { node.isClickable }.getOrDefault(false)
                    // ROOT-SKIP FIX: never select the window root (depth 0)
                    // as the click target — its bounds contain nearly every
                    // on-screen point and clicking it is a no-op that the
                    // caller would report as success. Also avoids the caller
                    // recycling the same root wrapper twice (API < 33).
                    if (depth > 0 && (!requireClickable || clickable) && depth > bestDepth) {
                        best = node
                        bestDepth = depth
                    }
                }
                // Expand children — deepest match wins, so always descend.
                if (depth < 50) {
                    val childCount = runCatching { node.childCount }.getOrDefault(0)
                    for (i in 0 until childCount) {
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        val id = System.identityHashCode(child)
                        if (id in visited) {
                            child.safeRecycle()
                            continue
                        }
                        visited.add(id)
                        opened.add(child)
                        stack.addLast(Frame(child, depth + 1))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "findDeepestNodeContaining failed: ${e.message}")
        } finally {
            // Recycle every opened node EXCEPT the one we're returning.
            for (n in opened) {
                if (n !== best) n.safeRecycle()
            }
        }
        return best
    }

    /**
     * Find the nearest clickable node to (x, y) within [tolerance] pixels.
     * Used as a second-pass fallback when no clickable node exactly contains
     * the target point — common when the LLM's coordinates are a few pixels
     * off-center on small targets.
     *
     * Returns the node (caller owns it; recycle when done) or null.
     */
    private fun findNearestClickableNear(
        root: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        tolerance: Int,
    ): AccessibilityNodeInfo? {
        data class Frame(val node: AccessibilityNodeInfo, val depth: Int)
        val stack = ArrayDeque<Frame>()
        val visited = HashSet<Int>(256)
        val opened = ArrayList<AccessibilityNodeInfo>(128)
        var best: AccessibilityNodeInfo? = null
        var bestDist = Long.MAX_VALUE
        var nodesVisited = 0
        val tolSq = tolerance.toLong() * tolerance
        stack.addLast(Frame(root, 0))
        visited.add(System.identityHashCode(root))
        try {
            while (stack.isNotEmpty()) {
                if (nodesVisited >= 2000) break
                val (node, depth) = stack.removeLast()
                nodesVisited++
                val alive = runCatching { node.className != null }.getOrDefault(false)
                if (!alive) continue
                val clickable = runCatching { node.isClickable }.getOrDefault(false)
                // ROOT-SKIP FIX: never select the window root (depth 0) as the
                // click target — its bounds contain nearly every on-screen
                // point (distance 0), so a clickable root would always win the
                // ±40px fallback and the caller would report a no-op click as
                // success. Also avoids double-recycling the root wrapper.
                if (depth > 0 && clickable) {
                    val rect = android.graphics.Rect()
                    val hasBounds = runCatching {
                        node.getBoundsInScreen(rect)
                        true
                    }.getOrDefault(false)
                    if (hasBounds) {
                        // Squared distance from (x,y) to the nearest edge of
                        // the rect (0 if inside). LONG math: on dense trees
                        // (long non-virtualized scroll views) clickable nodes
                        // can report absurd bounds thousands of px off-screen;
                        // Int dx*dx+dy*dy overflows to a NEGATIVE value which
                        // always satisfies `dist <= tolSq` and wins the
                        // search — clicking an element that isn't even near
                        // the target. Long keeps the comparison correct.
                        val dx = maxOf(0L, maxOf(rect.left - x, x - rect.right).toLong())
                        val dy = maxOf(0L, maxOf(rect.top - y, y - rect.bottom).toLong())
                        val dist = dx * dx + dy * dy
                        if (dist < bestDist && dist <= tolSq.toLong()) {
                            best = node
                            bestDist = dist
                        }
                    }
                }
                if (depth < 50) {
                    val childCount = runCatching { node.childCount }.getOrDefault(0)
                    for (i in 0 until childCount) {
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                        val id = System.identityHashCode(child)
                        if (id in visited) {
                            child.safeRecycle()
                            continue
                        }
                        visited.add(id)
                        opened.add(child)
                        stack.addLast(Frame(child, depth + 1))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "findNearestClickableNear failed: ${e.message}")
        } finally {
            for (n in opened) {
                if (n !== best) n.safeRecycle()
            }
        }
        return best
    }

    /** Capture a screenshot as compressed bytes (WebP/PNG). */
    suspend fun screenshot(): ByteArray? {
        val start = System.currentTimeMillis()
        val svc = svc() as? ManticlawA11yLike
        val a11yBytes = if (svc != null) {
            runCatchingCancellable { svc.screenshot() }.getOrNull()
        } else {
            null
        }
        val result = if (a11yBytes != null && a11yBytes.isNotEmpty()) {
            a11yBytes
        } else {
            com.manticlaw.app.service.ScreenCaptureService.latestFrameBytes()
        }
        if (result != null) {
            metrics.recordScreenshot(System.currentTimeMillis() - start)
        }
        return result
    }

    // ---- Internal helpers ----

    /**
     * Dismiss dialogs and the soft keyboard before dispatching an action.
     *
     * Rationale: a tap at (x, y) that lands on a dialog's dimmed background
     * is silently swallowed. A tap that lands on the keyboard hits a key
     * instead of the field behind it. Pressing BACK clears both, and the
     * subsequent action lands on the intended target.
     *
     * We only press BACK when a dialog/keyboard is actually visible —
     * never speculatively — so we don't dismiss the user's legitimate
     * foreground activity.
     *
     * KEYBOARD-EDITABLE FIX: when a Tap targets an editable (EditText-like)
     * node, we do NOT dismiss the keyboard. The agent is almost certainly
     * trying to focus the field to type into it — dismissing the keyboard
     * first would close the IME, then the tap re-opens it, causing a visible
     * flicker AND a race where the tap lands during the IME's hide animation
     * and gets cancelled. By keeping the keyboard visible when the target is
     * editable, the tap cleanly focuses the field and the IME stays open.
     */
    private fun clearBlockingOverlays(svc: AccessibilityService, action: DeviceAction) {
        // Never dismiss overlays or press BACK for most interactive actions
        // (Type, Back, Swipe, Drag, Scroll, TapElement). In Android, users and
        // agents tap on buttons (Post, Submit, Next, Tabs) while the IME is
        // active without pressing BACK. Pressing BACK unexpectedly closes
        // modals, triggers "Discard?" dialogs, and breaks activity workflows.
        // TapElement skips too: it has no coordinates to hit-test, and text
        // targets are frequently editable fields.
        //
        // EXCEPTION — plain Tap: an open keyboard can cover the tap target, so
        // the IME is dismissed first — but ONLY when the target is not itself
        // an editable field (see the KEYBOARD-EDITABLE note above) and the
        // keyboard is genuinely still open (live window check, not the sticky
        // event flag).
        if (action is DeviceAction.Tap) {
            if (!tapTargetsEditable(svc, action.x, action.y) && keyboardActuallyVisible(svc)) {
                val ok = runCatching {
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                }.getOrDefault(false)
                if (ok) {
                    windowTracker.clearKeyboard()
                }
            }
            return
        }
        if (action is DeviceAction.Type ||
            action is DeviceAction.Back ||
            action is DeviceAction.TapElement ||
            action is DeviceAction.Swipe ||
            action is DeviceAction.Drag ||
            action is DeviceAction.Scroll
        ) {
            return
        }

        val effective = windowTracker.current.withoutStaleFlags()
        val dialogShouldDismiss = (effective.isDialogVisible || dialogActuallyVisible(svc)) && !gestureInsideActiveWindow(svc, action)
        if (!dialogShouldDismiss) return

        val ok = runCatching {
            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }.getOrDefault(false)
        if (ok) {
            diagnostics.recordDialogDismissal()
            windowTracker.clearDialog()
        }
    }

    /**
     * LIVE REALITY CHECK: verify a dialog actually still owns the active
     * window. The tracker's dialog flag is event-driven and can outlive the
     * dialog (dropped clearing events) — pressing BACK on a phantom dialog
     * navigates the app away from the agent's target, so we verify before
     * dismissing. Uses the same class-name heuristic the tracker does.
     */
    private fun dialogActuallyVisible(svc: AccessibilityService): Boolean {
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        return try {
            val cls = runCatching { root.className?.toString() }.getOrDefault("").orEmpty()
            cls.endsWith("Dialog") || cls.endsWith("AlertDialog")
        } finally {
            root.safeRecycle()
        }
    }

    /**
     * LIVE REALITY CHECK: verify an IME window is actually present. The
     * tracker's keyboard flag is event-driven and can outlive the keyboard
     * (some IMEs don't send the clearing WINDOW_STATE_CHANGED) — a phantom
     * BACK press would close the user's app instead of the keyboard, so we
     * verify via the live window list before dismissing. TYPE_INPUT_METHOD
     * (2013) is the IME window type; requires FLAG_RETRIEVE_INTERACTIVE_WINDOWS
     * (declared in accessibility_service_config.xml).
     */
    private fun keyboardActuallyVisible(svc: AccessibilityService): Boolean {
        return runCatching {
            svc.windows.any { w ->
                val type = runCatching { w.type }.getOrDefault(-1)
                if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    true
                } else {
                    // w.root is owned by this scan — recycle it to avoid
                    // leaking a native node per check on API < 33.
                    val rootNode = runCatching { w.root }.getOrNull()
                    if (rootNode != null) {
                        try {
                            runCatching { rootNode.className?.toString() }.getOrDefault("").orEmpty()
                                .contains("inputmethod", ignoreCase = true)
                        } finally {
                            rootNode.safeRecycle()
                        }
                    } else {
                        false
                    }
                }
            }
        }.getOrDefault(false)
    }

    /**
     * True if the tap target at (x, y) is an editable (EditText-like) node.
     * Used by [clearBlockingOverlays] to decide whether to keep the keyboard
     * visible — tapping a text field to focus it shouldn't close the IME.
     *
     * Does a lightweight single-point hit test via the accessibility tree:
     * finds the deepest node whose bounds contain (x, y) and checks
     * [AccessibilityNodeInfo.isEditable]. Recycles every node it touches.
     */
    private fun tapTargetsEditable(svc: AccessibilityService, x: Int, y: Int): Boolean {
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        try {
            val node = findDeepestNodeContaining(root, x, y, requireClickable = false)
            if (node != null) {
                val editable = runCatching { node.isEditable }.getOrDefault(false)
                if (node !== root) node.safeRecycle()
                return editable
            }
            return false
        } finally {
            root.safeRecycle()
        }
    }

    /**
     * True if [action] is a tap/swipe whose target coordinates fall inside the
     * active window's bounds. When a dialog is visible it owns the active
     * window, so this effectively tests whether the gesture targets the dialog
     * (and therefore must NOT be dismissed first). See M-02.
     */
    private fun gestureInsideActiveWindow(svc: AccessibilityService, action: DeviceAction): Boolean {
        val (x, y) = when (action) {
            is DeviceAction.Tap -> action.x to action.y
            is DeviceAction.Swipe -> action.x1 to action.y1
            else -> return false
        }
        return runCatching {
            val root = svc.rootInActiveWindow ?: return@runCatching false
            try {
                val bounds = android.graphics.Rect()
                root.getBoundsInScreen(bounds)
                bounds.contains(x, y)
            } finally {
                root.safeRecycle()
            }
        }.getOrDefault(false)
    }

    /**
     * Wait for the screen to stabilize after an action.
     *
     * Polls the accessibility tree fingerprint every 100ms; once two
     * consecutive reads match (or after 1.5s), returns. This prevents the
     * next snapshot from capturing a mid-animation state.
     */
    private suspend fun waitForStabilization() {
        // S-M5: cap at 1500ms to match the docstring above (was 600ms).
        val cap = 1500L
        val start = System.currentTimeMillis()
        var prev = quickFingerprint()
        delay(50)
        val firstCheck = quickFingerprint()
        if (firstCheck == prev && firstCheck.isNotBlank()) return
        prev = firstCheck
        while (System.currentTimeMillis() - start < cap) {
            delay(50)
            val cur = quickFingerprint()
            if (cur == prev) return
            prev = cur
        }
    }

    private fun quickFingerprint(): String {
        val svc = svc() as? AccessibilityService ?: return ""
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return ""
        try {
            val textHash = root.text?.hashCode() ?: 0
            val descHash = root.contentDescription?.hashCode() ?: 0
            return "${root.packageName}:${root.childCount}:$textHash:$descHash"
        } finally {
            root.safeRecycle()
        }
    }

    /**
     * Type text into the focused (or first editable) field.
     *
     * Uses [NodeSearchEngine] to find an editable node if none is focused.
     * Recycles all intermediate nodes. The target node is recycled after
     * the action.
     */
    private suspend fun typeText(svc: AccessibilityService, text: String): Boolean {
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return false
        var target: AccessibilityNodeInfo? = null
        try {
            // Try the focused node first (free — no search needed).
            target = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (target == null) {
                // No focus — find the first editable node.
                target = searchEngine.findFirst(root, searchEngine.editable)
            }
            if (target == null) {
                Log.w(TAG, "type(\"$text\") failed: no editable node found")
                return false
            }
            return runCatching {
                if (runCatching { target.isFocused }.getOrDefault(false).not()) {
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val success = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (!success) {
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                } else {
                    true
                }
            }.getOrDefault(false)
        } finally {
            if (target !== root) target?.safeRecycle()
            root.safeRecycle()
        }
    }

    internal fun launchPackage(svc: AccessibilityService, packageNameOrAppName: String): Boolean {
        val ok = com.manticlaw.app.agent.tools.AppPackageAliasCache.launchApp(svc, packageNameOrAppName)
        if (ok) {
            val pkg = com.manticlaw.app.agent.tools.AppPackageAliasCache.get(svc, packageNameOrAppName)
                ?: packageNameOrAppName.trim().trim('"', '\'')
            val prev = windowTracker.current.foregroundPackage
            if (prev != pkg) {
                diagnostics.recordPackageSwitch(prev, pkg)
            }
        }
        return ok
    }

    /**
     * Depth-first walk feeding the two snapshot sections: interactive nodes
     * into [interactiveSb] (flat, with index/bounds/TAP), text-bearing
     * non-interactive nodes into [textSb] (indented for reading context).
     *
     * Recycles every child node it obtains. The root [node] is NOT recycled
     * here (the caller owns it).
     */
    private fun walkNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        visitedNodes: HashSet<Int>,
        nodeBudget: java.util.concurrent.atomic.AtomicInteger,
        elementIndex: java.util.concurrent.atomic.AtomicInteger,
        interactiveSb: StringBuilder,
        textSb: StringBuilder,
    ) {
        if (depth > 50 || nodeBudget.decrementAndGet() <= 0) return
        // Both sections full — stop walking.
        if (interactiveSb.length >= INTERACTIVE_MAX_CHARS && textSb.length >= TEXT_MAX_CHARS) return
        val idHash = System.identityHashCode(node)
        if (!visitedNodes.add(idHash)) return

        val cls = runCatching { node.className?.toString()?.substringAfterLast('.') }.getOrNull() ?: "?"
        val text = runCatching { node.text?.toString().orEmpty().take(80) }.getOrDefault("")
        val contentDesc = runCatching { node.contentDescription?.toString().orEmpty().take(60) }.getOrDefault("")
        val rawId = runCatching { node.viewIdResourceName }.getOrNull()
        val pkg = runCatching { node.packageName?.toString() }.getOrNull().orEmpty()
        val id = if (rawId != null) logger.rebindRef(rawId, pkg) ?: rawId else ""
        val clickable = runCatching { node.isClickable }.getOrDefault(false)
        val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
        val editable = runCatching { node.isEditable }.getOrDefault(false)

        if (clickable || scrollable || editable) {
            interactiveSb.append("-")
            // [#N] only for clickable/editable — the same predicate
            // findNodeByText's index matcher counts, keeping addressing
            // consistent between snapshot and dispatch.
            if (clickable || editable) {
                interactiveSb.append(" [#${elementIndex.getAndIncrement()}]")
            }
            interactiveSb.append(" $cls")
            if (id.isNotBlank()) interactiveSb.append(" id=$id")
            if (text.isNotBlank()) interactiveSb.append(" text=\"$text\"")
            if (contentDesc.isNotBlank()) interactiveSb.append(" desc=\"$contentDesc\"")
            if (clickable) interactiveSb.append(" [clickable]")
            if (scrollable) interactiveSb.append(" [scrollable]")
            if (editable) interactiveSb.append(" [editable]")
            // Control state — checked/selected/disabled/focused decide
            // whether a control is tappable/useful, and were previously
            // invisible to the model.
            if (runCatching { node.isChecked }.getOrDefault(false)) interactiveSb.append(" [checked]")
            if (runCatching { node.isSelected }.getOrDefault(false)) interactiveSb.append(" [selected]")
            if (!runCatching { node.isEnabled }.getOrDefault(true)) interactiveSb.append(" [disabled]")
            if (runCatching { node.isFocused }.getOrDefault(false)) interactiveSb.append(" [focused]")
            val rect = android.graphics.Rect()
            runCatching { node.getBoundsInScreen(rect) }
            interactiveSb.append(" bounds=[${rect.left},${rect.top},${rect.right},${rect.bottom}]")
            val cx = (rect.left + rect.right) / 2
            val cy = (rect.top + rect.bottom) / 2
            interactiveSb.append(" TAP:($cx,$cy)")
            interactiveSb.appendLine()
        } else if (text.isNotBlank() || contentDesc.isNotBlank()) {
            val pad = "  ".repeat(depth.coerceAtMost(8))
            textSb.append("$pad- $cls")
            if (text.isNotBlank()) textSb.append(" text=\"$text\"")
            if (contentDesc.isNotBlank()) textSb.append(" desc=\"$contentDesc\"")
            textSb.appendLine()
        }

        // S-M8: cap the number of children expanded per node to prevent
        // pathological trees (e.g. a RecyclerView with 10k items) from
        // blowing up the snapshot.
        val childCap = if (depth < 10) 200 else if (depth < 20) 100 else 50
        val childCount = runCatching { node.childCount }.getOrDefault(0)
        val limit = minOf(childCount, childCap)
        val children = ArrayList<AccessibilityNodeInfo>(limit)
        for (i in 0 until limit) {
            runCatching { node.getChild(i) }.getOrNull()?.let { children.add(it) }
        }
        children.forEach {
            walkNode(it, depth + 1, visitedNodes, nodeBudget, elementIndex, interactiveSb, textSb)
        }
        children.forEach { it.safeRecycle() }
    }

    /** Typealias for the duck-typed screenshot capability of the service. */
    interface ManticlawA11yLike {
        suspend fun screenshot(): ByteArray?
    }

    companion object {
        private const val TAG = "A11yExecutor"

        /** Budgets for the prioritized snapshot sections (see buildPrioritizedSnapshot). */
        const val SNAPSHOT_MAX_CHARS = 6000
        private const val INTERACTIVE_MAX_CHARS = 4500
        private const val TEXT_MAX_CHARS = 1500
    }
}
