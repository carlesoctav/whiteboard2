@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.whiteboard2.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.canvas.CanvasToolbar
import com.whiteboard2.ui.common.MessageBar
import com.whiteboard2.ui.notebook.NotebookLibrary
import com.whiteboard2.ui.theme.WhiteboardTheme
import kotlin.test.Test
import kotlin.test.assertEquals

class RedesignInteractionTest {
    private val events = mutableListOf<String>()

    private fun ComposeUiTest.show(content: @Composable () -> Unit) = setContent {
        WhiteboardTheme { Box(Modifier.size(1000.dp, 700.dp)) { content() } }
    }

    @Composable
    private fun Toolbar() = CanvasToolbar(
        title = "Notes",
        isVisible = true,
        activeTool = WbTool.PEN,
        activeSwatchIndex = 0,
        activeSizeIndex = 1,
        paperTemplate = WbPaperTemplate.RULED,
        activePageIndex = 0,
        pageCount = 2,
        canUndo = false,
        canRedo = false,
        isDark = true,
        isExporting = false,
        syncState = SyncConnectionState.Disconnected(),
        onOpenNotebooks = {},
        onSelectTool = {},
        onSelectSwatch = { events += "swatch $it" },
        onSelectSize = { events += "size $it" },
        onUndo = {},
        onRedo = {},
        onCyclePaper = {},
        onPrevPage = {},
        onNextPage = {},
        onAddPage = {},
        onRequestDeletePage = { events += "delete page" },
        onOpenMirror = {},
        onOpenInternetSync = {},
        onToggleTheme = {},
    )

    @Composable
    private fun Library(notebooks: List<Notebook>) = NotebookLibrary(
        notebooks = notebooks,
        activeNotebookId = "a",
        activeNoteId = "a1",
        activeProblemId = null,
        syncState = SyncConnectionState.Disconnected(),
        onSelectNote = { nb, note -> events += "open $nb/$note" },
        onSelectProblem = { _, _ -> },
        onCreateNotebook = { _, _, _ -> },
        onSetNotebookPath = { _, _ -> },
        onDeleteNotebook = { events += "delete $it" },
        onCreateNote = { _, _, _ -> },
        onDeleteNote = { _, _ -> },
        onDismiss = {},
        onAddSource = { events += "add pdf to $it" },
        onOpenSource = { nb, sha -> events += "open pdf $nb/$sha" },
        onRemoveSource = { nb, sha -> events += "remove pdf $nb/$sha" },
    )

    private fun notebook(id: String, name: String) =
        Notebook(id, name, notes = listOf(NoteMeta("${id}1", id, "$name note")))

    @Test
    fun pickingAColorReportsItAndClosesThePopup() = runComposeUiTest {
        show { Toolbar() }
        onNodeWithContentDescription("Violet").assertDoesNotExist()
        onNodeWithContentDescription("Ink: Ink, size M").performClick()
        onNodeWithContentDescription("Violet").assertIsDisplayed()

        onNodeWithContentDescription("Size L").performClick()
        onNodeWithContentDescription("Violet").assertIsDisplayed()

        onNodeWithContentDescription("Violet").performClick()
        onNodeWithContentDescription("Violet").assertDoesNotExist()
        assertEquals(listOf("size 2", "swatch 5"), events)
    }

    @Test
    fun overflowMenuReachesDeletePage() = runComposeUiTest {
        show { Toolbar() }
        onNodeWithContentDescription("More").performClick()
        onNodeWithText("Delete page").performClick()
        onNodeWithText("Delete page").assertDoesNotExist()
        assertEquals(listOf("delete page"), events)
    }

    @Test
    fun browsingAnotherNotebookOnlyOpensItWhenANoteIsTapped() = runComposeUiTest {
        show { Library(listOf(notebook("a", "Algebra"), notebook("b", "Biology"))) }
        onNodeWithText("Biology").performClick()
        assertEquals(emptyList(), events)
        onNodeWithText("Biology note").performClick()
        assertEquals(listOf("open b/b1"), events)
    }

    @Test
    fun theOnlyNotebookCanBeDeletedButOnlyAfterConfirming() = runComposeUiTest {
        show { Library(listOf(notebook("a", "Algebra"))) }
        fun askToDelete() {
            onNodeWithContentDescription("Options for Algebra").performClick()
            onNodeWithText("Delete notebook").performClick()
        }
        askToDelete()
        onNodeWithText("Cancel").performClick()
        assertEquals(emptyList(), events)

        askToDelete()
        onNodeWithText("Delete notebook").performClick()
        assertEquals(listOf("delete a"), events)
    }

    @Test
    fun pdfsCanBeAddedOpenedAndRemovedFromTheLibrary() = runComposeUiTest {
        val withPdf = notebook("a", "Algebra").copy(sources = listOf(Source("sha", "Book.pdf", pageCount = 9)))
        show { Library(listOf(withPdf)) }
        onNodeWithText("Add source").performClick()
        onNodeWithText("Book").performClick()
        onNodeWithContentDescription("Options for Book.pdf").performClick()
        onNodeWithText("Remove source").performClick()
        assertEquals(listOf("add pdf to a", "open pdf a/sha"), events)
        onNodeWithText("Remove source").performClick()
        assertEquals("remove pdf a/sha", events.last())
    }

    @Test
    fun aMessageCanOfferAnAction() = runComposeUiTest {
        show { MessageBar("Page deleted", actionLabel = "Undo", onAction = { events += "undo" }) }
        onNodeWithText("Undo").performClick()
        assertEquals(listOf("undo"), events)
    }

    @Test
    fun messageKeepsItsTextWhileFadingOut() = runComposeUiTest {
        var message by mutableStateOf<String?>("Page 2 of 5")
        show { MessageBar(message) }
        onNodeWithText("Page 2 of 5").assertExists()
        mainClock.autoAdvance = false
        message = null
        mainClock.advanceTimeBy(60)
        onNodeWithText("Page 2 of 5").assertExists()
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithText("Page 2 of 5").assertDoesNotExist()
    }
}
