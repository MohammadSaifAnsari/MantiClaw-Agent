package com.manticlaw.app.data.prefs

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistent cost tracking across all sessions. Stores per-session token usage
 * in a JSON file so the user can see total cost over time, not just per-session.
 *
 * The cost dashboard in Settings shows:
 *   - Total tokens used (all-time)
 *   - Total estimated cost (based on per-provider rates)
 *   - Per-provider breakdown
 *   - Recent sessions list with their token counts
 */
@Singleton
class CostTracker @Inject constructor(
    @ApplicationContext private val ctx: Context,
) {

    @Serializable
    data class SessionUsage(
        val sessionId: String,
        val provider: String,
        val model: String,
        val promptTokens: Long,
        val completionTokens: Long,
        val totalTokens: Long,
        val timestamp: Long,
        val title: String,
    )

    @Serializable
    data class ProviderRate(
        val provider: String,
        val inputPerMillion: Double, // USD per 1M input tokens
        val outputPerMillion: Double, // USD per 1M output tokens
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }
    private val serializer = ListSerializer(SessionUsage.serializer())
    private val file: File by lazy { File(ctx.filesDir, "cost_tracker.json") }

    private val _usages = MutableStateFlow<List<SessionUsage>>(emptyList())
    val usages: Flow<List<SessionUsage>> = _usages.asStateFlow()

    // Default rates (approximate, USD per 1M tokens). Users can override in Settings.
    private val _rates = MutableStateFlow(defaultRates)
    val rates: Flow<List<ProviderRate>> = _rates.asStateFlow()

    init {
        // Run initial disk load off the main thread to prevent strict mode / UI freezes.
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) {
            runCatching { load() }
        }
    }

    /**
     * Record a completed session's token usage. Called when a session ends
     * (DONE / FAILED / STOPPED).
     */
    suspend fun recordSession(usage: SessionUsage) = withContext(Dispatchers.IO) {
        var updated: List<SessionUsage> = emptyList()
        _usages.update { list ->
            val current = list.toMutableList()
            current.removeAll { it.sessionId == usage.sessionId }
            current.add(usage)
            val trimmed = if (current.size > 500) current.takeLast(500) else current
            updated = trimmed
            trimmed
        }
        persist()
    }

    /**
     * Update a provider's cost rate.
     */
    suspend fun setRate(provider: String, inputPerMillion: Double, outputPerMillion: Double) {
        var updated: List<ProviderRate> = emptyList()
        _rates.update { list ->
            val current = list.toMutableList()
            current.removeAll { it.provider == provider }
            current.add(ProviderRate(provider, inputPerMillion, outputPerMillion))
            updated = current
            current
        }
        persistRates(updated)
    }

    /**
     * Calculate the estimated cost for a session based on its provider's rates.
     */
    fun estimateCost(usage: SessionUsage): Double {
        val rate = _rates.value.firstOrNull { it.provider.equals(usage.provider, ignoreCase = true) }
            ?: return 0.0
        val inputCost = (usage.promptTokens / 1_000_000.0) * rate.inputPerMillion
        val outputCost = (usage.completionTokens / 1_000_000.0) * rate.outputPerMillion
        return inputCost + outputCost
    }

    /**
     * Total tokens across all sessions.
     */
    fun totalTokens(): Long = _usages.value.sumOf { it.totalTokens }

    /**
     * Total estimated cost across all sessions.
     */
    fun totalCost(): Double = _usages.value.sumOf { estimateCost(it) }

    /**
     * Per-provider breakdown: (provider, totalTokens, totalCost).
     */
    fun perProviderBreakdown(): List<Triple<String, Long, Double>> {
        return _usages.value
            .groupBy { it.provider }
            .map { (provider, sessions) ->
                Triple(provider, sessions.sumOf { it.totalTokens }, sessions.sumOf { estimateCost(it) })
            }
            .sortedByDescending { it.second }
    }

    /**
     * Clear all stored usage data.
     */
    suspend fun clearAll() = withContext(Dispatchers.IO) {
        _usages.value = emptyList()
        runCatching { file.delete() }
    }

    // ---- Persistence ----

    private fun load() {
        sweepTmpFiles()
        val ratesFile = File(ctx.filesDir, "provider_rates.json")
        runCatching {
            if (ratesFile.exists()) {
                val text = ratesFile.readText()
                val decoded = json.decodeFromString(
                    ListSerializer(ProviderRate.serializer()),
                    text
                )
                // LOAD-MERGE RACE: setRate() can run before this async load
                // completes. Merging (in-memory wins) instead of overwriting
                // prevents a rate saved during startup from being silently
                // clobbered by the stale on-disk copy.
                _rates.update { current ->
                    val currentProviders = current.map { it.provider }.toSet()
                    current + decoded.filter { it.provider !in currentProviders }
                }
            }
        }
        runCatching {
            if (file.exists()) {
                val text = file.readText()
                val decoded = json.decodeFromString(serializer, text)
                // LOAD-MERGE RACE: recordSession() can run before this async
                // load completes. Merging (in-memory wins for the same
                // sessionId) instead of overwriting prevents a session recorded
                // during startup from being lost to the stale on-disk copy.
                _usages.update { current ->
                    val currentIds = current.map { it.sessionId }.toSet()
                    (current + decoded.filter { it.sessionId !in currentIds }).takeLast(500)
                }
            }
        }
    }

    /**
     * Remove orphaned temp files left by a process death between writeText()
     * and renameTo() in [persist] / [persistRates]. Without this they
     * accumulate in filesDir forever.
     */
    private fun sweepTmpFiles() {
        runCatching {
            ctx.filesDir.listFiles().orEmpty()
                .filter {
                    it.isFile && it.name.endsWith(".tmp") &&
                        (it.name.startsWith("cost_tracker_") || it.name.startsWith("provider_rates_"))
                }
                .forEach { it.delete() }
        }
    }

    private val persistLock = Any()

    private fun persist() {
        synchronized(persistLock) {
            runCatching {
                val latest = _usages.value
                val text = json.encodeToString(serializer, latest)
                val tmp = File(file.parentFile, "cost_tracker_${java.util.UUID.randomUUID()}.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(file)) {
                    file.writeText(text)
                    tmp.delete()
                }
            }
        }
    }

    private fun persistRates(rates: List<ProviderRate>) {
        synchronized(persistLock) {
            runCatching {
                val ratesFile = File(ctx.filesDir, "provider_rates.json")
                val text = json.encodeToString(ListSerializer(ProviderRate.serializer()), rates)
                val tmp = File(ctx.filesDir, "provider_rates_${java.util.UUID.randomUUID()}.tmp")
                tmp.writeText(text)
                if (!tmp.renameTo(ratesFile)) {
                    ratesFile.writeText(text)
                    tmp.delete()
                }
            }
        }
    }

    companion object {
        private val defaultRates = listOf(
            ProviderRate("OPENAI_COMPAT", 0.15, 0.60), // GPT-4o-mini approx
            ProviderRate("GEMINI", 0.075, 0.30), // Gemini 1.5 Flash approx
            ProviderRate("LITERT", 0.0, 0.0), // On-device, no API cost
        )
    }
}
