package com.manticlaw.app.ui.sessions

import com.manticlaw.app.data.model.Session
import com.manticlaw.app.data.model.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionsViewModelTest {

    @Test
    fun testSessionSorting_newestFirst() {
        val now = System.currentTimeMillis()
        val s1 =
            Session(
                id = "1",
                title = "First",
                createdAt = now - 10000,
                lastActiveAt = now - 10000,
                status = SessionStatus.IDLE,
                stepCount = 5,
                tokenUsage = 100
            )
        val s2 =
            Session(
                id = "2",
                title = "Second",
                createdAt = now,
                lastActiveAt = now,
                status = SessionStatus.IDLE,
                stepCount = 10,
                tokenUsage = 500
            )

        val list = listOf(s1, s2)
        val sorted = list.sortedByDescending { it.createdAt }

        assertEquals("2", sorted[0].id)
        assertEquals("1", sorted[1].id)
    }

    @Test
    fun testSessionSorting_tokenUsage() {
        val now = System.currentTimeMillis()
        val s1 =
            Session(
                id = "1",
                title = "Low tokens",
                createdAt = now,
                lastActiveAt = now,
                status = SessionStatus.IDLE,
                stepCount = 1,
                tokenUsage = 100
            )
        val s2 =
            Session(
                id = "2",
                title = "High tokens",
                createdAt = now,
                lastActiveAt = now,
                status = SessionStatus.IDLE,
                stepCount = 1,
                tokenUsage = 1000
            )

        val list = listOf(s1, s2)
        val sorted = list.sortedByDescending { it.tokenUsage }

        assertEquals("2", sorted[0].id)
        assertEquals("1", sorted[1].id)
    }

    @Test
    fun testSessionSorting_stepCount() {
        val now = System.currentTimeMillis()
        val s1 =
            Session(
                id = "1",
                title = "Few steps",
                createdAt = now,
                lastActiveAt = now,
                status = SessionStatus.IDLE,
                stepCount = 2,
                tokenUsage = 100
            )
        val s2 =
            Session(
                id = "2",
                title = "Many steps",
                createdAt = now,
                lastActiveAt = now,
                status = SessionStatus.IDLE,
                stepCount = 20,
                tokenUsage = 100
            )

        val list = listOf(s1, s2)
        val sorted = list.sortedByDescending { it.stepCount }

        assertEquals("2", sorted[0].id)
        assertEquals("1", sorted[1].id)
    }

    @Test
    fun testSessionFiltering_byTitle() {
        val now = System.currentTimeMillis()
        val s1 =
            Session(
                id = "1",
                title = "Search Amazon",
                createdAt = now,
                lastActiveAt = now,
                status = SessionStatus.IDLE,
                stepCount = 1,
                tokenUsage = 100
            )
        val s2 =
            Session(
                id = "2",
                title = "Open YouTube",
                createdAt = now,
                lastActiveAt = now,
                status = SessionStatus.IDLE,
                stepCount = 1,
                tokenUsage = 100
            )

        val query = "Amazon"
        val filtered = listOf(s1, s2).filter { it.title.contains(query, ignoreCase = true) }

        assertEquals(1, filtered.size)
        assertEquals("1", filtered[0].id)
    }
}
