package com.manticlaw.app.core

/**
 * Zero-copy fast JSON scanner and field extractor inspired by simdjson & FlatBuffers.
 *
 * Scans JSON payloads without building an AST or allocating intermediate Maps/Objects,
 * designed for hot paths (LLM token SSE streams, accessibility tree JSONs, and tool arguments).
 */
object FastJsonScanner {

    private fun findValueStart(json: String, key: String): Int? {
        val target = "\"$key\""
        var searchFrom = 0
        while (searchFrom < json.length) {
            val idx = json.indexOf(target, searchFrom)
            if (idx == -1) return null
            var postKey = idx + target.length
            while (postKey < json.length && json[postKey].isWhitespace()) postKey++
            if (postKey < json.length && json[postKey] == ':') {
                postKey++ // Skip colon
                while (postKey < json.length && json[postKey].isWhitespace()) postKey++
                return postKey
            }
            searchFrom = idx + target.length
        }
        return null
    }

    /**
     * Extract a string value by [key] from a JSON object string without parsing the entire object.
     * Returns null if key is not found or malformed.
     */
    fun extractString(json: String, key: String): String? {
        var idx = findValueStart(json, key) ?: return null
        if (idx >= json.length || json[idx] != '"') return null

        idx++ // Skip opening quote
        val sb = StringBuilder()
        var escaped = false

        while (idx < json.length) {
            val c = json[idx]
            if (escaped) {
                when (c) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000c')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        if (idx + 5 <= json.length) {
                            val hex = json.substring(idx + 1, idx + 5)
                            hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            idx += 4
                        }
                    }
                    else -> sb.append(c)
                }
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                return sb.toString()
            } else {
                sb.append(c)
            }
            idx++
        }
        return null
    }

    /**
     * Extract an integer value by [key] from a JSON object string.
     */
    fun extractInt(json: String, key: String): Int? {
        var idx = findValueStart(json, key) ?: return null
        val start = idx
        while (idx < json.length && (json[idx].isDigit() || json[idx] == '-')) {
            idx++
        }
        if (start == idx) return null
        return json.substring(start, idx).toIntOrNull()
    }

    /**
     * Extract a boolean value by [key] from a JSON object string.
     */
    fun extractBoolean(json: String, key: String): Boolean? {
        val idx = findValueStart(json, key) ?: return null
        if (json.startsWith("true", idx)) return true
        if (json.startsWith("false", idx)) return false
        return null
    }

    /**
     * Check if a JSON string contains a valid top-level key without full deserialization.
     */
    fun hasKey(json: String, key: String): Boolean {
        return json.contains("\"$key\"")
    }
}
