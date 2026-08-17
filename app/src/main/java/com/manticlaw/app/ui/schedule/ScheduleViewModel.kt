package com.manticlaw.app.ui.schedule

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manticlaw.app.cron.ScheduledTaskWorker
import com.manticlaw.app.data.model.ScheduledTask
import com.manticlaw.app.data.model.ScheduledTask.ScheduleKind
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class ScheduleViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
) : ViewModel() {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val serializer = ListSerializer(ScheduledTask.serializer())
    private val storeFile: File by lazy { File(ctx.filesDir, "scheduled_tasks.json") }

    // Serializes durable IO writes so a rapid sequence of create/update/delete
    // can't interleave on the IO dispatcher (U-H6). The StateFlow is already
    // updated synchronously, so the UI is immediate; this only guards the
    // file backup.
    private val persistMutex = Mutex()

    private val _tasks = MutableStateFlow<List<ScheduledTask>>(emptyList())
    val tasks: StateFlow<List<ScheduledTask>> = _tasks.asStateFlow()

    // One-shot error surface: a schedule() failure (invalid weekdays, missing
    // time, WorkManager enqueue exception) is written here and displayed by
    // the Schedule screen, then cleared via consumeScheduleError(). Previously
    // these failures were swallowed by bare runCatching — the task stayed
    // enabled in the UI but never fired and nobody was told why.
    private val _scheduleErrors = MutableStateFlow<String?>(null)
    val scheduleErrors: StateFlow<String?> = _scheduleErrors.asStateFlow()

    fun consumeScheduleError() {
        _scheduleErrors.value = null
    }

    private val loadJob = viewModelScope.launch(Dispatchers.IO) {
        runCatching {
            val loaded = loadOrSeed()
            persistMutex.withLock {
                if (_tasks.value.isEmpty()) {
                    _tasks.value = loaded
                } else {
                    val existingIds = _tasks.value.map { it.id }.toSet()
                    _tasks.value = _tasks.value + loaded.filter { it.id !in existingIds }
                }
            }
        }.onFailure { Log.e(TAG, "loadJob failed: ${it.message}", it) }
    }

    // STARTUP RE-ARM (schedule-not-working fix): re-enqueue every enabled task
    // after load. WorkManager cancels ALL of an app's jobs when the app is
    // force-stopped (or when the user clears the app from Recents on OEM
    // ROMs), but scheduled_tasks.json still says enabled — so the UI showed
    // "ACTIVE" while no WorkManager work existed and the task never fired
    // again. The re-arm is idempotent: REPLACE/UPDATE policies just refresh
    // the existing chain link with the same next-occurrence delay. Also heals
    // a dead re-arm chain if a link ever failed to enqueue.
    init {
        viewModelScope.launch(Dispatchers.IO) {
            loadJob.join()
            for (t in _tasks.value.filter { it.enabled }) {
                runCatching { schedule(t) }
                    .onSuccess { Log.i(TAG, "startup re-arm OK: ${t.id} (${t.scheduleKind})") }
                    .onFailure {
                        Log.e(TAG, "startup re-arm FAILED for ${t.id}: ${it.message}", it)
                        _scheduleErrors.value = "Failed to re-arm '${t.title}': ${it.message}"
                    }
            }
        }
    }

    fun create(task: ScheduledTask) {
        Log.i(TAG, "Creating new scheduled task: ID=${task.id}, title='${task.title}'")
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                loadJob.join()
                _tasks.value = listOf(task) + _tasks.value.filter { it.id != task.id }
                persist()
                if (task.enabled) {
                    Log.d(TAG, "Task ${task.id} is enabled; scheduling now")
                    runCatching { schedule(task) }
                        .onFailure {
                            Log.e(TAG, "create: schedule failed: ${it.message}", it)
                            _scheduleErrors.value = "Failed to schedule '${task.title}': ${it.message}"
                        }
                }
            }.onFailure { Log.e(TAG, "create task failed: ${it.message}", it) }
        }
    }

    /** Update an existing task in-place (title, prompt, schedule, enabled). */
    fun update(updated: ScheduledTask) {
        Log.i(TAG, "Updating scheduled task: ID=${updated.id}, title='${updated.title}'")
        viewModelScope.launch(Dispatchers.IO) {
            loadJob.join()
            _tasks.update { list -> list.map { if (it.id == updated.id) updated else it } }
            persist()
            // Reschedule if enabled, cancel if newly disabled.
            if (updated.enabled) {
                Log.d(TAG, "Task ${updated.id} is enabled; scheduling/updating schedule")
                runCatching { schedule(updated) }
                    .onFailure {
                        Log.e(TAG, "update: schedule failed: ${it.message}", it)
                        _scheduleErrors.value = "Failed to schedule '${updated.title}': ${it.message}"
                    }
            } else {
                Log.d(TAG, "Task ${updated.id} is disabled; cancelling schedule")
                runCatching { ScheduledTaskWorker.cancel(ctx, updated.id) }
            }
        }
    }

    fun toggle(id: String) {
        Log.i(TAG, "Toggling scheduled task: ID=$id")
        viewModelScope.launch(Dispatchers.IO) {
            loadJob.join()
            var newlyEnabledTask: ScheduledTask? = null
            var disabledTaskId: String? = null
            _tasks.update { list ->
                list.map {
                    if (it.id == id) {
                        val updated = it.copy(enabled = !it.enabled)
                        Log.d(TAG, "Task $id toggled state. New enabled: ${updated.enabled}")
                        if (updated.enabled) {
                            newlyEnabledTask = updated
                        } else {
                            disabledTaskId = updated.id
                        }
                        updated
                    } else {
                        it
                    }
                }
            }
            newlyEnabledTask?.let { enabledTask ->
                runCatching { schedule(enabledTask) }
                    .onFailure { e ->
                        Log.e(TAG, "toggle: schedule failed: ${e.message}", e)
                        _scheduleErrors.value = "Failed to schedule '${enabledTask.title}': ${e.message}"
                    }
            }
            disabledTaskId?.let { runCatching { ScheduledTaskWorker.cancel(ctx, it) } }
            persist()
        }
    }

    fun delete(id: String) {
        Log.i(TAG, "Deleting scheduled task: ID=$id")
        viewModelScope.launch(Dispatchers.IO) {
            loadJob.join()
            ScheduledTaskWorker.cancel(ctx, id)
            _tasks.update { list -> list.filterNot { it.id == id } }
            persist()
        }
    }

    /**
     * Update run stats (lastRunAt, nextRunAt, runCount) after a task fires.
     *
     * `suspend` so the caller (`ScheduledTaskWorker`, wired by Task 1) can
     * invoke it from its own coroutine scope without forcing a nested
     * viewModelScope.launch on every fire (U-C4). Persisted so the stats
     * survive app restarts.
     */
    suspend fun recordRun(id: String, nextRunAt: Long?) {
        Log.i(TAG, "Recording execution run for task ID=$id. Next run scheduled at $nextRunAt")
        _tasks.update { tasks ->
            tasks.map {
                if (it.id == id) {
                    it.copy(
                        lastRunAt = System.currentTimeMillis(),
                        nextRunAt = nextRunAt,
                        runCount = it.runCount + 1
                    )
                } else {
                    it
                }
            }
        }
        persist()
    }

    /** Enqueue WorkManager work for a task. Throws when the schedule is invalid
     *  or enqueueing fails — callers surface the message via [_scheduleErrors].
     *  (A schedule that can never fire is worse than a loud error: previously
     *  a WEEKLY task with no days or a blank time was silently accepted by the
     *  worker defaults — e.g. blank time silently became 09:00 — so the task
     *  fired at the wrong time or, with dead weekdays, never fired at all.) */
    private fun schedule(t: ScheduledTask) {
        Log.d(TAG, "Scheduling task ${t.id} (kind: ${t.scheduleKind})")
        when (t.scheduleKind) {
            ScheduleKind.INTERVAL -> {
                val minutes = (t.intervalMinutes ?: 60).toLong().coerceAtLeast(15)
                ScheduledTaskWorker.scheduleInterval(
                    ctx,
                    t.id,
                    t.title,
                    t.prompt,
                    minutes,
                    onlyWhenScreenOn = t.onlyWhenScreenOn,
                    quietStart = t.quietHoursStart,
                    quietEnd = t.quietHoursEnd,
                )
            }
            ScheduleKind.WEEKLY -> {
                require(t.weekdays.any { it in 1..7 }) {
                    "no valid weekday selected for weekly task"
                }
                require(t.timeOfDay.isNotBlank()) { "no time set (HH:mm)" }
                ScheduledTaskWorker.scheduleWeekly(
                    ctx, t.id, t.title, t.prompt, t.weekdays, t.timeOfDay,
                    onlyWhenScreenOn = t.onlyWhenScreenOn,
                    quietStart = t.quietHoursStart,
                    quietEnd = t.quietHoursEnd,
                )
            }
            ScheduleKind.WEEKDAY -> {
                require(t.timeOfDay.isNotBlank()) { "no time set (HH:mm)" }
                // Mon-Fri (2..6) at the specified time
                ScheduledTaskWorker.scheduleWeekly(
                    ctx, t.id, t.title, t.prompt, setOf(2, 3, 4, 5, 6), t.timeOfDay,
                    onlyWhenScreenOn = t.onlyWhenScreenOn,
                    quietStart = t.quietHoursStart,
                    quietEnd = t.quietHoursEnd,
                )
            }
        }
    }

    // ---- Persistence ----
    // Tasks are serialized to filesDir/scheduled_tasks.json so they survive
    // app restarts. Previously the list was in-memory only (seeded fresh on
    // every launch), so any task the user created/edited/deleted was lost on
    // restart and the seed list reappeared.

    private fun loadOrSeed(): List<ScheduledTask> {
        val file = storeFile
        if (!file.exists()) {
            Log.d(TAG, "Durable task storage file not found. Seeding initial scheduled tasks.")
            return seed()
        }
        return runCatching {
            val content = file.readText()
            val tasks = json.decodeFromString(serializer, content)
            val migrated = migrateSeedPrompts(tasks)
            if (migrated != tasks) {
                file.writeText(json.encodeToString(serializer, migrated))
            }
            Log.d(TAG, "Successfully loaded ${tasks.size} tasks from storage file.")
            migrated
        }.getOrElse {
            Log.e(TAG, "Error loading tasks from file, seeding defaults instead: ${it.message}", it)
            seed()
        }
    }

    /**
     * Rewrites prompts that still carry the OLD seed text (persisted before the
     * device_stats / read_notifications tools existed) to their tool-direct
     * versions. Only exact legacy strings are matched — anything the user
     * edited is left untouched.
     */
    private fun migrateSeedPrompts(tasks: List<ScheduledTask>): List<ScheduledTask> {
        var migrated = 0
        val out = tasks.map { t ->
            LEGACY_SEED_PROMPTS[t.prompt]?.let { new ->
                migrated++
                t.copy(prompt = new)
            } ?: t
        }
        if (migrated > 0) {
            Log.i(TAG, "Migrated $migrated legacy seed prompt(s) to tool-direct versions.")
        }
        return out
    }

    private fun persist() {
        // Capture the list snapshot BEFORE launching the IO write — otherwise
        // a rapid sequence of edits (create, update, delete) could each read
        // a different _tasks.value by the time the IO dispatcher runs the
        // write, and the last writer would win with a stale view. The
        // StateFlow is already updated synchronously, so the UI is immediate;
        // this file is just the durable backup. The persistMutex (U-H6)
        // serializes the writes so two concurrent updates can't interleave.
        val snapshot = _tasks.value
        val file = storeFile
        viewModelScope.launch(Dispatchers.IO) {
            persistMutex.withLock {
                runCatching {
                    val encoded = json.encodeToString(serializer, snapshot)
                    val tmp = File(file.parentFile, "scheduled_tasks.json.${java.util.UUID.randomUUID()}.tmp")
                    tmp.writeText(encoded)
                    if (!tmp.renameTo(file)) {
                        file.writeText(encoded)
                        tmp.delete()
                    }
                    Log.d(TAG, "Persisted ${snapshot.size} tasks to storage file.")
                }.onFailure {
                    Log.e(TAG, "Failed to persist tasks to storage file: ${it.message}", it)
                }
            }
        }
    }

    private fun seed(): List<ScheduledTask> {
        // Seed all tasks with enabled = false (U-M12) so the very first launch
        // doesn't immediately start scheduling background work the user didn't
        // opt into. The user can flip the toggle per task after reviewing the
        // prompt directive.
        return listOf(
            ScheduledTask(
                id = UUID.randomUUID().toString().take(8),
                title = "Wednesday Reddit budget travel digest",
                scheduleKind = ScheduleKind.WEEKLY,
                weekdays = setOf(4), // Calendar.WEDNESDAY = 4 (Sun=1)
                timeOfDay = "10:00",
                enabled = false,
                prompt = "Open Reddit, search 'budget travel tips', summarize the top 3 posts.",
                runCount = 0,
            ),
            ScheduledTask(
                id = UUID.randomUUID().toString().take(8),
                title = "Every weekday 9:00 morning briefing",
                scheduleKind = ScheduleKind.WEEKDAY,
                timeOfDay = "09:00",
                enabled = false,
                prompt = "Use the read_notifications tool to list the currently active notifications and summarize the 5 most important items. Do NOT open any app or navigate the UI.",
                runCount = 0,
            ),
            ScheduledTask(
                id = UUID.randomUUID().toString().take(8),
                title = "Hourly battery + storage snapshot",
                scheduleKind = ScheduleKind.INTERVAL,
                intervalMinutes = 60,
                timeOfDay = "",
                enabled = false,
                prompt = "Use the device_stats tool to read the battery level, charging state, storage usage and RAM, then log a one-line summary to memory. Do NOT open any app or navigate the UI.",
                runCount = 0,
            ),
        )
    }

    companion object {
        private const val TAG = "ScheduleViewModel"

        /** Legacy seed prompt text → tool-direct replacement (see [migrateSeedPrompts]). */
        private val LEGACY_SEED_PROMPTS = mapOf(
            "Take a screenshot of the home screen and log the current battery + storage usage to memory." to
                "Use the device_stats tool to read the battery level, charging state, storage usage and RAM, then log a one-line summary to memory. Do NOT open any app or navigate the UI.",
            "Read the previous day's notifications and summarize the 5 most important items." to
                "Use the read_notifications tool to list the currently active notifications and summarize the 5 most important items. Do NOT open any app or navigate the UI.",
        )
    }
}
