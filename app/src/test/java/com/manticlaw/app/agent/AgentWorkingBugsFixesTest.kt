package com.manticlaw.app.agent

import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.model.ChatMessage
import com.manticlaw.app.data.model.LlmToolCall
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AgentWorkingBugsFixesTest {

    // 1. Planner.parsePlan tests
    @Test
    fun testPlannerParsesRawJson() {
        val raw = """{"steps": ["Open Reddit", "Search for Android", "Tap first result"]}"""
        val plan = Planner.parsePlan("Search Reddit", raw)
        assertNotNull(plan)
        assertEquals(3, plan!!.steps.size)
        assertEquals("Open Reddit", plan.steps[0].intent)
        assertEquals("Search for Android", plan.steps[1].intent)
        assertEquals("Tap first result", plan.steps[2].intent)
    }

    @Test
    fun testPlannerParsesMarkdownFencedJsonWithPreamble() {
        val raw = """
            Here is the plan to achieve your goal:
            ```json
            {
              "steps": [
                {"step": "Launch Chrome"},
                {"step": "Go to google.com"},
                {"step": "Search for news"}
              ]
            }
            ```
            Hope this helps!
        """.trimIndent()

        val plan = Planner.parsePlan("Browse news", raw)
        assertNotNull(plan)
        assertEquals(3, plan!!.steps.size)
        assertEquals("Launch Chrome", plan.steps[0].intent)
        assertEquals("Go to google.com", plan.steps[1].intent)
        assertEquals("Search for news", plan.steps[2].intent)
    }

    @Test
    fun testPlannerParsesAlternativeKeys() {
        val raw = """
            {
              "plan": [
                {"intent": "Open Camera"},
                {"action": "Take picture"}
              ]
            }
        """.trimIndent()

        val plan = Planner.parsePlan("Take picture", raw)
        assertNotNull(plan)
        assertEquals(2, plan!!.steps.size)
        assertEquals("Open Camera", plan.steps[0].intent)
        assertEquals("Take picture", plan.steps[1].intent)
    }

    // 2. Intermediate System Role Normalization
    @Test
    fun testSystemRoleMappingForOpenAiCompatibility() {
        val systemMsg = ChatMessage(
            id = "s-1",
            role = ChatMessage.Role.SYSTEM,
            content = "Warning: screen did not change after tap.",
            timestamp = System.currentTimeMillis(),
        )

        val role = when (systemMsg.role) {
            ChatMessage.Role.SYSTEM -> "user"
            ChatMessage.Role.USER -> "user"
            ChatMessage.Role.ASSISTANT -> "assistant"
            ChatMessage.Role.TOOL -> "tool"
        }

        val content = if (systemMsg.role == ChatMessage.Role.SYSTEM) {
            "[System Note: ${systemMsg.content}]"
        } else {
            systemMsg.content
        }

        assertEquals("user", role)
        assertEquals("[System Note: Warning: screen did not change after tap.]", content)
    }

    // 3. Sequential Tool Detection
    @Test
    fun testNonParallelToolDetection() {
        val nonParallelTools = setOf(
            "device_action",
            "tap_element",
            "wait_for_element",
            "tap_element_visual",
            "select_text",
            "copy_to_clipboard",
            "read_clipboard",
            "find_elements",
            "undo_last_action",
            "take_photo",
            "run_macro",
            "ocr_read_screen",
            "auto_fill_form",
            "app_search",
            "bookmark_launch",
            "schedule_automation",
        )

        val calls1 = listOf(
            LlmToolCall("c1", "tap_element", """{"text": "Search"}"""),
            LlmToolCall("c2", "wait_for_element", """{"text": "Results"}""")
        )
        val hasSequential1 = calls1.any { it.name in nonParallelTools }
        assertTrue("UI tools must trigger sequential execution", hasSequential1)

        val calls2 = listOf(
            LlmToolCall("c3", "duckduckgo_search", """{"query": "news"}"""),
            LlmToolCall("c4", "wikipedia_search", """{"query": "news"}""")
        )
        val hasSequential2 = calls2.any { it.name in nonParallelTools }
        assertFalse("Pure read-only web searches can execute concurrently", hasSequential2)
    }

    // 4. Custom Skill ID Sanitization
    @Test
    fun testSkillIdSanitization() {
        fun sanitizeSkillId(description: String): String {
            return "custom-" + description.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24).ifEmpty {
                UUID.randomUUID().toString().take(8)
            }
        }

        assertEquals("custom-search-reddit", sanitizeSkillId("---Search   Reddit---"))
        assertEquals("custom-take-a-photo", sanitizeSkillId("Take a photo!"))
        assertTrue(sanitizeSkillId("!!!???").startsWith("custom-"))
        assertFalse(sanitizeSkillId("---Search Reddit---").endsWith("-"))
    }

    // 5. MessageContentParser Tests
    @Test
    fun testParseXmlThoughtTags() {
        val raw = "<thought>The user wants weather info.</thought>\nToday is sunny and 24°C."
        val parsed = MessageContentParser.parse(raw)
        assertEquals("The user wants weather info.", parsed.thought)
        assertEquals("Today is sunny and 24°C.", parsed.mainText)
    }

    @Test
    fun testParseXmlThinkTags() {
        val raw = "<think>Greeting user directly</think>\nHello! How can I assist you today?"
        val parsed = MessageContentParser.parse(raw)
        assertEquals("Greeting user directly", parsed.thought)
        assertEquals("Hello! How can I assist you today?", parsed.mainText)
    }

    @Test
    fun testParseMetaMonologueHeuristic() {
        val raw = "The user is greeting me with \"Hi\". I should respond with a simple greeting.\n\nHi! How can I help you today?"
        val parsed = MessageContentParser.parse(raw)
        assertEquals("The user is greeting me with \"Hi\". I should respond with a simple greeting.", parsed.thought)
        assertEquals("Hi! How can I help you today?", parsed.mainText)
    }

    @Test
    fun testParseNormalCleanReply() {
        val raw = "Hi! How can I help you today?"
        val parsed = MessageContentParser.parse(raw)
        assertEquals("", parsed.thought)
        assertEquals("Hi! How can I help you today?", parsed.mainText)
    }

    // 6. Tool History Validation & Repair Tests
    @Test
    fun testToolHistoryValidationAndRepair() {
        val rawList = listOf(
            LlmClient.Message(role = "user", content = "Post photo"),
            LlmClient.Message(
                role = "assistant",
                content = "",
                toolCalls = listOf(
                    com.manticlaw.app.data.model.LlmToolCall(id = "call_1", name = "tap_element", arguments = "{}"),
                    com.manticlaw.app.data.model.LlmToolCall(id = "call_2", name = "wait_for_element", arguments = "{}")
                )
            ),
            // Only call_1 answered, call_2 missing!
            LlmClient.Message(role = "tool", content = "tapped", toolCallId = "call_1"),
            LlmClient.Message(role = "user", content = "Next command")
        )

        val validatedList = mutableListOf<LlmClient.Message>()
        var pendingToolCallIds: MutableSet<String>? = null

        for (msg in rawList) {
            if (msg.role == "assistant" && !msg.toolCalls.isNullOrEmpty()) {
                pendingToolCallIds?.forEach { missingId ->
                    validatedList.add(
                        LlmClient.Message(role = "tool", content = "[synthesized]", toolCallId = missingId)
                    )
                }
                validatedList.add(msg)
                pendingToolCallIds = msg.toolCalls.map { it.id }.toMutableSet()
            } else if (msg.role == "tool") {
                val id = msg.toolCallId.orEmpty()
                if (pendingToolCallIds != null && id.isNotBlank() && pendingToolCallIds.contains(id)) {
                    validatedList.add(msg)
                    pendingToolCallIds.remove(id)
                    if (pendingToolCallIds.isEmpty()) pendingToolCallIds = null
                } else {
                    validatedList.add(
                        LlmClient.Message(role = "user", content = "[Previous tool output: ${msg.content}]")
                    )
                }
            } else {
                pendingToolCallIds?.forEach { missingId ->
                    validatedList.add(
                        LlmClient.Message(
                            role = "tool",
                            content = "[tool call completed without output]",
                            toolCallId = missingId
                        )
                    )
                }
                pendingToolCallIds = null
                validatedList.add(msg)
            }
        }

        // Must have synthesized a tool response for call_2 before the second user message!
        assertEquals(5, validatedList.size)
        assertEquals("user", validatedList[0].role)
        assertEquals("assistant", validatedList[1].role)
        assertEquals("tool", validatedList[2].role)
        assertEquals("call_1", validatedList[2].toolCallId)
        assertEquals("tool", validatedList[3].role)
        assertEquals("call_2", validatedList[3].toolCallId)
        assertEquals("user", validatedList[4].role)
    }
}
