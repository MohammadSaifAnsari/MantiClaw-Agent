package com.manticlaw.app.ui.chat

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manticlaw.app.BuildConfig
import com.manticlaw.app.agent.AgentLoop
import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.data.model.ChatMessage
import com.manticlaw.app.data.model.Session
import com.manticlaw.app.data.model.SessionStatus
import com.manticlaw.app.data.prefs.ModelConfig
import com.manticlaw.app.data.prefs.SettingsRepository
import com.manticlaw.app.data.prefs.UiPrefs
import com.manticlaw.app.data.session.SessionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class ChatViewModel @Inject constructor(
    private val sessions: SessionRepository,
    private val agent: AgentLoop,
    private val settings: SettingsRepository,
    private val ttsManager: com.manticlaw.app.voice.TextToSpeechManager,
    private val audioRecorder: com.manticlaw.app.voice.AudioRecorder,
    private val sttClient: com.manticlaw.app.voice.SttClient,
    private val json: kotlinx.serialization.json.Json,
    private val piiMasker: com.manticlaw.app.logging.PiiMasker,
    private val swarmEngine: com.manticlaw.app.agent.swarm.AgentSwarmEngine,
    val networkMonitor: com.manticlaw.app.core.NetworkMonitor,
) : ViewModel() {

    val isOnline: StateFlow<Boolean> = networkMonitor.isOnline

    init {
        viewModelScope.launch {
            audioRecorder.autoStopEvents.collect { file ->
                _isRecording.value = false
                val text = runCatching { sttClient.transcribe(file) }.getOrNull().orEmpty()
                if (text.isNotBlank()) {
                    send(text)
                }
                runCatching { file.delete() }
            }
        }
    }

    fun runSwarmResearch(goal: String, onSuccess: (() -> Unit)? = null) {
        if (goal.isBlank()) return
        viewModelScope.launch {
            com.manticlaw.app.core.runCatchingCancellable {
                val tasks = listOf(
                    com.manticlaw.app.agent.swarm.SwarmTask(
                        "t1",
                        com.manticlaw.app.agent.swarm.SwarmRole.RESEARCHER,
                        "Gather background data and constraints for: $goal"
                    ),
                    com.manticlaw.app.agent.swarm.SwarmTask(
                        "t2",
                        com.manticlaw.app.agent.swarm.SwarmRole.EXECUTOR,
                        "Execute primary action plan for: $goal"
                    ),
                    com.manticlaw.app.agent.swarm.SwarmTask(
                        "t3",
                        com.manticlaw.app.agent.swarm.SwarmRole.VERIFIER,
                        "Verify execution accuracy and safety for: $goal"
                    )
                )
                val results = swarmEngine.executeSwarm(goal, tasks)
                Log.i("ChatViewModel", "Swarm research completed with ${results.size} role outputs")
                onSuccess?.invoke()
            }.onFailure { e ->
                Log.e("ChatViewModel", "Swarm research failed: ${e.message}", e)
            }
        }
    }

    val uiPrefs: StateFlow<UiPrefs> = settings.uiPrefs.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        UiPrefs()
    )

    val modelConfig: StateFlow<ModelConfig> = settings.modelConfig.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        ModelConfig()
    )

    private val _activeId = MutableStateFlow<String?>(null)
    val activeId: StateFlow<String?> = _activeId.asStateFlow()

    val activeSession: StateFlow<Session?> = combine(_activeId, sessions.sessions) { id, list ->
        list.firstOrNull { it.id == id }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _events = MutableStateFlow<List<AgentLoop.Event>>(emptyList())
    val events: StateFlow<List<AgentLoop.Event>> = _events.asStateFlow()

    private val _attachedImageUri = MutableStateFlow<android.net.Uri?>(null)
    val attachedImageUri: StateFlow<android.net.Uri?> = _attachedImageUri.asStateFlow()

    fun setAttachedImageUri(uri: android.net.Uri?) {
        _attachedImageUri.value = uri
    }

    /**
     * Per-session token usage counter for the cost dashboard. Tracks cumulative
     * tokens across all steps in the active session. Updated when
     * [AgentLoop.Event.StepFinished] events arrive (which carry [LlmUsage]).
     */
    private val _sessionTokens = MutableStateFlow(0L)
    val sessionTokens: StateFlow<Long> = _sessionTokens.asStateFlow()

    private val _isPureChatMode = MutableStateFlow(false)
    val isPureChatMode: StateFlow<Boolean> = _isPureChatMode.asStateFlow()

    /**
     * The [SessionMode] matching the current mode switch state. Every session
     * created while the switch is in CHAT position is stamped CHAT so chat and
     * agent history stay separate (see [setPureChatMode]).
     */
    private fun currentSessionMode(): com.manticlaw.app.data.model.SessionMode =
        if (_isPureChatMode.value) {
            com.manticlaw.app.data.model.SessionMode.CHAT
        } else {
            com.manticlaw.app.data.model.SessionMode.AGENT
        }

    fun togglePureChatMode() {
        setPureChatMode(!_isPureChatMode.value)
    }

    /**
     * MODE SPLIT: switching modes starts a FRESH session of the target mode.
     * A chat turn must not continue an agent session (it carries none of the
     * agentic task context) and vice versa — each mode gets its own history.
     * Only acts when the mode actually changes, so recompositions that call
     * this with the same value don't spawn empty sessions.
     */
    fun setPureChatMode(enabled: Boolean) {
        if (_isPureChatMode.value == enabled) return
        _isPureChatMode.value = enabled
        Log.i(TAG, "Set Pure Chat Mode: ${_isPureChatMode.value}")
        val s = sessions.create(
            if (enabled) "New chat" else "New session",
            mode = currentSessionMode()
        )
        _activeId.value = s.id
        // Mode switch starts a fresh session — same session-scoped state reset
        // as newSession(): an image attached for the previous mode's compose
        // box must not leak into the new conversation.
        _attachedImageUri.value = null
        _sessionTokens.value = 0L
        clearEvents()
        Log.i(TAG, "Mode switch started new ${currentSessionMode().name} session: ${s.id}")
    }

    suspend fun exportSessionToMarkdown(context: android.content.Context): String? = withContext(Dispatchers.IO) {
        val s = activeSession.value ?: return@withContext null
        val fullSession = sessions.getById(s.id) ?: s
        val msgList = uiMessages.value.ifEmpty { fullSession.messages }
        if (msgList.isEmpty()) return@withContext null
        return@withContext try {
            val exportsDir = java.io.File(context.cacheDir, "shared").apply { mkdirs() }
            val cleanTitle = s.title.replace(Regex("[^a-zA-Z0-9_]"), "_").take(30).ifBlank { "chat_export" }
            val file = java.io.File(exportsDir, "${cleanTitle}_${System.currentTimeMillis()}.md")
            val df = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())

            val sb = StringBuilder()
            sb.appendLine("# ${s.title}")
            sb.appendLine("**Session ID:** `${s.id}`")
            sb.appendLine("**Date:** ${df.format(java.util.Date(s.createdAt))}")
            sb.appendLine("**Status:** ${s.status.name}")
            sb.appendLine()
            sb.appendLine("---")
            sb.appendLine()

            msgList.forEach { m ->
                val roleName = when (m.role) {
                    ChatMessage.Role.USER -> "User"
                    ChatMessage.Role.ASSISTANT -> "Assistant"
                    ChatMessage.Role.SYSTEM -> "System"
                    ChatMessage.Role.TOOL -> "Tool Action"
                }
                sb.appendLine("### $roleName (${df.format(java.util.Date(m.timestamp))})")
                sb.appendLine(m.content)
                sb.appendLine()
            }
            file.writeText(sb.toString())

            // Share via Android Intent
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT, "Chat Export - ${s.title}")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(
                android.content.Intent.createChooser(shareIntent, "Export Chat").apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )

            file.name
        } catch (e: Exception) {
            Log.e(TAG, "Failed to export session to markdown: ${e.message}", e)
            null
        }
    }

    /**
     * Retry the last user message. Used by the "Retry" button on failed sessions.
     * Finds the last USER message in the active session and re-sends it.
     */
    fun retryLastMessage() {
        val session = activeSession.value ?: return
        val lastUserMsg = session.messages.lastOrNull { it.role == ChatMessage.Role.USER }
        if (lastUserMsg != null) {
            Log.i(TAG, "Retrying last user message: ${piiMasker.maskAndTruncate(lastUserMsg.content, 50)}")
            send(lastUserMsg.content)
        }
    }

    // ---- Voice input (microphone button in Composer) ----

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    // Serializes recorder start/stop (both are async + off-main now) so a
    // quick press-and-release can't race: stop() waits for start() instead
    // of no-op'ing while the mic keeps recording.
    private val recorderMutex = Mutex()

    /**
     * Start recording audio for voice-to-text input. When [stopRecording] is
     * called, the audio is transcribed via [SttClient] and the resulting text
     * is emitted via [_transcribedText] for the Composer to display.
     */
    fun startRecording() {
        if (_isRecording.value) return
        viewModelScope.launch {
            recorderMutex.withLock {
                if (_isRecording.value) return@withLock
                // MediaRecorder.start() touches mic hardware and must not run
                // on Main (see the H-18 note in OverlayService).
                val file = withContext(Dispatchers.IO) { audioRecorder.start() }
                if (file == null) {
                    Log.w(TAG, "Failed to start recording — permission denied or mic busy")
                    return@withLock
                }
                _isRecording.value = true
                Log.i(TAG, "Started voice recording: ${file.absolutePath}")
            }
        }
    }

    private val _transcribedText = MutableStateFlow<String?>(null)
    val transcribedText: StateFlow<String?> = _transcribedText.asStateFlow()

    /**
     * Stop recording and transcribe the audio. The transcribed text is emitted
     * via [transcribedText] so the Composer can insert it into the text field.
     */
    fun stopRecording() {
        if (!_isRecording.value) return
        viewModelScope.launch {
            val file = recorderMutex.withLock {
                if (!_isRecording.value) return@withLock null
                _isRecording.value = false
                // MediaRecorder.stop() finalizes the encoder and writes the
                // output file — same main-thread rule as start().
                withContext(Dispatchers.IO) { audioRecorder.stop() }
            } ?: run {
                Log.w(TAG, "Recording produced no file")
                return@launch
            }
            Log.i(TAG, "Stopped recording, transcribing: ${file.absolutePath}")
            try {
                val text = runCatchingCancellable { sttClient.transcribe(file) }.getOrNull()
                if (text.isNullOrBlank()) {
                    Log.w(TAG, "Transcription returned empty")
                    _transcribedText.value = ""
                } else {
                    Log.i(TAG, "Transcribed: ${piiMasker.maskAndTruncate(text, 50)}")
                    _transcribedText.value = text
                }
            } finally {
                // Clean up the temp audio file even if cancelled
                runCatching { file.delete() }
            }
        }
    }

    /** Clear the transcribed text (called after the Composer consumes it). */
    fun clearTranscribedText() {
        _transcribedText.value = null
    }

    /**
     * Export the active session as a JSON string. Includes all messages,
     * tool calls, thoughts, and metadata. Returns null if no active session.
     */
    fun exportSession(): String? {
        val session = activeSession.value ?: return null
        return runCatching {
            val export = kotlinx.serialization.json.buildJsonObject {
                put("sessionId", kotlinx.serialization.json.JsonPrimitive(session.id))
                put("title", kotlinx.serialization.json.JsonPrimitive(session.title))
                put("createdAt", kotlinx.serialization.json.JsonPrimitive(session.createdAt))
                put("status", kotlinx.serialization.json.JsonPrimitive(session.status.name))
                put("stepCount", kotlinx.serialization.json.JsonPrimitive(session.stepCount))
                put("tokenUsage", kotlinx.serialization.json.JsonPrimitive(session.tokenUsage))
                put(
                    "messages",
                    kotlinx.serialization.json.JsonArray(
                        session.messages.map { msg ->
                            kotlinx.serialization.json.buildJsonObject {
                                put("id", kotlinx.serialization.json.JsonPrimitive(msg.id))
                                put("role", kotlinx.serialization.json.JsonPrimitive(msg.role.name))
                                put("content", kotlinx.serialization.json.JsonPrimitive(msg.content))
                                put("timestamp", kotlinx.serialization.json.JsonPrimitive(msg.timestamp))
                                if (msg.toolCalls.isNotEmpty()) {
                                    put(
                                        "toolCalls",
                                        kotlinx.serialization.json.JsonArray(
                                            msg.toolCalls.map { tc ->
                                                kotlinx.serialization.json.buildJsonObject {
                                                    put("id", kotlinx.serialization.json.JsonPrimitive(tc.id))
                                                    put("name", kotlinx.serialization.json.JsonPrimitive(tc.name))
                                                    put("args", kotlinx.serialization.json.JsonPrimitive(tc.args))
                                                    put(
                                                        "result",
                                                        kotlinx.serialization.json.JsonPrimitive(tc.result ?: "")
                                                    )
                                                    put("ok", kotlinx.serialization.json.JsonPrimitive(tc.ok))
                                                }
                                            }
                                        )
                                    )
                                }
                                if (msg.thoughts.isNotEmpty()) {
                                    put(
                                        "thoughts",
                                        kotlinx.serialization.json.JsonArray(
                                            msg.thoughts.map {
                                                kotlinx.serialization.json.JsonPrimitive(it)
                                            }
                                        )
                                    )
                                }
                            }
                        }
                    )
                )
            }
            json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), export)
        }.onFailure { e ->
            Log.e(TAG, "Failed to export session: ${e.message}", e)
        }.getOrNull()
    }

    /**
     * Bounded backing buffer for [events]. Appends are O(1) on an [ArrayDeque],
     * unlike the previous `(_events.value + e).takeLast(200)` which performed
     * two O(n) list copies on every agent event (dozens/sec during token
     * streaming), causing GC pressure and main-thread jank. Guarded by
     * [eventsLock]; the StateFlow is republished with an immutable snapshot
     * after each append (M-37).
     *
     * The buffer is now UI-side debug/audit state only (the UI itself no
     * longer derives messages from events — see [streamingThought]), so the
     * cap is small enough to keep republishes cheap during long turns.
     */
    private val eventsLock = Any()
    private val eventBuffer = ArrayDeque<AgentLoop.Event>(32)

    /**
     * The active session's settled message list (append-only). Previously this
     * was `combine(activeSession, events)`: every streaming Thought delta
     * rebuilt a fresh `List<ChatMessage>` and re-emitted it, causing the whole
     * LazyColumn to recompose per token (U-PERF chat-scroll jank). The live
     * streaming text is now surfaced separately via [streamingThought], so
     * per-token updates recompose only the single trailing streaming item.
     */
    val uiMessages: StateFlow<List<ChatMessage>> = activeSession
        .map { it?.messages ?: emptyList() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Live streaming text while the agent is generating. Non-null only while
     * the LAST event is a non-final Thought; any other event (ToolCall,
     * StepFinished, Completed, ...) finalizes the turn and the trailing
     * streaming item disappears — the settled message is already in
     * session.messages (appended by AgentLoop).
     */
    private val _streamingThought = MutableStateFlow<String?>(null)
    val streamingThought: StateFlow<String?> = _streamingThought.asStateFlow()

    /** Append [e] to the bounded [eventBuffer] and republish [events] (M-37). */
    private fun appendEvent(e: AgentLoop.Event) {
        val snapshot = synchronized(eventsLock) {
            eventBuffer.addLast(e)
            while (eventBuffer.size > 200) eventBuffer.removeFirst()
            eventBuffer.toList()
        }
        _events.value = snapshot
    }

    /** Clear both the backing buffer and the published [events] (M-37). */
    private fun clearEvents() {
        synchronized(eventsLock) { eventBuffer.clear() }
        _events.value = emptyList()
        _streamingThought.value = null
    }

    init {
        Log.d(TAG, "ChatViewModel initialized")
        // The app intentionally starts on a FRESH chat: no session recovery on
        // init, so a cold start (or process death) never reopens the previous
        // conversation — the user lands on the empty new-chat state instead.
        // Mid-session rotation is unaffected (the ViewModel survives config
        // changes); only truly fresh ViewModel instances skip recovery.
        //
        // Subscribe to agent events so the UI can show them live.
        // Filter by the active session so the event log only shows the current
        // session's steps, not a global mix.
        viewModelScope.launch {
            agent.events.collect { e ->
                // PERF-FIX (slow agent response): gate the per-event Log.d with
                // BuildConfig.DEBUG. During streaming, dozens of Thought events
                // fire per second — each previously triggered `e.toString()` on
                // a data class containing the FULL accumulated thought text,
                // effectively re-serializing the growing string every ~50ms.
                // That's GC pressure + Logcat I/O on the collector (main)
                // thread, competing with the UI for CPU. In release builds
                // (where Log.d is a no-op anyway) the toString() allocation
                // still happened before the call. BuildConfig.DEBUG short-
                // circuits the whole expression in release.
                if (BuildConfig.DEBUG) {
                    Log.d(TAG, "Received agent event for session ${e.sessionId}: ${e::class.simpleName}")
                }
                val activeId = _activeId.value
                // Only the ACTIVE session's events may touch the UI. The
                // `activeId == null` branch used to pass everything through —
                // after the fresh-chat-on-launch change, background runs
                // (scheduled tasks, swarm sub-agents) completed outside any
                // open conversation, triggering unsolicited TTS and polluting
                // the token counter. Now a null active id means "no UI session"
                // and foreign events are dropped.
                if (activeId != null && e.sessionId == activeId) {
                    appendEvent(e)

                    // U-PERF: keep the streaming thought in its own StateFlow
                    // instead of deriving it inside uiMessages (which used to
                    // rebuild the message list on every token). A non-final
                    // Thought keeps the trailing streaming item live; any other
                    // event clears it (the settled message is already in
                    // session.messages by then).
                    _streamingThought.value =
                        if (e is AgentLoop.Event.Thought && !e.isFinal) e.text else null

                    // CHAT-FLOW FIX (Bug 4): TTS strategy.
                    //
                    // PREVIOUSLY: TTS fired on EVERY Thought(isFinal=true),
                    // which fires once per step. For a 5-step device task, TTS
                    // spoke 5 times — once per intermediate "THOUGHT: I'll tap
                    // X / ACTION: tap(...)". Worse, the raw text including
                    // "THOUGHT:" and "ACTION:" scaffolding was passed verbatim
                    // to the TTS engine, so the user heard "T-H-O-U-G-H-T colon
                    // … A-C-T-I-O-N colon tap 100 200".
                    //
                    // NOW: TTS fires ONLY on Event.Completed (the terminal
                    // event of a conversational turn), and only the cleaned
                    // reply text is spoken. Intermediate step thoughts are
                    // silent (they're internal reasoning, not user-facing
                    // replies). For multi-step device tasks, the user hears
                    // only the final summary at the end.
                    if (e is AgentLoop.Event.Completed && uiPrefs.value.ttsEnabled) {
                        val cleaned = cleanThoughtForSpeech(e.finalText)
                        if (cleaned.isNotBlank()) {
                            Log.d(TAG, "Triggering TTS speak (Completed, cleaned): $cleaned")
                            ttsManager.speak(cleaned)
                        }
                    }
                    // Track cumulative token usage for the cost dashboard.
                    if (e is AgentLoop.Event.StepFinished) {
                        _sessionTokens.value = _sessionTokens.value + e.usage.totalTokens
                    }
                    // Reset the token counter when a new session starts.
                    if (e is AgentLoop.Event.StepStarted && e.step == 1 && e.sessionId == activeId) {
                        _sessionTokens.value = 0L
                    }
                }
            }
        }
        viewModelScope.launch {
            ttsManager.completionEvents.collect {
                // Hands-free loop: after a spoken reply, re-open the mic.
                // Routed through startRecording() so the shared mutex
                // serializes it with an in-flight user-initiated start/stop,
                // and so _isRecording reflects the open mic — previously it
                // didn't, meaning stopRecording()'s early-return guard could
                // never stop it and the mic stayed hot until the
                // max-duration auto-stop.
                if (uiPrefs.value.ttsEnabled && !audioRecorder.isRecording()) {
                    startRecording()
                }
            }
        }
    }

    /**
     * Strip the canonical "THOUGHT:" / "ACTION:" scaffolding from a thought
     * before passing it to TTS or display. The agent loop's internal format
     * (e.g. "THOUGHT: Sure, here's the answer.\nACTION: done") is meant for
     * parsing, not for the user's ears.
     *
     * CHAT-FLOW FIX (Bug 4): TTS previously spoke the raw scaffolding verbatim,
     * producing garbled audio like "T-H-O-U-G-H-T colon … A-C-T-I-O-N colon done".
     */
    private fun cleanThoughtForSpeech(raw: String): String {
        if (raw.isBlank()) return ""
        // TOOL-CALL-IN-REPLY FIX: never speak text-emitted function calls
        // (e.g. `{"name": "web_search_duckduckgo", "arguments": ...}`).
        val scrubbed = com.manticlaw.app.agent.MessageContentParser.scrubToolCallScaffolding(raw)
        val lines = scrubbed.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.startsWith("THOUGHT:", ignoreCase = true) }
            .filterNot { it.startsWith("ACTION:", ignoreCase = true) }
            .filterNot { it.startsWith("PLAN:", ignoreCase = true) }
            .filterNot { it.startsWith("OBSERVATION:", ignoreCase = true) }
            .filterNot { it.startsWith("[VISION", ignoreCase = true) }
            .toList()
        return lines.joinToString(" ").trim()
    }

    fun newSession(): String {
        Log.i(TAG, "Creating a new chat session")
        // MODE SPLIT: stamp the new session with the current switch mode so it
        // lands in the right history (chat vs agent).
        val s = sessions.create("New session", mode = currentSessionMode())
        _activeId.value = s.id
        // Session-scoped UI state must not bleed into the fresh session: an
        // attached image is consumed by the next send() and would otherwise
        // surprise-attach to a message in an unrelated conversation, and the
        // per-session token counter would double-count across sessions.
        _attachedImageUri.value = null
        _sessionTokens.value = 0L
        // Clear the event log so step/thought/tool-call entries from the
        // previously active session don't bleed into the fresh one.
        clearEvents()
        return s.id
    }

    fun open(id: String) {
        Log.i(TAG, "Opening session with ID: $id")
        // CHAT-FLOW FIX (Bug 11): set _activeId SYNCHRONOUSLY before the
        // coroutine hop. Previously _activeId was set inside viewModelScope.launch,
        // so if the user navigated to a session and typed+sends within the
        // same frame window, send() read the OLD _activeId.value and
        // dispatched the message to the previous session. The launch block
        // now only handles the not-found → null case + clearEvents().
        _activeId.value = id
        // Session-scoped UI state: clear the attached image (it belongs to the
        // previously composed message, not the opened history session) and
        // reset the per-session token counter synchronously so the dashboard
        // never shows the previous session's usage for the opened one.
        _attachedImageUri.value = null
        _sessionTokens.value = 0L
        viewModelScope.launch {
            val session = sessions.getByIdSnapshot(id) ?: sessions.getById(id)
            if (session == null) {
                Log.w(TAG, "open($id) called for a session that doesn't exist (deleted?) — clearing activeId")
                _activeId.value = null
            } else {
                // MODE SPLIT: sync the mode switch with the opened session so a
                // chat session opens in chat mode and an agent session in agent
                // mode — otherwise the next send() would run the wrong mode and
                // the wrong history would be continued.
                val chatMode = session.mode == com.manticlaw.app.data.model.SessionMode.CHAT
                if (_isPureChatMode.value != chatMode) {
                    _isPureChatMode.value = chatMode
                    Log.i(TAG, "Opened ${session.mode.name} session — synced mode switch")
                }
            }
            // Clear the event log so step/thought/tool-call entries from the
            // previously active session don't bleed into the newly opened one.
            clearEvents()
        }
    }

    private val inFlightSend = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * VOICE-FLOW FIX: texts that arrive while a send is already executing
     * (voice transcription finishing mid-run, quick chips, etc.) are queued
     * instead of being dropped at [dispatch]'s early return. Each completed
     * dispatch drains one queued (text, mode) pair on a fresh coroutine, so
     * the user never silently loses a spoken message.
     */
    private val pendingSends = ArrayDeque<Pair<String, com.manticlaw.app.agent.RunMode>>()

    /**
     * WEB-SEARCH TOGGLE (the "+" menu): when ON, every [send] runs in
     * [com.manticlaw.app.agent.RunMode.WEB_SEARCH] — the agent loop
     * deterministically executes a live web search on the text first, then the
     * model answers grounded in the results. When OFF, sends behave normally.
     * Session-scoped: survives rotation (ViewModel), resets on app restart.
     */
    private val _webSearchMode = MutableStateFlow(false)
    val webSearchMode: StateFlow<Boolean> = _webSearchMode.asStateFlow()

    fun toggleWebSearchMode() {
        _webSearchMode.value = !_webSearchMode.value
        Log.i(TAG, "Web-search mode ${if (_webSearchMode.value) "ON" else "OFF"}")
    }

    fun send(text: String) {
        if (text.isBlank()) {
            Log.w(TAG, "send() called with blank text — ignoring")
            return
        }

        // MID-TASK STEERING: If current session is actively running and no image is attached,
        // send as a mid-task steering update to avoid cancelling/restarting the active session.
        val currentSession = activeSession.value
        val activeId = _activeId.value
        if (!_webSearchMode.value && _attachedImageUri.value == null &&
            currentSession?.status == SessionStatus.RUNNING && activeId != null
        ) {
            val queued = agent.sendMidTaskMessage(activeId, text)
            if (queued) {
                Log.i(TAG, "Sent mid-task steering instruction for active session $activeId: $text")
                ttsManager.stop()
                viewModelScope.launch {
                    sessions.appendMessage(
                        activeId,
                        ChatMessage(
                            id = java.util.UUID.randomUUID().toString(),
                            role = ChatMessage.Role.USER,
                            content = text,
                            timestamp = System.currentTimeMillis(),
                        )
                    )
                }
                return
            }
        }

        if (_webSearchMode.value) {
            dispatch(text, com.manticlaw.app.agent.RunMode.WEB_SEARCH)
            return
        }
        dispatch(
            text,
            if (_isPureChatMode.value) com.manticlaw.app.agent.RunMode.CHAT else com.manticlaw.app.agent.RunMode.AGENT
        )
    }

    /**
     * WEB-SEARCH MODE: the composer's browser icon. Runs the same dispatch as
     * [send] but in [com.manticlaw.app.agent.RunMode.WEB_SEARCH] — the agent
     * loop deterministically executes a live web search on the text first, then
     * the model answers grounded in the results.
     */
    fun sendWebSearch(text: String) {
        if (text.isBlank()) {
            Log.w(TAG, "sendWebSearch() called with blank text — ignoring")
            return
        }
        dispatch(text, com.manticlaw.app.agent.RunMode.WEB_SEARCH)
    }

    private fun dispatch(text: String, mode: com.manticlaw.app.agent.RunMode) {
        if (inFlightSend.getAndSet(true)) {
            Log.i(TAG, "send() called while another send is in flight — queued (pending=${pendingSends.size + 1})")
            pendingSends.addLast(text to mode)
            return
        }
        ttsManager.stop()
        viewModelScope.launch {
            try {
                val existingId = _activeId.value
                val existingSession = existingId?.let { sessions.getByIdSnapshot(it) }
                val id = if (existingId == null || existingSession == null) {
                    // No session recovery here either: with no active session we
                    // always start a NEW chat (matching the fresh-chat-on-launch
                    // behavior) — the previous conversation is never reopened.
                    Log.d(TAG, "Creating a new session for message: ${piiMasker.maskAndTruncate(text, 50)}")
                    clearEvents()
                    newSession()
                } else {
                    Log.d(
                        TAG,
                        "Reusing existing session $existingId (status=${existingSession.status}) for message: ${piiMasker.maskAndTruncate(
                            text,
                            50
                        )}"
                    )
                    existingId
                }
                val s = sessions.getByIdSnapshot(id) ?: run {
                    Log.d(TAG, "Session $id not found in memory, creating another one")
                    val newId = newSession()
                    sessions.getByIdSnapshot(newId) ?: return@launch
                }
                val imageUri = _attachedImageUri.value
                val basePrompt = if (imageUri != null) "$text [attached_image: $imageUri]" else text
                val promptText = basePrompt
                _attachedImageUri.value = null
                Log.i(TAG, "Sending message to agent (session: $id): ${piiMasker.maskAndTruncate(promptText, 100)}")
                agent.start(
                    s,
                    promptText,
                    mode = mode
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to send message to agent: ${e.message}", e)
                _activeId.value?.let { activeId ->
                    appendEvent(
                        AgentLoop.Event.Failed(activeId, "Failed to send message: ${e.message ?: "Unknown error"}")
                    )
                }
            } finally {
                inFlightSend.set(false)
                // Drain the voice/quick-chip queue one message per dispatch.
                val next = pendingSends.removeFirstOrNull()
                if (next != null) {
                    viewModelScope.launch { dispatch(next.first, next.second) }
                }
            }
        }
    }

    fun stop() {
        val activeId = _activeId.value ?: activeSession.value?.id
        Log.i(TAG, "Stopping agent loop for session: $activeId")
        activeId?.let { id ->
            viewModelScope.launch {
                agent.stop(id)
            }
        }
        ttsManager.stop()
    }

    override fun onCleared() {
        Log.d(TAG, "ChatViewModel cleared")
        ttsManager.stop()
        if (_isRecording.value) {
            runCatching { audioRecorder.stop() }
            _isRecording.value = false
        }
    }

    fun deleteMessage(messageId: String) {
        val currentSessionId = _activeId.value ?: return
        sessions.deleteMessage(currentSessionId, messageId)
    }

    fun isRunning(): Boolean =
        activeSession.value?.status == SessionStatus.RUNNING

    fun toggleDryRun() {
        viewModelScope.launch {
            val curr = uiPrefs.value.isDryRun
            val updated = uiPrefs.value.copy(isDryRun = !curr)
            Log.i(TAG, "Toggling isDryRun: ${!curr}")
            settings.setUiPrefs(updated)
        }
    }

    companion object {
        private const val TAG = "ChatViewModel"
    }
}
