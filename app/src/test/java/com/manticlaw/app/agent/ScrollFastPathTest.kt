package com.manticlaw.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests for [parseScrollRequest] — the zero-LLM timed-scroll fast path gate.
 *
 * Only prompts that are EXACTLY a single timed-scroll request qualify;
 * multi-target ("instagram and x"), multi-intent, and duration-less prompts
 * must fall through to the normal agent loop.
 */
class ScrollFastPathTest {

    @Test
    fun `accepts seconds with app`() {
        val r = parseScrollRequest("scroll through instagram for 60 seconds")!!
        assertEquals("instagram", r.appName)
        assertEquals(60, r.durationSeconds)
        assertEquals("down", r.direction)
    }

    @Test
    fun `accepts insta alias and sec shorthand`() {
        val r = parseScrollRequest("scroll insta for 30 sec")!!
        assertEquals("instagram", r.appName)
        assertEquals(30, r.durationSeconds)
    }

    @Test
    fun `accepts minutes and x`() {
        val r = parseScrollRequest("keep scrolling x for 2 minutes")!!
        assertEquals("x", r.appName)
        assertEquals(120, r.durationSeconds)
    }

    @Test
    fun `accepts scroll up direction`() {
        val r = parseScrollRequest("scroll up on reddit for 20 seconds")!!
        assertEquals("reddit", r.appName)
        assertEquals("up", r.direction)
    }

    @Test
    fun `accepts no app name scroll current screen`() {
        val r = parseScrollRequest("scroll for 15 seconds")!!
        assertNull(r.appName)
        assertEquals(15, r.durationSeconds)
    }

    @Test
    fun `accepts politeness and feed phrasing`() {
        val r = parseScrollRequest("please scroll through my feed for 60 sec")!!
        assertEquals("down", r.direction)
        val r2 = parseScrollRequest("can you scroll down the feed on tiktok for 30 seconds?")!!
        assertEquals("tiktok", r2.appName)
    }

    @Test
    fun `rejects multi target prompts`() {
        assertNull(parseScrollRequest("scroll through instagram and x for 60 sec"))
        assertNull(parseScrollRequest("scroll instagram then x for 60 sec"))
        assertNull(parseScrollRequest("scroll instagram, x for 60 sec"))
    }

    @Test
    fun `rejects multi intent and non scroll prompts`() {
        assertNull(parseScrollRequest("scroll instagram for 60 sec and take a screenshot"))
        assertNull(parseScrollRequest("what is the weather?"))
        assertNull(parseScrollRequest("open instagram"))
        assertNull(parseScrollRequest(""))
        assertNull(parseScrollRequest("scroll"))
        assertNull(parseScrollRequest("scroll instagram"))
    }

    @Test
    fun `rejects too long duration`() {
        assertNull(parseScrollRequest("scroll instagram for 999 seconds"))
        assertNull(parseScrollRequest("scroll instagram for 10 minutes"))
    }

    @Test
    fun `rejects very long prompts`() {
        assertNull(parseScrollRequest("scroll instagram for " + "1".repeat(120) + " seconds"))
    }
}
