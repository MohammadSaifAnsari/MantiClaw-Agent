package com.manticlaw.app.agent

data class ParsedMessageContent(
    val thought: String,
    val mainText: String,
)

/**
 * Robust parser that separates internal thinking / reasoning / chain-of-thought
 * from the user-facing message text.
 *
 * Handles:
 * 1. SSE reasoning deltas (`reasoning_content` / `reasoning` fields)
 * 2. XML tags: `<thought>`, `<think>`, `<reasoning>`, `<reflection>`
 * 3. Scaffolding: `THOUGHT: ...`, `REASONING: ...`, `ACTION: ...`
 * 4. Meta-monologue heuristics on raw completions
 */
object MessageContentParser {
    private val thoughtTagRegex =
        Regex("(?s)<(?:thought|reasoning|think|reflection)>(.*?)(?:</(?:thought|reasoning|think|reflection)>|$)")

    // TOOL-CALL-SCAFFOLDING SCRUB (WEB-SEARCH FIX): a chat model that cannot
    // call tools sometimes REPRODUCES the function-call format from its
    // history as plain text — e.g. `{"name": "web_search_duckduckgo",
    // "arguments": "..."}`, `{"tool": "...", "input": {...}}`, or a
    // `<tool_call>...</tool_call>` XML block. The web-search injection puts an
    // assistant(tool_calls=web_search_duckduckgo) message into history, which
    // makes this very likely, and the "reply" then literally contains a tool
    // call. These patterns are scrubbed from the settled reply AND the live
    // streaming text (ChatScreen.stripStreamScaffolding).
    private val toolCallXmlRegex =
        Regex("(?s)<(?:tool_call|function_call|tool_use)>.*?</(?:tool_call|function_call|tool_use)>")
    private val toolCallJsonRegex =
        Regex("""\{"name"\s*:\s*"[^"]{1,80}"\s*,\s*"arguments"\s*:\s*"((?:[^"\\]|\\.)*)"\s*\}""")
    private val toolCallAnthropicRegex =
        Regex("""(?s)\{"tool"\s*:\s*"[^"]{1,80}"\s*,\s*"input"\s*:\s*\{.*?\}\s*\}""")

    // Unclosed openers (mid-stream): once a tool call starts streaming,
    // everything from the opener onward is dropped so the partial JSON/XML
    // never flashes in the streaming bubble.
    private val unclosedToolCallOpenerRegex = Regex(
        """(?s)<(?:tool_call|function_call|tool_use)>|""" +
            """\{"name"\s*:\s*"[^"]{1,80}"\s*,\s*"arguments"|""" +
            """\{"tool"\s*:\s*"[^"]{1,80}"\s*,\s*"input""""
    )

    /** Strip tool-call scaffolding (complete blocks + unclosed openers). */
    fun scrubToolCallScaffolding(raw: String): String {
        if (raw.isBlank()) return raw
        var out = toolCallXmlRegex.replace(raw, "")
        out = toolCallJsonRegex.replace(out, "")
        out = toolCallAnthropicRegex.replace(out, "")
        val opener = unclosedToolCallOpenerRegex.find(out)
            ?: return out.trim()
        return out.substring(0, opener.range.first).trim()
    }

    private val actionLineRegex = Regex("(?mi)^ACTION:\\s*")
    private val paragraphSplitRegex = Regex("\\n{1,2}")

    fun parse(
        raw: String,
        thoughtsList: List<String> = emptyList(),
        hasToolCalls: Boolean = false,
    ): ParsedMessageContent {
        val accumulatedThoughts = mutableListOf<String>()
        accumulatedThoughts.addAll(thoughtsList.filter { it.isNotBlank() })

        // Scrub tool-call scaffolding FIRST so a text-emitted function call
        // can never surface in the settled reply (or the raw fallback below).
        val scrubbed = scrubToolCallScaffolding(raw)
        var cleaned = scrubbed
        var tagThought = ""
        thoughtTagRegex.findAll(scrubbed).forEach { match ->
            val t = match.groupValues[1].trim()
            if (t.isNotEmpty()) {
                accumulatedThoughts.add(t)
                tagThought = if (tagThought.isEmpty()) t else "$tagThought\n\n$t"
            }
        }
        cleaned = thoughtTagRegex.replace(cleaned, "").trim()

        val lines = cleaned.lines()
        val inlineThoughtLines = mutableListOf<String>()
        val mainContentLines = mutableListOf<String>()
        var capturingThought = false
        val hasActionLine = cleaned.contains(actionLineRegex)

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("THOUGHT:", ignoreCase = true) ||
                trimmed.startsWith("REASONING:", ignoreCase = true) ||
                trimmed.startsWith("PLAN:", ignoreCase = true) ||
                trimmed.startsWith("INTERNAL MONOLOGUE:", ignoreCase = true)
            ) {
                capturingThought = true
                val content = trimmed.substringAfter(":").trim()
                if (content.isNotEmpty()) inlineThoughtLines.add(content)
            } else if (trimmed.startsWith("ACTION:", ignoreCase = true) ||
                trimmed.startsWith("RESPONSE:", ignoreCase = true) ||
                trimmed.startsWith("ANSWER:", ignoreCase = true) ||
                trimmed.startsWith("OUTPUT:", ignoreCase = true)
            ) {
                capturingThought = false
                val content = trimmed.substringAfter(":").trim()
                if (content.isNotEmpty()) mainContentLines.add(content)
            } else if (capturingThought) {
                inlineThoughtLines.add(line)
            } else {
                if (!trimmed.startsWith("ACTION:", ignoreCase = true)) {
                    mainContentLines.add(line)
                }
            }
        }

        val inlineThoughtText = inlineThoughtLines.joinToString("\n").trim()
        val mainTextFromLines = mainContentLines.joinToString("\n").trim()

        // Multi-line heuristic: if no explicit thought/tag was extracted,
        // but the first line/paragraph is an obvious internal monologue
        // (e.g. "The user is greeting me...", "I should respond with...")
        // followed by the actual answer ("Hi! How can I help you?"):
        var heuristicThought = ""
        var heuristicMainText = mainTextFromLines
        if (tagThought.isEmpty() && inlineThoughtText.isEmpty() && accumulatedThoughts.isEmpty()) {
            val paragraphs = mainTextFromLines.split(paragraphSplitRegex).map { it.trim() }.filter { it.isNotEmpty() }
            if (paragraphs.size >= 2) {
                val firstPara = paragraphs[0]
                val isMetaThought = isLikelyInternalMonologue(firstPara)
                if (isMetaThought) {
                    heuristicThought = firstPara
                    heuristicMainText = paragraphs.drop(1).joinToString("\n\n")
                }
            }
        }

        val (finalThought, finalMainText) = when {
            // Case A: Explicit thoughts list
            accumulatedThoughts.isNotEmpty() -> {
                Pair(accumulatedThoughts.joinToString("\n\n").trim(), cleaned)
            }
            // Case B: Model emitted <thought> / <think> tag followed by answer
            tagThought.isNotEmpty() && mainTextFromLines.isNotEmpty() -> {
                Pair(tagThought, mainTextFromLines)
            }
            // Case C: Action step with thought scaffolding
            (hasToolCalls || hasActionLine) && inlineThoughtText.isNotEmpty() -> {
                Pair(inlineThoughtText, mainTextFromLines)
            }
            // Case D: Heuristic meta-monologue separation
            heuristicThought.isNotEmpty() -> {
                Pair(heuristicThought, heuristicMainText)
            }
            // Case E: Pure conversational reply that had THOUGHT: prefix
            inlineThoughtText.isNotEmpty() && mainTextFromLines.isEmpty() -> {
                Pair("", inlineThoughtText)
            }
            // Case F: Pure tag thought only
            tagThought.isNotEmpty() && mainTextFromLines.isEmpty() -> {
                Pair(tagThought, "")
            }
            // Case G: Normal clean text
            else -> {
                Pair("", cleaned.ifBlank { scrubbed.trim() })
            }
        }

        return ParsedMessageContent(
            thought = finalThought,
            mainText = finalMainText
        )
    }

    private fun isLikelyInternalMonologue(text: String): Boolean {
        val lower = text.lowercase()
        return lower.startsWith("the user is ") ||
            lower.startsWith("the user wants ") ||
            lower.startsWith("the user asked ") ||
            lower.startsWith("the user said ") ||
            lower.startsWith("the user greeted ") ||
            lower.startsWith("i should respond ") ||
            lower.startsWith("i should reply ") ||
            lower.startsWith("i will respond ") ||
            lower.startsWith("i need to ") ||
            lower.startsWith("thinking process:") ||
            lower.startsWith("internal monologue:")
    }
}
