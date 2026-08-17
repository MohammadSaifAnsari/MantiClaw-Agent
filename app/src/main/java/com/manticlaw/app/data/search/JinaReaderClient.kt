package com.manticlaw.app.data.search

import android.util.Log
import com.manticlaw.app.guardrail.AppGuardrail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Jina Reader client for Manticlaw.
 *
 * Converts any URL into clean, LLM-friendly markdown using `https://r.jina.ai/<url>`.
 * Does not require any API keys or a local browser engine.
 */
@Singleton
class JinaReaderClient @Inject constructor(
    private val http: OkHttpClient,
) {
    companion object {
        private const val TAG = "JinaReaderClient"
        private const val JINA_BASE_URL = "https://r.jina.ai/"
        private const val MAX_CHARS = 8000
    }

    data class PageContent(
        val url: String,
        val title: String,
        val markdown: String,
        val isTruncated: Boolean = false,
    )

    suspend fun read(targetUrl: String): PageContent? = withContext(Dispatchers.IO) {
        val cleanUrl = targetUrl.trim()
        if (cleanUrl.isBlank() || (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://"))) {
            Log.w(TAG, "Invalid URL provided to Jina Reader: '$targetUrl'")
            return@withContext null
        }

        if (AppGuardrail.isUriBlocked(cleanUrl)) {
            Log.w(TAG, "URL is blocked by AppGuardrail: '$cleanUrl'")
            return@withContext null
        }

        val jinaUrl = JINA_BASE_URL + cleanUrl
        try {
            val req = Request.Builder()
                .url(jinaUrl)
                .header("Accept", "text/plain")
                .header("User-Agent", "Manticlaw/1.1.0 (Android; Agentic Assistant)")
                .header("X-No-Cache", "true")
                .header("X-Target-Selector", "article, main, #content, .post-content, body")
                .build()

            val client = http.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Jina Reader returned HTTP ${resp.code} for '$cleanUrl'")
                    return@withContext null
                }

                val body = resp.body?.string().orEmpty().trim()
                if (body.isBlank()) {
                    return@withContext null
                }

                if (AppGuardrail.isBlocked(body)) {
                    Log.w(TAG, "Jina content blocked by AppGuardrail.")
                    return@withContext null
                }

                // Extract title if present in Jina's header output (e.g. "Title: ...\n")
                var title = ""
                val lines = body.lines()
                for (line in lines.take(10)) {
                    if (line.startsWith("Title:", ignoreCase = true)) {
                        title = line.substringAfter(":").trim()
                        break
                    } else if (line.startsWith("# ")) {
                        title = line.removePrefix("# ").trim()
                        break
                    }
                }

                val isTruncated = body.length > MAX_CHARS
                val markdown = if (isTruncated) {
                    body.take(MAX_CHARS) + "\n\n... [Content truncated for length] ..."
                } else {
                    body
                }

                PageContent(
                    url = cleanUrl,
                    title = title.ifBlank { cleanUrl },
                    markdown = markdown,
                    isTruncated = isTruncated,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Jina Reader failed for '$cleanUrl': ${e.message}")
            null
        }
    }
}
