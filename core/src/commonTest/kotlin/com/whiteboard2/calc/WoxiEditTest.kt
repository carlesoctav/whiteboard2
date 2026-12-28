package com.whiteboard2.calc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WoxiEditTest {
    private val integrate = listOf(
        "Integrate[f, x, options…]",
        "Integrate[f, {x, xmin, xmax}, options…]",
        "Integrate[f, {x, xmin, xmax}, {y, ymin, ymax}, …, options…]",
    ).map(WoxiForm::parse)

    /** Shows the selection as <...>, and the caret as <>. */
    private fun WoxiEdit.show() = text.substring(0, start) + "<" + text.substring(start, end) + ">" + text.substring(end)

    private fun edit(shown: String): WoxiEdit {
        val start = shown.indexOf('<')
        val end = shown.indexOf('>', start)
        return WoxiEdit(shown.removeRange(end, end + 1).removeRange(start, start + 1), start, end - 1)
    }

    private fun WoxiEdit.typeAll(keys: String) = keys.fold(this) { edit, key -> edit.type(key) }

    private fun WoxiEdit.call() = WoxiCall.around(text, end).last()

    @Test
    fun fillingInAnIntegralFromSuggestionToResult() {
        var edit = WoxiEdit("").typeAll("int")
        assertEquals("int", edit.word)
        edit = edit.complete("Integrate", integrate[1])
        assertEquals("Integrate[<□>, {□, □, □}]", edit.show())
        edit = edit.typeAll("x^2").next().typeAll("x").next().typeAll("1").next().typeAll("2")
        assertEquals("Integrate[x^2, {x, 1, 2<>}]", edit.show())
        // Going back to another parameter.
        val slots = integrate[1].slots(edit.text, edit.call())
        assertEquals(listOf("f", "x", "xmin", "xmax"), slots.map { it.name })
        edit = edit.goTo(slots[2].value!!).backspace()
        assertEquals("Integrate[x^2, {x, <□>, 2}]", edit.show())
        edit = edit.type('0').next()
        assertEquals("Integrate[x^2, {x, 0, 2}]<>", edit.show())
    }

    @Test
    fun suggestionsReplaceOnlyTheWordBeforeTheCaret() {
        val sin = WoxiForm.parse("Sin[z]")
        assertEquals("2 + Sin[<□>] x", edit("2 + si<> x").complete("Sin", sin).show())
        assertEquals("Cos<>[x]", edit("co<>[x]").complete("Cos", sin).show())
        assertEquals("Pi<>", edit("pi<>").complete("Pi", WoxiForm.parse("Pi[…]")).show())
        assertEquals("f[<□>]", edit("<>").complete("f", null).show())
        assertEquals("", edit("x2 + 12<>").word)
    }

    @Test
    fun bracketsComeInPairs() {
        assertEquals("f[x]<>", WoxiEdit("").typeAll("f[x]").show())
        assertEquals("(<>)", edit("<□>").type('(').show())
        assertEquals("(a + b<>)", edit("<a + b>").type('(').show())
        assertEquals("f<>", edit("f[<>]").backspace().show())
        assertEquals("f[<>]", edit("f[<□>]").backspace().show())
        assertEquals("<>", edit("<>").backspace().show())
        assertEquals("\"a,b\"<>", WoxiEdit("").typeAll("\"a,b\"").show())
    }

    @Test
    fun callsAreFoundAroundTheCaret() {
        fun names(shown: String) = edit(shown).let { e -> WoxiCall.around(e.text, e.end).map { it.name } }
        assertEquals(listOf("Integrate", "Sin"), names("Integrate[Sin[x<>], x]"))
        assertEquals(listOf("Integrate"), names("Integrate[Sin[x]<>, x]"))
        assertEquals(listOf("Integrate"), names("Integrate[x^2, <>"))
        assertEquals(emptyList(), names("Integrate[x, x]<>"))
        assertEquals(emptyList(), names("m[[<>1]] + y'[x]"))
        assertEquals(listOf("f"), names("f[\"]\", <>]"))
    }

    @Test
    fun theFormFollowsTheArguments() {
        fun best(text: String) = WoxiForm.bestFor(text, WoxiCall.around(text, text.indexOf('[') + 1).first(), integrate)
        assertEquals(integrate[0], best("Integrate[x^2, x]"))
        assertEquals(integrate[1], best("Integrate[x^2, {x, 1, 2}]"))
        assertEquals(integrate[2], best("Integrate[x y, {x, 1, 2}, {y, 0, 1}]"))
        assertEquals(integrate[1], best("Integrate[x^2, {x, 1, 2}, Assumptions -> a > 0]"))
        assertNull(best("Integrate[a, b, c, d]"))
    }

    @Test
    fun switchingTheFormKeepsTheValues() {
        val indefinite = edit("Integrate[x^2, x<>, Assumptions -> True]")
        val definite = integrate[0].switchTo(integrate[1], indefinite, indefinite.call())
        assertEquals("Integrate[x^2, {x, <□>, □}, Assumptions -> True]", definite.show())
        assertEquals(
            "Integrate[x^2, x, Assumptions -> True<>]",
            integrate[1].switchTo(integrate[0], definite, WoxiCall.around(definite.text, 11).last()).show(),
        )
    }

    @Test
    fun rulesAndOptions() {
        val limit = WoxiForm.parse("Limit[f, x -> a, options…]")
        assertEquals("Limit[□, □ -> □]", limit.template("Limit"))
        val text = "Limit[Sin[x]/x, x -> 0]"
        assertEquals(
            listOf("Sin[x]/x", "x", "0"),
            limit.slots(text, WoxiCall.around(text, 7).first()).map { text.substring(it.value!!.start, it.value!!.end) },
        )
        val option = WoxiOption("PrincipalValue", "False")
        val added = edit("Integrate[1/x<>, x]").let { it.setOption(it.call(), option) }
        assertEquals("Integrate[1/x, x, PrincipalValue -> <False>]", added.show())
        val again = added.typeAll("True").let { it.setOption(it.call(), option) }
        assertEquals("Integrate[1/x, x, PrincipalValue -> <True>]", again.show())
    }

    @Test
    fun usefulFunctionsComeFirst() {
        val names = listOf("Integer", "IntegerDigits", "Integrate", "Interval")
        assertEquals(listOf("intensity", "Integrate", "Integer", "Interval", "IntegerDigits"), rankSuggestions("int", names, listOf("intensity", "y")))
        assertEquals("Integer", rankSuggestions("integer", names, emptyList()).first())
    }
}
