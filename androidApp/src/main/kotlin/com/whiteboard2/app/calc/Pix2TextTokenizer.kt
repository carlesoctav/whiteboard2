package com.whiteboard2.app.calc

import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class Pix2TextTokenizer(tokenizerJson: String) {
    private val idToToken: Array<String>
    private val specialTokenIds: Set<Int>

    val padTokenId: Int
    val bosTokenId: Int
    val eosTokenId: Int

    init {
        val root = Json.parseToJsonElement(tokenizerJson).jsonObject
        val vocabObj = root.getValue("model").jsonObject.getValue("vocab").jsonObject
        val maxId = vocabObj.values.maxOf { it.jsonPrimitive.int }
        idToToken = Array(maxId + 1) { "" }
        for ((token, idElem) in vocabObj) {
            idToToken[idElem.jsonPrimitive.int] = token
        }

        val specials = HashSet<Int>()
        var pad = 0
        var bos = 1
        var eos = 2
        for (elem in root.getValue("added_tokens").jsonArray) {
            val obj = elem.jsonObject
            val id = obj.getValue("id").jsonPrimitive.int
            val content = obj.getValue("content").jsonPrimitive.content
            if (obj.getValue("special").jsonPrimitive.boolean) {
                specials.add(id)
            }
            when (content) {
                "<pad>" -> pad = id
                "<s>" -> bos = id
                "</s>" -> eos = id
            }
        }
        specialTokenIds = specials
        padTokenId = pad
        bosTokenId = bos
        eosTokenId = eos
    }

    fun decode(tokenIds: IntArray, postProcess: Boolean = true): String {
        val bytes = ByteArrayOutputStream(tokenIds.size * 4)
        for (id in tokenIds) {
            if (id in specialTokenIds) continue
            val token = idToToken[id]
            for (ch in token) {
                val mapped = UNICODE_TO_BYTE[ch]
                if (mapped != null) {
                    bytes.write(mapped.toInt() and 0xFF)
                } else {
                    bytes.write(ch.toString().toByteArray(Charsets.UTF_8))
                }
            }
        }
        val raw = bytes.toString(Charsets.UTF_8.name())
        return if (postProcess) postProcessLatex(raw) else raw
    }

    companion object {
        fun fromFile(file: File): Pix2TextTokenizer = Pix2TextTokenizer(file.readText(Charsets.UTF_8))

        private val UNICODE_TO_BYTE: Map<Char, Byte> = buildMap {
            val direct = buildList {
                for (b in '!'.code..'~'.code) add(b)
                for (b in '¡'.code..'¬'.code) add(b)
                for (b in '®'.code..'ÿ'.code) add(b)
            }
            val directSet = direct.toHashSet()
            for (b in direct) {
                put(b.toChar(), b.toByte())
            }
            var extra = 0
            for (b in 0..255) {
                if (b !in directSet) {
                    put((256 + extra).toChar(), b.toByte())
                    extra++
                }
            }
        }

        private val LEADING_CARET_REGEX = Regex("""^\^\s*\{\s*(.*?)\s*\}""")
        private val LEADING_UNDERSCORE_REGEX = Regex("""^_\s*\{\s*(.*?)\s*\}""")
        private val TRAILING_LATEX_WS_REGEX = Regex(
            """(?:\\ +|\\quad\s*|\\qquad\s*|\\,\s*|\\:\s*|\\;\s*|\\enspace\s*|\\thinspace\s*|\\!\s*)+$""",
        )
        private val ILLEGAL_SYMBOLS: List<Pair<Regex, String>> = listOf(
            Regex("""\\\.""") to """\\ .""",
            Regex("""\\=""") to """\\ =""",
            Regex("""\\-""") to """\\ -""",
            Regex("""\\~""") to """\\ ~""",
        )
        private val EMPTY_COMMAND_PATTERNS: List<Regex> = listOf(
            Regex("""\\hat\s*\{\s*\}"""),
            Regex("""\^\s*\{\s*\}"""),
            Regex("""_\s*\{\s*\}"""),
            Regex("""\\text\s*\{\s*\}"""),
            Regex("""\\tilde\s*\{\s*\}"""),
            Regex("""\\bar\s*\{\s*\}"""),
            Regex("""\\vec\s*\{\s*\}"""),
            Regex("""\\acute\s*\{\s*\}"""),
            Regex("""\\grave\s*\{\s*\}"""),
            Regex("""\\breve\s*\{\s*\}"""),
            Regex("""\\overline\s*\{\s*\}"""),
            Regex("""\\dot\s*\{\s*\}"""),
            Regex("""\\ddot\s*\{\s*\}"""),
            Regex("""\\widehat\s*\{\s*\}"""),
            Regex("""\\widetilde\s*\{\s*\}"""),
        )
        private val CMD_BEFORE_NON_LETTER_REGEX = Regex("""\\([a-zA-Z]+)\s+(?![a-zA-Z])""")
        private val OPEN_BRACE_WS_REGEX = Regex("""\{\s+""")
        private val CLOSE_BRACE_WS_REGEX = Regex("""\s+\}""")
        private val OPERATOR_WS_REGEX = Regex("""(?<=[^\\])\s*([+\-=])\s*""")
        private val SCRIPT_WS_REGEX = Regex("""\s*([\^_])\s*""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")

        fun postProcessLatex(input: String): String {
            var text = input.trim()
            text = LEADING_CARET_REGEX.replace(text, "$1").trim()
            text = LEADING_UNDERSCORE_REGEX.replace(text, "$1").trim()
            text = TRAILING_LATEX_WS_REGEX.replace(text, "").trim()
            for ((regex, replacement) in ILLEGAL_SYMBOLS) {
                text = regex.replace(text, replacement)
            }
            repeat(10) {
                var next = text
                for (pattern in EMPTY_COMMAND_PATTERNS) {
                    next = pattern.replace(next, "")
                }
                next = next.trim()
                if (next == text) return@repeat
                text = next
            }
            text = CMD_BEFORE_NON_LETTER_REGEX.replace(text, """\\$1""")
            text = OPEN_BRACE_WS_REGEX.replace(text, "{")
            text = CLOSE_BRACE_WS_REGEX.replace(text, "}")
            text = OPERATOR_WS_REGEX.replace(text, "$1")
            text = SCRIPT_WS_REGEX.replace(text, "$1")
            text = MULTI_SPACE_REGEX.replace(text, " ")
            return text.trim()
        }
    }
}
