package com.manticlaw.app.ui.diagnostics

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manticlaw.app.accessibility.AccessibilityDiagnostics
import com.manticlaw.app.accessibility.AccessibilityMetrics
import com.manticlaw.app.data.llm.UnifiedLlmClient
import com.manticlaw.app.guardrail.SecurityAuditLogger
import com.manticlaw.app.litert.DelegateManager
import com.manticlaw.app.litert.InferenceScheduler
import com.manticlaw.app.litert.ModelManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val accessibilityMetrics: AccessibilityMetrics,
    private val accessibilityDiagnostics: AccessibilityDiagnostics,
    private val inferenceScheduler: InferenceScheduler,
    private val modelManager: ModelManager,
    private val delegateManager: DelegateManager,
    private val unifiedLlmClient: UnifiedLlmClient,
    private val trajectoryWriter: com.manticlaw.app.agent.TrajectoryWriter,
    private val benchmarkRunner: com.manticlaw.app.agent.BenchmarkRunner,
) : ViewModel() {

    companion object {
        private const val TAG = "DiagnosticsViewModel"
    }

    private val _trajectories = MutableStateFlow<List<com.manticlaw.app.agent.TrajectoryWriter.TrajectoryMeta>>(
        emptyList()
    )
    val trajectories: StateFlow<List<com.manticlaw.app.agent.TrajectoryWriter.TrajectoryMeta>> = _trajectories.asStateFlow()

    private val _benchmarkResult = MutableStateFlow<com.manticlaw.app.agent.BenchmarkResult?>(null)
    val benchmarkResult: StateFlow<com.manticlaw.app.agent.BenchmarkResult?> = _benchmarkResult.asStateFlow()

    private val _isBenchmarkRunning = MutableStateFlow(false)
    val isBenchmarkRunning: StateFlow<Boolean> = _isBenchmarkRunning.asStateFlow()

    val metricsSnapshot: StateFlow<AccessibilityMetrics.Snapshot> = accessibilityMetrics.lastSnapshot

    val serviceState: StateFlow<AccessibilityDiagnostics.ServiceState> = accessibilityDiagnostics.serviceState

    val schedulerStats: StateFlow<Map<String, InferenceScheduler.ModelStats>> = inferenceScheduler.stats
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val failoverEvents: StateFlow<List<String>> = unifiedLlmClient.failoverEvents
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val isLiteRtAvailable: Boolean = delegateManager.selectThreadCount() > 0

    private val _downloadedModels = MutableStateFlow<List<String>>(emptyList())
    val downloadedModels: StateFlow<List<String>> = _downloadedModels.asStateFlow()

    private val _auditEvents = MutableStateFlow<List<SecurityAuditLogger.AuditEvent>>(emptyList())
    val auditEvents: StateFlow<List<SecurityAuditLogger.AuditEvent>> = _auditEvents.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val dir = File(ctx.filesDir, "litert_models")
                val models = dir.listFiles()?.map { it.name } ?: emptyList()
                val events = SecurityAuditLogger.getEvents(ctx)
                _downloadedModels.value = models
                _auditEvents.value = events
                _trajectories.value = trajectoryWriter.listTrajectories()
            }
        }
    }

    fun deleteTrajectory(sessionId: String) {
        viewModelScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                trajectoryWriter.deleteTrajectory(sessionId)
                _trajectories.value = trajectoryWriter.listTrajectories()
            }
        }
    }

    fun unloadAllModels() {
        Log.i(TAG, "Unloading all LiteRT models")
        modelManager.clearCache()
        refresh()
    }

    fun clearModelCache() {
        Log.i(TAG, "Clearing LiteRT model cache")
        modelManager.clearCache()
        refresh()
    }

    fun clearMetrics() {
        accessibilityMetrics.reset()
    }

    fun runBenchmarkTask(goal: String, expectedText: String, expectedElement: String) {
        viewModelScope.launch {
            _isBenchmarkRunning.value = true
            val milestones = mutableListOf<com.manticlaw.app.agent.TaskMilestone>()
            if (expectedText.isNotBlank()) {
                milestones.add(
                    com.manticlaw.app.agent.TaskMilestone(
                        description = "Screen contains text: '$expectedText'",
                        checkType = com.manticlaw.app.agent.MilestoneCheckType.OCR_TEXT,
                        expectedValue = expectedText
                    )
                )
            }
            if (expectedElement.isNotBlank()) {
                milestones.add(
                    com.manticlaw.app.agent.TaskMilestone(
                        description = "Accessibility tree contains element: '$expectedElement'",
                        checkType = com.manticlaw.app.agent.MilestoneCheckType.ELEMENT_PRESENT,
                        expectedValue = expectedElement
                    )
                )
            }
            if (milestones.isEmpty()) {
                milestones.add(
                    com.manticlaw.app.agent.TaskMilestone(
                        description = "Screen verified for goal: '$goal'",
                        checkType = com.manticlaw.app.agent.MilestoneCheckType.SCREEN_CONTAINS,
                        expectedValue = goal.take(20)
                    )
                )
            }

            val task = com.manticlaw.app.agent.BenchmarkTask(
                id = java.util.UUID.randomUUID().toString(),
                goal = goal,
                milestones = milestones
            )

            val start = System.currentTimeMillis()
            val result = benchmarkRunner.evaluateMilestones(
                task,
                durationMs = System.currentTimeMillis() - start,
                stepCount = 1
            )
            _benchmarkResult.value = result
            _isBenchmarkRunning.value = false
        }
    }

    fun clearBenchmarkResult() {
        _benchmarkResult.value = null
    }
}
