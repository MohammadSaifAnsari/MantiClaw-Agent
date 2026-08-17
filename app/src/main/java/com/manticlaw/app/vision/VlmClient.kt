package com.manticlaw.app.vision

import com.manticlaw.app.data.prefs.SettingsRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Vision LLM client for screenshot / frame understanding.
 *
 * Implements the "vision fallback" half of the Manticlaw dual-track decisions:
 * when the structured accessibility tree is empty / messy / unparseable, the
 * agent loop can capture a screenshot and ask the VLM "what do you see, and
 * what should I tap?".
 *
 * Compatible with any OpenAI-style /chat/completions endpoint that supports
 * image_url content parts (OpenRouter Qwen-VL, GPT-4o, Claude, etc.).
 *
 * This class is a thin facade over [VisionPipeline] which handles
 * preprocessing, caching, retry, and response parsing.
 *
 * SCREENSHOT ANNOTATION: [describeWithAnnotation] overlays bounding boxes and
 * labels from the accessibility tree onto the screenshot before sending it to
 * the VLM. This dramatically improves coordinate accuracy because the VLM can
 * see exactly where each interactive element is, rather than guessing from
 * raw pixels.
 */
@Singleton
class VlmClient @Inject constructor(
    private val pipeline: VisionPipeline,
    private val settings: SettingsRepository,
) {

    /**
     * Ask the VLM a question about an image (compressed bytes — WebP or PNG).
     *
     * Delegates to [VisionPipeline] which handles preprocessing, caching,
     * retry, and response parsing.
     */
    suspend fun describe(
        pngBytes: ByteArray,
        question: String,
    ): String? {
        val processedBytes = applyGridIfEnabled(pngBytes)
        return pipeline.describe(processedBytes, question)
    }

    /** Convenience: load an image from a file path and ask the VLM about it. */
    suspend fun describeFile(path: String, question: String): String? {
        val bytes = runCatching {
            java.io.File(path).readBytes()
        }.getOrNull() ?: return null
        return describe(bytes, question)
    }

    /**
     * Ask the VLM about a screenshot WITH accessibility-tree annotations
     * overlaid. Each [Annotation] draws a colored bounding box + label on
     * the image before it's sent to the vision model.
     *
     * This improves VLM accuracy because the model can see:
     *   - Where each interactive element is (exact bounds)
     *   - What text/label each element has
     *   - The TAP coordinate for each element
     *
     * The annotated image is sent with the question, and the VLM's response
     * can reference the annotated coordinates directly.
     */
    suspend fun describeWithAnnotation(
        pngBytes: ByteArray,
        question: String,
        annotations: List<Annotation>,
    ): String? {
        if (annotations.isEmpty()) return describe(pngBytes, question)
        val annotatedBytes = runCatching { annotateImage(pngBytes, annotations) }.getOrNull()
            ?: return describe(pngBytes, question)
        // Include annotation context in the prompt so the VLM knows what the
        // boxes mean.
        val contextPrompt = buildString {
            append(question)
            append("\n\nAnnotated elements on the screenshot:")
            annotations.forEachIndexed { i, a ->
                append("\n[${i + 1}] ${a.label} at (${a.x},${a.y}) bounds=[${a.left},${a.top},${a.right},${a.bottom}]")
            }
        }
        return pipeline.describe(annotatedBytes, contextPrompt)
    }

    /**
     * One annotation to draw on a screenshot. [left/top/right/bottom] are in
     * pixel coordinates matching the screenshot bitmap. [x]/[y] are the TAP
     * target (center). [label] is the text to draw next to the box.
     */
    data class Annotation(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val x: Int,
        val y: Int,
        val label: String,
    )

    /**
     * Draw bounding boxes + labels on the image. Returns PNG bytes.
     */
    private fun annotateImage(imageBytes: ByteArray, annotations: List<Annotation>): ByteArray {
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, opts)
        val maxDim = maxOf(opts.outWidth, opts.outHeight)
        var sampleSize = 1
        while (maxDim / sampleSize > 1024) sampleSize *= 2

        val decodeOpts = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inMutable = true
        }
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, decodeOpts)
            ?: return imageBytes
        val scaleX = bitmap.width.toFloat() / opts.outWidth.coerceAtLeast(1).toFloat()
        val scaleY = bitmap.height.toFloat() / opts.outHeight.coerceAtLeast(1).toFloat()
        try {
            val canvas = android.graphics.Canvas(bitmap)
            val boxPaint = android.graphics.Paint().apply {
                color = android.graphics.Color.RED
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 4f
                isAntiAlias = true
            }
            val textPaint = android.graphics.Paint().apply {
                color = android.graphics.Color.RED
                textSize = 24f
                isAntiAlias = true
                setShadowLayer(2f, 1f, 1f, android.graphics.Color.BLACK)
            }
            val dotPaint = android.graphics.Paint().apply {
                color = android.graphics.Color.RED
                style = android.graphics.Paint.Style.FILL
                isAntiAlias = true
            }
            annotations.forEach { a ->
                val l = a.left * scaleX
                val t = a.top * scaleY
                val r = a.right * scaleX
                val b = a.bottom * scaleY
                val cx = a.x * scaleX
                val cy = a.y * scaleY
                canvas.drawRect(l, t, r, b, boxPaint)
                canvas.drawCircle(cx, cy, 6f, dotPaint)
                canvas.drawText(a.label.take(30), l, (t - 5f).coerceAtLeast(20f), textPaint)
            }
            val out = java.io.ByteArrayOutputStream()
            val format = if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                android.graphics.Bitmap.CompressFormat.JPEG
            }
            val ok = bitmap.compress(format, 85, out)
            if (ok && out.size() > 0) {
                return out.toByteArray()
            } else {
                return imageBytes
            }
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun applyGridIfEnabled(imageBytes: ByteArray): ByteArray {
        val useGrid = runCatching { settings.agentTuning.first().useGridOverlay }.getOrDefault(false)
        if (!useGrid) return imageBytes
        return runCatching {
            val bitmap = android.graphics.BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                ?: return imageBytes
            val gridBitmap = GridOverlay.apply(bitmap)
            val out = java.io.ByteArrayOutputStream()
            val format = if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                android.graphics.Bitmap.CompressFormat.JPEG
            }
            gridBitmap.compress(format, 85, out)
            if (gridBitmap !== bitmap) {
                gridBitmap.recycle()
            }
            bitmap.recycle()
            out.toByteArray()
        }.getOrDefault(imageBytes)
    }

    /** Clear the underlying vision cache (e.g. on memory pressure). */
    fun clearCache() = pipeline.clearCache()

    /** Number of cached vision responses. */
    val cacheSize: Int get() = pipeline.cacheSize
}
