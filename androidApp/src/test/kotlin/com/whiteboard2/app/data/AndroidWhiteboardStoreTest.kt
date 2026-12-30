package com.whiteboard2.app.data

import com.whiteboard2.db.WbOpApplier
import com.whiteboard2.db.WbReader
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Verdict
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.firstPageId
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.sync.wire.decodeWbOp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AndroidWhiteboardStoreTest {
    @get:Rule
    val folder = TemporaryFolder()
    private lateinit var db: JdbcDatabase
    private lateinit var store: AndroidWhiteboardStore

    @Before
    fun open() {
        db = JdbcDatabase(folder.newFile("whiteboard.db")).apply { prepare() }
        store = AndroidWhiteboardStore(db)
        store.recordOutboxOps = true
        store.createNotebook("Analysis", id = "nb", initialNoteId = "note")
    }

    private fun problem(id: String) =
        Item(id, ItemType.PROBLEM, "Title $id", "Show it.", "<p>Show it.</p>", solution = "Clear.", solutionHtml = "<p>Clear.</p>", notebookId = "nb")

    private fun place(id: String, note: String = "note") = change(WbOpPayload.PutNoteItem(note, id, "i", updatedAt = 1))

    private fun addProblem(id: String) {
        store.applyHub(change(WbOpPayload.PutItem(problem(id))))
        store.applyHub(place(id))
    }

    private fun change(op: WbOpPayload, seq: Long = 1) = SourceOpEnvelope(seq, "hub$seq", SourceOpType.CHANGE, "nb", createdAt = 1, change = op)

    private fun pages(docId: String) = store.document(docId)!!.pages

    @Test
    fun theOutboxAloneGivesTheSameNotesElsewhere() {
        store.clearOutbox()
        store.createNotebook("Algebra", id = "nb2", initialNoteId = "n2")
        store.createNote("nb2", "Groups", NoteType.NOTE, "n3")
        store.renameNote("n3", "Rings")
        store.addPage("n3", "p2", WbPaperTemplate.GRID, select = true)
        store.addPage("n3", "p3", WbPaperTemplate.GRID, select = true)
        store.addStrokes("p2", listOf(line("a"), line("b"), line("c")))
        store.replaceStrokes("p2", listOf("a"), listOf(line("d")))
        store.addImage("p3", WbImage("i", 1f, 2f, 3f, 4f, "AQID"))
        store.moveImageToPage("p3", "p2", WbImage("i", 5f, 6f, 3f, 4f, "AQID"))
        store.setBackground("n3", WbPaperTemplate.BLANK)
        store.deletePage("p3")
        store.addNotebookSource("nb2", "ab".repeat(32), "book.pdf", pageCount = 9)
        store.recordSourcePageOpened("nb2", "ab".repeat(32), 4)
        store.setPageHeight("n3", 1300f)

        val other = JdbcDatabase(folder.newFile("other.db")).apply { prepare() }
        val applier = WbOpApplier(other)
        store.peekOutbox(1000).forEach { applier.apply(decodeWbOp(it.payloadJson)) }
        val reader = WbReader(other)
        assertEquals(store.document("n3"), reader.document("n3"))
        assertEquals(store.deletedPages("n3"), reader.deletedPages("n3"))
        assertEquals(store.loadManifest().notebooks.last(), reader.manifest().notebooks.last())
        assertEquals("n3", reader.manifest().activeNoteId)
        assertEquals(listOf("b", "c", "d"), pages("n3")[1].strokes.map { it.id })
    }

    @Test
    fun creatingWhatExistsKeepsItsPagesAndInk() {
        store.addPage("note", "p2", WbPaperTemplate.RULED, select = true)
        store.addStrokes("p2", listOf(line("a")))
        store.createNotebook("Again", id = "nb", initialNoteId = "other")
        store.createNote("nb", "Again", id = "note")
        store.addPage("note", "p2", WbPaperTemplate.RULED, select = true)
        assertEquals("Analysis", store.loadManifest().notebooks.first { it.id == "nb" }.name)
        assertEquals(listOf(0, 1), pages("note").map { it.strokes.size })
    }

    @Test
    fun aDeletedPageComesBackInItsPlaceAndTheLastOneStays() {
        for (docId in listOf("note", "p")) {
            addProblem("p")
            val first = firstPageId(docId)
            assertFalse(store.deletePage(first))
            store.addPage(docId, "$docId-2", WbPaperTemplate.RULED, select = true)
            store.addPage(docId, "$docId-3", WbPaperTemplate.RULED, select = true)
            store.addStrokes("$docId-2", listOf(line("ink-$docId")))
            val before = pages(docId)
            assertTrue(store.deletePage("$docId-2"))
            assertEquals(listOf(first, "$docId-3"), pages(docId).map { it.id })
            assertEquals(1, store.deletedPages(docId).single().strokeCount)

            // A stroke that was still on its way isn't lost either.
            store.addStrokes("$docId-2", listOf(line("late-$docId")))
            val restored = store.restorePage("$docId-2")!!
            assertEquals(docId to 1, restored.docId to restored.index)
            assertEquals(listOf("ink-$docId", "late-$docId"), restored.page.strokes.map { it.id })
            assertEquals(before.map { it.id }, pages(docId).map { it.id })
            assertEquals(1, store.document(docId)!!.activePage)
            assertNull(store.restorePage("$docId-2"))
        }
    }

    @Test
    fun clearingAPageKeepsItsPictures() {
        val page = firstPageId("note")
        store.addStrokes(page, listOf(line("a")))
        store.addImage(page, WbImage("i", 1f, 2f, 3f, 4f, "AQID"))
        store.clearInk(page)
        assertEquals(0 to 1, pages("note").single().let { it.strokes.size to it.images.size })
    }

    @Test
    fun inkForAPageThatIsNotThereFailsAndLeavesNoOp() {
        store.clearOutbox()
        assertThrows(MissingPageException::class.java) { store.addStrokes("nowhere", listOf(line("a"))) }
        assertEquals(0, store.countOutbox())
    }

    @Test
    fun writingOnAProblemMarksItAndNotItsNote() {
        addProblem("p")
        store.addStrokes(firstPageId("p"), listOf(line("a")))
        assertTrue(store.loadManifest().notebooks.first { it.id == "nb" }.problems.single().workedAt > 0)
        assertEquals(0, pages("note").single().strokes.size)
        assertEquals(1, pages("p").single().strokes.size)
    }

    @Test
    fun aProblemInTwoNotesHasOneSetOfPages() {
        addProblem("p")
        store.createNote("nb", "Quiz", NoteType.QUIZ, "quiz")
        store.applyHub(place("p", "quiz"))
        store.addStrokes(firstPageId("p"), listOf(line("a")))
        store.setPageHeight("note", 2000f)
        assertEquals(2000f, store.document("p")!!.canvasHeight, 0f)
        store.setPageHeight("p", 1500f)
        assertEquals(1500f to 2000f, store.document("p")!!.canvasHeight to store.document("note")!!.canvasHeight)

        store.deleteNote("note")
        assertEquals(listOf("p"), store.items("quiz").map { it.id })
        assertEquals(1500f, store.document("p")!!.canvasHeight, 0f)
        assertEquals(1, pages("p").single().strokes.size)
    }

    @Test
    fun anOpenProblemShowsWithoutTheRestOfItsNote() {
        addProblem("p")
        addProblem("q")
        assertEquals(listOf("p", "q"), store.items("note").map { it.id }.sorted())
        assertEquals(listOf("q"), store.items("note", "q").map { it.id })
    }

    @Test
    fun hubOpsAreSentOnAndTwiceChangesNothing() {
        store.addPage("note", "p2", WbPaperTemplate.RULED, select = true)
        store.clearOutbox()
        val ops = listOf(
            SourceOpEnvelope(1, "o1", SourceOpType.CREATE_NOTEBOOK, "hub", name = "Topology", createdAt = 5),
            SourceOpEnvelope(2, "o2", SourceOpType.ATTACH_SOURCE, "hub", sha256 = "cd".repeat(32), filename = "b.pdf", pageCount = 3, createdAt = 6),
            change(WbOpPayload.UpsertNote("note", "nb", "Better name", activePage = 0, updatedAt = 7), 3),
            change(WbOpPayload.PutItem(problem("p")), 4),
            place("p"),
            change(WbOpPayload.AddMark(Mark("m", "p", Verdict.CORRECT, "Good.", createdAt = 8)), 5),
            change(WbOpPayload.UnlockSolution("p", 9), 6),
        )
        ops.forEach(store::applyHub)
        val once = store.loadManifest()
        val item = store.items("note")
        assertEquals("Better name", once.notebooks.first { it.id == "nb" }.notes.single().name)
        assertEquals("the reader stays on the same page", 1, store.document("note")!!.activePage)
        ops.forEach(store::applyHub)
        assertEquals(once, store.loadManifest())
        assertEquals(item, store.items("note"))

        val other = JdbcDatabase(folder.newFile("other.db")).apply { prepare() }
        val applier = WbOpApplier(other)
        applier.apply(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1))
        store.peekOutbox(1000).forEach { applier.apply(decodeWbOp(it.payloadJson)) }
        assertEquals(item, WbReader(other).itemsOf("note"))
        assertEquals(once.notebooks.first { it.id == "hub" }, WbReader(other).manifest().notebooks.first { it.id == "hub" })
    }

    @Test
    fun aBadHubOpChangesNothing() {
        val before = store.loadManifest()
        store.clearOutbox()
        val bad = listOf(
            place("p", "gone"),
            change(WbOpPayload.DeleteNote("note", 1)),
            SourceOpEnvelope(1, "o", SourceOpType.CHANGE, "nb", createdAt = 1),
        )
        for (op in bad) assertThrows(BadHubOpException::class.java) { store.applyHub(op) }
        assertEquals(before, store.loadManifest())
        assertEquals(0, store.countOutbox())
    }

    @Test
    fun theBaselineHasEverythingButTheOutbox() {
        addProblem("p")
        store.applyHub(change(WbOpPayload.AddMark(Mark("m", "p", Verdict.WRONG, "Line 2.", createdAt = 8))))
        store.applyHub(change(WbOpPayload.UnlockSolution("p", 9)))
        for (docId in listOf("note", "p")) {
            store.addPage(docId, "$docId-2", WbPaperTemplate.RULED, select = true)
            store.addPage(docId, "$docId-3", WbPaperTemplate.RULED, select = true)
            store.addStrokes("$docId-2", listOf(line("deleted-$docId")))
            store.addImage("$docId-2", WbImage("i", 1f, 2f, 3f, 4f, "AQID"))
            store.addStrokes("$docId-3", listOf(line("live-$docId")))
            store.deletePage("$docId-2")
        }
        val file = store.exportCleanSnapshotFile(File(folder.root, "out/baseline.db"))
        assertFalse(File("${file.path}-wal").let { it.exists() && it.length() > 0 })
        val copy = JdbcDatabase(file)
        val reader = WbReader(copy)
        assertEquals(store.loadManifest(), reader.manifest())
        assertEquals(store.items("note"), reader.itemsOf("note"))
        assertEquals(9L, reader.itemsOf("note").single().solutionUnlockedAt)
        for (docId in listOf("note", "p")) {
            assertEquals(store.document(docId), reader.document(docId))
            assertEquals(1 to 1, reader.deletedPages(docId).single().let { it.strokeCount to it.imageCount })
        }
        assertEquals(0, copy.query("SELECT 1 FROM sqlite_master WHERE name = 'sync_outbox'") { 1 }.size)
        assertTrue(store.countOutbox() > 0)

        // Starting outbox recording alongside export clears prior outbox atomically and records new ops.
        store.recordOutboxOps = false
        val atomicFile = store.exportCleanSnapshotFile(File(folder.root, "out/atomic.db"), startRecordingOutbox = true)
        assertTrue(store.recordOutboxOps)
        assertEquals(0, store.countOutbox())
        store.addStrokes(firstPageId("note"), listOf(line("after-snapshot")))
        assertEquals(1, store.peekOutbox().count { it.opType == "add_strokes" })
        assertTrue(WbReader(JdbcDatabase(atomicFile)).document("note")!!.pages.first().strokes.none { it.id == "after-snapshot" })
    }

    @Test
    fun oneNoteIsAlwaysOpen() {
        assertEquals("note", store.loadManifest().activeNoteId)
        val afterDelete = store.deleteNote("note")
        val left = afterDelete.notebooks.first { it.id == "nb" }.notes.single()
        assertTrue(afterDelete.notebooks.any { nb -> nb.notes.any { it.id == afterDelete.activeNoteId } })
        assertTrue(left.id != "note")
        var manifest = afterDelete
        for (notebook in afterDelete.notebooks) manifest = store.deleteNotebook(notebook.id)
        assertEquals(manifest.notebooks.single().notes.single().id, manifest.activeNoteId)
    }

    @Test
    fun createNotePreservesNoteType() {
        store.createNote("nb", "Midterm", NoteType.QUIZ, "q1")
        store.createNote("nb", "Week 1", NoteType.REVIEW, "r1")
        store.createNote("nb", "Shell", NoteType.MISSING_SEMESTER, "m1")
        val notes = store.loadManifest().notebooks.first { it.id == "nb" }.notes.associate { it.id to it.type }
        assertEquals(NoteType.QUIZ, notes["q1"])
        assertEquals(NoteType.REVIEW, notes["r1"])
        assertEquals(NoteType.MISSING_SEMESTER, notes["m1"])
    }

    @Test
    fun hubForeignKeyErrorsRollBackWithoutBlockingLaterOps() {
        store.createNote("nb", "Temp", NoteType.NOTE, "temp-note")
        store.deleteNote("temp-note")
        store.createNotebook("Gone", id = "gone-nb", initialNoteId = "gone-note")
        store.deleteNotebook("gone-nb")
        store.clearOutbox()
        val before = store.loadManifest()

        val badOps = listOf(
            // A place in a concurrently deleted note
            place("p-orphan", "temp-note"),
            // AddMark for a non-existent/deleted problem
            change(WbOpPayload.AddMark(Mark("m-orphan", "no-such-problem", Verdict.CORRECT, "ok", createdAt = 2)), 2),
            // UpsertNote for a concurrently deleted notebook
            change(WbOpPayload.UpsertNote("n-orphan", "gone-nb", "Orphan", updatedAt = 3), 3),
            // ATTACH_SOURCE for a concurrently deleted notebook
            SourceOpEnvelope(4, "hub4", SourceOpType.ATTACH_SOURCE, "gone-nb", sha256 = "ef".repeat(32), filename = "x.pdf", pageCount = 2, createdAt = 4),
        )
        for (op in badOps) {
            assertThrows(BadHubOpException::class.java) { store.applyHub(op) }
        }
        assertEquals(before, store.loadManifest())
        assertEquals(0, store.countOutbox())

        // Subsequent valid hub op still applies cleanly.
        addProblem("p-good")
        assertEquals(listOf("p-good"), store.items("note").map { it.id })
        assertEquals(1, store.peekOutbox().count { it.opType == "put_item" })
    }
}
