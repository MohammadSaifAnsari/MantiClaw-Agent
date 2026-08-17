package com.manticlaw.app.deeplink

import android.content.Context
import android.content.Intent
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Deep link handler for session-based navigation.
 *
 * Supports URLs like:
 *   manticlaw://session/{sessionId}
 *   https://manticlaw.app/session/{sessionId}
 */
@Singleton
class DeepLinkHandler @Inject constructor(
    @ApplicationContext private val ctx: Context,
) {
    companion object {
        const val SCHEME = "manticlaw"
        const val HOST_SESSION = "session"
        const val HOST_SKILL = "skill"

        fun createSessionUri(sessionId: String): Uri {
            return Uri.Builder()
                .scheme(SCHEME)
                .authority(HOST_SESSION)
                .path("/")
                .appendQueryParameter("id", sessionId)
                .build()
        }

        fun isManticlawDeepLink(intent: Intent?): Boolean {
            if (intent == null) return false
            val uri = intent.data ?: return false
            // S-M2: exact host equality (or strict *.manticlaw.app suffix) —
            // the previous `contains("manticlaw")` check was spoofable by any
            // attacker-controlled domain like "evil-manticlaw.example.com".
            return uri.scheme == SCHEME ||
                uri.host == "manticlaw.app" ||
                uri.host?.endsWith(".manticlaw.app") == true
        }

        fun extractSessionId(intent: Intent?): String? {
            if (intent == null) return null
            val uri = intent.data ?: return null

            val id = when {
                uri.path?.contains("/session/") == true -> uri.lastPathSegment
                uri.scheme == SCHEME && uri.host == HOST_SESSION && !uri.path.isNullOrBlank() && uri.path != "/" -> uri.lastPathSegment
                uri.scheme == SCHEME -> uri.getQueryParameter("id") ?: if (uri.host != HOST_SESSION && !uri.host.isNullOrBlank()) uri.host else null
                else -> null
            }
            return id?.takeIf { it.isNotBlank() }
        }
    }

    /** Open a specific session by ID via deep link. */
    fun openSession(sessionId: String) {
        val uri = createSessionUri(sessionId)
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        runCatching { ctx.startActivity(intent) }
    }

    val pendingSessionId = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val pendingSharedText = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    fun consumePendingSessionId(): String? {
        val current = pendingSessionId.value
        pendingSessionId.value = null
        return current
    }

    fun consumePendingSharedText(): String? {
        val current = pendingSharedText.value
        pendingSharedText.value = null
        return current
    }

    /** Parse an incoming intent to see if it's a deep link or shared text intake. */
    fun handleIntent(intent: Intent?): DeepLinkResult {
        if (intent?.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank()) {
                pendingSharedText.value = text
                return DeepLinkResult.SHARED_TEXT(text)
            }
        }

        if (!isManticlawDeepLink(intent)) return DeepLinkResult.NONE

        val sessionId = extractSessionId(intent)
        return if (sessionId != null) {
            pendingSessionId.value = sessionId
            DeepLinkResult.SESSION_OPEN(sessionId)
        } else {
            DeepLinkResult.INVALID
        }
    }
}

sealed class DeepLinkResult {
    data object NONE : DeepLinkResult()
    data class SESSION_OPEN(val sessionId: String) : DeepLinkResult()
    data class SHARED_TEXT(val text: String) : DeepLinkResult()
    data object INVALID : DeepLinkResult()
}
