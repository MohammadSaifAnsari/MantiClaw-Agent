package com.manticlaw.app.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore by preferencesDataStore(name = "manticlaw_settings")

/**
 * Which LLM backend the agent loop talks to.
 *
 *   - OPENAI_COMPAT: any OpenAI-compatible endpoint (GLM, OpenAI, Anthropic,
 *                    Moonshot, Ollama, vLLM, LM Studio). Uses [LlmClient].
 *   - GEMINI:        Google Gemini via the native REST API. Uses [GeminiClient]
 *                    with `x-goog-api-key` auth — bypasses the OpenAI shim.
 *   - LITERT:        On-device inference via LiteRT. Uses [LocalLlmClient]
 *                    with a bundled .tflite model — no network required.
 */
enum class LlmProvider {
    OPENAI_COMPAT,
    GEMINI,
    LITERT;

    companion object {
        fun fromString(s: String?): LlmProvider = when (s?.lowercase()?.trim()) {
            "gemini" -> GEMINI
            "litert", "local", "on-device" -> LITERT
            else -> OPENAI_COMPAT
        }
    }
}

/**
 * Agent LLM configuration. The original Manticlaw supports separate providers
 * for Agent / STT / VLM; we model all three here. Each can point to a different
 * OpenAI-compatible endpoint.
 *
 * The [provider] field selects which backend the agent loop uses. When GEMINI,
 * the [apiKey] is the Google AI Studio key (sent as x-goog-api-key). When
 * LITERT, [model] is "local-<family>:<path>" and [apiKey] is unused.
 */
enum class SearchEngine {
    DUCKDUCKGO,
    SEARXNG,
    BING,
    TAVILY;

    companion object {
        fun fromString(s: String?): SearchEngine = when (s?.lowercase()?.trim()) {
            "searxng" -> SEARXNG
            "bing" -> BING
            "tavily" -> TAVILY
            else -> DUCKDUCKGO
        }
    }
}

data class ModelConfig(
    // Provider routing — OPENAI_COMPAT (default), GEMINI, or LITERT
    val provider: LlmProvider = LlmProvider.OPENAI_COMPAT,
    // Agent model — primary reasoning LLM
    val baseUrl: String = "https://open.bigmodel.cn/api/paas/v4",
    val apiKey: String = "",
    val model: String = "glm-4.6",
    val temperature: Float = 0.2f,
    val maxTokens: Int = 2048,
    // Speech-to-text (STT) — e.g. SiliconFlow SenseVoice Small
    val sttBaseUrl: String = "https://api.siliconflow.cn/v1/audio/transcriptions",
    val sttApiKey: String = "",
    val sttModel: String = "FunAudioLLM/SenseVoiceSmall",
    // Vision LLM (VLM) — for screenshot / frame understanding
    val vlmBaseUrl: String = "https://openrouter.ai/api/v1",
    val vlmApiKey: String = "",
    val vlmModel: String = "qwen/qwen3.6-flash",
    // Fallback LLM — used when primary LLM errors or rate limits
    val fallbackModel: String = "gemini-2.5-flash",
    val searchEngine: SearchEngine = SearchEngine.DUCKDUCKGO,
    val failoverEnabled: Boolean = false,
)

/**
 * Built-in provider presets — mirrors the original Manticlaw provider table.
 * Used by the Settings screen to let the user pick a provider and auto-fill
 * the base URL + example model ID.
 */
data class ProviderPreset(
    val id: String,
    val label: String,
    val baseUrl: String,
    val exampleModel: String,
)

/** Latest Gemini models available via the Google AI Studio REST API. */
val GeminiModels: List<String> = listOf(
    // ── Gemini 3.x ──
    "gemini-3.5-flash",
    "gemini-3.1-pro-preview",
    "gemini-3-flash-preview",
    "gemini-3.1-flash-lite",
    // ── Gemini 2.5 ──
    "gemini-2.5-flash",
    "gemini-2.5-flash-lite",
    "gemini-2.5-pro",
)

val ProviderPresets: List<ProviderPreset> = listOf(
    ProviderPreset("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "qwen/qwen3.6-flash"),
    ProviderPreset("anthropic", "Anthropic", "https://api.anthropic.com/v1", "claude-opus-4"),
    ProviderPreset("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4.1"),
    ProviderPreset("moonshot", "Moonshot", "https://api.moonshot.cn/v1", "kimi-k2.5"),
    ProviderPreset("minimax", "MiniMax", "https://api.minimax.chat/v1", "MiniMax-M2.5"),
    ProviderPreset("ollama", "Ollama", "http://localhost:11434/v1", "llama3.1:8b"),
    ProviderPreset("nvidia", "NVIDIA", "https://integrate.api.nvidia.com/v1", "meta/llama-3.1-70b-instruct"),
    ProviderPreset("glm", "GLM / Zhipu", "https://open.bigmodel.cn/api/paas/v4", "glm-4.6"),
    // Gemini preset — uses the native GeminiClient (not the OpenAI shim).
    // Selecting this sets provider=GEMINI + the v1beta REST base URL.
    ProviderPreset("gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"),
    // LiteRT preset — on-device inference via LiteRT. Selecting this sets
    // provider=LITERT + a model spec pointing at assets/models/.
    ProviderPreset("litert", "LiteRT (local)", "on-device", "local-gemma:models/gemma-2b.tflite"),
)

data class ChannelConfig(
    val feishuAppId: String = "",
    val feishuAppSecret: String = "",
    val feishuWebhook: String = "",
    val discordWebhook: String = "",
)

@kotlinx.serialization.Serializable
data class UiPrefs(
    val darkMode: Boolean = false,
    val monoFont: Boolean = true,
    val showToolCalls: Boolean = true,
    val showThoughts: Boolean = false,
    val showTokens: Boolean = true,
    val ttsEnabled: Boolean = false,
    val customSystemPrompt: String = "",
    val ttsSpeechRate: Float = 1.0f,
    val ttsPitch: Float = 1.0f,
    val isOledBlack: Boolean = false,
    val autoPurgeDays: Int = 30,
    val touchVisualizer: Boolean = false,
    val searchEngine: String = "DUCKDUCKGO",
    val requireBiometricForSkillInstall: Boolean = false,
    val isDryRun: Boolean = false,
    val userEmail: String = "",
    val userPhone: String = "",
    val userName: String = "",
)

data class PermissionsState(
    val accessibility: Boolean = false,
    val overlay: Boolean = false,
    val screenCapture: Boolean = false,
    val camera: Boolean = false,
    val mic: Boolean = false,
    val media: Boolean = false,
    val notifications: Boolean = false,
)

/**
 * Tunable agent-loop constants (Hermes-improvement: de-hardcoded). Previously
 * these were magic numbers baked into AgentLoop (maxSteps = 24, 45s step
 * timeout, 6-min session timeout, memory cap 50). They now live here so they can
 * be changed without a rebuild. [useStructuredTools] toggles the Hermes-style
 * function-calling path; [enablePlanner] toggles plan-then-act.
 */
data class AgentTuning(
    val maxSteps: Int = 24,
    val planCaching: Boolean = true,
    val negativeLearning: Boolean = true,
    val stepTimeoutMs: Long = 45_000L,
    val sessionTimeoutMs: Long = 360_000L,
    val memoryCap: Int = 50,
    val stuckThreshold: Int = 5,
    val useStructuredTools: Boolean = true,
    val enablePlanner: Boolean = true,
    /** ADAPTIVE-TIMEOUT: when true, step timeout adjusts dynamically based on
     *  recent response latencies using exponential moving average (EMA). When
     *  false, uses the static [stepTimeoutMs] value. */
    val adaptiveTimeout: Boolean = true,
    /** CONTEXT-SUMMARIZATION: token limit for the context window. When the
     *  estimated token count of system prompt + history approaches this limit
     *  (typically 80% of the value), older messages are summarized to preserve
     *  recent context while staying within the model's context window. Default
     *  32000 tokens matches modern model windows (GPT-4o 128k, Claude 200k,
     *  Gemini 128k+); the previous 8000 default tripped lossy compaction
     *  around step 6-13 of a 24-step session. Set to 0 to disable
     *  summarization (history grows unbounded). */
    val contextWindowTokens: Int = 32_000,
    /** STEP-DELAY: optional delay (in ms) inserted between agent steps for UI visual debugging or rate limit mitigation. Default 0 — the delay only made every task slower for no functional gain. */
    val stepDelayMs: Long = 0L,
    /** REASONING-MODE: MobileRun-style dual-agent mode (PlannerAgent + ExecutorAgent) for complex multi-step reasoning. */
    val reasoningMode: Boolean = false,
    /** VISION-GRID: Overlays a labeled coordinate grid (A1-J10) on screenshots before sending to VLM. */
    val useGridOverlay: Boolean = false,
    /** HYBRID-PERCEPTION: MobiAgent dual-mode perception (XML accessibility primary + VLM SoM fallback). */
    val useHybridPerception: Boolean = true,
    /** GROUNDER-AGENT: MobiAgent dedicated element grounding for precise tap coordinate resolution. */
    val useGrounderAgent: Boolean = true,
)

interface SettingsRepository {
    val modelConfig: Flow<ModelConfig>
    val agentTuning: Flow<AgentTuning>
    val channelConfig: Flow<ChannelConfig>
    val uiPrefs: Flow<UiPrefs>
    val permissions: Flow<PermissionsState>

    /** Emits true when the user has accepted the cloud LLM privacy disclosure, false if not accepted, or null while loading. */
    val privacyAccepted: Flow<Boolean?>

    /** Emits true once the first-run onboarding wizard has been completed or skipped. */
    val onboardingCompleted: Flow<Boolean>

    /** FIX #8: Expose SecureStorage state so the UI can warn about cleartext fallback.
     *  NOTE (M-49): This is a ONE-SHOT Flow — it emits the current state once and
     *  completes. SecureStorage.state is set once at init and does not change at
     *  runtime. Callers should use first() rather than collect() to avoid
     *  expecting reactive updates. */
    val secureStorageState: Flow<SecureStorage.StorageState>

    suspend fun setModelConfig(cfg: ModelConfig)
    suspend fun setAgentTuning(t: AgentTuning)

    fun getApiKeyForProvider(provider: LlmProvider, baseUrl: String): String
    suspend fun setChannelConfig(cfg: ChannelConfig)
    suspend fun setUiPrefs(prefs: UiPrefs)

    /**
     * THEME-FLASH FIX: synchronous read of the user's dark-mode choice for
     * cold start. DataStore is async-only — the first Compose frame used the
     * UiPrefs default (light) and flipped to dark when the store loaded.
     * The SharedPreferences mirror written by [setUiPrefs] is readable on
     * the main thread before composition; falls back to the system setting,
     * matching the DataStore semantics (`darkMode ?: systemDark`).
     */
    fun currentDarkMode(): Boolean

    suspend fun setPermissions(state: PermissionsState)
    fun checkPermissionsLive(): PermissionsState

    /** Mark the privacy disclosure as accepted by the user. */
    suspend fun acceptPrivacyDisclosure()

    /** Revoke / reset the privacy disclosure acceptance. */
    suspend fun revokePrivacyDisclosure()

    /** Mark the first-run onboarding wizard as completed. */
    suspend fun completeOnboarding()
}

@Singleton
class SettingsRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val ctx: Context,
    private val secure: SecureStorage,
) : SettingsRepository {

    /** THEME-FLASH FIX: synchronous mirror of darkMode (DataStore is async). */
    private val syncPrefs: android.content.SharedPreferences =
        ctx.getSharedPreferences("ui_sync", android.content.Context.MODE_PRIVATE)

    override fun currentDarkMode(): Boolean {
        if (syncPrefs.contains("ui.dark_mode")) {
            return syncPrefs.getBoolean("ui.dark_mode", false)
        }
        val systemDark = ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        return systemDark
    }

    private object Keys {
        // Agent model
        val provider = stringPreferencesKey("llm.provider")
        val baseUrl = stringPreferencesKey("llm.base_url")
        val apiKey = stringPreferencesKey("llm.api_key")
        val model = stringPreferencesKey("llm.model")
        val temp = stringPreferencesKey("llm.temperature")
        val maxTokens = intPreferencesKey("llm.max_tokens")

        // Agent tuning (Hermes improvements — de-hardcoded loop constants)
        val agentPlanCaching = booleanPreferencesKey("agent.plan_caching")
        val agentNegativeLearning = booleanPreferencesKey("agent.negative_learning")
        val agentMaxSteps = intPreferencesKey("agent.max_steps")
        val agentStepTimeoutMs = longPreferencesKey("agent.step_timeout_ms")
        val agentSessionTimeoutMs = longPreferencesKey("agent.session_timeout_ms")
        val agentMemoryCap = intPreferencesKey("agent.memory_cap")
        val agentStuckThreshold = intPreferencesKey("agent.stuck_threshold")
        val agentUseStructuredTools = booleanPreferencesKey("agent.use_structured_tools")
        val agentEnablePlanner = booleanPreferencesKey("agent.enable_planner")
        val agentAdaptiveTimeout = booleanPreferencesKey("agent.adaptive_timeout")
        val agentContextWindowTokens = intPreferencesKey("agent.context_window_tokens") // legacy, unread
        val agentContextWindowTokensV2 = intPreferencesKey("agent.context_window_tokens.v2")
        val agentStepDelayMs = longPreferencesKey("agent.step_delay_ms")
        val agentReasoningMode = booleanPreferencesKey("agent.reasoning_mode")
        val agentUseGridOverlay = booleanPreferencesKey("agent.use_grid_overlay")
        val agentUseHybridPerception = booleanPreferencesKey("agent.use_hybrid_perception")
        val agentUseGrounderAgent = booleanPreferencesKey("agent.use_grounder_agent")

        // STT (speech-to-text)
        val sttBaseUrl = stringPreferencesKey("stt.base_url")
        val sttApiKey = stringPreferencesKey("stt.api_key")
        val sttModel = stringPreferencesKey("stt.model")

        // VLM (vision LLM)
        val vlmBaseUrl = stringPreferencesKey("vlm.base_url")
        val vlmApiKey = stringPreferencesKey("vlm.api_key")
        val vlmModel = stringPreferencesKey("vlm.model")
        val fallbackModel = stringPreferencesKey("llm.fallback_model")
        val failoverEnabled = booleanPreferencesKey("llm.failover_enabled")

        // Channel
        val feishuAppId = stringPreferencesKey("ch.feishu_app_id")
        val feishuAppSecret = stringPreferencesKey("ch.feishu_app_secret")
        val feishuWebhook = stringPreferencesKey("ch.feishu_webhook")
        val discordWebhook = stringPreferencesKey("ch.discord_webhook")

        // UI
        val darkMode = booleanPreferencesKey("ui.dark_mode")
        val monoFont = booleanPreferencesKey("ui.mono_font")
        val showToolCalls = booleanPreferencesKey("ui.show_tool_calls")
        val showThoughts = booleanPreferencesKey("ui.show_thoughts")
        val showTokens = booleanPreferencesKey("ui.show_tokens")
        val ttsEnabled = booleanPreferencesKey("ui.tts_enabled")
        val customSystemPrompt = stringPreferencesKey("ui.custom_system_prompt")
        val ttsSpeechRate = floatPreferencesKey("ui.tts_speech_rate")
        val ttsPitch = floatPreferencesKey("ui.tts_pitch")
        val isOledBlack = booleanPreferencesKey("ui.is_oled_black")
        val autoPurgeDays = intPreferencesKey("ui.auto_purge_days")
        val touchVisualizer = booleanPreferencesKey("ui.touch_visualizer")
        val searchEngine = stringPreferencesKey("ui.search_engine")
        val requireBiometricForSkillInstall = booleanPreferencesKey("ui.require_biometric_skill")
        val isDryRun = booleanPreferencesKey("ui.is_dry_run")

        // Privacy disclosure acceptance flag
        val privacyAccepted = booleanPreferencesKey("privacy.cloud_llm_accepted")

        // First-run onboarding wizard completion flag
        val onboardingCompleted = booleanPreferencesKey("onboarding.completed")

        // Permissions (cached; the source of truth is the system)
        val permAccessibility = booleanPreferencesKey("perm.accessibility")
        val permOverlay = booleanPreferencesKey("perm.overlay")
        val permScreenCapture = booleanPreferencesKey("perm.screen_capture")
        val permCamera = booleanPreferencesKey("perm.camera")
        val permMic = booleanPreferencesKey("perm.mic")
        val permMedia = booleanPreferencesKey("perm.media")
        val permAllFiles = booleanPreferencesKey("perm.all_files")
        val permNotifications = booleanPreferencesKey("perm.notifications")
    }

    // FIX #8: Expose SecureStorage state via SettingsRepository so the UI can
    // display a warning when secrets are stored in cleartext (DEBUG FALLBACK)
    // or when SecureStorage has failed entirely (RELEASE FAILED). This lets the
    // Settings screen banner alert users that their API keys may not be protected.
    override val secureStorageState: Flow<SecureStorage.StorageState> =
        // M-49: One-shot Flow — emits once and completes. Callers should use first().
        kotlinx.coroutines.flow.flow { emit(secure.state) }

    // DATASTORE-CORRUPTION HANDLER: a corrupted preferences file makes
    // dataStore.data throw IOException, which previously crashed every
    // collector (Settings screen, agent loop config reads, privacy gate).
    // Emitting emptyPreferences() on corruption degrades to defaults instead
    // of crashing — the user can still open Settings and re-save.
    private val safeData: Flow<androidx.datastore.preferences.core.Preferences> =
        ctx.dataStore.data.catch { e ->
            android.util.Log.e(
                "SettingsRepository",
                "DataStore read failed (corruption?) — falling back to defaults: ${e.message}",
                e
            )
            emit(emptyPreferences())
        }

    // Secrets (API keys, webhooks) are read from SecureStorage (encrypted at
    // rest via Tink + Android Keystore). Non-secret fields come from DataStore.
    override val agentTuning: Flow<AgentTuning> = safeData.map { p ->
        AgentTuning(
            maxSteps = p[Keys.agentMaxSteps] ?: 24,
            planCaching = p[Keys.agentPlanCaching] ?: true,
            negativeLearning = p[Keys.agentNegativeLearning] ?: true,
            stepTimeoutMs = p[Keys.agentStepTimeoutMs] ?: 45_000L,
            sessionTimeoutMs = p[Keys.agentSessionTimeoutMs] ?: 360_000L,
            memoryCap = p[Keys.agentMemoryCap] ?: 50,
            stuckThreshold = p[Keys.agentStuckThreshold] ?: 5,
            useStructuredTools = p[Keys.agentUseStructuredTools] ?: true,
            enablePlanner = p[Keys.agentEnablePlanner] ?: true,
            adaptiveTimeout = p[Keys.agentAdaptiveTimeout] ?: true,
            // v2 key: existing installs stored 8000 under the old key; ignoring
            // it (rather than migrating) gives everyone the corrected default.
            contextWindowTokens = p[Keys.agentContextWindowTokensV2] ?: 32_000,
            stepDelayMs = p[Keys.agentStepDelayMs] ?: 0L,
            reasoningMode = p[Keys.agentReasoningMode] ?: false,
            useGridOverlay = p[Keys.agentUseGridOverlay] ?: false,
            useHybridPerception = p[Keys.agentUseHybridPerception] ?: true,
            useGrounderAgent = p[Keys.agentUseGrounderAgent] ?: true,
        )
    }.flowOn(Dispatchers.IO)

    override val modelConfig: Flow<ModelConfig> = safeData.map { p ->
        val provider = LlmProvider.fromString(p[Keys.provider])
        val storedBaseUrl = p[Keys.baseUrl] ?: "https://open.bigmodel.cn/api/paas/v4"
        val key = when (provider) {
            LlmProvider.GEMINI -> secure.getSecret(SecureStorage.KEY_GEMINI_API_KEY)
            LlmProvider.OPENAI_COMPAT -> {
                // Determine the provider ID to use as a key suffix by comparing trimmed URLs
                val trimmedStored = storedBaseUrl.trimEnd('/')
                val presetMatch = ProviderPresets.find { it.baseUrl.trimEnd('/') == trimmedStored }
                val providerId = presetMatch?.id ?: "custom"
                secure.getSecret("agent.api_key.$providerId")
            }
            LlmProvider.LITERT -> ""
        }
        ModelConfig(
            provider = provider,
            baseUrl = storedBaseUrl,
            apiKey = key,
            model = p[Keys.model] ?: "glm-4.6",
            temperature = (p[Keys.temp] ?: "0.2").toFloatOrNull() ?: 0.2f,
            maxTokens = p[Keys.maxTokens] ?: 2048,
            sttBaseUrl = p[Keys.sttBaseUrl] ?: "https://api.siliconflow.cn/v1/audio/transcriptions",
            sttApiKey = secure.getSecret(SecureStorage.KEY_STT_API_KEY),
            sttModel = p[Keys.sttModel] ?: "FunAudioLLM/SenseVoiceSmall",
            vlmBaseUrl = p[Keys.vlmBaseUrl] ?: "https://openrouter.ai/api/v1",
            vlmApiKey = secure.getSecret(SecureStorage.KEY_VLM_API_KEY),
            vlmModel = p[Keys.vlmModel] ?: "qwen/qwen3.6-flash",
            fallbackModel = p[Keys.fallbackModel] ?: "gemini-2.5-flash",
            failoverEnabled = p[Keys.failoverEnabled] ?: false,
        )
    }
        // D-M10: dedupe before flowOn so a re-emission from DataStore that
        // produces a structurally-equal ModelConfig (e.g. an unrelated key
        // changed in the same prefs file) doesn't trigger a fresh round of
        // SecureStorage reads + downstream reconfiguration. ModelConfig is a
        // data class so distinctUntilChanged uses structural equality.
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    override val channelConfig: Flow<ChannelConfig> = safeData.map { p ->
        ChannelConfig(
            feishuAppId = secure.getSecret(SecureStorage.KEY_FEISHU_APP_ID).ifBlank { p[Keys.feishuAppId].orEmpty() },
            feishuAppSecret = secure.getSecret(SecureStorage.KEY_FEISHU_APP_SECRET),
            feishuWebhook = secure.getSecret(
                SecureStorage.KEY_FEISHU_WEBHOOK
            ).ifBlank { p[Keys.feishuWebhook].orEmpty() },
            discordWebhook = secure.getSecret(SecureStorage.KEY_DISCORD_WEBHOOK),
        )
    }.flowOn(Dispatchers.IO)

    override val uiPrefs: Flow<UiPrefs> = safeData.map { p ->
        val systemDark = ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        UiPrefs(
            darkMode = p[Keys.darkMode] ?: systemDark,
            monoFont = p[Keys.monoFont] ?: true,
            showToolCalls = p[Keys.showToolCalls] ?: true,
            showThoughts = p[Keys.showThoughts] ?: false,
            showTokens = p[Keys.showTokens] ?: true,
            ttsEnabled = p[Keys.ttsEnabled] ?: false,
            customSystemPrompt = p[Keys.customSystemPrompt].orEmpty(),
            ttsSpeechRate = p[Keys.ttsSpeechRate] ?: 1.0f,
            ttsPitch = p[Keys.ttsPitch] ?: 1.0f,
            isOledBlack = p[Keys.isOledBlack] ?: false,
            autoPurgeDays = p[Keys.autoPurgeDays] ?: 30,
            touchVisualizer = p[Keys.touchVisualizer] ?: false,
            searchEngine = p[Keys.searchEngine] ?: "DUCKDUCKGO",
            requireBiometricForSkillInstall = p[Keys.requireBiometricForSkillInstall] ?: false,
            isDryRun = p[Keys.isDryRun] ?: false,
        )
    }.flowOn(Dispatchers.IO)

    override val privacyAccepted: Flow<Boolean?> = safeData.map { p ->
        p[Keys.privacyAccepted] ?: false
    }.flowOn(Dispatchers.IO)

    override val onboardingCompleted: Flow<Boolean> = safeData.map { p ->
        p[Keys.onboardingCompleted] ?: false
    }.flowOn(Dispatchers.IO)

    override val permissions: Flow<PermissionsState> = safeData.map { p ->
        PermissionsState(
            accessibility = p[Keys.permAccessibility] ?: false,
            overlay = p[Keys.permOverlay] ?: false,
            screenCapture = p[Keys.permScreenCapture] ?: false,
            camera = p[Keys.permCamera] ?: false,
            mic = p[Keys.permMic] ?: false,
            media = p[Keys.permMedia] ?: false,
            notifications = p[Keys.permNotifications] ?: false,
        )
    }.flowOn(Dispatchers.IO)

    override fun getApiKeyForProvider(provider: LlmProvider, baseUrl: String): String {
        return when (provider) {
            LlmProvider.GEMINI -> secure.getSecret(SecureStorage.KEY_GEMINI_API_KEY)
            LlmProvider.OPENAI_COMPAT -> {
                val trimmedBaseUrl = baseUrl.trimEnd('/')
                val presetMatch = ProviderPresets.find { it.baseUrl.trimEnd('/') == trimmedBaseUrl }
                val providerId = presetMatch?.id ?: "custom"
                secure.getSecret("agent.api_key.$providerId")
            }
            LlmProvider.LITERT -> ""
        }
    }

    override suspend fun setModelConfig(cfg: ModelConfig) {
        // Secrets go to SecureStorage (encrypted at rest).
        when (cfg.provider) {
            LlmProvider.GEMINI -> secure.setSecret(SecureStorage.KEY_GEMINI_API_KEY, cfg.apiKey)
            LlmProvider.OPENAI_COMPAT -> {
                val storedBaseUrl = cfg.baseUrl.trimEnd('/')
                val presetMatch = ProviderPresets.find { it.baseUrl.trimEnd('/') == storedBaseUrl }
                val providerId = presetMatch?.id ?: "custom"
                secure.setSecret("agent.api_key.$providerId", cfg.apiKey)
            }
            LlmProvider.LITERT -> {} // No API key for local models
        }
        secure.setSecret(SecureStorage.KEY_STT_API_KEY, cfg.sttApiKey)
        secure.setSecret(SecureStorage.KEY_VLM_API_KEY, cfg.vlmApiKey)
        // Non-secret fields go to DataStore.
        ctx.dataStore.edit { p ->
            p[Keys.provider] = cfg.provider.name.lowercase()
            p[Keys.baseUrl] = cfg.baseUrl
            p[Keys.model] = cfg.model
            p[Keys.temp] = cfg.temperature.toString()
            p[Keys.maxTokens] = cfg.maxTokens
            p[Keys.sttBaseUrl] = cfg.sttBaseUrl
            p[Keys.sttModel] = cfg.sttModel
            p[Keys.vlmBaseUrl] = cfg.vlmBaseUrl
            p[Keys.vlmModel] = cfg.vlmModel
            p[Keys.fallbackModel] = cfg.fallbackModel
            p[Keys.failoverEnabled] = cfg.failoverEnabled
        }
    }

    override suspend fun setChannelConfig(cfg: ChannelConfig) {
        secure.setSecret(SecureStorage.KEY_FEISHU_APP_ID, cfg.feishuAppId)
        secure.setSecret(SecureStorage.KEY_FEISHU_APP_SECRET, cfg.feishuAppSecret)
        secure.setSecret(SecureStorage.KEY_FEISHU_WEBHOOK, cfg.feishuWebhook)
        secure.setSecret(SecureStorage.KEY_DISCORD_WEBHOOK, cfg.discordWebhook)
    }

    override suspend fun setUiPrefs(prefs: UiPrefs) {
        // THEME-FLASH FIX: mirror darkMode into SharedPreferences so the
        // cold-start theme can be read synchronously (see currentDarkMode()).
        syncPrefs.edit().putBoolean("ui.dark_mode", prefs.darkMode).apply()
        ctx.dataStore.edit { p ->
            p[Keys.darkMode] = prefs.darkMode
            p[Keys.monoFont] = prefs.monoFont
            p[Keys.showToolCalls] = prefs.showToolCalls
            p[Keys.showThoughts] = prefs.showThoughts
            p[Keys.showTokens] = prefs.showTokens
            p[Keys.ttsEnabled] = prefs.ttsEnabled
            p[Keys.customSystemPrompt] = prefs.customSystemPrompt
            p[Keys.ttsSpeechRate] = prefs.ttsSpeechRate
            p[Keys.ttsPitch] = prefs.ttsPitch
            p[Keys.isOledBlack] = prefs.isOledBlack
            p[Keys.autoPurgeDays] = prefs.autoPurgeDays
            p[Keys.touchVisualizer] = prefs.touchVisualizer
            p[Keys.searchEngine] = prefs.searchEngine
            p[Keys.requireBiometricForSkillInstall] = prefs.requireBiometricForSkillInstall
            p[Keys.isDryRun] = prefs.isDryRun
        }
    }

    override suspend fun setPermissions(state: PermissionsState) {
        ctx.dataStore.edit { p ->
            p[Keys.permAccessibility] = state.accessibility
            p[Keys.permOverlay] = state.overlay
            p[Keys.permScreenCapture] = state.screenCapture
            p[Keys.permCamera] = state.camera
            p[Keys.permMic] = state.mic
            p[Keys.permMedia] = state.media
            p[Keys.permNotifications] = state.notifications
        }
    }

    override fun checkPermissionsLive(): PermissionsState {
        val hasA11y = com.manticlaw.app.service.ManticlawAccessibilityService.instance != null
        val hasOverlay = android.provider.Settings.canDrawOverlays(ctx)
        val hasScreenCap = com.manticlaw.app.service.ScreenCaptureService.isRunning()
        val hasCamera = androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasMic = androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasMedia = if (android.os.Build.VERSION.SDK_INT >= 33) {
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.READ_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        val hasNotif = if (android.os.Build.VERSION.SDK_INT >= 33) {
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        return PermissionsState(
            accessibility = hasA11y,
            overlay = hasOverlay,
            screenCapture = hasScreenCap,
            camera = hasCamera,
            mic = hasMic,
            media = hasMedia,
            notifications = hasNotif,
        )
    }

    override suspend fun setAgentTuning(t: AgentTuning) {
        ctx.dataStore.edit { p ->
            p[Keys.agentMaxSteps] = t.maxSteps
            p[Keys.agentPlanCaching] = t.planCaching
            p[Keys.agentNegativeLearning] = t.negativeLearning
            p[Keys.agentStepTimeoutMs] = t.stepTimeoutMs
            p[Keys.agentSessionTimeoutMs] = t.sessionTimeoutMs
            p[Keys.agentMemoryCap] = t.memoryCap
            p[Keys.agentStuckThreshold] = t.stuckThreshold
            p[Keys.agentUseStructuredTools] = t.useStructuredTools
            p[Keys.agentEnablePlanner] = t.enablePlanner
            p[Keys.agentAdaptiveTimeout] = t.adaptiveTimeout
            p[Keys.agentContextWindowTokensV2] = t.contextWindowTokens
            p[Keys.agentStepDelayMs] = t.stepDelayMs
            p[Keys.agentReasoningMode] = t.reasoningMode
            p[Keys.agentUseGridOverlay] = t.useGridOverlay
            p[Keys.agentUseHybridPerception] = t.useHybridPerception
            p[Keys.agentUseGrounderAgent] = t.useGrounderAgent
        }
    }

    override suspend fun acceptPrivacyDisclosure() {
        ctx.dataStore.edit { p ->
            p[Keys.privacyAccepted] = true
        }
    }

    override suspend fun revokePrivacyDisclosure() {
        ctx.dataStore.edit { p ->
            // Write an explicit false (not remove) so the acceptance is
            // unambiguously revoked even if the default ever changes.
            p[Keys.privacyAccepted] = false
        }
    }

    override suspend fun completeOnboarding() {
        ctx.dataStore.edit { p ->
            p[Keys.onboardingCompleted] = true
        }
    }
}
