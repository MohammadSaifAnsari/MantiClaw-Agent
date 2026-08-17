package com.manticlaw.app.agent

import com.manticlaw.app.agent.learning.EpisodeRecorder
import com.manticlaw.app.guardrail.AppGuardrail
import com.manticlaw.app.logging.PiiMasker
import com.manticlaw.app.memory.MultiTierMemory
import org.junit.Assert.*
import org.junit.Test

/**
 * Regression tests for codebase bug fixes:
 *
 * 1. AppGuardrail keyword matching (avoids false-positive blocks on video player & career apps)
 * 2. EpisodeRecorder fingerprinting (strips dynamic status bar clock and battery %)
 * 3. MultiTierMemory PII masking in addTask
 */
class FullCodebaseBugFixesTest {

    @Test
    fun testAppGuardrailDoesNotBlockPlayerOrCareerApps() {
        assertFalse("mx player must not be blocked", AppGuardrail.isBlocked("com.mxtech.videoplayer.ad"))
        assertFalse("career apps must not be blocked", AppGuardrail.isBlocked("com.example.career"))
        assertTrue("gpay wallet must be blocked", AppGuardrail.isBlocked("com.google.android.apps.walletnfcrel"))
        assertTrue("chase bank must be blocked", AppGuardrail.isBlocked("com.chase.sig.android"))
    }

    @Test
    fun testEpisodeRecorderFingerprintStripsDynamicClock() {
        val piiMasker = PiiMasker()
        val recorder = EpisodeRecorder(piiMasker)

        val obs1 = "Screen Root - 10:35 AM - Battery 85% - Welcome to app"
        val obs2 = "Screen Root - 02:40 PM - Battery 12% - Welcome to app"

        val fp1 = recorder.fingerprint(obs1)
        val fp2 = recorder.fingerprint(obs2)

        assertEquals("Fingerprints must match across different times of day", fp1, fp2)
    }

    @Test
    fun testMultiTierMemoryAddTaskAppliesPiiMasking() = kotlinx.coroutines.runBlocking {
        val piiMasker = PiiMasker()
        val memory = MultiTierMemory(piiMasker)

        memory.addTask("task-1", "My secret key is sk-12345678901234567890")
        val retrieved = memory.retrieveTask("task-1")

        assertEquals(1, retrieved.size)
        assertFalse("Task memory content must be PII-masked", retrieved[0].content.contains("sk-12345678901234567890"))
    }
}
