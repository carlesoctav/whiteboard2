package com.whiteboard2.typst

/**
 * Wraps the Typst text of an item into a whole document. The tablet and the server compile the same
 * document to HTML, and the server also draws [previewDocument] so that the AI sees what it made.
 */
object TypstPage {
    /** The compiler on the server. The tablet's one may differ in the last number only. */
    const val TYPST_VERSION = "0.15.1"

    /** Width of the preview in points. */
    const val PREVIEW_WIDTH_PT = 460

    private class Theme(
        val isDark: Boolean,
        val fg: String,
        val bg: String,
        val surface: String,
        val muted: String,
        val accent: String,
        val border: String,
    )

    private val LIGHT = Theme(false, "#1c1b1f", "#ffffff", "#f6f5f8", "#6b6875", "#b3263e", "#dddbe2")
    private val DARK = Theme(true, "#ecebf0", "#141318", "#1f1d24", "#a5a2ad", "#ff7a8c", "#35323d")

    /** The number of lines before the text in [htmlDocument], to turn a compiler's line into one of the text. */
    val htmlLinesBefore: Int = htmlHeader(LIGHT).count { it == '\n' }

    /**
     * For `--format html --features html`. [body] can use `dark`, `fg`, `bg`, `surface`, `muted`, `accent` and
     * `border`, and the CSS variables of the same names. A drawing without a color of its own gets the text color.
     */
    fun htmlDocument(body: String, dark: Boolean = false): String =
        htmlHeader(if (dark) DARK else LIGHT) + body.trimEnd() + "\n"

    /**
     * The same text as one page for a picture, in dark mode, where a wrong color shows. CSS and scripts do
     * nothing in it, so what needs them is a box with its name.
     */
    fun previewDocument(body: String): String = variables(DARK) + drawingRules() + """
        |#set page(width: ${PREVIEW_WIDTH_PT}pt, height: auto, margin: 14pt, fill: rgb(bg))
        |#set text(size: 12pt, fill: ink)
        |#set table(stroke: 0.6pt + rgb(border))
        |#show link: set text(fill: rgb(accent))
        |#show html.frame: it => block(it.body)
        |#show html.elem: it => {
        |  if it.tag in ("script", "style") { none }
        |  else if it.tag in ("button", "canvas", "input", "select", "textarea", "video", "audio", "iframe") {
        |    box(stroke: 0.6pt + rgb(muted), radius: 3pt, inset: 4pt)[#it.tag #it.body]
        |  } else if it.tag in ("a", "b", "code", "em", "i", "kbd", "label", "small", "span", "strong", "sub", "sup") { it.body }
        |  else { block(it.body) }
        |}
        |
    """.trimMargin() + body.trimEnd() + "\n"

    private fun htmlHeader(theme: Theme): String {
        val css = with(theme) {
            "*,*::before,*::after{box-sizing:border-box}" +
                ":root{color-scheme:${if (isDark) "dark" else "light"};" +
                "--fg:$fg;--bg:$bg;--surface:$surface;--muted:$muted;--accent:$accent;--border:$border}" +
                "body{margin:0;padding:12px;background:var(--bg);color:var(--fg);font:15px/1.55 system-ui,-apple-system,sans-serif}" +
                "button,input,select,textarea{font:inherit;color:inherit}" +
                "a{color:var(--accent)}"
        }
        return variables(theme) + drawingRules() + "#html.elem(\"style\", \"$css\")\n"
    }

    private fun variables(theme: Theme): String = """
        |#let dark = ${theme.isDark}
        |#let fg = "${theme.fg}"
        |#let bg = "${theme.bg}"
        |#let surface = "${theme.surface}"
        |#let muted = "${theme.muted}"
        |#let accent = "${theme.accent}"
        |#let border = "${theme.border}"
        |
    """.trimMargin()

    /** Typst draws in black, which can't be seen in dark mode. A color or a fill that the text sets itself stays. */
    private fun drawingRules(): String = """
        |#let ink = rgb(fg)
        |#show html.frame: set text(fill: ink)
        |#set line(stroke: ink)
        |#set curve(stroke: ink)
        |#show html.frame: set table(stroke: ink)
        |#show rect.where(fill: none, stroke: auto): set rect(stroke: ink)
        |#show square.where(fill: none, stroke: auto): set square(stroke: ink)
        |#show circle.where(fill: none, stroke: auto): set circle(stroke: ink)
        |#show ellipse.where(fill: none, stroke: auto): set ellipse(stroke: ink)
        |#show polygon.where(fill: none, stroke: auto): set polygon(stroke: ink)
        |
    """.trimMargin()
}
