package com.manticlaw.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.manticlaw.app.core.nav.ManticlawApp
import com.manticlaw.app.core.theme.Motion
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.core.theme.ManticlawTheme
import com.manticlaw.app.deeplink.DeepLinkHandler
import com.manticlaw.app.deeplink.DeepLinkResult
import com.manticlaw.app.service.ScreenCaptureService
import com.manticlaw.app.ui.settings.SettingsViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Main activity and single-activity container for the Manticlaw application.
 *
 * Configures window edge-to-edge rendering, privacy consent disclosures, splash
 * screen transitions, deep link resolution, and MediaProjection permission delegation.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject lateinit var deepLinkHandler: DeepLinkHandler

    /** THEME-FLASH FIX: synchronous dark-mode read for the first frame. */
    @Inject lateinit var settingsRepository: com.manticlaw.app.data.prefs.SettingsRepository

    /** Activity-result launcher for MediaProjection permission. */
    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.let { data ->
                ScreenCaptureService.startWithPermission(this, data)
            }
        }
    }

    /** Companion holder so the SettingsScreen can request screen-capture permission. */
    private var onScreenCaptureRequested: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            enableEdgeToEdge()
            WindowCompat.setDecorFitsSystemWindows(window, false)

            onScreenCaptureRequested = {
                runCatching {
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                    mpm?.let { mediaProjectionLauncher.launch(it.createScreenCaptureIntent()) }
                }.onFailure { Log.e("MainActivity", "Screen capture launch failed: ${it.message}") }
            }
            ScreenCaptureRequestHolder.activity = this

            // THEME-FLASH FIX: resolve the theme synchronously from the
            // SharedPreferences mirror (DataStore is async-only) so the very
            // first frame is already dark — previously the UiPrefs default
            // (light) rendered first and flipped to dark when DataStore loaded.
            val initialDarkTheme = settingsRepository.currentDarkMode()

            setContent {
                val settingsVm: SettingsViewModel = hiltViewModel()
                // THEME-FLASH FIX: collect as nullable so the app UI is not
                // composed until the stored prefs actually arrive — the
                // StateFlow's initial value (UiPrefs(), light) would otherwise
                // compose one or more light frames before flipping to dark.
                // While null, the splash renders under the synchronous theme.
                val ui by settingsVm.uiPrefs.collectAsStateWithLifecycle<com.manticlaw.app.data.prefs.UiPrefs?>(
                    initialValue = null
                )
                val privacyAccepted by settingsVm.privacyAccepted.collectAsStateWithLifecycle()
                val onboardingCompleted by settingsVm.onboardingCompleted.collectAsStateWithLifecycle()
                val scope = rememberCoroutineScope()
                ManticlawTheme(darkTheme = ui?.darkMode ?: initialDarkTheme) {
                    androidx.compose.runtime.CompositionLocalProvider(
                        com.manticlaw.app.core.theme.LocalManticlawMono provides (ui?.monoFont ?: true)
                    ) {
                        Surface(modifier = Modifier.fillMaxSize()) {
                            when (ui) {
                                // Prefs not loaded yet — keep the splash under
                                // the synchronously-resolved theme (no flash).
                                null -> SplashLayout()
                                else -> when (privacyAccepted) {
                                    true -> {
                                        SplashScreen { isSplashActive ->
                                            // First-run setup wizard: show once after the
                                            // privacy disclosure is accepted and the splash screen
                                            // has completed, before the main app becomes interactive.
                                            if (!isSplashActive && !onboardingCompleted) {
                                                com.manticlaw.app.ui.onboarding.OnboardingWizard(
                                                    onDismiss = {
                                                        scope.launch { settingsVm.completeOnboarding() }
                                                    }
                                                )
                                            }
                                            ManticlawApp(deepLinkHandler)
                                        }
                                    }
                                    false -> {
                                        PrivacyDisclosureScreen {
                                            // User accepted
                                        }
                                    }
                                    // Initial DataStore load on cold boot: show splash layout directly
                                    null -> {
                                        SplashLayout()
                                    }
                                }
                            }
                        }
                    }
                }
            }
            // C-13: process a cold-start deep link (e.g. manticlaw://session/{id}).
            runCatching { handleDeepLink(intent) }
                .onFailure { e -> Log.w("MainActivity", "Failed to handle cold-start deep link: ${e.message}") }
        } catch (e: Throwable) {
            Log.e("MainActivity", "Error in onCreate", e)
        }
    }

    /**
     * C-13: route a new intent into the deep-link handler. Called for both
     * cold starts (onCreate) and singleInstance re-launches (onNewIntent).
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        runCatching { handleDeepLink(intent) }
            .onFailure { e -> Log.w("MainActivity", "Failed to handle warm-start deep link: ${e.message}") }
    }

    private fun handleDeepLink(intent: Intent?) {
        when (val result = deepLinkHandler.handleIntent(intent)) {
            is DeepLinkResult.SESSION_OPEN ->
                Log.d("MainActivity", "Deep link -> open session ${result.sessionId}")
            is DeepLinkResult.SHARED_TEXT ->
                Log.d("MainActivity", "Shared text intake -> ${result.text.take(30)}...")
            DeepLinkResult.INVALID ->
                Log.w("MainActivity", "Deep link -> invalid / unparseable")
            DeepLinkResult.NONE -> Unit
        }
    }

    override fun onDestroy() {
        onScreenCaptureRequested = null
        if (ScreenCaptureRequestHolder.activity === this) {
            ScreenCaptureRequestHolder.activity = null
        }
        super.onDestroy()
    }

    fun requestScreenCapture() {
        onScreenCaptureRequested?.invoke()
    }
}

/**
 * Privacy disclosure screen — shown on first launch before the main app.
 *
 * Explains that cloud LLM calls send prompts and agent decisions to external
 * servers. Local/on-device models (LiteRT) do NOT send data externally.
 * The user must accept before proceeding.
 */
@Composable
private fun PrivacyDisclosureScreen(onAccept: () -> Unit) {
    val vm: SettingsViewModel = androidx.hilt.navigation.compose.hiltViewModel()
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.semantics { contentDescription = "Manticlaw logo" },
        ) {
            repeat(3) {
                Box(
                    Modifier
                        .padding(horizontal = 4.dp)
                        .size(width = 10.dp, height = 36.dp)
                        .background(MaterialTheme.colorScheme.onBackground)
                )
            }
        }
        Spacer(Modifier.height(24.dp))
        Text(
            text = "PRIVACY & SECURITY",
            fontFamily = ManticlawMono,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 2.sp,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "Manticlaw is an edge-native multimodal agent. It can connect to cloud LLMs (OpenAI, Gemini, OpenRouter) or run locally with LiteRT.\n\nWhen cloud providers are enabled, your prompts, screen context, and reasoning steps are processed on external servers.\n\nLocal models (LiteRT) process everything entirely on your device with no data leaving your phone.",
            fontFamily = ManticlawMono,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            lineHeight = 18.sp,
        )
        Spacer(Modifier.height(32.dp))
        com.manticlaw.app.ui.components.ManticlawButton(
            text = "I Understand — Accept",
            onClick = {
                scope.launch {
                    vm.acceptPrivacy()
                    onAccept()
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Minimal splash screen — shows the three-claw-mark logo + app name briefly,
 * then fades out to reveal the main app.
 */
@Composable
private fun SplashScreen(content: @Composable (isSplashActive: Boolean) -> Unit) {
    var showSplash by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(300)
        showSplash = false
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .pointerInput(showSplash) {
                if (showSplash) {
                    awaitPointerEventScope {
                        awaitFirstDown(requireUnconsumed = false)
                        showSplash = false
                    }
                }
            },
    ) {
        content(showSplash)
        AnimatedVisibility(
            visible = showSplash,
            enter = fadeIn(tween(Motion.DurationFast)),
            exit = fadeOut(tween(Motion.DurationFast, easing = Motion.StandardEasing)),
            modifier = Modifier.fillMaxSize(),
        ) {
            SplashLayout()
        }
    }
}

@Composable
private fun SplashLayout() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // Three claw marks — pure white squares on black.
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.semantics { contentDescription = "Manticlaw logo" },
        ) {
            repeat(3) {
                Box(
                    Modifier
                        .padding(horizontal = 4.dp)
                        .size(width = 10.dp, height = 36.dp)
                        .background(MaterialTheme.colorScheme.onBackground)
                )
            }
        }
        Spacer(Modifier.height(24.dp))
        Text(
            stringResource(R.string.splash_title),
            fontFamily = ManticlawMono,
            fontSize = 22.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = 4.sp,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(R.string.splash_subtitle),
            fontFamily = ManticlawMono,
            fontSize = 11.sp,
            fontWeight = FontWeight.Normal,
            letterSpacing = 2.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Process-wide holder so the SettingsScreen can reach the current Activity
 * to request MediaProjection permission (which must be launched from an
 * Activity, not a Service).
 */
object ScreenCaptureRequestHolder {
    private var activityRef: java.lang.ref.WeakReference<MainActivity>? = null
    var activity: MainActivity?
        get() = activityRef?.get()
        set(value) {
            activityRef = value?.let { java.lang.ref.WeakReference(it) }
        }
    fun request() {
        activity?.requestScreenCapture()
    }
}
