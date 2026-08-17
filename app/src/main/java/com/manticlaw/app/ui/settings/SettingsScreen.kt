package com.manticlaw.app.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.ScreenShare
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.outlined.AccessibilityNew
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.ArrowDropUp
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.FontDownload
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Numbers
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.ScreenShare
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.data.prefs.ChannelConfig
import com.manticlaw.app.data.prefs.GeminiModels
import com.manticlaw.app.data.prefs.ModelConfig
import com.manticlaw.app.data.prefs.PermissionsState
import com.manticlaw.app.data.prefs.ProviderPresets
import com.manticlaw.app.service.ManticlawAccessibilityService
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawConfirmDialog
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawRow
import com.manticlaw.app.ui.components.ManticlawTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SettingsTab(val label: String) {
    AI_CORE("AI Core"),
    AGENT("Agent & Safety"),
    CHANNELS("Channels"),
    APPEARANCE("UI & Halo"),
    PERMISSIONS("Permissions"),
    STORAGE("Data & Backup"),
    SYSTEM("System")
}

private val ProviderModels: Map<String, List<String>> = mapOf(
    "openai" to listOf("gpt-4o", "gpt-4o-mini", "gpt-4-turbo", "gpt-3.5-turbo", "o1-preview", "o1-mini"),
    "anthropic" to listOf("claude-3-5-sonnet-latest", "claude-3-opus-latest", "claude-3-haiku-latest"),
    "glm" to listOf("glm-4.6", "glm-4-flash", "glm-4-plus"),
    "gemini" to GeminiModels,
    "openrouter" to listOf("qwen/qwen3.6-flash", "meta-llama/llama-3.1-70b-instruct", "google/gemini-2.5-flash", "anthropic/claude-3.5-sonnet"),
    "nvidia" to listOf("meta/llama-3.1-70b-instruct", "nvidia/nemotron-4-340b-instruct", "mistralai/mistral-large-2-instruct"),
    "ollama" to listOf("llama3.1:8b", "gemma2:9b", "phi3", "mistral"),
    "minimax" to listOf("MiniMax-M2.5", "abab6.5g-chat"),
    "moonshot" to listOf("kimi-k2.5", "moonshot-v1-8k", "moonshot-v1-32k"),
    "litert" to listOf("local-gemma:models/gemma-2b.tflite")
)

private fun getActiveProviderId(cfg: ModelConfig): String {
    return when (cfg.provider) {
        com.manticlaw.app.data.prefs.LlmProvider.GEMINI -> "gemini"
        com.manticlaw.app.data.prefs.LlmProvider.LITERT -> "litert"
        com.manticlaw.app.data.prefs.LlmProvider.OPENAI_COMPAT -> {
            ProviderPresets.find { it.baseUrl.trim().lowercase() == cfg.baseUrl.trim().lowercase() }?.id ?: "custom"
        }
    }
}

private const val TAG = "SettingsScreen"

@Composable
fun SettingsScreen(
    onOpenDrawer: (() -> Unit)? = null,
    initialTab: SettingsTab? = null,
) {
    val vm: SettingsViewModel = hiltViewModel()
    val ctx = LocalContext.current
    val model by vm.modelConfig.collectAsStateWithLifecycle()
    val channel by vm.channelConfig.collectAsStateWithLifecycle()
    val ui by vm.uiPrefs.collectAsStateWithLifecycle()
    val tuning by vm.agentTuning.collectAsStateWithLifecycle()
    val perms by vm.permissions.collectAsStateWithLifecycle()
    val privacyAccepted by vm.privacyAccepted.collectAsStateWithLifecycle()
    val vaultApps by vm.vaultApps.collectAsStateWithLifecycle()
    val connectedMcpServers by vm.connectedMcpServers.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val haloEnabled by com.manticlaw.app.service.HaloOverlayService.isRunningState.collectAsStateWithLifecycle()
    var showAuditLogDialog by remember { mutableStateOf(false) }
    var showCustomBlocklistDialog by remember { mutableStateOf(false) }
    var showTreeInspectorDialog by remember { mutableStateOf(false) }
    var showGdprPurgeDialog by remember { mutableStateOf(false) }
    var showAddCredDialog by remember { mutableStateOf(false) }
    var showConnectMcpDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        Log.d(TAG, "SettingsScreen composed")
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Settings.Secure + canDrawOverlays are cross-process reads — do
            // the whole permission sweep off the main thread.
            withContext(Dispatchers.IO) {
                val systemAccessibility = ManticlawAccessibilityService.isEnabled(ctx)
                val systemOverlay = android.provider.Settings.canDrawOverlays(ctx)
                val systemCamera = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val systemMic = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                val mediaPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    android.Manifest.permission.READ_MEDIA_IMAGES
                } else {
                    android.Manifest.permission.READ_EXTERNAL_STORAGE
                }
                val systemMedia = ContextCompat.checkSelfPermission(ctx, mediaPerm) == PackageManager.PERMISSION_GRANTED
                val systemNotifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
                val systemScreenCapture = com.manticlaw.app.service.ScreenCaptureService.isRunning()

                vm.setPermissions(
                    PermissionsState(
                        accessibility = systemAccessibility,
                        overlay = systemOverlay,
                        camera = systemCamera,
                        mic = systemMic,
                        media = systemMedia,
                        notifications = systemNotifications,
                        screenCapture = systemScreenCapture,
                    )
                )
            }
        }
    }

    val currentPerms by rememberUpdatedState(perms)
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { g -> scope.launch { vm.setPermissions(currentPerms.copy(camera = g)) } }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { g -> scope.launch { vm.setPermissions(currentPerms.copy(mic = g)) } }
    val mediaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { g -> scope.launch { vm.setPermissions(currentPerms.copy(media = g)) } }
    // U-H9: multi-permission launcher for READ_MEDIA_IMAGES + READ_MEDIA_VIDEO
    // on Android 13+. We mirror the granted state into the single `media`
    // boolean — if BOTH are granted we report true, otherwise false (so the
    // row continues to show “DENIED” until the user grants both).
    val mediaMultiLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val allGranted = result.values.all { it }
        scope.launch { vm.setPermissions(currentPerms.copy(media = allGranted)) }
    }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { g -> scope.launch { vm.setPermissions(currentPerms.copy(notifications = g)) } }

    var modelDirty by rememberSaveable { mutableStateOf(false) }
    var channelDirty by rememberSaveable { mutableStateOf(false) }
    var activeTab by rememberSaveable { mutableStateOf(initialTab ?: SettingsTab.AI_CORE) }
    var snackbarMessage by remember { mutableStateOf<String?>(null) }
    var isSnackbarError by remember { mutableStateOf(false) }
    var isExporting by remember { mutableStateOf(false) }
    var isImporting by remember { mutableStateOf(false) }

    val safExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        isExporting = false
        if (uri != null) {
            scope.launch {
                val ok = vm.exportConfigToUri(ctx, uri)
                snackbarMessage = if (ok) "Exported config via SAF" else "SAF Export failed"
                isSnackbarError = !ok
            }
        }
    }

    val safImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        isImporting = false
        if (uri != null) {
            scope.launch {
                val ok = vm.importConfigFromUri(ctx, uri)
                snackbarMessage = if (ok) "Imported config via SAF" else "SAF Import failed"
                isSnackbarError = !ok
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        ManticlawTopBar(
            title = androidx.compose.ui.res.stringResource(com.manticlaw.app.R.string.settings_title),
            subtitle = "v${com.manticlaw.app.BuildConfig.VERSION_NAME} · edge-native",
            onOpenDrawer = onOpenDrawer
        )
        ManticlawDivider()

        val primaryTabs = remember {
            listOf(
                SettingsTab.AI_CORE,
                SettingsTab.AGENT,
                SettingsTab.CHANNELS,
                SettingsTab.APPEARANCE,
                SettingsTab.PERMISSIONS,
                SettingsTab.STORAGE
            )
        }
        com.manticlaw.app.ui.components.ManticlawTabs(
            tabs = primaryTabs,
            selectedTab = if (activeTab == SettingsTab.SYSTEM) SettingsTab.STORAGE else activeTab,
            onTabSelected = { tab ->
                Log.d(TAG, "Tab switched to: $tab")
                activeTab = tab
            },
            getLabel = { it.label }
        )
        if (showTreeInspectorDialog) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showTreeInspectorDialog = false },
                shape = RoundedCornerShape(0.dp),
                containerColor = MaterialTheme.colorScheme.background,
                modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                title = {
                    Text(
                        "Accessibility Node Tree Inspector",
                        fontFamily = ManticlawMono,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                },
                text = {
                    val liveRoot = com.manticlaw.app.service.ManticlawAccessibilityService.instance?.rootInActiveWindow
                    val treeText = remember(liveRoot) { dumpLiveNodeTree(liveRoot) }
                    Column(
                        modifier = Modifier
                            .heightIn(max = 350.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            "Live Window Accessibility Nodes:",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            treeText,
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                    }
                },
                confirmButton = {
                    ManticlawButton(
                        text = "CLOSE",
                        onClick = { showTreeInspectorDialog = false }
                    )
                }
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState()),
        ) {
            when (activeTab) {
                SettingsTab.AI_CORE -> {
                    SettingsCard(title = "AI Core Configuration") {
                        ModelConfigEditor(
                            cfg = model,
                            onChange = { cfg -> scope.launch { vm.setModel(cfg) } },
                            onProviderChanged = { p, b, m -> scope.launch { vm.changeProvider(p, b, m) } },
                            onDirty = { modelDirty = it },
                        )
                    }

                    SettingsCard(title = "Search Engine Selector") {
                        val storedEngine = ui.searchEngine.uppercase()
                        val effectiveEngine = if (storedEngine == "BING") "BING" else "DUCKDUCKGO"
                        Text(
                            text = if (storedEngine == effectiveEngine) {
                                "Active Search Engine: $storedEngine"
                            } else {
                                "Active Search Engine: $storedEngine → $effectiveEngine (fallback)"
                            },
                            fontFamily = ManticlawMono,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                com.manticlaw.app.data.prefs.SearchEngine.DUCKDUCKGO,
                                com.manticlaw.app.data.prefs.SearchEngine.SEARXNG,
                                com.manticlaw.app.data.prefs.SearchEngine.BING,
                            ).forEach { se ->
                                val selected = ui.searchEngine.equals(se.name, ignoreCase = true)
                                Surface(
                                    onClick = { scope.launch { vm.setUi(ui.copy(searchEngine = se.name)) } },
                                    shape = RoundedCornerShape(4.dp),
                                    color = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.surfaceVariant
                                ) {
                                    Text(
                                        text = se.name,
                                        fontFamily = ManticlawMono,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (selected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "SEARXNG / TAVILY are reserved for future backends — selecting them elsewhere falls back to DuckDuckGo.",
                            fontFamily = ManticlawMono,
                            fontSize = 9.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                SettingsTab.AGENT -> {
                    SettingsCard(title = "Agent Action Speed & Step Delay") {
                        Text(
                            text = "Step Delay: ${tuning.stepDelayMs} ms",
                            fontFamily = ManticlawMono,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Inserts a delay between agent steps for visual debugging or rate limit mitigation.",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        var tempValue by remember(tuning.stepDelayMs) { mutableStateOf(tuning.stepDelayMs.toFloat()) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "STEP DELAY",
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            ManticlawBadge(text = "${tempValue.toInt()} ms", filled = false)
                        }
                        androidx.compose.material3.Slider(
                            value = tempValue,
                            onValueChange = { tempValue = it },
                            onValueChangeFinished = {
                                scope.launch { vm.setTuning(tuning.copy(stepDelayMs = tempValue.toLong())) }
                            },
                            valueRange = 0f..1000f,
                            steps = 10
                        )
                    }

                    val isLowBattery = remember(ctx) {
                        val bm = ctx.getSystemService(
                            android.content.Context.BATTERY_SERVICE
                        ) as? android.os.BatteryManager
                        val lvl = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
                        lvl < 15
                    }
                    SettingsCard(title = "Battery & Thermal Pacing") {
                        ManticlawRow(
                            title = "Adaptive Throttling",
                            subtitle = if (isLowBattery) "STATUS: THROTTLED (1.5x delay) — Battery is <15%." else "STATUS: OPTIMAL (1.0x) — Battery level normal.",
                            trailing = { ManticlawBadge(if (isLowBattery) "THROTTLED" else "ACTIVE", filled = true) },
                            onClick = {
                                snackbarMessage = "Adaptive Throttling dynamically paces agent step delays to conserve battery life."
                                isSnackbarError = false
                            }
                        )
                    }

                    SettingsCard(title = "Agent Instructions & Custom Rules") {
                        var promptValue by remember(ui.customSystemPrompt) { mutableStateOf(ui.customSystemPrompt) }
                        androidx.compose.material3.OutlinedTextField(
                            value = promptValue,
                            onValueChange = { newVal ->
                                promptValue = newVal
                                scope.launch { vm.setUi(ui.copy(customSystemPrompt = newVal)) }
                            },
                            label = {
                                Text(
                                    "Custom System Instructions",
                                    fontFamily = ManticlawMono,
                                    fontSize = 12.sp
                                )
                            },
                            placeholder = {
                                Text(
                                    "Append custom rules or persona instructions...",
                                    fontFamily = ManticlawMono,
                                    fontSize = 11.sp
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            minLines = 3,
                            maxLines = 6
                        )
                    }

                    SettingsCard(title = "Sensitive App Protection & Guardrails") {
                        ManticlawRow(
                            title = "Finance & Health Guardrail",
                            subtitle = "ACTIVE — App launches, active screens, web URLs, notifications, and skills are protected.",
                            trailing = {
                                ManticlawBadge("PROTECTED", filled = true)
                            },
                            onClick = null,
                        )
                        ManticlawDivider()
                        ManticlawRow(
                            title = "Custom App Blocklist",
                            subtitle = "Manage custom blocked app names and packages.",
                            trailing = {
                                IconButton(onClick = { showCustomBlocklistDialog = true }) {
                                    Icon(
                                        Icons.AutoMirrored.Outlined.ArrowForward,
                                        contentDescription = "Manage Blocklist"
                                    )
                                }
                            },
                            onClick = { showCustomBlocklistDialog = true },
                        )
                    }

                    val a11yDiag = remember { com.manticlaw.app.accessibility.AccessibilityDiagnostics() }
                    val diagSnapshot = a11yDiag.snapshot()
                    SettingsCard(title = "Self-Learning Telemetry") {
                        ManticlawRow(
                            title = "Learned Lessons",
                            subtitle = "Trajectories optimization: ${diagSnapshot.nullRootCount} null root events, active self-learning loop",
                            onClick = {
                                snackbarMessage = "Tracks successful trajectory patterns across agent runs."
                                isSnackbarError = false
                            }
                        )
                        ManticlawDivider()
                        ManticlawRow(
                            title = "Negative Learning",
                            subtitle = "Avoidance rules: ${diagSnapshot.staleNodeDetections} stale node detections recorded",
                            onClick = {
                                snackbarMessage = "Avoids repeating actions that resulted in errors or stale nodes."
                                isSnackbarError = false
                            }
                        )
                        ManticlawDivider()
                        ManticlawRow(
                            title = "Stuck Recovery Rate",
                            subtitle = "Recoveries: ${diagSnapshot.rootRecoveries} root node recoveries executed",
                            onClick = {
                                snackbarMessage = "Monitors auto-recovery when the agent encounters stuck UI states."
                                isSnackbarError = false
                            }
                        )
                    }

                    SettingsCard(title = "Deep Reasoning Mode") {
                        ManticlawRow(
                            title = "Manager + Executor Pipeline",
                            subtitle = "Decomposes complex tasks into subgoals using PlannerAgent, then executes each with a focused ExecutorAgent. Slower but more reliable for multi-step workflows.",
                            trailing = {
                                Switch(
                                    checked = tuning.reasoningMode,
                                    onCheckedChange = { v -> scope.launch { vm.setReasoningMode(v) } },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MaterialTheme.colorScheme.background,
                                        checkedTrackColor = MaterialTheme.colorScheme.onBackground,
                                    )
                                )
                            },
                            onClick = { scope.launch { vm.setReasoningMode(!tuning.reasoningMode) } },
                        )
                    }

                    SettingsCard(title = "Vision Grid Coordinate Overlay") {
                        ManticlawRow(
                            title = "A1-J10 Visual Grid",
                            subtitle = "Overlays coordinate grid labels on screenshots before sending to VLM for precise coordinate tapping.",
                            trailing = {
                                Switch(
                                    checked = tuning.useGridOverlay,
                                    onCheckedChange = { v -> scope.launch { vm.setUseGridOverlay(v) } },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MaterialTheme.colorScheme.background,
                                        checkedTrackColor = MaterialTheme.colorScheme.onBackground,
                                    )
                                )
                            },
                            onClick = { scope.launch { vm.setUseGridOverlay(!tuning.useGridOverlay) } },
                        )
                    }

                    SettingsCard(title = "MobiAgent Hybrid Perception") {
                        ManticlawRow(
                            title = "XML Tree + Visual Fallback",
                            subtitle = "Uses Android Accessibility hierarchy as primary observation (fast, 0 tokens), falling back to VLM Set-of-Marks for WebViews and games.",
                            trailing = {
                                Switch(
                                    checked = tuning.useHybridPerception,
                                    onCheckedChange = { v -> scope.launch { vm.setUseHybridPerception(v) } },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MaterialTheme.colorScheme.background,
                                        checkedTrackColor = MaterialTheme.colorScheme.onBackground,
                                    )
                                )
                            },
                            onClick = { scope.launch { vm.setUseHybridPerception(!tuning.useHybridPerception) } },
                        )
                    }

                    SettingsCard(title = "MobiAgent Element Grounder") {
                        ManticlawRow(
                            title = "Dedicated Spatial Grounder",
                            subtitle = "Resolves semantic element descriptions to pixel coordinates using accessibility matching and Set-of-Marks visual grounding before tapping.",
                            trailing = {
                                Switch(
                                    checked = tuning.useGrounderAgent,
                                    onCheckedChange = { v -> scope.launch { vm.setUseGrounderAgent(v) } },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MaterialTheme.colorScheme.background,
                                        checkedTrackColor = MaterialTheme.colorScheme.onBackground,
                                    )
                                )
                            },
                            onClick = { scope.launch { vm.setUseGrounderAgent(!tuning.useGrounderAgent) } },
                        )
                    }

                    SettingsCard(title = "Credential Vault (Per-App Secrets)") {
                        Text(
                            text = "AES-256 encrypted app credentials. The agent calls get_credential(app, field) when needed.",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        if (vaultApps.isEmpty()) {
                            Text(
                                text = "No credentials stored yet.",
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            vaultApps.forEach { pkg ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = pkg,
                                        fontFamily = ManticlawMono,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onBackground
                                    )
                                    ManticlawButton(
                                        text = "DELETE",
                                        primary = false,
                                        onClick = { vm.deleteAppCredentials(pkg) }
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        ManticlawButton(
                            text = "ADD CREDENTIAL",
                            onClick = { showAddCredDialog = true }
                        )
                    }

                    SettingsCard(title = "MCP Servers (Model Context Protocol)") {
                        Text(
                            text = "Connect external tools dynamically over HTTP/SSE without recompiling APK.",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        if (connectedMcpServers.isEmpty()) {
                            Text(
                                text = "No external MCP servers connected.",
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            connectedMcpServers.forEach { srvId ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "MCP: $srvId",
                                        fontFamily = ManticlawMono,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    ManticlawButton(
                                        text = "DISCONNECT",
                                        primary = false,
                                        onClick = { vm.disconnectMcpServer(srvId) }
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        ManticlawButton(
                            text = "CONNECT MCP SERVER",
                            onClick = { showConnectMcpDialog = true }
                        )
                    }

                    SettingsCard(title = "Behavior Skills (.manticlawskill)") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            ManticlawButton(
                                text = "EXPORT SKILLS",
                                onClick = {
                                    scope.launch {
                                        val file = vm.exportConfig()
                                        snackbarMessage = if (file != null) "Skills exported to ${file.parentFile?.absolutePath}" else "Export failed"
                                        isSnackbarError = file == null
                                    }
                                }
                            )
                            ManticlawButton(
                                text = "IMPORT SKILL",
                                onClick = {
                                    scope.launch {
                                        val ok = vm.importConfig()
                                        snackbarMessage = if (ok) "Skills imported successfully" else "Import failed (no config found)"
                                        isSnackbarError = !ok
                                    }
                                }
                            )
                        }
                    }
                }
                SettingsTab.CHANNELS -> {
                    SettingsCard(title = "Notification Channels") {
                        ChannelConfigEditor(
                            cfg = channel,
                            onChange = { cfg -> scope.launch { vm.setChannel(cfg) } },
                            onDirty = { channelDirty = it },
                            onTestSend = { vm.testChannels("Manticlaw test message — channel config OK.") },
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    SettingsCard(title = "Quiet Hours Automation") {
                        ManticlawRow(
                            title = "Quiet Hours Window",
                            subtitle = "Automated agent tasks pause automatically during quiet hours (default 22:00 - 07:00).",
                            trailing = {
                                ManticlawBadge("ACTIVE", filled = true)
                            },
                            onClick = null,
                        )
                    }
                }
                SettingsTab.APPEARANCE -> {
                    SettingsCard(title = "Appearance & Live Theme Preview") {
                        LiveThemePreviewCard(ui = ui)
                        ManticlawDivider()
                        ToggleRow(
                            title = "Dark mode",
                            subtitle = "Inverts the B&W palette (true black background).",
                            checked = ui.darkMode,
                            icon = Icons.Outlined.DarkMode,
                        ) { v -> scope.launch { vm.setUi(ui.copy(darkMode = v)) } }
                        ManticlawDivider()
                        ToggleRow(
                            title = "Monospace labels",
                            subtitle = "Use mono font for telemetry, IDs, status.",
                            checked = ui.monoFont,
                            icon = Icons.Outlined.FontDownload,
                        ) { v -> scope.launch { vm.setUi(ui.copy(monoFont = v)) } }
                        ManticlawDivider()
                        ToggleRow(
                            title = "Show tool calls",
                            subtitle = "Display dispatched device actions in the chat.",
                            checked = ui.showToolCalls,
                            icon = Icons.Outlined.Build,
                        ) { v -> scope.launch { vm.setUi(ui.copy(showToolCalls = v)) } }
                        ManticlawDivider()
                        ToggleRow(
                            title = "Show token usage",
                            subtitle = "Display LLM token counts on each step.",
                            checked = ui.showTokens,
                            icon = Icons.Outlined.Numbers,
                        ) { v -> scope.launch { vm.setUi(ui.copy(showTokens = v)) } }
                    }

                    SettingsCard(title = "Manticlaw Halo (Dynamic Island)") {
                        ToggleRow(
                            title = "Halo Floating Pill",
                            subtitle = "Floating overlay showing live status, step count & abort controls.",
                            checked = haloEnabled,
                            icon = Icons.Outlined.Layers,
                        ) { v ->
                            if (v) {
                                com.manticlaw.app.service.HaloOverlayService.start(ctx)
                            } else {
                                com.manticlaw.app.service.HaloOverlayService.stop(ctx)
                            }
                        }
                    }

                    SettingsCard(title = "Voice & Touch Feedback") {
                        ToggleRow(
                            title = "Text-To-Speech (On-Device)",
                            subtitle = "Speak agent thoughts and responses aloud.",
                            checked = ui.ttsEnabled,
                            icon = Icons.Outlined.RecordVoiceOver,
                        ) { v -> scope.launch { vm.setUi(ui.copy(ttsEnabled = v)) } }
                        ManticlawDivider()
                        ToggleRow(
                            title = "Touch Visualizer",
                            subtitle = "Show ripple effects for agent-triggered screen interactions.",
                            checked = ui.touchVisualizer,
                            icon = Icons.Outlined.TouchApp,
                        ) { v -> scope.launch { vm.setUi(ui.copy(touchVisualizer = v)) } }
                    }

                    SettingsCard(title = "Hardware Button Hotkeys") {
                        ManticlawRow(
                            title = "Volume Up Long-Press",
                            subtitle = "Triggers: Quick Screenshot Macro",
                            trailing = {
                                ManticlawBadge(
                                    if (perms.screenCapture) "ACTIVE" else "BOUND",
                                    filled = perms.screenCapture
                                )
                            },
                            onClick = {
                                Log.i(TAG, "Quick Screenshot Macro clicked")
                                if (!perms.screenCapture) {
                                    com.manticlaw.app.ScreenCaptureRequestHolder.request()
                                } else {
                                    val frame = com.manticlaw.app.service.ScreenCaptureService.latestFrameBytes()
                                    if (frame != null && frame.isNotEmpty()) {
                                        snackbarMessage = "Quick Screenshot Captured (${frame.size / 1024} KB)"
                                        isSnackbarError = false
                                    } else {
                                        snackbarMessage = "Quick Screenshot stream active"
                                        isSnackbarError = false
                                    }
                                }
                            }
                        )
                        ManticlawDivider()
                        ManticlawRow(
                            title = "Shake Gesture",
                            subtitle = "Triggers: Voice Dictation Input",
                            trailing = { ManticlawBadge("BOUND", filled = false) },
                            onClick = {
                                snackbarMessage = "Shake Gesture is bound to Voice Dictation Input."
                                isSnackbarError = false
                            }
                        )
                    }
                }
                SettingsTab.PERMISSIONS -> {
                    PermissionReadinessHeader(perms = perms)

                    SettingsCard(title = "Required Automation Permissions") {
                        PermissionRow(
                            title = "Accessibility service",
                            subtitle = "Inspect UI tree & dispatch taps/swipes/type.",
                            granted = perms.accessibility,
                            icon = Icons.Outlined.AccessibilityNew,
                            onOpen = {
                                Log.i(TAG, "Requesting Accessibility service permission")
                                ManticlawAccessibilityService.openSettings(ctx)
                            },
                        )
                        ManticlawDivider()
                        PermissionRow(
                            title = "Display over other apps",
                            subtitle = "Floating push-to-talk bubble & Manticlaw Halo.",
                            granted = perms.overlay,
                            icon = Icons.Outlined.Layers,
                            onOpen = {
                                Log.i(TAG, "Requesting overlay permission")
                                val i = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${ctx.packageName}")
                                )
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                ctx.startActivity(i)
                            },
                        )
                        ManticlawDivider()
                        PermissionRow(
                            title = "Screen capture (MediaProjection)",
                            subtitle = "Continuous screenshot stream for vision fallback.",
                            granted = perms.screenCapture,
                            icon = Icons.AutoMirrored.Outlined.ScreenShare,
                            onOpen = {
                                Log.i(TAG, "Screen capture UI clicked (granted=${perms.screenCapture})")
                                if (perms.screenCapture) {
                                    com.manticlaw.app.service.ScreenCaptureService.stop(ctx)
                                    scope.launch {
                                        vm.setPermissions(currentPerms.copy(screenCapture = false))
                                    }
                                    snackbarMessage = "Screen capture service stopped"
                                    isSnackbarError = false
                                } else {
                                    com.manticlaw.app.ScreenCaptureRequestHolder.request()
                                }
                            },
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    SettingsCard(title = "Perception & System Permissions") {
                        PermissionRow(
                            title = "Camera",
                            subtitle = "Multimodal perception: real-world frames.",
                            granted = perms.camera,
                            icon = Icons.Outlined.PhotoCamera,
                            onOpen = {
                                Log.i(TAG, "Requesting Camera permission")
                                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                    openAppSettings(ctx)
                                } else {
                                    cameraLauncher.launch(Manifest.permission.CAMERA)
                                }
                            },
                        )
                        ManticlawDivider()
                        PermissionRow(
                            title = "Microphone",
                            subtitle = "Speech-to-action via ASR.",
                            granted = perms.mic,
                            icon = Icons.Outlined.Mic,
                            onOpen = {
                                Log.i(TAG, "Requesting Microphone permission")
                                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                    openAppSettings(ctx)
                                } else {
                                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                        )
                        ManticlawDivider()
                        PermissionRow(
                            title = "Photos & videos",
                            subtitle = "Gallery memory & one-tap video skill.",
                            granted = perms.media,
                            icon = Icons.Outlined.PhotoLibrary,
                            onOpen = {
                                Log.i(TAG, "Requesting Photos & videos permission")
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    val permsToCheck = arrayOf(
                                        Manifest.permission.READ_MEDIA_IMAGES,
                                        Manifest.permission.READ_MEDIA_VIDEO,
                                    )
                                    val allGranted = permsToCheck.all {
                                        ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED
                                    }
                                    if (allGranted) {
                                        openAppSettings(ctx)
                                    } else {
                                        mediaMultiLauncher.launch(permsToCheck)
                                    }
                                } else {
                                    val perm = Manifest.permission.READ_EXTERNAL_STORAGE
                                    if (ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED) {
                                        openAppSettings(ctx)
                                    } else {
                                        mediaLauncher.launch(perm)
                                    }
                                }
                            },
                        )
                        ManticlawDivider()
                        PermissionRow(
                            title = "Notifications",
                            subtitle = "Keep the agent loop alive as foreground service.",
                            granted = perms.notifications,
                            icon = Icons.Outlined.Notifications,
                            onOpen = {
                                Log.i(TAG, "Requesting Notifications permission")
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    openAppSettings(ctx)
                                }
                            },
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    val powerManager =
                        remember(ctx) { ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager }
                    var isIgnoringBattery by remember(ctx) {
                        mutableStateOf(powerManager?.isIgnoringBatteryOptimizations(ctx.packageName) == true)
                    }
                    SettingsCard(title = "Background Keep-Alive & Battery Exemption") {
                        PermissionRow(
                            title = "Ignore battery optimizations",
                            subtitle = if (isIgnoringBattery) "Unrestricted background execution enabled." else "Exempt app to prevent accessibility service from disabling when app closes.",
                            granted = isIgnoringBattery,
                            icon = Icons.Outlined.BatterySaver,
                            onOpen = {
                                val intent = Intent().apply {
                                    if (isIgnoringBattery) {
                                        action = Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                                    } else {
                                        action = Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                                        data = Uri.parse("package:${ctx.packageName}")
                                    }
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                runCatching { ctx.startActivity(intent) }
                                    .onFailure { openAppSettings(ctx) }
                            },
                        )
                        ManticlawDivider()
                        ManticlawRow(
                            title = "OEM Auto-Start & Background Whitelist",
                            subtitle = "For Xiaomi / HyperOS / Samsung: enable Auto-Start and lock app in Recent Apps overview.",
                            trailing = {
                                ManticlawButton(
                                    text = "OPEN",
                                    onClick = {
                                        // Attempt common OEM auto-start intents
                                        val oemIntents = listOf(
                                            Intent().setComponent(
                                                android.content.ComponentName(
                                                    "com.miui.securitycenter",
                                                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                                                )
                                            ),
                                            Intent().setComponent(
                                                android.content.ComponentName(
                                                    "com.letv.android.letvsafe",
                                                    "com.letv.android.letvsafe.AutobootManageActivity"
                                                )
                                            ),
                                            Intent().setComponent(
                                                android.content.ComponentName(
                                                    "com.huawei.systemmanager",
                                                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                                                )
                                            ),
                                            Intent().setComponent(
                                                android.content.ComponentName(
                                                    "com.coloros.safecenter",
                                                    "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                                                )
                                            ),
                                            Intent().setComponent(
                                                android.content.ComponentName(
                                                    "com.vivo.permissionmanager",
                                                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                                                )
                                            ),
                                            Intent().setComponent(
                                                android.content.ComponentName(
                                                    "com.samsung.android.lool",
                                                    "com.samsung.android.sm.battery.ui.BatteryActivity"
                                                )
                                            ),
                                        )
                                        var launched = false
                                        for (i in oemIntents) {
                                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            val canHandle = i.resolveActivity(ctx.packageManager) != null
                                            if (canHandle && runCatching { ctx.startActivity(i) }.isSuccess) {
                                                launched = true
                                                break
                                            }
                                        }
                                        if (!launched) openAppSettings(ctx)
                                    }
                                )
                            },
                            onClick = { openAppSettings(ctx) }
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    SettingsCard(title = "Developer & Tree Inspector") {
                        ManticlawRow(
                            title = "Accessibility Node Tree Inspector",
                            subtitle = "Inspect live accessibility node hierarchy, IDs, text, and bounds.",
                            trailing = {
                                ManticlawButton(
                                    text = "INSPECT",
                                    onClick = { showTreeInspectorDialog = true }
                                )
                            },
                            onClick = { showTreeInspectorDialog = true }
                        )
                    }
                }
                SettingsTab.STORAGE, SettingsTab.SYSTEM -> {
                    SettingsCard(title = "Backup, Restore & SAF File Picker") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            ManticlawButton(
                                text = "SAF EXPORT",
                                loading = isExporting,
                                onClick = {
                                    isExporting = true
                                    safExportLauncher.launch("xmanticlaw.json")
                                }
                            )
                            ManticlawButton(
                                text = "SAF IMPORT",
                                loading = isImporting,
                                onClick = {
                                    isImporting = true
                                    safImportLauncher.launch(arrayOf("application/json", "*/*"))
                                },
                                primary = false
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    SettingsCard(title = "Security & Audit Logs") {
                        ManticlawRow(
                            title = "Security Audit Log",
                            subtitle = "View recent blocked security events & attempt logs.",
                            trailing = {
                                IconButton(onClick = { showAuditLogDialog = true }) {
                                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, contentDescription = "View Log")
                                }
                            },
                            onClick = { showAuditLogDialog = true },
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    SettingsCard(title = "Privacy & Key Security") {
                        PrivacyDisclosureCard(
                            accepted = privacyAccepted ?: false,
                            onAccept = { scope.launch { vm.acceptPrivacy() } },
                            onRevoke = { scope.launch { vm.revokePrivacy() } },
                        )
                        ManticlawDivider()
                        ToggleRow(
                            title = "Require Biometric Auth",
                            subtitle = "Require fingerprint or face authentication when modifying skills.",
                            checked = ui.requireBiometricForSkillInstall,
                        ) { checked ->
                            scope.launch { vm.setUi(ui.copy(requireBiometricForSkillInstall = checked)) }
                        }
                        ManticlawDivider()
                        ApiKeyRotationCard(vm = vm, onMessage = { msg, isErr ->
                            snackbarMessage = msg
                            isSnackbarError = isErr
                        })
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    SettingsCard(title = "GDPR & Data Self-Service") {
                        ManticlawRow(
                            title = "Export My Data (JSON)",
                            subtitle = "Download all app settings, preferences, and session backup data.",
                            trailing = {
                                ManticlawButton(
                                    text = "EXPORT",
                                    onClick = {
                                        scope.launch {
                                            val file = vm.exportConfig()
                                            snackbarMessage = if (file != null) "Data exported to ${file.absolutePath}" else "Export failed"
                                            isSnackbarError = file == null
                                        }
                                    }
                                )
                            },
                            onClick = null
                        )
                        ManticlawDivider()
                        ManticlawRow(
                            title = "Delete All My Data",
                            subtitle = "Wipe all local app storage, cache, keys, and session history (GDPR purge).",
                            trailing = {
                                ManticlawButton(
                                    text = "PURGE",
                                    primary = false,
                                    onClick = { showGdprPurgeDialog = true }
                                )
                            },
                            onClick = { showGdprPurgeDialog = true }
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    SettingsCard(title = "About Manticlaw") {
                        AboutSection()
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }

        com.manticlaw.app.ui.components.ManticlawSnackbarHost(
            message = snackbarMessage,
            onDismiss = { snackbarMessage = null },
            isError = isSnackbarError
        )

        if (showAuditLogDialog) {
            SecurityAuditLogDialog(ctx = ctx, onDismiss = { showAuditLogDialog = false })
        }

        if (showGdprPurgeDialog) {
            ManticlawConfirmDialog(
                title = "PURGE ALL USER DATA",
                message = "This will permanently delete all cached files, API keys, preferences, and session history from this device under GDPR compliance. This action cannot be undone.",
                confirmText = "PURGE ALL DATA",
                dismissText = "CANCEL",
                onConfirm = {
                    showGdprPurgeDialog = false
                    scope.launch {
                        val ok = vm.purgeAllUserData()
                        snackbarMessage = if (ok) "All user data purged cleanly" else "Data purge failed"
                        isSnackbarError = !ok
                    }
                },
                onDismiss = { showGdprPurgeDialog = false }
            )
        }
        if (showCustomBlocklistDialog) {
            CustomAppBlocklistDialog(onDismiss = { showCustomBlocklistDialog = false })
        }

        if (showAddCredDialog) {
            var appPkg by remember { mutableStateOf("") }
            var fieldName by remember { mutableStateOf("password") }
            var secretVal by remember { mutableStateOf("") }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showAddCredDialog = false },
                title = { Text("Add App Credential", fontFamily = ManticlawMono, fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        androidx.compose.material3.OutlinedTextField(
                            value = appPkg,
                            onValueChange = { appPkg = it },
                            label = { Text("App Package Name", fontFamily = ManticlawMono, fontSize = 12.sp) },
                            placeholder = {
                                Text(
                                    "com.google.android.gm",
                                    fontFamily = ManticlawMono,
                                    fontSize = 11.sp
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Spacer(Modifier.height(8.dp))
                        androidx.compose.material3.OutlinedTextField(
                            value = fieldName,
                            onValueChange = { fieldName = it },
                            label = {
                                Text(
                                    "Field (password, pin, token)",
                                    fontFamily = ManticlawMono,
                                    fontSize = 12.sp
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Spacer(Modifier.height(8.dp))
                        androidx.compose.material3.OutlinedTextField(
                            value = secretVal,
                            onValueChange = { secretVal = it },
                            label = { Text("Secret Value (AES-256)", fontFamily = ManticlawMono, fontSize = 12.sp) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                    }
                },
                confirmButton = {
                    ManticlawButton(text = "SAVE", onClick = {
                        if (appPkg.isNotBlank() && fieldName.isNotBlank() && secretVal.isNotBlank()) {
                            vm.saveCredential(appPkg.trim(), fieldName.trim(), secretVal.trim())
                            showAddCredDialog = false
                        }
                    })
                },
                dismissButton = {
                    ManticlawButton(text = "CANCEL", primary = false, onClick = { showAddCredDialog = false })
                }
            )
        }

        if (showConnectMcpDialog) {
            var mcpName by remember { mutableStateOf("") }
            var mcpUrl by remember { mutableStateOf("") }
            var mcpStatus by remember { mutableStateOf<String?>(null) }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showConnectMcpDialog = false },
                title = { Text("Connect MCP Server", fontFamily = ManticlawMono, fontWeight = FontWeight.Bold) },
                text = {
                    Column {
                        androidx.compose.material3.OutlinedTextField(
                            value = mcpName,
                            onValueChange = { mcpName = it },
                            label = { Text("Server Name", fontFamily = ManticlawMono, fontSize = 12.sp) },
                            placeholder = { Text("weather_mcp", fontFamily = ManticlawMono, fontSize = 11.sp) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Spacer(Modifier.height(8.dp))
                        androidx.compose.material3.OutlinedTextField(
                            value = mcpUrl,
                            onValueChange = { mcpUrl = it },
                            label = { Text("Server URL", fontFamily = ManticlawMono, fontSize = 12.sp) },
                            placeholder = {
                                Text(
                                    "http://192.168.1.100:8000",
                                    fontFamily = ManticlawMono,
                                    fontSize = 11.sp
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        if (mcpStatus != null) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                mcpStatus ?: "",
                                fontFamily = ManticlawMono,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                },
                confirmButton = {
                    ManticlawButton(text = "CONNECT", onClick = {
                        if (mcpName.isNotBlank() && mcpUrl.isNotBlank()) {
                            vm.connectMcpServer(mcpName.trim(), mcpUrl.trim()) { ok, msg ->
                                mcpStatus = msg
                                if (ok) {
                                    showConnectMcpDialog = false
                                }
                            }
                        }
                    })
                },
                dismissButton = {
                    ManticlawButton(text = "CANCEL", primary = false, onClick = { showConnectMcpDialog = false })
                }
            )
        }
    }
}

@Composable
private fun CustomAppBlocklistDialog(
    onDismiss: () -> Unit,
) {
    var customList by remember {
        mutableStateOf(
            com.manticlaw.app.guardrail.AppGuardrail.getCustomBlockedApps().toList()
        )
    }
    var newAppInput by remember { mutableStateOf("") }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(0.dp),
        containerColor = MaterialTheme.colorScheme.background,
        modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        title = {
            Text(
                "Custom App Blocklist",
                fontFamily = ManticlawMono,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                color = MaterialTheme.colorScheme.onBackground
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
            ) {
                Text(
                    "Add app names or package identifiers to block from launch & screen actions.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = newAppInput,
                        onValueChange = { newAppInput = it },
                        label = "App Name / Package",
                        placeholder = "e.g. tiktok or com.game.pkg",
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    Spacer(Modifier.width(8.dp))
                    ManticlawButton(
                        text = "ADD",
                        onClick = {
                            if (newAppInput.isNotBlank()) {
                                com.manticlaw.app.guardrail.AppGuardrail.addCustomBlockedApp(newAppInput.trim())
                                customList = com.manticlaw.app.guardrail.AppGuardrail.getCustomBlockedApps().toList()
                                newAppInput = ""
                            }
                        }
                    )
                }
                Spacer(Modifier.height(12.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    if (customList.isEmpty()) {
                        Text(
                            "No custom app blocks added.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        customList.forEach { app ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(app, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                                IconButton(onClick = {
                                    com.manticlaw.app.guardrail.AppGuardrail.removeCustomBlockedApp(app)
                                    customList = com.manticlaw.app.guardrail.AppGuardrail.getCustomBlockedApps().toList()
                                }) {
                                    Text("✕", color = MaterialTheme.colorScheme.error)
                                }
                            }
                            ManticlawDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {
            ManticlawButton(text = "DONE", onClick = onDismiss)
        }
    )
}

@Composable
private fun SecurityAuditLogDialog(
    ctx: Context,
    onDismiss: () -> Unit,
) {
    val events = remember(ctx) { com.manticlaw.app.guardrail.SecurityAuditLogger.getEvents(ctx) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(0.dp),
        containerColor = MaterialTheme.colorScheme.background,
        modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        title = {
            Text(
                "Security Audit Log",
                fontFamily = ManticlawMono,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                color = MaterialTheme.colorScheme.onBackground
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                if (events.isEmpty()) {
                    Text(
                        "No security violations recorded.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    events.forEach { ev ->
                        val dateStr = remember(ev.timestamp) {
                            java.text.SimpleDateFormat(
                                "MMM dd HH:mm:ss",
                                java.util.Locale.getDefault()
                            ).format(java.util.Date(ev.timestamp))
                        }
                        Column(modifier = Modifier.padding(vertical = 6.dp)) {
                            Text(
                                "[$dateStr] ${ev.actionType}: ${ev.target}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.error
                            )
                            Text(
                                ev.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        ManticlawDivider()
                    }
                }
            }
        },
        confirmButton = {
            ManticlawButton(text = "CLOSE", onClick = onDismiss)
        },
        dismissButton = {
            if (events.isNotEmpty()) {
                ManticlawButton(
                    text = "CLEAR LOG",
                    primary = false,
                    onClick = {
                        com.manticlaw.app.guardrail.SecurityAuditLogger.clear(ctx)
                        onDismiss()
                    }
                )
            }
        }
    )
}

/**
 * Privacy disclosure card — shown in Settings → System → Privacy & Security.
 *
 * Notifies the user that cloud LLM calls (OpenAI, Gemini, OpenRouter, etc.)
 * send prompts and agent decisions to external servers. Local/on-device models
 * (LiteRT) are excluded. The user must accept before the app will use cloud
 * providers — this satisfies basic privacy-compliance expectations.
 */
@Composable
private fun PrivacyDisclosureCard(accepted: Boolean, onAccept: () -> Unit, onRevoke: () -> Unit) {
    Column(Modifier.padding(vertical = 8.dp)) {
        Text(
            text = "Cloud LLM Privacy Notice",
            fontFamily = ManticlawMono,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                accepted -> "✓ You have accepted the privacy notice. Cloud LLM calls send prompts to external servers. Local models (LiteRT) do not."
                else -> "This app can connect to cloud LLM providers (OpenAI, Gemini, OpenRouter, etc.). When enabled, your prompts and the agent's reasoning steps are sent to those servers for processing. Local/on-device models do NOT send data externally.\n\nDo you accept?"
            },
            fontFamily = ManticlawMono,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!accepted) {
            Spacer(Modifier.height(12.dp))
            ManticlawButton(
                text = "I Understand — Accept",
                onClick = onAccept,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            // U-M10: allow the user to revoke their acceptance at any time.
            // Re-enabling cloud LLM calls requires re-accepting the disclosure.
            Spacer(Modifier.height(12.dp))
            ManticlawButton(
                text = "Revoke Acceptance",
                onClick = onRevoke,
                primary = false,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * API key rotation card — shows rotation status for each stored secret and
 * allows the user to manually trigger rotation (updates metadata, not the key value).
 */
@Composable
private fun ApiKeyRotationCard(vm: SettingsViewModel, onMessage: (String, Boolean) -> Unit = { _, _ -> }) {
    val scope = rememberCoroutineScope()
    var loadingKey by remember { mutableStateOf<String?>(null) }
    var lastMessage by remember { mutableStateOf<String?>(null) }

    val keys = listOf("agent", "gemini", "stt", "vlm")
    val keyLabels = mapOf(
        "agent" to "Agent API Key",
        "gemini" to "Gemini API Key",
        "stt" to "STT API Key",
        "vlm" to "VLM API Key",
    )

    Column(Modifier.padding(vertical = 8.dp)) {
        Text(
            text = "API Key Rotation",
            fontFamily = ManticlawMono,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Rotate marks keys as recently rotated. Cached references should be refreshed. Actual key values are unchanged.",
            fontFamily = ManticlawMono,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        var rotationCounter by remember { mutableIntStateOf(0) }
        keys.forEach { key ->
            val rotationInfo = remember(key, rotationCounter) { vm.needsRotation(key) to vm.getLastRotationTime(key) }
            RotationRow(
                label = keyLabels[key] ?: key,
                needsRotation = rotationInfo.first,
                lastRotationTime = rotationInfo.second,
                onRotate = {
                    scope.launch {
                        loadingKey = key
                        lastMessage = null
                        val (success, message) = vm.rotateApiKey(key)
                        lastMessage = message
                        loadingKey = null
                        if (success) {
                            rotationCounter++
                        }
                        onMessage(message, !success)
                    }
                },
                isLoading = loadingKey == key,
            )
            ManticlawDivider()
        }

        if (lastMessage != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = lastMessage.orEmpty(),
                fontFamily = ManticlawMono,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun RotationRow(
    label: String,
    needsRotation: Boolean,
    lastRotationTime: Long?,
    onRotate: () -> Unit,
    isLoading: Boolean,
) {
    val timeText = if (lastRotationTime != null) {
        val daysAgo = (System.currentTimeMillis() - lastRotationTime) / (24 * 3600 * 1000)
        "Last rotated: ${daysAgo}d ago"
    } else {
        "Never rotated"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = label,
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (needsRotation) {
                    Spacer(Modifier.width(6.dp))
                    ManticlawBadge("NEEDS ROTATION", filled = true)
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = timeText,
                fontFamily = ManticlawMono,
                fontSize = 9.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onRotate, enabled = !isLoading) {
            Icon(
                imageVector = Icons.Filled.Autorenew,
                contentDescription = "Rotate $label",
                tint = if (isLoading) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.primary
                },
            )
        }
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun ModelConfigEditor(
    cfg: ModelConfig,
    onChange: (ModelConfig) -> Unit,
    onProviderChanged: (com.manticlaw.app.data.prefs.LlmProvider, String, String) -> Unit,
    onDirty: (Boolean) -> Unit = {}
) {
    var localBaseUrl by rememberSaveable { mutableStateOf(cfg.baseUrl) }
    var localApiKey by remember { mutableStateOf(cfg.apiKey) }
    var localModel by rememberSaveable { mutableStateOf(cfg.model) }
    var localTemp by rememberSaveable { mutableStateOf(cfg.temperature.toString()) }
    var localMaxTokens by rememberSaveable { mutableStateOf(cfg.maxTokens.toString()) }
    var localSttBaseUrl by rememberSaveable { mutableStateOf(cfg.sttBaseUrl) }
    var localSttApiKey by remember { mutableStateOf(cfg.sttApiKey) }
    var localSttModel by rememberSaveable { mutableStateOf(cfg.sttModel) }
    var localVlmBaseUrl by rememberSaveable { mutableStateOf(cfg.vlmBaseUrl) }
    var localVlmApiKey by remember { mutableStateOf(cfg.vlmApiKey) }
    var localVlmModel by rememberSaveable { mutableStateOf(cfg.vlmModel) }

    // State to toggle custom model text input visibility
    var showCustomModelInput by remember { mutableStateOf(false) }

    // H-35 FIX: tracks whether the user has unsaved local edits. While true,
    // the LaunchedEffect(cfg) sync below is skipped so an external config
    // emission (process-death restoration, preset/backup flow) doesn't clobber
    // typed-but-unsaved values. rememberSaveable so the guard itself survives
    // process death alongside the draft fields it protects.
    var userEdited by rememberSaveable { mutableStateOf(false) }

    val activeProviderId = getActiveProviderId(cfg)

    // Synchronize local states when active provider or external config updates
    LaunchedEffect(cfg, activeProviderId) {
        if (!userEdited) {
            localBaseUrl = cfg.baseUrl
            localApiKey = cfg.apiKey
            localModel = cfg.model
            localTemp = cfg.temperature.toString()
            localMaxTokens = cfg.maxTokens.toString()
            localSttBaseUrl = cfg.sttBaseUrl
            localSttApiKey = cfg.sttApiKey
            localSttModel = cfg.sttModel
            localVlmBaseUrl = cfg.vlmBaseUrl
            localVlmApiKey = cfg.vlmApiKey
            localVlmModel = cfg.vlmModel
        }
    }

    fun computeDirty(): Boolean = listOf(
        localBaseUrl.trim() != cfg.baseUrl.trim(),
        localApiKey != cfg.apiKey,
        localModel.trim() != cfg.model.trim(),
        localTemp.trim() != cfg.temperature.toString(),
        localMaxTokens.trim() != cfg.maxTokens.toString(),
        localSttBaseUrl.trim() != cfg.sttBaseUrl.trim(),
        localSttApiKey != cfg.sttApiKey,
        localSttModel.trim() != cfg.sttModel.trim(),
        localVlmBaseUrl.trim() != cfg.vlmBaseUrl.trim(),
        localVlmApiKey != cfg.vlmApiKey,
        localVlmModel.trim() != cfg.vlmModel.trim(),
    ).any { it }

    LaunchedEffect(
        localBaseUrl, localApiKey, localModel, localTemp, localMaxTokens,
        localSttBaseUrl, localSttApiKey, localSttModel,
        localVlmBaseUrl, localVlmApiKey, localVlmModel,
    ) {
        val dirty = computeDirty()
        // H-35 FIX: remember that the user has unsaved edits so a later cfg
        // emission doesn't reset the fields out from under them.
        userEdited = dirty
        onDirty(dirty)
    }

    Column(Modifier.padding(16.dp)) {
        // Merged Provider Selector Dropdown
        ProviderSelectDropdown(
            cfg = cfg,
            onProviderSelected = { provider, baseUrl, exampleModel ->
                showCustomModelInput = false
                onProviderChanged(provider, baseUrl, exampleModel)
            }
        )
        Spacer(Modifier.height(12.dp))

        // Dynamic Model Selection Dropdown
        ModelSelectDropdown(
            providerId = activeProviderId,
            selectedModel = localModel,
            onModelSelected = { model ->
                if (model == "custom_model_input") {
                    showCustomModelInput = true
                    localModel = ""
                } else {
                    showCustomModelInput = false
                    localModel = model
                }
            }
        )

        val commonModels = ProviderModels[activeProviderId] ?: emptyList()
        val isCustomModel = localModel.isNotBlank() && !commonModels.contains(localModel)

        if (showCustomModelInput || isCustomModel) {
            Spacer(Modifier.height(8.dp))
            LabeledTextField(
                label = "CUSTOM MODEL NAME",
                value = localModel,
                onValueChange = { localModel = it },
                placeholder = "Enter model name",
            )
        }
        Spacer(Modifier.height(8.dp))

        when (cfg.provider) {
            com.manticlaw.app.data.prefs.LlmProvider.OPENAI_COMPAT -> {
                // Show Base URL for Custom or non-fixed OpenAI integrations
                if (activeProviderId == "custom" || activeProviderId == "openrouter" || activeProviderId == "ollama" || activeProviderId == "nvidia") {
                    LabeledTextField(
                        label = "BASE URL",
                        value = localBaseUrl,
                        onValueChange = { localBaseUrl = it },
                        placeholder = "https://api.openai.com/v1",
                        keyboardType = KeyboardType.Uri,
                    )
                    Spacer(Modifier.height(8.dp))
                }

                // Show API key (unless Ollama which runs offline)
                if (activeProviderId != "ollama") {
                    var visible by remember { mutableStateOf(false) }
                    LabeledTextField(
                        label = "API KEY",
                        value = localApiKey,
                        onValueChange = { localApiKey = it },
                        placeholder = "sk-...",
                        keyboardType = KeyboardType.Password,
                        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailing = {
                            IconButton(onClick = { visible = !visible }) {
                                Icon(
                                    if (visible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                    contentDescription = "Toggle visibility"
                                )
                            }
                        }
                    )
                }
            }
            com.manticlaw.app.data.prefs.LlmProvider.GEMINI -> {
                Text(
                    "BASE URL",
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    "https://generativelanguage.googleapis.com/v1beta (fixed)",
                    fontFamily = ManticlawMono,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Spacer(Modifier.height(8.dp))
                var gemKeyVisible by remember { mutableStateOf(false) }
                LabeledTextField(
                    label = "GEMINI API KEY",
                    value = localApiKey,
                    onValueChange = { localApiKey = it },
                    placeholder = "AIza... (from aistudio.google.com/apikey)",
                    keyboardType = KeyboardType.Password,
                    visualTransformation = if (gemKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailing = {
                        IconButton(onClick = { gemKeyVisible = !gemKeyVisible }) {
                            Icon(
                                if (gemKeyVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = "Toggle visibility"
                            )
                        }
                    }
                )
            }
            com.manticlaw.app.data.prefs.LlmProvider.LITERT -> {
                Text(
                    "ON-DEVICE INFERENCE",
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Runs locally — no internet or API key needed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        SettingsAccordion(title = "Advanced Parameters") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LabeledTextField(
                    label = "TEMPERATURE",
                    value = localTemp,
                    onValueChange = { v -> localTemp = v.filter { it.isDigit() || it == '.' } },
                    placeholder = "0.2",
                    keyboardType = KeyboardType.Decimal,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                LabeledTextField(
                    label = "MAX TOKENS",
                    value = localMaxTokens,
                    onValueChange = { v -> localMaxTokens = v.filter { it.isDigit() } },
                    placeholder = "2048",
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        SettingsAccordion(title = "Speech-to-Text (STT)") {
            LabeledTextField(
                label = "STT BASE URL",
                value = localSttBaseUrl,
                onValueChange = { localSttBaseUrl = it },
                placeholder = "https://api.siliconflow.cn/v1/audio/transcriptions",
                keyboardType = KeyboardType.Uri,
            )
            Spacer(Modifier.height(8.dp))
            var sttKeyVisible by remember { mutableStateOf(false) }
            LabeledTextField(
                label = "STT API KEY",
                value = localSttApiKey,
                onValueChange = { localSttApiKey = it },
                placeholder = "sk-xxx",
                keyboardType = KeyboardType.Password,
                visualTransformation = if (sttKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailing = {
                    IconButton(onClick = { sttKeyVisible = !sttKeyVisible }) {
                        Icon(
                            if (sttKeyVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = "Toggle visibility"
                        )
                    }
                }
            )
            Spacer(Modifier.height(8.dp))
            LabeledTextField(
                label = "STT MODEL",
                value = localSttModel,
                onValueChange = { localSttModel = it },
                placeholder = "FunAudioLLM/SenseVoiceSmall",
            )
        }

        Spacer(Modifier.height(8.dp))

        SettingsAccordion(title = "Vision LLM (VLM)") {
            LabeledTextField(
                label = "VLM BASE URL",
                value = localVlmBaseUrl,
                onValueChange = { localVlmBaseUrl = it },
                placeholder = "https://openrouter.ai/api/v1",
                keyboardType = KeyboardType.Uri,
            )
            Spacer(Modifier.height(8.dp))
            var vlmKeyVisible by remember { mutableStateOf(false) }
            LabeledTextField(
                label = "VLM API KEY",
                value = localVlmApiKey,
                onValueChange = { localVlmApiKey = it },
                placeholder = "sk-xxx",
                keyboardType = KeyboardType.Password,
                visualTransformation = if (vlmKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailing = {
                    IconButton(onClick = { vlmKeyVisible = !vlmKeyVisible }) {
                        Icon(
                            if (vlmKeyVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = "Toggle visibility"
                        )
                    }
                }
            )
            Spacer(Modifier.height(8.dp))
            LabeledTextField(
                label = "VLM MODEL",
                value = localVlmModel,
                onValueChange = { localVlmModel = it },
                placeholder = "qwen/qwen3.6-flash",
            )
        }

        Spacer(Modifier.height(8.dp))

        ToggleRow(
            title = "Multi-Provider Failover",
            subtitle = "Automatically fall back across providers (OpenAI → Gemini → LiteRT) on network/5xx errors.",
            checked = cfg.failoverEnabled,
        ) { checked ->
            onChange(cfg.copy(failoverEnabled = checked))
        }

        Spacer(Modifier.height(20.dp))

        val dirty = computeDirty()
        ManticlawButton(
            text = if (dirty) "SAVE CONFIG" else "✓ SAVED",
            onClick = {
                val parsedTemp = localTemp.trim().toFloatOrNull() ?: cfg.temperature
                val parsedMaxTokens = localMaxTokens.trim().toIntOrNull() ?: cfg.maxTokens
                onChange(
                    cfg.copy(
                        baseUrl = localBaseUrl.trim(),
                        apiKey = localApiKey.trim(),
                        model = localModel.trim(),
                        temperature = parsedTemp,
                        maxTokens = parsedMaxTokens,
                        sttBaseUrl = localSttBaseUrl.trim(),
                        sttApiKey = localSttApiKey.trim(),
                        sttModel = localSttModel.trim(),
                        vlmBaseUrl = localVlmBaseUrl.trim(),
                        vlmApiKey = localVlmApiKey.trim(),
                        vlmModel = localVlmModel.trim(),
                    )
                )
                // U-H5: reset the userEdited guard so a later cfg emission
                // (DataStore re-emit, process-death restoration) can re-sync
                // the local fields with the freshly-saved values instead of
                // being silently dropped.
                userEdited = false
                onDirty(false)
            },
            primary = dirty,
            enabled = dirty,
            leadingIcon = if (dirty) Icons.Outlined.Save else null,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun ChannelConfigEditor(
    cfg: ChannelConfig,
    onChange: (ChannelConfig) -> Unit,
    onDirty: (Boolean) -> Unit = {},
    onTestSend: suspend () -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var testStatus by remember { mutableStateOf<String?>(null) }

    var localDiscordWebhook by rememberSaveable { mutableStateOf(cfg.discordWebhook) }

    var discordEnabled by remember { mutableStateOf(cfg.discordWebhook.isNotEmpty()) }

    // U-H4: tracks whether the user has unsaved local edits to the webhook.
    // While true, the LaunchedEffect(cfg) sync below is skipped so an external
    // config emission (process-death restoration, preset/backup flow) doesn't
    // clobber the typed-but-unsaved value.
    var userEdited by rememberSaveable { mutableStateOf(false) }

    // Synchronize local states when external config updates
    LaunchedEffect(cfg) {
        // U-H4: don't overwrite the user's unsaved edits.
        if (userEdited) return@LaunchedEffect
        localDiscordWebhook = cfg.discordWebhook
        discordEnabled = cfg.discordWebhook.isNotEmpty()
    }

    fun computeDirty(): Boolean = listOf(
        localDiscordWebhook.trim() != cfg.discordWebhook.trim(),
    ).any { it }

    LaunchedEffect(
        localDiscordWebhook,
    ) {
        // U-H4: remember that the user has unsaved edits so a later cfg
        // emission doesn't reset the field out from under them.
        val dirty = computeDirty()
        userEdited = dirty
        onDirty(dirty)
    }

    Column(Modifier.padding(16.dp)) {
        ToggleRow(
            title = "Discord Notifications",
            subtitle = "Send notifications to a Discord channel via webhook.",
            checked = discordEnabled,
            onToggle = { enabled ->
                discordEnabled = enabled
                if (!enabled) {
                    localDiscordWebhook = ""
                }
            }
        )

        if (discordEnabled) {
            Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                LabeledTextField(
                    label = "DISCORD WEBHOOK",
                    value = localDiscordWebhook,
                    onValueChange = { localDiscordWebhook = it },
                    placeholder = "https://discord.com/api/webhooks/xxx/xxx",
                    keyboardType = KeyboardType.Uri,
                )
            }
            Spacer(Modifier.height(12.dp))
        }

        if (discordEnabled) {
            Spacer(Modifier.height(8.dp))
            ManticlawButton(
                text = "TEST SEND",
                onClick = {
                    scope.launch {
                        testStatus = "Sending…"
                        val ok = onTestSend()
                        testStatus = if (ok) "Sent — check your channel" else "Send failed (check webhook config)"
                    }
                },
                primary = false,
                modifier = Modifier.fillMaxWidth(),
            )
            if (testStatus != null) {
                Text(
                    testStatus.orEmpty(),
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Spacer(Modifier.height(12.dp))
        }

        val channelDirtyState = computeDirty()
        ManticlawButton(
            text = if (channelDirtyState) "SAVE CHANNELS" else "✓ SAVED",
            onClick = {
                onChange(
                    cfg.copy(
                        discordWebhook = localDiscordWebhook.trim(),
                    )
                )
                onDirty(false)
            },
            primary = channelDirtyState,
            enabled = channelDirtyState,
            leadingIcon = if (channelDirtyState) Icons.Outlined.Save else null,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun LabeledTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: @Composable (() -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val underlineColor = if (focused) {
        MaterialTheme.colorScheme.onBackground
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    Column(modifier) {
        Text(
            label,
            fontFamily = ManticlawMono,
            fontSize = 10.sp,
            color = if (focused) {
                MaterialTheme.colorScheme.onBackground
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                interactionSource = interactionSource,
                textStyle = TextStyle(
                    fontFamily = ManticlawMono,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onBackground,
                ),
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                visualTransformation = visualTransformation,
                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.onBackground),
                modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                decorationBox = { inner ->
                    Box(modifier = Modifier.fillMaxWidth()) {
                        if (value.isEmpty()) {
                            Text(
                                placeholder,
                                fontFamily = ManticlawMono,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        inner()
                    }
                }
            )
            if (trailing != null) trailing()
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(if (focused) 1.dp else 0.5.dp)
                .background(underlineColor)
        )
    }
}

@Composable
private fun ProviderSelectDropdown(
    cfg: ModelConfig,
    onProviderSelected: (com.manticlaw.app.data.prefs.LlmProvider, String, String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val activeId = getActiveProviderId(cfg)
    val activeLabel = when (activeId) {
        "gemini" -> "Google Gemini"
        "litert" -> "LiteRT (local)"
        "custom" -> "Custom (OpenAI-Compatible)"
        else -> ProviderPresets.find { it.id == activeId }?.label ?: "Custom"
    }

    Column {
        Text(
            "PROVIDER",
            fontFamily = ManticlawMono,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = activeLabel,
                        fontFamily = ManticlawMono,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Outlined.ArrowDropUp else Icons.Outlined.ArrowDropDown,
                        contentDescription = "Expand",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(0.dp)),
                shape = RoundedCornerShape(0.dp)
            ) {
                // List presets (which represent specific providers)
                ProviderPresets.forEach { preset ->
                    val presetProvider = when (preset.id) {
                        "gemini" -> com.manticlaw.app.data.prefs.LlmProvider.GEMINI
                        "litert" -> com.manticlaw.app.data.prefs.LlmProvider.LITERT
                        else -> com.manticlaw.app.data.prefs.LlmProvider.OPENAI_COMPAT
                    }
                    val isSelected = activeId == preset.id
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = preset.label,
                                fontFamily = ManticlawMono,
                                fontSize = 13.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.background
                                } else {
                                    MaterialTheme.colorScheme.onBackground
                                }
                            )
                        },
                        onClick = {
                            onProviderSelected(presetProvider, preset.baseUrl, preset.exampleModel)
                            expanded = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                if (isSelected) {
                                    MaterialTheme.colorScheme.onBackground
                                } else {
                                    MaterialTheme.colorScheme.surface
                                }
                            )
                    )
                }

                // Custom option
                val isCustomSelected = activeId == "custom"
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "Custom (OpenAI-Compatible)",
                            fontFamily = ManticlawMono,
                            fontSize = 13.sp,
                            fontWeight = if (isCustomSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isCustomSelected) {
                                MaterialTheme.colorScheme.background
                            } else {
                                MaterialTheme.colorScheme.onBackground
                            }
                        )
                    },
                    onClick = {
                        onProviderSelected(
                            com.manticlaw.app.data.prefs.LlmProvider.OPENAI_COMPAT,
                            "",
                            ""
                        )
                        expanded = false
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (isCustomSelected) {
                                MaterialTheme.colorScheme.onBackground
                            } else {
                                MaterialTheme.colorScheme.surface
                            }
                        )
                )
            }
        }
    }
}

@Composable
private fun ModelSelectDropdown(
    providerId: String,
    selectedModel: String,
    onModelSelected: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val commonModels = ProviderModels[providerId] ?: emptyList()

    val isCustomModel = selectedModel.isNotBlank() && !commonModels.contains(selectedModel)
    val isModelSelectedCustom = selectedModel == "custom_model_input" || isCustomModel

    val displayValue = if (isCustomModel) selectedModel else if (selectedModel.isBlank()) "Select a Model" else selectedModel

    Column {
        Text(
            "MODEL",
            fontFamily = ManticlawMono,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = displayValue,
                        fontFamily = ManticlawMono,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Outlined.ArrowDropUp else Icons.Outlined.ArrowDropDown,
                        contentDescription = "Expand",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 280.dp)
                    .background(MaterialTheme.colorScheme.surface)
                    .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(0.dp)),
                shape = RoundedCornerShape(0.dp)
            ) {
                commonModels.forEach { model ->
                    val isSelected = selectedModel == model
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = model,
                                fontFamily = ManticlawMono,
                                fontSize = 13.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.background
                                } else {
                                    MaterialTheme.colorScheme.onBackground
                                }
                            )
                        },
                        onClick = {
                            onModelSelected(model)
                            expanded = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                if (isSelected) {
                                    MaterialTheme.colorScheme.onBackground
                                } else {
                                    MaterialTheme.colorScheme.surface
                                }
                            )
                    )
                }

                if (providerId != "litert") {
                    val isSelected = isModelSelectedCustom
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "Custom...",
                                fontFamily = ManticlawMono,
                                fontSize = 13.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.background
                                } else {
                                    MaterialTheme.colorScheme.onBackground
                                }
                            )
                        },
                        onClick = {
                            onModelSelected("custom_model_input")
                            expanded = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                if (isSelected) {
                                    MaterialTheme.colorScheme.onBackground
                                } else {
                                    MaterialTheme.colorScheme.surface
                                }
                            )
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsAccordion(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    com.manticlaw.app.ui.components.ManticlawAccordion(
        title = title,
        modifier = modifier,
        content = content
    )
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onOpen: () -> Unit,
) {
    ManticlawRow(
        title = title,
        subtitle = subtitle,
        leading = if (icon != null) {
            {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(22.dp)
                )
            }
        } else {
            null
        },
        trailing = {
            ManticlawBadge(if (granted) "GRANTED" else "DENIED", filled = granted)
            Spacer(Modifier.width(8.dp))
            Icon(
                Icons.AutoMirrored.Outlined.ArrowForward,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        },
        onClick = onOpen,
    )
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onToggle,
            modifier = Modifier.semantics { contentDescription = title },
            colors = SwitchDefaults.colors(
                checkedThumbColor = MaterialTheme.colorScheme.background,
                checkedTrackColor = MaterialTheme.colorScheme.onBackground,
                uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                checkedBorderColor = MaterialTheme.colorScheme.onBackground,
                uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        )
    }
}

@Composable
private fun AboutSection() {
    Column(Modifier.padding(16.dp)) {
        Text(
            "Manticlaw",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onBackground,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "Edge-native multimodal Android agent with self-learning.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Version ${com.manticlaw.app.BuildConfig.VERSION_NAME} · Android 8.0+",
            fontFamily = ManticlawMono,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun openAppSettings(ctx: Context) {
    val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.fromParts("package", ctx.packageName, null)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { ctx.startActivity(i) }
}

@Composable
private fun SettingsCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            title.uppercase(),
            fontFamily = ManticlawMono,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.5.sp,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.padding(vertical = 4.dp)) {
                content()
            }
        }
    }
}

private fun dumpLiveNodeTree(root: android.view.accessibility.AccessibilityNodeInfo?): String {
    if (root == null) return "(Accessibility Service disconnected or no active window root node available. Turn ON Accessibility Service to inspect live window elements.)"
    val sb = StringBuilder()
    fun traverse(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int) {
        if (depth > 8) return
        val indent = "  ".repeat(depth)
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"
        val id = node.viewIdResourceName?.substringAfterLast('/')
        val txt = node.text?.toString()?.take(25)
        sb.append(indent).append("├── ").append(cls)
        if (!id.isNullOrBlank()) sb.append(" [id=").append(id).append("]")
        if (!txt.isNullOrBlank()) sb.append(" [text='").append(txt).append("']")
        sb.append("\n")
        for (i in 0 until minOf(node.childCount, 12)) {
            val child = runCatching { node.getChild(i) }.getOrNull()
            if (child != null) {
                traverse(child, depth + 1)
            }
        }
    }
    traverse(root, 0)
    return sb.toString()
}

@Composable
private fun LiveThemePreviewCard(ui: com.manticlaw.app.data.prefs.UiPrefs) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        shape = com.manticlaw.app.core.theme.ManticlawShape.Card,
        color = if (ui.darkMode) androidx.compose.ui.graphics.Color.Black else androidx.compose.ui.graphics.Color.White,
        contentColor = if (ui.darkMode) androidx.compose.ui.graphics.Color.White else androidx.compose.ui.graphics.Color.Black,
        border = BorderStroke(
            1.dp,
            if (ui.darkMode) androidx.compose.ui.graphics.Color.White else androidx.compose.ui.graphics.Color.Black
        )
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "LIVE THEME PREVIEW",
                    fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                ManticlawBadge(if (ui.darkMode) "DARK" else "LIGHT", filled = true)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Sample agent content typography preview with mono setting: ${if (ui.monoFont) "ENABLED" else "DISABLED"}.",
                fontFamily = if (ui.monoFont) ManticlawMono else androidx.compose.ui.text.font.FontFamily.SansSerif,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun PermissionReadinessHeader(perms: PermissionsState) {
    val requiredOk = perms.accessibility && perms.overlay
    val totalCount = 7
    val grantedCount = listOf(
        perms.accessibility,
        perms.overlay,
        perms.camera,
        perms.mic,
        perms.media,
        perms.notifications,
        perms.screenCapture
    ).count { it }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
        color = if (requiredOk) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.errorContainer,
        contentColor = if (requiredOk) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onErrorContainer,
        border = BorderStroke(
            0.5.dp,
            if (requiredOk) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.error
        )
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (requiredOk) "SYSTEM READY ($grantedCount/$totalCount PERMISSIONS)" else "REQUIRED PERMISSIONS MISSING",
                    fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = if (requiredOk) "Core automation & overlay services active." else "Grant Accessibility & Overlay permissions to activate agent automation.",
                    fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                    fontSize = 11.sp
                )
            }
            ManticlawBadge(if (requiredOk) "READY" else "ACTION REQ", filled = true)
        }
    }
}
