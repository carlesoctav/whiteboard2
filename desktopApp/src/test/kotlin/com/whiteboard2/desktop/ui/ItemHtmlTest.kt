package com.whiteboard2.desktop.ui

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.ui.items.itemPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ItemHtmlTest {
    private fun html(type: ItemType, body: String, hint: String = "Click") =
        itemPage(Item("i", type, "T", "x", bodyHtml = "<!DOCTYPE html>\n<html lang=\"en\"><head></head><body>$body</body></html>"), true, emptyMap(), openHint = hint).forDesktop()

    @Test
    fun `the page has everything in it and may load nothing`() {
        for (type in ItemType.entries) {
            val page = html(type, "<p>Hi</p>")
            assertFalse("2sigma-items.invalid" in page)
            assertFalse("@font-face" in page)
            assertTrue("NewComputerModernMath" in page, "the styles of the tablet")
            assertTrue(page.indexOf("Content-Security-Policy") < page.indexOf("<style>"), "the rules come first")
            assertTrue("default-src 'none'" in page)
        }
        assertFalse("script-src" in html(ItemType.PROBLEM, ""))
        assertTrue("script-src 'unsafe-inline'" in html(ItemType.EXPLANATION, ""))
    }

    @Test
    fun `letters that JavaFX can't draw move only in formulas`() {
        val n = String(Character.toChars(0x1D45B))
        val page = html(ItemType.EXPLANATION, "<math><mi>$n</mi><mo>+</mo><mi mathvariant=\"normal\">$n</mi></math><p>$n</p><script>\"$n\"</script>")
        assertTrue("<mi class=\"letters\">\uE45B</mi><mo>+</mo><mi class=\"letters\" mathvariant=\"normal\">\uE45B</mi>" in page)
        assertTrue("<p>$n</p><script>\"$n\"</script>" in page)
    }

    @Test
    fun `an open problem has no hint`() {
        assertTrue("class=\"hint\">Click<" in html(ItemType.PROBLEM, "x"))
        assertFalse("class=\"hint\"" in html(ItemType.PROBLEM, "x", hint = ""))
    }

    @Test
    fun `the fonts are packaged`() {
        for (name in listOf("/items/fonts/NewCMMath-Regular.otf", "/items/fonts/NewCMMath-Bold.otf", "/fonts/2SigmaMathLetters.otf")) {
            assertEquals("OTTO", javaClass.getResourceAsStream(name)!!.use { it.readNBytes(4) }.decodeToString(), name)
        }
    }
}
