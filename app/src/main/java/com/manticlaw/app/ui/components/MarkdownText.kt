package com.manticlaw.app.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.manticlaw.app.core.theme.ManticlawBorder
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.core.theme.ManticlawSpacing

/**
 * Rich Compose Markdown & Syntax Highlighting renderer inspired by Markwon & Compose-RichText.
 * Supports headings, syntax-highlighted code blocks, tables, blockquotes, bullet/numbered lists, inline formatting, and clickable links.
 */
@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onBackground,
) {
    val ctx = LocalContext.current
    val linkColor = MaterialTheme.colorScheme.primary
    val onUrlClick = remember(ctx) {
        {
                url: String ->
            if (!com.manticlaw.app.guardrail.AppGuardrail.isUriBlocked(url)) {
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(intent)
                }
            }
            Unit
        }
    }
    val blocks = remember(text, linkColor) { parseMarkdownBlocks(text, linkColor, onUrlClick) }

    Column(modifier = modifier) {
        blocks.forEachIndexed { index, block ->
            if (index > 0) Spacer(Modifier.height(ManticlawSpacing.Sm))
            when (block) {
                is MarkdownBlock.Heading -> {
                    Text(
                        text = block.annotatedContent,
                        style = when (block.level) {
                            1 -> MaterialTheme.typography.titleLarge
                            2 -> MaterialTheme.typography.titleMedium
                            else -> MaterialTheme.typography.titleSmall
                        },
                        fontWeight = FontWeight.Bold,
                        color = color,
                    )
                }
                is MarkdownBlock.CodeBlock -> {
                    CodeBlockView(language = block.language, code = block.code)
                }
                is MarkdownBlock.Table -> {
                    TableView(headers = block.headers, rows = block.rows, color = color)
                }
                is MarkdownBlock.Blockquote -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                            .border(
                                border = androidx.compose.foundation.BorderStroke(
                                    ManticlawBorder.Thick,
                                    MaterialTheme.colorScheme.primary
                                )
                            )
                            .padding(horizontal = ManticlawSpacing.Md, vertical = ManticlawSpacing.Sm)
                    ) {
                        Text(
                            text = block.annotatedContent,
                            style = MaterialTheme.typography.bodyMedium,
                            color = color,
                        )
                    }
                }
                is MarkdownBlock.BulletItem -> {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "• ",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = block.annotatedContent,
                            style = MaterialTheme.typography.bodyMedium.copy(color = color),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                is MarkdownBlock.NumberedItem -> {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "${block.number}. ",
                            fontFamily = ManticlawMono,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = block.annotatedContent,
                            style = MaterialTheme.typography.bodyMedium.copy(color = color),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                is MarkdownBlock.Paragraph -> {
                    Text(
                        text = block.annotatedContent,
                        style = MaterialTheme.typography.bodyMedium.copy(color = color),
                    )
                }
            }
        }
    }
}

/** Composable shimmer placeholder for streaming thoughts (valentinilk/compose-shimmer style) */
@Composable
fun ThinkingShimmerPlaceholder(
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val translateAnim by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1000f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer_anim"
    )

    val shimmerColors = listOf(
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
        MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
    )

    val brush = Brush.linearGradient(
        colors = shimmerColors,
        start = Offset(translateAnim - 200f, 0f),
        end = Offset(translateAnim, 200f)
    )

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth(0.85f)
                .height(14.dp)
                .background(brush, RoundedCornerShape(4.dp))
        )
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.6f)
                .height(14.dp)
                .background(brush, RoundedCornerShape(4.dp))
        )
    }
}

private sealed class MarkdownBlock {
    data class Heading(val level: Int, val annotatedContent: AnnotatedString) : MarkdownBlock()
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock()
    data class Table(val headers: List<AnnotatedString>, val rows: List<List<AnnotatedString>>) : MarkdownBlock()
    data class Blockquote(val annotatedContent: AnnotatedString) : MarkdownBlock()
    data class BulletItem(val annotatedContent: AnnotatedString) : MarkdownBlock()
    data class NumberedItem(val number: String, val annotatedContent: AnnotatedString) : MarkdownBlock()
    data class Paragraph(val annotatedContent: AnnotatedString) : MarkdownBlock()
}

private fun parseMarkdownBlocks(rawText: String, linkColor: Color, onUrlClick: (String) -> Unit): List<MarkdownBlock> {
    val result = mutableListOf<MarkdownBlock>()
    val lines = rawText.lines()
    var inCode = false
    var codeLang = ""
    val codeSb = StringBuilder()

    var i = 0
    while (i < lines.size) {
        val line = lines[i]

        if (line.trimStart().startsWith("```")) {
            if (inCode) {
                result.add(MarkdownBlock.CodeBlock(codeLang, codeSb.toString().trimEnd()))
                codeSb.clear()
                inCode = false
            } else {
                inCode = true
                codeLang = line.trimStart().removePrefix("```").trim()
            }
            i++
            continue
        }

        if (inCode) {
            codeSb.appendLine(line)
            i++
            continue
        }

        val trimmed = line.trim()

        // Markdown Table detection: starts and contains '|'
        if (trimmed.startsWith("|") && trimmed.endsWith("|") && i + 1 < lines.size && lines[i + 1].contains("---")) {
            val headers = trimmed.split("|").map { it.trim() }.filter { it.isNotEmpty() }
                .map { renderInlineMarkdown(it, linkColor, onUrlClick) }
            i += 2 // skip header and divider line
            val rows = mutableListOf<List<AnnotatedString>>()
            while (i < lines.size && lines[i].trim().startsWith("|") && lines[i].trim().endsWith("|")) {
                val rowCells = lines[i].trim().split("|").map { it.trim() }.filter { it.isNotEmpty() }
                    .map { renderInlineMarkdown(it, linkColor, onUrlClick) }
                rows.add(rowCells)
                i++
            }
            result.add(MarkdownBlock.Table(headers, rows))
            continue
        }

        val numberedMatch = numberedItemRegex.find(trimmed)

        when {
            trimmed.startsWith("#") -> {
                val level = trimmed.takeWhile { it == '#' }.length
                val content = trimmed.removePrefix("#".repeat(level)).trim()
                result.add(MarkdownBlock.Heading(level, renderInlineMarkdown(content, linkColor, onUrlClick)))
            }
            trimmed.startsWith(">") -> {
                result.add(
                    MarkdownBlock.Blockquote(
                        renderInlineMarkdown(trimmed.removePrefix(">").trim(), linkColor, onUrlClick)
                    )
                )
            }
            trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                result.add(MarkdownBlock.BulletItem(renderInlineMarkdown(trimmed.substring(2), linkColor, onUrlClick)))
            }
            numberedMatch != null -> {
                result.add(
                    MarkdownBlock.NumberedItem(
                        numberedMatch.groupValues[1],
                        renderInlineMarkdown(numberedMatch.groupValues[2], linkColor, onUrlClick)
                    )
                )
            }
            trimmed.isNotBlank() -> {
                result.add(MarkdownBlock.Paragraph(renderInlineMarkdown(line, linkColor, onUrlClick)))
            }
        }
        i++
    }

    if (inCode && codeSb.isNotEmpty()) {
        result.add(MarkdownBlock.CodeBlock(codeLang, codeSb.toString().trimEnd()))
    }

    return result.ifEmpty { listOf(MarkdownBlock.Paragraph(renderInlineMarkdown(rawText, linkColor, onUrlClick))) }
}

@Composable
private fun TableView(
    headers: List<AnnotatedString>,
    rows: List<List<AnnotatedString>>,
    color: Color,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
        border = androidx.compose.foundation.BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            // Header Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                headers.forEach { h ->
                    Text(
                        text = h,
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            // Data Rows
            rows.forEachIndexed { rIdx, row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (rIdx % 2 == 1) {
                                MaterialTheme.colorScheme.surface.copy(
                                    alpha = 0.2f
                                )
                            } else {
                                Color.Transparent
                            }
                        )
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    row.forEach { cell ->
                        Text(
                            text = cell,
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = color,
                            modifier = Modifier.padding(horizontal = 6.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockView(language: String, code: String) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(2000)
            copied = false
        }
    }

    val highlightedCode = remember(code, language) {
        highlightSyntax(code, language)
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = androidx.compose.foundation.BorderStroke(
            ManticlawBorder.Thin,
            MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = (if (language.isNotBlank()) language else "CODE").uppercase(),
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    onClick = {
                        val clipboard = context.getSystemService(
                            android.content.Context.CLIPBOARD_SERVICE
                        ) as android.content.ClipboardManager
                        val clip = android.content.ClipData.newPlainText("Code snippet", code)
                        clipboard.setPrimaryClip(clip)
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        copied = true
                    },
                    shape = RoundedCornerShape(4.dp),
                    color = if (copied) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.surface,
                    border = androidx.compose.foundation.BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                            contentDescription = "Copy code",
                            tint = if (copied) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (copied) "COPIED" else "COPY",
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (copied) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = highlightedCode,
                fontFamily = ManticlawMono,
                fontSize = 11.sp,
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            )
        }
    }
}

/** Syntax highlighting engine for Kotlin, Python, JS, JSON, and Shell */
private fun highlightSyntax(code: String, language: String): AnnotatedString = buildAnnotatedString {
    val keywords = hashSetOf(
        "fun", "val", "var", "class", "interface", "object", "override", "private", "public",
        "protected", "internal", "return", "if", "else", "when", "for", "while", "do", "try",
        "catch", "finally", "throw", "import", "package", "data", "sealed", "enum", "suspend",
        "inline", "reified", "constructor", "init", "companion", "def", "async", "await",
        "from", "lambda", "yield", "with", "as", "pass", "function", "const", "let", "export",
        "default", "null", "true", "false", "this", "super", "select", "where", "from"
    )

    val lines = code.lines()
    lines.forEachIndexed { lineIdx, line ->
        if (lineIdx > 0) append("\n")
        var i = 0
        while (i < line.length) {
            // Comment
            if (line.startsWith("//", i) || (language.equals("python", ignoreCase = true) && line.startsWith("#", i))) {
                withStyle(SpanStyle(color = Color(0xFF757575), fontStyle = FontStyle.Italic)) {
                    append(line.substring(i))
                }
                break
            }

            // String literals
            if (line[i] == '"' || line[i] == '\'') {
                val quote = line[i]
                val endQuote = line.indexOf(quote, i + 1)
                val strContent = if (endQuote != -1) line.substring(i, endQuote + 1) else line.substring(i)
                withStyle(SpanStyle(color = Color(0xFFA5D6A7))) { // Light Emerald Green
                    append(strContent)
                }
                i += strContent.length
                continue
            }

            // Word token (keywords, types, identifiers)
            if (line[i].isLetter() || line[i] == '_') {
                val start = i
                while (i < line.length && (line[i].isLetterOrDigit() || line[i] == '_')) i++
                val word = line.substring(start, i)
                when {
                    word in keywords -> {
                        withStyle(SpanStyle(color = Color(0xFF80CBC4), fontWeight = FontWeight.Bold)) { // Cyan / Teal
                            append(word)
                        }
                    }
                    word.first().isUpperCase() -> {
                        withStyle(SpanStyle(color = Color(0xFFFFCB6B))) { // Warm Gold Type
                            append(word)
                        }
                    }
                    else -> append(word)
                }
                continue
            }

            // Numbers
            if (line[i].isDigit()) {
                val start = i
                while (i < line.length && (line[i].isDigit() || line[i] == '.' || line[i] == 'f' || line[i] == 'L')) i++
                val num = line.substring(start, i)
                withStyle(SpanStyle(color = Color(0xFFFFAB91))) { // Coral Orange
                    append(num)
                }
                continue
            }

            append(line[i])
            i++
        }
    }
}

private val markdownLinkRegex = Regex("\\[([^\\]]+)\\]\\(([^)\\s]+)\\)")
private val urlRegex = Regex("(https?://[\\w\\d:#@%/;\$()~_?\\+-=\\.\\&]+)")

// Hoisted from parseMarkdownBlocks — it was recompiled on every markdown
// re-parse, which happens per streaming token on the growing message.
private val numberedItemRegex = Regex("^(\\d+)\\.\\s+(.+)$")

private fun renderInlineMarkdown(text: String, linkColor: Color, onLinkClick: (String) -> Unit) = buildAnnotatedString {
    val parts = text.split("`")

    parts.forEachIndexed { index, part ->
        if (index % 2 == 1) {
            // Inline code block
            withStyle(
                style = SpanStyle(
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp,
                    background = Color(0x1F888888),
                    color = Color(0xFF80CBC4),
                )
            ) {
                append(part)
            }
        } else {
            // Bold, markdown links ([title](url)) & raw URL parsing
            val boldParts = part.split("**")
            boldParts.forEachIndexed { bIndex, bPart ->
                if (bIndex % 2 == 1) {
                    withStyle(style = SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(bPart)
                    }
                } else {
                    var lastIndex = 0
                    markdownLinkRegex.findAll(bPart).forEach { match ->
                        if (match.range.first > lastIndex) {
                            appendUrlOrPlain(bPart.substring(lastIndex, match.range.first), linkColor, onLinkClick)
                        }
                        val title = match.groupValues[1]
                        val target = match.groupValues[2]
                        withLink(
                            LinkAnnotation.Clickable(
                                tag = "URL",
                                styles = TextLinkStyles(
                                    style = SpanStyle(
                                        color = linkColor,
                                        textDecoration = TextDecoration.Underline,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                ),
                                linkInteractionListener = { onLinkClick(target) },
                            )
                        ) {
                            append(title)
                        }
                        lastIndex = match.range.last + 1
                    }
                    if (lastIndex < bPart.length) {
                        appendUrlOrPlain(bPart.substring(lastIndex), linkColor, onLinkClick)
                    }
                }
            }
        }
    }
}

private fun AnnotatedString.Builder.appendUrlOrPlain(s: String, linkColor: Color, onLinkClick: (String) -> Unit) {
    var lastIndex = 0
    urlRegex.findAll(s).forEach { match ->
        if (match.range.first > lastIndex) {
            append(s.substring(lastIndex, match.range.first))
        }
        val url = match.value
        withLink(
            LinkAnnotation.Clickable(
                tag = "URL",
                styles = TextLinkStyles(
                    style = SpanStyle(
                        color = linkColor,
                        textDecoration = TextDecoration.Underline,
                        fontWeight = FontWeight.SemiBold,
                    )
                ),
                linkInteractionListener = { onLinkClick(url) },
            )
        ) {
            append(url)
        }
        lastIndex = match.range.last + 1
    }
    if (lastIndex < s.length) {
        append(s.substring(lastIndex))
    }
}
