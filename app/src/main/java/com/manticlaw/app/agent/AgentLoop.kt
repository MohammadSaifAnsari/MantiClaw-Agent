package com.manticlaw.app.agent

import android.content.Context
import android.util.Log
import com.manticlaw.app.agent.learning.EpisodeRecorder
import com.manticlaw.app.agent.learning.LearningEngine
import com.manticlaw.app.agent.tools.DeviceScheduler
import com.manticlaw.app.agent.tools.DeviceToolSchema
import com.manticlaw.app.agent.tools.DispatchSessionId
import com.manticlaw.app.agent.verifier.SuccessMonitor
import com.manticlaw.app.behavior.BehaviorRecorder
import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.llm.LlmException
import com.manticlaw.app.data.llm.UnifiedLlmClient
import com.manticlaw.app.data.memory.MemoryRepository
import com.manticlaw.app.data.model.ChatMessage
import com.manticlaw.app.data.model.LlmUsage
import com.manticlaw.app.data.model.Session
import com.manticlaw.app.data.model.SessionStatus
import com.manticlaw.app.data.model.ToolCall
import com.manticlaw.app.data.prefs.SettingsRepository
import com.manticlaw.app.data.session.SessionRepository
import com.manticlaw.app.deeplink.DeepLinkManager
import com.manticlaw.app.logging.AgentLogger
import com.manticlaw.app.logging.PiiMasker
import com.manticlaw.app.service.AgentForegroundService
import com.manticlaw.app.service.HaloOverlayService
import com.manticlaw.app.service.ScreenCaptureService
import com.manticlaw.app.vision.VlmClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Observation -> Reasoning -> Execution loop.
 *
 * Implements the Manticlaw execution methodology: at each step, the agent
 *  1) perceives the current screen + previous action outcome (observation),
 *  2) calls the LLM to interpret the screen and pick the next action (reasoning),
 *  3) dispatches the concrete Android action via DeviceScheduler (execution),
 *  4) verifies the result via SuccessMonitor and decides whether to continue.
 *
 * Dual-track decisions (per the original's "vision fallback" feature):
 *   - Prefer structured accessibility tree as observation.
 *   - If the tree is empty / very small / unparseable, fall back to vision:
 *     capture a screenshot and ask the VLM to describe what to tap.
 *
 * The loop is bounded by maxSteps and detects cycles using a hash of recent
 * action signatures. Failures converge — the LLM is shown the failure and
 * asked to retry with a different plan.
 */

/**
 * Marker [CancellationException] used by [AgentLoop.start] to cancel a running
 * [AgentLoop.runLoop] when a new run is taking over the same session.
 *
 * The [runLoop] catch block checks `if (e is SupersessionCancellation)` to
 * distinguish supersession from user-initiated stop:
 *   - **Supersession**: the new runLoop owns the session — don't touch status,
 *     don't emit `Event.Stopped`, don't run reflection. Exit silently.
 *   - **User stop** (plain `CancellationException`): emit `Stopped`, set
 *     `SessionStatus.STOPPED`, finish the episode, run reflection.
 *
 * Without this distinction, a second `send()` while the first turn is still
 * streaming would clobber the session status to `STOPPED`, and the new
 * runLoop's `isStopRequested()` check would return `true` on its first
 * iteration — silently dropping the user's new prompt.
 */
private class SupersessionCancellation(sessionId: String) :
    CancellationException("Superseded by a new run for session $sessionId")

/**
 * Execution mode for [AgentLoop.start].
 *
 * - [AGENT]: full ReAct loop — screen observation, planner, plan cache,
 *   semantic RAG/lessons, and the full structured tool list.
 * - [CHAT]: plain conversational mode (ChatGPT-like). No tools, no planner,
 *   no RAG/lessons, no screen observation — just the LLM answering with
 *   text. The Halo overlay is not started in this mode.
 * - [WEB_SEARCH]: the chat composer's browser-icon mode. The loop
 *   deterministically executes a live web search on the user's query BEFORE
 *   the LLM call and injects the results into history, so the answer is
 *   grounded in real search results even when the model wouldn't choose to
 *   call the search tool itself (chat-only models, offline fallbacks,
 *   provider tool rejections).
 */
enum class RunMode { AGENT, CHAT, WEB_SEARCH }

/**
 * LAUNCH FAST-PATH: extract a bare app-open request from a prompt, or null
 * if the prompt is anything else.
 *
 * Matches ONLY when the whole prompt is "open/launch/start/go to [app]" with
 * optional politeness words ("please"), an optional "the" article, and
 * optional trailing punctuation. Multi-intent prompts ("open camera and take
 * a photo") and everything else return null and take the normal agent loop.
 *
 * The returned name is resolved server-side (known app map + installed-app
 * label search + persistent alias cache), so the LLM never needs to know
 * package names for plain opens.
 */
internal fun parseLaunchRequest(prompt: String): String? {
    val p = prompt.trim()
    if (p.isEmpty() || p.length > 120) return null
    val m = LAUNCH_REQUEST_REGEX.matchEntire(p.trimEnd(' ', '.', '!', '?', '\n', '\t')) ?: return null
    var app = m.groupValues[1].trim()
    // A real app name should be short-ish and not a full sentence.
    if (app.isEmpty() || app.length > 40 || app.contains("\n")) return null
    // Multi-intent prompts ("open camera and take a photo", "open youtube
    // then play") must NOT fast-path — they need the full agent loop.
    if (app.contains(" and ") || app.contains(" then ") || app.contains(", ") || app.contains(" to ")) return null
    // "open the settings app" -> "settings"
    if (app.endsWith(" app", ignoreCase = true)) app = app.dropLast(4).trim()
    return app.ifEmpty { null }
}

private val LAUNCH_REQUEST_REGEX = Regex(
    """(?i)^(?:(?:please|pls|hey,?|can\s+you|could\s+you|would\s+you)\s+)*(?:open|launch|start|go\s+to|open\s+up|switch\s+to|bring\s+up)\s+(?:the\s+)?(.+)$"""
)

/**
 * GAME REQUEST: extract a bare "play X" request from a prompt, or null if
 * the prompt is anything else.
 *
 * Matches ONLY when the whole prompt is "play/let's play [game]" with
 * optional politeness words, an optional "the" article, and optional
 * trailing punctuation. Multi-intent prompts and anything that isn't a
 * play request return null and take the normal agent loop.
 *
 * The returned name is resolved server-side via the same app-name
 * resolution as [parseLaunchRequest] (known map + installed-app label
 * search + alias cache), so the LLM never needs package names for games.
 * Media playback ("play music", "play a song on spotify") is NOT a game —
 * excluded so music commands keep using the regular agent loop.
 */
internal fun parseGameRequest(prompt: String): String? {
    val p = prompt.trim()
    if (p.isEmpty() || p.length > 120) return null
    val m = GAME_REQUEST_REGEX.matchEntire(p.trimEnd(' ', '.', '!', '?', '\n', '\t')) ?: return null
    var app = m.groupValues[1].trim()
    if (app.isEmpty() || app.length > 40 || app.contains("\n")) return null
    // Multi-intent prompts ("play 2048 and take a screenshot") must NOT
    // fast-path into game mode — they need the full agent loop.
    if (app.contains(" and ") || app.contains(" then ") || app.contains(", ") || app.contains(" to ")) return null
    // "the game" / "a game" / "games" are not a concrete game name.
    if (app.lowercase() in setOf("a game", "the game", "games", "game", "a game with me", "with me", "me")) return null
    // MEDIA PLAYBACK EXCLUSION: "play music / a song / a video / a podcast /
    // a playlist" is media control, NOT a game — those stay in the agent loop
    // (the LLM opens Spotify/YouTube/... instead of entering game mode).
    if (app.lowercase() in MEDIA_PLAYBACK_TERMS) return null
    // Strip trailing " game": "play 2048 game" -> "2048".
    if (app.endsWith(" game", ignoreCase = true)) app = app.dropLast(5).trim()
    return app.ifEmpty { null }
}

/** Matches "play X" / "let's play X" — GAME MODE trigger. */
private val GAME_REQUEST_REGEX = Regex(
    """(?i)^(?:(?:please|pls|hey,?|can\s+you|could\s+you|would\s+you|let'?s|lets)\s+)*(?:play)\s+(?:the\s+)?(.+)$"""
)

/** Words after "play" that mean media playback, not a game. */
private val MEDIA_PLAYBACK_TERMS = setOf(
    "music", "my music", "song", "songs", "my songs", "a song", "some music", "audio", "sound",
    "video", "videos", "a video", "podcast", "podcasts", "the podcast", "playlist",
    "playlists", "my playlist", "track", "tracks", "album", "audiobook",
    "the radio", "radio", "on spotify", "on youtube", "on apple music",
)

/**
 * TIMED-SCROLL REQUEST: a zero-LLM "scroll X for N seconds/minutes" fast path.
 *
 * Only prompts that are EXACTLY a single timed-scroll request qualify
 * ("scroll through instagram for 60 seconds", "keep scrolling x for 2 min").
 * Multi-target ("instagram and x"), multi-intent, and duration-less prompts
 * return null and take the normal agent loop (a duration-less scroll still
 * needs the LLM to decide when to stop).
 */
internal data class ScrollRequest(
    val appName: String?, // feed app to open first (null = scroll current screen)
    val durationSeconds: Int, // bounded 1..300
    val direction: String, // "up" or "down"
)

/**
 * Matches "scroll [through/on/in/down/up] [the/my] [feed/timeline/posts] [on] [app] for N sec|min".
 * Group 1 = optional app word, group 2 = duration number, group 3 = unit.
 */
private const val MAX_TIMED_SCROLL_SECONDS = 300

internal fun parseScrollRequest(prompt: String): ScrollRequest? {
    val p = prompt.trim()
    if (p.isEmpty() || p.length > 200) return null

    val lower = p.lowercase()
    if (lower.contains(" and ") || lower.contains(" then ") || lower.contains(",")) return null

    // Check if the prompt is about scrolling or swiping
    val hasScrollWord = p.contains("scroll", ignoreCase = true) || p.contains("swipe", ignoreCase = true)
    if (!hasScrollWord) return null

    // Extract duration (e.g. "60 sec", "60 seconds", "60s", "1 min", "2 minutes")
    val durationRegex = Regex("""(?i)\b(?:for\s+)?(\d+)\s*(secs?|seconds?|s|mins?|minutes?)\b""")
    val match = durationRegex.find(p) ?: return null
    val amount = match.groupValues[1].toIntOrNull() ?: return null
    if (amount <= 0) return null
    val unit = match.groupValues[2].lowercase()
    val durationSeconds = if (unit.startsWith("min") || unit == "m") amount * 60 else amount
    if (durationSeconds > MAX_TIMED_SCROLL_SECONDS) return null

    // Check for target app mention
    val appPatterns = listOf(
        "instagram", "insta", "ig", "tiktok", "youtube", "yt", "reels", "shorts",
        "twitter", "x", "facebook", "fb", "reddit", "threads", "snapchat", "pinterest"
    )
    val matchedApps = appPatterns.filter { lower.contains(Regex("""\b$it\b""")) }
    if (matchedApps.size > 1) return null
    val matchedApp = matchedApps.firstOrNull()
    val normalizedApp = when (matchedApp) {
        "insta", "ig", "reels" -> "instagram"
        "fb" -> "facebook"
        "yt", "shorts" -> "youtube"
        else -> matchedApp
    }

    val direction = if (SCROLL_UP_REGEX.containsMatchIn(p)) "up" else "down"
    return ScrollRequest(
        appName = normalizedApp,
        durationSeconds = durationSeconds,
        direction = direction,
    )
}

private val SCROLL_UP_REGEX = Regex("""\bscroll(?:ing)?\s+up\b""")

/**
 * SCREENSHOT FAST-PATH: true when the whole prompt is a bare "take a
 * screenshot" request (with optional politeness words and an optional
 * "of the screen" qualifier). Multi-intent prompts ("take a screenshot and
 * send it") return false and take the normal agent loop.
 */
internal fun parseScreenshotRequest(prompt: String): Boolean {
    val p = prompt.trim()
    if (p.isEmpty() || p.length > 80) return false
    val core = p.trimEnd(' ', '.', '!', '?', '\n', '\t')
    val body = if (core.startsWith("hey,")) core.removePrefix("hey,").trimStart() else core
    if (body.contains(" and ") || body.contains(" then ") || body.contains(", ") || body.contains(" to ")) return false
    return SCREENSHOT_REQUEST_REGEX.matches(core)
}

private val SCREENSHOT_REQUEST_REGEX = Regex(
    """(?i)^(?:(?:please|pls|hey,?|can\s+you|could\s+you|would\s+you)\s+)*(?:take|capture|save|grab|shoot|get|do)?\s*(?:a\s+|an\s+|the\s+)?(?:screenshot|screen\s+(?:shot|capture)|snapshot)(?:\s+of\s+(?:the|my|this)\s+screen)?$"""
)

/**
 * NAVIGATION FAST-PATH: true for a bare "go back" / "go home" request (with
 * optional politeness words and an optional button/key qualifier) — a
 * deterministic system gesture that needs no LLM. Multi-intent prompts
 * ("go back and open settings") return false and take the normal agent loop.
 */
internal fun parseNavigationRequest(prompt: String): String? {
    val p = prompt.trim()
    if (p.isEmpty() || p.length > 40) return null
    val core = p.trimEnd(' ', '.', '!', '?', '\n', '\t')
    val body = if (core.startsWith("hey,")) core.removePrefix("hey,").trimStart() else core
    if (body.contains(" and ") || body.contains(" then ") || body.contains(", ")) return null
    val m = NAVIGATION_REQUEST_REGEX.matchEntire(core) ?: return null
    val target = m.groupValues[1].lowercase()
    return if (target == "back" || target == "home") target else null
}

private val NAVIGATION_REQUEST_REGEX = Regex(
    """(?i)^(?:(?:please|pls|hey,?|can\s+you|could\s+you|would\s+you)\s+)*(?:go\s+(?:to\s+(?:the\s+)?)?|press\s+(?:the\s+)?|tap\s+(?:the\s+)?|hit\s+(?:the\s+)?)?(back|home)(?:\s+(?:button|key|screen))?$"""
)

/** TAP-SNAP: squared pixel distance cap for snapping a stray tap to the
 *  nearest clickable element — farther taps are left as-is (fail-open). */
private const val MAX_TAP_SNAP_DISTANCE_SQ = 360_000

/** ACTION MEMO: cap on zero-LLM action replays per session. */
private const val MAX_MEMO_REPLAYS_PER_SESSION = 4

/** SKILL REPLAY: cap on full-trajectory replays per session. */
private const val MAX_SKILL_REPLAYS_PER_SESSION = 3

/** Gap between consecutive scrolls in the timed-scroll fast path (ms). */
private const val TIMED_SCROLL_INTERVAL_MS = 2500L

/** Cap on a single summarizeHistory LLM call — a hung provider must not stall
 *  the whole agent step (the caller falls back to the lossy preview). */
private const val SUMMARIZER_TIMEOUT_MS = 30_000L

@Singleton
class AgentLoop @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val llm: UnifiedLlmClient,
    private val scheduler: DeviceScheduler,
    private val verifier: SuccessMonitor,
    private val selfHealing: com.manticlaw.app.core.healing.SelfHealingEngine,
    private val sessions: SessionRepository,
    private val settings: SettingsRepository,
    private val vlm: VlmClient,
    private val behaviorRecorder: BehaviorRecorder,
    private val logger: AgentLogger,
    private val deepLinks: DeepLinkManager,
    private val learning: LearningEngine,
    private val episodeRecorder: EpisodeRecorder,
    private val memoryRepo: MemoryRepository,
    private val multiTierMemory: com.manticlaw.app.memory.MultiTierMemory,
    private val planner: Planner,
    private val toolRegistry: com.manticlaw.app.agent.tools.AgenticToolRegistry,
    private val semanticSearch: com.manticlaw.app.memory.SemanticSearchEngine,
    private val planRepo: com.manticlaw.app.data.session.PlanRepository,
    private val costTracker: com.manticlaw.app.data.prefs.CostTracker,
    /**
     * CONTENT-SANITIZATION: masks PII/credentials in tool outputs and error
     * messages before they're fed back into the LLM context window. Prevents
     * API keys, emails, phone numbers, and file paths from leaking into
     * external LLM providers (or being echoed back to the user in thought
     * streams). Applied at every tool-result append point.
     */
    private val piiMasker: PiiMasker,
    /**
     * OFFLINE WARNING: when the device is offline, UnifiedLlmClient silently
     * routes agent runs to the on-device local model (which cannot do
     * structured function calling). We surface that downgrade in-chat so the
     * user knows why replies come from a weaker model and why the text-action
     * fallback is active.
     */
    private val networkMonitor: com.manticlaw.app.core.NetworkMonitor,
    private val trajectoryWriter: TrajectoryWriter,
    private val appCardLoader: AppCardLoader,
    private val plannerAgent: PlannerAgent,
    private val executorAgent: ExecutorAgent,
    private val userProfileStore: com.manticlaw.app.memory.UserProfileStore,
    private val preferenceExtractor: com.manticlaw.app.agent.PreferenceExtractor,
    private val experienceStore: com.manticlaw.app.memory.ExperienceStore,
    private val actTreeCache: com.manticlaw.app.memory.ActTreeCache,
    private val diagnosisEngine: com.manticlaw.app.agent.verifier.DiagnosisEngine,
    private val grounderAgent: com.manticlaw.app.agent.GrounderAgent,
    private val hybridPerception: com.manticlaw.app.vision.HybridPerception,
) {

    /** Number of currently-running sessions; used to start/stop the foreground service. */
    private val activeCount = AtomicInteger(0)

    sealed class Event {
        abstract val sessionId: String

        data class StepStarted(override val sessionId: String, val step: Int, val maxSteps: Int = 30) : Event()

        /**
         * A thought emitted by the agent. During streaming, multiple Thought
         * events are emitted per step — each carries the accumulated text so
         * far. The [isFinal] flag is true on the LAST Thought event for a
         * step (after the LLM call completes), and false on intermediate
         * streaming deltas.
         *
         * Callers that want to trigger side-effects (TTS, notification, etc.)
         * should check [isFinal] to avoid firing on every token — otherwise
         * they'll be invoked dozens of times per second during streaming,
         * causing audio garbling and wasted CPU.
         */
        data class Thought(
            override val sessionId: String,
            val step: Int,
            val text: String,
            val isFinal: Boolean = false,
        ) : Event()
        data class ToolCall(
            override val sessionId: String,
            val step: Int,
            val call: com.manticlaw.app.data.model.ToolCall
        ) : Event()
        data class StepFinished(override val sessionId: String, val step: Int, val usage: LlmUsage) : Event()

        /** Emitted when learned lessons are injected into the system prompt.
         *  Lets the chat UI show a "applied N lessons" hint for transparency. */
        data class LessonsApplied(override val sessionId: String, val step: Int, val lessonCount: Int) : Event()
        data class LoopDetected(override val sessionId: String) : Event()
        data class Failed(override val sessionId: String, val error: String) : Event()
        data class Completed(override val sessionId: String, val finalText: String) : Event()
        data class Stopped(override val sessionId: String) : Event()

        /**
         * Emitted when a background skill action (gallery-sync, replay, skill-creator,
         * scheduled-automation) completes. Allows the UI to surface final results
         * rather than leaving users with only a placeholder "started..." message.
         */
        data class SkillComplete(override val sessionId: String, val skillId: String, val result: String) : Event()

        /**
         * Emitted at key agent loop phase transitions to give the Halo overlay
         * and Chat UI a granular status label beyond the coarse RUNNING state.
         *
         * Example phases:
         *   - "Observing screen..."  — accessibility tree or VLM snapshot in progress
         *   - "Calling AI..."        — waiting for LLM response
         *   - "Executing action..."  — tool dispatch in progress
         *   - "Vision fallback..."   — VLM is handling an empty accessibility tree
         *   - "⚡ Offline mode"      — LiteRT local model is active (no network)
         */
        data class PhaseChanged(override val sessionId: String, val phase: String) : Event()
    }

    // DROP_OLDEST: if a collector (Halo, ChatViewModel) is slow, drop the oldest
    // event rather than suspending the agent loop mid-step. The agent must never
    // stall due to UI back-pressure.
    private val _events = MutableSharedFlow<Event>(
        extraBufferCapacity = 128,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private val stopSet = mutableSetOf<String>()
    private val stopMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Per-session mutex + Job registry.
     *
     * - `runningJobs` ensures only ONE [runLoop] coroutine runs per session ID
     *   at a time. If [start] is called again while a session is already
     *   running, the existing job is cancelled (and joined) before the new one
     *   starts — preventing double API calls, interleaved messages, and race
     *   conditions on the accessibility tree.
     * - The map entry is removed in [runLoop]'s `finally` block so the
     *   registry doesn't grow unbounded across many sessions.
     */
    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val activeSharedStates = ConcurrentHashMap<String, AgentSharedState>()
    private val startMutex = Mutex()

    /**
     * Send a mid-task steering message to an active agent loop without cancelling the session.
     * Modeled after MobileRun's QueuedUserMessage. Returns true if successfully queued.
     */
    fun sendMidTaskMessage(sessionId: String, message: String): Boolean {
        val state = activeSharedStates[sessionId] ?: return false
        val ok = state.userMessageQueue.trySend(message).isSuccess
        if (ok) {
            _events.tryEmit(Event.PhaseChanged(sessionId, "📩 Received mid-task steering instruction"))
        }
        return ok
    }

    /**
     * Session ids whose `start()` coroutine has been launched but whose job is
     * not yet in [runningJobs]. [stop] consults this so a stop racing the
     * async startup window is still honored — while a stop of an idle session
     * (no job, no in-flight start) does NOT leave a stale [stopSet] entry
     * that would silently cancel a much-later `start()` of that session.
     */
    private val startingSessions = java.util.Collections.synchronizedSet(HashSet<String>())

    /** Per-step LLM call timeout (prevents a single step from running 10+ min). */
    private val stepTimeoutMs = 45_000L // reduced 60->45s

    /** Per-session overall timeout (prevents maxSteps × stepTimeout runaway). */
    private val sessionTimeoutMs = 6 * 60 * 1000L // reduced 10min->6min

    /**
     * Grace period before stopping the agent foreground services after the
     * last session ends. A service that was just started with
     * startForegroundService() stays in the "waiting for start foreground"
     * state until its onCreate() calls startForeground(). Calling
     * stopService() on a service in that state makes ActivityManager deliver
     * an uncatchable RemoteServiceException$ForegroundServiceDidNotStartInTime
     * -Exception to the main thread a few seconds later, crashing the whole
     * app. Waiting out this grace period guarantees onCreate() + startForeground()
     * have run, so the deferred stop is always safe.
     */
    private val fgStopGraceMs = 2_000L

    fun start(
        session: Session,
        prompt: String,
        mode: RunMode = RunMode.AGENT,
        timeoutMs: Long = sessionTimeoutMs,
        outputSchema: OutputSchema? = null,
    ) {
        // AGENTIC TOOL REGISTRY: wire up the skill_creator tool's LLM callback
        // so it can draft SKILL.md files. The callback is a singleton-level
        // hook, so it must NOT capture `session`: with concurrent sessions it
        // would attribute skill-creator logs and guardrail warnings to
        // whichever session started last. Instead the dispatching session's
        // id is resolved from the coroutine context on each call.
        toolRegistry.skillDraftCallback = { description ->
            try {
                val sid = coroutineContext[DispatchSessionId.Key]?.id ?: session.id
                val cfg2 = settings.modelConfig.first()
                val draftResult = llm.complete(
                    provider = cfg2.provider,
                    baseUrl = cfg2.baseUrl,
                    apiKey = cfg2.apiKey,
                    model = cfg2.model,
                    messages = listOf(
                        LlmClient.Message("system", "Draft a SKILL.md for an Android agent skill. Format: # Name\\n\\nDescription.\\n- Example utterance.\\n\\n## Tools\\n- list of tools used"),
                        LlmClient.Message("user", "Skill description: $description"),
                    ),
                )
                val content = draftResult.text
                // COST-TRACKING: funnel the skill-draft call (untracked LLM
                // usage from a singleton callback).
                recordUsage(
                    sid,
                    estimateUsage(
                        LlmClient.Message("system", "skill creator"),
                        listOf(LlmClient.Message("user", "Skill description: $description")),
                        content
                    )
                )
                val id = "custom-" + description.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24).ifEmpty {
                    UUID.randomUUID().toString().take(8)
                }
                if (com.manticlaw.app.guardrail.AppGuardrail.isSkillBlocked(id, content) || com.manticlaw.app.guardrail.AppGuardrail.isSkillBlocked(id, description)) {
                    logger.logWarning(sid, 0, "skill-creator: creation blocked by AppGuardrail for description '$description'")
                    com.manticlaw.app.agent.tools.AgenticToolRegistry.ToolResult(
                        success = false,
                        content = "Skill creation blocked by guardrail: Creating finance or health-related skills is prohibited."
                    )
                } else {
                    // File IO off the caller's (Default) dispatcher.
                    val dir = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val d = java.io.File(ctx.filesDir, "skills/$id").apply { mkdirs() }
                        java.io.File(d, "SKILL.md").writeText(content)
                        d
                    }
                    logger.logInfo(sid, 0, "skill-creator: wrote $id")
                    com.manticlaw.app.agent.tools.AgenticToolRegistry.ToolResult(
                        success = true,
                        content = "Created skill '$id' from description: $description",
                        data = kotlinx.serialization.json.buildJsonObject {
                            put("skillId", id)
                            put("path", dir.absolutePath)
                        }
                    )
                }
            } catch (e: Exception) {
                com.manticlaw.app.agent.tools.AgenticToolRegistry.ToolResult(
                    success = false,
                    content = "Skill creation failed: ${e.message}"
                )
            }
        }
        startingSessions.add(session.id)
        scope.launch {
            try {
                startMutex.withLock {
                    if (stopMutex.withLock { stopSet.remove(session.id) }) {
                        Log.i(TAG, "Session ${session.id} start cancelled — session was marked stopped before startup")
                        sessions.setStatus(session.id, SessionStatus.STOPPED)
                        _events.tryEmit(Event.Stopped(session.id))
                        return@launch
                    }
                    runningJobs[session.id]?.let { existing ->
                        existing.cancel(SupersessionCancellation(session.id))
                        runCatchingCancellable { existing.join() }
                    }

                    // Save the user's prompt FIRST and wait for persistence so it's guaranteed to be in history before reasoning starts.
                    sessions.appendMessage(
                        session.id,
                        ChatMessage(
                            UUID.randomUUID().toString(),
                            ChatMessage.Role.USER,
                            prompt,
                            System.currentTimeMillis()
                        )
                    )

                    if (session.title == "New session") {
                        sessions.setTitle(session.id, prompt)
                    }
                    episodeRecorder.start(session.id, prompt)

                    sessions.setStatus(session.id, SessionStatus.RUNNING)
                    // PROCESS-DEATH RECONCILIATION: register the session as
                    // genuinely running in this process so the repository's
                    // first-emission reconciliation doesn't demote a live run
                    // to IDLE (it only demotes sessions left RUNNING by a dead
                    // process).
                    sessions.noteStarted(session.id)
                    // CHAT MODE: the plain-chat assistant has no device access,
                    // so the accessibility warning and the Halo overlay (which
                    // visualizes agent actions) are irrelevant — skip both.
                    if (mode == RunMode.AGENT && scheduler.boundService == null) {
                        val a11yWarn = "⚠ Accessibility service not connected. Launch works, but tap/swipe/type need the service. Enable it: Settings → Accessibility → Manticlaw → On."
                        sessions.appendMessage(
                            session.id,
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                role = ChatMessage.Role.SYSTEM,
                                content = a11yWarn,
                                timestamp = System.currentTimeMillis(),
                            )
                        )
                    }
                    var incremented = false
                    try {
                        if (activeCount.getAndIncrement() == 0) {
                            incremented = true
                            val fgStarted = runCatching { AgentForegroundService.start(ctx) }.getOrDefault(false)
                            if (!fgStarted) {
                                val warn = "Warning: foreground service failed to start; agent may not survive backgrounding."
                                sessions.appendMessage(
                                    session.id,
                                    ChatMessage(
                                        id = UUID.randomUUID().toString(),
                                        role = ChatMessage.Role.SYSTEM,
                                        content = warn,
                                        timestamp = System.currentTimeMillis(),
                                    )
                                )
                                _events.tryEmit(Event.Thought(session.id, 0, warn))
                            }
                            runCatching { if (mode == RunMode.AGENT) HaloOverlayService.start(ctx) }
                        } else {
                            incremented = true
                        }
                        sessions.setStatus(session.id, SessionStatus.RUNNING)
                        val job = scope.launch { runLoop(session.id, prompt, mode, timeoutMs, outputSchema) }
                        runningJobs[session.id] = job
                    } catch (e: Throwable) {
                        if (incremented) {
                            if (activeCount.updateAndGet { maxOf(0, it - 1) } == 0) {
                                stopServicesIfIdle()
                            }
                        }
                        throw e
                    }
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.e(TAG, "AgentLoop.start failed for session ${session.id}: ${e.message}", e)
                _events.tryEmit(Event.Failed(session.id, "Failed to start agent: ${e.message ?: "Startup error"}"))
                sessions.setStatus(session.id, SessionStatus.FAILED)
            } finally {
                startingSessions.remove(session.id)
            }
        }
    }

    /**
     * Deferred, re-checked stop of the agent foreground services. Stopping a
     * service that is still pending its startForeground() call (see
     * [fgStopGraceMs]) crashes the app, so the actual stopService() calls are
     * delayed past the grace period and only executed if no other session has
     * started in the meantime.
     */
    private fun stopServicesIfIdle() {
        if (activeCount.get() > 0) return
        scope.launch {
            delay(fgStopGraceMs)
            if (activeCount.get() > 0) return@launch
            runCatching { AgentForegroundService.stop(ctx) }
            runCatching { HaloOverlayService.stop(ctx) }
        }
    }

    suspend fun stop(sessionId: String) {
        val job = runningJobs[sessionId]
        val starting = startingSessions.contains(sessionId)
        val wasActive = job != null || starting
        // Only mark the stop when something is actually running or starting;
        // a stale entry for an idle session would silently cancel a future
        // start() of the same session (see start()'s stopSet check).
        if (wasActive) {
            stopMutex.withLock { stopSet.add(sessionId) }
        }
        if (job != null) {
            job.cancel(CancellationException("User requested stop for session $sessionId"))
            runCatchingCancellable { job.join() }
        }
        // STOP-GUARD: only rewrite the status while the run is still active.
        // The UI can call stop() right after a run finished (the stop button
        // stays visible during the DONE transition) — rewriting a terminal
        // DONE/FAILED status to STOPPED corrupted the session record.
        val status = sessions.getByIdSnapshot(sessionId)?.status
        val runStillActive = status == SessionStatus.RUNNING ||
            (status == SessionStatus.IDLE && starting)
        if (wasActive && runStillActive) {
            sessions.stop(sessionId)
        }
        verifier.reset(sessionId)
    }

    suspend fun stopAll() {
        val sessionIds = runningJobs.keys.toList()
        for (id in sessionIds) {
            stop(id)
        }
    }

    private suspend fun runLoop(
        sessionId: String,
        prompt: String,
        mode: RunMode = RunMode.AGENT,
        timeoutMs: Long = sessionTimeoutMs,
        outputSchema: OutputSchema? = null,
    ) {
        try {
            trajectoryWriter.open(sessionId)
            // Bounded overall session timeout — prevents runaway loops from
            // burning unlimited tokens / battery.
            val completedNormally = withTimeoutOrNull(timeoutMs) {
                runLoopInner(sessionId, prompt, mode, outputSchema)
                true
            } ?: false

            if (!completedNormally) {
                val warn = "Session timed out after ${timeoutMs / 60000} minutes."
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.SYSTEM,
                        content = warn,
                        timestamp = System.currentTimeMillis()
                    )
                )
                _events.tryEmit(Event.Failed(sessionId, warn))
                sessions.setStatus(sessionId, SessionStatus.FAILED)
                // A-C1 FIX: Mirror the cancellation + exception branches so the
                // episode is marked FAILED and the post-session learning pipeline
                // (reflection + auto-skill) still runs. Previously the session
                // timeout branch only emitted Failed + set status, leaving the
                // episode in RUNNING state and skipping reflection entirely —
                // so a timed-out session was never learned from.
                episodeRecorder.finish(sessionId, "FAILED")
                scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
            }
        } catch (e: CancellationException) {
            // CHAT-FLOW FIX: distinguish supersession and timeout from user-stop.
            if (e is SupersessionCancellation) {
                Log.i(TAG, "Session $sessionId superseded by a new run — exiting silently")
            } else if (e is kotlinx.coroutines.TimeoutCancellationException) {
                Log.w(TAG, "Session $sessionId timed out: ${e.message}")
                _events.tryEmit(Event.Failed(sessionId, "Session step timed out: ${e.message}"))
                sessions.setStatus(sessionId, SessionStatus.FAILED)
                episodeRecorder.finish(sessionId, "FAILED")
                scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
            } else {
                _events.tryEmit(Event.Stopped(sessionId))
                sessions.setStatus(sessionId, SessionStatus.STOPPED)
                episodeRecorder.finish(sessionId, "STOPPED")
                scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Agent loop error: ${e.message}", e)
            val rawMsg = e.message ?: "Unknown error"
            val userFriendlyMsg = when {
                rawMsg.contains("401") || rawMsg.contains("API key", ignoreCase = true) || rawMsg.contains("UNAUTHENTICATED", ignoreCase = true) ->
                    "⚠️ API Key is missing or invalid. Please check your API key in Settings -> AI Provider or switch to on-device LiteRT."
                rawMsg.contains("403") || rawMsg.contains("PERMISSION_DENIED", ignoreCase = true) ->
                    "⚠️ Access denied (HTTP 403). Please verify your API key permissions and model access in Settings."
                rawMsg.contains("429") || rawMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) || rawMsg.contains("quota", ignoreCase = true) ->
                    "⚠️ Rate limit or quota exceeded (HTTP 429). Please wait a moment or switch models in Settings."
                rawMsg.contains("Unable to resolve host", ignoreCase = true) || rawMsg.contains("Failed to connect", ignoreCase = true) || rawMsg.contains("timeout", ignoreCase = true) ->
                    "⚠️ Network connection failed. Please check your internet connection."
                rawMsg.contains("accessibility service not connected", ignoreCase = true) ->
                    "⚠️ Accessibility service not connected. Please enable Manticlaw in Android Settings -> Accessibility."
                rawMsg.contains("500") || rawMsg.contains("502") || rawMsg.contains("503") || rawMsg.contains("504") ->
                    "⚠️ AI provider server error (HTTP 5xx). Please retry in a moment or try another provider."
                else -> "⚠️ Execution error: $rawMsg"
            }
            sessions.appendMessage(
                sessionId,
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatMessage.Role.SYSTEM,
                    content = userFriendlyMsg,
                    timestamp = System.currentTimeMillis()
                )
            )
            _events.tryEmit(Event.Failed(sessionId, userFriendlyMsg))
            sessions.setStatus(sessionId, SessionStatus.FAILED)
            episodeRecorder.finish(sessionId, "FAILED")
            scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
        } finally {
            // Decrement active session count; stop the foreground service + Halo
            // when no sessions are running anymore. Guard against going negative
            // (FIX #8): only decrement if we actually incremented in start().
            if (activeCount.updateAndGet { maxOf(0, it - 1) } == 0) {
                stopServicesIfIdle()
            }
            // Clean up per-session verifier state + stopSet entry + running-job
            // registry + prompt caches. NonCancellable is essential: this finally
            // runs inside an already-cancelled coroutine on user-stop, where a
            // contended `stopMutex.withLock` suspension would throw
            // CancellationException and skip every cleanup below (leaking the
            // job-registry and cache entries).
            withContext(NonCancellable) {
                verifier.reset(sessionId)
                stopMutex.withLock { stopSet.remove(sessionId) }
                runningJobs.remove(sessionId)
                activeSharedStates.remove(sessionId)
                trajectoryWriter.close(sessionId)
                clearHistoryCache(sessionId)
                // COST-TRACKING: single funnel for every terminal path
                // (DONE / FAILED / STOPPED / timed-out / superseded) — the
                // per-session token usage was previously never recorded, so
                // the Settings cost dashboard stayed empty forever.
                runCatching { recordSessionCost(sessionId) }
            }
        }
    }

    private suspend fun runLoopInner(
        sessionId: String,
        prompt: String,
        mode: RunMode = RunMode.AGENT,
        outputSchema: OutputSchema? = null,
    ) {
        val sharedState = AgentSharedState(sessionId = sessionId)
        activeSharedStates[sessionId] = sharedState
        // CLEAN REACT LOOP (reimplemented from scratch).
        //
        // This is a standard Reason+Act loop with structured tool-calling:
        //   1. OBSERVE: capture the current screen (accessibility tree, or VLM fallback).
        //   2. THINK: call the LLM with the full tool list (device actions + gallery + skills).
        //      The LLM either responds with text (conversational -> done) or a tool_call (-> dispatch).
        //   3. ACT: dispatch the tool via AgenticToolRegistry. The registry handles ALL capabilities.
        //   4. FEED BACK: append the tool result as a `tool` message so the LLM can reason over it.
        //   5. REPEAT until the LLM stops calling tools or maxSteps is reached.
        //
        // This replaces the old dual-path (structured-tools + free-text THOUGHT/ACTION) architecture
        // with a single clean path. Skills are now first-class tools the LLM calls directly.
        //
        // CHAT MODE (RunMode.CHAT): a normal ChatGPT-style conversation — the
        // planner, plan cache, negative-learning hints, RAG/lessons, and tools
        // are ALL skipped, and the loop runs exactly one step.
        val chatMode = mode == RunMode.CHAT
        // WEB SEARCH MODE (RunMode.WEB_SEARCH): the composer's browser icon.
        // Runs like chat (single step, no observation) BUT the loop
        // deterministically executes a live web search on the query first and
        // injects the results into history — the LLM then answers grounded in
        // those results.
        val webSearchMode = mode == RunMode.WEB_SEARCH

        // GAME MODE: "play 2048" / "let's play flappy bird" launches the game
        // app (by name, like the launch fast-path) and then runs a dedicated
        // vision-driven game loop instead of stopping. Games are usually
        // canvas-based with an empty accessibility tree, so the loop leans on
        // the VLM for observation and disables the normal stuck/scroll/verify
        val gameMode = setupGameMode(sessionId, prompt, chatMode, webSearchMode)

        // Check fast-paths (bookmarks, app launches, timed scroll)
        if (tryHandleFastPaths(sessionId, prompt, chatMode, webSearchMode)) {
            return
        }

        // Fetch config + tuning in parallel.
        val (cfg, tuning) = coroutineScope {
            val cfgAsync = async { settings.modelConfig.first() }
            val tuningAsync = async { settings.agentTuning.first() }
            Pair(cfgAsync.await(), tuningAsync.await())
        }

        // Validate config.
        if (!validateModelConfig(sessionId, cfg, chatMode)) {
            return
        }

        // REASONING MODE: MobileRun-style dual-agent workflow (PlannerAgent + ExecutorAgent)
        if (tuning.reasoningMode && !chatMode && !webSearchMode && !gameMode) {
            runReasoningLoop(sessionId, prompt, cfg, tuning)
            return
        }

        // CHAT / WEB_SEARCH MODE run a single step — the loop always ends
        // after the LLM's text reply (no tool calls are possible with tools
        // disabled). GAME MODE keeps the configured step budget.
        val maxSteps = if (chatMode || webSearchMode) 1 else tuning.maxSteps
        val stepTimeoutMs = tuning.stepTimeoutMs
        // ADAPTIVE-TIMEOUT: track recent step latencies to dynamically adjust
        // the timeout. Starts at the configured base timeout, then adapts based
        // on actual response times. Uses exponential moving average (EMA) with
        // α=0.3 to smooth out outliers.
        var adaptiveTimeoutMs = tuning.stepTimeoutMs
        val recentStepLatencies = ArrayDeque<Long>()
        val recentActions = ArrayDeque<Pair<String, String>>()

        // GRADUATED RECOVERY: one-shot latches so transient failures retry once
        // instead of killing the whole session (see the timeout catch, the
        // empty-response guard, and the stuck-detection kill below).
        var stepTimeoutRetried = false
        var emptyResponseRetried = false
        // STREAM-FALLBACK latch: the same step is retried ONCE with a
        // non-streaming request when the streaming call fails mid-flight.
        var streamFallbackDone = false
        var recoveryHintGiven = false
        // SCROLL-LOOP GUARD: consecutive scroll/swipe/drag actions with no
        // other action in between, tracked INDEPENDENT of the fingerprint.
        // Scrolling a feed changes the a11y tree every step, so the
        // fingerprint-keyed stuck detection never fires and the model could
        // scroll until maxSteps ("stuck in a loop"). Warn at 5, kill at 8.
        var consecutiveScrolls = 0
        // GOAL VERIFICATION: allows exactly one "goal not complete — continue"
        // re-check when the model declares DONE prematurely; the second DONE is
        // accepted so a misjudging verifier can't loop the session.
        var goalRecheckDone = false
        // Post-action snapshot from the previous step's verification pass —
        // reused as this step's observation so a screen-modifying action costs
        // ONE tree walk (step snapshot) instead of three (snapshot + verify
        // snapshot + next-step snapshot).
        var reusableObservation: String? = null

        // Build the tool list once (filtered by enabled skills inside the registry).
        // In CHAT MODE the list is built but never offered to the LLM.
        val toolSpecs = toolRegistry.toolSpecs()
        if (toolSpecs.isEmpty() && !chatMode) {
            failSession(sessionId, "No tools available.")
            return
        }

        // PLAN-CACHING: look up a cached successful plan for this prompt.
        // If found, log the hit and inject the action sequence as a hint
        // into the system prompt (the agent can follow the proven trajectory).
        // (Skipped entirely in CHAT MODE — plans are device-automation only.)
        val cachedPlan = if (tuning.planCaching && !chatMode) {
            runCatchingCancellable { learning.lookupCachedPlan(prompt) }.getOrNull()
        } else {
            null
        }
        if (cachedPlan != null) {
            logger.logInfo(
                sessionId,
                0,
                "plan-cache HIT: goal='${prompt.take(
                    60
                )}' (success=${cachedPlan.successCount}, steps=${cachedPlan.actionSequence.size})"
            )
            _events.tryEmit(
                Event.Thought(
                    sessionId,
                    0,
                    "Plan cache hit: reusing proven ${cachedPlan.actionSequence.size}-step trajectory (succeeded ${cachedPlan.successCount}x before)"
                )
            )
        } else if (tuning.planCaching) {
            logger.logInfo(sessionId, 0, "plan-cache MISS: goal='${prompt.take(60)}'")
        }

        // PLANNER GROUNDING: the plan is made at step 1 WITH the first real
        // observation (see the in-loop call below) — planning against an empty
        // screen produced a blind 2-6 intent list that then steered the whole
        // session from the wrong premise.
        var plannerPlan: Planner.Plan? = null

        // PLANNER-PARALLEL: the step-1 plan LLM call runs CONCURRENTLY with
        // the main agent LLM call (both started with the same observation)
        // instead of serially before it. A serial plan call added a full
        // LLM round-trip to the start of EVERY task — planning can't make
        // the first action faster, it only guides later steps, so the plan
        // is awaited at the top of the next loop iteration and injected
        // into the NEXT step's system prompt. Started once; the loop-top
        // await drains it before a retry could start a second call.
        var plannerDeferred: Deferred<Planner.Plan?>? = null
        // Observation of the previous iteration, for the planner await's
        // token accounting (the loop-top await runs before the fresh
        // observation is resolved).
        var lastObservation = ""

        // PLAN-PERSISTENCE: resume a persisted plan after process death — but
        // only while steps remain; a completed plan must never resurrect.
        if (tuning.enablePlanner && !chatMode) {
            val persisted = runCatchingCancellable { planRepo.load(sessionId) }.getOrNull()
            if (persisted != null && !persisted.isComplete) {
                plannerPlan = persisted
                logger.logInfo(
                    sessionId,
                    0,
                    "resumed persisted plan: ${persisted.steps.size} steps (${persisted.steps.count { it.isDone }} done)"
                )
            }
        }

        // NEGATIVE-LEARNING: inject avoidance hints for known-bad actions
        val avoidanceHints = if (tuning.negativeLearning && !chatMode) {
            runCatchingCancellable { learning.getAvoidanceHints() }.getOrNull()
        } else {
            null
        }

        // ATTACHED-IMAGE support: if the prompt carries an `[attached_image: URI]`
        // marker (chat composer's photo button), describe the photo with the VLM
        // and inject the description — otherwise the LLM only ever sees the raw
        // URI text and the image is invisible to it (both chat and agent modes).
        val attachedImageDesc = if (cfg.vlmApiKey.isNotBlank()) {
            runCatchingCancellable { describeAttachedImage(prompt) }.getOrNull()
        } else {
            null
        }

        // MAIN REACT LOOP
        if (maxSteps <= 0) {
            val warn = "maxSteps must be > 0 (configured: $maxSteps)"
            failSession(sessionId, warn)
            return
        }

        // ACT-TREE SHORTCUT REPLAY (AgentRR): Check if this task path is already cached in DAG
        if (!chatMode && !webSearchMode) {
            if (tryReplayActTreeShortcut(sessionId, prompt, tuning, recentActions)) return
        }

        // SKILL-REPLAY (zero-LLM): the goal matches a skill that recorded a
        // VERIFIED trajectory from a previous successful run — replay it
        // end-to-end with no LLM call at all. Faster than the planner path.
        if (!chatMode && !webSearchMode) {
            if (trySkillReplay(sessionId, 1, prompt, recentActions, plannerPlan, tuning)) return
        }

        var consecutiveMalformedCalls = 0
        val malformedCallLimit = 5

        var step = 0
        // Captured from the deterministic web search in step 1 — used to append
        // a ChatGPT-style "Sources" section under the answer even when the model
        // doesn't cite its own sources.
        var webSearchSources: List<Pair<String, String>> = emptyList()
        while (step < maxSteps) {
            step++
            if (isStopRequested(sessionId)) {
                throw CancellationException("User requested stop for session $sessionId")
            }

            // PLANNER-PARALLEL: collect the step-1 plan that was started
            // concurrently with the previous step's main LLM call. Awaiting
            // here is near-free (the short 600-token plan call almost always
            // finishes before the main call) and guarantees every retry /
            // continue path drains it before a second call could be started.
            if (plannerDeferred != null) {
                val pendingPlan = plannerDeferred
                plannerDeferred = null
                val madePlan = runCatchingCancellable { pendingPlan.await() }.getOrNull()
                if (madePlan != null && plannerPlan == null) {
                    plannerPlan = madePlan
                    recordUsage(
                        sessionId,
                        estimateUsage(
                            LlmClient.Message("system", "planner"),
                            listOf(LlmClient.Message("user", "$prompt\n$lastObservation")),
                            planner.renderForPrompt(madePlan).orEmpty()
                        )
                    )
                    runCatchingCancellable { planRepo.save(sessionId, madePlan) }
                    logger.logInfo(
                        sessionId,
                        step,
                        "Planner: parallel plan ready (${madePlan.steps.size} steps) — applied for step $step"
                    )
                }
            }

            // MID-TASK USER STEERING (MobileRun-style QueuedUserMessage):
            // Poll for user corrections or steering injected while the agent is running.
            val midTaskMessage = sharedState.userMessageQueue.tryReceive().getOrNull()
            if (midTaskMessage != null) {
                logger.logInfo(sessionId, step, "Mid-task steering applied: $midTaskMessage")
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.USER,
                        content = "[Mid-task instruction]: $midTaskMessage",
                        timestamp = System.currentTimeMillis(),
                    )
                )
                _events.tryEmit(Event.PhaseChanged(sessionId, "📩 Applying instruction: ${midTaskMessage.take(30)}..."))
            }

            if (tuning.stepDelayMs > 0) delay(tuning.stepDelayMs)
            _events.tryEmit(Event.StepStarted(sessionId, step, maxSteps))

            // 1. OBSERVE
            val obsResult = resolveObservation(
                sessionId = sessionId,
                prompt = prompt,
                chatMode = chatMode,
                webSearchMode = webSearchMode,
                gameMode = gameMode,
                recentActions = recentActions,
                reusableObservation = reusableObservation,
                cfg = cfg,
                tuning = tuning
            )
            var observation = obsResult.observation
            var usedVision = obsResult.usedVision
            val isLikelyChatOnly = obsResult.isLikelyChatOnly
            reusableObservation = null
            lastObservation = observation

            plannerPlan = updatePlannerForMidTask(
                sessionId = sessionId,
                prompt = prompt,
                observation = observation,
                currentPlan = plannerPlan,
                midTaskMessage = midTaskMessage,
                cfg = cfg,
                tuning = tuning,
            )
            // PLANNER-PARALLEL: start the step-1 plan computation in the
            // background — it overlaps the main LLM call below. Only fires
            // when no plan exists yet (step 1, planner enabled, real
            // observation). The result is drained at the top of the next
            // loop iteration.
            if (plannerDeferred == null) {
                plannerDeferred = startPlannerForStep1(
                    prompt = prompt,
                    step = step,
                    observation = observation,
                    currentPlan = plannerPlan,
                    cfg = cfg,
                    tuning = tuning,
                    chatMode = chatMode,
                    gameMode = gameMode,
                )
            }

            // ACTION-MEMO REPLAY: this exact screen already produced a
            // verified successful action for this task — replay it directly
            // instead of burning an LLM round-trip to re-decide the same
            // thing. On success, reuse the post-action snapshot as the next
            // observation and skip the LLM for this iteration. Skipped when a
            // mid-task steering message just arrived — the goal may have
            // changed, so a memo recorded under the old goal is stale.
            if (midTaskMessage == null && !chatMode && !gameMode && !isLikelyChatOnly) {
                val memoPostSnap = tryMemoReplay(
                    sessionId = sessionId,
                    step = step,
                    observation = observation,
                    recentActions = recentActions,
                    plannerPlan = plannerPlan,
                    tuning = tuning,
                )
                if (memoPostSnap != null) {
                    reusableObservation = memoPostSnap
                    continue
                }
            }

            // Record observation
            episodeRecorder.recordStep(
                sessionId = sessionId,
                stepIndex = step,
                observation = observation,
                action = "observe",
                call = com.manticlaw.app.data.model.ToolCall(id = "", name = "observe", args = ""),
                verifyOk = true
            )

            // MULTI-TIER MEMORY WIRE-IN: persist this step's observation into
            // the in-memory short-term tier so retrieveRelevant can surface
            // recent cross-step context in the system prompt. Previously the
            // tier was never written by the agent loop (only cleared at
            // session end), so the whole in-memory memory system was dormant.
            if (!isLikelyChatOnly && observation.isNotBlank() &&
                !observation.contains("accessibility service not connected", ignoreCase = true)
            ) {
                runCatchingCancellable { multiTierMemory.addShortTerm(sessionId, observation) }
            }

            // Loop / stuck check
            checkUiLoop(sessionId, observation, gameMode, isLikelyChatOnly)

            // WEB SEARCH MODE: deterministically execute the web search on the
            // user's query BEFORE the LLM call and inject the results into
            // history. The answer is therefore always grounded in real search
            // results — even when the model wouldn't choose to call the search
            // tool (chat-only models, offline fallbacks, provider tool
            // rejections). (The block lives in a helper — inlining it pushed
            // runLoopInner past the JVM 64KB method limit.)
            if (webSearchMode && step == 1) {
                webSearchSources = executeWebSearchAndInject(sessionId, prompt, step)
            }

            // 2. THINK & ACT (LLM call)
            _events.tryEmit(
                Event.PhaseChanged(
                    sessionId,
                    when {
                        cfg.provider == com.manticlaw.app.data.prefs.LlmProvider.LITERT -> "⚡ Offline mode"
                        webSearchMode -> "Writing answer from search results..."
                        gameMode -> "🤖 Planning the next move..."
                        else -> "Calling AI..."
                    }
                )
            )
            val systemMsg = LlmClient.Message(
                role = "system",
                content = when {
                    webSearchMode -> buildWebSearchSystemPrompt(attachedImageDesc)
                    gameMode -> buildGameSystemPrompt(attachedImageDesc)
                    chatMode -> buildChatSystemPrompt(attachedImageDesc)
                    else -> buildAgenticSystemPrompt(
                        observation, recentActions, usedVision, sessionId, step, prompt, isLikelyChatOnly,
                        cachedPlanActions = cachedPlan?.actionSequence,
                        avoidanceHints = avoidanceHints,
                        plannerPlan = plannerPlan,
                        attachedImageDesc = attachedImageDesc,
                        outputSchema = outputSchema,
                    )
                }
            )
            val history = buildHistory(sessionId, systemMsg.content.length)
            _events.tryEmit(Event.PhaseChanged(sessionId, "Thinking..."))

            var thoughtBuilder = StringBuilder()
            var textBuilder = StringBuilder()
            var toolCallArgs = mutableMapOf<Int, StringBuilder>()
            var toolCallMeta = mutableMapOf<Int, Pair<String?, String?>>()
            var streamHadToolCall = false
            var streamHadText = false

            // HARD GUARANTEE: in CHAT and WEB_SEARCH MODES the LLM is never
            // offered tools, so it physically cannot trigger device actions,
            // search, or skills. (WEB_SEARCH already ran its own deterministic
            // search above; the model only writes the grounded answer.)
            val toolsDisabled = chatMode || webSearchMode || toolsDisabledSessions[sessionId] == true
            val effectiveTools = if (toolsDisabled) null else toolSpecs
            val effectiveToolChoice = if (toolsDisabled) null else "auto"

            val llmCallStartMs = System.currentTimeMillis()
            var realUsage: com.manticlaw.app.data.model.LlmUsage? = null
            try {
                val effectiveTimeout = if (tuning.adaptiveTimeout) adaptiveTimeoutMs else stepTimeoutMs
                val effectiveCfg = if (consecutiveMalformedCalls > 0) {
                    cfg.copy(temperature = (cfg.temperature + consecutiveMalformedCalls * 0.1f).coerceAtMost(1.0f))
                } else {
                    cfg
                }
                try {
                    val streamRes = collectLlmStream(
                        sessionId = sessionId,
                        step = step,
                        cfg = effectiveCfg,
                        systemMsg = systemMsg,
                        history = history,
                        effectiveTools = effectiveTools,
                        effectiveToolChoice = effectiveToolChoice,
                        effectiveTimeout = effectiveTimeout
                    )
                    thoughtBuilder = streamRes.thoughtBuilder
                    textBuilder = streamRes.textBuilder
                    toolCallArgs = streamRes.toolCallArgs
                    toolCallMeta = streamRes.toolCallMeta
                    realUsage = streamRes.realUsage
                    streamHadToolCall = streamRes.streamHadToolCall
                    streamHadText = streamRes.streamHadText
                } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                    if (!coroutineContext.isActive) throw e
                    // GRADUATED RECOVERY: one transient timeout shouldn't kill a
                    // 24-step session. Retry the same step once; only a second
                    // consecutive timeout fails the session.
                    if (!stepTimeoutRetried) {
                        stepTimeoutRetried = true
                        val warn = "Request timed out after ${effectiveTimeout / 1000}s — retrying this step once."
                        sessions.appendMessage(
                            sessionId,
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                role = ChatMessage.Role.SYSTEM,
                                content = warn,
                                timestamp = System.currentTimeMillis(),
                            )
                        )
                        _events.tryEmit(Event.Thought(sessionId, step, warn, isFinal = false))
                        step--
                        continue
                    }
                    failSession(
                        sessionId,
                        "Request timed out after ${effectiveTimeout / 1000}s twice in a row.",
                        realUsage ?: estimateUsage(systemMsg, history, thoughtBuilder.toString()),
                        step
                    )
                    return
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: com.manticlaw.app.data.llm.LlmException) {
                val msg = e.message.orEmpty()
                if (!toolsDisabled && (msg.contains("HTTP 400") || msg.contains("HTTP 422"))) {
                    Log.w(TAG, "Session $sessionId: provider rejected tools ($msg) — disabling tools, retrying without")
                    toolsDisabledSessions[sessionId] = true
                    sessions.appendMessage(
                        sessionId,
                        ChatMessage(
                            id = UUID.randomUUID().toString(),
                            role = ChatMessage.Role.SYSTEM,
                            content = "AI provider doesn't support tool-calling. Retrying in conversational mode (device automation may be limited).",
                            timestamp = System.currentTimeMillis(),
                        )
                    )
                    // The provider rejected the request outright — the model never
                    // answered, so the retry must not consume a step of the budget.
                    step--
                    continue
                }
                // STREAM-FALLBACK: a stream-level failure (network blip,
                // mid-stream parse error, provider hiccup) previously killed
                // the whole session even though a plain non-streaming request
                // would have succeeded. Retry the same step once with the
                // non-streaming path before giving up.
                if (!streamFallbackDone) {
                    streamFallbackDone = true
                    val note = "Streaming request failed (${e.message}); retrying with a non-streaming request."
                    sessions.appendMessage(
                        sessionId,
                        ChatMessage(
                            id = UUID.randomUUID().toString(),
                            role = ChatMessage.Role.SYSTEM,
                            content = note,
                            timestamp = System.currentTimeMillis(),
                        )
                    )
                    _events.tryEmit(Event.Thought(sessionId, step, note, isFinal = false))
                    step--
                    continue
                }
                failSession(
                    sessionId,
                    "Agent failed: ${e.message ?: "LLM error"}",
                    realUsage ?: estimateUsage(systemMsg, history, thoughtBuilder.toString()),
                    step
                )
                return
            } catch (e: Exception) {
                failSession(
                    sessionId,
                    "Agent failed: ${e.message ?: "LLM error"}",
                    realUsage ?: estimateUsage(systemMsg, history, thoughtBuilder.toString()),
                    step
                )
                return
            }

            val rawThought = thoughtBuilder.toString().trim()
            val rawText = textBuilder.toString().trim()
            val combinedOutput = when {
                rawText.isNotEmpty() && rawThought.isNotEmpty() -> "<thought>$rawThought</thought>\n$rawText"
                rawText.isNotEmpty() -> rawText
                else -> rawThought
            }
            val thought = combinedOutput
            _events.tryEmit(Event.Thought(sessionId, step, thought.ifBlank { "(empty response)" }, isFinal = true))

            // ADAPTIVE-TIMEOUT: record this step's LLM-call latency and update
            // the EMA. Clamps to [baseTimeout/3, baseTimeout*3] so a single
            // outlier can't shrink the timeout to near-zero or inflate it to
            // absurd values. Uses α=0.3 (30% weight on the new observation).
            if (tuning.adaptiveTimeout) {
                val latency = System.currentTimeMillis() - llmCallStartMs
                recentStepLatencies.addLast(latency)
                if (recentStepLatencies.size > 5) recentStepLatencies.removeFirst()
                val alpha = 0.3
                adaptiveTimeoutMs = ((1 - alpha) * adaptiveTimeoutMs + alpha * latency).toLong()
                val minTimeout = tuning.stepTimeoutMs / 3
                val maxTimeout = tuning.stepTimeoutMs * 3
                adaptiveTimeoutMs = adaptiveTimeoutMs.coerceIn(minTimeout, maxTimeout)
                Log.d(TAG, "adaptive timeout: latency=${latency}ms, new timeout=${adaptiveTimeoutMs}ms")
            }

            // Empty response guard: retry once (safety filters often produce a
            // one-off empty stream) before declaring the session dead.
            if (thought.isBlank() && !streamHadToolCall) {
                if (!emptyResponseRetried) {
                    emptyResponseRetried = true
                    val note = "The model returned an empty response (possibly a transient safety filter). Retrying once — if you cannot act on this request, reply with a final answer explaining the limitation."
                    sessions.appendMessage(
                        sessionId,
                        ChatMessage(
                            id = UUID.randomUUID().toString(),
                            role = ChatMessage.Role.SYSTEM,
                            content = note,
                            timestamp = System.currentTimeMillis(),
                        )
                    )
                    _events.tryEmit(Event.Thought(sessionId, step, note, isFinal = false))
                    step--
                    continue
                }
                failSession(
                    sessionId,
                    "The model returned an empty response twice in a row. This can happen with safety filters or content policies.",
                    realUsage ?: estimateUsage(systemMsg, history, thought),
                    step
                )
                return
            }

            // A genuinely useful response arrived — re-arm the one-shot retry
            // latches (placed AFTER the empty guard so an empty response cannot
            // reset its own latch and retry forever).
            stepTimeoutRetried = false
            emptyResponseRetried = false
            streamFallbackDone = false

            // LLM returned tool_call(s). Assemble them.
            val allIndices = (toolCallMeta.keys + toolCallArgs.keys).distinct().sorted()
            var toolCalls = allIndices.mapNotNull { index ->
                val meta = toolCallMeta[index]
                val tcId = meta?.first ?: UUID.randomUUID().toString()
                val tcName = meta?.second?.trim()?.ifBlank { null }
                val tcArgs = toolCallArgs[index]?.toString() ?: "{}"
                if (tcName != null) {
                    com.manticlaw.app.data.model.LlmToolCall(id = tcId, name = tcName, arguments = tcArgs)
                } else {
                    null
                }
            }

            // TEXT-ACTION FALLBACK & MALFORMED RECOVERY
            if (!streamHadToolCall || toolCalls.isEmpty()) {
                if (!chatMode && !isLikelyChatOnly) {
                    val outcome = parseFallbackActionsDetailed(
                        sessionId = sessionId,
                        step = step,
                        thought = thought,
                        malformedCallCount = consecutiveMalformedCalls,
                        malformedLimit = malformedCallLimit
                    )
                    if (outcome.isTerminalError) {
                        failSession(
                            sessionId,
                            outcome.errorMessage ?: "Malformed tool call error",
                            realUsage ?: estimateUsage(systemMsg, history, thought),
                            step
                        )
                        return
                    } else if (outcome.isMalformedRetry) {
                        consecutiveMalformedCalls++
                        recordUsage(sessionId, realUsage ?: estimateUsage(systemMsg, history, thought))
                        step--
                        continue
                    } else if (outcome.streamHadToolCall) {
                        consecutiveMalformedCalls = 0
                        toolCalls = outcome.toolCalls
                        streamHadToolCall = true
                        val note = "⚠ Model didn't emit structured tool calls — executing ${toolCalls.size} device action(s) from instructions."
                        sessions.appendMessage(
                            sessionId,
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                role = ChatMessage.Role.SYSTEM,
                                content = note,
                                timestamp = System.currentTimeMillis(),
                            )
                        )
                        _events.tryEmit(Event.Thought(sessionId, step, note, isFinal = false))
                    } else {
                        consecutiveMalformedCalls = 0
                    }
                }
            } else {
                consecutiveMalformedCalls = 0
            }

            // 3. ACT or DONE -- if no valid tool_call, it is a conversational reply -> done.
            if (!streamHadToolCall || toolCalls.isEmpty()) {
                val parsed = MessageContentParser.parse(thought, emptyList(), hasToolCalls = false)
                val finalContent = when {
                    parsed.mainText.isNotBlank() -> parsed.mainText
                    parsed.thought.isNotBlank() -> parsed.thought
                    else -> {
                        // TOOL-CALL-IN-REPLY FIX: when the raw stream is nothing
                        // but tool-call scaffolding (e.g. a web-search chat model
                        // reproducing `{"name": "web_search_duckduckgo", ...}` as
                        // text), never persist it verbatim — scrub it out.
                        MessageContentParser.scrubToolCallScaffolding(thought)
                            .ifBlank { "(empty response)" }
                    }
                }

                // GOAL VERIFICATION: an LLM-declared DONE after device actions is
                // checked by an independent judge BEFORE the reply is persisted or
                // the plan cache is written — a false DONE poisons the cache,
                // auto-skills and reflection labels. Skipped for pure chat, when
                // no actions were taken, and after one re-check (loop guard).
                // (Skipped in GAME MODE — open-ended goal, no verifiable target.)
                val actionsTaken = synchronized(recentActions) { recentActions.map { it.first } }
                if (!chatMode && !gameMode && actionsTaken.isNotEmpty() && !goalRecheckDone) {
                    val trajectory = learning.episodeTrajectory(sessionId)
                    val verified = runCatchingCancellable {
                        learning.verifyGoalAchieved(prompt, trajectory)
                    }.getOrDefault(true)
                    // COST-TRACKING: the judge call is untracked inside
                    // LearningEngine — funnel a chars/2 estimate so the
                    // dashboard reflects it.
                    recordUsage(
                        sessionId,
                        estimateUsage(
                            LlmClient.Message("system", "goal verifier"),
                            listOf(LlmClient.Message("user", "$prompt\n$trajectory")),
                            "YES/NO"
                        )
                    )
                    if (!verified) {
                        goalRecheckDone = true
                        val nudge = "Verification: the user's goal does not appear fully achieved yet. Continue with the next device action — do not reply conversationally until the task is complete."
                        sessions.appendMessage(
                            sessionId,
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                role = ChatMessage.Role.SYSTEM,
                                content = nudge,
                                timestamp = System.currentTimeMillis(),
                            )
                        )
                        _events.tryEmit(Event.Thought(sessionId, step, nudge, isFinal = false))
                        // COST-TRACKING: this step's LLM call already completed —
                        // funnel it so a looping goal-recheck doesn't lose tokens.
                        recordUsage(sessionId, realUsage ?: estimateUsage(systemMsg, history, thought))
                        continue
                    }
                }

                // DETERMINISTIC SOURCES (WEB SEARCH MODE): ChatGPT-search style —
                // the real result URLs are appended under the answer regardless
                // of whether the model cited them, so the user always sees where
                // the answer came from. Skipped if the model already wrote its
                // own Sources section. (Extracted to a helper — the inline block
                // pushed runLoopInner past the JVM 64KB method limit.)
                val finalWithSources = appendSearchSources(finalContent, webSearchSources, webSearchMode)
                val usage = realUsage ?: estimateUsage(systemMsg, history, thought)
                finishGoalSuccess(
                    sessionId = sessionId,
                    prompt = prompt,
                    completionText = finalWithSources,
                    thought = parsed.thought.takeIf { it.isNotBlank() },
                    usage = usage,
                    step = step,
                    recentActions = recentActions,
                    tuning = tuning,
                    gameMode = gameMode,
                )
                return
            }

            // Parse thought vs content so the UI can collapse the reasoning
            val parsedAssistant = MessageContentParser.parse(thought, emptyList(), hasToolCalls = true)
            val cleanContent = parsedAssistant.mainText
            val thoughtContent = parsedAssistant.thought.ifBlank { thought.takeIf { it.isNotBlank() }.orEmpty() }

            // Append assistant message WITH tool_calls (required by OpenAI spec).
            sessions.appendMessage(
                sessionId,
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatMessage.Role.ASSISTANT,
                    content = cleanContent,
                    timestamp = System.currentTimeMillis(),
                    thoughts = if (thoughtContent.isNotBlank()) listOf(thoughtContent) else emptyList(),
                    toolCalls = toolCalls.map {
                        ToolCall(
                            id = it.id,
                            name = it.name,
                            args = it.arguments,
                            result = "",
                            ok = true,
                            durationMs = 0L
                        )
                    },
                )
            )

            val toolOutcome = processToolCalls(
                sessionId = sessionId,
                step = step,
                prompt = prompt,
                observation = observation,
                gameMode = gameMode,
                tuning = tuning,
                cfg = cfg,
                toolCalls = toolCalls,
                recentActions = recentActions,
                initialPlan = plannerPlan,
                systemMsg = systemMsg,
                history = history,
                realUsage = realUsage,
                thought = thought,
                cachedPlan = cachedPlan,
                initialGoalRecheckDone = goalRecheckDone,
                initialRecoveryHintGiven = recoveryHintGiven,
                initialConsecutiveScrolls = consecutiveScrolls,
            )
            plannerPlan = toolOutcome.updatedPlan
            goalRecheckDone = toolOutcome.updatedGoalRecheckDone
            recoveryHintGiven = toolOutcome.updatedRecoveryHintGiven
            consecutiveScrolls = toolOutcome.updatedConsecutiveScrolls
            if (toolOutcome.newReusableObservation != null) {
                reusableObservation = toolOutcome.newReusableObservation
            }
            if (toolOutcome.isFinished) {
                return
            }
            if (toolOutcome.shouldContinue) {
                continue
            }

            // H-1/M-3 FIX: estimate LlmUsage from the actual prompt + completion
            // content lengths so the cost dashboard and the persisted
            // SessionEntity.tokenUsage reflect real usage. Previously this was
            // hardcoded `LlmUsage(0, 0, 0)`.
            val endOfStepUsage = realUsage ?: estimateUsage(systemMsg, history, thought)
            recordUsage(sessionId, endOfStepUsage)
            _events.tryEmit(Event.StepFinished(sessionId, step, endOfStepUsage))
            // BATCH-UPDATE: single DB write for step count + token usage + timestamp
            sessions.updateSessionStats(sessionId, stepDelta = 1, tokenDelta = endOfStepUsage.totalTokens)
            // Loop continues -- next iteration observes the post-action screen.
        }

        // Max steps reached.
        _events.tryEmit(Event.Failed(sessionId, "Max steps ($maxSteps) reached."))
        sessions.setStatus(sessionId, SessionStatus.FAILED)
        // PLAN-CACHE EVICTION: exhausting the step budget with a cached-plan hint
        // present means the trajectory did not replay to success.
        if (cachedPlan != null) {
            runCatching { learning.reportPlanReplayFailure(prompt) }
        }
        clearHistoryCache(sessionId)
        learning.clearLessonCache(sessionId)
        episodeRecorder.finish(sessionId, "FAILED")
        scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
    }

    private data class ProcessToolCallsOutcome(
        val isFinished: Boolean = false,
        val shouldContinue: Boolean = false,
        val updatedPlan: Planner.Plan? = null,
        val newReusableObservation: String? = null,
        val updatedGoalRecheckDone: Boolean = false,
        val updatedRecoveryHintGiven: Boolean = false,
        val updatedConsecutiveScrolls: Int = 0,
    )

    private suspend fun processToolCalls(
        sessionId: String,
        step: Int,
        prompt: String,
        observation: String,
        gameMode: Boolean,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
        cfg: com.manticlaw.app.data.prefs.ModelConfig,
        toolCalls: List<com.manticlaw.app.data.model.LlmToolCall>,
        recentActions: ArrayDeque<Pair<String, String>>,
        initialPlan: Planner.Plan?,
        systemMsg: LlmClient.Message,
        history: List<LlmClient.Message>,
        realUsage: com.manticlaw.app.data.model.LlmUsage?,
        thought: String,
        cachedPlan: com.manticlaw.app.agent.learning.LearningEngine.CachedPlan?,
        initialGoalRecheckDone: Boolean,
        initialRecoveryHintGiven: Boolean,
        initialConsecutiveScrolls: Int,
    ): ProcessToolCallsOutcome {
        var plannerPlan = initialPlan
        var goalRecheckDone = initialGoalRecheckDone
        var recoveryHintGiven = initialRecoveryHintGiven
        var consecutiveScrolls = initialConsecutiveScrolls
        var reusableObservation: String? = null

        val toolResults = coroutineScope {
            val nonParallelTools = setOf(
                DeviceToolSchema.TOOL_NAME,
                "open_url",
                "tap_element",
                "wait_for_element",
                "tap_element_visual",
                "select_text",
                "copy_to_clipboard",
                "read_clipboard",
                "find_elements",
                "undo_last_action",
                "take_photo",
                "run_macro",
                "ocr_read_screen",
                "auto_fill_form",
                "app_search",
                "bookmark_launch",
                "schedule_automation",
            )
            val hasSequentialTool = toolCalls.any { it.name in nonParallelTools }
            if (hasSequentialTool) {
                val list =
                    mutableListOf<Triple<com.manticlaw.app.data.model.LlmToolCall, com.manticlaw.app.agent.tools.AgenticToolRegistry.ToolResult, ToolCall>>()
                for (tc in toolCalls) {
                    list.add(executeSingleToolCall(sessionId, step, tc, tuning))
                }
                list
            } else {
                toolCalls.map { tc -> async { executeSingleToolCall(sessionId, step, tc, tuning) } }.awaitAll()
            }
        }

        // Process results sequentially for state-dependent logic (done check, stuck detection)
        for ((tc, result, call) in toolResults) {
            // If this was device_action with action=done, end the session.
            if (tc.name == DeviceToolSchema.TOOL_NAME) {
                val parsed = DeviceToolSchema.parse(tc.arguments)
                if (parsed.done) {
                    val actionsTaken = synchronized(recentActions) { recentActions.map { it.first } }
                    if (!gameMode && actionsTaken.isNotEmpty() && !goalRecheckDone) {
                        val trajectory = learning.episodeTrajectory(sessionId)
                        val verified = runCatchingCancellable {
                            learning.verifyGoalAchieved(prompt, trajectory)
                        }.getOrDefault(true)
                        recordUsage(
                            sessionId,
                            estimateUsage(
                                LlmClient.Message("system", "goal verifier"),
                                listOf(LlmClient.Message("user", "$prompt\n$trajectory")),
                                "YES/NO"
                            )
                        )
                        if (!verified) {
                            goalRecheckDone = true
                            val nudge = "Verification: the user's goal does not appear fully achieved yet. The 'done' was rejected — continue with the next device action."
                            sessions.appendMessage(
                                sessionId,
                                ChatMessage(
                                    id = UUID.randomUUID().toString(),
                                    role = ChatMessage.Role.SYSTEM,
                                    content = nudge,
                                    timestamp = System.currentTimeMillis(),
                                )
                            )
                            _events.tryEmit(Event.Thought(sessionId, step, nudge, isFinal = false))
                            return ProcessToolCallsOutcome(
                                shouldContinue = true,
                                updatedPlan = plannerPlan,
                                newReusableObservation = reusableObservation,
                                updatedGoalRecheckDone = goalRecheckDone,
                                updatedRecoveryHintGiven = recoveryHintGiven,
                                updatedConsecutiveScrolls = consecutiveScrolls,
                            )
                        }
                    }
                    val completionText = parsed.thought.ifBlank {
                        if (gameMode) "🎮 Game session finished." else "Task completed."
                    }
                    val endOfStepUsage = realUsage ?: estimateUsage(systemMsg, history, completionText)
                    finishGoalSuccess(
                        sessionId = sessionId,
                        prompt = prompt,
                        completionText = completionText,
                        thought = null,
                        usage = endOfStepUsage,
                        step = step,
                        recentActions = recentActions,
                        tuning = tuning,
                        gameMode = gameMode,
                    )
                    return ProcessToolCallsOutcome(isFinished = true)
                }
            }

            val currentFingerprint = episodeRecorder.fingerprint(observation)
            val sig = cleanActionSignature(tc.name, tc.arguments)
            val isScrollOrSwipe = sig.contains("swipe") || sig.contains("scroll") || sig.contains("drag")
            val loopThreshold = if (isScrollOrSwipe) 5 else 2
            val maxFailThreshold = if (isScrollOrSwipe) 9 else 5
            val stuckCount = recentActions.count { it.first == sig && it.second == currentFingerprint }

            // Dynamic re-planning on action failure with MobiAgent DiagnosisEngine.
            if (!result.success && isScreenModifyingTool(tc.name, tc.arguments)) {
                plannerPlan = handleFailureDiagnosisAndReplanning(
                    sessionId = sessionId,
                    step = step,
                    prompt = prompt,
                    observation = observation,
                    call = call,
                    stuckCount = stuckCount,
                    cfg = cfg,
                    tuning = tuning,
                    currentPlan = plannerPlan
                )
            }

            // 4. STUCK DETECTION -- same tool_call on same screen = stuck.
            if (!gameMode && stuckCount >= loopThreshold) {
                _events.tryEmit(Event.LoopDetected(sessionId))
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.SYSTEM,
                        content = "Loop detected: '$sig' repeated on the same screen. Try a different action.",
                        timestamp = System.currentTimeMillis(),
                    )
                )
                if (tuning.enablePlanner && plannerPlan != null) {
                    val failureReason = "Loop detected: action '$sig' repeated on same screen without progress"
                    val replanned = runCatchingCancellable {
                        planner.replan(cfg, prompt, observation, plannerPlan!!, failureReason)
                    }.getOrNull()
                    if (replanned != null) {
                        plannerPlan = replanned
                        recordUsage(
                            sessionId,
                            estimateUsage(
                                LlmClient.Message("system", "planner"),
                                listOf(LlmClient.Message("user", "$prompt\n$observation\n$failureReason")),
                                planner.renderForPrompt(replanned).orEmpty()
                            )
                        )
                        runCatchingCancellable { planRepo.save(sessionId, plannerPlan!!) }
                        logger.logInfo(
                            sessionId,
                            step,
                            "Planner: replanned after loop detection (${replanned.steps.size} steps remaining)"
                        )
                    }
                }
                if (stuckCount >= maxFailThreshold) {
                    if (!recoveryHintGiven) {
                        recoveryHintGiven = true
                        val triedList = recentActions.joinToString { it.first }.take(300)
                        val recovery = "RECOVERY HINT: action '$sig' has now repeated $stuckCount times on this screen without progress. " +
                            "Recent actions: $triedList. Change strategy completely — press back/home or re-launch the target app, " +
                            "or call find_elements to locate the correct element."
                        sessions.appendMessage(
                            sessionId,
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                role = ChatMessage.Role.SYSTEM,
                                content = recovery,
                                timestamp = System.currentTimeMillis(),
                            )
                        )
                        _events.tryEmit(Event.Thought(sessionId, step, recovery))
                    } else {
                        if (isStopRequested(sessionId)) {
                            _events.tryEmit(Event.Stopped(sessionId))
                            sessions.setStatus(sessionId, SessionStatus.STOPPED)
                            episodeRecorder.finish(sessionId, "STOPPED")
                            scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
                            return ProcessToolCallsOutcome(isFinished = true)
                        }
                        episodeRecorder.recordLoop(sessionId, step, observation, sig)
                        if (cachedPlan != null) {
                            runCatching { learning.reportPlanReplayFailure(prompt) }
                        }
                        failSession(
                            sessionId,
                            "Stuck: action '$sig' repeated $stuckCount times on the same screen.",
                            realUsage ?: estimateUsage(systemMsg, history, thought),
                            step
                        )
                        return ProcessToolCallsOutcome(isFinished = true)
                    }
                }
            }
            recentActions.addLast(sig to currentFingerprint)
            if (recentActions.size > 8) recentActions.removeFirst()

            val scrollActionType = if (tc.name == DeviceToolSchema.TOOL_NAME) {
                runCatching { DeviceToolSchema.parse(tc.arguments).action }.getOrNull()
            } else {
                null
            }
            val isScrollGesture = scrollActionType is com.manticlaw.app.agent.tools.DeviceAction.Scroll ||
                scrollActionType is com.manticlaw.app.agent.tools.DeviceAction.Swipe ||
                scrollActionType is com.manticlaw.app.agent.tools.DeviceAction.Drag
            val isWaitPause = scrollActionType is com.manticlaw.app.agent.tools.DeviceAction.Wait
            if (!gameMode && result.success && isScrollGesture) {
                consecutiveScrolls++
                if (consecutiveScrolls == 5) {
                    val scrollWarn = "You have scrolled $consecutiveScrolls times in a row without changing strategy. " +
                        "If you are searching for something specific, use scroll_to_element or find_elements instead of blind scrolling. " +
                        "If the page has ended or nothing is changing, stop scrolling and call done with a summary."
                    sessions.appendMessage(
                        sessionId,
                        ChatMessage(
                            id = UUID.randomUUID().toString(),
                            role = ChatMessage.Role.SYSTEM,
                            content = scrollWarn,
                            timestamp = System.currentTimeMillis(),
                        )
                    )
                    _events.tryEmit(Event.Thought(sessionId, step, scrollWarn, isFinal = false))
                } else if (consecutiveScrolls >= 8) {
                    if (isStopRequested(sessionId)) {
                        _events.tryEmit(Event.Stopped(sessionId))
                        sessions.setStatus(sessionId, SessionStatus.STOPPED)
                        episodeRecorder.finish(sessionId, "STOPPED")
                        scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
                        return ProcessToolCallsOutcome(isFinished = true)
                    }
                    val killMsg = "Stopped: $consecutiveScrolls consecutive scrolls with no progress. " +
                        "The app may not support scrolling here or the content never changes — re-launch the app, use scroll_to_element with a visible label, or try a different approach."
                    sessions.appendMessage(
                        sessionId,
                        ChatMessage(
                            id = UUID.randomUUID().toString(),
                            role = ChatMessage.Role.SYSTEM,
                            content = killMsg,
                            timestamp = System.currentTimeMillis(),
                        )
                    )
                    episodeRecorder.recordLoop(sessionId, step, observation, sig)
                    failSession(
                        sessionId,
                        "Agent failed: scroll-loop guard triggered after $consecutiveScrolls consecutive scrolls.",
                        realUsage ?: estimateUsage(systemMsg, history, thought),
                        step
                    )
                    return ProcessToolCallsOutcome(isFinished = true)
                }
            } else if (result.success && !isWaitPause) {
                consecutiveScrolls = 0
            }

            episodeRecorder.recordStep(sessionId, step, observation, sig, call, result.success)
            val outcome = if (result.success) {
                com.manticlaw.app.data.model.Lesson.LessonOutcome.SUCCESS
            } else {
                com.manticlaw.app.data.model.Lesson.LessonOutcome.FAILURE
            }
            runCatchingCancellable {
                learning.recordDirectLesson(
                    sessionId,
                    currentFingerprint,
                    sig,
                    outcome,
                )
            }

            if (!result.success) {
                val sanitizedError = piiMasker.maskAndTruncate(result.content, maxLength = 1000)
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.SYSTEM,
                        content = "Tool '${tc.name}' failed: $sanitizedError. Try a different approach.",
                        timestamp = System.currentTimeMillis(),
                    )
                )
            } else {
                if (!gameMode && isScreenModifyingTool(tc.name, tc.arguments)) {
                    val postSnap = runCatchingCancellable { scheduler.snapshot() }.getOrNull()
                    reusableObservation = postSnap
                    val detailedVerify = verifier.verifyLastDetailed(
                        sessionId,
                        com.manticlaw.app.data.model.ToolCall(id = tc.id, name = tc.name, args = tc.arguments),
                        postSnap
                    )
                    if (!detailedVerify.ok) {
                        val sysMsg = if (detailedVerify.reason == "misclick_or_dead_service") {
                            runCatching { selfHealing.checkAndHeal() }
                            "Warning: the accessibility service appears disconnected after '${tc.name}' — actions cannot reach the screen. Ask the user to re-enable it (Settings → Accessibility → Manticlaw), or answer from what you already know."
                        } else if (detailedVerify.reason == "no_screen_drift") {
                            "Warning: repeated identical screen state detected after '${tc.name}'. The agent appears stuck in a visual loop — try a different UI navigation path."
                        } else {
                            "Note: the screen did NOT change after '${tc.name}'. The action may not have had an effect — check the next observation and try a different approach."
                        }
                        sessions.appendMessage(
                            sessionId,
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                role = ChatMessage.Role.SYSTEM,
                                content = sysMsg,
                                timestamp = System.currentTimeMillis(),
                            )
                        )
                    }
                    if (detailedVerify.ok && postSnap != null) {
                        val stateFp = verifier.digestState(observation)
                        if (verifier.digestState(postSnap) != stateFp) {
                            actionMemo.getOrPut(sessionId) { mutableMapOf() }[stateFp] = tc.name to tc.arguments
                        }
                    }
                }
                if (result.success && isScreenModifyingTool(tc.name, tc.arguments)) {
                    val nextIntent = plannerPlan?.nextStep?.intent
                    if (nextIntent == null || planStepPlausiblyDone(nextIntent, tc.name, tc.arguments)) {
                        plannerPlan?.markNextStepDone()
                        if (plannerPlan != null) {
                            runCatchingCancellable { planRepo.save(sessionId, plannerPlan!!) }
                        }
                    }
                }
            }
        }

        if (plannerPlan?.isComplete == true) {
            val planSteps = plannerPlan!!.steps.size
            finishGoalSuccess(
                sessionId = sessionId,
                prompt = prompt,
                completionText = "Task complete — all $planSteps plan steps verified done.",
                thought = "Final plan step verified successfully; ended without a closing LLM call.",
                usage = realUsage ?: estimateUsage(systemMsg, history, thought),
                step = step,
                recentActions = recentActions,
                tuning = tuning,
                gameMode = gameMode,
            )
            return ProcessToolCallsOutcome(isFinished = true)
        }

        return ProcessToolCallsOutcome(
            isFinished = false,
            shouldContinue = false,
            updatedPlan = plannerPlan,
            newReusableObservation = reusableObservation,
            updatedGoalRecheckDone = goalRecheckDone,
            updatedRecoveryHintGiven = recoveryHintGiven,
            updatedConsecutiveScrolls = consecutiveScrolls,
        )
    }

/**
     * TIMED-SCROLL GATE: returns true when [prompt] is an exact timed-scroll
     * request and the fast path handled it (launching the app if named, then
     * running the zero-LLM scroll loop). Returns false when the prompt is not a
     * scroll request, or when a named app could not be launched (the caller then
     * falls through to the LLM loop, which sees the launch failure and recovers).
     */
    private suspend fun tryTimedScrollFastPath(sessionId: String, prompt: String): Boolean {
        val req = parseScrollRequest(prompt) ?: return false
        val app = req.appName
        val ready = if (app != null) {
            val launched = runCatchingCancellable { scheduler.launchAppByName(app) }.getOrDefault(false)
            if (!launched) {
                logger.logInfo(sessionId, 0, "scroll fast-path: could not launch '$app' — falling back to agent loop")
            } else {
                // Give the feed a moment to render before the first scroll.
                delay(1500)
            }
            launched
        } else {
            true
        }
        if (!ready) return false
        runTimedScrollLoop(sessionId, req, app)
        return true
    }

/**
     * TIMED-SCROLL LOOP: deterministic, zero-LLM scrolling for the "scroll X for
     * N seconds" fast path. Swipes the feed every [TIMED_SCROLL_INTERVAL_MS] until
     * the requested duration elapses, the user stops, or the screen rejects too
     * many consecutive gestures (a11y service disconnected). Records one step and
     * one completed message; no tokens are consumed.
     */
    private suspend fun runTimedScrollLoop(sessionId: String, req: ScrollRequest, app: String?) {
        _events.tryEmit(Event.StepStarted(sessionId, 1, 1))
        val target = app ?: "the current screen"
        val dir = req.direction
        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.SYSTEM,
                content = "🔁 Timed scroll: scrolling $dir on $target for ${req.durationSeconds}s (zero-token loop).",
                timestamp = System.currentTimeMillis(),
            )
        )
        _events.tryEmit(
            Event.PhaseChanged(
                sessionId,
                "Scrolling $dir on $target for ${req.durationSeconds}s..."
            )
        )
        val deadline = System.currentTimeMillis() + req.durationSeconds * 1000L
        var scrollCount = 0
        var consecutiveFailures = 0
        while (System.currentTimeMillis() < deadline) {
            if (isStopRequested(sessionId)) {
                val stoppedMsg = "Stopped scrolling $target after $scrollCount scrolls (user stop)."
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.SYSTEM,
                        content = stoppedMsg,
                        timestamp = System.currentTimeMillis(),
                    )
                )
                _events.tryEmit(Event.Stopped(sessionId))
                sessions.setStatus(sessionId, SessionStatus.STOPPED)
                episodeRecorder.finish(sessionId, "STOPPED")
                scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
                return
            }
            val ok = runCatchingCancellable {
                scheduler.dispatch(com.manticlaw.app.agent.tools.DeviceAction.Scroll(dir, amount = 0.35f))
            }.getOrDefault(false)
            if (ok) {
                scrollCount++
                consecutiveFailures = 0
            } else {
                consecutiveFailures++
                if (consecutiveFailures >= 3) {
                    val reason = scheduler.lastDispatchFailure()
                        ?: "gesture rejected (accessibility service may be disconnected)"
                    val failMsg = "⚠ Timed scroll stopped: $reason after $scrollCount successful scrolls."
                    sessions.appendMessage(
                        sessionId,
                        ChatMessage(
                            id = UUID.randomUUID().toString(),
                            role = ChatMessage.Role.SYSTEM,
                            content = failMsg,
                            timestamp = System.currentTimeMillis(),
                        )
                    )
                    _events.tryEmit(Event.Failed(sessionId, failMsg))
                    sessions.setStatus(sessionId, SessionStatus.FAILED)
                    episodeRecorder.finish(sessionId, "FAILED")
                    scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
                    return
                }
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining > 0) delay(minOf(TIMED_SCROLL_INTERVAL_MS, remaining))
        }
        val doneText = "Done — scrolled $dir $scrollCount times through $target over ${req.durationSeconds}s."
        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.ASSISTANT,
                content = doneText,
                timestamp = System.currentTimeMillis(),
            )
        )
        val zeroUsage = LlmUsage(0, 0, 0)
        _events.tryEmit(Event.StepFinished(sessionId, 1, zeroUsage))
        sessions.updateSessionStats(sessionId, stepDelta = 1, tokenDelta = 0)
        _events.tryEmit(Event.Completed(sessionId, doneText))
        sessions.setStatus(sessionId, SessionStatus.DONE)
        clearHistoryCache(sessionId)
        learning.clearLessonCache(sessionId)
        episodeRecorder.finish(sessionId, "DONE")
        scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
    }

/** Mark a session as FAILED with a diagnostic message. */
    private suspend fun failSession(
        sessionId: String,
        errorMsg: String,
        usage: com.manticlaw.app.data.model.LlmUsage? = null,
        step: Int = 0,
    ) {
        // STOP-AWARE FAILURE: a user stop racing a failure verdict must land
        // as STOPPED, not FAILED — previously failSession ignored
        // isStopRequested, so a Stop tapped during the kill window produced a
        // red FAILED banner and a FAILED episode label for a session the user
        // deliberately interrupted.
        if (isStopRequested(sessionId)) {
            _events.tryEmit(Event.Stopped(sessionId))
            sessions.setStatus(sessionId, SessionStatus.STOPPED)
            episodeRecorder.finish(sessionId, "STOPPED")
            scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
            return
        }
        // COST-TRACKING: funnel the in-flight step's tokens — the caller
        // passes the usage observed before the failure so the cost dashboard
        // doesn't lose the last LLM call. With a step index, emit the step
        // lifecycle too so the UI counters (steps / session tokens) end at
        // their true values instead of one step short.
        if (usage != null) {
            recordUsage(sessionId, usage)
            if (step > 0) {
                _events.tryEmit(Event.StepFinished(sessionId, step, usage))
                sessions.updateSessionStats(sessionId, stepDelta = 1, tokenDelta = usage.totalTokens)
            }
        }
        val cleanError = if (errorMsg.startsWith(
                "Agent failed:",
                ignoreCase = true
            )
        ) {
            errorMsg
        } else {
            "Agent failed: $errorMsg"
        }
        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.SYSTEM,
                content = cleanError,
                timestamp = System.currentTimeMillis(),
            )
        )
        _events.tryEmit(Event.Failed(sessionId, errorMsg))
        sessions.setStatus(sessionId, SessionStatus.FAILED)
        learning.clearLessonCache(sessionId)
        episodeRecorder.finish(sessionId, "FAILED")
        scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
    }

/**
     * Build the system prompt for the agentic loop. Much simpler than the old
     * prompt because tools are declared via the `tools` parameter natively.
     */
/**
     * ATTACHED-IMAGE support: resolve an `[attached_image: <uri>]` marker in the
     * prompt, read the photo bytes, and ask the VLM to describe it. Returns the
     * description (or null when there is no marker / the read or VLM call fails).
     */
    private suspend fun describeAttachedImage(prompt: String): String? {
        val marker = ATTACHED_IMAGE_MARKER.find(prompt) ?: return null
        val uri = android.net.Uri.parse(marker.groupValues[1].trim())
        val png = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull() ?: return null
        if (png.isEmpty()) return null
        val desc = runCatchingCancellable {
            vlm.describe(png, "Describe this image concisely — it was attached by the user in a chat message.")
        }.getOrNull()
        return desc?.takeIf { it.isNotBlank() }
    }

    private val ATTACHED_IMAGE_MARKER = Regex("""\[attached_image:\s*([^\]]+)\]""")

/**
     * System prompt for PURE CHAT mode ([RunMode.CHAT]): a normal ChatGPT-style
     * conversational assistant. No tools, no device access, no screen
     * observation, no learning/RAG injections. Still honors the user's custom
     * system prompt if one is set in Settings.
     */
    internal suspend fun buildChatSystemPrompt(attachedImageDesc: String? = null): String = buildString {
        val customPrompt = runCatching { settings.uiPrefs.first().customSystemPrompt }.getOrDefault("")
        if (customPrompt.isNotBlank()) {
            appendLine()
            appendLine("=== USER CUSTOM INSTRUCTIONS ===")
            appendLine(customPrompt)
            appendLine("===============================")
            appendLine()
        }
        if (!attachedImageDesc.isNullOrBlank()) {
            appendLine("=== USER-ATTACHED IMAGE ===")
            appendLine("The user attached a photo. VLM description: $attachedImageDesc")
            appendLine("Answer the user's message taking this image into account.")
            appendLine("===========================")
            appendLine()
        }
        appendLine("You are Manticlaw, an edge-native multimodal AI assistant.")
        appendLine("You are in CHAT mode: respond conversationally to the user, like a normal chatbot.")
        appendLine(
            "You have NO tools and NO device access in this mode — you cannot tap, launch apps, search the web, schedule tasks, or observe the screen."
        )
        appendLine(
            "Answer with plain text only. Be concise, direct, and helpful. Reply directly to the user without internal monologue or meta-commentary (do NOT narrate 'The user said...', 'I should respond...'). If you need internal chain-of-thought, place it inside <thought>...</thought> tags."
        )
    }

    internal suspend fun buildWebSearchSystemPrompt(attachedImageDesc: String? = null): String = buildString {
        val customPrompt = runCatching { settings.uiPrefs.first().customSystemPrompt }.getOrDefault("")
        if (customPrompt.isNotBlank()) {
            appendLine()
            appendLine("=== USER CUSTOM INSTRUCTIONS ===")
            appendLine(customPrompt)
            appendLine("===============================")
            appendLine()
        }
        if (!attachedImageDesc.isNullOrBlank()) {
            appendLine("=== USER-ATTACHED IMAGE ===")
            appendLine("The user attached a photo. VLM description: $attachedImageDesc")
            appendLine("Answer the user's message taking this image into account.")
            appendLine("===========================")
            appendLine()
        }
        appendLine(
            "You are Manticlaw, an advanced AI search assistant grounded in live web data (like ChatGPT Search and Perplexity)."
        )
        appendLine("You are in WEB SEARCH mode.")
        appendLine(
            "A live real-time web search for the user's query was ALREADY executed and its results are in the conversation as the tool result immediately above."
        )
        appendLine()
        appendLine("CRITICAL INSTRUCTIONS FOR DELIVERING A TOP-TIER AI SEARCH EXPERIENCE:")
        appendLine(
            "1. Comprehensive Written Summaries & Synthesis: Directly answer the user's question with substantive, well-written paragraphs and bulleted takeaways based on the search results. When asked for news or current events, summarize the actual news stories, developments, and headlines in full detail. NEVER just output a list of news portal links, homepages, or generic links. Always write out the content."
        )
        appendLine(
            "2. Clear Markdown Structure: Group news and findings into clean sections using Markdown headers (##, ###), bullet points, and bold keywords."
        )
        appendLine(
            "3. Inline Clickable Citations: Wherever you present facts or claims from a search result, cite the source inline using clickable Markdown links in the format [Source Name](URL)."
        )
        appendLine(
            "4. Sources Section: Conclude the response with a '### Sources' section listing the referenced source articles as clickable bullet points: - [Article Title](URL)."
        )
        appendLine(
            "5. Tone & Style: Be objective, concise, and direct. Do not include conversational filler like 'Based on the search results...'—dive straight into the structured written findings."
        )
        appendLine(
            "6. Fallback: If the search results returned an error or are empty, explicitly state that live search was unavailable and provide the best available answer from knowledge."
        )
    }

    internal suspend fun buildGameSystemPrompt(attachedImageDesc: String? = null): String = buildString {
        val customPrompt = runCatching { settings.uiPrefs.first().customSystemPrompt }.getOrDefault("")
        if (customPrompt.isNotBlank()) {
            appendLine()
            appendLine("=== USER CUSTOM INSTRUCTIONS ===")
            appendLine(customPrompt)
            appendLine("===============================")
            appendLine()
        }
        if (!attachedImageDesc.isNullOrBlank()) {
            appendLine("=== USER-ATTACHED IMAGE ===")
            appendLine("The user attached a photo. VLM description: $attachedImageDesc")
            appendLine("Answer the user's message taking this image into account.")
            appendLine("===========================")
            appendLine()
        }
        appendLine("You are Manticlaw, an edge-native multimodal Android agent.")
        appendLine("You are in GAME MODE: the game is already launched and running on the device.")
        appendLine(
            "Each step gives you a VLM description of the current game screen (the game is a canvas with no UI tree, so this description is your only observation)."
        )
        appendLine("Key tools (full schemas are provided with each call):")
        appendLine(
            "- device_action: tap(x,y), swipe(x1,y1,x2,y2), drag, back, home, screenshot, done — coordinates come from the VLM description"
        )
        appendLine("- take_photo / ocr_read_screen: extra vision help when needed")
        appendLine()
        appendLine("Rules:")
        appendLine(
            "- Play the game: plan a move from the VLM description, execute ONE gesture per turn, then observe the new screen."
        )
        appendLine(
            "- Swipes and repeated taps are normal in games — do NOT apologize or stop just because the screen looks similar."
        )
        appendLine(
            "- Use drag/swipe gestures for tile/ball/obstacle games and precise taps for button games (piano tiles, 2048 arrows)."
        )
        appendLine(
            "- Never call done while the game is still playable. Call done ONLY when the game is over (game over screen, no moves left) and put a short summary in the 'thought' field."
        )
        appendLine(
            "- If the VLM description shows a menu, ad, or 'play' button, tap the correct button to start/continue the game."
        )
        appendLine("- Be concise. No markdown in replies.")
    }

    internal suspend fun buildAgenticSystemPrompt(
        observation: String,
        recent: ArrayDeque<Pair<String, String>>,
        usedVision: Boolean,
        sessionId: String,
        step: Int,
        prompt: String,
        isChatOnly: Boolean,
        cachedPlanActions: List<String>? = null,
        avoidanceHints: String? = null,
        plannerPlan: Planner.Plan? = null,
        attachedImageDesc: String? = null,
        outputSchema: OutputSchema? = null,
    ): String = buildString {
        val customPrompt = runCatching { settings.uiPrefs.first().customSystemPrompt }.getOrDefault("")
        if (customPrompt.isNotBlank()) {
            appendLine()
            appendLine("=== USER CUSTOM INSTRUCTIONS ===")
            appendLine(customPrompt)
            appendLine("===============================")
            appendLine()
        }
        if (plannerPlan != null) {
            val planPrompt = planner.renderForPrompt(plannerPlan)
            if (!planPrompt.isNullOrBlank()) {
                appendLine(planPrompt)
                appendLine()
            }
        }
        // SKILL-PERF: inject the matched skill's SKILL.md instructions.
        // Previously skill CONTENT was never read — tools were gated by skill
        // enabled-state, but the learned step-by-step procedure (auto-created
        // from successful episodes) never reached the LLM, so every run
        // re-planned from scratch. Cached per session like semantic RAG.
        val cachedSkillMatch = skillMatchCache[sessionId]
        val matchedSkill = if (cachedSkillMatch != null && cachedSkillMatch.first == prompt) {
            cachedSkillMatch.second
        } else {
            matchSkill(prompt).also { skillMatchCache[sessionId] = prompt to it }
        }
        if (matchedSkill != null && matchedSkill.content.isNotBlank()) {
            appendLine("=== ACTIVE SKILL GUIDANCE: ${matchedSkill.name} ===")
            appendLine(matchedSkill.content)
            appendLine("===================================================")
            appendLine()
        }
        val fgPkg = runCatching { scheduler.foregroundPackage() }.getOrNull()
        val appCard = fgPkg?.let { appCardLoader.loadCard(it) }
        if (!appCard.isNullOrBlank()) {
            appendLine("=== APP GUIDANCE ($fgPkg) ===")
            appendLine(appCard)
            appendLine("=============================")
            appendLine()
        }
        val userPrefs = runCatching { userProfileStore.getRelevant(prompt) }.getOrDefault(emptyList())
        if (userPrefs.isNotEmpty()) {
            append(userProfileStore.formatForPrompt(userPrefs))
        }
        val experiences = fgPkg?.let { pkg -> runCatching {
            experienceStore.findSimilar(prompt, pkg)
        }.getOrDefault(emptyList()) } ?: emptyList()
        if (experiences.isNotEmpty()) {
            append(experienceStore.formatForPrompt(experiences))
        }
        appendLine("You are Manticlaw, an edge-native multimodal Android agent with self-learning.")
        appendLine("You can answer questions conversationally AND automate the device when asked.")
        appendLine("You have access to tools -- use them for any device automation or data lookup.")
        appendLine(
            "For conversational questions (explanations, advice, summaries), respond with text only (no tool call)."
        )
        appendLine(
            "For device automation tasks (open apps, tap buttons, scroll, search gallery), use the appropriate tool."
        )
        appendLine(
            "When the task is complete, call the device_action tool with action='done' and put your final answer in the 'thought' field."
        )
        appendLine()
        appendLine("Key tools (full schemas are provided with each call):")
        appendLine(
            "- device_action: launch (accepts app NAMES like 'camera'/'youtube' — auto-resolved), tap(x,y), swipe, scroll(direction, durationSeconds) [pass durationSeconds e.g. 60 to continuously scroll for a duration], type, back, home, screenshot, done"
        )
        appendLine("- tap_element: tap a button/label by visible text (preferred over coordinates)")
        appendLine("- web_search_duckduckgo / searxng_search: fast real-time web search & latest info without browser")
        appendLine("- read_webpage: convert any URL into clean markdown article text without opening a browser")
        appendLine("- arxiv_search: academic papers & scientific summaries; wikipedia_lookup: encyclopedia facts")
        appendLine("- get_weather: real-time global weather conditions and 3-day forecasts")
        appendLine("- gallery_*: photo search/recent; scheduled_automation: recurring tasks")
        appendLine(
            "- device_stats: battery level/charging, storage, RAM, screen, network — read device status DIRECTLY, never by opening the Settings app or navigating the device UI"
        )
        appendLine(
            "- read_notifications: list the currently active notifications WITHOUT opening the notification shade or any app"
        )
        appendLine()
        appendLine("Rules:")
        appendLine(
            "- For conversational questions and replies: Reply directly and concisely to the user. Never include raw internal monologue or meta-commentary in your final answer (do not write 'The user said...', 'I should reply...'). If you need to think step-by-step, wrap your internal reasoning in <thought>...</thought> tags."
        )
        appendLine("- Be concise. No markdown in conversational replies.")
        appendLine("- For multi-step tasks, call one tool per turn, observe the result, then decide the next step.")
        appendLine("- If a tool fails, read the error message and try a different approach.")
        appendLine("- Never repeat a failed action more than twice.")
        appendLine("- Prefer opening apps with device_action launch (by name) over navigating the launcher.")
        appendLine(
            "- Prefer tap_element over raw tap(x,y) — it targets by text and cannot miss-coordinate. Elements in the observation are addressed by [#N] index or exact text."
        )
        appendLine(
            "- When several elements share one label, tap_element lists the candidates and expects an 'index' — pick the right one instead of guessing."
        )
        appendLine(
            "- When looking for a known label that is NOT visible (long lists, settings), call scroll_to_element instead of repeated scrolls."
        )
        appendLine(
            "- To submit a filled-in field (search box, chat input), use device_action action=enter; for press-and-hold use long_press; to pause for loading content use wait."
        )
        appendLine(
            "- For shopping/purchasing tasks (e.g. Amazon, Flipkart): launch app -> tap search -> type product and enter -> tap matching product -> scroll down on product page to find 'Buy Now' (for single item immediate purchase) or 'Add to Cart' -> at final order review/payment screen, stop and summarize for user confirmation."
        )
        appendLine(
            "- Model config, provider, and webhook config CANNOT be changed by you -- the user configures these in Settings."
        )
        appendLine()

        // PLAN-CACHING: inject proven action sequence from past successful sessions
        if (cachedPlanActions != null && cachedPlanActions.isNotEmpty()) {
            appendLine("---- Proven Plan (from successful past sessions) ----")
            appendLine("The following ${cachedPlanActions.size}-step action sequence succeeded for a similar goal:")
            cachedPlanActions.forEachIndexed { i, action ->
                appendLine("${i + 1}. $action")
            }
            appendLine("Consider following this trajectory. Adapt if the screen context differs.")
            appendLine()
        }

        // NEGATIVE-LEARNING: inject avoidance hints for known-bad actions
        if (avoidanceHints != null) {
            appendLine(avoidanceHints)
        }

        // Inject lessons from past sessions.
        val fingerprint = episodeRecorder.fingerprint(observation)
        val cached = lastLessonCache[sessionId]
        val lessons = if (cached != null && cached.first == fingerprint) {
            cached.second
        } else {
            val fresh = runCatchingCancellable {
                learning.lessonsForPrompt(
                    fingerprint,
                    sessionId = sessionId
                )
            }.getOrNull()
            lastLessonCache[sessionId] = fingerprint to fresh
            fresh
        }
        if (lessons != null && lessons.isNotBlank()) {
            appendLine(lessons)
            val lessonCount = Regex("\\[(AVOID|USE|LOOP|NOTE)\\b").findAll(lessons).count()
            if (lessonCount > 0) _events.tryEmit(Event.LessonsApplied(sessionId, step, lessonCount))
        }

        // Inject semantic RAG long-term memory.
        // RAG-SPEED: cached per session keyed on the goal prompt. Long-term
        // memory relevance doesn't change between steps of the same task, yet
        // the old `"$prompt $observation"` query re-embedded / re-scanned the
        // index on EVERY step (100s of ms per step with an on-device embedding
        // model). Searching on the goal only — the observation adds screen
        // noise to a long-term-facts query — and reusing the result across
        // steps removes that per-step cost entirely.
        val cachedRag = semanticSearchCache[sessionId]
        val searchResults = if (cachedRag != null && cachedRag.first == prompt) {
            cachedRag.second
        } else {
            semanticSearch.search(prompt, k = 10).also {
                semanticSearchCache[sessionId] = prompt to it
            }
        }
        if (!searchResults.isNullOrEmpty()) {
            appendLine("---- Relevant Long-term Memory & Facts (Semantic RAG) ----")
            searchResults.forEach { res ->
                appendLine("- ${res.content}")
            }
            appendLine()
        } else {
            val pinned = memoryRepo.entries.value.filter { it.pinned }.take(5)
            if (pinned.isNotEmpty()) {
                appendLine("---- Pinned Memory & Facts ----")
                pinned.forEach { entry ->
                    appendLine("- ${entry.kind}: ${entry.content}")
                }
                appendLine()
            }
        }

        // MULTI-TIER MEMORY WIRE-IN: surface recent short-term/working tier
        // context (observations + extracted working facts for this session)
        // alongside the long-term RAG block above. Previously retrieveRelevant
        // had no production callers — the in-memory tiers were written but
        // never read.
        val tierMemories = runCatchingCancellable {
            multiTierMemory.retrieveRelevant(sessionId, "$prompt $observation", limit = 5)
        }.getOrDefault(emptyList())
        if (tierMemories.isNotEmpty()) {
            appendLine("---- Recent Session Memory (short-term context) ----")
            tierMemories.forEach { mem ->
                appendLine("- [${mem.tier}] ${mem.content}")
            }
            appendLine()
        }

        // USER-ATTACHED IMAGE (chat composer photo / gallery attachment).
        if (!attachedImageDesc.isNullOrBlank()) {
            appendLine("=== USER-ATTACHED IMAGE ===")
            appendLine("The user attached a photo. VLM description: $attachedImageDesc")
            appendLine("===========================")
            appendLine()
        }

        // Observation.
        if (isChatOnly) {
            appendLine(
                "(No screen observation -- this is a conversational turn. Answer directly without device actions.)"
            )
        } else {
            if (usedVision) {
                appendLine(
                    "Current screen observation (from VLM vision fallback -- coordinates are approximate):"
                )
            } else {
                appendLine("Current screen observation (from accessibility tree; blank if service is off):")
            }
            appendLine(observation.ifBlank { "(no screen observation)" })
        }
        if (recent.isNotEmpty()) {
            appendLine()
            appendLine("Recent actions (avoid repeating failed ones):")
            recent.takeLast(6).forEach { appendLine("- ${it.first}") }
        }
        if (outputSchema != null) {
            appendLine()
            appendLine(outputSchema.toSystemPromptAppendix())
        }
    }

/**
     * Coroutine-context element carrying the session id on whose behalf a tool
     * dispatch runs — see [com.manticlaw.app.agent.tools.DispatchSessionId]
     * (shared with AccessibilityExecutor for per-session failure reasons).
     */

/**
     * PERF-FIX (slow agent response): per-session cache of the last
     * (fingerprint, lessons) pair returned by [LearningEngine.lessonsForPrompt].
     * Avoids re-querying Room when the fingerprint hasn't changed (common on
     * chat-only turns where the observation is the empty string both times
     * buildSystemPrompt is called, and on retries within the same step).
     */
    private val lastLessonCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String?>>()

    /**
     * RAG-SPEED: per-session cache of the last (goal prompt, semantic-RAG
     * results) pair from [SemanticSearchEngine.search]. The long-term memory
     * lookup runs once per task instead of once per step — the index and the
     * goal don't change mid-run, so per-step re-searching only burned time
     * (embedding inference or an O(n) index scan) for identical results.
     */
    private val semanticSearchCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<String, List<com.manticlaw.app.memory.SemanticSearchEngine.SearchResult>?>>()

    /**
     * ACTION MEMO (in-session): per-session map of state fingerprint ->
     * (toolName, args) for the last VERIFIED successful screen-modifying
     * action. When the same screen recurs (a common pattern — wrong branch,
     * popped back, re-navigated), the action is replayed with zero LLM
     * calls. Only entries whose action provably changed the screen are
     * stored; entries that fail on replay are evicted immediately.
     */
    private val actionMemo = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, Pair<String, String>>>()

    /** Cap counter: [MAX_MEMO_REPLAYS_PER_SESSION] per session. */
    private val memoReplayCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /**
     * SKILL-PERF: per-session cache of the last (goal prompt, matched skill)
     * from [matchSkill]. Mirrors the semantic-RAG cache — the goal doesn't
     * change mid-run, so re-running the matcher on every step only wastes
     * string work.
     */
    private val skillMatchCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<String, com.manticlaw.app.data.model.Skill?>>()

    /** Cap counter: [MAX_SKILL_REPLAYS_PER_SESSION] full-trajectory replays per session. */
    private val skillReplayCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()

/**
     * FIX (openai-compat agent failed): per-session flag marking the active
     * provider as NOT supporting the OpenAI `tools` parameter. Set when the
     * structured-tools streaming call returns HTTP 400 or 422 (the standard
     * "I don't understand this field" codes) — once set, subsequent steps in
     * the same session skip the structured-tools path entirely and use the
     * plain streaming path (which sends no `tools` array).
     *
     * This is per-session (not global) because the user may switch providers
     * between sessions — a session started against Ollama (no tools support)
     * shouldn't disable tools for a later session against GLM (tools supported).
     *
     * Cleared in [clearHistoryCache] when the session ends.
     */
    private val toolsDisabledSessions = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

/**
     * H-1/M-3 FIX: estimate LlmUsage for the streaming path. The original code
     * hardcoded `LlmUsage(0, 0, 0)` on every StepFinished emission, which made
     * the ChatViewModel cost dashboard (`_sessionTokens`) and the persisted
     * `SessionEntity.tokenUsage` always show 0. This helper mirrors the
     * `estimateUsage` contract locked in by [AgentLoopBugsTest]:
     *   - completionTokens ≈ thought.length / 2
     *   - promptTokens     ≈ (systemMsg + history).sumOf { content.length } / 2
     *   - totalTokens      = promptTokens + completionTokens
     *
     * The 1-token-per-2-chars heuristic is the same one used by the OpenAI
     * tokenizer's "characters ≈ 0.5 tokens" rule of thumb. It's approximate —
     * the actual count depends on the model's BPE vocabulary — but it's far
     * better than zero for cost-tracking and budget-enforcement purposes.
     */
    internal fun estimateUsage(
        systemMsg: LlmClient.Message,
        history: List<LlmClient.Message>,
        thought: String,
    ): LlmUsage {
        val completionEstimate = (thought.length / 2).toLong()
        val promptChars = (listOf(systemMsg) + history).sumOf { it.content.length }
        val promptEstimate = (promptChars / 2).toLong()
        return LlmUsage(
            promptTokens = promptEstimate,
            completionTokens = completionEstimate,
            totalTokens = promptEstimate + completionEstimate,
        )
    }

    private suspend fun buildHistory(sessionId: String, systemPromptChars: Int = 0): List<LlmClient.Message> {
        val session = sessions.getByIdSnapshot(sessionId) ?: return emptyList()
        val rawList = mutableListOf<LlmClient.Message>()

        for (msg in session.messages) {
            val toolCalls = msg.toolCalls.takeIf { it.isNotEmpty() }
                ?.map { com.manticlaw.app.data.model.LlmToolCall(id = it.id, name = it.name, arguments = it.args) }
            val role = when (msg.role) {
                ChatMessage.Role.SYSTEM -> "user"
                ChatMessage.Role.USER -> "user"
                ChatMessage.Role.ASSISTANT -> "assistant"
                ChatMessage.Role.TOOL -> "tool"
            }
            val content = if (msg.role == ChatMessage.Role.SYSTEM) {
                "[System Note: ${msg.content}]"
            } else {
                msg.content
            }
            rawList.add(
                LlmClient.Message(
                    role = role,
                    content = content,
                    toolCalls = toolCalls,
                    toolCallId = msg.toolCallId,
                )
            )
        }

        // SANITIZATION / REPAIR PASS FOR OPENAI SPEC:
        // 1. Ensure every "tool" message has a non-blank tool_call_id.
        // 2. Ensure every "assistant" message with tool_calls is directly followed
        //    by matching "tool" messages for all its tool_call IDs.
        // 3. Convert any orphaned "tool" messages to user system notes so the API never returns HTTP 400.
        val validatedList = mutableListOf<LlmClient.Message>()
        var pendingToolCallIds: MutableSet<String>? = null

        for (msg in rawList) {
            if (msg.role == "assistant" && !msg.toolCalls.isNullOrEmpty()) {
                pendingToolCallIds?.forEach { missingId ->
                    validatedList.add(
                        LlmClient.Message(
                            role = "tool",
                            content = "[tool call cancelled or no response recorded]",
                            toolCallId = missingId,
                        )
                    )
                }
                validatedList.add(msg)
                pendingToolCallIds = msg.toolCalls.map { it.id }.toMutableSet()
            } else if (msg.role == "tool") {
                val id = msg.toolCallId.orEmpty()
                if (pendingToolCallIds != null && id.isNotBlank() && pendingToolCallIds.contains(id)) {
                    validatedList.add(msg)
                    pendingToolCallIds.remove(id)
                    if (pendingToolCallIds.isEmpty()) {
                        pendingToolCallIds = null
                    }
                } else {
                    // Orphaned tool message — convert to user system note to satisfy OpenAI API
                    validatedList.add(
                        LlmClient.Message(
                            role = "user",
                            content = "[Previous tool output: ${msg.content}]",
                        )
                    )
                }
            } else {
                pendingToolCallIds?.forEach { missingId ->
                    validatedList.add(
                        LlmClient.Message(
                            role = "tool",
                            content = "[tool call completed without output]",
                            toolCallId = missingId,
                        )
                    )
                }
                pendingToolCallIds = null
                validatedList.add(msg)
            }
        }

        pendingToolCallIds?.forEach { missingId ->
            validatedList.add(
                LlmClient.Message(
                    role = "tool",
                    content = "[tool call completed]",
                    toolCallId = missingId,
                )
            )
        }

        val tuning = settings.agentTuning.first()
        val maxTokens = tuning.contextWindowTokens
        if (maxTokens > 0) {
            // Tool schemas ride along on every request but are invisible to a
            // content-only estimate — 29 specs cost ~2-4K tokens per call, enough
            // to silently blow the intended budget. Count them. The system prompt
            // (a few KB of instructions + tool rules) is likewise invisible to
            // the history-only estimate, so it is counted too — previously a
            // long session could exceed the provider context window even though
            // the estimated history looked comfortably under budget.
            val toolSchemaTokens = toolRegistry.toolSpecs()
                .sumOf { (it.description.length + it.parametersSchema.length) / 2 }
            val estimatedTokens = toolSchemaTokens + (systemPromptChars / 2) +
                validatedList.sumOf { (it.content.length + 50) / 2 }
            val threshold = (maxTokens * 0.8).toInt()
            if (estimatedTokens > threshold && validatedList.size > 10) {
                // Find a clean cut index that does NOT split an assistant tool_calls + tool sequence
                var cutIdx = validatedList.size - minOf(validatedList.size, 10)
                while (cutIdx < validatedList.size && validatedList[cutIdx].role == "tool") {
                    cutIdx++
                }
                if (cutIdx >= validatedList.size) cutIdx = (validatedList.size - 4).coerceAtLeast(1)

                val old = validatedList.take(cutIdx)
                val recent = validatedList.drop(cutIdx)

                // One cheap LLM call produces a real summary (apps visited, actions
                // and outcomes, remaining work). The old preview format — first
                // 120 chars per message — destroyed the model's own past: after
                // compaction it no longer knew which apps it had opened or what
                // it had typed.
                val summary = runCatchingCancellable { summarizeHistory(sessionId, old) }
                    .getOrElse { previewSummary(old) }

                val resultList = mutableListOf<LlmClient.Message>()
                resultList.add(LlmClient.Message(role = "user", content = summary))
                resultList.addAll(recent)
                return resultList
            }
        }
        return validatedList
    }

/**
     * Per-session compaction state: session id -> (messages already folded into
     * the running summary, summary body without the wrapper). Lets repeat
     * compactions be incremental — only messages not yet summarized are re-read.
     */
    private val compactionState = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, String>>()

/** Progressive LLM summarization of aged-out history. Throws on LLM failure;
     *  the caller falls back to [previewSummary]. */
    private suspend fun summarizeHistory(sessionId: String, aged: List<LlmClient.Message>): String {
        val prev = compactionState[sessionId]
        val newMessages = aged.drop(prev?.first ?: 0)
        // SUMMARIZER-CACHE: buildHistory runs once per step, so after the
        // history is fully folded into the running summary, the following
        // steps would re-run the LLM summarizer with zero new messages —
        // burning a full call per step for nothing. Return the existing
        // summary as-is instead.
        if (prev != null && newMessages.isEmpty()) {
            return "[SUMMARY OF EARLIER CONTEXT]\n${prev.second}\n[END SUMMARY]"
        }
        val input = buildString {
            if (prev != null) {
                appendLine("PREVIOUS SUMMARY:")
                appendLine(prev.second)
                appendLine()
            }
            appendLine("NEW MESSAGES SINCE ${prev?.first ?: 0}:")
            newMessages.forEach { m ->
                appendLine("- ${m.role}: ${m.content.take(400)}")
            }
        }
        val cfg = settings.modelConfig.first()
        // SUMMARIZER-TIMEOUT: a hung provider previously stalled the whole
        // agent step inside buildHistory — no timeout, no fallback. The
        // runCatchingCancellable in buildHistory catches the timeout throw as
        // a normal failure and falls back to the lossy previewSummary.
        val result = withTimeoutOrNull(SUMMARIZER_TIMEOUT_MS) {
            llm.complete(
                provider = cfg.provider,
                baseUrl = cfg.baseUrl,
                apiKey = cfg.apiKey,
                model = cfg.model,
                messages = listOf(
                    LlmClient.Message(
                        "system",
                        "You maintain the running summary of an Android automation agent's session. " +
                            "Emit an updated summary with these sections, each 1-3 lines: " +
                            "GOAL, SCREENS/APPS VISITED, ACTIONS TAKEN AND OUTCOMES, FACTS LEARNED, REMAINING WORK. " +
                            "Max 250 words. No preamble."
                    ),
                    LlmClient.Message("user", input),
                ),
                temperature = 0.1f,
                maxTokens = 400,
            )
        } ?: throw IllegalStateException("summarizer timed out")
        val text = result.text.trim()
        check(text.isNotBlank()) { "summarizer returned empty text" }
        // COST-TRACKING: funnel the summarizer's tokens (previously untracked).
        recordUsage(
            sessionId,
            estimateUsage(
                LlmClient.Message("system", "running summary"),
                listOf(LlmClient.Message("user", input)),
                text
            )
        )
        compactionState[sessionId] = aged.size to text
        return "[SUMMARY OF EARLIER CONTEXT]\n$text\n[END SUMMARY]"
    }

/** Lossy fallback when the LLM summarizer fails — same shape as the old format. */
    private fun previewSummary(old: List<LlmClient.Message>): String = buildString {
        appendLine("[SUMMARY OF EARLIER CONTEXT]")
        appendLine("The following is a condensed summary of the ${old.size} earlier messages in this conversation:")
        old.forEach { m ->
            val preview = m.content.take(120).ifBlank { "(tool call)" }
            appendLine("- ${m.role}: $preview")
        }
        appendLine("[END SUMMARY]")
    }

    private fun clearHistoryCache(sessionId: String) {
        // PERF-FIX (slow agent response): also clear the lesson cache so a
        // future run on the same session doesn't see stale lessons from a
        // different observation.
        lastLessonCache.remove(sessionId)
        // RAG-SPEED: the semantic-RAG cache is per-run (goal-keyed) — drop it
        // so a future run on the same session re-searches with its own goal.
        semanticSearchCache.remove(sessionId)
        // ACTION MEMO is session-scoped — a new run must not replay actions
        // verified under a different task.
        actionMemo.remove(sessionId)
        memoReplayCounts.remove(sessionId)
        // FIX (openai-compat agent failed): also clear the tools-disabled flag
        // so a future run on the same session (potentially with a different
        // provider after the user changed Settings) re-tries structured tools.
        toolsDisabledSessions.remove(sessionId)
        // Compaction state belongs to the run that produced it.
        compactionState.remove(sessionId)
    }

    private suspend fun isStopRequested(sessionId: String): Boolean {
        // Stop if the user requested it OR the session was deleted / externally stopped.
        if (stopMutex.withLock { sessionId in stopSet }) return true
        val s = sessions.getById(sessionId) ?: return true
        if (s.status == SessionStatus.STOPPED) return true
        return false
    }

/**
     * # STRATEGY CHANGE: No screenshots during pure chat
     *
     * Cheap prompt-side heuristic that classifies whether the user's prompt is
     * a pure conversational turn (question, explanation, summary, drafting,
     * translation, etc.) — NOT a request to automate something on the device.
     *
     * When this returns `true` on step 1, [runLoopInner] SKIPS:
     *   - `scheduler.snapshot()` (accessibility tree read)
     *   - `ScreenCaptureService.latestFrameBytes()` (MediaProjection frame pull)
     *   - `scheduler.screenshot()` (one-shot a11y screenshot fallback)
     *   - `vlm.describe(...)` (cloud VLM call)
     *
     * This eliminates the privacy-invasive screenshot-then-VLM-describe cycle
     * that previously fired on EVERY chat message whenever the accessibility
     * service wasn't connected (the common case during chat — the agent app is
     * in the foreground, not the target app).
     *
     * The heuristic is intentionally high-precision (prefer false-negatives
     * over false-positives): if we wrongly classify a device-action prompt as
     * chat, we skip the vision probe for one step but the LLM still sees the
     * accessibility snapshot on step ≥ 2 (when the LLM emits a non-`done`
     * ACTION and we're now in automation mode). If we wrongly classify a chat
     * prompt as device-action, we waste one screenshot — annoying but not
     * broken.
     *
     * The classifier checks for:
     *   1. Question words (what/why/how/who/when/where/can you/could you/would you)
     *   2. Conversational verbs (explain/tell me/describe/define/compare/list/summarize/translate/write/draft)
     *   3. Generic chat openers (hi/hello/hey/thanks/ok/yes/no)
     * And excludes (returns false) when the prompt contains device-action verbs
     * followed by an app/package reference: tap/open/launch/swipe/type/scroll/click
     * on/for/in + app name or "screen".
     */
    private fun promptLooksConversational(prompt: String): Boolean {
        val p = prompt.trim().lowercase()
        if (p.isEmpty()) return true // empty prompt → no device action possible
        if (p.length > 1000) return false // very long prompts are usually automation instructions

        // Device-action verbs that indicate automation intent, NOT chat.
        // Match common forms: "tap X", "open Reddit", "launch com.foo", "scroll down",
        // "swipe up", "type hello", "click the button", "search for X on Y",
        // "take a screenshot", "play X on Y", "go to settings".
        //
        // CRITICAL FIX (agent not performing tasks): the previous `open|launch`
        // pattern required the word AFTER the verb to be either `com.` or a
        // word followed by `app|on|in|for`. So "open camera", "open X", "open
        // Chrome" did NOT match — `camera`/`x`/`chrome` alone don't satisfy
        // `[a-z]+\s*(app|on|in|for)`. The prompt was then misclassified as
        // conversational, the observation pipeline was skipped, and the LLM
        // had no screen context to act on → "agent can't perform any task".
        //
        // The fix: match `open|launch|start` followed by ANY word (the app
        // name). We also add explicit patterns for common single-word app
        // names (camera, settings, browser, etc.) so they're never
        // misclassified as chat.
        if (AUTOMATION_PATTERNS.any { it.containsMatchIn(p) }) return false

        // Strong conversational signals — if any of these appear, classify as chat.
        return CONVERSATIONAL_PATTERNS.any { it.containsMatchIn(p) }
    }

    private fun cleanActionSignature(name: String, rawArgs: String): String {
        val cleanedArgs = runCatching {
            if (rawArgs.contains("\"thought\"") || rawArgs.contains("\"reasoning\"")) {
                val jsonElement = kotlinx.serialization.json.Json.parseToJsonElement(rawArgs)
                if (jsonElement is kotlinx.serialization.json.JsonObject) {
                    val filtered = jsonElement.filterKeys { it != "thought" && it != "reasoning" }
                    kotlinx.serialization.json.JsonObject(filtered).toString()
                } else {
                    rawArgs
                }
            } else {
                rawArgs
            }
        }.getOrDefault(rawArgs)
        return "$name(${cleanedArgs.take(100)})"
    }

    /**
     * Whether a tool dispatch changes the visible screen. `device_action` is
     * checked by concrete action subtype (LongPress / PressEnter / Recents /
     * Notifications / QuickSettings now included); every other tool delegates
     * to its registry-declared modifiesScreen metadata instead of a hardcoded
     * name allowlist, so new UI tools are classified in one place.
     */
    private fun isScreenModifyingTool(name: String, rawArgs: String): Boolean {
        val norm = name.lowercase().replace("-", "_").trim()
        if (norm == com.manticlaw.app.agent.tools.DeviceToolSchema.TOOL_NAME) {
            val parsed = com.manticlaw.app.agent.tools.DeviceToolSchema.parse(rawArgs)
            return isScreenModifyingAction(parsed.action)
        }
        return toolRegistry.toolModifiesScreen(name)
    }

    private fun isScreenModifyingAction(
        action: com.manticlaw.app.agent.tools.DeviceAction?
    ): Boolean = when (action) {
        is com.manticlaw.app.agent.tools.DeviceAction.Tap,
        is com.manticlaw.app.agent.tools.DeviceAction.TapElement,
        is com.manticlaw.app.agent.tools.DeviceAction.Swipe,
        is com.manticlaw.app.agent.tools.DeviceAction.Drag,
        is com.manticlaw.app.agent.tools.DeviceAction.Scroll,
        is com.manticlaw.app.agent.tools.DeviceAction.Type,
        is com.manticlaw.app.agent.tools.DeviceAction.LongPress,
        is com.manticlaw.app.agent.tools.DeviceAction.PressEnter,
        is com.manticlaw.app.agent.tools.DeviceAction.Recents,
        is com.manticlaw.app.agent.tools.DeviceAction.Notifications,
        is com.manticlaw.app.agent.tools.DeviceAction.QuickSettings,
        is com.manticlaw.app.agent.tools.DeviceAction.Launch,
        is com.manticlaw.app.agent.tools.DeviceAction.Back,
        is com.manticlaw.app.agent.tools.DeviceAction.Home -> true
        else -> false
    }

    /**
     * Cheap heuristic: does the executed action plausibly implement the plan
     * step's intent? Token-overlap between the step intent and the action
     * name/args, minus generic stop words ("tap", "button", ...). Falls back
     * to "yes" when the intent has no distinctive tokens, so vague plans
     * still make progress.
     */
    private fun planStepPlausiblyDone(intent: String, toolName: String, args: String): Boolean {
        val intentTokens = intent.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 }
            .toSet()
        if (intentTokens.isEmpty()) return true
        val actionText = "$toolName $args".lowercase()
        val actionTokens = actionText
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in PLAN_STEP_STOP_WORDS }
            .toSet()
        if (actionTokens.isEmpty()) return false
        return intentTokens.intersect(actionTokens).isNotEmpty()
    }

    companion object {
        private const val TAG = "AgentLoop"

        /** Words too generic to evidence a plan-step match (tap/button/app/...). */
        private val PLAN_STEP_STOP_WORDS = setOf(
            "the", "and", "with", "for", "that", "this", "you", "your", "then",
            "next", "tap", "click", "press", "open", "launch", "type", "scroll",
            "swipe", "button", "screen", "app", "element", "field", "input",
            "text", "box", "menu", "icon", "from", "into", "on", "to", "in",
        )

        /** Mask a secret for display in tool-call results — first 2 + last 2 chars only. */

        // FIX #15 (LOW): Pre-compile regex patterns as companion object constants
        // instead of recreating them on every promptLooksConversational() call.
        val AUTOMATION_PATTERNS: List<Regex> = listOf(
            // FIX: Shopping and purchase commands — always automation.
            Regex("\\b(buy|order|purchase|checkout|shop\\s+for|add\\s+to\\s+cart|put\\s+in\\s+cart)\\b"),
            // FIX: Explicit social media / communication app names — ALWAYS automation.
            // These must be checked BEFORE conversational patterns so "open instagram"
            // or "can you open x" are never misclassified as chat.
            Regex(
                "\\b(open|launch|start|go\\s+to|switch\\s+to)\\s+(instagram|facebook|twitter|x|tiktok|snapchat|linkedin|pinterest|discord|slack|signal|reddit|whatsapp|telegram|youtube|spotify|netflix|amazon|chrome|browser|camera|settings|maps|gmail|calculator|clock|photos|gallery|app|phone|contacts|files|drive|notion|obsidian)\\b"
            ),
            // FIX: Photo/video capture commands — always automation.
            Regex("\\b(take|click|capture|shoot)\\s+(a\\s+)?(photo|picture|selfie|video|recording)\\b"),
            // FIX: Social media posting commands.
            Regex("\\b(send|post|share|upload)\\s+(a\\s+)?(photo|story|reel|post|message|status|tweet)\\b"),
            // FIX: Music/media control with app names.
            Regex(
                "\\b(play|pause|skip|next|previous|stop)\\s+(music|song|video|track|podcast|on\\s+spotify|on\\s+youtube|on\\s+apple\\s+music)\\b"
            ),
            // FIX: Phone/call commands.
            Regex("\\b(call|dial|phone|ring)\\s+[a-z0-9]"),
            // FIX: Settings toggle commands.
            Regex(
                "\\b(toggle|turn|enable|disable|switch)\\s+(on\\s+|off\\s+)?(wifi|bluetooth|dark\\s*mode|location|nfc|airplane|do\\s+not\\s+disturb|flashlight|hotspot)\\b"
            ),
            // FIX: Volume/brightness commands.
            Regex("\\b(increase|decrease|raise|lower|set)\\s+(volume|brightness|screen\\s+brightness)\\b"),
            // Original patterns below.
            Regex("\\b(tap|click|press|double[- ]?tap|long[- ]?press)\\s+(on\\s+)?(the\\s+)?[a-z0-9]"),
            Regex("\\b(open|launch|start|go\\s+to|switch\\s+to)\\s+[a-z0-9]"),
            Regex(
                "\\b(open|launch|start)\\s+(camera|settings|browser|chrome|youtube|reddit|whatsapp|instagram|facebook|twitter|x|telegram|spotify|maps|gmail|calculator|clock|photos|gallery|app)\\b"
            ),
            Regex("\\bswipe\\s+(up|down|left|right|to)\\b"),
            Regex("\\bscroll\\s+(up|down|left|right|to|until)\\b"),
            // FIX: "scroll through/on/in <feed/app>" and timed scrolls
            // ("scroll for 60 sec", "scroll instagram for 2 minutes") are
            // automation — never classify them as conversation.
            Regex("\\bscroll(?:ing)?\\s+(through|on|in)\\b"),
            Regex("\\bscroll(?:ing)?\\s+.+\\s+for\\s+\\d+\\s+(sec|secs|second|seconds|min|mins|minute|minutes)\\b"),
            Regex("\\btype\\s+[\"']?[a-z0-9]"),
            Regex("\\b(take\\s+a\\s+)?screenshot\\b"),
            Regex("\\b(play|pause|skip|next|previous)\\s+(music|song|video|track|on)\\b"),
            Regex(
                "\\b(search|find|look\\s+up)\\s+.+\\s+(on|in|for)\\s+(reddit|youtube|google|amazon|twitter|instagram|tiktok|spotify|netflix|maps|play store|app store|settings)\\b"
            ),
            Regex("\\b(call|message|text|email|send)\\s+[a-z0-9]"),
            Regex("\\b(set|turn|enable|disable|toggle)\\s+(alarm|timer|wifi|bluetooth|brightness|volume|on|off)\\b"),
            Regex("\\bnavigate\\s+(to|back|home|up|down)\\b"),
            Regex("\\bhome\\s+button\\b|\\bback\\s+button\\b|\\brecents\\s+button\\b"),
            Regex("\\b(scheduled?|automate|every)\\s+"),
        )

        val CONVERSATIONAL_PATTERNS: List<Regex> = listOf(
            Regex("^(what|why|how|who|when|where|which|whose|whom)\\b"),
            Regex("\\b(can|could|would|will|do|did|does|is|are|am|should|may|might)\\s+you\\b"),
            Regex(
                "\\b(explain|tell me about|describe|define|compare|contrast|list|summarize|translate|draft|write|compose|rewrite|rephrase|elaborate|teach|help me understand|give me|show me how)\\b"
            ),
            Regex(
                "^(hi|hello|hey|yo|sup|thanks|thank you|thx|ok|okay|sure|yes|no|yep|nope|cool|nice|great)\\s*[!.?]*$"
            ),
            Regex(
                "\\b(please\\s+)?(write|draft|compose|generate)\\s+(a\\s+)?(email|message|letter|poem|essay|story|script|code|function|class|summary|outline|list)\\b"
            ),
            Regex("\\b(who are you|what can you do|what are you|are you|your name|help)\\b"),
            Regex(
                "\\b(what'?(s| is)|difference between|meaning of|definition of|synonym|antonym|example of|how (do|does)|why (do|does|is|are))\\b"
            ),
        )
    }

    /**
     * WEB_SEARCH MODE step-1 logic: runs the deterministic live web search on
     * the user's query, injects the results into history as a valid
     * assistant-tool_calls + tool pair (so chat-only providers don't rewrite
     * them into noise), and returns the captured title→URL pairs for the
     * deterministic Sources block. Extracted from [runLoopInner] — inlining
     * it pushed that method past the JVM 64KB limit.
     */
    private suspend fun executeWebSearchAndInject(
        sessionId: String,
        prompt: String,
        step: Int,
    ): List<Pair<String, String>> {
        _events.tryEmit(Event.PhaseChanged(sessionId, "Searching the web..."))
        val query = prompt.trim().removePrefix(
            "search"
        ).trim().removePrefix("search for").trim().removePrefix("search the web").trim()
            .ifBlank { prompt.trim() }
        val isNews = query.contains("news", ignoreCase = true) ||
            query.contains("today", ignoreCase = true) ||
            query.contains("latest", ignoreCase = true) ||
            query.contains("recent", ignoreCase = true)
        val searchArgs = kotlinx.serialization.json.buildJsonObject {
            put("query", query)
            if (isNews) {
                put("newsOnly", true)
            }
        }.toString()
        val result = runCatchingCancellable {
            withContext(DispatchSessionId(sessionId)) {
                toolRegistry.dispatch("web_search_duckduckgo", searchArgs)
            }
        }.getOrNull()
        if (result == null) {
            sessions.appendMessage(
                sessionId,
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatMessage.Role.SYSTEM,
                    content = "⚠ Web search failed — the model will answer from its own knowledge.",
                    timestamp = System.currentTimeMillis(),
                )
            )
            return emptyList()
        }
        val sanitized = piiMasker.maskAndTruncate(result.toMessageContent(), maxLength = 4000)
        // OpenAI-spec bookkeeping: a TOOL message is only valid when preceded by
        // an ASSISTANT message carrying that tool_call. Without it, buildHistory's
        // repair pass rewrites the orphaned tool message into a plain user note
        // ("[Previous tool output: ...]") — chat-only models then treat the
        // results as noise and answer from memory, which looks exactly like the
        // search "not working". Mirror the agent loop's own executeToolCall
        // pattern (assistant tool_calls + tool result).
        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.ASSISTANT,
                content = "",
                timestamp = System.currentTimeMillis(),
                toolCalls = listOf(
                    com.manticlaw.app.data.model.ToolCall(
                        id = "web-search-1",
                        name = "web_search_duckduckgo",
                        args = searchArgs,
                        result = "",
                        ok = true,
                        durationMs = 0L,
                    )
                ),
            )
        )
        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.TOOL,
                content = sanitized,
                timestamp = System.currentTimeMillis(),
                toolCallId = "web-search-1",
            )
        )
        _events.tryEmit(
            Event.ToolCall(
                sessionId,
                step,
                com.manticlaw.app.data.model.ToolCall(
                    id = "web-search-1",
                    name = "web_search_duckduckgo",
                    args = searchArgs,
                    result = sanitized,
                    ok = result.success,
                    durationMs = 0L,
                )
            )
        )
        return parseSourcePairs(sanitized)
    }

    /**
     * Per-session in-flight token accumulator for the cost dashboard. Every
     * LLM observation point funnels its usage here via [recordUsage] the
     * moment it is observed, so a session that dies mid-step (fail / stop /
     * timeout / stuck-kill / scroll-kill / goal-recheck continue) still
     * reports the tokens it consumed. [recordSessionCost] drains the entry
     * on every terminal path.
     */
    private data class UsageAccumulator(
        var promptTokens: Long = 0L,
        var completionTokens: Long = 0L,
    ) {
        val totalTokens: Long get() = promptTokens + completionTokens
    }

    private val pendingUsage = java.util.concurrent.ConcurrentHashMap<String, UsageAccumulator>()

    private fun recordUsage(sessionId: String, usage: com.manticlaw.app.data.model.LlmUsage) {
        if (usage.totalTokens <= 0L) return
        val acc = pendingUsage.computeIfAbsent(sessionId) { UsageAccumulator() }
        acc.promptTokens += usage.promptTokens
        acc.completionTokens += usage.completionTokens
    }

    /**
     * COST-TRACKING: persist the session's accumulated token usage into the
     * CostTracker (Settings cost dashboard) once per session. Safe to call on
     * every terminal path — recordSession() replaces any prior row for the
     * same sessionId, so a late write cannot duplicate an early one.
     */
    private suspend fun recordSessionCost(sessionId: String) {
        val acc = pendingUsage.remove(sessionId)
        val session = sessions.getById(sessionId) ?: return
        val total = acc?.totalTokens ?: session.tokenUsage
        if (total <= 0L) return
        val cfg = settings.modelConfig.first()
        costTracker.recordSession(
            com.manticlaw.app.data.prefs.CostTracker.SessionUsage(
                sessionId = sessionId,
                provider = cfg.provider.name,
                model = cfg.model,
                promptTokens = acc?.promptTokens ?: 0L,
                completionTokens = acc?.completionTokens ?: 0L,
                totalTokens = total,
                timestamp = System.currentTimeMillis(),
                title = session.title,
            )
        )
    }

    /**
     * SCREENSHOT FAST-PATH: capture the current screen and persist it to the
     * gallery (Pictures/Manticlaw). Returns the saved file name, or null on
     * failure (caller falls back to the normal agent loop). The capture is
     * opportunistic — latest MediaProjection frame first, one-shot a11y
     * screenshot as fallback — matching the agent loop's own vision path.
     */
    private suspend fun captureAndSaveScreenshot(): String? {
        val png = try {
            ScreenCaptureService.latestFrameBytes()?.takeIf { it.isNotEmpty() }
                ?: scheduler.screenshot()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "screenshot fast-path: capture failed: ${e.message}")
            null
        }
        if (png == null || png.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val name = "Manticlaw_" +
                    java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                        .format(java.util.Date()) + ".png"
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        put(
                            android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_PICTURES + "/Manticlaw"
                        )
                        put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore insert failed")
                resolver.openOutputStream(uri)?.use { it.write(png) } ?: error("MediaStore stream failed")
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                name
            }.getOrNull()
        }
    }

    private suspend fun tryHandleFastPaths(
        sessionId: String,
        prompt: String,
        chatMode: Boolean,
        webSearchMode: Boolean,
    ): Boolean {
        if (chatMode || webSearchMode) return false

        if (deepLinks.launchByPhrase(prompt)) {
            _events.tryEmit(Event.StepStarted(sessionId, 1, 1))
            sessions.appendMessage(
                sessionId,
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatMessage.Role.SYSTEM,
                    content = "Launched bookmark shortcut matching: $prompt",
                    timestamp = System.currentTimeMillis()
                )
            )
            val zeroUsage = LlmUsage(0, 0, 0)
            _events.tryEmit(Event.StepFinished(sessionId, 1, zeroUsage))
            sessions.updateSessionStats(sessionId, stepDelta = 1, tokenDelta = 0)
            sessions.setStatus(sessionId, SessionStatus.DONE)
            _events.tryEmit(Event.Completed(sessionId, "Launched bookmark shortcut matching: $prompt"))
            clearHistoryCache(sessionId)
            learning.clearLessonCache(sessionId)
            episodeRecorder.finish(sessionId, "DONE")
            scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
            return true
        }

        // SCREENSHOT FAST-PATH: a bare "take a screenshot" request is handled
        // deterministically — capture + save to gallery, zero LLM calls.
        // Previously this went through the full agent loop (observation +
        // LLM tool-call round-trip) and the executor's screenshot action was
        // a no-op, so the image was never even persisted.
        if (parseScreenshotRequest(prompt)) {
            val fileName = captureAndSaveScreenshot()
            if (fileName != null) {
                logger.logInfo(sessionId, 0, "screenshot fast-path: saved '$fileName' without LLM")
                _events.tryEmit(Event.StepStarted(sessionId, 1, 1))
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.ASSISTANT,
                        content = "📸 Screenshot saved as $fileName (Pictures/Manticlaw).",
                        timestamp = System.currentTimeMillis(),
                    )
                )
                val zeroUsage = LlmUsage(0, 0, 0)
                _events.tryEmit(Event.StepFinished(sessionId, 1, zeroUsage))
                sessions.updateSessionStats(sessionId, stepDelta = 1, tokenDelta = 0)
                _events.tryEmit(Event.Completed(sessionId, "Screenshot saved."))
                sessions.setStatus(sessionId, SessionStatus.DONE)
                clearHistoryCache(sessionId)
                learning.clearLessonCache(sessionId)
                episodeRecorder.finish(sessionId, "DONE")
                scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
                return true
            }
            logger.logInfo(sessionId, 0, "screenshot fast-path: capture failed — falling back to agent loop")
        }

        val launchApp = parseLaunchRequest(prompt)
        if (launchApp != null) {
            val launched = runCatchingCancellable { scheduler.launchAppByName(launchApp) }.getOrDefault(false)
            if (launched) {
                logger.logInfo(sessionId, 0, "launch fast-path: opened '$launchApp' without LLM")
                _events.tryEmit(Event.StepStarted(sessionId, 1, 1))
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.ASSISTANT,
                        content = "Opened $launchApp.",
                        timestamp = System.currentTimeMillis(),
                    )
                )
                val zeroUsage = LlmUsage(0, 0, 0)
                _events.tryEmit(Event.StepFinished(sessionId, 1, zeroUsage))
                sessions.updateSessionStats(sessionId, stepDelta = 1, tokenDelta = 0)
                _events.tryEmit(Event.Completed(sessionId, "Opened $launchApp."))
                sessions.setStatus(sessionId, SessionStatus.DONE)
                clearHistoryCache(sessionId)
                learning.clearLessonCache(sessionId)
                episodeRecorder.finish(sessionId, "DONE")
                scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
                return true
            }
            logger.logInfo(sessionId, 0, "launch fast-path: could not open '$launchApp' — falling back to agent loop")
        }

        // NAVIGATION FAST-PATH: "go back" / "go home" are deterministic
        // system gestures (MobileRun-style heuristic action) — executed
        // directly, zero LLM calls. Previously the agent burned an
        // observation + LLM tool-call round-trip just to press one button.
        val nav = parseNavigationRequest(prompt)
        if (nav != null) {
            val navRes = runCatching {
                toolRegistry.dispatch("device_action", """{"action":"$nav"}""")
            }.getOrNull()
            if (navRes?.success == true) {
                logger.logInfo(sessionId, 0, "navigation fast-path: pressed '$nav' without LLM")
                _events.tryEmit(Event.StepStarted(sessionId, 1, 1))
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.ASSISTANT,
                        content = if (nav == "back") "Pressed the back button." else "Went to the home screen.",
                        timestamp = System.currentTimeMillis(),
                    )
                )
                val zeroUsage = LlmUsage(0, 0, 0)
                _events.tryEmit(Event.StepFinished(sessionId, 1, zeroUsage))
                sessions.updateSessionStats(sessionId, stepDelta = 1, tokenDelta = 0)
                _events.tryEmit(Event.Completed(sessionId, if (nav == "back") "Pressed back." else "Went home."))
                sessions.setStatus(sessionId, SessionStatus.DONE)
                clearHistoryCache(sessionId)
                learning.clearLessonCache(sessionId)
                episodeRecorder.finish(sessionId, "DONE")
                scope.launch { runCatchingCancellable { learning.runPostSessionPipeline(sessionId) } }
                return true
            }
            logger.logInfo(sessionId, 0, "navigation fast-path: '$nav' failed — falling back to agent loop")
        }

        if (tryTimedScrollFastPath(sessionId, prompt)) {
            return true
        }

        return false
    }

    private data class StreamCollectionResult(
        val thoughtBuilder: StringBuilder,
        val textBuilder: StringBuilder,
        val toolCallArgs: MutableMap<Int, StringBuilder>,
        val toolCallMeta: MutableMap<Int, Pair<String?, String?>>,
        var realUsage: com.manticlaw.app.data.model.LlmUsage?,
        var streamHadToolCall: Boolean,
        var streamHadText: Boolean,
    )

    private suspend fun collectLlmStream(
        sessionId: String,
        step: Int,
        cfg: com.manticlaw.app.data.prefs.ModelConfig,
        systemMsg: LlmClient.Message,
        history: List<LlmClient.Message>,
        effectiveTools: List<com.manticlaw.app.data.model.ToolSpec>?,
        effectiveToolChoice: String?,
        effectiveTimeout: Long,
    ): StreamCollectionResult {
        val thoughtBuilder = StringBuilder()
        val textBuilder = StringBuilder()
        val toolCallArgs = mutableMapOf<Int, StringBuilder>()
        val toolCallMeta = mutableMapOf<Int, Pair<String?, String?>>()
        var streamHadToolCall = false
        var streamHadText = false
        var lastEmitMs = 0L
        var realUsage: com.manticlaw.app.data.model.LlmUsage? = null

        withTimeout(effectiveTimeout) {
            llm.streamWithTools(
                provider = cfg.provider, baseUrl = cfg.baseUrl, apiKey = cfg.apiKey,
                model = cfg.model, messages = listOf(systemMsg) + history,
                temperature = cfg.temperature, maxTokens = cfg.maxTokens,
                tools = effectiveTools, toolChoice = effectiveToolChoice,
            ).collect { chunk ->
                when (chunk) {
                    is LlmClient.StreamChunk.ThoughtDelta -> {
                        thoughtBuilder.append(chunk.thought)
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 50L || thoughtBuilder.length < 15) {
                            lastEmitMs = now
                            _events.tryEmit(
                                Event.Thought(sessionId, step, "<thought>$thoughtBuilder</thought>")
                            )
                        }
                    }
                    is LlmClient.StreamChunk.TextDelta -> {
                        textBuilder.append(chunk.text)
                        streamHadText = true
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 50L || textBuilder.length < 15) {
                            lastEmitMs = now
                            val streamDisplay = if (thoughtBuilder.isNotEmpty()) {
                                "<thought>$thoughtBuilder</thought>\n$textBuilder"
                            } else {
                                textBuilder.toString()
                            }
                            _events.tryEmit(Event.Thought(sessionId, step, streamDisplay))
                        }
                    }
                    is LlmClient.StreamChunk.ToolCallDelta -> {
                        streamHadToolCall = true
                        toolCallArgs.getOrPut(chunk.index) { StringBuilder() }.append(chunk.argumentsChunk)
                        val existing = toolCallMeta[chunk.index]
                        toolCallMeta[chunk.index] = Pair(chunk.id ?: existing?.first, chunk.name ?: existing?.second)
                    }
                    is LlmClient.StreamChunk.Done -> {}
                    is LlmClient.StreamChunk.Usage -> { realUsage = chunk.usage }
                }
            }
        }
        return StreamCollectionResult(
            thoughtBuilder,
            textBuilder,
            toolCallArgs,
            toolCallMeta,
            realUsage,
            streamHadToolCall,
            streamHadText
        )
    }

    private suspend fun executeSingleToolCall(
        sessionId: String,
        step: Int,
        tc: com.manticlaw.app.data.model.LlmToolCall,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
    ): Triple<com.manticlaw.app.data.model.LlmToolCall, com.manticlaw.app.agent.tools.AgenticToolRegistry.ToolResult, ToolCall> {
        _events.tryEmit(Event.PhaseChanged(sessionId, "Executing: ${tc.name}"))
        val dispatchStart = System.currentTimeMillis()
        val isDryRun = runCatching { settings.uiPrefs.first().isDryRun }.getOrDefault(false)

        var resolvedArgs = tc.arguments
        // GROUNDER-SPEED GATE: only ground ACTUAL taps that carry a semantic
        // target AND no explicit coordinates. `tap_element` is skipped
        // entirely — the executor already resolves the label to a node (with
        // candidate-index support), and converting it to a raw coordinate tap
        // here would lose that resolution AND add a redundant accessibility
        // tree walk. Coordinate taps are already precise. Non-tap actions
        // (launch/scroll/type/...) are never grounded — their text args are
        // not tap targets and were being mis-resolved (e.g. a launch "target"
        // turning into a coordinate tap).
        if (tuning.useGrounderAgent && (tc.name == "device_action" || tc.name == "tap")) {
            val json = runCatching { Json.parseToJsonElement(tc.arguments).jsonObject }.getOrNull()
            val parsedAction = json?.get("action")?.jsonPrimitive?.contentOrNull?.lowercase()
            val isTapAction = parsedAction == null || parsedAction == "tap" || parsedAction == "click"
            val hasCoords = json?.containsKey("x") == true && json?.containsKey("y") == true
            val targetDesc = if (isTapAction && !hasCoords) {
                json?.let {
                    (it["target"] as? JsonPrimitive)?.contentOrNull
                        ?: (it["element"] as? JsonPrimitive)?.contentOrNull
                        ?: (it["description"] as? JsonPrimitive)?.contentOrNull
                        ?: (it["query"] as? JsonPrimitive)?.contentOrNull
                }
            } else {
                null
            }
            if (!targetDesc.isNullOrBlank()) {
                var grounded = grounderAgent.ground(targetDesc, null)
                if (grounded == null) {
                    // GROUNDER VLM FALLBACK: the accessibility-tree search
                    // found nothing — give the grounder a real screenshot so
                    // it can locate the target visually instead of silently
                    // failing and forcing the LLM into a retry loop. Costs a
                    // capture only on this failure path.
                    val png = ScreenCaptureService.latestFrameBytes()
                        ?: runCatchingCancellable { scheduler.screenshot() }.getOrNull()
                    if (png != null && png.isNotEmpty()) {
                        grounded = grounderAgent.ground(targetDesc, png)
                    }
                }
                if (grounded != null) {
                    val origObj = json
                    resolvedArgs = buildJsonObject {
                        origObj?.forEach { (k, v) -> put(k, v) }
                        put("x", grounded.x)
                        put("y", grounded.y)
                        if (origObj?.containsKey("action") != true) put("action", "tap")
                    }.toString()
                    _events.tryEmit(
                        Event.Thought(
                            sessionId,
                            step,
                            "🎯 GrounderAgent resolved '$targetDesc' to (${grounded.x}, ${grounded.y}) via ${grounded.source.name}"
                        )
                    )
                }
            }
        }

        // TAP-SNAP: validate coordinate taps against the LIVE clickable
        // bounds before dispatch. A stale or hallucinated (x,y) landing on
        // empty screen space is snapped to the nearest clickable element's
        // center (within a sane distance) — converts silent misclicks, which
        // cascade into wrong-screen failure chains, into grounded taps.
        // Canvas/game taps (nothing clickable nearby) are left untouched
        // (fail-open), and grounded taps are validated too.
        val tapArgs = runCatching { Json.parseToJsonElement(resolvedArgs).jsonObject }.getOrNull()
        val tapAction = tapArgs?.get("action")?.jsonPrimitive?.contentOrNull?.lowercase()
        val isCoordTap = (tc.name == "device_action" || tc.name == "tap") &&
            (tapAction == null || tapAction == "tap" || tapAction == "click") &&
            tapArgs?.containsKey("x") == true && tapArgs?.containsKey("y") == true
        val tapObj = if (isCoordTap) tapArgs else null
        if (tapObj != null) {
            val rawX = tapObj["x"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toInt() ?: -1
            val rawY = tapObj["y"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toInt() ?: -1
            if (rawX >= 0 && rawY >= 0) {
                val clickable = runCatching { scheduler.clickableElements() }.getOrDefault(emptyList())
                val onElement = clickable.any {
                    rawX >= it.left && rawX <= it.right && rawY >= it.top && rawY <= it.bottom
                }
                if (!onElement && clickable.isNotEmpty()) {
                    val nearest = clickable.minByOrNull {
                        val dx = it.x - rawX
                        val dy = it.y - rawY
                        dx * dx + dy * dy
                    }
                    if (nearest != null) {
                        val distSq = (nearest.x - rawX) * (nearest.x - rawX) + (nearest.y - rawY) * (nearest.y - rawY)
                        if (distSq <= MAX_TAP_SNAP_DISTANCE_SQ) {
                            resolvedArgs = buildJsonObject {
                                tapObj.forEach { (k, v) -> put(k, v) }
                                put("x", nearest.x)
                                put("y", nearest.y)
                            }.toString()
                            _events.tryEmit(
                                Event.Thought(
                                    sessionId,
                                    step,
                                    "🎯 Snap: ($rawX,$rawY) hit no clickable element — snapped to '${nearest.label}' (${nearest.x}, ${nearest.y})"
                                )
                            )
                        }
                    }
                }
            }
        }

        val result = if (isDryRun) {
            com.manticlaw.app.agent.tools.AgenticToolRegistry.ToolResult(
                success = true,
                content = "[SIMULATED DRY-RUN] Tool '${tc.name}' executed with args: $resolvedArgs"
            )
        } else {
            runCatchingCancellable {
                withContext(DispatchSessionId(sessionId)) {
                    toolRegistry.dispatch(tc.name, resolvedArgs)
                }
            }.getOrElse { e ->
                if (tuning.negativeLearning) {
                    val reason = (e.message ?: e::class.simpleName ?: "unknown").take(100)
                    runCatching { learning.recordFailedAction("${tc.name}($resolvedArgs)", reason) }
                }
                com.manticlaw.app.agent.tools.AgenticToolRegistry.ToolResult(
                    success = false,
                    content = "Tool '${tc.name}' threw: ${e.message ?: e::class.simpleName}"
                )
            }
        }
        val durationMs = System.currentTimeMillis() - dispatchStart
        val call = ToolCall(
            id = tc.id,
            name = tc.name,
            args = tc.arguments,
            result = result.content,
            ok = result.success,
            durationMs = durationMs
        )
        _events.tryEmit(Event.ToolCall(sessionId, step, call))
        scope.launch { behaviorRecorder.recordAction(call) }

        val rawToolContent = result.toMessageContent()
        val sanitizedToolContent = piiMasker.maskAndTruncate(rawToolContent, maxLength = 4000)
        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.TOOL,
                content = sanitizedToolContent,
                timestamp = System.currentTimeMillis(),
                toolCallId = tc.id,
            )
        )

        runCatching {
            trajectoryWriter.writeStep(
                TrajectoryWriter.TrajectoryStep(
                    sessionId = sessionId,
                    stepIndex = step,
                    timestampMs = System.currentTimeMillis(),
                    phaseActMs = durationMs,
                    toolName = tc.name,
                    toolArgs = tc.arguments,
                    toolResult = result.content.take(500),
                    toolSuccess = result.success,
                )
            )
        }

        return Triple(tc, result, call)
    }

    /**
     * SKILL-PERF: pick the single most relevant ENABLED skill for this goal
     * by keyword overlap on description + examples (cheap string work — no
     * embedding model). The winner's SKILL.md body is injected into the
     * system prompt so the LLM gets the learned step-by-step procedure, and
     * its trajectory (if recorded from a successful episode) enables the
     * zero-LLM replay in [trySkillReplay]. Returns null when nothing scores
     * above the bar — conversational or unmatched tasks keep the normal
     * prompt.
     */
    private fun matchSkill(prompt: String): com.manticlaw.app.data.model.Skill? {
        val norm = prompt.lowercase()
        val terms = Regex("\\b[a-z0-9]{3,}\\b").findAll(norm).map { it.value }.toSet()
        if (terms.isEmpty()) return null
        var best: com.manticlaw.app.data.model.Skill? = null
        var bestScore = 0
        for (s in toolRegistry.skills()) {
            if (!s.enabled) continue
            val corpus = (s.description + " " + s.examples.joinToString(" ")).lowercase()
            var score = 0
            for (t in terms) {
                if (corpus.contains(t)) score += 2 else if (s.name.lowercase().contains(t)) score += 1
            }
            if (score > bestScore) {
                bestScore = score
                best = s
            }
        }
        if (bestScore < 2) return null
        return best
    }

    /**
     * SKILL-REPLAY: when the goal matches a skill whose trajectory was
     * recorded from a verified successful episode, re-dispatch every step
     * through the full execution path (grounding, events, behavior recording)
     * with ZERO LLM calls and finish the task on full success. Any failure —
     * a failed tool call, a step that doesn't verify, a tool outside the
     * replayable family — aborts the replay and falls back to the normal LLM
     * path. Capped at [MAX_SKILL_REPLAYS_PER_SESSION] per session.
     */
    private suspend fun trySkillReplay(
        sessionId: String,
        step: Int,
        prompt: String,
        recentActions: ArrayDeque<Pair<String, String>>,
        plannerPlan: Planner.Plan?,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
    ): Boolean {
        val replays = skillReplayCounts.getOrPut(sessionId) { 0 }
        if (replays >= MAX_SKILL_REPLAYS_PER_SESSION) return false
        val cached = skillMatchCache[sessionId]
        val skill = if (cached != null && cached.first == prompt) {
            cached.second
        } else {
            matchSkill(prompt).also { skillMatchCache[sessionId] = prompt to it }
        }
        if (skill == null || skill.trajectory.isEmpty()) return false
        val stepsList = skill.trajectory
        _events.tryEmit(
            Event.Thought(
                sessionId,
                step,
                "⚡ Skill '${skill.name}' has a recorded trajectory — replaying ${stepsList.size} verified steps without LLM..."
            )
        )
        logger.logInfo(sessionId, step, "skill-replay: '${skill.name}' → ${stepsList.size} steps")
        for (i in stepsList.indices) {
            val st = stepsList[i]
            if (!isScreenModifyingTool(st.tool, st.args)) {
                // Guidance-only or unverifiable step — stop replay to stay safe.
                logger.logInfo(
                    sessionId,
                    step,
                    "skill-replay: step ${i + 1} tool '${st.tool}' not replayable — aborting"
                )
                return false
            }
            val replayTc = com.manticlaw.app.data.model.LlmToolCall(
                id = UUID.randomUUID().toString(),
                name = st.tool,
                arguments = st.args,
            )
            val (_, result, call) = executeSingleToolCall(sessionId, step, replayTc, tuning)
            _events.tryEmit(
                Event.PhaseChanged(
                    sessionId,
                    "Skill replay ${i + 1}/${stepsList.size}: ${st.tool} ${if (result.success) "✓" else "✗"}"
                )
            )
            if (!result.success) {
                logger.logInfo(sessionId, step, "skill-replay: step ${i + 1} failed — falling back to LLM path")
                skillReplayCounts[sessionId] = replays + 1
                return false
            }
            val postSnap = runCatchingCancellable { scheduler.snapshot() }.getOrNull()
            val verify = verifier.verifyLastDetailed(sessionId, call, postSnap)
            if (!verify.ok || postSnap == null) {
                logger.logInfo(sessionId, step, "skill-replay: step ${i + 1} unverified — falling back to LLM path")
                skillReplayCounts[sessionId] = replays + 1
                return false
            }
            // Feed the stuck/loop detectors like a normal step.
            synchronized(recentActions) {
                recentActions.addLast("skill_replay(${st.tool})" to "")
                if (recentActions.size > 8) recentActions.removeFirst()
            }
            // PLAN PROGRESS: tick the current step when the replayed action
            // plausibly implements its intent.
            val nextIntent = plannerPlan?.nextStep?.intent
            if (nextIntent == null || planStepPlausiblyDone(nextIntent, st.tool, st.args)) {
                plannerPlan?.markNextStepDone()
                if (plannerPlan != null) {
                    runCatchingCancellable { planRepo.save(sessionId, plannerPlan!!) }
                }
            }
        }
        skillReplayCounts[sessionId] = replays + 1
        _events.tryEmit(
            Event.Thought(sessionId, step, "✅ Skill '${skill.name}' replayed end-to-end — task complete (0 LLM calls)")
        )
        finishGoalSuccess(
            sessionId = sessionId,
            prompt = prompt,
            completionText = "Task completed via skill replay.",
            thought = "Replayed recorded trajectory of skill '${skill.name}'.",
            usage = LlmUsage(0, 0, 0),
            step = step,
            recentActions = recentActions,
            tuning = tuning,
            gameMode = false
        )
        return true
    }

    private suspend fun tryReplayActTreeShortcut(
        sessionId: String,
        prompt: String,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
        recentActions: ArrayDeque<Pair<String, String>>,
    ): Boolean {
        val fgPkg = runCatching { scheduler.foregroundPackage() }.getOrNull() ?: ""
        val initObs = scheduler.snapshot()
        val shortcut = actTreeCache.findShortcut(initObs, prompt, fgPkg)
        if (shortcut != null && shortcut.isNotEmpty()) {
            _events.tryEmit(
                Event.Thought(sessionId, 0, "⚡ ActTree Cache HIT: Replaying ${shortcut.size} verified action steps...")
            )
            val replayed = actTreeCache.replayWithVerification(shortcut, sessionId) { s, tool, ok ->
                _events.tryEmit(
                    Event.PhaseChanged(sessionId, "Replaying cached action $tool (${if (ok) "✓" else "✗"})")
                )
            }
            if (replayed) {
                finishGoalSuccess(
                    sessionId = sessionId,
                    prompt = prompt,
                    completionText = "Task completed instantly via ActTree replay.",
                    thought = "Replayed cached sequence from ActTree DAG.",
                    usage = LlmUsage(0, 0, 0),
                    step = 1,
                    recentActions = recentActions,
                    tuning = tuning,
                    gameMode = false
                )
                return true
            }
        }
        return false
    }

    /**
     * ACTION-MEMO REPLAY: when [observation] matches a state that already
     * produced a VERIFIED successful screen-modifying action in this session,
     * re-dispatch it through the full execution path (re-grounding, events,
     * behavior recording) and verify again. Returns the post-action snapshot
     * for the caller to reuse as the next observation, or null when nothing
     * should be replayed (caller proceeds with the normal LLM path). Any
     * replay failure evicts the memo entry — a screen that stopped being
     * actionable must not replay a dead action.
     */
    private suspend fun tryMemoReplay(
        sessionId: String,
        step: Int,
        observation: String,
        recentActions: ArrayDeque<Pair<String, String>>,
        plannerPlan: Planner.Plan?,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
    ): String? {
        val sessionMemo = actionMemo[sessionId] ?: return null
        val stateFp = verifier.digestState(observation)
        val memo = sessionMemo[stateFp] ?: return null
        val replays = memoReplayCounts.getOrPut(sessionId) { 0 }
        if (replays >= MAX_MEMO_REPLAYS_PER_SESSION) return null
        val (toolName, toolArgs) = memo
        if (!isScreenModifyingTool(toolName, toolArgs)) {
            sessionMemo.remove(stateFp)
            return null
        }
        val replayTc = com.manticlaw.app.data.model.LlmToolCall(
            id = UUID.randomUUID().toString(),
            name = toolName,
            arguments = toolArgs,
        )
        val (_, result, call) = executeSingleToolCall(sessionId, step, replayTc, tuning)
        if (!result.success) {
            sessionMemo.remove(stateFp)
            return null
        }
        val postSnap = runCatchingCancellable { scheduler.snapshot() }.getOrNull()
        val verify = verifier.verifyLastDetailed(sessionId, call, postSnap)
        if (!verify.ok || postSnap == null || verifier.digestState(postSnap) == stateFp) {
            // Replay failed or had no visible effect — drop the memo so the
            // LLM gets a chance to act on this screen instead.
            sessionMemo.remove(stateFp)
            return null
        }
        // Feed the stuck/loop detectors like a normal step.
        synchronized(recentActions) {
            recentActions.addLast("memo_replay($toolName)" to stateFp)
            if (recentActions.size > 8) recentActions.removeFirst()
        }
        // PLAN PROGRESS: tick the current step when the replayed action
        // plausibly implements its intent.
        val nextIntent = plannerPlan?.nextStep?.intent
        if (nextIntent == null || planStepPlausiblyDone(nextIntent, toolName, toolArgs)) {
            plannerPlan?.markNextStepDone()
            if (plannerPlan != null) {
                runCatchingCancellable { planRepo.save(sessionId, plannerPlan!!) }
            }
        }
        memoReplayCounts[sessionId] = replays + 1
        _events.tryEmit(
            Event.Thought(
                sessionId,
                step,
                "⚡ Action memo hit: same screen as a verified step — replayed '$toolName' without LLM"
            )
        )
        logger.logInfo(sessionId, step, "action-memo replay: '$toolName' replayed without LLM")
        return postSnap
    }

    private suspend fun handleFailureDiagnosisAndReplanning(
        sessionId: String,
        step: Int,
        prompt: String,
        observation: String,
        call: ToolCall,
        stuckCount: Int,
        cfg: com.manticlaw.app.data.prefs.ModelConfig,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
        currentPlan: Planner.Plan?,
    ): Planner.Plan? {
        var updatedPlan = currentPlan
        val verifyResult = verifier.verifyLastDetailed(sessionId, call)
        val diagnosis = diagnosisEngine.diagnose(call, verifyResult, null, stuckCount)
        val diagObservation = diagnosisEngine.buildErrorObservation(diagnosis, call)
        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.SYSTEM,
                content = diagObservation,
                timestamp = System.currentTimeMillis()
            )
        )
        _events.tryEmit(Event.Thought(sessionId, step, diagObservation, isFinal = false))

        if (tuning.enablePlanner && (diagnosis.escalateToReplan || currentPlan != null)) {
            val failureReason = "${diagnosis.reason.name}: ${diagnosis.suggestedFix}"
            val replanned = runCatchingCancellable {
                if (currentPlan != null) {
                    planner.replan(cfg, prompt, observation, currentPlan, failureReason)
                } else {
                    plannerAgent.replanWithDiagnosis(prompt, observation, failureReason, cfg).plan
                }
            }.getOrNull()
            if (replanned != null) {
                updatedPlan = replanned
                recordUsage(
                    sessionId,
                    estimateUsage(
                        LlmClient.Message("system", "planner"),
                        listOf(LlmClient.Message("user", "$prompt\n$observation\n$failureReason")),
                        planner.renderForPrompt(replanned).orEmpty()
                    )
                )
                runCatchingCancellable { planRepo.save(sessionId, replanned) }
                logger.logInfo(
                    sessionId,
                    step,
                    "DiagnosisEngine: replanned after ${diagnosis.reason.name} (${replanned.steps.size} steps remaining)"
                )
            }
        }
        return updatedPlan
    }

    private suspend fun finishGoalSuccess(
        sessionId: String,
        prompt: String,
        completionText: String,
        thought: String?,
        usage: LlmUsage,
        step: Int,
        recentActions: ArrayDeque<Pair<String, String>>,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
        gameMode: Boolean,
    ) {
        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.ASSISTANT,
                content = completionText,
                timestamp = System.currentTimeMillis(),
                thoughts = if (!thought.isNullOrBlank()) listOf(thought) else emptyList(),
            )
        )
        recordUsage(sessionId, usage)
        _events.tryEmit(Event.StepFinished(sessionId, step, usage))
        sessions.updateSessionStats(sessionId, stepDelta = 1, tokenDelta = usage.totalTokens)
        _events.tryEmit(Event.Completed(sessionId, completionText))
        sessions.setStatus(sessionId, SessionStatus.DONE)
        if (tuning.planCaching && !gameMode) {
            val actions = synchronized(recentActions) { recentActions.map { it.first } }
            if (actions.isNotEmpty()) {
                runCatching { learning.recordSuccessfulPlan(prompt, actions) }
            }
        }
        runCatchingCancellable { planRepo.delete(sessionId) }
        clearHistoryCache(sessionId)
        learning.clearLessonCache(sessionId)
        episodeRecorder.finish(sessionId, "DONE")
        scope.launch {
            runCatchingCancellable { learning.runPostSessionPipeline(sessionId) }
            runCatchingCancellable {
                val currentPkg = runCatching { scheduler.foregroundPackage() }.getOrNull() ?: ""
                val steps = trajectoryWriter.readSteps(sessionId)
                if (steps.isNotEmpty()) {
                    actTreeCache.recordSuccess(prompt, currentPkg, steps, emptyList())
                    experienceStore.generateAndSave(sessionId, prompt, currentPkg, steps)
                }
                val session = sessions.getById(sessionId)
                val llmMessages = session?.messages?.map {
                    LlmClient.Message(role = it.role.name.lowercase(), content = it.content)
                } ?: emptyList()
                if (llmMessages.isNotEmpty()) {
                    preferenceExtractor.extractAndStore(sessionId, llmMessages)
                }
            }
        }
    }

    private suspend fun runReasoningLoop(
        sessionId: String,
        goal: String,
        cfg: com.manticlaw.app.data.prefs.ModelConfig,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
    ) {
        _events.tryEmit(Event.PhaseChanged(sessionId, "🧠 Planning workflow..."))

        var totalSteps = 0
        var planStepIndex = 0
        val completedSteps = mutableListOf<String>()
        val actionHistory = mutableListOf<String>()

        val initialObservation = scheduler.snapshot()
        var plannerOutput = plannerAgent.plan(
            goal = goal,
            observation = initialObservation,
            actionHistory = actionHistory,
            completedSteps = completedSteps,
            cfg = cfg
        )
        var plan = plannerOutput.plan
        runCatchingCancellable { planRepo.save(sessionId, plan) }

        while (!plannerOutput.isGoalComplete && totalSteps < tuning.maxSteps && plan.nextStep != null) {
            if (isStopRequested(sessionId)) {
                throw CancellationException("User requested stop for session $sessionId")
            }
            val currentSubgoal = plan.nextStep ?: break
            planStepIndex++
            _events.tryEmit(
                Event.PhaseChanged(sessionId, "🎯 Subgoal $planStepIndex/${plan.steps.size}: ${currentSubgoal.intent}")
            )

            val execResult = executorAgent.executeSubgoal(
                sessionId = sessionId,
                subgoalIndex = planStepIndex,
                step = currentSubgoal,
                fullGoal = goal,
                cfg = cfg,
                maxSubgoalSteps = 5,
                eventSink = { _events.tryEmit(it) }
            )

            totalSteps += execResult.stepsExecuted
            actionHistory.add("Subgoal '${currentSubgoal.intent}': ${execResult.summary}")
            if (execResult.success) {
                plan.markNextStepDone()
                completedSteps.add(currentSubgoal.intent)
                runCatchingCancellable { planRepo.save(sessionId, plan) }
            }

            // Re-evaluate with PlannerAgent
            val nextObs = scheduler.snapshot()
            plannerOutput = plannerAgent.evaluate(
                goal = goal,
                plan = plan,
                lastStepResult = execResult.summary,
                observation = nextObs,
                cfg = cfg
            )
            plan = plannerOutput.plan
            runCatchingCancellable { planRepo.save(sessionId, plan) }
        }

        val finalSummary = plannerOutput.completionSummary
            ?: if (completedSteps.isNotEmpty()) "Completed subgoals:\n" + completedSteps.joinToString("\n") {
                "✓ $it"
            } else "Task completed."

        sessions.appendMessage(
            sessionId,
            ChatMessage(
                id = UUID.randomUUID().toString(),
                role = ChatMessage.Role.ASSISTANT,
                content = finalSummary,
                timestamp = System.currentTimeMillis()
            )
        )
        _events.tryEmit(Event.Completed(sessionId, finalSummary))
        sessions.setStatus(sessionId, SessionStatus.DONE)
        episodeRecorder.finish(sessionId, "DONE")
        scope.launch {
            runCatchingCancellable { learning.runPostSessionPipeline(sessionId) }
            runCatchingCancellable {
                val currentPkg = runCatching { scheduler.foregroundPackage() }.getOrNull() ?: ""
                val steps = trajectoryWriter.readSteps(sessionId)
                if (steps.isNotEmpty()) {
                    actTreeCache.recordSuccess(goal, currentPkg, steps, emptyList())
                    experienceStore.generateAndSave(sessionId, goal, currentPkg, steps)
                }
                val session = sessions.getById(sessionId)
                val llmMessages = session?.messages?.map {
                    LlmClient.Message(role = it.role.name.lowercase(), content = it.content)
                } ?: emptyList()
                if (llmMessages.isNotEmpty()) {
                    preferenceExtractor.extractAndStore(sessionId, llmMessages)
                }
            }
        }
    }

    private suspend fun setupGameMode(
        sessionId: String,
        prompt: String,
        chatMode: Boolean,
        webSearchMode: Boolean,
    ): Boolean {
        if (chatMode || webSearchMode) return false
        val gameApp = parseGameRequest(prompt) ?: return false
        val launched = runCatchingCancellable { scheduler.launchAppByName(gameApp) }.getOrDefault(false)
        return if (launched) {
            logger.logInfo(sessionId, 0, "game mode: launched '$gameApp' — entering game loop")
            _events.tryEmit(Event.PhaseChanged(sessionId, "🎮 Playing $gameApp..."))
            sessions.appendMessage(
                sessionId,
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatMessage.Role.SYSTEM,
                    content = "🎮 Game mode: '$gameApp' launched. The agent will play the game on the screen.",
                    timestamp = System.currentTimeMillis(),
                )
            )
            true
        } else {
            logger.logInfo(sessionId, 0, "game mode: could not launch '$gameApp' — falling back to agent loop")
            false
        }
    }

    private suspend fun validateModelConfig(
        sessionId: String,
        cfg: com.manticlaw.app.data.prefs.ModelConfig,
        chatMode: Boolean,
    ): Boolean {
        if (cfg.provider != com.manticlaw.app.data.prefs.LlmProvider.LITERT) {
            if (cfg.apiKey.isBlank()) {
                val providerName = when (cfg.provider) {
                    com.manticlaw.app.data.prefs.LlmProvider.GEMINI -> "Gemini"
                    com.manticlaw.app.data.prefs.LlmProvider.OPENAI_COMPAT -> "AI Provider"
                    else -> "AI Provider"
                }
                failSession(
                    sessionId,
                    "⚠️ No API key configured for $providerName. Please open Settings -> AI Provider and enter your API key, or switch to on-device LiteRT."
                )
                return false
            }
            if (cfg.provider == com.manticlaw.app.data.prefs.LlmProvider.OPENAI_COMPAT && cfg.baseUrl.isBlank()) {
                failSession(
                    sessionId,
                    "⚠️ No Base URL configured. Please open Settings -> AI Provider."
                )
                return false
            }
        }
        if (cfg.model.isBlank()) {
            failSession(
                sessionId,
                "⚠️ No model name configured. Please open Settings -> AI Provider."
            )
            return false
        }

        if (!chatMode && cfg.provider != com.manticlaw.app.data.prefs.LlmProvider.LITERT &&
            !networkMonitor.isCurrentlyOnline()
        ) {
            val note = "⚠ Offline — running on the on-device local model. Device automation still works (text actions), but capability is reduced."
            sessions.appendMessage(
                sessionId,
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatMessage.Role.SYSTEM,
                    content = note,
                    timestamp = System.currentTimeMillis(),
                )
            )
            _events.tryEmit(Event.Thought(sessionId, 0, note, isFinal = false))
        }
        return true
    }

    /**
     * Mid-task steering only: replan when the user injected a new instruction
     * mid-run. The step-1 plan creation is no longer done here — it runs in
     * parallel with the main LLM call via [startPlannerForStep1], so the first
     * step of a task doesn't wait for a serial plan round-trip.
     */
    private suspend fun updatePlannerForMidTask(
        sessionId: String,
        prompt: String,
        observation: String,
        currentPlan: Planner.Plan?,
        midTaskMessage: String?,
        cfg: com.manticlaw.app.data.prefs.ModelConfig,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
    ): Planner.Plan? {
        var plan = currentPlan
        if (midTaskMessage != null && tuning.enablePlanner && plan != null) {
            val updatePrompt = "$prompt\n[User updated instruction]: $midTaskMessage"
            val replanned = runCatchingCancellable {
                planner.replan(
                    cfg,
                    updatePrompt,
                    observation,
                    plan,
                    "User provided updated instruction: $midTaskMessage"
                )
            }.getOrNull()
            if (replanned != null) {
                plan = replanned
                runCatchingCancellable { planRepo.save(sessionId, plan) }
            }
        }
        return plan
    }

    /**
     * PLANNER-PARALLEL: kicks off the step-1 plan LLM call in the background
     * so it overlaps the main agent LLM call. Returns null when no planning
     * applies (plan already exists, planner disabled, chat/game mode, not
     * step 1, blank observation). The caller awaits the returned deferred at
     * the top of the next loop iteration — the plan guides steps ≥ 2, where
     * the screen context has actually changed, instead of delaying step 1.
     *
     * The deferred is created on a scope derived from the current coroutine
     * context, so session stop / supersession cancels the in-flight plan call
     * along with the run.
     */
    private suspend fun startPlannerForStep1(
        prompt: String,
        step: Int,
        observation: String,
        currentPlan: Planner.Plan?,
        cfg: com.manticlaw.app.data.prefs.ModelConfig,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
        chatMode: Boolean,
        gameMode: Boolean,
    ): Deferred<Planner.Plan?>? {
        if (currentPlan != null || !tuning.enablePlanner || chatMode || gameMode || step != 1 || observation.isBlank()) {
            return null
        }
        return CoroutineScope(coroutineContext).async {
            runCatchingCancellable { planner.makePlan(cfg, prompt, observation) }.getOrNull()
        }
    }

    private suspend fun checkUiLoop(
        sessionId: String,
        observation: String,
        gameMode: Boolean,
        isLikelyChatOnly: Boolean,
    ) {
        if (!gameMode && !isLikelyChatOnly && observation.isNotBlank() &&
            !observation.contains("accessibility service not connected", ignoreCase = true)
        ) {
            val stateSig = verifier.digestState(observation)
            if (stateSig != "unobservable" && stateSig != "empty" && verifier.detectLoop(sessionId, stateSig)) {
                _events.tryEmit(Event.LoopDetected(sessionId))
                sessions.appendMessage(
                    sessionId,
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        role = ChatMessage.Role.SYSTEM,
                        content = "⚠ Agent detected UI loop (same screen 3x). Trying alternative action.",
                        timestamp = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    private data class ObservationResult(
        val observation: String,
        val usedVision: Boolean,
        val isLikelyChatOnly: Boolean,
    )

    private suspend fun resolveObservation(
        sessionId: String,
        prompt: String,
        chatMode: Boolean,
        webSearchMode: Boolean,
        gameMode: Boolean,
        recentActions: ArrayDeque<Pair<String, String>>,
        reusableObservation: String?,
        cfg: com.manticlaw.app.data.prefs.ModelConfig,
        tuning: com.manticlaw.app.data.prefs.AgentTuning,
    ): ObservationResult {
        val fgPkg = runCatching { scheduler.foregroundPackage() }.getOrNull()
        val isManticlawInForeground = fgPkg == ctx.packageName || fgPkg == "com.manticlaw.app"
        val hadDeviceAction = synchronized(recentActions) {
            recentActions.any { (sig, _) ->
                sig.startsWith("device_action(") || sig.startsWith("tap_element(") || sig.startsWith("tap_element_visual(") || sig.startsWith("auto_fill_form(") || sig.startsWith("run_macro(")
            }
        }
        val isLikelyChatOnly = chatMode || webSearchMode ||
            (promptLooksConversational(prompt) && !hadDeviceAction && isManticlawInForeground)
        _events.tryEmit(
            Event.PhaseChanged(
                sessionId,
                when {
                    isLikelyChatOnly -> "Thinking..."
                    gameMode -> "👁 Watching the game..."
                    else -> "Observing screen..."
                }
            )
        )

        if (tuning.useHybridPerception && !isLikelyChatOnly && !gameMode) {
            // PERF: no capture here — pass the (free) last MediaProjection
            // frame; HybridPerception only performs the expensive one-shot
            // capture when the accessibility tree turns out unhelpful and
            // the VLM fallback actually runs. A rich tree now costs zero
            // screenshots per step instead of one.
            val perception = hybridPerception.perceive(
                ScreenCaptureService.latestFrameBytes(),
                prompt,
                reusableObservation
            )
            return when (perception) {
                is com.manticlaw.app.vision.HybridPerception.PerceptionResult.Structured -> {
                    ObservationResult(perception.rawSnapshot, usedVision = false, isLikelyChatOnly = false)
                }
                is com.manticlaw.app.vision.HybridPerception.PerceptionResult.Visual -> {
                    ObservationResult(
                        "[HYBRID VISION FALLBACK]\n${perception.vlmDescription}",
                        usedVision = true,
                        isLikelyChatOnly = false
                    )
                }
            }
        }

        var observation = if (isLikelyChatOnly) "" else (reusableObservation ?: scheduler.snapshot())
        var usedVision = false
        if ((gameMode || !isLikelyChatOnly) && cfg.vlmApiKey.isNotBlank() &&
            (
                gameMode || observation.isBlank() || observation.length < 80 ||
                    observation.contains("accessibility service not connected", ignoreCase = true)
                )
        ) {
            _events.tryEmit(Event.PhaseChanged(sessionId, "Vision fallback..."))
            var png: ByteArray? = ScreenCaptureService.latestFrameBytes()
            if (png == null || png.isEmpty()) png = scheduler.screenshot()
            if (png != null && png.isNotEmpty()) {
                val vlmAnswer = runCatchingCancellable {
                    val annotations = runCatchingCancellable { scheduler.clickableElements() }
                        .getOrDefault(emptyList())
                    if (gameMode) {
                        vlm.describe(
                            png,
                            "You are playing a game on this screen. Describe the current game state in detail: score, tiles/board layout, obstacles, position of the player character, buttons, and any visible numbers or labels. Be concise but complete — the agent decides its next move (tap/swipe/drag) from this description."
                        )
                    } else if (annotations.isEmpty()) {
                        vlm.describe(
                            png,
                            "Describe the current screen. List interactive elements with their approximate tap coordinates (x, y). Be concise."
                        )
                    } else {
                        vlm.describeWithAnnotation(
                            png,
                            "Describe the current screen. List interactive elements and their exact TAP coordinates (x, y) for the annotated elements. Be concise.",
                            annotations
                        )
                    }
                }.getOrNull()
                if (!vlmAnswer.isNullOrBlank()) {
                    observation = "[VISION FALLBACK]\n$vlmAnswer"
                    usedVision = true
                }
            }
        }
        return ObservationResult(observation, usedVision, isLikelyChatOnly)
    }

    private data class FallbackParseOutcome(
        val toolCalls: List<com.manticlaw.app.data.model.LlmToolCall>,
        val streamHadToolCall: Boolean,
        val isMalformedRetry: Boolean = false,
        val isTerminalError: Boolean = false,
        val errorMessage: String? = null,
    )

    private suspend fun parseFallbackActionsDetailed(
        sessionId: String,
        step: Int,
        thought: String,
        malformedCallCount: Int,
        malformedLimit: Int,
    ): FallbackParseOutcome {
        val detailedParse = ActionLineParser.parseDetailed(thought)
        return when (detailedParse) {
            is ActionLineParser.ParseResult.Success -> {
                FallbackParseOutcome(
                    toolCalls = detailedParse.calls,
                    streamHadToolCall = true
                )
            }
            is ActionLineParser.ParseResult.Malformed -> {
                val currentAttempt = malformedCallCount + 1
                logger.logWarning(
                    sessionId,
                    step,
                    "Malformed action syntax ($currentAttempt/$malformedLimit): ${detailedParse.reason}"
                )
                if (currentAttempt >= malformedLimit) {
                    FallbackParseOutcome(
                        toolCalls = emptyList(),
                        streamHadToolCall = false,
                        isTerminalError = true,
                        errorMessage = "Model generated $malformedLimit consecutive malformed tool calls. Last error: ${detailedParse.reason}"
                    )
                } else {
                    val correction = "⚠ Format Error ($currentAttempt/$malformedLimit): ${detailedParse.reason}\n" +
                        "Please format actions using standard JSON tool_calls or the format:\n" +
                        "ACTION: tap(x, y) or ACTION: type(\"text\") or ACTION: launch(\"app\")"
                    sessions.appendMessage(
                        sessionId,
                        ChatMessage(
                            id = UUID.randomUUID().toString(),
                            role = ChatMessage.Role.SYSTEM,
                            content = correction,
                            timestamp = System.currentTimeMillis(),
                        )
                    )
                    _events.tryEmit(Event.Thought(sessionId, step, correction, isFinal = false))
                    FallbackParseOutcome(
                        toolCalls = emptyList(),
                        streamHadToolCall = false,
                        isMalformedRetry = true
                    )
                }
            }
            is ActionLineParser.ParseResult.NoToolCall -> {
                FallbackParseOutcome(toolCalls = emptyList(), streamHadToolCall = false)
            }
        }
    }
}

private val SOURCE_TITLE_REGEX = Regex("^\\d+\\.\\s+(.+)$")
private val SOURCE_URL_REGEX = Regex("URL:\\s*(https?://\\S+)")

/**
 * Appends the deterministic ChatGPT-style "Sources" block under a WEB_SEARCH
 * answer. No-op when search mode is off, no results were captured, or the
 * model already wrote its own sources section. Lives outside [runLoopInner] —
 * its bytecode would otherwise push that method past the JVM 64KB limit.
 */
private fun appendSearchSources(
    finalContent: String,
    sources: List<Pair<String, String>>,
    webSearchMode: Boolean,
): String {
    if (!webSearchMode || sources.isEmpty()) return finalContent
    val alreadyHasSources = finalContent.contains("### Sources", ignoreCase = true) ||
        finalContent.contains("**Sources**", ignoreCase = true)
    if (alreadyHasSources) return finalContent
    return buildString {
        append(finalContent)
        append("\n\n### Sources\n")
        sources.take(5).forEach { (title, url) ->
            append("- [")
            append(title.replace("[", "").replace("]", ""))
            append("](")
            append(url)
            append(")\n")
        }
    }
}

/**
 * Extracts (title, url) pairs from a web-search tool result in the registry's
 * canonical format — "N. Title" followed by a "URL: https://..." line. Feeds
 * the deterministic ChatGPT-style Sources section appended to WEB_SEARCH
 * answers (the loop captures these in step 1; the final-answer path renders
 * them even when the model omits its own citations).
 */
private fun parseSourcePairs(content: String): List<Pair<String, String>> {
    if (content.isBlank()) return emptyList()
    val out = mutableListOf<Pair<String, String>>()
    var pendingTitle: String? = null
    for (rawLine in content.lineSequence()) {
        val line = rawLine.trim()
        SOURCE_TITLE_REGEX.find(line)?.let { pendingTitle = it.groupValues[1].trim() }
        SOURCE_URL_REGEX.find(line)?.let { m ->
            val url = m.groupValues[1]
            out += (pendingTitle?.takeIf { it.isNotBlank() } ?: url) to url
            pendingTitle = null
        }
    }
    return out
}
