package com.manticlaw.app.agent

import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.data.llm.LlmClient
import com.manticlaw.app.data.llm.UnifiedLlmClient
import com.manticlaw.app.data.prefs.ModelConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/**
 * High-level planning agent — MobileRun's ManagerAgent adapted for Android.
 *
 * Responsibilities:
 *  1. Analyze overall goal, current screen observation, and past actions.
 *  2. Decompose complex multi-step tasks into 2–6 concrete, verifiable subgoal steps.
 *  3. Evaluate step progress after each executor run and decide whether to replan or finish.
 *
 * Separation of Concerns:
 *  - PlannerAgent knows WHAT needs to be achieved (high-level reasoning).
 *  - ExecutorAgent knows HOW to interact with UI widgets (low-level tool dispatch).
 */
@Singleton
class PlannerAgent @Inject constructor(
    private val llm: UnifiedLlmClient,
) {
    data class PlannerOutput(
        val plan: Planner.Plan,
        val isGoalComplete: Boolean = false,
        val completionSummary: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Create an initial structured plan for [goal] given the screen [observation].
     */
    suspend fun plan(
        goal: String,
        observation: String,
        actionHistory: List<String> = emptyList(),
        completedSteps: List<String> = emptyList(),
        cfg: ModelConfig,
    ): PlannerOutput = runCatchingCancellable {
        val systemPrompt = buildPlannerSystemPrompt()
        val userContent = buildString {
            appendLine("GOAL: $goal")
            if (completedSteps.isNotEmpty()) {
                appendLine("\nCOMPLETED SUBGOALS:")
                completedSteps.forEach { appendLine("  ✓ $it") }
            }
            if (actionHistory.isNotEmpty()) {
                appendLine("\nRECENT ACTIONS TAKEN:")
                actionHistory.takeLast(6).forEach { appendLine("  - $it") }
            }
            appendLine("\nCURRENT SCREEN OBSERVATION:\n${observation.take(3500)}")
        }

        val messages = listOf(
            LlmClient.Message(role = "system", content = systemPrompt),
            LlmClient.Message(role = "user", content = userContent),
        )

        val response = llm.complete(
            provider = cfg.provider,
            baseUrl = cfg.baseUrl,
            apiKey = cfg.apiKey,
            model = cfg.model,
            messages = messages,
            temperature = 0.2f,
            maxTokens = 600,
        )

        parsePlannerResponse(goal, response.text)
    }.getOrDefault(
        PlannerOutput(
            plan = Planner.Plan(goal, mutableListOf(Planner.PlanStep(1, goal))),
            isGoalComplete = false
        )
    )

    /**
     * Re-evaluate the plan after an executor step, deciding next steps or declaring completion.
     */
    suspend fun evaluate(
        goal: String,
        plan: Planner.Plan,
        lastStepResult: String,
        observation: String,
        cfg: ModelConfig,
    ): PlannerOutput = runCatchingCancellable {
        val systemPrompt = buildPlannerSystemPrompt()
        val userContent = buildString {
            appendLine("GOAL: $goal")
            appendLine("\nCURRENT PLAN:")
            plan.steps.forEach { s ->
                appendLine("  ${if (s.isDone) "[x]" else "[ ]"} ${s.id}. ${s.intent}")
            }
            appendLine("\nLAST ACTION RESULT:\n$lastStepResult")
            appendLine("\nCURRENT SCREEN OBSERVATION:\n${observation.take(3500)}")
            appendLine("\nEvaluate if the goal is complete or revise the plan if needed.")
        }

        val messages = listOf(
            LlmClient.Message(role = "system", content = systemPrompt),
            LlmClient.Message(role = "user", content = userContent),
        )

        val response = llm.complete(
            provider = cfg.provider,
            baseUrl = cfg.baseUrl,
            apiKey = cfg.apiKey,
            model = cfg.model,
            messages = messages,
            temperature = 0.2f,
            maxTokens = 600,
        )

        parsePlannerResponse(goal, response.text)
    }.getOrDefault(PlannerOutput(plan = plan, isGoalComplete = false))

    private fun parsePlannerResponse(goal: String, raw: String): PlannerOutput {
        val candidates = listOf(
            if (raw.contains(
                    "```"
                )) {
                raw.substringAfter("```").substringBefore("```").removePrefix("json").trim()
            } else {
                ""
            },
            raw.trim()
        ).filter { it.isNotBlank() }

        for (candidate in candidates) {
            val start = candidate.indexOf('{')
            val end = candidate.lastIndexOf('}')
            if (start < 0 || end <= start) continue

            val obj = runCatching {
                json.parseToJsonElement(candidate.substring(start, end + 1)).jsonObject
            }.getOrNull() ?: continue

            val isComplete = obj["is_complete"]?.jsonPrimitive?.booleanOrNull
                ?: obj["isGoalComplete"]?.jsonPrimitive?.booleanOrNull
                ?: false
            val summary = obj["completion_summary"]?.jsonPrimitive?.contentOrNull
                ?: obj["summary"]?.jsonPrimitive?.contentOrNull

            val rawSteps = obj["steps"]?.jsonArray ?: obj["plan"]?.jsonArray
            val steps = rawSteps?.mapIndexedNotNull { i, el ->
                val intent = when (el) {
                    is JsonPrimitive -> el.content.trim()
                    is JsonObject -> (el["intent"] as? JsonPrimitive)?.content?.trim()
                        ?: (el["step"] as? JsonPrimitive)?.content?.trim()
                        ?: (el["action"] as? JsonPrimitive)?.content?.trim()
                        ?: el.values.firstOrNull { it is JsonPrimitive }?.let { (it as JsonPrimitive).content.trim() }.orEmpty()
                    else -> ""
                }
                if (intent.isEmpty()) null else Planner.PlanStep(id = i + 1, intent = intent)
            }?.toMutableList() ?: mutableListOf(Planner.PlanStep(1, goal))

            return PlannerOutput(
                plan = Planner.Plan(goal, steps),
                isGoalComplete = isComplete,
                completionSummary = summary
            )
        }

        return PlannerOutput(
            plan = Planner.Plan(goal, mutableListOf(Planner.PlanStep(1, goal))),
            isGoalComplete = false
        )
    }

    /**
     * Decomposes a multi-application goal into a structured [MultiTaskPlan] with variable passing.
     */
    suspend fun planMultiTask(
        goal: String,
        sessionId: String,
        cfg: ModelConfig,
    ): MultiTaskPlan = runCatchingCancellable {
        val prompt = """
            You are a Multi-Task Cross-App Workflow Planner for Android.
            Analyze the user's goal and determine if it spans multiple applications or steps requiring data extraction and sharing.
            
            Goal: $goal
            
            Respond ONLY with a JSON object in this schema:
            {
              "tasks": [
                {
                  "id": "task_1",
                  "goal": "Search Xiaohongshu for 2025 DSLR recommendations",
                  "target_app": "com.xingin.xhs",
                  "extract_vars": ["camera_model"],
                  "inject_vars": []
                },
                {
                  "id": "task_2",
                  "goal": "Search Taobao for {camera_model} and find the price",
                  "target_app": "com.taobao.taobao",
                  "extract_vars": ["camera_price"],
                  "inject_vars": ["camera_model"]
                }
              ]
            }
        """.trimIndent()

        val response = llm.complete(
            provider = cfg.provider,
            baseUrl = cfg.baseUrl,
            apiKey = cfg.apiKey,
            model = cfg.model,
            messages = listOf(
                LlmClient.Message(
                    role = "system",
                    content = "You are a specialized multi-app workflow planner. Output JSON only."
                ),
                LlmClient.Message(role = "user", content = prompt)
            ),
            temperature = 0.1f,
            maxTokens = 600,
        )

        val jsonStr = response.text.trim().removeSurrounding("```json", "```").trim()
        val root = json.parseToJsonElement(jsonStr).jsonObject
        val rawTasks = root["tasks"]?.jsonArray

        val tasks = rawTasks?.mapIndexedNotNull { i, el ->
            val obj = el.jsonObject
            val id = obj["id"]?.jsonPrimitive?.content ?: "task_${i + 1}"
            val taskGoal = obj["goal"]?.jsonPrimitive?.content ?: return@mapIndexedNotNull null
            val targetApp = obj["target_app"]?.jsonPrimitive?.contentOrNull
            val extractVars = obj["extract_vars"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
            val injectVars = obj["inject_vars"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()

            SubTask(
                id = id,
                goal = taskGoal,
                targetApp = targetApp,
                extractVars = extractVars,
                injectVars = injectVars
            )
        } ?: emptyList()

        if (tasks.isNotEmpty()) {
            MultiTaskPlan(sessionId, goal, tasks)
        } else {
            MultiTaskPlan(sessionId, goal, listOf(SubTask("task_1", goal)))
        }
    }.getOrDefault(MultiTaskPlan(sessionId, goal, listOf(SubTask("task_1", goal))))

    /**
     * Replanning triggered by diagnostic failure reflection.
     */
    suspend fun replanWithDiagnosis(
        goal: String,
        observation: String,
        failureContext: String,
        cfg: ModelConfig,
    ): PlannerOutput = runCatchingCancellable {
        val userContent = """
            GOAL: $goal
            
            [PREVIOUS ATTEMPT FAILED]
            Failure Diagnosis & Context:
            $failureContext
            
            CURRENT SCREEN OBSERVATION:
            ${observation.take(3000)}
            
            Please restructure the remaining plan to bypass this obstacle.
        """.trimIndent()

        val response = llm.complete(
            provider = cfg.provider,
            baseUrl = cfg.baseUrl,
            apiKey = cfg.apiKey,
            model = cfg.model,
            messages = listOf(
                LlmClient.Message(role = "system", content = buildPlannerSystemPrompt()),
                LlmClient.Message(role = "user", content = userContent),
            ),
            temperature = 0.3f,
            maxTokens = 600,
        )

        parsePlannerResponse(goal, response.text)
    }.getOrDefault(
        PlannerOutput(
            plan = Planner.Plan(goal, mutableListOf(Planner.PlanStep(1, goal))),
            isGoalComplete = false
        )
    )

    private fun buildPlannerSystemPrompt(): String = """
        You are the Master Planning Agent (Manager) for an Android device automation system.
        Your goal is to inspect the current screen and create or update a structured, ordered plan.
        
        You do NOT execute low-level gestures (taps/swipes) directly — a dedicated Executor agent handles that.
        
        Respond ONLY with a JSON object in this exact schema:
        {
          "steps": [
            "Subgoal 1 intent (e.g. Open Google Maps and search for Central Station)",
            "Subgoal 2 intent (e.g. Select the first matching station from results)",
            "Subgoal 3 intent (e.g. Tap Directions and verify driving route is displayed)"
          ],
          "is_complete": false,
          "completion_summary": null
        }
        
        Guidelines:
        - 2 to 5 high-level, verifiable subgoals.
        - If the user's goal has already been achieved on the screen, set "is_complete": true and write a helpful "completion_summary".
        - Do not output markdown explanations — JSON only.
    """.trimIndent()
}
