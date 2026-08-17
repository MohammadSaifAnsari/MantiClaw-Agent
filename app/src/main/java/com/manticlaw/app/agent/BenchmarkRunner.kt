package com.manticlaw.app.agent

import android.util.Log
import com.manticlaw.app.agent.tools.DeviceScheduler
import com.manticlaw.app.agent.tools.OcrTool
import com.manticlaw.app.service.ScreenCaptureService
import com.manticlaw.app.vision.VlmClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

enum class MilestoneCheckType {
    OCR_TEXT,         // screen OCR contains expectedValue string
    ELEMENT_PRESENT,  // accessibility tree has element with expectedValue text
    LLM_SEMANTIC,     // VLM confirms expectedValue description
    SCREEN_CONTAINS   // raw observation string contains expectedValue
}

data class TaskMilestone(
    val description: String,
    val checkType: MilestoneCheckType,
    val expectedValue: String,
)

data class BenchmarkTask(
    val id: String,
    val goal: String,
    val milestones: List<TaskMilestone>,
)

data class BenchmarkResult(
    val taskId: String,
    val passed: Boolean,
    val milestoneResults: List<Pair<TaskMilestone, Boolean>>,
    val durationMs: Long,
    val stepCount: Int,
)

/**
 * Milestone-DAG Benchmark Evaluator (inspired by MobiAgent's MobiFlow benchmark).
 *
 * Automatically verifies whether each checkpoint milestone in a task was satisfied,
 * providing structured pass/fail scoring without requiring system-level test APIs.
 */
@Singleton
class BenchmarkRunner @Inject constructor(
    private val ocrTool: OcrTool,
    private val vlmClient: VlmClient,
    private val deviceScheduler: DeviceScheduler,
) {
    companion object {
        private const val TAG = "BenchmarkRunner"
    }

    /**
     * Checks all milestones for a benchmark task against the current device state.
     */
    suspend fun evaluateMilestones(
        task: BenchmarkTask,
        durationMs: Long,
        stepCount: Int,
    ): BenchmarkResult = withContext(Dispatchers.Default) {
        val results = mutableListOf<Pair<TaskMilestone, Boolean>>()

        for (milestone in task.milestones) {
            val passed = checkMilestone(milestone)
            results.add(milestone to passed)
            Log.d(TAG, "Milestone '${milestone.description}' -> ${if (passed) "PASS" else "FAIL"}")
        }

        val allPassed = results.isNotEmpty() && results.all { it.second }
        BenchmarkResult(
            taskId = task.id,
            passed = allPassed,
            milestoneResults = results,
            durationMs = durationMs,
            stepCount = stepCount
        )
    }

    suspend fun checkMilestone(milestone: TaskMilestone): Boolean {
        return runCatching {
            when (milestone.checkType) {
                MilestoneCheckType.OCR_TEXT -> {
                    val ocrText = ocrTool.readScreenText()
                    ocrText.contains(milestone.expectedValue, ignoreCase = true)
                }

                MilestoneCheckType.ELEMENT_PRESENT -> {
                    val snap = deviceScheduler.snapshotBlocking()
                    snap.contains(milestone.expectedValue, ignoreCase = true)
                }

                MilestoneCheckType.SCREEN_CONTAINS -> {
                    val snap = deviceScheduler.snapshotBlocking()
                    val ocrText = ocrTool.readScreenText()
                    snap.contains(milestone.expectedValue, ignoreCase = true) ||
                            ocrText.contains(milestone.expectedValue, ignoreCase = true)
                }

                MilestoneCheckType.LLM_SEMANTIC -> {
                    val screenshot = ScreenCaptureService.latestFrameBytes()
                    if (screenshot != null) {
                        val prompt = "Does this screen satisfy the condition: \"${milestone.expectedValue}\"? Reply with YES or NO."
                        val resp = vlmClient.describe(screenshot, prompt)
                        resp?.contains("YES", ignoreCase = true) == true
                    } else {
                        false
                    }
                }
            }
        }.getOrDefault(false)
    }
}
