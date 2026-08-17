package com.manticlaw.app.data.search

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * ArXiv Search client for Manticlaw.
 *
 * Searches academic and scientific papers using the official free ArXiv API:
 * `http://export.arxiv.org/api/query?search_query=all:<query>&start=0&max_results=<limit>`
 */
@Singleton
class ArxivSearchClient @Inject constructor(
    private val http: OkHttpClient,
) {
    companion object {
        private const val TAG = "ArxivSearchClient"
        private const val ARXIV_API = "https://export.arxiv.org/api/query?search_query=all:%s&start=0&max_results=%d"
    }

    data class ArxivPaper(
        val title: String,
        val summary: String,
        val authors: List<String>,
        val published: String,
        val paperUrl: String,
        val pdfUrl: String,
    )

    data class ArxivResult(
        val papers: List<ArxivPaper>,
        val error: String? = null,
    )

    suspend fun search(query: String, maxResults: Int = 4): ArxivResult = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isBlank()) return@withContext ArxivResult(emptyList())

        val limit = maxResults.coerceIn(1, 10)
        try {
            val encoded = URLEncoder.encode(clean, StandardCharsets.UTF_8.name())
            val url = String.format(ARXIV_API, encoded, limit)

            val client = http.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()

            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Manticlaw/1.1.0 (Android; ArXiv Client)")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext ArxivResult(emptyList(), "ArXiv returned HTTP ${resp.code}")
                }

                val xml = resp.body?.string().orEmpty()
                if (xml.isBlank()) {
                    return@withContext ArxivResult(emptyList(), "Empty response from ArXiv.")
                }

                val papers = parseAtomFeed(xml)
                ArxivResult(papers)
            }
        } catch (e: Exception) {
            Log.w(TAG, "ArXiv search failed for '$query': ${e.message}")
            ArxivResult(emptyList(), "ArXiv search failed: ${e.message}")
        }
    }

    fun parseAtomFeed(xml: String): List<ArxivPaper> {
        val papers = mutableListOf<ArxivPaper>()
        try {
            val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = false
            val builder = factory.newDocumentBuilder()
            val doc = builder.parse(java.io.ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
            val entries = doc.getElementsByTagName("entry")

            for (i in 0 until entries.length) {
                val entryNode = entries.item(i)
                if (entryNode.nodeType != org.w3c.dom.Node.ELEMENT_NODE) continue
                val el = entryNode as org.w3c.dom.Element

                val title = el.getElementsByTagName("title").item(0)?.textContent.orEmpty().replace("\n", " ").trim()
                val summary = el.getElementsByTagName(
                    "summary"
                ).item(0)?.textContent.orEmpty().replace("\n", " ").trim()
                val published = el.getElementsByTagName("published").item(0)?.textContent.orEmpty().take(10).trim()

                val authorNodes = el.getElementsByTagName("author")
                val authors = mutableListOf<String>()
                for (j in 0 until authorNodes.length) {
                    val authorEl = authorNodes.item(j) as? org.w3c.dom.Element
                    val name = authorEl?.getElementsByTagName("name")?.item(0)?.textContent.orEmpty().trim()
                    if (name.isNotBlank()) authors.add(name)
                }

                var paperUrl = ""
                var pdfUrl = ""
                val linkNodes = el.getElementsByTagName("link")
                for (j in 0 until linkNodes.length) {
                    val linkEl = linkNodes.item(j) as? org.w3c.dom.Element
                    val href = linkEl?.getAttribute("href").orEmpty()
                    val titleAttr = linkEl?.getAttribute("title").orEmpty()
                    if (titleAttr.equals("pdf", ignoreCase = true) || href.contains("/pdf/")) {
                        pdfUrl = href
                    } else if (paperUrl.isBlank() && href.isNotBlank()) {
                        paperUrl = href
                    }
                }

                if (title.isNotBlank()) {
                    papers.add(
                        ArxivPaper(
                            title = title,
                            summary = summary,
                            authors = authors,
                            published = published,
                            paperUrl = paperUrl,
                            pdfUrl = pdfUrl,
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse ArXiv XML feed: ${e.message}")
        }
        return papers
    }
}
