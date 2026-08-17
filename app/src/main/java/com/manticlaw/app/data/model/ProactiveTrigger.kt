package com.manticlaw.app.data.model

import kotlinx.serialization.Serializable

/**
 * Trigger condition types for autonomous mobile agents (ClawMate style).
 */
@Serializable
enum class TriggerCondition {
    TIME_SCHEDULE,          // WorkManager scheduled periodic work (e.g. daily 8 AM)
    APP_OPENED,             // BroadcastReceiver on package launch
    NOTIFICATION_KEYWORD,   // Notification listener keyword match (e.g. "OTP", "Verification")
    BATTERY_LOW,            // BroadcastReceiver on battery low (< 20%)
    SCREEN_ON               // BroadcastReceiver on screen unlock
}

/**
 * Domain model for proactive automation triggers.
 */
@Serializable
data class ProactiveTrigger(
    val id: String,
    val name: String,
    val description: String,
    val condition: TriggerCondition,
    val conditionParams: Map<String, String> = emptyMap(), // e.g. {"cron": "0 8 * * *"} or {"keyword": "OTP"}
    val goalTemplate: String,                              // e.g. "Check calendar and book cab if meeting before 9 AM"
    val enabled: Boolean = true,
    val requiresConfirmation: Boolean = true,              // Show confirmation notification before running
    val autoExecute: Boolean = false,                      // If true and confirmation disabled, runs autonomously
    val createdAt: Long,
    val lastFiredAt: Long? = null,
)
