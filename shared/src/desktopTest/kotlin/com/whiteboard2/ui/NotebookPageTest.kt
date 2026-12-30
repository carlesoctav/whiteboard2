@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.whiteboard2.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.whiteboard2.db.DeletedPage
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.Source
import com.whiteboard2.model.Verdict
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.notebook.DeletedPagesDialog
import com.whiteboard2.ui.notebook.NotebookLibrary
import com.whiteboard2.ui.theme.WhiteboardTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NotebookPageTest {
    private val events = mutableListOf<String>()

    private fun problem(id: String, title: String, reference: String = "", pages: Int = 0, verdict: Verdict? = null) =
        ItemMeta(id, ItemType.PROBLEM, title, reference, writtenPages = pages, verdict = verdict)

    private fun notebook(notes: List<NoteMeta>, loose: List<ItemMeta> = emptyList()) =
        Notebook(
            "a", "Analysis", notes = notes, sources = listOf(Source("sha", "Abbott.pdf", pageCount = 300)),
            items = notes.flatMap { it.items }.distinctBy { it.id } + loose,
        )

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

    private val ComposeUiTest.page
        get() = onAllNodes(hasScrollToNodeAction(), useUnmergedTree = true).onLast()

    private fun ComposeUiTest.toggleProblems() {
        page.performScrollToNode(hasText("Problems"))
        onNodeWithText("Problems").performClick()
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
    fun problemsAreListedWithTheirReferenceNoteAndStatus() = runComposeUiTest {
        show(
            notebook(
                listOf(
                    note(
                        "n", "Limits",
                        items = listOf(
                            problem("p1", "A bounded set", "Abbott, Exercise 1.3.4"),
                            problem("p2", "A sequence", pages = 2),
                            ItemMeta("e", ItemType.EXPLANATION, "About suprema"),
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
        toggleProblems()
        onNodeWithText("1 of 4 solved", substring = true).assertExists()
        onNode(hasText("A bounded set") and hasText("Abbott, Exercise 1.3.4 · Limits") and hasText("Not started")).performClick()
        onNode(hasText("A sequence") and hasText("Open now · Started")).assertIsSelected()
        page.performScrollToNode(hasText("Density"))
        onNode(hasText("Density") and hasText("Try again")).assertIsDisplayed()
        page.performScrollToNode(hasText("Cuts"))
        onNode(hasText("Cuts") and hasText("Solved")).performClick()
        onAllNodesWithText("About suprema").assertCountEquals(0)
        assertEquals(listOf("problem a/p1", "problem a/p4"), events)
    }

    @Test
    fun aProblemOfTwoNotesOrOfNoneIsListedOnce() = runComposeUiTest {
        val shared = problem("p", "Density")
        show(
            notebook(
                listOf(note("n", "Limits", items = listOf(shared)), note("q", "First quiz", NoteType.QUIZ, listOf(shared))),
                loose = listOf(problem("free", "Cuts")),
            ),
        )
        toggleProblems()
        onNodeWithText("0 of 2 solved", substring = true).assertExists()
        onNode(hasText("Density") and hasText("Limits · First quiz")).assertExists()
        onNode(hasText("Cuts") and hasText("Not started")).performClick()
        assertEquals(listOf("problem a/free"), events)
    }

    @Test
    fun aNotebookWithoutProblemsSaysHowToGetThem() = runComposeUiTest {
        show(notebook(listOf(note("n", "Limits"))))
        onNodeWithText("No problems yet. Ask your AI to add some.").assertIsDisplayed()
    }

    @Test
    fun theProblemsAreClosedBelowTheSourcesUntilTapped() = runComposeUiTest {
        show(notebook(listOf(note("n", "Limits", items = List(100) { problem("p$it", "Problem $it") }))))
        val source = onNodeWithText("Abbott").assertIsDisplayed().getBoundsInRoot()
        assertTrue(source.bottom <= onNodeWithText("Problems").getBoundsInRoot().top)
        onNodeWithText("Problem 0").assertDoesNotExist()
        toggleProblems()
        onNodeWithText("Problem 0").assertIsDisplayed()
        toggleProblems()
        onNodeWithText("Problem 0").assertDoesNotExist()
    }

    @Test
    fun problemsAreFoundByTextAndStatus() = runComposeUiTest {
        show(
            notebook(
                listOf(
                    note("n", "Limits", items = listOf(problem("p1", "A bounded set", "Exercise 1.3.4"), problem("p2", "A closed set", pages = 1))),
                    note("q", "First quiz", NoteType.QUIZ, listOf(problem("p3", "Density"))),
                ),
            ),
        )
        toggleProblems()
        fun assertFound(vararg titles: String) {
            for (title in listOf("A bounded set", "A closed set", "Density")) {
                onAllNodesWithText(title).assertCountEquals(if (title in titles) 1 else 0)
            }
        }
        val search = onNode(hasSetTextAction())
        search.performTextInput("SET limits")
        assertFound("A bounded set", "A closed set")
        // The first node is the filter, the others are rows.
        onAllNodesWithText("Started").onFirst().performClick()
        assertFound("A closed set")
        search.performTextReplacement("quiz")
        assertFound()
        onNodeWithText("No problem matches.").assertIsDisplayed()
        onNodeWithText("All").performClick()
        assertFound("Density")
        onNodeWithContentDescription("Clear the search").performClick()
        assertFound("A bounded set", "A closed set", "Density")
    }

    @Test
    fun eachTypeOfNoteHasItsOwnSection() = runComposeUiTest {
        show(notebook(listOf(note("q", "First test", NoteType.QUIZ), note("n", "Limits"), note("r", "Midterm", NoteType.REVIEW))))
        for (title in listOf("Notes", "Quizzes", "Reviews")) onNodeWithText(title).assertIsDisplayed()
        val tops = listOf("Limits", "First test", "Midterm").map { onNodeWithText(it).getBoundsInRoot().top }
        assertEquals(tops.distinct().sorted(), tops)
        onNodeWithText("Missing Semester").assertDoesNotExist()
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
            if (name == "A bounded set") toggleProblems()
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
        toggleProblems()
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

    @Test
    fun capturesVisualScreenshotsWhenRequested() {
        val outDir = System.getenv("WB_SHOTS_DIR")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        outDir.mkdirs()

        val richNotebooks = listOf(
            Notebook(
                id = "a",
                name = "Real Analysis",
                color = "#6E56CF",
                workDir = "~/study/analysis",
                origin = "notebooklm",
                notes = listOf(
                    NoteMeta(
                        id = "n", notebookId = "a", name = "Limits & Continuity", type = NoteType.NOTE, pageCount = 6,
                        items = listOf(
                            problem("p1", "Uniform continuity on compact intervals", "Abbott, Exercise 4.4.3"),
                            problem("p2", "Cauchy sequences and completeness", "Abbott, Exercise 2.6.2", pages = 2),
                            ItemMeta("e", ItemType.EXPLANATION, "Epsilon-delta refresher"),
                        ),
                    ),
                    NoteMeta(
                        id = "q", notebookId = "a", name = "Quiz: Compact Sets", type = NoteType.QUIZ, pageCount = 2,
                        items = listOf(
                            problem("p3", "Heine-Borel covering argument", "Abbott, Theorem 3.3.4", pages = 1, verdict = Verdict.WRONG),
                            problem("p4", "Nested compact sets intersection", "Abbott, Exercise 3.3.2", pages = 1, verdict = Verdict.CORRECT),
                        ),
                    ),
                    NoteMeta(id = "r", notebookId = "a", name = "Midterm Review", type = NoteType.REVIEW, pageCount = 4),
                    NoteMeta(id = "m", notebookId = "a", name = "Quantifier Negation", type = NoteType.MISSING_SEMESTER, pageCount = 1),
                ),
                sources = listOf(
                    Source("sha1", "Abbott-Understanding-Analysis.pdf", pageCount = 312, lastPage = 84),
                    Source("sha2", "Lecture-04-Topology.pdf", pageCount = 28, lastPage = 11, origin = "notebooklm"),
                ),
            ).let { nb -> nb.copy(items = nb.notes.flatMap { it.items } + problem("p5", "The Cantor set", "Abbott, Section 3.1")) },
            Notebook(
                id = "b",
                name = "Linear Algebra",
                color = "#2E90FA",
                notes = listOf(NoteMeta("b1", "b", "Spectral Theorem", NoteType.NOTE, pageCount = 9)),
            ),
        )

        fun snap(
            filename: String,
            width: Int,
            height: Int,
            darkTheme: Boolean,
            afterRender: ComposeUiTest.() -> Unit = {},
            content: @Composable () -> Unit,
        ) = runDesktopComposeUiTest(width = width, height = height) {
            setContent { WhiteboardTheme(darkTheme = darkTheme) { content() } }
            waitForIdle()
            afterRender()
            waitForIdle()
            val image = onRoot().captureToImage().toAwtImage()
            ImageIO.write(image, "png", File(outDir, filename))
        }

        @Composable
        fun RichLibrary(
            notebooks: List<Notebook> = richNotebooks,
            openProblem: String? = "p2",
            showSourceSwitcher: Boolean = true,
        ) = NotebookLibrary(
            notebooks = notebooks,
            activeNotebookId = "a",
            activeNoteId = "n",
            activeProblemId = openProblem,
            syncState = SyncConnectionState.Connected("ws://192.168.1.5:9876", "Galaxy Tab S9"),
            onSelectNote = { _, _ -> },
            onSelectProblem = { _, _ -> },
            onCreateNotebook = { _, _, _ -> },
            onSetNotebookPath = { _, _ -> },
            onDeleteNotebook = {},
            onCreateNote = { _, _, _ -> },
            onDeleteNote = { _, _ -> },
            onDismiss = {},
            onRenameNotebook = { _, _ -> },
            onRenameNote = { _, _, _ -> },
            onShowDeletedPages = { _, _ -> },
            onAddSource = {},
            onOpenSource = { _, _ -> },
            onRemoveSource = { _, _ -> },
            showSourceSwitcher = showSourceSwitcher,
            selectedSource = NotebookSource.ANDROID,
            onPickPath = { _, _ -> },
        )

        snap("tablet-land-dark.png", 1280, 800, darkTheme = true) { RichLibrary() }
        snap("tablet-land-light.png", 1280, 800, darkTheme = false) { RichLibrary() }
        snap("tablet-port-light.png", 800, 1200, darkTheme = false) { RichLibrary() }
        snap("phone-list-light.png", 412, 892, darkTheme = false) { RichLibrary(showSourceSwitcher = false) }
        snap(
            "phone-detail-dark.png",
            412,
            892,
            darkTheme = true,
            afterRender = { onNodeWithText("Real Analysis").performClick() },
        ) { RichLibrary(showSourceSwitcher = false) }
        snap(
            "phone-problems-dark.png",
            412,
            892,
            darkTheme = true,
            afterRender = {
                onNodeWithText("Real Analysis").performClick()
                waitForIdle()
                onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Problems"))
                onNodeWithText("Problems").performClick()
                onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Nested compact sets intersection"))
            },
        ) { RichLibrary(showSourceSwitcher = false) }
        snap(
            "phone-newnote-light.png",
            412,
            892,
            darkTheme = false,
            afterRender = {
                onNodeWithText("Real Analysis").performClick()
                waitForIdle()
                onNode(hasScrollToNodeAction()).performScrollToNode(hasText("New note"))
                onNodeWithText("New note").performClick()
            },
        ) { RichLibrary(showSourceSwitcher = false) }
        snap("tablet-open-quiz-dark.png", 1280, 800, darkTheme = true) {
            NotebookLibrary(
                notebooks = richNotebooks,
                activeNotebookId = "a",
                activeNoteId = "q",
                activeProblemId = null,
                syncState = SyncConnectionState.Connected("ws://192.168.1.5:9876", "Galaxy Tab S9"),
                onSelectNote = { _, _ -> },
                onSelectProblem = { _, _ -> },
                onCreateNotebook = { _, _, _ -> },
                onSetNotebookPath = { _, _ -> },
                onDeleteNotebook = {},
                onCreateNote = { _, _, _ -> },
                onDeleteNote = { _, _ -> },
                onDismiss = {},
                onRenameNotebook = { _, _ -> },
                onRenameNote = { _, _, _ -> },
                onShowDeletedPages = { _, _ -> },
                onAddSource = {},
                onOpenSource = { _, _ -> },
                onRemoveSource = { _, _ -> },
                showSourceSwitcher = true,
                selectedSource = NotebookSource.ANDROID,
                onPickPath = { _, _ -> },
            )
        }

        val manyNotebook = richNotebooks.first().copy(
            notes = listOf(
                NoteMeta(
                    id = "n", notebookId = "a", name = "Limits & Continuity", type = NoteType.QUIZ, pageCount = 3,
                    items = List(15) { i ->
                        problem(
                            "mp$i",
                            "Problem ${i + 1}: Prove convergence of series a_n",
                            "Abbott, Ex 2.${i + 1}",
                            pages = if (i % 3 == 0) 0 else 1,
                            verdict = when (i % 4) {
                                0 -> Verdict.CORRECT
                                1 -> Verdict.WRONG
                                else -> null
                            },
                        )
                    },
                ),
            ),
        )
        snap(
            "many-problems-dark.png",
            1280,
            800,
            darkTheme = true,
            afterRender = {
                page.performScrollToNode(hasText("Problems"))
                onNodeWithText("Problems").performClick()
            },
        ) {
            RichLibrary(notebooks = listOf(manyNotebook), openProblem = "mp2")
        }

        snap(
            "new-note-dark.png",
            900,
            700,
            darkTheme = true,
            afterRender = { onNodeWithText("New note").performClick() },
        ) { RichLibrary() }

        val now = System.currentTimeMillis()
        val deletedPages = listOf(
            DeletedPage("d1", 2, now - 45_000L, strokeCount = 18, imageCount = 1),
            DeletedPage("d2", 5, now - 3 * 3_600_000L, strokeCount = 4, imageCount = 0),
            DeletedPage("d3", 0, now - 2 * 86_400_000L, strokeCount = 0, imageCount = 0),
        )
        snap("deleted-pages-light.png", 800, 600, darkTheme = false) {
            DeletedPagesDialog(
                title = "Limits & Continuity",
                pages = deletedPages,
                onRestore = {},
                onDismiss = {},
            )
        }
        snap("deleted-pages-dark.png", 800, 600, darkTheme = true) {
            DeletedPagesDialog(
                title = "Limits & Continuity",
                pages = deletedPages,
                onRestore = {},
                onDismiss = {},
            )
        }
    }
}
