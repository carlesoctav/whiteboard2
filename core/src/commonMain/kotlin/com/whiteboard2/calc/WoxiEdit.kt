package com.whiteboard2.calc

/** Stands for a part of the expression that still has to be filled in. */
const val EMPTY_BOX = '□'

data class TextSpan(val start: Int, val end: Int) {
    val isEmpty: Boolean get() = start >= end
}

/** Text with a selection. The caret is an empty selection. Keys and suggestions give a new [WoxiEdit]. */
data class WoxiEdit(val text: String, val start: Int = text.length, val end: Int = start) {
    private val selected: String get() = text.substring(start, end)

    /** The name being typed before the caret, or an empty text. */
    val word: String
        get() {
            if (start != end) return ""
            var from = start
            while (from > 0 && text[from - 1].isNamePart()) from--
            return text.substring(from, start).takeIf { it.isNotEmpty() && !it[0].isDigit() }.orEmpty()
        }

    fun insert(new: String): WoxiEdit =
        WoxiEdit(text.replaceRange(start, end, new), start + new.length).let { edit ->
            val box = new.indexOf(EMPTY_BOX)
            if (box < 0) edit else edit.select(TextSpan(start + box, start + box + 1))
        }

    /** Types one key. Brackets come in pairs, and typing a closing one steps over it. */
    fun type(key: Char): WoxiEdit {
        if (start == end && key in CLOSING && text.getOrNull(start) == key) return WoxiEdit(text, start + 1)
        val close = PAIRS[key] ?: return insert(key.toString())
        val inner = selected.takeIf { it != EMPTY_BOX.toString() }.orEmpty()
        return WoxiEdit(text.replaceRange(start, end, "$key$inner$close"), start + 1 + inner.length)
    }

    fun backspace(): WoxiEdit {
        if (start != end) return WoxiEdit(text.removeRange(start, end), start)
        if (start == 0) return this
        val isEmptyPair = PAIRS[text[start - 1]].let { it != null && it == text.getOrNull(start) }
        val edit = WoxiEdit(text.removeRange(start - 1, if (isEmptyPair) start + 1 else start), start - 1)
        // Deleting the last character of a value brings back its box.
        val deletedValue = !isEmptyPair && text[start - 1].let { !it.isWhitespace() && it !in ",[]{}()" }
        val before = edit.text.substring(0, edit.start).trimEnd().lastOrNull()
        val after = edit.text.substring(edit.start).trimStart().firstOrNull()
        val leavesGap = before != null && before in "[{," && after != null && after in "]},"
        return if (deletedValue && leavesGap) edit.insert(EMPTY_BOX.toString()) else edit
    }

    fun moveLeft(): WoxiEdit = WoxiEdit(text, if (start != end) start else maxOf(0, start - 1))

    fun moveRight(): WoxiEdit = WoxiEdit(text, if (start != end) end else minOf(text.length, end + 1))

    /** Puts the caret at [offset], or selects the box there. */
    fun moveTo(offset: Int): WoxiEdit {
        val at = offset.coerceIn(0, text.length)
        val box = listOf(at, at - 1).firstOrNull { text.getOrNull(it) == EMPTY_BOX }
        return if (box != null) select(TextSpan(box, box + 1)) else WoxiEdit(text, at)
    }

    /** Goes to a value to change it: an empty box is selected, otherwise the caret goes to the end of the value. */
    fun goTo(value: TextSpan): WoxiEdit =
        if (text.substring(value.start, value.end) == EMPTY_BOX.toString()) select(value) else WoxiEdit(text, value.end)

    fun select(span: TextSpan): WoxiEdit = WoxiEdit(text, span.start, span.end)

    /** Selects the next empty box. Without boxes it steps out of the function around the caret. */
    fun next(): WoxiEdit {
        val box = text.indexOf(EMPTY_BOX, end).takeIf { it >= 0 } ?: text.indexOf(EMPTY_BOX)
        if (box >= 0) return select(TextSpan(box, box + 1))
        val call = WoxiCall.around(text, end).lastOrNull()
        return WoxiEdit(text, if (call == null) text.length else minOf(text.length, call.close + 1))
    }

    /** Replaces the [word] being typed by [name], with boxes for the parameters of [form]. */
    fun complete(name: String, form: WoxiForm?): WoxiEdit {
        val from = start - word.length
        val hasBrackets = text.getOrNull(end) == '['
        return WoxiEdit(text, from, end).insert(if (hasBrackets) name else form?.template(name) ?: "$name[$EMPTY_BOX]")
    }

    companion object {
        private val PAIRS = mapOf('(' to ')', '[' to ']', '{' to '}', '"' to '"')
        private val CLOSING = PAIRS.values
    }
}

internal fun Char.isNamePart(): Boolean = isLetterOrDigit() || this == '$'

/** A function call in a text. [close] is the index of the closing bracket, or the end of the text. */
data class WoxiCall(val name: String, val open: Int, val close: Int, val args: List<TextSpan>) {
    companion object {
        /** The calls whose brackets contain [offset], the outermost first. */
        fun around(text: String, offset: Int): List<WoxiCall> {
            val calls = ArrayList<WoxiCall>()
            val opened = ArrayList<Int>()
            fun add(open: Int, close: Int) {
                if (text[open] != '[' || offset <= open || offset > close) return
                var nameStart = open
                while (nameStart > 0 && text[nameStart - 1].isNamePart()) nameStart--
                val isPart = text.getOrNull(open + 1) == '['
                if (nameStart < open && !text[nameStart].isDigit() && !isPart) {
                    calls += WoxiCall(text.substring(nameStart, open), open, close, splitTopLevel(text, open + 1, close))
                }
            }
            forEachOutsideStrings(text, 0, text.length) { i, c ->
                if (c in "([{") opened += i
                if (c in ")]}" && opened.isNotEmpty()) add(opened.removeAt(opened.lastIndex), i)
            }
            for (open in opened) add(open, text.length)
            return calls.sortedBy { it.open }
        }
    }
}

/** The parts between the commas that are not inside brackets, without the spaces around them. */
internal fun splitTopLevel(text: String, from: Int, to: Int, separator: String = ","): List<TextSpan> {
    val parts = ArrayList<TextSpan>()
    var depth = 0
    var start = from
    fun add(end: Int) {
        var a = start
        var b = end
        while (a < b && text[a].isWhitespace()) a++
        while (b > a && text[b - 1].isWhitespace()) b--
        parts += TextSpan(a, b)
    }
    forEachOutsideStrings(text, from, to) { i, c ->
        when {
            c in "([{" -> depth++
            c in ")]}" -> depth--
            depth == 0 && i >= start && text.startsWith(separator, i) -> {
                add(i)
                start = i + separator.length
            }
        }
    }
    add(to)
    return parts
}

private inline fun forEachOutsideStrings(text: String, from: Int, to: Int, action: (Int, Char) -> Unit) {
    var inString = false
    var i = from
    while (i < to) {
        val c = text[i]
        if (c == '"') inString = !inString else if (inString && c == '\\') i++ else if (!inString) action(i, c)
        i++
    }
}
