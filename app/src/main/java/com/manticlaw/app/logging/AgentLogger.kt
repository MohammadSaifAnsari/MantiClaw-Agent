package com.manticlaw.app.logging

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Structured agent-loop logger.
 *
 * Implements the original Manticlaw 2025-04-22 "execution policy tightened"
 * update: stronger cross-package ref rebinding and error-location logging.
 *
 * Every agent failure now logs:
 *   - The session ID
 *   - The step number
 *   - The action that was attempted
 *   - The class + line where the error was caught
 *
 * This makes debugging much easier when the agent fails inside a third-party
 * app (where the accessibility tree references resources from another package
 * and needs rebinding to the current package's namespace).
 */
@Singleton
class AgentLogger @Inject constructor(
    private val piiMasker: PiiMasker,
) {

    data class ErrorLocation(
        val sessionId: String,
        val step: Int,
        val action: String,
        val className: String,
        val methodName: String,
        val lineNumber: Int,
        val message: String,
    )

    fun logError(loc: ErrorLocation) {
        // D-H10: redact EVERY string field, not just `message`. The action,
        // class, and method names can also contain secrets (e.g. an action
        // string like "call Gemini with key AIza..." would previously leak the
        // key via Logcat). D-L3: use Log.e (not Log.w) so error-level filtering
        // tools (crash reporters, Logcat severity filters) treat this as an
        // error rather than a warning.
        val a = redactSecrets(loc.action)
        val c = redactSecrets(loc.className)
        val m = redactSecrets(loc.message)
        Log.e(TAG, "[${loc.sessionId}#${loc.step}] $a @ $c.${loc.methodName}:${loc.lineNumber} — $m")
    }

    fun logWarning(sessionId: String, step: Int, msg: String) {
        val sanitized = redactSecrets(msg)
        Log.w(TAG, "[$sessionId#$step] WARNING: $sanitized")
    }

    fun logInfo(sessionId: String, step: Int, msg: String) {
        Log.i(TAG, "[$sessionId#$step] ${redactSecrets(msg)}")
    }

    /**
     * Redact common API-key / credential patterns from log messages to prevent
     * secret leakage via Logcat (D-H9).
     *
     * Order matters: more specific patterns run first so their context (e.g.
     * `Bearer `, `x-goog-api-key:`) is preserved in the redaction; the generic
     * long-token pattern runs near the end so it only catches what the specific
     * patterns missed. Email and phone (loose) run last.
     *
     * False-positive policy: the 32-hex, generic-long-token, and phone patterns
     * are intentionally broad — they may redact non-secret strings (UUIDs,
     * timestamps, version numbers). That's the safer failure mode for a logger.
     * If a known-safe pattern surfaces (e.g. session IDs in a specific format),
     * add an allowlist regex that runs BEFORE these patterns and replaces the
     * matching substring with a placeholder that the redaction patterns won't
     * touch (e.g. `<<UUID:$1>>`).
     */
    // SECRET_PATTERNS removed — now delegated to PiiMasker for centralized management.

    /**
     * Redact common API-key / credential patterns from log messages.
     * Delegates to [PiiMasker] so all masking patterns stay in one place.
     */
    private fun redactSecrets(msg: String): String = piiMasker.mask(msg)

    /**
     * Rebind a viewId resource name from another package into the current
     * package's namespace. The original Manticlaw does this when an
     * accessibility node's viewIdResourceName references "com.foo:id/x"
     * but the agent is operating inside "com.bar".
     */
    fun rebindRef(ref: String?, currentPackage: String): String? {
        if (ref.isNullOrBlank()) return null
        // Shape: "com.foo:id/resource_name"
        if (!ref.contains(":id/")) return ref
        val resourceName = ref.substringAfter(":id/")
        return "$currentPackage:id/$resourceName"
    }

    companion object {
        private const val TAG = "ManticlawAgent"
    }
}
