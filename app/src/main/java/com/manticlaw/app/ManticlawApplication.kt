package com.manticlaw.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.local.LocalLlmClient
import com.manticlaw.app.voice.TextToSpeechManager
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class ManticlawApplication : Application(), Configuration.Provider, coil.ImageLoaderFactory {

    @Inject lateinit var workerFactory: HiltWorkerFactory

    @Inject lateinit var localLlmClient: LocalLlmClient

    @Inject lateinit var ttsManager: TextToSpeechManager

    @Inject lateinit var skillRepository: com.manticlaw.app.data.skill.SkillRepository

    @Inject lateinit var globalMemoryTrimmer: com.manticlaw.app.core.GlobalMemoryTrimmer

    @Inject lateinit var sessionRepository: com.manticlaw.app.data.session.SessionRepository

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun newImageLoader(): coil.ImageLoader {
        return coil.ImageLoader.Builder(this)
            .memoryCache {
                coil.memory.MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                coil.disk.DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .crossfade(true)
            .allowHardware(true)
            .build()
    }

    override fun onCreate() {
        installCrashHandler()
        if (BuildConfig.DEBUG) installStrictMode()
        super.onCreate()
        registerComponentCallbacks(globalMemoryTrimmer)
        registerNotificationChannels()
        registerLocalTokenizers()
        // FIX (skills not loading): reload skills at startup so the skill list
        // includes both bundled assets AND any runtime-created skills from
        // filesDir/skills/. Launched on a background coroutine because reload()
        // does disk I/O (reading SKILL.md files) and onCreate must not block.
        appScope.launch {
            runCatching { skillRepository.reload() }
                .onFailure { Log.w(TAG, "Skill reload at startup failed: ${it.message}") }
            runCatching { com.manticlaw.app.agent.tools.AppPackageAliasCache.init(this@ManticlawApplication) }
                .onFailure { Log.w(TAG, "Package indexer at startup failed: ${it.message}") }
            runCatching { com.manticlaw.app.core.BatteryAwareMaintenanceWorker.schedule(this@ManticlawApplication) }
                .onFailure { Log.w(TAG, "Battery maintenance schedule failed: ${it.message}") }
            // SESSION-HOUSEKEEPING: purge sessions inactive for 30+ days so the
            // chat history doesn't grow unboundedly (purgeOldSessions previously
            // had zero callers).
            runCatching { sessionRepository.purgeOldSessions(30) }
                .onFailure { Log.w(TAG, "Old-session purge at startup failed: ${it.message}") }
        }
    }

    /**
     * Application-scoped coroutine scope for background init work that doesn't
     * belong to a specific Activity/Service. Used here for the skill reload at
     * startup. SupervisorJob so a failure in one child doesn't cancel siblings.
     */
    private val appScope: kotlinx.coroutines.CoroutineScope =
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        )

    /**
     * Release native / system resources when the process is being torn down.
     * [onTerminate] is only called on emulator / debug builds in some cases,
     * but it's the correct place to release the TTS engine if it fires.
     * The TTS engine is also cleaned up via [TextToSpeechManager.shutdown]
     * from the chat ViewModel's onCleared.
     */
    override fun onTerminate() {
        runCatching { ttsManager.shutdown() }
        super.onTerminate()
    }

    /**
     * Register pluggable tokenizers for the LiteRT local-LLM path.
     *
     * In production you'd ship real SentencePiece / Tiktoken files under
     * assets/tokenizers/<family>/ and instantiate a proper tokenizer here.
     * For now we register a no-op fallback tokenizer for each known family
     * so the LITERT path doesn't crash with "no tokenizer registered" —
     * real tokenizers override these when their files are present.
     */
    private fun registerLocalTokenizers() {
        val fallback = FallbackTokenizer
        listOf("gemma", "tinyllama", "phi", "llama").forEach { family ->
            localLlmClient.registerTokenizer(family, fallback)
        }
    }

    private fun registerNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_AGENT,
                getString(R.string.fg_service_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.fg_service_channel_desc)
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_OVERLAY,
                getString(R.string.overlay_channel_name),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = getString(R.string.overlay_channel_desc)
                setShowBadge(false)
            }
        )
    }

    companion object {
        const val CHANNEL_AGENT = "agent.fg"
        const val CHANNEL_OVERLAY = "overlay.bubble"
        private const val TAG = "ManticlawApp"

        /**
         * Process-wide uncaught-exception handler. Logs the crash to Logcat
         * with the offending thread + stack, then delegates to the previous
         * handler. In release builds, this is the only crash signal we get;
         * the user sees the standard "App keeps stopping"
         * dialog. In debug, StrictMode + Logcat together give full visibility.
         */
        private fun installCrashHandler() {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    Log.e(TAG, "Uncaught exception on ${thread.name}", throwable)
                } catch (_: Throwable) {
                    // Logging itself failed — nothing more we can do.
                }
                previous?.uncaughtException(thread, throwable)
            }
        }

        /**
         * StrictMode in debug only — flags main-thread disk reads/writes,
         * network access (via `penaltyLog`), and untagged SQLite cursors.
         * Penalty is LOG only (no death penalty / dialog) so the app stays
         * usable while still surfacing violations in Logcat.
         */
        private fun installStrictMode() {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .detectActivityLeaks()
                    .penaltyLog()
                    .build()
            )
        }
    }
}

/**
 * No-op fallback tokenizer — used when no real tokenizer.json is bundled.
 *
 * This is a CHARACTER-LEVEL tokenizer: it encodes each Unicode code point
 * and decodes back. It won't produce meaningful LLM output (the model's
 * vocabulary is token-based, not char-based), but it lets the LiteRT path
 * run end-to-end for testing the runtime plumbing without a real tokenizer.
 * Replace by registering a real tokenizer at app startup.
 */
private object FallbackTokenizer : LocalLlmClient.Tokenizer {
    override fun encode(text: String): IntArray =
        text.codePoints().toArray()

    override fun decode(tokens: IntArray): String =
        StringBuilder().apply { tokens.forEach { appendCodePoint(it) } }.toString()

    override fun chatTemplate(messages: List<LlmClient.Message>): String =
        messages.joinToString("\n") { m ->
            when (m.role.lowercase()) {
                "system" -> "[SYSTEM] ${m.content}"
                "user" -> "[USER] ${m.content}"
                "assistant" -> "[ASSISTANT] ${m.content}"
                "tool" -> "[TOOL] ${m.content}"
                else -> "${m.role}: ${m.content}"
            }
        } + "\n[ASSISTANT] "

    override val eosTokenId: Int = 0 // null char — unlikely in normal text
    override val padTokenId: Int = 0
    override val maxContextLength: Int = 512 // conservative for small models
}
