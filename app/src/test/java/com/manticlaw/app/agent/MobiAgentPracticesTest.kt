package com.manticlaw.app.agent

import android.graphics.Point
import android.graphics.Rect
import com.manticlaw.app.data.model.FailureDiagnosis
import com.manticlaw.app.data.model.FailureReason
import com.manticlaw.app.data.model.ProactiveTrigger
import com.manticlaw.app.data.model.TriggerCondition
import com.manticlaw.app.memory.UserProfileStore
import com.manticlaw.app.vision.GridOverlay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobiAgentPracticesTest {

    @Test
    fun testGridOverlay_coordinateConversion() {
        val screenW = 1000
        val screenH = 2000

        // A1 -> top-left cell center
        val a1 = GridOverlay.gridToPixel("A1", screenW, screenH, columns = 10, rows = 10)
        assertNotNull(a1)
        assertEquals(50, a1!!.first)
        assertEquals(100, a1.second)

        // J10 -> bottom-right cell center
        val j10 = GridOverlay.gridToPixel("J10", screenW, screenH, columns = 10, rows = 10)
        assertNotNull(j10)
        assertEquals(950, j10!!.first)
        assertEquals(1900, j10.second)

        // Pixel to grid
        assertEquals("A1", GridOverlay.pixelToGrid(40, 80, screenW, screenH, 10, 10))
        assertEquals("J10", GridOverlay.pixelToGrid(980, 1950, screenW, screenH, 10, 10))

        // Invalid grid ref
        assertNull(GridOverlay.gridToPixel("Z99", screenW, screenH))
        assertNull(GridOverlay.gridToPixel("A", screenW, screenH))
    }

    @Test
    fun testSomElement_creationAndProperties() {
        val element = GridOverlay.SomElement(
            id = 1,
            label = "Search",
            bounds = Rect(100, 200, 300, 250),
            center = Point(200, 225),
            isInteractable = true
        )
        assertEquals(1, element.id)
        assertEquals("Search", element.label)
        assertNotNull(element.bounds)
        assertNotNull(element.center)
        assertTrue(element.isInteractable)
    }

    @Test
    fun testMultiTaskPlan_variableSubstitutionAndChaining() {
        val task1 = SubTask(
            id = "task-1",
            goal = "Read tracking number from shipment email",
            targetApp = "com.google.android.gm",
            extractVars = listOf("trackingNumber"),
            isDone = false
        )
        val task2 = SubTask(
            id = "task-2",
            goal = "Search tracking status for package",
            targetApp = "com.android.chrome",
            injectVars = listOf("trackingNumber"),
            isDone = false
        )

        val plan = MultiTaskPlan(
            sessionId = "sess-1",
            overallGoal = "Track package from email",
            tasks = listOf(task1, task2),
            sharedContext = mapOf("trackingNumber" to "1Z9999999999999999")
        )

        assertEquals(2, plan.tasks.size)
        assertEquals("task-1", plan.currentTask()?.id)
        assertEquals("com.google.android.gm", plan.currentTask()?.targetApp)
        assertFalse(plan.isComplete())
        assertEquals(0, plan.completedCount())

        val updatedTask1 = task1.copy(isDone = true)
        val updatedPlan = plan.copy(tasks = listOf(updatedTask1, task2))

        assertEquals("task-2", updatedPlan.currentTask()?.id)
        assertEquals(1, updatedPlan.completedCount())
        assertFalse(updatedPlan.isComplete())

        val updatedTask2 = task2.copy(isDone = true)
        val finishedPlan = updatedPlan.copy(tasks = listOf(updatedTask1, updatedTask2))
        assertTrue(finishedPlan.isComplete())
        assertNull(finishedPlan.currentTask())
        assertEquals(2, finishedPlan.completedCount())
    }

    @Test
    fun testUserProfileStore_vectorSerializationAndCosineSimilarity() {
        val vecA = floatArrayOf(1.0f, 0.0f, 0.0f)
        val vecB = floatArrayOf(1.0f, 0.0f, 0.0f)
        val vecC = floatArrayOf(0.0f, 1.0f, 0.0f)

        assertEquals(1.0f, UserProfileStore.cosineSimilarity(vecA, vecB), 0.001f)
        assertEquals(0.0f, UserProfileStore.cosineSimilarity(vecA, vecC), 0.001f)

        // FloatArray <-> ByteArray roundtrip
        val original = floatArrayOf(0.123f, -0.456f, 0.789f)
        val bytes = UserProfileStore.floatArrayToByteArray(original)
        val restored = UserProfileStore.byteArrayToFloatArray(bytes)
        assertEquals(original.size, restored.size)
        for (i in original.indices) {
            assertEquals(original[i], restored[i], 0.0001f)
        }
    }

    @Test
    fun testFailureDiagnosis_classificationAndReason() {
        val diagnosis = FailureDiagnosis(
            reason = FailureReason.PERMISSION_DENIED,
            confidence = 0.95f,
            suggestedFix = "Grant storage permission to proceed",
            escalateToReplan = true
        )

        assertEquals(FailureReason.PERMISSION_DENIED, diagnosis.reason)
        assertTrue(diagnosis.escalateToReplan)
        assertEquals(0.95f, diagnosis.confidence, 0.001f)
    }

    @Test
    fun testProactiveTrigger_creationAndTriggerCondition() {
        val trigger = ProactiveTrigger(
            id = "trigger-1",
            name = "Battery Low Check",
            description = "Alerts user when battery is low",
            condition = TriggerCondition.BATTERY_LOW,
            goalTemplate = "Check and enable battery saver mode",
            enabled = true,
            createdAt = System.currentTimeMillis()
        )

        assertEquals("trigger-1", trigger.id)
        assertEquals(TriggerCondition.BATTERY_LOW, trigger.condition)
        assertTrue(trigger.enabled)
    }

    @Test
    fun testBenchmarkRunner_milestoneDataModel() {
        val milestone = TaskMilestone(
            description = "Search results loaded",
            checkType = MilestoneCheckType.SCREEN_CONTAINS,
            expectedValue = "Results"
        )

        val task = BenchmarkTask(
            id = "bench-1",
            goal = "Search for headphones",
            milestones = listOf(milestone)
        )

        assertEquals(1, task.milestones.size)
        assertEquals("Results", task.milestones[0].expectedValue)
        assertEquals(MilestoneCheckType.SCREEN_CONTAINS, task.milestones[0].checkType)
    }
}
