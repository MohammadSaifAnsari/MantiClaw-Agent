package com.manticlaw.app.data.llm

import android.util.Log
import com.manticlaw.app.core.CircuitBreaker
import com.manticlaw.app.core.NetworkMonitor
import com.manticlaw.app.data.local.LiteRtException
import com.manticlaw.app.data.local.LocalLlmClient
import com.manticlaw.app.data.model.ToolSpec
import com.manticlaw.app.data.prefs.LlmProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single entry point for all chat completions in the app.
 *
 * Routes each request to the right backend based on [LlmProvider]:
 *   - OPENAI_COMPAT -> [LlmClient]          (GLM / OpenAI / Anthropic / Moonshot / Ollama)
 *   - GEMINI        -> [GeminiClient]       (Google Gemini via REST + x-goog-api-key)
 *   - LITERT        -> [LocalLlmClient]     (on-device inference via LiteRT)
 *
 * The agent loop calls [complete] exactly as it called the old [LlmClient.complete] —
 * it doesn't need to know which provider is active. This keeps the call-site
 * clean and lets us add providers later (e.g. MLX, ExecuTorch) without
 * touching AgentLoop.
 *
 * Fallback behavior:
 *   - If the active provider fails (network / inference error), we do NOT
 *     automatically fall through to another provider — that would silently
 *     consume API budget on a different key. Callers (AgentLoop) handle
 *     retries via [com.manticlaw.app.core.retry].
 */
@Singleton
class UnifiedLlmClient @Inject constructor(
    private val openAi: LlmClient,
    private val gemini: GeminiClient,
    private val local: LocalLlmClient,
    private val networkMonitor: NetworkMonitor,
    private val settings: com.manticlaw.app.data.prefs.SettingsRepository,
) {
    /**
     * Circuit breaker for cloud LLM providers (OpenAI-compat, Gemini).
     *
     * Protects against cascading failures when a provider is down or severely
     * degraded: after 5 consecutive failures, the breaker opens and immediately
     * rejects requests for 60 seconds (half-open state probes with single
     * requests). This prevents the agent loop from burning through API quota
     * on a failing provider and gives the service time to recover.
     *
     * Local inference (LITERT) bypasses the breaker — it has no network
     * dependency and can't cascade.
     */
    private val cloudBreaker = CircuitBreaker(
        failureThreshold = 5,
        resetTimeoutMs = 60_000L,
    )

    /**
     * Run a chat completion using the given provider config.
     *
     * The [LlmProvider] tells us which backend to use; the [baseUrl] /
     * [apiKey] / [model] fields are interpreted per-backend:
     *
     *   OPENAI_COMPAT: baseUrl = OpenAI-compat endpoint, apiKey = Bearer token
     *   GEMINI:        baseUrl = generativelanguage.googleapis.com/v1beta
     *                  (ignored if blank — uses GeminiClient.defaultBaseUrl),
     *                  apiKey = Google AI Studio key (sent as x-goog-api-key)
     *   LITERT:        model = "local-<family>:<path>" e.g.
     *                  "local-gemma:models/gemma-2b.tflite"
     *                  (the family prefix selects the tokenizer; the path
     *                   after the colon is the LiteRT model path)
     */
    private val _failoverEvents = MutableStateFlow<List<String>>(emptyList())
    val failoverEvents: StateFlow<List<String>> = _failoverEvents.asStateFlow()

    private fun recordFailoverEvent(msg: String) {
        runCatching { Log.w(TAG, "LLM Failover: $msg") }
        val timestamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        _failoverEvents.update { current -> (listOf("[$timestamp] $msg") + current).take(50) }
    }

    suspend fun completeWithFailover(
        provider: LlmProvider,
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<LlmClient.Message>,
        temperature: Float = 0.2f,
        maxTokens: Int = 2048,
        tools: List<ToolSpec>? = null,
        toolChoice: String? = null,
        failoverEnabled: Boolean = false,
        secondaryApiKey: String = "",
        secondaryModel: String = "",
    ): LlmClient.CompletionResult {
        return try {
            complete(provider, baseUrl, apiKey, model, messages, temperature, maxTokens, tools, toolChoice)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (!failoverEnabled) throw e
            recordFailoverEvent("Primary provider $provider failed: ${e.message}. Attempting failover chain...")

            val secondaryProvider = when (provider) {
                LlmProvider.OPENAI_COMPAT -> LlmProvider.GEMINI
                LlmProvider.GEMINI -> LlmProvider.OPENAI_COMPAT
                LlmProvider.LITERT -> null
            }

            if (secondaryProvider != null && networkMonitor.isCurrentlyOnline()) {
                val secKey = secondaryApiKey.ifBlank {
                    settings.getApiKeyForProvider(secondaryProvider, "")
                }
                if (secKey.isNotBlank()) {
                    val secModel = secondaryModel.ifBlank {
                        if (secondaryProvider == LlmProvider.GEMINI) "gemini-2.0-flash" else "gpt-4o-mini"
                    }
                    try {
                        recordFailoverEvent("Attempting secondary provider: $secondaryProvider")
                        return complete(secondaryProvider, "", secKey, secModel, messages, temperature, maxTokens, tools, toolChoice)
                    } catch (secEx: Exception) {
                        if (secEx is kotlinx.coroutines.CancellationException) throw secEx
                        recordFailoverEvent("Secondary provider $secondaryProvider failed: ${secEx.message}")
                    }
                } else {
                    recordFailoverEvent("Skipping secondary provider $secondaryProvider: no dedicated key provided")
                }
            }

            recordFailoverEvent("Attempting tertiary local LiteRT fallback...")
            val localModel = resolveLocalModel(model)
            val (family, path) = parseLocalModelSpec(localModel)
            try {
                local.complete(path, family, messages, maxTokens)
            } catch (litertEx: Exception) {
                if (litertEx is kotlinx.coroutines.CancellationException) throw litertEx
                recordFailoverEvent("Local LiteRT fallback failed: ${litertEx.message}")
                throw e
            }
        }
    }

    private suspend fun resolveLocalModel(model: String): String {
        if (model.startsWith("local-")) return model
        val fallback = runCatching { settings.modelConfig.first().fallbackModel }.getOrNull()
        return if (fallback != null && fallback.startsWith("local-")) fallback else "local-gemma:gemma-2b.tflite"
    }

    suspend fun complete(
        provider: LlmProvider,
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<LlmClient.Message>,
        temperature: Float = 0.2f,
        maxTokens: Int = 2048,
        tools: List<ToolSpec>? = null,
        toolChoice: String? = null,
    ): LlmClient.CompletionResult {
        if (provider != LlmProvider.LITERT && apiKey.isBlank()) {
            throw LlmException(
                "No API key configured for $provider. Please enter your API key in Settings or select a local LiteRT model."
            )
        }
        if (provider != LlmProvider.LITERT && !networkMonitor.isCurrentlyOnline()) {
            Log.i(TAG, "Device offline — routing complete() to local LiteRT model")
            val localModel = resolveLocalModel(model)
            val (family, path) = parseLocalModelSpec(localModel)
            return try {
                local.complete(path, family, messages, maxTokens)
            } catch (e: LiteRtException) {
                Log.w(TAG, "Offline local fallback failed: ${e.message} — rethrowing as LlmException")
                throw LlmException("Offline and local model unavailable: ${e.message}")
            }
        }
        return when (provider) {
            LlmProvider.OPENAI_COMPAT -> cloudBreaker.execute {
                openAi.complete(
                    baseUrl,
                    apiKey,
                    model,
                    messages,
                    temperature,
                    maxTokens,
                    tools,
                    toolChoice,
                )
            }
            LlmProvider.GEMINI -> {
                val url = baseUrl.ifBlank { gemini.defaultBaseUrl }
                cloudBreaker.execute {
                    gemini.complete(url, apiKey, model, messages, temperature, maxTokens, tools, toolChoice)
                }
            }
            LlmProvider.LITERT -> {
                // Local inference bypasses circuit breaker — no network dependency.
                val (family, path) = parseLocalModelSpec(model)
                try {
                    local.complete(path, family, messages, maxTokens)
                } catch (e: LiteRtException) {
                    Log.w(TAG, "LiteRT failed, no fallback configured: ${e.message}")
                    throw e
                }
            }
        }
    }

    /**
     * Streaming variant — OPENAI_COMPAT and GEMINI stream natively;
     * LITERT streams token-by-token via [LocalLlmClient.stream] (greedy
     * decode loop, D-L5: no sampling yet — temperature is not forwarded).
     */
    fun stream(
        provider: LlmProvider,
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<LlmClient.Message>,
        temperature: Float = 0.2f,
        maxTokens: Int = 2048,
    ): kotlinx.coroutines.flow.Flow<String> = when (provider) {
        LlmProvider.OPENAI_COMPAT -> kotlinx.coroutines.flow.flow {
            cloudBreaker.execute {
                openAi.stream(baseUrl, apiKey, model, messages, temperature, maxTokens).collect { emit(it) }
            }
        }
        LlmProvider.GEMINI -> kotlinx.coroutines.flow.flow {
            cloudBreaker.execute {
                val url = baseUrl.ifBlank { gemini.defaultBaseUrl }
                gemini.stream(url, apiKey, model, messages, temperature, maxTokens).collect { emit(it) }
            }
        }
        LlmProvider.LITERT -> kotlinx.coroutines.flow.flow {
            val (family, path) = parseLocalModelSpec(model)
            // True per-token streaming (was a single burst with the full text).
            local.stream(path, family, messages, maxTokens).collect { chunk ->
                if (chunk is LlmClient.StreamChunk.TextDelta && chunk.text.isNotEmpty()) {
                    emit(chunk.text)
                }
            }
        }
    }

    /**
     * Streaming variant WITH tools support — emits [LlmClient.StreamChunk]
     * events (text deltas + tool_call deltas + done) so the caller can show
     * live "thinking" text while ALSO accumulating a structured tool_call.
     *
     * This is the streaming equivalent of [complete] with `tools` set, and
     * is what the agent loop's structured-tools path uses to give the user
     * token-by-token feedback instead of a blank screen for the full LLM
     * latency.
     *
     * Provider behavior:
     *   - OPENAI_COMPAT: native SSE streaming with `tools` + `tool_choice`.
     *     Parses `delta.tool_calls[i]` chunks (arguments come in fragments
     *     that must be concatenated by index) and `delta.content` for the
     *     visible "thinking" text.
     *   - GEMINI: streaming-with-tools not yet implemented in [GeminiClient]
     *     (Gemini's SSE format is a chunked JSON array, not OpenAI-style
     *     `data:` lines, and `functionCall` parts arrive in a single
     *     non-streamed chunk). We fall back to a non-streaming [gemini.complete]
     *     call and emit the result as a single TextDelta + ToolCallDelta +
     *     Done sequence. The user sees one burst of text instead of true
     *     token-by-token streaming, but the tool_call still arrives.
     *   - LITERT: token-by-token on-device streaming via [LocalLlmClient.stream]
     *     (greedy decode; emits TextDelta per token + a trailing Done).
     */
    fun streamWithTools(
        provider: LlmProvider,
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<LlmClient.Message>,
        temperature: Float = 0.2f,
        maxTokens: Int = 2048,
        tools: List<ToolSpec>? = null,
        toolChoice: String? = null,
    ): kotlinx.coroutines.flow.Flow<LlmClient.StreamChunk> {
        // Offline fallback: if the device has no internet, route to on-device
        // LiteRT model to avoid an instant IOException failure. Only activates
        // when the provider is NOT already LITERT (no point double-routing).
        if (provider != LlmProvider.LITERT && !networkMonitor.isCurrentlyOnline()) {
            Log.i(TAG, "Device offline — routing streamWithTools() to local LiteRT model")
            return kotlinx.coroutines.flow.flow {
                val localModel = resolveLocalModel(model)
                val (family, path) = parseLocalModelSpec(localModel)
                try {
                    // Token-by-token on-device streaming (was one blocking
                    // complete() burst).
                    local.stream(path, family, messages, maxTokens).collect { emit(it) }
                } catch (e: LiteRtException) {
                    Log.w(TAG, "Offline streamWithTools local fallback failed: ${e.message}")
                    emit(LlmClient.StreamChunk.TextDelta("⚡ Offline: local model unavailable. ${e.message}"))
                    emit(LlmClient.StreamChunk.Done("error"))
                }
            }
        }
        if (provider != LlmProvider.LITERT && apiKey.isBlank()) {
            return kotlinx.coroutines.flow.flow {
                val msg = "No API key configured for $provider. Please enter your API key in Settings or select a local LiteRT model."
                emit(LlmClient.StreamChunk.TextDelta("⚠️ $msg"))
                emit(LlmClient.StreamChunk.Done("error"))
                throw LlmException(msg)
            }
        }
        return when (provider) {
            LlmProvider.OPENAI_COMPAT -> kotlinx.coroutines.flow.flow {
                cloudBreaker.execute {
                    openAi.streamWithTools(
                        baseUrl,
                        apiKey,
                        model,
                        messages,
                        temperature,
                        maxTokens,
                        tools,
                        toolChoice,
                    ).collect { emit(it) }
                }
            }
            LlmProvider.GEMINI -> kotlinx.coroutines.flow.flow {
                cloudBreaker.execute {
                    // Native SSE streaming WITH tools — text deltas, complete
                    // functionCall chunks, finish reason and usage metadata.
                    // The old path degraded Gemini to one blocking complete()
                    // burst, so users saw no live thinking feedback.
                    val url = baseUrl.ifBlank { gemini.defaultBaseUrl }
                    gemini.streamWithTools(
                        url,
                        apiKey,
                        model,
                        messages,
                        temperature,
                        maxTokens,
                        tools,
                        toolChoice,
                    ).collect { emit(it) }
                }
            }
            LlmProvider.LITERT -> {
                // Token-by-token on-device streaming (was one blocking
                // complete() burst). LocalLlmClient emits TextDelta per token
                // plus a trailing Done with the real finish reason.
                kotlinx.coroutines.flow.flow {
                    val (family, path) = parseLocalModelSpec(model)
                    local.stream(path, family, messages, maxTokens).collect { emit(it) }
                }
            }
        }
    }

    /** Split "local-gemma:models/gemma-2b.tflite" -> ("gemma", "models/gemma-2b.tflite"). */
    private fun parseLocalModelSpec(model: String): Pair<String, String> {
        val s = model.removePrefix("local-")
        val colon = s.indexOf(':')
        return if (colon > 0) {
            Pair(s.substring(0, colon), s.substring(colon + 1))
        } else {
            // Default family "gemma" if none specified.
            Pair("gemma", s)
        }
    }

    companion object {
        private const val TAG = "UnifiedLlmClient"
    }
}
