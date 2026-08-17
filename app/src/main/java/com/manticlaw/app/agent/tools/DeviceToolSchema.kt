package com.manticlaw.app.agent.tools

import com.manticlaw.app.data.model.ToolSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Hermes-style structured tool schema for device automation.
 *
 * Historically the agent scraped free-text `ACTION: tap(x,y)` lines with regex.
 * That path fails OPEN: a malformed coordinate parse silently defaulted to a
 * real tap at (0,0) (see the old `parseDeviceAction` `?: 0`). With structured
 * function-calling the LLM declares this tool and returns a validated JSON
 * object, and [parse] is FAIL-CLOSED — any missing required coordinate or
 * malformed payload yields a null action, which the agent reports as a grounded
 * error instead of dispatching a bogus gesture.
 */
object DeviceToolSchema {

    const val TOOL_NAME = "device_action"

    /** JSON-Schema for the tool parameters (shared by the OpenAI + Gemini envelopes). */
    private val PARAMETERS_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "thought": {"type": "string", "description": "One-sentence reasoning for this action."},
            "action": {"type": "string", "enum": ["tap","click","swipe","scroll","drag","type","launch","back","home","screenshot","done","long_press","enter","wait","recents","notifications","quick_settings"], "description": "The single device action to perform. 'click' is an alias for 'tap'. 'long_press' holds a press (context menus, reorder, multi-select). 'enter' presses Enter on the focused field (submits searches/messages). 'wait' pauses for spinner/animation. 'recents'/'notifications'/'quick_settings' open the system overlays."},
            "x":  {"type": "integer", "description": "Tap / swipe-start x in screen pixels."},
            "y":  {"type": "integer", "description": "Tap / swipe-start y in screen pixels."},
            "element": {"type": "string", "description": "Optional text/label/description or index of the element to tap instead of coordinates (e.g. 'Post', 'Search', 'Send', or '#1'). Also resolves long_press targets."},
            "x2": {"type": "integer", "description": "Swipe-end x in screen pixels."},
            "y2": {"type": "integer", "description": "Swipe-end y in screen pixels."},
            "direction": {"type": "string", "enum": ["up","down","left","right"], "description": "Scroll direction (action=scroll). The executor computes the swipe path from the real screen size."},
            "amount": {"type": "number", "description": "Scroll distance as a fraction of the screen (0.1-0.5). Default 0.35."},
            "durationSeconds": {"type": "integer", "description": "Total duration in seconds to keep scrolling continuously (e.g. 30, 60, 120). Use this whenever the user asks to scroll for a duration of time (e.g. 'scroll for 60 sec')."},
            "intervalSeconds": {"type": "number", "description": "Delay in seconds between scrolls during continuous scroll (default 2.5)."},
            "text": {"type": "string", "description": "Text to enter (action=type)."},
            "ms": {"type": "integer", "description": "Milliseconds to pause (action=wait). 250-10000, default 1000."},
            "package": {"type": "string", "description": "App to open (action=launch). Accepts a plain app NAME like 'camera', 'youtube', 'reddit', 'settings' OR a package name like com.android.camera — names are resolved automatically to installed apps, so you do NOT need to know package names."}
          },
          "required": ["action"]
        }
    """.trimIndent()

    /** The tool declaration handed to the LLM clients. */
    val SPEC = ToolSpec(
        name = TOOL_NAME,
        description = "Perform exactly one Android UI action. Use tap/swipe with pixel coordinates taken from the screen observation, scroll with a direction (up/down/left/right) to scroll without needing exact coordinates, type to enter text into the focused field, launch to open an app (by NAME like 'camera' or package — names auto-resolve), long_press for press-and-hold (context menus, reordering), enter to submit the focused field, wait to pause while content loads, recents/notifications/quick_settings for system overlays, back/home/screenshot for navigation, or done when the user's request is satisfied.",
        parametersSchema = PARAMETERS_SCHEMA,
    )

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Result of parsing one structured tool call.
     *  - [done]   = the model signalled task completion (action == "done").
     *  - [action] = the validated [DeviceAction], or null when the payload is
     *               malformed / missing required fields (fail-closed) OR done.
     *  - [valid]  = false ONLY for a malformed payload (distinguishes "model said
     *               done" from "model sent garbage we must reject").
     */
    data class Parsed(
        val thought: String,
        val action: DeviceAction?,
        val done: Boolean,
        val valid: Boolean,
        /** Human-readable error message when [valid] is false. Tells the LLM
         *  exactly what was wrong so it can correct its next tool call. */
        val error: String? = null,
    )

    /**
     * Fail-closed parse of an [com.manticlaw.app.data.model.LlmToolCall.arguments]
     * JSON object. Callers MUST treat `valid == false` as an error to report back
     * to the model, never as a reason to dispatch a default gesture.
     *
     * CRITICAL FIX (tap/launch not executing): the parser now accepts ALTERNATE
     * field names for the `package` parameter. The JSON schema declares the
     * field as `"package"`, but many LLMs (especially smaller models) send
     * `"packageName"` instead (matching the Kotlin/Java convention). The
     * previous parser only checked `obj["package"]` — if the LLM sent
     * `{"action":"launch","packageName":"camera"}`, the parse returned null,
     * the action became "ACTION: invalid", and launch was never dispatched.
     * Now we check both field names.
     *
     * Same fix applied to coordinates: some LLMs send `"x"` as a float
     * (e.g. `540.0`) instead of an integer. The `intOrNull` extension on
     * `JsonPrimitive` returns null for `"540.0"` — so we now also try
     * `contentOrNull?.toFloatOrNull()?.toInt()` as a fallback.
     */
    fun parse(argumentsJson: String): Parsed {
        val obj: JsonObject =
            runCatching { json.parseToJsonElement(argumentsJson).jsonObject }.getOrNull()
                ?: return Parsed("", null, done = false, valid = false, error = "Could not parse JSON: ${argumentsJson.take(200)}")

        val thought = (obj["thought"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["reasoning"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["message"] as? JsonPrimitive)?.contentOrNull
            ?: ""

        val isExplicitDone = (obj["done"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() == true ||
            (obj["finished"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() == true ||
            (obj["completed"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() == true

        val action = (obj["action"] as? JsonPrimitive)?.contentOrNull?.lowercase()?.trim()
            ?: (obj["name"] as? JsonPrimitive)?.contentOrNull?.lowercase()?.trim()
            ?: (obj["type"] as? JsonPrimitive)?.contentOrNull?.lowercase()?.trim()
            ?: (if (isExplicitDone) "done" else null)
            ?: return Parsed(thought, null, done = false, valid = false, error = "Missing 'action' field. Required: action (string).")

        // LENIENT integer reader: accepts int, float, AND string-encoded numbers.
        // Also checks nested objects for common alternate layouts:
        //   {x: 540, y: 1200}                        — standard
        //   {x: "540", y: "1200"}                    — string-encoded
        //   {coordinates: {x: 540, y: 1200}}         — nested "coordinates"
        //   {position: {x: 540, y: 1200}}            — nested "position"
        //   {point: {x: 540, y: 1200}}               — nested "point"
        //   {location: {x: 540, y: 1200}}            — nested "location"
        // This fixes the "parameter formatting problems" error that many LLMs
        // trigger by using non-standard argument shapes.
        fun int(key: String, vararg aliases: String): Int? {
            val allKeys = listOf(key) + aliases.toList()
            for (k in allKeys) {
                // Top-level
                (obj[k] as? JsonPrimitive)?.let { prim ->
                    prim.intOrNull?.let { return it }
                    prim.contentOrNull?.toFloatOrNull()?.toInt()?.let { return it }
                }
                // Nested in common sub-objects
                for (nestedKey in listOf("coordinates", "position", "point", "location", "coords")) {
                    val nested = obj[nestedKey] as? JsonObject ?: continue
                    (nested[k] as? JsonPrimitive)?.let { prim ->
                        prim.intOrNull?.let { return it }
                        prim.contentOrNull?.toFloatOrNull()?.toInt()?.let { return it }
                    }
                }
            }
            return null
        }

        if (action == "done") return Parsed(thought, null, done = true, valid = true)

        val deviceAction: DeviceAction? = when (action) {
            "tap", "click" -> {
                val x = int("x", "x1", "startX", "targetX", "posX")
                val y = int("y", "y1", "startY", "targetY", "posY")
                val element = (obj["element"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["target"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["query"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["label"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["name"] as? JsonPrimitive)?.contentOrNull
                if (x != null && y != null) {
                    DeviceAction.Tap(x, y)
                } else if (!element.isNullOrBlank()) {
                    DeviceAction.TapElement(element)
                } else {
                    return Parsed(
                        thought,
                        null,
                        done = false,
                        valid = false,
                        error = "tap/click requires coordinates ('x' and 'y') OR an 'element' text/description. Got: x=$x, y=$y, element=$element"
                    )
                }
            }
            "swipe" -> {
                val x = int("x", "x1", "startX", "fromX", "x_start", "start_x")
                val y = int("y", "y1", "startY", "fromY", "y_start", "start_y")
                val x2 = int("x2", "endX", "toX", "x_end", "end_x")
                val y2 = int("y2", "endY", "toY", "y_end", "end_y")
                if (x == null || y == null || x2 == null || y2 == null) {
                    return Parsed(
                        thought,
                        null,
                        done = false,
                        valid = false,
                        error = "swipe requires 'x','y','x2','y2' integer fields. Got: x=$x, y=$y, x2=$x2, y2=$y2."
                    )
                }
                DeviceAction.Swipe(x, y, x2, y2)
            }
            "drag" -> {
                val x = int("x", "x1", "startX", "fromX", "x_start", "start_x")
                val y = int("y", "y1", "startY", "fromY", "y_start", "start_y")
                val x2 = int("x2", "endX", "toX", "x_end", "end_x")
                val y2 = int("y2", "endY", "toY", "y_end", "end_y")
                if (x == null || y == null || x2 == null || y2 == null) {
                    return Parsed(
                        thought,
                        null,
                        done = false,
                        valid = false,
                        error = "drag requires 'x','y','x2','y2' integer fields. Got: x=$x, y=$y, x2=$x2, y2=$y2."
                    )
                }
                DeviceAction.Drag(x, y, x2, y2)
            }
            "scroll" -> {
                val dir = (obj["direction"] as? JsonPrimitive)?.contentOrNull?.lowercase()?.trim()
                if (dir == null || dir !in listOf("up", "down", "left", "right")) {
                    return Parsed(
                        thought,
                        null,
                        done = false,
                        valid = false,
                        error = "scroll requires 'direction' field (up/down/left/right). Got: $dir"
                    )
                }
                val amt = (obj["amount"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
                val durationSec = (obj["durationSeconds"] as? JsonPrimitive)?.intOrNull
                    ?: (obj["duration_seconds"] as? JsonPrimitive)?.intOrNull
                    ?: (obj["duration"] as? JsonPrimitive)?.intOrNull
                    ?: (obj["seconds"] as? JsonPrimitive)?.intOrNull
                    ?: 0
                val intervalSec = (obj["intervalSeconds"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
                    ?: (obj["interval_seconds"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
                    ?: (obj["interval"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()
                    ?: 2.5f
                DeviceAction.Scroll(dir, amt ?: 0.35f, durationSeconds = durationSec, intervalSeconds = intervalSec)
            }
            "type" -> {
                val text = (obj["text"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["value"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["input"] as? JsonPrimitive)?.contentOrNull
                if (text == null) {
                    return Parsed(
                        thought,
                        null,
                        done = false,
                        valid = false,
                        error = "type requires 'text' string field. Got: null."
                    )
                }
                DeviceAction.Type(text)
            }
            "launch" -> {
                val pkg = (obj["package"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["packageName"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["app"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["appName"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["application"] as? JsonPrimitive)?.contentOrNull
                if (pkg == null) {
                    return Parsed(
                        thought,
                        null,
                        done = false,
                        valid = false,
                        error = "launch requires 'package' string field (e.g. com.android.camera). Got: null."
                    )
                }
                DeviceAction.Launch(pkg)
            }
            "back" -> DeviceAction.Back
            "home" -> DeviceAction.Home
            "screenshot" -> DeviceAction.Screenshot
            "long_press" -> {
                val x = int("x", "x1", "startX", "targetX")
                val y = int("y", "y1", "startY", "targetY")
                val element = (obj["element"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["target"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["text"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["label"] as? JsonPrimitive)?.contentOrNull
                if (x != null && y != null) {
                    DeviceAction.LongPress(x, y)
                } else if (!element.isNullOrBlank()) {
                    DeviceAction.LongPress(element = element)
                } else {
                    return Parsed(
                        thought,
                        null,
                        done = false,
                        valid = false,
                        error = "long_press requires coordinates ('x','y') OR an 'element' text/description."
                    )
                }
            }
            "enter", "press_enter", "submit" -> DeviceAction.PressEnter
            "wait", "sleep", "delay" -> {
                val ms = int("ms", "milliseconds", "duration", "time", "delay_ms")
                    ?: (obj["seconds"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull()?.times(1000)?.toInt()
                    ?: 1000
                DeviceAction.Wait(ms.toLong().coerceIn(250L, 10_000L))
            }
            "recents", "app_switch", "switch_app" -> DeviceAction.Recents
            "notifications", "notification_shade" -> DeviceAction.Notifications
            "quick_settings" -> DeviceAction.QuickSettings
            else -> return Parsed(
                thought,
                null,
                done = false,
                valid = false,
                error = "Unknown action '$action'. Valid: tap, click, swipe, scroll, drag, type, launch, back, home, screenshot, long_press, enter, wait, recents, notifications, quick_settings, done."
            )
        }

        return Parsed(thought, deviceAction, done = false, valid = deviceAction != null)
    }

    /**
     * Render a validated [DeviceAction] back into the canonical legacy
     * `ACTION: <line>` string (e.g. `tap(540,1200)`). Keeps the structured
     * tool-calling path compatible with the old free-text scraper format that
     * downstream logging / replay still expects. Returns null for a null
     * action or [DeviceAction.NoOp] (nothing to dispatch), which callers
     * surface as an invalid action rather than a bogus gesture. (C-02)
     *
     * CRITICAL FIX (agentic tasks not working): `type(...)` now WRAPS the
     * text in double quotes. Previously it emitted `type(hello, world)`
     * (unquoted), but `parseDeviceAction`'s primary regex requires quotes:
     * `type\s*\(\s*"(.*?)"\s*\)`. The unquoted form fell through to the
     * non-greedy fallback regex which mis-extracted text containing commas
     * or closing parens — `type(a,b)` became `a`, `type(a)b)` became `a`.
     * This corrupted text input whenever the text contained `,` or `)`,
     * silently dispatching the wrong text. Quoting round-trips correctly
     * through both the primary regex and the structured tool_call path.
     */
    fun toActionLine(action: DeviceAction?): String? = when (action) {
        null -> null
        DeviceAction.NoOp -> null
        is DeviceAction.Tap -> "tap(${action.x},${action.y})"
        is DeviceAction.TapElement ->
            if (action.index != null) "tap_element(\"${action.query}\",${action.index})" else "tap_element(\"${action.query}\")"
        is DeviceAction.LongPress -> if (action.element != null) "long_press(\"${action.element}\")" else "long_press(${action.x},${action.y})"
        is DeviceAction.Swipe -> "swipe(${action.x1},${action.y1},${action.x2},${action.y2})"
        is DeviceAction.Drag -> "drag(${action.x1},${action.y1},${action.x2},${action.y2})"
        is DeviceAction.Scroll -> if (action.durationSeconds > 0) "scroll(${action.direction},${action.amount},${action.durationSeconds}s)" else "scroll(${action.direction},${action.amount})"
        is DeviceAction.Type -> "type(\"${action.text.replace(
            "\\",
            "\\\\"
        ).replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")}\")"
        is DeviceAction.Wait -> "wait(${action.ms})"
        is DeviceAction.PressEnter -> "enter"
        is DeviceAction.Recents -> "recents"
        is DeviceAction.Notifications -> "notifications"
        is DeviceAction.QuickSettings -> "quick_settings"
        is DeviceAction.Launch -> "launch(${action.packageName})"
        DeviceAction.Back -> "back"
        DeviceAction.Home -> "home"
        DeviceAction.Screenshot -> "screenshot"
    }
}
