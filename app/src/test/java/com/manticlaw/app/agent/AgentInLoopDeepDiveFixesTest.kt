package com.manticlaw.app.agent

import com.manticlaw.app.agent.tools.DeviceAction
import com.manticlaw.app.agent.tools.DeviceToolSchema
import org.junit.Assert.*
import org.junit.Test

class AgentInLoopDeepDiveFixesTest {

    // 1. DeviceToolSchema.parse handles explicit done flags and aliases
    @Test
    fun testDeviceToolSchemaHandlesExplicitDoneFlags() {
        val jsonDoneOnly = """{"done": true, "thought": "Task completed successfully"}"""
        val parsed1 = DeviceToolSchema.parse(jsonDoneOnly)
        assertTrue("Expected done=true", parsed1.done)
        assertTrue("Expected valid=true", parsed1.valid)
        assertEquals("Task completed successfully", parsed1.thought)

        val jsonFinishedOnly = """{"finished": true, "reasoning": "Finished finding info"}"""
        val parsed2 = DeviceToolSchema.parse(jsonFinishedOnly)
        assertTrue("Expected done=true for finished=true", parsed2.done)
        assertTrue("Expected valid=true", parsed2.valid)
        assertEquals("Finished finding info", parsed2.thought)

        val jsonCompletedOnly = """{"completed": true, "message": "All steps done"}"""
        val parsed3 = DeviceToolSchema.parse(jsonCompletedOnly)
        assertTrue("Expected done=true for completed=true", parsed3.done)
        assertTrue("Expected valid=true", parsed3.valid)
        assertEquals("All steps done", parsed3.thought)
    }

    @Test
    fun testDeviceToolSchemaHandlesDoneAction() {
        val jsonActionDone = """{"action": "done", "thought": "I found the answer for you."}"""
        val parsed = DeviceToolSchema.parse(jsonActionDone)
        assertTrue("Expected done=true", parsed.done)
        assertTrue("Expected valid=true", parsed.valid)
        assertEquals("I found the answer for you.", parsed.thought)
    }

    // 2. Screen-Modifying vs Informational Tool Detection
    private fun isScreenModifyingToolHelper(name: String, rawArgs: String): Boolean {
        val norm = name.lowercase().replace("-", "_").trim()
        return when (norm) {
            DeviceToolSchema.TOOL_NAME -> {
                val parsed = DeviceToolSchema.parse(rawArgs)
                parsed.action is DeviceAction.Tap ||
                    parsed.action is DeviceAction.Swipe ||
                    parsed.action is DeviceAction.Drag ||
                    parsed.action is DeviceAction.Scroll ||
                    parsed.action is DeviceAction.Type ||
                    parsed.action is DeviceAction.Launch ||
                    parsed.action is DeviceAction.Back ||
                    parsed.action is DeviceAction.Home
            }
            "tap_element", "tap_element_visual", "auto_fill_form", "run_macro", "undo_last_action" -> true
            else -> false
        }
    }

    @Test
    fun testScreenModifyingToolClassification() {
        // UI modifying device actions
        assertTrue(isScreenModifyingToolHelper("device_action", """{"action": "tap", "x": 100, "y": 200}"""))
        assertTrue(
            isScreenModifyingToolHelper(
                "device_action",
                """{"action": "swipe", "x": 100, "y": 200, "x2": 100, "y2": 500}"""
            )
        )
        assertTrue(isScreenModifyingToolHelper("device_action", """{"action": "type", "text": "hello"}"""))
        assertTrue(isScreenModifyingToolHelper("device_action", """{"action": "launch", "package": "camera"}"""))
        assertTrue(isScreenModifyingToolHelper("device_action", """{"action": "back"}"""))
        assertTrue(isScreenModifyingToolHelper("device_action", """{"action": "home"}"""))
        assertTrue(isScreenModifyingToolHelper("tap_element", """{"text": "Search"}"""))
        assertTrue(isScreenModifyingToolHelper("tap_element_visual", """{"description": "shutter button"}"""))
        assertTrue(isScreenModifyingToolHelper("auto_fill_form", """{"data": {}}"""))
        assertTrue(isScreenModifyingToolHelper("run_macro", """{"macroId": "test"}"""))

        // Non-modifying / Informational tools (MUST NOT trigger screen drift checks)
        assertFalse(isScreenModifyingToolHelper("device_action", """{"action": "done", "thought": "completed"}"""))
        assertFalse(isScreenModifyingToolHelper("device_action", """{"action": "screenshot"}"""))
        assertFalse(isScreenModifyingToolHelper("web_search_duckduckgo", """{"query": "weather Tokyo"}"""))
        assertFalse(isScreenModifyingToolHelper("searxng_search", """{"query": "kotlin coroutines"}"""))
        assertFalse(isScreenModifyingToolHelper("read_webpage", """{"url": "https://example.com"}"""))
        assertFalse(isScreenModifyingToolHelper("get_weather", """{"location": "Tokyo"}"""))
        assertFalse(isScreenModifyingToolHelper("wikipedia_lookup", """{"topic": "Android"}"""))
        assertFalse(isScreenModifyingToolHelper("arxiv_search", """{"query": "LLM agents"}"""))
        assertFalse(isScreenModifyingToolHelper("gallery_search", """{"query": "vacation"}"""))
        assertFalse(isScreenModifyingToolHelper("clipboard_read", """{}"""))
        assertFalse(isScreenModifyingToolHelper("app_search", """{"query": "maps"}"""))
    }

    // 3. MessageContentParser handling of thought vs clean main text
    @Test
    fun testMessageContentParserSeparation() {
        val raw = "<thought>Looking up Tokyo weather</thought>\nThe weather in Tokyo is 22°C and sunny."
        val parsed = MessageContentParser.parse(raw, emptyList(), hasToolCalls = false)
        assertEquals("Looking up Tokyo weather", parsed.thought)
        assertEquals("The weather in Tokyo is 22°C and sunny.", parsed.mainText)
    }

    @Test
    fun testMessageContentParserPureThoughtFallback() {
        val raw = "<thought>Only thought generated</thought>"
        val parsed = MessageContentParser.parse(raw, emptyList(), hasToolCalls = false)
        assertEquals("Only thought generated", parsed.thought)
    }

    // 4. Planner step progression and render
    @Test
    fun testPlannerProgressAndReplanFormat() {
        val plan = Planner.Plan(
            goal = "Check Tokyo weather",
            steps = mutableListOf(
                Planner.PlanStep(1, "Search Tokyo weather"),
                Planner.PlanStep(2, "Summarize forecast")
            )
        )
        assertEquals("Search Tokyo weather", plan.nextStep?.intent)
        plan.markNextStepDone()
        assertEquals("Summarize forecast", plan.nextStep?.intent)
        plan.markNextStepDone()
        assertNull(plan.nextStep)
        assertTrue(plan.isComplete)
    }
}
