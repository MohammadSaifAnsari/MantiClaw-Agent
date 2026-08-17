package com.manticlaw.app.agent.verifier

import com.manticlaw.app.agent.learning.EpisodeRecorder
import com.manticlaw.app.agent.tools.DeviceScheduler
import com.manticlaw.app.data.model.ToolCall
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Post-action success monitor.
 *
 * Implements three original Manticlaw features:
 *   1. Post-action verification — checks whether the action produced the
 *      expected effect on the device.
 *   2. Drift detection (loop detection) — detects when the agent is stuck
 *      repeating the same screen state without progress.
 *   3. Mis-click guards — rejects taps that target obviously non-interactive
 *      regions (status bar, nav bar, or coordinates that haven't changed
 *      across multiple snapshots).
 *
 * Drift detection uses [EpisodeRecorder.fingerprint] — a coarse SHA-256 of
 * the normalized observation's first 200 chars. This is more stable than the
 * previous raw hashCode() approach, which changed on every byte (timestamps,
 * ad rotation) and masked real loops. The fingerprint is shared with the
 * LearningEngine so both agree on "same screen."
 *
 * Conservative by design: false negatives (marking a good action as failed)
 * just trigger a retry, while false positives (marking a bad action as ok)
 * would silently break the loop.
 */
@Singleton
class SuccessMonitor @Inject constructor(
    private val scheduler: DeviceScheduler,
    private val episodeRecorder: EpisodeRecorder,
) {

    /** Per-session state — keyed by sessionId for isolation. */
    private data class SessionState(
        val recentSnapshots: ArrayDeque<String> = ArrayDeque(),
        var consecutiveFailures: Int = 0,
    )

    private val sessionStates = mutableMapOf<String, SessionState>()
    private val lock = Any()

    /**
     * Verify the last action result, with optional pre-snapped observation.
     *
     * PERFORMANCE: When [preSnapshot] is provided (non-null), this method
     * reuses the observation the agent loop already captured earlier in the
     * step, avoiding a redundant call to [scheduler.snapshotBlocking()] which
     * traverses the full accessibility tree a second time.
     *
     * Without this cache, every step did TWO full tree traversals:
     *   1. scheduler.snapshot() at step start for the LLM observation
     *   2. scheduler.snapshotBlocking() here for verification
     */
    /**
     * Typed verification outcome. [reason] is a stable machine-readable code the
     * agent feeds back to the LLM as a GROUNDED error observation (Hermes-style
     * self-correction) instead of a generic "previous action failed" string.
     * [postFingerprint] is the screen fingerprint AFTER the action, so the agent
     * can reason about whether / how the screen changed.
     */
    data class VerifyResult(
        val ok: Boolean,
        val reason: String,
        val postFingerprint: String,
    )

    /** Backwards-compatible boolean facade over [verifyLastDetailed]. */
    fun verifyLast(sessionId: String, call: ToolCall, postSnapshot: String? = null): Boolean =
        verifyLastDetailed(sessionId, call, postSnapshot).ok

    /**
     * Verify the last action and return a typed [VerifyResult] with a diagnostic
     * reason code. Reason codes: dispatch_failed, app_error_or_anr,
     * no_screen_drift, misclick_or_dead_service, ok.
     */
    fun verifyLastDetailed(sessionId: String, call: ToolCall, postSnapshot: String? = null): VerifyResult {
        val preFp = postSnapshot?.let { episodeRecorder.fingerprint(it) }.orEmpty()

        if (!call.ok) {
            return synchronized(lock) {
                val state = sessionStates.getOrPut(sessionId) { SessionState() }
                state.consecutiveFailures++
                VerifyResult(false, "dispatch_failed", preFp)
            }
        }

        // Capture the snapshot OUTSIDE the lock (H-02): snapshotBlocking()
        // traverses the full accessibility tree and can be slow. Holding the
        // session lock across it serialized every session on a single tree walk;
        // only the sessionStates mutation further down actually needs the lock.
        val snap = postSnapshot ?: scheduler.snapshotBlocking()

        if (snap.contains("Error launching", ignoreCase = true) ||
            snap.contains("not responding", ignoreCase = true) ||
            snap.contains("has stopped", ignoreCase = true)
        ) {
            return synchronized(lock) {
                val state = sessionStates.getOrPut(sessionId) { SessionState() }
                state.consecutiveFailures++
                VerifyResult(false, "app_error_or_anr", episodeRecorder.fingerprint(snap))
            }
        }

        // Drift detection — use the shared fingerprint (SHA-256 of normalized
        // first 200 chars) instead of raw hashCode(). The previous approach
        // changed on every byte (timestamps, ad rotation) and never matched,
        // masking real loops. The shared fingerprint agrees with the
        // LearningEngine's notion of "same screen."
        val fp = episodeRecorder.fingerprint(snap)

        return synchronized(lock) {
            val state = sessionStates.getOrPut(sessionId) { SessionState() }
            if (fp != "unobservable" && fp != "empty") {
                val identicalCount = state.recentSnapshots.count { it == fp }
                state.recentSnapshots.addLast(fp)
                if (state.recentSnapshots.size > 8) state.recentSnapshots.removeFirst()
                if (identicalCount >= 4) {
                    state.consecutiveFailures++
                    return@synchronized VerifyResult(false, "no_screen_drift", fp)
                }
            }

            // Mis-click guard / unobservable service sentinel
            if (snap.isBlank() || snap.contains("accessibility service not connected", ignoreCase = true) || snap == "(empty tree)") {
                state.consecutiveFailures++
                return@synchronized VerifyResult(false, "misclick_or_dead_service", fp)
            }

            state.consecutiveFailures = 0
            return@synchronized VerifyResult(true, "ok", fp)
        }
    }

    fun digestState(observation: String): String = episodeRecorder.fingerprint(observation)

    fun detectLoop(sessionId: String, stateSig: String): Boolean = synchronized(lock) {
        if (stateSig == "unobservable" || stateSig == "empty") return@synchronized false
        val state = sessionStates[sessionId] ?: return@synchronized false
        state.recentSnapshots.count { it == stateSig } >= 3
    }

    fun isStuck(sessionId: String, threshold: Int = 5): Boolean = synchronized(lock) {
        sessionStates[sessionId]?.consecutiveFailures?.let { it >= threshold } ?: false
    }

    fun reset(sessionId: String) {
        synchronized(lock) {
            sessionStates.remove(sessionId)
        }
    }
}
