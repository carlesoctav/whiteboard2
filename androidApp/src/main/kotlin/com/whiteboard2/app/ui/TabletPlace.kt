package com.whiteboard2.app.ui

import com.whiteboard2.app.AndroidWhiteboardUiState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.TabletScreen
import com.whiteboard2.ui.items.Layer
import com.whiteboard2.ui.items.Layers

/** The page of a PDF that is on the screen, from 0. */
data class ShownPdfPage(val sha256: String, val page: Int)

/**
 * Where the user is, for the desktop that follows. Null while the canvas still shows [canvasDocId] and not yet what
 * was opened: [pageIndex] is about the canvas.
 */
fun tabletPlace(state: AndroidWhiteboardUiState, canvasDocId: String?, pageIndex: Int, layers: Layers, pdfPage: ShownPdfPage?): SyncMessage.Place? {
    if (canvasDocId == null || canvasDocId != (state.activeProblemId ?: state.activeNoteId)) return null
    val screen = when {
        state.showNotebooksDrawer -> TabletScreen.NOTEBOOKS
        layers.top == Layer.PDF -> TabletScreen.PDF
        layers.top == Layer.ITEMS -> TabletScreen.ITEMS
        else -> TabletScreen.PAGE
    }
    val pdf = state.activeNotebook?.activeSource?.sha256.takeIf { screen == TabletScreen.PDF }
    return SyncMessage.Place(
        notebookId = state.activeNotebookId,
        noteId = state.activeNoteId,
        problemId = state.activeProblemId,
        pageIndex = pageIndex,
        screen = screen,
        itemId = layers.itemId.takeIf { screen == TabletScreen.ITEMS },
        sourceSha256 = pdf,
        sourcePage = pdfPage?.takeIf { it.sha256 == pdf }?.page,
    )
}
