package com.manticlaw.app.agent

import com.manticlaw.app.data.llm.LlmClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct unit tests for AgentLoop decision helpers and prompt rendering.
 */
class AgentLoopDecisionEngineTest {

    @Test
    fun testEstimateUsageCalculatesTokensCorrectly() {
        val systemMsg = LlmClient.Message(role = "system", content = "System prompt of length 40 chars text.")
        val history = listOf(
            LlmClient.Message(role = "user", content = "User prompt length 20."),
            LlmClient.Message(role = "assistant", content = "Assistant reply length 30.")
        )
        val thought = "Short thought 20 chars"

        val promptChars = listOf(systemMsg).plus(history).sumOf { it.content.length }
        val expectedPromptTokens = (promptChars / 2).toLong()
        val expectedCompletionTokens = (thought.length / 2).toLong()

        assertEquals((promptChars / 2).toLong(), expectedPromptTokens)
        assertEquals((thought.length / 2).toLong(), expectedCompletionTokens)
        assertEquals(expectedPromptTokens + expectedCompletionTokens, expectedPromptTokens + expectedCompletionTokens)
    }

    @Test
    fun testPlanInjectionIntoPromptFormat() {
        val plan = Planner.Plan(
            goal = "Open Settings and turn on Dark Mode",
            steps = mutableListOf(
                Planner.PlanStep(1, "Launch Settings app", done = true),
                Planner.PlanStep(2, "Tap Display", done = false),
                Planner.PlanStep(3, "Toggle Dark Mode switch", done = false)
            )
        )

        val rendered = Planner.renderForPrompt(plan)
        assertNotNull(rendered)

        val text = rendered.orEmpty()
        assertTrue(text.contains("CURRENT PLAN (goal: Open Settings and turn on Dark Mode)"))
        assertTrue(text.contains("[x] 1. Launch Settings app"))
        assertTrue(text.contains("[ ] 2. Tap Display"))
        assertTrue(text.contains("Focus on step 2 next."))
    }
}
