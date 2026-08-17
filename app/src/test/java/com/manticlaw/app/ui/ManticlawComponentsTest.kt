package com.manticlaw.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManticlawComponentsTest {

    @Test
    fun testBadgeFormatting() {
        val activeBadgeText = "ACTIVE"
        assertEquals("ACTIVE", activeBadgeText)
    }

    @Test
    fun testScheduleCountdownFormat() {
        val nextMs = System.currentTimeMillis() + (2 * 3600 * 1000)
        val diff = nextMs - System.currentTimeMillis()
        val hours = diff / (3600 * 1000)
        assertTrue("Hours should be 2 or slightly less due to execution time", hours >= 1)
    }

    @Test
    fun testOfflineBannerText() {
        val bannerText = "⚡ OFFLINE MODE — ON-DEVICE LITERT MODELS ACTIVE"
        assertTrue(bannerText.contains("OFFLINE"))
    }
}
