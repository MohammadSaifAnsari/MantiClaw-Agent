package com.manticlaw.app.agent.tools

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import com.manticlaw.app.core.runCatchingCancellable
import com.manticlaw.app.data.model.ToolSpec
import com.manticlaw.app.data.skill.SkillRepository
import com.manticlaw.app.deeplink.DeepLinkManager
import com.manticlaw.app.gallery.GalleryScanner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Unified agentic tool registry — exposes ALL agent capabilities as first-class
 * structured tools that the LLM can call via the OpenAI function-calling API.
 *
 * This replaces the old dual-path architecture where:
 *   - Device actions (tap/swipe/launch) went through a single `device_action` tool
 *   - Skills (gallery, clipboard, etc.) were dispatched via free-text `skill:<id>(<arg>)`
 *     lines that the agent loop had to regex-parse out of the LLM's response
 *
 * The old approach was broken because:
 *   1. Skills were invisible to the LLM's tool-calling mechanism — the model had
 *      to emit a text string like `skill:gallery-qa(20)` and hope the regex
 *      caught it. If the model forgot the exact syntax, the skill silently
 *      didn't fire.
 *   2. Skill results were thin strings ("Gallery search found 5 results") with
 *      no actual data — the LLM couldn't reason over what was found.
 *   3. Skills couldn't chain — the result of one skill couldn't inform the
 *      next tool call because the result was opaque text.
 *
 * In the new architecture, every capability is a [Tool] with:
 *   - A JSON Schema describing its parameters (so the LLM knows exactly how to call it)
 *   - A suspend [dispatch] function that returns a rich [ToolResult] with
 *     structured data the LLM can reason over in the next step.
 *
 * The agent loop simply:
 *   1. Builds the tool list from the registry (filtered by enabled skills)
 *   2. Calls the LLM with `tools=[...]`
 *   3. If the LLM returns a tool_call, dispatches it via [dispatch]
 *   4. Feeds the structured result back as a `tool` message
 *   5. Repeats until the LLM stops calling tools (finish_reason="stop")
 *
 * This is a standard ReAct (Reason+Act) loop with structured tool-calling,
 * which is how production agent frameworks (OpenAI Assistants, LangChain,
 * CrewAI) work.
 */
@Singleton
class AgenticToolRegistry @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val scheduler: DeviceScheduler,
    private val gallery: GalleryScanner,
    private val deepLinks: DeepLinkManager,
    private val skillRepo: SkillRepository,
    private val vlm: com.manticlaw.app.vision.VlmClient,
    private val appProfiles: AppSkillProfiles,
    private val duckDuckGo: com.manticlaw.app.data.search.DuckDuckGoSearchClient,
    private val bingRss: com.manticlaw.app.data.search.BingRssSearchClient,
    private val settings: com.manticlaw.app.data.prefs.SettingsRepository,
    private val wikipedia: com.manticlaw.app.data.search.WikipediaClient,
    private val macroRepo: MacroRepository,
    private val ocrTool: OcrTool,
    private val formAutoFillTool: FormAutoFillTool,
    private val jinaReader: com.manticlaw.app.data.search.JinaReaderClient,
    private val searXng: com.manticlaw.app.data.search.SearXngSearchClient,
    private val arxiv: com.manticlaw.app.data.search.ArxivSearchClient,
    private val openMeteo: com.manticlaw.app.data.search.OpenMeteoClient,
    private val credentialVault: com.manticlaw.app.data.prefs.CredentialVault,
) {

    private val dynamicMcpTools = java.util.concurrent.ConcurrentHashMap<String, Tool>()

    fun registerMcpTool(name: String, spec: ToolSpec, invoke: suspend (JsonObject) -> String) {
        dynamicMcpTools[name] = object : Tool {
            override val name: String = name
            override val spec: ToolSpec = spec
            override val modifiesScreen: Boolean = false
            override suspend fun dispatch(args: JsonObject): ToolResult {
                val res = invoke(args)
                return ToolResult(true, res)
            }
        }
    }

    fun unregisterMcpTool(name: String) {
        dynamicMcpTools.remove(name)
    }

    /**
     * A single tool exposed to the LLM. Each tool has:
     *   - [name]: the function name the LLM calls (e.g. "gallery_search")
     *   - [spec]: the JSON Schema [ToolSpec] handed to the LLM client
     *   - [modifiesScreen]: whether a successful dispatch changes the visible
     *     screen. Drives AgentLoop's post-action screen verification, plan-step
     *     progress, and replan gating. Informational tools (searches, lookups,
     *     clipboard reads) leave this false so a failed web_search can never be
     *     misread as a failed device step. `device_action` is evaluated per
     *     action subtype by the caller (Wait/Screenshot/NoOp do not modify).
     *   - [dispatch]: the suspend function that executes the tool and returns
     *     a [ToolResult] with structured data
     */
    interface Tool {
        val name: String
        val spec: ToolSpec
        val modifiesScreen: Boolean get() = false
        suspend fun dispatch(args: JsonObject): ToolResult
    }

    /**
     * Result of a tool dispatch. Contains:
     *   - [success]: whether the tool executed without error
     *   - [content]: the human/LLM-readable result text (always non-empty —
     *     even on failure, this explains what went wrong so the LLM can recover)
     *   - [data]: optional structured JSON data for rich results (e.g. the
     *     list of photos found by gallery_search). The LLM can read this to
     *     make decisions in the next step. Serialized as a JSON string in the
     *     tool message's content alongside [content].
     */
    data class ToolResult(
        val success: Boolean,
        val content: String,
        val data: JsonObject? = null,
    ) {
        /** Serialize to the content string for the tool message. */
        fun toMessageContent(): String = buildString {
            append(content)
            if (data != null) {
                append("\n\n")
                append(JSON.encodeToString(JsonObject.serializer(), data))
            }
        }
    }

    // ---- Public API ----

    /**
     * Build the list of [ToolSpec]s to hand to the LLM, filtered by:
     *   - Always-on tools (device actions, gallery, bookmarks)
     *   - User-enabled skills (scheduled-automation, skill-creator, app-search)
     *
     * Called once per agent step. Cheap (just filters a list).
     */
    fun toolSpecs(): List<ToolSpec> {
        val staticSpecs = tools.mapNotNull { (t, skillId) ->
            if (skillId == null) {
                t.spec
            } else {
                val skill = skillRepo.skills.value.firstOrNull { it.id == skillId }
                if (skill?.enabled == true) t.spec else null
            }
        }
        val dynamicSpecs = dynamicMcpTools.values.map { it.spec }
        return staticSpecs + dynamicSpecs
    }

    /**
     * SKILL-PERF: live list of installed skills (enabled + disabled). The
     * AgentLoop matcher needs description/examples/content/trajectory — not
     * just the enabled-gating used by [toolSpecs].
     */
    fun skills(): List<com.manticlaw.app.data.model.Skill> = skillRepo.skills.value

    /**
     * Whether dispatching [name] changes the visible screen. Drives AgentLoop's
     * post-action verification, plan-step progress, and replan gating (a failed
     * informational tool must not be mistaken for a failed device step).
     * `device_action` returns true here but the caller still must check the
     * concrete action subtype (Wait/Screenshot/NoOp don't modify).
     */
    fun toolModifiesScreen(name: String): Boolean =
        resolveTool(name)?.modifiesScreen ?: false

    /**
     * Dispatch a tool call from the LLM. Returns the [ToolResult].
     *
     * NOTE: dry-run gating is NOT handled here — the registry-level isDryRun
     * flag that used to intercept dispatches was dead code (nothing ever set
     * it; AgentLoop reads the `ui.is_dry_run` pref at its own call site).
     *
     * @param toolName the function name the LLM called
     * @param argsJson the raw arguments JSON string from the LLM
     */
    suspend fun dispatch(toolName: String, argsJson: String): ToolResult {
        val targetTool = resolveTool(toolName)
            ?: return ToolResult(false, "Unknown tool: $toolName")

        val parsedElement = runCatching { JSON.parseToJsonElement(argsJson) }.getOrNull()
        val args: JsonObject = when (parsedElement) {
            is JsonObject -> parsedElement
            is JsonPrimitive -> {
                runCatching {
                    val inner = parsedElement.content.trim()
                    if (inner.startsWith("{")) JSON.parseToJsonElement(inner).jsonObject else JsonObject(emptyMap())
                }.getOrDefault(JsonObject(emptyMap()))
            }
            else -> JsonObject(emptyMap())
        }

        return runCatchingCancellable {
            targetTool.dispatch(args)
        }.getOrElse { e ->
            Log.w(TAG, "Tool '$toolName' threw: ${e.message}")
            ToolResult(false, "Tool '$toolName' failed: ${e.message ?: e::class.simpleName}")
        }
    }

    private fun resolveTool(name: String): Tool? {
        val direct = tools.firstOrNull { (t, _) -> t.name == name }?.first
        if (direct != null) return direct

        val mcpTool = dynamicMcpTools[name]
        if (mcpTool != null) return mcpTool

        val normalized = name.lowercase().replace("-", "_").trim()
        val match = tools.firstOrNull { (t, _) ->
            val tNorm = t.name.lowercase().replace("-", "_")
            tNorm == normalized || tNorm.replace("_", "") == normalized.replace("_", "")
        }?.first
        if (match != null) return match

        // Common model hallucinations & alias mappings
        return when (normalized) {
            "duckduckgo", "duckduckgo_search", "web_search", "websearch", "internet_search" -> tools.firstOrNull {
                it.first.name == "web_search_duckduckgo"
            }?.first
            "wikipedia", "wikipedia_search", "wiki_search", "wiki_lookup" -> tools.firstOrNull {
                it.first.name == "wikipedia_lookup"
            }?.first
            "read_webpage", "fetch_webpage", "read_url", "fetch_url", "jina_reader", "jina", "webpage_reader", "browse_url" -> tools.firstOrNull {
                it.first.name == "read_webpage"
            }?.first
            "searxng", "searxng_search", "searx_search", "searx" -> tools.firstOrNull { it.first.name == "searxng_search" }?.first
            "arxiv", "arxiv_search", "paper_search", "research_paper", "search_papers" -> tools.firstOrNull {
                it.first.name == "arxiv_search"
            }?.first
            "weather", "get_weather", "weather_forecast", "weather_lookup", "check_weather" -> tools.firstOrNull {
                it.first.name == "get_weather"
            }?.first
            "ocr", "ocr_read", "read_screen", "screen_ocr" -> tools.firstOrNull { it.first.name == "ocr_read_screen" }?.first
            "battery", "battery_level", "battery_status", "device_info", "device_status", "system_info", "storage_usage", "storage_status", "device_stats", "check_battery", "ram_usage", "memory_usage" -> tools.firstOrNull {
                it.first.name == "device_stats"
            }?.first
            "notifications", "notification", "read_notifications", "check_notifications", "get_notifications", "active_notifications" -> tools.firstOrNull {
                it.first.name == "read_notifications"
            }?.first
            "autofill", "fill_form", "auto_fill" -> tools.firstOrNull { it.first.name == "auto_fill_form" }?.first
            "screenshot", "take_screenshot", "screen_capture" -> tools.firstOrNull {
                it.first.name == DeviceToolSchema.TOOL_NAME
            }?.first
            "launch_app", "open_app", "start_app" -> tools.firstOrNull { it.first.name == DeviceToolSchema.TOOL_NAME }?.first
            "open_url", "open_site", "open_website", "open_browser", "goto_url", "goto_site", "browse_site" -> tools.firstOrNull {
                it.first.name == "open_url"
            }?.first
            "click_element", "tap_element", "tap_by_text" -> tools.firstOrNull { it.first.name == "tap_element" }?.first
            "tap", "click" -> tools.firstOrNull { it.first.name == DeviceToolSchema.TOOL_NAME }?.first
            "done", "finish", "complete", "complete_task", "finish_task", "task_complete" -> tools.firstOrNull {
                it.first.name == DeviceToolSchema.TOOL_NAME
            }?.first
            "get_credential", "credential", "get_password", "get_credentials", "password", "saved_password" -> tools.firstOrNull {
                it.first.name == "get_credential"
            }?.first
            else -> null
        }
    }

    // ---- Tool definitions ----

    /**
     * All tools, paired with their owning skill ID (or null for always-on).
     * Order matters — device actions first (most common), then gallery, then
     * skills. The LLM sees them in this order in the tools array.
     */
    private val tools: List<Pair<Tool, String?>> = listOf(
        // Always-on tools (null skillId)
        DeviceActionTool() to null,
        TapElementTool() to null,
        ScrollToElementTool() to null,
        WaitForElementTool() to null,
        TapElementVisualTool() to null,
        FindElementsTool() to null,
        UndoLastActionTool() to null,
        SelectTextTool() to null,
        CopyToClipboardTool() to null,
        ReadClipboardTool() to null,
        // Credential vault tool (always-on — read stored app passwords/tokens securely)
        GetCredentialTool() to null,
        // Browser URL opener (always-on — the backbone of "open this site" tasks)
        OpenUrlTool() to null,
        // Device-status + notification readers (always-on — read battery,
        // storage, RAM, screen, network, and active notifications DIRECTLY,
        // without launching Settings or any other app)
        DeviceStatsTool() to null,
        ReadNotificationsTool() to null,
        // Gallery tools (gated behind media-mgmt or gallery-qa skill)
        GalleryRecentTool() to null,
        GallerySearchTool() to null,
        GallerySyncMemoryTool() to "gallery-qa",
        GalleryStageThemeTool() to "capcut-creator",
        // Clipboard / deep link tools (gated behind clipboard-to-shortcut skill)
        ClipboardReadTool() to "clipboard-to-shortcut",
        ClipboardSaveBookmarkTool() to "clipboard-to-shortcut",
        BookmarkListTool() to null,
        BookmarkLaunchTool() to null,
        // App launcher / search tool (gated behind app-search skill)
        AppSearchTool() to "app-search",
        // Scheduled automation tools (gated behind scheduled-automation skill)
        ScheduledAutomationTool() to "scheduled-automation",
        // Skill creation tool (gated behind skill-creator skill)
        SkillCreatorTool() to "skill-creator",
        TakePhotoTool() to null,
        // DuckDuckGo Web Search Tool (active when DuckDuckGo backend is selected)
        DuckDuckGoSearchTool() to "web-search",
        // Wikipedia Search & Article Reader Tool
        WikipediaLookupTool() to "web-search",
        // Jina Reader Webpage Content Extractor Tool
        ReadWebpageTool() to "web-search",
        // SearXNG Metasearch Engine Tool (active when SearXNG backend is selected)
        SearXngSearchTool() to "web-search",
        // ArXiv Academic Paper Search Tool
        ArxivSearchTool() to "research-arxiv",
        // Open-Meteo Weather Forecast Tool
        WeatherLookupTool() to "weather-forecast",
        RunMacroTool() to null,
        // OCR On-Screen Text Reader Tool
        OcrReadScreenTool() to "screen-reader",
        // Auto-Fill Form Fields Tool
        AutoFillFormTool() to "form-autofill",
    )

    // ---- get_credential tool (read stored app credentials from vault) ----

    private inner class GetCredentialTool : Tool {
        override val name = "get_credential"
        override val spec = ToolSpec(
            name = name,
            description = "Retrieve a stored credential for an app (username, password, token, pin). Only use when the app requires login and stored credentials are required.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "app": {
                      "type": "string",
                      "description": "App package name or app name (e.g. gmail, whatsapp, com.google.android.gm)"
                    },
                    "field": {
                      "type": "string",
                      "description": "Field name: username, password, email, token, pin"
                    }
                  },
                  "required": ["app", "field"],
                  "additionalProperties": false
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val app = args["app"]?.let {
                if (it is JsonPrimitive) it.contentOrNull else null
            }?.trim() ?: return ToolResult(false, "Parameter 'app' is required.")
            val field = args["field"]?.let {
                if (it is JsonPrimitive) it.contentOrNull else null
            }?.trim() ?: return ToolResult(false, "Parameter 'field' is required.")
            val value = credentialVault.get(app, field)
                ?: return ToolResult(false, "No stored credential found for app '$app' and field '$field'.")
            return ToolResult(
                success = true,
                content = "Credential retrieved for $app/$field.",
                data = buildJsonObject {
                    put("app", app)
                    put("field", field)
                    put("value", value)
                }
            )
        }
    }

    // ---- device_stats tool (direct system reads — no app opening) ----

    /**
     * Reads device status (battery, storage, RAM, screen, network) DIRECTLY
     * from system APIs. The model MUST prefer this over launching Settings:
     * opening Settings to "check the battery" navigates the device UI for
     * minutes and disturbs the user — this tool answers in one step with
     * zero screen changes.
     */
    private inner class DeviceStatsTool : Tool {
        override val name = "device_stats"
        override val spec = ToolSpec(
            name = name,
            description = "Read device status directly: battery level/charging, storage free/total, available RAM, screen on/off, network type. Use for 'check battery', 'how much storage is left', 'is the screen on', 'device status' — NEVER open the Settings app for these; this tool reads them in one step without changing the screen.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {},
                  "additionalProperties": false
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val stats = buildJsonObject {
                // ---- Battery (BatteryManager sticky broadcast — no permission) ----
                val battery = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (battery != null) {
                    val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    put("battery_percent", if (scale > 0) (level * 100f / scale).toInt() else level)
                    val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                    put("charging", plugged != 0)
                    put(
                        "charging_source",
                        when (plugged) {
                            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
                            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
                            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                            else -> "not_charging"
                        }
                    )
                    put("temperature_c", battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f)
                    put(
                        "health",
                        battery.getIntExtra(BatteryManager.EXTRA_HEALTH, -1).let {
                            when (it) {
                                BatteryManager.BATTERY_HEALTH_GOOD -> "good"
                                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheat"
                                BatteryManager.BATTERY_HEALTH_DEAD -> "dead"
                                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over_voltage"
                                BatteryManager.BATTERY_HEALTH_COLD -> "cold"
                                else -> "unknown"
                            }
                        }
                    )
                } else {
                    put("battery_percent", -1)
                    put("charging", false)
                }

                // ---- Storage (StatFs on data partitions) ----
                runCatching {
                    val data = android.os.StatFs(android.os.Environment.getDataDirectory().absolutePath)
                    val internalFree = data.availableBytes
                    val internalTotal = data.totalBytes
                    put("storage_internal_free_gb", round1(internalFree / 1073741824.0))
                    put("storage_internal_total_gb", round1(internalTotal / 1073741824.0))
                    put("storage_internal_used_percent", percentUsed(internalFree, internalTotal))
                }
                runCatching {
                    val extDir = android.os.Environment.getExternalStorageDirectory()
                    val ext = android.os.StatFs(extDir.absolutePath)
                    put("storage_external_free_gb", round1(ext.availableBytes / 1073741824.0))
                    put("storage_external_total_gb", round1(ext.totalBytes / 1073741824.0))
                }

                // ---- RAM (Runtime / ActivityManager.MemoryInfo) ----
                runCatching {
                    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                    val mem = android.app.ActivityManager.MemoryInfo()
                    am?.getMemoryInfo(mem)
                    put("ram_available_gb", round1(mem.availMem / 1073741824.0))
                    put("ram_total_gb", round1(mem.totalMem / 1073741824.0))
                    put("ram_low", mem.lowMemory)
                }

                // ---- Screen state ----
                runCatching {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
                    put("screen_on", pm?.isInteractive == true)
                }

                // ---- Network type ----
                runCatching {
                    val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                    val active = cm?.activeNetwork
                    val caps = if (active != null) cm.getNetworkCapabilities(active) else null
                    put(
                        "network",
                        when {
                            caps == null -> "none"
                            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                            else -> "other"
                        }
                    )
                }
            }
            return ToolResult(
                true,
                "Device status: ${stats.toString().replace("\"", "")}",
                stats,
            )
        }

        private fun round1(v: Double): Double = (v * 10).toInt() / 10.0
        private fun percentUsed(freeBytes: Long, totalBytes: Long): Int =
            if (totalBytes <= 0) 0 else ((totalBytes - freeBytes) * 100 / totalBytes).toInt()
    }

    // ---- read_notifications tool (no app opening) ----

    /**
     * Reads the currently active notifications via NotificationManager —
     * no NotificationListenerService permission needed (Android M+).
     * The model uses this for "what notifications do I have", "read my
     * notifications", morning briefings, etc. — instead of opening the
     * notification shade or any app.
     */
    private inner class ReadNotificationsTool : Tool {
        override val name = "read_notifications"
        override val spec = ToolSpec(
            name = name,
            description = "Read the currently active notifications on the device (app, title, text) without opening anything. Use for 'check my notifications', 'what notifications are pending', morning-briefing tasks. NOTE: only notifications still in the shade are visible; dismissed ones are gone.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "max": {"type": "integer", "description": "Max notifications to return (default 10)."}
                  }
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val max = (args["max"] as? JsonPrimitive)?.intOrNull ?: 10
            val active = runCatching {
                (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager)
                    ?.activeNotifications.orEmpty()
            }.getOrDefault(emptyArray())
            if (active.isEmpty()) {
                return ToolResult(
                    true,
                    "No active notifications on the device right now.",
                    buildJsonObject { put("count", 0) },
                )
            }
            val list = buildJsonObject {
                put("count", active.size)
                active.take(max.coerceAtLeast(1)).forEachIndexed { i, status ->
                    put(
                        "n$i",
                        buildJsonObject {
                            put("app", status.packageName)
                            status.notification?.let { n ->
                                n.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()
                                    ?.take(80)?.let { put("title", it) }
                                n.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
                                    ?.take(200)?.let { put("text", it) }
                                put("posted_seconds_ago", (System.currentTimeMillis() - status.postTime) / 1000)
                            }
                        }
                    )
                }
            }
            return ToolResult(
                true,
                "${active.size} active notification(s)${if (active.size > max) " (showing first $max)" else ""}:\n" +
                    list.toString().replace("\"", ""),
                list,
            )
        }
    }

    // ---- open_url tool (open a website in the default browser) ----

    /**
     * Opens a URL in the device's default browser via an ACTION_VIEW intent.
     * Works without the accessibility service. This is the direct tool for
     * "open this site / this website / this link" requests — the model no
     * longer needs to chain launch(chrome) + type(url) + enter.
     */
    private inner class OpenUrlTool : Tool {
        override val name = "open_url"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Open a website URL in the default browser. Use for requests like 'open this site', 'open example.com', 'go to https://...'. The page opens on the device — combine with wait_for_element / tap_element / type to interact with it afterwards.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "url": {"type": "string", "description": "The full http(s) URL to open (e.g. 'https://example.com')."}
                  },
                  "required": ["url"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val url = (args["url"] as? JsonPrimitive)?.contentOrNull
                ?: (args["link"] as? JsonPrimitive)?.contentOrNull
                ?: (args["site"] as? JsonPrimitive)?.contentOrNull
                ?: (args["website"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'url' parameter is required (the http(s) URL to open).")
            val ok = runCatchingCancellable { scheduler.openUrl(url) }.getOrDefault(false)
            return if (ok) {
                ToolResult(
                    true,
                    "ok: opened $url in the browser.",
                    buildJsonObject {
                        put("url", url)
                        put("success", true)
                    }
                )
            } else {
                val reason = scheduler.lastDispatchFailure()
                    ?: "no app can handle this URL"
                ToolResult(false, "error: $reason")
            }
        }
    }

    // ---- device_action tool (Hermes structured schema) ----

    /**
     * Hermes-style structured `device_action` tool.
     *
     * Dispatches validated JSON payloads (`action`, `x`, `y`, `text`, etc.)
     * to the underlying [DeviceScheduler]. Handles all low-level device
     * actions: tap, swipe, type, launch, back, home, screenshot.
     *
     * Returns a [ToolResult] with success/failure + a diagnostic message that
     * tells the LLM exactly what happened (e.g. "tap(540,1200) completed" or
     * "error: accessibility service not connected — tell the user to enable it").
     */
    private inner class DeviceActionTool : Tool {
        override val name = DeviceToolSchema.TOOL_NAME
        override val modifiesScreen = true
        override val spec = DeviceToolSchema.SPEC

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val normalizedArgs = if (!args.containsKey("action")) {
                buildJsonObject {
                    args.forEach { (k, v) -> put(k, v) }
                    when {
                        // DONE-BOOLEAN FIX: {"done": true} / {"finished": true} /
                        // {"completed": true} without an "action" key means task
                        // completion. The old `when` fell through to the
                        // screenshot default, so a model signalling completion
                        // with a bare boolean dispatched a screenshot instead.
                        (args["done"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() == true ||
                            (args["finished"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() == true ||
                            (args["completed"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() == true -> {
                            put("action", "done")
                        }
                        args.containsKey("package") || args.containsKey("packageName") || args.containsKey("app") -> {
                            put("action", "launch")
                            if (!args.containsKey("packageName")) {
                                val pkg = (args["package"] as? JsonPrimitive)?.contentOrNull
                                    ?: (args["app"] as? JsonPrimitive)?.contentOrNull
                                if (pkg != null) put("packageName", pkg)
                            }
                        }
                        args.containsKey("x") && args.containsKey("y") -> put("action", "tap")
                        args.containsKey("direction") -> put("action", "scroll")
                        args.containsKey("text") -> put("action", "type")
                        else -> put("action", "screenshot")
                    }
                }
            } else {
                args
            }

            val argsJson = JSON.encodeToString(JsonObject.serializer(), normalizedArgs)
            val parsed = DeviceToolSchema.parse(argsJson)
            if (!parsed.valid && !parsed.done) {
                return ToolResult(false, "error: ${parsed.error ?: "invalid tool arguments"}")
            }
            if (parsed.done) {
                return ToolResult(
                    true,
                    "Task marked as complete.",
                    buildJsonObject {
                        put("done", true)
                        put("thought", parsed.thought)
                    }
                )
            }
            val action = parsed.action ?: return ToolResult(false, "error: no action parsed from arguments.")
            val ok = runCatchingCancellable { scheduler.dispatch(action) }.getOrDefault(false)
            val content = when {
                ok -> "ok: ${DeviceToolSchema.toActionLine(action)} executed successfully."
                scheduler.boundService == null ->
                    "error: accessibility service not connected. " +
                        "Tell the user to enable it: Settings → Accessibility → Manticlaw → On. " +
                        "Note: launch() works without the service, but tap/swipe/scroll/type require it."
                else -> {
                    val reason = scheduler.lastDispatchFailure()
                        ?: "dispatch failed (service connected but action rejected)"
                    "error: $reason. Try a different coordinate or approach."
                }
            }
            return ToolResult(
                ok,
                content,
                buildJsonObject {
                    put("action", DeviceToolSchema.toActionLine(action) ?: action.toString())
                    put("success", ok)
                    put("x", (normalizedArgs["x"] as? JsonPrimitive)?.lenientInt() ?: -1)
                    put("y", (normalizedArgs["y"] as? JsonPrimitive)?.lenientInt() ?: -1)
                }
            )
        }
    }

    // ---- tap_element tool (text/description-based tap — no coordinates needed) ----

    private inner class TapElementTool : Tool {
        override val name = "tap_element"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Tap a UI element by its text or description — no coordinates needed. PREFERRED over tap(x,y) for buttons/links/labels. Searches the accessibility tree for the matching element and clicks it. Use the exact text or description you see in the screen observation (e.g. 'Search', 'OK', 'Cancel', 'Send'). If several elements share the same text, the call fails and lists the candidates — retry with 'index' (1-based, in the listed order).",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "text": {"type": "string", "description": "The text or content description of the element to tap (e.g. 'Search', 'OK', 'Shutter'). Case-insensitive, supports partial matches."},
                    "index": {"type": "integer", "description": "1-based position among the candidates listed in a previous ambiguous result. Omit unless disambiguating."},
                    "x": {"type": "integer", "description": "X coordinate as fallback if text is not provided."},
                    "y": {"type": "integer", "description": "Y coordinate as fallback if text is not provided."}
                  },
                  "required": ["text"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val text = (args["text"] as? JsonPrimitive)?.contentOrNull
                ?: (args["element"] as? JsonPrimitive)?.contentOrNull
                ?: (args["name"] as? JsonPrimitive)?.contentOrNull
                ?: (args["target"] as? JsonPrimitive)?.contentOrNull
                ?: (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["description"] as? JsonPrimitive)?.contentOrNull
                ?: (args["label"] as? JsonPrimitive)?.contentOrNull
            if (text.isNullOrBlank()) {
                val x = (args["x"] as? JsonPrimitive)?.lenientInt()
                val y = (args["y"] as? JsonPrimitive)?.lenientInt()
                if (x != null && y != null) {
                    val ok = runCatchingCancellable { scheduler.dispatch(DeviceAction.Tap(x, y)) }.getOrDefault(false)
                    return ToolResult(
                        ok,
                        if (ok) "ok: tap($x,$y) executed successfully." else "error: failed to tap ($x,$y)"
                    )
                }
                return ToolResult(
                    false,
                    "error: 'text' parameter is required (the visible text of the element to tap)."
                )
            }
            // Step 1: try text/content-description match (index disambiguates
            // repeated labels; the executor lists candidates on ambiguity).
            val index = (args["index"] as? JsonPrimitive)?.lenientInt()
            var ok = runCatchingCancellable { scheduler.tapElementByText(text, index) }.getOrDefault(false)
            // Preserve the FIRST attempt's precise reason (e.g. the ambiguity
            // candidate list) — the profile fallback below overwrites the
            // scheduler's failure field with its own generic one.
            val firstAttemptReason = if (!ok) scheduler.lastDispatchFailure() else null
            // Step 2: APP-SPECIFIC SKILL PROFILE fallback — if text match failed
            // and the foreground app has a skill profile (e.g. camera apps),
            // try matching known view IDs for this package.
            if (!ok && index == null) {
                val pkg = scheduler.foregroundPackage()
                if (pkg != null && appProfiles.hasProfile(pkg)) {
                    val viewIds = appProfiles.viewIdsFor(pkg, text.lowercase())
                    for (viewId in viewIds) {
                        ok = runCatchingCancellable { scheduler.tapElementByText(viewId) }.getOrDefault(false)
                        if (ok) break
                    }
                }
            }
            val content = if (ok) {
                "ok: tapped element matching '$text'."
            } else {
                if (scheduler.boundService == null) {
                    "error: accessibility service not connected. Tell the user to enable it: Settings → Accessibility → Manticlaw → On."
                } else {
                    // Prefer the executor's precise reason (ambiguous
                    // candidates with positions, index out of range, ...).
                    val reason = scheduler.lastDispatchFailure() ?: firstAttemptReason
                    if (!reason.isNullOrBlank()) {
                        "error: $reason"
                    } else {
                        "error: no element matching '$text' was found on the current screen. Check the screen observation for the exact text, or try tap_element_visual with a description, or tap(x,y) with coordinates from the TAP:(x,y) hints."
                    }
                }
            }
            return ToolResult(
                ok,
                content,
                buildJsonObject {
                    put("query", text)
                    put("success", ok)
                }
            )
        }
    }

    // ---- scroll_to_element tool (container-aware targeted scrolling) ----

    /**
     * Scrolls the RIGHT container (the element's nearest scrollable ancestor)
     * until the labeled element is visible — unlike blind center flings this
     * works on nested lists, horizontal pagers and small scroll areas.
     */
    private inner class ScrollToElementTool : Tool {
        override val name = "scroll_to_element"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Scroll until an element with the given text/description becomes visible, then stop. Use this instead of repeated scroll actions whenever you know the label you're looking for (a list item, a settings row) — it scrolls the containing list, including nested and horizontal ones, and reports failure when the end of the list is reached.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "text": {"type": "string", "description": "Text or content description of the element to bring into view."},
                    "direction": {"type": "string", "enum": ["down","up","left","right"], "description": "Direction to search in. Default 'down'."},
                    "max_swipes": {"type": "integer", "description": "Maximum scroll attempts before giving up. Default 8."}
                  },
                  "required": ["text"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val text = (args["text"] as? JsonPrimitive)?.contentOrNull
                ?: (args["element"] as? JsonPrimitive)?.contentOrNull
                ?: (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["target"] as? JsonPrimitive)?.contentOrNull
                ?: (args["label"] as? JsonPrimitive)?.contentOrNull
            if (text.isNullOrBlank()) {
                return ToolResult(false, "error: 'text' parameter is required.")
            }
            val direction = (args["direction"] as? JsonPrimitive)?.contentOrNull ?: "down"
            val maxSwipes = (args["max_swipes"] as? JsonPrimitive)?.lenientInt()
                ?: (args["maxSwipes"] as? JsonPrimitive)?.lenientInt()
                ?: 8
            val ok = runCatchingCancellable {
                scheduler.scrollToElement(text, direction, maxSwipes)
            }.getOrDefault(false)
            val content = if (ok) {
                "ok: '$text' is now visible on screen."
            } else {
                "error: could not bring '$text' into view after $maxSwipes scroll attempts — it may not exist on this screen, or the container reached its edge. Re-observe the screen and consider a different route."
            }
            return ToolResult(ok, content, buildJsonObject { put("query", text) })
        }
    }

    // ---- wait_for_element tool (polls until an element appears) ----

    /**
     * Wait for a UI element matching the given text/description to appear on
     * screen. Polls the accessibility tree every 500ms up to [timeoutSeconds].
     * Essential for slow-loading apps where the element isn't present
     * immediately after a launch or navigation.
     *
     * Returns success if the element was found within the timeout, failure
     * otherwise. The LLM can use this before calling tap_element to ensure
     * the target is present.
     */
    private inner class WaitForElementTool : Tool {
        override val name = "wait_for_element"
        override val spec = ToolSpec(
            name = name,
            description = "Wait for a UI element (by text/description) to appear on screen. Polls every 500ms. Use this after launching an app or navigating, before tapping an element that may not be loaded yet.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "text": {"type": "string", "description": "Text or content description to wait for (case-insensitive, partial match)."},
                    "timeoutSeconds": {"type": "integer", "description": "Max seconds to wait. Default 10, max 30."}
                  },
                  "required": ["text"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val text = (args["text"] as? JsonPrimitive)?.contentOrNull
                ?: (args["element"] as? JsonPrimitive)?.contentOrNull
                ?: (args["name"] as? JsonPrimitive)?.contentOrNull
                ?: (args["target"] as? JsonPrimitive)?.contentOrNull
                ?: (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["description"] as? JsonPrimitive)?.contentOrNull
                ?: (args["label"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'text' parameter is required.")
            val timeoutSec = ((args["timeoutSeconds"] as? JsonPrimitive)?.intOrNull ?: 10).coerceIn(1, 30)
            val deadline = System.currentTimeMillis() + timeoutSec * 1000L
            var found = false
            while (System.currentTimeMillis() < deadline) {
                // Only CHECK if the element exists — do NOT click it (that's
                // tap_element's job). We just wait for it to appear.
                if (scheduler.elementExists(text)) {
                    found = true
                    break
                }
                kotlinx.coroutines.delay(500)
            }
            return if (found) {
                ToolResult(
                    true,
                    "Element '$text' appeared on screen.",
                    buildJsonObject {
                        put("found", true)
                        put("text", text)
                    }
                )
            } else {
                ToolResult(
                    false,
                    "Element '$text' did not appear within ${timeoutSec}s. The app may be slow to load or the text may not match.",
                    buildJsonObject {
                        put("found", false)
                        put("text", text)
                    }
                )
            }
        }
    }

    // ---- tap_element_visual tool (VLM-based — for when the a11y tree is empty) ----

    /**
     * VLM-based tap: takes a screenshot, sends it to the vision model, and
     * asks "where is the element described as X? Return x,y coordinates."
     * Used when the accessibility tree is empty (camera apps, games, custom
     * views with no a11y nodes) — the text-based tap_element can't find
     * anything because there are no nodes to search.
     *
     * Requires a VLM API key to be configured. Falls back gracefully with
     * a clear error message if no VLM is available.
     */
    private inner class TapElementVisualTool : Tool {
        override val name = "tap_element_visual"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Tap a UI element using vision (VLM). Takes a screenshot, asks the vision model to locate the element by description, and taps the returned coordinates. Use this when the accessibility tree is empty (camera apps, games, custom views) and tap_element can't find the element.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "description": {"type": "string", "description": "Natural-language description of the element to tap (e.g. 'shutter button', 'red send button', 'search bar at the top')."}
                  },
                  "required": ["description"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val description = (args["description"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'description' parameter is required.")
            // Delegate to the scheduler's VLM-based tap, passing the injected VLM client.
            val result = runCatchingCancellable {
                scheduler.tapElementVisual(description, vlm)
            }.getOrDefault(false)
            return if (result) {
                ToolResult(true, "Tapped element matching '$description' via vision.")
            } else {
                ToolResult(
                    false,
                    "Could not find or tap '$description' via vision. The VLM may not be configured (check Settings for a VLM API key), or the element wasn't visible on screen."
                )
            }
        }
    }

    // ---- select_text tool ----

    /**
     * Select text in a focused or specified editable field. Uses the
     * accessibility API's ACTION_SET_SELECTION to select a character range.
     */
    private inner class SelectTextTool : Tool {
        override val name = "select_text"
        override val spec = ToolSpec(
            name = name,
            description = "Select text in the focused editable field. Uses start/end character indices. After selecting, use copy_to_clipboard to copy.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "start": {"type": "integer", "description": "Start character index (0-based)."},
                    "end": {"type": "integer", "description": "End character index (exclusive)."}
                  },
                  "required": ["start", "end"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val start = (args["start"] as? JsonPrimitive)?.lenientInt()
                ?: return ToolResult(false, "error: 'start' is required.")
            val end = (args["end"] as? JsonPrimitive)?.lenientInt()
                ?: return ToolResult(false, "error: 'end' is required.")
            val ok = scheduler.selectText(start, end)
            return if (ok) {
                ToolResult(true, "Selected text from char $start to $end.")
            } else {
                ToolResult(false, "Failed to select text. Ensure an editable field is focused.")
            }
        }
    }

    // ---- copy_to_clipboard tool ----

    /**
     * Copy the current selection (or all text in the focused field) to the
     * system clipboard via ACTION_COPY.
     */
    private inner class CopyToClipboardTool : Tool {
        override val name = "copy_to_clipboard"
        override val spec = ToolSpec(
            name = name,
            description = "Copy the current text selection to the system clipboard. Select text first with select_text, or if no selection exists, copies all text in the focused field.",
            parametersSchema = """{"type": "object"}""".trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val ok = scheduler.copySelection()
            return if (ok) {
                ToolResult(true, "Copied selection to clipboard.")
            } else {
                ToolResult(false, "Failed to copy. Ensure text is selected in an editable field.")
            }
        }
    }

    // ---- read_clipboard tool ----

    /**
     * Read the current clipboard content. Returns the text and whether it's a URL.
     */
    private inner class ReadClipboardTool : Tool {
        override val name = "read_clipboard"
        override val spec = ToolSpec(
            name = name,
            description = "Read the current system clipboard content. Returns the text and whether it's a URL.",
            parametersSchema = """{"type": "object"}""".trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val text = scheduler.readClipboard()
            return if (text != null) {
                ToolResult(
                    true,
                    "Clipboard contains: $text",
                    buildJsonObject {
                        put("text", text)
                        put("isUrl", text.startsWith("http://") || text.startsWith("https://") || text.contains("://"))
                    }
                )
            } else {
                ToolResult(
                    true,
                    "Clipboard is empty or not accessible.",
                    buildJsonObject {
                        put("text", "")
                        put("isUrl", false)
                    }
                )
            }
        }
    }

    // ---- find_elements tool (returns all matching elements) ----

    /**
     * Find ALL UI elements matching a text/description query. Returns each
     * element's text, bounds, center coordinates (TAP target), and whether
     * it's clickable/editable/scrollable. Use this when multiple elements
     * match and you need to choose the right one (e.g. multiple "OK" buttons
     * in different dialogs).
     */
    private inner class FindElementsTool : Tool {
        override val name = "find_elements"
        override val spec = ToolSpec(
            name = name,
            description = "Find ALL UI elements matching a text/description query. Returns each element's text, bounds, TAP coordinates, and clickability. Use when multiple elements match and you need to choose the right one.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "text": {"type": "string", "description": "Text or content description to search for (case-insensitive, partial match)."}
                  },
                  "required": ["text"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val text = (args["text"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'text' parameter is required.")
            val elements = runCatchingCancellable { scheduler.findAllElements(text) }.getOrDefault(emptyList())
            if (elements.isEmpty()) {
                return ToolResult(
                    true,
                    "No elements matching '$text' found.",
                    buildJsonObject {
                        put("count", 0)
                        put("elements", JsonArray(emptyList()))
                    }
                )
            }
            val arr = JsonArray(
                elements.map { e ->
                    buildJsonObject {
                        put("text", e.text)
                        put("description", e.contentDescription)
                        put("viewId", e.viewId)
                        put("clickable", e.isClickable)
                        put("editable", e.isEditable)
                        put("scrollable", e.isScrollable)
                        put("centerX", e.centerX)
                        put("centerY", e.centerY)
                        put("bounds", JsonArray(e.bounds.map { JsonPrimitive(it) }))
                        put("tapHint", "TAP:(${e.centerX},${e.centerY})")
                    }
                }
            )
            return ToolResult(
                true,
                "Found ${elements.size} elements matching '$text'.",
                buildJsonObject {
                    put("count", elements.size)
                    put("elements", arr)
                }
            )
        }
    }

    // ---- undo_last_action tool ----

    /**
     * Undo the last action by pressing BACK. Dismisses dialogs, closes
     * keyboards, navigates to the previous screen. Use when the agent made
     * a mistake (wrong tap, wrong navigation) and needs to revert.
     */
    private inner class UndoLastActionTool : Tool {
        override val name = "undo_last_action"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Undo the last action by pressing BACK. Dismisses dialogs, closes keyboards, navigates back. Use when you made a mistake and need to revert to the previous screen state.",
            parametersSchema = """{"type": "object"}""".trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val ok = runCatchingCancellable { scheduler.undoLastAction() }.getOrDefault(false)
            return if (ok) {
                ToolResult(true, "Undo: pressed BACK to revert the last action.")
            } else {
                ToolResult(
                    false,
                    "Undo failed: could not press BACK or HOME. The accessibility service may be disconnected."
                )
            }
        }
    }

    // ---- Gallery tools ----

    /**
     * Get the N most recent photos. Returns structured data with each photo's
     * name, date, bucket (camera roll / screenshots / etc.), and dimensions —
     * enough for the LLM to answer "what photos did I take today?" without
     * needing the actual image bytes.
     */
    private inner class GalleryRecentTool : Tool {
        override val name = "gallery_recent"
        override val spec = ToolSpec(
            name = name,
            description = "Get the most recent photos from the device gallery. Returns photo metadata (name, date, bucket, dimensions) — not the image bytes. Use this to answer questions about recent photos.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "limit": {"type": "integer", "description": "Max photos to return (1-100). Default 20."}
                  }
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val limit = (args["limit"] as? JsonPrimitive)?.lenientInt() ?: 20
            val clampedLimit = limit.coerceIn(1, 100)
            val result = gallery.recentResult(clampedLimit)
            return when (result) {
                is GalleryScanner.GalleryResult.Ok -> {
                    val photos = result.photos
                    if (photos.isEmpty()) {
                        ToolResult(
                            true,
                            "No photos found in the gallery.",
                            buildJsonObject {
                                put("count", 0)
                                put("photos", JsonArray(emptyList()))
                            }
                        )
                    } else {
                        ToolResult(true, "Found ${photos.size} recent photos.", photosToJson(photos))
                    }
                }
                is GalleryScanner.GalleryResult.NoPermission ->
                    ToolResult(false, "Gallery permission not granted. Ask the user to grant media access in Settings.")
                is GalleryScanner.GalleryResult.Error ->
                    ToolResult(false, "Gallery query failed (internal error). Try again or use a different approach.")
            }
        }
    }

    /**
     * Search the gallery by filename or bucket name. Returns matching photos
     * with full metadata so the LLM can reason over the results.
     */
    private inner class GallerySearchTool : Tool {
        override val name = "gallery_search"
        override val spec = ToolSpec(
            name = name,
            description = "Search the device gallery by filename or album name. Returns matching photos with metadata. Use this to find specific photos.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "query": {"type": "string", "description": "Search query (matches filename or album/bucket name)."},
                    "limit": {"type": "integer", "description": "Max results (1-100). Default 50."}
                  },
                  "required": ["query"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val query = (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["q"] as? JsonPrimitive)?.contentOrNull
                ?: (args["search"] as? JsonPrimitive)?.contentOrNull
                ?: (args["name"] as? JsonPrimitive)?.contentOrNull
                ?: (args["album"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'query' parameter is required.")
            val limit = (args["limit"] as? JsonPrimitive)?.lenientInt() ?: 50
            val result = gallery.searchResult(query, limit.coerceIn(1, 100))
            return when (result) {
                is GalleryScanner.GalleryResult.Ok -> {
                    val photos = result.photos
                    ToolResult(
                        true,
                        "Search for '$query' found ${photos.size} photos.",
                        buildJsonObject {
                            put("query", query)
                            put("count", photos.size)
                            put("photos", photosToJsonArray(photos))
                        }
                    )
                }
                is GalleryScanner.GalleryResult.NoPermission ->
                    ToolResult(false, "Gallery permission not granted. Ask the user to grant media access.")
                is GalleryScanner.GalleryResult.Error ->
                    ToolResult(false, "Gallery search failed (internal error).")
            }
        }
    }

    /**
     * Sync recent photos into long-term memory (the gallery-qa skill).
     * Returns the count of photos scanned and the buckets discovered.
     */
    private inner class GallerySyncMemoryTool : Tool {
        override val name = "gallery_sync_memory"
        override val spec = ToolSpec(
            name = name,
            description = "Scan recent photos into long-term memory. Creates memory entries summarizing what photos exist. Use before answering questions about photo history.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "count": {"type": "integer", "description": "Number of recent photos to scan (1-100). Default 20."}
                  }
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val count = (args["count"] as? JsonPrimitive)?.lenientInt() ?: 20
            val scanned = gallery.syncMemory(count.coerceIn(1, 100))
            return ToolResult(
                true,
                "Scanned $scanned photos into memory.",
                buildJsonObject {
                    put("scanned", scanned)
                }
            )
        }
    }

    /**
     * Stage photos matching a theme keyword for video creation (capcut skill).
     */
    private inner class GalleryStageThemeTool : Tool {
        override val name = "gallery_stage_theme"
        override val spec = ToolSpec(
            name = name,
            description = "Filter gallery photos by theme keyword and stage them for video creation. Returns the staged photo URIs.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "theme": {"type": "string", "description": "Theme keyword to filter by (e.g. 'beach', 'sunset')."},
                    "limit": {"type": "integer", "description": "Max photos to stage (1-50). Default 30."}
                  },
                  "required": ["theme"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val theme = (args["theme"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'theme' parameter is required.")
            val limit = (args["limit"] as? JsonPrimitive)?.lenientInt() ?: 30
            val uris = gallery.stageForTheme(theme, limit.coerceIn(1, 50))
            return ToolResult(
                true,
                "Staged ${uris.size} photos for theme '$theme'.",
                buildJsonObject {
                    put("theme", theme)
                    put("staged", uris.size)
                    put("uris", JsonArray(uris.map { JsonPrimitive(it.toString()) }))
                }
            )
        }
    }

    // ---- Clipboard & bookmark tools ----

    /**
     * Read the clipboard. Returns the clipboard text and whether it looks like a URL.
     */
    private inner class ClipboardReadTool : Tool {
        override val name = "clipboard_read"
        override val spec = ToolSpec(
            name = name,
            description = "Read the current clipboard content. Returns the text and whether it's a URL.",
            parametersSchema = """{"type": "object"}""".trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val url = deepLinks.readClipboardUrl()
            return if (url != null) {
                ToolResult(
                    true,
                    "Clipboard contains a URL: $url",
                    buildJsonObject {
                        put("text", url)
                        put("isUrl", true)
                    }
                )
            } else {
                // readClipboardUrl returns null for non-URLs; we can still report that
                ToolResult(
                    true,
                    "Clipboard does not contain a URL (or is empty).",
                    buildJsonObject {
                        put("isUrl", false)
                    }
                )
            }
        }
    }

    /**
     * Save the clipboard URL as a named bookmark.
     */
    private inner class ClipboardSaveBookmarkTool : Tool {
        override val name = "clipboard_save_bookmark"
        override val spec = ToolSpec(
            name = name,
            description = "Save the clipboard URL as a named bookmark for quick launch later. The URL must already be on the clipboard.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "name": {"type": "string", "description": "Bookmark name (e.g. 'Amazon quick link')."}
                  },
                  "required": ["name"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val name = (args["name"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'name' parameter is required.")
            val url = deepLinks.readClipboardUrl()
                ?: return ToolResult(false, "Clipboard doesn't contain a URL. Ask the user to copy a URL first.")
            val id = deepLinks.saveBookmark(name, url)
            return ToolResult(
                true,
                "Saved bookmark '$name' (id: $id) for URL: $url",
                buildJsonObject {
                    put("bookmarkId", id)
                    put("name", name)
                    put("url", url)
                }
            )
        }
    }

    /**
     * List all saved bookmarks.
     */
    private inner class BookmarkListTool : Tool {
        override val name = "bookmark_list"
        override val spec = ToolSpec(
            name = name,
            description = "List all saved bookmarks. Returns each bookmark's id, name, and URL.",
            parametersSchema = """{"type": "object"}""".trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val bookmarks = deepLinks.listBookmarks()
            return ToolResult(
                true,
                "Found ${bookmarks.size} bookmarks.",
                buildJsonObject {
                    put("count", bookmarks.size)
                    put(
                        "bookmarks",
                        JsonArray(
                            bookmarks.map { b ->
                                buildJsonObject {
                                    put("id", b.id)
                                    put("name", b.name)
                                    put("url", b.uri)
                                }
                            }
                        )
                    )
                }
            )
        }
    }

    /**
     * Launch a bookmark by name (whole-word match).
     */
    private inner class BookmarkLaunchTool : Tool {
        override val name = "bookmark_launch"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Launch a saved bookmark by name. Matches the bookmark name as a whole word in the phrase.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "name": {"type": "string", "description": "Bookmark name or phrase containing it (e.g. 'Amazon' or 'open Amazon')."}
                  },
                  "required": ["name"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val name = (args["name"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'name' parameter is required.")
            val ok = deepLinks.launchByPhrase(name)
            return if (ok) {
                ToolResult(true, "Launched bookmark matching '$name'.")
            } else {
                ToolResult(false, "No bookmark matched '$name'. Use bookmark_list to see available bookmarks.")
            }
        }
    }

    // ---- App search tool ----

    /**
     * Launch an app and indicate the next step (tap search bar + type query).
     * This is a composite tool: it launches the app via DeviceScheduler, then
     * returns a hint that the agent should tap the search bar and type.
     */
    private inner class AppSearchTool : Tool {
        override val name = "app_search"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Launch an app to search within it. Launches the app; the agent then taps the search bar and types the query in subsequent steps. Use for any 'search X in app Y' request.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "package": {"type": "string", "description": "App to open — app NAME like 'reddit', 'youtube', 'camera' (auto-resolved) or package name like com.reddit.frontpage. Use 'com.android.chrome' for browser."},
                    "query": {"type": "string", "description": "Search query to type into the app's search bar."}
                  },
                  "required": ["package", "query"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val pkg = (args["package"] as? JsonPrimitive)?.contentOrNull
                ?: (args["app"] as? JsonPrimitive)?.contentOrNull
                ?: (args["app_name"] as? JsonPrimitive)?.contentOrNull
                ?: (args["packageName"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'package' parameter is required.")
            val query = (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["text"] as? JsonPrimitive)?.contentOrNull
                ?: (args["search"] as? JsonPrimitive)?.contentOrNull
                ?: (args["search_query"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'query' parameter is required.")
            val launched = runCatchingCancellable { scheduler.dispatch(DeviceAction.Launch(pkg)) }.getOrDefault(false)
            return if (launched) {
                ToolResult(
                    true,
                    "Launched $pkg. Next: observe the screen, tap the search bar, and type '$query'.",
                    buildJsonObject {
                        put("package", pkg)
                        put("query", query)
                        put("launched", true)
                        put("nextStep", "tap_search_bar_and_type")
                    }
                )
            } else {
                ToolResult(
                    false,
                    "Failed to launch $pkg. Check the package name or use the browser (com.android.chrome)."
                )
            }
        }
    }

    // ---- Scheduled automation tool ----

    /**
     * Schedule an automation task (interval or weekly).
     */
    private inner class ScheduledAutomationTool : Tool {
        override val name = "scheduled_automation"
        override val spec = ToolSpec(
            name = name,
            description = "Schedule a recurring automation task. Creates a WorkManager periodic task that runs the given prompt on schedule.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "scheduleType": {"type": "string", "enum": ["interval", "weekly"], "description": "Type of schedule."},
                    "intervalMinutes": {"type": "integer", "description": "For interval type: minutes between runs (min 15)."},
                    "weekday": {"type": "string", "enum": ["Sun","Mon","Tue","Wed","Thu","Fri","Sat"], "description": "For weekly type: day of week."},
                    "time": {"type": "string", "description": "For weekly type: time in HH:mm format (24h, e.g. '10:00')."},
                    "prompt": {"type": "string", "description": "The prompt to run at each scheduled time."}
                  },
                  "required": ["scheduleType", "prompt"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val scheduleType = (args["scheduleType"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'scheduleType' is required (interval or weekly).")
            val prompt = (args["prompt"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'prompt' is required.")

            val ok = when (scheduleType.lowercase()) {
                "interval" -> {
                    val minutes = (args["intervalMinutes"] as? JsonPrimitive)?.intOrNull?.toLong()
                        ?: return ToolResult(false, "error: 'intervalMinutes' required for interval type.")
                    if (minutes < 15) return ToolResult(false, "error: intervalMinutes must be >= 15.")
                    runCatching {
                        com.manticlaw.app.cron.ScheduledTaskWorker.scheduleInterval(
                            ctx,
                            UUID.randomUUID().toString(),
                            "Agent-created interval",
                            prompt,
                            minutes,
                        )
                        true
                    }.getOrDefault(false)
                }
                "weekly" -> {
                    val dayName = (args["weekday"] as? JsonPrimitive)?.contentOrNull
                        ?: return ToolResult(false, "error: 'weekday' required for weekly type.")
                    val time = (args["time"] as? JsonPrimitive)?.contentOrNull
                        ?: return ToolResult(false, "error: 'time' required for weekly type (HH:mm).")
                    val dayMap = mapOf(
                        "Sun" to 1,
                        "Mon" to 2,
                        "Tue" to 3,
                        "Wed" to 4,
                        "Thu" to 5,
                        "Fri" to 6,
                        "Sat" to 7,
                    )
                    val day = dayMap[dayName]
                        ?: return ToolResult(false, "error: unknown weekday '$dayName'. Use Sun/Mon/Tue/Wed/Thu/Fri/Sat.")
                    runCatching {
                        com.manticlaw.app.cron.ScheduledTaskWorker.scheduleWeekly(
                            ctx,
                            UUID.randomUUID().toString(),
                            "Agent-created weekly",
                            prompt,
                            setOf(day),
                            time,
                        )
                        true
                    }.getOrDefault(false)
                }
                else -> return ToolResult(
                    false,
                    "error: unknown scheduleType '$scheduleType'. Use 'interval' or 'weekly'."
                )
            }
            return if (ok) {
                ToolResult(
                    true,
                    "Scheduled automation created: $scheduleType → '$prompt'",
                    buildJsonObject {
                        put("scheduleType", scheduleType)
                        put("prompt", prompt)
                        put("created", true)
                    }
                )
            } else {
                ToolResult(false, "Failed to create scheduled automation. Check WorkManager logs.")
            }
        }
    }

    // ---- Skill creator tool ----

    /**
     * Create a new skill from a natural-language description. Uses the LLM
     * (via a nested call) to draft a SKILL.md, then persists it.
     *
     * Note: this tool needs access to the LLM client to draft the skill. We
     * inject it lazily via a callback to avoid a circular dependency
     * (AgenticToolRegistry is injected into AgentLoop which holds the LLM).
     * The AgentLoop sets [skillDraftCallback] before the loop starts.
     */
    private inner class SkillCreatorTool : Tool {
        override val name = "skill_creator"
        override val spec = ToolSpec(
            name = name,
            description = "Create a new skill from a natural-language description. Drafts a SKILL.md using the LLM and saves it. The skill becomes available immediately.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "description": {"type": "string", "description": "Natural-language description of what the skill should do."}
                  },
                  "required": ["description"]
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val description = (args["description"] as? JsonPrimitive)?.contentOrNull
                ?: return ToolResult(false, "error: 'description' is required.")
            val callback = skillDraftCallback
                ?: return ToolResult(false, "Skill drafting is not available (no LLM callback set).")
            // runCatchingCancellable so user-stop / step timeouts propagate
            // instead of being swallowed and converted into a tool error.
            return runCatchingCancellable {
                withTimeout(30_000L) { callback(description) }
            }.getOrElse { e ->
                ToolResult(false, "Skill creation failed: ${e.message}")
            }
        }
    }

    /**
     * Callback set by [AgentLoop] to let the skill_creator tool draft a SKILL.md
     * via the LLM. Returns a [ToolResult] describing the outcome.
     */
    @Volatile
    var skillDraftCallback: (suspend (String) -> ToolResult)? = null

    // ---- take_photo tool (composite camera capture) ----

    /**
     * Composite tool for taking a photo. Orchestrates:
     *   1. Launch camera app
     *   2. Wait for preview to appear
     *   3. Tap shutter button (text match → view-ID fallback → VLM visual)
     *   4. Verify photo was taken via gallery check
     *
     * Handles OEM-specific camera quirks automatically via AppSkillProfiles.
     */
    private inner class TakePhotoTool : Tool {
        override val name = "take_photo"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Take a photo using the device camera. Automatically launches the camera, finds and taps the shutter button (with OEM-specific fallbacks), and verifies the photo was saved. PREFERRED over manually launching camera + tapping shutter.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "mode": {"type": "string", "enum": ["photo", "video"], "description": "Capture mode. Default 'photo'."}
                  }
                }
            """.trimIndent(),
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val mode = (args["mode"] as? JsonPrimitive)?.contentOrNull ?: "photo"
            if (mode.equals("video", ignoreCase = true)) {
                return ToolResult(
                    false,
                    "Video recording mode ('video') is not supported; take_photo only supports 'photo' mode."
                )
            }

            // Step 1: Get latest photo before capture for verification.
            val latestBefore = runCatchingCancellable {
                val r = gallery.recentResult(1)
                if (r is GalleryScanner.GalleryResult.Ok) r.photos.firstOrNull() else null
            }.getOrNull()

            // Step 2: Launch camera.
            val launchOk = runCatchingCancellable {
                scheduler.dispatch(DeviceAction.Launch("camera"))
            }.getOrDefault(false)
            if (!launchOk) {
                return ToolResult(false, "Failed to launch camera app. Camera may not be installed.")
            }

            // Step 3: Wait for camera preview to initialize.
            kotlinx.coroutines.delay(2000)

            // Step 4: Try to tap shutter button with multi-strategy fallback.
            var shutterOk = false

            // Strategy A: Text/content-description match.
            for (label in listOf("shutter", "capture", "take", "photo")) {
                shutterOk = runCatchingCancellable { scheduler.tapElementByText(label) }.getOrDefault(false)
                if (shutterOk) break
            }

            // Strategy B: App-specific view ID profiles (OEM cameras).
            if (!shutterOk) {
                val pkg = scheduler.foregroundPackage()
                if (pkg != null && appProfiles.hasProfile(pkg)) {
                    val shutterIds = appProfiles.viewIdsFor(pkg, "shutter")
                    for (viewId in shutterIds) {
                        shutterOk = runCatchingCancellable { scheduler.tapElementByText(viewId) }.getOrDefault(false)
                        if (shutterOk) break
                    }
                }
            }

            // Strategy C: VLM-based visual tap (last resort).
            if (!shutterOk) {
                shutterOk = runCatchingCancellable {
                    scheduler.tapElementVisual("shutter button or capture button at the bottom center of the screen", vlm)
                }.getOrDefault(false)
            }

            if (!shutterOk) {
                return ToolResult(
                    false,
                    "Camera opened but could not tap the shutter button. Try tap_element_visual('shutter button') manually."
                )
            }

            // Step 5: Wait for photo to be saved.
            kotlinx.coroutines.delay(1500)

            // Step 6: Verify photo was taken.
            val afterResult = runCatchingCancellable { gallery.recentResult(1) }.getOrNull()
            val latestAfter = (afterResult as? GalleryScanner.GalleryResult.Ok)?.photos?.firstOrNull()
            val verified = latestAfter != null && (latestBefore == null || latestAfter.id != latestBefore.id || latestAfter.dateTaken > latestBefore.dateTaken)

            return if (verified) {
                val photo = (afterResult as GalleryScanner.GalleryResult.Ok).photos.firstOrNull()
                ToolResult(
                    true,
                    "Photo captured successfully!",
                    buildJsonObject {
                        put("captured", true)
                        put("mode", mode)
                        if (photo != null) {
                            put("fileName", photo.displayName)
                            put("dateTaken", photo.dateTaken)
                            put("width", photo.width)
                            put("height", photo.height)
                        }
                    }
                )
            } else {
                ToolResult(
                    true,
                    "Shutter was tapped but could not verify photo was saved. Check the gallery.",
                    buildJsonObject {
                        put("captured", true)
                        put("verified", false)
                        put("mode", mode)
                    }
                )
            }
        }
    }

    // ---- Helpers ----

    /** Convert a list of photos to a JSON object with count + photos array. */
    private fun photosToJson(photos: List<GalleryScanner.Photo>): JsonObject = buildJsonObject {
        put("count", photos.size)
        put("photos", photosToJsonArray(photos))
    }

    /** Convert photos to a JSON array of metadata objects. */
    private fun photosToJsonArray(photos: List<GalleryScanner.Photo>): JsonArray = buildJsonArray {
        photos.forEach { p ->
            add(
                buildJsonObject {
                    put("id", p.id)
                    put("name", p.displayName)
                    put("uri", p.uri.toString())
                    put("dateTaken", p.dateTaken)
                    put(
                        "dateHuman",
                        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                            .format(java.util.Date(p.dateTaken))
                    )
                    put("width", p.width)
                    put("height", p.height)
                    put("bucket", p.bucket)
                    put("sizeBytes", p.sizeBytes)
                }
            )
        }
    }

    // ---- DuckDuckGo Web Search Tool ----

    private inner class DuckDuckGoSearchTool : Tool {
        override val name = "web_search_duckduckgo"
        override val spec = ToolSpec(
            name = name,
            description = "Perform a direct real-time web search (backend engine selected in Settings). Returns instant answer snippets, titles, and webpage URLs without opening a browser app. Set newsOnly=true for current news headlines.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "query": {"type": "string", "description": "The search query keywords to search the web."},
                    "newsOnly": {"type": "boolean", "description": "Optional: set true to prioritize news headlines and current events."},
                    "siteDomain": {"type": "string", "description": "Optional: specify a domain to restrict search to (e.g. github.com, wikipedia.org, arxiv.org)."}
                  },
                  "required": ["query"]
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val query = (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["q"] as? JsonPrimitive)?.contentOrNull
                ?: (args["search"] as? JsonPrimitive)?.contentOrNull
                ?: (args["keywords"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            val newsOnly = (args["newsOnly"] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull() ?: false
            val siteDomain = (args["siteDomain"] as? JsonPrimitive)?.contentOrNull
            if (query.isBlank()) {
                return ToolResult(false, "error: missing required parameter 'query'.")
            }

            val engine = runCatching {
                com.manticlaw.app.data.prefs.SearchEngine.fromString(settings.uiPrefs.first().searchEngine)
            }.getOrDefault(com.manticlaw.app.data.prefs.SearchEngine.DUCKDUCKGO)

            var engineName = when (engine) {
                com.manticlaw.app.data.prefs.SearchEngine.SEARXNG -> "SearXNG"
                com.manticlaw.app.data.prefs.SearchEngine.BING -> "Bing"
                else -> "DuckDuckGo"
            }

            val isNewsQuery = newsOnly ||
                query.contains("news", ignoreCase = true) ||
                query.contains("today", ignoreCase = true) ||
                query.contains("latest", ignoreCase = true)

            var res = when {
                engine == com.manticlaw.app.data.prefs.SearchEngine.SEARXNG -> searXng.search(
                    query,
                    limit = 6,
                    siteDomain = siteDomain
                )
                engine == com.manticlaw.app.data.prefs.SearchEngine.BING || isNewsQuery -> {
                    val newsRes = bingRss.search(query, newsOnly = true, siteDomain = siteDomain)
                    if (newsRes.results.isNotEmpty()) {
                        engineName = "Bing News"
                        newsRes
                    } else {
                        duckDuckGo.search(query, newsOnly = false, siteDomain = siteDomain)
                    }
                }
                else -> duckDuckGo.search(query, newsOnly = false, siteDomain = siteDomain)
            }

            // Resilient fallback: if the primary engine returned 0 results, or returned only generic portal root URLs:
            val isOnlyGenericPortals = res.results.isNotEmpty() && res.results.all {
                it.snippet.contains("Aggregated top stories", ignoreCase = true) ||
                    it.url.matches(Regex("""https?://[^/]+/?$"""))
            }

            if ((res.results.isEmpty() && res.abstract.isBlank()) || isOnlyGenericPortals) {
                val fallbackNews = bingRss.search(query, newsOnly = isNewsQuery, siteDomain = siteDomain)
                if (fallbackNews.results.isNotEmpty()) {
                    res = fallbackNews
                    engineName = "Bing Search"
                } else if (engine != com.manticlaw.app.data.prefs.SearchEngine.SEARXNG) {
                    val fallbackRes = searXng.search(query, limit = 6, siteDomain = siteDomain)
                    if (fallbackRes.results.isNotEmpty()) {
                        res = fallbackRes
                        engineName = "SearXNG (fallback)"
                    }
                } else {
                    val fallbackRes = duckDuckGo.search(query, newsOnly = false, siteDomain = siteDomain)
                    if (fallbackRes.results.isNotEmpty() || fallbackRes.abstract.isNotBlank()) {
                        res = fallbackRes
                        engineName = "DuckDuckGo (fallback)"
                    }
                }
            }

            val sb = StringBuilder()
            if (res.abstract.isNotBlank()) {
                sb.appendLine("Instant Answer (${res.abstractSource}): ${res.abstract}")
                if (res.abstractUrl.isNotBlank()) sb.appendLine("Source URL: ${res.abstractUrl}")
                sb.appendLine()
            }
            if (res.results.isNotEmpty()) {
                sb.appendLine(
                    if (newsOnly) "Top News Results ($engineName):" else "Top Web Search Results ($engineName):"
                )
                res.results.forEachIndexed { i, item ->
                    sb.appendLine("${i + 1}. ${item.title}")
                    sb.appendLine("   Snippet: ${item.snippet}")
                    sb.appendLine("   URL: ${item.url}")
                }
            } else if (res.abstract.isBlank()) {
                if (res.failure != null) {
                    return ToolResult(
                        false,
                        "error: web search via $engineName failed for query '$query': ${res.failure}",
                        buildJsonObject {
                            put("query", query)
                            put("newsOnly", newsOnly)
                            put("engine", engineName)
                            put("failure", res.failure)
                        }
                    )
                }
                sb.appendLine("No search results found on $engineName for query: '$query'.")
            }

            return ToolResult(
                true,
                sb.toString().trim(),
                buildJsonObject {
                    put("query", query)
                    put("newsOnly", newsOnly)
                    put("engine", engineName)
                    put("resultCount", res.results.size)
                }
            )
        }
    }

    // ---- Wikipedia Knowledge Lookup Tool ----

    private inner class WikipediaLookupTool : Tool {
        override val name = "wikipedia_lookup"
        override val spec = ToolSpec(
            name = name,
            description = "Perform a direct Wikipedia encyclopedic search to lookup facts, history, science, biographies, and reference topics directly in normal chat mode.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "topic": {"type": "string", "description": "The topic, entity, or article title to search on Wikipedia."}
                  },
                  "required": ["topic"]
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val topic = (args["topic"] as? JsonPrimitive)?.contentOrNull
                ?: (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["title"] as? JsonPrimitive)?.contentOrNull
                ?: (args["search"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            if (topic.isBlank()) {
                return ToolResult(false, "error: missing required parameter 'topic'.")
            }
            val wiki = wikipedia.summary(topic)
                ?: return ToolResult(false, "No Wikipedia article found matching topic '$topic'.")

            val content = buildString {
                appendLine("Wikipedia Article: ${wiki.title}")
                if (wiki.description.isNotBlank()) appendLine("Description: ${wiki.description}")
                appendLine()
                appendLine(wiki.extract)
                if (wiki.pageUrl.isNotBlank()) appendLine("\nFull Article: ${wiki.pageUrl}")
            }

            return ToolResult(
                true,
                content.trim(),
                buildJsonObject {
                    put("title", wiki.title)
                    put("url", wiki.pageUrl)
                }
            )
        }
    }

    private inner class ReadWebpageTool : Tool {
        override val name = "read_webpage"
        override val spec = ToolSpec(
            name = name,
            description = "Fetch and read the full text content of any webpage URL in clean markdown without opening a browser app. Use to inspect articles, documentation, or links found in search results.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "url": {"type": "string", "description": "The full HTTP/HTTPS URL of the webpage to read."}
                  },
                  "required": ["url"]
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val url = (args["url"] as? JsonPrimitive)?.contentOrNull
                ?: (args["link"] as? JsonPrimitive)?.contentOrNull
                ?: (args["uri"] as? JsonPrimitive)?.contentOrNull
                ?: (args["pageUrl"] as? JsonPrimitive)?.contentOrNull
                ?: (args["webpage"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            if (url.isBlank()) {
                return ToolResult(false, "error: 'url' parameter is required.")
            }
            val page = jinaReader.read(url)
                ?: return ToolResult(false, "Could not fetch or read content from '$url'. The website might be blocking scrapers or unreachable.")

            val resultText = buildString {
                appendLine("Page Title: ${page.title}")
                appendLine("Source URL: ${page.url}")
                appendLine("---")
                appendLine(page.markdown)
            }.trim()

            return ToolResult(
                true,
                resultText,
                buildJsonObject {
                    put("title", page.title)
                    put("url", page.url)
                    put("isTruncated", page.isTruncated)
                }
            )
        }
    }

    private inner class SearXngSearchTool : Tool {
        override val name = "searxng_search"
        override val spec = ToolSpec(
            name = name,
            description = "Perform a privacy-first web search using open-source SearXNG meta-search (aggregating Google, Bing, DuckDuckGo, Brave, etc.). Returns titles, snippets, and page URLs.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "query": {"type": "string", "description": "The search query keywords."},
                    "siteDomain": {"type": "string", "description": "Optional domain to restrict results to (e.g. github.com, wikipedia.org)."}
                  },
                  "required": ["query"]
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val query = (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["q"] as? JsonPrimitive)?.contentOrNull
                ?: (args["search"] as? JsonPrimitive)?.contentOrNull
                ?: (args["keywords"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            if (query.isBlank()) return ToolResult(false, "error: 'query' parameter is required.")
            val siteDomain = (args["siteDomain"] as? JsonPrimitive)?.contentOrNull

            val res = searXng.search(query, limit = 5, siteDomain = siteDomain)
            if (res.results.isEmpty()) {
                return ToolResult(false, res.failure ?: "No search results found on SearXNG for query: '$query'.")
            }

            val sb = StringBuilder("SearXNG Web Search Results for '$query':\n\n")
            res.results.forEachIndexed { i, item ->
                sb.appendLine("${i + 1}. ${item.title}")
                if (item.snippet.isNotBlank()) sb.appendLine("   Snippet: ${item.snippet}")
                sb.appendLine("   URL: ${item.url}")
                sb.appendLine()
            }

            return ToolResult(
                true,
                sb.toString().trim(),
                buildJsonObject {
                    put(
                        "results",
                        buildJsonArray {
                            res.results.forEach { itm ->
                                add(
                                    buildJsonObject {
                                        put("title", itm.title)
                                        put("snippet", itm.snippet)
                                        put("url", itm.url)
                                    }
                                )
                            }
                        }
                    )
                }
            )
        }
    }

    private inner class ArxivSearchTool : Tool {
        override val name = "arxiv_search"
        override val spec = ToolSpec(
            name = name,
            description = "Search scientific, AI, computer science, physics, and academic research papers on ArXiv. Returns paper titles, authors, published dates, abstract summaries, and PDF links.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "query": {"type": "string", "description": "Keywords or research topic to search for on ArXiv (e.g. 'diffusion models', 'quantum error correction')."}
                  },
                  "required": ["query"]
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val query = (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["topic"] as? JsonPrimitive)?.contentOrNull
                ?: (args["q"] as? JsonPrimitive)?.contentOrNull
                ?: (args["search"] as? JsonPrimitive)?.contentOrNull
                ?: (args["keywords"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            if (query.isBlank()) return ToolResult(false, "error: 'query' parameter is required.")

            val res = arxiv.search(query, maxResults = 4)
            if (res.papers.isEmpty()) {
                return ToolResult(false, res.error ?: "No research papers found on ArXiv matching query: '$query'.")
            }

            val sb = StringBuilder("ArXiv Research Papers for '$query':\n\n")
            res.papers.forEachIndexed { i, paper ->
                sb.appendLine("${i + 1}. ${paper.title}")
                if (paper.authors.isNotEmpty()) sb.appendLine("   Authors: ${paper.authors.joinToString(", ")}")
                if (paper.published.isNotBlank()) sb.appendLine("   Published: ${paper.published}")
                if (paper.paperUrl.isNotBlank()) sb.appendLine("   ArXiv URL: ${paper.paperUrl}")
                if (paper.pdfUrl.isNotBlank()) sb.appendLine("   PDF: ${paper.pdfUrl}")
                sb.appendLine("   Abstract: ${paper.summary}")
                sb.appendLine()
            }

            return ToolResult(
                true,
                sb.toString().trim(),
                buildJsonObject {
                    put(
                        "papers",
                        buildJsonArray {
                            res.papers.forEach { p ->
                                add(
                                    buildJsonObject {
                                        put("title", p.title)
                                        put("published", p.published)
                                        put("url", p.paperUrl)
                                        put("pdf", p.pdfUrl)
                                    }
                                )
                            }
                        }
                    )
                }
            )
        }
    }

    private inner class WeatherLookupTool : Tool {
        override val name = "get_weather"
        override val spec = ToolSpec(
            name = name,
            description = "Get real-time live weather conditions (temperature, humidity, wind, condition) and 3-day forecast for any city or location worldwide without opening a browser or app.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "location": {"type": "string", "description": "City name, country, or location to get weather for (e.g. 'Tokyo', 'London', 'New York', 'Mumbai')."}
                  },
                  "required": ["location"]
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val location = (args["location"] as? JsonPrimitive)?.contentOrNull
                ?: (args["city"] as? JsonPrimitive)?.contentOrNull
                ?: (args["place"] as? JsonPrimitive)?.contentOrNull
                ?: (args["query"] as? JsonPrimitive)?.contentOrNull
                ?: (args["address"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            if (location.isBlank()) return ToolResult(false, "error: 'location' parameter is required.")

            val res = openMeteo.getWeather(location)
            val report = res.report
                ?: return ToolResult(false, res.error ?: "Could not retrieve weather for '$location'.")

            val sb = StringBuilder()
            sb.appendLine(
                "Weather Report for ${report.locationName}${if (report.country.isNotBlank()) ", " + report.country else ""}:"
            )
            sb.appendLine("- Current Condition: ${report.condition}")
            sb.appendLine("- Temperature: ${report.currentTemp}°C (Feels like ${report.feelsLike}°C)")
            sb.appendLine("- Humidity: ${report.humidity}%")
            sb.appendLine("- Wind Speed: ${report.windSpeed} km/h")

            if (report.dailyForecast.isNotEmpty()) {
                sb.appendLine("\n3-Day Forecast:")
                report.dailyForecast.forEach { day ->
                    sb.appendLine(
                        "• ${day.date}: ${day.condition}, ${day.minTemp}°C - ${day.maxTemp}°C (Rain prob: ${day.rainProbability}%)"
                    )
                }
            }

            return ToolResult(
                true,
                sb.toString().trim(),
                buildJsonObject {
                    put("location", report.locationName)
                    put("temperature", report.currentTemp)
                    put("condition", report.condition)
                    put("humidity", report.humidity)
                }
            )
        }
    }

    private inner class RunMacroTool : Tool {
        override val name = "run_macro"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Execute a recorded custom automation macro by name or ID.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {
                    "macroId": {"type": "string", "description": "The macro ID or name to execute."}
                  },
                  "required": ["macroId"]
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val macroId = (args["macroId"] as? JsonPrimitive)?.contentOrNull
                ?: (args["id"] as? JsonPrimitive)?.contentOrNull
                ?: (args["name"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            if (macroId.isBlank()) return ToolResult(false, "error: 'macroId' parameter is required.")
            val ok = macroRepo.execute(macroId, scheduler)
            return if (ok) {
                ToolResult(true, "Macro '$macroId' executed successfully.")
            } else {
                ToolResult(false, "Failed to execute macro '$macroId'. Macro not found or step execution failed.")
            }
        }
    }

    private inner class OcrReadScreenTool : Tool {
        override val name = "ocr_read_screen"
        override val spec = ToolSpec(
            name = name,
            description = "Extract all text elements currently visible on the screen.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {}
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val text = ocrTool.readScreenText()
            val ok = !text.startsWith("Screen Reader error:", ignoreCase = true)
            return ToolResult(ok, text)
        }
    }

    private inner class AutoFillFormTool : Tool {
        override val name = "auto_fill_form"
        override val modifiesScreen = true
        override val spec = ToolSpec(
            name = name,
            description = "Inspect active app form fields and auto-populate user profile data.",
            parametersSchema = """
                {
                  "type": "object",
                  "properties": {}
                }
            """.trimIndent()
        )

        override suspend fun dispatch(args: JsonObject): ToolResult {
            val res = formAutoFillTool.autoFillForm()
            val ok = !res.startsWith("Auto-fill error:", ignoreCase = true)
            return ToolResult(ok, res)
        }
    }

    companion object {
        private const val TAG = "AgenticToolRegistry"
        private val JSON = Json {
            ignoreUnknownKeys = true
            prettyPrint = false
        }

        private fun JsonPrimitive?.lenientInt(): Int? =
            this?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }
    }
}
