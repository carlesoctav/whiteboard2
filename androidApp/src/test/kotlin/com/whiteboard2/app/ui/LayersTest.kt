package com.whiteboard2.app.ui

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.ui.items.Layer
import com.whiteboard2.ui.items.Layers
import com.whiteboard2.ui.items.PdfTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LayersTest {
    private fun item(id: String, sha: String = "", page: Int = 0) =
        Item(id, ItemType.PROBLEM, id, "", sourceSha256 = sha, sourcePage = page)

    private val items = listOf(item("a"), item("b"), item("c"))

    @Test
    fun aSwipeUpStartsAtTheOpenProblemThenTheLastSeenThenTheFirst() {
        assertEquals("a", Layers().swipeUpOnCanvas(items, null).itemId)
        val seen = Layers().swipeUpOnCanvas(items, null).showItem("c").down()
        assertEquals(Layer.CANVAS, seen.top)
        assertEquals("c", seen.swipeUpOnCanvas(items, null).itemId)
        assertEquals("b", seen.swipeUpOnCanvas(items, "b").itemId)
        assertEquals("a", seen.swipeUpOnCanvas(listOf(item("a")), null).itemId)
    }

    @Test
    fun thePdfClosesToWhereItWasOpened() {
        val fromCanvas = Layers().swipeUpOnCanvas(emptyList(), null)
        assertEquals(Layer.PDF, fromCanvas.top)
        assertEquals(Layer.CANVAS, fromCanvas.down().top)
        val fromItems = Layers().swipeUpOnCanvas(items, "b").openPdf().openPdf()
        assertEquals(Layer.PDF, fromItems.top)
        assertEquals(Layer.ITEMS to "b", fromItems.down().let { it.top to it.itemId })
        assertEquals(Layer.CANVAS, fromItems.down().down().top)
        assertEquals(Layer.CANVAS, fromItems.toCanvas().top)
    }

    @Test
    fun anItemThatDisappearsMakesRoomForAnother() {
        val open = Layers().swipeUpOnCanvas(items, "b")
        assertEquals("a", open.without(items - items[1]).itemId)
        assertEquals(Layer.CANVAS, open.without(emptyList()).top)
        val pdf = open.openPdf().without(emptyList())
        assertEquals(Layer.PDF, pdf.top)
        assertEquals(Layer.CANVAS, pdf.down().top)
    }

    @Test
    fun thePdfOpensAtTheSourceOfTheItem() {
        val notebook = Notebook("nb", "N", sources = listOf(Source("x", "x.pdf", pageCount = 10), Source("y", "y.pdf", pageCount = 5)), activeSourceSha256 = "y")
        assertEquals(PdfTarget("x", 6), Layers.pdfFor(item("a", "x", 7), notebook))
        assertEquals("the active PDF", PdfTarget("y", 2), Layers.pdfFor(item("a", "", 3), notebook))
        assertEquals("no page", PdfTarget("x", null), Layers.pdfFor(item("a", "x"), notebook))
        assertEquals("past the end", PdfTarget("y", null), Layers.pdfFor(item("a", "y", 9), notebook))
        assertEquals("a removed PDF", PdfTarget("y", null), Layers.pdfFor(item("a", "gone", 7), notebook))
        assertNull(Layers.pdfFor(item("a"), Notebook("nb", "N")))
    }
}
