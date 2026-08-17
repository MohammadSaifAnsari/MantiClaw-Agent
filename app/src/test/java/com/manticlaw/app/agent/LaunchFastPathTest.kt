package com.manticlaw.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests for [parseLaunchRequest] — the zero-LLM "open X" fast path gate.
 *
 * Only prompts that are EXACTLY a single-intent app-open request qualify;
 * multi-intent, questions, and everything else must fall through to the
 * full agent loop.
 */
class LaunchFastPathTest {

    @Test
    fun `accepts plain open request`() {
        assertEquals("camera", parseLaunchRequest("open camera"))
    }

    @Test
    fun `accepts case insensitive forms`() {
        assertEquals("YouTube", parseLaunchRequest("Open YouTube"))
        assertEquals("REDDIT", parseLaunchRequest("LAUNCH REDDIT"))
    }

    @Test
    fun `accepts politeness prefixes`() {
        assertEquals("settings", parseLaunchRequest("please open settings"))
        assertEquals("instagram", parseLaunchRequest("can you open instagram?"))
        assertEquals("spotify", parseLaunchRequest("could you start spotify"))
        assertEquals("maps", parseLaunchRequest("hey, please open maps"))
    }

    @Test
    fun `accepts go to and article`() {
        assertEquals("reddit", parseLaunchRequest("go to reddit"))
        assertEquals("browser", parseLaunchRequest("launch the browser"))
        assertEquals("camera", parseLaunchRequest("open the camera."))
        assertEquals("settings", parseLaunchRequest("please open the settings app"))
    }

    @Test
    fun `accepts multi word app names`() {
        assertEquals("google maps", parseLaunchRequest("open google maps"))
        assertEquals("youtube music", parseLaunchRequest("open youtube music"))
    }

    @Test
    fun `rejects multi intent prompts`() {
        assertNull(parseLaunchRequest("open camera and take a photo"))
        assertNull(parseLaunchRequest("open youtube then play lofi"))
        assertNull(parseLaunchRequest("open reddit, scroll"))
        assertNull(parseLaunchRequest("open the camera and start recording"))
    }

    @Test
    fun `rejects non launch prompts`() {
        assertNull(parseLaunchRequest("what's the weather?"))
        assertNull(parseLaunchRequest("explain quantum physics"))
        assertNull(parseLaunchRequest("search for news on youtube"))
        assertNull(parseLaunchRequest(""))
        assertNull(parseLaunchRequest("open"))
        assertNull(parseLaunchRequest("go to"))
    }

    @Test
    fun `rejects very long prompts`() {
        assertNull(parseLaunchRequest("open " + "a".repeat(200)))
    }
}
