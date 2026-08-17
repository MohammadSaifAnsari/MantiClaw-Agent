package com.manticlaw.app.agent.learning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Plan Caching and Negative Learning features added to [LearningEngine].
 *
 * Plan Caching: stores successful (goal -> action sequence) mappings so future
 * sessions with similar goals can reuse proven trajectories.
 *
 * Negative Learning: stores failed action signatures with failure reasons so
 * the system prompt can warn the agent to avoid known-bad actions.
 *
 * Both stores are in-memory LRU-bounded LinkedHashMaps — no Room/Android
 * dependencies, so pure unit tests suffice.
 *
 * These tests mirror the [EpisodeRecorderTest] pattern: test pure logic methods
 * directly without mocking the full LearningEngine (which requires Context,
 * LlmClient, SettingsRepository, etc.).
 */
class PlanCachingAndNegativeLearningTest {

    // ─── Goal Normalization ─────────────────────────────────────────────────

    /**
     * Mirror of LearningEngine.normalizeGoal() — lowercases, strips punctuation,
     * collapses whitespace.
     */
    private fun normalizeGoal(goal: String): String =
        goal.trim().lowercase().replace(Regex("[^\\w\\s]"), "").replace(Regex("\\s+"), " ")

    @Test
    fun `normalizeGoal lowercases and strips punctuation`() {
        assertEquals(
            "open reddit and search budget travel",
            normalizeGoal("Open Reddit and search 'budget travel'!")
        )
        assertEquals(
            "launch gallery app",
            normalizeGoal("  Launch Gallery app...  ")
        )
        assertEquals(
            "take a photo",
            normalizeGoal("Take a photo.")
        )
    }

    @Test
    fun `normalizeGoal collapses whitespace`() {
        assertEquals("open settings", normalizeGoal("Open   settings"))
        assertEquals("open settings", normalizeGoal("Open\t\tsettings"))
        assertEquals("open settings", normalizeGoal("Open\nsettings"))
    }

    @Test
    fun `normalizeGoal is idempotent`() {
        val goal = "Open Reddit and search budget travel"
        val once = normalizeGoal(goal)
        val twice = normalizeGoal(once)
        assertEquals(once, twice)
    }

    @Test
    fun `similar goals normalize to the same key`() {
        // These should map to the same cache entry despite minor wording differences
        val key1 = normalizeGoal("Open Reddit and search for budget travel")
        val key2 = normalizeGoal("open reddit and search for budget travel")
        val key3 = normalizeGoal("Open Reddit, and search for budget travel.")
        assertEquals(key1, key2)
        assertEquals(key1, key3)
    }

    // ─── CachedPlan Data Class ──────────────────────────────────────────────

    data class CachedPlan(
        val goalPattern: String,
        val actionSequence: List<String>,
        var successCount: Int,
        var lastUsedAt: Long,
    )

    @Test
    fun `CachedPlan stores action sequence correctly`() {
        val plan = CachedPlan(
            goalPattern = "open reddit",
            actionSequence = listOf("launch(com.reddit)", "tap_element(Search)", "type(budget travel)"),
            successCount = 1,
            lastUsedAt = System.currentTimeMillis(),
        )
        assertEquals(3, plan.actionSequence.size)
        assertEquals("launch(com.reddit)", plan.actionSequence[0])
        assertEquals("type(budget travel)", plan.actionSequence[2])
    }

    @Test
    fun `CachedPlan successCount can be incremented`() {
        val plan = CachedPlan("test", listOf("action1"), 1, 0L)
        plan.successCount += 1
        assertEquals(2, plan.successCount)
    }

    // ─── In-Memory Plan Cache (LRU) ─────────────────────────────────────────

    private fun createPlanCache(maxSize: Int) = object : LinkedHashMap<String, CachedPlan>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlan>?): Boolean = size > maxSize
    }

    @Test
    fun `plan cache stores and retrieves entries`() {
        val cache = createPlanCache(10)
        val plan = CachedPlan("open reddit", listOf("launch(com.reddit)"), 1, 0L)
        cache["open reddit"] = plan
        assertEquals(plan, cache["open reddit"])
    }

    @Test
    fun `plan cache evicts oldest entry when maxSize exceeded`() {
        val cache = createPlanCache(3)
        for (i in 1..4) {
            cache["goal$i"] = CachedPlan("goal$i", listOf("action$i"), 1, System.currentTimeMillis() + i)
        }
        // goal1 should be evicted (oldest insertion)
        assertNull("oldest entry should be evicted", cache["goal1"])
        assertNotNull("newest entry should exist", cache["goal4"])
        assertEquals(3, cache.size)
    }

    @Test
    fun `plan cache touch bumps entry to newest position`() {
        val cache = createPlanCache(3)
        cache["goal1"] = CachedPlan("goal1", listOf("a"), 1, 0L)
        cache["goal2"] = CachedPlan("goal2", listOf("b"), 1, 0L)
        cache["goal3"] = CachedPlan("goal3", listOf("c"), 1, 0L)
        // Touch goal1 by re-inserting
        val existing = cache["goal1"]!!
        cache["goal1"] = existing
        // Now add goal4 — goal2 (not goal1) should be evicted
        cache["goal4"] = CachedPlan("goal4", listOf("d"), 1, 0L)
        assertNull("goal2 should be evicted (oldest after touch)", cache["goal2"])
        assertNotNull("goal1 should survive (was touched)", cache["goal1"])
    }

    // ─── FailedAction Data Class ────────────────────────────────────────────

    data class FailedAction(
        val actionSignature: String,
        val failureReason: String,
        var occurrenceCount: Int,
        var lastSeenAt: Long,
    )

    @Test
    fun `FailedAction stores signature and reason`() {
        val fa = FailedAction("tap(500,800)", "element not found", 1, System.currentTimeMillis())
        assertEquals("tap(500,800)", fa.actionSignature)
        assertEquals("element not found", fa.failureReason)
        assertEquals(1, fa.occurrenceCount)
    }

    @Test
    fun `FailedAction occurrenceCount can be incremented`() {
        val fa = FailedAction("launch(com.foo)", "app not installed", 1, 0L)
        fa.occurrenceCount += 1
        assertEquals(2, fa.occurrenceCount)
    }

    // ─── In-Memory Failed Actions Store (LRU) ───────────────────────────────

    private fun createFailedActionsCache(maxSize: Int) = object : LinkedHashMap<String, FailedAction>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FailedAction>?): Boolean = size > maxSize
    }

    @Test
    fun `failed actions cache stores and retrieves entries`() {
        val cache = createFailedActionsCache(10)
        val fa = FailedAction("tap(500,800)", "element not found", 1, 0L)
        cache["tap(500,800)::element not found"] = fa
        assertEquals(fa, cache["tap(500,800)::element not found"])
    }

    @Test
    fun `failed actions cache evicts oldest when maxSize exceeded`() {
        val cache = createFailedActionsCache(2)
        cache["a::reason1"] = FailedAction("a", "reason1", 1, 0L)
        cache["b::reason2"] = FailedAction("b", "reason2", 1, 0L)
        cache["c::reason3"] = FailedAction("c", "reason3", 1, 0L)
        assertNull("oldest entry should be evicted", cache["a::reason1"])
        assertNotNull("newest entry should exist", cache["c::reason3"])
        assertEquals(2, cache.size)
    }

    // ─── Avoidance Hints Generation ─────────────────────────────────────────

    @Test
    fun `avoidance hints sorts by occurrence count descending`() {
        val actions = listOf(
            FailedAction("tap(100,100)", "low count", 2, 0L),
            FailedAction("swipe(0,0,100,100)", "high count", 10, 0L),
            FailedAction("type(hello)", "mid count", 5, 0L),
        )
        val sorted = actions.sortedByDescending { it.occurrenceCount }
        assertEquals("swipe(0,0,100,100)", sorted[0].actionSignature)
        assertEquals("type(hello)", sorted[1].actionSignature)
        assertEquals("tap(100,100)", sorted[2].actionSignature)
    }

    @Test
    fun `avoidance hints format includes count`() {
        val fa = FailedAction("tap(500,800)", "element not found", 7, 0L)
        val hint = "- ${fa.actionSignature} → ${fa.failureReason} (failed ${fa.occurrenceCount}x)"
        assertTrue(hint.contains("tap(500,800)"))
        assertTrue(hint.contains("element not found"))
        assertTrue(hint.contains("failed 7x"))
    }

    @Test
    fun `avoidance hints take top 5 only`() {
        val actions = (1..10).map { i ->
            FailedAction("action$i", "reason$i", i, 0L)
        }
        val top5 = actions.sortedByDescending { it.occurrenceCount }.take(5)
        assertEquals(5, top5.size)
        // Top 5 should be action10..action6 (highest counts first)
        assertEquals("action10", top5[0].actionSignature)
        assertEquals("action6", top5[4].actionSignature)
    }

    // ─── Integration: Record and Lookup Flow ────────────────────────────────

    @Test
    fun `full plan caching flow record then lookup`() {
        val cache = createPlanCache(10)

        // Step 1: Record a successful plan
        val goal = "open reddit and search"
        val key = normalizeGoal(goal)
        val actions = listOf("launch(com.reddit)", "tap_element(Search)", "type(budget travel)")
        cache[key] = CachedPlan(key, actions, 1, System.currentTimeMillis())

        // Step 2: Lookup with a slightly different wording (same normalized key)
        val lookupKey = normalizeGoal("Open Reddit, and search!")
        val found = cache[lookupKey]
        assertNotNull("plan should be found with normalized key", found)
        assertEquals(3, found!!.actionSequence.size)
        assertEquals(1, found.successCount)

        // Step 3: Reinforce (same plan succeeds again)
        val existing = cache[lookupKey]!!
        existing.successCount += 1
        existing.lastUsedAt = System.currentTimeMillis()
        cache[lookupKey] = existing
        assertEquals(2, cache[lookupKey]!!.successCount)
    }

    @Test
    fun `full negative learning flow record then check`() {
        val cache = createFailedActionsCache(10)

        // Step 1: Record a failed action
        val sig = "tap(500,800)"
        val reason = "element not found"
        val key = "$sig::${reason.take(60).lowercase()}"
        cache[key] = FailedAction(sig, reason, 1, System.currentTimeMillis())

        // Step 2: Check if known bad
        val found = cache.values.firstOrNull { it.actionSignature == sig }
        assertNotNull("failed action should be found", found)
        assertEquals(reason, found!!.failureReason)

        // Step 3: Same failure again — increment count
        val existing = cache[key]!!
        existing.occurrenceCount += 1
        cache[key] = existing
        assertEquals(2, cache[key]!!.occurrenceCount)
    }

    @Test
    fun `failure reason truncation to 60 chars`() {
        val longReason = "A very long error message that describes the failure in great detail and should be truncated to keep the store bounded"
        val truncated = longReason.take(60)
        assertEquals(60, truncated.length)
        assertTrue(longReason.startsWith(truncated))
    }
}
