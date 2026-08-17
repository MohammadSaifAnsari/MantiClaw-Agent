package com.manticlaw.app.memory

import android.util.Log
import com.manticlaw.app.agent.TrajectoryWriter
import com.manticlaw.app.agent.tools.AgenticToolRegistry
import com.manticlaw.app.agent.verifier.SuccessMonitor
import com.manticlaw.app.data.local.ActTreeDao
import com.manticlaw.app.data.local.ActTreeEdgeEntity
import com.manticlaw.app.data.local.ActTreeNodeEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tier 3: Action Record & Replay Cache (AgentRR / ActTree DAG).
 *
 * Implements the AgentRR framework from MobiAgent:
 *  - Models app navigation as a Directed Acyclic Graph (ActTree) where nodes = UI states
 *    and edges = device actions.
 *  - On task start, searches for matching initial state + goal embedding.
 *  - If found, replays the cached action sequence with post-action verification,
 *    achieving 2-3x speedup by skipping LLM generation.
 *  - Aborts replay on any verification failure and hands control back to LLM.
 */
@Singleton
class ActTreeCache @Inject constructor(
    private val dao: ActTreeDao,
    private val embeddingEngine: EmbeddingEngine,
    private val toolRegistry: AgenticToolRegistry,
    private val successMonitor: SuccessMonitor,
) {
    companion object {
        private const val TAG = "ActTreeCache"
        private const val STATE_SIMILARITY_THRESHOLD = 0.82f
        private const val TASK_SIMILARITY_THRESHOLD = 0.75f

        // STATE PRUNING (MobiAgent): when recording a trajectory, a state this
        // similar to an existing node for the app reuses that node instead of
        // growing the DAG with a duplicate — keeps the tree compact and the
        // embedding scan fast. Stricter than the replay-match threshold.
        private const val STATE_DEDUP_THRESHOLD = 0.92f

        // An edge proven flaky this many times is skipped during search
        // (reliable-branch preference, MobiAgent state pruning).
        private const val MIN_FLAKY_FAILURES = 2
    }

    /**
     * Finds a matching cached action sequence in the ActTree DAG for the given initial state and goal.
     * Returns a list of edges to replay, or null on cache miss.
     */
    suspend fun findShortcut(
        currentStateText: String,
        goal: String,
        appPackage: String,
    ): List<ActTreeEdgeEntity>? {
        if (currentStateText.isBlank() || goal.isBlank()) return null

        val nodes = if (appPackage.isNotBlank()) dao.getNodesByPackage(appPackage) else dao.getAllNodes()
        if (nodes.isEmpty()) return null

        val currentVec = embeddingEngine.embed(currentStateText)
            ?: UserProfileStore.hashFallbackVector(currentStateText)
        val goalVec = embeddingEngine.embed(goal)
            ?: UserProfileStore.hashFallbackVector(goal)

        // 1. Find matching start node
        var bestNode: ActTreeNodeEntity? = null
        var bestStateSim = 0f

        for (node in nodes) {
            val nodeVec = UserProfileStore.byteArrayToFloatArray(node.stateEmbedding)
            val sim = UserProfileStore.cosineSimilarity(currentVec, nodeVec)
            if (sim > bestStateSim) {
                bestStateSim = sim
                bestNode = node
            }
        }

        if (bestNode == null || bestStateSim < STATE_SIMILARITY_THRESHOLD) {
            Log.d(TAG, "No matching start node found in ActTree (bestSim=$bestStateSim)")
            return null
        }

        // 2. Traverse edges starting from bestNode matching the goal
        val path = mutableListOf<ActTreeEdgeEntity>()
        var currentNodeId: String = bestNode.id
        val visited = mutableSetOf<String>()

        while (path.size < 15) { // max trajectory depth
            visited.add(currentNodeId)
            val edges = dao.getEdgesFromNode(currentNodeId)
            if (edges.isEmpty()) break

            var bestEdge: ActTreeEdgeEntity? = null
            var bestEdgeSim = 0f

            for (edge in edges) {
                // STATE PRUNING: skip branches proven flaky (replayed and
                // failed repeatedly) — a cached-but-broken action should not
                // win over a fresh LLM attempt.
                if (edge.replayFailureCount >= MIN_FLAKY_FAILURES && edge.replayFailureCount > edge.replaySuccessCount) {
                    continue
                }
                val edgeTaskVec = UserProfileStore.byteArrayToFloatArray(edge.taskEmbeddingsBlob)
                val sim = UserProfileStore.cosineSimilarity(goalVec, edgeTaskVec)
                if (sim > bestEdgeSim) {
                    bestEdgeSim = sim
                    bestEdge = edge
                }
            }

            if (bestEdge != null && bestEdgeSim >= TASK_SIMILARITY_THRESHOLD) {
                path.add(bestEdge)
                currentNodeId = bestEdge.toNodeId
                if (currentNodeId in visited) break // cycle prevention
            } else {
                break
            }
        }

        if (path.isEmpty()) {
            Log.d(TAG, "Found start node but no matching task edge path (bestEdgeSim < threshold)")
            return null
        }

        Log.i(TAG, "ActTree Cache HIT: found ${path.size} step shortcut for goal '$goal'")
        return path
    }

    /**
     * Replays a list of cached edges sequentially with real-time verification.
     * Returns true if all steps executed and verified successfully; false if aborted.
     */
    suspend fun replayWithVerification(
        edges: List<ActTreeEdgeEntity>,
        sessionId: String,
        onStepExecuted: (step: Int, toolName: String, success: Boolean) -> Unit = { _, _, _ -> },
    ): Boolean {
        for ((idx, edge) in edges.withIndex()) {
            val actionJson = edge.serializedAction
            val (toolName, toolArgs) = parseActionJson(actionJson)
            if (toolName.isBlank()) {
                dao.recordReplayFailure(edge.id)
                return false
            }

            Log.d(TAG, "Replaying cached step ${idx + 1}/${edges.size}: $toolName")
            val toolRes = runCatching {
                toolRegistry.dispatch(toolName, toolArgs)
            }.getOrElse { e ->
                Log.w(TAG, "Replayed action $toolName failed: ${e.message}")
                dao.recordReplayFailure(edge.id)
                onStepExecuted(idx, toolName, false)
                return false
            }

            onStepExecuted(idx, toolName, toolRes.success)

            if (!toolRes.success) {
                dao.recordReplayFailure(edge.id)
                return false
            }

            // Post-action verification
            val dummyCall = com.manticlaw.app.data.model.ToolCall(
                id = UUID.randomUUID().toString(),
                name = toolName,
                args = toolArgs,
                result = toolRes.content,
                ok = toolRes.success,
                durationMs = 100L
            )
            val verify = successMonitor.verifyLastDetailed(sessionId, dummyCall)
            if (!verify.ok) {
                Log.w(TAG, "Replay step verification failed at step ${idx + 1} (${verify.reason}) - aborting replay")
                dao.recordReplayFailure(edge.id)
                return false
            }

            dao.recordReplaySuccess(edge.id)
        }

        Log.i(TAG, "ActTree Replay COMPLETED successfully (${edges.size} steps)")
        return true
    }

    /**
     * Records a successful trajectory into the ActTree DAG.
     *
     * STATE PRUNING (MobiAgent): a step whose screen state is (near-)identical
     * to an existing node for the app reuses that node instead of inserting a
     * duplicate, and an already-existing (from, to, action) edge is bumped
     * rather than re-inserted. Keeps the DAG compact — replay lookups stay
     * fast and reliability counts stay meaningful as the cache grows.
     */
    suspend fun recordSuccess(
        goal: String,
        appPackage: String,
        trajectory: List<TrajectoryWriter.TrajectoryStep>,
        stateObservations: List<String>,
    ) {
        if (trajectory.isEmpty()) return

        runCatching {
            val goalVec = embeddingEngine.embed(goal)
                ?: UserProfileStore.hashFallbackVector(goal)
            val goalBlob = UserProfileStore.floatArrayToByteArray(goalVec)

            var prevNodeId: String? = null
            val now = System.currentTimeMillis()
            var insertedNodes = 0
            var insertedEdges = 0
            var reusedNodes = 0
            val nodesForApp = if (appPackage.isNotBlank()) {
                runCatching { dao.getNodesByPackage(appPackage) }.getOrDefault(emptyList()).toMutableList()
            } else {
                mutableListOf()
            }

            for (i in trajectory.indices) {
                val step = trajectory[i]
                val obs = stateObservations.getOrNull(i) ?: "Screen state for step ${step.stepIndex} in $appPackage"
                val stateVec = embeddingEngine.embed(obs)
                    ?: UserProfileStore.hashFallbackVector(obs)

                // STATE PRUNING: reuse the closest existing node when it is
                // near-identical; prevNodeId is excluded so a repeated screen
                // never links back to itself (cycle prevention).
                var nodeId: String? = null
                var bestSim = 0f
                for (existing in nodesForApp) {
                    if (existing.id == prevNodeId) continue
                    val sim = UserProfileStore.cosineSimilarity(
                        stateVec,
                        UserProfileStore.byteArrayToFloatArray(existing.stateEmbedding)
                    )
                    if (sim > bestSim) {
                        bestSim = sim
                        nodeId = existing.id
                    }
                }
                if (nodeId == null || bestSim < STATE_DEDUP_THRESHOLD) {
                    nodeId = UUID.randomUUID().toString()
                    val node = ActTreeNodeEntity(
                        id = nodeId,
                        appPackage = appPackage,
                        stateEmbedding = UserProfileStore.floatArrayToByteArray(stateVec),
                        stateDescription = obs.take(120),
                        createdAt = now,
                    )
                    dao.insertNode(node)
                    nodesForApp.add(node)
                    insertedNodes++
                } else {
                    reusedNodes++
                }

                if (prevNodeId != null && nodeId != prevNodeId) {
                    val argsStr = step.toolArgs?.takeIf { it.isNotBlank() } ?: "{}"
                    val serializedAction = "{\"name\":\"${step.toolName ?: ""}\",\"args\":${Json.parseToJsonElement(
                        argsStr
                    )}}"
                    // EDGE PRUNING: bump the existing edge's success count
                    // instead of inserting a duplicate (from, to, action) edge.
                    val existingEdge = runCatching { dao.getEdgesFromNode(prevNodeId) }
                        .getOrDefault(emptyList())
                        .firstOrNull { it.toNodeId == nodeId && it.serializedAction == serializedAction }
                    if (existingEdge != null) {
                        dao.recordReplaySuccess(existingEdge.id)
                    } else {
                        val edge = ActTreeEdgeEntity(
                            id = UUID.randomUUID().toString(),
                            fromNodeId = prevNodeId,
                            toNodeId = nodeId,
                            serializedAction = serializedAction,
                            taskDescriptionsJson = "[\"${goal.replace("\"", "\\\"")}\"]",
                            taskEmbeddingsBlob = goalBlob,
                            replaySuccessCount = 1,
                            replayFailureCount = 0,
                            createdAt = now,
                        )
                        dao.insertEdge(edge)
                        insertedEdges++
                    }
                }

                prevNodeId = nodeId
            }

            Log.i(
                TAG,
                "Recorded $insertedNodes new nodes / $insertedEdges new edges " +
                    "($reusedNodes state-pruned) for '$goal' in $appPackage"
            )
        }.onFailure { e ->
            Log.w(TAG, "Failed recording trajectory to ActTree: ${e.message}")
        }
    }

    private fun parseActionJson(jsonStr: String): Pair<String, String> {
        return runCatching {
            val root = Json.parseToJsonElement(jsonStr).jsonObject
            val name = root["name"]?.jsonPrimitive?.content ?: ""
            val args = root["args"]?.toString() ?: "{}"
            name to args
        }.getOrDefault("" to "{}")
    }
}
