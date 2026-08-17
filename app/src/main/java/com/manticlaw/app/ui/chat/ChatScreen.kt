package com.manticlaw.app.ui.chat

import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.ArrowDropUp
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.GroupWork
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.manticlaw.app.agent.MessageContentParser
import com.manticlaw.app.agent.ParsedMessageContent
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.data.model.ChatMessage
import com.manticlaw.app.data.model.SessionStatus
import com.manticlaw.app.data.prefs.UiPrefs
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawEmptyHero
import com.manticlaw.app.ui.components.ManticlawTopBar
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "ChatScreen"

@OptIn(kotlinx.coroutines.FlowPreview::class)
@Composable
fun ChatScreen(
    sessionId: String? = null,
    onOpenDrawer: (() -> Unit)? = null,
    onNavigateToSettings: ((String?) -> Unit)? = null,
    viewModel: ChatViewModel = hiltViewModel(),
) {
    val vm: ChatViewModel = viewModel
    val scope = rememberCoroutineScope()
    val session by vm.activeSession.collectAsStateWithLifecycle()
    val ui by vm.uiPrefs.collectAsStateWithLifecycle()
    val modelConfig by vm.modelConfig.collectAsStateWithLifecycle()
    val messages by vm.uiMessages.collectAsStateWithLifecycle()
    val isRecording by vm.isRecording.collectAsStateWithLifecycle()
    val transcribedText by vm.transcribedText.collectAsStateWithLifecycle()
    val isOnline by vm.isOnline.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    var snackbarMessage by remember { mutableStateOf<String?>(null) }
    var isSnackbarError by remember { mutableStateOf(false) }
    val showSwarmDialog = remember { mutableStateOf(false) }

    LaunchedEffect(sessionId) {
        Log.d(TAG, "ChatScreen composed/launched with sessionId: $sessionId")
        // U-C5 FIX: only (re)open the session if it's not already active.
        // Previously, re-entering the screen (e.g. bottom-nav tap on the
        // already-displayed Chat tab, or any recomposition that re-keyed
        // this effect) re-issued vm.open(sessionId), which calls clearEvents()
        // and wipes the live agent event stream mid-run. Now we skip the
        // re-open when sessionId is already the active one.
        if (sessionId != null && vm.activeId.value != sessionId) {
            vm.open(sessionId)
        }
    }

    // CHAT-FLOW FIX (Bug 5): hoist filteredMessages ABOVE the scroll
    // LaunchedEffects so they can use filteredMessages.size as the scroll
    // target. Previously the scroll logic used `messages.size` (the
    // uiMessages StateFlow, which includes ALL messages regardless of
    // showToolCalls), but the LazyColumn renders `filteredMessages` (which
    // excludes TOOL messages when showToolCalls=false). The mismatch caused:
    //   - targetIndex pointed PAST the last visible item
    //   - isNearBottom comparison was always false (lastVisible maxed out
    //     at filteredMessages.size-1, but we compared to messages.size-2)
    //   - auto-scroll silently broke whenever showToolCalls=false
    val filteredMessages = remember(messages, ui.showToolCalls, ui.showThoughts) {
        messages.filter { m ->
            when (m.role) {
                ChatMessage.Role.TOOL -> ui.showToolCalls
                // TOOL-CALL-IN-REPLY FIX: assistant bookkeeping messages that
                // only CARRY tool_calls (blank content + blank thoughts) — e.g.
                // the WEB_SEARCH injection's assistant(tool_calls=web_search)
                // message — have no user-facing text. Rendering them shows a
                // stray empty bubble between the question and the answer.
                ChatMessage.Role.ASSISTANT -> {
                    val parsed = parseMessageContent(m.content, m.thoughts, hasToolCalls = m.toolCalls.isNotEmpty())
                    val mainText = if (ui.showThoughts) m.content else parsed.mainText
                    mainText.isNotBlank() || (parsed.thought.isNotBlank() && (ui.showThoughts || m.toolCalls.isEmpty()))
                }
                else -> true
            }
        }
    }
    // Live streaming text, kept OUT of uiMessages so per-token updates
    // recompose only the single trailing streaming item instead of rebuilding
    // the whole message list (U-PERF chat-scroll jank fix).
    val streamingThought by vm.streamingThought.collectAsStateWithLifecycle()
    // Gate on RUNNING: a terminal status (FAILED/STOPPED/DONE) reached via a
    // path that never emits an event must still drop the trailing streaming
    // item.
    val hasStreamingThought =
        streamingThought != null && session?.status == SessionStatus.RUNNING

    // U-M3: suppress the TypingIndicator while the streaming thought bubble is
    // showing — both convey "agent is working" and rendering both is noisy.
    val displayItems = remember(filteredMessages, session?.status, hasStreamingThought) {
        val list = ArrayList<ChatDisplayItem>(filteredMessages.size + 4)
        var lastDateStr = ""
        val cal = java.util.Calendar.getInstance()
        val todayDay = cal.get(java.util.Calendar.DAY_OF_YEAR)
        val todayYear = cal.get(java.util.Calendar.YEAR)
        for (m in filteredMessages) {
            val dateStr = formatDateHeader(m.timestamp, todayDay, todayYear, cal)
            if (dateStr != lastDateStr) {
                lastDateStr = dateStr
                list.add(ChatDisplayItem.DateHeader(dateStr, "header_${dateStr}_${m.id}"))
            }
            list.add(ChatDisplayItem.Message(m))
        }
        if (session?.status == SessionStatus.RUNNING && !hasStreamingThought) {
            list.add(ChatDisplayItem.Typing)
        }
        list
    }
    val totalItemCount = displayItems.size + (if (hasStreamingThought) 1 else 0)

    // Scroll when new messages are added or status changes (animated).
    LaunchedEffect(displayItems.size, session?.status, hasStreamingThought) {
        val n = totalItemCount
        if (n > 0) {
            val targetIndex = n - 1
            // U-M1: only force-scroll when the user is already near the
            // bottom — otherwise we yank the viewport away from someone
            // reading older messages.
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (lastVisible >= n - 2) listState.animateScrollToItem(targetIndex)
        }
    }

    // STREAMING FOLLOW: animateScrollToItem pins the last item's TOP to the
    // viewport top, so once a streaming message grows taller than the
    // viewport, fresh tokens land below the fold. Instead of re-animating on
    // a timer (which restart-stuttered every 100ms), scroll by the exact
    // growth delta of the last visible item — this pins the message BOTTOM
    // to the viewport bottom and stays smooth.
    LaunchedEffect(listState) {
        var lastSize = -1
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.size ?: 0 }
            .distinctUntilChanged()
            .collect { size ->
                val n = totalItemCount
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                val isNearBottom = n > 0 && lastVisible >= n - 2
                // U-M2: skip the delta-scroll while the user is actively
                // flinging/reading — only follow when the viewport is idle.
                if (isNearBottom && !listState.isScrollInProgress && lastSize in 0 until size) {
                    val delta = (size - lastSize).toFloat()
                    if (delta > 0f) listState.scrollBy(delta)
                }
                lastSize = size
            }
    }

    // Viewport-resize compensation: when the viewport SHRINKS (IME opening,
    // banner appearing), scroll by the delta so the last visible message
    // stays visible. Growing viewports need no correction.
    LaunchedEffect(listState) {
        var prevHeight = -1
        snapshotFlow { listState.layoutInfo.viewportSize.height }
            .distinctUntilChanged()
            .collect { height ->
                if (!listState.isScrollInProgress && prevHeight > 0 && height < prevHeight) {
                    listState.scrollBy((prevHeight - height).toFloat())
                }
                prevHeight = height
            }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val ctx = LocalContext.current
        val isPureChatMode by vm.isPureChatMode.collectAsStateWithLifecycle()

        val curSession = session
        val sessionTitle = curSession?.title?.takeIf { it.isNotBlank() } ?: "New Session"
        ManticlawTopBar(
            title = sessionTitle,
            subtitle = if (curSession?.status == SessionStatus.RUNNING) "RUNNING" else null,
            onOpenDrawer = onOpenDrawer,
            actions = {
                ManticlawModeSwitch(
                    isPureChat = isPureChatMode,
                    onToggle = { vm.setPureChatMode(it) }
                )
                Spacer(Modifier.width(4.dp))
                IconButton(
                    onClick = {
                        scope.launch {
                            val path = vm.exportSessionToMarkdown(ctx)
                            if (path != null) {
                                snackbarMessage = "Exported chat to Markdown: $path"
                                isSnackbarError = false
                            } else {
                                snackbarMessage = "No chat messages to export"
                                isSnackbarError = true
                            }
                        }
                    }
                ) {
                    Icon(
                        imageVector = androidx.compose.material.icons.Icons.Outlined.FileDownload,
                        contentDescription = "Export Chat",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                IconButton(
                    onClick = { showSwarmDialog.value = true }
                ) {
                    Icon(
                        imageVector = androidx.compose.material.icons.Icons.Outlined.GroupWork,
                        contentDescription = "Swarm Mode",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
        )
        ManticlawDivider()
        var isA11yOn by remember {
            mutableStateOf(
                com.manticlaw.app.service.ManticlawAccessibilityService.isEnabled(ctx)
            )
        }
        var isOverlayOn by remember { mutableStateOf(android.provider.Settings.canDrawOverlays(ctx)) }
        androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
            isA11yOn = com.manticlaw.app.service.ManticlawAccessibilityService.isEnabled(ctx)
            isOverlayOn = android.provider.Settings.canDrawOverlays(ctx)
            onPauseOrDispose { }
        }
        var bannerDismissed by rememberSaveable { mutableStateOf(false) }

        if (!isOnline) {
            com.manticlaw.app.ui.components.ManticlawOfflineBanner()
        }

        if ((!isA11yOn || !isOverlayOn) && !bannerDismissed && !isPureChatMode) {
            val missingText = if (!isA11yOn && !isOverlayOn) {
                "ACCESSIBILITY & OVERLAY SERVICES OFF"
            } else if (!isA11yOn) {
                "ACCESSIBILITY SERVICE OFF"
            } else {
                "OVERLAY PERMISSION OFF"
            }
            com.manticlaw.app.ui.components.ManticlawPermissionBanner(
                missingText = missingText,
                onFixClick = { onNavigateToSettings?.invoke("PERMISSIONS") },
                onDismiss = { bannerDismissed = true }
            )
        }
        com.manticlaw.app.ui.components.ManticlawSnackbarHost(
            message = snackbarMessage,
            onDismiss = { snackbarMessage = null },
            isError = isSnackbarError
        )

        // Sub-bar with mode & step info
        val haptics = LocalHapticFeedback.current
        val s = session
        if (s != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "STEPS: ${s.stepCount}",
                    fontFamily = ManticlawMono,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                if (ui.showTokens) {
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.size(1.dp, 12.dp).background(MaterialTheme.colorScheme.outlineVariant))
                    Spacer(Modifier.width(8.dp))
                    val liveTokens by vm.sessionTokens.collectAsStateWithLifecycle()
                    val displayTokens = if (liveTokens > 0) liveTokens else s.tokenUsage
                    val ratePerMillion = when {
                        modelConfig.provider == com.manticlaw.app.data.prefs.LlmProvider.LITERT -> 0.0
                        modelConfig.model.lowercase().contains("flash") -> 0.075
                        else -> 2.50
                    }
                    val estimatedCostUsd = (displayTokens.toDouble() / 1_000_000.0) * ratePerMillion
                    val costStr = if (estimatedCostUsd < 0.0001) {
                        "<$0.0001"
                    } else {
                        String.format(
                            Locale.US,
                            "$%.4f",
                            estimatedCostUsd
                        )
                    }
                    val tokenFmt = if (displayTokens >= 1000) "${displayTokens / 1000}k" else "$displayTokens"
                    Text(
                        text = "$tokenFmt ($costStr)",
                        fontFamily = ManticlawMono,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (s.status == SessionStatus.RUNNING) {
                    ManticlawBadge("LIVE", filled = true, pulsing = true)
                } else if (s.status == SessionStatus.FAILED) {
                    Surface(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            vm.retryLastMessage()
                        },
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(
                            text = "RETRY",
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
            ManticlawDivider()
        }

        // Empty preset chips or Messages list with Floating Scroll-To-Bottom Button
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (filteredMessages.isEmpty() && session?.status != SessionStatus.RUNNING) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    ManticlawEmptyHero(
                        title = "CHAT",
                        subtitle = "Select a preset prompt below or type to start an automated session",
                        ctaText = "NEW CHAT",
                        onCtaClick = { vm.send("Hello agent, report system status.") }
                    )
                    Spacer(Modifier.height(16.dp))
                    val presets = listOf(
                        "Search Tech News",
                        "Explain Quantum Computing",
                        "Search DuckDuckGo",
                        "Summarize Current Events"
                    )
                    presets.forEach { preset ->
                        Surface(
                            onClick = { vm.send(preset) },
                            modifier = Modifier
                                .fillMaxWidth(0.9f)
                                .heightIn(min = 48.dp)
                                .padding(vertical = 4.dp),
                            shape = com.manticlaw.app.core.theme.ManticlawShape.Chip,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(
                                preset,
                                fontFamily = ManticlawMono,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(
                        items = displayItems,
                        key = { it.key },
                        contentType = { it.contentType }
                    ) { item ->
                        when (item) {
                            is ChatDisplayItem.DateHeader -> {
                                Box(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    ManticlawBadge(text = item.dateStr, filled = false)
                                }
                            }
                            is ChatDisplayItem.Message -> {
                                MessageRow(
                                    m = item.message,
                                    ui = ui,
                                    onResend = { vm.send(item.message.content) },
                                    onDelete = { vm.deleteMessage(item.message.id) }
                                )
                            }
                            is ChatDisplayItem.Typing -> {
                                TypingIndicator()
                            }
                        }
                    }
                    if (hasStreamingThought) {
                        // U-PERF: the live streaming text is a single trailing
                        // item (plain text, no markdown parse) instead of a
                        // temporary ChatMessage — per-token deltas recompose
                        // only this item, not the whole list.
                        item(key = "streaming_thought") {
                            val thought = streamingThought
                            if (thought != null) StreamingThoughtBubble(thought)
                        }
                    }
                }
            }

            // Floating Scroll-To-Bottom Button
            val showScrollToBottom by remember {
                derivedStateOf {
                    val info = listState.layoutInfo
                    val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                    val total = info.totalItemsCount
                    total > 0 && lastVisible < total - 3
                }
            }

            val haptics = LocalHapticFeedback.current
            val isRunningSession = session?.status == SessionStatus.RUNNING

            androidx.compose.animation.AnimatedVisibility(
                visible = showScrollToBottom,
                enter = fadeIn() + scaleIn(),
                exit = fadeOut() + scaleOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 12.dp)
            ) {
                Surface(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        scope.launch {
                            // SCROLL-TO-BOTTOM INDEX FIX: the LazyColumn renders
                            // displayItems (messages + date headers + typing
                            // indicator) plus the streaming item, so the last
                            // index is totalItemCount-1 — NOT
                            // filteredMessages.size-1, which stopped short of
                            // the bottom whenever date headers were present.
                            if (totalItemCount > 0) listState.animateScrollToItem(totalItemCount - 1)
                        }
                    },
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shadowElevation = 6.dp,
                    modifier = Modifier.size(48.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.KeyboardArrowDown,
                            contentDescription = "Scroll to bottom",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp)
                        )
                        if (isRunningSession) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                                    .size(8.dp)
                                    .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp))
                            )
                        }
                    }
                }
            }
        }

        val attachedImageUri by vm.attachedImageUri.collectAsStateWithLifecycle()
        val webSearchMode by vm.webSearchMode.collectAsStateWithLifecycle()

        ManticlawDivider()
        Composer(
            running = session?.status == SessionStatus.RUNNING,
            onSend = { text -> vm.send(text) },
            onStop = { vm.stop() },
            isRecording = isRecording,
            onMicClick = { if (isRecording) vm.stopRecording() else vm.startRecording() },
            transcribedText = transcribedText,
            onTranscribedConsumed = { vm.clearTranscribedText() },
            onAttachImage = { uri -> vm.setAttachedImageUri(uri) },
            attachedImageUri = attachedImageUri,
            onClearAttachedImage = { vm.setAttachedImageUri(null) },
            webSearchMode = webSearchMode,
            onToggleWebSearch = { vm.toggleWebSearchMode() },
        )

        if (showSwarmDialog.value) {
            var swarmGoal by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { showSwarmDialog.value = false },
                shape = RoundedCornerShape(0.dp),
                containerColor = MaterialTheme.colorScheme.background,
                modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                title = {
                    Text(
                        "SWARM RESEARCH MODE",
                        fontFamily = ManticlawMono,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                },
                text = {
                    Column {
                        Text(
                            "Spawns parallel RESEARCHER, EXECUTOR, and VERIFIER sub-agents to complete complex tasks.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = swarmGoal,
                            onValueChange = { swarmGoal = it },
                            placeholder = {
                                Text(
                                    "Research goal / complex automation objective...",
                                    fontFamily = ManticlawMono,
                                    fontSize = 11.sp
                                )
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {
                    ManticlawButton(
                        text = "LAUNCH SWARM",
                        onClick = {
                            if (swarmGoal.isBlank()) {
                                snackbarMessage = "Enter a research goal before launching the swarm"
                                isSnackbarError = true
                                return@ManticlawButton
                            }
                            vm.runSwarmResearch(swarmGoal) {
                                snackbarMessage = "Swarm sub-agents dispatched for research"
                                isSnackbarError = false
                            }
                            showSwarmDialog.value = false
                        }
                    )
                },
                dismissButton = {
                    ManticlawButton(
                        text = "CANCEL",
                        primary = false,
                        onClick = { showSwarmDialog.value = false }
                    )
                }
            )
        }
    }
}

@Composable
private fun ManticlawModeSwitch(
    isPureChat: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // AGENT Mode Tab
            Surface(
                onClick = {
                    if (isPureChat) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggle(false)
                    }
                },
                shape = RoundedCornerShape(16.dp),
                color = if (!isPureChat) MaterialTheme.colorScheme.onBackground else androidx.compose.ui.graphics.Color.Transparent,
                contentColor = if (!isPureChat) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AutoAwesome,
                        contentDescription = null,
                        tint = if (!isPureChat) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "AGENT",
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        fontWeight = if (!isPureChat) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }

            // CHAT Mode Tab
            Surface(
                onClick = {
                    if (!isPureChat) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggle(true)
                    }
                },
                shape = RoundedCornerShape(16.dp),
                color = if (isPureChat) MaterialTheme.colorScheme.onBackground else androidx.compose.ui.graphics.Color.Transparent,
                contentColor = if (isPureChat) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ChatBubbleOutline,
                        contentDescription = null,
                        tint = if (isPureChat) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "CHAT",
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        fontWeight = if (isPureChat) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageRow(
    m: ChatMessage,
    ui: UiPrefs,
    onResend: () -> Unit = {},
    onDelete: () -> Unit = {},
) {
    when (m.role) {
        ChatMessage.Role.USER -> UserBubble(m, onResend, onDelete)
        ChatMessage.Role.ASSISTANT -> AssistantBlock(m, ui, onDelete)
        ChatMessage.Role.TOOL -> ToolBlock(m.toolCalls)
        ChatMessage.Role.SYSTEM -> SystemNote(m.content)
    }
}

private sealed class ChatDisplayItem {
    abstract val key: String
    abstract val contentType: Int

    data class DateHeader(val dateStr: String, override val key: String) : ChatDisplayItem() {
        override val contentType: Int get() = 0
    }

    data class Message(val message: ChatMessage) : ChatDisplayItem() {
        override val key: String get() = message.id
        override val contentType: Int get() = message.role.ordinal + 1
    }

    data object Typing : ChatDisplayItem() {
        override val key: String get() = "typing_indicator"
        override val contentType: Int get() = 99
    }
}

private val timeFormat = ThreadLocal.withInitial { SimpleDateFormat("h:mm a", Locale.getDefault()) }
private val dateTimeFormat = ThreadLocal.withInitial { SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()) }
private val dateFormat = ThreadLocal.withInitial { SimpleDateFormat("MMM d, yyyy", Locale.getDefault()) }

private fun formatDateHeader(
    timestamp: Long,
    todayDayOfYear: Int,
    todayYear: Int,
    cal: java.util.Calendar,
): String {
    if (timestamp <= 0) return "TODAY"
    // Reuses [cal] (one instance per displayItems build) instead of
    // allocating two Calendars per message per streaming token.
    cal.timeInMillis = timestamp
    val day = cal.get(java.util.Calendar.DAY_OF_YEAR)
    val year = cal.get(java.util.Calendar.YEAR)
    if (day == todayDayOfYear && year == todayYear) return "TODAY"
    if (todayYear == year && todayDayOfYear - day == 1) return "YESTERDAY"
    return dateFormat.get()?.format(Date(timestamp)) ?: "TODAY"
}

private fun formatRelativeTimestamp(timestamp: Long): String {
    if (timestamp <= 0) return ""
    val now = System.currentTimeMillis()
    val diff = now - timestamp
    return when {
        diff < 0 -> "Just now"
        diff < 60_000 -> "Just now"
        diff < 3600_000 -> "${diff / 60_000}m ago"
        diff < 86400_000 -> timeFormat.get()?.format(Date(timestamp)) ?: ""
        else -> dateTimeFormat.get()?.format(Date(timestamp)) ?: ""
    }
}

@Composable
private fun UserBubble(
    m: ChatMessage,
    onResend: () -> Unit = {},
    onDelete: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var isCopied by remember { mutableStateOf(false) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            kotlinx.coroutines.delay(1500)
            isCopied = false
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Column(
            horizontalAlignment = Alignment.End,
            modifier = Modifier.fillMaxWidth(0.85f)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.onBackground,
                contentColor = MaterialTheme.colorScheme.background,
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    text = m.content,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    fontFamily = ManticlawMono,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Normal,
                )
            }
            Spacer(Modifier.size(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = formatRelativeTimestamp(m.timestamp),
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(4.dp))
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        val clipboard = ctx.getSystemService(
                            android.content.Context.CLIPBOARD_SERVICE
                        ) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("User message", m.content))
                        isCopied = true
                    },
                ) {
                    Icon(
                        imageVector = if (isCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                        contentDescription = "Copy message",
                        tint = if (isCopied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onResend()
                    },
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Resend message",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onDelete()
                    },
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Delete message",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun AssistantBlock(
    m: ChatMessage,
    ui: UiPrefs,
    onDelete: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var isCopied by remember { mutableStateOf(false) }

    LaunchedEffect(isCopied) {
        if (isCopied) {
            kotlinx.coroutines.delay(1500)
            isCopied = false
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        val rawContent = m.content
        var thoughtsExpanded by remember(m.id) { mutableStateOf(false) }

        val hasToolCalls = m.toolCalls.isNotEmpty()

        val parsed = remember(rawContent, m.thoughts, hasToolCalls) {
            parseMessageContent(rawContent, m.thoughts, hasToolCalls = hasToolCalls)
        }

        val showThoughtBox = parsed.thought.isNotBlank() && !ui.showThoughts
        val mainText = if (ui.showThoughts) rawContent else parsed.mainText

        // Guard against rendering an empty block (e.g. from intermediate bookkeeping turns)
        if (mainText.isBlank() && !showThoughtBox) {
            return
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                formatRelativeTimestamp(m.timestamp),
                fontFamily = ManticlawMono,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.size(6.dp))

        if (showThoughtBox) {
            Surface(
                onClick = { thoughtsExpanded = !thoughtsExpanded },
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.padding(bottom = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (thoughtsExpanded) "▲" else "▼",
                        fontFamily = ManticlawMono,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Thought process",
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            AnimatedVisibility(visible = thoughtsExpanded) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize()
                        .padding(bottom = 8.dp)
                ) {
                    Text(
                        text = parsed.thought,
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }

        val textWithCursor = mainText
        if (textWithCursor.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(0.95f),
            ) {
                Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (m.role == ChatMessage.Role.ASSISTANT) {
                        com.manticlaw.app.ui.components.MarkdownText(
                            text = textWithCursor,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                    } else {
                        Text(
                            textWithCursor,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                }
            }
        }

        if (mainText.isNotBlank() || (showThoughtBox && thoughtsExpanded)) {
            Spacer(Modifier.size(2.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(0.95f)
            ) {
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        val clipboard = ctx.getSystemService(
                            android.content.Context.CLIPBOARD_SERVICE
                        ) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Agent Response", m.content))
                        isCopied = true
                    },
                ) {
                    Icon(
                        imageVector = if (isCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                        contentDescription = "Copy response",
                        tint = if (isCopied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onDelete()
                    },
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Delete response",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

private fun parseMessageContent(
    raw: String,
    thoughtsList: List<String>,
    hasToolCalls: Boolean = false,
): ParsedMessageContent = com.manticlaw.app.agent.MessageContentParser.parse(raw, thoughtsList, hasToolCalls)

@Composable
private fun ToolBlock(calls: List<com.manticlaw.app.data.model.ToolCall>) {
    if (calls.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Surface(
            onClick = { expanded = !expanded },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ArrowDropUp else Icons.Outlined.ArrowDropDown,
                    contentDescription = "Toggle",
                    tint = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "DISPATCHED ACTIONS (${calls.size})",
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f)
                )
                val successCount = calls.count { it.ok }
                ManticlawBadge(
                    text = if (successCount == calls.size) "ALL OK" else "$successCount/${calls.size} OK",
                    filled = successCount == calls.size
                )
            }
        }
        if (expanded) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .border(BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant))
                    .padding(8.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    calls.forEach { c ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp, horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ManticlawBadge(if (c.ok) "OK" else "ERR", filled = !c.ok)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                c.name,
                                fontFamily = ManticlawMono,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "${c.durationMs}ms",
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (!c.result.isNullOrBlank() && c.result != "ok") {
                            Text(
                                "→ ${c.result}",
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 16.dp, bottom = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemNote(text: String) {
    Text(
        text = "— $text —",
        fontFamily = ManticlawMono,
        fontSize = 10.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

/**
 * Three-dot typing indicator — pulses in sequence while the agent is running.
 */
@Composable
private fun TypingIndicator() {
    val transition = rememberInfiniteTransition(label = "typing")
    val alpha1 by transition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(400), repeatMode = RepeatMode.Reverse),
        label = "dot1",
    )
    val alpha2 by transition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(400, delayMillis = 150), repeatMode = RepeatMode.Reverse),
        label = "dot2",
    )
    val alpha3 by transition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(tween(400, delayMillis = 300), repeatMode = RepeatMode.Reverse),
        label = "dot3",
    )
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Start,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).alpha(alpha1).background(MaterialTheme.colorScheme.onBackground))
        Spacer(Modifier.width(4.dp))
        Box(Modifier.size(6.dp).alpha(alpha2).background(MaterialTheme.colorScheme.onBackground))
        Spacer(Modifier.width(4.dp))
        Box(Modifier.size(6.dp).alpha(alpha3).background(MaterialTheme.colorScheme.onBackground))
        Spacer(Modifier.width(10.dp))
        Text(
            "thinking",
            fontFamily = ManticlawMono,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Trailing live-streaming item (U-PERF): renders the in-flight agent text as
 * ONE plain-text bubble. No markdown parsing, no ChatMessage allocation, no
 * list rebuild — per-token deltas only recompose this item. The settled
 * message (with parsed markdown) replaces it as soon as the turn finalizes.
 */
@Composable
private fun StreamingThoughtBubble(text: String) {
    val cleaned = remember(text) { stripStreamScaffolding(text) }
    if (cleaned.isBlank()) return
    Surface(
        modifier = Modifier.fillMaxWidth(0.95f),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = "$cleaned █",
            fontFamily = ManticlawMono,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

/**
 * Cheap O(lines) filter for the live streaming text — strips the internal
 * "THOUGHT:/ACTION:/PLAN:/OBSERVATION:" scaffolding so the user sees only the
 * user-facing reply while it streams. Deliberately NOT the full markdown
 * parser (that runs once, on the settled message, where it belongs).
 */
private fun stripStreamScaffolding(raw: String): String {
    if (raw.isBlank()) return ""
    // TOOL-CALL-IN-REPLY FIX: scrub text-emitted function calls
    // (`{"name": "...", "arguments": ...}`, `<tool_call>...</tool_call>`,
    // and their unclosed mid-stream openers) before the line filter — a web
    // search chat model often reproduces the tool call from its history.
    val scrubbed = com.manticlaw.app.agent.MessageContentParser.scrubToolCallScaffolding(raw)
    // STREAMING THOUGHT-TAG FIX: the live stream wraps the model's reasoning
    // in "<thought>...</thought>" (AgentLoop emits it on every ThoughtDelta).
    // Strip the whole block — including a still-unclosed trailing tag — so the
    // streaming bubble shows only the user-facing reply text, not raw tags.
    val withoutThoughtTags = scrubbed
        .replace(Regex("(?s)<thought>.*?</thought>"), "")
        .replace(Regex("(?s)<thought>.*"), "")
        .trim()
    val lines = withoutThoughtTags.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .filterNot { it.startsWith("THOUGHT:", ignoreCase = true) }
        .filterNot { it.startsWith("ACTION:", ignoreCase = true) }
        .filterNot { it.startsWith("PLAN:", ignoreCase = true) }
        .filterNot { it.startsWith("OBSERVATION:", ignoreCase = true) }
        .filterNot { it.startsWith("[VISION", ignoreCase = true) }
        .toList()
    return lines.joinToString(" ").trim()
}

@Composable
private fun Composer(
    running: Boolean,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    isRecording: Boolean = false,
    onMicClick: () -> Unit = {},
    transcribedText: String? = null,
    onTranscribedConsumed: () -> Unit = {},
    onAttachImage: (Uri) -> Unit = {},
    attachedImageUri: Uri? = null,
    onClearAttachedImage: () -> Unit = {},
    webSearchMode: Boolean = false,
    onToggleWebSearch: () -> Unit = {},
) {
    var text by rememberSaveable { mutableStateOf("") }
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current

    LaunchedEffect(transcribedText) {
        if (!transcribedText.isNullOrEmpty()) {
            text = if (text.isBlank()) transcribedText else "$text $transcribedText"
            onTranscribedConsumed()
        }
    }

    val haptics = LocalHapticFeedback.current

    val imageLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                Log.i(TAG, "Image selected: $uri")
                onAttachImage(uri)
            }
        }

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 14.dp)
        ) {
            // Voice recording status banner
            if (isRecording) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.error, RoundedCornerShape(4.dp)))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "RECORDING AUDIO... TAP MIC TO FINISH",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                    ManticlawButton(
                        text = "STOP",
                        primary = false,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onMicClick()
                        },
                        modifier = Modifier.heightIn(min = 40.dp)
                    )
                }
                Spacer(Modifier.height(6.dp))
            }

            // Attached image preview chip
            if (attachedImageUri != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AsyncImage(
                                model = attachedImageUri,
                                contentDescription = "Attached image",
                                modifier = Modifier.size(28.dp).background(Color.Black, RoundedCornerShape(4.dp)),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                attachedImageUri.lastPathSegment ?: "Image Attached",
                                fontFamily = ManticlawMono,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(6.dp))
                            IconButton(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onClearAttachedImage()
                                },
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Close,
                                    contentDescription = "Remove attached image",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Main Card matching reference image
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    // 1. Text Field Area
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 32.dp, max = 130.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (text.isEmpty()) {
                            Text(
                                text = if (running) "Agent is running…" else "Ask anything or assign a task…",
                                fontFamily = ManticlawMono,
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            )
                        }
                        BasicTextField(
                            value = text,
                            onValueChange = { text = it },
                            enabled = !running,
                            textStyle = TextStyle(
                                fontFamily = ManticlawMono,
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            maxLines = 5,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Sentences,
                                imeAction = if (running) ImeAction.None else ImeAction.Default
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Spacer(Modifier.height(10.dp))

                    // 2. Action Controls Row: [Search] ... [+] [Send / Mic / Stop]
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Left: Search Mode Chip
                        Surface(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                onToggleWebSearch()
                            },
                            shape = RoundedCornerShape(16.dp),
                            color = if (webSearchMode) {
                                Color(0xFF2563EB).copy(alpha = 0.15f)
                            } else {
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.4f)
                            },
                            border = BorderStroke(
                                if (webSearchMode) 1.2.dp else 0.8.dp,
                                if (webSearchMode) {
                                    Color(
                                        0xFF2563EB
                                    )
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                }
                            ),
                            modifier = Modifier.height(32.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Public,
                                    contentDescription = null,
                                    tint = if (webSearchMode) {
                                        Color(
                                            0xFF2563EB
                                        )
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "Search",
                                    fontFamily = ManticlawMono,
                                    fontSize = 12.sp,
                                    fontWeight = if (webSearchMode) FontWeight.Bold else FontWeight.Medium,
                                    color = if (webSearchMode) {
                                        Color(
                                            0xFF2563EB
                                        )
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }

                        // Right: Attach (+) & Action (Send / Mic / Stop)
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (!running && !isRecording) {
                                IconButton(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        imageLauncher.launch("image/*")
                                    },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Add,
                                        contentDescription = "Attach image",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }

                            if (running) {
                                IconButton(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onStop()
                                    },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .background(
                                                MaterialTheme.colorScheme.errorContainer,
                                                shape = RoundedCornerShape(17.dp)
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Outlined.Stop,
                                            contentDescription = "Stop",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            } else if (!isRecording) {
                                if (text.isBlank()) {
                                    IconButton(
                                        onClick = {
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            onMicClick()
                                        },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(34.dp)
                                                .background(
                                                    MaterialTheme.colorScheme.surfaceVariant,
                                                    shape = RoundedCornerShape(17.dp)
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Outlined.Mic,
                                                contentDescription = "Voice input",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                } else {
                                    IconButton(
                                        onClick = {
                                            if (text.isNotBlank()) {
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                keyboardController?.hide()
                                                onSend(text.trim())
                                                text = ""
                                            }
                                        },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(34.dp)
                                                .background(
                                                    Color(0xFF2563EB),
                                                    shape = RoundedCornerShape(17.dp)
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Outlined.ArrowUpward,
                                                contentDescription = "Send",
                                                tint = Color.White,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
