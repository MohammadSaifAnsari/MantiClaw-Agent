package com.manticlaw.app.data.search

import android.util.Log
import com.manticlaw.app.guardrail.AppGuardrail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * SearXNG meta-search client for Manticlaw.
 *
 * Queries open-source SearXNG instances returning clean JSON search results
 * aggregating Google, Bing, DuckDuckGo, Brave, etc.
 */
@Singleton
class SearXngSearchClient @Inject constructor(
    private val http: OkHttpClient,
    private val json: Json,
) {
    companion object {
        private const val TAG = "SearXngSearchClient"
        private val PUBLIC_INSTANCES = listOf(
            "https://searx.be",
            "https://search.ononoki.org",
            "https://searx.work",
            "https://paulgo.io",
            "https://searx.tiekoetter.com"
        )
    }

    suspend fun search(
        query: String,
        limit: Int = 5,
        siteDomain: String? = null,
    ): SearchResponse = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isBlank()) {
            return@withContext SearchResponse(
                query = "",
                abstract = "",
                abstractSource = "",
                abstractUrl = "",
                results = emptyList(),
                engine = "SearXNG"
            )
        }

        val fullQuery = if (!siteDomain.isNullOrBlank()) {
            "$clean site:${siteDomain.trim()}"
        } else {
            clean
        }

        val encoded = try {
            URLEncoder.encode(fullQuery, StandardCharsets.UTF_8.name())
        } catch (e: Exception) {
            return@withContext SearchResponse(
                query = clean,
                abstract = "",
                abstractSource = "",
                abstractUrl = "",
                results = emptyList(),
                engine = "SearXNG",
                failure = "Failed to encode query: ${e.message}"
            )
        }

        val client = http.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        for (instance in PUBLIC_INSTANCES) {
            try {
                val url = "$instance/search?q=$encoded&format=json&categories=general"
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Manticlaw/1.1.0 (Android; Meta-Search Client)")
                    .header("Accept", "application/json")
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.d(TAG, "Instance $instance returned HTTP ${resp.code}, trying next...")
                        return@use
                    }

                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return@use

                    val root = json.parseToJsonElement(body).jsonObject
                    val resultsArray = root["results"]?.jsonArray ?: return@use

                    val items = mutableListOf<SearchItem>()
                    for (el in resultsArray) {
                        if (items.size >= limit) break
                        val obj = el.jsonObject
                        val title = obj["title"]?.jsonPrimitive?.content.orEmpty().trim()
                        val snippet = (obj["content"]?.jsonPrimitive?.content ?: obj["snippet"]?.jsonPrimitive?.content).orEmpty().trim()
                        val itemUrl = obj["url"]?.jsonPrimitive?.content.orEmpty().trim()

                        if (title.isBlank() || itemUrl.isBlank()) continue
                        if (AppGuardrail.isUriBlocked(itemUrl) || AppGuardrail.isBlocked(title) || AppGuardrail.isBlocked(snippet)) {
                            continue
                        }

                        items.add(SearchItem(title = title, snippet = snippet, url = itemUrl))
                    }

                    if (items.isNotEmpty()) {
                        return@withContext SearchResponse(
                            query = clean,
                            abstract = "",
                            abstractSource = "",
                            abstractUrl = "",
                            results = items,
                            engine = "SearXNG ($instance)"
                        )
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Instance $instance failed: ${e.message}")
            }
        }

        SearchResponse(
            query = clean,
            abstract = "",
            abstractSource = "",
            abstractUrl = "",
            results = emptyList(),
            engine = "SearXNG",
            failure = "All SearXNG instances unreachable or returned no results for query '$query'."
        )
    }
}
