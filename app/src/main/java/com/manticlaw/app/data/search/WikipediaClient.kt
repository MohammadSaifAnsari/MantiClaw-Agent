package com.manticlaw.app.data.search

import android.util.Log
import com.manticlaw.app.guardrail.AppGuardrail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Wikipedia REST API client for Manticlaw.
 *
 * Provides direct encyclopedic knowledge summaries using `https://en.wikipedia.org/api/rest_v1/page/summary/{title}`.
 */
@Singleton
class WikipediaClient @Inject constructor(
    private val http: OkHttpClient,
    private val json: Json,
) {

    companion object {
        private const val TAG = "WikipediaClient"
        private const val SUMMARY_API = "https://en.wikipedia.org/api/rest_v1/page/summary/%s"
    }

    @Serializable
    data class WikiSummary(
        val title: String,
        val extract: String,
        val description: String = "",
        val pageUrl: String = "",
        val thumbnailUrl: String = ""
    )

    suspend fun summary(topic: String): WikiSummary? = withContext(Dispatchers.IO) {
        val cleaned = topic.trim()
        if (cleaned.isBlank()) return@withContext null

        try {
            val encoded = URLEncoder.encode(cleaned.replace(" ", "_"), StandardCharsets.UTF_8.name())
            val url = String.format(SUMMARY_API, encoded)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Manticlaw/1.1.0 (Android; Agentic Assistant)")
                .build()

            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    if (body.isNotBlank()) {
                        val root = json.parseToJsonElement(body).jsonObject
                        val title = root["title"]?.jsonPrimitive?.content.orEmpty()
                        val extract = root["extract"]?.jsonPrimitive?.content.orEmpty()
                        val desc = root["description"]?.jsonPrimitive?.content.orEmpty()
                        val contentUrls = root["content_urls"]?.jsonObject
                        val desktopUrl = contentUrls?.get(
                            "desktop"
                        )?.jsonObject?.get("page")?.jsonPrimitive?.content.orEmpty()
                        val thumbnail = root["thumbnail"]?.jsonObject?.get("source")?.jsonPrimitive?.content.orEmpty()

                        if (title.isNotBlank() && extract.isNotBlank()) {
                            if (AppGuardrail.isUriBlocked(desktopUrl) || AppGuardrail.isBlocked(extract)) {
                                Log.w(TAG, "Wikipedia summary for '$topic' blocked by AppGuardrail.")
                                return@withContext null
                            }
                            return@withContext WikiSummary(
                                title = title,
                                extract = extract,
                                description = desc,
                                pageUrl = desktopUrl,
                                thumbnailUrl = thumbnail
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Wikipedia lookup failed for '$topic': ${e.message}")
        }
        return@withContext null
    }
}
