package com.manticlaw.app.data.session

import android.util.Log
import com.manticlaw.app.data.local.ChatMessageDao
import com.manticlaw.app.data.local.ChatMessageEntity
import com.manticlaw.app.data.local.SessionDao
import com.manticlaw.app.data.local.SessionEntity
import com.manticlaw.app.data.model.ChatMessage
import com.manticlaw.app.data.model.Session
import com.manticlaw.app.data.model.SessionMode
import com.manticlaw.app.data.model.SessionStatus
import com.manticlaw.app.data.model.ToolCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

interface SessionRepository {
    val sessions: StateFlow<List<Session>>

    /** Suspend DB-backed lookup. Use this from coroutine contexts (AgentLoop, workers). */
    suspend fun getById(id: String): Session?

    /** Best-effort snapshot read from the in-memory StateFlow. Use only when
     *  a suspend call is impossible (e.g. from a Composable event handler). */
    fun getByIdSnapshot(id: String): Session?

    /**
     * Create a session. [deterministicId] makes the create idempotent: when a
     * session with that id already exists it is returned as-is. Callers that
     * derive the id from a retry-stable key (e.g. ScheduledTaskWorker uses the
     * WorkRequest id) rely on this so a WorkManager retry of the same request
     * reuses the session instead of leaking a duplicate per attempt.
     *
     * [mode] stamps the session as a pure chat ([SessionMode.CHAT]) or a
     * device-agent run ([SessionMode.AGENT]) so history can be split.
     */
    fun create(title: String, deterministicId: String? = null, mode: SessionMode = SessionMode.AGENT): Session
    suspend fun appendMessage(id: String, message: ChatMessage)
    fun setStatus(id: String, status: SessionStatus)

    /** Register a session as genuinely running in THIS process. Called by
     *  AgentLoop.start right after the RUNNING status write, so the stale-
     *  RUNNING reconciliation on the first Room emission doesn't clobber a
     *  live run. */
    fun noteStarted(id: String)
    fun incSteps(id: String, by: Int = 1)
    fun addTokens(id: String, n: Long)
    fun updateSessionStats(id: String, stepDelta: Int, tokenDelta: Long)

    /** Update the session title. Used by AgentLoop to set the title from the
     *  first user prompt, so the Sessions list shows meaningful titles instead
     *  of "New session" for every chat. */
    fun setTitle(id: String, title: String)
    fun stop(id: String)
    fun delete(id: String)
    fun deleteMessage(sessionId: String, messageId: String)
    fun clearAll()
    fun purgeOldSessions(days: Int)

    /**
     * Fork a session from a specific message index. Creates a new session with
     * all messages up to (but not including) the specified index. Useful for
     * branching conversations or creating alternative paths.
     *
     * @param sourceId The ID of the session to fork from
     * @param fromMessageIndex The message index to fork at (exclusive - messages before this index are copied)
     * @param newTitle Optional title for the new session (defaults to source title + " (fork)")
     * @return The newly created Session
     */
    fun fork(sourceId: String, fromMessageIndex: Int, newTitle: String? = null): Session
}

@Singleton
class SessionRepositoryImpl @Inject constructor(
    private val sessionDao: SessionDao,
    private val chatMessageDao: ChatMessageDao,
    private val json: Json,
) : SessionRepository {

    companion object {
        private const val TAG = "SessionRepository"
    }

    // Held separately so close() can cancel the collector scope. Previously the
    // scope was created with an anonymous SupervisorJob and never cancelled, so
    // the init collector ran forever (leaking across instrumented tests).
    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + Dispatchers.Default)
    private val msgSerializer = ListSerializer(ChatMessage.serializer())
    private val toolCallSerializer = ListSerializer(ToolCall.serializer())
    private val thoughtsSerializer = ListSerializer(String.serializer())

    /**
     * Per-session mutex map — serializes appendMessage calls so two rapid
     * appends don't race on read-modify-write and silently drop messages.
     */
    private val sessionMutexes = ConcurrentHashMap<String, Mutex>()
    private fun mutexFor(id: String): Mutex =
        sessionMutexes.computeIfAbsent(id) { Mutex() }

    /**
     * Tombstoned session IDs — [delete] marks an id here so an in-flight
     * [appendMessage] for that id bails out instead of re-inserting the session
     * (appendMessage upserts from memory when the DB row is missing, which used
     * to resurrect deleted sessions).
     */
    private val tombstones = ConcurrentHashMap.newKeySet<String>()

    /**
     * Session IDs whose run is genuinely executing in THIS process (registered
     * via [noteStarted] from AgentLoop.start). On the FIRST Room emission the
     * collector reconciles any session still marked RUNNING that is not in
     * this set — those were left RUNNING by a process that died mid-run, and
     * would otherwise be permanently stuck in RUNNING (the UI shows a running
     * status bar that can never finish, and a re-send is misrouted).
     */
    private val startedThisProcess = ConcurrentHashMap.newKeySet<String>()
    private var reconciledOnce = false

    // Private mutable StateFlow that we own and can update immediately (create/delete).
    // Room's observeAll() also feeds into it, but for operations like create() we
    // pre-populate it synchronously so getByIdSnapshot() works right after create().
    private val _sessions = MutableStateFlow<List<Session>>(emptyList())

    // Bridge Room's Flow to StateFlow for backward compat with existing ViewModels.
    override val sessions: StateFlow<List<Session>> get() = _sessions

    init {
        scope.launch {
            // Single SQL join via Room @Relation (SessionWithMessages) instead of an
            // N+1 per-session chatMessageDao.getBySession() that re-ran for every
            // session on every sessions-table change.
            sessionDao.observeSessionsWithMessages().collect { rows ->
                var dbSessions = rows.map { row ->
                    row.session.toDomain().copy(messages = row.messages.map { it.toDomain() })
                }
                // PROCESS-DEATH RECONCILIATION: on the first emission only,
                // demote any RUNNING session that was not started in this
                // process to IDLE — it was left mid-run by a dead process and
                // would otherwise be stuck RUNNING forever. Persisted so the
                // next emission doesn't resurrect the stale status.
                if (!reconciledOnce) {
                    reconciledOnce = true
                    val staleIds = dbSessions
                        .filter { it.status == SessionStatus.RUNNING && it.id !in startedThisProcess }
                        .map { it.id }
                    if (staleIds.isNotEmpty()) {
                        Log.w(TAG, "Reconciling ${staleIds.size} session(s) left RUNNING by a dead process: $staleIds")
                        dbSessions = dbSessions.map { s ->
                            if (s.id in staleIds) s.copy(status = SessionStatus.IDLE) else s
                        }
                        val now = System.currentTimeMillis()
                        staleIds.forEach { id ->
                            scope.launch {
                                runCatching { sessionDao.updateStatus(id, SessionStatus.IDLE.name, now) }
                                    .onFailure {
                                        Log.e(
                                            TAG,
                                            "Failed to persist RUNNING→IDLE reconciliation for $id: ${it.message}"
                                        )
                                    }
                            }
                        }
                    }
                }
                // D-H1: preserve memory-only sessions (those whose DB row hasn't
                // been written yet — e.g. a freshly-created session whose upsert
                // is still in flight, or a tombstoned-but-not-yet-deleted session).
                // The previous implementation replaced the in-memory list 1-for-1
                // with dbSessions, dropping any session the DB didn't yet know
                // about — which made rapid create→append sequences look flappy in
                // the UI (session briefly disappeared between DB emissions).
                _sessions.update { currentList ->
                    val dbIds = dbSessions.map { it.id }.toSet()
                    // TOMBSTONE-FIX: a session being deleted stays out of the
                    // merged list even while its DB row is still present (the
                    // async delete hadn't committed when this emission fired) —
                    // previously the DB copy was merged back in and the deleted
                    // session resurrected in the UI. Also filter tombstoned ids
                    // out of memoryOnly for the same reason.
                    val memoryOnly = currentList.filter { it.id !in dbIds && it.id !in tombstones }
                    memoryOnly + dbSessions.filter { it.id !in tombstones }.map { dbSession ->
                        val currentSession = currentList.firstOrNull { it.id == dbSession.id }
                        if (currentSession != null) {
                            val combined = (currentSession.messages + dbSession.messages).distinctBy { m -> m.id }.sortedBy { it.timestamp }
                            val newer = currentSession.lastActiveAt >= dbSession.lastActiveAt
                            dbSession.copy(
                                status = if (newer) currentSession.status else dbSession.status,
                                stepCount = if (newer) maxOf(currentSession.stepCount, dbSession.stepCount) else dbSession.stepCount,
                                tokenUsage = if (newer) maxOf(currentSession.tokenUsage, dbSession.tokenUsage) else dbSession.tokenUsage,
                                lastActiveAt = maxOf(currentSession.lastActiveAt, dbSession.lastActiveAt),
                                messages = combined,
                            )
                        } else {
                            dbSession
                        }
                    }
                }
            }
        }
    }

    override suspend fun getById(id: String): Session? {
        val cached = getByIdSnapshot(id)
        if (cached != null && cached.messages.isNotEmpty()) return cached
        val entity = sessionDao.getById(id) ?: return null
        val msgs = chatMessageDao.getBySession(id).map { it.toDomain() }
        return entity.toDomain().copy(messages = msgs)
    }

    override fun getByIdSnapshot(id: String): Session? =
        _sessions.value.firstOrNull { it.id == id }

    override fun create(title: String, deterministicId: String?, mode: SessionMode): Session {
        if (deterministicId != null) {
            _sessions.value.firstOrNull { it.id == deterministicId }?.let { return it }
        }
        val now = System.currentTimeMillis()
        val session = Session(
            // Full UUID (122 bits of entropy). The previous UUID.take(8) yielded only
            // 32-bit IDs whose birthday bound (~65k entries) collided for long-term
            // users; combined with @Insert(onConflict = REPLACE) a collision silently
            // overwrote an existing session row.
            id = deterministicId ?: UUID.randomUUID().toString(),
            title = title.ifBlank { "Untitled session" },
            createdAt = now,
            lastActiveAt = now,
            status = SessionStatus.IDLE,
            stepCount = 0,
            tokenUsage = 0L,
            mode = mode,
            messages = emptyList(),
        )
        // Immediately add to the in-memory StateFlow so getByIdSnapshot() works right after.
        // Use the atomic `update` extension (CAS loop) instead of a non-atomic
        // read-then-write — under concurrent mutators for different session
        // IDs the non-atomic form silently clobbered the slower write, dropping
        // a session from the UI-visible state.
        _sessions.update { list -> list + session }
        scope.launch {
            // DURABILITY-FIX: serialize this row-insert with appendMessage's
            // per-session DB transaction and only insert-if-absent. Previously
            // a plain fire-and-forget upsert could land AFTER an
            // appendMessageTransaction had created the row with messages,
            // REPLACE it with an empty row, and silently drop the session's
            // messages from the DB (the in-memory StateFlow still showed them,
            // so the loss was invisible until restart).
            mutexFor(session.id).withLock {
                if (session.id !in tombstones && sessionDao.getById(session.id) == null) {
                    sessionDao.upsert(session.toEntity())
                }
            }
        }
        return session
    }

    /**
     * Append a message to session [id]. Serialized per-session via [mutexFor]
     * to prevent the read-modify-write race that previously dropped messages
     * when multiple appends landed in quick succession (e.g. assistant message
     * immediately followed by tool-call message in the same step).
     *
     * With the new schema, messages are stored in a separate chat_messages table.
     * The in-memory StateFlow is updated immediately for UI responsiveness,
     * while the database write is performed asynchronously.
     *
     * PERF-FIX (slow agent response): the DB write is now fire-and-forget
     * (dispatched to [scope] instead of awaited). The in-memory StateFlow
     * update is synchronous and atomic, so the running agent loop and the UI
     * see the new message immediately — they don't need to wait for Room.
     * Previously the agent loop blocked on every `appendMessage` call (3+ per
     * step: user / assistant / tool-result), each doing 1 read + 2 writes
     * under a per-session mutex. That added ~50-300ms of DB I/O to the
     * critical path before every LLM call. The DB is just durability — it
     * doesn't gate any decision the agent loop makes.
     *
     * RACE CONDITION DIAGNOSIS:
     * - In-memory update is synchronous and atomic (_sessions.update uses CAS loop)
     * - DB write is asynchronous; if the app crashes between UI update and DB
     *   write, the message is lost on restart (acceptable trade-off for the
     *   latency improvement on the hot path).
     * - Per-session mutex still serializes the DB writes so they commit in the
     *   order appendMessage was called — important for chat history ordering.
     */
    override suspend fun appendMessage(id: String, message: ChatMessage) {
        Log.d(
            TAG,
            "appendMessage START: sessionId=$id, messageId=${message.id}, role=${message.role}, timestamp=${message.timestamp}"
        )

        // Skip appends to a session that is being deleted — otherwise the
        // upsert-from-memory path below would resurrect the tombstoned session.
        if (id in tombstones) {
            Log.d(TAG, "appendMessage SKIPPED: session $id is tombstoned (being deleted)")
            return
        }

        // Step 1: Update in-memory StateFlow (synchronous, atomic) — this is
        // the ONLY step that gates the caller. Everything below is fire-and-
        // forget so the agent loop can proceed immediately.
        _sessions.update { list ->
            val session = list.firstOrNull { it.id == id }
            if (session == null) {
                Log.w(TAG, "appendMessage WARNING: session $id not found in memory!")
                list
            } else {
                val updated = session.copy(
                    messages = session.messages + message,
                    lastActiveAt = System.currentTimeMillis()
                )
                Log.d(TAG, "appendMessage UI UPDATED: sessionId=$id, messageCount=${updated.messages.size}")
                list.map { if (it.id == id) updated else it }
            }
        }

        // Step 2: Persist message write to Room DB — fire-and-forget, matching
        // the PERF-FIX contract above: the in-memory StateFlow update is the
        // only step that gates the caller, so the agent loop never blocks on
        // Room I/O (3+ appends per step). The per-session mutex still
        // serializes the DB writes (kotlinx Mutex is FIFO) so they commit in
        // call order, and the tombstone check prevents resurrecting deleted
        // sessions. A crash between the UI update and the DB commit loses the
        // message — the documented, accepted trade-off for the latency win.
        scope.launch {
            runCatching {
                mutexFor(id).withLock {
                    if (id in tombstones) return@withLock
                    val memSession = if (sessionDao.getById(id) == null) getByIdSnapshot(id)?.toEntity() else null
                    val chatMessageEntity = message.toEntity(id)
                    sessionDao.appendMessageTransaction(
                        memSession,
                        chatMessageEntity,
                        System.currentTimeMillis(),
                        chatMessageDao
                    )
                    Log.d(TAG, "appendMessage DB WRITE COMPLETED: sessionId=$id, messageId=${message.id}")
                }
            }.onFailure { e ->
                Log.e(TAG, "appendMessage DB WRITE FAILED: sessionId=$id, messageId=${message.id}", e)
            }
        }
    }

    override fun setStatus(id: String, status: SessionStatus) {
        // D-L4: skip mutators for tombstoned sessions so a stale call from a
        // cancelled agent loop doesn't resurrect a session the user deleted.
        if (id in tombstones) return
        _sessions.update { list ->
            list.map { s ->
                if (s.id == id) s.copy(status = status, lastActiveAt = System.currentTimeMillis()) else s
            }
        }
        scope.launch {
            runCatching {
                sessionDao.updateStatus(id, status.name, System.currentTimeMillis())
            }.onFailure { Log.e(TAG, "Failed to update status for $id in DB: ${it.message}") }
        }
    }

    override fun incSteps(id: String, by: Int) {
        if (id in tombstones) return // D-L4
        _sessions.update { list ->
            list.map { s ->
                if (s.id == id) s.copy(stepCount = s.stepCount + by) else s
            }
        }
        scope.launch {
            runCatching { sessionDao.incSteps(id, by) }
                .onFailure { Log.e(TAG, "Failed to incSteps for $id in DB: ${it.message}") }
        }
    }

    override fun addTokens(id: String, n: Long) {
        if (id in tombstones) return // D-L4
        _sessions.update { list ->
            list.map { s ->
                if (s.id == id) s.copy(tokenUsage = s.tokenUsage + n) else s
            }
        }
        scope.launch {
            runCatching { sessionDao.addTokens(id, n) }
                .onFailure { Log.e(TAG, "Failed to addTokens for $id in DB: ${it.message}") }
        }
    }

    override fun updateSessionStats(id: String, stepDelta: Int, tokenDelta: Long) {
        if (id in tombstones) return // D-L4
        // Update in-memory StateFlow atomically
        _sessions.update { list ->
            list.map { s ->
                if (s.id == id) {
                    s.copy(
                        stepCount = s.stepCount + stepDelta,
                        tokenUsage = s.tokenUsage + tokenDelta,
                        lastActiveAt = System.currentTimeMillis()
                    )
                } else {
                    s
                }
            }
        }
        // Single batched DB write instead of 3 separate queries
        scope.launch {
            runCatching {
                sessionDao.updateSessionStats(id, stepDelta, tokenDelta, System.currentTimeMillis())
            }.onFailure { Log.e(TAG, "Failed to updateSessionStats for $id in DB: ${it.message}") }
        }
    }

    /**
     * Update the session title. Called by [AgentLoop.start] to set the title
     * from the first user prompt (truncated to 60 chars), so the Sessions list
     * shows meaningful titles like "Open Reddit and search budget..." instead
     * of "New session" for every chat.
     *
     * CHAT-9 FIX: previously there was no setTitle — every session created by
     * ChatViewModel.newSession() kept the "New session" placeholder title
     * forever, making the Sessions list unusable for finding past conversations.
     */
    override fun setTitle(id: String, title: String) {
        if (id in tombstones) return // D-L4
        val truncated = title.trim().take(80).ifBlank { "Untitled session" }
        _sessions.update { list ->
            list.map { s ->
                if (s.id == id) s.copy(title = truncated, lastActiveAt = System.currentTimeMillis()) else s
            }
        }
        scope.launch {
            runCatching { sessionDao.updateTitle(id, truncated, System.currentTimeMillis()) }
                .onFailure { Log.e(TAG, "Failed to updateTitle for $id in DB: ${it.message}") }
        }
    }

    override fun stop(id: String) = setStatus(id, SessionStatus.STOPPED)

    override fun noteStarted(id: String) {
        startedThisProcess.add(id)
    }

    override fun delete(id: String) {
        // Tombstone first so an in-flight appendMessage for this id skips its
        // write (and its upsert-from-memory path) instead of resurrecting the
        // session we're about to delete.
        tombstones.add(id)
        _sessions.update { list -> list.filter { it.id != id } }
        scope.launch {
            // Hold the per-session mutex across the DB delete so a concurrent
            // appendMessage can't slip in between the in-memory and DB deletes.
            // D-M1: keep `sessionMutexes.remove(id)` INSIDE the withLock block —
            // previously it ran outside the lock, so a concurrent appendMessage
            // that had already grabbed the (now-removed) mutex from a NEW
            // computeIfAbsent could still write after delete() returned,
            // resurrecting the session. Holding the remove inside the lock
            // guarantees no other coroutine can acquire a fresh mutex for this
            // id while we're still tearing it down.
            mutexFor(id).withLock {
                // DELETION-SAFETY: the DB delete is wrapped so a Room failure
                // can't crash the collector scope's coroutine — and the
                // tombstone removal moves to a finally so a failed delete
                // doesn't leak the tombstone forever (previously the tombstone
                // was removed only after the unguarded DB calls succeeded,
                // which also resurrected the session on the next emission).
                try {
                    sessionDao.delete(id)
                    chatMessageDao.deleteBySession(id)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to delete session $id from DB: ${e.message}", e)
                }
                sessionMutexes.remove(id)
            }
            // CHAT-FLOW FIX (Bug 12): remove the tombstone now that the DB
            // delete has completed. Without this, the tombstones set grew
            // unboundedly across many session deletions (one UUID string per
            // delete, never freed) — a slow memory leak over the app's
            // lifetime. By the time we reach here, any in-flight appendMessage
            // has either observed the tombstone (and skipped) or completed
            // before our `_sessions.update` filter ran — both safe.
            tombstones.remove(id)
        }
    }

    override fun deleteMessage(sessionId: String, messageId: String) {
        if (sessionId in tombstones) return
        _sessions.update { list ->
            list.map { s ->
                if (s.id == sessionId) s.copy(messages = s.messages.filter { it.id != messageId }) else s
            }
        }
        scope.launch {
            runCatching { chatMessageDao.delete(messageId) }
                .onFailure { Log.e(TAG, "Failed to delete chat message $messageId: ${it.message}") }
        }
    }

    override fun clearAll() {
        // D-H6: do NOT clear `sessionMutexes` here. Clearing the map would
        // break mutual exclusion for an in-flight appendMessage (it would grab
        // a fresh mutex from computeIfAbsent and race with clearAll's delete).
        // The map entries are tiny (one Mutex each) and are naturally GC'd
        // once their owning session is gone and no coroutine references them.
        tombstones.clear()
        _sessions.update { emptyList() }
        scope.launch {
            sessionDao.clearAll()
            chatMessageDao.clearAll()
        }
    }

    /**
     * BRANCHING: fork a new session from [sourceId] at the given message boundary.
     *
     * Creates a new session with:
     *   - `parentSessionId = sourceId` (tracks lineage for UI + learning engine)
     *   - Messages copied from source up to (but not including) [fromMessageIndex]
     *   - Title defaults to "<source title> (fork)" if [newTitle] is null/blank
     *
     * The source session is read from the in-memory StateFlow (fast path) with
     * a DB fallback via [getById] for cold sessions. If the source doesn't exist,
     * falls back to creating an empty session with the parent reference set.
     *
     * Thread-safety: uses the same atomic _sessions.update + fire-and-forget DB
     * write pattern as [create], so the UI sees the fork immediately while the
     * DB write happens asynchronously.
     */
    override fun fork(sourceId: String, fromMessageIndex: Int, newTitle: String?): Session {
        val source = getByIdSnapshot(sourceId)
        // If source isn't in memory we can't synchronously return a Session
        // (fork() isn't suspend). In practice fork() is only called from the UI
        // on sessions the user can see, which are always in the StateFlow.
        // Fall back to an empty fork with the parent reference set so the
        // learning engine still sees the lineage link.
        val sourceMessages = source?.messages.orEmpty()
        val clampedIndex = fromMessageIndex.coerceIn(0, sourceMessages.size)
        val copiedMessages = sourceMessages.take(clampedIndex).map { msg ->
            msg.copy(id = java.util.UUID.randomUUID().toString())
        }

        val now = System.currentTimeMillis()
        val forkedSession = Session(
            id = java.util.UUID.randomUUID().toString(),
            title = newTitle?.takeIf { it.isNotBlank() }
                ?: "${source?.title ?: "Session"} (fork)",
            createdAt = now,
            lastActiveAt = now,
            status = SessionStatus.IDLE,
            stepCount = 0,
            tokenUsage = 0L,
            parentSessionId = sourceId,
            // MODE SPLIT: a fork keeps its parent's mode so branching a chat
            // doesn't leak into the agent history and vice versa.
            mode = source?.mode ?: SessionMode.AGENT,
            messages = copiedMessages,
        )

        // Synchronous in-memory update so the UI shows the fork immediately.
        _sessions.update { list -> list + forkedSession }

        // Fire-and-forget DB write: session row + bulk-insert copied messages.
        scope.launch {
            runCatching {
                sessionDao.upsert(forkedSession.toEntity())
                if (copiedMessages.isNotEmpty()) {
                    chatMessageDao.insertAll(
                        copiedMessages.map { it.toEntity(forkedSession.id) }
                    )
                }
            }.onFailure { Log.e(TAG, "Failed to persist forked session ${forkedSession.id} to DB: ${it.message}") }
        }
        return forkedSession
    }

    /**
     * Delete sessions whose last activity is older than [days]. Queries the
     * DB directly — the in-memory StateFlow is empty on a cold start before
     * the Room collector's first emission, which silently made this a no-op
     * whenever the purge ran shortly after process start.
     */
    override fun purgeOldSessions(days: Int) {
        val cutoffMs = System.currentTimeMillis() - (days.toLong() * 24L * 60L * 60L * 1000L)
        scope.launch(Dispatchers.IO) {
            val oldIds = runCatching { sessionDao.getIdsOlderThan(cutoffMs) }
                .onFailure { Log.w(TAG, "purgeOldSessions query failed: ${it.message}") }
                .getOrDefault(emptyList())
            oldIds.forEach { id -> delete(id) }
            if (oldIds.isNotEmpty()) {
                Log.i(TAG, "Purged ${oldIds.size} sessions older than $days days")
            }
        }
    }

    fun close() {
        scope.cancel()
    }

    private fun deserializeMessages(s: String): List<ChatMessage> =
        if (s.isBlank()) {
            emptyList()
        } else {
            runCatching { json.decodeFromString(msgSerializer, s) }.getOrDefault(emptyList())
        }

    private fun serializeToolCalls(calls: List<ToolCall>): String? =
        if (calls.isEmpty()) null else json.encodeToString(toolCallSerializer, calls)

    private fun deserializeToolCalls(s: String?): List<ToolCall> =
        if (s.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching { json.decodeFromString(toolCallSerializer, s) }.getOrDefault(emptyList())
        }

    private fun serializeThoughts(thoughts: List<String>): String? =
        if (thoughts.isEmpty()) null else json.encodeToString(thoughtsSerializer, thoughts)

    private fun deserializeThoughts(s: String?): List<String> =
        if (s.isNullOrBlank()) {
            emptyList()
        } else {
            runCatching { json.decodeFromString(thoughtsSerializer, s) }.getOrDefault(emptyList())
        }

    private fun SessionEntity.toDomain(): Session = Session(
        id = id,
        title = title,
        createdAt = createdAt,
        lastActiveAt = lastActiveAt,
        status = runCatching { SessionStatus.valueOf(status) }.getOrDefault(SessionStatus.IDLE),
        stepCount = stepCount,
        tokenUsage = tokenUsage,
        parentSessionId = parentSessionId,
        mode = runCatching { SessionMode.valueOf(mode) }.getOrDefault(SessionMode.AGENT),
        messages = deserializeMessages(messagesJson.orEmpty()),
    )

    private fun Session.toEntity(): SessionEntity = SessionEntity(
        id = id,
        title = title,
        createdAt = createdAt,
        lastActiveAt = lastActiveAt,
        status = status.name,
        stepCount = stepCount,
        tokenUsage = tokenUsage,
        messagesJson = null, // No longer storing messages in session entity
        parentSessionId = parentSessionId,
        mode = mode.name,
    )

    private fun ChatMessage.toEntity(sessionId: String): ChatMessageEntity = ChatMessageEntity(
        id = id,
        sessionId = sessionId,
        role = role.name,
        content = content,
        timestamp = timestamp,
        toolCallId = toolCalls.firstOrNull()?.id,
        // Persist the full tool-call history and thoughts so they survive a DB
        // round-trip. Previously only toolCalls.firstOrNull()?.id + content were
        // stored, silently dropping tool args/results/ok/duration and thoughts on
        // every restart — which broke the agent's self-learning loop.
        toolCallsJson = serializeToolCalls(toolCalls),
        thoughtsJson = serializeThoughts(thoughts),
    )

    private fun ChatMessageEntity.toDomain(): ChatMessage = ChatMessage(
        id = id,
        role = runCatching { ChatMessage.Role.valueOf(role) }.getOrDefault(ChatMessage.Role.SYSTEM),
        content = content,
        timestamp = timestamp,
        toolCalls = deserializeToolCalls(toolCallsJson),
        thoughts = deserializeThoughts(thoughtsJson),
        toolCallId = toolCallId,
    )
}
