package com.manticlaw.app.vision

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull

/**
 * Parses VLM API responses into structured results.
 *
 * Handles the OpenAI-compatible response shape:
 *   {
 *     "choices": [
 *       { "message": { "content": "..." }, "finish_reason": "stop" }
 *     ],
 *     "usage": { "prompt_tokens": 100, "completion_tokens": 50, "total_tokens": 150 }
 *   }
 *
 * Also tolerates Gemini-style responses (candidates[].content.parts[].text)
 * for cross-provider compatibility.
 */
class VisionResponseParser(private val json: Json) {

    data class VisionResult(
        val text: String,
        val finishReason: String?,
        val promptTokens: Long?,
        val completionTokens: Long?,
    )

    /** Parse a raw JSON string into a [VisionResult], or null on failure. */
    fun parse(body: String): VisionResult? {
        val obj = runCatching { (json.parseToJsonElement(body) as? JsonObject) }.getOrNull() ?: return null

        // OpenAI-compat shape: choices[0].message.content
        val choices = obj["choices"] as? kotlinx.serialization.json.JsonArray
        val choice = (choices?.firstOrNull() as? JsonObject)
        if (choice != null) {
            val message = choice["message"] as? JsonObject
            val contentElem = message?.get("content")
            val content = when (contentElem) {
                is kotlinx.serialization.json.JsonPrimitive -> contentElem.contentOrNull
                is kotlinx.serialization.json.JsonArray -> contentElem.mapNotNull { part ->
                    (part as? JsonObject)?.get(
                        "text"
                    )?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                }.joinToString("")
                else -> null
            }
            val finish = (choice["finish_reason"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
            val usage = obj["usage"] as? JsonObject
            val prompt = (
                usage?.get(
                    "prompt_tokens"
                ) as? kotlinx.serialization.json.JsonPrimitive
                )?.contentOrNull?.toLongOrNull()
            val completion = (
                usage?.get(
                    "completion_tokens"
                ) as? kotlinx.serialization.json.JsonPrimitive
                )?.contentOrNull?.toLongOrNull()
            if (!content.isNullOrBlank()) {
                return VisionResult(content, finish, prompt, completion)
            }
        }

        // Gemini shape: candidates[0].content.parts[].text
        val candidates = obj["candidates"] as? kotlinx.serialization.json.JsonArray
        val candidate = candidates?.firstOrNull() as? JsonObject
        if (candidate != null) {
            val contentObj = candidate["content"] as? JsonObject
            val parts = contentObj?.get("parts") as? kotlinx.serialization.json.JsonArray
            val text = parts?.mapNotNull { part ->
                (part as? JsonObject)?.get(
                    "text"
                )?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
            }?.joinToString("")
            val finish = (candidate["finishReason"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
            val usage = obj["usageMetadata"] as? JsonObject
            val prompt = (
                usage?.get(
                    "promptTokenCount"
                ) as? kotlinx.serialization.json.JsonPrimitive
                )?.contentOrNull?.toLongOrNull()
            val completion = (
                usage?.get(
                    "candidatesTokenCount"
                ) as? kotlinx.serialization.json.JsonPrimitive
                )?.contentOrNull?.toLongOrNull()
            if (!text.isNullOrBlank()) {
                return VisionResult(text, finish, prompt, completion)
            }
        }

        return null
    }
}
