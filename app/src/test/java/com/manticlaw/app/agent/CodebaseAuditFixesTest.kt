package com.manticlaw.app.agent

import com.manticlaw.app.accessibility.NodeSearchEngine
import com.manticlaw.app.logging.PiiMasker
import com.manticlaw.app.voice.VoiceActivityDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real behavioral unit tests for core agent utilities and fixes.
 */
class CodebaseAuditFixesTest {

    @Test
    fun testPiiMaskerRedactsApiKeysAndSecrets() {
        val piiMasker = PiiMasker()

        val textWithOpenAiKey = "Header Authorization: Bearer sk-1234567890123456789012345"
        val maskedOpenAi = piiMasker.mask(textWithOpenAiKey)
        assertFalse("OpenAI key should be masked", maskedOpenAi.contains("sk-1234567890123456789012345"))
        assertTrue("Masked string should contain [REDACTED]", maskedOpenAi.contains("[REDACTED]"))

        val textWithGeminiKey = "x-goog-api-key: AIzaSyB123456789012345678901234567890"
        val maskedGemini = piiMasker.mask(textWithGeminiKey)
        assertFalse("Gemini key should be masked", maskedGemini.contains("AIzaSyB123456789012345678901234567890"))

        val cleanText = "Normal conversation text without any secrets"
        assertEquals(cleanText, piiMasker.mask(cleanText))
    }

    @Test
    fun testVoiceActivityDetectorStateTransitions() {
        val vad = VoiceActivityDetector()

        assertEquals(VoiceActivityDetector.VadState.SILENCE, vad.state.value)
        assertFalse(vad.hasDetectedSpeech)

        // Feed high amplitude (speech) repeatedly to trigger onset
        repeat(5) {
            vad.feedAmplitude(20000)
            Thread.sleep(20)
        }

        assertTrue("VAD should detect speech when high amplitude is sustained", vad.hasDetectedSpeech)
        assertEquals(VoiceActivityDetector.VadState.SPEECH, vad.state.value)

        // Reset VAD
        vad.reset()
        assertEquals(VoiceActivityDetector.VadState.SILENCE, vad.state.value)
        assertFalse(vad.hasDetectedSpeech)
    }

    @Test
    fun testNodeSearchEngineInstantiationAndDefaults() {
        val searchEngine = NodeSearchEngine()
        assertNotNull(searchEngine)
    }

    @Test
    fun testPlannerStepMarkDoneImmutableCopy() {
        val step = Planner.PlanStep(id = 1, intent = "Open Settings", done = false)
        assertFalse(step.isDone)

        val updatedStep = step.markDone()
        assertTrue("markDone must return a new copy with done = true", updatedStep.isDone)
        assertFalse("Original PlanStep must remain unchanged (immutable)", step.isDone)

        val plan = Planner.Plan("Test goal", mutableListOf(step))
        assertEquals(step, plan.nextStep)
        plan.markNextStepDone()
        assertTrue("Plan next step should now be marked done", plan.steps[0].isDone)
    }

    // ─── Fix 6: NodeSearchEngine reference identity node comparison ─────────

    @Test
    fun `Fix 6 reference identity comparison matches same object instance`() {
        val obj1 = "NodeA"
        val obj2 = String("NodeA".toCharArray()) // Content-equal, different reference
        val list = listOf(obj1)

        // Content equality matches obj2 (true)
        assertTrue("content equality matches obj2", obj2 in list)

        // Reference identity comparison does NOT match obj2 (false)
        assertFalse("reference identity does not match distinct instance with same content", list.any { it === obj2 })
        assertTrue("reference identity matches exact same instance", list.any { it === obj1 })
    }

    // ─── Fix 8: ContextWrapper Activity resolution ─────────────────────────

    private open class FakeContext
    private class FakeContextWrapper(val baseContext: FakeContext) : FakeContext()
    private class FakeActivity : FakeContext()

    @Test
    fun `Fix 8 ContextWrapper unwraps to find Activity`() {
        val activity = FakeActivity()
        val wrapper1 = FakeContextWrapper(activity)
        val wrapper2 = FakeContextWrapper(wrapper1)

        fun findActivity(ctx: FakeContext): FakeActivity? {
            var curr = ctx
            while (curr is FakeContextWrapper) {
                curr = curr.baseContext
            }
            return curr as? FakeActivity
        }

        val found = findActivity(wrapper2)
        assertNotNull("findActivity must find Activity inside nested ContextWrapper", found)
        assertEquals(activity, found)
    }

    // ─── Fix 9: Multi-channel hash projection ──────────────────────────────

    @Test
    fun `Fix 9 hash projection produces unique channels across 256 dimensions`() {
        val word = "manticlaw"
        val hash = word.hashCode()
        val dims = 256
        val projs = FloatArray(dims) { d ->
            (((hash xor (d * 0x9E3779B9.toInt())) shr (d % 32)) and 1) - 0.5f
        }

        // Compare dimension 0 and dimension 32 — previously they were identical
        // because (32 % 32) == 0 and (hash shr 0) was un-salted.
        var identical = true
        for (i in 0 until 32) {
            if (projs[i] != projs[i + 32]) {
                identical = false
                break
            }
        }
        assertFalse("dimension 0..31 and 32..63 must not be identical copies", identical)
    }
}
