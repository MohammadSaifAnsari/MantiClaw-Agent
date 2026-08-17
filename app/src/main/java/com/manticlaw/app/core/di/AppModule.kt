package com.manticlaw.app.core.di

import com.manticlaw.app.data.llm.GeminiClient
import com.manticlaw.app.data.local.AppDatabase
import com.manticlaw.app.data.local.ChatMessageDao
import com.manticlaw.app.data.local.DatabaseProvider
import com.manticlaw.app.data.local.LessonDao
import com.manticlaw.app.data.local.MemoryDao
import com.manticlaw.app.data.local.SessionDao
import com.manticlaw.app.data.memory.MemoryRepository
import com.manticlaw.app.data.memory.MemoryRepositoryImpl
import com.manticlaw.app.data.prefs.SettingsRepository
import com.manticlaw.app.data.prefs.SettingsRepositoryImpl
import com.manticlaw.app.data.session.SessionRepository
import com.manticlaw.app.data.session.SessionRepositoryImpl
import com.manticlaw.app.data.skill.SkillRepository
import com.manticlaw.app.data.skill.SkillRepositoryImpl
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }

    @Provides @Singleton
    fun provideOkHttp(): OkHttpClient {
        // PERFORMANCE: read timeout 60s (was 30s). The agent loop's step timeout
        // is 45s — if OkHttp fires first, the LLM call fails prematurely and the
        // retry wastes another 45s. By setting read timeout >= 60s, the step
        // timeout always wins, giving the LLM the full budget.
        // HttpLoggingInterceptor at BASIC level would log 2 lines per call
        // (POST + 200 OK), adding ~0.1ms overhead. Removed since logcat is noisy.
        //
        // PERF-FIX (slow agent response):
        //   - callTimeout 70s: belt-and-suspenders upper bound for the WHOLE call
        //     (connect + read + write), kept above readTimeout so it never fires
        //     first. Abandoned calls are cancelled promptly via coroutine
        //     cancellation; without callTimeout a lost cancellation could
        //     otherwise occupy a connection for connect+read+write = up to 130s
        //     before OkHttp aborts.
        //   - ConnectionPool 8 (was 5): the agent now runs concurrent HTTP traffic
        //     on the hot path (LLM main call + planner + VLM fallback + STT/VLM
        //     in other features). A pool of 5 was the bottleneck under concurrent
        //     use — calls queued waiting for a free connection, adding latency.
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 16
        }
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // callTimeout must sit ABOVE readTimeout: at 50s it fired before
            // the documented 60s read timeout could, making the read timeout
            // unreachable. Coroutine-level cancellation (suspendCancellable
            // → call.cancel) still bounds abandoned calls promptly, so the
            // 70s cap is purely a safety net for lost cancellations.
            .callTimeout(70, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Provides @Singleton
    fun provideDatabase(provider: DatabaseProvider): AppDatabase = provider.db

    @Provides @Singleton
    fun provideSessionDao(db: AppDatabase): SessionDao = db.sessionDao()

    @Provides @Singleton
    fun provideChatMessageDao(db: AppDatabase): ChatMessageDao = db.chatMessageDao()

    @Provides @Singleton
    fun provideMemoryDao(db: AppDatabase): MemoryDao = db.memoryDao()

    @Provides @Singleton
    fun provideLessonDao(db: AppDatabase): LessonDao = db.lessonDao()

    @Provides @Singleton
    fun provideScheduledTaskDao(db: AppDatabase): com.manticlaw.app.data.local.ScheduledTaskDao =
        db.scheduledTaskDao()

    @Provides @Singleton
    fun provideUserProfileMemoryDao(db: AppDatabase): com.manticlaw.app.data.local.UserProfileMemoryDao =
        db.userProfileMemoryDao()

    @Provides @Singleton
    fun provideExperienceTemplateDao(db: AppDatabase): com.manticlaw.app.data.local.ExperienceTemplateDao =
        db.experienceTemplateDao()

    @Provides @Singleton
    fun provideActTreeDao(db: AppDatabase): com.manticlaw.app.data.local.ActTreeDao =
        db.actTreeDao()

    @Provides @Singleton
    fun provideProactiveTriggerDao(db: AppDatabase): com.manticlaw.app.data.local.ProactiveTriggerDao =
        db.proactiveTriggerDao()

    // GeminiClient is constructed manually (no @Inject on its constructor)
    // because it doesn't need a SettingsRepository — callers pass baseUrl /
    // apiKey per-request. Keeping it stateless makes it easy to test.
    @Provides @Singleton
    fun provideGeminiClient(http: OkHttpClient, json: Json): GeminiClient =
        GeminiClient(http, json)

    // ── Dispatchers ───────────────────────────────────────────────────────
    // Provided as qualified CoroutineDispatchers so any class can inject the
    // exact dispatcher it needs via @IoDispatcher / @DefaultDispatcher etc.
    // Tests override these with a StandardTestDispatcher to control timing.
    @Provides @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides @DefaultDispatcher
    fun provideDefaultDispatcher(): CoroutineDispatcher = Dispatchers.Default

    @Provides @MainDispatcher
    fun provideMainDispatcher(): CoroutineDispatcher = Dispatchers.Main

    @Provides @MainImmediateDispatcher
    fun provideMainImmediateDispatcher(): CoroutineDispatcher = Dispatchers.Main.immediate

    // ── Accessibility subsystem ────────────────────────────────────────────
    // Diagnostics, metrics, window tracker, and executor are all @Singleton
    // so the agent loop, the a11y service, and the diagnostics UI all share
    // one instance. AccessibilityExecutor is @Inject @Singleton (auto-provided
    // via its constructor); the others are also @Inject @Singleton.
    @Provides @Singleton
    fun provideNodeSearchEngine(): com.manticlaw.app.accessibility.NodeSearchEngine =
        com.manticlaw.app.accessibility.NodeSearchEngine()

    // UnifiedLlmClient is @Inject @Singleton — Hilt auto-provides it via its
    // constructor (LlmClient, GeminiClient, LocalLlmClient all resolve).
    // LiteRtEngine and LocalLlmClient are also @Inject @Singleton.
    // LlmClient, SttClient, VlmClient, AudioRecorder, GalleryScanner,
    // ChannelSender, BehaviorRecorder, DeepLinkManager, SuccessMonitor,
    // DeviceScheduler, AgentLoop, and TextToSpeechManager are all
    // @Inject @Singleton — Hilt auto-provides them via their constructors.
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {
    @Binds @Singleton
    abstract fun bindSettings(impl: SettingsRepositoryImpl): SettingsRepository

    @Binds @Singleton
    abstract fun bindSessions(impl: SessionRepositoryImpl): SessionRepository

    @Binds @Singleton
    abstract fun bindSkills(impl: SkillRepositoryImpl): SkillRepository

    @Binds @Singleton
    abstract fun bindMemory(impl: MemoryRepositoryImpl): MemoryRepository

    @Binds @Singleton
    abstract fun bindDispatcherProvider(impl: DefaultDispatcherProvider): DispatcherProvider
}
