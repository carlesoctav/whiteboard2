package com.whiteboard2.desktop

import com.whiteboard2.desktop.ui.PanelKey
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.TabletScreen
import com.whiteboard2.ui.items.Layer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SidePanelStateTest {
    private fun item(id: String, sha: String = "", page: Int = 0) = Item(id, ItemType.PROBLEM, id, "", sourceSha256 = sha, sourcePage = page)

    private val items = listOf(item("a"), item("b", "y", 3), item("c"))
    private val notebook = Notebook("nb", "N", sources = listOf(Source("x", "x.pdf", pageCount = 10), Source("y", "y.pdf", pageCount = 5)), activeSourceSha256 = "x")
    private val panel = SidePanelState()

    private fun press(key: PanelKey, from: List<Item> = items, book: Notebook? = notebook) = panel.onKey(key, from, null, book)

    @Test
    fun `the keys do what the swipes do on the tablet`() {
        assertTrue(press(PanelKey.ITEMS))
        assertEquals(Layer.ITEMS to "a", panel.layers.top to panel.layers.itemId)
        assertTrue(press(PanelKey.NEXT))
        assertEquals("b", panel.shownItem(items)?.id)
        assertTrue(press(PanelKey.BOOK))
        assertEquals("y" to 2, panel.book(notebook)?.sha256 to panel.bookPages["y"], "the page of the book that the item is about")
        assertTrue(press(PanelKey.CLOSE))
        assertEquals(Layer.ITEMS to "b", panel.layers.top to panel.layers.itemId)
        assertTrue(press(PanelKey.CLOSE))
        assertFalse(panel.isOpen)
        assertFalse(press(PanelKey.CLOSE), "the key is free for others")
        assertFalse(press(PanelKey.NEXT))
    }

    @Test
    fun `a second press closes and the other view takes its place`() {
        press(PanelKey.ITEMS)
        press(PanelKey.ITEMS)
        assertFalse(panel.isOpen)
        press(PanelKey.BOOK)
        assertEquals(Layer.PDF, panel.layers.top)
        press(PanelKey.ITEMS)
        assertEquals(Layer.ITEMS, panel.layers.top)
        press(PanelKey.BOOK)
        press(PanelKey.BOOK)
        assertFalse(panel.isOpen)
    }

    @Test
    fun `the book stays where it was left`() {
        press(PanelKey.BOOK)
        panel.goTo("x", 7)
        press(PanelKey.CLOSE)
        press(PanelKey.ITEMS)
        press(PanelKey.BOOK)
        assertEquals("x" to 7, panel.book(notebook)?.sha256 to panel.bookPages["x"], "item a names no page")
    }

    @Test
    fun `nothing opens without items or books`() {
        assertFalse(press(PanelKey.ITEMS, from = emptyList()))
        assertFalse(press(PanelKey.BOOK, book = notebook.copy(sources = emptyList())))
        press(PanelKey.ITEMS)
        panel.onItems(emptyList())
        assertFalse(panel.isOpen, "a note without items was opened")
    }

    @Test
    fun `opening a problem of a quiz leaves only that one`() {
        press(PanelKey.ITEMS)
        press(PanelKey.NEXT)
        panel.onItems(listOf(items[1]))
        assertEquals("b", panel.shownItem(listOf(items[1]))?.id)
        assertTrue(panel.isOpen)
    }

    @Test
    fun `full screen ends with one step back or when the panel closes`() {
        assertFalse(press(PanelKey.FULL), "nothing is open")
        press(PanelKey.ITEMS)
        assertTrue(press(PanelKey.FULL))
        press(PanelKey.BOOK)
        assertTrue(panel.isFull, "from the item to the book")
        assertTrue(press(PanelKey.CLOSE))
        assertEquals(Layer.PDF to false, panel.layers.top to panel.isFull)
        press(PanelKey.FULL)
        press(PanelKey.BOOK)
        assertFalse(panel.isOpen || panel.isFull)
    }

    @Test
    fun `a book from the list of notebooks opens where it was left`() {
        press(PanelKey.ITEMS)
        panel.openBook(notebook, "y")
        assertEquals(Layer.PDF to "y", panel.layers.top to panel.book(notebook)?.sha256)
        press(PanelKey.CLOSE)
        assertFalse(panel.isOpen)
    }

    @Test
    fun `it shows what the tablet shows`() {
        val place = SyncMessage.Place("nb", "n")
        panel.follow(place.copy(screen = TabletScreen.ITEMS, itemId = "b"))
        assertEquals(Layer.ITEMS to "b", panel.layers.top to panel.shownItem(items)?.id)
        panel.follow(place.copy(screen = TabletScreen.PDF, sourceSha256 = "y"))
        assertEquals(Layer.PDF to "y", panel.layers.top to panel.book(notebook)?.sha256)
        panel.follow(place.copy(screen = TabletScreen.PDF, sourceSha256 = "y", sourcePage = 4))
        assertEquals(4, panel.jump?.page)
        panel.follow(place)
        assertTrue(panel.isOpen, "the page can be seen beside it")
        panel.fitsBeside = false
        panel.follow(place)
        assertFalse(panel.isOpen, "it would cover the page")
    }

    @Test
    fun `full screen does as the tablet does`() {
        val place = SyncMessage.Place("nb", "n")
        val pdf = place.copy(screen = TabletScreen.PDF, sourceSha256 = "y")
        panel.follow(pdf)
        assertFalse(panel.isFull)
        panel.toggleFull()
        panel.follow(place)
        assertFalse(panel.isOpen || panel.isFull)
        panel.follow(place.copy(screen = TabletScreen.NOTEBOOKS))
        panel.follow(pdf)
        assertTrue(panel.isOpen && panel.isFull, "as it was when the tablet left it")
        press(PanelKey.FULL)
        panel.follow(place)
        assertTrue(panel.isOpen, "beside the page again")
        panel.close()
        panel.follow(pdf)
        assertFalse(panel.isFull)
    }
}
