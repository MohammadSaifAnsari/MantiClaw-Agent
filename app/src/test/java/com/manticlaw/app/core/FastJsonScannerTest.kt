package com.manticlaw.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [FastJsonScanner] — zero-copy JSON scanner.
 */
class FastJsonScannerTest {

    @Test
    fun `extractString extracts unescaped and escaped strings`() {
        val json = """{"name": "tap_element", "query": "Submit \"Form\"", "step": 3}"""
        assertEquals("tap_element", FastJsonScanner.extractString(json, "name"))
        assertEquals("Submit \"Form\"", FastJsonScanner.extractString(json, "query"))
    }

    @Test
    fun `extractInt extracts integers correctly`() {
        val json = """{"step": 12, "tokens": 450, "delta": -5}"""
        assertEquals(12, FastJsonScanner.extractInt(json, "step"))
        assertEquals(450, FastJsonScanner.extractInt(json, "tokens"))
        assertEquals(-5, FastJsonScanner.extractInt(json, "delta"))
    }

    @Test
    fun `extractBoolean extracts booleans correctly`() {
        val json = """{"success": true, "failed": false}"""
        assertEquals(true, FastJsonScanner.extractBoolean(json, "success"))
        assertEquals(false, FastJsonScanner.extractBoolean(json, "failed"))
    }

    @Test
    fun `hasKey checks key existence`() {
        val json = """{"role": "assistant", "thought": "Analyzing screen"}"""
        assertTrue(FastJsonScanner.hasKey(json, "thought"))
        assertTrue(!FastJsonScanner.hasKey(json, "error"))
    }
}
