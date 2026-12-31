package com.whiteboard2.desktop.ui

import com.whiteboard2.ui.items.ITEM_FILES_URL
import com.whiteboard2.ui.items.ItemPage

/** Nothing may be loaded from anywhere. The texts are untrusted, so a problem has no scripts at all. */
internal const val PROBLEM_POLICY = "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; img-src data:"
internal const val EXPLANATION_POLICY = "$PROBLEM_POLICY blob:; script-src 'unsafe-inline'"

/**
 * The web view of JavaFX can't draw the letters after U+FFFF, which are all the italic letters of formulas. The font
 * 2SigmaMathLetters has them at this place too. It is made by make-math-letters.py.
 */
private val MATH_LETTERS = 0x1D400..0x1D7FF
private const val MATH_LETTERS_HERE = 0xE400

private val STYLE_LINK = Regex("<link rel=\"stylesheet\" href=\"$ITEM_FILES_URL/([a-z.]+)\">")
private val SCRIPT_LINK = Regex("<script src=\"$ITEM_FILES_URL/[a-z.]+\"></script>")
private val FONT_FACE = Regex("@font-face \\{[^}]*}")
private val MATH = Regex("<math\\b[\\s\\S]*?</math>")

/** The page as one text, since the web view here has no way to answer the requests for its files. */
internal fun ItemPage.forDesktop(readFile: (name: String) -> String = ::readItemFile): String {
    // Without the script about fingers on the tablet.
    val whole = html.replace(SCRIPT_LINK, "").replace(STYLE_LINK) {
        "<style>${readFile(it.groupValues[1]).replace(FONT_FACE, "")}$DESKTOP_CSS${if (runsScripts) EXPLANATION_CSS else ""}</style>"
    }
    val policy = if (runsScripts) EXPLANATION_POLICY else PROBLEM_POLICY
    return whole.replace(MATH) { withMathLetters(it.value) }
        .replaceFirst("<meta name=\"viewport\"", "<meta http-equiv=\"Content-Security-Policy\" content=\"$policy\"><meta name=\"viewport\"")
}

private const val DESKTOP_CSS = "math .letters{font-family:'2Sigma Math Letters'}a.statement{cursor:pointer}" +
    // Without these the scrollbar is white in dark mode too.
    "::-webkit-scrollbar{width:10px;height:10px}::-webkit-scrollbar-track,::-webkit-scrollbar-corner{background:var(--bg)}" +
    "::-webkit-scrollbar-thumb{background:var(--border);border-radius:5px}"

/** In full screen, lines as long as the window can't be read. A problem has its own limit. */
private const val EXPLANATION_CSS = "body{max-width:1100px;margin:0 auto}"

/** The innermost elements of a formula: names, operators, numbers and words. */
private val TOKEN = Regex("<(mi|mo|mn|mtext|ms)\\b([^>]*)>([^<]*)</\\1>")

/** A letter must name its font: JavaFX looks for what a font lacks in any other one, before the next in the CSS. */
private fun withMathLetters(math: String): String = math.replace(TOKEN) {
    val (name, attributes, text) = it.destructured
    val moved = moveMathLetters(text)
    if (moved == text) it.value else "<$name class=\"letters\"$attributes>$moved</$name>"
}

private fun moveMathLetters(math: String): String = buildString(math.length) {
    var i = 0
    while (i < math.length) {
        val code = math.codePointAt(i)
        if (code in MATH_LETTERS) append((code - MATH_LETTERS.first + MATH_LETTERS_HERE).toChar()) else appendCodePoint(code)
        i += Character.charCount(code)
    }
}

/** The same files as on the tablet, see androidApp/src/main/assets/items. */
private fun readItemFile(name: String): String =
    checkNotNull(ItemPage::class.java.getResourceAsStream("/items/$name")) { "$name isn't packaged" }.use { it.readBytes().decodeToString() }
