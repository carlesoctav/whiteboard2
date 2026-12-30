package com.whiteboard2.desktop.cli

import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FindDocumentTest {
    private fun problem(id: String, title: String) = ItemMeta(id = id, type = ItemType.PROBLEM, title = title)

    private val manifest = NotebookManifest(
        notebooks = listOf(notebook("nb1", "Analysis"), notebook("nb2", "Algebra")),
        activeNotebookId = "nb2",
        activeNoteId = "nb2-quick",
    )

    private fun note(id: String, notebookId: String, name: String, items: List<ItemMeta> = emptyList()) =
        NoteMeta(id = id, notebookId = notebookId, name = name, updatedAt = 1L, items = items)

    private fun notebook(id: String, name: String) = Notebook(
        id = id, name = name, color = "#000000",
        notes = listOf(
            note("$id-quick", id, "Quick Notes"),
            note("$id-quiz", id, "$name quiz", listOf(problem("$id-p", "Limits"))),
        ),
        // The second is in no note.
        items = listOf(problem("$id-p", "Limits"), problem("$id-q", "Only $name")),
        updatedAt = 1L,
    )

    private fun find(notebook: String? = null, note: String? = null, problem: String? = null) = findDocument(manifest, notebook, note, problem)

    @Test
    fun `names and ids lead to a note or problem`() {
        assertEquals("nb2-quick", find())
        assertEquals("nb2-quick", find(note = "quick notes"), "the open notebook goes first")
        assertEquals("nb1-quick", find(notebook = "Analysis", note = "Quick Notes"))
        assertEquals("nb1-quick", find(notebook = "nb1"))
        assertEquals("nb1-q", find(problem = "only analysis"))
        assertEquals("nb2-p", find(note = "Algebra quiz", problem = "Limits"))
        assertEquals("nb1-p", find(problem = "nb1-p"))
    }

    @Test
    fun `it says what is missing or not clear`() {
        assertEquals("There are 2 of this problem. Use an id: nb1-p, nb2-p", assertFailsWith<CliException> { find(problem = "Limits") }.message)
        assertEquals("Note not found: nope", assertFailsWith<CliException> { find(note = "nope") }.message)
        assertEquals("Notebook not found: nope", assertFailsWith<CliException> { find(notebook = "nope") }.message)
    }

    @Test
    fun `parsePageSpec accepts single pages, ranges, and all`() {
        assertEquals(listOf(1, 2, 3, 4), parsePageSpec("all", 4))
        assertEquals(listOf(1, 2, 3, 4), parsePageSpec("ALL", 4))
        assertEquals(listOf(2, 4, 5, 6), parsePageSpec("2,4-6", 8))
    }
}
