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

    private fun problem(id: String, position: Int = 0) = Item(
        id = id, noteId = "note", type = ItemType.PROBLEM, title = "Title $id", body = "Show $ 1 < 2 $.",
        solution = "Clear.", position = position, createdAt = 5, updatedAt = 5,
    )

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
        repeat(2) { apply.apply(WbOpPayload.UpsertItem(problem("p2", 1))) }
        apply.apply(WbOpPayload.UpsertItem(problem("p1", 0)))
        apply.apply(WbOpPayload.UpsertItem(Item("e", "note", ItemType.EXPLANATION, "Limits", "= Limits", position = 2)))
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

        apply.apply(WbOpPayload.AddMark(Mark("m1", "p1", Verdict.WRONG, "Look at line 2.", 60)))
        assertEquals(ProblemStatus.TRY_AGAIN, meta().status)
        repeat(2) { apply.apply(WbOpPayload.AddMark(Mark("m2", "p1", Verdict.CORRECT, "", 61))) }
        assertEquals(ProblemStatus.SOLVED, meta().status)
        assertEquals(listOf("m2", "m1"), read.item("p1")!!.marks.map { it.id })

        assertEquals(0, read.item("p1")!!.solutionUnlockedAt)
        apply.apply(WbOpPayload.UnlockSolution("p1", 70))
        apply.apply(WbOpPayload.UnlockSolution("p1", 80))
        apply.apply(WbOpPayload.UpsertItem(problem("p1").copy(body = "Better.")))
        val changed = read.item("p1")!!
        assertEquals("Better." to 70L, changed.body to changed.solutionUnlockedAt)
        assertEquals(2, pagesOf("p1").size)

        apply.apply(WbOpPayload.DeleteItem("p1", 90))
        assertNull(read.item("p1"))
        assertNull(read.document("p1"))
        assertEquals(1, db.intOf("SELECT COUNT(*) FROM strokes"), "deleting a problem keeps the handwriting")
        apply.apply(WbOpPayload.DeleteNote("note", 91))
        assertEquals(0, db.intOf("SELECT COUNT(*) FROM strokes") + db.intOf("SELECT COUNT(*) FROM items"))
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
        apply.applyHub(change(WbOpPayload.UpsertItem(problem("p1").copy(noteId = "quiz"))))
        assertEquals("p1", read.itemsOf("quiz").single().id)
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
            WbOpPayload.UpsertPageImage("p", WbImage("i", 0f, 0f, 1f, 1f, "")), WbOpPayload.UpsertItem(problem("p")),
        )) {
            assertEquals(op, decodeWbOp(InternetSyncJson.encodeToString(WbOpPayload.serializer(), op)))
        }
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
                val report = assertNotNull(sql.transaction { WhiteboardSchema.ensureUpToDate(it) })
                println("Moved $report")
                assertEquals(before, rows())
                assertEquals(before.size, report.strokes)
                assertEquals(0, sql.query("PRAGMA foreign_key_check") { 1 }.size)
                val reader = WbReader(sql)
                val notes = reader.manifest().notebooks.flatMap { it.notes }
                assertEquals(before.size, notes.sumOf { n -> reader.document(n.id)!!.pages.sumOf { it.strokes.size } })
                notes.forEach { println("${it.type.label}: ${it.name}, ${it.pageCount} pages") }
            }
        } finally {
            copy.delete()
        }
    }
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
