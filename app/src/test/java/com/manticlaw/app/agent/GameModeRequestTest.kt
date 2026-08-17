package com.manticlaw.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests for [parseGameRequest] — the zero-LLM "play X" game-mode trigger.
 *
 * Only prompts that are EXACTLY a single-intent game-play request qualify;
 * multi-intent prompts, media playback ("play music"), and everything else
 * must fall through to the full agent loop.
 */
class GameModeRequestTest {

    @Test
    fun `accepts plain play request`() {
        assertEquals("2048", parseGameRequest("play 2048"))
        assertEquals("flappy bird", parseGameRequest("play flappy bird"))
        assertEquals("piano tiles", parseGameRequest("play piano tiles"))
    }

    @Test
    fun `accepts case insensitive forms`() {
        assertEquals("2048", parseGameRequest("PLAY 2048"))
        assertEquals("Temple Run", parseGameRequest("Play Temple Run"))
    }

    @Test
    fun `accepts politeness and lets prefixes`() {
        assertEquals("2048", parseGameRequest("please play 2048"))
        assertEquals("snake", parseGameRequest("can you play snake?"))
        assertEquals("chess", parseGameRequest("could you play chess"))
        assertEquals("2048", parseGameRequest("hey, play 2048"))
        assertEquals("flappy bird", parseGameRequest("let's play flappy bird"))
        assertEquals("2048", parseGameRequest("lets play 2048!"))
    }

    @Test
    fun `accepts article and trailing game suffix`() {
        assertEquals("2048", parseGameRequest("play the 2048"))
        assertEquals("2048", parseGameRequest("play 2048 game"))
        assertEquals("piano tiles", parseGameRequest("please play piano tiles game"))
    }

    @Test
    fun `rejects multi intent prompts`() {
        assertNull(parseGameRequest("play 2048 and take a screenshot"))
        assertNull(parseGameRequest("play flappy bird then open chrome"))
        assertNull(parseGameRequest("play 2048, then tell me the score"))
        assertNull(parseGameRequest("play 2048 to win"))
    }

    @Test
    fun `rejects media playback`() {
        assertNull(parseGameRequest("play music"))
        assertNull(parseGameRequest("play a song"))
        assertNull(parseGameRequest("play some music"))
        assertNull(parseGameRequest("play a video"))
        assertNull(parseGameRequest("play the podcast"))
        assertNull(parseGameRequest("play my playlist"))
        assertNull(parseGameRequest("play on spotify"))
        assertNull(parseGameRequest("play on youtube"))
    }

    @Test
    fun `rejects vague game phrases`() {
        assertNull(parseGameRequest("play a game"))
        assertNull(parseGameRequest("play the game"))
        assertNull(parseGameRequest("play games"))
        assertNull(parseGameRequest("play with me"))
    }

    @Test
    fun `rejects non play prompts`() {
        assertNull(parseGameRequest("what is 2048?"))
        assertNull(parseGameRequest("open 2048"))
        assertNull(parseGameRequest("explain chess rules"))
        assertNull(parseGameRequest(""))
        assertNull(parseGameRequest("play"))
    }

    @Test
    fun `rejects very long prompts and app names`() {
        assertNull(parseGameRequest("play " + "a".repeat(200)))
        assertNull(parseGameRequest("play " + "b".repeat(50)))
    }
}
