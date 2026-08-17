package com.manticlaw.app.data.session

import com.manticlaw.app.agent.Planner
import com.manticlaw.app.data.local.AgentPlanDao
import com.manticlaw.app.data.local.AgentPlanEntity
import com.manticlaw.app.data.local.AppDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists the active session's [Planner.Plan] so an interrupted device task
 * resumes its step list after process death instead of re-planning blindly.
 * One row per session; the plan is upserted on every change (create, replan,
 * step completion) and cascade-deleted with its session.
 */
@Singleton
class PlanRepository @Inject constructor(
    db: AppDatabase,
) {
    private val dao: AgentPlanDao = db.agentPlanDao()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun load(sessionId: String): Planner.Plan? {
        val row = dao.getBySession(sessionId) ?: return null
        val steps = runCatching {
            json.parseToJsonElement(row.stepsJson).jsonArray.mapIndexedNotNull { i, el ->
                val obj = el.jsonObject
                val id = (obj["id"] as? JsonPrimitive)?.content?.toIntOrNull() ?: (i + 1)
                val intent = (obj["intent"] as? JsonPrimitive)?.content?.trim().orEmpty()
                val done = (obj["done"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
                if (intent.isEmpty()) null else Planner.PlanStep(id = id, intent = intent, done = done)
            }
        }.getOrNull().orEmpty()
        return if (steps.isEmpty()) null else Planner.Plan(row.goal, steps.toMutableList())
    }

    suspend fun save(sessionId: String, plan: Planner.Plan) {
        val stepsJson = json.encodeToString(
            JsonArray.serializer(),
            JsonArray(
                plan.steps.map { s ->
                    buildJsonObject {
                        put("id", s.id)
                        put("intent", s.intent)
                        put("done", s.isDone)
                    }
                }
            )
        )
        val now = System.currentTimeMillis()
        dao.upsert(
            AgentPlanEntity(
                id = "$sessionId:plan",
                sessionId = sessionId,
                goal = plan.goal,
                stepsJson = stepsJson,
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    suspend fun delete(sessionId: String) {
        dao.deleteBySession(sessionId)
    }
}
