package com.whiteboard2.app.ui

import com.whiteboard2.app.AndroidWhiteboardUiState
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.sync.TabletScreen
import com.whiteboard2.ui.items.Layer
import com.whiteboard2.ui.items.Layers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TabletPlaceTest {
    private val notebook = Notebook("nb", "N", sources = listOf(Source("x", "x.pdf"), Source("y", "y.pdf")), activeSourceSha256 = "y")
    private val state = AndroidWhiteboardUiState(notebooks = listOf(notebook), activeNotebookId = "nb", activeNoteId = "note")

    @Test
    fun `nothing is told until the canvas shows what was opened`() {
        assertNull(tabletPlace(state, null, 0, Layers(), null))
        assertNull(tabletPlace(state.copy(activeProblemId = "p"), "note", 3, Layers(), null))
        val place = tabletPlace(state.copy(activeProblemId = "p"), "p", 1, Layers(), null)!!
        assertEquals(listOf("nb", "note", "p", 1, TabletScreen.PAGE), listOf(place.notebookId, place.noteId, place.problemId, place.pageIndex, place.screen))
    }

    @Test
    fun `the screen over the page comes with what it shows`() {
        val items = tabletPlace(state, "note", 0, Layers(Layer.ITEMS, "a"), ShownPdfPage("y", 4))!!
        assertEquals(listOf(TabletScreen.ITEMS, "a", null, null), listOf(items.screen, items.itemId, items.sourceSha256, items.sourcePage))
        val pdf = tabletPlace(state, "note", 0, Layers(Layer.PDF, "a"), ShownPdfPage("y", 4))!!
        assertEquals(listOf(TabletScreen.PDF, null, "y", 4), listOf(pdf.screen, pdf.itemId, pdf.sourceSha256, pdf.sourcePage))
        assertNull("the page of another PDF", tabletPlace(state, "note", 0, Layers(Layer.PDF), ShownPdfPage("x", 4))!!.sourcePage)
        assertEquals(TabletScreen.NOTEBOOKS, tabletPlace(state.copy(showNotebooksDrawer = true), "note", 0, Layers(Layer.PDF), null)!!.screen)
    }
}
