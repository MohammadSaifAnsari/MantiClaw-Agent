package com.manticlaw.app.data.model

import kotlinx.serialization.Serializable

/**
 * Diagnostic failure classification inspired by MobiAgent's diagnosis and reflection engine.
 */
@Serializable
enum class FailureReason {
    WRONG_ELEMENT,          // Element tapped/interacted with was incorrect or missed
    STALE_UI,               // Screen is still loading, animating, or updating
    PERMISSION_DENIED,      // System or app permission blocked the action
    APP_ERROR_OR_ANR,       // Application crashed or showed 'Not Responding' dialog
    NETWORK_ERROR,          // Network timeout or connectivity error
    UNEXPECTED_APP_STATE,   // Screen state does not match task expectations
    LOOP_DETECTED,          // Agent is cycling between identical states
    UNKNOWN                 // Unclassified failure requiring VLM reflection
}

/**
 * Structured diagnostic result produced by [com.manticlaw.app.agent.verifier.DiagnosisEngine].
 */
@Serializable
data class FailureDiagnosis(
    val reason: FailureReason,
    val confidence: Float,
    val suggestedFix: String,
    val escalateToReplan: Boolean = false,
)
