package com.manticlaw.app.agent

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/**
 * Mutable shared state threaded through agent execution for a single session.
 * Modeled after MobileRun's MobileAgentState and QueuedUserMessage.
 *
 * Key capability: [userMessageQueue] allows the UI / voice input to inject
 * mid-task steering commands (e.g. "cancel that and search for hotels instead")
 * while the agent is running, which the agent loop applies on the next step
 * without aborting or restarting the session.
 */
data class AgentSharedState(
    val sessionId: String,
    val userMessageQueue: Channel<String> = Channel(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST),
    val customVariables: MutableMap<String, String> = mutableMapOf(),
    val completedSteps: MutableList<String> = mutableListOf(),
    val platform: String = "android",
)
