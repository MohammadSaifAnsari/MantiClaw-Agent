package com.manticlaw.app.data.llm

import android.content.ContextWrapper
import com.manticlaw.app.core.NetworkMonitor
import com.manticlaw.app.data.local.LiteRtEngine
import com.manticlaw.app.data.local.LocalLlmClient
import com.manticlaw.app.data.prefs.AgentTuning
import com.manticlaw.app.data.prefs.ChannelConfig
import com.manticlaw.app.data.prefs.LlmProvider
import com.manticlaw.app.data.prefs.ModelConfig
import com.manticlaw.app.data.prefs.PermissionsState
import com.manticlaw.app.data.prefs.SecureStorage
import com.manticlaw.app.data.prefs.SettingsRepository
import com.manticlaw.app.data.prefs.UiPrefs
import com.manticlaw.app.litert.DelegateManager
import com.manticlaw.app.litert.InferenceScheduler
import com.manticlaw.app.litert.InterpreterPool
import com.manticlaw.app.litert.ModelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class UnifiedLlmFailoverTest {

    private open class TestLlmClient : LlmClient(OkHttpClient(), Json { ignoreUnknownKeys = true }) {
        var completeException: Throwable? = null
        var completeResult: CompletionResult = CompletionResult("OpenAI response")

        override suspend fun complete(
            baseUrl: String,
            apiKey: String,
            model: String,
            messages: List<Message>,
            temperature: Float,
            maxTokens: Int,
            tools: List<com.manticlaw.app.data.model.ToolSpec>?,
            toolChoice: String?,
        ): CompletionResult {
            completeException?.let { throw it }
            return completeResult
        }
    }

    private open class TestGeminiClient : GeminiClient(OkHttpClient(), Json { ignoreUnknownKeys = true }) {
        var completeException: Throwable? = null
        var completeResult: LlmClient.CompletionResult = LlmClient.CompletionResult("Gemini response")

        override suspend fun complete(
            baseUrl: String,
            apiKey: String,
            model: String,
            messages: List<LlmClient.Message>,
            temperature: Float,
            maxTokens: Int,
            tools: List<com.manticlaw.app.data.model.ToolSpec>?,
            toolChoice: String?,
        ): LlmClient.CompletionResult {
            completeException?.let { throw it }
            return completeResult
        }
    }

    private open class TestLocalLlmClient : LocalLlmClient(
        LiteRtEngine(
            ContextWrapper(null),
            InferenceScheduler(
                ModelManager(ContextWrapper(null)),
                DelegateManager(ContextWrapper(null)),
                InterpreterPool()
            )
        )
    ) {
        override suspend fun complete(
            modelPath: String,
            family: String,
            messages: List<LlmClient.Message>,
            maxTokens: Int,
        ): LlmClient.CompletionResult {
            return LlmClient.CompletionResult("Local LiteRT response")
        }
    }

    private open class TestNetworkMonitor : NetworkMonitor(ContextWrapper(null)) {
        override fun checkCurrentConnectivity(): Boolean = true
        override fun registerCallback() {}
        override fun isCurrentlyOnline(): Boolean = true
    }

    private class TestSettingsRepository : SettingsRepository {
        override val modelConfig: Flow<ModelConfig> = flowOf(ModelConfig())
        override val agentTuning: Flow<AgentTuning> = flowOf(AgentTuning())
        override val channelConfig: Flow<ChannelConfig> = flowOf(ChannelConfig())
        override val uiPrefs: Flow<UiPrefs> = flowOf(UiPrefs())
        override val permissions: Flow<PermissionsState> = flowOf(PermissionsState())
        override val privacyAccepted: Flow<Boolean?> = flowOf(true)
        override val onboardingCompleted: Flow<Boolean> = flowOf(true)
        override val secureStorageState: Flow<SecureStorage.StorageState> = flowOf(SecureStorage.StorageState.ENCRYPTED)

        override suspend fun setModelConfig(cfg: ModelConfig) {}
        override suspend fun setAgentTuning(t: AgentTuning) {}
        override fun getApiKeyForProvider(provider: LlmProvider, baseUrl: String): String = ""
        override suspend fun setChannelConfig(cfg: ChannelConfig) {}
        override suspend fun setUiPrefs(prefs: UiPrefs) {}
        override fun currentDarkMode(): Boolean = false
        override suspend fun setPermissions(state: PermissionsState) {}
        override fun checkPermissionsLive(): PermissionsState = PermissionsState()
        override suspend fun acceptPrivacyDisclosure() {}
        override suspend fun revokePrivacyDisclosure() {}
        override suspend fun completeOnboarding() {}
    }

    private lateinit var fakeOpenAi: TestLlmClient
    private lateinit var fakeGemini: TestGeminiClient
    private lateinit var fakeLocal: TestLocalLlmClient
    private lateinit var fakeNet: TestNetworkMonitor
    private lateinit var fakeSettings: TestSettingsRepository
    private lateinit var unifiedClient: UnifiedLlmClient

    @Before
    fun setUp() {
        fakeOpenAi = TestLlmClient()
        fakeGemini = TestGeminiClient()
        fakeLocal = TestLocalLlmClient()
        fakeNet = TestNetworkMonitor()
        fakeSettings = TestSettingsRepository()
        unifiedClient = UnifiedLlmClient(fakeOpenAi, fakeGemini, fakeLocal, fakeNet, fakeSettings)
    }

    @Test
    fun testCancellationIsRethrownAndNotCaughtByFailover() = runBlocking {
        fakeOpenAi.completeException = CancellationException("Coroutine cancelled")

        try {
            unifiedClient.completeWithFailover(
                provider = LlmProvider.OPENAI_COMPAT,
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-primary",
                model = "gpt-4o",
                messages = emptyList(),
                failoverEnabled = true,
                secondaryApiKey = "sk-secondary",
                secondaryModel = "gemini-2.0-flash",
            )
            fail("CancellationException must be rethrown immediately")
        } catch (e: Exception) {
            assertTrue("Exception must be CancellationException", e is CancellationException)
        }
    }

    @Test
    fun testFailoverEventsRecordedWhenPrimaryFails() = runBlocking {
        fakeOpenAi.completeException = RuntimeException("500 Internal Server Error")
        fakeGemini.completeResult = LlmClient.CompletionResult("Failover response")

        try {
            val result = unifiedClient.completeWithFailover(
                provider = LlmProvider.OPENAI_COMPAT,
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-primary",
                model = "gpt-4o",
                messages = emptyList(),
                failoverEnabled = true,
                secondaryApiKey = "sk-secondary",
                secondaryModel = "gemini-2.0-flash",
            )

            assertEquals("Failover response", result.text)
            assertTrue(
                "Failover events list should record primary failure",
                unifiedClient.failoverEvents.value.isNotEmpty()
            )
        } catch (e: Throwable) {
            System.err.println("TEST FAILURE EXCEPTION: " + e.javaClass.name + ": " + e.message)
            e.printStackTrace()
            throw e
        }
    }
}
