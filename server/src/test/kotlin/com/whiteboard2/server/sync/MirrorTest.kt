package com.whiteboard2.server.sync

import com.whiteboard2.db.JdbcSqlDb
import com.whiteboard2.db.SqlDb
import com.whiteboard2.db.WbOpApplier
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Verdict
import com.whiteboard2.model.firstPageId
import com.whiteboard2.server.TestVault
import com.whiteboard2.server.lineStroke
import com.whiteboard2.server.testConfig
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.synccore.SyncException
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MirrorTest {
    @TempDir
    lateinit var dir: File
    private lateinit var service: SyncService
    private lateinit var vault: TestVault

    @BeforeTest
    fun open() {
        service = SyncService.open(testConfig(File(dir, "data")))
        vault = TestVault(service)
    }

    @AfterTest
    fun close() = service.close()

    private val mirrorFile get() = service.mirrorAccess.mirrorDbFile(vault.vaultId)!!

    private fun database(file: File, fill: (SqlDb) -> Unit): File {
        file.parentFile.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { it.execute("PRAGMA foreign_keys=ON") }
            JdbcSqlDb(conn).transaction(fill)
        }
        return file
    }

    /** The tablet's own database. */
    private fun tablet(vararg ops: WbOpPayload) = database(File.createTempFile("tablet", ".db", dir).also { it.delete() }) { db ->
        WhiteboardSchema.ensureUpToDate(db)
        ops.forEach(WbOpApplier(db)::apply)
    }

    private fun publish(baseline: File) =
        service.projector.publishBaseline(vault.vaultId, vault.epoch, baseline, service.store.getVault(vault.vaultId).headSeq)

    private fun problem(id: String, body: String = "Show it.", at: Long = 5) = Item(
        id, ItemType.PROBLEM, "Problem $id", body, "<p>$body</p>", solution = "Clear.", solutionHtml = "<p>Clear.</p>", createdAt = at, updatedAt = at,
        notebookId = "nb",
    )

    private fun placed(item: Item, note: String): Array<WbOpPayload> =
        arrayOf(WbOpPayload.PutItem(item), WbOpPayload.PutNoteItem(note, item.id, "i", item.updatedAt))

    private fun hub(vararg ops: WbOpPayload) = service.projector.change(vault.vaultId, "nb") { ops.toList() }

    private fun strokes(doc: String) = vault.read { r -> r.document(doc)!!.pages.map { page -> page.strokes.map { it.id } } }

    private fun noteNames() = vault.read { r -> r.manifest().notebooks.flatMap { nb -> nb.notes.map { it.name } } }

    private fun versionOne(db: SqlDb) {
        WhiteboardSchema.run { listOf(CREATE_NOTEBOOKS, CREATE_SOURCES, CREATE_APP_META) }.forEach { db.exec(it) }
        db.exec("CREATE TABLE sections (source TEXT NOT NULL DEFAULT 'local', id TEXT NOT NULL, notebook_id TEXT NOT NULL, name TEXT NOT NULL, active_page INTEGER NOT NULL DEFAULT 0, portrait_sheet_height REAL NOT NULL DEFAULT 1216.0, sort_order INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, tag TEXT NOT NULL DEFAULT '', course_ref TEXT NOT NULL DEFAULT '', PRIMARY KEY (source, id), FOREIGN KEY (source, notebook_id) REFERENCES notebooks(source, id) ON DELETE CASCADE)")
        db.exec("CREATE TABLE pages (source TEXT NOT NULL DEFAULT 'local', section_id TEXT NOT NULL, page_index INTEGER NOT NULL, id TEXT NOT NULL, background TEXT NOT NULL DEFAULT 'dots', PRIMARY KEY (source, section_id, page_index), FOREIGN KEY (source, section_id) REFERENCES sections(source, id) ON DELETE CASCADE)")
        db.exec("CREATE TABLE strokes (source TEXT NOT NULL DEFAULT 'local', section_id TEXT NOT NULL, page_id TEXT NOT NULL, id TEXT NOT NULL, z_order INTEGER NOT NULL, tool TEXT NOT NULL, color TEXT NOT NULL, size REAL NOT NULL, inputs_blob BLOB, shape_points_json TEXT, PRIMARY KEY (source, section_id, id))")
        db.exec("CREATE TABLE page_images (source TEXT NOT NULL DEFAULT 'local', section_id TEXT NOT NULL, page_id TEXT NOT NULL, id TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL, width REAL NOT NULL, height REAL NOT NULL, z_order INTEGER NOT NULL, png_blob BLOB NOT NULL, PRIMARY KEY (source, section_id, id))")
        db.exec("INSERT INTO notebooks(id, name, color, updated_at) VALUES ('nb', 'Analysis', '#fff', 1)")
        db.exec("INSERT INTO sources(notebook_id, sha256, name, kind) VALUES ('nb', 'c', 'Chapter', 'course_chapter')")
        for (section in listOf("s1", "s2")) {
            db.exec("INSERT INTO sections(id, notebook_id, name, updated_at, sort_order) VALUES (?, 'nb', ?, 1, ?)", section, "Note $section", section.last().digitToInt())
            db.exec("INSERT INTO pages(section_id, page_index, id) VALUES (?, 0, 'page-1')", section)
            db.exec("INSERT INTO strokes(section_id, page_id, id, z_order, tool, color, size) VALUES (?, 'page-1', ?, 0, 'line', '#000', 1)", section, "ink-$section")
        }
        db.exec("INSERT INTO app_meta VALUES ('active_section_id', 's2')")
    }

    @Test
    fun `an old mirror is moved to the new tables and goes on`() {
        database(File(service.config.vaultsDir, "${vault.vaultId}/epoch-1.sqlite"), ::versionOne)
        assertEquals(listOf("Note s1", "Note s2"), noteNames())
        assertEquals("s2", vault.read { it.manifest().activeNoteId })
        assertTrue(vault.read { it.manifest() }.notebooks.single().sources.isEmpty(), "the course chapter isn't shown")
        // An op that the old app had stored before it was updated.
        vault.pushJson(
            """{"op":"upsert_page","section_id":"s1","page_index":1,"page_id":"page-x","background":"grid","problem_id":"","scratch":0}""",
            """{"op":"add_strokes","section_id":"s1","page_id":"page-x","strokes":[{"id":"new","color":"#000","size":1,"tool":"line","points":[]}]}""",
            """{"op":"upsert_source","notebook_id":"nb","source":{"sha256":"k","name":"check","kind":"course_check"}}""",
        )
        assertEquals(listOf(listOf("ink-s1"), listOf("new")), strokes("s1"))
        assertEquals(listOf(listOf("ink-s2")), strokes("s2"))
    }

    @Test
    fun `the log of the old app gives the right notes`() {
        vault.pushJson(
            """{"op":"upsert_notebook","id":"nb","name":"Analysis","updated_at":1}""",
            """{"op":"upsert_section","id":"s","notebook_id":"nb","name":"Chapter 1","updated_at":1}""",
            """{"op":"upsert_page","section_id":"s","page_index":0,"page_id":"page-1"}""",
            """{"op":"upsert_page","section_id":"s","page_index":1,"page_id":"page-b"}""",
            """{"op":"upsert_page","section_id":"s","page_index":2,"page_id":"page-c"}""",
            """{"op":"add_strokes","section_id":"s","page_id":"page-c","strokes":[{"id":"c","color":"#000","size":1,"tool":"line","points":[]}]}""",
            """{"op":"delete_page","section_id":"s","page_index":1,"deleted_at":7}""",
            """{"op":"upsert_section","id":"q","notebook_id":"nb","name":"Quiz","updated_at":2,"tag":"quiz","course_ref":"course/a/b"}""",
            """{"op":"set_active_state","active_section_id":"s","section_id":"s","active_page":1}""",
            applyToMirror = false,
        )
        // The mirror files are gone: the next op builds a new one from the log.
        vault.push(WbOpPayload.SetActiveState(theme = "dark"))
        assertEquals(listOf("s/page-1", "s/page-c"), vault.read { r -> r.document("s")!!.pages.map { it.id } })
        assertEquals(listOf(emptyList(), listOf("c")), strokes("s"))
        val notes = vault.read { it.manifest() }.notebooks.single().notes
        assertEquals(listOf("s" to NoteType.NOTE, "q" to NoteType.QUIZ), notes.map { it.id to it.type }.sortedByDescending { it.first })
    }

    @Test
    fun `a baseline brings problems, their pages and deleted pages`() {
        val baseline = tablet(
            WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1),
            WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1),
            WbOpPayload.UpsertPage("gone", 1, noteId = "n"),
            WbOpPayload.AddStrokes("gone", listOf(lineStroke("old ink"))),
            WbOpPayload.DeletePage("gone", 9),
            WbOpPayload.UpsertPage("n2", 1, noteId = "n"),
            WbOpPayload.AddStrokes("n2", listOf(lineStroke("note ink"))),
            *placed(problem("p"), "n"),
            WbOpPayload.UpsertPage("p2", 1, problemId = "p"),
            WbOpPayload.AddStrokes("p2", listOf(lineStroke("work"))),
            WbOpPayload.AddMark(Mark("m", "p", Verdict.PARTIAL, "Look again.", createdAt = 20)),
        )
        publish(baseline)
        assertEquals(listOf(emptyList(), listOf("note ink")), strokes("n"))
        assertEquals(listOf(emptyList(), listOf("work")), strokes("p"))
        assertEquals("gone" to 1, vault.read { it.deletedPages("n") }.single().let { it.id to it.strokeCount })
        assertEquals(Verdict.PARTIAL, vault.read { it.item("p") }!!.marks.single().verdict)

        vault.push(WbOpPayload.RestorePage("gone"))
        assertEquals(listOf(emptyList(), listOf("old ink"), listOf("note ink")), strokes("n"))
    }

    @Test
    fun `the same as ops, deleted pages first`() {
        vault.push(
            WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1),
            WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1),
            *placed(problem("p"), "n"),
        )
        for ((note, problem, doc) in listOf(Triple("n", null, "n"), Triple(null, "p", "p"))) {
            val first = firstPageId(doc)
            vault.push(
                WbOpPayload.UpsertPage("$doc-gone", 1, note, problem),
                WbOpPayload.AddStrokes("$doc-gone", listOf(lineStroke("gone ink"))),
                WbOpPayload.DeletePage("$doc-gone", 9),
                WbOpPayload.UpsertPage(first, 0, note, problem),
                WbOpPayload.AddStrokes(first, listOf(lineStroke("a"))),
                WbOpPayload.UpsertPage("$doc-2", 1, note, problem),
                WbOpPayload.AddStrokes("$doc-2", listOf(lineStroke("b"))),
            )
            assertEquals(listOf(listOf("a"), listOf("b")), strokes(doc))
            assertEquals(1, vault.read { it.deletedPages(doc) }.single().strokeCount)
        }
    }

    @Test
    fun `an old baseline is moved and gets what the hub added`() {
        publish(tablet(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1)))
        hub(WbOpPayload.UpsertNote("quiz", "nb", "Quiz 1", NoteType.QUIZ, updatedAt = 3), *placed(problem("p"), "quiz"))
        publish(database(File(dir, "v1.db"), ::versionOne))
        assertEquals(setOf("Note s1", "Note s2", "Quiz 1"), noteNames().toSet())
        assertEquals("Problem p", vault.read { it.itemsOf("quiz") }.single().title)
        assertEquals(listOf(listOf("ink-s1")), strokes("s1"))
    }

    @Test
    fun `a baseline keeps the writer's own changes to what the hub added`() {
        publish(tablet(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1)))
        service.projector.appendCreateNotebookSourceOp(vault.vaultId, "nb-gone", "Deleted later", "#fff")
        hub(
            WbOpPayload.UpsertNote("quiz", "nb", "Quiz 1", NoteType.QUIZ, updatedAt = 3),
            WbOpPayload.UpsertNote("gone", "nb", "Deleted later", NoteType.QUIZ, updatedAt = 3),
            WbOpPayload.UpsertNote("in-gone", "nb-gone", "Deleted later", updatedAt = 3),
            *placed(problem("p", "First"), "quiz"),
            *placed(problem("in-gone-note"), "gone"),
        )
        hub(*placed(problem("p", "Second", at = 6), "quiz"))
        Thread.sleep(5)
        vault.push(WbOpPayload.DeleteNote("gone", 9), WbOpPayload.DeleteNotebook("nb-gone", 9))
        publish(
            tablet(
                WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1),
                WbOpPayload.UpsertNote("quiz", "nb", "My own name", NoteType.QUIZ, activePage = 0, updatedAt = 8),
                *placed(problem("p", "First"), "quiz"),
                WbOpPayload.AddStrokes(firstPageId("p"), listOf(lineStroke("work"))),
            ),
        )
        assertEquals(listOf("My own name"), noteNames())
        assertEquals("Second", vault.read { it.item("p") }!!.body, "the tablet didn't have the last change yet")
        assertEquals(listOf(listOf("work")), strokes("p"))
    }

    @Test
    fun `what the tablet sends while its baseline uploads isn't lost`() {
        val baseline = tablet(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1), WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1))
        val baseSeq = service.store.getVault(vault.vaultId).headSeq
        // The mirror doesn't know the page yet, so this op can't be applied before the baseline is there.
        vault.push(WbOpPayload.AddStrokes(firstPageId("n"), listOf(lineStroke("early"))))
        service.projector.publishBaseline(vault.vaultId, vault.epoch, baseline, baseSeq)
        assertEquals(listOf(listOf("early")), strokes("n"))
    }

    @Test
    fun `a broken baseline leaves the mirror as it was`() {
        publish(tablet(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1), WbOpPayload.UpsertNote("n", "nb", "Kept", updatedAt = 1)))
        val broken = tablet(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1)).apply {
            writeBytes(readBytes().also { it.fill(0x55, 100, it.size) })
        }
        assertFailsWith<Exception> { publish(broken) }
        assertFailsWith<SyncException> { publish(File(dir, "text").apply { writeText("not a database, but long enough") }) }
        assertEquals(listOf("Kept"), noteNames())
        assertEquals(listOf(mirrorFile.name), mirrorFile.parentFile.list()!!.filterNot { it.endsWith("-wal") || it.endsWith("-shm") })
    }

    @Test
    fun `one op that can't be applied doesn't hold up the others`() {
        vault.push(
            WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1),
            WbOpPayload.UpsertNote("lost", "no-such-notebook", "Lost", updatedAt = 1),
            WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1),
        )
        vault.pushJson("""{"op":"something_newer","id":"x"}""", """{"op":"upsert_note","id":"n","notebook_id":"nb","name":"Renamed","updated_at":2}""")
        assertEquals(listOf("Renamed"), noteNames())
    }

    @Test
    fun `the mirror reads what it missed from the log`() {
        vault.push(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1))
        vault.push(WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1), applyToMirror = false)
        vault.push(WbOpPayload.AddStrokes(firstPageId("n"), listOf(lineStroke("a"))))
        assertEquals(listOf(listOf("a")), strokes("n"))

        vault.push(WbOpPayload.AddStrokes(firstPageId("n"), listOf(lineStroke("b"))), applyToMirror = false)
        val snapshot = service.projector.createConsistentSnapshot(vault.vaultId)
        assertEquals(4, snapshot.syncSeq)
        val copy = File(dir, "copy.db").apply { writeBytes(snapshot.bytes) }
        database(copy) { db -> assertEquals(2, db.query("SELECT id FROM strokes") { it.string(0) }.size, "the copy has all that its number says") }
    }

    @Test
    fun `a new writer starts with all notes, also those still in the WAL`() {
        vault.push(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1))
        // An open reader keeps SQLite from moving the WAL into the file.
        service.mirrorAccess.openReadOnlyConnection(vault.vaultId).use { reader ->
            reader.createStatement().executeQuery("SELECT * FROM notebooks").use {
                vault.push(WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1), WbOpPayload.AddStrokes(firstPageId("n"), listOf(lineStroke("a"))))
                service.projector.carryForwardMirrorOnEpochBump(vault.vaultId, 2)
            }
        }
        database(File(mirrorFile.parentFile, "epoch-2.sqlite")) { db ->
            assertEquals(listOf("a"), db.query("SELECT id FROM strokes") { it.string(0) })
        }
    }

    @Test
    fun `the hub's changes reach the mirror and the log together, or neither`() {
        vault.push(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1), WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1))
        hub(*placed(problem("p"), "n"))
        assertNotNull(vault.read { it.item("p") })
        val sent = service.store.pullSourceOps(vault.vaultId, 0, 10).ops.first()
        val op = InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), sent.payloadJson)
        assertEquals(SourceOpType.CHANGE to WbOpPayload.PutItem(problem("p")), op.opType to op.change)

        assertFailsWith<SyncException> { hub(*placed(problem("q"), "n"), *placed(problem("r"), "no-note")) }
        assertFailsWith<IllegalArgumentException> { hub(WbOpPayload.ClearPage(firstPageId("n"), 1)) }
        assertFailsWith<IllegalArgumentException> { hub(WbOpPayload.DeleteNote("n", 1)) }
        assertFailsWith<SyncException> { service.projector.appendAttachSourceOp(vault.vaultId, "no-notebook", "a".repeat(64), "x.pdf", 1) }
        assertNull(vault.read { it.item("q") })
        assertEquals(2, service.store.pullSourceOps(vault.vaultId, 0, 10).ops.size)
    }

    @Test
    fun `an older copy from the tablet doesn't undo a newer change of the hub`() {
        vault.push(WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1), WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1))
        hub(*placed(problem("p", "First", at = 5), "n"))
        hub(*placed(problem("p", "Second", at = 6), "n"))
        vault.push(*placed(problem("p", "First", at = 5), "n"))
        assertEquals("Second", vault.read { it.item("p") }!!.body)
    }

    @Test
    fun `historical hub ops pulled from zero and echoed back stay idempotent without duplicates or resurrection`() {
        // Seed hub ops before a new tablet claims setup and keeps lastSourceSeq = 0.
        val pdfSha = "b".repeat(64)
        service.projector.appendCreateNotebookSourceOp(vault.vaultId, "nb-ai", "Topology", "#34D399")
        service.projector.appendAttachSourceOp(vault.vaultId, "nb-ai", pdfSha, "munkres.pdf", 500)
        val quiz = WbOpPayload.UpsertNote("note-q1", "nb-ai", "Quiz 1", NoteType.QUIZ, updatedAt = 10)
        val p1v1 = problem("p1", "Original", at = 20).copy(notebookId = "nb-ai")
        val p1v2 = p1v1.copy(body = "Edited", updatedAt = 30)
        val exp = Item("e1", ItemType.EXPLANATION, "Note E1", "Recall open sets.", createdAt = 40, updatedAt = 40, notebookId = "nb-ai")
        val mark = Mark("m1", "p1", Verdict.CORRECT, "Nice proof.", createdAt = 50)
        val places = arrayOf(WbOpPayload.PutNoteItem("note-q1", "p1", "i", 20), WbOpPayload.PutNoteItem("note-q1", "e1", "j", 40))
        service.projector.change(vault.vaultId, "nb-ai") {
            listOf(
                quiz,
                WbOpPayload.PutItem(p1v1),
                WbOpPayload.PutItem(p1v2),
                WbOpPayload.PutItem(exp),
                *places,
                WbOpPayload.DeleteItem("e1", 60),
                WbOpPayload.AddMark(mark),
                WbOpPayload.UnlockSolution("p1", 70),
            )
        }

        // New tablet publishes its own baseline (without the hub's notebook/items), then pulls from sourceSeq = 0.
        val baseline = tablet(
            WbOpPayload.UpsertNotebook("nb-default", "Quick Notes", updatedAt = 1),
            WbOpPayload.UpsertNote("sec-quick-notes", "nb-default", "Notes", updatedAt = 1),
        )
        publish(baseline)

        val pulled = service.store.pullSourceOps(vault.vaultId, 0, 100).ops.map {
            InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), it.payloadJson)
        }
        assertEquals(11, pulled.size)

        // Simulate AndroidWhiteboardStore.applyHub echoing every historical source op back as writer tail ops.
        // Push the PutItem(exp) before DeleteItem(exp) in a separate batch to prove a hub-deleted item is never resurrected.
        vault.push(
            WbOpPayload.UpsertNotebook("nb-ai", "Topology", "#34D399", origin = "mcp", updatedAt = 10),
            WbOpPayload.UpsertNote(WbOpApplier.hubNoteId("nb-ai"), "nb-ai", "Notes", updatedAt = 10),
            WbOpPayload.UpsertSource("nb-ai", com.whiteboard2.model.Source(pdfSha, "munkres.pdf", "pdf", 500, origin = "mcp")),
            WbOpPayload.SetActiveSource("nb-ai", pdfSha, 10),
            quiz,
            WbOpPayload.PutItem(p1v1),
            WbOpPayload.PutItem(p1v2),
            WbOpPayload.PutItem(exp),
            *places,
        )
        // Even before DeleteItem is echoed, e1 must remain deleted in the mirror.
        assertNull(vault.read { it.item("e1") })

        vault.push(
            WbOpPayload.DeleteItem("e1", 60),
            WbOpPayload.AddMark(mark),
            WbOpPayload.UnlockSolution("p1", 70),
        )

        // Verify exact row counts (no duplicates) and preserved state.
        service.mirrorAccess.openReadOnlyConnection(vault.vaultId).use { conn ->
            val db = JdbcSqlDb(conn)
            fun count(table: String) = db.query("SELECT COUNT(*) FROM $table") { it.int(0) }.single()
            assertEquals(2, count("notebooks"))
            assertEquals(3, count("notes"))
            assertEquals(1, count("sources"))
            assertEquals(2, count("items"))
            assertEquals(1, count("problems"))
            assertEquals(1, count("marks"))
            assertEquals(4, count("pages")) // 3 notes + 1 problem
        }
        val itemP1 = vault.read { it.item("p1") }!!
        assertEquals("Edited", itemP1.body)
        assertEquals(70L, itemP1.solutionUnlockedAt)
        assertEquals(listOf("m1"), itemP1.marks.map { it.id })
        assertNull(vault.read { it.item("e1") })
    }

    @Test
    fun `ops present in both baseline snapshot and outbox tail stay idempotent`() {
        val page0 = firstPageId("n")
        val s0 = lineStroke("s0")
        val s1 = lineStroke("s1")
        val s2 = lineStroke("s2")

        // Tablet turns on recordOutboxOps before exporting baseline: these ops land in both baseline and tail.
        val baseline = tablet(
            WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1),
            WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 1),
            WbOpPayload.UpsertPage("p1", 1, noteId = "n"),
            WbOpPayload.UpsertPage("p2", 2, noteId = "n"),
            WbOpPayload.AddStrokes(page0, listOf(s0), startZOrder = 0),
            WbOpPayload.AddStrokes("p2", listOf(s1), startZOrder = 0),
            WbOpPayload.DeletePage("p1", 10),
        )
        publish(baseline)

        // Tail replays the overlapping ops plus a new stroke drawn during upload, and a RestorePage repeated twice.
        vault.push(
            WbOpPayload.AddStrokes(page0, listOf(s0), startZOrder = 0),
            WbOpPayload.AddStrokes("p2", listOf(s1), startZOrder = 0),
            WbOpPayload.DeletePage("p1", 10),
            WbOpPayload.AddStrokes("p2", listOf(s2), startZOrder = 1),
        )
        assertEquals(listOf(page0, "p2"), vault.read { r -> r.document("n")!!.pages.map { it.id } })
        assertEquals(listOf(listOf("s0"), listOf("s1", "s2")), strokes("n"))
        service.mirrorAccess.openReadOnlyConnection(vault.vaultId).use { conn ->
            val db = JdbcSqlDb(conn)
            val liveIndexes = db.query("SELECT id, page_index FROM pages WHERE note_id = 'n' AND deleted_at = 0 ORDER BY page_index") {
                it.string(0) to it.int(1)
            }
            assertEquals(listOf(page0 to 0, "p2" to 1), liveIndexes)
            assertEquals(3, db.query("SELECT COUNT(*) FROM strokes") { it.int(0) }.single())
        }

        // Restoring p1 twice (e.g. baseline + overlapping tail) leaves contiguous indexes 0, 1, 2.
        vault.push(WbOpPayload.RestorePage("p1"), WbOpPayload.RestorePage("p1"))
        service.mirrorAccess.openReadOnlyConnection(vault.vaultId).use { conn ->
            val db = JdbcSqlDb(conn)
            val liveIndexes = db.query("SELECT id, page_index FROM pages WHERE note_id = 'n' AND deleted_at = 0 ORDER BY page_index") {
                it.string(0) to it.int(1)
            }
            assertEquals(listOf(page0 to 0, "p1" to 1, "p2" to 2), liveIndexes)
        }
    }

    @Test
    fun `baseline with deleted pages followed by live note pages and deleted plus live problem pages`() {
        val noteFirst = firstPageId("n")
        val probFirst = firstPageId("p")
        val baseline = tablet(
            WbOpPayload.UpsertNotebook("nb", "Analysis", updatedAt = 1),
            WbOpPayload.UpsertNote("n", "nb", "Chapter 1", updatedAt = 100),
            WbOpPayload.AddStrokes(noteFirst, listOf(lineStroke("n-del-ink"))),
            WbOpPayload.UpsertPage("n-live-a", 1, noteId = "n"),
            WbOpPayload.AddStrokes("n-live-a", listOf(lineStroke("n-a-ink"))),
            WbOpPayload.UpsertPage("n-live-b", 2, noteId = "n"),
            WbOpPayload.AddStrokes("n-live-b", listOf(lineStroke("n-b-ink"))),
            WbOpPayload.DeletePage(noteFirst, 110),
            *placed(problem("p", at = 120), "n"),
            WbOpPayload.AddStrokes(probFirst, listOf(lineStroke("p-del-ink"))),
            WbOpPayload.UpsertPage("p-live-a", 1, problemId = "p"),
            WbOpPayload.AddStrokes("p-live-a", listOf(lineStroke("p-a-ink"))),
            WbOpPayload.UpsertPage("p-live-b", 2, problemId = "p"),
            WbOpPayload.DeletePage(probFirst, 130),
            WbOpPayload.SetActiveState(docId = "p", workedAt = 140),
        )
        publish(baseline)

        val manifest = vault.read { it.manifest() }
        val noteMeta = manifest.notebooks.single().notes.single()
        assertEquals(2, noteMeta.pageCount, "deleted pages and problem pages must not count toward note pageCount")
        val probMeta = noteMeta.items.single()
        assertEquals(1, probMeta.writtenPages, "deleted problem page must not count toward writtenPages")

        assertEquals(listOf("n-live-a", "n-live-b"), vault.read { r -> r.document("n")!!.pages.map { it.id } })
        assertEquals(listOf(listOf("n-a-ink"), listOf("n-b-ink")), strokes("n"))
        assertEquals(noteFirst to 1, vault.read { it.deletedPages("n") }.single().let { it.id to it.strokeCount })

        assertEquals(listOf("p-live-a", "p-live-b"), vault.read { r -> r.document("p")!!.pages.map { it.id } })
        assertEquals(listOf(listOf("p-a-ink"), emptyList()), strokes("p"))
        assertEquals(probFirst to 1, vault.read { it.deletedPages("p") }.single().let { it.id to it.strokeCount })

        val recentIds = vault.read { it.recentPages(10) }.map { it.pageId }.toSet()
        assertTrue(noteFirst !in recentIds && probFirst !in recentIds)
        assertTrue("n-live-a" in recentIds && "p-live-a" in recentIds)

        // Restoring both deleted pages puts them back at index 0 with ink intact and shifts live pages cleanly.
        vault.push(WbOpPayload.RestorePage(noteFirst), WbOpPayload.RestorePage(probFirst))
        assertEquals(listOf(noteFirst, "n-live-a", "n-live-b"), vault.read { r -> r.document("n")!!.pages.map { it.id } })
        assertEquals(listOf(listOf("n-del-ink"), listOf("n-a-ink"), listOf("n-b-ink")), strokes("n"))
        assertEquals(listOf(probFirst, "p-live-a", "p-live-b"), vault.read { r -> r.document("p")!!.pages.map { it.id } })
        assertEquals(listOf(listOf("p-del-ink"), listOf("p-a-ink"), emptyList()), strokes("p"))
    }

    /** Set WB_REAL_MIRROR to a copy of a mirror to try the move on real notes. */
    @Test
    fun `moves a real mirror`() {
        val original = File(System.getenv("WB_REAL_MIRROR") ?: return)
        original.copyTo(File(service.config.vaultsDir, "${vault.vaultId}/epoch-1.sqlite"))
        println(vault.read { r -> r.manifest().notebooks.map { nb -> nb.name to nb.notes.size } })
    }
}
