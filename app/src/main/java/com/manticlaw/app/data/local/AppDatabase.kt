package com.manticlaw.app.data.local

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.manticlaw.app.data.model.ChatMessage
import com.manticlaw.app.data.model.ToolCall
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import javax.inject.Inject
import javax.inject.Singleton

@Database(
    entities = [
        SessionEntity::class,
        MemoryEntity::class,
        LessonEntity::class,
        ChatMessageEntity::class,
        StepTraceEntity::class,
        ScheduledTaskEntity::class,
        AgentPlanEntity::class,
        UserProfileMemoryEntity::class,
        ExperienceTemplateEntity::class,
        ActTreeNodeEntity::class,
        ActTreeEdgeEntity::class,
        ProactiveTriggerEntity::class,
    ],
    version = 13,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun memoryDao(): MemoryDao
    abstract fun lessonDao(): LessonDao
    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun stepTraceDao(): StepTraceDao
    abstract fun scheduledTaskDao(): ScheduledTaskDao
    abstract fun agentPlanDao(): AgentPlanDao
    abstract fun userProfileMemoryDao(): UserProfileMemoryDao
    abstract fun experienceTemplateDao(): ExperienceTemplateDao
    abstract fun actTreeDao(): ActTreeDao
    abstract fun proactiveTriggerDao(): ProactiveTriggerDao
}

@Singleton
class DatabaseProvider @Inject constructor(
    @ApplicationContext private val ctx: Context,
) {
    /**
     * The Room database. Built once and cached.
     */
    val db: AppDatabase by lazy {
        Room.databaseBuilder(ctx, AppDatabase::class.java, "manticlaw.db")
            .addMigrations(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_3_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_11_12,
                MIGRATION_12_13,
            )
            // NOTE: no fallbackToDestructiveMigrationOnDowngrade() — see the
            // policy comment above. A downgrade throws loudly instead of
            // silently wiping all user data.
            // Write-Ahead Logging: enables concurrent readers + 1 writer.
            // Critical for the agent loop (writer) + chat UI (reader) to not
            // block each other. Default on modern Android, but we set it
            // explicitly for determinism across OEM builds.
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            // Enable SQLite foreign-key enforcement. SQLite disables it by
            // default and Room does not flip the pragma automatically, so
            // without this the ON DELETE CASCADE on chat_messages is dead
            // code and deleting a session would orphan its message rows.
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    runCatching { db.execSQL("PRAGMA foreign_keys = ON") }
                    runCatching { db.execSQL("PRAGMA synchronous = NORMAL") }
                    runCatching { db.query("PRAGMA cache_size = -64000").close() }
                    runCatching { db.execSQL("PRAGMA temp_store = MEMORY") }
                    runCatching { db.query("PRAGMA mmap_size = 268435456").close() }
                }
            })
            .build()
    }

    companion object {
        /**
         * Lenient JSON instance used by [MIGRATION_3_4] to parse legacy
         * `sessions.messagesJson`. Consistent with AppModule.provideJson —
         * tolerates unknown fields and lenient primitives so a single
         * slightly-off legacy row does not wipe an entire session's history.
         */
        private val lenientJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        /**
         * v1 → v2: add the `lessons` table for the self-learning engine.
         *
         * Non-destructive — existing sessions and memory entries are preserved
         * so the user doesn't lose history or pinned memories on update.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS lessons (
                        id TEXT NOT NULL PRIMARY KEY,
                        screenFingerprint TEXT NOT NULL,
                        actionSignature TEXT NOT NULL,
                        outcome TEXT NOT NULL,
                        lessonText TEXT NOT NULL,
                        confidence INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL,
                        lastSeenAt INTEGER NOT NULL,
                        sourceSessionId TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_lessons_screenFingerprint ON lessons(screenFingerprint)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_lessons_actionSignature ON lessons(actionSignature)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_lessons_outcome ON lessons(outcome)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_lessons_screenFingerprint_actionSignature_outcome " +
                        "ON lessons(screenFingerprint, actionSignature, outcome)"
                )
            }
        }

        /**
         * v2 → v3: add query-performance indexes to the `sessions` table.
         *
         * `observeAll()` orders by `lastActiveAt DESC` on every UI frame —
         * without an index this is a full table scan. `status` is indexed
         * because the agent loop filters by terminal status (DONE/FAILED/
         * STOPPED) when polling for session completion. Both indexes are
         * non-destructive (no schema change to columns).
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_sessions_lastActiveAt ON sessions(lastActiveAt)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_sessions_status ON sessions(status)"
                )
            }
        }

        /**
         * v3 → v4: normalize chat messages into a separate `chat_messages` table.
         *
         * Previously, all messages for a session were stored as a JSON string
         * in `sessions.messagesJson`. This made querying, pagination, and
         * incremental updates inefficient. The new schema stores each message
         * as a row in `chat_messages`, with a foreign key to `sessions.id`.
         *
         * Migration strategy:
         * 1. Create the new `chat_messages` table.
         * 2. For each existing session, parse `messagesJson` and insert rows.
         * 3. Mark the `messagesJson` column as deprecated but leave it intact
         *    for backward compatibility during the transition period.
         * 4. Add an index on `chat_messages.sessionId` for fast lookup.
         *
         * This is destructive to the `sessions` table structure but preserves
         * all message data in the new table.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Create the new chat_messages table.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS chat_messages (
                        id TEXT NOT NULL PRIMARY KEY,
                        sessionId TEXT NOT NULL,
                        role TEXT NOT NULL,
                        content TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        toolCallId TEXT,
                        FOREIGN KEY (sessionId) REFERENCES sessions(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_sessionId ON chat_messages(sessionId)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_timestamp ON chat_messages(timestamp)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_role ON chat_messages(role)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_sessionId_timestamp " +
                        "ON chat_messages(sessionId, timestamp)"
                )

                // Migrate existing messages from sessions.messagesJson.
                db.query("SELECT id, messagesJson FROM sessions").use { cursor ->
                    while (cursor.moveToNext()) {
                        val sessionId = cursor.getString(0)
                        val messagesJson = cursor.getString(1) ?: continue
                        if (messagesJson.isBlank()) continue

                        val elements = try {
                            lenientJson.parseToJsonElement(messagesJson).jsonArray
                        } catch (e: Exception) {
                            Log.w(
                                "AppDatabase",
                                "MIGRATION_3_4: failed to parse messagesJson for session $sessionId",
                                e,
                            )
                            continue
                        }

                        for (element in elements) {
                            val message = try {
                                lenientJson.decodeFromJsonElement(ChatMessage.serializer(), element)
                            } catch (e: Exception) {
                                Log.w(
                                    "AppDatabase",
                                    "MIGRATION_3_4: skipping malformed message in session $sessionId",
                                    e,
                                )
                                continue
                            }
                            val toolCallId = message.toolCalls?.firstOrNull()?.id
                            db.execSQL(
                                """
                                INSERT OR REPLACE INTO chat_messages (id, sessionId, role, content, timestamp, toolCallId)
                                VALUES (?, ?, ?, ?, ?, ?)
                                """.trimIndent(),
                                arrayOf<Any?>(
                                    message.id,
                                    sessionId,
                                    message.role.name,
                                    message.content,
                                    message.timestamp,
                                    toolCallId,
                                )
                            )
                        }
                    }
                }
            }
        }

        /**
         * C-16: add the tool-call history + reasoning-thought columns to
         * chat_messages so a ChatMessage survives a DB round-trip intact.
         * Both are nullable TEXT; existing rows decode NULL as empty.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN toolCallsJson TEXT")
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN thoughtsJson TEXT")
            }
        }

        /**
         * D-H8: combined 3 → 5 migration.
         *
         * Room picks the shortest migration path, so a device sitting on v3 that
         * upgrades straight to v5 runs MIGRATION_3_5 (not MIGRATION_3_4 then
         * MIGRATION_4_5). The original MIGRATION_3_4 extracted only the
         * primary `toolCallId` from each message's tool_calls list and
         * permanently dropped:
         *   - toolCall.name / args / result / ok / durationMs
         *   - the entire `thoughts` reasoning list
         * for every session that took the 3→4→5 path. This combined migration
         * creates the chat_messages table with the v5 schema (including
         * toolCallsJson / thoughtsJson columns) up-front and serializes the
         * full toolCalls + thoughts lists as JSON so the agent's
         * self-learning loop (which replays past tool results) survives the
         * migration.
         *
         * MIGRATION_3_4 + MIGRATION_4_5 are kept registered for devices that
         * happen to stop at v4 (e.g. an older build was installed and then
         * upgraded two releases later) — Room runs them only if the current
         * schema version is exactly 3 → 4 or 4 → 5, never in addition to
         * MIGRATION_3_5.
         */
        val MIGRATION_3_5 = object : Migration(3, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Create chat_messages with the full v5 schema (all columns
                // including toolCallsJson, thoughtsJson) in one step.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS chat_messages (
                        id TEXT NOT NULL PRIMARY KEY,
                        sessionId TEXT NOT NULL,
                        role TEXT NOT NULL,
                        content TEXT NOT NULL,
                        timestamp INTEGER NOT NULL,
                        toolCallId TEXT,
                        toolCallsJson TEXT,
                        thoughtsJson TEXT,
                        FOREIGN KEY (sessionId) REFERENCES sessions(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_sessionId ON chat_messages(sessionId)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_timestamp ON chat_messages(timestamp)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_role ON chat_messages(role)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_sessionId_timestamp " +
                        "ON chat_messages(sessionId, timestamp)"
                )

                // Extract every message with FULL toolCalls + thoughts preserved.
                val toolCallSerializer = ListSerializer(ToolCall.serializer())
                val thoughtsSerializer = ListSerializer(String.serializer())
                db.query("SELECT id, messagesJson FROM sessions").use { cursor ->
                    while (cursor.moveToNext()) {
                        val sessionId = cursor.getString(0)
                        val messagesJson = cursor.getString(1) ?: continue
                        if (messagesJson.isBlank()) continue

                        val elements = try {
                            lenientJson.parseToJsonElement(messagesJson).jsonArray
                        } catch (e: Exception) {
                            Log.w(
                                "AppDatabase",
                                "MIGRATION_3_5: failed to parse messagesJson for session $sessionId",
                                e,
                            )
                            continue
                        }

                        for (element in elements) {
                            val message = try {
                                lenientJson.decodeFromJsonElement(ChatMessage.serializer(), element)
                            } catch (e: Exception) {
                                Log.w(
                                    "AppDatabase",
                                    "MIGRATION_3_5: skipping malformed message in session $sessionId",
                                    e,
                                )
                                continue
                            }
                            val toolCallId = message.toolCalls.firstOrNull()?.id
                            val toolCallsJson = if (message.toolCalls.isEmpty()) {
                                null
                            } else {
                                lenientJson.encodeToString(toolCallSerializer, message.toolCalls)
                            }
                            val thoughtsJson = if (message.thoughts.isEmpty()) {
                                null
                            } else {
                                lenientJson.encodeToString(thoughtsSerializer, message.thoughts)
                            }
                            db.execSQL(
                                """
                                INSERT OR REPLACE INTO chat_messages
                                (id, sessionId, role, content, timestamp, toolCallId, toolCallsJson, thoughtsJson)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                """.trimIndent(),
                                arrayOf<Any?>(
                                    message.id,
                                    sessionId,
                                    message.role.name,
                                    message.content,
                                    message.timestamp,
                                    toolCallId,
                                    toolCallsJson,
                                    thoughtsJson,
                                )
                            )
                        }
                    }
                }
            }
        }

        /**
         * BRANCHING (v5 → v6): add `parentSessionId` column to sessions table.
         *
         * Nullable TEXT column; existing sessions have parentSessionId = NULL
         * (root sessions, not forked from anything). This supports the
         * session-branching feature: users can fork a new session from a
         * specific point in an existing session's history.
         *
         * Non-destructive: no existing data is modified. The FK is self-referencing
         * (sessions → sessions) with no CASCADE to avoid recursive deletes.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN parentSessionId TEXT")
                // Self-referencing FK with NO cascade: deleting a parent should
                // NOT delete its branches. SQLite doesn't allow adding FKs via
                // ALTER TABLE — the column is just a plain reference that the
                // application enforces at the repository layer.
                db.execSQL("CREATE INDEX IF NOT EXISTS index_sessions_parentSessionId ON sessions(parentSessionId)")
            }
        }

        /**
         * TELEMETRY (v6 → v7): add `step_traces` table for per-step timing & token diagnostics.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS step_traces (
                        id TEXT NOT NULL PRIMARY KEY,
                        sessionId TEXT NOT NULL,
                        step INTEGER NOT NULL,
                        phaseObserveMs INTEGER NOT NULL,
                        phaseThinkMs INTEGER NOT NULL,
                        phaseActMs INTEGER NOT NULL,
                        totalStepMs INTEGER NOT NULL,
                        promptTokens INTEGER NOT NULL,
                        completionTokens INTEGER NOT NULL,
                        toolName TEXT,
                        isSuccess INTEGER NOT NULL,
                        timestamp INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_step_traces_sessionId ON step_traces(sessionId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_step_traces_timestamp ON step_traces(timestamp)")
            }
        }

        /**
         * SCHEDULED TASKS (v7 → v8): add `scheduled_tasks` table for single Room source of truth.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS scheduled_tasks (
                        id TEXT NOT NULL PRIMARY KEY,
                        title TEXT NOT NULL,
                        scheduleKind TEXT NOT NULL,
                        intervalMinutes INTEGER NOT NULL,
                        weekdaysJson TEXT NOT NULL,
                        timeOfDay TEXT NOT NULL,
                        enabled INTEGER NOT NULL,
                        prompt TEXT NOT NULL,
                        lastRunAt INTEGER NOT NULL,
                        runCount INTEGER NOT NULL,
                        onlyWhenScreenOn INTEGER NOT NULL,
                        quietHoursStart TEXT NOT NULL,
                        quietHoursEnd TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_scheduled_tasks_scheduleKind ON scheduled_tasks(scheduleKind)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_scheduled_tasks_enabled ON scheduled_tasks(enabled)")
            }
        }

        /**
         * CORRECTIVE (v8 → v9): backfill indexes that earlier migrations
         * silently omitted, causing Room schema validation to crash the app
         * on upgrade for existing users:
         *   - `chat_messages` composite (sessionId, timestamp) — missing from
         *     MIGRATION_3_4 and MIGRATION_3_5 (only the 3 single-column
         *     indexes were created).
         *   - `lessons` unique composite (screenFingerprint, actionSignature,
         *     outcome) — missing from MIGRATION_1_2.
         *
         * Safe to run on any existing DB: IF NOT EXISTS + index-only.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_chat_messages_sessionId_timestamp " +
                        "ON chat_messages(sessionId, timestamp)"
                )
                // Deduplicate before creating the unique index: LessonDao.upsert
                // is keyed by id (INSERT OR REPLACE), so long-lived installs can
                // legitimately hold several rows with the same composite key.
                // CREATE UNIQUE INDEX would then throw and crash the app at DB
                // open on every launch. Keep the earliest row per key.
                db.execSQL(
                    """
                    DELETE FROM lessons WHERE rowid NOT IN (
                        SELECT MIN(rowid) FROM lessons
                        GROUP BY screenFingerprint, actionSignature, outcome
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_lessons_screenFingerprint_actionSignature_outcome " +
                        "ON lessons(screenFingerprint, actionSignature, outcome)"
                )
            }
        }

        /**
         * CORRECTIVE (v9 → v10): create the `memory` table indexes declared by
         * [MemoryEntity]. No shipped migration ever created them, so any
         * install whose DB predates the entity declaring them fails Room
         * schema validation at open. IF NOT EXISTS keeps this a no-op for
         * databases that already have them.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_memory_kind_createdAt ON memory(kind, createdAt)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_memory_pinned ON memory(pinned)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_memory_pinned_createdAt ON memory(pinned, createdAt)"
                )
            }
        }

        /**
         * PLANS (v10 → v11): add the `agent_plans` table so an in-flight
         * planner plan survives process death and resumes after restart.
         * Cascade-deletes with its session. Non-destructive.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS agent_plans (
                        id TEXT NOT NULL PRIMARY KEY,
                        sessionId TEXT NOT NULL,
                        goal TEXT NOT NULL,
                        stepsJson TEXT NOT NULL,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL,
                        FOREIGN KEY (sessionId) REFERENCES sessions(id) ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS index_agent_plans_sessionId ON agent_plans(sessionId)"
                )
            }
        }

        /**
         * MODE SPLIT (v11 → v12): add the `mode` column to `sessions` so chat
         * sessions (pure conversation, RunMode.CHAT) can be distinguished from
         * device-agent runs (RunMode.AGENT) and listed separately in history.
         * Existing sessions predate the split and are treated as AGENT runs
         * (the historical default). Non-destructive.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN mode TEXT NOT NULL DEFAULT 'AGENT'")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_sessions_mode ON sessions(mode)")
            }
        }

        /**
         * MOBIAGENT ENHANCEMENTS (v12 → v13): adds tables for three-tier persistent memory
         * (user_profile_memories, experience_templates, act_tree_nodes, act_tree_edges)
         * and proactive background triggers (proactive_triggers). Non-destructive.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Tier 1: User Profile Memory
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `user_profile_memories` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `text` TEXT NOT NULL,
                        `keywords` TEXT NOT NULL,
                        `embedding` BLOB NOT NULL,
                        `sourceSessionId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `confidence` REAL NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_user_profile_memories_keywords` ON `user_profile_memories` (`keywords`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_user_profile_memories_createdAt` ON `user_profile_memories` (`createdAt`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_user_profile_memories_sourceSessionId` ON `user_profile_memories` (`sourceSessionId`)"
                )

                // Tier 2: Experience Templates
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `experience_templates` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `appPackage` TEXT NOT NULL,
                        `taskPattern` TEXT NOT NULL,
                        `procedure` TEXT NOT NULL,
                        `embedding` BLOB NOT NULL,
                        `successCount` INTEGER NOT NULL,
                        `isRecoveryPath` INTEGER NOT NULL,
                        `sourceSessionId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `lastUsed` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_experience_templates_appPackage` ON `experience_templates` (`appPackage`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_experience_templates_createdAt` ON `experience_templates` (`createdAt`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_experience_templates_lastUsed` ON `experience_templates` (`lastUsed`)"
                )

                // Tier 3: ActTree Nodes & Edges
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `act_tree_nodes` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `appPackage` TEXT NOT NULL,
                        `stateEmbedding` BLOB NOT NULL,
                        `stateDescription` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_act_tree_nodes_appPackage` ON `act_tree_nodes` (`appPackage`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_act_tree_nodes_createdAt` ON `act_tree_nodes` (`createdAt`)"
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `act_tree_edges` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `fromNodeId` TEXT NOT NULL,
                        `toNodeId` TEXT NOT NULL,
                        `serializedAction` TEXT NOT NULL,
                        `taskDescriptionsJson` TEXT NOT NULL,
                        `taskEmbeddingsBlob` BLOB NOT NULL,
                        `replaySuccessCount` INTEGER NOT NULL,
                        `replayFailureCount` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        FOREIGN KEY(`fromNodeId`) REFERENCES `act_tree_nodes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                        FOREIGN KEY(`toNodeId`) REFERENCES `act_tree_nodes`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_act_tree_edges_fromNodeId` ON `act_tree_edges` (`fromNodeId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_act_tree_edges_toNodeId` ON `act_tree_edges` (`toNodeId`)"
                )

                // Proactive Triggers
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `proactive_triggers` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `name` TEXT NOT NULL,
                        `description` TEXT NOT NULL,
                        `condition` TEXT NOT NULL,
                        `conditionParamsJson` TEXT NOT NULL,
                        `goalTemplate` TEXT NOT NULL,
                        `enabled` INTEGER NOT NULL,
                        `requiresConfirmation` INTEGER NOT NULL,
                        `autoExecute` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `lastFiredAt` INTEGER
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_proactive_triggers_enabled` ON `proactive_triggers` (`enabled`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_proactive_triggers_condition` ON `proactive_triggers` (`condition`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_proactive_triggers_createdAt` ON `proactive_triggers` (`createdAt`)"
                )
            }
        }
    }
}
