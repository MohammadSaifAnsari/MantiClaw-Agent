package com.manticlaw.app.gateway

import android.util.Log
import com.manticlaw.app.agent.tools.AgenticToolRegistry
import com.manticlaw.app.data.model.ToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Connects to MCP (Model Context Protocol) servers and dynamically registers
 * their tools into AgenticToolRegistry. Inspired by MobileRun's MCPClientManager.
 *
 * Supported:
 *  - HTTP/SSE MCP servers (local network or localhost via adb forward)
 *  - Tool schema discovery via MCP tools/list endpoint
 *  - Tool invocation via MCP tools/call endpoint
 *
 * MCP servers extend the agent with external capabilities at runtime
 * without recompiling the APK (e.g. custom web scrapers, home automation, etc.)
 */
@Singleton
class McpBridgeClient @Inject constructor(
    private val httpClient: OkHttpClient,
) {
    companion object {
        private const val TAG = "McpBridgeClient"
        private val JSON = Json { ignoreUnknownKeys = true }
    }

    @Serializable
    data class McpServerConfig(
        val id: String,
        val name: String,
        val url: String,
        val enabled: Boolean = true,
    )

    @Serializable
    data class McpToolInfo(
        val name: String,
        val description: String,
        val parametersSchema: String,
    )

    private val connectedServers = ConcurrentHashMap<String, McpServerConfig>()
    private val registeredToolIds = ConcurrentHashMap<String, List<String>>()

    /**
     * Discover tools from an MCP server and register them into the provided tool registry.
     */
    suspend fun connect(
        server: McpServerConfig,
        toolRegistry: AgenticToolRegistry,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val tools = fetchToolList(server.url)
            val registeredNames = mutableListOf<String>()
            for (tool in tools) {
                val serverUrl = server.url
                val toolName = "mcp_${server.id}_${tool.name}"
                toolRegistry.registerMcpTool(
                    name = toolName,
                    spec = ToolSpec(
                        name = toolName,
                        description = "[MCP:${server.name}] ${tool.description}",
                        parametersSchema = tool.parametersSchema
                    ),
                    invoke = { args ->
                        callTool(serverUrl, tool.name, args)
                    }
                )
                registeredNames.add(toolName)
                Log.d(TAG, "Registered MCP tool: $toolName")
            }
            connectedServers[server.id] = server
            registeredToolIds[server.id] = registeredNames
            registeredNames.size
        }
    }

    /**
     * Disconnect from an MCP server and unregister its tools from the registry.
     */
    fun disconnect(serverId: String, toolRegistry: AgenticToolRegistry) {
        val toolNames = registeredToolIds.remove(serverId) ?: return
        toolNames.forEach { toolRegistry.unregisterMcpTool(it) }
        connectedServers.remove(serverId)
        Log.d(TAG, "Disconnected MCP server $serverId, unregistered ${toolNames.size} tools")
    }

    fun connectedServerIds(): Set<String> = connectedServers.keys.toSet()

    /**
     * Test connectivity to an MCP server. Returns true if tools/list responds correctly.
     */
    suspend fun testConnection(url: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { fetchToolList(url).isNotEmpty() }.getOrDefault(false)
    }

    private fun fetchToolList(baseUrl: String): List<McpToolInfo> {
        val url = baseUrl.trimEnd('/') + "/tools/list"
        val request = Request.Builder().url(url).get().build()
        val response = httpClient.newCall(request).execute()
        if (!response.isSuccessful) return emptyList()
        val body = response.body?.string() ?: return emptyList()
        return runCatching {
            val root = JSON.parseToJsonElement(body).jsonObject
            val toolsArray = root["tools"]?.jsonArray ?: return emptyList()
            toolsArray.mapNotNull { elem ->
                runCatching {
                    val obj = elem.jsonObject
                    McpToolInfo(
                        name = obj["name"]!!.jsonPrimitive.content,
                        description = obj["description"]?.jsonPrimitive?.content ?: "",
                        parametersSchema = obj["inputSchema"]?.toString() ?: "{\"type\":\"object\"}"
                    )
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    private fun callTool(baseUrl: String, toolName: String, args: JsonObject): String {
        val url = baseUrl.trimEnd('/') + "/tools/call"
        val body = """{"name": "$toolName", "arguments": ${args}}"""
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return runCatching {
            val response = httpClient.newCall(request).execute()
            response.body?.string() ?: ""
        }.getOrElse { e -> "Error calling MCP tool $toolName: ${e.message}" }
    }
}
