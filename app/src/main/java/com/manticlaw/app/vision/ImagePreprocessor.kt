package com.manticlaw.app.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * Preprocesses images before sending them to the VLM.
 *
 * Responsibilities:
 *  1. **Decode** raw bytes (WebP / PNG / JPEG) into a [Bitmap].
 *  2. **Resize** to fit within the VLM's optimal input dimensions (default
 *     768x768, matching the typical VLM pre-training resolution). Larger
 *     images waste bandwidth + tokens; smaller images lose detail.
 *  3. **Re-encode** as WebP (quality 80) for the smallest payload that
 *     preserves visual fidelity for the VLM.
 *
 * The preprocessor is stateless between calls. Thread safety: all methods
 * are safe to call from any thread. (M-17: the previously-injected BitmapPool
 * was never used and has been removed.)
 */
class ImagePreprocessor(
    private val maxDimension: Int = 768,
    private val quality: Int = 80,
) {

    /**
     * Decode [bytes] and re-encode at the optimal VLM resolution.
     *
     * @return the re-encoded bytes (WebP), or the original bytes if any
     *   step fails (graceful degradation — the VLM can often handle the
     *   original image even if it's oversized).
     */
    fun preprocess(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return bytes
        // Quick path: decode bounds only to check pixel dimensions.
        // Skip resize only if both dimensions are <= maxDimension.
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOptions)
        }
        if (boundsOptions.outWidth > 0 && boundsOptions.outHeight > 0 &&
            boundsOptions.outWidth <= maxDimension && boundsOptions.outHeight <= maxDimension
        ) {
            return bytes
        }

        val decoded = runCatching {
            // Compute a power-of-2 inSampleSize so we load at most 2× maxDimension
            // pixels on each side into memory. This reduces peak allocation by 4x-16x
            // on high-res screens before the software resize step below.
            val options = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(boundsOptions.outWidth, boundsOptions.outHeight)
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }.getOrNull() ?: return bytes

        try {
            val resized = resizeIfNeeded(decoded)
            try {
                val out = ByteArrayOutputStream()
                val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                val ok = resized.compress(format, quality, out)
                if (ok && out.size() > 0) {
                    return out.toByteArray()
                } else {
                    Log.w(TAG, "Bitmap compression failed; returning original bytes")
                    return bytes
                }
            } finally {
                if (resized !== decoded) runCatching { resized.recycle() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "preprocess failed: ${e.message}; returning original bytes")
            return bytes
        } finally {
            runCatching { decoded.recycle() }
        }
    }

    /**
     * Resize [src] so its longest side is <= [maxDimension], maintaining
     * aspect ratio. If [src] is already small enough, returns it unchanged.
     */
    private fun resizeIfNeeded(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val longest = maxOf(w, h)
        if (longest <= maxDimension) return src
        val scale = maxDimension.toFloat() / longest
        val newW = (w * scale).toInt().coerceAtLeast(1)
        val newH = (h * scale).toInt().coerceAtLeast(1)
        return runCatching {
            Bitmap.createScaledBitmap(src, newW, newH, true)
        }.getOrNull() ?: src
    }

    /**
     * Compute a power-of-2 [BitmapFactory.Options.inSampleSize] that keeps the
     * decoded bitmap within 2× [maxDimension] on each side, minimizing the peak
     * memory allocation before the software scaling step.
     *
     * The [BitmapFactory] spec guarantees that the output will be ≤ (inSampleSize * N)
     * pixels where N is the requested dimension, so using 2× target ensures the
     * scaled output still has enough pixels for a smooth software-resize to [maxDimension].
     */
    private fun computeInSampleSize(srcWidth: Int, srcHeight: Int): Int {
        val targetDim = maxDimension * 2 // 2× target for quality headroom
        var sampleSize = 1
        while ((srcWidth / sampleSize) > targetDim || (srcHeight / sampleSize) > targetDim) {
            sampleSize *= 2
        }
        return sampleSize
    }

    companion object {
        private const val TAG = "ImagePreprocessor"
    }
}
