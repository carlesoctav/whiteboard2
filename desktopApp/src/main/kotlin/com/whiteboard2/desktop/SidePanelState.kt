package com.whiteboard2.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.whiteboard2.desktop.ui.PanelKey
import com.whiteboard2.model.Item
import com.whiteboard2.model.Notebook
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.TabletScreen
import com.whiteboard2.ui.items.Layer
import com.whiteboard2.ui.items.Layers
import com.whiteboard2.ui.items.PdfTarget

/** What is beside the page. The tablet has the same steps, but there each covers the one before. */
class SidePanelState {
    var layers by mutableStateOf(Layers())
        private set

    /** The panel fills the window, over the page and the toolbar. */
    var isFull by mutableStateOf(false)
        private set

    fun toggleFull() {
        isFull = isOpen && !isFull
        returnsFull = false
    }

    /** The tablet left what was shown full. It is full again when the tablet comes back to it. */
    private var returnsFull = false

    /** The page can be seen beside the panel. False when the window is too narrow for both. */
    var fitsBeside = true

    /** The book that is open or was last open, by notebook. */
    private val books = mutableStateMapOf<String, String>()

    /** The page where each book was left, from 0. The tablet's own place stays as it is. */
    val bookPages = mutableStateMapOf<String, Int>()

    /** Set to jump to a page, also to the same one again. */
    var jump by mutableStateOf<Jump?>(null)
        private set

    fun jumped() {
        jump = null
    }

    class Jump(val sha256: String, val page: Int)

    /** The user writes into a field, so letters aren't keys. */
    var isTyping by mutableStateOf(false)

    val isOpen: Boolean get() = layers.top != Layer.CANVAS

    fun shownItem(items: List<Item>): Item? = items.firstOrNull { it.id == layers.itemId } ?: items.firstOrNull()

    /** Another note or problem was opened, or the hub changed the items. */
    fun onItems(items: List<Item>) {
        layers = layers.without(items)
        if (!isOpen) isFull = false
    }

    fun toggleItems(items: List<Item>, problemId: String?) {
        returnsFull = false
        layers = when {
            layers.top == Layer.ITEMS -> layers.toCanvas()
            items.isEmpty() -> layers
            else -> layers.toCanvas().swipeUpOnCanvas(items, problemId)
        }
        if (!isOpen) isFull = false
    }

    /** From an item, the book opens at the page that the item is about. */
    fun toggleBook(items: List<Item>, notebook: Notebook?) {
        returnsFull = false
        if (layers.top == Layer.PDF) {
            close()
            return
        }
        if (notebook == null || notebook.sources.isEmpty()) return
        val item = shownItem(items).takeIf { layers.top == Layer.ITEMS }
        item?.let { Layers.pdfFor(it, notebook) }?.takeIf { it.page != null }?.let { target -> open(notebook, target) }
        layers = layers.openPdf()
    }

    /** From the list of notebooks. */
    fun openBook(notebook: Notebook, sha256: String) {
        returnsFull = false
        books[notebook.id] = sha256
        layers = layers.toCanvas().openPdf()
    }

    /** Shows what the tablet shows over its page. The panel stays when the tablet is back on the page, if both can be seen. */
    fun follow(place: SyncMessage.Place) {
        when (place.screen) {
            TabletScreen.PAGE, TabletScreen.NOTEBOOKS -> if (isFull || !fitsBeside) {
                returnsFull = returnsFull || isFull
                isFull = false
                layers = layers.toCanvas()
            }
            TabletScreen.ITEMS -> layers = layers.toCanvas().copy(top = Layer.ITEMS, itemId = place.itemId)
            TabletScreen.PDF -> layers = layers.openPdf()
        }
        if (isOpen && returnsFull) {
            isFull = true
            returnsFull = false
        }
        val sha256 = place.sourceSha256 ?: return
        books[place.notebookId] = sha256
        place.sourcePage?.let { if (bookPages[sha256] != it) goTo(sha256, it) }
    }

    private fun open(notebook: Notebook, target: PdfTarget) {
        books[notebook.id] = target.sha256
        target.page?.let { goTo(target.sha256, it) }
    }

    fun goTo(sha256: String, page: Int) {
        bookPages[sha256] = page
        jump = Jump(sha256, page)
    }

    fun book(notebook: Notebook) = notebook.sources.firstOrNull { it.sha256 == books[notebook.id] } ?: notebook.activeSource

    fun selectBook(notebook: Notebook, sha256: String) {
        books[notebook.id] = sha256
    }

    /** One step back, like a swipe down. */
    fun down() {
        if (isFull) isFull = false else layers = layers.down()
    }

    fun close() {
        layers = layers.toCanvas()
        isFull = false
        returnsFull = false
    }

    fun step(items: List<Item>, by: Int) {
        val index = items.indexOf(shownItem(items))
        items.getOrNull(index + by)?.let { layers = layers.showItem(it.id) }
    }

    /** Whether the key did something. */
    fun onKey(key: PanelKey, items: List<Item>, problemId: String?, notebook: Notebook?): Boolean {
        val before = layers to isFull
        when (key) {
            PanelKey.ITEMS -> toggleItems(items, problemId)
            PanelKey.BOOK -> toggleBook(items, notebook)
            PanelKey.CLOSE -> down()
            PanelKey.FULL -> toggleFull()
            PanelKey.PREVIOUS -> if (layers.top == Layer.ITEMS) step(items, -1)
            PanelKey.NEXT -> if (layers.top == Layer.ITEMS) step(items, 1)
        }
        return layers to isFull != before
    }
}
