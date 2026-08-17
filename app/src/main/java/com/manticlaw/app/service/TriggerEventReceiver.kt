package com.manticlaw.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.manticlaw.app.cron.ScheduledTaskWorker
import com.manticlaw.app.data.local.AppDatabase
import com.manticlaw.app.data.model.TriggerCondition
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Event-based broadcast receiver for proactive triggers (ClawMate style).
 * Listens for system events (battery low, screen on, etc.) and schedules corresponding agent tasks.
 */
@AndroidEntryPoint
class TriggerEventReceiver : BroadcastReceiver() {

    @Inject
    lateinit var db: AppDatabase

    companion object {
        private const val TAG = "TriggerEventReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d(TAG, "Received broadcast action: $action")

        val condition = when (action) {
            Intent.ACTION_BATTERY_LOW -> TriggerCondition.BATTERY_LOW
            Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> TriggerCondition.SCREEN_ON
            else -> null
        } ?: return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val dao = db.proactiveTriggerDao()
                val triggers = dao.getEnabledTriggers().filter { it.condition == condition.name }

                for (trigger in triggers) {
                    Log.i(TAG, "Proactive trigger fired: '${trigger.name}' for condition $condition")
                    dao.recordFired(trigger.id, System.currentTimeMillis())

                    val workRequest = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
                        .setInputData(
                            workDataOf(
                                "task_id" to trigger.id,
                                "task_title" to trigger.name,
                                "task_prompt" to trigger.goalTemplate,
                            )
                        )
                        .build()

                    WorkManager.getInstance(context).enqueue(workRequest)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed handling event trigger: ${e.message}", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
