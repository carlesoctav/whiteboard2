@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.whiteboard2.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.Source
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.notebook.ChapterCard
import com.whiteboard2.ui.notebook.LibraryChapter
import com.whiteboard2.ui.notebook.NotebookLibrary
import com.whiteboard2.ui.notebook.chapterCards
import com.whiteboard2.ui.theme.WhiteboardTheme
import kotlin.test.Test
import kotlin.test.assertEquals

class ChapterCardsTest {
    private val chapters = listOf(LibraryChapter("c/1", "Measures"), LibraryChapter("c/2", "Brownian motion"))
    private fun section(id: String, tag: String = "", ref: String = "") = SectionMeta(id, "a", "Note $id", tag = tag, courseRef = ref)

    @Test
    fun chaptersAreInCourseOrderWithTheirQuizAfterThem() {
        val notebook = Notebook(
            "a", "SDE",
            sections = listOf(
                section("plain"), section("old", NoteTag.CHAPTER, "c/9"),
                section("quiz1", NoteTag.QUIZ, "c/1"), section("one", NoteTag.CHAPTER, "c/1"),
            ),
        )
        val shown = chapterCards(notebook, chapters).map {
            when (it) {
                is ChapterCard.Note -> it.section.id
                is ChapterCard.Unopened -> "unopened ${it.chapter.ref}"
            }
        }
        assertEquals(listOf("one", "quiz1", "unopened c/2", "old"), shown)
    }

    @Test
    fun anUnopenedChapterCanBeOpenedAndIsNotASource() = runComposeUiTest {
        val events = mutableListOf<String>()
        val notebook = Notebook(
            "a", "SDE",
            sections = listOf(section("plain")),
            sources = listOf(Source("sha", "measures.json", KIND_COURSE_CHAPTER, externalSourceId = "c/1")),
        )
        setContent {
            WhiteboardTheme {
                NotebookLibrary(
                    notebooks = listOf(notebook),
                    activeNotebookId = "a",
                    activeSectionId = "plain",
                    syncState = SyncConnectionState.Disconnected(),
                    onSelectSection = { _, _ -> },
                    onCreateNotebook = { _, _, _ -> },
                    onSetNotebookPath = { _, _ -> },
                    onDeleteNotebook = {},
                    onCreateSection = { _, _ -> },
                    onDeleteSection = { _, _ -> },
                    onDismiss = {},
                    chapters = mapOf("a" to chapters.take(1)),
                    onOpenChapter = { nb, ref -> events += "$nb $ref" },
                )
            }
        }
        onAllNodesWithText("measures.json").assertCountEquals(0)
        onNodeWithText("Chapter").assertExists()
        onNodeWithText("Measures").performClick()
        assertEquals(listOf("a c/1"), events)
    }
}
