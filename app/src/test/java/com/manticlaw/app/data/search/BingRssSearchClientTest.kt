package com.manticlaw.app.data.search

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the Bing RSS feed parser — the keyless web/news search
 * backend wired to the Settings "Search Engine" selector.
 */
class BingRssSearchClientTest {

    private val client = BingRssSearchClient(OkHttpClient())

    private val sampleFeed = """
        <?xml version="1.0" encoding="UTF-8"?>
        <rss version="2.0">
          <channel>
            <title>kotlin coroutines - Bing</title>
            <item>
              <title>Kotlin Coroutines Guide &amp;mdash; Tutorial</title>
              <link>https://example.com/kotlin-coroutines</link>
              <description><![CDATA[Learn <b>coroutines</b> step by step.]]></description>
            </item>
            <item>
              <title>Another Result</title>
              <link>https://example.com/another</link>
              <description>Plain description.</description>
            </item>
            <item>
              <title>No Link Item</title>
              <description>Missing a link tag, should be skipped.</description>
            </item>
          </channel>
        </rss>
    """.trimIndent()

    @Test
    fun `parses rss items with title link and description`() {
        val items = client.parseRssResults(sampleFeed)
        assertEquals(2, items.size)
        assertEquals("Kotlin Coroutines Guide — Tutorial", items[0].title)
        assertEquals("https://example.com/kotlin-coroutines", items[0].url)
        assertEquals("Plain description.", items[1].snippet)
    }

    @Test
    fun `strips cdata from descriptions`() {
        val items = client.parseRssResults(sampleFeed)
        assertTrue(items[0].snippet.startsWith("Learn "))
        assertTrue(items[0].snippet.contains("step by step"))
    }

    @Test
    fun `skips items without a valid http link`() {
        val items = client.parseRssResults(sampleFeed)
        assertTrue(items.none { it.title == "No Link Item" })
    }

    @Test
    fun `returns empty for non rss content`() {
        assertTrue(client.parseRssResults("<html><body>not rss</body></html>").isEmpty())
    }

    @Test
    fun `filters guardrail blocked finance domains`() {
        val feed = """
            <rss><channel>
              <item>
                <title>PayPal login</title>
                <link>https://paypal.com/login</link>
                <description>d</description>
              </item>
              <item>
                <title>Good article</title>
                <link>https://example.com/article</link>
                <description>d</description>
              </item>
            </channel></rss>
        """.trimIndent()
        val items = client.parseRssResults(feed)
        assertEquals(1, items.size)
        assertEquals("Good article", items[0].title)
    }

    @Test
    fun `decodes nested entity encoded titles`() {
        val feed = """
            <rss><channel>
              <item>
                <title>&lt;b&gt;HTML&lt;/b&gt; &amp;amp; more</title>
                <link>https://example.com/1</link>
                <description>desc</description>
              </item>
            </channel></rss>
        """.trimIndent()
        val items = client.parseRssResults(feed)
        assertEquals("<b>HTML</b> & more", items[0].title)
    }
}
