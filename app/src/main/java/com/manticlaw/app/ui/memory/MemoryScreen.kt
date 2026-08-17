package com.manticlaw.app.ui.memory

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.ArrowDropUp
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PushPin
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
import com.manticlaw.app.data.model.MemoryEntry
import com.manticlaw.app.data.model.MemoryEntry.MemoryKind
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawEmptyState
import com.manticlaw.app.ui.components.ManticlawSectionHeader
import com.manticlaw.app.ui.components.ManticlawTopBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "MemoryScreen"

private enum class MemoryTab(val label: String) {
    MEMORIES("Memories"),
    LESSONS("Lessons")
}

@Composable
fun MemoryScreen(onOpenDrawer: (() -> Unit)? = null) {
    val vm: MemoryViewModel = hiltViewModel()
    val lessonsVm: LessonsViewModel = hiltViewModel()
    val list by vm.entries.collectAsStateWithLifecycle()
    val lessons by lessonsVm.lessons.collectAsStateWithLifecycle()
    val df = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    // U-M9: rememberSaveable + Saver so the open confirmation dialog survives
    // configuration changes / process death — a screen rotation no longer
    // silently dismisses the "Clear working memory?" prompt.
    var pendingClear by rememberSaveable(stateSaver = ClearTargetSaver) {
        mutableStateOf<ClearTarget?>(null)
    }
    // U-H2: confirm individual memory-row deletes (forget) before destroying
    // the entry — matches the SessionsScreen delete pattern. The trash-icon
    // click sets pendingForgetId; the dialog confirms the actual forget().
    var pendingForgetId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingForgetLessonId by rememberSaveable { mutableStateOf<String?>(null) }
    var activeTab by rememberSaveable { mutableStateOf(MemoryTab.MEMORIES) }
    var selectedKindFilter by rememberSaveable { mutableStateOf<MemoryKind?>(null) }

    // U-H3: per-screen BackHandler that consumes back when a dialog is open
    // and dismisses it, preventing the ManticlawApp-level BackHandler from
    // navigating to Chat out from under the user.
    val anyDialogOpen = pendingClear != null || pendingForgetId != null || pendingForgetLessonId != null
    BackHandler(enabled = anyDialogOpen) {
        if (pendingClear != null) {
            Log.d(TAG, "Back press consumed: dismissing clear-confirmation dialog")
            pendingClear = null
        } else if (pendingForgetId != null) {
            Log.d(TAG, "Back press consumed: dismissing forget-memory dialog")
            pendingForgetId = null
        } else if (pendingForgetLessonId != null) {
            Log.d(TAG, "Back press consumed: dismissing forget-lesson dialog")
            pendingForgetLessonId = null
        }
    }

    LaunchedEffect(Unit) {
        Log.d(TAG, "MemoryScreen composed")
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        ManticlawTopBar(
            title = androidx.compose.ui.res.stringResource(com.manticlaw.app.R.string.memory_title),
            subtitle = "${list.size} entries · ${list.count { it.pinned }} pinned · ${lessons.size} lessons",
            onOpenDrawer = onOpenDrawer,
        )
        ManticlawDivider()

        com.manticlaw.app.ui.components.ManticlawTabs(
            tabs = MemoryTab.entries,
            selectedTab = activeTab,
            onTabSelected = { tab ->
                Log.d(TAG, "Tab switched to: $tab")
                activeTab = tab
            },
            getLabel = { it.label }
        )
        ManticlawDivider()

        when (activeTab) {
            MemoryTab.MEMORIES -> {
                var searchQuery by rememberSaveable { mutableStateOf("") }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = "Semantic Search",
                        placeholder = "Search memories & vectors...",
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Box {
                        MemoryFilterDropdown(
                            selectedKind = selectedKindFilter,
                            onSelect = {
                                Log.d(TAG, "Memory category filter changed to: $it")
                                selectedKindFilter = it
                            }
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    ManticlawButton(
                        text = "CLEAR",
                        onClick = { pendingClear = ClearTarget.Working },
                        primary = false
                    )
                }
                ManticlawDivider()

                val filteredEntries = remember(list, selectedKindFilter, searchQuery) {
                    var result = if (selectedKindFilter != null) list.filter { it.kind == selectedKindFilter } else list
                    if (searchQuery.isNotBlank()) {
                        result = result.filter {
                            it.content.contains(searchQuery, ignoreCase = true) ||
                                it.source.contains(searchQuery, ignoreCase = true)
                        }
                    }
                    result
                }

                val pinnedItems = remember(filteredEntries) { filteredEntries.filter { it.pinned } }
                val unpinnedEntries = remember(filteredEntries) { filteredEntries.filter { !it.pinned } }
                val grouped = remember(unpinnedEntries) { unpinnedEntries.groupBy { it.kind } }

                if (filteredEntries.isEmpty()) {
                    ManticlawEmptyState(
                        title = "No memories found",
                        subtitle = if (searchQuery.isBlank()) "Memory entries appear here after running tasks." else "No memories match '$searchQuery'",
                        modifier = Modifier.padding(top = 40.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (pinnedItems.isNotEmpty()) {
                            item(key = "header_pinned") {
                                ManticlawSectionHeader(title = "📌 Pinned Memories")
                            }
                            items(pinnedItems, key = { "pinned_${it.id}" }) { m ->
                                MemoryRow(m, df.format(Date(m.createdAt))) { action ->
                                    when (action) {
                                        MemoryRowAction.Pin -> vm.pin(m.id, !m.pinned)
                                        MemoryRowAction.Forget -> pendingForgetId = m.id
                                    }
                                }
                                ManticlawDivider()
                            }
                        }

                        MemoryKind.entries.forEach { kind ->
                            val items = grouped[kind]
                            if (items.isNullOrEmpty()) return@forEach
                            item(key = "header_${kind.name}") { ManticlawSectionHeader(title = kindLabel(kind)) }
                            items(items, key = { it.id }) { m ->
                                MemoryRow(m, df.format(Date(m.createdAt))) { action ->
                                    when (action) {
                                        MemoryRowAction.Pin -> vm.pin(m.id, !m.pinned)
                                        MemoryRowAction.Forget -> pendingForgetId = m.id
                                    }
                                }
                                ManticlawDivider()
                            }
                        }
                    }
                }
            }
            MemoryTab.LESSONS -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ManticlawButton(
                        text = "CLEAR LESSONS",
                        onClick = {
                            Log.i(TAG, "CLEAR LESSONS button clicked")
                            pendingClear = ClearTarget.Lessons
                        },
                        primary = false
                    )
                }
                ManticlawDivider()

                if (lessons.isEmpty()) {
                    ManticlawEmptyState(
                        title = "No lessons learned yet",
                        subtitle = "Accumulated successes and failures will log details here.",
                        modifier = Modifier.padding(top = 40.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        items(lessons, key = { it.id }) { l ->
                            LessonRow(l, df.format(Date(l.lastSeenAt))) {
                                Log.i(TAG, "Forget lesson button clicked for lesson: ${l.id}")
                                pendingForgetLessonId = l.id
                            }
                            ManticlawDivider()
                        }
                    }
                }
            }
        }
    }

    // Confirmation dialogs
    pendingClear?.let { target ->
        com.manticlaw.app.ui.components.ManticlawConfirmDialog(
            title = "Clear ${target.label}?",
            message = target.message,
            confirmText = "CLEAR",
            onConfirm = {
                Log.i(TAG, "Confirmation dialog CLEAR confirmed for ${target.label}")
                when (target) {
                    ClearTarget.Working -> vm.clearWorking()
                    ClearTarget.Lessons -> lessonsVm.clearAll()
                }
                pendingClear = null
            },
            onDismiss = {
                Log.d(TAG, "Confirmation dialog CANCEL clicked for ${target.label}")
                pendingClear = null
            }
        )
    }

    pendingForgetId?.let { id ->
        com.manticlaw.app.ui.components.ManticlawConfirmDialog(
            title = "Forget memory?",
            message = "This will permanently remove the memory entry. This cannot be undone.",
            confirmText = "FORGET",
            onConfirm = {
                Log.i(TAG, "Forget memory confirmed for: $id")
                vm.forget(id)
                pendingForgetId = null
            },
            onDismiss = {
                Log.d(TAG, "Forget memory cancelled")
                pendingForgetId = null
            }
        )
    }

    pendingForgetLessonId?.let { id ->
        com.manticlaw.app.ui.components.ManticlawConfirmDialog(
            title = "Forget lesson?",
            message = "This will permanently remove this learned trajectory lesson. This action cannot be undone.",
            confirmText = "FORGET",
            onConfirm = {
                Log.i(TAG, "Forget lesson confirmed for: $id")
                lessonsVm.forget(id)
                pendingForgetLessonId = null
            },
            onDismiss = {
                pendingForgetLessonId = null
            }
        )
    }
}

@Composable
private fun MemoryFilterDropdown(
    selectedKind: MemoryKind?,
    onSelect: (MemoryKind?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val options = listOf(null) + MemoryKind.entries
    val label = when (selectedKind) {
        null -> "All Categories"
        MemoryKind.WORKING -> "Working memory"
        MemoryKind.LONG_TERM -> "Long-term"
        MemoryKind.FACT -> "Facts"
        MemoryKind.PREFERENCE -> "Preferences"
        MemoryKind.EPISODE -> "Episodes"
    }

    // Fixed width so the dropdown anchors a stable, bounded column inside the
    // unweighted Row (fillMaxWidth() in an unweighted Box made the row's
    // measurement unstable next to the search field and CLEAR button).
    Box(modifier = Modifier.width(190.dp)) {
        Surface(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            border = androidx.compose.foundation.BorderStroke(
                0.5.dp,
                MaterialTheme.colorScheme.outlineVariant
            ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = label,
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ArrowDropUp else Icons.Outlined.ArrowDropDown,
                    contentDescription = "Expand Filter",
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
            options.forEach { opt ->
                val isSelected = selectedKind == opt
                val optLabel = when (opt) {
                    null -> "All Categories"
                    MemoryKind.WORKING -> "Working memory"
                    MemoryKind.LONG_TERM -> "Long-term memory"
                    MemoryKind.FACT -> "Facts"
                    MemoryKind.PREFERENCE -> "Preferences"
                    MemoryKind.EPISODE -> "Episodes"
                }
                DropdownMenuItem(
                    text = {
                        Text(
                            text = optLabel,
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
                        onSelect(opt)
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

private enum class ClearTarget(val label: String, val message: String) {
    Working(
        "working memory",
        "This will remove all working-memory entries. Long-term memories, facts, and pinned entries are kept. This cannot be undone."
    ),
    Lessons(
        "all lessons",
        "This will remove all learned lessons the agent has accumulated across sessions. This cannot be undone."
    ),
}

// U-M9: Saver that serializes a ClearTarget? to a String for rememberSaveable.
private val ClearTargetSaver = androidx.compose.runtime.saveable.Saver<ClearTarget?, String>(
    save = { it?.name ?: "" },
    restore = { if (it.isEmpty()) null else runCatching { ClearTarget.valueOf(it) }.getOrNull() }
)

private enum class MemoryRowAction { Pin, Forget }

@Composable
private fun LessonRow(
    lesson: com.manticlaw.app.data.local.LessonEntity,
    lastSeen: String,
    onForget: () -> Unit,
) {
    val outcomeLabel = when (lesson.outcome) {
        "FAILURE" -> "AVOID"
        "SUCCESS" -> "USE"
        "LOOP" -> "LOOP"
        else -> "NOTE"
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        val bars = lesson.confidence.coerceAtMost(5)
        Row(modifier = Modifier.padding(end = 14.dp, top = 2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            repeat(5) { i ->
                Box(
                    Modifier
                        .size(width = 4.dp, height = 12.dp)
                        .background(
                            if (i < bars) {
                                MaterialTheme.colorScheme.onBackground
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            }
                        )
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ManticlawBadge(outcomeLabel, filled = lesson.outcome == "FAILURE")
                Spacer(Modifier.width(8.dp))
                Text(
                    "conf ${lesson.confidence}",
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.size(6.dp))
            Text(
                lesson.lessonText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.size(4.dp))
            Text(
                lastSeen,
                fontFamily = ManticlawMono,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onForget) {
            Icon(Icons.Outlined.Delete, contentDescription = "Forget lesson")
        }
    }
}

@Composable
private fun MemoryRow(m: MemoryEntry, ts: String, onAction: (MemoryRowAction) -> Unit) {
    var isExpanded by rememberSaveable(m.id) { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { isExpanded = !isExpanded }
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (m.pinned) {
            Icon(
                imageVector = Icons.Outlined.PushPin,
                contentDescription = "Pinned",
                tint = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.size(16.dp)
            )
        } else {
            Box(
                Modifier
                    .size(8.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant)
            )
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                m.content,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
                fontWeight = if (m.pinned) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = if (isExpanded) Int.MAX_VALUE else 3,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
            Spacer(Modifier.size(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ManticlawBadge(if (m.pinned) "PIN" else "MEM", filled = m.pinned)
                Spacer(Modifier.width(8.dp))
                if (m.source.isNotBlank()) {
                    ManticlawBadge(m.source.uppercase(), filled = false)
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    ts,
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = { onAction(MemoryRowAction.Pin) }) {
            Icon(
                if (m.pinned) Icons.Outlined.Bookmark else Icons.Outlined.BookmarkBorder,
                contentDescription = "Pin"
            )
        }
        IconButton(onClick = { onAction(MemoryRowAction.Forget) }) {
            Icon(Icons.Outlined.Delete, contentDescription = "Forget")
        }
    }
}

private fun kindLabel(k: MemoryKind): String = when (k) {
    MemoryKind.WORKING -> "Working memory"
    MemoryKind.LONG_TERM -> "Long-term memory"
    MemoryKind.FACT -> "Facts"
    MemoryKind.PREFERENCE -> "Preferences"
    MemoryKind.EPISODE -> "Episodes"
}
