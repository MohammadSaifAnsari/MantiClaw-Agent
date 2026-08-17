package com.manticlaw.app.behavior

import android.content.Context
import android.util.Log
import com.manticlaw.app.data.model.ToolCall
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Behavior cloning — the original Manticlaw "record once, next time one
 * sentence" feature.
 *
 * While recording, every dispatched device action is appended to a list.
 * On stop, the list is saved as a JSON skill file under
 * `filesDir/behavior/<id>/skill.json`.
 *
 * Replay walks the saved action list and re-dispatches each one through
 * DeviceScheduler — compressing a long manual flow into a one-shot command.
 *
 * Thread safety: [current] and [lastTimestamp] are guarded by [mutex]
 * because [recordAction] is called from AgentLoop (Dispatchers.Default)
 * while [startRecording]/[stopAndSave]/[cancel] can be called from the UI
 * (Dispatchers.Main). Without the lock, concurrent recordings would interleave
 * into the same list and corrupt the saved skill.
 */
@Singleton
class BehaviorRecorder @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val scheduler: com.manticlaw.app.agent.tools.DeviceScheduler,
) {

    data class RecordedAction(
        val toolCall: ToolCall,
        val delayAfterMs: Long,
    )

    data class RecordedSkill(
        val id: String,
        val name: String,
        val triggerPhrase: String,
        val actions: List<RecordedAction>,
        val createdAt: Long,
    )

    // ---- Serialization models (decoupled from ToolCall so we control the
    // JSON shape and don't drag in fields we don't need on replay). ----
    @Serializable
    private data class JsonAction(
        val name: String,
        val delayAfterMs: Long,
        val args: String = "",
    )

    @Serializable
    private data class JsonSkill(
        val id: String,
        val name: String,
        val trigger: String,
        val createdAt: Long,
        val actions: List<JsonAction>,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val current = mutableListOf<RecordedAction>()
    private var lastTimestamp = 0L

    fun startRecording() {
        // Use a tryLock-style non-suspending path because this is called from a
        // non-suspend UI callback. We clear under the lock to avoid racing
        // with a concurrent recordAction() from the agent loop.
        synchronized(this) {
            current.clear()
            lastTimestamp = System.currentTimeMillis()
        }
        _isRecording.value = true
    }

    /** Called by AgentLoop whenever a device action is dispatched. */
    fun recordAction(call: ToolCall) {
        if (!_isRecording.value) return
        // Synchronized block — recordAction is non-suspend and hot (called
        // on every dispatched action), so a Mutex.withLock suspend would
        // force callers to wrap. Plain synchronized is correct here since
        // the critical section is trivially fast.
        synchronized(this) {
            if (!_isRecording.value) return
            val now = System.currentTimeMillis()
            current.add(RecordedAction(call, now - lastTimestamp))
            lastTimestamp = now
        }
    }

    /** Stop recording and save as a reusable skill. Returns the skill ID. */
    fun stopAndSave(name: String, triggerPhrase: String): String? {
        _isRecording.value = false
        val actions = synchronized(this) { current.toList() }
        if (actions.isEmpty()) {
            synchronized(this) { current.clear() }
            return null
        }
        val baseId = "behavior-" + name.lowercase().replace(Regex("[^a-z0-9]+"), "-").take(24)
        // Ensure a unique skill id: two names that sanitize to the same base id
        // (e.g. "Open Amazon" and "Open Amazon Quick") would otherwise write to the
        // same behavior/<id> directory and silently overwrite the first skill.
        // Mirror DeepLinkManager.saveBookmark by appending -2, -3, etc.
        var id = baseId
        var n = 2
        while (File(ctx.filesDir, "behavior/$id").exists()) {
            id = "$baseId-$n"
            n++
            if (n > 999) {
                id = "$baseId-${System.currentTimeMillis()}"
                break
            }
        }
        val skill = RecordedSkill(id, name, triggerPhrase, actions, System.currentTimeMillis())
        val saved = saveSkill(skill)
        synchronized(this) { current.clear() }
        // Only hand back an id that actually resolves on the next loadSkill()
        // call — a guard-rejected save previously returned a non-null id for
        // a skill that was never written.
        return if (saved) id else null
    }

    fun cancel() {
        _isRecording.value = false
        synchronized(this) { current.clear() }
    }

    /** Replay a recorded skill by dispatching each action with the original timing.
     * Returns true only if at least one action was dispatched AND all of them
     * succeeded — previously every failure was swallowed and replay() reported
     * success even when nothing executed (e.g. accessibility service off). */
    suspend fun replay(skillId: String): Boolean {
        val skill = loadSkill(skillId) ?: return false
        var dispatched = 0
        var failed = 0
        for (action in skill.actions) {
            val a = action.toolCall
            val deviceAction = parseToolCallToDeviceAction(a.name, a.args) ?: continue
            try {
                dispatched++
                if (!scheduler.dispatch(deviceAction)) {
                    failed++
                    android.util.Log.w("BehaviorRecorder", "replay action ${a.name} reported failure")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                failed++
                android.util.Log.w("BehaviorRecorder", "replay action failed: ${e.message}")
            }
            kotlinx.coroutines.delay(action.delayAfterMs.coerceIn(0, 15000))
        }
        return dispatched > 0 && failed == 0
    }

    private fun parseToolCallToDeviceAction(name: String, args: String): com.manticlaw.app.agent.tools.DeviceAction? {
        if (args.isNotBlank()) {
            val parsed = com.manticlaw.app.agent.tools.DeviceToolSchema.parse(args)
            if (parsed.action != null) return parsed.action
        }
        if (name.equals("device_action", ignoreCase = true) && args.isNotBlank()) {
            val parsed = com.manticlaw.app.agent.tools.DeviceToolSchema.parse(args)
            if (parsed.action != null) return parsed.action
        }
        return parseAction(name)
    }

    private fun parseAction(name: String): com.manticlaw.app.agent.tools.DeviceAction? {
        val s = name.trim()
        return when {
            s.startsWith("tap", ignoreCase = true) -> {
                // S-M1: return null on regex mismatch instead of dispatching
                // a tap(0,0) — a tap at the origin is a real gesture that
                // would land on whatever happens to be in the top-left corner.
                val m = Regex("(?i)tap\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)").find(s)
                    ?: return null
                val x = m.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
                val y = m.groupValues.getOrNull(2)?.toIntOrNull() ?: return null
                com.manticlaw.app.agent.tools.DeviceAction.Tap(x, y)
            }
            s.startsWith("swipe", ignoreCase = true) -> {
                // S-M1: same rationale as tap — don't synthesize a swipe from
                // (0,0) to (0,0); that's a no-op swipe at the origin.
                val m = Regex("(?i)swipe\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)").find(s)
                    ?: return null
                val x1 = m.groupValues.getOrNull(1)?.toIntOrNull() ?: return null
                val y1 = m.groupValues.getOrNull(2)?.toIntOrNull() ?: return null
                val x2 = m.groupValues.getOrNull(3)?.toIntOrNull() ?: return null
                val y2 = m.groupValues.getOrNull(4)?.toIntOrNull() ?: return null
                com.manticlaw.app.agent.tools.DeviceAction.Swipe(x1, y1, x2, y2)
            }
            s.startsWith("type", ignoreCase = true) -> {
                // Handle escaped quotes in string literal
                val m = Regex("(?i)type\\s*\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\s*\\)").find(s)
                val text = m?.groupValues?.getOrNull(1).orEmpty()
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
                com.manticlaw.app.agent.tools.DeviceAction.Type(text)
            }
            s.startsWith("launch", ignoreCase = true) -> {
                val m = Regex("(?i)launch\\s*\\(\\s*(.+?)\\s*\\)").find(s)
                com.manticlaw.app.agent.tools.DeviceAction.Launch(m?.groupValues?.getOrNull(1).orEmpty())
            }
            s.startsWith("long_press", ignoreCase = true) -> {
                val m = Regex("(?i)long_press\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)").find(s)
                    ?: return null
                com.manticlaw.app.agent.tools.DeviceAction.LongPress(
                    x = m.groupValues.getOrNull(1)?.toIntOrNull() ?: return null,
                    y = m.groupValues.getOrNull(2)?.toIntOrNull() ?: return null,
                )
            }
            s.startsWith("wait", ignoreCase = true) -> {
                val m = Regex("(?i)wait\\s*\\(\\s*(\\d+)\\s*\\)").find(s) ?: return null
                com.manticlaw.app.agent.tools.DeviceAction.Wait(
                    (m.groupValues.getOrNull(1)?.toLongOrNull() ?: 1000L).coerceIn(250L, 10_000L)
                )
            }
            // SCROLL: direction-based, matches the AgentLoop.parseDeviceAction
            // format. Records the direction + amount so replay can re-dispatch
            // via the suspend executor path (which computes coordinates from
            // the live screen size at replay time).
            s.startsWith("scroll", ignoreCase = true) -> {
                val m = Regex("(?i)scroll\\s*\\(\\s*([a-z]+)\\s*(?:,\\s*([0-9]*\\.?[0-9]+)\\s*)?\\)").find(s)
                val dir = m?.groupValues?.getOrNull(1)?.lowercase()
                val amt = m?.groupValues?.getOrNull(2)?.toFloatOrNull() ?: 0.35f
                when (dir) {
                    "up", "down", "left", "right" ->
                        com.manticlaw.app.agent.tools.DeviceAction.Scroll(dir, amt)
                    else -> null
                }
            }
            s.startsWith("back", ignoreCase = true) -> com.manticlaw.app.agent.tools.DeviceAction.Back
            s.startsWith("home", ignoreCase = true) -> com.manticlaw.app.agent.tools.DeviceAction.Home
            s.startsWith("screenshot", ignoreCase = true) -> com.manticlaw.app.agent.tools.DeviceAction.Screenshot
            else -> null
        }
    }

    private fun saveSkill(skill: RecordedSkill): Boolean {
        val behaviorDir = File(ctx.filesDir, "behavior").canonicalFile
        val safeDir = File(behaviorDir, skill.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")).canonicalFile
        if (!safeDir.path.startsWith(behaviorDir.path)) {
            Log.w("BehaviorRecorder", "Blocked path traversal attempt for saveSkill id: ${skill.id}")
            return false
        }
        safeDir.mkdirs()

        val sb = StringBuilder()
        sb.appendLine("# ${skill.name}")
        sb.appendLine()
        sb.appendLine("Behavior-cloned skill. Trigger: \"${skill.triggerPhrase}\"")
        sb.appendLine("- ${skill.triggerPhrase}")
        sb.appendLine()
        sb.appendLine("## Recorded actions (${skill.actions.size})")
        skill.actions.forEachIndexed { i, a ->
            sb.appendLine("${i + 1}. ${a.toolCall.name} (delay=${a.delayAfterMs}ms)")
        }
        File(safeDir, "SKILL.md").writeText(sb.toString())

        val jsonActions = skill.actions.map { JsonAction(it.toolCall.name, it.delayAfterMs, it.toolCall.args) }
        val jsonSkill = JsonSkill(skill.id, skill.name, skill.triggerPhrase, skill.createdAt, jsonActions)
        File(safeDir, "skill.json").writeText(json.encodeToString(JsonSkill.serializer(), jsonSkill))
        return true
    }

    private fun loadSkill(id: String): RecordedSkill? {
        val behaviorDir = File(ctx.filesDir, "behavior").canonicalFile
        val jsonFile = File(behaviorDir, "${id.replace(Regex("[^a-zA-Z0-9_-]"), "_")}/skill.json").canonicalFile
        if (!jsonFile.path.startsWith(behaviorDir.path) || !jsonFile.exists()) return null
        // Parse via kotlinx.serialization. The previous regex-based parser
        // mis-matched the skill-level "name" field as the first action's name
        // (because [^}]* greedily consumed up to the first action's closing
        // brace), dropping the real first action on replay.
        val parsed = runCatching {
            json.decodeFromString(JsonSkill.serializer(), jsonFile.readText())
        }.getOrNull() ?: return null
        val actions = parsed.actions.map { ja ->
            RecordedAction(
                ToolCall(
                    id = "",
                    name = ja.name,
                    args = ja.args,
                    result = null,
                    ok = true,
                    durationMs = 0L,
                ),
                delayAfterMs = ja.delayAfterMs,
            )
        }
        return RecordedSkill(id, parsed.name, parsed.trigger, actions, parsed.createdAt)
    }

    /** List all saved behavior-cloned skills. */
    fun listSaved(): List<RecordedSkill> {
        val dir = File(ctx.filesDir, "behavior")
        if (!dir.exists()) return emptyList()
        return dir.listFiles().orEmpty()
            .filter { it.isDirectory }
            .mapNotNull { loadSkill(it.name) }
    }

    fun exportSkill(id: String): String? {
        val file = File(ctx.filesDir, "behavior/$id/skill.json")
        return if (file.exists()) file.readText() else null
    }

    fun importSkill(jsonString: String): Boolean {
        return try {
            val parsed = json.decodeFromString(JsonSkill.serializer(), jsonString)
            val safeId = parsed.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val behaviorDir = File(ctx.filesDir, "behavior").canonicalFile
            val dir = File(behaviorDir, safeId).canonicalFile
            if (!dir.path.startsWith(behaviorDir.path)) return false
            dir.mkdirs()
            File(dir, "skill.json").writeText(jsonString)
            File(dir, "SKILL.md").writeText(
                """
                # ${parsed.name}
                Trigger: ${parsed.trigger}
                """.trimIndent()
            )
            true
        } catch (e: Exception) {
            false
        }
    }
}
