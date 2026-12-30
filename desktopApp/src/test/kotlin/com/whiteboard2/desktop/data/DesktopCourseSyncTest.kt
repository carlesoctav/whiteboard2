package com.whiteboard2.desktop.data

import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.VaultOpEnvelope
import com.whiteboard2.sync.wire.WbOpPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.test.assertEquals

class DesktopCourseSyncTest {
    private fun WorkspaceDb.apply(vararg ops: WbOpPayload) = applyVaultOps(
        ops.mapIndexed { i, op ->
            VaultOpEnvelope(i + 1L, "op-$i", "tablet", 1L, "op", InternetSyncJson.encodeToString(WbOpPayload.serializer(), op), 1L)
        },
    ) { null }

    private fun attach(sha: String, name: String, kind: String, externalId: String = "") = SourceOpEnvelope(
        sourceSeq = 1L, opId = "s-$sha", opType = SourceOpType.ATTACH_SOURCE, notebookId = "nb", sha256 = sha,
        filename = name, kind = kind, externalSourceId = externalId, createdAt = 5L,
    )

    @Test
    fun `course fields round trip and changing a note keeps its pages`(@TempDir dir: Path) {
        WorkspaceDb(dir.resolve("m.db"), WhiteboardSchema.SOURCE_LOCAL).use { db ->
            val notebook = WbOpPayload.UpsertNotebook(id = "nb", name = "N", color = "#000000", updatedAt = 1L)
            db.apply(
                notebook,
                WbOpPayload.UpsertSection("sec", "nb", "S", updatedAt = 1L),
                WbOpPayload.UpsertPage("sec", 0, "p0", problemId = "a", scratch = 2),
                WbOpPayload.AddStrokes("sec", "p0", listOf(WbStroke("s", "#000000", 4f, WbTool.PEN, listOf(WbPoint(1f, 1f), WbPoint(9f, 9f))))),
            )
            db.apply(notebook, WbOpPayload.UpsertSection("sec", "nb", "S", updatedAt = 2L, tag = NoteTag.QUIZ, courseRef = "course/c/x"))
            val section = db.manifest().notebooks.single().sections.single()
            assertEquals(NoteTag.QUIZ to "course/c/x", section.tag to section.courseRef)
            val page = db.document("sec").pages.single()
            assertEquals("a" to 2, page.problemId to page.scratch)
            assertEquals(1, page.strokes.size)
        }
    }

    @Test
    fun `a new course blob replaces the old one and never becomes the active source`(@TempDir dir: Path) {
        WorkspaceDb(dir.resolve("m.db"), WhiteboardSchema.SOURCE_LOCAL).use { db ->
            db.apply(
                WbOpPayload.UpsertNotebook(id = "nb", name = "N", color = "#000000", updatedAt = 1L),
                WbOpPayload.UpsertSection("sec", "nb", "S", updatedAt = 1L),
            )
            fun live() = db.manifest().notebooks.single().sources.map { it.name }
            db.applySourceOps(listOf(attach("1", "v1", "course_chapter", "course/c/x"), attach("2", "v2", "course_chapter", "course/c/x")))
            assertEquals(listOf("v2"), live())
            assertEquals("", db.manifest().notebooks.single().activeSourceSha256)
            db.applySourceOps(listOf(attach("1", "v1", "course_chapter", "course/c/x")))
            assertEquals(listOf("v1"), live())
            db.applySourceOps(listOf(attach("3", "a.pdf", "pdf", "same"), attach("4", "b.pdf", "pdf", "same")))
            assertEquals(setOf("v1", "a.pdf", "b.pdf"), live().toSet())
            assertEquals("3", db.manifest().notebooks.single().activeSourceSha256)
        }
    }

    @Test
    fun `a read-only mirror without the course columns can be read`(@TempDir dir: Path) {
        val file = dir.resolve("old.db")
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { st ->
                WhiteboardSchema.ALL_DDL.forEach(st::execute)
                listOf("sections" to "tag", "sections" to "course_ref", "pages" to "problem_id", "pages" to "scratch")
                    .forEach { (table, column) -> st.execute("ALTER TABLE $table DROP COLUMN $column") }
                st.execute("INSERT INTO notebooks(id, name, color, updated_at) VALUES ('nb', 'Old', '#000000', 1)")
                st.execute("INSERT INTO sections(id, notebook_id, name, updated_at) VALUES ('sec', 'nb', 'S', 1)")
                st.execute("INSERT INTO pages(section_id, page_index, id) VALUES ('sec', 0, 'p0')")
            }
        }
        WorkspaceDb(file, WhiteboardSchema.SOURCE_LOCAL, readOnly = true).use { db ->
            assertEquals("", db.manifest().notebooks.single().sections.single().tag)
            assertEquals(0, db.document("sec").pages.single().scratch)
        }
    }
}
