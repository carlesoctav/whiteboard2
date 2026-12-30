package com.whiteboard2.db

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.ProblemStatus
import com.whiteboard2.model.Verdict
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.model.firstPageId
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.sync.wire.decodeWbOp
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NotesDatabaseTest {
    private val connection: Connection = open("jdbc:sqlite::memory:")
    private val db = JdbcSqlDb(connection)
    private val apply = WbOpApplier(db)
    private val read = WbReader(db)

    @AfterTest
    fun close() = connection.close()

    private fun open(url: String): Connection = DriverManager.getConnection(url).also {
        it.createStatement().use { s -> s.execute("PRAGMA foreign_keys=ON") }
    }

    private fun stroke(id: String) = WbStroke(id, "#1a1a2e", 3f, WbTool.LINE, listOf(WbPoint(0f, 0f), WbPoint(1f, 1f)))

    private fun newDatabase() {
        assertNull(WhiteboardSchema.ensureUpToDate(db))
        apply.apply(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1))
        apply.apply(WbOpPayload.UpsertNote("note", "nb", "Chapter 1", updatedAt = 1))
    }

    private fun addPages(vararg ids: String) = ids.forEachIndexed { i, id ->
        apply.apply(WbOpPayload.UpsertPage(id, i + 1, noteId = "note"))
        apply.apply(WbOpPayload.AddStrokes(id, listOf(stroke("ink-$id"))))
    }

    private fun pagesOf(doc: String) = read.document(doc)!!.pages.map { it.id }

    private fun problem(id: String) = Item(
        id = id, type = ItemType.PROBLEM, title = "Title $id", body = "Show $ 1 < 2 $.", bodyHtml = "<p>body</p>",
        solution = "Clear.", solutionHtml = "<p>solution</p>", createdAt = 5, updatedAt = 5, notebookId = "nb",
    )

    private fun put(item: Item, rank: String, note: String = "note", at: Long = 5) {
        apply.apply(WbOpPayload.PutItem(item))
        apply.apply(WbOpPayload.PutNoteItem(note, item.id, rank, at))
    }

    private fun itemsOf(note: String) = read.itemsOf(note).map { it.id }

    @Test
    fun aNewNoteHasOnePageAndSavingItAgainKeepsItsInk() {
        newDatabase()
        assertEquals(listOf(firstPageId("note")), pagesOf("note"))
        addPages("a", "b")
        repeat(2) { apply.apply(WbOpPayload.UpsertNote("note", "nb", "Renamed", NoteType.QUIZ, updatedAt = 2)) }
        apply.apply(WbOpPayload.UpsertNotebook("nb", "Analysis I", updatedAt = 2))
        assertEquals(listOf(firstPageId("note"), "a", "b"), pagesOf("note"))
        assertEquals("ink-a", read.document("note")!!.pages[1].strokes.single().id)
        val note = read.manifest().notebooks.single().notes.single()
        assertEquals("Renamed" to NoteType.QUIZ, note.name to note.type)
        assertEquals(3, note.pageCount)
    }

    @Test
    fun aDeletedPageComesBackInItsPlaceWithItsInk() {
        newDatabase()
        addPages("a", "b", "c")
        val all = pagesOf("note")
        repeat(2) { apply.apply(WbOpPayload.DeletePage("b", deletedAt = 9)) }
        assertEquals(all - "b", pagesOf("note"))
        assertEquals(1, read.deletedPages("note").single().strokeCount)
        apply.apply(WbOpPayload.UpsertPage("d", 3, noteId = "note"))
        repeat(2) { apply.apply(WbOpPayload.RestorePage("b")) }
        assertEquals(all + "d", pagesOf("note"))
        assertEquals("ink-b", read.document("note")!!.pages[2].strokes.single().id)
        assertTrue(read.deletedPages("note").isEmpty())

        // Its place is gone: it goes to the end.
        apply.apply(WbOpPayload.DeletePage("d", 10))
        listOf("a", "b", "c").forEach { apply.apply(WbOpPayload.DeletePage(it, 11)) }
        apply.apply(WbOpPayload.RestorePage("d"))
        assertEquals(listOf(firstPageId("note"), "d"), pagesOf("note"))
        assertEquals(listOf(0, 1), db.query("SELECT page_index FROM pages WHERE deleted_at = 0 ORDER BY 1") { it.int(0) })
    }

    @Test
    fun theDatabaseRefusesInkWithoutAPageAndKeepsAPageWithInk() {
        newDatabase()
        addPages("a")
        assertFailsWith<SQLException> { apply.apply(WbOpPayload.AddStrokes("nowhere", listOf(stroke("s")))) }
        assertFailsWith<SQLException> { db.exec("DELETE FROM pages WHERE id = 'a'") }
        assertFailsWith<SQLException> { db.exec("DELETE FROM notes") }
        assertFailsWith<SQLException> {
            db.exec("INSERT INTO pages(id, note_id, problem_id, page_index) VALUES ('both', 'note', 'note', 0)")
        }
        assertFailsWith<SQLException> { db.exec("INSERT INTO pages(id, page_index) VALUES ('neither', 0)") }
        assertEquals(1, db.intOf("SELECT COUNT(*) FROM strokes"))
    }

    @Test
    fun aProblemHasItsOwnPagesMarksAndLockedSolution() {
        newDatabase()
        repeat(2) { put(problem("p2"), "j") }
        put(problem("p1"), "i")
        put(Item("e", ItemType.EXPLANATION, "Limits", "= Limits", notebookId = "nb"), "k")
        assertEquals(listOf("p1", "p2", "e"), read.itemsOf("note").map { it.id })
        assertEquals(listOf(firstPageId("p1")), pagesOf("p1"))
        assertEquals(1, pagesOf("note").size, "pages of a problem aren't part of the note")
        assertNull(read.document("e"))

        fun meta() = read.manifest().notebooks.single().problems.first()
        assertEquals(ProblemStatus.NEW, meta().status)
        apply.apply(WbOpPayload.UpsertPage("scratch", 1, problemId = "p1"))
        apply.apply(WbOpPayload.AddStrokes("scratch", listOf(stroke("s"))))
        apply.apply(WbOpPayload.SetActiveState(docId = "p1", activePage = 1, workedAt = 50))
        assertEquals(ProblemStatus.STARTED, meta().status)
        assertEquals(1, read.document("p1")!!.activePage)
        assertEquals("p1", read.recentPages(5).first().problemId)
        assertEquals("scratch", read.recentPages(5).first().pageId)

        apply.apply(WbOpPayload.AddMark(Mark("m1", "p1", Verdict.WRONG, "Look at line 2.", createdAt = 60)))
        assertEquals(ProblemStatus.TRY_AGAIN, meta().status)
        repeat(2) { apply.apply(WbOpPayload.AddMark(Mark("m2", "p1", Verdict.CORRECT, createdAt = 61))) }
        assertEquals(ProblemStatus.SOLVED, meta().status)
        assertEquals(listOf("m2", "m1"), read.item("p1")!!.marks.map { it.id })

        assertEquals(0, read.item("p1")!!.solutionUnlockedAt)
        apply.apply(WbOpPayload.UnlockSolution("p1", 70))
        apply.apply(WbOpPayload.UnlockSolution("p1", 80))
        apply.apply(WbOpPayload.PutItem(problem("p1").copy(body = "Better.")))
        val changed = read.item("p1")!!
        assertEquals("Better." to 70L, changed.body to changed.solutionUnlockedAt)
        assertEquals(2, pagesOf("p1").size)

        apply.apply(WbOpPayload.DeleteItem("p1", 90))
        assertNull(read.item("p1"))
        assertNull(read.document("p1"))
        assertEquals(1, db.intOf("SELECT COUNT(*) FROM strokes"), "deleting a problem keeps the handwriting")
        apply.apply(WbOpPayload.PutItem(problem("p1")))
        assertNull(read.item("p1"), "an older op doesn't bring it back")
    }

    @Test
    fun oneProblemInTwoNotesHasOneHandwriting() {
        newDatabase()
        apply.apply(WbOpPayload.UpsertNote("quiz", "nb", "Quiz", NoteType.QUIZ, portraitSheetHeight = 900f, updatedAt = 1))
        put(problem("p"), "i", "quiz")
        assertEquals(900f, read.document("p")!!.canvasHeight, "the height of its first note, until it has its own")
        put(problem("q"), "i")
        apply.apply(WbOpPayload.PutNoteItem("note", "p", "j", 6))
        apply.apply(WbOpPayload.AddStrokes(firstPageId("p"), listOf(stroke("s"))))
        apply.apply(WbOpPayload.SetActiveState(docId = "p", workedAt = 50, pageHeight = 1000f))
        apply.apply(WbOpPayload.AddMark(Mark("m", "p", Verdict.CORRECT, createdAt = 60)))
        apply.apply(WbOpPayload.UnlockSolution("p", 70))
        assertEquals(1000f, read.document("p")!!.canvasHeight)
        val metas = read.manifest().notebooks.single().notes.map { note -> note.items.single { it.id == "p" } }
        assertEquals(2, metas.size)
        assertEquals(listOf("p", "q"), read.manifest().notebooks.single().problems.map { it.id }, "the notebook lists it once")
        metas.forEach { assertEquals(ProblemStatus.SOLVED to true, it.status to it.solutionUnlocked) }
        assertEquals(1, read.recentPages(9).count { it.problemId == "p" })
        apply.apply(WbOpPayload.SetActiveState(activeNoteId = "note"))
        assertEquals("note", read.recentPages(9).first { it.problemId == "p" }.noteId)

        apply.apply(WbOpPayload.DeleteNote("quiz", 80))
        assertEquals(listOf("q", "p"), itemsOf("note"))
        apply.apply(WbOpPayload.DeleteNote("note", 81))
        assertEquals(listOf("p", "q"), read.manifest().notebooks.single().problems.map { it.id }, "both stay in the notebook")
        assertEquals("s", read.document("p")!!.pages.single().strokes.single().id, "with the handwriting")
        assertEquals(listOf("nb", null, "p"), read.recentPages(9).single().let { listOf(it.notebookId, it.noteId, it.problemId) })
    }

    @Test
    fun aProblemIsMadeInANotebookAndANoteCanTakeItLater() {
        newDatabase()
        apply.apply(WbOpPayload.PutItem(problem("p")))
        val nb = read.manifest().notebooks.single()
        assertEquals("p", nb.problems.single().id)
        assertEquals("nb", read.item("p")!!.notebookId)
        assertTrue(nb.notes.all { it.items.isEmpty() })
        assertEquals(1, read.document("p")!!.pages.size, "it can be solved right away")
        assertEquals("note", nb.noteFor("p", "gone")!!.id, "any note to go back to")

        apply.apply(WbOpPayload.UpsertNote("quiz", "nb", "Quiz", NoteType.QUIZ, updatedAt = 2))
        apply.apply(WbOpPayload.PutNoteItem("quiz", "p", "i", 3))
        assertEquals("quiz", read.manifest().notebooks.single().noteFor("p", "note")!!.id)
        // An older version doesn't send the notebook, which stays as it was.
        apply.apply(WbOpPayload.PutItem(problem("p").copy(title = "New", notebookId = "", updatedAt = 9)))
        assertEquals("New" to "nb", read.item("p")!!.let { it.title to it.notebookId })
        assertFails { apply.apply(WbOpPayload.PutItem(problem("q").copy(notebookId = "gone"))) }
    }

    @Test
    fun aDeletedNotebookTakesItsProblemsAlong() {
        newDatabase()
        apply.apply(WbOpPayload.UpsertNotebook("nb2", "Algebra", updatedAt = 1))
        put(problem("p"), "i")
        apply.apply(WbOpPayload.PutItem(problem("other").copy(notebookId = "nb2")))
        for (id in listOf("p", "other")) apply.apply(WbOpPayload.AddStrokes(firstPageId(id), listOf(stroke("ink-$id"))))
        addPages("page-2")
        apply.apply(WbOpPayload.DeleteNotebook("nb", 9))
        assertNull(read.item("p"))
        assertEquals(listOf("ink-other"), db.query("SELECT id FROM strokes") { it.string(0) })
        assertEquals(0, db.query("PRAGMA foreign_key_check") { 1 }.size)
    }

    @Test
    fun itemsGoAnywhereAndOldPlacesDontComeBack() {
        newDatabase()
        for ((id, rank) in listOf("a" to "i", "b" to "j", "c" to "k")) put(problem(id), rank)
        apply.apply(WbOpPayload.PutNoteItem("note", "c", Rank.between(null, "i"), 9))
        assertEquals(listOf("c", "a", "b"), itemsOf("note"))
        apply.apply(WbOpPayload.PutNoteItem("note", "c", "k", 5))
        assertEquals(listOf("c", "a", "b"), itemsOf("note"), "an op from before the move")

        put(problem("d"), "i")
        assertEquals(listOf("c", "a", "d", "b"), itemsOf("note"), "the place is taken, so it goes right after")

        apply.apply(WbOpPayload.RemoveNoteItem("note", "a", 20))
        apply.apply(WbOpPayload.PutNoteItem("note", "a", "i", 5))
        assertEquals(listOf("c", "d", "b"), itemsOf("note"))
        apply.apply(WbOpPayload.RemoveNoteItem("note", "a", 21))
        apply.apply(WbOpPayload.PutNoteItem("note", "a", "z", 22))
        assertEquals(listOf("c", "d", "b", "a"), itemsOf("note"))
        apply.apply(WbOpPayload.DeleteItem("d", 30))
        assertEquals(listOf("c", "b", "a"), itemsOf("note"))
        assertEquals(listOf("c", "d", "b", "a"), read.placesIn("note").map { it.itemId })
        assertEquals(listOf("d"), read.placesIn("note").filter { it.isHidden }.map { it.itemId })
    }

    @Test
    fun anOpWithoutThePageKeepsItOnlyForTheSameText() {
        newDatabase()
        put(problem("p"), "i")
        apply.apply(WbOpPayload.AddMark(Mark("m", "p", Verdict.WRONG, "Line 2.", "<p>Line 2.</p>", 60)))
        assertTrue(read.itemsWithoutHtml().isEmpty())
        apply.apply(WbOpPayload.PutItem(problem("p").copy(title = "New", bodyHtml = "", solutionHtml = "")))
        apply.apply(WbOpPayload.AddMark(Mark("m", "p", Verdict.WRONG, "Line 2.", createdAt = 60)))
        val kept = read.item("p")!!
        assertEquals(listOf("New", "<p>body</p>", "<p>solution</p>", "<p>Line 2.</p>"), listOf(kept.title, kept.bodyHtml, kept.solutionHtml, kept.marks.single().feedbackHtml))
        apply.apply(WbOpPayload.PutItem(problem("p").copy(body = "Other", bodyHtml = "", solutionHtml = "")))
        assertEquals("" to "<p>solution</p>", read.item("p")!!.let { it.bodyHtml to it.solutionHtml })
        assertEquals(listOf("p"), read.itemsWithoutHtml().map { it.id })
    }

    @Test
    fun theHubCanAddItemsButNeverInk() {
        newDatabase()
        fun change(op: WbOpPayload) = InternetSyncJson.decodeFromString(
            SourceOpEnvelope.serializer(),
            InternetSyncJson.encodeToString(
                SourceOpEnvelope.serializer(),
                SourceOpEnvelope(1, "o", SourceOpType.CHANGE, "nb", createdAt = 1, change = op),
            ),
        )
        apply.applyHub(change(WbOpPayload.UpsertNote("quiz", "nb", "Quiz 1", NoteType.QUIZ, updatedAt = 3)))
        apply.applyHub(change(WbOpPayload.PutItem(problem("p1"))))
        apply.applyHub(change(WbOpPayload.PutNoteItem("quiz", "p1", "i", 3)))
        assertEquals("p1", read.itemsOf("quiz").single().id)
        apply.applyHub(change(WbOpPayload.PutItem(problem("old").copy(notebookId = ""))))
        assertEquals("nb", read.item("old")!!.notebookId, "an older version didn't send it")
        assertFailsWith<IllegalArgumentException> { apply.applyHub(change(WbOpPayload.DeleteNote("note", 1))) }
        assertFailsWith<IllegalArgumentException> { apply.applyHub(change(WbOpPayload.ClearPage("x", 1))) }

        repeat(2) { apply.applyHub(SourceOpEnvelope(2, "n", SourceOpType.CREATE_NOTEBOOK, "nb2", name = "New", createdAt = 4)) }
        apply.applyHub(SourceOpEnvelope(3, "c", SourceOpType.ATTACH_SOURCE, "nb2", sha256 = "c", filename = "old", kind = "course_chapter", createdAt = 4))
        repeat(2) {
            apply.applyHub(SourceOpEnvelope(4, "s", SourceOpType.ATTACH_SOURCE, "nb2", sha256 = "f", filename = "Book.pdf", pageCount = 3, createdAt = 4))
        }
        val nb = read.manifest().notebooks.single { it.id == "nb2" }
        assertEquals("Book.pdf", nb.sources.single().name)
        assertEquals("f", nb.activeSourceSha256)
        assertEquals(firstPageId(nb.notes.single().id), pagesOf(nb.notes.single().id).single())
    }

    @Test
    fun versionThreeGivesItemsTheirNotebook() {
        V3_TABLES.forEach { db.exec(it) }
        for (type in ItemType.entries) db.exec("INSERT INTO item_types VALUES (?)", type.dbValue)
        for ((i, nb) in listOf("nb", "nb2").withIndex()) {
            db.exec("INSERT INTO notebooks(id, name, color, sort_order, updated_at) VALUES (?, ?, '#fff', ?, 1)", nb, nb, i)
            db.exec("INSERT INTO notes(id, notebook_id, name, updated_at) VALUES (?, ?, 'Quiz', 1)", "note-$nb", nb)
        }
        for ((i, id) in listOf("p", "taken-out", "lost").withIndex()) {
            db.exec("INSERT INTO items(id, type) VALUES (?, 'problem')", id)
            db.exec("INSERT INTO problems(item_id, title, created_at, updated_at, body, body_html, worked_at) VALUES (?, ?, ?, 7, 'x', '<p>x</p>', 3)", id, id, i)
            db.exec("INSERT INTO pages(id, problem_id, page_index) VALUES (?, ?, 0)", "$id/page-1", id)
            db.exec("INSERT INTO strokes(page_id, id, z_order, tool, color, size) VALUES (?, 's', 0, 'line', '#000', 1)", "$id/page-1")
        }
        db.exec("INSERT INTO items(id, type) VALUES ('e', 'explanation')")
        db.exec("INSERT INTO explanations(item_id, title, created_at, updated_at, body) VALUES ('e', 'E', 9, 7, 'y')")
        db.exec("INSERT INTO marks(id, problem_id, verdict, created_at) VALUES ('m', 'p', 'correct', 5)")
        db.exec("INSERT INTO note_items(note_id, item_id, rank, updated_at) VALUES ('note-nb2', 'p', 'j', 5)")
        db.exec("INSERT INTO note_items(note_id, item_id, rank, updated_at) VALUES ('note-nb2', 'e', 'i', 5)")
        db.exec("INSERT INTO note_items(note_id, item_id, rank, updated_at, deleted_at) VALUES ('note-nb2', 'taken-out', 'i', 5, 6)")

        assertEquals(MigrationReport(3, 0, 0, 0, 0), WhiteboardSchema.ensureUpToDate(db))
        assertNull(WhiteboardSchema.ensureUpToDate(db), "the second start has nothing to do")
        val (nb, nb2) = read.manifest().notebooks
        assertEquals(listOf("lost"), nb.items.map { it.id }, "what no note ever had is in the first notebook")
        assertEquals(listOf("p", "taken-out", "e"), nb2.items.map { it.id })
        assertEquals(listOf("e", "p"), itemsOf("note-nb2"))
        assertEquals(ProblemStatus.SOLVED to 1, nb2.problems.first().let { it.status to it.writtenPages })
        assertEquals("s", read.document("lost")!!.pages.single().strokes.single().id)
        assertEquals(0, db.query("PRAGMA foreign_key_check") { 1 }.size)
        assertEquals(emptyList(), db.query("SELECT name FROM sqlite_master WHERE name LIKE 'v3%' OR sql LIKE '%v3_%'") { it.string(0) })
    }

    private fun versionOne(db: SqlDb) = V1_TABLES.forEach { db.exec(it) }

    @Test
    fun versionOneMovesEveryStroke() {
        versionOne(db)
        db.exec("INSERT INTO notebooks(id, name, color, updated_at) VALUES ('nb', 'Old', '#fff', 1)")
        for ((id, tag) in listOf("s1" to "", "s2" to "quiz", "s3" to "chapter")) {
            db.exec("INSERT INTO sections(id, notebook_id, name, updated_at, tag) VALUES (?, 'nb', ?, 1, ?)", id, "Note $id", tag)
            db.exec("INSERT INTO pages(section_id, page_index, id) VALUES (?, 0, 'page-1')", id)
        }
        db.exec("INSERT INTO pages(section_id, page_index, id) VALUES ('s1', 1, 'page-x')")
        for ((i, place) in listOf("s1" to "page-1", "s1" to "page-x", "s2" to "page-1", "s1" to "lost", "gone" to "page-1").withIndex()) {
            db.exec(
                "INSERT INTO strokes(section_id, page_id, id, z_order, tool, color, size) VALUES (?, ?, ?, 0, 'line', '#000', 1)",
                place.first, place.second, "k$i",
            )
        }
        db.exec("INSERT INTO page_images(section_id, page_id, id, x, y, width, height, z_order, png_blob) VALUES ('s3', 'page-1', 'i', 1, 2, 3, 4, 0, x'01')")
        db.exec("INSERT INTO app_meta VALUES ('active_section_id', 's2')")

        val report = assertNotNull(WhiteboardSchema.ensureUpToDate(db))
        assertEquals(MigrationReport(strokes = 4, images = 1, recoveredPages = 1, strayStrokes = 1, strayImages = 0), report)
        assertEquals("s2", read.manifest().activeNoteId)
        assertEquals(listOf(NoteType.NOTE, NoteType.QUIZ, NoteType.NOTE), read.manifest().notebooks.single().notes.map { it.type })
        val s1 = read.document("s1")!!
        assertEquals(listOf("s1/page-1", "s1/page-x", "s1/lost"), s1.pages.map { it.id })
        assertEquals(listOf("k0", "k1", "k3"), s1.pages.map { it.strokes.single().id })
        assertEquals("k2", read.document("s2")!!.pages.single().strokes.single().id)
        assertEquals(1, read.document("s3")!!.pages.single().images.size)
        assertNull(WhiteboardSchema.ensureUpToDate(db), "the second start has nothing to do")
        assertEquals(0, db.query("PRAGMA foreign_key_check") { 1 }.size)
    }

    @Test
    fun readsOpsOfVersionOne() {
        assertEquals(
            WbOpPayload.UpsertNote("s", "nb", "Q", NoteType.QUIZ, updatedAt = 3),
            decodeWbOp("""{"op":"upsert_section","id":"s","notebook_id":"nb","name":"Q","updated_at":3,"tag":"quiz","course_ref":"course/a/b"}"""),
        )
        assertEquals(
            WbOpPayload.UpsertPage("s/page-1", 0, noteId = "s"),
            decodeWbOp("""{"op":"upsert_page","section_id":"s","page_index":0,"page_id":"page-1","background":"dots","problem_id":"","scratch":0}"""),
        )
        assertEquals("s/page-2", assertIs<WbOpPayload.AddStrokes>(decodeWbOp("""{"op":"add_strokes","section_id":"s","page_id":"page-2","strokes":[]}""")).pageId)
        assertEquals(WbOpPayload.DeletePageAt("s", 2, 7), decodeWbOp("""{"op":"delete_page","section_id":"s","page_index":2,"deleted_at":7}"""))
        assertEquals(WbOpPayload.DeleteNote("s", 7), decodeWbOp("""{"op":"delete_section","id":"s","deleted_at":7}"""))
        assertEquals(
            WbOpPayload.SetActiveState(activeNoteId = "s", docId = "s", activePage = 1),
            decodeWbOp("""{"op":"set_active_state","active_section_id":"s","section_id":"s","active_page":1}"""),
        )
        for (op in listOf(
            WbOpPayload.UpsertPage("p", 1, problemId = "x"), WbOpPayload.DeletePage("p", 1),
            WbOpPayload.UpsertPageImage("p", WbImage("i", 0f, 0f, 1f, 1f, "")), WbOpPayload.PutItem(problem("p")),
            WbOpPayload.PutNoteItem("n", "p", "i", 3), WbOpPayload.RemoveNoteItem("n", "p", 4),
        )) {
            assertEquals(op, decodeWbOp(InternetSyncJson.encodeToString(WbOpPayload.serializer(), op)))
        }
    }

    private fun itemV2(id: String, position: Int, at: Long = 5) =
        """{"op":"upsert_item","item":{"id":"$id","note_id":"note","type":"problem","title":"Title $id","body":"Show.",""" +
            """"position":$position,"created_at":5,"updated_at":$at,"solution":"Clear.","solution_unlocked_at":0,"marks":[]}}"""

    @Test
    fun readsItemsOfVersionTwo() {
        newDatabase()
        fun send(vararg ops: String) = ops.forEach { apply.apply(decodeWbOp(it)) }
        send(itemV2("a", 0), itemV2("b", 1), itemV2("c", 2))
        assertEquals("Clear.", read.item("a")!!.solution)
        // What version 2 sent to put "d" at the second place: every item after it once more.
        send(itemV2("d", 1, at = 6), itemV2("b", 2, at = 6), itemV2("c", 3, at = 6))
        assertEquals(listOf("a", "d", "b", "c"), itemsOf("note"))
        send(itemV2("b", 1))
        assertEquals(listOf("a", "d", "b", "c"), itemsOf("note"))
    }

    @Test
    fun versionTwoMovesItemsWithTheirPagesAndMarks() {
        V2_TABLES.forEach { db.exec(it) }
        db.exec("INSERT INTO item_types VALUES ('problem')")
        db.exec("INSERT INTO item_types VALUES ('explanation')")
        db.exec("INSERT INTO notebooks(id, name, color, updated_at) VALUES ('nb', 'Old', '#fff', 1)")
        db.exec("INSERT INTO notes(id, notebook_id, name, portrait_sheet_height, updated_at) VALUES ('note', 'nb', 'Quiz', 900, 1)")
        for ((i, id) in listOf("b", "a", "same", "gone").withIndex()) db.exec(
            "INSERT INTO items(id, note_id, type, title, body, position, created_at, updated_at, deleted_at) VALUES (?, 'note', 'problem', ?, 'x', ?, ?, 7, ?)",
            id, "Title $id", if (id == "same") 1 else i, i, if (id == "gone") 8 else 0,
        )
        db.exec("INSERT INTO items(id, note_id, type, title, body, reference, source_page, position, created_at, updated_at) VALUES ('e', 'note', 'explanation', 'E', 'y', 'Ref', 4, 9, 1, 7)")
        for (id in listOf("b", "a", "same", "gone")) db.exec("INSERT INTO problems(item_id, solution, worked_at) VALUES (?, 'sol', 3)", id)
        db.exec("INSERT INTO marks(id, problem_id, verdict, feedback, created_at) VALUES ('m', 'a', 'wrong', 'Line 1', 5)")
        db.exec("INSERT INTO pages(id, note_id, page_index) VALUES ('n1', 'note', 0)")
        for (id in listOf("a", "gone")) {
            db.exec("INSERT INTO pages(id, problem_id, page_index) VALUES (?, ?, 0)", "$id/page-1", id)
            db.exec("INSERT INTO strokes(page_id, id, z_order, tool, color, size) VALUES (?, 's', 0, 'line', '#000', 1)", "$id/page-1")
        }
        db.exec("INSERT INTO page_images(page_id, id, x, y, width, height, z_order, png_blob) VALUES ('n1', 'i', 1, 2, 3, 4, 0, x'01')")

        assertEquals(MigrationReport(2, 1, 0, 0, 0), WhiteboardSchema.ensureUpToDate(db))
        assertNull(WhiteboardSchema.ensureUpToDate(db), "the second start has nothing to do")
        assertEquals(listOf("b", "a", "same", "e"), itemsOf("note"))
        val a = read.item("a")!!
        assertEquals(listOf("Title a", "x", "sol", "Line 1"), listOf(a.title, a.body, a.solution, a.marks.single().feedback))
        assertEquals("Ref" to 4, read.item("e")!!.let { it.reference to it.sourcePage })
        assertEquals("s", read.document("a")!!.pages.single().strokes.single().id)
        assertEquals(900f, read.document("a")!!.canvasHeight)
        assertNull(read.item("gone"))
        assertEquals(1, db.intOf("SELECT COUNT(*) FROM strokes WHERE page_id = 'gone/page-1'"))
        assertEquals(0, db.query("PRAGMA foreign_key_check") { 1 }.size)
        assertEquals(emptyList(), db.query("SELECT name FROM sqlite_master WHERE name LIKE 'v2%' OR sql LIKE '%v2_%'") { it.string(0) })
        // An op of version 2 that waited in the outbox agrees with the places.
        apply.apply(decodeWbOp(itemV2("b", 0, at = 7)))
        assertEquals(listOf("b", "a", "same", "e"), itemsOf("note"))
    }

    /** Set WB_REAL_DB to a copy of a tablet's database to try the move on real notes. */
    @Test
    fun movesARealDatabase() {
        val original = File(System.getenv("WB_REAL_DB") ?: return)
        val copy = File.createTempFile("wb-real", ".db").also { original.copyTo(it, overwrite = true) }
        try {
            open("jdbc:sqlite:$copy").use { real ->
                val sql = JdbcSqlDb(real)
                val ink = "SELECT id, tool, color, size, hex(inputs_blob), shape_points_json, z_order FROM strokes ORDER BY id"
                fun rows() = sql.query(ink) { r -> (0..6).map { if (r.isNull(it)) "" else r.string(it) } }
                val before = rows()
                val itemsBefore = when {
                    sql.columnsOf("items").isEmpty() -> null
                    "note_id" in sql.columnsOf("items") ->
                        "SELECT i.note_id, i.id, i.title, i.body FROM items i JOIN notes n ON n.id = i.note_id WHERE i.deleted_at = 0 ORDER BY i.note_id, i.position"
                    else ->
                        "SELECT l.note_id, i.item_id, i.title, i.body FROM note_items l JOIN (SELECT item_id, title, body, deleted_at FROM problems " +
                            "UNION ALL SELECT item_id, title, body, deleted_at FROM explanations) i ON i.item_id = l.item_id " +
                            "WHERE i.deleted_at = 0 AND l.deleted_at = 0 ORDER BY l.note_id, l.rank"
                }
                val oldItems = itemsBefore?.let { query -> sql.query(query) { r -> (0..3).map(r::string) } }
                val report = assertNotNull(sql.transaction { WhiteboardSchema.ensureUpToDate(it) })
                println("Moved $report")
                assertEquals(before, rows())
                assertEquals(before.size, report.strokes)
                assertEquals(0, sql.query("PRAGMA foreign_key_check") { 1 }.size)
                val reader = WbReader(sql)
                val notes = reader.manifest().notebooks.flatMap { it.notes }
                val docs = notes.map { it.id } + reader.manifest().notebooks.flatMap { it.problems }.map { it.id }
                reader.manifest().notebooks.forEach { nb -> println("${nb.name}: ${nb.problems.size} problems, ${nb.items.size} items") }
                val deleted = sql.intOf("SELECT COUNT(*) FROM strokes k JOIN pages p ON p.id = k.page_id WHERE p.deleted_at > 0")
                assertEquals(before.size - deleted, docs.sumOf { id -> reader.document(id)!!.pages.sumOf { it.strokes.size } })
                if (oldItems != null) {
                    val newItems = notes.sortedBy { it.id }.flatMap { n -> reader.itemsOf(n.id).map { listOf(n.id, it.id, it.title, it.body) } }
                    assertEquals(oldItems, newItems)
                    println("${newItems.size} items kept their order and texts")
                }
                notes.forEach { println("${it.type.label}: ${it.name}, ${it.pageCount} pages") }
            }
        } finally {
            copy.delete()
        }
    }
}

private val V3_TABLES = WhiteboardSchema.ALL_DDL.minus(WhiteboardSchema.CREATE_IDX_ITEMS_NOTEBOOK).map {
    if (it != WhiteboardSchema.CREATE_ITEMS) it else
        "CREATE TABLE items (source TEXT NOT NULL DEFAULT 'local', id TEXT NOT NULL, type TEXT NOT NULL REFERENCES item_types(name), PRIMARY KEY (source, id))"
}

private val V1_TABLES = listOf(
    WhiteboardSchema.CREATE_NOTEBOOKS,
    WhiteboardSchema.CREATE_SOURCES,
    WhiteboardSchema.CREATE_APP_META,
    """
    CREATE TABLE sections (
        source TEXT NOT NULL DEFAULT 'local', id TEXT NOT NULL, notebook_id TEXT NOT NULL, name TEXT NOT NULL,
        active_page INTEGER NOT NULL DEFAULT 0, portrait_sheet_height REAL NOT NULL DEFAULT 1216.0,
        sort_order INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, tag TEXT NOT NULL DEFAULT '',
        PRIMARY KEY (source, id),
        FOREIGN KEY (source, notebook_id) REFERENCES notebooks(source, id) ON DELETE CASCADE
    )
    """,
    """
    CREATE TABLE pages (
        source TEXT NOT NULL DEFAULT 'local', section_id TEXT NOT NULL, page_index INTEGER NOT NULL, id TEXT NOT NULL,
        background TEXT NOT NULL DEFAULT 'dots',
        PRIMARY KEY (source, section_id, page_index),
        FOREIGN KEY (source, section_id) REFERENCES sections(source, id) ON DELETE CASCADE
    )
    """,
    """
    CREATE TABLE strokes (
        source TEXT NOT NULL DEFAULT 'local', section_id TEXT NOT NULL, page_id TEXT NOT NULL, id TEXT NOT NULL,
        z_order INTEGER NOT NULL, tool TEXT NOT NULL, color TEXT NOT NULL, size REAL NOT NULL, inputs_blob BLOB,
        shape_points_json TEXT, PRIMARY KEY (source, section_id, id)
    )
    """,
    "CREATE INDEX idx_strokes_page ON strokes(source, section_id, page_id, z_order)",
    """
    CREATE TABLE page_images (
        source TEXT NOT NULL DEFAULT 'local', section_id TEXT NOT NULL, page_id TEXT NOT NULL, id TEXT NOT NULL,
        x REAL NOT NULL, y REAL NOT NULL, width REAL NOT NULL, height REAL NOT NULL, z_order INTEGER NOT NULL,
        png_blob BLOB NOT NULL, PRIMARY KEY (source, section_id, id)
    )
    """,
)

/** Version 2 had the tables of today except for these. */
private val V2_TABLES = listOf(
    WhiteboardSchema.CREATE_NOTEBOOKS,
    WhiteboardSchema.CREATE_SOURCES,
    WhiteboardSchema.CREATE_NOTES,
    WhiteboardSchema.CREATE_ITEM_TYPES,
    """
    CREATE TABLE items (
        source TEXT NOT NULL DEFAULT 'local', id TEXT NOT NULL, note_id TEXT NOT NULL,
        type TEXT NOT NULL REFERENCES item_types(name), title TEXT NOT NULL, body TEXT NOT NULL,
        reference TEXT NOT NULL DEFAULT '', source_sha256 TEXT NOT NULL DEFAULT '', source_page INTEGER NOT NULL DEFAULT 0,
        position INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
        deleted_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (source, id),
        FOREIGN KEY (source, note_id) REFERENCES notes(source, id) ON DELETE CASCADE
    )
    """,
    "CREATE INDEX idx_items_note ON items(source, note_id, type, position)",
    """
    CREATE TABLE problems (
        source TEXT NOT NULL DEFAULT 'local', item_id TEXT NOT NULL, solution TEXT NOT NULL DEFAULT '',
        solution_unlocked_at INTEGER NOT NULL DEFAULT 0, active_page INTEGER NOT NULL DEFAULT 0,
        worked_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (source, item_id),
        FOREIGN KEY (source, item_id) REFERENCES items(source, id) ON DELETE CASCADE
    )
    """,
    """
    CREATE TABLE marks (
        source TEXT NOT NULL DEFAULT 'local', id TEXT NOT NULL, problem_id TEXT NOT NULL, verdict TEXT NOT NULL,
        feedback TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, PRIMARY KEY (source, id),
        FOREIGN KEY (source, problem_id) REFERENCES problems(source, item_id) ON DELETE CASCADE
    )
    """,
    WhiteboardSchema.CREATE_IDX_MARKS,
    WhiteboardSchema.CREATE_PAGES,
    WhiteboardSchema.CREATE_IDX_PAGES_NOTE,
    WhiteboardSchema.CREATE_IDX_PAGES_PROBLEM,
    WhiteboardSchema.CREATE_STROKES,
    WhiteboardSchema.CREATE_IDX_STROKES_PAGE,
    WhiteboardSchema.CREATE_PAGE_IMAGES,
    WhiteboardSchema.CREATE_IDX_PAGE_IMAGES_PAGE,
    WhiteboardSchema.CREATE_APP_META,
)
