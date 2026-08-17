package com.manticlaw.app.vision

import android.util.Base64
import android.util.Log
import com.manticlaw.app.core.retry
import com.manticlaw.app.data.llm.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Retry policy for VLM requests.
 *
 * VLM calls are more expensive than text-only LLM calls (image encoding +
 * larger prompts), so we retry less aggressively: 2 attempts with 1.5s
 * backoff. Retries are limited to transient failures (IOException, 5xx,
 * 429) — authentication and client errors propagate immediately.
 */
object VisionRetryPolicy {
    const val MAX_ATTEMPTS = 2
    const val BASE_DELAY_MS = 1500L
    const val MAX_DELAY_MS = 6000L

    fun isRetryable(t: Throwable): Boolean = when (t) {
        is java.io.IOException -> true
        is RuntimeException -> {
            val msg = t.message.orEmpty()
            msg.contains("HTTP 5") || msg.contains("HTTP 429") || msg.contains("HTTP 502") || msg.contains("HTTP 503") || msg.contains("HTTP 504")
        }
        else -> false
    }
}

/**
 * End-to-end vision pipeline: preprocess → encode → cache → upload → parse.
 *
 * This is the production replacement for the ad-hoc logic in [VlmClient.describe].
 * It delegates to:
 *   - [ImagePreprocessor] for resize + re-encode.
 *   - [VisionCache] for response caching.
 *   - [VisionRequestBuilder] for payload construction.
 *   - [VisionResponseParser] for response extraction.
 *   - [VisionRetryPolicy] for transient-failure retry.
 *
 * The pipeline is a [Singleton] so the [VisionCache] is shared across all
 * callers (agent loop, skills, UI). Thread safety: all collaborators are
 * thread-safe; the pipeline itself is stateless.
 */
@Singleton
class VisionPipeline @Inject constructor(
    private val http: OkHttpClient,
    private val json: Json,
    private val settings: com.manticlaw.app.data.prefs.SettingsRepository,
) {

    // M-17: the fixed-size BitmapPool was injected into ImagePreprocessor but
    // never used (preprocess resizes to a variable aspect ratio that a fixed
    // 768x768 pooled bitmap can't back without padding/crashes). Removed per the
    // finding's 'delete the pool' option; BitmapPool remains available elsewhere.
    private val preprocessor = ImagePreprocessor()
    private val cache = VisionCache()
    private val requestBuilder = VisionRequestBuilder()
    private val parser = VisionResponseParser(json)

    /**
     * Ask the VLM a question about [imageBytes]. Returns the model's text
     * answer, or null on failure (after all retries exhausted).
     *
     * Pipeline:
     *   1. Check [VisionCache] — return immediately on hit.
     *   2. Preprocess (resize + re-encode to WebP).
     *   3. Base64-encode + construct data URI.
     *   4. Build the OpenAI-compat payload via [VisionRequestBuilder].
     *   5. POST to the VLM endpoint with retry per [VisionRetryPolicy].
     *   6. Parse the response via [VisionResponseParser].
     *   7. Cache the result.
     */
    suspend fun describe(imageBytes: ByteArray, question: String): String? {
        // Read the model config ONCE (M-18) so the cache is scoped per
        // provider/model (V-D19) and the payload build shares the same cfg.
        val cfg = settings.modelConfig.first()
        if (cfg.vlmApiKey.isBlank() || cfg.vlmBaseUrl.isBlank()) return null

        // 1. Cache check — scoped by provider (base URL) + model so switching
        //    providers/models never returns a stale cached response.
        cache.get(imageBytes, question, cfg.vlmBaseUrl, cfg.vlmModel)?.let { return it }

        // 2. Preprocess
        val processed = preprocessor.preprocess(imageBytes)

        // 3. Encode
        val b64 = Base64.encodeToString(processed, Base64.NO_WRAP)
        val mime = sniffImageMime(processed)
        val dataUri = "data:$mime;base64,$b64"

        // 4. Build payload
        val payload = requestBuilder.build(cfg, dataUri, question)

        // 5. Upload with retry — rethrow CancellationException so a cancelled
        //    describe() propagates instead of masquerading as a VLM failure.
        val result = try {
            retry(
                maxAttempts = VisionRetryPolicy.MAX_ATTEMPTS,
                baseDelayMs = VisionRetryPolicy.BASE_DELAY_MS,
                maxDelayMs = VisionRetryPolicy.MAX_DELAY_MS,
                retryable = VisionRetryPolicy::isRetryable,
            ) {
                val req = Request.Builder()
                    .url(cfg.vlmBaseUrl.trimEnd('/') + "/chat/completions")
                    .header("Authorization", "Bearer ${cfg.vlmApiKey}")
                    .header("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).await().use { r ->
                    if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
                    val body = r.body?.string().orEmpty()
                    parser.parse(body)?.text
                        ?: throw RuntimeException("Malformed VLM response")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "VLM describe failed: ${e.message}")
            null
        }

        // 6. Cache + return
        if (result != null) {
            cache.put(imageBytes, question, result, cfg.vlmBaseUrl, cfg.vlmModel)
        }
        return result
    }

    /**
     * V-L1: SIMULATED streaming — emits the full VLM response in ~32-char
     * chunks for UI compatibility. This is NOT true token streaming; the
     * underlying [describe] call completes before chunks are emitted, so the
     * first chunk arrives only after the full VLM response is available.
     * Renamed from `stream` to make the simulation explicit. The legacy
     * `stream` alias is kept below for source-compat with out-of-scope callers.
     */
    fun streamSimulated(imageBytes: ByteArray, question: String): Flow<String> = flow {
        val full = describe(imageBytes, question) ?: return@flow
        // Emit in ~32-char chunks to simulate streaming.
        var i = 0
        while (i < full.length) {
            val end = (i + 32).coerceAtMost(full.length)
            emit(full.substring(i, end))
            i = end
        }
    }.flowOn(Dispatchers.IO)

    /** Source-compat alias for [streamSimulated] (V-L1). */
    fun stream(imageBytes: ByteArray, question: String): Flow<String> =
        streamSimulated(imageBytes, question)

    /** Clear the vision cache (e.g. on memory pressure). */
    fun clearCache() = cache.clear()

    /** Number of cached vision responses. */
    val cacheSize: Int get() = cache.size

    /**
     * V-M1: tear down the vision cache's scheduled sweep executor. Call from
     * the app's lifecycle teardown (e.g. ManticlawApplication.onTerminate or a
     * ProcessLifecycle ON_STOP observer). onTerminate is unreliable on real
     * devices, so this method is intentionally idempotent and safe to skip —
     * the sweep thread is a daemon and won't block JVM exit.
     */
    fun shutdown() {
        cache.close()
    }

    /**
     * Sniff the image MIME type from the magic byte signature.
     * (Mirrored from VlmClient for the pipeline's internal use.)
     */
    private fun sniffImageMime(bytes: ByteArray): String = when {
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() -> "image/webp"
        bytes.size >= 4 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
        else -> "image/png"
    }

    companion object {
        private const val TAG = "VisionPipeline"
    }
}
