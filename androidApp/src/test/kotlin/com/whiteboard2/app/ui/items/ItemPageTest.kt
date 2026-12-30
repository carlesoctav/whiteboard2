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

    private fun draw(item: Item, dark: Boolean = false) = webItem(item, column, dark, zone = ZoneOffset.UTC)

    private fun json(item: Item): String =
        Json.encodeToString(WebPage.serializer(), webPage(1, listOf(draw(item)), column, dark = false, colors = emptyMap()))

    @Test
    fun aLockedSolutionNeverReachesThePage() {
        assertFalse("SECRET" in json(problem))
        assertFalse("SECRET" in json(problem.copy(solutionUnlockedAt = -1L)))
        assertFalse("SECRET" in pageScript(webPage(1, listOf(draw(problem)), column, dark = false, colors = emptyMap())))
        val unlocked = problem.copy(solutionUnlockedAt = 5)
        assertTrue("SECRET" in json(unlocked))
        assertNotEquals("unlocking changes WebItem so the view re-renders", draw(problem), draw(unlocked))
        assertNull(draw(problem.copy(solution = " ", solutionUnlockedAt = 5)).solution)
        assertFalse("SECRET" in json(problem.copy(type = ItemType.EXPLANATION, solutionUnlockedAt = 5)))
    }

    @Test
    fun liveUpdatesChangeWebItemAndInvalidateOnlyChangedTexts() {
        val initial = draw(problem)
        val retitled = draw(problem.copy(title = "New title", reference = "New ref"))
        assertNotEquals(initial, retitled)
        assertEquals("statement key stays cached when only metadata changes", initial.statement.key, retitled.statement.key)

        val reworded = draw(problem.copy(body = "Show that \$f(0) = 0\$."))
        assertNotEquals(initial.statement.key, reworded.statement.key)

        val marked = draw(problem.copy(marks = listOf(Mark("m1", "p1", Verdict.WRONG, "Check \$x=0\$.", createdAt = 1000L))))
        assertNotEquals(initial, marked)
        assertEquals(WebStatus("again", "Try again"), marked.status)
        assertEquals(1, marked.marks.size)
        assertNotNull(marked.marks[0].feedback)
        assertNotEquals(marked.statement.key, marked.marks[0].feedback!!.key)
    }

    @Test
    fun themeSwitchChangesKeysForEveryTypstText() {
        val withAll = problem.copy(
            solutionUnlockedAt = 10L,
            marks = listOf(Mark("m1", "p1", Verdict.PARTIAL, "Almost there.", createdAt = 1000L)),
        )
        val light = draw(withAll, dark = false)
        val dark = draw(withAll, dark = true)
        assertNotEquals(light.statement.key, dark.statement.key)
        assertNotEquals(light.solution!!.key, dark.solution!!.key)
        assertNotEquals(light.marks[0].feedback!!.key, dark.marks[0].feedback!!.key)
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
    fun anExplanationIsInteractiveHtml() {
        val shown = draw(problem.copy(type = ItemType.EXPLANATION, reference = ""))
        assertEquals("Explanation", shown.source)
        assertNull(shown.status)
        assertFalse(shown.opensPages)
        assertTrue(shown.interactive)
        assertTrue(shown.marks.isEmpty())
        assertFalse(draw(problem).interactive)
    }

    @Test
    fun anExplanationWhoseScriptNeverEndsIsNotRunAgainUntilItChanges() {
        val explanation = problem.copy(type = ItemType.EXPLANATION, body = "loops")
        fun stuck(item: Item) = webItem(item, column, dark = true, stuckBodies = setOf("loops")).stuck
        assertTrue(stuck(explanation))
        assertFalse(stuck(explanation.copy(body = "fixed")))
        assertFalse("a problem has no scripts", stuck(explanation.copy(type = ItemType.PROBLEM)))
        val sent = pageScript(webPage(1, listOf(webItem(explanation, column, true, setOf("loops"))), column, true, emptyMap()))
        assertTrue("\"stuck\":true" in sent)
        assertFalse("the text goes to the page only once", "\"body\"" in sent)
    }

    @Test
    fun theAnswerAboutATouchIsRead() {
        assertNull(touchedPlace(null))
        assertNull(touchedPlace("null"))
        val place = touchedPlace("""{"free":true,"atTop":false,"atEnd":true}""")!!
        assertTrue(place.free && !place.atTop && place.atEnd)
    }

    @Test
    fun compiledHtmlIsReusedOnlyForTheSameDocument() {
        val key = draw(problem).statement.key
        assertEquals(key, draw(problem.copy(id = "p2", title = "Other")).statement.key)
        assertNotEquals(key, draw(problem.copy(body = "Other")).statement.key)
        assertNotEquals(key, draw(problem, dark = true).statement.key)
        assertEquals("HTML reflows natively across widths", key, webItem(problem, columnFor(1280f, 1f), false).statement.key)
        assertEquals(64, key.length)
        assertEquals(TypstPage.htmlLinesBefore, webPage(1, listOf(draw(problem)), column, dark = false, colors = emptyMap()).linesBefore)
    }

    @Test
    fun theTextKeepsItsSizeAndTheColumnItsWidth() {
        assertEquals(Column(800f, 533), column)
        assertEquals("a wide screen gets margins", Column(840f, 560), columnFor(1280f, 1f))
        assertEquals("larger text, so fewer points", Column(840f, 280), columnFor(1280f, 2f))
        val degenerate = columnFor(0f, 0f)
        assertTrue(degenerate.widthDp >= 1f && degenerate.widthPt >= 1 && degenerate.scale.isFinite() && degenerate.scale > 0f)
    }

    @Test
    fun theNeighboursAreDrawnAfterTheShownItem() {
        val items = List(100) { problem.copy(id = "p$it") }
        assertEquals(listOf("p5", "p6", "p4"), itemsToDraw(items, 5).map { it.id })
        assertEquals(listOf("p0", "p1"), itemsToDraw(items, 0).map { it.id })
        assertEquals(listOf("p99", "p98"), itemsToDraw(items, 99).map { it.id })
        assertEquals(listOf("p0"), itemsToDraw(listOf(problem.copy(id = "p0")), 0).map { it.id })
    }

    @Test
    fun theCompilerMatchesTheServerTypstMinorVersion() {
        val minor = TypstPage.TYPST_VERSION.substringBeforeLast('.')
        assertTrue(COMPILER_VERSION.contains("typst $minor."))
        assertTrue(COMPILER_VERSION.contains("typst-wasm 1.0.0"))
        assertTrue(COMPILER_VERSION.endsWith(", html"))
    }

    @Test
    fun onlyPackagedFilesAreServed() {
        val host = "2sigma-items.invalid"
        assertEquals("typst/page.html" to "text/html", assetFor("https", host, "/page.html"))
        assertEquals("typst/worker.js" to "text/javascript", assetFor("https", host, "/worker.js"))
        assertEquals("typst/typst-wasm/index.js" to "text/javascript", assetFor("https", host, "/typst-wasm/index.js"))
        assertEquals("typst/typst-wasm/nanotar.js" to "text/javascript", assetFor("https", host, "/typst-wasm/nanotar.js"))
        assertEquals("application/wasm", assetFor("https", host, "/typst-wasm/engine/engine.core.wasm")?.second)
        assertEquals("application/wasm", assetFor("https", host, "/typst-wasm/engine/engine.core2.wasm")?.second)
        assertEquals("application/wasm", assetFor("https", host, "/typst-wasm/engine/engine.core3.wasm")?.second)
        assertNull(assetFor("https", "packages.typst.org", "/page.html"))
        assertNull(assetFor("https", "evil.example", "/worker.js"))
        assertNull(assetFor("http", host, "/page.html"))
        assertNull(assetFor("https", host, "/page.html", port = 443))
        assertNull(assetFor("file", null, "/page.html"))
        assertNull(assetFor("https", host, "page.html"))
        assertNull(assetFor("https", host, "/../secret.js"))
        assertNull(assetFor("https", host, "/typst-wasm\\index.js"))
        assertNull(assetFor("https", host, "//page.html"))
        assertNull(assetFor("https", host, "/open/3"))
        assertNull(assetFor("https", host, "/README.md"))
    }

    @Test
    fun openLinksOnlyMatchCurrentRenderOnItemsOrigin() {
        val host = "2sigma-items.invalid"
        assertTrue(isOpenLink("https", host, "/open/3", -1, render = 3))
        assertFalse(isOpenLink("https", host, "/open/2", -1, render = 3))
        assertFalse(isOpenLink("http", host, "/open/3", -1, render = 3))
        assertFalse(isOpenLink("https", host, "/open/3", 8443, render = 3))
        assertFalse(isOpenLink("https", "evil.example", "/open/3", -1, render = 3))
        assertFalse(isOpenLink("https", host, "/open/3/extra", -1, render = 3))
        assertFalse(isOpenLink("javascript", null, null, -1, render = 3))
    }

    @Test
    fun pageScriptEscapesLineSeparatorsAndWrapsShowItems() {
        val tricky = problem.copy(title = "A\u2028B\u2029\"</script>")
        val script = pageScript(webPage(1, listOf(draw(tricky)), column, dark = false, colors = emptyMap()))
        assertTrue(script.startsWith("showItems("))
        assertTrue(script.endsWith(")"))
        assertFalse("\u2028" in script)
        assertFalse("\u2029" in script)
        assertTrue("\\u2028" in script)
        assertTrue("\\u2029" in script)
    }

    @Test
    fun everyFileThePageNeedsIsPackagedAndIsolated() {
        val assets = File("src/main/assets")
        val page = File(assets, "typst/page.js").readText()
        val worker = File(assets, "typst/worker.js").readText()
        val html = File(assets, "typst/page.html").readText()
        val fonts = Regex("\"([\\w-]+\\.[ot]tf)\"").findAll(page).map { it.groupValues[1] }.toSet()
        assertEquals(File(assets, "typst/fonts").list()!!.filter { it.endsWith("tf") }.toSet(), fonts)
        assertTrue("the page has the policy of the worker", "content=\"$CONTENT_POLICY\"" in html)
        for (path in listOf(
            "/page.html",
            "/page.css",
            "/page.js",
            "/worker.js",
            "/typst-wasm/index.js",
            "/typst-wasm/nanotar.js",
            "/typst-wasm/engine/engine.core.wasm",
            "/typst-wasm/engine/engine.core2.wasm",
            "/typst-wasm/engine/engine.core3.wasm",
        )) {
            val mapped = assetFor("https", "2sigma-items.invalid", path)
            assertNotNull(path, mapped)
            assertTrue(path, File(assets, mapped!!.first).isFile)
        }
        for (forbidden in listOf("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(")) {
            assertFalse("page.js must not use $forbidden", forbidden in page)
        }
        assertTrue("worker uses JSPI backend", "backend: \"jspi\"" in worker)
        assertTrue("worker compiles to html", "format: \"html\"" in worker)
        assertTrue("explanations sandbox iframe without allow-same-origin", "setAttribute(\"sandbox\", \"allow-scripts\")" in page)
        val codeWithoutComments = page.replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//.*"), "")
        assertFalse("sandbox must never combine allow-same-origin", "allow-same-origin" in codeWithoutComments)
    }
}
