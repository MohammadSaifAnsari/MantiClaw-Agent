package com.manticlaw.app.memory

import androidx.collection.LruCache
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cache for embedding vectors, keyed by document ID.
 *
 * Avoids re-computing embeddings for unchanged documents. Backed by an
 * [LruCache] bounded to ~1 MB (maxSize = 1024 KB) so it evicts the
 * least-recently-used entries instead of growing without bound as memories
 * accumulate.
 */
@Singleton
class EmbeddingCache @Inject constructor() {

    private val cache = object : LruCache<String, FloatArray>(1024 * 1024) {
        override fun sizeOf(key: String, value: FloatArray): Int {
            return key.length * 2 + value.size * 4
        }
    }

    @Synchronized
    fun put(docId: String, embedding: FloatArray) {
        cache.put(docId, embedding)
    }

    @Synchronized
    fun get(docId: String): FloatArray? = cache.get(docId)

    @Synchronized
    fun remove(docId: String) {
        cache.remove(docId)
    }

    @Synchronized
    fun clear() {
        cache.evictAll()
    }

    /** Remove entries not in [keepIds] (e.g. stale documents). */
    @Synchronized
    fun prune(keepIds: Set<String>) {
        val snapshot = cache.snapshot()
        val toRemove = snapshot.keys.filter { it !in keepIds }
        toRemove.forEach { cache.remove(it) }
    }

    val size: Int get() = cache.size()
}
