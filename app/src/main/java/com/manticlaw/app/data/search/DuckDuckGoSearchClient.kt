package com.manticlaw.app.data.search

import android.util.Log
import com.manticlaw.app.guardrail.AppGuardrail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Direct DuckDuckGo Web & News Search Client for Manticlaw.
 *
 * FIX (search returned 0 results): the previous HTML scraper required
 * `class="result__a"` to be the FIRST attribute of the anchor tag, but live
 * DuckDuckGo markup emits `<a rel="nofollow" class="result__a" ...>` — so
 * every title regex match failed and searches silently returned nothing.
 * This rewrite:
 *   1. Parses per result-block (attribute-order-agnostic), so titles and
 *      snippets can never misalign.
 *   2. Decodes HTML entities in titles/snippets.
 *   3. Parses NESTED `RelatedTopics` category objects from the Instant
 *      Answer API (previously only flat leaf topics were handled).
 *   4. Sends browser-like headers + an in-memory cookie jar and retries the
 *      HTML endpoint once — reducing bot-challenge 403s.
 *   5. Reports failures honestly via [SearchResponse.failure] instead of
 *      silently returning an empty "success" result.
 */
@Singleton
class DuckDuckGoSearchClient @Inject constructor(
    private val http: OkHttpClient,
    private val json: Json,
) {

    companion object {
        private const val TAG = "DuckDuckGoSearchClient"
        private const val API_URL = "https://api.duckduckgo.com/?q=%s&format=json&no_html=1&skip_disambig=1"
        private const val CACHE_EXPIRY_MS = 15 * 60 * 1000L // 15 minutes
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    }

    /**
     * Minimal in-memory cookie store so DuckDuckGo sees a persistent session
     * across requests (their bot-detection is stricter on cookie-less
     * scraping clients).
     */
    private class InMemoryCookieJar : CookieJar {
        private val cookies = ConcurrentHashMap<String, java.util.concurrent.CopyOnWriteArrayList<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, newCookies: List<Cookie>) {
            val list = cookies.getOrPut(url.host) { java.util.concurrent.CopyOnWriteArrayList() }
            newCookies.forEach { c ->
                list.removeAll { it.name == c.name }
                list.add(c)
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            cookies[url.host]?.filter { it.matches(url) } ?: emptyList()
    }

    private val cookieJar = InMemoryCookieJar()

    /**
     * Derived client that carries the cookie jar — the shared injected
     * [http] is used for everything else and must stay cookie-free.
     */
    private val htmlHttp: OkHttpClient by lazy { http.newBuilder().cookieJar(cookieJar).build() }

    private data class CacheEntry(
        val response: SearchResponse,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    suspend fun search(query: String, newsOnly: Boolean = false, siteDomain: String? = null): SearchResponse =
        withContext(Dispatchers.IO) {
            val domainQuery =
                if (!siteDomain.isNullOrBlank() && !query.contains("site:")) "$query site:$siteDomain" else query
            val searchQuery =
                if (newsOnly && !domainQuery.lowercase().contains("news")) "$domainQuery news" else domainQuery.trim()
            val cacheKey = "${searchQuery.lowercase()}_news=$newsOnly"

            // 0. Check cache
            val cached = cache[cacheKey]
            if (cached != null && (System.currentTimeMillis() - cached.timestamp) < CACHE_EXPIRY_MS) {
                Log.i(TAG, "Search cache HIT for '$cacheKey'")
                return@withContext cached.response
            }

            if (searchQuery.isBlank()) {
                return@withContext SearchResponse(query, "", "", "", emptyList(), engine = "duckduckgo")
            }

            val encodedQuery = URLEncoder.encode(searchQuery, StandardCharsets.UTF_8.name())
            val items = mutableListOf<SearchItem>()
            var abstractText = ""
            var abstractSrc = ""
            var abstractLink = ""
            var failure: String? = null

            // 1. Try DuckDuckGo Instant Answer API (instant answers + related topics)
            try {
                val req = Request.Builder()
                    .url(String.format(API_URL, encodedQuery))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Referer", "https://duckduckgo.com/")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bodyStr = resp.body?.string().orEmpty()
                        if (bodyStr.isNotBlank()) {
                            val root = json.parseToJsonElement(bodyStr).jsonObject
                            abstractText = root["AbstractText"]?.jsonPrimitive?.content.orEmpty()
                            abstractSrc = root["AbstractSource"]?.jsonPrimitive?.content.orEmpty()
                            abstractLink = root["AbstractURL"]?.jsonPrimitive?.content.orEmpty()
                            items += parseRelatedTopics(root)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "API search failed for query '$searchQuery': ${e.message}")
            }

            // 2. Fallback to HTML Search Endpoint if API returned few results
            if (items.size < 3) {
                val htmlItems = fetchHtmlResults(encodedQuery, searchQuery)
                htmlItems.forEach { item ->
                    if (items.none { it.url == item.url } && !AppGuardrail.isUriBlocked(item.url)) {
                        items.add(item)
                    }
                }
                if (htmlItems.isEmpty()) {
                    failure = lastHtmlFailure
                }
            }

            val response = SearchResponse(
                query = searchQuery,
                abstract = abstractText,
                abstractSource = abstractSrc,
                abstractUrl = abstractLink,
                results = items.take(8),
                engine = "duckduckgo",
                failure = if (items.isEmpty() && abstractText.isBlank()) (failure ?: "No search results found") else null,
            )

            // FIX (silent failures): never cache a failed search — a
            // transient bot-challenge must not poison the cache for 15 min.
            if (response.failure == null && (response.results.isNotEmpty() || response.abstract.isNotBlank())) {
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
            // Evict oldest entries if still over limit
            val oldestKeys = cache.entries.sortedBy { it.value.timestamp }.take(cache.size - 80).map { it.key }
            oldestKeys.forEach { cache.remove(it) }
        }
    }

    /** Reason the last HTML fetch failed (network error / HTTP status). */
    @Volatile
    private var lastHtmlFailure: String? = null

    /**
     * Fetch + parse the HTML search endpoint with one retry. Returns the
     * parsed items (possibly empty) and records the failure reason (if any)
     * in [lastHtmlFailure].
     */
    private suspend fun fetchHtmlResults(encodedQuery: String, rawQuery: String): List<SearchItem> {
        val url = "https://html.duckduckgo.com/html/?q=$encodedQuery"
        val userAgents = listOf(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.2 Safari/605.1.15",
            "Mozilla/5.0 (X11; Linux x86_64; rv:109.0) Gecko/20100101 Firefox/121.0"
        )
        for (attempt in 0..1) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgents[attempt % userAgents.size])
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "en-US,en;q=0.5")
                    .header("Sec-Fetch-Dest", "document")
                    .header("Sec-Fetch-Mode", "navigate")
                    .header("Sec-Fetch-Site", "none")
                    .header("Sec-Fetch-User", "?1")
                    .build()
                htmlHttp.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val html = resp.body?.string().orEmpty()
                        val parsed = parseHtmlResults(html)
                        if (parsed.isNotEmpty()) {
                            lastHtmlFailure = null
                            return parsed
                        }
                        if (html.contains("anomaly-modal") || html.contains("challenge-form") || html.contains("captcha")) {
                            lastHtmlFailure = "DuckDuckGo presented a bot challenge"
                            Log.w(TAG, "DDG bot-challenge detected for '$rawQuery'")
                        }
                    } else {
                        lastHtmlFailure = "DDG rejected HTML request (HTTP ${resp.code})"
                        Log.w(TAG, "DDG HTML search HTTP ${resp.code} for query '$rawQuery'")
                    }
                }
            } catch (e: Exception) {
                lastHtmlFailure = e.message ?: "network error"
                Log.w(TAG, "DDG HTML fetch failed for '$rawQuery': ${e.message}")
            }
            if (attempt == 0) {
                kotlinx.coroutines.delay(800L)
            }
        }
        return emptyList()
    }

    /**
     * Parse the DuckDuckGo HTML search endpoint.
     *
     * FIX: blocks are split on `<div class="result ...` and each block is
     * parsed independently, so a title and its snippet can never pair with a
     * different result. The title regex is attribute-order-agnostic
     * (`<a[^>]*class="result__a"[^>]*>` matches live markup like
     * `<a rel="nofollow" class="result__a" href="...">`).
     */
    internal fun parseHtmlResults(html: String): List<SearchItem> {
        val results = mutableListOf<SearchItem>()
        try {
            val titleTagRegex = Regex("""<a[^>]*class="[^"]*result__a[^"]*"[^>]*>([\s\S]*?)</a>""")
            val hrefRegex = Regex("""href="([^"]+)"""")
            val snippetRegex = Regex("""<a[^>]*class="[^"]*result__snippet[^"]*"[^>]*>([\s\S]*?)</a>""")

            // Split into per-result blocks so titles/snippets can't misalign
            // across results. (`result__body` does NOT split — `\b` requires a
            // non-word char after "result", and "_" is a word char.)
            val blocks = html.split(Regex("""<div class="result\b""")).drop(1)
            for (block in blocks) {
                val titleMatch = titleTagRegex.find(block) ?: continue
                val hrefMatch = hrefRegex.find(titleMatch.value) ?: continue
                val snippetMatch = snippetRegex.find(block)
                val rawUrl = hrefMatch.groupValues[1]
                val title = decodeHtmlEntities(
                    titleMatch.groupValues[1].replace(Regex("<[^>]*>"), "").trim()
                )
                val snippet = if (snippetMatch != null) {
                    decodeHtmlEntities(snippetMatch.groupValues[1].replace(Regex("<[^>]*>"), "").trim())
                } else {
                    ""
                }

                // Extract target URL from DuckDuckGo redirect link /l/?uddg=...
                val cleanUrl = if (rawUrl.contains("uddg=")) {
                    URLDecoder.decode(
                        rawUrl.substringAfter("uddg=").substringBefore("&"),
                        StandardCharsets.UTF_8.name()
                    )
                } else {
                    rawUrl
                }

                if (title.isNotBlank() && cleanUrl.startsWith("http")) {
                    results.add(SearchItem(title, snippet, cleanUrl))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "HTML result regex parsing failed: ${e.message}")
        }
        return results
    }

    /**
     * Parse the Instant Answer API's `RelatedTopics` array, including NESTED
     * category objects (objects with a `Heading` and a `Topics` array, which
     * the old parser silently skipped because they have no top-level `Text`).
     */
    internal fun parseRelatedTopics(root: JsonObject): List<SearchItem> {
        val items = mutableListOf<SearchItem>()
        try {
            root["RelatedTopics"]?.jsonArray?.forEach { topicElem ->
                runCatching {
                    val obj = topicElem.jsonObject
                    val nested = obj["Topics"]
                    if (nested is JsonArray) {
                        nested.forEach { t ->
                            runCatching {
                                val to = t.jsonObject
                                val text = to["Text"]?.jsonPrimitive?.content.orEmpty()
                                val url = to["FirstURL"]?.jsonPrimitive?.content.orEmpty()
                                if (text.isNotBlank() && url.isNotBlank() && !AppGuardrail.isUriBlocked(url)) {
                                    items.add(
                                        SearchItem(
                                            title = decodeHtmlEntities(text.take(60)),
                                            snippet = decodeHtmlEntities(text),
                                            url = url
                                        )
                                    )
                                }
                            }
                        }
                    } else {
                        val text = obj["Text"]?.jsonPrimitive?.content.orEmpty()
                        val url = obj["FirstURL"]?.jsonPrimitive?.content.orEmpty()
                        if (text.isNotBlank() && url.isNotBlank() && !AppGuardrail.isUriBlocked(url)) {
                            items.add(
                                SearchItem(
                                    title = decodeHtmlEntities(text.take(60)),
                                    snippet = decodeHtmlEntities(text),
                                    url = url
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "RelatedTopics parsing failed: ${e.message}")
        }
        return items
    }
}
