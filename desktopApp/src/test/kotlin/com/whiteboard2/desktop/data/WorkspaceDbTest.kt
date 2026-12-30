package com.whiteboard2.desktop.data

import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun stroke(id: String) = WbStroke(id, "#000000", 4f, WbTool.PEN, listOf(WbPoint(1f, 1f), WbPoint(9f, 9f)))

internal fun hubChange(seq: Long, change: WbOpPayload) = SourceOpEnvelope(
    sourceSeq = seq, opId = "op-$seq", opType = SourceOpType.CHANGE, notebookId = "nb", createdAt = 1L, change = change,
)

/** The hub adds a problem to a note: change [seq] and the one after it. */
internal fun problemChanges(seq: Long, id: String, noteId: String, notebookId: String = "nb") = listOf(
    hubChange(seq, WbOpPayload.PutItem(Item(id = id, type = ItemType.PROBLEM, title = "Problem $id", body = "Prove it.", bodyHtml = "<p>Prove it.</p>", notebookId = notebookId))),
    hubChange(seq + 1, WbOpPayload.PutNoteItem(noteId, id, "i", updatedAt = 1)),
)

/** A database as the app before 2Sigma made it, with one stroke `ink` in the note `s1`. */
internal fun writeVersion1(file: Path) = DriverManager.getConnection("jdbc:sqlite:$file").use { conn ->
    conn.createStatement().use { st ->
        listOf(
            WhiteboardSchema.CREATE_NOTEBOOKS,
            WhiteboardSchema.CREATE_SOURCES,
            WhiteboardSchema.CREATE_APP_META,
            """
            CREATE TABLE sections (
                source TEXT NOT NULL DEFAULT 'local', id TEXT NOT NULL, notebook_id TEXT NOT NULL, name TEXT NOT NULL,
                active_page INTEGER NOT NULL DEFAULT 0, portrait_sheet_height REAL NOT NULL DEFAULT 1216.0,
                sort_order INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY (source, id)
            )
            """,
            """
            CREATE TABLE pages (
                source TEXT NOT NULL DEFAULT 'local', section_id TEXT NOT NULL, page_index INTEGER NOT NULL, id TEXT NOT NULL,
                background TEXT NOT NULL DEFAULT 'dots', PRIMARY KEY (source, section_id, page_index)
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
            "INSERT INTO notebooks(id, name, color, updated_at) VALUES ('nb', 'Old', '#ffffff', 1)",
            "INSERT INTO sections(id, notebook_id, name, updated_at) VALUES ('s1', 'nb', 'Limits', 1)",
            "INSERT INTO pages(section_id, page_index, id) VALUES ('s1', 0, 'page-1')",
            """INSERT INTO strokes(section_id, page_id, id, z_order, tool, color, size, shape_points_json)
               VALUES ('s1', 'page-1', 'ink', 0, 'line', '#000000', 1, '[{"x":1,"y":1},{"x":9,"y":9}]')""",
        ).forEach { st.execute(it) }
    }
}

/** Turns the notes in [file] into those of version 3, in which items had no notebook. */
private fun makeVersion3(file: Path) = DriverManager.getConnection("jdbc:sqlite:$file").use { conn ->
    conn.createStatement().use { st ->
        listOf(
            "PRAGMA foreign_keys = OFF",
            "PRAGMA legacy_alter_table = ON",
            """
            CREATE TABLE old_items (source TEXT NOT NULL DEFAULT 'local', id TEXT NOT NULL,
                type TEXT NOT NULL REFERENCES item_types(name), PRIMARY KEY (source, id))
            """,
            "INSERT INTO old_items SELECT source, id, type FROM items",
            "DROP TABLE items",
            "ALTER TABLE old_items RENAME TO items",
            "PRAGMA user_version = 3",
            "PRAGMA journal_mode = DELETE",
        ).forEach { st.execute(it) }
    }
}

class WorkspaceDbTest {
    private fun strokes(db: WorkspaceDb, docId: String) = db.document(docId)!!.pages.flatMap { it.strokes }.map { it.id }

    private fun newerDatabase(dir: Path): ByteArray {
        val file = dir.resolve("newer.db")
        DriverManager.getConnection("jdbc:sqlite:$file").use { conn ->
            conn.createStatement().use {
                it.execute("CREATE TABLE notebooks(id TEXT)")
                it.execute("PRAGMA user_version = ${WhiteboardSchema.DB_VERSION + 1}")
            }
        }
        return Files.readAllBytes(file)
    }

    @Test
    fun `notes of version 3 can be read as they are, and are copied before they are converted`(@TempDir root: Path) {
        val file = root.resolve("local.db")
        DesktopWhiteboardStore(root).local.use { db ->
            val open = db.manifest()
            db.applySourceOps(problemChanges(1, "p1", open.activeNoteId, open.activeNotebookId))
        }
        makeVersion3(file)
        val before = Files.readAllBytes(file)
        fun problems(db: WorkspaceDb) = db.manifest().notebooks.single().problems.map { it.id }
        WorkspaceDb(file, readOnly = true).use { assertEquals(listOf("p1"), problems(it)) }
        assertContentEquals(before, Files.readAllBytes(file))

        DesktopWhiteboardStore(root).local.use { assertEquals(listOf("p1"), problems(it)) }
        assertTrue(Files.exists(root.resolve("local.db.v3")))
    }

    @Test
    fun `the old local database is converted with its ink and a copy of it stays`(@TempDir root: Path) {
        writeVersion1(root.resolve("local.db"))
        val store = DesktopWhiteboardStore(root)
        assertEquals("Limits", store.local.manifest().notebooks.single().notes.single().name)
        assertEquals(listOf("ink"), strokes(store.local, "s1"))
        store.local.close()

        DriverManager.getConnection("jdbc:sqlite:${root.resolve("local.db.v1")}").use { conn ->
            conn.createStatement().use { st ->
                assertEquals("ink", st.executeQuery("SELECT id FROM strokes WHERE section_id = 's1'").apply { next() }.getString(1))
            }
        }
        val again = DesktopWhiteboardStore(root)
        assertEquals(listOf("ink"), strokes(again.local, "s1"))
        again.local.close()
    }

    @Test
    fun `reading an old database doesn't change it`(@TempDir root: Path) {
        val file = root.resolve("local.db")
        writeVersion1(file)
        val before = Files.readAllBytes(file)
        DesktopWhiteboardStore.openReadOnly(root).use { store ->
            assertEquals(listOf("ink"), strokes(store.local!!, "s1"))
            assertThrows<IllegalStateException> { store.local.apply(WbOpPayload.DeleteNote("s1", 1L)) }
        }
        assertContentEquals(before, Files.readAllBytes(file))
        assertEquals(listOf("local.db"), Files.list(root).use { files -> files.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `a tablet's database replaces the mirror, but one that can't be read leaves it alone`(@TempDir root: Path, @TempDir other: Path) {
        val store = DesktopWhiteboardStore(root)
        val old = other.resolve("tablet.db")
        writeVersion1(old)
        store.replaceDeviceDatabase("tab", "My tablet", Files.readAllBytes(old))
        assertEquals(listOf("ink"), strokes(store.device!!, "s1"))

        val newer = assertFailsWith<UnsupportedDatabaseException> { store.replaceDeviceDatabase("tab", "My tablet", newerDatabase(other)) }
        assertTrue("newer version" in newer.message!!)
        assertFailsWith<Exception> { store.replaceDeviceDatabase("tab", "My tablet", ByteArray(9000) { it.toByte() }) }
        assertFailsWith<Exception> { store.replaceDeviceDatabase("other", "Another", "nope".encodeToByteArray()) }

        assertEquals(listOf("ink"), strokes(store.device!!, "s1"))
        store.device!!.apply(WbOpPayload.AddStrokes(store.device!!.pageId("s1", 0)!!, listOf(stroke("new"))))
        assertEquals(listOf("ink", "new"), strokes(store.device!!, "s1"))
        assertEquals("My tablet", store.deviceLabel)
        assertEquals(listOf("tab.db"), Files.list(root.resolve("devices")).use { files ->
            files.map { it.fileName.toString() }.filter { !it.endsWith("-wal") && !it.endsWith("-shm") }.toList()
        })
        store.device!!.close()
        store.local.close()
    }

    @Test
    fun `an op that fails leaves nothing of its batch`(@TempDir dir: Path) {
        WorkspaceDb(dir.resolve("m.db")).use { db ->
            db.seedIfEmpty()
            val note = db.manifest().activeNoteId
            val page = db.pageId(note, 0)!!
            assertFailsWith<Exception> {
                db.apply(WbOpPayload.AddStrokes(page, listOf(stroke("a"))), WbOpPayload.AddStrokes("no-such-page", listOf(stroke("b"))))
            }
            assertEquals(emptyList(), strokes(db, note))
            assertNull(db.pageId("no-such-note", 0))
            assertNull(db.document("no-such-note"))
        }
    }

    @Test
    fun `what the hub adds to an unknown note waits for that note`(@TempDir dir: Path) {
        WorkspaceDb(dir.resolve("m.db")).use { db ->
            db.createNotebook("nb", "Analysis", "#000000")
            db.createNote("quiz", "nb", "Quiz", NoteType.QUIZ)
            val ops = problemChanges(1, "p1", "quiz") + problemChanges(3, "p2", "later") + problemChanges(5, "p3", "quiz")
            val waiting = db.applySourceOps(ops)
            assertEquals(listOf(4L, 5L, 6L), waiting.map { it.sourceSeq })
            db.createNote("later", "nb", "Later")
            assertEquals(emptyList(), db.applySourceOps(waiting))
            assertEquals(listOf(listOf("p1", "p3"), listOf("p2")), db.manifest().notebooks.single().notes.map { n -> n.items.map { it.id } })

            val page = db.pageId("p1", 0)!!
            db.apply(WbOpPayload.AddStrokes(page, listOf(stroke("work"))))
            db.applySourceOps(listOf(ops.first()))
            assertEquals(listOf("work"), strokes(db, "p1"))
        }
    }
}
