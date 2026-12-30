package com.whiteboard2.app.ui.items

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.Verdict
import com.whiteboard2.typst.TypstPage
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneOffset

class ItemPageTest {
    private val column = columnFor(screenWidthDp = 800f, fontScale = 1f)
    private val problem = Item(
        id = "p1",
        noteId = "n1",
        type = ItemType.PROBLEM,
        title = "Additive functions",
        body = "Show that \$f(x) = c x\$.",
        reference = "Abbott, Exercise 1.3.4",
        solution = "THE SECRET",
    )

    private fun draw(item: Item, dark: Boolean = false) = webItem(item, column, dark, ZoneOffset.UTC)

    private fun json(item: Item): String =
        Json.encodeToString(WebPage.serializer(), webPage(1, listOf(draw(item)), column, dark = false, colors = emptyMap()))

    @Test
    fun aLockedSolutionNeverReachesThePage() {
        assertFalse("SECRET" in json(problem))
        assertTrue("SECRET" in json(problem.copy(solutionUnlockedAt = 5)))
        assertNull(draw(problem.copy(solution = " ", solutionUnlockedAt = 5)).solution)
        assertFalse("SECRET" in json(problem.copy(type = ItemType.EXPLANATION, solutionUnlockedAt = 5)))
    }

    @Test
    fun aProblemShowsItsNewestMarkFirst() {
        val marks = listOf(
            Mark("m2", "p1", Verdict.PARTIAL, "Almost.", createdAt = 86_400_000),
            Mark("m1", "p1", Verdict.WRONG, "", createdAt = 0),
        )
        val shown = draw(problem.copy(marks = marks))
        assertEquals("Problem · Abbott, Exercise 1.3.4", shown.source)
        assertEquals(WebStatus("again", "Try again"), shown.status)
        assertTrue(shown.opensPages)
        assertEquals(listOf("m2", "m1"), shown.marks.map { it.id })
        assertTrue("Almost." in shown.marks[0].feedback!!.typst)
        assertNull("nothing to compile", shown.marks[1].feedback)

        assertEquals("new", draw(problem).status?.tone)
        val solved = problem.copy(marks = listOf(Mark("m3", "p1", Verdict.CORRECT, createdAt = 1)) + marks)
        assertEquals(WebStatus("correct", "Solved"), draw(solved).status)
    }

    @Test
    fun anExplanationIsOnlyRead() {
        val shown = draw(problem.copy(type = ItemType.EXPLANATION, reference = ""))
        assertEquals("Explanation", shown.source)
        assertNull(shown.status)
        assertFalse(shown.opensPages)
        assertTrue(shown.marks.isEmpty())
    }

    @Test
    fun aPictureIsReusedOnlyForTheSameDocument() {
        val key = draw(problem).statement.key
        assertEquals(key, draw(problem.copy(id = "p2", title = "Other")).statement.key)
        assertNotEquals(key, draw(problem.copy(body = "Other")).statement.key)
        assertNotEquals(key, draw(problem, dark = true).statement.key)
        assertNotEquals(key, webItem(problem, columnFor(1280f, 1f), false).statement.key)
        assertEquals(64, key.length)
    }

    @Test
    fun theTextKeepsItsSizeAndTheColumnItsWidth() {
        assertEquals(Column(800f, 533), column)
        assertEquals("a wide screen gets margins", Column(840f, 560), columnFor(1280f, 1f))
        assertEquals("larger text, so fewer points", Column(840f, 280), columnFor(1280f, 2f))
    }

    @Test
    fun theNeighboursAreDrawnAfterTheShownItem() {
        val items = List(100) { problem.copy(id = "p$it") }
        assertEquals(listOf("p5", "p6", "p4"), itemsToDraw(items, 5).map { it.id })
        assertEquals(listOf("p0", "p1"), itemsToDraw(items, 0).map { it.id })
        assertEquals(listOf("p99", "p98"), itemsToDraw(items, 99).map { it.id })
    }

    @Test
    fun theCompilerIsTheVersionOfTheServer() {
        assertTrue(COMPILER_VERSION.startsWith("typst ${TypstPage.TYPST_VERSION},"))
    }

    @Test
    fun onlyPackagedFilesAreServed() {
        val host = "2sigma-items.invalid"
        assertEquals("typst/page.html" to "text/html", assetFor("https", host, "/page.html"))
        assertEquals("application/wasm", assetFor("https", host, "/compiler/typst_ts_web_compiler_bg.wasm")?.second)
        assertNull(assetFor("https", "packages.typst.org", "/page.html"))
        assertNull(assetFor("http", host, "/page.html"))
        assertNull(assetFor("file", null, "/page.html"))
        assertNull(assetFor("https", host, "/../secret.js"))
        assertNull(assetFor("https", host, "/open/3"))
        assertNull(assetFor("https", host, "/README.md"))
    }

    @Test
    fun everyFileThePageNeedsIsPackaged() {
        val assets = File("src/main/assets")
        val page = File(assets, "typst/page.js").readText()
        val fonts = Regex("\"([\\w-]+\\.[ot]tf)\"").findAll(page).map { it.groupValues[1] }.toSet()
        assertEquals(File(assets, "typst/fonts").list()!!.filter { it.endsWith("tf") }.toSet(), fonts)
        assertTrue("the page has the policy of the worker", "content=\"$CONTENT_POLICY\"" in File(assets, "typst/page.html").readText())
        assertNotNull(assetFor("https", "2sigma-items.invalid", "/worker.js"))
    }
}
