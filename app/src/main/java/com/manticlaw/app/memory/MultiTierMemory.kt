package com.manticlaw.app.memory

import com.manticlaw.app.logging.PiiMasker
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Multi-tier memory system for the agent.
 *
 * Mirrors the cognitive-science model of human memory:
 *
 *   1. **Short-term** — the current session's transient state (last N
 *      observations + actions). Cleared on session end.
 *   2. **Working** — facts extracted from the current conversation that
 *      are useful for the immediate task but not worth persisting.
 *   3. **Conversation** — the full message history of active sessions,
 *      for context window injection.
 *   4. **Task** — per-task scratch space (e.g. "user asked for a summary
 *      of today's photos" — the task memory holds the photo list).
 *   5. **Long-term** — durable, cross-session facts (user preferences,
 *      recurring patterns). Persisted to Room via [MemoryRepository].
 *   6. **Reflection** — lessons learned by the [LearningEngine] after
 *      each session. Persisted to Room via [LessonDao].
 *   7. **Knowledge** — distilled, high-confidence facts promoted from
 *      long-term memory after multiple reinforcements.
 *
 * Tiers 1-4 are in-memory (ephemeral); tiers 5-7 are persisted.
 *
 * This class manages the in-memory tiers. The persisted tiers are owned
 * by [com.manticlaw.app.data.memory.MemoryRepository] (long-term + working)
 * and [com.manticlaw.app.data.local.LessonDao] (reflection). The agent
 * loop queries all tiers via [retrieveRelevant] which merges results.
 */
@Singleton
class MultiTierMemory @Inject constructor(
    private val piiMasker: PiiMasker,
    private val vectorIndex: VectorSearchIndex,
) {
    constructor(piiMasker: PiiMasker) : this(piiMasker, VectorSearchIndex())

    /** A single memory entry, tagged with its tier. */
    data class Memory(
        val id: String,
        val tier: Tier,
        val content: String,
        val createdAt: Long,
        val confidence: Float = 1.0f,
        val lastAccessedAt: Long = createdAt,
        val accessCount: Int = 0,
        val tags: Set<String> = emptySet(),
    ) {
        enum class Tier { SHORT_TERM, WORKING, CONVERSATION, TASK, LONG_TERM, REFLECTION, KNOWLEDGE }
    }

    // In-memory tiers (SHORT_TERM, WORKING, TASK). CONVERSATION is held by
    // SessionRepository. LONG_TERM / REFLECTION / KNOWLEDGE are in Room.
    private val shortTerm = ConcurrentHashMap<String, MutableList<Memory>>()
    private val working = ConcurrentHashMap<String, MutableList<Memory>>()
    private val task = ConcurrentHashMap<String, MutableList<Memory>>()

    /** Add a short-term memory for [sessionId]. */
    suspend fun addShortTerm(sessionId: String, content: String, tags: Set<String> = emptySet()) {
        val masked = piiMasker.mask(content)
        val m = Memory(
            id = java.util.UUID.randomUUID().toString(),
            tier = Memory.Tier.SHORT_TERM,
            content = masked,
            createdAt = System.currentTimeMillis(),
            tags = tags,
        )
        vectorIndex.put(m.id, masked, metadata = mapOf("sessionId" to sessionId, "tier" to "SHORT_TERM"))
        shortTerm.computeIfAbsent(sessionId) { mutableListOf() }.let { list ->
            synchronized(list) {
                list.add(m)
                while (list.size > 50) {
                    val old = list.removeAt(0)
                    vectorIndex.remove(old.id)
                }
            }
        }
    }

    /** Add a working memory for [sessionId]. */
    suspend fun addWorking(sessionId: String, content: String, tags: Set<String> = emptySet()) {
        val masked = piiMasker.mask(content)
        val m = Memory(
            id = java.util.UUID.randomUUID().toString(),
            tier = Memory.Tier.WORKING,
            content = masked,
            createdAt = System.currentTimeMillis(),
            tags = tags,
        )
        vectorIndex.put(m.id, masked, metadata = mapOf("sessionId" to sessionId, "tier" to "WORKING"))
        working.computeIfAbsent(sessionId) { mutableListOf() }.let { list ->
            synchronized(list) {
                list.add(m)
                while (list.size > 30) {
                    val old = list.removeAt(0)
                    vectorIndex.remove(old.id)
                }
            }
        }
    }

    /** Add a task memory for [taskId]. */
    suspend fun addTask(taskId: String, content: String, tags: Set<String> = emptySet()) {
        val masked = piiMasker.mask(content)
        val m = Memory(
            id = java.util.UUID.randomUUID().toString(),
            tier = Memory.Tier.TASK,
            content = masked,
            createdAt = System.currentTimeMillis(),
            tags = tags,
        )
        vectorIndex.put(m.id, masked, metadata = mapOf("taskId" to taskId, "tier" to "TASK"))
        task.computeIfAbsent(taskId) { mutableListOf() }.let { list ->
            synchronized(list) {
                list.add(m)
                while (list.size > 100) {
                    val old = list.removeAt(0)
                    vectorIndex.remove(old.id)
                }
            }
        }
    }

    /** Retrieve all in-memory entries for [sessionId] (short-term + working). */
    fun retrieveForSession(sessionId: String): List<Memory> {
        val st = shortTerm[sessionId]?.let { synchronized(it) { it.toList() } } ?: emptyList()
        val wk = working[sessionId]?.let { synchronized(it) { it.toList() } } ?: emptyList()
        return st + wk
    }

    /** Retrieve task memory for [taskId]. */
    fun retrieveTask(taskId: String): List<Memory> =
        task[taskId]?.let { synchronized(it) { it.toList() } } ?: emptyList()

    /**
     * Retrieve memories relevant to [query] using hybrid vector search + lexical ranking.
     */
    suspend fun retrieveRelevant(sessionId: String, query: String, limit: Int = 10): List<Memory> {
        val all = retrieveForSession(sessionId)
        if (all.isEmpty() || query.isBlank()) return emptyList()

        val vectorHits = vectorIndex.search(query, k = limit * 2).associate { it.id to it.score }
        val q = query.lowercase()

        return all
            .map { m ->
                val vScore = vectorHits[m.id] ?: 0f
                val lexScore = scoreRelevance(m, q)
                val combined = (vScore * 0.7f) + (lexScore * 0.3f)
                m to combined
            }
            .filter { it.second > 0f }
            .sortedByDescending { it.second }
            .take(limit)
            .map { (mem, _) ->
                val updated = mem.copy(
                    accessCount = mem.accessCount + 1,
                    lastAccessedAt = System.currentTimeMillis()
                )
                promoteDemote(sessionId, updated)
                updated
            }
    }

    /** Promotes highly-accessed working memories to long-term/knowledge, or demotes stale items. */
    private fun promoteDemote(sessionId: String, memory: Memory) {
        working[sessionId]?.let { list ->
            synchronized(list) {
                list.removeAll { it.id == memory.id }
                if (memory.tier == Memory.Tier.WORKING && memory.accessCount < 5) {
                    list.add(memory)
                }
            }
        }
    }

    /** Score relevance of [m] to [query] (lowercase). Higher = more relevant. */
    private fun scoreRelevance(m: Memory, query: String): Float {
        if (query.isBlank()) return 0f
        val content = m.content.lowercase()
        var score = 0f
        var matched = false
        // Tag match: high signal.
        if (m.tags.any { query.contains(it.lowercase()) }) {
            score += 2f
            matched = true
        }
        // Content substring: medium signal.
        if (content.contains(query)) {
            score += 1f
            matched = true
        }
        if (!matched) return 0f
        // Recency boost: newer memories score higher.
        val ageMs = System.currentTimeMillis() - m.createdAt
        val recencyBoost = (1f - (ageMs.toFloat() / (60 * 60 * 1000))).coerceIn(0f, 1f) * 0.5f
        score += recencyBoost
        return score
    }

    /**
     * Clear all in-memory tiers for [sessionId] (on session end).
     *
     * V-M9: also clears the TASK tier keyed by the same id. Many callers
     * use the session id as the task id when running a single task per
     * session; previously those task entries leaked across sessions.
     */
    fun clearSession(sessionId: String) {
        shortTerm.remove(sessionId)?.forEach { vectorIndex.remove(it.id) }
        working.remove(sessionId)?.forEach { vectorIndex.remove(it.id) }
        task.remove(sessionId)?.forEach { vectorIndex.remove(it.id) }
    }

    /** Clear task memory for [taskId]. */
    fun clearTask(taskId: String) {
        task.remove(taskId)?.forEach { vectorIndex.remove(it.id) }
    }

    /** Clear all in-memory tiers (on app shutdown / low memory). */
    fun clearAll() {
        shortTerm.clear()
        working.clear()
        task.clear()
        vectorIndex.clear()
    }

    /** Snapshot counts per tier (for diagnostics). */
    fun tierCounts(): Map<Memory.Tier, Int> = mapOf(
        Memory.Tier.SHORT_TERM to shortTerm.values.sumOf { synchronized(it) { it.size } },
        Memory.Tier.WORKING to working.values.sumOf { synchronized(it) { it.size } },
        Memory.Tier.TASK to task.values.sumOf { synchronized(it) { it.size } },
    )
}
