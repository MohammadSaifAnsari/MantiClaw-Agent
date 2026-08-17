package com.manticlaw.app.agent

import com.manticlaw.app.data.search.ArxivSearchClient
import com.manticlaw.app.data.search.JinaReaderClient
import com.manticlaw.app.data.search.OpenMeteoClient
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class FreeSearchToolsTest {

    private val http = OkHttpClient()
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun testArxivAtomFeedParser() {
        val client = ArxivSearchClient(http)
        val sampleXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>http://arxiv.org/abs/2301.12345v1</id>
                <title>Direct Preference Optimization: Your Language Model is Secretly a Reward Model</title>
                <summary>We introduce DPO, an algorithm for training language models from preference data.</summary>
                <author><name>Rafael Rafailov</name></author>
                <author><name>Archit Sharma</name></author>
                <published>2023-05-29T17:58:22Z</published>
                <link href="http://arxiv.org/abs/2301.12345v1" rel="alternate" type="text/html"/>
                <link title="pdf" href="http://arxiv.org/pdf/2301.12345v1" rel="related" type="application/pdf"/>
              </entry>
            </feed>
        """.trimIndent()

        val papers = client.parseAtomFeed(sampleXml)
        assertEquals(1, papers.size)
        assertEquals("Direct Preference Optimization: Your Language Model is Secretly a Reward Model", papers[0].title)
        assertEquals(
            "We introduce DPO, an algorithm for training language models from preference data.",
            papers[0].summary
        )
        assertEquals(2, papers[0].authors.size)
        assertEquals("Rafael Rafailov", papers[0].authors[0])
        assertEquals("Archit Sharma", papers[0].authors[1])
        assertEquals("2023-05-29", papers[0].published)
        assertEquals("http://arxiv.org/abs/2301.12345v1", papers[0].paperUrl)
        assertEquals("http://arxiv.org/pdf/2301.12345v1", papers[0].pdfUrl)
    }

    @Test
    fun testOpenMeteoWmoCodeDescriptions() {
        val client = OpenMeteoClient(http, json)
        assertEquals("Clear sky", client.describeWmoCode(0))
        assertEquals("Mainly clear", client.describeWmoCode(1))
        assertEquals("Rain", client.describeWmoCode(61))
        assertEquals("Thunderstorm", client.describeWmoCode(95))
        assertEquals("Snow fall", client.describeWmoCode(71))
    }

    @Test
    fun testJinaReaderPageContentModel() {
        val page = JinaReaderClient.PageContent(
            url = "https://example.com/article",
            title = "Sample Article",
            markdown = "# Sample Article\n\nThis is the markdown body of the page.",
            isTruncated = false,
        )
        assertEquals("https://example.com/article", page.url)
        assertEquals("Sample Article", page.title)
        assertFalse(page.isTruncated)
        assertTrue(page.markdown.contains("markdown body"))
    }
}
