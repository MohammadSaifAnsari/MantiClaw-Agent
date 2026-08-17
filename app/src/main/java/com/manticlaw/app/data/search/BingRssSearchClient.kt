package com.manticlaw.app.data.search

import android.util.Log
import com.manticlaw.app.guardrail.AppGuardrail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Bing RSS Search Client — keyless web + news search via Bing's RSS feeds.
 *
 * Backend for the Settings "Search Engine" selector (BING option). Bing
 * serves results as well-formed RSS/XML, which is far more robust than HTML
 * scraping (no attribute-order brittleness, no bot-challenge HTML pages).
 *
 * Endpoints:
 *   - Web:  https://www.bing.com/search?q=%s&format=rss
 *   - News: https://www.bing.com/news/search?q=%s&format=rss
 *
 * Failures are reported honestly via [SearchResponse.failure] and failed
 * responses are never cached.
 */
@Singleton
class BingRssSearchClient @Inject constructor(
    private val http: OkHttpClient,
) {

    companion object {
        private const val TAG = "BingRssSearchClient"
        private const val WEB_URL = "https://www.bing.com/search?q=%s&format=rss"
        private const val NEWS_URL = "https://www.bing.com/news/search?q=%s&format=rss"
        private const val CACHE_EXPIRY_MS = 15 * 60 * 1000L // 15 minutes
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    }

    private data class CacheEntry(
        val response: SearchResponse,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    suspend fun search(query: String, newsOnly: Boolean = false, siteDomain: String? = null): SearchResponse =
        withContext(Dispatchers.IO) {
            val domainQuery =
                if (!siteDomain.isNullOrBlank() && !query.contains("site:")) "$query site:$siteDomain" else query
            val cacheKey = "${domainQuery.lowercase()}_news=$newsOnly"

            val cached = cache[cacheKey]
            if (cached != null && (System.currentTimeMillis() - cached.timestamp) < CACHE_EXPIRY_MS) {
                Log.i(TAG, "Search cache HIT for '$cacheKey'")
                return@withContext cached.response
            }

            if (domainQuery.isBlank()) {
                return@withContext SearchResponse(query, "", "", "", emptyList(), engine = "bing")
            }

            val encodedQuery = URLEncoder.encode(domainQuery, StandardCharsets.UTF_8.name())
            val url = if (newsOnly) String.format(NEWS_URL, encodedQuery) else String.format(WEB_URL, encodedQuery)
            var failure: String? = null
            var items = emptyList<SearchItem>()

            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val xml = resp.body?.string().orEmpty()
                        items = parseRssResults(xml)
                    } else {
                        failure = "Bing rejected the request (HTTP ${resp.code})"
                        Log.w(TAG, "Bing RSS search HTTP ${resp.code} for query '$domainQuery'")
                    }
                }
            } catch (e: Exception) {
                failure = e.message ?: "network error"
                Log.w(TAG, "Bing RSS search failed for query '$domainQuery': ${e.message}")
            }

            val response = SearchResponse(
                query = domainQuery,
                abstract = "",
                abstractSource = "",
                abstractUrl = "",
                results = items,
                engine = "bing",
                failure = if (items.isEmpty()) (failure ?: "No search results found") else null,
            )

            // Never cache failed searches (transient failures must not poison the cache).
            if (response.failure == null && response.results.isNotEmpty()) {
                pruneCacheIfNeeded()
                cache[cacheKey] = CacheEntry(response)
            }
            response
        }

    fun clearCache() {
        cache.clear()
    }

    private fun pruneCacheIfNeeded() {
        val now = System.currentTimeMillis()
        if (cache.size > 100) {
            cache.entries.removeIf { (_, entry) -> (now - entry.timestamp) >= CACHE_EXPIRY_MS }
        }
        if (cache.size > 100) {
            val oldestKeys = cache.entries.sortedBy { it.value.timestamp }.take(cache.size - 80).map { it.key }
            oldestKeys.forEach { cache.remove(it) }
        }
    }

    /**
     * Parse a Bing RSS feed. Extracts one [SearchItem] per `<item>` block —
     * titles/links/descriptions are decoded from HTML entities and CDATA.
     */
    internal fun parseRssResults(xml: String): List<SearchItem> {
        val results = mutableListOf<SearchItem>()
        try {
            val itemRegex = Regex("""<item>([\s\S]*?)</item>""")
            val titleRegex = Regex("""<title>([\s\S]*?)</title>""")
            val linkRegex = Regex("""<link>([\s\S]*?)</link>""")
            val descRegex = Regex("""<description>([\s\S]*?)</description>""")

            fun unwrap(value: String): String = value.trim().removePrefix("<![CDATA[").removeSuffix("]]>").trim()

            itemRegex.findAll(xml).forEach { m ->
                val block = m.groupValues[1]
                val title = decodeHtmlEntities(unwrap(titleRegex.find(block)?.groupValues?.get(1).orEmpty())).trim()
                val link = decodeHtmlEntities(unwrap(linkRegex.find(block)?.groupValues?.get(1).orEmpty())).trim()
                val snippet = decodeHtmlEntities(unwrap(descRegex.find(block)?.groupValues?.get(1).orEmpty())).trim()

                if (title.isNotBlank() && link.startsWith("http") && !AppGuardrail.isUriBlocked(link)) {
                    results.add(SearchItem(title, snippet, link))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bing RSS parsing failed: ${e.message}")
        }
        return results
    }
}
