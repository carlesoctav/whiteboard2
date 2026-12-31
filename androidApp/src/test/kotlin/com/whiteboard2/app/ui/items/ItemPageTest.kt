package com.whiteboard2.app.ui.items

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.Verdict
import com.whiteboard2.ui.items.itemPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneOffset

class ItemPageTest {
    /** A page as the server makes it. */
    private fun stored(body: String, style: String = "mtable{}") =
        "<!DOCTYPE html>\n<html lang=\"en\">\n  <head>\n    <meta charset=\"utf-8\">\n    <style>$style</style></head>\n  <body>$body</body>\n</html>\n"

    private val problem = Item(
        id = "p1",
        type = ItemType.PROBLEM,
        title = "Additive functions",
        body = "Show it.",
        bodyHtml = stored("<p>Show it.</p>"),
        reference = "Abbott, Exercise 1.3.4",
        solution = "THE SECRET",
        solutionHtml = stored("<p>THE SECRET</p>"),
    )
    private val explanation = Item(
        id = "e1", type = ItemType.EXPLANATION, title = "Sums", body = "Play.",
        bodyHtml = stored("<button>Go</button><script>go()</script>"),
    )
    private val colors = mapOf("page" to "#141218", "text" to "#e6e1e5")

    private fun page(item: Item, dark: Boolean = false, isStuck: Boolean = false) = itemPage(item, dark, colors, isStuck, ZoneOffset.UTC)

    private fun assertOrder(html: String, vararg parts: String) {
        val places = parts.map { part -> html.indexOf(part).also { assertTrue("$part is missing in $html", it >= 0) } }
        assertEquals(places.sorted(), places)
    }

    @Test
    fun aLockedSolutionNeverReachesThePage() {
        assertFalse("SECRET" in page(problem).toString())
        assertFalse("SECRET" in page(problem.copy(solutionUnlockedAt = -1L)).html)
        assertTrue("SECRET" in page(problem.copy(solutionUnlockedAt = 5)).html)
        assertFalse("Solution" in page(problem.copy(solution = " ", solutionUnlockedAt = 5)).html)
        assertFalse("SECRET" in page(problem.copy(type = ItemType.EXPLANATION, solutionUnlockedAt = 5)).html)
    }

    @Test
    fun aProblemShowsItsNewestMarkAndFoldsTheOthers() {
        val marks = listOf(
            Mark("m3", "p1", Verdict.PARTIAL, "Almost.", stored("<p>Almost.</p>"), createdAt = 86_400_000),
            Mark("m2", "p1", Verdict.WRONG, "", createdAt = 1),
            Mark("m1", "p1", Verdict.WRONG, "No.", stored("<p>No.</p>"), createdAt = 0),
        )
        val html = page(problem.copy(marks = marks, solutionUnlockedAt = 1)).html
        assertOrder(
            html, "Problem · Abbott, Exercise 1.3.4", "Additive functions</h1>", "status again", "Try again", "<a class=\"statement\"", "Show it.",
            "Tap to open your pages</span></a>", "Feedback", "status partial", "Almost.", "<details><summary>2 earlier marks", "status wrong", "No.",
            "</details>", "Solution", "THE SECRET",
        )
        assertTrue("Not marked yet" in page(problem).html)
        assertTrue("Solved" in page(problem.copy(marks = listOf(Mark("m4", "p1", Verdict.CORRECT, createdAt = 2)) + marks)).html)
        assertTrue("1 earlier mark<" in page(problem.copy(marks = marks.take(2))).html)
    }

    @Test
    fun onlyAnExplanationRunsScripts() {
        assertFalse(page(problem).runsScripts)
        assertFalse("script-src" in PROBLEM_POLICY)
        assertTrue(PROBLEM_POLICY.startsWith("default-src 'none'"))
        assertTrue(EXPLANATION_POLICY.endsWith("sandbox allow-scripts"))
        assertFalse("connect-src" in EXPLANATION_POLICY)

        val shown = page(explanation)
        assertTrue(shown.runsScripts)
        assertOrder(shown.html, "<!DOCTYPE html>", "<head>", "--accent:", "explanation.css", "explanation.js", "mtable{}", "</head>", "<button>Go", "go()")
        assertTrue("without a head it still starts first", itemPage(explanation.copy(bodyHtml = "<!DOCTYPE html><p>x"), false, colors).html.startsWith("<!DOCTYPE html><meta"))
    }

    @Test
    fun anExplanationWhoseScriptNeverEndsIsNotRunAgain() {
        val stuck = page(explanation, isStuck = true)
        assertFalse(stuck.runsScripts)
        assertTrue("never ends" in stuck.html)
        assertFalse("go()" in stuck.html)
    }

    @Test
    fun aTextWithoutAPageSaysSo() {
        assertTrue("isn't ready yet" in page(problem.copy(bodyHtml = "")).html)
        assertTrue("Tap to open" in page(problem.copy(bodyHtml = "")).html)
        val empty = page(explanation.copy(bodyHtml = ""))
        assertTrue("isn't ready yet" in empty.html)
        assertFalse(empty.runsScripts)
    }

    @Test
    fun darkModeIsAClassAndColors() {
        for (item in listOf(problem, explanation)) {
            val dark = page(item, dark = true)
            assertTrue("<html class=\"dark\"" in dark.html)
            assertTrue("color-scheme:dark" in dark.html && "--fg:#ecebf0" in dark.html && "--page:#141218" in dark.html)
            assertFalse("class=\"dark\"" in page(item).html)
        }
    }

    @Test
    fun titlesAreTextAndLinksDoNotNest() {
        val tricky = page(
            problem.copy(
                title = "a < b & \"c\"</h1><script>",
                reference = "<b>",
                bodyHtml = stored("<p><a href=\"x>y\">see</a></p><abbr>k</abbr><svg xmlns:h5=\"x\"><a href=\"z\"><path/></a></svg>"),
            ),
        ).html
        assertTrue("a &lt; b &amp; &quot;c&quot;&lt;/h1&gt;&lt;script&gt;" in tricky)
        assertTrue("&lt;b&gt;" in tricky)
        assertTrue("<p><span class=\"link\">see</span></p><abbr>k</abbr><svg xmlns:h5=\"x\"><a href=\"z\"><path/></a></svg>" in tricky)
    }

    @Test
    fun theStylesOfAllTextsAreThereOnce() {
        val mark = Mark("m", "p1", Verdict.WRONG, "No.", stored("<style>p{}</style><p>No.</p>", ".dark svg [fill=\"#1\"]{fill:#2}"), createdAt = 1)
        val html = page(problem.copy(marks = listOf(mark), solutionUnlockedAt = 1)).html
        assertEquals(2, html.split("mtable{}").size)
        assertOrder(html, "mtable{}", ".dark svg [fill=\"#1\"]{fill:#2}", "page.css", "</head>")
    }

    @Test
    fun theAnswerAboutATouchIsRead() {
        assertNull(touchedPlace(null))
        assertNull(touchedPlace("null"))
        val place = touchedPlace("""{"free":true,"atTop":false,"atEnd":true}""")!!
        assertTrue(place.free && !place.atTop && place.atEnd)
    }

    @Test
    fun onlyTheLinkOfTheShownPageOpensIt() {
        assertTrue(isOpenLink("https://2sigma-items.invalid/item/3?open", 3))
        assertFalse(isOpenLink("https://2sigma-items.invalid/item/2?open", 3))
        assertFalse(isOpenLink("https://2sigma-items.invalid/item/3?open", null))
        assertFalse(isOpenLink("http://2sigma-items.invalid/item/3?open", 3))
        assertFalse(isOpenLink("https://evil.example/item/3?open", 3))
        assertFalse(isOpenLink("https://2sigma-items.invalid:8443/item/3?open", 3))
        assertFalse(isOpenLink("https://2sigma-items.invalid/item/3?open#x", 3))
    }

    @Test
    fun everyFileThatAPageNeedsIsPackaged() {
        val assets = File("src/main/assets/items")
        for (path in ITEM_FILES.keys) assertTrue(path, File(assets, path).isFile)
        for (sheet in listOf("page.css", "explanation.css")) {
            val fonts = Regex("url\\(\"([^\"]+)\"\\)").findAll(File(assets, sheet).readText()).map { "/" + it.groupValues[1] }.toList()
            assertEquals(ITEM_FILES.keys.filter { it.endsWith(".otf") }, fonts)
        }
        for (item in listOf(problem, explanation)) {
            Regex("https://2sigma-items\\.invalid(/[^\"]+)").findAll(page(item).html).forEach { assertTrue(it.value, it.groupValues[1] in ITEM_FILES) }
        }
    }
}
