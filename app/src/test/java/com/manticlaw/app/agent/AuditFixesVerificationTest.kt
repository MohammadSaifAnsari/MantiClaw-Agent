package com.manticlaw.app.agent

import com.manticlaw.app.guardrail.AppGuardrail
import com.manticlaw.app.vision.VisionCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditFixesVerificationTest {

    @Test
    fun `VisionCache hash differs for middle PNG byte changes`() {
        val cache = VisionCache()
        val img1 = ByteArray(10000) { 1 }
        val img2 = ByteArray(10000) { 1 }
        // Change middle byte (index 5000, outside first/last 4KB)
        img2[5000] = 2

        cache.put(img1, "What is on screen?", "Answer 1")
        val hit1 = cache.get(img1, "What is on screen?")
        val hit2 = cache.get(img2, "What is on screen?")

        assertEquals("Answer 1", hit1)
        assertFalse("Different middle image bytes must not collide in VisionCache", "Answer 1" == hit2)
    }

    @Test
    fun `AppGuardrail does not block WhatsApp Business`() {
        assertFalse("com.whatsapp.w4b should not be blocked as finance app", AppGuardrail.isBlocked("com.whatsapp.w4b"))
    }

    @Test
    fun `AppGuardrail uses word boundaries for keyword matching`() {
        assertFalse("Investigation should not match invest keyword", AppGuardrail.isBlocked("Investigation"))
        assertTrue(
            "Investment should match invest keyword via word boundary",
            AppGuardrail.isBlocked("Investment Bank")
        )
    }
}
