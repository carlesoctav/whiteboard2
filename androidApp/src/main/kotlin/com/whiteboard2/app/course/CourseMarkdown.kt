package com.whiteboard2.app.course

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class MathSpan(@SerialName("t") val tex: String, @SerialName("d") val display: Boolean = false)

/** Markdown whose formulas were swapped for marks, so the Markdown parser can't change them. */
data class ProtectedMarkdown(val text: String, val math: List<MathSpan>)

/** Private-use characters: Markdown treats them as letters, and no real text has them. */
private const val MARK_START = '\uE000'
private const val MARK_END = '\uE001'

/**
 * Replaces every `$...$` and `$$...$$` in [source] with a numbered mark. course.js puts the formula
 * back after parsing. Follows the same rules as `CourseValidator`: `\$` is a dollar, a formula can't
 * start in code, and an inline one can't cross a blank line. A '$' that never closes stays a dollar.
 */
fun protectMath(source: String): ProtectedMarkdown {
    val text = source.replace("\r\n", "\n").filter { it != MARK_START && it != MARK_END }
    val out = StringBuilder(text.length)
    val math = ArrayList<MathSpan>()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        val codeEnd = if (c == '`' || c == '~') codeEnd(text, i) else -1
        when {
            c == '\\' && i + 1 < text.length -> {
                out.append(text, i, i + 2)
                i += 2
            }
            codeEnd > 0 -> {
                out.append(text, i, codeEnd)
                i = codeEnd
            }
            c == '`' || c == '~' || c == '$' -> {
                val run = runLength(text, i)
                val delimiter = if (c == '$') run.coerceAtMost(2) else 0
                val end = if (delimiter > 0) mathEnd(text, i + delimiter, delimiter) else -1
                if (end >= 0) {
                    val tex = text.substring(i + delimiter, end)
                    out.append(MARK_START).append(math.size).append(MARK_END)
                    math += MathSpan(tex, display = delimiter == 2)
                    i = end + delimiter
                } else {
                    val length = if (c == '$') delimiter else run
                    out.append(text, i, i + length)
                    i += length
                }
            }
            else -> {
                out.append(c)
                i++
            }
        }
    }
    return ProtectedMarkdown(out.toString(), math)
}

sealed interface MarkdownPart {
    data class Text(val markdown: String) : MarkdownPart
    data class Figure(val id: String) : MarkdownPart
}

/** What `figureMark` writes, on a line of its own. */
private val FIGURE_LINE = Regex("[ \\t]*!\\[\\[([^\\]\\n]*)]][ \\t]*(?=\\n|$)")

/** Cuts [source] at its figure marks. A mark in code or in the middle of a line stays text. */
fun splitFigures(source: String): List<MarkdownPart> {
    val text = source.replace("\r\n", "\n")
    val parts = ArrayList<MarkdownPart>()
    var textStart = 0
    fun addText(end: Int) {
        text.substring(textStart, end).takeIf { it.isNotBlank() }?.let { parts += MarkdownPart.Text(it) }
    }
    var i = 0
    while (i < text.length) {
        val mark = if (i == 0 || text[i - 1] == '\n') FIGURE_LINE.matchAt(text, i) else null
        val c = text[i]
        when {
            mark != null -> {
                addText(i)
                parts += MarkdownPart.Figure(mark.groupValues[1])
                i = mark.range.last + 1
                textStart = i
            }
            c == '\\' -> i += 2
            c == '`' || c == '~' -> i = codeEnd(text, i).takeIf { it > 0 } ?: (i + runLength(text, i))
            else -> i++
        }
    }
    addText(text.length)
    return parts
}

private fun runLength(text: String, start: Int): Int {
    var end = start
    while (end < text.length && text[end] == text[start]) end++
    return end - start
}

/** Where the math that starts at [from] closes, or -1. */
private fun mathEnd(text: String, from: Int, delimiter: Int): Int {
    var i = from
    while (i < text.length) {
        when {
            text[i] == '\\' -> i += 2
            text[i] == '$' && (delimiter == 1 || text.startsWith("$$", i)) ->
                return if (text.substring(from, i).isBlank()) -1 else i
            delimiter == 1 && text.startsWith("\n\n", i) -> return -1
            else -> i++
        }
    }
    return -1
}

/** Where the code span or fenced block that starts at [start] ends, or -1 when it isn't code. */
private fun codeEnd(text: String, start: Int): Int {
    val run = runLength(text, start)
    val lineStart = text.lastIndexOf('\n', start - 1) + 1
    if (run >= 3 && text.substring(lineStart, start).all { it == ' ' || it == '>' }) {
        var line = text.indexOf('\n', start)
        while (line >= 0) {
            val next = text.indexOf('\n', line + 1)
            val content = text.substring(line + 1, if (next < 0) text.length else next).trim(' ', '>')
            if (content.length >= run && content.all { it == text[start] }) return if (next < 0) text.length else next
            line = next
        }
        return text.length
    }
    if (text[start] != '`') return -1
    var i = start + run
    while (i < text.length) {
        when {
            text[i] == '`' -> {
                val other = runLength(text, i)
                if (other == run) return i + run
                i += other
            }
            text.startsWith("\n\n", i) -> return -1
            else -> i++
        }
    }
    return -1
}
