package com.manticlaw.app.ui.sessions

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FiberManualRecord
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.core.theme.pulseAlpha
import com.manticlaw.app.data.model.Session
import com.manticlaw.app.data.model.SessionStatus
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawEmptyState
import com.manticlaw.app.ui.components.ManticlawRow
import com.manticlaw.app.ui.components.ManticlawSectionHeader
import com.manticlaw.app.ui.components.ManticlawTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "SessionsScreen"

private enum class SessionsTab(val label: String) {
    ACTIVE_SESSIONS("Sessions"),
    BEHAVIORS("Behaviors")
}

@Composable
fun SessionsScreen(onSelectSession: (String) -> Unit, onOpenDrawer: (() -> Unit)? = null) {
    val vm: SessionsViewModel = hiltViewModel()
    val list by vm.sessions.collectAsStateWithLifecycle()
    val recording by vm.isRecording.collectAsStateWithLifecycle()
    val savedBehaviors by vm.savedBehaviors.collectAsStateWithLifecycle()
    var showSaveDialog by rememberSaveable { mutableStateOf(false) }
    var saveName by rememberSaveable { mutableStateOf("") }
    var saveTrigger by rememberSaveable { mutableStateOf("") }
    // U-M8: rememberSaveable so the open delete-confirmation dialog survives
    // configuration changes / process death — a rotation no longer silently
    // dismisses the prompt and lets the user accidentally tap DELETE on the
    // row underneath.
    var pendingDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    var renameSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var newSessionTitle by rememberSaveable { mutableStateOf("") }
    var activeTab by rememberSaveable { mutableStateOf(SessionsTab.ACTIVE_SESSIONS) }
    var snackbarMessage by remember { mutableStateOf<String?>(null) }
    var isSnackbarError by remember { mutableStateOf(false) }

    // U-H3: per-screen BackHandler that consumes back when a dialog is open
    // and dismisses it, preventing the ManticlawApp-level BackHandler from
    // navigating to Chat out from under the user. The AlertDialog's own
    // onDismissRequest handles the same case when the dialog window itself
    // has focus, but the ManticlawApp BackHandler (registered on the Activity's
    // dispatcher) can fire first on some Compose versions / device themes.
    val anyDialogOpen = pendingDeleteId != null || showSaveDialog
    BackHandler(enabled = anyDialogOpen) {
        if (pendingDeleteId != null) {
            Log.d(TAG, "Back press consumed: dismissing delete-session dialog")
            pendingDeleteId = null
        } else if (showSaveDialog) {
            Log.d(TAG, "Back press consumed: dismissing save-behavior dialog")
            showSaveDialog = false
            saveName = ""
            saveTrigger = ""
        }
    }

    LaunchedEffect(Unit) {
        Log.d(TAG, "SessionsScreen composed")
    }

    val filteredList by vm.filteredAndSortedSessions.collectAsStateWithLifecycle()

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        ManticlawTopBar(
            title = androidx.compose.ui.res.stringResource(com.manticlaw.app.R.string.sessions_title),
            subtitle = if (filteredList.size == list.size) {
                "${list.size} total · ${list.count { it.status == SessionStatus.RUNNING }} running"
            } else {
                "${filteredList.size} of ${list.size} total · ${list.count { it.status == SessionStatus.RUNNING }} running"
            },
            onOpenDrawer = onOpenDrawer,
            actions = {
                ManticlawButton(
                    text = "NEW",
                    onClick = {
                        Log.i(TAG, "New Session button clicked")
                        val newId = vm.newSession()
                        onSelectSession(newId)
                    },
                    leadingIcon = Icons.Outlined.Add,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        )
        ManticlawDivider()

        val searchQuery by vm.searchQuery.collectAsStateWithLifecycle()
        val sortOrder by vm.sortOrder.collectAsStateWithLifecycle()
        val modeFilter by vm.modeFilter.collectAsStateWithLifecycle()
        var showSortMenu by rememberSaveable { mutableStateOf(false) }

        com.manticlaw.app.ui.components.ManticlawTabs(
            tabs = SessionsTab.entries,
            selectedTab = activeTab,
            onTabSelected = { tab ->
                Log.d(TAG, "Tab switched to: $tab")
                activeTab = tab
            },
            getLabel = { it.label }
        )
        ManticlawDivider()

        when (activeTab) {
            SessionsTab.ACTIVE_SESSIONS -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // MODE SPLIT: chat and agent history are filtered separately.
                    SessionModeFilter.entries.forEach { filter ->
                        val selected = modeFilter == filter
                        Surface(
                            onClick = { vm.setModeFilter(filter) },
                            shape = RoundedCornerShape(14.dp),
                            color = if (selected) {
                                MaterialTheme.colorScheme.onBackground
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                            },
                            contentColor = if (selected) {
                                MaterialTheme.colorScheme.background
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.padding(end = 6.dp)
                        ) {
                            Text(
                                text = filter.label.uppercase(),
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = searchQuery,
                        onValueChange = { vm.setSearchQuery(it) },
                        label = "Search",
                        placeholder = "Search sessions...",
                        modifier = Modifier.weight(1f),
                        trailingIcon = if (searchQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { vm.setSearchQuery("") }) {
                                    Text("✕", fontFamily = ManticlawMono, fontSize = 12.sp)
                                }
                            }
                        } else {
                            null
                        }
                    )
                    Spacer(Modifier.width(8.dp))
                    Box {
                        ManticlawButton(
                            text = sortOrder.label,
                            primary = false,
                            onClick = { showSortMenu = true }
                        )
                        DropdownMenu(
                            expanded = showSortMenu,
                            onDismissRequest = { showSortMenu = false }
                        ) {
                            SessionSortOrder.entries.forEach { order ->
                                DropdownMenuItem(
                                    text = { Text(order.label, fontFamily = ManticlawMono, fontSize = 11.sp) },
                                    onClick = {
                                        vm.setSortOrder(order)
                                        showSortMenu = false
                                    }
                                )
                            }
                        }
                    }
                }
                if (filteredList.isEmpty()) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        ManticlawEmptyState(
                            title = if (searchQuery.isBlank()) "No sessions yet" else "No matching sessions",
                            subtitle = if (searchQuery.isBlank()) "Send a message in Chat or tap NEW SESSION to start." else "Try a different search keyword.",
                        )
                    }
                } else {
                    val grouped = remember(filteredList) { groupSessionsByTime(filteredList) }
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        grouped.forEach { (header, itemsInGroup) ->
                            item(key = "header_$header") {
                                ManticlawSectionHeader(header)
                            }
                            items(itemsInGroup, key = { it.id }) { s ->
                                val dismissState = androidx.compose.material3.rememberSwipeToDismissBoxState(
                                    confirmValueChange = { dismissValue ->
                                        if (dismissValue == androidx.compose.material3.SwipeToDismissBoxValue.EndToStart || dismissValue == androidx.compose.material3.SwipeToDismissBoxValue.StartToEnd) {
                                            // Swipe only stages the delete — it opens the
                                            // same confirmation dialog as the kebab menu
                                            // instead of destroying the session immediately.
                                            pendingDeleteId = s.id
                                            false
                                        } else {
                                            false
                                        }
                                    }
                                )
                                androidx.compose.material3.SwipeToDismissBox(
                                    state = dismissState,
                                    backgroundContent = {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(MaterialTheme.colorScheme.error)
                                                .padding(horizontal = 20.dp),
                                            contentAlignment = Alignment.CenterEnd
                                        ) {
                                            Text(
                                                "DELETE",
                                                fontFamily = ManticlawMono,
                                                color = MaterialTheme.colorScheme.onError,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                ) {
                                    SessionRow(
                                        session = s,
                                        onStop = { vm.stop(s.id) },
                                        onFork = {
                                            val forkedId = vm.fork(s.id)
                                            onSelectSession(forkedId)
                                        },
                                        onRename = {
                                            renameSessionId = s.id
                                            newSessionTitle = s.title
                                        },
                                        onDelete = { pendingDeleteId = s.id },
                                        onClick = { onSelectSession(s.id) },
                                    )
                                }
                                ManticlawDivider()
                            }
                        }
                    }
                }
            }
            SessionsTab.BEHAVIORS -> {
                // Behavior Cloning controls
                ManticlawSectionHeader("Record automation")
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = androidx.compose.foundation.BorderStroke(
                        if (recording) 1.dp else 0.5.dp,
                        if (recording) {
                            MaterialTheme.colorScheme.onBackground
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (recording) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .pulseAlpha(0.3f)
                                    .background(MaterialTheme.colorScheme.onBackground)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "RECORDING",
                                fontFamily = ManticlawMono,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onBackground,
                                modifier = Modifier.weight(1f),
                            )
                            ManticlawButton(
                                text = "STOP & SAVE",
                                onClick = {
                                    Log.i(TAG, "Stop & Save button clicked for behavior recording")
                                    showSaveDialog = true
                                },
                                leadingIcon = Icons.Outlined.Stop
                            )
                            Spacer(Modifier.width(6.dp))
                            IconButton(onClick = {
                                Log.i(TAG, "Cancel behavior recording button clicked")
                                vm.cancelRecording()
                            }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Cancel")
                            }
                        } else {
                            Text(
                                "Record a flow once, replay it later by name.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            ManticlawButton(
                                text = "RECORD",
                                onClick = {
                                    Log.i(TAG, "Start recording button clicked")
                                    vm.startRecording()
                                },
                                leadingIcon = Icons.Outlined.FiberManualRecord
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                ManticlawDivider()

                if (savedBehaviors.isEmpty()) {
                    ManticlawEmptyState(
                        title = "No saved behaviors",
                        subtitle = "Recorded agent actions will appear here for one-click replay.",
                        modifier = Modifier.padding(top = 40.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        item { ManticlawSectionHeader("Saved behavior skills") }
                        items(savedBehaviors, key = { it.id }) { skill ->
                            ManticlawRow(
                                title = skill.name,
                                subtitle = "${skill.actions.size} actions · \"${skill.triggerPhrase}\"",
                                leading = {
                                    Box(
                                        Modifier
                                            .size(8.dp)
                                            .background(MaterialTheme.colorScheme.onBackground)
                                    )
                                },
                                trailing = {
                                    IconButton(onClick = {
                                        Log.i(
                                            TAG,
                                            "Replay button clicked for behavior skill: ${skill.id} (${skill.name})"
                                        )
                                        vm.replay(skill.id)
                                    }) {
                                        Icon(Icons.Outlined.PlayArrow, contentDescription = "Replay")
                                    }
                                },
                                onClick = null,
                            )
                            ManticlawDivider()
                        }
                    }
                }
            }
        }
    }

    // Delete confirmation dialog
    pendingDeleteId?.let { id ->
        com.manticlaw.app.ui.components.ManticlawConfirmDialog(
            title = "Delete session?",
            message = "This will permanently remove session #${id.take(
                8
            )} and its message history. This cannot be undone.",
            confirmText = "DELETE",
            isDanger = true,
            onConfirm = {
                Log.i(TAG, "Delete session confirmed for: $id")
                vm.delete(id)
                snackbarMessage = "Session deleted"
                isSnackbarError = false
                pendingDeleteId = null
            },
            onDismiss = {
                Log.d(TAG, "Delete session cancelled")
                pendingDeleteId = null
            }
        )
    }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = {
                Log.d(TAG, "Save behavior skill dialog dismissed")
                showSaveDialog = false
                saveName = ""
                saveTrigger = ""
            },
            shape = RoundedCornerShape(0.dp),
            containerColor = MaterialTheme.colorScheme.background,
            modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            title = {
                Text(
                    "Save behavior skill",
                    fontFamily = ManticlawMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
            },
            text = {
                Column {
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = saveName,
                        onValueChange = { saveName = it },
                        label = "Skill name",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = saveTrigger,
                        onValueChange = { saveTrigger = it },
                        label = "Trigger phrase (e.g. \"Open Amazon quick link\")",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                ManticlawButton(
                    text = "SAVE",
                    onClick = {
                        val savedName = saveName.ifBlank { "Untitled" }
                        val savedTrigger = saveTrigger.ifBlank { "Open $savedName" }
                        Log.i(TAG, "Save behavior skill confirmed: name='$savedName', trigger='$savedTrigger'")
                        vm.stopAndSaveRecording(savedName, savedTrigger)
                        showSaveDialog = false
                        saveName = ""
                        saveTrigger = ""
                    },
                    primary = true
                )
            },
            dismissButton = {
                ManticlawButton(
                    text = "CANCEL",
                    onClick = {
                        Log.d(TAG, "Save behavior skill cancelled")
                        showSaveDialog = false
                        saveName = ""
                        saveTrigger = ""
                    },
                    primary = false
                )
            },
        )
    }

    renameSessionId?.let { id ->
        AlertDialog(
            onDismissRequest = { renameSessionId = null },
            shape = RoundedCornerShape(0.dp),
            containerColor = MaterialTheme.colorScheme.background,
            modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            title = {
                Text(
                    "RENAME SESSION",
                    fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
            },
            text = {
                Column {
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = newSessionTitle,
                        onValueChange = { newSessionTitle = it },
                        label = "Session title",
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                ManticlawButton(
                    text = "RENAME",
                    onClick = {
                        if (newSessionTitle.isNotBlank()) {
                            vm.renameSession(id, newSessionTitle.trim())
                            snackbarMessage = "Renamed session"
                            isSnackbarError = false
                            renameSessionId = null
                        } else {
                            snackbarMessage = "Enter a session title first"
                            isSnackbarError = true
                        }
                    },
                    primary = true
                )
            },
            dismissButton = {
                ManticlawButton(
                    text = "CANCEL",
                    onClick = { renameSessionId = null },
                    primary = false
                )
            }
        )
    }

    com.manticlaw.app.ui.components.ManticlawSnackbarHost(
        message = snackbarMessage,
        onDismiss = { snackbarMessage = null },
        isError = isSnackbarError
    )
}

@Composable
private fun SessionRow(
    session: Session,
    onStop: () -> Unit,
    onFork: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onClick: () -> Unit
) {
    val df = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    var showMenu by remember { mutableStateOf(false) }
    ManticlawRow(
        title = session.title,
        // MODE SPLIT: surface which history this session belongs to.
        subtitle = "${session.mode.name} · ${df.format(
            Date(session.createdAt)
        )} · ${session.stepCount} steps · ${session.tokenUsage} tokens",
        leading = {
            when (session.status) {
                SessionStatus.RUNNING -> Box(
                    Modifier
                        .pulseAlpha(0.3f)
                        .size(10.dp)
                        .background(MaterialTheme.colorScheme.onBackground)
                )
                SessionStatus.FAILED -> Box(
                    Modifier
                        .size(10.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .border(1.dp, MaterialTheme.colorScheme.onBackground)
                )
                else -> Box(
                    Modifier
                        .size(10.dp)
                        .background(MaterialTheme.colorScheme.onBackground)
                )
            }
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusBadge(session.status)
                Spacer(Modifier.width(6.dp))
                if (session.status == SessionStatus.RUNNING) {
                    IconButton(onClick = onStop) {
                        Icon(Icons.Outlined.Stop, contentDescription = "Stop")
                    }
                }
                Box {
                    IconButton(onClick = { showMenu = true }) {
                        Icon(
                            imageVector = androidx.compose.material.icons.Icons.Outlined.MoreVert,
                            contentDescription = "Session options",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "Rename Session",
                                    fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                                    fontSize = 12.sp
                                )
                            },
                            onClick = {
                                showMenu = false
                                onRename()
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "Fork Session",
                                    fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                                    fontSize = 12.sp
                                )
                            },
                            onClick = {
                                showMenu = false
                                onFork()
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "Delete Session",
                                    fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                                    fontSize = 12.sp
                                )
                            },
                            onClick = {
                                showMenu = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        },
        onClick = onClick,
    )
}

@Composable
private fun StatusBadge(s: SessionStatus) {
    when (s) {
        SessionStatus.RUNNING -> ManticlawBadge("LIVE", filled = true, pulsing = true)
        SessionStatus.IDLE -> ManticlawBadge("IDLE", filled = false)
        SessionStatus.STOPPED -> ManticlawBadge("PAUSED", filled = false)
        SessionStatus.FAILED -> ManticlawBadge("ERR", filled = true, critical = true)
        SessionStatus.DONE -> ManticlawBadge("DONE", filled = false)
    }
}

private fun groupSessionsByTime(sessions: List<Session>): Map<String, List<Session>> {
    val cal = java.util.Calendar.getInstance()
    cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
    cal.set(java.util.Calendar.MINUTE, 0)
    cal.set(java.util.Calendar.SECOND, 0)
    cal.set(java.util.Calendar.MILLISECOND, 0)
    val todayStart = cal.timeInMillis
    cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
    val yesterdayStart = cal.timeInMillis

    return sessions.groupBy { session ->
        when {
            session.createdAt >= todayStart -> "TODAY"
            session.createdAt >= yesterdayStart -> "YESTERDAY"
            else -> "EARLIER"
        }
    }
}
