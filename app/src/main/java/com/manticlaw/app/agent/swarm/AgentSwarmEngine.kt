package com.manticlaw.app.agent.swarm

import android.util.Log
import com.manticlaw.app.agent.AgentLoop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

enum class SwarmRole {
    RESEARCHER,
    EXECUTOR,
    VERIFIER
}

data class SwarmTask(
    val id: String,
    val role: SwarmRole,
    val prompt: String,
)

data class SwarmResult(
    val taskId: String,
    val role: SwarmRole,
    val success: Boolean,
    val output: String,
)

@Singleton
class AgentSwarmEngine @Inject constructor(
    private val agentLoop: AgentLoop,
    private val sessions: com.manticlaw.app.data.session.SessionRepository,
) {
    private val executorMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * Execute a swarm: researchers/executors run first (in parallel, but
     * serialized through [executorMutex] so device automation never overlaps),
     * then VERIFIER tasks run a SECOND pass with the actual executor outputs
     * injected into their prompt — a verifier that cannot see what the
     * executors produced is not verifying anything.
     *
     * Results are returned in the caller's [tasks] order.
     */
    suspend fun executeSwarm(goal: String, tasks: List<SwarmTask>): List<SwarmResult> = coroutineScope {
        Log.i(TAG, "Starting swarm execution for goal: '$goal' with ${tasks.size} sub-agents")
        val executors = tasks.filter { it.role != SwarmRole.VERIFIER }
        val verifiers = tasks.filter { it.role == SwarmRole.VERIFIER }

        // Phase 1: RESEARCHER + EXECUTOR sub-agents (parallel, mutex-serialized).
        val executorResults = executors.map { task ->
            async(Dispatchers.IO) {
                Log.d(TAG, "Spawning sub-agent [${task.role}] for task: ${task.prompt}")
                runSubAgent(goal, task)
            }
        }.map { it.await() }

        // Phase 2: VERIFIER pass — the verifier sees what the executors
        // actually produced, so it can check execution accuracy/safety.
        val outputs = executorResults.joinToString("\n") { "[${it.role} ${it.success}] ${it.output}" }
        val verifierResults = verifiers.map { task ->
            Log.d(TAG, "Spawning verifier sub-agent [${task.role}] for task: ${task.prompt}")
            val enriched = task.copy(
                prompt = task.prompt +
                    "\n\nSub-agent outputs to verify (success flags included):\n$outputs"
            )
            runSubAgent(goal, enriched)
        }

        // Reorder into the caller's task order.
        val byId = (executorResults + verifierResults).associateBy { it.taskId }
        tasks.map { byId[it.id] ?: SwarmResult(it.id, it.role, false, "Task not executed") }
    }

    private suspend fun runSubAgent(goal: String, task: SwarmTask): SwarmResult {
        val session = sessions.create("[Swarm-${task.role}] ${task.prompt}")
        return try {
            val runSubAgent = suspend {
                agentLoop.start(session, "[Goal: $goal]\n[Role: ${task.role}]\n${task.prompt}")
                val finished = kotlinx.coroutines.withTimeoutOrNull(180_000) {
                    while (true) {
                        val s = sessions.getById(session.id)
                        if (s == null || s.status == com.manticlaw.app.data.model.SessionStatus.DONE ||
                            s.status == com.manticlaw.app.data.model.SessionStatus.FAILED ||
                            s.status == com.manticlaw.app.data.model.SessionStatus.STOPPED
                        ) {
                            break
                        }
                        kotlinx.coroutines.delay(1000)
                    }
                    sessions.getById(session.id)
                }
                if (finished == null) {
                    Log.w(TAG, "Sub-agent ${task.id} timed out — stopping session ${session.id}")
                    agentLoop.stop(session.id)
                }
                val lastMsg = finished?.messages?.lastOrNull {
                    it.role == com.manticlaw.app.data.model.ChatMessage.Role.ASSISTANT
                }?.content
                    ?: if (finished == null) "Sub-agent timed out after 180s." else "Sub-agent execution completed."
                SwarmResult(
                    taskId = task.id,
                    role = task.role,
                    success = finished?.status == com.manticlaw.app.data.model.SessionStatus.DONE,
                    output = lastMsg,
                )
            }

            // Serialize all swarm sub-agents through executorMutex so device automation is never executed concurrently
            executorMutex.withLock { runSubAgent() }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SwarmResult(
                taskId = task.id,
                role = task.role,
                success = false,
                output = "Sub-agent failed: ${e.message}",
            )
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { agentLoop.stop(session.id) }
                runCatching { sessions.delete(session.id) }
            }
        }
    }

    companion object {
        private const val TAG = "AgentSwarmEngine"
    }
}
