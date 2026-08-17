package com.manticlaw.app.guardrail

import android.content.Context
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Persistent audit logger for blocked security events in Manticlaw.
 *
 * Records attempts to open protected Finance/Health apps, URIs, notifications,
 * or active screens into `filesDir/security_audit.json`.
 */
object SecurityAuditLogger {

    private const val TAG = "SecurityAuditLogger"
    private const val AUDIT_FILE_NAME = "security_audit.json"
    private const val MAX_ENTRIES = 100

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    @Serializable
    data class AuditEvent(
        val id: String = UUID.randomUUID().toString(),
        val timestamp: Long = System.currentTimeMillis(),
        val target: String,
        val actionType: String,
        val reason: String,
        val prevHash: String = "0".repeat(64),
        val hash: String = "",
    )

    private val eventQueue = ConcurrentLinkedQueue<AuditEvent>()
    private var isInitialized = false

    private fun computeSha256(text: String): String {
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun init(context: Context) {
        if (isInitialized) return
        synchronized(this) {
            if (isInitialized) return
            try {
                val file = File(context.filesDir, AUDIT_FILE_NAME)
                if (file.exists()) {
                    val text = file.readText()
                    if (text.isNotBlank()) {
                        val loaded: List<AuditEvent> = json.decodeFromString(text)
                        eventQueue.addAll(loaded.takeLast(MAX_ENTRIES))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load security audit log: ${e.message}")
            }
            isInitialized = true
        }
    }

    @Synchronized
    fun log(context: Context, target: String, actionType: String, reason: String) {
        init(context)
        val id = UUID.randomUUID().toString()
        val timestamp = System.currentTimeMillis()
        val prevHash = eventQueue.lastOrNull()?.hash ?: "0".repeat(64)
        val payload = "$id:$timestamp:$target:$actionType:$reason:$prevHash"
        val hash = computeSha256(payload)

        val event = AuditEvent(
            id = id,
            timestamp = timestamp,
            target = target,
            actionType = actionType,
            reason = reason,
            prevHash = prevHash,
            hash = hash,
        )
        eventQueue.add(event)
        while (eventQueue.size > MAX_ENTRIES) {
            eventQueue.poll()
        }
        persist(context)
    }

    fun getEvents(context: Context): List<AuditEvent> {
        init(context)
        return eventQueue.toList().sortedByDescending { it.timestamp }
    }

    fun clear(context: Context) {
        eventQueue.clear()
        persist(context)
    }

    private val lock = Any()

    private fun persist(context: Context) {
        synchronized(lock) {
            try {
                val file = File(context.filesDir, AUDIT_FILE_NAME)
                val tmp = File(context.filesDir, "$AUDIT_FILE_NAME.${java.util.UUID.randomUUID()}.tmp")
                tmp.setReadable(true, true)
                tmp.setWritable(true, true)
                val list = eventQueue.toList()
                val text = json.encodeToString(list)
                tmp.writeText(text)
                if (tmp.renameTo(file)) {
                    file.setReadable(true, true)
                    file.setWritable(true, true)
                } else {
                    tmp.copyTo(file, overwrite = true)
                    file.setReadable(true, true)
                    file.setWritable(true, true)
                    tmp.delete()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist security audit log: ${e.message}")
            }
        }
    }
}
