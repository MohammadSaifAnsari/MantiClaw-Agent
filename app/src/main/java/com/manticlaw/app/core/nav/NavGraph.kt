package com.manticlaw.app.core.nav

import android.util.Log
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.core.theme.Motion
import com.manticlaw.app.service.ManticlawAccessibilityService
import com.manticlaw.app.ui.chat.ChatScreen
import com.manticlaw.app.ui.chat.ChatViewModel
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.memory.MemoryScreen
import com.manticlaw.app.ui.schedule.ScheduleScreen
import com.manticlaw.app.ui.sessions.SessionsScreen
import com.manticlaw.app.ui.settings.SettingsScreen
import com.manticlaw.app.ui.settings.SettingsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed class TopRoute(val route: String, val label: String, val icon: ImageVector, val iconSelected: ImageVector) {
    data object Chat : TopRoute(Routes.CHAT_ROUTE, "Chat", Icons.Outlined.AutoAwesome, Icons.Filled.AutoAwesome)
    data object Sessions : TopRoute(Routes.SESSIONS_ROUTE, "Sessions", Icons.Outlined.Hub, Icons.Filled.Hub)
    data object Memory : TopRoute(Routes.MEMORY_ROUTE, "Memory", Icons.Outlined.Bookmark, Icons.Filled.Bookmark)
    data object Schedule : TopRoute(Routes.SCHEDULE_ROUTE, "Schedule", Icons.Outlined.Schedule, Icons.Filled.Schedule)
    data object Skills : TopRoute(Routes.SKILLS_ROUTE, "Skills", Icons.Outlined.Extension, Icons.Filled.Extension)
    data object AppCards : TopRoute(
        Routes.APP_CARDS_ROUTE,
        "App Cards",
        Icons.Outlined.Layers,
        Icons.Filled.Layers
    )
    data object Triggers : TopRoute(
        Routes.TRIGGERS_ROUTE,
        "Triggers",
        Icons.Outlined.PlayArrow,
        Icons.Filled.PlayArrow
    )
    data object Diagnostics : TopRoute(
        Routes.DIAGNOSTICS_ROUTE,
        "Diagnostics",
        Icons.Outlined.Analytics,
        Icons.Filled.Analytics
    )
    data object Settings : TopRoute(Routes.SETTINGS_ROUTE, "Settings", Icons.Outlined.Settings, Icons.Filled.Settings)
}

private val TopRoutes = listOf(
    TopRoute.Chat,
    TopRoute.Sessions,
    TopRoute.Memory,
    TopRoute.Skills,
    TopRoute.AppCards,
    TopRoute.Triggers,
    TopRoute.Schedule,
    TopRoute.Diagnostics,
    TopRoute.Settings,
)

private const val TAG = "ManticlawNav"

@Composable
fun ManticlawApp(deepLinkHandler: com.manticlaw.app.deeplink.DeepLinkHandler? = null) {
    val nav = rememberNavController()
    val stack by nav.currentBackStackEntryAsState()
    val current = (stack?.destination?.route ?: Routes.CHAT_ROUTE).substringBefore('?')
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val settingsVm: SettingsViewModel = hiltViewModel()
    val chatVm: ChatViewModel = hiltViewModel()

    val modelConfig by settingsVm.modelConfig.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var isA11yConnected by remember { mutableStateOf(false) }
    // ManticlawAccessibilityService.isEnabled is a cross-process Settings.Secure
    // read — never on the composition (main) thread. Initial read + every
    // ON_RESUME refresh run on IO and update state.
    LaunchedEffect(ctx) {
        isA11yConnected = withContext(Dispatchers.IO) { ManticlawAccessibilityService.isEnabled(ctx) }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                scope.launch(Dispatchers.IO) {
                    isA11yConnected = ManticlawAccessibilityService.isEnabled(ctx)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val pendingDeepLinkSessionId by (
        deepLinkHandler?.pendingSessionId?.collectAsStateWithLifecycle() ?: remember {
            mutableStateOf(null)
        }
        )
    LaunchedEffect(pendingDeepLinkSessionId) {
        val targetId = pendingDeepLinkSessionId ?: return@LaunchedEffect
        chatVm.open(targetId)
        nav.navigate("${Routes.CHAT_ROUTE}?sessionId=$targetId") {
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
        }
        deepLinkHandler?.consumePendingSessionId()
    }

    val pendingSharedText by (
        deepLinkHandler?.pendingSharedText?.collectAsStateWithLifecycle() ?: remember {
            mutableStateOf(null)
        }
        )
    // SHARE-INTAKE CONFIRMATION GUARD (S-M4): the activity is exported and
    // accepts ACTION_SEND from ANY app, so a foreign app can launch us with
    // EXTRA_TEXT. Previously the shared text auto-created a session and the
    // agent executed it with zero user interaction (agent runs have device
    // access via the accessibility service). Now the text only pre-fills a
    // confirmation dialog — the agent runs only after the user taps "Run".
    var pendingSharedConfirm by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingSharedText) {
        val sharedText = pendingSharedText ?: return@LaunchedEffect
        // Consume the StateFlow immediately so a dismiss (or the dialog being
        // closed by navigation) can never re-trigger this effect.
        deepLinkHandler?.consumePendingSharedText()
        pendingSharedConfirm = sharedText
    }
    pendingSharedConfirm?.let { sharedText ->
        AlertDialog(
            onDismissRequest = { pendingSharedConfirm = null },
            icon = { Icon(Icons.Outlined.AutoAwesome, contentDescription = null) },
            title = { Text("Run agent on shared text?") },
            text = {
                Text(
                    text = sharedText.take(240),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingSharedConfirm = null
                        val id = chatVm.newSession()
                        chatVm.open(id)
                        chatVm.send(sharedText)
                        nav.navigate("${Routes.CHAT_ROUTE}?sessionId=$id") {
                            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                            launchSingleTop = true
                        }
                    }
                ) { Text("Run agent") }
            },
            dismissButton = {
                TextButton(onClick = { pendingSharedConfirm = null }) { Text("Discard") }
            }
        )
    }

    // BackHandler: if side drawer is open, close it. If on non-Chat tab, navigate back to Chat. If on Chat root, double-back to exit.
    var lastBackPressTime by remember { mutableStateOf(0L) }
    androidx.activity.compose.BackHandler(enabled = true) {
        if (drawerState.isOpen) {
            scope.launch { drawerState.close() }
        } else if (nav.previousBackStackEntry != null) {
            nav.popBackStack()
        } else if (current != Routes.CHAT_ROUTE) {
            Log.i(TAG, "Back pressed: navigating back from $current to ${Routes.CHAT_ROUTE}")
            nav.navigate(Routes.CHAT_ROUTE) {
                popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        } else {
            val now = System.currentTimeMillis()
            if (now - lastBackPressTime < 2000L) {
                (ctx as? android.app.Activity)?.finish()
            } else {
                lastBackPressTime = now
                Toast.makeText(ctx, "Press back again to exit", Toast.LENGTH_SHORT).show()
            }
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ManticlawSideDrawerContent(
                current = current,
                modelProvider = modelConfig.provider.name,
                modelName = modelConfig.model,
                isA11yConnected = isA11yConnected,
                onNewChat = {
                    scope.launch { drawerState.close() }
                    val newId = chatVm.newSession()
                    nav.navigate("${Routes.CHAT_ROUTE}?sessionId=$newId") {
                        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                onSelect = { route ->
                    scope.launch { drawerState.close() }
                    Log.i(TAG, "Navigating from $current to $route via side drawer")
                    nav.navigate(route) {
                        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                }
            )
        }
    ) {
        Scaffold(
            contentWindowInsets = WindowInsets.systemBars,
        ) { padding ->
            NavHost(
                navController = nav,
                startDestination = Routes.CHAT_ROUTE,
                modifier = Modifier.padding(padding)
            ) {
                composable(
                    route = "${Routes.CHAT_ROUTE}?sessionId={sessionId}",
                    arguments = listOf(
                        androidx.navigation.navArgument("sessionId") {
                            type = androidx.navigation.NavType.StringType
                            nullable = true
                            defaultValue = null
                        }
                    )
                ) { backStackEntry ->
                    val sessionId = backStackEntry.arguments?.getString("sessionId")
                    FadeInScreen {
                        ChatScreen(
                            sessionId = sessionId,
                            onOpenDrawer = { scope.launch { drawerState.open() } },
                            onNavigateToSettings = { tab ->
                                nav.navigate(if (tab != null) "settings?tab=$tab" else Routes.SETTINGS_ROUTE)
                            },
                            viewModel = chatVm,
                        )
                    }
                }
                composable(Routes.SESSIONS_ROUTE) {
                    FadeInScreen {
                        SessionsScreen(
                            onSelectSession = { id ->
                                nav.navigate("${Routes.CHAT_ROUTE}?sessionId=$id") {
                                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            onOpenDrawer = { scope.launch { drawerState.open() } }
                        )
                    }
                }
                composable(Routes.MEMORY_ROUTE) {
                    FadeInScreen {
                        MemoryScreen(onOpenDrawer = { scope.launch { drawerState.open() } })
                    }
                }
                composable(Routes.SCHEDULE_ROUTE) {
                    FadeInScreen {
                        ScheduleScreen(onOpenDrawer = { scope.launch { drawerState.open() } })
                    }
                }
                composable(
                    route = "settings?tab={tab}",
                    arguments = listOf(
                        androidx.navigation.navArgument("tab") {
                            type = androidx.navigation.NavType.StringType
                            nullable = true
                            defaultValue = null
                        }
                    )
                ) { backStackEntry ->
                    val tabStr = backStackEntry.arguments?.getString("tab")
                    val initialTab = tabStr?.let { name ->
                        runCatching { com.manticlaw.app.ui.settings.SettingsTab.valueOf(name) }.getOrNull()
                    }
                    FadeInScreen {
                        SettingsScreen(
                            onOpenDrawer = { scope.launch { drawerState.open() } },
                            initialTab = initialTab
                        )
                    }
                }
                composable(Routes.SKILLS_ROUTE) {
                    FadeInScreen {
                        com.manticlaw.app.ui.skills.SkillsScreen(onOpenDrawer = { scope.launch { drawerState.open() } })
                    }
                }
                composable(Routes.APP_CARDS_ROUTE) {
                    FadeInScreen {
                        com.manticlaw.app.ui.skills.AppCardsScreen(
                            onOpenDrawer = { scope.launch { drawerState.open() } }
                        )
                    }
                }
                composable(Routes.TRIGGERS_ROUTE) {
                    FadeInScreen {
                        com.manticlaw.app.ui.triggers.ProactiveTriggersScreen(
                            onOpenDrawer = { scope.launch { drawerState.open() } }
                        )
                    }
                }
                composable(Routes.DIAGNOSTICS_ROUTE) {
                    FadeInScreen {
                        com.manticlaw.app.ui.diagnostics.DiagnosticsScreen(
                            onOpenDrawer = { scope.launch { drawerState.open() } }
                        )
                    }
                }
            }
        }
    }
}

/** Wraps each destination with a subtle fade-in for smooth tab transitions. */
@Composable
private fun FadeInScreen(content: @Composable () -> Unit) {
    var visible by remember { mutableStateOf(true) }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(Motion.DurationMedium, easing = Motion.StandardEasing)),
        modifier = Modifier.fillMaxSize(),
    ) { content() }
}

@Composable
private fun ManticlawSideDrawerContent(
    current: String,
    modelProvider: String,
    modelName: String,
    isA11yConnected: Boolean,
    onNewChat: () -> Unit,
    onSelect: (String) -> Unit,
) {
    ModalDrawerSheet(
        drawerContainerColor = MaterialTheme.colorScheme.background,
        drawerContentColor = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.width(310.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .verticalScroll(rememberScrollState())
        ) {
            // Header Branding
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
            ) {
                com.manticlaw.app.ui.components.ManticlawLogo(size = 28.dp)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(
                        "Manticlaw",
                        fontFamily = ManticlawMono,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        "Autonomous Agent Engine",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            // Primary Quick Action Button "+ NEW CHAT"
            ManticlawButton(
                text = "+ NEW CHAT",
                onClick = onNewChat,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(14.dp))

            // Active AI Model Status Card (Tapping navigates to Settings)
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(Routes.SETTINGS_ROUTE) }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "ACTIVE AI MODEL",
                            fontFamily = ManticlawMono,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "$modelProvider · $modelName",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.ChevronRight,
                        contentDescription = "Edit AI Model",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            ManticlawDivider()
            Spacer(Modifier.height(14.dp))

            // Navigation Items
            TopRoutes.forEach { r ->
                val selected = current == r.route
                NavigationDrawerItem(
                    label = {
                        Text(
                            text = r.label,
                            fontFamily = ManticlawMono,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            fontSize = 14.sp
                        )
                    },
                    icon = {
                        Icon(
                            imageVector = if (selected) r.iconSelected else r.icon,
                            contentDescription = null
                        )
                    },
                    selected = selected,
                    onClick = { onSelect(r.route) },
                    colors = NavigationDrawerItemDefaults.colors(
                        selectedContainerColor = MaterialTheme.colorScheme.onBackground,
                        selectedIconColor = MaterialTheme.colorScheme.background,
                        selectedTextColor = MaterialTheme.colorScheme.background,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    modifier = Modifier.padding(vertical = 3.dp)
                )
            }

            Spacer(Modifier.height(16.dp))
            ManticlawDivider()
            Spacer(Modifier.height(14.dp))

            // System & Security Status Section
            Column(modifier = Modifier.padding(horizontal = 8.dp)) {
                val ctx = androidx.compose.ui.platform.LocalContext.current
                var isOverlayOn by remember { mutableStateOf(android.provider.Settings.canDrawOverlays(ctx)) }
                androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
                    isOverlayOn = android.provider.Settings.canDrawOverlays(ctx)
                    onPauseOrDispose { }
                }
                if (!isA11yConnected || !isOverlayOn) {
                    com.manticlaw.app.ui.components.ManticlawPermissionBanner(
                        missingText = if (!isA11yConnected && !isOverlayOn) "A11Y & OVERLAY OFF" else if (!isA11yConnected) "A11Y OFF" else "OVERLAY OFF",
                        onFixClick = { onSelect("settings?tab=PERMISSIONS") },
                        onDismiss = {}
                    )
                    Spacer(Modifier.height(8.dp))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "ACCESSIBILITY",
                        fontFamily = ManticlawMono,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ManticlawBadge(
                        text = if (isA11yConnected) "CONNECTED" else "OFF",
                        filled = isA11yConnected
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "SECURITY GUARDRAIL",
                        fontFamily = ManticlawMono,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ManticlawBadge("PROTECTED", filled = true)
                }
            }

            Spacer(Modifier.height(20.dp))
            ManticlawDivider()
            Spacer(Modifier.height(14.dp))

            // Footer
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "v${com.manticlaw.app.BuildConfig.VERSION_NAME} · edge-native",
                    fontFamily = ManticlawMono,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
