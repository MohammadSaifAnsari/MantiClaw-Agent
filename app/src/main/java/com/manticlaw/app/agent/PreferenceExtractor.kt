package com.manticlaw.app.agent

import android.util.Log
import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.llm.UnifiedLlmClient
import com.manticlaw.app.data.prefs.SettingsRepository
import com.manticlaw.app.memory.UserProfileStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Asynchronous user preference extractor inspired by MobiAgent's PreferenceExtractor (Mem0).
 *
 * Runs non-blocking after task execution to extract user preferences from the session transcript
 * and store them into [UserProfileStore].
 */
@Singleton
class PreferenceExtractor @Inject constructor(
    private val llm: UnifiedLlmClient,
    private val settings: SettingsRepository,
    private val userProfileStore: UserProfileStore,
) {
    companion object {
        private const val TAG = "PreferenceExtractor"
    }

    private val extractionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Non-blocking: asynchronously extracts preferences from a completed session.
     */
    fun extractAndStore(sessionId: String, messages: List<LlmClient.Message>) {
        if (messages.size < 2) return

        extractionScope.launch {
            runCatching {
                val userAndAssistant = messages.filter {
                    it.role.equals("user", ignoreCase = true) || it.role.equals("assistant", ignoreCase = true)
                }
                if (userAndAssistant.isEmpty()) return@launch

                val transcript = userAndAssistant.takeLast(10).joinToString("\n") {
                    "${it.role}: ${it.content.take(300)}"
                }

                val prompt = """
                    You are a user preference extraction engine. Analyze the following conversation transcript and extract durable user preferences, personal constraints, or recurring habits.
                    
                    Transcript:
                    $transcript
                    
                    Rules:
                    1. Extract ONLY long-term, durable user preferences (e.g. "Prefers aisle seats", "Always asks for vegetarian food", "Uses WeChat for messaging friends").
                    2. DO NOT extract one-off transient instructions.
                    3. Output each fact on a new line starting with "- ".
                    4. If no durable preferences are found, output exactly "NONE".
                """.trimIndent()

                val cfg = settings.modelConfig.first()
                val response = llm.complete(
                    provider = cfg.provider,
                    baseUrl = cfg.baseUrl,
                    apiKey = cfg.apiKey,
                    model = cfg.model,
                    messages = listOf(
                        LlmClient.Message(role = "system", content = "You are a concise user preference extractor."),
                        LlmClient.Message(role = "user", content = prompt)
                    ),
                    temperature = 0.0f,
                    maxTokens = 256
                )

                val content = response.text.trim()
                if (content.equals("NONE", ignoreCase = true) || content.isBlank()) {
                    Log.d(TAG, "No user preferences extracted for session $sessionId")
                    return@launch
                }

                val facts = content.lines()
                    .map { it.trim() }
                    .filter { it.startsWith("-") || it.startsWith("*") }
                    .map { it.removePrefix("-").removePrefix("*").trim() }
                    .filter { it.length > 5 }

                if (facts.isNotEmpty()) {
                    userProfileStore.saveAll(facts, sessionId)
                    Log.i(TAG, "Extracted ${facts.size} preferences from session $sessionId: $facts")
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed preference extraction for session $sessionId: ${e.message}")
            }
        }
    }
}
