package com.manticlaw.app.vision

import android.util.Log
import com.manticlaw.app.accessibility.GestureManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * VLM-grounded tap executor.
 *
 * When the accessibility tree returns an empty or sparse set of actionable nodes
 * (common in Flutter, React Native, Canvas-based apps, or games), the normal
 * [AccessibilityExecutor.tapElementByText] path fails with "no matching node".
 *
 * This class bridges the gap by:
 *   1. Asking the [VisionPipeline] to describe the screen and locate the element.
 *   2. Parsing the VLM's natural-language response for coordinate hints.
 *   3. Normalizing coordinates from VLM image space (768x768, the VisionPipeline's
 *      max-dimension) to real screen pixel space.
 *   4. Dispatching a physical gesture tap at the extracted coordinates via the
 *      caller-supplied [GestureManager].
 *
 * This is a best-effort fallback — it is less reliable than direct accessibility
 * node clicking because:
 *   a) The VLM's coordinate estimates are approximate (±30px).
 *   b) Screen dimensions vary across devices and orientations.
 *   c) The VLM may describe a location without providing explicit coordinates.
 *
 * When no coordinates can be extracted from the VLM response, returns false
 * so the caller can surface a clear failure to the agent loop.
 *
 * Thread safety: stateless, safe to call from any coroutine context.
 */
@Singleton
class VisionGroundedTapper @Inject constructor(
    private val pipeline: VisionPipeline,
) {

    /**
     * Ask the VLM to locate [description] in [imageBytes] and tap it.
     *
     * @param imageBytes  the current screen capture (WebP or PNG bytes)
     * @param description natural-language description of the element to tap
     *                    (e.g. "shutter button", "Send button", "search icon")
     * @param screenWidth  real screen width in pixels (for coordinate normalization)
     * @param screenHeight real screen height in pixels (for coordinate normalization)
     * @param gestureManager the gesture dispatcher bound to the active a11y service
     * @return true if coordinates were extracted AND the gesture was dispatched
     */
    suspend fun tapByDescription(
        imageBytes: ByteArray,
        description: String,
        screenWidth: Int,
        screenHeight: Int,
        gestureManager: GestureManager,
    ): Boolean {
        if (imageBytes.isEmpty()) return false
        if (screenWidth <= 0 || screenHeight <= 0) return false

        // Ask the VLM to find the element and report its center coordinates (in 768x768 reference space).
        val question = "Find the '$description' element on screen. " +
            "Reply with ONLY the coordinates in the format: x=NNN y=NNN " +
            "(where NNN are pixel values in a 768x768 normalized coordinate space). " +
            "If not visible, reply: NOT_FOUND"

        val answer = runCatching {
            pipeline.describe(imageBytes, question)
        }.getOrNull() ?: return false

        if (answer.isBlank() || answer.contains("NOT_FOUND", ignoreCase = true)) {
            Log.d(TAG, "VLM: element '$description' not found on screen")
            return false
        }

        // Parse "x=NNN y=NNN" from the VLM response.
        val coords = parseCoordinates(answer) ?: run {
            Log.w(TAG, "VLM: could not parse coordinates from '$answer'")
            return false
        }

        // Normalize from VLM image space to real screen pixel space preserving aspect ratio.
        // ImagePreprocessor scales images so the longest dimension is VLM_IMAGE_DIM (768).
        val maxX = (screenWidth - 1).coerceAtLeast(0)
        val maxY = (screenHeight - 1).coerceAtLeast(0)
        val maxDim = maxOf(screenWidth, screenHeight).toFloat().coerceAtLeast(1f)
        val scale = VLM_IMAGE_DIM.toFloat() / maxDim
        val screenX = (coords.first / scale).toInt().coerceIn(0, maxX)
        val screenY = (coords.second / scale).toInt().coerceIn(0, maxY)

        Log.i(
            TAG,
            "VLM grounded tap: '$description' @ VLM(${coords.first},${coords.second}) → screen($screenX,$screenY)"
        )

        return gestureManager.tap(screenX, screenY)
    }

    /**
     * Parse a coordinate pair from a VLM response string.
     *
     * Supported formats (case-insensitive):
     *   - "x=123 y=456"
     *   - "x: 123, y: 456"
     *   - "(123, 456)"
     *   - "123,456"
     *   - "at 123 456"
     *
     * Returns null if no numeric pair can be extracted.
     */
    private fun parseCoordinates(text: String): Pair<Int, Int>? {
        // Pattern 1: x=NNN y=NNN or x:NNN y:NNN
        COORD_PATTERN_XY.find(text)?.let { m ->
            val x = m.groupValues[1].toIntOrNull() ?: return@let null
            val y = m.groupValues[2].toIntOrNull() ?: return@let null
            if (x in 0..VLM_IMAGE_DIM && y in 0..VLM_IMAGE_DIM) return Pair(x, y)
        }

        // Pattern 2: (NNN, NNN) or NNN,NNN
        COORD_PATTERN_TUPLE.find(text)?.let { m ->
            val x = m.groupValues[1].toIntOrNull() ?: return@let null
            val y = m.groupValues[2].toIntOrNull() ?: return@let null
            if (x in 0..VLM_IMAGE_DIM && y in 0..VLM_IMAGE_DIM) return Pair(x, y)
        }

        // Pattern 3: any two consecutive 1-3 digit numbers (loose fallback)
        COORD_PATTERN_LOOSE.find(text)?.let { m ->
            val x = m.groupValues[1].toIntOrNull() ?: return@let null
            val y = m.groupValues[2].toIntOrNull() ?: return@let null
            // Sanity check: must be plausible 768x768 coordinates
            if (x in 0..768 && y in 0..768) return Pair(x, y)
        }

        return null
    }

    companion object {
        private const val TAG = "VisionGroundedTapper"

        /** The VisionPipeline's max image dimension for coordinate normalization. */
        private const val VLM_IMAGE_DIM = 768

        private val COORD_PATTERN_XY = Regex(
            "x[=:\\s]+(\\d{1,4})\\s*[,\\s]\\s*y[=:\\s]+(\\d{1,4})",
            RegexOption.IGNORE_CASE,
        )
        private val COORD_PATTERN_TUPLE = Regex(
            "\\(?\\s*(\\d{1,4})\\s*[,;]\\s*(\\d{1,4})\\s*\\)?",
        )
        private val COORD_PATTERN_LOOSE = Regex(
            "\\b(\\d{1,3})\\b[^\\d]{1,10}\\b(\\d{1,3})\\b",
        )
    }
}
