package com.manticlaw.app.vision

import android.graphics.Point
import android.graphics.Rect
import android.util.Log
import com.manticlaw.app.agent.tools.DeviceScheduler
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hybrid Perception Engine (inspired by MobiAgent's dual-mode XML + Set-of-Marks perception).
 *
 * Uses accessibility hierarchy (fast, deterministic, zero VLM tokens) as primary observation.
 * Automatically falls back to VLM + Set-of-Marks visual perception for WebViews, canvas, and games
 * where the accessibility tree is empty or obfuscated.
 */
@Singleton
class HybridPerception @Inject constructor(
    private val scheduler: DeviceScheduler,
    private val vlmClient: VlmClient,
) {
    companion object {
        private const val TAG = "HybridPerception"
    }

    sealed class PerceptionResult {
        abstract val somElements: List<GridOverlay.SomElement>
        abstract val formattedPrompt: String
        abstract val isVisualFallback: Boolean

        data class Structured(
            val rawSnapshot: String,
            override val somElements: List<GridOverlay.SomElement>,
            override val formattedPrompt: String,
        ) : PerceptionResult() {
            override val isVisualFallback: Boolean = false
        }

        data class Visual(
            val vlmDescription: String,
            override val somElements: List<GridOverlay.SomElement>,
            override val formattedPrompt: String,
        ) : PerceptionResult() {
            override val isVisualFallback: Boolean = true
        }
    }

    /**
     * Perceives the current device screen using structural tree first, falling back to VLM.
     *
     * [reuseSnapshot] is an accessibility snapshot the caller already captured
     * (e.g. the agent loop's post-action verification snapshot from the
     * previous step). When it's useful, the fresh `scheduler.snapshot()`
     * tree walk — the most expensive part of perception — is skipped; a
     * screen that just changed to this exact tree doesn't need re-reading.
     */
    suspend fun perceive(
        screenshotBytes: ByteArray?,
        taskGoal: String = "",
        reuseSnapshot: String? = null,
    ): PerceptionResult {
        // 1. Primary: Attempt structured accessibility tree inspection
        val snapshot = if (!reuseSnapshot.isNullOrBlank()) {
            reuseSnapshot
        } else {
            scheduler.snapshot()
        }
        val isTreeUseful = snapshot.isNotBlank() &&
                snapshot != "(empty tree)" &&
                !snapshot.contains("accessibility service not connected", ignoreCase = true) &&
                snapshot.length > 50

        if (isTreeUseful) {
            val annotations = runCatching { scheduler.clickableElements() }.getOrDefault(emptyList())
            val somElements = annotations.mapIndexed { idx, ann ->
                GridOverlay.SomElement(
                    id = idx + 1,
                    label = ann.label,
                    bounds = Rect(ann.left, ann.top, ann.right, ann.bottom),
                    center = Point(ann.x, ann.y),
                    isInteractable = true,
                )
            }
            val prompt = buildString {
                append("=== CURRENT SCREEN OBSERVATION (Accessibility Hierarchy) ===\n")
                append(snapshot.trim())
                append("\n============================================================\n")
            }
            Log.d(TAG, "Perceived screen via Accessibility Tree (${somElements.size} interactable elements)")
            return PerceptionResult.Structured(
                rawSnapshot = snapshot,
                somElements = somElements,
                formattedPrompt = prompt
            )
        }

        // 2. Fallback: VLM Visual perception when tree is unhelpful.
        // PERF: the expensive one-shot capture happens HERE, lazily — the
        // caller passes only a (free) last MediaProjection frame, so steps
        // with a useful accessibility tree never pay for a screenshot.
        val png = screenshotBytes?.takeIf { it.isNotEmpty() }
            ?: runCatching { scheduler.screenshot() }.getOrNull()
        if (png != null && png.isNotEmpty()) {
            Log.d(TAG, "Accessibility tree empty or sparse -> falling back to VLM Set-of-Marks perception")
            val vlmPrompt = if (taskGoal.isNotBlank()) {
                "Describe the active mobile UI and list all interactable buttons, text fields, and icons relevant to the goal: '$taskGoal'."
            } else {
                "Describe the current mobile screen UI, listing all main buttons, tabs, input fields, and headers."
            }

            val description = runCatching {
                vlmClient.describe(png, vlmPrompt)
            }.getOrNull() ?: "Screen shows active application interface."

            val prompt = buildString {
                append("=== CURRENT SCREEN OBSERVATION (VLM Visual Perception) ===\n")
                append(description.trim())
                append("\n==========================================================\n")
            }

            return PerceptionResult.Visual(
                vlmDescription = description,
                somElements = emptyList(),
                formattedPrompt = prompt
            )
        }

        // 3. Worst-case empty state
        return PerceptionResult.Structured(
            rawSnapshot = "(empty screen)",
            somElements = emptyList(),
            formattedPrompt = "=== SCREEN OBSERVATION ===\n(No screen observation available)\n=========================="
        )
    }
}
