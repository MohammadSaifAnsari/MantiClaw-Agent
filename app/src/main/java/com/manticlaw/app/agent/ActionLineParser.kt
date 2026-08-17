package com.manticlaw.app.agent

import com.manticlaw.app.agent.tools.DeviceToolSchema
import com.manticlaw.app.data.model.LlmToolCall
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * TEXT-ACTION FALLBACK PARSER.
 *
 * The agent loop's primary action path is structured function calling
 * (OpenAI-style `tool_calls`). Models that cannot call tools — on-device
 * LiteRT models, the offline fallback model, or chat-only providers — emit
 * plain text instead, and the loop treated that text as a conversational
 * reply, so device tasks like "open this site in chrome and do this things"
 * never executed.
 *
 * This parser restores agentic capability for those models by extracting
 * the legacy free-text `ACTION: <line>` format (the canonical rendering of
 * [DeviceToolSchema.toActionLine]) from the model's output and converting
 * each line into a structured [LlmToolCall] that flows through the SAME
 * tool-execution machinery as native function calls (dry-run, PII masking,
 * verification, recentActions, learning).
 *
 * It also supports detecting malformed action markup (broken JSON, partial XML,
 * malformed function call syntax) so the agent loop can inject focused
 * format corrections rather than failing silently.
 */
object ActionLineParser {

    private val json = Json { ignoreUnknownKeys = true }

    private val ACTION_LINE = Regex("(?mi)^\\s*ACTION:\\s*(.+?)\\s*$")
    private val FUNC_CALL = Regex("^(\\w+)\\s*\\((.*)\\)\\s*$")
    private val FLOAT = Regex("^-?\\d+(\\.\\d+)?$")

    // Heuristics for detecting attempted tool-calling markup
    private val JSON_TOOL_REGEX = Regex(
        """(?i)\{\s*"tool"\s*:\s*"([^"]+)"\s*,\s*"params"\s*:\s*(\{.*?\})\s*\}""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val FUNCTION_CALL_TAG = Regex(
        """(?i)<function_calls>|<invoke\s+name=["']?(\w+)["']?""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val CODE_BLOCK_ACTION = Regex(
        """```(?:json)?\s*(\{[^`]*"action"[^`]*\})\s*```""",
        RegexOption.DOT_MATCHES_ALL
    )

    sealed class ParseResult {
        data class Success(val calls: List<LlmToolCall>) : ParseResult()
        data class Malformed(val rawText: String, val reason: String) : ParseResult()
        object NoToolCall : ParseResult()
    }

    /** Extract all `ACTION: ...` lines from a model completion. */
    fun actionLines(raw: String): List<String> =
        ACTION_LINE.findAll(raw).map { it.groupValues[1].trim() }.toList()

    /**
     * Parse all `ACTION:` lines into structured [LlmToolCall]s.
     * Malformed/unknown lines are skipped (fail-closed).
     */
    fun parse(raw: String): List<LlmToolCall> {
        val result = parseDetailed(raw)
        return when (result) {
            is ParseResult.Success -> result.calls
            else -> emptyList()
        }
    }

    /**
     * Detailed parse of a completion that detects both successful action lines/blocks
     * and malformed tool attempts for focused recovery.
     */
    fun parseDetailed(raw: String): ParseResult {
        if (raw.isBlank()) return ParseResult.NoToolCall

        val lines = actionLines(raw)
        if (lines.isNotEmpty()) {
            val calls = lines.mapNotNull { parseLine(it) }
            return if (calls.isNotEmpty()) {
                ParseResult.Success(calls)
            } else {
                ParseResult.Malformed(
                    rawText = lines.first(),
                    reason = "ACTION line '${lines.first()}' did not match any recognized action syntax (e.g. tap(x,y), type(\"text\"), launch(\"app\"))."
                )
            }
        }

        // Check for raw JSON tool blocks: {"tool": "...", "params": {...}}
        val jsonToolMatch = JSON_TOOL_REGEX.find(raw)
        if (jsonToolMatch != null) {
            val toolName = jsonToolMatch.groupValues[1]
            val params = jsonToolMatch.groupValues[2]
            return runCatching {
                val call = LlmToolCall(
                    id = "action-${java.util.UUID.randomUUID()}",
                    name = toolName,
                    arguments = params
                )
                ParseResult.Success(listOf(call))
            }.getOrElse { e ->
                ParseResult.Malformed(jsonToolMatch.value, "Malformed JSON params: ${e.message}")
            }
        }

        // Check for code-block JSON device actions: ```json {"action": "tap", "x": 100, "y": 200} ```
        val codeBlockMatch = CODE_BLOCK_ACTION.find(raw)
        if (codeBlockMatch != null) {
            val jsonContent = codeBlockMatch.groupValues[1]
            return runCatching {
                json.parseToJsonElement(jsonContent)
                val call = LlmToolCall(
                    id = "action-${java.util.UUID.randomUUID()}",
                    name = DeviceToolSchema.TOOL_NAME,
                    arguments = jsonContent
                )
                ParseResult.Success(listOf(call))
            }.getOrElse { e ->
                ParseResult.Malformed(codeBlockMatch.value, "Malformed JSON in code block: ${e.message}")
            }
        }

        // Check for malformed XML function calling tags (<function_calls> / <invoke>)
        if (FUNCTION_CALL_TAG.containsMatchIn(raw)) {
            return ParseResult.Malformed(
                rawText = raw.take(200),
                reason = "Detected XML function-call tags (<function_calls>/<invoke>) which are not supported. Use standard JSON tool_calls or ACTION: <line> format."
            )
        }

        return ParseResult.NoToolCall
    }

    /**
     * Parse a single action line (e.g. `tap(540,1200)`, `type("hello")`,
     * `launch("camera")`, `open_url("https://example.com")`, `done`).
     * Returns null when the line is not a recognized action (fail-closed).
     */
    fun parseLine(line: String): LlmToolCall? {
        val trimmed = line.trim().trimEnd('.', '!', ';').trim()
        if (trimmed.isEmpty()) return null
        val m = FUNC_CALL.matchEntire(trimmed)
        val rawName = m?.groupValues?.get(1) ?: trimmed
        val name = rawName.lowercase().replace("_", "").replace(" ", "")
        val args = m?.groupValues?.get(2)?.trim() ?: ""

        // Bare verbs without arguments.
        when (name) {
            "done", "finish", "complete", "taskcomplete", "stop" ->
                return deviceAction { put("action", "done") }
            "back" -> return deviceAction { put("action", "back") }
            "home" -> return deviceAction { put("action", "home") }
            "screenshot", "screencapture" -> return deviceAction { put("action", "screenshot") }
            "enter", "pressenter", "submit" -> return deviceAction { put("action", "enter") }
            "recents" -> return deviceAction { put("action", "recents") }
            "notifications" -> return deviceAction { put("action", "notifications") }
            "quicksettings" -> return deviceAction { put("action", "quick_settings") }
        }

        return when (name) {
            "tap", "click", "press" -> parseTap(args)
            "tapelement", "taptext" -> parseTapElement(args)
            "type", "input", "typein", "write" -> parseType(args)
            "launch", "open", "start", "launchapp", "openapp" -> parseLaunch(args)
            "openurl", "opensite", "openwebsite", "openbrowser", "gotourl", "gotosite", "browse" -> parseOpenUrl(args)
            "swipe" -> parseSwipe(args, action = "swipe")
            "drag" -> parseSwipe(args, action = "drag")
            "scroll", "scrolldown", "scrollup" -> parseScroll(args, name)
            "longpress", "pressandhold" -> parseLongPress(args)
            "wait", "sleep", "delay", "pause" -> parseWait(args)
            else -> null
        }
    }

    private fun parseTap(args: String): LlmToolCall? {
        // tap(540,1200) or tap("Search")
        val coords = parseInts(args, 2)
        if (coords != null) {
            return deviceAction {
                put("action", "tap")
                put("x", coords[0])
                put("y", coords[1])
            }
        }
        val element = parseQuoted(args, allowIndex = false) ?: parseBareString(args)
        return if (!element.isNullOrBlank()) {
            deviceAction {
                put("action", "tap")
                put("element", element)
            }
        } else {
            null
        }
    }

    private fun parseTapElement(args: String): LlmToolCall? {
        // tap_element("Search") or tap_element("Search", 2)
        val quoted = QUOTED_WITH_INDEX.find(args.trim())
        if (quoted != null) {
            val text = unescape(quoted.groupValues[1])
            val index = quoted.groupValues[2].takeIf { it.isNotBlank() }?.toIntOrNull()
            return tapElement(text, index)
        }
        // tap_element(Search, 2) or tap_element(Search)
        val bare = BARE_WITH_INDEX.matchEntire(args.trim())
        if (bare != null) {
            val text = bare.groupValues[1].trim()
            val index = bare.groupValues[2].takeIf { it.isNotBlank() }?.toIntOrNull()
            return if (text.isNotEmpty()) tapElement(text, index) else null
        }
        return null
    }

    private fun tapElement(text: String, index: Int?): LlmToolCall {
        val id = "action-${java.util.UUID.randomUUID()}"
        val argsJson = json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("text", text)
                if (index != null) put("index", index)
            }
        )
        return LlmToolCall(id = id, name = "tap_element", arguments = argsJson)
    }

    private fun parseType(args: String): LlmToolCall? {
        val text = parseQuoted(args, allowIndex = false) ?: return null
        return deviceAction {
            put("action", "type")
            put("text", text)
        }
    }

    private fun parseLaunch(args: String): LlmToolCall? {
        val app = parseQuoted(args, allowIndex = false) ?: parseBareString(args) ?: return null
        return deviceAction {
            put("action", "launch")
            put("package", app)
        }
    }

    private fun parseOpenUrl(args: String): LlmToolCall? {
        val url = parseQuoted(args, allowIndex = false) ?: parseBareString(args) ?: return null
        val normalized = url.trim().removePrefix("www.")
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) return null
        val id = "action-${java.util.UUID.randomUUID()}"
        return LlmToolCall(
            id = id,
            name = "open_url",
            arguments = json.encodeToString(
                JsonObject.serializer(),
                buildJsonObject { put("url", normalized) }
            )
        )
    }

    private fun parseSwipe(args: String, action: String): LlmToolCall? {
        val coords = parseInts(args, 4) ?: return null
        return deviceAction {
            put("action", action)
            put("x", coords[0])
            put("y", coords[1])
            put("x2", coords[2])
            put("y2", coords[3])
        }
    }

    private fun parseScroll(args: String, rawName: String): LlmToolCall? {
        // scroll(down) / scroll(down,0.3) / scroll(down,300) / plain "scroll down"
        var direction: String? = null
        var amount: Float? = null
        val parts = args.split(",").map { it.trim() }
        val first = parts.firstOrNull()?.lowercase()
        if (first in listOf("up", "down", "left", "right")) {
            direction = first
            if (parts.size > 1 && FLOAT.matches(parts[1])) amount = parts[1].toFloat()
        } else if (rawName.endsWith("down") || args.contains("down")) {
            direction = "down"
        } else if (rawName.endsWith("up")) {
            direction = "up"
        }
        if (direction == null) return null
        return deviceAction {
            put("action", "scroll")
            put("direction", direction)
            if (amount != null) put("amount", amount)
        }
    }

    private fun parseLongPress(args: String): LlmToolCall? {
        val coords = parseInts(args, 2)
        if (coords != null) {
            return deviceAction {
                put("action", "long_press")
                put("x", coords[0])
                put("y", coords[1])
            }
        }
        val element = parseQuoted(args, allowIndex = false) ?: parseBareString(args)
        return if (!element.isNullOrBlank()) {
            deviceAction {
                put("action", "long_press")
                put("element", element)
            }
        } else {
            null
        }
    }

    private fun parseWait(args: String): LlmToolCall? {
        val ms = args.trim().toIntOrNull() ?: return null
        return deviceAction {
            put("action", "wait")
            put("ms", ms.coerceIn(250, 10_000))
        }
    }

    // ---- helpers ----

    private fun deviceAction(build: JsonObjectBuilder.() -> Unit): LlmToolCall {
        val id = "action-${java.util.UUID.randomUUID()}"
        val argsJson = json.encodeToString(JsonObject.serializer(), buildJsonObject(build))
        return LlmToolCall(id = id, name = DeviceToolSchema.TOOL_NAME, arguments = argsJson)
    }

    private fun parseInts(args: String, count: Int): List<Int>? {
        val parts = args.split(",").map { it.trim() }
        if (parts.size != count) return null
        val ints = parts.mapNotNull { it.toIntOrNull() }
        return if (ints.size == count) ints else null
    }

    private fun parseQuoted(args: String, allowIndex: Boolean): String? {
        val m = if (allowIndex) QUOTED_WITH_INDEX.find(args.trim()) else QUOTED.find(args.trim())
        return m?.let { unescape(it.groupValues[1]) }
    }

    private fun parseBareString(args: String): String? {
        val s = args.trim()
        if (s.isEmpty() || s.contains(Regex("[(),\"]"))) return null
        return s
    }

    private fun unescape(s: String): String =
        s.replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n").replace("\\r", "\r")

    private val QUOTED = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val QUOTED_WITH_INDEX = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"(?:\\s*,\\s*(\\d+))?")
    private val BARE_WITH_INDEX = Regex("(.+?)(?:\\s*,\\s*(\\d+))?")
}
