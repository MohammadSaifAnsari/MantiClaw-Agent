package com.manticlaw.app.agent

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Full session trajectory recorder — MobileRun's TrajectoryWriter adapted for Android.
 *
 * Captures granular per-step telemetry:
 *  - Screenshot & UI accessibility tree state
 *  - LLM prompt & raw response
 *  - Structured tool call, arguments, execution duration, and result
 *  - Token counts and error traces
 *
 * Stored as JSON Lines (`.jsonl`) under `filesDir/trajectories/{sessionId}.jsonl`.
 * Used for:
 *  1. Live session inspection & debugging
 *  2. Offline replay and error diagnosis
 *  3. Fine-tuning dataset generation for on-device LiteRT models
 */
@Singleton
class TrajectoryWriter @Inject constructor(
    @ApplicationContext private val ctx: Context,
) {
    @Serializable
    data class TrajectoryStep(
        val sessionId: String,
        val stepIndex: Int,
        val timestampMs: Long = System.currentTimeMillis(),
        val phaseObserveMs: Long = 0L,
        val phaseThinkMs: Long = 0L,
        val phaseActMs: Long = 0L,
        val uiTreeSnippet: String? = null,
        val screenshotBase64: String? = null,
        val llmPromptSummary: String? = null,
        val llmResponse: String? = null,
        val toolName: String? = null,
        val toolArgs: String? = null,
        val toolResult: String? = null,
        val toolSuccess: Boolean? = null,
        val promptTokens: Long = 0L,
        val completionTokens: Long = 0L,
        val error: String? = null,
    )

    @Serializable
    data class TrajectoryMeta(
        val sessionId: String,
        val filePath: String,
        val stepCount: Int,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }

    private val writers = ConcurrentHashMap<String, BufferedWriter>()

    private fun trajectoriesDir(): File =
        File(ctx.filesDir, "trajectories").apply { if (!exists()) mkdirs() }

    fun open(sessionId: String) {
        runCatching {
            val file = File(trajectoriesDir(), "$sessionId.jsonl")
            writers[sessionId] = java.io.FileWriter(file, true).buffered()
        }.onFailure { e ->
            Log.w("TrajectoryWriter", "Failed to open trajectory file for $sessionId: ${e.message}")
        }
    }

    fun writeStep(step: TrajectoryStep) {
        val writer = writers[step.sessionId] ?: return
        runCatching {
            writer.write(json.encodeToString(step))
            writer.newLine()
            writer.flush()
        }.onFailure { e ->
            Log.w("TrajectoryWriter", "Failed to write trajectory step: ${e.message}")
        }
    }

    fun close(sessionId: String) {
        runCatching {
            writers.remove(sessionId)?.let {
                it.flush()
                it.close()
            }
        }
    }

    fun listTrajectories(): List<TrajectoryMeta> {
        val dir = trajectoriesDir()
        val files = dir.listFiles { f -> f.extension == "jsonl" } ?: return emptyList()
        return files.map { file ->
            val stepCount = runCatching {
                file.useLines { lines -> lines.count() }
            }.getOrDefault(0)
            TrajectoryMeta(
                sessionId = file.nameWithoutExtension,
                filePath = file.absolutePath,
                stepCount = stepCount,
                sizeBytes = file.length(),
                lastModifiedMs = file.lastModified(),
            )
        }.sortedByDescending { it.lastModifiedMs }
    }

    fun getTrajectoryFile(sessionId: String): File? {
        val file = File(trajectoriesDir(), "$sessionId.jsonl")
        return if (file.exists()) file else null
    }

    fun readSteps(sessionId: String): List<TrajectoryStep> {
        val file = getTrajectoryFile(sessionId) ?: return emptyList()
        return runCatching {
            file.useLines { lines ->
                lines.mapNotNull { line ->
                    if (line.isBlank()) {
                        null
                    } else {
                        runCatching {
                            json.decodeFromString<TrajectoryStep>(
                                line
                            )
                        }.getOrNull()
                    }
                }.toList()
            }
        }.getOrDefault(emptyList())
    }

    fun deleteTrajectory(sessionId: String): Boolean {
        close(sessionId)
        val file = File(trajectoriesDir(), "$sessionId.jsonl")
        return file.delete()
    }
}
