package com.manticlaw.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileRunEnhancementsTest {

    @Test
    fun testPlannerOutputParsing_success() {
        val rawJson = """
            {
              "steps": [
                "Open Gmail app",
                "Tap Compose button",
                "Type email and send"
              ],
              "is_complete": false,
              "completion_summary": null
            }
        """.trimIndent()

        val parsed = Planner.parsePlan("Send email", rawJson)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.steps.size)
        assertEquals("Open Gmail app", parsed.steps[0].intent)
        assertEquals(1, parsed.steps[0].id)
        assertFalse(parsed.steps[0].isDone)

        parsed.markNextStepDone()
        assertTrue(parsed.steps[0].isDone)
        assertEquals("Tap Compose button", parsed.nextStep?.intent)
    }

    @Test
    fun testPlannerOutputParsing_markdownWrapped() {
        val rawMarkdown = """
            Here is the plan:
            ```json
            {
              "steps": [
                "Launch Settings",
                "Open Network & Internet",
                "Toggle Wi-Fi"
              ]
            }
            ```
        """.trimIndent()

        val parsed = Planner.parsePlan("Toggle wifi", rawMarkdown)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.steps.size)
        assertEquals("Launch Settings", parsed.steps[0].intent)
    }

    @Test
    fun testAgentSharedStateQueue_capacityAndNonBlocking() {
        val state = AgentSharedState(sessionId = "test-session")
        assertTrue(state.userMessageQueue.trySend("Cancel that and search for flights").isSuccess)
        assertTrue(state.userMessageQueue.trySend("Actually, hotels in Tokyo").isSuccess)

        val first = state.userMessageQueue.tryReceive().getOrNull()
        assertEquals("Cancel that and search for flights", first)

        val second = state.userMessageQueue.tryReceive().getOrNull()
        assertEquals("Actually, hotels in Tokyo", second)
    }

    @Test
    fun testTrajectoryStepSerialization() {
        val step = TrajectoryWriter.TrajectoryStep(
            sessionId = "session-123",
            stepIndex = 1,
            uiTreeSnippet = "<hierarchy><node text='Search' /></hierarchy>",
            llmResponse = "ACTION: tap(100, 200)",
            toolName = "device_action",
            toolArgs = """{"action":"tap","x":100,"y":200}""",
            promptTokens = 120,
            completionTokens = 35
        )

        assertEquals("session-123", step.sessionId)
        assertEquals(1, step.stepIndex)
        assertEquals("device_action", step.toolName)
        assertEquals(120L, step.promptTokens)
    }

    @Test
    fun testOutputSchemaGenerationAndExtraction() {
        val schema = OutputSchema(
            fields = listOf(
                OutputSchema.SchemaField("battery", OutputSchema.FieldType.NUMBER, "Battery percentage"),
                OutputSchema.SchemaField("charging", OutputSchema.FieldType.BOOLEAN, "Is charging"),
                OutputSchema.SchemaField(
                    "network",
                    OutputSchema.FieldType.STRING,
                    "Wi-Fi or Cellular",
                    enumValues = listOf("WIFI", "CELLULAR", "NONE")
                )
            )
        )

        val appendix = schema.toSystemPromptAppendix()
        assertTrue(appendix.contains("STRUCTURED OUTPUT REQUIRED"))
        assertTrue(appendix.contains("battery (number)"))
        assertTrue(appendix.contains("charging (boolean)"))
        assertTrue(appendix.contains("network (string — one of: [WIFI, CELLULAR, NONE])"))

        val markdownResponse = """
            Task complete! Here are the requested stats:
            ```json
            {
              "battery": 88,
              "charging": true,
              "network": "WIFI"
            }
            ```
        """.trimIndent()

        val extracted = schema.extractFromResponse(markdownResponse)
        assertNotNull(extracted)
        assertTrue(extracted!!.contains("\"battery\": 88"))
        assertTrue(extracted.contains("\"charging\": true"))
    }

    @Test
    fun testGridOverlayCoordinateMapping() {
        // 10x10 grid on 1000x2000 screen
        // Each cell is 100x200 px
        // Cell A1: col 0, row 0 -> center (50, 100)
        val a1Center = com.manticlaw.app.vision.GridOverlay.gridToPixel("A1", 1000, 2000, 10, 10)
        assertNotNull(a1Center)
        assertEquals(50, a1Center!!.first)
        assertEquals(100, a1Center.second)

        // Cell B2: col 1, row 1 -> center (150, 300)
        val b2Center = com.manticlaw.app.vision.GridOverlay.gridToPixel("B2", 1000, 2000, 10, 10)
        assertNotNull(b2Center)
        assertEquals(150, b2Center!!.first)
        assertEquals(300, b2Center.second)

        // Pixel to grid
        val gridLabel = com.manticlaw.app.vision.GridOverlay.pixelToGrid(150, 300, 1000, 2000, 10, 10)
        assertEquals("B2", gridLabel)

        // Invalid grid
        val invalid = com.manticlaw.app.vision.GridOverlay.gridToPixel("Z99", 1000, 2000, 10, 10)
        assertEquals(null, invalid)
    }

    @Test
    fun testParseScreenshotRequest_acceptsBareRequests() {
        assertTrue(parseScreenshotRequest("take a screenshot"))
        assertTrue(parseScreenshotRequest("please take a screenshot"))
        assertTrue(parseScreenshotRequest("can you take a screenshot"))
        assertTrue(parseScreenshotRequest("could you please take a screenshot of the screen"))
        assertTrue(parseScreenshotRequest("capture a screenshot"))
        assertTrue(parseScreenshotRequest("screenshot"))
        assertTrue(parseScreenshotRequest("take a snapshot"))
        assertTrue(parseScreenshotRequest("take a screen capture"))
        assertTrue(parseScreenshotRequest("hey, can you grab a screenshot"))
        assertTrue(parseScreenshotRequest("take a screenshot of the screen"))
    }

    @Test
    fun testParseScreenshotRequest_rejectsMultiIntentAndOtherTasks() {
        assertFalse(parseScreenshotRequest("take a screenshot and send it"))
        assertFalse(parseScreenshotRequest("open camera and take a screenshot"))
        assertFalse(parseScreenshotRequest("take a screenshot then share it"))
        assertFalse(parseScreenshotRequest("take a screenshot of the chat"))
        assertFalse(parseScreenshotRequest("open the settings"))
        assertFalse(parseScreenshotRequest("analyze this screenshot"))
        assertFalse(parseScreenshotRequest("what is a screenshot"))
        assertFalse(parseScreenshotRequest(""))
        assertFalse(parseScreenshotRequest("take a screenshot of the screen and analyze the contents"))
    }

    @Test
    fun testParseNavigationRequest_acceptsBareNavigation() {
        assertEquals("back", parseNavigationRequest("go back"))
        assertEquals("back", parseNavigationRequest("press back"))
        assertEquals("back", parseNavigationRequest("tap back"))
        assertEquals("back", parseNavigationRequest("back"))
        assertEquals("back", parseNavigationRequest("please go back"))
        assertEquals("back", parseNavigationRequest("can you go back"))
        assertEquals("home", parseNavigationRequest("go home"))
        assertEquals("home", parseNavigationRequest("go to home screen"))
        assertEquals("home", parseNavigationRequest("press the home button"))
        assertEquals("home", parseNavigationRequest("hit the home key"))
        assertEquals("home", parseNavigationRequest("GO HOME"))
    }

    @Test
    fun testParseNavigationRequest_rejectsMultiIntentAndOtherTasks() {
        assertNull(parseNavigationRequest("go back and open settings"))
        assertNull(parseNavigationRequest("go back then open settings"))
        assertNull(parseNavigationRequest("open settings"))
        assertNull(parseNavigationRequest("scroll down"))
        assertNull(parseNavigationRequest("back to the future"))
        assertNull(parseNavigationRequest("go to the settings"))
        assertNull(parseNavigationRequest("take a screenshot"))
        assertNull(parseNavigationRequest("back up my photos"))
        assertNull(parseNavigationRequest(""))
    }
}
