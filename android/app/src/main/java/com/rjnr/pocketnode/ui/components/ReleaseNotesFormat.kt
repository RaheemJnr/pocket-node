package com.rjnr.pocketnode.ui.components

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle

/**
 * Renders the small Markdown subset used in GitHub release notes so the update
 * dialog shows formatting instead of raw markers:
 * - `**bold**` / `__bold__` -> bold
 * - `*italic*` / `_italic_` -> italic
 * - `# Heading` (any level) -> bold line
 * - `- item` / `* item` -> bullet
 * - `` `code` `` -> plain text
 * Unmatched markers are kept as typed. Anything else passes through unchanged.
 */
internal fun formatReleaseNotes(markdown: String): AnnotatedString = buildAnnotatedString {
    val lines = markdown.replace("\r\n", "\n").split("\n")
    lines.forEachIndexed { index, rawLine ->
        val heading = HEADING.matchEntire(rawLine)
        val bullet = BULLET.matchEntire(rawLine)
        when {
            heading != null -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendInline(heading.groupValues[1])
            }
            bullet != null -> {
                append(bullet.groupValues[1])
                append("• ")
                appendInline(bullet.groupValues[2])
            }
            else -> appendInline(rawLine)
        }
        if (index < lines.lastIndex) append("\n")
    }
}

private val HEADING = Regex("""^\s{0,3}#{1,6}\s+(.*?)\s*#*\s*$""")
private val BULLET = Regex("""^(\s*)[-*+]\s+(.*)$""")

private fun AnnotatedString.Builder.appendInline(text: String) {
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '`') {
            val end = text.indexOf('`', i + 1)
            if (end > i + 1) {
                append(text.substring(i + 1, end)); i = end + 1; continue
            }
        }
        if ((c == '*' || c == '_') && i + 1 < text.length && text[i + 1] == c) {
            val marker = "$c$c"
            val end = text.indexOf(marker, i + 2)
            if (end > i + 2) {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendInline(text.substring(i + 2, end)) }
                i = end + 2; continue
            }
        }
        if ((c == '*' || c == '_') && i + 1 < text.length && !text[i + 1].isWhitespace() &&
            (c == '*' || i == 0 || !text[i - 1].isLetterOrDigit())
        ) {
            val end = findClosingSingle(text, c, i + 1)
            if (end > i + 1) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(text.substring(i + 1, end)) }
                i = end + 1; continue
            }
        }
        append(c)
        i++
    }
}

/** Closing single marker: not doubled, not after whitespace, not followed by a letter or digit. */
private fun findClosingSingle(text: String, c: Char, from: Int): Int {
    var j = from
    while (j < text.length) {
        if (text[j] == c) {
            val doubled = j + 1 < text.length && text[j + 1] == c
            val afterSpace = text[j - 1].isWhitespace()
            val inWord = j + 1 < text.length && text[j + 1].isLetterOrDigit()
            if (!doubled && !afterSpace && !inWord) return j
            if (doubled) j++
        }
        j++
    }
    return -1
}
