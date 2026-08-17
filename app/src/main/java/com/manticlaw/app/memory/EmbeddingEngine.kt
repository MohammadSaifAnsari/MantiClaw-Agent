package com.manticlaw.app.memory

import android.util.Log
import androidx.collection.LruCache
import com.manticlaw.app.data.local.LiteRtEngine
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * REAL dense-text embeddings via LiteRT — replaces the hash-projection
 * approximation used by [SemanticSearchEngine] / [VectorSearchIndex] whenever
 * a compatible embedding model is present.
 *
 * Model contract (see assets/models/README.md → "Embedding models"): drop a
 * `.tflite` sentence-embedding model into assets/models and it is picked up
 * automatically at [DEFAULT_MODEL]. Two input signatures are supported,
 * auto-detected by probing the model's input tensors:
 *
 *   1. Single STRING input — e.g. Universal Sentence Encoder Lite
 *      (`[1] string → [1, N] float`). No tokenizer required.
 *   2. 2-3 INT inputs — e.g. MiniLM (input_ids / attention_mask /
 *      token_type_ids, all int32 `[1, seqLen] → [1, N] float`). Requires a
 *      WordPiece-style tokenizer registered via [registerTokenizer] (the
 *      vocab is user-provided next to the model file, keyed by model spec).
 *
 * Failure handling: when no model is present, LiteRT is unavailable, an
 * inference throws, or the input signature is unsupported, [embed] returns
 * null and callers fall back to their deterministic hash projection — the
 * app keeps functioning with zero models, matching the rest of the app's
 * user-provided-model convention (ModelManager / LocalLlmClient).
 *
 * Results are memoized per (model spec, text hash) in a bounded LRU so
 * repeated queries do not re-run the interpreter.
 */
@Singleton
class EmbeddingEngine @Inject constructor(
    private val liteRt: LiteRtEngine?,
) {
    /** Test convenience — LiteRT absent ⇒ [embed] always falls back. */
    constructor() : this(null)

    private val tokenizers = java.util.concurrent.ConcurrentHashMap<String, (String) -> IntArray>()

    /**
     * Register a tokenizer for an INT-input model spec. [encode] must return
     * WordPiece token ids INCLUDING [CLS]/[SEP]; ids beyond the model's max
     * sequence length are truncated and the remainder padded with 0.
     */
    fun registerTokenizer(modelSpec: String, encode: (String) -> IntArray) {
        tokenizers[modelSpec] = encode
    }

    // Bounded LRU (~512 vectors × 384 floats). LruCache is internally
    // synchronized, so embed() is safe under concurrent searches.
    private val cache = object : LruCache<String, FloatArray>(512 * 384 * 4) {
        override fun sizeOf(key: String, value: FloatArray): Int = key.length + value.size * 4
    }

    /**
     * Embed [text] as an L2-normalized dense vector, or null when no model
     * can be used (see class KDoc). Never throws — inference failures
     * degrade to the caller's fallback path.
     */
    suspend fun embed(text: String, modelSpec: String = DEFAULT_MODEL): FloatArray? {
        if (text.isBlank()) return null
        val key = "$modelSpec|${sha256(text)}"
        cache.get(key)?.let { return it }
        val eng = liteRt ?: return null
        if (!eng.isAvailable) return null

        // Probe how many input tensors the model expects. inputShape() returns
        // null when the asset is missing / unloadable — that is the "no model
        // present" signal.
        val inputCount = runCatching { (0..3).count { eng.inputShape(modelSpec, it) != null } }
            .getOrDefault(0)
        if (inputCount == 0) return null

        val vector = try {
            when {
                inputCount >= 2 -> embedIntInputs(eng, modelSpec, text, inputCount)
                else -> embedStringInput(eng, modelSpec, text)
                    ?: embedIntInputs(eng, modelSpec, text, inputCount)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "embed() failed for $modelSpec: ${t.message}")
            null
        } ?: return null

        cache.put(key, vector)
        return vector
    }

    /**
     * Signature 1: single string input (USE-Lite style). The TFLite Java API
     * accepts a String array for string tensors — no tokenizer involved.
     */
    private suspend fun embedStringInput(eng: LiteRtEngine, modelSpec: String, text: String): FloatArray? {
        val dims = outputDims(eng, modelSpec) ?: return null
        val out = FloatArray(dims)
        eng.run(modelSpec, inputs = mapOf(0 to arrayOf(text)), outputs = mapOf(0 to out))
        return normalize(out)
    }

    /**
     * Signature 2: 2-3 int inputs (MiniLM-style). Requires a registered
     * tokenizer; pads/truncates to the model's sequence length and feeds
     * input_ids + attention_mask (+ token_type_ids when present).
     */
    private suspend fun embedIntInputs(
        eng: LiteRtEngine,
        modelSpec: String,
        text: String,
        inputCount: Int,
    ): FloatArray? {
        val encode = tokenizers[modelSpec] ?: return null
        val seqLen = eng.inputShape(modelSpec, 0)?.lastOrNull() ?: return null
        if (seqLen <= 0 || seqLen > 2048) return null
        val ids = runCatching { encode(text) }.getOrNull() ?: return null
        val clamped = if (ids.size > seqLen) ids.copyOfRange(0, seqLen) else ids
        val inputIds = IntArray(seqLen)
        clamped.copyInto(inputIds, 0, 0, clamped.size)

        val inputs = mutableMapOf<Int, Any>(0 to inputIds)
        if (inputCount >= 2) {
            val mask = IntArray(seqLen)
            for (i in clamped.indices) mask[i] = 1
            inputs[1] = mask
        }
        if (inputCount >= 3) inputs[2] = IntArray(seqLen) // token_type_ids: all zeros (single segment)

        val dims = outputDims(eng, modelSpec) ?: return null
        val out = FloatArray(dims)
        eng.run(modelSpec, inputs = inputs, outputs = mapOf(0 to out))
        return normalize(out)
    }

    /** Output embedding dimensionality from the model's output tensor shape. */
    private suspend fun outputDims(eng: LiteRtEngine, modelSpec: String): Int? {
        val shape = eng.outputShape(modelSpec, 0) ?: return null
        val dims = shape.lastOrNull() ?: return null
        return if (dims in 1..4096) dims else null
    }

    private fun normalize(vec: FloatArray): FloatArray? {
        var sum = 0.0
        for (v in vec) sum += v * v
        if (sum <= 0.0) return null
        val norm = sqrt(sum).toFloat()
        for (i in vec.indices) vec[i] /= norm
        return vec
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Where the app looks for a bundled embedding model (assets-relative). */
        const val DEFAULT_MODEL = "models/all-minilm-l6-v2.tflite"
        private const val TAG = "EmbeddingEngine"
    }
}
