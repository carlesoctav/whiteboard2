package com.whiteboard2.server.typst

/**
 * Turns what Typst wrote into the page that the tablet keeps. The same text is compiled with the colors of light
 * mode and of dark mode. The page is the light one, with a CSS rule for each color of a drawing that differs:
 * they work inside `<html class="dark">`, so one page is enough for both modes.
 */
internal class TypstHtml(light: String, dark: String?) {
    val html: String

    /** False when something besides a drawing depends on the mode. It then stays as in light mode. */
    val followsDarkMode: Boolean

    init {
        val lightColors = colorsIn(light)
        val darkColors = dark?.let(::colorsIn).orEmpty()
        val sameDrawings = dark != null && lightColors.map { it.first } == darkColors.map { it.first }
        followsDarkMode = dark != null && withoutColors(light) == withoutColors(dark)
        val changes = if (!sameDrawings) emptyList() else lightColors.zip(darkColors)
            .filter { (old, new) -> old != new && old.second != "none" && new.second != "none" }
            .distinctBy { (old, _) -> old }
        var page = MATH_OR_SCRIPT.replace(light) { if (it.value.startsWith("<math")) tightenBrackets(it.value) else it.value }
        if (changes.isNotEmpty()) {
            val rules = changes.joinToString("") { (old, new) -> ".dark svg [${old.first}=\"${old.second}\"]{${old.first}:${new.second}}" }
            page = page.replaceFirst("</head>", "<style>$rules</style></head>")
            // A gradient can't change its colors, so the page has the one of dark mode too.
            val gradients = GRADIENTS.findAll(dark!!).map { it.value }.toSet() - GRADIENTS.findAll(light).map { it.value }.toSet()
            if (gradients.isNotEmpty()) {
                val hidden = "<svg width=\"0\" height=\"0\" style=\"position:absolute\" aria-hidden=\"true\">${gradients.joinToString("")}</svg>"
                val end = page.lastIndexOf("</body>")
                page = page.substring(0, end) + hidden + page.substring(end)
            }
        }
        html = page
    }

    /** The name and value of each color of the drawings, in order. */
    private fun colorsIn(html: String): List<Pair<String, String>> =
        COLOR.findAll(html.replace(GRADIENTS, "")).map { it.groupValues[1] to it.groupValues[2] }.toList()

    private fun withoutColors(html: String) = html.replace(GRADIENTS, "").replace(COLOR) { it.groupValues[1] }.replace(ID, "#")

    companion object {
        private val COLOR = Regex("\\b(fill|stroke)=\"([^\"]*)\"")

        /** Typst may make another number of steps for other colors. */
        private val GRADIENTS = Regex("<defs><(?:linearGradient|radialGradient|pattern)\\b[\\s\\S]*?</defs>")

        /** Typst names glyphs, clips and gradients by a hash of what is in them. */
        private val ID = Regex("#?\\b[a-z][0-9A-F]{32}\\b")
        private val MATH_OR_SCRIPT = Regex("<script\\b[\\s\\S]*?</script\\s*>|<math\\b[\\s\\S]*?</math>")
        private val TAG = Regex("<(/?)([a-zA-Z][\\w:-]*)((?:[^>\"]|\"[^\"]*\")*)>")
        private val BRACKET = setOf("(", ")", "[", "]", "{", "}", "|", "‖", "⌈", "⌉", "⌊", "⌋", "⟨", "⟩")
        private val TALL = setOf("mfrac", "mtable", "munder", "mover", "munderover", "msqrt", "mroot")

        /** Sums, products, integrals and their like. */
        private val TALL_SIGN = Regex("[\\u220f-\\u2211\\u222b-\\u2233\\u22c0-\\u22c3\\u2a00-\\u2a1c]")

        private class Row {
            var isTall = false
            val brackets = ArrayList<Int>()
        }

        /**
         * Chrome gives a bracket that can stretch the room of its widest size, so f(x) gets gaps. Only brackets
         * around something tall need to stretch.
         */
        fun tightenBrackets(math: String): String {
            val open = ArrayList<Pair<String, Row?>>()
            val fixed = ArrayList<Int>()
            fun seesTall() = open.forEach { it.second?.isTall = true }
            for (tag in TAG.findAll(math)) {
                val (slash, name, attributes) = tag.destructured
                val text = math.substring(tag.range.last + 1).substringBefore('<')
                if (slash.isNotEmpty()) {
                    val row = open.removeLastOrNull()?.second
                    if (row != null && !row.isTall) fixed += row.brackets
                } else {
                    if (name == "mo" && text in BRACKET && "stretchy" !in attributes) {
                        open.lastOrNull()?.second?.brackets?.add(tag.range.first + "<mo".length)
                    }
                    if (name in TALL) seesTall()
                    if (!attributes.endsWith("/")) open += name to if (name == "mrow") Row() else null
                }
                if (TALL_SIGN.containsMatchIn(text)) seesTall()
            }
            val tight = StringBuilder(math)
            fixed.sortedDescending().forEach { tight.insert(it, " stretchy=\"false\"") }
            return tight.toString()
        }
    }
}
