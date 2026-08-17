package com.manticlaw.app.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity representing a scheduled task. Single source of truth for UI & WorkManager.
 */
@Entity(
    tableName = "scheduled_tasks",
    indices = [
        Index("scheduleKind"),
        Index("enabled"),
    ],
)
data class ScheduledTaskEntity(
    @PrimaryKey val id: String,
    val title: String,
    val scheduleKind: String,
    val intervalMinutes: Long,
    val weekdaysJson: String,
    val timeOfDay: String,
    val enabled: Boolean,
    val prompt: String,
    val lastRunAt: Long,
    val runCount: Int,
    val onlyWhenScreenOn: Boolean = false,
    val quietHoursStart: String = "",
    val quietHoursEnd: String = "",
)
