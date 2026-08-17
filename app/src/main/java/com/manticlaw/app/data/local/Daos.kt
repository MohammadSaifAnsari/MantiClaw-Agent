package com.manticlaw.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Query("SELECT * FROM sessions ORDER BY lastActiveAt DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    /**
     * H-26: one @Transaction join of sessions + their chat_messages via the
     * [SessionWithMessages] @Relation POJO. Replaces the N+1 per-session
     * getBySession() that re-ran for every session on every table change.
     */
    @Transaction
    @Query("SELECT * FROM sessions ORDER BY lastActiveAt DESC")
    fun observeSessionsWithMessages(): Flow<List<SessionWithMessages>>

    /**
     * Paginated session list for efficient UI rendering.
     * Returns latest [limit] sessions starting from [offset].
     */
    @Query("SELECT * FROM sessions ORDER BY lastActiveAt DESC LIMIT :limit OFFSET :offset")
    fun observePaginated(limit: Int, offset: Int): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun getById(id: String): SessionEntity?

    /**
     * FIX #1 (CRITICAL): Use @Upsert instead of @Insert(onConflict = REPLACE).
     * SQLite's INSERT OR REPLACE deletes the existing row first, which fires
     * ON DELETE CASCADE on chat_messages — silently destroying all messages
     * for the session. @Upsert uses INSERT ... ON CONFLICT DO UPDATE which
     * does NOT trigger the cascade.
     */
    @Upsert
    suspend fun upsert(session: SessionEntity)

    @Update
    suspend fun update(session: SessionEntity)

    @Query("UPDATE sessions SET status = :status, lastActiveAt = :timestamp WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, timestamp: Long)

    @Query("UPDATE sessions SET stepCount = stepCount + :by WHERE id = :id")
    suspend fun incSteps(id: String, by: Int)

    @Query("UPDATE sessions SET tokenUsage = tokenUsage + :n WHERE id = :id")
    suspend fun addTokens(id: String, n: Long)

    @Query("UPDATE sessions SET title = :title, lastActiveAt = :timestamp WHERE id = :id")
    suspend fun updateTitle(id: String, title: String, timestamp: Long)

    @Query("UPDATE sessions SET lastActiveAt = :timestamp WHERE id = :id")
    suspend fun updateTimestamp(id: String, timestamp: Long)

    @Transaction
    suspend fun appendMessageTransaction(
        sessionToUpsert: SessionEntity?,
        message: ChatMessageEntity,
        timestamp: Long,
        chatMessageDao: ChatMessageDao
    ) {
        if (sessionToUpsert != null) {
            upsert(sessionToUpsert)
        }
        chatMessageDao.insert(message)
        updateTimestamp(message.sessionId, timestamp)
    }

    /**
     * BATCH-UPDATE: Combine step count, token usage, and timestamp updates into
     * a single query. Called by AgentLoop after each step to reduce DB round trips.
     * Previously these were 3 separate queries (incSteps, addTokens, updateTimestamp),
     * each wrapped in their own transaction. This single-query approach cuts DB I/O
     * by ~66% on the hot path.
     */
    @Query(
        "UPDATE sessions SET stepCount = stepCount + :stepDelta, tokenUsage = tokenUsage + :tokenDelta, lastActiveAt = :timestamp WHERE id = :id"
    )
    suspend fun updateSessionStats(id: String, stepDelta: Int, tokenDelta: Long, timestamp: Long)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun delete(id: String)

    @Query("SELECT id FROM sessions WHERE lastActiveAt < :cutoffMs")
    suspend fun getIdsOlderThan(cutoffMs: Long): List<String>

    @Query("DELETE FROM sessions")
    suspend fun clearAll()

    @Query("SELECT COUNT(*) FROM sessions")
    suspend fun count(): Int
}

@Dao
interface ChatMessageDao {
    @Query("SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC")
    fun observeBySession(sessionId: String): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC")
    suspend fun getBySession(sessionId: String): List<ChatMessageEntity>

    @Query(
        "SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC LIMIT :limit OFFSET :offset"
    )
    fun observePaginatedBySession(sessionId: String, limit: Int, offset: Int): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE id = :id")
    suspend fun getById(id: String): ChatMessageEntity?

    /**
     * FIX #2 (CRITICAL): Use IGNORE instead of REPLACE. A duplicate message ID
     * should be silently skipped, not overwrite the existing row (which would
     * lose the original content/toolCalls/thoughts). With UUID IDs collisions
     * are astronomically unlikely, but REPLACE semantics are never correct here.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(message: ChatMessageEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(messages: List<ChatMessageEntity>)

    @Query("UPDATE chat_messages SET content = :content WHERE id = :id")
    suspend fun updateContent(id: String, content: String)

    @Query("DELETE FROM chat_messages WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM chat_messages WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)

    @Query("DELETE FROM chat_messages")
    suspend fun clearAll()

    @Query("SELECT COUNT(*) FROM chat_messages WHERE sessionId = :sessionId")
    suspend fun countBySession(sessionId: String): Int

    @Query("SELECT COUNT(*) FROM chat_messages")
    suspend fun count(): Int
}

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memory ORDER BY pinned DESC, createdAt DESC")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memory ORDER BY pinned DESC, createdAt DESC")
    suspend fun getAllOnce(): List<MemoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: MemoryEntity)

    @Query("UPDATE memory SET pinned = :pinned WHERE id = :id")
    suspend fun setPinned(id: String, pinned: Boolean)

    @Query("DELETE FROM memory WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM memory WHERE kind = :kind")
    suspend fun deleteByKind(kind: String)

    @Query("SELECT COUNT(*) FROM memory")
    suspend fun count(): Int
}

@Dao
interface LessonDao {
    @Query("SELECT * FROM lessons ORDER BY confidence DESC, lastSeenAt DESC")
    fun observeAll(): Flow<List<LessonEntity>>

    /**
     * Find lessons matching a screen fingerprint — used by LearningEngine to
     * inject relevant past experience into the system prompt before each step.
     * Returns highest-confidence lessons first, limited to [limit] results.
     */
    @Query(
        "SELECT * FROM lessons WHERE screenFingerprint = :fingerprint " +
            "AND confidence >= :minConfidence " +
            "ORDER BY confidence DESC, lastSeenAt DESC LIMIT :limit"
    )
    suspend fun forScreen(fingerprint: String, limit: Int = 5, minConfidence: Int = 2): List<LessonEntity>

    /**
     * Find lessons matching an action signature — used to check if a candidate
     * action has failed before on any screen.
     */
    @Query(
        "SELECT * FROM lessons WHERE actionSignature = :actionSig AND outcome = 'FAILURE' " +
            "ORDER BY confidence DESC, lastSeenAt DESC LIMIT :limit"
    )
    suspend fun failuresForAction(actionSig: String, limit: Int = 3): List<LessonEntity>

    /**
     * Find an existing lesson with the same fingerprint + action + outcome,
     * so we can increment its confidence instead of creating a duplicate.
     */
    @Query(
        "SELECT * FROM lessons WHERE screenFingerprint = :fingerprint " +
            "AND actionSignature = :actionSig AND outcome = :outcome LIMIT 1"
    )
    suspend fun findExisting(
        fingerprint: String,
        actionSig: String,
        outcome: String,
    ): LessonEntity?

    /**
     * Find a lesson by ID — used by SkillEvaluator to score individual lesson quality.
     */
    @Query("SELECT * FROM lessons WHERE id = :lessonId")
    suspend fun getById(lessonId: String): LessonEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(lesson: LessonEntity)

    @Query("UPDATE lessons SET confidence = confidence + 1, lastSeenAt = :timestamp WHERE id = :id")
    suspend fun reinforce(id: String, timestamp: Long)

    /**
     * CONTRADICTION HANDLING: lower the confidence of lessons with the
     * OPPOSING outcome for the same (screen, action) — a success and a
     * failure for the same tuple must not both be injected as "USE" and
     * "AVOID" in later prompts.
     */
    @Query(
        "UPDATE lessons SET confidence = confidence - 1 " +
            "WHERE screenFingerprint = :fingerprint AND actionSignature = :actionSig " +
            "AND outcome != :notOutcome AND confidence > 0"
    )
    suspend fun decrementOpposing(fingerprint: String, actionSig: String, notOutcome: String)

    /** Drop opposing-outcome lessons that decayed to nothing (see decrementOpposing). */
    @Query(
        "DELETE FROM lessons WHERE screenFingerprint = :fingerprint AND actionSignature = :actionSig " +
            "AND outcome != :notOutcome AND confidence < 1"
    )
    suspend fun deleteOpposingWeak(fingerprint: String, actionSig: String, notOutcome: String)

    /**
     * CONFIDENCE DECAY: lessons not re-confirmed within the window fade by
     * one step — without this, confidence only ever rises and a stale (or
     * hallucinated) lesson stays injectable forever.
     */
    @Query("UPDATE lessons SET confidence = confidence - 1 WHERE lastSeenAt < :before AND confidence > 0")
    suspend fun decayStale(before: Long)

    @Query("DELETE FROM lessons WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM lessons")
    suspend fun clearAll()

    @Query("SELECT COUNT(*) FROM lessons")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM lessons WHERE confidence > 0")
    suspend fun countActive(): Int

    @Query("SELECT AVG(confidence) FROM lessons")
    suspend fun averageConfidence(): Float?

    @Query("SELECT COUNT(*) FROM lessons WHERE sourceSessionId = :sessionId")
    suspend fun countLessonsForSession(sessionId: String): Int

    @Query("SELECT COUNT(*) FROM lessons WHERE sourceSessionId = :sessionId AND confidence > 0")
    suspend fun countApplications(sessionId: String): Int

    @Query("SELECT COUNT(*) FROM lessons WHERE sourceSessionId = :sessionId AND confidence > 1")
    suspend fun countSuccessfulApplications(sessionId: String): Int

    @Query("UPDATE lessons SET confidence = confidence + 1 WHERE sourceSessionId = :sessionId")
    suspend fun reinforceLessonsForSession(sessionId: String)

    @Query("DELETE FROM lessons WHERE confidence < :minConfidence AND lastSeenAt < :before")
    suspend fun pruneStale(minConfidence: Int, before: Long)

    /**
     * Count how many times a specific lesson (by ID) has been reinforced.
     * Used by SkillEvaluator.evaluateLesson() to compute per-lesson application metrics.
     */
    @Query("SELECT SUM(confidence - 1) FROM lessons WHERE id = :lessonId")
    suspend fun getApplicationCountById(lessonId: String): Int?

    /**
     * Count applications where this lesson was successful (confidence increased after creation).
     */
    @Query("SELECT COUNT(*) FROM lessons WHERE id = :lessonId AND confidence > 1")
    suspend fun getSuccessfulApplicationsById(lessonId: String): Int
}

@Dao
interface ScheduledTaskDao {
    @Query("SELECT * FROM scheduled_tasks ORDER BY title ASC")
    fun observeAll(): Flow<List<ScheduledTaskEntity>>

    @Query("SELECT * FROM scheduled_tasks WHERE id = :id")
    suspend fun getById(id: String): ScheduledTaskEntity?

    @Upsert
    suspend fun upsert(task: ScheduledTaskEntity)

    @Query("DELETE FROM scheduled_tasks WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE scheduled_tasks SET lastRunAt = :timestamp, runCount = runCount + 1 WHERE id = :id")
    suspend fun recordRun(id: String, timestamp: Long)
}

@Dao
interface StepTraceDao {
    @Query("SELECT * FROM step_traces ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecentTraces(limit: Int = 100): Flow<List<StepTraceEntity>>

    @Query("SELECT * FROM step_traces WHERE sessionId = :sessionId ORDER BY step ASC")
    suspend fun getTracesForSession(sessionId: String): List<StepTraceEntity>

    @Upsert
    suspend fun insert(trace: StepTraceEntity)

    @Query("DELETE FROM step_traces WHERE timestamp < :beforeTimestamp")
    suspend fun pruneOldTraces(beforeTimestamp: Long)
}

@Dao
interface AgentPlanDao {
    @Query("SELECT * FROM agent_plans WHERE sessionId = :sessionId LIMIT 1")
    suspend fun getBySession(sessionId: String): AgentPlanEntity?

    @Upsert
    suspend fun upsert(plan: AgentPlanEntity)

    @Query("DELETE FROM agent_plans WHERE sessionId = :sessionId")
    suspend fun deleteBySession(sessionId: String)
}

@Dao
interface UserProfileMemoryDao {
    @Query("SELECT * FROM user_profile_memories ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<UserProfileMemoryEntity>>

    @Query("SELECT * FROM user_profile_memories ORDER BY createdAt DESC")
    suspend fun getAll(): List<UserProfileMemoryEntity>

    @Upsert
    suspend fun upsert(memory: UserProfileMemoryEntity)

    @Upsert
    suspend fun upsertAll(memories: List<UserProfileMemoryEntity>)

    @Query("DELETE FROM user_profile_memories WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM user_profile_memories WHERE createdAt < :cutoffMs")
    suspend fun deleteOlderThan(cutoffMs: Long)

    @Query("DELETE FROM user_profile_memories")
    suspend fun clearAll()
}

@Dao
interface ExperienceTemplateDao {
    @Query("SELECT * FROM experience_templates ORDER BY successCount DESC, lastUsed DESC")
    fun observeAll(): Flow<List<ExperienceTemplateEntity>>

    @Query(
        "SELECT * FROM experience_templates WHERE appPackage = :appPackage ORDER BY successCount DESC, lastUsed DESC"
    )
    suspend fun getByPackage(appPackage: String): List<ExperienceTemplateEntity>

    @Query("SELECT * FROM experience_templates ORDER BY successCount DESC")
    suspend fun getAll(): List<ExperienceTemplateEntity>

    @Upsert
    suspend fun upsert(template: ExperienceTemplateEntity)

    @Query("UPDATE experience_templates SET successCount = successCount + 1, lastUsed = :lastUsed WHERE id = :id")
    suspend fun incrementSuccess(id: String, lastUsed: Long)

    @Query("DELETE FROM experience_templates WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM experience_templates")
    suspend fun clearAll()
}

@Dao
interface ActTreeDao {
    @Query("SELECT * FROM act_tree_nodes WHERE appPackage = :appPackage")
    suspend fun getNodesByPackage(appPackage: String): List<ActTreeNodeEntity>

    @Query("SELECT * FROM act_tree_nodes")
    suspend fun getAllNodes(): List<ActTreeNodeEntity>

    @Query("SELECT * FROM act_tree_nodes WHERE id = :id LIMIT 1")
    suspend fun getNodeById(id: String): ActTreeNodeEntity?

    @Upsert
    suspend fun insertNode(node: ActTreeNodeEntity)

    @Query("SELECT * FROM act_tree_edges WHERE fromNodeId = :fromNodeId")
    suspend fun getEdgesFromNode(fromNodeId: String): List<ActTreeEdgeEntity>

    @Query("SELECT * FROM act_tree_edges")
    suspend fun getAllEdges(): List<ActTreeEdgeEntity>

    @Upsert
    suspend fun insertEdge(edge: ActTreeEdgeEntity)

    @Query("UPDATE act_tree_edges SET replaySuccessCount = replaySuccessCount + 1 WHERE id = :edgeId")
    suspend fun recordReplaySuccess(edgeId: String)

    @Query("UPDATE act_tree_edges SET replayFailureCount = replayFailureCount + 1 WHERE id = :edgeId")
    suspend fun recordReplayFailure(edgeId: String)

    @Query("DELETE FROM act_tree_nodes")
    suspend fun clearAllNodes()

    @Query("DELETE FROM act_tree_edges")
    suspend fun clearAllEdges()
}

@Dao
interface ProactiveTriggerDao {
    @Query("SELECT * FROM proactive_triggers ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<ProactiveTriggerEntity>>

    @Query("SELECT * FROM proactive_triggers WHERE enabled = 1")
    suspend fun getEnabledTriggers(): List<ProactiveTriggerEntity>

    @Query("SELECT * FROM proactive_triggers WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ProactiveTriggerEntity?

    @Upsert
    suspend fun upsert(trigger: ProactiveTriggerEntity)

    @Query("UPDATE proactive_triggers SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean)

    @Query("UPDATE proactive_triggers SET lastFiredAt = :timestamp WHERE id = :id")
    suspend fun recordFired(id: String, timestamp: Long)

    @Query("DELETE FROM proactive_triggers WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM proactive_triggers")
    suspend fun clearAll()
}
