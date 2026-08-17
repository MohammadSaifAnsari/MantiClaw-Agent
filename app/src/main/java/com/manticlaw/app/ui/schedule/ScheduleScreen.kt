package com.manticlaw.app.ui.schedule

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.ArrowDropUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.data.model.ScheduledTask
import com.manticlaw.app.data.model.ScheduledTask.ScheduleKind
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawTopBar
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import java.util.UUID

private const val TAG = "ScheduleScreen"

private val ScheduledTaskSaver = Saver<ScheduledTask?, String>(
    save = { it?.let { Json.encodeToString(ScheduledTask.serializer(), it) } ?: "" },
    restore = {
        if (it.isEmpty()) {
            null
        } else {
            runCatching { Json.decodeFromString(ScheduledTask.serializer(), it) }.getOrNull()
        }
    }
)

@Composable
fun ScheduleScreen(onOpenDrawer: (() -> Unit)? = null) {
    val vm: ScheduleViewModel = hiltViewModel()
    val list by vm.tasks.collectAsStateWithLifecycle()
    var editingTask by rememberSaveable(stateSaver = ScheduledTaskSaver) { mutableStateOf<ScheduledTask?>(null) }
    var showNewTaskDialog by rememberSaveable { mutableStateOf(false) }
    var pendingDeleteId by rememberSaveable { mutableStateOf<String?>(null) }

    val anyDialogOpen = pendingDeleteId != null || editingTask != null || showNewTaskDialog
    BackHandler(enabled = anyDialogOpen) {
        if (pendingDeleteId != null) {
            Log.d(TAG, "Back press consumed: dismissing delete-task dialog")
            pendingDeleteId = null
        } else if (editingTask != null) {
            Log.d(TAG, "Back press consumed: dismissing edit-task dialog")
            editingTask = null
        } else if (showNewTaskDialog) {
            Log.d(TAG, "Back press consumed: dismissing new-task dialog")
            showNewTaskDialog = false
        }
    }

    LaunchedEffect(Unit) {
        Log.d(TAG, "ScheduleScreen composed")
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        var showHistoryDialog by remember { mutableStateOf(false) }

        ManticlawTopBar(
            title = androidx.compose.ui.res.stringResource(com.manticlaw.app.R.string.schedule_title),
            subtitle = "${list.size} tasks · ${list.count { it.enabled }} enabled",
            onOpenDrawer = onOpenDrawer,
            actions = {
                ManticlawButton(
                    text = "LOGS",
                    onClick = { showHistoryDialog = true }
                )
                Spacer(Modifier.width(6.dp))
                ManticlawButton(
                    text = "NEW",
                    onClick = {
                        Log.i(TAG, "NEW scheduled task button clicked")
                        showNewTaskDialog = true
                    },
                    leadingIcon = Icons.Outlined.Add,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        )
        ManticlawDivider()

        // SCHEDULE-FAILURE SURFACE (schedule-not-working fix): previously a
        // task that failed to enqueue (invalid weekdays, blank time, WorkManager
        // exception) stayed enabled-looking in the UI while never firing, and
        // the failure was swallowed by runCatching in the ViewModel. Now the
        // error is shown here and auto-dismissed after 8s.
        val scheduleError by vm.scheduleErrors.collectAsStateWithLifecycle()
        LaunchedEffect(scheduleError) {
            if (scheduleError != null) {
                delay(8000)
                vm.consumeScheduleError()
            }
        }
        if (scheduleError != null) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    scheduleError!!,
                    fontFamily = ManticlawMono,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        // BATTERY-EXEMPTION WARNING: WorkManager delayed one-shots routinely
        // never fire when the app is under battery optimization (default on
        // many OEM ROMs) — the #1 real-world cause of "scheduled task never
        // fires". Surface it right where the user toggles tasks, with a
        // one-tap exemption prompt (mirrors the Settings screen).
        val ctx = LocalContext.current
        val powerManager = remember(ctx) {
            ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        }
        val batteryRestricted = remember(ctx) {
            mutableStateOf(powerManager?.isIgnoringBatteryOptimizations(ctx.packageName) == false)
        }
        if (list.any { it.enabled } && batteryRestricted.value) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text(
                        "Battery optimization is ON — scheduled tasks may never fire until you open the app. Allow unrestricted background use.",
                        fontFamily = ManticlawMono,
                        fontSize = 10.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    ManticlawButton(
                        text = "FIX",
                        onClick = {
                            runCatching {
                                ctx.startActivity(
                                    Intent().apply {
                                        action = Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                                        data = Uri.parse("package:${ctx.packageName}")
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                )
                            }
                        },
                        primary = false
                    )
                }
            }
        }

        if (showHistoryDialog) {
            AlertDialog(
                onDismissRequest = { showHistoryDialog = false },
                shape = RoundedCornerShape(0.dp),
                containerColor = MaterialTheme.colorScheme.background,
                modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                title = {
                    Text(
                        "Schedule Execution History",
                        fontFamily = ManticlawMono,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                },
                text = {
                    Column(
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .heightIn(max = 320.dp)
                    ) {
                        Text(
                            "Recent Background Executions:",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        val executedTasks = list.filter { it.runCount > 0 || it.lastRunAt != null }
                        if (executedTasks.isEmpty()) {
                            Text(
                                "No background executions recorded yet.",
                                fontFamily = ManticlawMono,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            executedTasks.forEach { t ->
                                val lastRun = t.lastRunAt?.let {
                                    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(it))
                                } ?: "N/A"
                                Text(
                                    "• Task '${t.title}' ran at $lastRun (Total runs: ${t.runCount})",
                                    fontFamily = ManticlawMono,
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                                Spacer(Modifier.height(4.dp))
                            }
                        }
                    }
                },
                confirmButton = {
                    ManticlawButton(
                        text = "CLOSE",
                        onClick = { showHistoryDialog = false }
                    )
                }
            )
        }

        val configuredTaskWithQuiet = list.firstOrNull {
            it.quietHoursStart.isNotBlank() && it.quietHoursEnd.isNotBlank() && it.enabled
        }
        if (configuredTaskWithQuiet != null) {
            val qStart = configuredTaskWithQuiet.quietHoursStart
            val qEnd = configuredTaskWithQuiet.quietHoursEnd
            val isQuietActive by produceState(initialValue = isTimeInWindow(qStart, qEnd), qStart, qEnd) {
                while (true) {
                    value = isTimeInWindow(qStart, qEnd)
                    kotlinx.coroutines.delay(30_000L)
                }
            }

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                shape = com.manticlaw.app.core.theme.ManticlawShape.Chip,
                color = if (isQuietActive) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
                border = androidx.compose.foundation.BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("⏰ ", fontSize = 16.sp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (isQuietActive) "QUIET HOURS ACTIVE: $qStart – $qEnd" else "Quiet Hours: $qStart – $qEnd",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isQuietActive) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Scheduled automation tasks are paused during quiet hours to conserve battery.",
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            color = (if (isQuietActive) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant).copy(
                                alpha = 0.8f
                            )
                        )
                    }
                }
            }
        }

        if (list.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                com.manticlaw.app.ui.components.ManticlawEmptyHero(
                    title = "No scheduled tasks",
                    subtitle = "Tap CREATE FIRST TASK or ask the agent: skill:scheduled-automation(60|prompt)",
                    ctaText = "CREATE FIRST TASK",
                    onCtaClick = { showNewTaskDialog = true },
                )
            }
        } else {
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(list, key = { it.id }) { t ->
                    ScheduleRow(
                        t,
                        onToggle = { vm.toggle(t.id) },
                        onDelete = { pendingDeleteId = t.id },
                        onEdit = { editingTask = t }
                    )
                }
            }
        }

        editingTask?.let { taskToEdit ->
            NewTaskDialog(
                task = taskToEdit,
                isNew = false,
                onSave = { updated ->
                    Log.i(TAG, "Saving edited task: ID=${updated.id}")
                    vm.update(updated)
                    editingTask = null
                },
                onDismiss = { editingTask = null }
            )
        }

        if (showNewTaskDialog) {
            val draftTask = remember {
                ScheduledTask(
                    id = "draft_${UUID.randomUUID()}",
                    title = "",
                    scheduleKind = ScheduleKind.INTERVAL,
                    intervalMinutes = 30,
                    timeOfDay = "",
                    enabled = true,
                    prompt = "",
                )
            }
            NewTaskDialog(
                task = draftTask,
                isNew = true,
                onSave = { newTask ->
                    Log.i(TAG, "Saving new task: title='${newTask.title}'")
                    val taskToSave = if (newTask.id.startsWith("draft_") || newTask.id.isBlank()) {
                        newTask.copy(id = UUID.randomUUID().toString())
                    } else {
                        newTask
                    }
                    vm.create(taskToSave)
                    showNewTaskDialog = false
                },
                onDismiss = { showNewTaskDialog = false }
            )
        }

        pendingDeleteId?.let { id ->
            com.manticlaw.app.ui.components.ManticlawConfirmDialog(
                title = "Delete task?",
                message = "This will permanently delete the scheduled task.",
                confirmText = "DELETE",
                isDanger = true,
                onConfirm = {
                    vm.delete(id)
                    pendingDeleteId = null
                },
                onDismiss = {
                    pendingDeleteId = null
                }
            )
        }
    }
}

@Composable
private fun ScheduleRow(
    t: ScheduledTask,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .clickable { expanded = !expanded }
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ArrowDropUp else Icons.Outlined.ArrowDropDown,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        t.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            scheduleDescription(t),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            fontFamily = ManticlawMono,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (t.enabled) {
                            Spacer(Modifier.width(8.dp))
                            ManticlawBadge(formatNextRunCountdown(t), filled = true, pulsing = false)
                        }
                    }
                }
            }
            Spacer(Modifier.width(10.dp))
            ManticlawBadge(t.scheduleKind.name, filled = false)
            Spacer(Modifier.width(10.dp))
            Switch(
                checked = t.enabled,
                onCheckedChange = { onToggle() },
                modifier = Modifier.semantics { contentDescription = "Toggle ${t.title}" },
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

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp, bottom = 4.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                    .padding(12.dp)
            ) {
                Text(
                    "Prompt Directive:",
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    t.prompt.ifBlank { "(No prompt defined)" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ManticlawButton(text = "EDIT", onClick = onEdit, primary = false)
                    Spacer(Modifier.width(8.dp))
                    ManticlawButton(text = "DELETE", onClick = onDelete, primary = false)
                }
            }
        }
    }
}

@Composable
private fun NewTaskDialog(
    task: ScheduledTask,
    isNew: Boolean,
    onSave: (ScheduledTask) -> Unit,
    onDismiss: () -> Unit,
) {
    val draftKey = task.id
    var title by rememberSaveable(draftKey) { mutableStateOf(task.title) }
    var titleError by rememberSaveable(draftKey) { mutableStateOf(false) }
    var prompt by rememberSaveable(draftKey) { mutableStateOf(task.prompt) }
    var kindName by rememberSaveable(draftKey) { mutableStateOf(task.scheduleKind.name) }
    var interval by rememberSaveable(draftKey) { mutableStateOf((task.intervalMinutes ?: 30).toString()) }
    var timeOfDay by rememberSaveable(draftKey) { mutableStateOf(task.timeOfDay.ifBlank { "09:00" }) }
    var enabled by rememberSaveable(draftKey) { mutableStateOf(task.enabled) }
    var weekdaysStr by rememberSaveable(draftKey) {
        mutableStateOf(task.weekdays.sorted().joinToString(","))
    }
    val kind = runCatching { ScheduleKind.valueOf(kindName) }.getOrDefault(ScheduleKind.INTERVAL)
    val weekdays = remember(weekdaysStr) {
        weekdaysStr.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
    }

    val titleValid = title.isNotBlank()
    val timeOfDayRegex = remember { Regex("^([01]?\\d|2[0-3]):[0-5]\\d$") }
    val timeOfDayValid = kind == ScheduleKind.INTERVAL || timeOfDayRegex.matches(timeOfDay)
    val intervalMinutes = interval.toIntOrNull()
    val intervalValid = kind != ScheduleKind.INTERVAL ||
        (intervalMinutes != null && intervalMinutes >= 15)
    val weekdaysValid = kind != ScheduleKind.WEEKLY || weekdays.isNotEmpty()
    val canSave = titleValid && timeOfDayValid && intervalValid && weekdaysValid

    var kindDropdownExpanded by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(0.dp),
        containerColor = MaterialTheme.colorScheme.background,
        modifier = Modifier
            .imePadding()
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        title = {
            Text(
                text = if (isNew) "New task" else "Edit task",
                fontFamily = ManticlawMono,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                color = MaterialTheme.colorScheme.onBackground
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                com.manticlaw.app.ui.components.ManticlawTextField(
                    value = title,
                    onValueChange = {
                        title = it
                        titleError = false
                    },
                    label = "Title",
                    singleLine = true,
                    isError = titleError,
                    supportingText = if (titleError) "Title cannot be blank" else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                com.manticlaw.app.ui.components.ManticlawTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = "Prompt (sent to the agent)",
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))

                Column {
                    Text(
                        "Schedule Type",
                        fontFamily = ManticlawMono,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(4.dp))
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Surface(
                            onClick = { kindDropdownExpanded = true },
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surface,
                            border = androidx.compose.foundation.BorderStroke(
                                0.5.dp,
                                MaterialTheme.colorScheme.outlineVariant
                            ),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = kind.name,
                                    fontFamily = ManticlawMono,
                                    fontSize = 13.sp,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = if (kindDropdownExpanded) Icons.Outlined.ArrowDropUp else Icons.Outlined.ArrowDropDown,
                                    contentDescription = "Expand",
                                    tint = MaterialTheme.colorScheme.onBackground
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = kindDropdownExpanded,
                            onDismissRequest = { kindDropdownExpanded = false },
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(0.dp)
                        ) {
                            ScheduleKind.entries.forEach { k ->
                                DropdownMenuItem(
                                    text = { Text(k.name, fontFamily = ManticlawMono) },
                                    onClick = {
                                        kindName = k.name
                                        kindDropdownExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))

                if (kind == ScheduleKind.INTERVAL) {
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = interval,
                        onValueChange = { interval = it.filter { c -> c.isDigit() } },
                        label = "Interval (minutes, min 15)",
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                        ),
                        singleLine = true,
                        isError = !intervalValid,
                        supportingText = if (!intervalValid) "Minimum 15 minutes" else null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    var showTimePickerModal by remember { mutableStateOf(false) }
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            com.manticlaw.app.ui.components.ManticlawTextField(
                                value = timeOfDay,
                                onValueChange = { timeOfDay = it },
                                label = "Time of day (HH:mm)",
                                singleLine = true,
                                isError = !timeOfDayValid,
                                supportingText = if (!timeOfDayValid) "Use HH:mm 24-hour, e.g. 09:00" else null,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            ManticlawButton(
                                text = "TIME PICKER",
                                onClick = { showTimePickerModal = true }
                            )
                        }

                        if (showTimePickerModal) {
                            var hour by remember {
                                mutableStateOf(
                                    timeOfDay.split(":").firstOrNull()?.toIntOrNull() ?: 9
                                )
                            }
                            var minute by remember {
                                mutableStateOf(
                                    timeOfDay.split(":").getOrNull(1)?.toIntOrNull() ?: 0
                                )
                            }

                            AlertDialog(
                                onDismissRequest = { showTimePickerModal = false },
                                title = {
                                    Text(
                                        "SELECT TIME OF DAY",
                                        fontFamily = ManticlawMono,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp
                                    )
                                },
                                text = {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            horizontalArrangement = Arrangement.Center,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                ManticlawButton(
                                                    text = "▲",
                                                    onClick = { hour = (hour + 1) % 24 },
                                                    primary = false
                                                )
                                                Spacer(Modifier.height(4.dp))
                                                Text(
                                                    String.format(java.util.Locale.US, "%02d", hour),
                                                    fontFamily = ManticlawMono,
                                                    fontSize = 24.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                Spacer(Modifier.height(4.dp))
                                                ManticlawButton(
                                                    text = "▼",
                                                    onClick = { hour = if (hour == 0) 23 else hour - 1 },
                                                    primary = false
                                                )
                                            }
                                            Text(
                                                " : ",
                                                fontFamily = ManticlawMono,
                                                fontSize = 24.sp,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 12.dp)
                                            )
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                ManticlawButton(
                                                    text = "▲",
                                                    onClick = { minute = (minute + 5) % 60 },
                                                    primary = false
                                                )
                                                Spacer(Modifier.height(4.dp))
                                                Text(
                                                    String.format(java.util.Locale.US, "%02d", minute),
                                                    fontFamily = ManticlawMono,
                                                    fontSize = 24.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                                Spacer(Modifier.height(4.dp))
                                                ManticlawButton(
                                                    text = "▼",
                                                    onClick = { minute = if (minute < 5) 55 else minute - 5 },
                                                    primary = false
                                                )
                                            }
                                        }
                                    }
                                },
                                confirmButton = {
                                    ManticlawButton(
                                        text = "SET TIME",
                                        onClick = {
                                            timeOfDay = String.format(java.util.Locale.US, "%02d:%02d", hour, minute)
                                            showTimePickerModal = false
                                        }
                                    )
                                },
                                dismissButton = {
                                    ManticlawButton(
                                        text = "CANCEL",
                                        primary = false,
                                        onClick = { showTimePickerModal = false }
                                    )
                                }
                            )
                        }

                        Spacer(Modifier.height(4.dp))
                        Text(
                            "TIME PRESETS (B&W STYLED):",
                            fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("08:00", "12:00", "18:00", "22:00").forEach { presetTime ->
                                Surface(
                                    onClick = { timeOfDay = presetTime },
                                    shape = RoundedCornerShape(2.dp),
                                    color = if (timeOfDay == presetTime) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(
                                        0.5.dp,
                                        if (timeOfDay == presetTime) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.outlineVariant
                                    )
                                ) {
                                    Text(
                                        presetTime,
                                        fontFamily = com.manticlaw.app.core.theme.manticlawLabelFontFamily(),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (timeOfDay == presetTime) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (kind == ScheduleKind.WEEKLY) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Days of week",
                        fontFamily = ManticlawMono,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    val dayNames = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        (1..7).forEach { dayNum ->
                            val selected = dayNum in weekdays
                            Surface(
                                onClick = {
                                    val next = if (selected) weekdays - dayNum else weekdays + dayNum
                                    weekdaysStr = next.sorted().joinToString(",")
                                },
                                shape = RoundedCornerShape(2.dp),
                                color = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.surface,
                                border = BorderStroke(
                                    0.5.dp,
                                    if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.outlineVariant
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = dayNames[dayNum - 1],
                                        fontFamily = ManticlawMono,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (selected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onBackground,
                                    )
                                }
                            }
                        }
                    }
                    if (!weekdaysValid) {
                        Text(
                            "Select at least one day",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp,
                            fontFamily = ManticlawMono
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = enabled,
                        onCheckedChange = { enabled = it },
                        modifier = Modifier.semantics { contentDescription = "Task enabled toggle" },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = MaterialTheme.colorScheme.background,
                            checkedTrackColor = MaterialTheme.colorScheme.onBackground,
                            uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                            checkedBorderColor = MaterialTheme.colorScheme.onBackground,
                            uncheckedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Enabled",
                        fontFamily = ManticlawMono,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
        },
        confirmButton = {
            ManticlawButton(
                text = if (isNew) "CREATE" else "SAVE",
                onClick = {
                    if (title.isBlank()) {
                        titleError = true
                        return@ManticlawButton
                    }
                    onSave(
                        task.copy(
                            title = title.trim(),
                            prompt = prompt.trim(),
                            scheduleKind = kind,
                            intervalMinutes = if (kind == ScheduleKind.INTERVAL) interval.toIntOrNull() ?: 30 else null,
                            timeOfDay = if (kind == ScheduleKind.INTERVAL) "" else timeOfDay,
                            weekdays = if (kind == ScheduleKind.WEEKLY) weekdays else emptySet(),
                            enabled = enabled,
                        )
                    )
                },
                enabled = canSave,
                primary = true
            )
        },
        dismissButton = {
            ManticlawButton(
                text = "CANCEL",
                onClick = onDismiss,
                primary = false
            )
        },
    )
}

private fun scheduleDescription(t: ScheduledTask): String = when (t.scheduleKind) {
    ScheduleKind.INTERVAL -> "Every ${t.intervalMinutes ?: 60} minutes (works screen-on or screen-off)"
    ScheduleKind.WEEKDAY -> "Weekdays at ${t.timeOfDay}"
    ScheduleKind.WEEKLY -> {
        val names = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        val days = t.weekdays.sorted().joinToString(",") { names.getOrElse(it - 1) { "?" } }
        "Weekly at ${t.timeOfDay} on [$days]"
    }
}

private fun isTimeInWindow(startStr: String, endStr: String): Boolean {
    val cal = java.util.Calendar.getInstance()
    val curMin = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
    val sParts = startStr.split(":").mapNotNull { it.toIntOrNull() }
    val eParts = endStr.split(":").mapNotNull { it.toIntOrNull() }
    if (sParts.size != 2 || eParts.size != 2) return false
    val sMin = sParts[0] * 60 + sParts[1]
    val eMin = eParts[0] * 60 + eParts[1]
    return if (sMin <= eMin) curMin in sMin..eMin else curMin >= sMin || curMin <= eMin
}

private fun formatNextRunCountdown(t: ScheduledTask): String {
    if (!t.enabled) return "PAUSED"
    val nextMs = t.nextRunAt ?: return "ACTIVE"
    val diff = (nextMs - System.currentTimeMillis()).coerceAtLeast(0)
    val hours = diff / (3600 * 1000)
    val mins = (diff % (3600 * 1000)) / (60 * 1000)
    return if (hours > 0) "~${hours}h ${mins}m" else "~${mins}m"
}
