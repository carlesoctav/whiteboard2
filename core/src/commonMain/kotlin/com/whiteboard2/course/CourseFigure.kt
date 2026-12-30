package com.whiteboard2.course

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class FigureKind {
    /** One SVG without scripts. The server can draw it too, so its author can look at it. */
    @SerialName("drawn") DRAWN,

    /** HTML with its own script, such as a slider that moves a graph. Runs only in a sandbox. */
    @SerialName("interactive") INTERACTIVE,
}

/** A picture in a chapter. Any Markdown text shows it with [figureMark] on a line of its own. */
@Serializable
data class CourseFigure(
    val id: String,
    val kind: FigureKind = FigureKind.DRAWN,
    /** Markdown. Says what to notice. */
    val caption: String,
    /** Height in CSS pixels. The width is that of the page. */
    val height: Int = 320,
    /** An `<svg>` element, or for [FigureKind.INTERACTIVE] the content of a `<body>`. */
    val code: String,
)

fun figureMark(figureId: String): String = "![[$figureId]]"

private val FIGURE_LINE = Regex("(?m)^[ \\t]*!\\[\\[([^\\]\\n]*)]][ \\t]*$")

/** The ids of the figures that [markdown] shows, in order. */
fun figureIdsIn(markdown: String): List<String> = FIGURE_LINE.findAll(markdown).map { it.groupValues[1] }.toList()

/** Turns a figure into a page of its own. The app and the server use the same one, so both show the same picture. */
object FigurePage {
    /** The colors a figure may use, as `var(--name)`. */
    val LIGHT = mapOf(
        "bg" to "#ffffff", "fg" to "#1c1b1f", "muted" to "#6b6875", "grid" to "#dcd9e0",
        "accent" to "#b3263e", "accent2" to "#1f6fb2", "accent3" to "#2e7d4f",
    )
    val DARK = mapOf(
        "bg" to "#17181c", "fg" to "#ecebf0", "muted" to "#a5a2ad", "grid" to "#3a3b42",
        "accent" to "#ff7a8c", "accent2" to "#7cb8f2", "accent3" to "#7fd1a0",
    )

    private val COLOR = Regex("var\\(\\s*--([a-z0-9]+)\\s*\\)")

    /** Puts the colors into [code], for programs that don't know CSS variables. Unknown names stay. */
    fun withColors(code: String, colors: Map<String, String>): String =
        COLOR.replace(code) { colors[it.groupValues[1]] ?: it.value }

    /** Names used as `var(--name)` in [code] that don't exist and that it doesn't define itself. */
    fun unknownColors(code: String): Set<String> =
        COLOR.findAll(code).map { it.groupValues[1] }.filter { it !in LIGHT && "--$it:" !in code.replace(" ", "") }.toSet()

    /**
     * The whole HTML document of [figure]. It can't load anything, and a drawn one can't run anything.
     * Show it in a sandboxed frame all the same.
     */
    fun document(figure: CourseFigure, colors: Map<String, String>): String {
        val script = if (figure.kind == FigureKind.INTERACTIVE) " script-src 'unsafe-inline';" else ""
        val variables = colors.entries.joinToString("") { (name, value) -> "--$name:$value;" }
        return """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline';$script base-uri 'none'; form-action 'none'">
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
:root{$variables}
*{box-sizing:border-box}
html,body{margin:0;height:100%;background:var(--bg);color:var(--fg);font:16px/1.4 sans-serif;overflow:hidden}
svg{display:block;width:100%;height:100%}
button,input,select{font:inherit;color:inherit;accent-color:var(--accent)}
button{min-height:44px;padding:0 16px;border:1px solid var(--muted);border-radius:22px;background:transparent}
input[type=range]{height:44px;touch-action:none}
</style></head><body>
${figure.code}
</body></html>
"""
    }
}
