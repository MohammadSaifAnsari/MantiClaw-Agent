package com.manticlaw.app.agent.verifier

import android.util.Log
import com.manticlaw.app.data.model.FailureDiagnosis
import com.manticlaw.app.data.model.FailureReason
import com.manticlaw.app.data.model.ToolCall
import com.manticlaw.app.vision.VlmClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Diagnostic failure engine inspired by MobiAgent's diagnosis-based reflection mechanism.
 *
 * Instead of naive blind retries, this engine analyzes failed actions and screen state,
 * classifies the failure root cause, and generates targeted recovery guidance.
 */
@Singleton
class DiagnosisEngine @Inject constructor(
    private val successMonitor: SuccessMonitor,
    private val vlmClient: VlmClient,
) {
    companion object {
        private const val TAG = "DiagnosisEngine"
    }

    /**
     * Diagnoses a failed tool action and returns a typed [FailureDiagnosis].
     */
    suspend fun diagnose(
        failedAction: ToolCall,
        verifyResult: SuccessMonitor.VerifyResult,
        screenshotBytes: ByteArray?,
        consecutiveFailures: Int,
    ): FailureDiagnosis {
        Log.d(TAG, "Diagnosing failure for '${failedAction.name}' (reason: ${verifyResult.reason}, failures: $consecutiveFailures)")

        // 1. Fast heuristic path based on deterministic verifyResult reason codes
        when (verifyResult.reason) {
            "app_error_or_anr" -> return FailureDiagnosis(
                reason = FailureReason.APP_ERROR_OR_ANR,
                confidence = 0.95f,
                suggestedFix = "The app encountered an error or ANR. Consider restarting the app with launch_app.",
                escalateToReplan = true,
            )

            "no_screen_drift" -> {
                return if (consecutiveFailures >= 3) {
                    FailureDiagnosis(
                        reason = FailureReason.LOOP_DETECTED,
                        confidence = 0.90f,
                        suggestedFix = "Agent is looping on the same screen state without progress. Try pressing back or using an alternative navigation route.",
                        escalateToReplan = true,
                    )
                } else {
                    FailureDiagnosis(
                        reason = FailureReason.STALE_UI,
                        confidence = 0.80f,
                        suggestedFix = "The screen did not change. The app may still be loading or rendering. Wait briefly and retry.",
                        escalateToReplan = false,
                    )
                }
            }

            "misclick_or_dead_service" -> return FailureDiagnosis(
                reason = FailureReason.WRONG_ELEMENT,
                confidence = 0.85f,
                suggestedFix = "The tap missed the intended element or targeted a non-interactive area. Use element grounding to refine target coordinates.",
                escalateToReplan = false,
            )

            "dispatch_failed" -> {
                val err = failedAction.result?.lowercase() ?: ""
                if (err.contains("permission") || err.contains("security")) {
                    return FailureDiagnosis(
                        reason = FailureReason.PERMISSION_DENIED,
                        confidence = 0.90f,
                        suggestedFix = "A required permission was denied. The user must grant permission to continue.",
                        escalateToReplan = true,
                    )
                }
                if (err.contains("timeout") || err.contains("connect") || err.contains("network")) {
                    return FailureDiagnosis(
                        reason = FailureReason.NETWORK_ERROR,
                        confidence = 0.85f,
                        suggestedFix = "Network or connection error occurred. Check connectivity and retry.",
                        escalateToReplan = false,
                    )
                }
            }
        }

        // 2. VLM-assisted visual reflection when screenshot is available and failures are repeated
        if (screenshotBytes != null && consecutiveFailures >= 2) {
            val vlmDiagnosis = runCatching {
                val argsText = failedAction.args?.take(60) ?: "{}"
                val prompt = "Diagnose why the mobile action '${failedAction.name}' with args '$argsText' failed on this screen. Is there a popup dialog, wrong element, or loading state? Keep explanation under 2 sentences."
                vlmClient.describe(screenshotBytes, prompt)
            }.getOrNull()

            if (!vlmDiagnosis.isNullOrBlank()) {
                return FailureDiagnosis(
                    reason = FailureReason.UNEXPECTED_APP_STATE,
                    confidence = 0.85f,
                    suggestedFix = vlmDiagnosis.trim(),
                    escalateToReplan = consecutiveFailures >= 3,
                )
            }
        }

        // 3. Fallback generic diagnosis
        return FailureDiagnosis(
            reason = FailureReason.UNKNOWN,
            confidence = 0.50f,
            suggestedFix = "Action failed with result: ${failedAction.result?.take(100) ?: "failed"}. Adjust arguments or try an alternative approach.",
            escalateToReplan = consecutiveFailures >= 3,
        )
    }

    /**
     * Builds a grounded error observation message to feed back to the LLM.
     */
    fun buildErrorObservation(diagnosis: FailureDiagnosis, action: ToolCall): String {
        return """
            [FAILURE DIAGNOSIS - MobiAgent Reflection]
            Action: ${action.name}
            Identified Root Cause: ${diagnosis.reason.name} (Confidence: ${(diagnosis.confidence * 100).toInt()}%)
            Recovery Recommendation: ${diagnosis.suggestedFix}
            ${if (diagnosis.escalateToReplan) "NOTE: Multiple consecutive failures occurred. Please restructure your plan." else "Please apply the suggested fix and try again."}
        """.trimIndent()
    }
}
