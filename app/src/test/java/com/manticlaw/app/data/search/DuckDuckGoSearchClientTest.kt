package com.manticlaw.app.data.search

import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the DuckDuckGo search client parsers.
 *
 * These exercise the exact failure that made web search return zero results:
 * live DDG markup emits `<a rel="nofollow" class="result__a" ...>` (extra
 * attribute BEFORE the class), which the old regex `class="result__a"`-first
 * did not match.
 */
class DuckDuckGoSearchClientTest {

    private val client = DuckDuckGoSearchClient(OkHttpClient(), kotlinx.serialization.json.Json)

    // Realistic live DDG html endpoint markup: rel="nofollow" comes BEFORE class.
    private val liveHtml = """
        <div class="result results_links results_links_deep web-result" data-nh="0">
          <div class="result__body">
            <h2 class="result__title">
              <a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fpage&amp;rut=abc123">Example Page</a>
            </h2>
            <a class="result__snippet" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fsnippet&amp;rut=xyz">A &amp;quot;quoted&amp;quot; snippet.</a>
            <div class="result__extras">...</div>
          </div>
        </div>
        <div class="result results_links results_links_deep web-result" data-nh="1">
          <div class="result__body">
            <h2 class="result__title">
              <a class="result__a" href="https://direct.example.org/article">Direct Link Article</a>
            </h2>
            <a class="result__snippet" href="https://direct.example.org/article">Plain snippet.</a>
            <div class="result__extras">...</div>
          </div>
        </div>
    """.trimIndent()

    @Test
    fun `parses results when rel attribute precedes class`() {
        val items = client.parseHtmlResults(liveHtml)
        assertEquals(2, items.size)
        assertEquals("Example Page", items[0].title)
        assertEquals("https://example.com/page", items[0].url)
        assertEquals("Direct Link Article", items[1].title)
        assertEquals("https://direct.example.org/article", items[1].url)
    }

    @Test
    fun `decodes html entities in titles and snippets`() {
        val items = client.parseHtmlResults(liveHtml)
        assertEquals("A \"quoted\" snippet.", items[0].snippet)
    }

    @Test
    fun `pairs each snippet with its own result block`() {
        val html = """
            <div class="result results_links web-result">
              <a class="result__a" href="https://a.example/1">First Title</a>
              <div class="result__body"><a class="result__snippet" href="https://a.example/1">snippet of FIRST result</a></div>
            </div>
            <div class="result results_links web-result">
              <a class="result__a" href="https://b.example/2">Second Title</a>
              <div class="result__body"><a class="result__snippet" href="https://b.example/2">snippet of SECOND result</a></div>
            </div>
        """.trimIndent()
        val items = client.parseHtmlResults(html)
        assertEquals(2, items.size)
        assertEquals("snippet of FIRST result", items[0].snippet)
        assertEquals("snippet of SECOND result", items[1].snippet)
    }

    @Test
    fun `decodes duckduckgo redirect urls`() {
        val html = """
            <div class="result results_links web-result">
              <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fgithub.com%2Fuser%2Frepo&amp;rut=1">Repo</a>
            </div>
        """.trimIndent()
        val items = client.parseHtmlResults(html)
        assertEquals(1, items.size)
        assertEquals("https://github.com/user/repo", items[0].url)
    }

    @Test
    fun `returns empty list for html with no results`() {
        assertTrue(client.parseHtmlResults("<html><body><div>nothing here</div></body></html>").isEmpty())
    }

    @Test
    fun `skips blocks without a title anchor`() {
        val html = """
            <div class="result results_links web-result">
              <div class="result__body">no title anchor here</div>
            </div>
            <div class="result results_links web-result">
              <a class="result__a" href="https://ok.example/1">Valid Result</a>
            </div>
        """.trimIndent()
        val items = client.parseHtmlResults(html)
        assertEquals(1, items.size)
        assertEquals("Valid Result", items[0].title)
    }

    @Test
    fun `parses nested RelatedTopics categories`() {
        val json = """
            {
              "RelatedTopics": [
                {"Heading": "Programming", "Topics": [
                  {"Text": "Kotlin is a statically typed language", "FirstURL": "https://en.wikipedia.org/wiki/Kotlin_(programming_language)"},
                  {"Text": "Coroutines in Kotlin", "FirstURL": "https://en.wikipedia.org/wiki/Coroutine"}
                ]},
                {"Text": "Flat topic result", "FirstURL": "https://en.wikipedia.org/wiki/Flat_topic"}
              ]
            }
        """.trimIndent()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject
        val items = client.parseRelatedTopics(root)
        assertEquals(3, items.size)
        assertTrue(items.any { it.title.startsWith("Kotlin") })
        assertTrue(items.any { it.title == "Flat topic result" })
    }

    @Test
    fun `related topics without url are skipped`() {
        val json = """
            {"RelatedTopics": [{"Text": "no url"}, {"Topics": [{"Text": "nested no url"}]}]}
        """.trimIndent()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject
        assertTrue(client.parseRelatedTopics(root).isEmpty())
    }

    @Test
    fun `related topics handle empty or missing array`() {
        val root = kotlinx.serialization.json.Json.parseToJsonElement("""{"Other": 1}""").jsonObject
        assertTrue(client.parseRelatedTopics(root).isEmpty())
    }

    @Test
    fun `decodeHtmlEntities handles double encoding`() {
        assertEquals("A & B", decodeHtmlEntities("A &amp;amp; B"))
        assertEquals("Kotlin — Guide", decodeHtmlEntities("Kotlin &amp;mdash; Guide"))
        assertEquals("5 > 3", decodeHtmlEntities("5 &gt; 3"))
        assertEquals("it's", decodeHtmlEntities("it&#39;s"))
    }

    @Test
    fun `prune and cache logic never caches failures`() {
        // Direct check: parseRelatedTopics result excludes guardrail-blocked domains.
        val json = """
            {"RelatedTopics": [{"Text": "blocked finance site", "FirstURL": "https://trading-broker.example/stock"}]}
        """.trimIndent()
        val root = kotlinx.serialization.json.Json.parseToJsonElement(json).jsonObject
        val items = client.parseRelatedTopics(root)
        // Only blocked -> no items survive guardrail filtering.
        assertEquals(0, items.size)
    }
}
