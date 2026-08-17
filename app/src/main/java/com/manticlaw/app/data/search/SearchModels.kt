package com.manticlaw.app.data.search

import kotlinx.serialization.Serializable

/** One web-search hit. */
@Serializable
data class SearchItem(
    val title: String,
    val snippet: String,
    val url: String
)

/**
 * Unified result shape for every web-search backend.
 *
 * [failure] is non-null when the backend reported a hard error (bot-challenge
 * HTTP 403, network failure, etc.) — callers must NOT treat this as "no
 * results". Failed responses are never cached.
 */
@Serializable
data class SearchResponse(
    val query: String,
    val abstract: String,
    val abstractSource: String,
    val abstractUrl: String,
    val results: List<SearchItem>,
    val engine: String = "",
    val failure: String? = null,
)

/**
 * Decode common HTML entities (named + numeric) that search HTML/RSS pages
 * contain. Runs at most twice to resolve double-encoded forms (&amp;amp;).
 */
internal fun decodeHtmlEntities(input: String): String {
    var s = input
    repeat(2) {
        s = s
            .replace("&amp;amp;", "&amp;")
            .replace("&amp;lt;", "&lt;")
            .replace("&amp;gt;", "&gt;")
            .replace("&amp;quot;", "&quot;")
            .replace("&amp;#39;", "&#39;")
            .replace("&amp;apos;", "&apos;")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&#x2F;", "/")
            .replace("&#x2f;", "/")
            .replace("&nbsp;", " ")
            .replace("&ndash;", "–")
            .replace("&mdash;", "—")
            .replace("&lsquo;", "'")
            .replace("&rsquo;", "'")
            .replace("&ldquo;", "\"")
            .replace("&rdquo;", "\"")
            .replace("&hellip;", "…")
            .replace("&copy;", "©")
            .replace("&middot;", "·")
        // Decimal numeric entities: &#1234;
        s = Regex("&#(\\d+);").replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            if (Character.isValidCodePoint(code)) {
                String(Character.toChars(code))
            } else {
                m.value
            }
        }
        // Hex numeric entities: &#x1f600;
        s = Regex("&#[xX]([0-9a-fA-F]+);").replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull(16) ?: return@replace m.value
            if (Character.isValidCodePoint(code)) {
                String(Character.toChars(code))
            } else {
                m.value
            }
        }
    }
    return s
}
