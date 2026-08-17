package com.manticlaw.app.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SemanticSearchEngine] — TF-IDF-style retrieval
 * (hash-projection fallback; no embedding model in unit tests).
 */
class SemanticSearchEngineTest {

    @Test
    fun `index and search by exact word match`() = runBlocking {
        val s = SemanticSearchEngine()
        s.index("d1", "reddit budget travel tips")
        s.index("d2", "weather forecast today")
        val results = s.search("reddit", k = 2)
        assertEquals(1, results.size)
        assertEquals("d1", results[0].docId)
        assertTrue(results[0].score > 0f)
    }

    @Test
    fun `search returns top-k`() = runBlocking {
        val s = SemanticSearchEngine()
        s.index("d1", "parrot photos gallery")
        s.index("d2", "parrot videos gallery")
        s.index("d3", "weather forecast")
        val results = s.search("parrot", k = 2)
        assertEquals(2, results.size)
        assertTrue(results.all { it.docId in setOf("d1", "d2") })
    }

    @Test
    fun `remove drops from index`() = runBlocking {
        val s = SemanticSearchEngine()
        s.index("d1", "content")
        s.remove("d1")
        assertEquals(0, s.size)
        assertTrue(s.search("content").isEmpty())
    }

    @Test
    fun `stop words are filtered`() = runBlocking {
        val s = SemanticSearchEngine()
        s.index("d1", "the quick brown fox")
        // "the" is a stop word — searching for it should return 0 results.
        val results = s.search("the", k = 5)
        // The query tokenizes to ["the"] which is filtered, so search returns emptyList().
        assertTrue("stop-word query should return empty results", results.isEmpty())
    }

    @Test
    fun `empty query returns zero-score results`() = runBlocking {
        val s = SemanticSearchEngine()
        s.index("d1", "some content")
        val results = s.search("", k = 5)
        assertTrue(results.isEmpty())
    }

    @Test
    fun `clear empties the index`() = runBlocking {
        val s = SemanticSearchEngine()
        s.index("d1", "content")
        s.index("d2", "more content")
        s.clear()
        assertEquals(0, s.size)
    }
}
