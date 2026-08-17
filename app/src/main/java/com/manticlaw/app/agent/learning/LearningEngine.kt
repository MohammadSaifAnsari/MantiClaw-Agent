package com.manticlaw.app.agent.learning

import android.content.Context
import android.util.Log
import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.llm.UnifiedLlmClient
import com.manticlaw.app.data.local.LessonDao
import com.manticlaw.app.data.local.LessonEntity
import com.manticlaw.app.data.model.Lesson.LessonOutcome
import com.manticlaw.app.data.prefs.SettingsRepository
import com.manticlaw.app.logging.AgentLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The self-learning engine — the "Hermes" brain of the agent.
 *
 * Three responsibilities:
 *
 *  1. **Lesson injection** — before each LLM call, [lessonsForPrompt] queries
 *     the lesson store for lessons matching the current screen fingerprint,
 *     and returns them as a formatted string for injection into the system
 *     prompt. This lets the agent learn from past mistakes without re-deriving
 *     them each session.
 *
 *  2. **Episode reflection** — on session end, [reflectOnEpisode] feeds the
 *     full trajectory to the LLM and asks it to extract 1-3 concise lessons.
 *     The LLM writes lessons in natural language (e.g. "tap(500,800) on the
 *     Reddit home feed opens the search bar — use it to type queries"), which
 *     are persisted to the lesson store.
 *
 *  3. **Auto-skill creation** — on successful multi-step episodes, [maybeAutoCreateSkill]
 *     asks the LLM to summarize the trajectory as a reusable SKILL.md.
 *
 * Thread safety: [reflectOnEpisode] and [maybeAutoCreateSkill] MUST NOT run
 * concurrently on the same episode because both read and clear [EpisodeRecorder].
 * A per-session Mutex serializes them via [runPostSessionPipeline].
 */
@Singleton
class LearningEngine @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val lessonDao: LessonDao,
    private val llm: UnifiedLlmClient,
    private val settings: SettingsRepository,
    private val logger: AgentLogger,
    private val recorder: EpisodeRecorder,
    private val multiTierMemory: com.manticlaw.app.memory.MultiTierMemory,
) {
    // PLAN-CACHING: successful plan store. Maps normalized goal -> sequence of actions + success count.
    // LRU-bounded by LinkedHashMap.removeEldestEntry to prevent unbounded growth across long-running processes.
    data class CachedPlan(
        val goalPattern: String,
        val actionSequence: List<String>,
        var successCount: Int,
        var lastUsedAt: Long,
    )

    private val planCache = object : LinkedHashMap<String, CachedPlan>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlan>?): Boolean = size > 500
    }

    /** Disk-backed plan cache so "proven" trajectories survive process death. */
    @kotlinx.serialization.Serializable
    private data class CachedPlanDto(
        val goalPattern: String,
        val actionSequence: List<String>,
        val successCount: Int,
        val lastUsedAt: Long,
    )

    private val planCacheFile get() = java.io.File(ctx.filesDir, "plan_cache.json")
    private val cacheJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    private fun persistPlanCache() {
        runCatching {
            val dtos = synchronized(planCache) {
                planCache.values.map {
                    CachedPlanDto(
                        it.goalPattern,
                        it.actionSequence,
                        it.successCount,
                        it.lastUsedAt
                    )
                }
            }
            val text = cacheJson.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(CachedPlanDto.serializer()),
                dtos
            )
            val tmp = java.io.File(ctx.filesDir, "plan_cache.json.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(planCacheFile)) {
                planCacheFile.writeText(text)
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "Failed to persist plan cache: ${it.message}") }
    }

    private fun loadPlanCache() {
        runCatching {
            val f = planCacheFile
            if (!f.exists()) return
            val dtos = cacheJson.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(CachedPlanDto.serializer()),
                f.readText()
            )
            synchronized(planCache) {
                dtos.forEach { dto ->
                    planCache[dto.goalPattern] = CachedPlan(dto.goalPattern, dto.actionSequence, dto.successCount, dto.lastUsedAt)
                }
            }
            if (dtos.isNotEmpty()) Log.i(TAG, "Loaded ${dtos.size} cached plans from disk")
        }.onFailure { Log.w(TAG, "Failed to load plan cache: ${it.message}") }
    }

    init {
        loadPlanCache()
    }

    // NEGATIVE-LEARNING: failed action store. Records (action signature, failure reason) pairs so the
    // system prompt can warn the agent to avoid known-bad actions on similar screens.
    data class FailedAction(
        val actionSignature: String,
        val failureReason: String,
        var occurrenceCount: Int,
        var lastSeenAt: Long,
    )

    private val failedActions = object : LinkedHashMap<String, FailedAction>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FailedAction>?): Boolean = size > 1000
    }

    /** Normalize a user goal for plan-cache matching. Lowercases, strips punctuation, collapses whitespace. */
    private fun normalizeGoal(goal: String): String =
        goal.trim().lowercase().replace(Regex("[^\\w\\s]"), "").replace(Regex("\\s+"), " ")

    /**
     * Look up a cached plan for the given goal. Returns null if no plan matches
     * or if plan caching is disabled via settings.
     */
    suspend fun lookupCachedPlan(goal: String): CachedPlan? {
        val tuning = runCatchingCancellable { settings.agentTuning.first() }.getOrNull() ?: return null
        if (!tuning.planCaching) return null
        val key = normalizeGoal(goal)
        return synchronized(planCache) { planCache[key] }
    }

    /**
     * Record a successfully completed plan (goal -> action sequence) so future
     * sessions with similar goals can reuse the proven trajectory.
     */
    fun recordSuccessfulPlan(goal: String, actions: List<String>) {
        if (actions.isEmpty()) return
        val key = normalizeGoal(goal)
        synchronized(planCache) {
            val existing = planCache[key]
            if (existing != null) {
                existing.successCount += 1
                existing.lastUsedAt = System.currentTimeMillis()
                // Touch to bump to end of LRU order
                planCache[key] = existing
            } else {
                planCache[key] = CachedPlan(
                    goalPattern = key,
                    actionSequence = actions.toList(),
                    successCount = 1,
                    lastUsedAt = System.currentTimeMillis(),
                )
            }
        }
        persistPlanCache()
    }

    /**
     * Record a failed action so the system prompt can warn future sessions.
     * Called from AgentLoop's tool-dispatch error path.
     */
    fun recordFailedAction(action: String, reason: String) {
        val sig = recorder.normalizeAction(action)
        val key = "$sig::${reason.take(60).lowercase()}"
        synchronized(failedActions) {
            val existing = failedActions[key]
            if (existing != null) {
                existing.occurrenceCount += 1
                existing.lastSeenAt = System.currentTimeMillis()
                failedActions[key] = existing
            } else {
                failedActions[key] = FailedAction(
                    actionSignature = sig,
                    failureReason = reason,
                    occurrenceCount = 1,
                    lastSeenAt = System.currentTimeMillis(),
                )
            }
        }
    }

    /**
     * Check if a given action is known to fail. Returns the failure reason if
     * found, null otherwise. Used by AgentLoop to short-circuit known-bad paths.
     */
    fun isKnownBadAction(action: String): String? {
        val sig = recorder.normalizeAction(action)
        synchronized(failedActions) {
            return failedActions.values.firstOrNull { it.actionSignature == sig }?.failureReason
        }
    }

    /**
     * Build avoidance hints for injection into the system prompt. Returns
     * formatted text listing the top N most frequently failed actions, or null
     * if negative learning is disabled or no failures are recorded.
     */
    suspend fun getAvoidanceHints(): String? {
        val tuning = runCatchingCancellable { settings.agentTuning.first() }.getOrNull() ?: return null
        if (!tuning.negativeLearning) return null
        val recent = synchronized(failedActions) {
            failedActions.values
                .sortedByDescending { it.occurrenceCount }
                .take(5)
        }
        if (recent.isEmpty()) return null
        return buildString {
            appendLine()
            appendLine("⚠ Known-bad actions (AVOID these — they failed in past sessions):")
            recent.forEach { fa ->
                appendLine("- ${fa.actionSignature} → ${fa.failureReason} (failed ${fa.occurrenceCount}x)")
            }
        }
    }

    // Per-session mutex to serialize reflectOnEpisode + maybeAutoCreateSkill.
    // Without this, both coroutines launch by AgentLoop.triggerReflection() can
    // race: whichever runs first clears the episode, causing the other to
    // silently skip (no episode found). The mutex ensures reflection always
    // runs first, then auto-skill creation, using a snapshot of the episode.
    private val sessionMutexes = ConcurrentHashMap<String, Mutex>()
    private fun mutexFor(id: String): Mutex =
        sessionMutexes.computeIfAbsent(id) { Mutex() }

    /**
     * Query lessons relevant to the current screen and format them for
     * injection into the system prompt.
     *
     * Returns null if no lessons match (first run, or no failures/successes
     * recorded for this screen yet). The AgentLoop appends the result to the
     * system prompt's "Constraints" section.
     */
    /** Per-session lesson cache — avoids querying Room DB every step.
     *  Keyed by sessionId+fingerprint. Invalidated on each recordDirectLesson call
     *  via clearLessonCache(). The cache is a simple LRU-lite: entries are removed
     *  when a session ends, and only the current session's keys are stored. */
    private val lessonCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val NO_LESSONS = "__NO_LESSONS__"

    private fun lessonCacheKey(sessionId: String, fp: String) = "$sessionId::$fp"

    suspend fun lessonsForPrompt(screenFingerprint: String, minConfidence: Int = 2, sessionId: String = ""): String? = withContext(
        Dispatchers.IO
    ) {
        // PERFORMANCE: cached lesson prompt. Room query skipped on cache hit.
        if (sessionId.isNotBlank()) {
            val key = lessonCacheKey(sessionId, screenFingerprint)
            val cached = lessonCache[key]
            if (cached != null) return@withContext if (cached == NO_LESSONS) null else cached
        }
        val lessons = runCatchingCancellable {
            lessonDao.forScreen(
                screenFingerprint,
                limit = 5,
                minConfidence = minConfidence
            )
        }
            .getOrDefault(emptyList())
        val result = if (lessons.isEmpty()) {
            null
        } else {
            buildString {
                appendLine()
                appendLine("Learned lessons for this screen (from past sessions):")
                lessons.forEach { l ->
                    val icon = when (l.outcome) {
                        "FAILURE" -> "AVOID"
                        "SUCCESS" -> "USE"
                        "LOOP" -> "LOOP"
                        else -> "NOTE"
                    }
                    appendLine("- [$icon conf=${l.confidence}] ${l.lessonText}")
                }
                appendLine("Apply these lessons: avoid AVOID actions, prefer USE actions.")
            }
        }
        if (sessionId.isNotBlank()) lessonCache[lessonCacheKey(sessionId, screenFingerprint)] = result ?: NO_LESSONS
        result
    }

    /** Invalidate the per-session lesson cache after recording a new lesson. */
    fun clearLessonCache(sessionId: String) {
        lessonCache.keys.removeIf { it.startsWith("$sessionId::") }
    }

    /**
     * Record a direct (fingerprint, action, outcome) lesson immediately after
     * a step is verified. This captures concrete experience without waiting
     * for LLM reflection. If the same tuple already exists, increment its
     * confidence instead of creating a duplicate.
     */
    suspend fun recordDirectLesson(
        sessionId: String,
        screenFingerprint: String,
        actionSignature: String,
        outcome: LessonOutcome,
    ) = withContext(Dispatchers.IO) {
        // PERFORMANCE: invalidate the per-session lesson cache so the next
        // step fetches fresh lessons from Room instead of stale cached entries.
        clearLessonCache(sessionId)
        val now = System.currentTimeMillis()
        val existing = runCatchingCancellable {
            lessonDao.findExisting(screenFingerprint, actionSignature, outcome.name)
        }.getOrNull()
        if (existing != null) {
            runCatchingCancellable { lessonDao.reinforce(existing.id, now) }
            // CONTRADICTION HANDLING: a re-confirmed outcome weakens the
            // opposing lesson for the same (screen, action) instead of
            // letting "USE" and "AVOID" coexist. NEUTRAL ("was tried")
            // carries no evidence and must not erode concrete outcomes.
            if (outcome != LessonOutcome.NEUTRAL) {
                runCatchingCancellable {
                    lessonDao.decrementOpposing(screenFingerprint, actionSignature, outcome.name)
                    lessonDao.deleteOpposingWeak(screenFingerprint, actionSignature, outcome.name)
                }
            }
            return@withContext
        }
        val lessonText = when (outcome) {
            LessonOutcome.FAILURE ->
                "Action '$actionSignature' failed on this screen. Try a different approach."
            LessonOutcome.SUCCESS ->
                "Action '$actionSignature' succeeded on this screen."
            LessonOutcome.LOOP ->
                "Action '$actionSignature' caused a loop on this screen. Don't repeat it."
            LessonOutcome.NEUTRAL ->
                "Action '$actionSignature' was tried on this screen."
        }
        val entity = LessonEntity(
            // A-M7 FIX: full UUID (was .take(12)) — truncated UUIDs collided
            // across rapid invocations, overwriting existing lessons via
            // LessonDao.upsert (which uses `id` as the primary key).
            id = UUID.randomUUID().toString(),
            screenFingerprint = screenFingerprint,
            actionSignature = actionSignature,
            outcome = outcome.name,
            lessonText = lessonText,
            confidence = 1,
            createdAt = now,
            lastSeenAt = now,
            sourceSessionId = sessionId,
        )
        runCatchingCancellable { lessonDao.upsert(entity) }
        // New lesson: weaken any opposing-outcome lesson for the same tuple
        // (NEUTRAL excepted — see the reinforce branch above).
        if (outcome != LessonOutcome.NEUTRAL) {
            runCatchingCancellable {
                lessonDao.decrementOpposing(screenFingerprint, actionSignature, outcome.name)
                lessonDao.deleteOpposingWeak(screenFingerprint, actionSignature, outcome.name)
            }
        }
    }

    /**
     * Run the complete post-session learning pipeline sequentially:
     *   1. reflectOnEpisode — extract lessons via LLM
     *   2. maybeAutoCreateSkill — draft a SKILL.md from successful trajectories
     *   3. pruneStale — clean up old low-confidence lessons
     *   4. clear the in-memory episode
     *
     * The mutex prevents reflectOnEpisode and maybeAutoCreateSkill from racing
     * on the same episode recorder state. Previously, concurrent scope.launch
     * calls meant one could finish and clear the episode before the other read
     * it, silently dropping either lessons extraction or auto-skill creation.
     */
    suspend fun runPostSessionPipeline(sessionId: String) {
        val generationToken = recorder.getStartTime(sessionId)
        mutexFor(sessionId).withLock {
            try {
                reflectOnEpisode(sessionId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Reflection failed for session $sessionId: ${e.message}")
            }
            try {
                maybeAutoCreateSkill(sessionId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Auto-skill creation failed for session $sessionId: ${e.message}")
            }
            try {
                pruneStaleLessons()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Pruning stale lessons failed: ${e.message}")
            } finally {
                recorder.clear(sessionId, generationToken)
                multiTierMemory.clearSession(sessionId)
                clearLessonCache(sessionId)
            }
        }
        // Do NOT remove the session mutex here: if pipeline B is already
        // blocked on it when A finishes, B proceeds holding an orphaned lock
        // while a fresh pipeline C gets a new mutex and runs concurrently —
        // exactly the race the mutex exists to prevent. The map is bounded by
        // the number of distinct session ids and entries are tiny.
    }

    /**
     * Reflect on a completed episode and extract lessons using the LLM.
     *
     * Called by AgentLoop when a session reaches DONE / FAILED / max-steps.
     * Feeds the trajectory (observations + actions + outcomes) to the LLM
     * with a reflection prompt, parses the returned lessons, and persists them.
     *
     * This is the "Hermes" step — the agent reasons about its own experience
     * and writes natural-language guidance for future runs.
     */
    suspend fun reflectOnEpisode(sessionId: String) = withContext(Dispatchers.IO) {
        try {
            val steps = recorder.getEpisode(sessionId) ?: return@withContext
            if (steps.size < 2) return@withContext // nothing to learn from a 1-step session
            val userPrompt = recorder.getUserPrompt(sessionId) ?: ""
            val finalStatus = recorder.getFinalStatus(sessionId) ?: "UNKNOWN"

            val cfg = runCatchingCancellable { settings.modelConfig.first() }.getOrNull() ?: return@withContext
            // Skip reflection if no API key is configured (e.g. first run, or LiteRT
            // without a working model — reflection needs a capable LLM).
            if (cfg.provider != com.manticlaw.app.data.prefs.LlmProvider.LITERT &&
                cfg.apiKey.isBlank()
            ) {
                return@withContext
            }

            val trajectory = formatTrajectoryForReflection(steps, userPrompt, finalStatus)
            val reflectionPrompt = buildReflectionPrompt(trajectory, finalStatus)

            runCatchingCancellable {
                val result = llm.complete(
                    provider = cfg.provider,
                    baseUrl = cfg.baseUrl,
                    apiKey = cfg.apiKey,
                    model = cfg.model,
                    messages = listOf(
                        LlmClient.Message(
                            "system",
                            "You are a reflection engine. Analyze the agent's episode and extract " +
                                "concise, actionable lessons. Output one lesson per line, prefixed " +
                                "with [AVOID] or [USE]. Be specific about screen context and actions. " +
                                "Maximum 3 lessons. No preamble."
                        ),
                        LlmClient.Message("user", reflectionPrompt),
                    ),
                    temperature = 0.1f,
                    maxTokens = 300,
                )
                parseAndPersistLessons(result.text, sessionId, steps)
                logger.logInfo(
                    sessionId,
                    0,
                    "reflection: extracted lessons from ${steps.size}-step episode ($finalStatus)"
                )
            }.onFailure { e ->
                Log.w(TAG, "Reflection failed for session $sessionId: ${e.message}")
                // Even if LLM reflection fails, the direct lessons recorded during
                // the session are already persisted — the agent still learns.
            }
        } finally {
            // NOTE: recorder.clear() has been moved to runPostSessionPipeline's
            // finally block so it runs AFTER maybeAutoCreateSkill also finishes.
            // Do NOT clear here — that would defeat the serialization fix.
        }
    }

    /**
     * Auto-create a SKILL.md from a successful multi-step episode.
     *
     * If the session reached DONE with >3 steps, the trajectory is likely
     * reusable. We ask the LLM to summarize it as a SKILL.md and persist it
     * under filesDir/skills/auto-<hash>/SKILL.md. The skill becomes available
     * on the next Skills screen refresh.
     *
     * Runs AFTER reflectOnEpisode in the serialized pipeline, so it reads the
     * episode while it still exists in memory.
     */
    suspend fun maybeAutoCreateSkill(sessionId: String) = withContext(Dispatchers.IO) {
        val steps = recorder.getEpisode(sessionId) ?: return@withContext
        val finalStatus = recorder.getFinalStatus(sessionId) ?: return@withContext
        if (finalStatus != "DONE") return@withContext
        if (steps.size < 3) return@withContext // too short to be a reusable skill

        val userPrompt = recorder.getUserPrompt(sessionId) ?: ""
        val cfg = runCatchingCancellable { settings.modelConfig.first() }.getOrNull() ?: return@withContext
        if (cfg.provider != com.manticlaw.app.data.prefs.LlmProvider.LITERT &&
            cfg.apiKey.isBlank()
        ) {
            return@withContext
        }

        val trajectory = formatTrajectoryForSkill(steps, userPrompt)
        runCatchingCancellable {
            val result = llm.complete(
                provider = cfg.provider,
                baseUrl = cfg.baseUrl,
                apiKey = cfg.apiKey,
                model = cfg.model,
                messages = listOf(
                    LlmClient.Message(
                        "system",
                        "Draft a SKILL.md for an Android agent skill based on a successful trajectory. " +
                            "Format: # Name\\n\\nDescription.\\n- Example utterance.\\n\\n## Steps\\n- numbered steps. " +
                            "Be concise. The skill name should be 2-4 words derived from the user's request."
                    ),
                    LlmClient.Message("user", trajectory),
                ),
                temperature = 0.2f,
                maxTokens = 400,
            )
            val content = result.text
            val id = "auto-${UUID.randomUUID()}"
            if (com.manticlaw.app.guardrail.AppGuardrail.isSkillBlocked(id, content)) {
                Log.w(TAG, "Auto-skill $id BLOCKED by AppGuardrail.")
                return@runCatchingCancellable
            }
            val dir = java.io.File(ctx.filesDir, "skills/$id").apply { mkdirs() }
            java.io.File(dir, "SKILL.md").writeText(content)
            // SKILL-REPLAY: persist the verified action trajectory as a sidecar
            // (trajectory.json next to SKILL.md). The SKILL.md body is guidance
            // for the LLM; this is the executable part — AgentLoop can replay
            // the whole task with ZERO LLM calls next time this goal recurs.
            val replaySteps = steps
                .filter { it.outcome == LessonOutcome.SUCCESS && it.toolName != null }
                .mapNotNull { s ->
                    val tool = s.toolName ?: return@mapNotNull null
                    if (tool in REPLAYABLE_TOOLS) {
                        com.manticlaw.app.data.model.SkillStep(tool, s.toolArgs ?: "{}")
                    } else {
                        null
                    }
                }
                .take(MAX_TRAJECTORY_STEPS)
            if (replaySteps.isNotEmpty()) {
                runCatching {
                    val trajFile = java.io.File(dir, "trajectory.json")
                    val tmpTraj = java.io.File(dir, "trajectory.json.${UUID.randomUUID()}.tmp")
                    tmpTraj.writeText(
                        kotlinx.serialization.json.Json.encodeToString(
                            kotlinx.serialization.builtins.ListSerializer(
                                com.manticlaw.app.data.model.SkillStep.serializer()
                            ),
                            replaySteps
                        )
                    )
                    if (!tmpTraj.renameTo(trajFile)) {
                        trajFile.writeText(tmpTraj.readText())
                        tmpTraj.delete()
                    }
                }.onFailure { e ->
                    Log.w(TAG, "Trajectory persist failed for auto-skill $id: ${e.message}")
                }
            }
            logger.logInfo(
                sessionId,
                0,
                "auto-skill: created $id from ${steps.size}-step trajectory (${replaySteps.size} replayable)"
            )
        }.onFailure { e ->
            Log.w(TAG, "Auto-skill creation failed for session $sessionId: ${e.message}")
        }
    }

    /** Periodically prune stale low-confidence lessons to prevent unbounded growth.
     *  Also decays confidence on lessons not re-confirmed within 14 days so
     *  stale (or LLM-hallucinated) lessons fade instead of living forever. */
    private suspend fun pruneStaleLessons() = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        runCatchingCancellable { lessonDao.decayStale(now - 14L * 24 * 3600 * 1000) }
        val cutoff = now - 30L * 24 * 3600 * 1000 // 30 days ago
        lessonDao.pruneStale(minConfidence = 2, before = cutoff)
    }

    /**
     * A session that had a cached-plan hint injected but still FAILED
     * downweights that cache entry — without this, successCount only ever
     * rises and a poisoned trajectory stays "proven" forever.
     */
    fun reportPlanReplayFailure(goal: String) {
        val key = normalizeGoal(goal)
        synchronized(planCache) {
            val existing = planCache[key] ?: return
            existing.successCount -= 1
            if (existing.successCount <= 0) {
                planCache.remove(key)
                Log.i(TAG, "Plan cache entry evicted after failed replay: '$key'")
            }
        }
        persistPlanCache()
    }

    /** Compact trajectory for the goal verifier: one line per executed action. */
    fun episodeTrajectory(sessionId: String, maxActions: Int = 40): String {
        val steps = runCatchingCancellable { recorder.getEpisode(sessionId) }.getOrNull() ?: return ""
        return steps.filter { it.action != "observe" }
            .takeLast(maxActions)
            .joinToString("\n") { "${it.stepIndex}. [${it.outcome}] ${it.action}" }
    }

    /**
     * Independent goal-achievement check before a session is marked DONE.
     * The main model self-declares completion, and a false DONE poisons
     * everything downstream (plan cache, auto-skills, reflection labels), so
     * a cheap judge call re-checks the trajectory against the user's goal.
     *
     * Returns true (accept DONE) when the judge confirms, when judging is
     * unavailable (no API key / local model / any error — fail-open so
     * offline use is unaffected), or when the trajectory is blank.
     */
    suspend fun verifyGoalAchieved(userGoal: String, trajectory: String): Boolean {
        if (trajectory.isBlank()) return true
        val cfg = runCatchingCancellable { settings.modelConfig.first() }.getOrNull() ?: return true
        if (cfg.provider != com.manticlaw.app.data.prefs.LlmProvider.LITERT && cfg.apiKey.isBlank()) return true
        val result = runCatchingCancellable {
            llm.complete(
                provider = cfg.provider,
                baseUrl = cfg.baseUrl,
                apiKey = cfg.apiKey,
                model = cfg.model,
                messages = listOf(
                    LlmClient.Message(
                        "system",
                        "You are a strict verifier for a phone-automation agent. Given the user's goal and the " +
                            "agent's action trajectory (with outcomes), decide whether the goal was actually achieved " +
                            "by the device actions taken. Answer with ONLY 'YES' or 'NO' followed by one short sentence."
                    ),
                    LlmClient.Message("user", "USER GOAL: $userGoal\n\nTRAJECTORY:\n$trajectory"),
                ),
                temperature = 0.0f,
                maxTokens = 60,
            )
        }.getOrNull() ?: return true
        val answer = result.text.trim().uppercase()
        return when {
            answer.startsWith("NO") -> false
            else -> true // YES or anything unparsable — fail-open
        }
    }

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    private fun formatTrajectoryForReflection(
        steps: List<EpisodeRecorder.EpisodeStep>,
        userPrompt: String,
        finalStatus: String,
    ): String = buildString {
        appendLine("User request: $userPrompt")
        appendLine("Final status: $finalStatus")
        appendLine("Steps (${steps.size}):")
        steps.forEach { s ->
            appendLine("  ${s.stepIndex}. [${s.outcome}] ${s.action}")
            appendLine("     screen: ${s.observation.take(100)}")
        }
    }

    private fun formatTrajectoryForSkill(
        steps: List<EpisodeRecorder.EpisodeStep>,
        userPrompt: String,
    ): String = buildString {
        appendLine("User request: \"$userPrompt\"")
        appendLine("Successful trajectory:")
        steps.filter { it.outcome == LessonOutcome.SUCCESS }.forEachIndexed { i, s ->
            appendLine("${i + 1}. ${s.action}")
        }
    }

    private fun buildReflectionPrompt(trajectory: String, finalStatus: String): String = buildString {
        appendLine("Analyze this agent episode and extract lessons.")
        appendLine("For each lesson, specify the screen context, the action, and whether to AVOID or USE it.")
        appendLine()
        appendLine(trajectory)
        appendLine()
        if (finalStatus == "FAILED") {
            appendLine("The episode FAILED. Focus on what went wrong and what to avoid next time.")
        } else {
            appendLine("The episode SUCCEEDED. Focus on what worked and what to repeat.")
        }
        appendLine()
        appendLine("Output format (one per line):")
        appendLine("[AVOID] <action> on <screen context> because <reason>")
        appendLine("[USE] <action> on <screen context> because <reason>")
    }

    /**
     * Parse the LLM's reflection output and persist each lesson.
     *
     * Expected format (one per line):
     *   [AVOID] tap(500,800) on Reddit home feed because it opens an ad
     *   [USE] swipe(540,1500,540,500) on Reddit home feed to scroll to next posts
     *
     * Lines that don't match are skipped. The action signature is extracted
     * from the lesson text; the screen fingerprint is approximated from the
     * first step's fingerprint in the episode.
     */
    private suspend fun parseAndPersistLessons(
        llmOutput: String,
        sessionId: String,
        steps: List<EpisodeRecorder.EpisodeStep>,
    ) {
        val defaultFingerprint = steps.firstOrNull()?.screenFingerprint ?: "unknown"
        val lessonRegex = Regex("\\[(AVOID|USE|LOOP|NOTE)\\]\\s*(.+)", RegexOption.IGNORE_CASE)
        llmOutput.lines().forEach { line ->
            val m = lessonRegex.find(line.trim()) ?: return@forEach
            val tag = m.groupValues[1].uppercase()
            val text = m.groupValues[2].trim()
            if (text.isBlank()) return@forEach

            // Try to extract an action signature from the lesson text.
            // Look for patterns like "tap(x,y)", "swipe(...)", "launch(...)", "skill:...".
            val actionSig = extractActionSignature(text) ?: "general"
            val stepMatch = if (actionSig != "general") {
                steps.find { it.actionSignature == actionSig || it.action.contains(actionSig, ignoreCase = true) }
            } else {
                null
            }
            val targetFingerprint = stepMatch?.screenFingerprint ?: defaultFingerprint

            val outcome = when (tag) {
                "AVOID" -> LessonOutcome.FAILURE
                "USE" -> LessonOutcome.SUCCESS
                "LOOP" -> LessonOutcome.LOOP
                else -> LessonOutcome.NEUTRAL
            }
            val now = System.currentTimeMillis()
            // Check if a lesson with the same fingerprint + action + outcome exists.
            val existing = runCatchingCancellable {
                lessonDao.findExisting(targetFingerprint, actionSig, outcome.name)
            }.getOrNull()
            if (existing != null) {
                // Update the lesson text with the LLM's (richer) description and reinforce.
                runCatchingCancellable {
                    lessonDao.upsert(
                        existing.copy(
                            lessonText = text,
                            confidence = existing.confidence + 1,
                            lastSeenAt = now,
                        )
                    )
                }
            } else {
                val entity = LessonEntity(
                    // A-M7 FIX: full UUID (was .take(12)).
                    id = UUID.randomUUID().toString(),
                    screenFingerprint = targetFingerprint,
                    actionSignature = actionSig,
                    outcome = outcome.name,
                    lessonText = text,
                    confidence = 1,
                    createdAt = now,
                    lastSeenAt = now,
                    sourceSessionId = sessionId,
                )
                runCatchingCancellable { lessonDao.upsert(entity) }
            }
        }
    }

    /** Extract a normalized action signature from a lesson text, or null.
     *
     * A-M8 FIX: delegate to [EpisodeRecorder.normalizeAction] for the actual
     * whitespace-and-case normalization, so this function and EpisodeRecorder
     * agree on what counts as "the same action". The previous inline
     * `.lowercase().replace(Regex("\\s+"), "")` was incompatible with
     * EpisodeRecorder.normalizeAction after its A-C3 fix (which now preserves
     * whitespace inside quoted strings) — so a `type("hello world")` action
     * recorded during the episode had signature `type("hello world")` but
     * the same text extracted from a reflection lesson was normalized to
     * `type("helloworld")`, never matching the recorded signature. Lesson
     * reinforcement fell back to creating duplicates instead of incrementing
     * the confidence of the existing entry.
     */
    private fun extractActionSignature(text: String): String? {
        // Match tap(x,y), swipe(x1,y1,x2,y2), type("..."), launch(...), back, home, skill:...
        val patterns = listOf(
            Regex("(?i)tap\\s*\\(\\s*\\d+\\s*,\\s*\\d+\\s*\\)"),
            Regex("(?i)swipe\\s*\\(\\s*\\d+\\s*,\\s*\\d+\\s*,\\s*\\d+\\s*,\\s*\\d+\\s*\\)"),
            Regex("(?i)launch\\s*\\([^)]+\\)"),
            Regex("(?i)skill:[a-z\\-]+"),
            Regex("(?i)\\b(back|home|screenshot)\\b"),
        )
        for (p in patterns) {
            val match = p.find(text)
            if (match != null) return recorder.normalizeAction(match.value)
        }
        return null
    }

    companion object {
        private const val TAG = "LearningEngine"

        /**
         * SKILL-REPLAY: only these device-family tools may be recorded into an
         * auto-skill's trajectory — they are safe to re-dispatch with zero LLM
         * involvement (screen-modifying, no side effects outside the device).
         */
        private val REPLAYABLE_TOOLS = setOf(
            "device_action",
            "tap_element",
            "scroll_to_element",
            "wait_for_element",
            "select_text",
            "copy_to_clipboard",
            "undo_last_action",
            "open_url",
        )

        /** Upper bound on recorded trajectory length (keeps replay bounded). */
        private const val MAX_TRAJECTORY_STEPS = 30
    }
}
