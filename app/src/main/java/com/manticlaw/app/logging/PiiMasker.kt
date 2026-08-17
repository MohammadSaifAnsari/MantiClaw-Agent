package com.manticlaw.app.logging

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Centralized PII and credential masking utility.
 *
 * Applied in all paths where user-generated content or UI observations are
 * written to persistent storage (Room DB, episode recorder, memory tiers)
 * or streamed to external LLM providers:
 *
 *   - [AgentLogger.redactSecrets] for Logcat output
 *   - [EpisodeRecorder.recordStep] for accessibility tree snapshots stored in memory
 *   - [MultiTierMemory.addShortTerm] / [addWorking] for in-memory tier content
 *
 * Patterns (in priority order — most specific first):
 *   1. Provider-specific API key prefixes (sk-, AIza-, nvapi-, etc.)
 *   2. JWTs and long base64/hex tokens
 *   3. OTP patterns: isolated 4–8 digit sequences in numeric-only context
 *   4. Credit card numbers: 16-digit sequences (with or without spaces/dashes)
 *   5. Password/secret input nodes (detected by [ManticlawAccessibilityService.filterSensitiveText])
 *   6. Email addresses and phone numbers (loose — may false-positive on timestamps)
 *
 * False-positive policy: we prefer to over-redact rather than leak. UUIDs,
 * version numbers, and other numeric strings may occasionally be redacted.
 * Known-safe patterns can be added to the allow-list regex list at the top.
 */
@Singleton
class PiiMasker @Inject constructor() {

    /**
     * Mask all PII/credential patterns found in [text].
     *
     * @return the sanitized string with sensitive substrings replaced by [REDACTED].
     */
    fun mask(text: String): String {
        if (text.isBlank()) return text
        var result = text
        for (pattern in SECRET_PATTERNS) {
            result = pattern.replace(result, "[REDACTED]")
        }
        return result
    }

    /**
     * Mask [text] but truncate to [maxLength] characters after masking.
     * Useful for log lines and observation storage where size matters.
     */
    fun maskAndTruncate(text: String, maxLength: Int = 500): String =
        mask(text).take(maxLength)

    companion object {
        /**
         * Ordered list of PII/secret regex patterns.
         *
         * Order matters: more specific patterns run first so their prefixes
         * (`Bearer `, `x-goog-api-key:`) are preserved in context.
         * Generic catch-alls run last.
         */
        private val SECRET_PATTERNS: List<Regex> = listOf(
            // ---- Provider-specific API key prefixes (longest-match-first) ----
            Regex("sk-or-[A-Za-z0-9_\\-]+"), // OpenRouter
            Regex("sk-ant-[A-Za-z0-9_\\-]+"), // Anthropic
            Regex("sk-[A-Za-z0-9_\\-]{20,}"), // OpenAI (also matches above; listed after)
            Regex("AIza[A-Za-z0-9_\\-]{30,}"), // Google / Gemini
            Regex("nvapi-[A-Za-z0-9_\\-]+"), // NVIDIA
            Regex("xox[bpoa]-[A-Za-z0-9-]+"), // Slack
            Regex("gh[pousr]_[A-Za-z0-9]{30,}"), // GitHub
            Regex("AKIA[A-Z0-9]{16}"), // AWS access key ID
            // ---- Structured token formats ----
            Regex("eyJ[A-Za-z0-9_\\-]+\\.eyJ[A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]+"), // JWT
            Regex("\\b[A-Fa-f0-9]{32}\\b"), // 32-hex (GLM/Zhipu, Minimax, MD5)
            // ---- Header / param forms ----
            Regex("Bearer\\s+[A-Za-z0-9_\\-\\.=]+"),
            Regex("x-goog-api-key:\\s*[A-Za-z0-9_\\-]+"),
            Regex("api_key[\"']?\\s*[:=]\\s*[\"']?[A-Za-z0-9_\\-]+", RegexOption.IGNORE_CASE),
            Regex("\"apiKey\"\\s*:\\s*\"[^\"]+\"", RegexOption.IGNORE_CASE),
            Regex("webhooks/\\d+/[A-Za-z0-9_\\-]+"),
            Regex("hooks\\.slack\\.com/services/\\S+"),
            Regex("app_secret[\"']?\\s*[:=]\\s*[\"']?[A-Za-z0-9_\\-]+", RegexOption.IGNORE_CASE),
            // ---- OTP: 4-8 isolated digits in an OTP/verification context ----
            // Match digit-only sequences that appear after OTP keywords (e.g. "code is 123456", "OTP: 9876").
            Regex("(?i)(?:otp|verification|passcode|code|pin)\\s*(?:is|[:#=-])?\\s*(\\b\\d{4,8}\\b)"),
            // ---- Credit card: 16 consecutive digits (with optional spaces/dashes) ----
            Regex("\\b(\\d{4}[\\s\\-]?){3}\\d{4}\\b"),
            // ---- Generic catch-alls (most aggressive — run last) ----
            Regex("[A-Za-z0-9+/=]{40,}"), // generic long base64/hex token
            Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}"), // email
            // Phone (loose — may false-positive on timestamps/version numbers):
            Regex("\\+?\\d{1,3}?[-. ]?\\(?\\d{3}\\)?[-. ]?\\d{3}[-. ]?\\d{4}"),
        )
    }
}
