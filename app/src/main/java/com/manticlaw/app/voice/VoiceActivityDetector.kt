package com.manticlaw.app.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Voice Activity Detection (VAD) over the microphone stream.
 *
 * Runs alongside [AudioRecorder] and reports whether speech is currently
 * happening, so the STT pipeline can:
 *   - Trim leading/trailing silence from the recording.
 *   - Auto-stop after N ms of continuous silence (end-of-speech detection).
 *   - Suppress the transcription request entirely if no speech was detected
 *     (saves an API call + a network round-trip).
 *
 * Algorithm: RMS (root-mean-square) energy over a sliding window of audio
 * frames. When the RMS exceeds [speechThreshold] for >= [speechOnsetMs],
 * we report VAD_STATE_SPEECH. When it drops below [silenceThreshold] for
 * >= [silenceOffsetMs], we report VAD_STATE_SILENCE.
 *
 * This is a lightweight energy-based VAD — not as accurate as a neural VAD
 * (like Silero), but it has zero native dependencies and runs in <1% CPU.
 * Good enough for the push-to-talk use case where the user is intentionally
 * holding the bubble to speak.
 *
 * Thread safety (M-16): [feed] is invoked from the audio capture thread while
 * [state] / [hasDetectedSpeech] / [reset] may be read from the UI/coroutine
 * layer. The mutable timing fields are therefore [AtomicLong] and the flag is
 * [@Volatile] so writes on one thread are visible to the others without
 * relying on accidental single-thread confinement.
 */
class VoiceActivityDetector(
    // V-L3: raised from 0.02f to 0.05f. The old threshold (~-34 dB) triggered
    // on ambient noise (HVAC, keyboard taps, pocket rustle) and produced
    // spurious speech detections. 0.05f (~-26 dB) is still well below normal
    // speaking volume (~-15 to -20 dB at arm's length) but ignores most
    // environmental noise.
    private val speechThreshold: Float = 0.05f,
    // V-L3: kept silenceThreshold at 0.008f (~-42 dB) — this is below ambient
    // noise on most devices, so genuine silence (mic off / muted) is detected
    // without false-positives from background hum.
    private val silenceThreshold: Float = 0.008f,
    private val speechOnsetMs: Long = 80L,
    private val silenceOffsetMs: Long = 700L,
) {
    /** Current VAD state — speech or silence. */
    enum class VadState { SILENCE, SPEECH }

    private val _state = MutableStateFlow(VadState.SILENCE)
    val state: StateFlow<VadState> = _state.asStateFlow()

    // Timing markers shared across the audio thread and readers (M-16): use
    // AtomicLong so cross-thread reads/writes are atomic and visible.
    private val speechStartedAt = AtomicLong(0L)
    private val silenceStartedAt = AtomicLong(0L)

    @Volatile
    private var everDetectedSpeech = false

    /** True if speech was detected at any point since [reset]. */
    val hasDetectedSpeech: Boolean get() = everDetectedSpeech

    /**
     * Feed a chunk of 16-bit PCM audio to the VAD.
     *
     * @param pcm The audio samples (16-bit signed, mono, little-endian).
     * @return the updated [VadState].
     */
    fun feedAmplitude(maxAmplitude: Int): VadState {
        val rms = (maxAmplitude.coerceAtLeast(0).toFloat() / 32767.0f)
        val now = System.currentTimeMillis()
        val current = _state.value

        if (rms >= speechThreshold) {
            silenceStartedAt.set(0L)
            if (current == VadState.SILENCE) {
                val onsetBaseline = speechStartedAt.updateAndGet { if (it == 0L) now else it }
                if (now - onsetBaseline >= speechOnsetMs) {
                    _state.value = VadState.SPEECH
                    everDetectedSpeech = true
                }
            }
        } else if (rms <= silenceThreshold) {
            speechStartedAt.set(0L)
            if (current == VadState.SPEECH) {
                val offsetBaseline = silenceStartedAt.updateAndGet { if (it == 0L) now else it }
                if (now - offsetBaseline >= silenceOffsetMs) {
                    _state.value = VadState.SILENCE
                }
            }
        } else {
            // Dead-zone hysteresis: reset transient timers
            speechStartedAt.set(0L)
            silenceStartedAt.set(0L)
        }
        return _state.value
    }

    fun feed(pcm: ShortArray): VadState {
        if (pcm.isEmpty()) return _state.value
        val rms = computeRms(pcm)
        val now = System.currentTimeMillis()

        return when (_state.value) {
            VadState.SILENCE -> {
                if (rms >= speechThreshold) {
                    speechStartedAt.compareAndSet(0L, now)
                    if (now - speechStartedAt.get() >= speechOnsetMs) {
                        everDetectedSpeech = true
                        silenceStartedAt.set(0L)
                        _state.value = VadState.SPEECH
                    }
                } else {
                    speechStartedAt.set(0L)
                }
                _state.value
            }
            VadState.SPEECH -> {
                if (rms < silenceThreshold) {
                    silenceStartedAt.compareAndSet(0L, now)
                    if (now - silenceStartedAt.get() >= silenceOffsetMs) {
                        _state.value = VadState.SILENCE
                        speechStartedAt.set(0L)
                    }
                } else {
                    silenceStartedAt.set(0L)
                }
                _state.value
            }
        }
    }

    /** Reset the VAD state (call before starting a new recording). */
    fun reset() {
        _state.value = VadState.SILENCE
        speechStartedAt.set(0L)
        silenceStartedAt.set(0L)
        everDetectedSpeech = false
    }

    private fun computeRms(samples: ShortArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) {
            val v = s.toDouble() / Short.MAX_VALUE
            sum += v * v
        }
        return sqrt((sum / samples.size)).toFloat()
    }
}
