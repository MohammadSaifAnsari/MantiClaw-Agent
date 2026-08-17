package com.manticlaw.app.memory

import android.util.Log
import com.manticlaw.app.data.local.UserProfileMemoryDao
import com.manticlaw.app.data.local.UserProfileMemoryEntity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * Tier 1: User Profile Memory Store (inspired by MobiAgent's Mem0 user profile system).
 *
 * Stores and retrieves persistent, personal user preferences and facts across sessions.
 * Facts are extracted asynchronously after successful tasks and injected as personalized
 * context during planning.
 */
@Singleton
class UserProfileStore @Inject constructor(
    private val dao: UserProfileMemoryDao,
    private val embeddingEngine: EmbeddingEngine,
) {
    companion object {
        private const val TAG = "UserProfileStore"
        private const val FALLBACK_DIMS = 128
        private const val SIMILARITY_THRESHOLD = 0.55f

        fun floatArrayToByteArray(floats: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (f in floats) buffer.putFloat(f)
            return buffer.array()
        }

        fun byteArrayToFloatArray(bytes: ByteArray): FloatArray {
            if (bytes.size < 4) return FloatArray(0)
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = bytes.size / 4
            val floats = FloatArray(count)
            for (i in 0 until count) floats[i] = buffer.getFloat()
            return floats
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.isEmpty() || b.isEmpty() || a.size != b.size) return 0f
            var dot = 0f
            var normA = 0f
            var normB = 0f
            for (i in a.indices) {
                dot += a[i] * b[i]
                normA += a[i] * a[i]
                normB += b[i] * b[i]
            }
            val denom = sqrt(normA) * sqrt(normB)
            return if (denom > 0f) dot / denom else 0f
        }

        fun hashFallbackVector(text: String, dims: Int = FALLBACK_DIMS): FloatArray {
            val v = FloatArray(dims)
            val words = text.lowercase().split(Regex("\\s+"))
            for (w in words) {
                val idx = (w.hashCode() and 0x7FFFFFFF) % dims
                v[idx] += 1.0f
            }
            var norm = 0f
            for (f in v) norm += f * f
            val sqrtNorm = sqrt(norm)
            if (sqrtNorm > 0f) {
                for (i in v.indices) v[i] /= sqrtNorm
            }
            return v
        }
    }

    /**
     * Store newly extracted user preference facts.
     */
    suspend fun saveAll(facts: List<String>, sessionId: String) {
        if (facts.isEmpty()) return
        val now = System.currentTimeMillis()
        val entities = mutableListOf<UserProfileMemoryEntity>()

        for (fact in facts.map { it.trim() }.filter { it.isNotBlank() }) {
            val vec = embeddingEngine.embed(fact) ?: hashFallbackVector(fact)
            val keywords = fact.split(Regex("[^\\p{L}\\p{Nd}]+"))
                .filter { it.length >= 3 }
                .take(6)
                .joinToString(",")

            entities.add(
                UserProfileMemoryEntity(
                    id = UUID.randomUUID().toString(),
                    text = fact,
                    keywords = keywords,
                    embedding = floatArrayToByteArray(vec),
                    sourceSessionId = sessionId,
                    createdAt = now,
                    confidence = 1.0f,
                )
            )
        }

        dao.upsertAll(entities)
        Log.i(TAG, "Saved ${entities.size} user preference memories from session $sessionId")
    }

    /**
     * Retrieve relevant user preference facts matching the given task goal.
     */
    suspend fun getRelevant(goal: String, topK: Int = 5): List<String> {
        val all = dao.getAll()
        if (all.isEmpty()) return emptyList()

        val goalVec = embeddingEngine.embed(goal) ?: hashFallbackVector(goal)

        val scored = all.map { entity ->
            val entityVec = byteArrayToFloatArray(entity.embedding)
            val sim = if (entityVec.size == goalVec.size) {
                cosineSimilarity(goalVec, entityVec)
            } else {
                // Dimension mismatch fallback: lexical keyword match
                val goalWords = goal.lowercase().split(Regex("\\s+")).toSet()
                val entityWords = entity.text.lowercase().split(Regex("\\s+")).toSet()
                val overlap = goalWords.intersect(entityWords).size.toFloat()
                overlap / maxOf(1, goalWords.size)
            }
            entity to sim
        }

        // Return memories above similarity threshold or top matching
        val matches = scored.filter { it.second >= SIMILARITY_THRESHOLD }
            .sortedByDescending { it.second }
            .take(topK)
            .map { it.first.text }

        return if (matches.isNotEmpty()) {
            matches
        } else {
            // Cold-start fallback: take top 2 most recent general preferences
            all.take(2).map { it.text }
        }
    }

    /**
     * Formats user preferences as a structured appendix to the agent's system prompt.
     */
    fun formatForPrompt(facts: List<String>): String {
        if (facts.isEmpty()) return ""
        val bulletList = facts.joinToString("\n") { "- $it" }
        return "\n\n=== USER PROFILE & PREFERENCES (MobiAgent Mem0) ===\n" +
                "The user has the following recorded preferences:\n" +
                "$bulletList\n" +
                "Personalize actions accordingly without re-asking the user.\n" +
                "===================================================\n"
    }
}
