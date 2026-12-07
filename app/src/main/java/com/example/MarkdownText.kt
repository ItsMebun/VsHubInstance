package com.example

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Lightweight Material 3 Markdown renderer for extension READMEs:
 * supports headings, fenced code blocks, bullet/numbered lists, blockquotes,
 * horizontal rules, inline code/bold/italic, and clickable HTTP/HTTPS links.
 */
@Composable
internal fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier
) {
    val colors = HubTokens.colors
    val uriHandler = LocalUriHandler.current
    val blocks = parseMarkdownBlocks(markdown)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        for (block in blocks) {
            when (block) {
                is MdBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> MaterialTheme.typography.titleLarge
                        2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold)
                    }
                    Text(
                        text = buildInlineAnnotatedString(block.text, colors),
                        style = style,
                        color = colors.text
                    )
                }
                is MdBlock.CodeBlock -> {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = colors.field,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = block.code,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 18.sp
                            ),
                            color = colors.text,
                            modifier = Modifier
                                .horizontalScroll(rememberScrollState())
                                .padding(12.dp)
                        )
                    }
                }
                is MdBlock.Quote -> {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.field.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = buildInlineAnnotatedString(block.text, colors),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.secondaryText,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
                is MdBlock.ListItem -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = block.bullet,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.accent,
                            modifier = Modifier.width(IntrinsicSize.Min)
                        )
                        ClickableInlineText(
                            annotated = buildInlineAnnotatedString(block.text, colors),
                            onUrlClick = { url -> runCatching { uriHandler.openUri(url) } },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                is MdBlock.Divider -> {
                    HorizontalDivider(thickness = 1.dp, color = colors.outline)
                }
                is MdBlock.Paragraph -> {
                    ClickableInlineText(
                        annotated = buildInlineAnnotatedString(block.text, colors),
                        onUrlClick = { url -> runCatching { uriHandler.openUri(url) } },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ClickableInlineText(
    annotated: AnnotatedString,
    onUrlClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = HubTokens.colors
    ClickableText(
        text = annotated,
        style = MaterialTheme.typography.bodyMedium.copy(color = colors.text),
        modifier = modifier,
        onClick = { offset ->
            annotated.getStringAnnotations(tag = "URL", start = offset, end = offset)
                .firstOrNull()?.let { ann -> onUrlClick(ann.item) }
        }
    )
}

private sealed class MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class CodeBlock(val code: String) : MdBlock()
    data class Quote(val text: String) : MdBlock()
    data class ListItem(val bullet: String, val text: String) : MdBlock()
    data class Paragraph(val text: String) : MdBlock()
    data object Divider : MdBlock()
}

private fun parseMarkdownBlocks(raw: String): List<MdBlock> {
    val lines = raw.replace("\r\n", "\n").lines()
    val blocks = mutableListOf<MdBlock>()
    val paraBuffer = mutableListOf<String>()
    var inCode = false
    val codeBuffer = mutableListOf<String>()

    fun flushPara() {
        if (paraBuffer.isNotEmpty()) {
            val joined = paraBuffer.joinToString(" ").trim()
            if (joined.isNotEmpty()) blocks.add(MdBlock.Paragraph(joined))
            paraBuffer.clear()
        }
    }

    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.startsWith("```")) {
            if (!inCode) {
                flushPara()
                inCode = true
                codeBuffer.clear()
            } else {
                blocks.add(MdBlock.CodeBlock(codeBuffer.joinToString("\n")))
                inCode = false
                codeBuffer.clear()
            }
            continue
        }
        if (inCode) {
            codeBuffer.add(line)
            continue
        }
        if (trimmed.isEmpty()) {
            flushPara()
            continue
        }
        if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
            flushPara()
            blocks.add(MdBlock.Divider)
            continue
        }
        val headingMatch = Regex("^(#{1,4})\\s+(.+)$").matchEntire(trimmed)
        if (headingMatch != null) {
            flushPara()
            blocks.add(
                MdBlock.Heading(
                    level = headingMatch.groupValues[1].length,
                    text = headingMatch.groupValues[2].trim()
                )
            )
            continue
        }
        if (trimmed.startsWith(">")) {
            flushPara()
            blocks.add(MdBlock.Quote(trimmed.removePrefix(">").trim()))
            continue
        }
        val bulletMatch = Regex("^[-*+]\\s+(.+)$").matchEntire(trimmed)
        if (bulletMatch != null) {
            flushPara()
            blocks.add(MdBlock.ListItem("\u2022", bulletMatch.groupValues[1].trim()))
            continue
        }
        val numMatch = Regex("^(\\d+\\.)\\s+(.+)$").matchEntire(trimmed)
        if (numMatch != null) {
            flushPara()
            blocks.add(MdBlock.ListItem(numMatch.groupValues[1], numMatch.groupValues[2].trim()))
            continue
        }
        // Strip standalone HTML image badges / comments cleanly so raw tags don't clutter README
        if (trimmed.startsWith("<!--") && trimmed.endsWith("-->")) continue
        paraBuffer.add(trimmed)
    }
    if (inCode && codeBuffer.isNotEmpty()) {
        blocks.add(MdBlock.CodeBlock(codeBuffer.joinToString("\n")))
    } else {
        flushPara()
    }
    return blocks
}

private val INLINE_TOKEN_REGEX = Regex(
    "(\\[([^\\]]+)\\]\\((https?://[^\\s)]+)\\)|`([^`]+)`|\\*\\*([^*]+)\\*\\*|\\*([^*]+)\\*)"
)

private fun buildInlineAnnotatedString(text: String, colors: HubExtendedColors): AnnotatedString {
    // Strip markdown image tags ![alt](url) to alt text cleanly
    val cleaned = text.replace(Regex("!\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
    return buildAnnotatedString {
        var idx = 0
        for (match in INLINE_TOKEN_REGEX.findAll(cleaned)) {
            if (match.range.first > idx) {
                append(cleaned.substring(idx, match.range.first))
            }
            val linkText = match.groupValues[2]
            val linkUrl = match.groupValues[3]
            val codeText = match.groupValues[4]
            val boldText = match.groupValues[5]
            val italicText = match.groupValues[6]

            when {
                linkUrl.isNotEmpty() -> {
                    pushStringAnnotation(tag = "URL", annotation = linkUrl)
                    withStyle(
                        SpanStyle(
                            color = colors.accent,
                            textDecoration = TextDecoration.Underline
                        )
                    ) {
                        append(linkText)
                    }
                    pop()
                }
                codeText.isNotEmpty() -> {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = colors.field,
                            color = colors.text
                        )
                    ) {
                        append(" $codeText ")
                    }
                }
                boldText.isNotEmpty() -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        append(boldText)
                    }
                }
                italicText.isNotEmpty() -> {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(italicText)
                    }
                }
            }
            idx = match.range.last + 1
        }
        if (idx < cleaned.length) {
            append(cleaned.substring(idx))
        }
    }
}
