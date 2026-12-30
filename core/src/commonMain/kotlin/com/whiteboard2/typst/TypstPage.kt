package com.whiteboard2.typst

/**
 * Wraps the Typst text of an item into a whole document. The tablet and the server compile the same
 * document, so the AI checks the picture the reader will see.
 */
object TypstPage {
    /** The compiler on the server must be this version too: Typst changes between versions. */
    const val TYPST_VERSION = "0.15.1"

    /** Width in points. The app scales the picture to the screen. */
    const val DEFAULT_WIDTH_PT = 460

    data class Colors(val text: String, val muted: String, val accent: String)

    val LIGHT = Colors(text = "#1c1b1f", muted = "#6b6875", accent = "#b3263e")
    val DARK = Colors(text = "#ecebf0", muted = "#a5a2ad", accent = "#ff7a8c")

    /** The number of lines before [body] in [document], to turn a compiler's line into one of the text. */
    val linesBefore: Int = header(DEFAULT_WIDTH_PT, LIGHT).count { it == '\n' }

    /** One page as tall as its content, without a background. [body] can use `muted` and `accent` as colors. */
    fun document(body: String, widthPt: Int = DEFAULT_WIDTH_PT, dark: Boolean = false): String =
        header(widthPt, if (dark) DARK else LIGHT) + body.trimEnd() + "\n"

    private fun header(widthPt: Int, colors: Colors): String = """
        |#let muted = rgb("${colors.muted}")
        |#let accent = rgb("${colors.accent}")
        |#set page(width: ${widthPt}pt, height: auto, margin: (x: 18pt, y: 14pt), fill: none)
        |#set text(size: 12pt, fill: rgb("${colors.text}"))
        |#set par(leading: 0.72em, spacing: 1.15em)
        |#set line(stroke: rgb("${colors.text}"))
        |#set table(stroke: 0.6pt + muted)
        |#set curve(stroke: rgb("${colors.text}"))
        |#show link: set text(fill: accent)
        |
    """.trimMargin()
}
