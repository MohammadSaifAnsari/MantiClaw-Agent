package com.manticlaw.app.memory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [VectorSearchIndex] — embedded vector and hybrid BM25 retrieval
 * (hash-projection fallback; no embedding model in unit tests).
 */
class VectorSearchIndexTest {

    @Test
    fun `put and search returns top matches by relevance`() = runBlocking {
        val index = VectorSearchIndex()
        index.put("1", "User prefers dark mode and high contrast interface")
        index.put("2", "Open camera and take a selfie photo")
        index.put("3", "Show tomorrow weather forecast in Tokyo")

        val results = index.search("dark mode theme preference", k = 2)
        assertTrue(results.isNotEmpty())
        assertEquals("1", results[0].id)
        assertTrue(results[0].score > 0.3f)
    }

    @Test
    fun `remove document updates index and frequency count`() = runBlocking {
        val index = VectorSearchIndex()
        index.put("doc1", "Send an email to Alice regarding project update")
        index.put("doc2", "Alice called earlier today")

        assertEquals(2, index.size)
        index.remove("doc1")
        assertEquals(1, index.size)

        val results = index.search("email project", k = 2)
        assertTrue(results.isEmpty() || results[0].id != "doc1")
    }

    @Test
    fun `clear empties all vector entries`() = runBlocking {
        val index = VectorSearchIndex()
        index.put("doc1", "Sample document content")
        index.clear()
        assertEquals(0, index.size)
        assertTrue(index.search("sample").isEmpty())
    }
}
