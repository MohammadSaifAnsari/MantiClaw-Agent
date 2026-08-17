package com.manticlaw.app.ui.settings

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manticlaw.app.data.prefs.AgentTuning
import com.manticlaw.app.data.prefs.ChannelConfig
import com.manticlaw.app.data.prefs.ModelConfig
import com.manticlaw.app.data.prefs.PermissionsState
import com.manticlaw.app.data.prefs.SettingsRepository
import com.manticlaw.app.data.prefs.UiPrefs
import com.manticlaw.app.gateway.ChannelSender
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @param:ApplicationContext private val ctx: Context,
    private val repo: SettingsRepository,
    private val channels: ChannelSender,
    private val secureStorage: com.manticlaw.app.data.prefs.SecureStorage,
    private val ttsManager: com.manticlaw.app.voice.TextToSpeechManager,
    private val credentialVault: com.manticlaw.app.data.prefs.CredentialVault,
    private val mcpBridge: com.manticlaw.app.gateway.McpBridgeClient,
    private val toolRegistry: com.manticlaw.app.agent.tools.AgenticToolRegistry,
) : ViewModel() {

    private val _vaultApps = MutableStateFlow<List<String>>(emptyList())
    val vaultApps: StateFlow<List<String>> = _vaultApps.asStateFlow()

    private val _connectedMcpServers = MutableStateFlow<Set<String>>(emptySet())
    val connectedMcpServers: StateFlow<Set<String>> = _connectedMcpServers.asStateFlow()

    init {
        refreshVault()
        refreshMcp()
    }

    fun refreshVault() {
        viewModelScope.launch {
            _vaultApps.value = withContext(Dispatchers.IO) { credentialVault.listApps() }
        }
    }

    fun saveCredential(packageName: String, field: String, value: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { credentialVault.save(packageName, field, value) }
            refreshVault()
        }
    }

    fun deleteAppCredentials(packageName: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { credentialVault.deleteAll(packageName) }
            refreshVault()
        }
    }

    fun refreshMcp() {
        _connectedMcpServers.value = mcpBridge.connectedServerIds()
    }

    fun connectMcpServer(name: String, url: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch {
            val serverId = name.lowercase().replace(Regex("[^a-z0-9]"), "_").take(16)
            val server = com.manticlaw.app.gateway.McpBridgeClient.McpServerConfig(
                id = serverId,
                name = name,
                url = url
            )
            val res = mcpBridge.connect(server, toolRegistry)
            res.onSuccess { count ->
                refreshMcp()
                onResult(true, "Connected! Registered $count tools.")
            }.onFailure { e ->
                onResult(false, "Connection failed: ${e.message}")
            }
        }
    }

    fun disconnectMcpServer(id: String) {
        mcpBridge.disconnect(id, toolRegistry)
        refreshMcp()
    }

    val modelConfig: StateFlow<ModelConfig> = repo.modelConfig
        .stateIn(viewModelScope, SharingStarted.Eagerly, ModelConfig())

    val channelConfig: StateFlow<ChannelConfig> = repo.channelConfig
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChannelConfig())

    val uiPrefs: StateFlow<UiPrefs> = repo.uiPrefs
        .stateIn(viewModelScope, SharingStarted.Eagerly, UiPrefs())

    val agentTuning: StateFlow<com.manticlaw.app.data.prefs.AgentTuning> = repo.agentTuning
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.manticlaw.app.data.prefs.AgentTuning())

    suspend fun setTuning(tuning: com.manticlaw.app.data.prefs.AgentTuning) {
        runCatching { repo.setAgentTuning(tuning) }
            .onFailure { Log.e(TAG, "Failed to set tuning: ${it.message}", it) }
    }

    val permissions: StateFlow<PermissionsState> = repo.permissions
        .stateIn(viewModelScope, SharingStarted.Eagerly, PermissionsState())

    val privacyAccepted: StateFlow<Boolean?> = repo.privacyAccepted
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val onboardingCompleted: StateFlow<Boolean> = repo.onboardingCompleted
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val storageState: StateFlow<com.manticlaw.app.data.prefs.SecureStorage.StorageState> =
        secureStorage.rotationEvents
            .map { secureStorage.state }
            .stateIn(viewModelScope, SharingStarted.Eagerly, secureStorage.state)

    suspend fun setModel(cfg: ModelConfig) {
        Log.i(TAG, "Updating model config: $cfg")
        runCatching { repo.setModelConfig(cfg) }
            .onFailure { Log.e(TAG, "Failed to set model config: ${it.message}", it) }
    }

    suspend fun changeProvider(provider: com.manticlaw.app.data.prefs.LlmProvider, baseUrl: String, model: String) {
        Log.i(TAG, "Changing provider: provider=$provider, baseUrl=$baseUrl, model=$model")
        runCatching {
            withContext(Dispatchers.IO) {
                val current = repo.modelConfig.first()
                val newKey = repo.getApiKeyForProvider(provider, baseUrl)
                repo.setModelConfig(
                    current.copy(
                        provider = provider,
                        baseUrl = baseUrl,
                        model = model,
                        apiKey = newKey
                    )
                )
            }
        }.onFailure { Log.e(TAG, "Failed to change provider: ${it.message}", it) }
    }
    suspend fun setChannel(cfg: ChannelConfig) {
        Log.i(TAG, "Updating channel config: $cfg")
        runCatching { repo.setChannelConfig(cfg) }
            .onFailure { Log.e(TAG, "Failed to set channel config: ${it.message}", it) }
    }
    suspend fun setUi(prefs: UiPrefs) {
        Log.d(TAG, "Updating UI preferences: $prefs")
        runCatching {
            repo.setUiPrefs(prefs)
            ttsManager.shutdownIfDisabled(prefs.ttsEnabled)
        }.onFailure { Log.e(TAG, "Failed to set UI prefs: ${it.message}", it) }
    }
    suspend fun setPermissions(state: PermissionsState) {
        Log.d(TAG, "Updating permissions state: $state")
        runCatching { repo.setPermissions(state) }
            .onFailure { Log.e(TAG, "Failed to set permissions: ${it.message}", it) }
    }

    /** Mark the cloud LLM privacy disclosure as accepted. */
    suspend fun acceptPrivacy() {
        Log.i(TAG, "User accepted cloud LLM privacy disclosure")
        runCatching { repo.acceptPrivacyDisclosure() }
            .onFailure { Log.e(TAG, "Failed to accept privacy: ${it.message}", it) }
    }

    /** Mark the first-run onboarding wizard as completed. */
    suspend fun completeOnboarding() {
        Log.i(TAG, "User completed onboarding wizard")
        runCatching { repo.completeOnboarding() }
            .onFailure { Log.e(TAG, "Failed to complete onboarding: ${it.message}", it) }
    }

    /**
     * U-M10: Revoke the user's prior acceptance of the cloud LLM privacy
     * disclosure.
     */
    suspend fun revokePrivacy() {
        Log.i(TAG, "User revoked cloud LLM privacy disclosure acceptance")
        repo.revokePrivacyDisclosure()
    }

    /** Test-send a message to all configured channels. Returns true if at least one send succeeded. */
    suspend fun testChannels(message: String): Boolean {
        Log.i(TAG, "Testing notification channels with message: $message")
        return channels.sendToDiscord(message)
    }

    /**
     * H-4 FIX: derive the actual stored SecureStorage key for the agent LLM
     * from the current model config. The agent API key is namespaced per-
     * provider ("agent.api_key.$providerId") by SettingsRepository's
     * `setModelConfig` and `getApiKeyForProvider`; the legacy unscoped
     * "agent.api_key" constant was removed. Rotating the wrong (unscoped)
     * key returned `null` (rotateKey does `if (!hasSecret(key)) return null`),
     * making the UI show "Failed to rotate agent API key" forever.
     *
     * For GEMINI providers we delegate to `KEY_GEMINI_API_KEY`; for LITERT
     * there is no key to rotate (returns null).
     *
     * Synchronous (non-suspend) because the call sites (getLastRotationTime /
     * needsRotation) are invoked from `remember { }` blocks outside a
     * coroutine scope. Reading `modelConfig.value` is safe — modelConfig is
     * a StateFlow with Eagerly start, so `.value` always has a current
     * ModelConfig (default-initialized if the DataStore hasn't loaded yet).
     */
    private fun agentStorageKey(): String? {
        val cfg = modelConfig.value
        return when (cfg.provider) {
            com.manticlaw.app.data.prefs.LlmProvider.GEMINI ->
                com.manticlaw.app.data.prefs.SecureStorage.KEY_GEMINI_API_KEY
            com.manticlaw.app.data.prefs.LlmProvider.LITERT -> null
            com.manticlaw.app.data.prefs.LlmProvider.OPENAI_COMPAT -> {
                val trimmed = cfg.baseUrl.trimEnd('/')
                val presetMatch = com.manticlaw.app.data.prefs.ProviderPresets
                    .find { it.baseUrl.trimEnd('/') == trimmed }
                val providerId = presetMatch?.id ?: "custom"
                "agent.api_key.$providerId"
            }
        }
    }

    /** Rotate an API key's metadata. Returns success status and message. */
    suspend fun rotateApiKey(keyName: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        when (keyName) {
            "agent" -> {
                val storageKey = agentStorageKey()
                if (storageKey == null) {
                    Pair(false, "Agent provider has no API key to rotate (local model)")
                } else {
                    val version = secureStorage.rotateKey(storageKey)
                    if (version != null) {
                        Log.i(TAG, "Agent API key ($storageKey) rotated to $version")
                        Pair(true, "Agent API key rotated successfully")
                    } else {
                        Pair(false, "Failed to rotate agent API key (no key set for current provider)")
                    }
                }
            }
            "gemini" -> {
                val version = secureStorage.rotateKey(com.manticlaw.app.data.prefs.SecureStorage.KEY_GEMINI_API_KEY)
                if (version != null) {
                    Log.i(TAG, "Gemini API key rotated to $version")
                    Pair(true, "Gemini API key rotated successfully")
                } else {
                    Pair(false, "Failed to rotate Gemini API key")
                }
            }
            "stt" -> {
                val version = secureStorage.rotateKey(com.manticlaw.app.data.prefs.SecureStorage.KEY_STT_API_KEY)
                if (version != null) {
                    Log.i(TAG, "STT API key rotated to $version")
                    Pair(true, "STT API key rotated successfully")
                } else {
                    Pair(false, "Failed to rotate STT API key")
                }
            }
            "vlm" -> {
                val version = secureStorage.rotateKey(com.manticlaw.app.data.prefs.SecureStorage.KEY_VLM_API_KEY)
                if (version != null) {
                    Log.i(TAG, "VLM API key rotated to $version")
                    Pair(true, "VLM API key rotated successfully")
                } else {
                    Pair(false, "Failed to rotate VLM API key")
                }
            }
            else -> Pair(false, "Unknown key: $keyName")
        }
    }

    /** Get last rotation time for a key, or null if never rotated. */
    fun getLastRotationTime(keyName: String): Long? = when (keyName) {
        "agent" -> agentStorageKey()?.let { secureStorage.getLastRotationTime(it) }
        "gemini" -> secureStorage.getLastRotationTime(com.manticlaw.app.data.prefs.SecureStorage.KEY_GEMINI_API_KEY)
        "stt" -> secureStorage.getLastRotationTime(com.manticlaw.app.data.prefs.SecureStorage.KEY_STT_API_KEY)
        "vlm" -> secureStorage.getLastRotationTime(com.manticlaw.app.data.prefs.SecureStorage.KEY_VLM_API_KEY)
        else -> null
    }

    /** Check if a key needs rotation based on 90-day default. */
    fun needsRotation(keyName: String): Boolean = when (keyName) {
        "agent" -> agentStorageKey()?.let { secureStorage.needsRotation(it) } ?: false
        "gemini" -> secureStorage.needsRotation(com.manticlaw.app.data.prefs.SecureStorage.KEY_GEMINI_API_KEY)
        "stt" -> secureStorage.needsRotation(com.manticlaw.app.data.prefs.SecureStorage.KEY_STT_API_KEY)
        "vlm" -> secureStorage.needsRotation(com.manticlaw.app.data.prefs.SecureStorage.KEY_VLM_API_KEY)
        else -> false
    }

    val rotationNeeded: StateFlow<Set<String>> = repo.modelConfig.map {
        val set = mutableSetOf<String>()
        if (needsRotation("agent")) set.add("agent")
        if (needsRotation("gemini")) set.add("gemini")
        if (needsRotation("stt")) set.add("stt")
        if (needsRotation("vlm")) set.add("vlm")
        set
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun setReasoningMode(enabled: Boolean) {
        viewModelScope.launch {
            val t = repo.agentTuning.first()
            repo.setAgentTuning(t.copy(reasoningMode = enabled))
        }
    }

    fun setUseGridOverlay(enabled: Boolean) {
        viewModelScope.launch {
            val t = repo.agentTuning.first()
            repo.setAgentTuning(t.copy(useGridOverlay = enabled))
        }
    }

    fun setUseHybridPerception(enabled: Boolean) {
        viewModelScope.launch {
            val t = repo.agentTuning.first()
            repo.setAgentTuning(t.copy(useHybridPerception = enabled))
        }
    }

    fun setUseGrounderAgent(enabled: Boolean) {
        viewModelScope.launch {
            val t = repo.agentTuning.first()
            repo.setAgentTuning(t.copy(useGrounderAgent = enabled))
        }
    }

    /**
     * Export the full config (model + channels + UI prefs) to
     * `getExternalFilesDir(null)/.xmanticlaw/xmanticlaw.json` — app-specific
     * external storage that requires no runtime permission and survives app
     * uninstall until the user manually clears it.
     *
     * Previously this wrote to `Environment.getExternalStorageDirectory()`
     * (the public `/sdcard`), which is:
     *   - Deprecated since API 29 (throws on targetSdk 30+ without MANAGE_EXTERNAL_STORAGE)
     *   - A privacy concern (any app with READ_EXTERNAL_STORAGE could read the
     *     masked-but-still-sensitive config file)
     * App-specific external storage is the correct location per Android docs:
     * https://developer.android.com/training/data-storage/app-specific
     */
    suspend fun exportConfig(): File? = withContext(Dispatchers.IO) {
        val m = repo.modelConfig.first()
        val c = repo.channelConfig.first()
        val u = repo.uiPrefs.first()
        val t = repo.agentTuning.first()
        val json = buildJsonObject {
            putJsonObject("models") {
                putJsonObject("agent") {
                    put("provider", m.provider.name.lowercase())
                    put("baseUrl", m.baseUrl)
                    put("apiKey", maskSecret(m.apiKey))
                    put("model", m.model)
                    put("temperature", m.temperature.toDouble())
                    put("maxTokens", m.maxTokens)
                }
                putJsonObject("stt") {
                    put("baseUrl", m.sttBaseUrl)
                    put("apiKey", maskSecret(m.sttApiKey))
                    put("model", m.sttModel)
                }
                putJsonObject("vlm") {
                    put("baseUrl", m.vlmBaseUrl)
                    put("apiKey", maskSecret(m.vlmApiKey))
                    put("model", m.vlmModel)
                }
            }
            putJsonObject("channels") {
                put("feishuAppId", c.feishuAppId)
                put("feishuAppSecret", maskSecret(c.feishuAppSecret))
                put("feishuWebhook", maskSecret(c.feishuWebhook))
                put("discordWebhook", maskSecret(c.discordWebhook))
            }
            putJsonObject("ui") {
                put("darkMode", u.darkMode)
                put("monoFont", u.monoFont)
                put("showToolCalls", u.showToolCalls)
                put("showThoughts", u.showThoughts)
                put("showTokens", u.showTokens)
                put("ttsEnabled", u.ttsEnabled)
                put("customSystemPrompt", u.customSystemPrompt)
                put("ttsSpeechRate", u.ttsSpeechRate.toDouble())
                put("ttsPitch", u.ttsPitch.toDouble())
                put("isOledBlack", u.isOledBlack)
                put("autoPurgeDays", u.autoPurgeDays)
                put("touchVisualizer", u.touchVisualizer)
                put("searchEngine", u.searchEngine)
            }
            putJsonObject("tuning") {
                put("maxSteps", t.maxSteps)
                put("planCaching", t.planCaching)
                put("negativeLearning", t.negativeLearning)
                put("stepTimeoutMs", t.stepTimeoutMs)
                put("sessionTimeoutMs", t.sessionTimeoutMs)
                put("memoryCap", t.memoryCap)
                put("stuckThreshold", t.stuckThreshold)
                put("useStructuredTools", t.useStructuredTools)
                put("enablePlanner", t.enablePlanner)
                put("adaptiveTimeout", t.adaptiveTimeout)
                put("contextWindowTokens", t.contextWindowTokens)
                put("stepDelayMs", t.stepDelayMs)
            }
        }
        val baseDir = ctx.getExternalFilesDir(null)
            ?: File(ctx.filesDir, "external").apply { mkdirs() }
        val dir = File(baseDir, ".xmanticlaw").apply { mkdirs() }
        val file = File(dir, "xmanticlaw.json")
        runCatching {
            val tmp = File(file.parentFile, "xmanticlaw.json.tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            Log.i(TAG, "Config successfully exported to ${file.absolutePath}")
            file
        }.onFailure {
            Log.e(TAG, "Failed to export config: ${it.message}", it)
        }.getOrNull()
    }

    companion object {
        private const val TAG = "SettingsViewModel"
        private val jsonParser = Json { ignoreUnknownKeys = true }
    }

    /** Import config from `getExternalFilesDir(null)/.xmanticlaw/xmanticlaw.json` (best-effort). */
    suspend fun importConfig(): Boolean = withContext(Dispatchers.IO) {
        val baseDir = ctx.getExternalFilesDir(null) ?: File(ctx.filesDir, "external")
        val file = File(baseDir, ".xmanticlaw/xmanticlaw.json")
        if (!file.exists()) return@withContext false
        runCatching {
            val text = file.readText()
            val root = jsonParser.parseToJsonElement(text).jsonObject
            val models = root["models"]?.jsonObject
            val agent = models?.get("agent")?.jsonObject
            val stt = models?.get("stt")?.jsonObject
            val vlm = models?.get("vlm")?.jsonObject
            val current = repo.modelConfig.first()
            repo.setModelConfig(
                ModelConfig(
                    provider = com.manticlaw.app.data.prefs.LlmProvider.fromString(
                        agent?.get("provider")?.jsonPrimitive?.content
                    ).takeIf { agent?.get("provider") != null } ?: current.provider,
                    baseUrl = unmaskedOr(agent?.get("baseUrl")?.jsonPrimitive?.content, current.baseUrl),
                    apiKey = unmaskedOr(agent?.get("apiKey")?.jsonPrimitive?.content, current.apiKey),
                    model = unmaskedOr(agent?.get("model")?.jsonPrimitive?.content, current.model),
                    temperature = agent?.get("temperature")?.jsonPrimitive?.content?.toFloatOrNull() ?: current.temperature,
                    maxTokens = agent?.get("maxTokens")?.jsonPrimitive?.content?.toIntOrNull() ?: current.maxTokens,
                    sttBaseUrl = unmaskedOr(stt?.get("baseUrl")?.jsonPrimitive?.content, current.sttBaseUrl),
                    sttApiKey = unmaskedOr(stt?.get("apiKey")?.jsonPrimitive?.content, current.sttApiKey),
                    sttModel = unmaskedOr(stt?.get("model")?.jsonPrimitive?.content, current.sttModel),
                    vlmBaseUrl = unmaskedOr(vlm?.get("baseUrl")?.jsonPrimitive?.content, current.vlmBaseUrl),
                    vlmApiKey = unmaskedOr(vlm?.get("apiKey")?.jsonPrimitive?.content, current.vlmApiKey),
                    vlmModel = unmaskedOr(vlm?.get("model")?.jsonPrimitive?.content, current.vlmModel),
                )
            )
            val ch = root["channels"]?.jsonObject
            if (ch != null) {
                val currentCh = repo.channelConfig.first()
                repo.setChannelConfig(
                    ChannelConfig(
                        feishuAppId = unmaskedOr(ch["feishuAppId"]?.jsonPrimitive?.content, currentCh.feishuAppId),
                        feishuAppSecret = unmaskedOr(
                            ch["feishuAppSecret"]?.jsonPrimitive?.content,
                            currentCh.feishuAppSecret
                        ),
                        feishuWebhook = unmaskedOr(
                            ch["feishuWebhook"]?.jsonPrimitive?.content,
                            currentCh.feishuWebhook
                        ),
                        discordWebhook = unmaskedOr(
                            ch["discordWebhook"]?.jsonPrimitive?.content,
                            currentCh.discordWebhook
                        ),
                    )
                )
            }
            val ui = root["ui"]?.jsonObject
            if (ui != null) {
                val currentUi = repo.uiPrefs.first()
                repo.setUiPrefs(
                    UiPrefs(
                        darkMode = ui["darkMode"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentUi.darkMode,
                        monoFont = ui["monoFont"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentUi.monoFont,
                        showToolCalls = ui["showToolCalls"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentUi.showToolCalls,
                        showThoughts = ui["showThoughts"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentUi.showThoughts,
                        showTokens = ui["showTokens"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentUi.showTokens,
                        ttsEnabled = ui["ttsEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentUi.ttsEnabled,
                        customSystemPrompt = ui["customSystemPrompt"]?.jsonPrimitive?.content ?: currentUi.customSystemPrompt,
                        ttsSpeechRate = ui["ttsSpeechRate"]?.jsonPrimitive?.content?.toFloatOrNull() ?: currentUi.ttsSpeechRate,
                        ttsPitch = ui["ttsPitch"]?.jsonPrimitive?.content?.toFloatOrNull() ?: currentUi.ttsPitch,
                        isOledBlack = ui["isOledBlack"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentUi.isOledBlack,
                        autoPurgeDays = ui["autoPurgeDays"]?.jsonPrimitive?.content?.toIntOrNull() ?: currentUi.autoPurgeDays,
                        touchVisualizer = ui["touchVisualizer"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentUi.touchVisualizer,
                        searchEngine = ui["searchEngine"]?.jsonPrimitive?.content ?: currentUi.searchEngine,
                    )
                )
            }
            val tuning = root["tuning"]?.jsonObject
            if (tuning != null) {
                val currentTuning = repo.agentTuning.first()
                repo.setAgentTuning(
                    AgentTuning(
                        maxSteps = tuning["maxSteps"]?.jsonPrimitive?.content?.toIntOrNull() ?: currentTuning.maxSteps,
                        planCaching = tuning["planCaching"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentTuning.planCaching,
                        negativeLearning = tuning["negativeLearning"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentTuning.negativeLearning,
                        stepTimeoutMs = tuning["stepTimeoutMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: currentTuning.stepTimeoutMs,
                        sessionTimeoutMs = tuning["sessionTimeoutMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: currentTuning.sessionTimeoutMs,
                        memoryCap = tuning["memoryCap"]?.jsonPrimitive?.content?.toIntOrNull() ?: currentTuning.memoryCap,
                        stuckThreshold = tuning["stuckThreshold"]?.jsonPrimitive?.content?.toIntOrNull() ?: currentTuning.stuckThreshold,
                        useStructuredTools = tuning["useStructuredTools"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentTuning.useStructuredTools,
                        enablePlanner = tuning["enablePlanner"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentTuning.enablePlanner,
                        adaptiveTimeout = tuning["adaptiveTimeout"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: currentTuning.adaptiveTimeout,
                        contextWindowTokens = tuning["contextWindowTokens"]?.jsonPrimitive?.content?.toIntOrNull() ?: currentTuning.contextWindowTokens,
                        stepDelayMs = tuning["stepDelayMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: currentTuning.stepDelayMs,
                    )
                )
            }
            Log.i(TAG, "Config successfully imported from ${file.absolutePath}")
            true
        }.onFailure {
            Log.e(TAG, "Failed to import config: ${it.message}", it)
        }.getOrDefault(false)
    }

    suspend fun purgeAllUserData(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            ctx.cacheDir.deleteRecursively()
            ctx.cacheDir.mkdirs()
            ctx.filesDir.deleteRecursively()
            ctx.filesDir.mkdirs()
            ctx.deleteDatabase("manticlaw.db")
            secureStorage.clearAll()
            Log.i(TAG, "GDPR data purge completed — all cached files, databases, artifacts, and secrets wiped")
            true
        }.getOrDefault(false)
    }

    suspend fun exportConfigToUri(context: android.content.Context, uri: android.net.Uri): Boolean = withContext(
        Dispatchers.IO
    ) {
        runCatching {
            val file = exportConfig() ?: return@withContext false
            val text = file.readText()
            context.contentResolver.openOutputStream(uri)?.use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
            }
            true
        }.getOrDefault(false)
    }

    suspend fun importConfigFromUri(context: android.content.Context, uri: android.net.Uri): Boolean = withContext(
        Dispatchers.IO
    ) {
        runCatching {
            val text = context.contentResolver.openInputStream(uri)?.use { stream ->
                stream.bufferedReader().readText()
            } ?: return@withContext false
            val targetDir = File(
                context.getExternalFilesDir(null) ?: context.filesDir,
                ".xmanticlaw"
            ).apply { mkdirs() }
            val targetFile = File(targetDir, "xmanticlaw.json")
            targetFile.writeText(text)
            importConfig()
        }.getOrDefault(false)
    }
}

/**
 * Mask a secret for export — keeps first 4 + last 4 characters, replaces
 * the middle with asterisks. Returns empty string if input is blank.
 * Examples:
 *   "sk-abc123xyz789" -> "sk-a*****z789"
 *   "short"           -> "*****"
 *   ""                -> ""
 */
private fun maskSecret(s: String): String {
    if (s.length <= 8) return if (s.isBlank()) "" else "*****"
    val first = s.take(4)
    val last = s.takeLast(4)
    val stars = "*".repeat((s.length - 8).coerceAtMost(20))
    return "$first$stars$last"
}

/**
 * Returns [imported] if it's a real (non-masked) value, otherwise [current].
 * Masked values contain '*' (from [maskSecret]) and must not overwrite the
 * user's real key on import.
 */
private fun unmaskedOr(imported: String?, current: String): String {
    if (imported.isNullOrBlank()) return current
    if (imported.contains('*')) return current
    return imported
}
