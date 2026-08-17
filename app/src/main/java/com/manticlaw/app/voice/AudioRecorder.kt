package com.manticlaw.app.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Records audio from the microphone to a temp file. Used by the push-to-talk
 * bubble (OverlayService) and the speech-vision spine.
 *
 * Output format: AAC LC in MP4 container — widely accepted by cloud STT APIs
 * (SiliconFlow SenseVoice, OpenAI Whisper, etc.).
 */
@Singleton
class AudioRecorder @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val ctx: Context,
) {

    val vad = VoiceActivityDetector()
    private var vadJob: kotlinx.coroutines.Job? = null
    private val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.Dispatchers.Default + kotlinx.coroutines.SupervisorJob()
    )

    @Volatile private var recorder: MediaRecorder? = null

    @Volatile private var outputFile: File? = null

    // V-H1: guard so a concurrent stop()/cancel()/auto-stop (from the
    // OnInfoListener max-duration callback) can't race a second stop() into
    // deleting a valid recording. compareAndSet(false, true) wins exactly once.
    private val _autoStopEvents = kotlinx.coroutines.flow.MutableSharedFlow<File>(extraBufferCapacity = 16)
    val autoStopEvents: kotlinx.coroutines.flow.SharedFlow<File> = _autoStopEvents
    private val stopping = AtomicBoolean(false)

    @Synchronized
    fun start(): File? {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "RECORD_AUDIO permission not granted")
            return null
        }
        if (recorder != null) {
            Log.w(TAG, "AudioRecorder start() called while active — stopping previous recording first")
            stop()
        }
        stopping.set(false)
        val out = File(ctx.cacheDir, "asr_${System.currentTimeMillis()}.m4a")
        val r = newRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(128_000)
            r.setAudioSamplingRate(16_000)
            r.setOutputFile(out.absolutePath)
            r.setMaxDuration(MAX_DURATION_MS)
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    Log.i(TAG, "Max duration (${MAX_DURATION_MS}ms) reached — auto-stopping")
                    val stoppedFile = runCatching { stop(r) }.getOrNull()
                    if (stoppedFile != null) {
                        _autoStopEvents.tryEmit(stoppedFile)
                    }
                }
            }
            r.prepare()
            r.start()
        } catch (e: Exception) {
            Log.w(TAG, "start() failed: ${e.message}")
            runCatching { r.release() }
            // Clean up the orphaned output file. prepare() may have already
            // created a (possibly partial) file on disk; without this cleanup
            // repeated failed starts leak files in cacheDir indefinitely.
            runCatching { if (out.exists()) out.delete() }
            return null
        }
        outputFile = out
        recorder = r
        vad.reset()
        vadJob?.cancel()
        vadJob = scope.launch {
            while (recorder === r) {
                val maxAmp = runCatching { r.maxAmplitude }.getOrDefault(0)
                val state = vad.feedAmplitude(maxAmp)
                if (vad.hasDetectedSpeech && state == VoiceActivityDetector.VadState.SILENCE) {
                    Log.i(TAG, "VAD detected speech end (silence) — auto-stopping recording")
                    val stoppedFile = runCatching { stop(r, isAutoStop = true) }.getOrNull()
                    if (stoppedFile != null) {
                        _autoStopEvents.tryEmit(stoppedFile)
                    }
                    break
                }
                kotlinx.coroutines.delay(100)
            }
        }
        return out
    }

    @Synchronized
    fun stop(targetRecorder: MediaRecorder? = null, isAutoStop: Boolean = false): File? {
        if (targetRecorder != null && recorder !== targetRecorder) {
            return null
        }
        vadJob?.cancel()
        vadJob = null
        if (!stopping.compareAndSet(false, true)) return null
        try {
            val r = recorder ?: return null
            val out = outputFile
            val stopOk = runCatching {
                r.stop()
                true
            }.getOrElse {
                Log.w(TAG, "stop() failed (short recording?): ${it.message}")
                runCatching { out?.let { f -> if (f.exists()) f.delete() } }
                false
            }
            runCatching { r.release() }
            recorder = null
            outputFile = null
            // If VAD auto-stopped due to no speech, drop the file; but on manual stop, preserve file
            if (isAutoStop && !vad.hasDetectedSpeech) {
                Log.i(TAG, "VAD detected no speech in recording — dropping file on auto-stop")
                runCatching { out?.let { if (it.exists()) it.delete() } }
                return null
            }
            return if (stopOk) out else null
        } finally {
            stopping.set(false)
        }
    }

    @Synchronized
    fun cancel() {
        vadJob?.cancel()
        vadJob = null
        val r = recorder ?: return
        runCatching { r.stop() }
        runCatching { r.release() }
        runCatching { outputFile?.let { if (it.exists()) it.delete() } }
        recorder = null
        outputFile = null
    }

    fun isRecording(): Boolean = recorder != null

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(ctx)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

    companion object {
        private const val TAG = "AudioRecorder"
        private const val MAX_DURATION_MS = 60_000
    }
}
