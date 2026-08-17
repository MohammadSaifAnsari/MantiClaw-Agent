package com.manticlaw.app.core

/**
 * Application-wide constants.
 *
 * Centralizes magic numbers and configuration values that are used across
 * multiple modules. This improves maintainability and makes it easier to
 * adjust tuning parameters in one place.
 */
object Constants {

    // ---- Agent Loop Timeouts ----

    /** Per-step LLM call timeout in milliseconds. */
    const val STEP_TIMEOUT_MS = 45_000L

    /** Per-session overall timeout in milliseconds (6 minutes). */
    const val SESSION_TIMEOUT_MS = 6 * 60 * 1000L

    /** Maximum steps per agent session. */
    const val MAX_STEPS_DEFAULT = 30

    // ---- Vision / Image Processing ----

    /** Maximum image dimension for VLM input (pixels). */
    const val VLM_MAX_DIMENSION = 768

    /** WebP compression quality (0-100). */
    const val WEBP_QUALITY = 80

    /** Vision cache TTL in milliseconds (5 minutes). */
    const val VISION_CACHE_TTL_MS = 5 * 60 * 1000L

    // ---- Audio / Voice ----

    /** Maximum audio recording duration in milliseconds (60 seconds). */
    const val MAX_RECORDING_DURATION_MS = 60_000

    // ---- Network / HTTP ----

    /** HTTP read timeout for streaming LLM calls (seconds). */
    const val STREAMING_READ_TIMEOUT_SECONDS = 90

    /** HTTP connection pool size. */
    const val HTTP_CONNECTION_POOL_SIZE = 8

    // ---- Gesture / Accessibility ----

    /** Tap stroke duration in milliseconds. */
    const val TAP_STROKE_DURATION_MS = 150L

    /** Long-press stroke duration in milliseconds. */
    const val LONG_PRESS_STROKE_DURATION_MS = 600L

    /** Swipe stroke duration in milliseconds. */
    const val SWIPE_STROKE_DURATION_MS = 300L

    /** Default gesture timeout in milliseconds. */
    const val GESTURE_TIMEOUT_MS = 500

    // ---- Scroll Parameters ----

    /** Default scroll amount as fraction of screen (0.0-1.0). */
    const val SCROLL_AMOUNT_DEFAULT = 0.35f

    /** Minimum scroll amount. */
    const val SCROLL_AMOUNT_MIN = 0.1f

    /** Maximum scroll amount. */
    const val SCROLL_AMOUNT_MAX = 0.5f

    /** Scroll start position as fraction of screen height. */
    const val SCROLL_START_FRACTION = 0.65f

    /** Scroll end position as fraction of screen height. */
    const val SCROLL_END_FRACTION = 0.35f

    // ---- Database / Storage ----

    /** Secure storage key rotation period in days. */
    const val KEY_ROTATION_DAYS = 90L

    /** PBKDF2 iterations for key derivation. */
    const val PBKDF2_ITERATIONS = 65536

    /** AES key size in bits. */
    const val AES_KEY_BITS = 256

    // ---- Event Buffer ----

    /** Maximum events to keep in the UI event buffer. */
    const val EVENT_BUFFER_SIZE = 200

    /** Extra buffer capacity for SharedFlow. */
    const val SHARED_FLOW_EXTRA_CAPACITY = 128

    // ---- Notification IDs ----
    // Using hex values for uniqueness and readability

    const val NOTIF_ID_AGENT_FOREGROUND = 0xC1A
    const val NOTIF_ID_SCREEN_CAPTURE = 0xC4A2
    const val NOTIF_ID_HALO_OVERLAY = 0x0B52
    const val NOTIF_ID_OVERLAY = 0x0B51
    const val NOTIF_ID_SCHEDULED_TASK = 4242

    // ---- Deep Link ----

    /** Custom URL scheme for deep links. */
    const val DEEP_LINK_SCHEME = "manticlaw"

    // ---- WorkManager ----

    /** Prefix for scheduled task work names. */
    const val WORK_PREFIX_SCHEDULED = "manticlaw_scheduled_"

    /** Minimum WorkManager periodic interval in minutes. */
    const val WORK_MIN_INTERVAL_MINUTES = 15L
}
