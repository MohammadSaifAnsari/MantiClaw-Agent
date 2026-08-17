package com.manticlaw.app.memory

import android.util.Log
import com.manticlaw.app.agent.TrajectoryWriter
import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.llm.UnifiedLlmClient
import com.manticlaw.app.data.local.ExperienceTemplateDao
import com.manticlaw.app.data.local.ExperienceTemplateEntity
import com.manticlaw.app.data.prefs.SettingsRepository
import kotlinx.coroutines.flow.first
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tier 2: Experience Store (inspired by MobiAgent's Experience Memory & Local Experience rewriting).
 *
 * Rewrites raw execution trajectories from [TrajectoryWriter] into clean, reusable procedural
 * templates. Retrieved via semantic similarity to guide future tasks in the same app.
 */
@Singleton
class ExperienceStore @Inject constructor(
    private val dao: ExperienceTemplateDao,
    private val embeddingEngine: EmbeddingEngine,
    private val llm: UnifiedLlmClient,
    private val settings: SettingsRepository,
) {
    companion object {
        private const val TAG = "ExperienceStore"
        private const val SIMILARITY_THRESHOLD = 0.60f
    }

    /**
     * Rewrite raw trajectory steps into a clean procedural template and persist it.
     */
    suspend fun generateAndSave(
        sessionId: String,
        goal: String,
        appPackage: String,
        trajectory: List<TrajectoryWriter.TrajectoryStep>,
        isRecoveryPath: Boolean = false,
    ) {
        if (trajectory.isEmpty()) return

        runCatching {
            val stepSummary = trajectory.joinToString("\n") { s ->
                val okMark = if (s.toolSuccess == true) "✓" else "✗"
                val args = s.toolArgs?.take(80) ?: "{}"
                val res = s.toolResult?.take(80) ?: ""
                "Step ${s.stepIndex}: [${s.toolName}] $okMark - args=$args -> result=$res"
            }

            val prompt = """
                Summarize the following mobile automation trajectory into a clean, concise, step-by-step procedure template for accomplishing this goal in $appPackage.
                
                Goal: $goal
                Execution Log:
                $stepSummary
                
                Format requirement:
                Task: <brief task description with placeholders like {contact} or {query} if applicable>
                Procedure:
                1. <step 1>
                2. <step 2>
                ...
            """.trimIndent()

            val cfg = settings.modelConfig.first()
            val response = llm.complete(
                provider = cfg.provider,
                baseUrl = cfg.baseUrl,
                apiKey = cfg.apiKey,
                model = cfg.model,
                messages = listOf(
                    LlmClient.Message(
                        role = "system",
                        content = "You are an expert mobile agent trajectory summarizer."
                    ),
                    LlmClient.Message(role = "user", content = prompt)
                ),
                temperature = 0.1f,
                maxTokens = 350
            )

            val text = response.text.trim()
            if (text.isBlank()) return@runCatching

            val pattern = text.lines().firstOrNull { it.startsWith("Task:", ignoreCase = true) }
                ?.substringAfter(":")?.trim() ?: goal

            val vec = embeddingEngine.embed("$pattern $appPackage")
                ?: UserProfileStore.hashFallbackVector("$pattern $appPackage")

            val now = System.currentTimeMillis()
            val entity = ExperienceTemplateEntity(
                id = UUID.randomUUID().toString(),
                appPackage = appPackage,
                taskPattern = pattern,
                procedure = text,
                embedding = UserProfileStore.floatArrayToByteArray(vec),
                successCount = 1,
                isRecoveryPath = isRecoveryPath,
                sourceSessionId = sessionId,
                createdAt = now,
                lastUsed = now,
            )

            dao.upsert(entity)
            Log.i(TAG, "Generated and saved experience template for $appPackage: $pattern")
        }.onFailure { e ->
            Log.w(TAG, "Failed generating experience template for $appPackage: ${e.message}")
        }
    }

    /**
     * Find relevant experience templates matching [goal] and [appPackage].
     */
    suspend fun findSimilar(
        goal: String,
        appPackage: String,
        topK: Int = 3,
    ): List<ExperienceTemplateEntity> {
        val candidates = if (appPackage.isNotBlank()) {
            dao.getByPackage(appPackage)
        } else {
            dao.getAll()
        }

        if (candidates.isEmpty()) return emptyList()

        val goalVec = embeddingEngine.embed("$goal $appPackage")
            ?: UserProfileStore.hashFallbackVector("$goal $appPackage")

        val scored = candidates.map { template ->
            val vec = UserProfileStore.byteArrayToFloatArray(template.embedding)
            val sim = if (vec.size == goalVec.size) {
                UserProfileStore.cosineSimilarity(goalVec, vec)
            } else {
                val gWords = goal.lowercase().split(Regex("\\s+")).toSet()
                val tWords = template.taskPattern.lowercase().split(Regex("\\s+")).toSet()
                gWords.intersect(tWords).size.toFloat() / maxOf(1, gWords.size)
            }
            template to sim
        }

        val results = scored.filter { it.second >= SIMILARITY_THRESHOLD }
            .sortedByDescending { it.second }
            .take(topK)
            .map { it.first }

        return if (results.isNotEmpty()) {
            results
        } else {
            // Fallback: highest successCount template for this app
            candidates.take(1)
        }
    }

    /**
     * Record usage of a template.
     */
    suspend fun recordUsage(templateId: String) {
        dao.incrementSuccess(templateId, System.currentTimeMillis())
    }

    /**
     * Format retrieved templates as system prompt few-shot context.
     */
    fun formatForPrompt(templates: List<ExperienceTemplateEntity>): String {
        if (templates.isEmpty()) return ""
        val section = templates.joinToString("\n\n") { t ->
            val recoveryTag = if (t.isRecoveryPath) " [RECOVERY PATH]" else ""
            "--- Past Experience: ${t.taskPattern}$recoveryTag ---\n${t.procedure}"
        }
        return "\n\n=== RELEVANT PAST EXPERIENCES (MobiAgent Experience Memory) ===\n" +
            "Use these proven step sequences as guidance for this app:\n" +
            "$section\n" +
            "===============================================================\n"
    }
}
