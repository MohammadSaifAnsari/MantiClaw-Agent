package com.manticlaw.app.agent

import android.content.Context
import com.manticlaw.app.agent.tools.AgenticToolRegistry
import com.manticlaw.app.agent.tools.DeviceScheduler
import com.manticlaw.app.agent.tools.DeviceToolSchema
import com.manticlaw.app.agent.tools.DispatchSessionId
import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.llm.UnifiedLlmClient
import com.manticlaw.app.data.model.ChatMessage
import com.manticlaw.app.data.model.LlmToolCall
import com.manticlaw.app.data.model.LlmUsage
import com.manticlaw.app.data.model.ToolCall
import com.manticlaw.app.data.prefs.ModelConfig
import com.manticlaw.app.data.session.SessionRepository
import com.manticlaw.app.logging.PiiMasker
import com.manticlaw.app.vision.VlmClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Subgoal Execution Agent — MobileRun's ExecutorAgent adapted for Android.
 *
 * Responsibilities:
 *  - Takes a SINGLE [Planner.PlanStep] from PlannerAgent.
 *  - Executes device actions (taps, types, launches, scrolls, skills) until that subgoal is achieved.
 *  - Reports a concise summary and success/failure outcome back to PlannerAgent.
 */
@Singleton
class ExecutorAgent @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val llm: UnifiedLlmClient,
    private val toolRegistry: AgenticToolRegistry,
    private val scheduler: DeviceScheduler,
    private val vlm: VlmClient,
    private val sessions: SessionRepository,
    private val piiMasker: PiiMasker,
) {
    data class ExecutorResult(
        val success: Boolean,
        val summary: String,
        val stepsExecuted: Int,
        val totalUsage: LlmUsage = LlmUsage(),
        val failureReason: String? = null,
    )

    /**
     * Execute a specific subgoal [step] towards the overall [fullGoal].
     */
    suspend fun executeSubgoal(
        sessionId: String,
        subgoalIndex: Int,
        step: Planner.PlanStep,
        fullGoal: String,
        cfg: ModelConfig,
        maxSubgoalSteps: Int = 5,
        eventSink: (AgentLoop.Event) -> Unit,
    ): ExecutorResult {
        var stepsUsed = 0
        var promptTokens = 0L
        var completionTokens = 0L
        val history = mutableListOf<LlmClient.Message>()

        val tools = toolRegistry.toolSpecs()
        val systemPrompt = buildExecutorSystemPrompt(step, fullGoal)
        history.add(LlmClient.Message(role = "system", content = systemPrompt))

        while (stepsUsed < maxSubgoalSteps) {
            stepsUsed++
            eventSink(AgentLoop.Event.StepStarted(sessionId, subgoalIndex * 10 + stepsUsed, maxSubgoalSteps))

            val observation = scheduler.snapshot()
            val userContent = "CURRENT SUBGOAL: ${step.intent}\n\nSCREEN STATE:\n${observation.take(3500)}"
            history.add(LlmClient.Message(role = "user", content = userContent))

            val response = runCatchingCancellable {
                llm.complete(
                    provider = cfg.provider,
                    baseUrl = cfg.baseUrl,
                    apiKey = cfg.apiKey,
                    model = cfg.model,
                    messages = history,
                    tools = tools,
                    temperature = 0.1f,
                )
            }.getOrElse { e ->
                return ExecutorResult(
                    success = false,
                    summary = "Subgoal execution error: ${e.message}",
                    stepsExecuted = stepsUsed,
                    failureReason = e.message
                )
            }

            promptTokens += response.usage?.promptTokens ?: 0
            completionTokens += response.usage?.completionTokens ?: 0

            val rawContent = response.text
            val toolCalls = if (response.toolCalls.isNotEmpty()) {
                response.toolCalls
            } else {
                ActionLineParser.parse(rawContent)
            }

            if (toolCalls.isEmpty()) {
                // Conversational reply -> subgoal completed or answered
                return ExecutorResult(
                    success = true,
                    summary = rawContent.ifBlank { "Subgoal '${step.intent}' finished." },
                    stepsExecuted = stepsUsed,
                    totalUsage = LlmUsage(promptTokens, completionTokens, promptTokens + completionTokens)
                )
            }

            // Execute the tool call
            val tc = toolCalls.first()
            eventSink(AgentLoop.Event.PhaseChanged(sessionId, "Executing: ${tc.name}"))

            val dispatchResult = runCatchingCancellable {
                withContext(DispatchSessionId(sessionId)) {
                    toolRegistry.dispatch(tc.name, tc.arguments)
                }
            }.getOrElse { e ->
                AgenticToolRegistry.ToolResult(false, "Tool error: ${e.message}")
            }

            val callRecord = ToolCall(
                id = tc.id,
                name = tc.name,
                args = tc.arguments,
                result = dispatchResult.content,
                ok = dispatchResult.success
            )
            eventSink(AgentLoop.Event.ToolCall(sessionId, subgoalIndex * 10 + stepsUsed, callRecord))

            val sanitizedResult = piiMasker.maskAndTruncate(dispatchResult.toMessageContent(), 2000)
            sessions.appendMessage(
                sessionId,
                ChatMessage(
                    id = UUID.randomUUID().toString(),
                    role = ChatMessage.Role.TOOL,
                    content = sanitizedResult,
                    timestamp = System.currentTimeMillis(),
                    toolCallId = tc.id
                )
            )

            history.add(LlmClient.Message(role = "assistant", content = rawContent))
            history.add(LlmClient.Message(role = "tool", content = sanitizedResult))

            // Check if device_action requested done
            if (tc.name == DeviceToolSchema.TOOL_NAME) {
                val parsedDevice = DeviceToolSchema.parse(tc.arguments)
                if (parsedDevice.done) {
                    return ExecutorResult(
                        success = true,
                        summary = "Subgoal completed: ${step.intent}",
                        stepsExecuted = stepsUsed,
                        totalUsage = LlmUsage(promptTokens, completionTokens, promptTokens + completionTokens)
                    )
                }
            }
        }

        return ExecutorResult(
            success = true,
            summary = "Completed action steps for '${step.intent}'.",
            stepsExecuted = stepsUsed,
            totalUsage = LlmUsage(promptTokens, completionTokens, promptTokens + completionTokens)
        )
    }

    private fun buildExecutorSystemPrompt(step: Planner.PlanStep, fullGoal: String): String = """
        You are the Action Executor for an Android agent.
        OVERALL GOAL: $fullGoal
        YOUR CURRENT SUBGOAL: ${step.intent}
        
        Execute the exact device actions (tap, type, launch, scroll) or tools required to achieve THIS SUBGOAL.
        When this subgoal has been accomplished or verified on screen, declare done or finish with a brief summary.
    """.trimIndent()
}
