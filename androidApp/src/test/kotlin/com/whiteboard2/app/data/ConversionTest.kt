package com.whiteboard2.app.data

import com.whiteboard2.db.MigrationReport
import com.whiteboard2.db.WbReader
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.ItemType
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.sync.wire.decodeWbOp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.SQLException

class ConversionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun versionOne(): JdbcDatabase = JdbcDatabase(folder.newFile("whiteboard.db")).apply {
        V1_TABLES.forEach { exec(it) }
        exec("INSERT INTO notebooks(id, name, color, updated_at) VALUES ('nb', 'Old', '#fff', 1)")
        exec("INSERT INTO sections(id, notebook_id, name, updated_at) VALUES ('s', 'nb', 'Note', 1)")
        exec("INSERT INTO pages(section_id, page_index, id) VALUES ('s', 0, 'page-1')")
        exec(STROKE, "s", "page-1", "a")
        exec("INSERT INTO app_meta VALUES ('active_notebook_id', 'nb')")
        exec("INSERT INTO app_meta VALUES ('active_section_id', 's')")
        exec("CREATE TABLE calc_documents (id TEXT PRIMARY KEY, body TEXT)")
        exec("INSERT INTO calc_documents VALUES ('c', 'kept')")
        exec("CREATE TABLE sync_outbox (seq INTEGER PRIMARY KEY AUTOINCREMENT, op_id TEXT NOT NULL UNIQUE, op_type TEXT NOT NULL, payload_json TEXT NOT NULL, created_at INTEGER NOT NULL)")
        for ((i, json) in OLD_OPS.withIndex()) exec("INSERT INTO sync_outbox(op_id, op_type, payload_json, created_at) VALUES (?, 'old', ?, 1)", "op$i", json)
    }

    @Test
    fun oldOpsLeaveTheOutboxInTheNewFormAndOtherTablesStay() {
        val db = versionOne()
        assertNotNull(db.prepare())
        val store = AndroidWhiteboardStore(db)
        val outbox = store.peekOutbox()
        assertEquals(OLD_OPS.indices.map { "op$it" }, outbox.map { it.opId })
        assertEquals(listOf("upsert_note", "add_strokes", "delete_page_at", "set_active_state"), outbox.map { it.opType })
        assertFalse(outbox.any { "section" in it.payloadJson })
        // The old op names the page as the conversion does.
        val strokes = decodeWbOp(outbox[1].payloadJson) as WbOpPayload.AddStrokes
        assertEquals(store.document("s")!!.pages.single().id, strokes.pageId)
        assertEquals(listOf("kept"), db.query("SELECT body FROM calc_documents") { it.string(0) })
        assertEquals("s", store.loadManifest().activeNoteId)
    }

    @Test
    fun aConversionThatFailsLeavesTheOldDatabase() {
        val db = versionOne()
        fun tables() = db.query("SELECT name, sql FROM sqlite_master ORDER BY name") { it.string(0) to it.string(1) }
        val before = tables()
        assertThrows(SQLException::class.java) {
            db.transaction {
                prepareTables(db)
                db.exec("INSERT INTO nowhere VALUES (1)")
            }
        }
        assertEquals(before, tables())
        assertEquals(1, db.query("SELECT 1 FROM strokes") { 1 }.size)
        assertNotNull(db.prepare())
    }

    @Test
    fun theOldDatabaseIsCopiedFirst() {
        val db = versionOne()
        db.checkpoint()
        db.close()
        val backup = File(folder.root, "whiteboard-v1-backup.db")
        assertEquals("whiteboard-v1-backup.db", backupNameFor(JdbcDatabase(db.file)))

        val full = assertThrows(CannotOpenNotesException::class.java) { backUpBeforeConversion(db.file, backup, freeBytes = 1000) }
        assertTrue(full.message!!.contains("almost full"))
        assertFalse(backup.exists())

        val noFolder = File(folder.root, "missing/copy.db")
        assertThrows(CannotOpenNotesException::class.java) { backUpBeforeConversion(db.file, noFolder, Long.MAX_VALUE) }

        backUpBeforeConversion(db.file, backup, Long.MAX_VALUE)
        assertArrayEquals(db.file.readBytes(), backup.readBytes())
        assertEquals(1, JdbcDatabase(backup).query("SELECT 1 FROM sections") { 1 }.size)
    }

    @Test
    fun aDatabaseOfVersionTwoIsCopiedToo() {
        val db = JdbcDatabase(folder.newFile("v2.db"))
        db.exec("CREATE TABLE items (id TEXT PRIMARY KEY, note_id TEXT NOT NULL)")
        assertEquals("whiteboard-v2-backup.db", backupNameFor(db))
        db.exec("DROP TABLE items")
        assertNull(backupNameFor(db))
        db.prepare()
        assertNull(backupNameFor(db))
    }

    @Test
    fun aDatabaseOfVersionThreeIsCopiedToo() {
        val db = JdbcDatabase(folder.newFile("v3.db"))
        db.exec("CREATE TABLE items (id TEXT PRIMARY KEY, type TEXT NOT NULL)")
        assertEquals("whiteboard-v3-backup.db", backupNameFor(db))
    }

    @Test
    fun aDatabaseWithAnUnfinishedLogIsNotCopied() {
        val db = versionOne() // still open, so its log has the newest strokes
        assertThrows(CannotOpenNotesException::class.java) {
            backUpBeforeConversion(db.file, File(folder.root, "whiteboard-v1-backup.db"), Long.MAX_VALUE)
        }
    }

    @Test
    fun theUserHearsOnlyAboutInkThatMoved() {
        assertNull(conversionMessage(MigrationReport(9, 1, 0, 0, 0)))
        assertEquals(
            "One lost page with ink was found. It is now the last page of its note. " +
                "2 strokes and 1 picture of notes that no longer exist can't be shown. They are kept in the database.",
            conversionMessage(MigrationReport(9, 1, 1, 2, 1)),
        )
    }

    /** Set WB_REAL_DB to a copy of a tablet's database to convert real notes as the tablet does. */
    @Test
    fun convertsARealDatabase() {
        val original = System.getenv("WB_REAL_DB")?.let(::File)
        assumeTrue(original != null)
        val file = folder.newFile("whiteboard.db")
        original!!.copyTo(file, overwrite = true)
        val db = JdbcDatabase(file)
        backUpBeforeConversion(file, File(folder.root, backupNameFor(db)!!), Long.MAX_VALUE)
        val ink = "SELECT id, tool, color, size, hex(inputs_blob), shape_points_json, z_order FROM strokes ORDER BY id, 5"
        fun inkRows() = db.query(ink) { r -> (0..6).map { if (r.isNull(it)) null else r.string(it) } }
        fun count(table: String) = db.query("SELECT COUNT(*) FROM $table") { it.int(0) }.single()
        fun pictures() = db.query("SELECT hex(png_blob) FROM page_images ORDER BY 1") { it.string(0) }
        val inkBefore = inkRows()
        val picturesBefore = pictures()
        val pagesBefore = count("pages")
        // A server's copy of the notes doesn't have these.
        fun calcDocuments() = if (db.query("PRAGMA table_info(calc_documents)") { 1 }.isEmpty()) 0 else count("calc_documents")
        val calcBefore = calcDocuments()

        // There is a report only for version 1.
        val report = db.prepare() ?: MigrationReport(0, 0, 0, 0, 0)
        println("Converted: $report, message: ${conversionMessage(report)}")
        val store = AndroidWhiteboardStore(db)
        assertEquals(0, report.strayStrokes + report.strayImages)
        assertEquals(inkBefore, inkRows())
        assertEquals(picturesBefore, pictures())
        assertEquals(pagesBefore + report.recoveredPages, count("pages"))
        assertEquals(calcBefore, calcDocuments())
        assertEquals(0, db.query("PRAGMA foreign_key_check") { 1 }.size)
        val notebooks = store.loadManifest().notebooks
        val notes = notebooks.flatMap { it.notes }
        val docs = notes.map { it.id } + notebooks.flatMap { it.problems }.map { it.id }
        assertEquals(inkBefore.size, docs.sumOf { id -> store.document(id)!!.pages.sumOf { it.strokes.size } + store.deletedPages(id).sumOf { it.strokeCount } })

        // What a new server gets.
        val copy = store.exportCleanSnapshotFile(File(folder.root, "baseline.db"))
        val baseline = WbReader(JdbcDatabase(copy))
        for (id in docs) assertEquals(store.document(id), baseline.document(id))
        for (note in notes) assertEquals(store.items(note.id), baseline.itemsOf(note.id))
    }
}

private const val STROKE =
    "INSERT INTO strokes(section_id, page_id, id, z_order, tool, color, size, shape_points_json) VALUES (?, ?, ?, 0, 'line', '#000', 1, '[]')"

private val OLD_OPS = listOf(
    """{"op":"upsert_section","id":"s","notebook_id":"nb","name":"Note","updated_at":3,"tag":"","course_ref":""}""",
    """{"op":"add_strokes","section_id":"s","page_id":"page-1","strokes":[]}""",
    """{"op":"delete_page","section_id":"s","page_index":2,"deleted_at":7}""",
    """{"op":"set_active_state","active_section_id":"s","section_id":"s","active_page":0}""",
)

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
    """
    CREATE TABLE page_images (
        source TEXT NOT NULL DEFAULT 'local', section_id TEXT NOT NULL, page_id TEXT NOT NULL, id TEXT NOT NULL,
        x REAL NOT NULL, y REAL NOT NULL, width REAL NOT NULL, height REAL NOT NULL, z_order INTEGER NOT NULL,
        png_blob BLOB NOT NULL, PRIMARY KEY (source, section_id, id)
    )
    """,
)
