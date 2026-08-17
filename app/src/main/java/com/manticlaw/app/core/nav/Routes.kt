package com.manticlaw.app.core.nav

import kotlinx.serialization.Serializable

/**
 * Typed navigation routes for type-safe navigation.
 *
 * Replaces string-based routes with serializable route classes to prevent
 * typos and enable compile-time checking of navigation arguments.
 */
object Routes {
    @Serializable
    data class Chat(val sessionId: String? = null) {
        fun createRoute(sessionId: String? = null): String {
            return if (sessionId != null) "chat?sessionId=$sessionId" else "chat"
        }
    }

    @Serializable
    object Sessions {
        fun createRoute(): String = "sessions"
    }

    @Serializable
    object Memory {
        fun createRoute(): String = "memory"
    }

    @Serializable
    object Schedule {
        fun createRoute(): String = "schedule"
    }

    @Serializable
    data class Settings(val tab: String? = null) {
        fun createRoute(tab: String? = null): String {
            return if (tab != null) "settings?tab=$tab" else "settings"
        }
    }

    // U-M15: removed `Routes.SessionDetail` — dead code. The app navigates
    // from SessionsScreen back to Chat with `chat?sessionId=$id` (handled by
    // the Chat route's optional sessionId arg), so SessionDetail was never
    // registered in NavGraph.kt and never invoked. Left as a comment to
    // prevent re-introduction.

    // Backward compatibility constants
    const val CHAT_ROUTE = "chat"
    const val SESSIONS_ROUTE = "sessions"
    const val MEMORY_ROUTE = "memory"
    const val SCHEDULE_ROUTE = "schedule"
    const val SETTINGS_ROUTE = "settings"
    const val SKILLS_ROUTE = "skills"
    const val APP_CARDS_ROUTE = "app_cards"
    const val TRIGGERS_ROUTE = "triggers"
    const val DIAGNOSTICS_ROUTE = "diagnostics"
}
