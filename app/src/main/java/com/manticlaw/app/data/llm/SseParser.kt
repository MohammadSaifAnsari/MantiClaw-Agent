package com.manticlaw.app.data.llm

import android.util.Log
import okio.BufferedSource
import java.io.IOException

/**
 * Robust Server-Sent Events (SSE) parser capable of handling multi-line data blocks,
 * trailing carriage returns, `data: ` stripping, and diagnostic error capturing.
 */
object SseParser {
    private const val TAG = "SseParser"

    sealed class Event {
        data class Data(val payload: String) : Event()
        object Done : Event()
        data class Malformed(val rawPayload: String, val cause: Throwable) : Event()
    }

    /**
     * Reads lines from a [BufferedSource] and calls [onEvent] for every complete SSE data block.
     * Buffers multi-line JSON data blocks until a blank line or new SSE frame delimiter is encountered.
     */
    fun parseStream(
        source: BufferedSource,
        isClosed: () -> Boolean,
        onEvent: (Event) -> Unit
    ) {
        val dataBuffer = StringBuilder()

        try {
            while (!source.exhausted() && !isClosed()) {
                val line = source.readUtf8Line() ?: break
                val trimmed = line.trimEnd('\r')

                if (trimmed.isEmpty()) {
                    // Blank line demarcates the end of an SSE message block
                    if (dataBuffer.isNotEmpty()) {
                        val payload = sanitizePayload(dataBuffer.toString().trim())
                        dataBuffer.clear()
                        if (payload == "[DONE]") {
                            onEvent(Event.Done)
                        } else {
                            onEvent(Event.Data(payload))
                        }
                    }
                    continue
                }

                if (trimmed.startsWith("data:")) {
                    val content = if (trimmed.startsWith(
                            "data: "
                        )
                    ) {
                        trimmed.substring(6)
                    } else {
                        trimmed.removePrefix("data:")
                    }
                    if (content == "[DONE]") {
                        if (dataBuffer.isNotEmpty()) {
                            val payload = sanitizePayload(dataBuffer.toString().trim())
                            onEvent(Event.Data(payload))
                            dataBuffer.clear()
                        }
                        onEvent(Event.Done)
                    } else {
                        if (dataBuffer.isNotEmpty()) {
                            dataBuffer.append("\n")
                        }
                        dataBuffer.append(content)
                    }
                } else if (trimmed.startsWith(":") || trimmed.startsWith("event:") || trimmed.startsWith("id:") || trimmed.startsWith("retry:")) {
                    // SSE comment or non-data header line, ignore
                    continue
                } else if (dataBuffer.isNotEmpty()) {
                    // Continuation line of multi-line JSON without data: prefix
                    dataBuffer.append("\n").append(trimmed)
                }
            }

            // Flush remaining buffer if stream ended without trailing newline
            if (dataBuffer.isNotEmpty() && !isClosed()) {
                val payload = sanitizePayload(dataBuffer.toString().trim())
                if (payload == "[DONE]") {
                    onEvent(Event.Done)
                } else {
                    onEvent(Event.Data(payload))
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "IO error while parsing SSE stream", e)
            throw e
        }
    }

    private fun sanitizePayload(raw: String): String {
        if (raw == "[DONE]" || (!raw.startsWith("{") && !raw.startsWith("["))) return raw
        val sb = StringBuilder(raw.length)
        var inString = false
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '"') {
                var backslashCount = 0
                var j = i - 1
                while (j >= 0 && raw[j] == '\\') {
                    backslashCount++
                    j--
                }
                val isEscaped = backslashCount % 2 != 0
                if (!isEscaped) {
                    inString = !inString
                }
                sb.append(c)
            } else if (inString && c == '\n') {
                sb.append("\\n")
            } else if (inString && c == '\r') {
                sb.append("\\r")
            } else {
                sb.append(c)
            }
            i++
        }
        return sb.toString()
    }
}
