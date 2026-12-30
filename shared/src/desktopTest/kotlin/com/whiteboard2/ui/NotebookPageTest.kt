@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.whiteboard2.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.whiteboard2.db.DeletedPage
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.Source
import com.whiteboard2.model.Verdict
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.notebook.DeletedPagesDialog
import com.whiteboard2.ui.notebook.NotebookLibrary
import com.whiteboard2.ui.theme.WhiteboardTheme
import kotlin.test.Test
import kotlin.test.assertEquals

class NotebookPageTest {
    private val events = mutableListOf<String>()

    private fun problem(id: String, title: String, reference: String = "", pages: Int = 0, verdict: Verdict? = null) =
        ItemMeta(id, "n", ItemType.PROBLEM, title, reference, writtenPages = pages, verdict = verdict)

    private fun notebook(notes: List<NoteMeta>) =
        Notebook("a", "Analysis", notes = notes, sources = listOf(Source("sha", "Abbott.pdf", pageCount = 300)))

    private fun note(id: String, name: String, type: NoteType = NoteType.NOTE, items: List<ItemMeta> = emptyList()) =
        NoteMeta(id, "a", name, type, items = items)

    private fun ComposeUiTest.show(
        notebook: Notebook,
        openProblem: String? = null,
        readOnly: Boolean = false,
        width: Dp = 1000.dp,
    ) = setContent {
        WhiteboardTheme { Box(Modifier.size(width, 700.dp)) { Library(notebook, openProblem, readOnly) } }
    }

    @Composable
    private fun Library(notebook: Notebook, openProblem: String?, readOnly: Boolean) = NotebookLibrary(
        notebooks = listOf(notebook),
        activeNotebookId = "a",
        activeNoteId = "n",
        activeProblemId = openProblem,
        syncState = SyncConnectionState.Disconnected(),
        onSelectNote = { _, note -> events += "note $note" },
        onSelectProblem = { nb, problem -> events += "problem $nb/${problem.id}" },
        onCreateNotebook = { _, _, _ -> },
        onSetNotebookPath = { _, _ -> },
        onDeleteNotebook = {},
        onCreateNote = { nb, name, type -> events += "create $nb/$name/$type" },
        onDeleteNote = { _, _ -> },
        onDismiss = {},
        onShowDeletedPages = { doc, title -> events += "deleted pages of $doc: $title" },
        onOpenSource = { _, sha -> events += "source $sha" },
        readOnly = readOnly,
    )

    @Test
    fun problemsAreListedByNoteWithTheirReferenceAndStatus() = runComposeUiTest {
        show(
            notebook(
                listOf(
                    note(
                        "n", "Limits",
                        items = listOf(
                            problem("p1", "A bounded set", "Abbott, Exercise 1.3.4"),
                            problem("p2", "A sequence", pages = 2),
                            ItemMeta("e", "n", ItemType.EXPLANATION, "About suprema"),
                        ),
                    ),
                    note(
                        "q", "First quiz", NoteType.QUIZ,
                        listOf(problem("p3", "Density", pages = 1, verdict = Verdict.WRONG), problem("p4", "Cuts", verdict = Verdict.CORRECT)),
                    ),
                ),
            ),
            openProblem = "p2",
        )
        onNodeWithText("Quiz").assertExists()
        onNodeWithText("1 of 4 solved").assertExists()
        onNode(hasText("A bounded set") and hasText("Abbott, Exercise 1.3.4") and hasText("Not started")).performClick()
        onNode(hasText("A sequence") and hasText("Open now · Started")).assertIsSelected()
        val page = onNode(hasScrollToNodeAction() and hasAnyDescendant(hasText("Problems")), useUnmergedTree = true)
        page.performScrollToNode(hasText("Density"))
        onNode(hasText("Density") and hasText("Try again")).assertIsDisplayed()
        page.performScrollToNode(hasText("Cuts"))
        onNode(hasText("Cuts") and hasText("Solved")).performClick()
        onAllNodesWithText("About suprema").assertCountEquals(0)
        assertEquals(listOf("problem a/p1", "problem a/p4"), events)
    }

    @Test
    fun aNotebookWithoutProblemsSaysHowToGetThem() = runComposeUiTest {
        show(notebook(listOf(note("n", "Limits"))))
        onNodeWithText("No problems yet. Ask your AI to add some.").assertIsDisplayed()
    }

    @Test
    fun theSourcesAreOneTapAwayBehindAHundredProblems() = runComposeUiTest {
        show(notebook(listOf(note("n", "Limits", items = List(100) { problem("p$it", "Problem $it") }))))
        onNodeWithText("Abbott").assertDoesNotExist()
        onNodeWithText("Go to sources").performClick()
        onNodeWithText("Abbott").assertIsDisplayed().performClick()
        assertEquals(listOf("source sha"), events)
    }

    @Test
    fun aNewNoteIsAnOrdinaryNoteUnlessAskedOtherwise() = runComposeUiTest {
        show(notebook(listOf(note("n", "Limits"))))
        fun create(name: String, type: String?) {
            onNodeWithText("New note").performClick()
            onNode(hasSetTextAction()).performTextInput(name)
            if (type != null) onNodeWithText(type).performClick()
            onNodeWithText("Create").performClick()
        }
        create("Series", null)
        create("Forgotten", "Missing Semester")
        assertEquals(listOf("create a/Series/NOTE", "create a/Forgotten/MISSING_SEMESTER"), events)
    }

    @Test
    fun notesAndProblemsLeadToTheirDeletedPages() = runComposeUiTest {
        show(notebook(listOf(note("n", "Limits", items = listOf(problem("p1", "A bounded set"))))))
        for (name in listOf("Limits", "A bounded set")) {
            onNodeWithContentDescription("Options for $name").performClick()
            onNodeWithText("Deleted pages").performClick()
        }
        assertEquals(listOf("deleted pages of n: Limits", "deleted pages of p1: A bounded set"), events)
    }

    @Test
    fun aReadOnlyLibraryOnlyOpensThings() = runComposeUiTest {
        show(notebook(listOf(note("n", "Limits", items = listOf(problem("p1", "A bounded set"))))), readOnly = true, width = 400.dp)
        onNodeWithText("Analysis").performClick()
        onNodeWithText("New note").assertDoesNotExist()
        for (name in listOf("Analysis", "Limits", "A bounded set")) {
            onNodeWithContentDescription("Options for $name").assertDoesNotExist()
        }
        onNodeWithText("A bounded set").performClick()
        assertEquals(listOf("problem a/p1"), events)
    }

    @Test
    fun aDeletedPageCanBeRestored() = runComposeUiTest {
        setContent {
            WhiteboardTheme {
                DeletedPagesDialog(
                    title = "Limits",
                    pages = listOf(DeletedPage("x", 2, 0L, strokeCount = 12, imageCount = 1), DeletedPage("y", 0, 0L, 0, 0)),
                    onRestore = { events += it },
                    onDismiss = {},
                )
            }
        }
        onNodeWithText("12 strokes and 1 picture", substring = true).assertExists()
        onNodeWithContentDescription("Restore Page 3").performClick()
        assertEquals(listOf("x"), events)
    }
}
