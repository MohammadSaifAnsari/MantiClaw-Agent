package com.manticlaw.app.agent.tools

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Coroutine-context element carrying the session id on whose behalf a tool
 * dispatch runs.
 *
 * Shared with [com.manticlaw.app.accessibility.AccessibilityExecutor] so
 * per-session dispatch failure reasons stay keyed to the right session even
 * when two sessions dispatch concurrently through the singleton executor.
 * See [com.manticlaw.app.agent.AgentLoop] — every tool dispatch is wrapped in
 * `withContext(DispatchSessionId(sessionId))`.
 */
class DispatchSessionId(val id: String) :
    AbstractCoroutineContextElement(DispatchSessionId) {

    companion object Key : CoroutineContext.Key<DispatchSessionId>
}
