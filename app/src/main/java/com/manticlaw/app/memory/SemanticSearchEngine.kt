package com.manticlaw.app.memory

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Semantic search over memory entries using TF-IDF + cosine similarity,
 * upgraded to REAL dense embeddings when a LiteRT embedding model is present.
 *
 * Embedding path ([EmbeddingEngine]): the query and each document are
 * embedded with the on-device model (e.g. all-MiniLM-L6-v2 / USE-Lite) and
 * matched by cosine similarity on the real semantic space.
 *
 * Fallback path: with no model bundled (the repo's default state — all
 * models are user-provided), this class falls back to a zero-dependency
 * TF-IDF hash-projection approximation that is still good enough for the
 * agent loop's memory-retrieval needs:
 *
 *   1. Tokenize each memory into lowercase word tokens.
 *   2. Build a TF-IDF vector for each memory (term frequency × inverse document frequency).
 *   3. On query, build the query's TF vector and compute cosine similarity
 *      against every memory's TF-IDF vector.
 *   4. Return the top-K memories by similarity.
 *
 * The [search] API is identical on both paths; vectors are cached in
 * [EmbeddingCache] so repeated searches do not re-embed unchanged documents.
 */
@Singleton
class SemanticSearchEngine @Inject constructor(
    private val embeddingCache: EmbeddingCache,
    private val embeddingEngine: EmbeddingEngine?,
) {
    constructor() : this(EmbeddingCache(), null)

    private val documents = ConcurrentHashMap<String, DocEntry>()

    /** Add a document to the search index. */
    fun index(docId: String, content: String) {
        val tokens = tokenize(content)
        val tf = computeTf(tokens)
        documents[docId] = DocEntry(
            id = docId,
            content = content,
            tokens = tokens,
            tf = tf,
            embedding = FloatArray(0),
        )
        embeddingCache?.clear()
        invalidateIdfCache()
    }

    /** Remove a document from the index. */
    fun remove(docId: String) {
        documents.remove(docId)
        embeddingCache?.clear()
        invalidateIdfCache()
    }

    /**
     * Search the index for [query], returning the top [k] doc IDs by
     * cosine similarity to the query embedding.
     *
     * V-M12: both the query embedding AND each document's embedding are
     * (re)computed here using the CURRENT corpus state, so IDF weights
     * reflect the latest document set. The `embedding` field cached on
     * each [DocEntry] is computed at index time and goes stale as soon
     * as the next document is added — using it would zero-out scores
     * for the first document in a fresh corpus (its terms all have df=N=1
     * → idf=ln(2/2)=0). Recomputing per-search is O(n × dims) and cheap
     * for memory indices of <10k entries.
     *
     * RAG-UPGRADE: when an embedding model is available, [EmbeddingEngine]
     * produces the vectors (cached per doc in [EmbeddingCache]) and the
     * TF-IDF hash projection is only used as the no-model fallback. The
     * fallback returns null consistently (engine absent / inference error),
     * so a search never mixes vector spaces mid-call.
     */
    suspend fun search(query: String, k: Int = 5): List<SearchResult> {
        val queryTokens = tokenize(query)
        if (query.isBlank() || queryTokens.isEmpty()) return emptyList()
        val queryTf = computeTf(queryTokens)
        val queryEmbedding = embeddingEngine?.embed(query) ?: buildEmbedding(queryTf)

        return documents.values
            .map { doc ->
                val cached = embeddingCache.get(doc.id)
                val docEmbedding = cached ?: (embeddingEngine?.embed(doc.content) ?: buildEmbedding(doc.tf))
                    .also { embeddingCache.put(doc.id, it) }
                SearchResult(
                    docId = doc.id,
                    content = doc.content,
                    score = cosineSimilarity(queryEmbedding, docEmbedding),
                )
            }
            .filter { it.score > 0.0f }
            .sortedByDescending { it.score }
            .take(k)
    }

    /**
     * V-M11: batched search — runs [search] for each query and returns the
     * per-query top-k results. Provided as a convenience for callers that
     * need to score multiple queries against the same index (e.g. retrieving
     * context for several candidate agent actions at once).
     *
     * NOTE: this is still O(n × |queries|). For production scale (>10k docs
     * or >100 queries per turn), integrate an ANN index (FAISS, HNSW) keyed
     * by the same embedding space — the [EmbeddingCache] already holds the
     * per-doc vectors needed to seed such an index.
     */
    suspend fun searchBatch(queries: List<String>, k: Int = 5): List<List<SearchResult>> =
        queries.map { q -> search(q, k) }

    /** Clear the entire index. */
    fun clear() {
        documents.clear()
        embeddingCache?.clear()
        invalidateIdfCache()
    }

    val size: Int get() = documents.size

    // ---- Internal ----

    // V-M12: per-term IDF cache. TF alone treats common words (e.g. "photo")
    // with the same weight as rare words (e.g. "parrot"); multiplying by IDF
    // down-weights terms that appear in most documents so they contribute
    // less to the cosine similarity. The cache is invalidated on index/remove.
    private val idfLock = Any()
    private val idfCache = mutableMapOf<String, Float>()

    private fun invalidateIdfCache() = synchronized(idfLock) {
        idfCache.clear()
    }

    private fun idf(term: String): Float = synchronized(idfLock) {
        idfCache.getOrPut(term) {
            val df = documents.values.count { doc -> term in doc.tf }
            if (df == 0) 1.0f else (1.0f + kotlin.math.ln((documents.size + 1f) / (df + 1f)))
        }
    }

    private fun tokenize(text: String): List<String> {
        val lower = text.lowercase()
        val cjkTokens = mutableListOf<String>()
        val nonCjkBuilder = StringBuilder()
        for (char in lower) {
            val block = Character.UnicodeBlock.of(char)
            if (block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                block == Character.UnicodeBlock.HIRAGANA ||
                block == Character.UnicodeBlock.KATAKANA ||
                block == Character.UnicodeBlock.HANGUL_SYLLABLES
            ) {
                cjkTokens.add(char.toString())
                nonCjkBuilder.append(" ")
            } else {
                nonCjkBuilder.append(char)
            }
        }
        val wordTokens = nonCjkBuilder.toString()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length > 1 }
            .filter { it !in STOP_WORDS }

        return wordTokens + cjkTokens
    }

    private fun computeTf(tokens: List<String>): Map<String, Float> {
        if (tokens.isEmpty()) return emptyMap()
        val counts = tokens.groupingBy { it }.eachCount()
        val size = tokens.size.toFloat()
        return counts.mapValues { it.value / size }
    }

    /**
     * Build a dense embedding from a TF map (FALLBACK path only — used when
     * no LiteRT embedding model is present; see [EmbeddingEngine]). Uses a
     * hash-based projection into a fixed-dimensional space (default 256
     * dims) so we don't need a vocabulary. This is a cheap approximation
     * of a real embedding model.
     *
     * V-M12: weights are now TF×IDF, not plain TF. This down-weights terms
     * that appear in most documents so they contribute less to cosine
     * similarity — the class KDoc claims TF-IDF and now it actually is.
     */
    private fun buildEmbedding(tf: Map<String, Float>, dims: Int = 256): FloatArray {
        val vec = FloatArray(dims)
        for ((word, weight) in tf) {
            val tfidf = weight * idf(word)
            if (tfidf == 0f) continue
            val hash = word.hashCode()
            for (d in 0 until dims) {
                val proj = (((hash xor (d * 0x9E3779B9.toInt())) shr (d % 32)) and 1) - 0.5f
                vec[d] += proj * tfidf
            }
        }
        // L2 normalize.
        val norm = Math.sqrt(vec.fold(0.0) { acc, v -> acc + v * v }.toDouble()).toFloat()
        if (norm > 0) for (d in 0 until dims) vec[d] /= norm
        return vec
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        // Both vectors are already L2-normalized, so dot product = cosine.
        return dot
    }

    data class DocEntry(
        val id: String,
        val content: String,
        val tokens: List<String>,
        val tf: Map<String, Float>,
        val embedding: FloatArray,
    )

    data class SearchResult(
        val docId: String,
        val content: String,
        val score: Float,
    )

    private companion object {
        val STOP_WORDS = setOf(
            "the", "a", "an", "and", "or", "but", "is", "are", "was", "were",
            "be", "been", "being", "have", "has", "had", "do", "does", "did",
            "will", "would", "could", "should", "may", "might", "must", "can",
            "this", "that", "these", "those", "i", "you", "he", "she", "it",
            "we", "they", "what", "which", "who", "when", "where", "why", "how",
            "for", "to", "of", "in", "on", "at", "by", "with", "from", "as",
        )
    }
}
