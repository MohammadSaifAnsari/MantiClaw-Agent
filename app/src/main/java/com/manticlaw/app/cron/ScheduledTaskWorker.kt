package com.manticlaw.app.cron

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.manticlaw.app.R
import com.manticlaw.app.agent.AgentLoop
import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.data.session.SessionRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Executes a scheduled automation task. Mirrors the original Manticlaw
 * scheduled-automation feature: fires the task prompt into a fresh agent
 * session via the shared AgentLoop, then waits for the session to reach a
 * terminal state (DONE / FAILED / STOPPED) before returning Result.success().
 *
 * Works screen-on or screen-off — WorkManager handles deferred execution
 * under Doze if needed. When the agent session is running, the worker
 * promotes itself to a foreground service so the system doesn't kill the
 * process mid-task (Android 12+ enforces strict background execution).
 *
 * @HiltWorker annotation tells Hilt's WorkerFactory how to construct this
 * worker via the @AssistedFactory interface. Without it, WorkManager falls
 * back to the default WorkerFactory which requires a zero-arg constructor
 * (this class has none) and crashes with WorkerCreationException.
 */
@HiltWorker
class ScheduledTaskWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val agentLoop: AgentLoop,
    private val sessions: SessionRepository,
    private val scheduledTaskDao: com.manticlaw.app.data.local.ScheduledTaskDao,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        val title = inputData.getString(KEY_TASK_TITLE) ?: "Scheduled task"
        val prompt = inputData.getString(KEY_PROMPT) ?: return Result.failure()
        if (prompt.isBlank()) return Result.failure()

        // CRITICAL FIX (schedule not working — silent failures): this method
        // previously wrapped its whole body in
        // `runCatchingCancellable { ... }.getOrElse { Result.failure() }`.
        // The block's return VALUE was itself a Result, so the wrapper built
        // `Result.success(Result.failure(...))` — WorkManager only inspects
        // the OUTER Result and therefore saw SUCCESS for every error path:
        // guard-path failures (missing/blank input), exceptions in re-arming
        // or session creation, and the final .getOrElse fallback all reported
        // "completed fine" — no retry, no recordRun, no log for the user.
        // A task that crashed at fire time looked exactly like a task that
        // never fired. The body now uses plain returns + try/catch.
        try {
            return doWorkBody(taskId, title, prompt)
        } catch (e: CancellationException) {
            // WorkManager cancelled us — must propagate, not convert to failure.
            throw e
        } catch (e: Throwable) {
            Log.e("ScheduledTaskWorker", "ScheduledTaskWorker doWork failed with exception: ${e.message}", e)
            return Result.failure()
        }
    }

    private suspend fun doWorkBody(taskId: String, title: String, prompt: String): Result {

        // For weekly/weekday tasks: check if today is a target weekday before firing.
        // This guards against the 24h periodic re-firing on non-target days.
        val weekdaysStr = inputData.getString(KEY_WEEKDAYS)
        val timeOfDay = inputData.getString(KEY_TIME_OF_DAY)
        val isTimeOfDayTask = !weekdaysStr.isNullOrBlank() && !timeOfDay.isNullOrBlank()

        // CRON PATTERN: re-arm the next occurrence FIRST, before doing any
        // work. A periodic 24h request fires 24h after the previous run
        // COMPLETES, so the time-of-day drifts later by the task's runtime
        // every day and never re-syncs. The ping-pong unique names
        // (...$taskId / ...${taskId}_alt) let the next link REPLACE a
        // long-finished link without cancelling the currently-running one.
        if (isTimeOfDayTask && !isStopped) {
            val targetDays = weekdaysStr.split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..7 }
                .toSet()
            if (targetDays.isNotEmpty()) {
                rearmNextOccurrence(
                    taskId = taskId,
                    title = title,
                    prompt = prompt,
                    weekdays = targetDays,
                    timeOfDay = timeOfDay,
                    chainAlt = inputData.getBoolean(KEY_CHAIN_ALT, false),
                    onlyWhenScreenOn = inputData.getBoolean(KEY_ONLY_WHEN_SCREEN_ON, false),
                    quietStart = inputData.getString(KEY_QUIET_START) ?: "",
                    quietEnd = inputData.getString(KEY_QUIET_END) ?: "",
                )
            }
        }

        if (!weekdaysStr.isNullOrBlank()) {
            val today = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK)
            // A-M5 FIX: filter out invalid weekday values (outside 1..7) so a
            // malformed schedule can't silently skip execution forever. The
            // previous `today !in targetDays` check matched `0` and `8` as
            // "not today" for every real day, so a typo'd weekday string
            // (e.g. "0,8" from a corrupt DB write) produced a task that never
            // fired AND never reported an error. If filtering leaves the set
            // empty, fail loud with a descriptive error so the user can re-arm.
            val targetDays = weekdaysStr.split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 1..7 }
                .toSet()
            if (targetDays.isEmpty()) {
                Log.w("ScheduledTaskWorker", "Task $taskId has no valid weekdays (raw=$weekdaysStr) — failing loud.")
                return Result.failure(workDataOf(KEY_TASK_ID to taskId, "error" to "invalid weekdays"))
            }
            if (today !in targetDays) {
                // Not a target weekday — skip this run; the re-armed link
                // above targets the next valid day.
                return Result.success(workDataOf(KEY_TASK_ID to taskId, "skipped" to true))
            }
        }

        // ---- Safety guards: screen-on-only + quiet hours ----
        // Time-of-day tasks defer via a one-shot re-enqueue with the computed
        // delay. Returning Result.retry() here was broken: exponential backoff
        // from 30s exhausts WorkManager's retry budget within minutes of an
        // 8-hour quiet window / overnight screen-off, marking the run FAILED
        // and losing the slot entirely. Interval tasks just return success —
        // their next period (>= 15 min) is the natural re-attempt.
        val onlyWhenScreenOn = inputData.getBoolean(KEY_ONLY_WHEN_SCREEN_ON, false)
        if (onlyWhenScreenOn && !isScreenOn(applicationContext)) {
            if (isTimeOfDayTask) {
                Log.i("ScheduledTaskWorker", "Task $taskId deferred (screen off) — one-shot re-enqueue in 15 min")
                deferAsOneShot(15 * 60_000L)
                return Result.success(workDataOf(KEY_TASK_ID to taskId, "deferred" to "screen_off"))
            }
            Log.i("ScheduledTaskWorker", "Task $taskId skipped: screen off (interval task).")
            return Result.success(workDataOf(KEY_TASK_ID to taskId, "skipped" to "screen_off"))
        }
        // Quiet hours: if the current time falls inside the configured window,
        // defer until the window ends. Format "HH:mm".
        val quietStart = inputData.getString(KEY_QUIET_START) ?: ""
        val quietEnd = inputData.getString(KEY_QUIET_END) ?: ""
        if (quietStart.isNotBlank() && quietEnd.isNotBlank() && isInQuietHours(quietStart, quietEnd)) {
            if (isTimeOfDayTask) {
                val delayMs = millisUntilTimeOfDay(quietEnd)
                Log.i(
                    "ScheduledTaskWorker",
                    "Task $taskId deferred (quiet hours $quietStart-$quietEnd) — one-shot re-enqueue in ${delayMs / 60000} min"
                )
                deferAsOneShot(delayMs)
                return Result.success(workDataOf(KEY_TASK_ID to taskId, "deferred" to "quiet_hours"))
            }
            Log.i("ScheduledTaskWorker", "Task $taskId skipped: quiet hours (interval task).")
            return Result.success(workDataOf(KEY_TASK_ID to taskId, "skipped" to "quiet_hours"))
        }

        // Promote to a foreground service for the duration of the agent run so
        // Android 12+ doesn't kill the process mid-task. The notification uses
        // IMPORTANCE_LOW so it doesn't buzz the user.
        // A-H4 FIX: use runCatchingCancellable — setForeground is suspend, and
        // a swallowed CancellationException would mask WorkManager cancellation.
        runCatchingCancellable {
            setForeground(buildForegroundInfo(title))
        }.onFailure {
            // Foreground promotion can fail on Android 12+ if the app is in
            // background and the WorkManager is restricted. We log + continue
            // — the agent session may still complete before the system kills us.
            Log.w("ScheduledTaskWorker", "Foreground promotion failed: ${it.message}")
        }

        // Cleanup scheduled sessions step skipped

        // Create a fresh session and dispatch the prompt to the shared execution core.
        // Deterministic id keyed on the WorkRequest UUID: a WorkManager retry
        // of this request reuses the session instead of leaking a duplicate
        // "[Scheduled] ..." session per retry attempt.
                val session = sessions.create("[Scheduled] $title", "sched-$id")
        // FIRE-VISIBILITY FIX: post a start notification so the user can see
        // the task actually fired (and find its session) even when the app is
        // in the background. Without this, a silently-failing or silently-run
        // task was indistinguishable from one that never fired.
        postTaskNotification(
            applicationContext,
            "Scheduled task started",
            "$title — session sched-$id",
        )
        // SCHEDULED-TASK WINDOW: the worker polls for 10 minutes, so the agent
        // session must reach a terminal state BEFORE the poll window closes —
        // otherwise the poll times out and the worker retries a task that
        // actually finished. The default 6-min session timeout is therefore
        // raised to 9 min for scheduled runs (still under the 10-min poll).
        agentLoop.start(session, prompt, timeoutMs = SCHEDULED_SESSION_TIMEOUT_MS)

        // Wait up to 10 minutes for the session to reach a terminal state.
        // Poll interval = 5s (down from 2s) to halve DB load; agent sessions
        // take minutes, not seconds, so 5s is plenty responsive.
        val sessionId = session.id
        var finalStatus: com.manticlaw.app.data.model.SessionStatus? = null
        var deletedSession = false
        withTimeoutOrNull(10 * 60 * 1000L) {
            while (true) {
                if (isStopped) break // WorkManager cancellation requested
                val s = sessions.getById(sessionId)
                // A-M4 FIX: break on a deleted session (s == null). The previous
                // form only checked `s?.status`, so a session deleted mid-run
                // (e.g. via SessionRepository.delete() from the Sessions UI)
                // would leave `status == null`, fall through to the 5s sleep,
                // and spin for the full 10-min timeout before retrying forever.
                // Treating a missing session as terminal matches the user's
                // intent (they deleted it) and avoids wasting WorkManager
                // retry budget on a phantom session.
                if (s == null) {
                    Log.i("ScheduledTaskWorker", "Task $sessionId session was deleted — stopping poll.")
                    deletedSession = true
                    break
                }
                val status = s.status
                if (status == com.manticlaw.app.data.model.SessionStatus.DONE ||
                    status == com.manticlaw.app.data.model.SessionStatus.FAILED ||
                    status == com.manticlaw.app.data.model.SessionStatus.STOPPED
                ) {
                    finalStatus = status
                    break
                }
                kotlinx.coroutines.delay(5000)
            }
        }

        // If the session never reached a terminal state (timeout fired, or
        // WorkManager cancelled us), check isStopped to distinguish cancellation
        // from timeout. For cancellation, return success() to avoid resurrecting
        // the cancelled work. For timeout, return retry() so WorkManager re-attempts.
        //
        // We DO return Result.success() for terminal states (DONE / FAILED /
        // STOPPED) — even FAILED — because retrying a session that failed
        // due to a bad prompt or a missing permission will just fail again.
        // The user can manually re-trigger from the Sessions screen.
        //
        // CRITICAL FIX (schedule not working): if the worker was cancelled
        // (isStopped) but the agent session never reached a terminal state,
        // explicitly STOP the agent loop. AgentLoop.start() launches on its
        // OWN scope (CoroutineScope(SupervisorJob() + Dispatchers.Default)),
        // NOT the worker's coroutine scope — so WorkManager cancellation
        // doesn't propagate to the agent. Without this stop() call, the
        // agent keeps running in the background after the worker is gone,
        // with no foreground service to protect it → the system eventually
        // kills the process, the session never reaches a terminal state,
        // and recordRun is never called. From the user's perspective:
        // "scheduled tasks don't fire" (or fire but produce no visible result).
        return when {
            deletedSession -> {
                // DELETED-SESSION TERMINAL: the user deleted the session while
                // the task ran — that is a deliberate cancellation, NOT a
                // failure to retry. Previously this fell into the
                // `finalStatus == null` branch, which called agentLoop.stop()
                // and Result.retry() up to 3 times — and each retry re-created
                // the session via the deterministic id, RESURRECTING the
                // session the user just deleted and re-running the task.
                Log.i("ScheduledTaskWorker", "Task $sessionId session deleted by user — returning success (no retry).")
                Result.success(workDataOf(KEY_TASK_ID to taskId, "deleted" to true))
            }
            finalStatus == null && isStopped -> {
                Log.i(
                    "ScheduledTaskWorker",
                    "Task $sessionId cancelled by WorkManager — stopping agent + returning success()"
                )
                runCatchingCancellable { agentLoop.stop(sessionId) }
                Result.success()
            }
            finalStatus == null -> {
                Log.w(
                    "ScheduledTaskWorker",
                    "Task $sessionId did not reach a terminal state (attempt ${runAttemptCount + 1}) — stopping agent"
                )
                runCatchingCancellable { agentLoop.stop(sessionId) }
                if (runAttemptCount >= 3) {
                    Log.w(
                        "ScheduledTaskWorker",
                        "Task $sessionId reached max retry attempts (3) — failing without retry"
                    )
                    Result.failure()
                } else {
                    Result.retry()
                }
            }
            else -> {
                recordTaskRunStats(taskId)
                postTaskNotification(
                    applicationContext,
                    "Scheduled task finished",
                    "$title — $finalStatus",
                )
                Result.success(
                    workDataOf(
                        KEY_TASK_ID to taskId,
                        "session_id" to sessionId,
                        "completed" to true,
                        "final_status" to finalStatus.name,
                    )
                )
            }
        }
    }

    /**
     * Build a [ForegroundInfo] for this worker. Uses the agent foreground-service
     * notification channel so the user sees "scheduled task running" alongside
     * the live agent status pill.
     */
    private fun buildForegroundInfo(title: String): ForegroundInfo {
        val notification: Notification = androidx.core.app.NotificationCompat.Builder(
            applicationContext,
            "agent.fg",
        )
            .setContentTitle(title)
            .setContentText(applicationContext.getString(R.string.fg_service_running))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    /**
     * Re-enqueue this exact work as a one-shot after [delayMs] under the
     * `_defer` unique name. Used by the screen-off / quiet-hours guards for
     * time-of-day tasks — see doWork for why Result.retry() is wrong there.
     */
    private fun deferAsOneShot(delayMs: Long) {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return
        val req = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
            .setInputData(inputData)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            "$WORK_PREFIX${taskId}_defer",
            ExistingWorkPolicy.REPLACE,
            req,
        )
    }

    /** Arm the next occurrence of a time-of-day task (see the CRON PATTERN note in doWork). */
    private fun rearmNextOccurrence(
        taskId: String,
        title: String,
        prompt: String,
        weekdays: Set<Int>,
        timeOfDay: String,
        chainAlt: Boolean,
        onlyWhenScreenOn: Boolean,
        quietStart: String,
        quietEnd: String,
    ) {
        val delayMs = computeDelayToNext(weekdays, timeOfDay) ?: return
        val nextAlt = !chainAlt
        val data = workDataOf(
            KEY_TASK_ID to taskId,
            KEY_TASK_TITLE to title,
            KEY_PROMPT to prompt,
            KEY_WEEKDAYS to weekdays.joinToString(","),
            KEY_TIME_OF_DAY to timeOfDay,
            KEY_CHAIN_ALT to nextAlt,
            KEY_ONLY_WHEN_SCREEN_ON to onlyWhenScreenOn,
            KEY_QUIET_START to quietStart,
            KEY_QUIET_END to quietEnd,
        )
        val req = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
            .setInputData(data)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            if (nextAlt) "$WORK_PREFIX${taskId}_alt" else "$WORK_PREFIX$taskId",
            ExistingWorkPolicy.REPLACE,
            req,
        )
    }

    /** Update run stats (Room single source of truth + legacy JSON file). */
    private suspend fun recordTaskRunStats(taskId: String) {
        val now = System.currentTimeMillis()
        // Injected DAO — not DatabaseProvider(ctx).db, which built a second,
        // never-closed Room connection on every run.
        // runCatchingCancellable (not runCatching): recordRun is a suspend DAO
        // call — a plain runCatching would swallow WorkManager cancellation.
        runCatchingCancellable {
            scheduledTaskDao.recordRun(taskId, now)
        }.onFailure {
            Log.w("ScheduledTaskWorker", "Failed to update Room scheduled task stats: ${it.message}")
        }
        val ctx = applicationContext
        try {
            val file = File(ctx.filesDir, "scheduled_tasks.json")
            if (!file.exists()) return
            val json = kotlinx.serialization.json.Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
            val text = file.readText()
            val tasks = json.decodeFromString<List<com.manticlaw.app.data.model.ScheduledTask>>(text)
            val updated = tasks.map { t ->
                if (t.id == taskId) {
                    t.copy(lastRunAt = now, runCount = t.runCount + 1)
                } else {
                    t
                }
            }
            val encoded = json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(
                    com.manticlaw.app.data.model.ScheduledTask.serializer()
                ),
                updated
            )
            val tmpFile = File(ctx.filesDir, "scheduled_tasks.json.${java.util.UUID.randomUUID()}.tmp")
            tmpFile.writeText(encoded)
            if (!tmpFile.renameTo(file)) {
                file.writeText(encoded)
                tmpFile.delete()
            }
        } catch (e: Exception) {
            Log.w("ScheduledTaskWorker", "Failed to record task run stats: ${e.message}")
        }
    }

    companion object {
        const val KEY_TASK_ID = "task.id"
        const val KEY_TASK_TITLE = "task.title"
        const val KEY_PROMPT = "task.prompt"
        const val KEY_WEEKDAYS = "task.weekdays"
        const val KEY_TIME_OF_DAY = "task.time_of_day"
        const val KEY_ONLY_WHEN_SCREEN_ON = "task.only_screen_on"
        const val KEY_QUIET_START = "task.quiet_start"
        const val KEY_QUIET_END = "task.quiet_end"
        const val KEY_CHAIN_ALT = "task.chain_alt"
        const val WORK_PREFIX = "manticlaw_scheduled_"
        private const val NOTIFICATION_ID = 4242
        private const val TASK_NOTIFICATION_ID = 4243

        /** Agent session timeout for scheduled runs — must stay under the
         *  worker's 10-minute poll window so the session reaches a terminal
         *  state before the poll times out. */
        private const val SCHEDULED_SESSION_TIMEOUT_MS = 9 * 60 * 1000L

        /**
         * Best-effort user-visible notification for scheduled-task lifecycle
         * events (fired / finished). Uses the existing "agent.fg" channel
         * (IMPORTANCE_LOW — silent, no buzz). On Android 13+ the post is
         * silently dropped if POST_NOTIFICATIONS was denied — acceptable; the
         * notification is diagnostics, not the task itself.
         */
        private fun postTaskNotification(ctx: Context, title: String, text: String) {
            runCatching {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val notification = androidx.core.app.NotificationCompat.Builder(ctx, "agent.fg")
                    .setContentTitle(title)
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_menu_compass)
                    .setAutoCancel(true)
                    .build()
                nm.notify(TASK_NOTIFICATION_ID, notification)
            }.onFailure {
                Log.w("ScheduledTaskWorker", "Task notification failed: ${it.message}")
            }
        }

        /**
         * Check if the screen is currently on. Uses the power manager —
         * reliable across Android versions. Used by the onlyWhenScreenOn guard.
         */
        private fun isScreenOn(ctx: Context): Boolean {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            return pm.isInteractive
        }

        /** Millis from now until the given "HH:mm" wall-clock time (assumes it is ahead of us). */
        private fun millisUntilTimeOfDay(end: String): Long {
            val e = runCatching { java.time.LocalTime.parse(end) }.getOrNull()
                ?: return 15 * 60_000L
            val now = java.time.LocalTime.now()
            var deltaMs = java.time.Duration.between(now, e).toMillis()
            if (deltaMs < 0) deltaMs += 24L * 60 * 60 * 1000 // crossed midnight
            return deltaMs.coerceAtLeast(60_000L)
        }

        /**
         * Check if the current time falls inside the quiet-hours window.
         * Handles windows that span midnight (e.g. 23:00-07:00).
         */
        private fun isInQuietHours(start: String, end: String): Boolean {
            val now = java.time.LocalTime.now()
            val s = runCatching { java.time.LocalTime.parse(start) }.getOrNull() ?: return false
            val e = runCatching { java.time.LocalTime.parse(end) }.getOrNull() ?: return false
            return if (s <= e) {
                // EXCLUSIVE END: at exactly the end minute (e.g. 07:00) the
                // window has ended — the old inclusive `now in s..e` treated
                // 07:00 as still-quiet, deferring a task that was due to fire
                // at 07:00 by another minute.
                now >= s && now < e
            } else {
                // Window spans midnight (e.g. 23:00-07:00) — true if now >= s OR now < e.
                now >= s || now < e
            }
        }

        /**
         * Schedule (or replace) a periodic task.
         * @param intervalMinutes must be >= 15 (WorkManager minimum).
         */
        fun scheduleInterval(
            ctx: Context,
            taskId: String,
            title: String,
            prompt: String,
            intervalMinutes: Long,
            onlyWhenScreenOn: Boolean = false,
            quietStart: String = "",
            quietEnd: String = "",
        ) {
            val data = workDataOf(
                KEY_TASK_ID to taskId,
                KEY_TASK_TITLE to title,
                KEY_PROMPT to prompt,
                KEY_ONLY_WHEN_SCREEN_ON to onlyWhenScreenOn,
                KEY_QUIET_START to quietStart,
                KEY_QUIET_END to quietEnd,
            )
            val req = PeriodicWorkRequestBuilder<ScheduledTaskWorker>(
                intervalMinutes.coerceAtLeast(15),
                TimeUnit.MINUTES,
            )
                .setInputData(data)
                // Exponential backoff with a 30s floor. NOTE: WorkManager does
                // not cap this at 5 minutes — attempts continue doubling
                // (30s, 60s, 2m, 4m, ...) until the request succeeds or is
                // cancelled. Deferrals must NOT rely on retry(); see doWork.
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(false)
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build()
                )
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "$WORK_PREFIX$taskId",
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
            // A previous weekly schedule may have left the one-shot chain armed.
            WorkManager.getInstance(ctx).cancelUniqueWork("$WORK_PREFIX${taskId}_alt")
            WorkManager.getInstance(ctx).cancelUniqueWork("$WORK_PREFIX${taskId}_defer")
        }

        /**
         * Schedule a one-shot task to fire at a specific time-of-day on specific weekdays.
         * Uses a self-re-arming ONE-TIME chain (see the CRON PATTERN note in
         * doWork) so the fire time-of-day stays pinned instead of drifting by
         * the task's runtime every day, which a 24h PeriodicWorkRequest cannot
         * avoid (its period restarts after each run completes).
         *
         * @param weekdays Set of Calendar.DAY_OF_WEEK values (1=Sun ... 7=Sat). Empty = every day.
         * @param timeOfDay "HH:mm" 24-hour format.
         */
        fun scheduleWeekly(
            ctx: Context,
            taskId: String,
            title: String,
            prompt: String,
            weekdays: Set<Int>,
            timeOfDay: String,
            onlyWhenScreenOn: Boolean = false,
            quietStart: String = "",
            quietEnd: String = "",
        ) {
            // A-M5 FIX: validate weekdays at schedule time too — refuse to
            // enqueue work for a schedule that will never fire (e.g. weekdays
            // = {0, 8}). The doWork guard catches this at execution time, but
            // failing at schedule time gives the user immediate feedback and
            // avoids polluting the WorkManager queue with dead tasks.
            val delayMs = computeDelayToNext(weekdays, timeOfDay)
                ?: run {
                    Log.w("ScheduledTaskWorker", "scheduleWeekly: no valid weekdays in $weekdays — refusing to enqueue task $taskId.")
                    return
                }
            val weekdaysStr = weekdays.joinToString(",")

            val data = workDataOf(
                KEY_TASK_ID to taskId,
                KEY_TASK_TITLE to title,
                KEY_PROMPT to prompt,
                KEY_WEEKDAYS to weekdaysStr,
                KEY_TIME_OF_DAY to timeOfDay,
                KEY_CHAIN_ALT to false,
                KEY_ONLY_WHEN_SCREEN_ON to onlyWhenScreenOn,
                KEY_QUIET_START to quietStart,
                KEY_QUIET_END to quietEnd,
            )
            val req = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
                .setInputData(data)
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(false)
                        .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                        .build()
                )
                .build()
            // Same unique name as the legacy periodic request: REPLACE also
            // removes any old 24h periodic variant of this task.
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "$WORK_PREFIX$taskId",
                ExistingWorkPolicy.REPLACE,
                req,
            )
            // Drop any leftover chain link / deferral from a previous schedule.
            WorkManager.getInstance(ctx).cancelUniqueWork("$WORK_PREFIX${taskId}_alt")
            WorkManager.getInstance(ctx).cancelUniqueWork("$WORK_PREFIX${taskId}_defer")
        }

        fun scheduleOneShot(
            ctx: Context,
            taskId: String,
            title: String,
            prompt: String,
            delayMinutes: Long,
            onlyWhenScreenOn: Boolean = false,
            quietStart: String = "",
            quietEnd: String = "",
        ) {
            val data = workDataOf(
                KEY_TASK_ID to taskId,
                KEY_TASK_TITLE to title,
                KEY_PROMPT to prompt,
                KEY_ONLY_WHEN_SCREEN_ON to onlyWhenScreenOn,
                KEY_QUIET_START to quietStart,
                KEY_QUIET_END to quietEnd,
            )
            val req = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
                .setInputData(data)
                .setInitialDelay(delayMinutes.coerceAtLeast(1), TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            // Use enqueueUniqueWork with REPLACE policy — prevents duplicate
            // one-shot workers if the user re-arms the same task ID before the
            // first one fires.
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                "$WORK_PREFIX${taskId}_oneshot",
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }

        fun cancel(ctx: Context, taskId: String) {
            WorkManager.getInstance(ctx).cancelUniqueWork("$WORK_PREFIX$taskId")
            WorkManager.getInstance(ctx).cancelUniqueWork("$WORK_PREFIX${taskId}_alt")
            WorkManager.getInstance(ctx).cancelUniqueWork("$WORK_PREFIX${taskId}_defer")
            WorkManager.getInstance(ctx).cancelUniqueWork("$WORK_PREFIX${taskId}_oneshot")
        }

        /** Compute the delay (ms) from now to the next matching weekday + time-of-day.
         *
         * Returns null if [weekdays] contains no values in `1..7` — callers
         * should treat null as an invalid schedule and refuse to enqueue the
         * work request. (A-M5) */
        private fun computeDelayToNext(weekdays: Set<Int>, timeOfDay: String): Long? {
            val parts = timeOfDay.split(":")
            val targetHour = parts.getOrNull(0)?.toIntOrNull() ?: 9
            val targetMinute = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val now = Calendar.getInstance()
            val target = (now.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, targetHour)
                set(Calendar.MINUTE, targetMinute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            // If today's target time already passed, start from tomorrow.
            if (target.timeInMillis <= now.timeInMillis) {
                target.add(Calendar.DAY_OF_YEAR, 1)
            }
            // A-M5 FIX: filter out invalid weekday values (outside 1..7) so a
            // malformed schedule can't produce an infinite loop in the
            // day-by-day walk below — without this filter, `targetDays = {0, 8}`
            // would never match a real day and the while loop would walk 8
            // iterations before returning a delay to a non-matching day. If
            // filtering leaves the set empty, return null so callers can refuse
            // to schedule instead of silently scheduling for an arbitrary day.
            val days = if (weekdays.isEmpty()) {
                setOf(1, 2, 3, 4, 5, 6, 7)
            } else {
                weekdays.filter { it in 1..7 }.toSet()
            }
            if (days.isEmpty()) return null
            var iterations = 0
            while (target.get(Calendar.DAY_OF_WEEK) !in days && iterations < 8) {
                target.add(Calendar.DAY_OF_YEAR, 1)
                iterations++
            }
            return target.timeInMillis - now.timeInMillis
        }
    }
}

@dagger.assisted.AssistedFactory
interface ScheduledTaskWorkerFactory {
    fun create(appContext: Context, params: WorkerParameters): ScheduledTaskWorker
}
