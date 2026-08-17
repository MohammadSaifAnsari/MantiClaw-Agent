package com.manticlaw.app.agent

import android.util.Log
import com.manticlaw.app.agent.tools.DeviceScheduler
import com.manticlaw.app.vision.GridOverlay
import com.manticlaw.app.vision.VlmClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Grounder Agent (inspired by MobiAgent's specialized Grounder VLM).
 *
 * Resolves high-level semantic element descriptions (e.g. "search bar", "Login button", "cart icon")
 * into precise pixel coordinates (x, y).
 *
 * Strategies:
 *   1. Accessibility Tree text / contentDescription match (fast, precise, 0 tokens)
 *   2. Set-of-Marks label matching against detected UI elements
 *   3. VLM spatial grounding with GridOverlay coordinate lookup fallback
 */
@Singleton
class GrounderAgent @Inject constructor(
    private val scheduler: DeviceScheduler,
    private val vlmClient: VlmClient,
) {
    companion object {
        private const val TAG = "GrounderAgent"
    }

    enum class Source {
        A11Y_TREE,
        SET_OF_MARKS,
        VLM_GROUNDING,
        GRID_FALLBACK
    }

    data class GroundingResult(
        val x: Int,
        val y: Int,
        val confidence: Float,
        val source: Source,
        val matchedLabel: String? = null,
    )

    /**
     * Grounds a semantic target description to pixel coordinates.
     */
    suspend fun ground(
        targetDescription: String,
        screenshotBytes: ByteArray?,
        somElements: List<GridOverlay.SomElement>? = null,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400,
    ): GroundingResult? {
        if (targetDescription.isBlank()) return null
        val targetLower = targetDescription.lowercase().trim()

        // Strategy 1: Check Set-of-Marks elements list if provided
        if (!somElements.isNullOrEmpty()) {
            val match = somElements.firstOrNull { el ->
                val label = el.label.lowercase()
                label.contains(targetLower) || targetLower.contains(label) ||
                    (targetLower.startsWith("[") && targetLower.contains(el.id.toString()))
            }
            if (match != null) {
                Log.d(
                    TAG,
                    "Grounded '$targetDescription' via Set-of-Marks -> element [${match.id}] (${match.center.x}, ${match.center.y})"
                )
                return GroundingResult(
                    x = match.center.x,
                    y = match.center.y,
                    confidence = 0.95f,
                    source = Source.SET_OF_MARKS,
                    matchedLabel = match.label
                )
            }
        }

        // Strategy 2: Accessibility Tree clickable elements inspection
        val clickable = runCatching { scheduler.clickableElements() }.getOrDefault(emptyList())
        val matchedAnn = clickable.firstOrNull { ann ->
            val label = ann.label.lowercase()
            label.contains(targetLower) || targetLower.contains(label)
        }
        if (matchedAnn != null) {
            Log.d(TAG, "Grounded '$targetDescription' via clickable element -> (${matchedAnn.x}, ${matchedAnn.y})")
            return GroundingResult(
                x = matchedAnn.x,
                y = matchedAnn.y,
                confidence = 0.90f,
                source = Source.A11Y_TREE,
                matchedLabel = matchedAnn.label
            )
        }

        // Strategy 3: VLM spatial coordinate grounding
        if (screenshotBytes != null) {
            val vlmResponse = runCatching {
                val prompt = """
                    Identify the exact pixel coordinate or grid coordinate for the UI element described as: "$targetDescription".
                    If you see a grid overlay with letters A-J and numbers 1-10, return the cell (e.g. "C4").
                    Otherwise return "X: <pixel_x>, Y: <pixel_y>".
                    Respond ONLY with the coordinate.
                """.trimIndent()
                vlmClient.describe(screenshotBytes, prompt)
            }.getOrNull()

            if (!vlmResponse.isNullOrBlank()) {
                val clean = vlmResponse.trim()
                // Try grid pattern first (e.g. C4 or B10)
                val gridMatch = Regex("([A-Ja-j])\\s*([1-9]|10)").find(clean)
                if (gridMatch != null) {
                    val gridRef = "${gridMatch.groupValues[1]}${gridMatch.groupValues[2]}"
                    val coords = GridOverlay.gridToPixel(gridRef, screenWidth, screenHeight)
                    if (coords != null) {
                        Log.d(
                            TAG,
                            "Grounded '$targetDescription' via VLM Grid reference $gridRef -> (${coords.first}, ${coords.second})"
                        )
                        return GroundingResult(
                            x = coords.first,
                            y = coords.second,
                            confidence = 0.80f,
                            source = Source.GRID_FALLBACK,
                            matchedLabel = gridRef
                        )
                    }
                }

                // Try raw pixel coordinate match (e.g. "X: 540, Y: 1200" or "540, 1200")
                val pixelMatch = Regex("(\\d{2,4})\\s*[,xX:\\s]+\\s*(\\d{2,4})").find(clean)
                if (pixelMatch != null) {
                    val x = pixelMatch.groupValues[1].toIntOrNull()
                    val y = pixelMatch.groupValues[2].toIntOrNull()
                    if (x != null && y != null && x in 0..screenWidth && y in 0..screenHeight) {
                        Log.d(TAG, "Grounded '$targetDescription' via VLM direct pixels -> ($x, $y)")
                        return GroundingResult(
                            x = x,
                            y = y,
                            confidence = 0.75f,
                            source = Source.VLM_GROUNDING,
                            matchedLabel = clean
                        )
                    }
                }
            }
        }

        Log.w(TAG, "Could not ground target description '$targetDescription'")
        return null
    }
}
