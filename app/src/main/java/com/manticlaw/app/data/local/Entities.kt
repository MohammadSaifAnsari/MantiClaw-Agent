package com.manticlaw.app.data.local

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation
import androidx.room.TypeConverter
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Database entity representing an agent session.
 *
 * Stores session metadata, lifecycle state, step counters, and token usage statistics.
 */
@Entity(
    tableName = "sessions",
    indices = [
        Index("lastActiveAt"),
        Index("status"),
        Index("parentSessionId"),
        Index("mode"),
    ],
)
data class SessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val lastActiveAt: Long,
    val status: String,
    val stepCount: Int,
    val tokenUsage: Long,
    val messagesJson: String? = null, // Deprecated: kept for backward compatibility during migration
    /** BRANCHING: FK to the source session if this session was forked. Null for root sessions. */
    val parentSessionId: String? = null,
    /** AGENT or CHAT — distinguishes device-agent runs from pure conversations. */
    val mode: String = "AGENT",
)

/**
 * Chat message entity — stored in separate table for efficient querying and pagination.
 *
 * Previously, all messages were stored as JSON in sessions.messagesJson. This made
 * querying, filtering, and paginating messages inefficient. Now each message is a
 * row in this table with a foreign key to sessions.id.
 *
 * FIX #7: Added explicit Room @ForeignKey declaration so Room enforces the FK
 * constraint at the ORM level AND SQLite enforces ON DELETE CASCADE. Without this,
 * deleting a session could leave orphaned chat_messages rows. The onDelete = CASCADE
 * ensures messages are deleted automatically when their parent session is deleted.
 */
@Entity(
    tableName = "chat_messages",
    indices = [
        Index("sessionId"),
        Index("timestamp"),
        Index("role"),
        Index(value = ["sessionId", "timestamp"]),
    ],
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val role: String, // USER, ASSISTANT, TOOL, SYSTEM
    val content: String,
    val timestamp: Long,
    val toolCallId: String? = null,
    // C-16: persist the full tool-call history + reasoning thoughts so they
    // survive a DB round-trip. Previously only toolCallId + content were
    // stored, silently dropping tool args/results/ok/duration and thoughts on
    // every restart, which broke the agent self-learning loop.
    val toolCallsJson: String? = null,
    val thoughtsJson: String? = null,
)

/**
 * Room @Relation POJO: one [SessionEntity] joined with all of its
 * [ChatMessageEntity] rows in a single SQL query. Lets the repository observe
 * sessions-with-messages via one @Transaction join instead of an N+1
 * per-session getBySession() call (H-26).
 */
data class SessionWithMessages(
    @Embedded val session: SessionEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "sessionId",
    )
    val messages: List<ChatMessageEntity>,
)

/**
 * Database entity representing a persistent long-term memory entry.
 *
 * Stores user preferences, system facts, or pinned context items.
 */
@Entity(
    tableName = "memory",
    indices = [
        Index(value = ["kind", "createdAt"]),
        Index("pinned"),
        Index(value = ["pinned", "createdAt"]),
    ],
)
data class MemoryEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val content: String,
    val createdAt: Long,
    val source: String,
    val pinned: Boolean,
)

/**
 * A learned lesson — persisted cross-session memory of what worked / didn't.
 * See [com.manticlaw.app.data.model.Lesson] for the domain counterpart.
 *
 * Indexes:
 *   - screenFingerprint: fast lookup of lessons matching the current screen
 *   - actionSignature: fast lookup of lessons matching a candidate action
 *   - outcome: filter to FAILURE lessons for avoidance, SUCCESS for repetition
 */
@Entity(
    tableName = "lessons",
    indices = [
        Index("screenFingerprint"),
        Index("actionSignature"),
        Index("outcome"),
        Index(value = ["screenFingerprint", "actionSignature", "outcome"], unique = true),
    ]
)
data class LessonEntity(
    @PrimaryKey val id: String,
    val screenFingerprint: String,
    val actionSignature: String,
    val outcome: String, // LESSON_OUTCOME enum name
    val lessonText: String,
    val confidence: Int,
    val createdAt: Long,
    val lastSeenAt: Long,
    val sourceSessionId: String?,
)

/**
 * Telemetry tracing entity for step-by-step performance analysis (observe/think/act phases).
 */
@Entity(
    tableName = "step_traces",
    indices = [
        Index("sessionId"),
        Index("timestamp"),
    ],
)
data class StepTraceEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val step: Int,
    val phaseObserveMs: Long,
    val phaseThinkMs: Long,
    val phaseActMs: Long,
    val totalStepMs: Long,
    val promptTokens: Long,
    val completionTokens: Long,
    val toolName: String?,
    val isSuccess: Boolean,
    val timestamp: Long,
)

/**
 * Persisted agent plan (the [com.manticlaw.app.agent.Planner.Plan] of the
 * active session). Keeps the step list + progress across process death so a
 * device task interrupted mid-run resumes where it left off instead of
 * re-planning blindly. One row per session, upserted on every plan change,
 * cascade-deleted with its session.
 */
@Entity(
    tableName = "agent_plans",
    indices = [
        Index(value = ["sessionId"], unique = true),
    ],
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class AgentPlanEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val goal: String,
    /** JSON array of {"id": Int, "intent": String, "done": Boolean}. */
    val stepsJson: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * FIX #13 (MEDIUM): Use companion object constants for Json instances instead
 * of creating new ones per call. The lenientJson was already an instance field
 * (good), but toStringList created a fresh default Json on every invocation.
 */
class Converters {
    companion object {
        private val lenientJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
        private val strictJson = Json
    }

    @TypeConverter
    fun fromStringList(value: String): List<String> =
        if (value.isBlank()) {
            emptyList()
        } else {
            runCatching {
                lenientJson.decodeFromString(ListSerializer(String.serializer()), value)
            }.getOrDefault(emptyList())
        }

    @TypeConverter
    fun toStringList(list: List<String>): String =
        strictJson.encodeToString(ListSerializer(String.serializer()), list)
}
