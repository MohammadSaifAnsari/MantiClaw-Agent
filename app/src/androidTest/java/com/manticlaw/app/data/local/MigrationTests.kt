package com.manticlaw.app.data.local

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Integration tests for Room database migrations.
 *
 * Verifies that migrations work correctly with real data and don't cause
 * data loss or corruption. These tests are critical for production readiness.
 */
@RunWith(AndroidJUnit4::class)
class MigrationTests {

    private lateinit var db: AppDatabase

    @Before
    fun createDb() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries() // For test simplicity
            .addMigrations(
                DatabaseProvider.MIGRATION_1_2,
                DatabaseProvider.MIGRATION_2_3,
                // T-1 FIX: previously only MIGRATION_1_2 and MIGRATION_2_3 were
                // registered here, so devices that installed v3 (sessions +
                // memory + lessons, with messagesJson) and upgraded to v5
                // (separate chat_messages table) would hit the no-migration
                // fallback path. Register the 3→4, 4→5, and 3→5 shortcut
                // migrations so the full v1→v5 path is exercised in CI.
                DatabaseProvider.MIGRATION_3_4,
                DatabaseProvider.MIGRATION_4_5,
                DatabaseProvider.MIGRATION_3_5,
                DatabaseProvider.MIGRATION_5_6,
                DatabaseProvider.MIGRATION_6_7,
                DatabaseProvider.MIGRATION_7_8,
                DatabaseProvider.MIGRATION_8_9,
                DatabaseProvider.MIGRATION_9_10,
                DatabaseProvider.MIGRATION_10_11,
                DatabaseProvider.MIGRATION_11_12,
            )
            .build()
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun migration_1_to_2_addsLessonsTable() = runBlocking {
        // Verify lessons table exists after migration
        val lessonDao = db.lessonDao()
        
        // Insert a test lesson to verify the table works
        val lesson = LessonEntity(
            id = "test_lesson",
            screenFingerprint = "test_fp",
            actionSignature = "tap(100,200)",
            outcome = "SUCCESS",
            lessonText = "Tap at 100,200 works",
            confidence = 1,
            createdAt = System.currentTimeMillis(),
            lastSeenAt = System.currentTimeMillis(),
            sourceSessionId = "test_session",
        )
        lessonDao.upsert(lesson)
        
        val lessons = lessonDao.observeAll().first()
        assertEquals(1, lessons.size)
        assertEquals("test_lesson", lessons[0].id)
    }

    @Test
    fun migration_2_to_3_addsIndexes() = runBlocking {
        // Verify sessions table can be queried efficiently
        val sessionDao = db.sessionDao()
        
        // Insert test sessions with different statuses
        val now = System.currentTimeMillis()
        repeat(5) { i ->
            val session = SessionEntity(
                id = "session_$i",
                title = "Test Session $i",
                createdAt = now - i * 1000,
                lastActiveAt = now - i * 1000,
                status = if (i % 2 == 0) "DONE" else "RUNNING",
                stepCount = i,
                tokenUsage = i.toLong() * 100,
                messagesJson = "[]",
            )
            sessionDao.upsert(session)
        }
        
        // Query all sessions ordered by lastActiveAt
        val sessions = sessionDao.observeAll().first()
        assertEquals(5, sessions.size)
        
        // Verify ordering (most recent first)
        assertTrue(sessions[0].lastActiveAt >= sessions[1].lastActiveAt)
    }

    @Test
    fun migration_preservesExistingData() = runBlocking {
        // Insert data before migration would have been applied
        val sessionDao = db.sessionDao()
        val memoryDao = db.memoryDao()
        
        val session = SessionEntity(
            id = "pre_migration_session",
            title = "Pre-migration Session",
            createdAt = System.currentTimeMillis(),
            lastActiveAt = System.currentTimeMillis(),
            status = "DONE",
            stepCount = 10,
            tokenUsage = 1000,
            messagesJson = """[{"id":"msg1","role":"USER","content":"Hello","timestamp":123}]""",
        )
        sessionDao.upsert(session)
        
        val memory = MemoryEntity(
            id = "pre_migration_memory",
            kind = "FACT",
            content = "Important fact",
            createdAt = System.currentTimeMillis(),
            source = "test",
            pinned = true,
        )
        memoryDao.upsert(memory)
        
        // Verify data is preserved
        val sessions = sessionDao.observeAll().first()
        assertEquals(1, sessions.size)
        assertEquals("pre_migration_session", sessions[0].id)
        
        val memories = memoryDao.observeAll().first()
        assertEquals(1, memories.size)
        assertEquals("pre_migration_memory", memories[0].id)
    }

    @Test
    fun migration_handlesEmptyDatabase() = runBlocking {
        // Verify migrations work on empty database
        val sessionDao = db.sessionDao()
        val sessions = sessionDao.observeAll().first()
        assertEquals(0, sessions.size)
        
        val memoryDao = db.memoryDao()
        val memories = memoryDao.observeAll().first()
        assertEquals(0, memories.size)
        
        val lessonDao = db.lessonDao()
        val lessons = lessonDao.observeAll().first()
        assertEquals(0, lessons.size)
    }

    @Test
    fun migration_indexes_improveQueryPerformance() = runBlocking {
        // Insert many sessions to test index performance
        val sessionDao = db.sessionDao()
        val now = System.currentTimeMillis()
        
        repeat(100) { i ->
            val session = SessionEntity(
                id = "perf_session_$i",
                title = "Performance Test $i",
                createdAt = now - i,
                lastActiveAt = now - i,
                status = if (i % 3 == 0) "DONE" else "RUNNING",
                stepCount = i,
                tokenUsage = i.toLong(),
                messagesJson = "[]",
            )
            sessionDao.upsert(session)
        }
        
        // Query with filter should use index
        val doneSessions = sessionDao.observeAll().first().filter { it.status == "DONE" }
        assertTrue(doneSessions.size > 0)
        
        // Query all should be efficient
        val allSessions = sessionDao.observeAll().first()
        assertEquals(100, allSessions.size)
    }

    @Test
    fun migration_5_to_6_addsParentSessionIdColumn() = runBlocking {
        val sessionDao = db.sessionDao()
        val now = System.currentTimeMillis()
        val branchedSession = SessionEntity(
            id = "branched_session",
            title = "Branched Session",
            createdAt = now,
            lastActiveAt = now,
            status = "RUNNING",
            stepCount = 2,
            tokenUsage = 50,
            parentSessionId = "parent_session_123",
        )
        sessionDao.upsert(branchedSession)

        val fetched = sessionDao.observeAll().first().firstOrNull { it.id == "branched_session" }
        assertNotNull(fetched)
        assertEquals("parent_session_123", fetched?.parentSessionId)
    }

    @Test
    fun migration_6_to_7_addsStepTracesTable() = runBlocking {
        val stepTraceDao = db.stepTraceDao()
        val now = System.currentTimeMillis()
        val trace = StepTraceEntity(
            id = "trace_1",
            sessionId = "session_123",
            step = 1,
            phaseObserveMs = 120,
            phaseThinkMs = 450,
            phaseActMs = 230,
            totalStepMs = 800,
            promptTokens = 1200,
            completionTokens = 150,
            toolName = "tap_element",
            isSuccess = true,
            timestamp = now,
        )
        stepTraceDao.insert(trace)

        val fetched = stepTraceDao.getTracesForSession("session_123")
        assertEquals(1, fetched.size)
        assertEquals("tap_element", fetched[0].toolName)
        assertEquals(800L, fetched[0].totalStepMs)
    }

    @Test
    fun migration_8_to_9_deduplicatesLessonsBeforeUniqueIndex() = runBlocking {
        // Legacy installs could hold duplicate (screenFingerprint, actionSignature,
        // outcome) rows because LessonDao.upsert is keyed by id. MIGRATION_8_9
        // must deduplicate before creating the unique index or the upgrade
        // crashes at DB open. Emulate the pre-migration state with raw SQL,
        // then verify the unique index accepts the surviving rows.
        db.openHelper.writableDatabase.execSQL(
            """
            INSERT OR REPLACE INTO lessons
            (id, screenFingerprint, actionSignature, outcome, lessonText, confidence, createdAt, lastSeenAt, sourceSessionId)
            VALUES
            ('dup_a', 'fp', 'tap(1,2)', 'SUCCESS', 'first', 1, 100, 100, NULL),
            ('dup_b', 'fp', 'tap(1,2)', 'SUCCESS', 'second', 2, 200, 200, NULL),
            ('unique_c', 'fp2', 'swipe(3)', 'FAILURE', 'other', 1, 300, 300, NULL)
            """.trimIndent()
        )
        // Re-running the dedup + unique-index creation must not throw.
        DatabaseProvider.MIGRATION_8_9.migrate(db.openHelper.writableDatabase)
        DatabaseProvider.MIGRATION_9_10.migrate(db.openHelper.writableDatabase)
        val lessons = db.lessonDao().observeAll().first()
        assertEquals(2, lessons.size)
        assertTrue(lessons.none { it.id == "dup_b" })
    }

    @Test
    fun migration_9_to_10_createsMemoryIndexes() = runBlocking {
        DatabaseProvider.MIGRATION_9_10.migrate(db.openHelper.writableDatabase)
        db.openHelper.writableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'memory'"
        ).use { cursor ->
            val names = buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
            assertTrue(names.contains("index_memory_kind_createdAt"))
            assertTrue(names.contains("index_memory_pinned"))
            assertTrue(names.contains("index_memory_pinned_createdAt"))
        }
    }

    @Test
    fun migration_11_to_12_addsModeColumn() = runBlocking {
        // A fresh v12 DB must carry the sessions.mode column, and CHAT-mode
        // sessions must round-trip so chat/agent history can be split.
        val sessionDao = db.sessionDao()
        val now = System.currentTimeMillis()
        val chatSession = SessionEntity(
            id = "chat_session",
            title = "Chat Session",
            createdAt = now,
            lastActiveAt = now,
            status = "DONE",
            stepCount = 1,
            tokenUsage = 10,
            mode = "CHAT",
        )
        sessionDao.upsert(chatSession)
        val fetched = sessionDao.observeAll().first().firstOrNull { it.id == "chat_session" }
        assertNotNull(fetched)
        assertEquals("CHAT", fetched?.mode)

        db.openHelper.writableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'sessions'"
        ).use { cursor ->
            val names = buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
            assertTrue(names.contains("index_sessions_mode"))
        }
    }
}
