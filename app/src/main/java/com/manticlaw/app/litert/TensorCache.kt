package com.manticlaw.app.litert

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Caches pre-allocated input/output tensors for LiteRT models.
 *
 * [Interpreter.run] requires the caller to pass pre-sized arrays matching
 * the model's tensor shapes. Allocating a new array per inference is
 * wasteful (the GC churn is significant at high inference rates). This
 * cache holds reusable arrays keyed by (modelPath, tensorRole, size).
 *
 * Thread safety: the internal map is concurrent. The arrays themselves are
 * NOT thread-safe — callers must ensure exclusive access during inference
 * (the [InterpreterPool] / [LiteRtEngine] mutex handles this).
 */
@Singleton
class TensorCache @Inject constructor() {

    private data class TensorKey(
        val modelPath: String,
        val role: Role,
        val size: Int,
    ) {
        enum class Role { INPUT_FLOAT, INPUT_INT, OUTPUT_FLOAT }
    }

    private val MAX_CACHE_SIZE = 50
    private val cache = ConcurrentHashMap<TensorKey, Any>()

    private fun checkCap() {
        if (cache.size > MAX_CACHE_SIZE) {
            val toEvict = cache.keys.take(cache.size - MAX_CACHE_SIZE + 10)
            toEvict.forEach { cache.remove(it) }
        }
    }

    fun inputFloat(modelPath: String, size: Int): FloatArray {
        val key = TensorKey(modelPath, TensorKey.Role.INPUT_FLOAT, size)
        checkCap()
        val cached = cache.computeIfAbsent(key) { FloatArray(size) } as FloatArray
        java.util.Arrays.fill(cached, 0f)
        return cached
    }

    fun inputInt(modelPath: String, size: Int): IntArray {
        val key = TensorKey(modelPath, TensorKey.Role.INPUT_INT, size)
        checkCap()
        val cached = cache.computeIfAbsent(key) { IntArray(size) } as IntArray
        java.util.Arrays.fill(cached, 0)
        return cached
    }

    fun outputFloat(modelPath: String, size: Int): FloatArray {
        val key = TensorKey(modelPath, TensorKey.Role.OUTPUT_FLOAT, size)
        checkCap()
        val cached = cache.computeIfAbsent(key) { FloatArray(size) } as FloatArray
        java.util.Arrays.fill(cached, 0f)
        return cached
    }

    /** Clear all cached tensors for a specific model. */
    fun clearForModel(modelPath: String) {
        cache.keys.filter { it.modelPath == modelPath }.forEach { cache.remove(it) }
    }

    /** Clear the entire cache. */
    fun clearAll() = cache.clear()

    /** Total number of cached tensors. */
    val size: Int get() = cache.size
}
