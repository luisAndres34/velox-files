package com.velox.files.viewer

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import com.velox.files.ui.FloatingPalette

/**
 * Fast, zero-dependency Markdown -> Android Spanned renderer for `.md` files.
 * Renders headings (H1-H4), bold, italic, strikethrough, inline code, fenced code blocks,
 * blockquotes, bullet/numbered lists, and horizontal rules cleanly on dark themes.
 */
object MarkdownRenderer {

    private val HEADING_REGEX = Regex("^(#{1,4})\\s+(.*)$")

    fun render(markdown: String): CharSequence {
        val sb = SpannableStringBuilder()
        val lines = markdown.replace("\r\n", "\n").split('\n')
        var inCodeBlock = false
        val codeBuf = StringBuilder()

        fun flushCodeBlock() {
            if (codeBuf.isEmpty()) return
            val start = sb.length
            sb.append(codeBuf.toString().trimEnd('\n'))
            val end = sb.length
            sb.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(ForegroundColorSpan(0xFFA5D6FF.toInt()), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(BackgroundColorSpan(0xFF161D27.toInt()), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.90f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("\n\n")
            codeBuf.setLength(0)
        }

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) {
                if (inCodeBlock) {
                    inCodeBlock = false
                    flushCodeBlock()
                } else {
                    inCodeBlock = true
                }
                continue
            }
            if (inCodeBlock) {
                codeBuf.append("  ").append(rawLine).append('\n')
                continue
            }

            // Horizontal rule
            if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
                val s = sb.length
                sb.append("────────────────────────\n")
                sb.setSpan(ForegroundColorSpan(0xFF364150.toInt()), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                continue
            }

            // Headings H1..H4
            val headingMatch = HEADING_REGEX.find(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length
                val content = headingMatch.groupValues[2]
                if (sb.isNotEmpty() && !sb.endsWith("\n\n")) sb.append('\n')
                val s = sb.length
                appendInline(sb, content)
                val e = sb.length
                val scale = when (level) {
                    1 -> 1.48f
                    2 -> 1.28f
                    3 -> 1.14f
                    else -> 1.05f
                }
                val color = if (level <= 2) FloatingPalette.ACCENT else FloatingPalette.TEXT_PRIMARY
                sb.setSpan(StyleSpan(Typeface.BOLD), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(scale), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(color), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append("\n\n")
                continue
            }

            // Blockquote
            if (trimmed.startsWith("> ")) {
                val s = sb.length
                appendInline(sb, trimmed.removePrefix("> "))
                val e = sb.length
                sb.setSpan(QuoteSpan(FloatingPalette.ACCENT), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(FloatingPalette.TEXT_SECONDARY), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.ITALIC), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.append('\n')
                continue
            }

            // Bullet list
            if (trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("+ ")) {
                val indent = rawLine.takeWhile { it == ' ' }.length / 2
                sb.append("  ".repeat(indent)).append("•  ")
                appendInline(sb, trimmed.substring(2))
                sb.append('\n')
                continue
            }

            // Empty line
            if (trimmed.isEmpty()) {
                if (sb.isNotEmpty() && !sb.endsWith("\n\n")) sb.append('\n')
                continue
            }

            // Normal paragraph line
            appendInline(sb, rawLine)
            sb.append('\n')
        }
        if (inCodeBlock) flushCodeBlock()
        return sb
    }

    private fun appendInline(sb: SpannableStringBuilder, text: String) {
        var i = 0
        val n = text.length
        while (i < n) {
            // Inline code `...`
            if (text[i] == '`') {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    val s = sb.length
                    sb.append(text.substring(i + 1, end))
                    val e = sb.length
                    sb.setSpan(TypefaceSpan("monospace"), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(BackgroundColorSpan(0xFF1F2937.toInt()), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(0xFF79C0FF.toInt()), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }
            // Bold **...**
            if (i + 1 < n && text[i] == '*' && text[i + 1] == '*') {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    val s = sb.length
                    sb.append(text.substring(i + 2, end))
                    sb.setSpan(StyleSpan(Typeface.BOLD), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }
            // Strikethrough ~~...~~
            if (i + 1 < n && text[i] == '~' && text[i + 1] == '~') {
                val end = text.indexOf("~~", i + 2)
                if (end > i + 2) {
                    val s = sb.length
                    sb.append(text.substring(i + 2, end))
                    sb.setSpan(StrikethroughSpan(), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 2
                    continue
                }
            }
            // Italic *...*
            if (text[i] == '*') {
                val end = text.indexOf('*', i + 1)
                if (end > i + 1) {
                    val s = sb.length
                    sb.append(text.substring(i + 1, end))
                    sb.setSpan(StyleSpan(Typeface.ITALIC), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = end + 1
                    continue
                }
            }
            // Markdown link [label](url) -> show styled label
            if (text[i] == '[') {
                val closeBracket = text.indexOf("](", i + 1)
                if (closeBracket > i + 1) {
                    val closeParen = text.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 2) {
                        val s = sb.length
                        sb.append(text.substring(i + 1, closeBracket))
                        sb.setSpan(ForegroundColorSpan(FloatingPalette.ACCENT), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = closeParen + 1
                        continue
                    }
                }
            }
            sb.append(text[i])
            i++
        }
    }
}
