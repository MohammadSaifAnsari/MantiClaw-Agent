package com.manticlaw.app.data.llm

import android.util.Log
import com.manticlaw.app.core.retry
import com.manticlaw.app.data.model.LlmToolCall
import com.manticlaw.app.data.model.LlmUsage
import com.manticlaw.app.data.model.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Native Google Gemini API client.
 *
 * Talks directly to the Generative Language API (generativelanguage.googleapis.com)
 * using the v1beta REST surface and `x-goog-api-key` header auth.
 *
 * Key fixes vs original:
 *   - temperature / maxOutputTokens are nested under `generationConfig` (required by API)
 *   - convertMessages() merges consecutive same-role turns to satisfy Gemini's
 *     strict alternating user/model requirement (violating it causes HTTP 400)
 *   - Streaming now uses callbackFlow + OkHttp async enqueue → cancellable.
 *   - SSE parsing buffers brace depth to handle multi-line JSON objects.
 *   - Removed duplicate executeWithRetry in favor of core.retry (which correctly
 *     re-throws CancellationException).
 *   - HTTP 429 surfaces [RateLimitException] carrying `Retry-After`.
 */
open class GeminiClient(
    private val http: OkHttpClient,
    private val json: Json,
) {

    /** Default API base URL — pinned to v1beta (Gemini 2.x lives there). */
    val defaultBaseUrl: String = "https://generativelanguage.googleapis.com/v1beta"

    private val streamingHttp: OkHttpClient by lazy {
        // callTimeout(0): the shared client's whole-call cap would truncate
        // any SSE stream longer than 50s total; the 90s read timeout between
        // bytes is the correct bound for streaming.
        http.newBuilder()
            .readTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /**
     * Non-streaming completion. Mirrors [LlmClient.complete] signature so
     * callers can swap implementations transparently. Cancellable.
     */
    open suspend fun complete(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<LlmClient.Message>,
        temperature: Float = 0.2f,
        maxTokens: Int = 2048,
        tools: List<ToolSpec>? = null,
        toolChoice: String? = null,
    ): LlmClient.CompletionResult = withContext(Dispatchers.IO) {
        val (systemInstruction, contents) = convertMessages(messages)
        val payload = buildJsonObject {
            // generationConfig is the correct nesting for these parameters.
            putJsonObject("generationConfig") {
                put("temperature", temperature.toDouble())
                put("maxOutputTokens", maxTokens)
            }
            if (systemInstruction != null) {
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", systemInstruction) })
                    }
                }
            }
            putJsonArray("contents") {
                contents.forEach { add(it) }
            }
            // Permissive safety settings so agent actions don't get filtered.
            putJsonArray("safetySettings") {
                listOf(
                    "HARM_CATEGORY_HARASSMENT",
                    "HARM_CATEGORY_HATE_SPEECH",
                    "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                    "HARM_CATEGORY_DANGEROUS_CONTENT",
                ).forEach { c ->
                    add(
                        buildJsonObject {
                            put("category", c)
                            put("threshold", "BLOCK_ONLY_HIGH")
                        }
                    )
                }
            }
            // Hermes-style function-calling: declare the tools so the model can
            // emit structured functionCall parts instead of free-text actions.
            if (tools != null) {
                putJsonArray("tools") {
                    add(
                        buildJsonObject {
                            putJsonArray("functionDeclarations") {
                                tools.forEach { t ->
                                    add(
                                        buildJsonObject {
                                            put("name", t.name)
                                            put("description", t.description)
                                            val paramsJson = runCatching {
                                                json.parseToJsonElement(
                                                    t.parametersSchema
                                                ).jsonObject
                                            }
                                                .getOrElse { buildJsonObject { put("type", "object") } }
                                            put("parameters", paramsJson)
                                        }
                                    )
                                }
                            }
                        }
                    )
                }
                putJsonObject("toolConfig") {
                    putJsonObject("functionCallingConfig") {
                        put(
                            "mode",
                            when (toolChoice) {
                                "auto" -> "AUTO"
                                "none" -> "NONE"
                                "required" -> "ANY"
                                else -> "AUTO"
                            }
                        )
                    }
                }
            }
        }
        // URL format: /v1beta/models/<model>:generateContent
        val cleanModel = model.trim().removePrefix("models/").ifBlank { "gemini-2.0-flash" }
        val url = baseUrl.trimEnd('/') + "/models/$cleanModel:generateContent"
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, "Gemini request URL: $url")
        }
        // NOTE: We deliberately do NOT log the full request payload — it
        // contains the user's prompt + conversation history, which is user-
        // private content. Logging it at WARN (as the previous version did)
        // would surface prompts in Logcat on production builds where anyone
        // with adb access could read them. Only the URL is logged, and only
        // at VERBOSE (which must be explicitly enabled via `adb shell
        // setprop log.tag.GeminiClient VERBOSE`).

        val body = retry(
            // PERF-FIX (slow agent response): reduced 3 -> 2 attempts. On a 429
            // with Retry-After, each attempt delayed the user by up to 60s (now
            // 10s, see below) — 3 attempts meant a worst-case 180s wait (now 20s)
            // before the agent loop's outer retry/error handling took over. For
            // an interactive agent, surfacing the rate-limit after ONE retry is
            // far better UX than holding the user for minutes.
            maxAttempts = 2,
            baseDelayMs = 1000,
            maxDelayMs = 4000,
            retryable = { e ->
                when (e) {
                    is LlmException -> {
                        val msg = e.message.orEmpty()
                        msg.contains("HTTP 503") ||
                            msg.contains("HTTP 502") ||
                            msg.contains("HTTP 504") ||
                            msg.contains("HTTP 429")
                    }
                    is java.io.IOException -> true
                    is RateLimitException -> true
                    else -> false
                }
            },
        ) {
            val resp = executeCancellable(buildRequest(url, apiKey, payload.toString()))
            val b = resp.use { it.body?.string().orEmpty() }
            if (!resp.isSuccessful) {
                if (resp.code == 429) {
                    val retryAfter = resp.header("Retry-After")?.toIntOrNull()
                    // Honor the server Retry-After header before the retry helper backs
                    // off again, so a long quota window is not hammered at 1-8s (audit M-25).
                    // PERF-FIX (slow agent response): cap at 10s (was 60s). A 60s cap meant
                    // the user sat on a blank screen for a full minute per attempt —
                    // unacceptable for interactive use. 10s is long enough to honor a
                    // typical short quota reset (most providers return Retry-After: 1-5s),
                    // while still surfacing persistent rate-limits upstream quickly so the
                    // agent loop can inform the user instead of silently waiting.
                    if (retryAfter != null) delay(retryAfter.coerceIn(0, 10) * 1000L)
                    throw RateLimitException(
                        retryAfterSeconds = retryAfter,
                        body = "HTTP 429",
                    )
                }
                // D-H5: do NOT include the response body in the exception or the
                // log line — Gemini error responses can echo parts of the request
                // (system instruction, prompts, x-goog-api-key in headers) and
                // leaking that via Logcat / crash reports is a security regression.
                if (Log.isLoggable(TAG, Log.ERROR)) {
                    Log.e(TAG, "Gemini complete error HTTP ${resp.code}")
                }
                throw LlmException("Gemini HTTP ${resp.code}")
            }
            b
        }
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "complete ← ${body.take(200)}")
        }

        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse {
            throw LlmException("Malformed Gemini response (not JSON): ${body.take(200)}")
        }
        val candidate = obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
        val text = candidate
            ?.get("content")?.jsonObject?.get("parts")?.jsonArray
            ?.joinToString("") { partObj ->
                val p = partObj.jsonObject
                // `thought` is a boolean part flag, not content: reading it as
                // text appended the literal "true" whenever a part carried only
                // {"thought": true}. Thought summaries carry their text in `text`.
                p["text"]?.jsonPrimitive?.contentOrNull ?: ""
            }
            .orEmpty()
        val finishReason = candidate?.get("finishReason")?.jsonPrimitive?.contentOrNull.orEmpty()
        val usageObj = obj["usageMetadata"]?.jsonObject
        val usage = LlmUsage(
            promptTokens = usageObj?.get("promptTokenCount")?.jsonPrimitive?.intOrNull?.toLong() ?: 0L,
            completionTokens = usageObj?.get("candidatesTokenCount")?.jsonPrimitive?.intOrNull?.toLong() ?: 0L,
            totalTokens = usageObj?.get("totalTokenCount")?.jsonPrimitive?.intOrNull?.toLong() ?: 0L,
        )
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "complete done: ${text.take(80)} | finish=$finishReason | tokens=${usage.totalTokens}")
        }
        // Structured tool calls (Gemini functionCall parts). Empty for plain text.
        val toolCalls = candidate
            ?.get("content")?.jsonObject?.get("parts")?.jsonArray
            ?.mapNotNull { partObj ->
                val fc = partObj.jsonObject["functionCall"]?.jsonObject ?: return@mapNotNull null
                val name = fc["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val args = fc["args"]?.jsonObject?.toString() ?: "{}"
                LlmToolCall(id = java.util.UUID.randomUUID().toString(), name = name, arguments = args)
            }.orEmpty()
        LlmClient.CompletionResult(text, usage, finishReason, toolCalls)
    }

    /**
     * Streaming completion — emits one text delta per generated token group.
     * Cancellable: coroutine cancellation cancels the underlying OkHttp call.
     *
     * NOTE: streaming is non-idempotent — if a stream emits N tokens then fails,
     * retrying would emit those N tokens again, producing duplicated text in the
     * agent's accumulated thought. We deliberately do NOT retry streaming here;
     * callers should fall back to the (idempotent) non-streaming [complete]
     * path on stream failure.
     */
    /**
     * Streaming completion WITH tool support — the streaming equivalent of
     * [complete] with `tools`. Emits [LlmClient.StreamChunk]s (text deltas,
     * functionCall ToolCallDeltas with complete arguments, Done, Usage) so
     * Gemini users get the same live thinking feedback as OpenAI-compat
     * providers; previously UnifiedLlmClient degraded Gemini to one blocking
     * [complete] burst.
     */
    /**
     * Plain-text streaming (no tools) — thin wrapper over [streamWithTools]
     * that keeps the historical Flow<String> surface.
     */
    fun stream(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<LlmClient.Message>,
        temperature: Float = 0.2f,
        maxTokens: Int = 2048,
    ): Flow<String> =
        streamWithTools(baseUrl, apiKey, model, messages, temperature, maxTokens)
            .mapNotNull { chunk -> (chunk as? LlmClient.StreamChunk.TextDelta)?.text?.takeIf { it.isNotEmpty() } }

    fun streamWithTools(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<LlmClient.Message>,
        temperature: Float = 0.2f,
        maxTokens: Int = 2048,
        tools: List<ToolSpec>? = null,
        toolChoice: String? = null,
    ): Flow<LlmClient.StreamChunk> = callbackFlow {
        val (systemInstruction, contents) = convertMessages(messages)
        val payload = buildJsonObject {
            putJsonObject("generationConfig") {
                put("temperature", temperature.toDouble())
                put("maxOutputTokens", maxTokens)
            }
            if (systemInstruction != null) {
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", systemInstruction) })
                    }
                }
            }
            putJsonArray("contents") { contents.forEach { add(it) } }
            // Same function-declaration envelope as complete().
            if (tools != null) {
                putJsonArray("tools") {
                    add(
                        buildJsonObject {
                            putJsonArray("functionDeclarations") {
                                tools.forEach { t ->
                                    add(
                                        buildJsonObject {
                                            put("name", t.name)
                                            put("description", t.description)
                                            val paramsJson = runCatching {
                                                json.parseToJsonElement(
                                                    t.parametersSchema
                                                ).jsonObject
                                            }
                                                .getOrElse { buildJsonObject { put("type", "object") } }
                                            put("parameters", paramsJson)
                                        }
                                    )
                                }
                            }
                        }
                    )
                }
                putJsonObject("toolConfig") {
                    putJsonObject("functionCallingConfig") {
                        put(
                            "mode",
                            when (toolChoice) {
                                "none" -> "NONE"
                                "required" -> "ANY"
                                else -> "AUTO"
                            }
                        )
                    }
                }
            }
            putJsonArray("safetySettings") {
                listOf(
                    "HARM_CATEGORY_HARASSMENT",
                    "HARM_CATEGORY_HATE_SPEECH",
                    "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                    "HARM_CATEGORY_DANGEROUS_CONTENT",
                ).forEach { c ->
                    add(
                        buildJsonObject {
                            put("category", c)
                            put("threshold", "BLOCK_ONLY_HIGH")
                        }
                    )
                }
            }
        }
        val cleanModel = model.trim().removePrefix("models/").ifBlank { "gemini-2.0-flash" }
        val url = baseUrl.trimEnd('/') + "/models/$cleanModel:streamGenerateContent"
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.v(TAG, "Gemini stream request URL: $url")
        }
        val call = streamingHttp.newCall(buildRequest(url, apiKey, payload.toString()))
        var sentDone = false
        // Tool-call index ACCUMULATES across chunks (was reset inside
        // emitChunks per object, so a functionCall in chunk N+1 was indexed 0
        // again — the collector's per-index accumulator then treated it as a
        // NEW call instead of the next one, and multi-call turns collapsed).
        var toolIdx = 0

        // CRITICAL FIX (agent not working / did not respond in time):
        // call.enqueue MUST come BEFORE awaitClose. awaitClose suspends the
        // producer coroutine until the channel closes; if it's called first,
        // call.enqueue is UNREACHABLE CODE — no HTTP request is ever made,
        // the collector waits forever, and the agent loop's withTimeout(45s)
        // fires → "The AI provider did not respond in time."
        //
        // See LlmClient.stream() for the full explanation. Same fix applied
        // here for the Gemini streaming path.
        call.enqueue(object : Callback {
            override fun onFailure(c: Call, e: IOException) {
                if (channel.isClosedForSend) return
                channel.close(
                    if (c.isCanceled()) {
                        CancellationException("Gemini stream cancelled")
                    } else {
                        e
                    }
                )
            }

            override fun onResponse(c: Call, r: Response) {
                r.use { resp ->
                    if (!resp.isSuccessful) {
                        // D-H5: drain the error body so the connection can be
                        // reused, but do NOT include it in the exception or log —
                        // Gemini error responses can echo parts of the request.
                        runCatching { resp.body?.string() }
                        if (resp.code == 429) {
                            channel.close(
                                RateLimitException(
                                    resp.header("Retry-After")?.toIntOrNull(),
                                    "HTTP 429"
                                )
                            )
                            return
                        }
                        if (Log.isLoggable(TAG, Log.ERROR)) {
                            Log.e(TAG, "Gemini stream error HTTP ${resp.code}")
                        }
                        channel.close(LlmException("Gemini HTTP ${resp.code}"))
                        return
                    }
                    val src = resp.body?.source()
                    if (src == null) {
                        channel.close(LlmException("Empty stream body"))
                        return
                    }
                    // Buffer-based SSE parser: Gemini streams a chunked JSON
                    // array, but a single JSON object can span multiple lines
                    // (newlines inside string values). Track brace depth so we
                    // only parse when we have a complete top-level object.
                    //
                    // D-M2: cap buf at MAX_BUFFER (1 MiB) so a malformed stream
                    // (missing closing brace, runaway string with no quote) can't
                    // grow buf without bound and OOM the process. Beyond the cap
                    // we close the channel with an explicit error rather than
                    // silently truncating.
                    val buf = StringBuilder()
                    try {
                        while (!src.exhausted()) {
                            if (channel.isClosedForSend) return
                            val line = src.readUtf8Line() ?: break
                            if (line.isBlank()) continue
                            val cleanLine = if (line.startsWith("data:")) line.removePrefix("data:").trim() else line
                            if (cleanLine.isBlank() || cleanLine == "[DONE]") continue
                            if (buf.length + cleanLine.length > MAX_BUFFER) {
                                channel.close(
                                    LlmException("Gemini stream: object exceeded max buffer size ($MAX_BUFFER bytes)")
                                )
                                return
                            }
                            buf.append(cleanLine)
                            // Try to parse every complete top-level object in buf.
                            while (true) {
                                val obj = extractNextObject(buf) ?: break
                                for (chunk in emitChunks(obj)) {
                                    if (chunk is LlmClient.StreamChunk.Done) sentDone = true
                                    // trySendBlocking: we're on the OkHttp
                                    // callback thread and cannot suspend;
                                    // plain trySend would drop/close the
                                    // stream whenever the collector lags.
                                    val res = channel.trySendBlocking(chunk)
                                    if (!res.isSuccess) {
                                        channel.close(IllegalStateException("Channel closed"))
                                        return
                                    }
                                }
                            }
                        }
                        // Flush any trailing object.
                        if (buf.isNotBlank()) {
                            extractNextObject(buf)?.let { obj ->
                                for (chunk in emitChunks(obj)) {
                                    if (chunk is LlmClient.StreamChunk.Done) sentDone = true
                                    channel.trySendBlocking(chunk)
                                }
                            }
                        }
                        if (!sentDone) channel.trySendBlocking(LlmClient.StreamChunk.Done(null))
                        channel.close()
                    } catch (e: Throwable) {
                        channel.close(e)
                    }
                }
            }

            /** Extract the first complete top-level JSON object from [buf], removing it. */
            fun extractNextObject(buf: StringBuilder): JsonObject? {
                var depth = 0
                var inStr = false
                var escape = false
                var startIdx = -1
                for (i in 0 until buf.length) {
                    val c = buf[i]
                    if (inStr) {
                        if (escape) {
                            escape = false
                        } else if (c == '\\') {
                            escape = true
                        } else if (c == '"') inStr = false
                        continue
                    }
                    when (c) {
                        '"' -> inStr = true
                        '{' -> {
                            if (depth == 0) startIdx = i
                            depth++
                        }
                        '}' -> {
                            depth--
                            if (depth == 0 && startIdx >= 0) {
                                val piece = buf.substring(startIdx, i + 1)
                                buf.delete(0, i + 1)
                                return runCatching {
                                    json.parseToJsonElement(piece).jsonObject
                                }.onFailure { err ->
                                    Log.w("GeminiClient", "Malformed Gemini SSE chunk discarded: $piece", err)
                                }.getOrNull()
                            }
                        }
                    }
                }
                return null
            }

            /** Parse one stream chunk into text/tool-call/done/usage events.
             *  Gemini sends complete functionCall objects (not fragmented
             *  argument deltas), so each becomes one ToolCallDelta carrying
             *  the full arguments JSON. */
            fun emitChunks(obj: JsonObject): List<LlmClient.StreamChunk> {
                val out = mutableListOf<LlmClient.StreamChunk>()
                val candidate = obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                if (candidate != null) {
                    candidate["content"]?.jsonObject?.get("parts")?.jsonArray?.forEach { partEl ->
                        val p = partEl.jsonObject
                        // `thought` is a boolean part flag, never content.
                        (p["text"] as? JsonPrimitive)?.contentOrNull?.let {
                            if (it.isNotEmpty()) out.add(LlmClient.StreamChunk.TextDelta(it))
                        }
                        p["functionCall"]?.jsonObject?.let { fc ->
                            val name = (fc["name"] as? JsonPrimitive)?.contentOrNull
                            if (name != null) {
                                val args = fc["args"]?.toString() ?: "{}"
                                out.add(
                                    LlmClient.StreamChunk.ToolCallDelta(
                                        toolIdx,
                                        java.util.UUID.randomUUID().toString(),
                                        name,
                                        args,
                                    )
                                )
                                toolIdx++
                            }
                        }
                    }
                    (candidate["finishReason"] as? JsonPrimitive)?.contentOrNull?.let {
                        out.add(LlmClient.StreamChunk.Done(it))
                    }
                }
                obj["usageMetadata"]?.jsonObject?.let { u ->
                    out.add(
                        LlmClient.StreamChunk.Usage(
                            LlmUsage(
                                promptTokens = (u["promptTokenCount"] as? JsonPrimitive)?.intOrNull?.toLong() ?: 0L,
                                completionTokens = (u["candidatesTokenCount"] as? JsonPrimitive)?.intOrNull?.toLong() ?: 0L,
                                totalTokens = (u["totalTokenCount"] as? JsonPrimitive)?.intOrNull?.toLong() ?: 0L,
                            )
                        )
                    )
                }
                return out
            }
        })

        // CRITICAL FIX: awaitClose MUST be the LAST statement — see the long
        // comment above the call.enqueue block. Suspends until the collector
        // cancels (or the channel closes from inside the callback), then
        // cancels the OkHttp call so the socket closes promptly.
        awaitClose { runCatching { call.cancel() } }
    }
        // Bounded backpressure buffer: per-chunk JSON objects (each up to a few
        // KB) — 64 slots is a small headroom over the collector's processing
        // speed. Was Channel.UNLIMITED, which let a slow agent-loop collector
        // accumulate unbounded text+tool-call deltas in memory per step.
        .buffer(64)
        .flowOn(Dispatchers.IO)

    // ------------------------------------------------------------------
    // Internal
    // ------------------------------------------------------------------

    /**
     * D-M2: hard cap on the SSE buffer. A malformed Gemini stream that never
     * closes its top-level object would otherwise grow `buf` without bound;
     * 1 MiB is well above any legitimate single-chunk response.
     */
    private val MAX_BUFFER = 1 * 1024 * 1024

    /**
     * Convert OpenAI-style messages to Gemini's `contents` array.
     *
     * Gemini's strict rule: turns must strictly alternate user → model → user.
     * Consecutive turns of the same role cause a 400 error. We enforce this by:
     *   1. Extracting all system messages → systemInstruction field
     *   2. Merging consecutive same-role turns into one (concatenating their text)
     *   3. Ensuring the first content turn is always "user"
     *
     * Role mapping:
     *   - system    → systemInstruction (extracted, not in contents)
     *   - user      → "user"
     *   - assistant → "model"
     *   - tool      → "user" (tool results shown as user-side facts)
     */
    private fun convertMessages(messages: List<LlmClient.Message>): Pair<String?, List<JsonObject>> {
        val systemParts = mutableListOf<String>()
        val raw = mutableListOf<JsonObject>() // Gemini-format content objects

        messages.forEach { m ->
            when (m.role.lowercase()) {
                "system" -> systemParts.add(m.content)
                "user" -> raw.add(
                    buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", m.content) })
                        }
                    }
                )
                "assistant" -> {
                    // CRITICAL FIX: Gemini uses functionCall parts (not OpenAI's
                    // tool_calls field). When an assistant message carries
                    // tool_calls, we must emit them as functionCall parts —
                    // otherwise Gemini loses the tool invocation and can't
                    // match the subsequent functionResponse.
                    if (!m.toolCalls.isNullOrEmpty()) {
                        raw.add(
                            buildJsonObject {
                                put("role", "model")
                                putJsonArray("parts") {
                                    // Include the text content if non-blank (Gemini
                                    // allows text + functionCall in the same turn).
                                    if (m.content.isNotBlank()) {
                                        add(buildJsonObject { put("text", m.content) })
                                    }
                                    m.toolCalls.forEach { tc ->
                                        add(
                                            buildJsonObject {
                                                putJsonObject("functionCall") {
                                                    put("name", tc.name)
                                                    // Parse the arguments JSON string into a
                                                    // JsonObject for Gemini (it expects an
                                                    // object, not a string like OpenAI).
                                                    val argsObj = runCatching {
                                                        json.parseToJsonElement(tc.arguments).jsonObject
                                                    }.getOrDefault(JsonObject(emptyMap()))
                                                    put("args", argsObj)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        )
                    } else {
                        raw.add(
                            buildJsonObject {
                                put("role", "model")
                                putJsonArray("parts") {
                                    val safeText = if (m.content.isBlank()) "(empty)" else m.content
                                    add(buildJsonObject { put("text", safeText) })
                                }
                            }
                        )
                    }
                }
                "tool" -> {
                    // CRITICAL FIX: Gemini uses functionResponse parts (not
                    // OpenAI's tool role with tool_call_id). The functionResponse
                    // must carry the same name as the functionCall it responds to.
                    // We look up the name from the preceding assistant message's
                    // tool_calls using the tool_call_id.
                    val toolName = findToolNameForId(messages, m.toolCallId)
                    raw.add(
                        buildJsonObject {
                            put("role", "user")
                            putJsonArray("parts") {
                                add(
                                    buildJsonObject {
                                        putJsonObject("functionResponse") {
                                            put("name", toolName ?: "device_action")
                                            // Gemini expects the response as an object.
                                            // We wrap the tool result text in a {result: ...} field.
                                            val responseObj = runCatching {
                                                json.parseToJsonElement(m.content).jsonObject
                                            }.getOrElse {
                                                buildJsonObject { put("result", m.content) }
                                            }
                                            put("response", responseObj)
                                        }
                                    }
                                )
                            }
                        }
                    )
                }
                else -> raw.add(
                    buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", m.content) })
                        }
                    }
                )
            }
        }

        // Gemini requires the first turn to be "user".
        if (raw.isNotEmpty()) {
            val firstRole = (raw[0]["role"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (firstRole == "model") {
                raw.add(
                    0,
                    buildJsonObject {
                        put("role", "user")
                        putJsonArray("parts") {
                            add(buildJsonObject { put("text", "(start)") })
                        }
                    }
                )
            }
        }
        if (raw.isEmpty()) {
            raw.add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", "(no message)") })
                    }
                }
            )
        }

        // FIX #9 (HIGH): Merge consecutive same-role turns. Gemini requires
        // strict user→model→user alternation; consecutive same-role entries
        // cause HTTP 400. The original code extracted system messages and
        // ensured the first turn was "user" but did NOT merge adjacent
        // same-role entries.
        val merged = mutableListOf<JsonObject>()
        for (entry in raw) {
            val role = (entry["role"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "user"
            val last = merged.lastOrNull()
            val lastRole = last?.let { (it["role"] as? kotlinx.serialization.json.JsonPrimitive)?.content }
            if (lastRole == role && last != null) {
                // Merge: concatenate the text parts of both entries.
                val existingParts = last["parts"]?.jsonArray.orEmpty()
                val newParts = entry["parts"]?.jsonArray.orEmpty()
                val combinedParts = existingParts + newParts
                merged[merged.size - 1] = buildJsonObject {
                    put("role", role)
                    putJsonArray("parts") { combinedParts.forEach { add(it) } }
                }
            } else {
                merged.add(entry)
            }
        }

        val sys = systemParts.joinToString("\n\n").takeIf { it.isNotBlank() }
        return Pair(sys, merged)
    }

    /**
     * Find the tool name for a given tool_call_id by scanning the message list
     * for the preceding assistant message with matching tool_calls[].id.
     * Used by [convertMessages] to pair functionResponse parts with their
     * functionCall counterparts (Gemini requires the names to match).
     */
    private fun findToolNameForId(messages: List<LlmClient.Message>, toolCallId: String?): String? {
        if (toolCallId == null) return null
        for (m in messages) {
            if (m.role.lowercase() == "assistant") {
                m.toolCalls?.forEach { tc ->
                    if (tc.id == toolCallId) return tc.name
                }
            }
        }
        return null
    }

    /** Execute an OkHttp call as a cancellable coroutine. */
    private suspend fun executeCancellable(req: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = http.newCall(req)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(c: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
                override fun onResponse(c: Call, r: Response) {
                    if (cont.isActive) cont.resume(r)
                }
            })
        }

    private fun buildRequest(url: String, apiKey: String, jsonBody: String): Request {
        return Request.Builder()
            .url(url)
            // Gemini uses x-goog-api-key, NOT Bearer auth.
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(jsonBody.toRequestBody("application/json".toMediaType()))
            .build()
    }

    companion object {
        private const val TAG = "GeminiClient"
    }
}
