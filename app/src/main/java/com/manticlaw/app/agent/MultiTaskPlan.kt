package com.manticlaw.app.agent

import kotlinx.serialization.Serializable

/**
 * A sub-task within a multi-task cross-app automation plan.
 * Inspired by MobiAgent's multi_task execution module.
 */
@Serializable
data class SubTask(
    val id: String,
    val goal: String,
    val targetApp: String? = null,              // Target Android package name (e.g. "com.taobao.taobao")
    val extractVars: List<String> = emptyList(), // Variables to extract from this task (e.g. ["cameraModel", "price"])
    val injectVars: List<String> = emptyList(),  // Variables from previous tasks to inject (e.g. ["cameraModel"])
    val isDone: Boolean = false,
    val extractedData: Map<String, String> = emptyMap(),
)

/**
 * Multi-Task Cross-App Execution Plan.
 *
 * Orchestrates multi-step tasks across multiple different applications with shared
 * variable passing between tasks (e.g. search in app A -> extract price -> send in app B).
 */
@Serializable
data class MultiTaskPlan(
    val sessionId: String,
    val overallGoal: String,
    val tasks: List<SubTask>,
    val sharedContext: Map<String, String> = emptyMap(),
) {
    fun isComplete(): Boolean = tasks.all { it.isDone }

    fun currentTask(): SubTask? = tasks.firstOrNull { !it.isDone }

    fun completedCount(): Int = tasks.count { it.isDone }
}
