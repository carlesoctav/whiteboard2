package com.whiteboard2.app.calc

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The LaTeX tokens that the ink2latex model can write. */
internal class Ink2LatexVocabulary(private val tokens: List<String>) {
    fun decode(ids: List<Int>): String = toLatex(ids.map { tokens[it] })

    companion object {
        const val START = 1
        const val END = 2

        // Longer names first: "sinh" also starts with "sin".
        private val FUNCTION_NAMES = listOf(
            "arcsin", "arccos", "arctan", "sinh", "cosh", "tanh", "lim", "sin", "cos", "tan", "cot", "sec", "csc",
            "log", "exp", "max", "min", "det", "ln",
        )

        fun fromFile(file: File): Ink2LatexVocabulary {
            val tokens = Json.parseToJsonElement(file.readText()).jsonObject.getValue("tokens").jsonArray
            return Ink2LatexVocabulary(tokens.map { it.jsonPrimitive.content })
        }

        /** Joins tokens. The model often spells function names in letters, so l, i, m becomes \lim. */
        fun toLatex(tokens: List<String>): String {
            val latex = StringBuilder()
            var i = 0
            var afterCommand = false
            var afterLetter = false
            while (i < tokens.size) {
                val name = if (afterLetter) null else FUNCTION_NAMES.firstOrNull { spells(tokens, i, it) }
                val token = if (name != null) "\\$name" else tokens[i]
                if (afterCommand && token[0].isLetter()) latex.append(' ')
                latex.append(token)
                afterCommand = token.length > 1 && token[0] == '\\' && token.last().isLetter()
                afterLetter = name == null && token.length == 1 && token[0].isLetter()
                i += name?.length ?: 1
            }
            return latex.toString()
        }

        private fun spells(tokens: List<String>, start: Int, name: String): Boolean =
            name.indices.all { tokens.getOrNull(start + it) == name[it].toString() }
    }
}
