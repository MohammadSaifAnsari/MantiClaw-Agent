package com.manticlaw.app.agent.tools

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class MacroStep(
    val action: String, // "tap", "swipe", "type", "launch"
    val x: Int = 0,
    val y: Int = 0,
    val endX: Int = 0,
    val endY: Int = 0,
    val text: String = "",
    val packageName: String = "",
    val delayMs: Long = 1000L
)

@Serializable
data class Macro(
    val id: String,
    val name: String,
    val description: String = "",
    val steps: List<MacroStep> = emptyList()
)

@Singleton
class MacroRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json,
) {
    private val file: File
        get() = File(context.filesDir, "macros.json")

    private val macros = mutableMapOf<String, Macro>()

    init {
        loadFromDisk()
    }

    private fun loadFromDisk() {
        try {
            if (file.exists()) {
                val content = file.readText()
                val list = json.decodeFromString<List<Macro>>(content)
                macros.clear()
                list.forEach { macros[it.id] = it }
            }
        } catch (e: Exception) {
            Log.w("MacroRepository", "Failed to load macros: ${e.message}")
        }
    }

    private fun saveToDisk() {
        try {
            val content = json.encodeToString(macros.values.toList())
            val tmp = File(file.parentFile, "macros.json.${java.util.UUID.randomUUID()}.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(file)) {
                file.writeText(content)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w("MacroRepository", "Failed to save macros: ${e.message}")
        }
    }

    @Synchronized
    fun get(idOrName: String): Macro? {
        return macros[idOrName] ?: macros.values.firstOrNull { it.name.equals(idOrName, ignoreCase = true) }
    }

    @Synchronized
    fun list(): List<Macro> = macros.values.toList()

    @Synchronized
    fun save(macro: Macro) {
        macros[macro.id] = macro
        saveToDisk()
    }

    @Synchronized
    fun delete(id: String) {
        macros.remove(id)
        saveToDisk()
    }

    suspend fun execute(idOrName: String, scheduler: DeviceScheduler): Boolean {
        val macro = get(idOrName) ?: return false
        for (step in macro.steps) {
            if (step.action.equals("launch", ignoreCase = true) && com.manticlaw.app.guardrail.AppGuardrail.isBlocked(step.packageName)) {
                Log.w("MacroRepository", "Macro step launch '${step.packageName}' BLOCKED by AppGuardrail.")
                return false
            }
            val deviceAction = when (step.action.lowercase()) {
                "tap" -> DeviceAction.Tap(step.x, step.y)
                "swipe" -> DeviceAction.Swipe(step.x, step.y, step.endX, step.endY)
                "drag" -> DeviceAction.Drag(step.x, step.y, step.endX, step.endY)
                "scroll" -> DeviceAction.Scroll(step.text.ifBlank { "down" })
                "type" -> DeviceAction.Type(step.text)
                "launch" -> DeviceAction.Launch(step.packageName)
                "back" -> DeviceAction.Back
                "home" -> DeviceAction.Home
                "screenshot" -> DeviceAction.Screenshot
                else -> null
            }
            if (deviceAction == null) {
                Log.w("MacroRepository", "Macro step unparseable action '${step.action}' — failing macro execution")
                return false
            }
            val ok = com.manticlaw.app.core.runCatchingCancellable {
                scheduler.dispatch(
                    deviceAction
                )
            }.getOrDefault(false)
            if (!ok) return false
            kotlinx.coroutines.delay(step.delayMs.coerceIn(0L, 2000L))
        }
        return true
    }
}
