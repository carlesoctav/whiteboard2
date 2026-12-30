package com.whiteboard2.db

import com.whiteboard2.model.DEFAULT_NOTE_NAME
import com.whiteboard2.model.DEFAULT_PAPER_TEMPLATE
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.firstPageId
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.sync.wire.mayHubSend
import kotlin.io.encoding.Base64

/**
 * Writes ops to the database, the same way on every device. Applying an op twice changes nothing more,
 * because the server applies what the hub adds at once and again when the writer sends it.
 *
 * Rows that others point to are updated in place, never with INSERT OR REPLACE: that deletes the old row
 * first, and everything that belongs to it.
 */
class WbOpApplier(private val db: SqlDb, private val source: String = WhiteboardSchema.SOURCE_LOCAL) {

    fun apply(op: WbOpPayload) {
        when (op) {
            is WbOpPayload.UpsertNotebook -> upsertNotebook(op)
            is WbOpPayload.DeleteNotebook -> {
                val notes = db.query("SELECT id FROM notes WHERE source = ? AND notebook_id = ?", source, op.id) { it.string(0) }
                notes.forEach(::deleteNote)
                db.exec("DELETE FROM notebooks WHERE source = ? AND id = ?", source, op.id)
            }
            is WbOpPayload.UpsertNote -> upsertNote(op)
            is WbOpPayload.DeleteNote -> deleteNote(op.id)
            is WbOpPayload.UpsertItem -> upsertItem(op.item)
            is WbOpPayload.DeleteItem ->
                db.exec("UPDATE items SET deleted_at = ? WHERE source = ? AND id = ?", op.deletedAt.coerceAtLeast(1L), source, op.id)
            is WbOpPayload.AddMark -> db.exec(
                "INSERT OR REPLACE INTO marks(source, id, problem_id, verdict, feedback, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                source, op.mark.id, op.mark.problemId, op.mark.verdict.dbValue, op.mark.feedback, op.mark.createdAt,
            )
            is WbOpPayload.UnlockSolution -> db.exec(
                "UPDATE problems SET solution_unlocked_at = ? WHERE source = ? AND item_id = ? AND solution_unlocked_at = 0",
                op.unlockedAt.coerceAtLeast(1L), source, op.problemId,
            )
            is WbOpPayload.UpsertPage -> upsertPage(op)
            is WbOpPayload.DeletePage -> deletePage(op.pageId, op.deletedAt)
            is WbOpPayload.DeletePageAt -> db.stringOf(
                "SELECT id FROM pages WHERE source = ? AND note_id = ? AND page_index = ? AND deleted_at = 0",
                source, op.noteId, op.pageIndex,
            )?.let { deletePage(it, op.deletedAt) }
            is WbOpPayload.RestorePage -> restorePage(op.pageId)
            is WbOpPayload.ClearPage -> {
                db.exec("DELETE FROM strokes WHERE source = ? AND page_id = ?", source, op.pageId)
                db.exec("DELETE FROM page_images WHERE source = ? AND page_id = ?", source, op.pageId)
            }
            is WbOpPayload.AddStrokes -> addStrokes(op)
            is WbOpPayload.EraseStrokes -> op.strokeIds.forEach {
                db.exec("DELETE FROM strokes WHERE source = ? AND page_id = ? AND id = ?", source, op.pageId, it)
            }
            is WbOpPayload.UpsertPageImage -> db.exec(
                """
                INSERT OR REPLACE INTO page_images(
                    source, page_id, id, x, y, width, height, z_order, png_blob, image_sha256, deleted_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                source, op.pageId, op.image.id, op.image.x, op.image.y, op.image.width, op.image.height, op.zOrder,
                if (op.image.pngBase64.isEmpty()) ByteArray(0) else Base64.decode(op.image.pngBase64), op.image.imageSha256,
            )
            is WbOpPayload.UpdatePageImage -> db.exec(
                "UPDATE page_images SET x = ?, y = ?, width = ?, height = ? WHERE source = ? AND page_id = ? AND id = ?",
                op.x, op.y, op.width, op.height, source, op.pageId, op.imageId,
            )
            is WbOpPayload.DeletePageImage ->
                db.exec("DELETE FROM page_images WHERE source = ? AND page_id = ? AND id = ?", source, op.pageId, op.imageId)
            is WbOpPayload.UpsertSource -> upsertSource(op)
            is WbOpPayload.DeleteSource -> db.exec(
                "DELETE FROM sources WHERE source = ? AND notebook_id = ? AND sha256 = ?", source, op.notebookId, op.sha256,
            )
            is WbOpPayload.SetActiveSource -> db.exec(
                "UPDATE notebooks SET active_source_sha256 = ?, updated_at = ? WHERE source = ? AND id = ?",
                op.sha256, op.updatedAt, source, op.notebookId,
            )
            is WbOpPayload.UpdateSourceProgress -> db.exec(
                "UPDATE sources SET last_page = ?, recent_pages = ? WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                op.lastPage, WhiteboardSchema.encodeRecentPages(op.recentPages), source, op.notebookId, op.sha256,
            )
            is WbOpPayload.SetActiveState -> setActiveState(op)
        }
    }

    /** Applies what the hub added for the AI. */
    fun applyHub(op: SourceOpEnvelope) {
        when (op.opType) {
            SourceOpType.CREATE_NOTEBOOK -> createNotebook(op)
            SourceOpType.ATTACH_SOURCE -> attachSource(op)
            SourceOpType.CHANGE -> {
                val change = requireNotNull(op.change) { "The hub sent an empty change ${op.opId}" }
                require(mayHubSend(change)) { "The hub can't send ${change::class.simpleName}" }
                apply(change)
            }
        }
    }

    private fun createNotebook(op: SourceOpEnvelope) {
        if (db.exists("SELECT 1 FROM notebooks WHERE source = ? AND id = ?", source, op.notebookId)) return
        val order = db.intOf("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM notebooks WHERE source = ?", source)
        db.exec(
            "INSERT INTO notebooks(source, id, name, color, sort_order, updated_at, origin) VALUES (?, ?, ?, ?, ?, ?, ?)",
            source, op.notebookId, op.name, op.color, order, op.createdAt, op.origin,
        )
        apply(
            WbOpPayload.UpsertNote(
                id = hubNoteId(op.notebookId), notebookId = op.notebookId, name = DEFAULT_NOTE_NAME, updatedAt = op.createdAt,
            ),
        )
    }

    private fun attachSource(op: SourceOpEnvelope) {
        // The hub still has the chapters of the old AI courses in its log.
        if (op.kind in LEGACY_COURSE_KINDS) return
        val changed = db.exec(
            """
            UPDATE sources SET name = ?, kind = ?, page_count = ?, origin = ?, external_source_id = ?, external_url = ?, deleted_at = 0
            WHERE source = ? AND notebook_id = ? AND sha256 = ?
            """,
            op.filename, op.kind, op.pageCount, op.origin, op.externalSourceId, op.externalUrl, source, op.notebookId, op.sha256,
        )
        if (changed == 0) {
            db.exec(
                """
                INSERT INTO sources(
                    source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                    origin, external_source_id, external_url
                ) VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?)
                """,
                source, op.notebookId, op.sha256, op.filename, op.kind, op.pageCount, if (op.pageCount > 0) "0" else "",
                db.intOf("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM sources WHERE source = ? AND notebook_id = ?", source, op.notebookId),
                op.origin, op.externalSourceId, op.externalUrl,
            )
        }
        db.exec(
            """
            UPDATE notebooks SET updated_at = ?,
                active_source_sha256 = CASE WHEN active_source_sha256 = '' THEN ? ELSE active_source_sha256 END
            WHERE source = ? AND id = ?
            """,
            op.createdAt, op.sha256, source, op.notebookId,
        )
    }

    private fun upsertNotebook(op: WbOpPayload.UpsertNotebook) {
        val changed = db.exec(
            """
            UPDATE notebooks SET name = ?, color = ?, work_dir = ?, active_source_sha256 = ?, sort_order = ?, updated_at = ?,
                origin = ?, external_notebook_id = ?, external_synced_at = ?, deleted_at = 0
            WHERE source = ? AND id = ?
            """,
            op.name, op.color, op.workDir, op.activeSourceSha256, op.sortOrder, op.updatedAt,
            op.origin, op.externalNotebookId, op.externalSyncedAt, source, op.id,
        )
        if (changed > 0) return
        db.exec(
            """
            INSERT INTO notebooks(
                name, color, work_dir, active_source_sha256, sort_order, updated_at,
                origin, external_notebook_id, external_synced_at, source, id
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            op.name, op.color, op.workDir, op.activeSourceSha256, op.sortOrder, op.updatedAt,
            op.origin, op.externalNotebookId, op.externalSyncedAt, source, op.id,
        )
    }

    private fun upsertSource(op: WbOpPayload.UpsertSource) {
        val src = op.source
        if (src.kind in LEGACY_COURSE_KINDS) return
        db.exec(
            """
            INSERT OR REPLACE INTO sources(
                source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                origin, external_source_id, external_url, deleted_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
            """,
            source, op.notebookId, src.sha256, src.name, src.kind, src.pageCount, src.lastPage,
            WhiteboardSchema.encodeRecentPages(src.recentPages), src.sortOrder, src.origin, src.externalSourceId, src.externalUrl,
        )
    }

    private fun upsertNote(op: WbOpPayload.UpsertNote) {
        val changed = db.exec(
            """
            UPDATE notes SET notebook_id = ?, type = ?, name = ?, active_page = ?, portrait_sheet_height = ?, sort_order = ?,
                updated_at = ?, deleted_at = 0
            WHERE source = ? AND id = ?
            """,
            op.notebookId, op.type.dbValue, op.name, op.activePage, op.portraitSheetHeight, op.sortOrder, op.updatedAt, source, op.id,
        )
        if (changed > 0) return
        db.exec(
            """
            INSERT INTO notes(notebook_id, type, name, active_page, portrait_sheet_height, sort_order, updated_at, source, id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            op.notebookId, op.type.dbValue, op.name, op.activePage, op.portraitSheetHeight, op.sortOrder, op.updatedAt, source, op.id,
        )
        addFirstPage(noteId = op.id, problemId = null)
    }

    private fun deleteNote(id: String) {
        val pages = """
            SELECT id FROM pages WHERE source = ? AND (
                note_id = ? OR problem_id IN (SELECT id FROM items WHERE source = ? AND note_id = ?))
        """
        db.exec("DELETE FROM strokes WHERE source = ? AND page_id IN ($pages)", source, source, id, source, id)
        db.exec("DELETE FROM page_images WHERE source = ? AND page_id IN ($pages)", source, source, id, source, id)
        db.exec("DELETE FROM notes WHERE source = ? AND id = ?", source, id)
    }

    private fun upsertItem(item: Item) {
        val changed = db.exec(
            """
            UPDATE items SET note_id = ?, title = ?, body = ?, reference = ?, source_sha256 = ?, source_page = ?,
                position = ?, created_at = ?, updated_at = ?, deleted_at = 0
            WHERE source = ? AND id = ? AND type = ?
            """,
            item.noteId, item.title, item.body, item.reference, item.sourceSha256, item.sourcePage,
            item.position, item.createdAt, item.updatedAt, source, item.id, item.type.dbValue,
        )
        if (changed == 0) {
            db.exec(
                """
                INSERT INTO items(
                    note_id, title, body, reference, source_sha256, source_page, position, created_at, updated_at, source, id, type
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                item.noteId, item.title, item.body, item.reference, item.sourceSha256, item.sourcePage,
                item.position, item.createdAt, item.updatedAt, source, item.id, item.type.dbValue,
            )
        }
        if (item.type != ItemType.PROBLEM) return
        if (db.exec("UPDATE problems SET solution = ? WHERE source = ? AND item_id = ?", item.solution, source, item.id) == 0) {
            db.exec(
                "INSERT INTO problems(source, item_id, solution, solution_unlocked_at) VALUES (?, ?, ?, ?)",
                source, item.id, item.solution, item.solutionUnlockedAt,
            )
            addFirstPage(noteId = null, problemId = item.id)
        }
    }

    private fun addFirstPage(noteId: String?, problemId: String?) {
        val id = firstPageId(noteId ?: problemId!!)
        db.exec(
            "INSERT OR IGNORE INTO pages(source, id, note_id, problem_id, page_index, background) VALUES (?, ?, ?, ?, 0, ?)",
            source, id, noteId, problemId, WhiteboardSchema.paperTemplateToDb(DEFAULT_PAPER_TEMPLATE),
        )
    }

    private fun upsertPage(op: WbOpPayload.UpsertPage) {
        require((op.noteId == null) != (op.problemId == null)) { "Page ${op.pageId} must belong to a note or a problem" }
        val background = WhiteboardSchema.paperTemplateToDb(op.background)
        val changed = db.exec(
            "UPDATE pages SET page_index = ?, background = ? WHERE source = ? AND id = ?",
            op.pageIndex, background, source, op.pageId,
        )
        if (changed > 0) return
        db.exec(
            "INSERT INTO pages(source, id, note_id, problem_id, page_index, background) VALUES (?, ?, ?, ?, ?, ?)",
            source, op.pageId, op.noteId, op.problemId, op.pageIndex, background,
        )
    }

    private class Place(val owner: String, val ownerId: String, val index: Int, val deleted: Boolean)

    /** [Place.owner] is the column that says what the page belongs to. */
    private fun placeOf(pageId: String): Place? = db.query(
        "SELECT note_id, problem_id, page_index, deleted_at FROM pages WHERE source = ? AND id = ?", source, pageId,
    ) {
        val ofNote = !it.isNull(0)
        Place(if (ofNote) "note_id" else "problem_id", it.string(if (ofNote) 0 else 1), it.int(2), it.long(3) != 0L)
    }.firstOrNull()

    private fun deletePage(pageId: String, deletedAt: Long) {
        val place = placeOf(pageId) ?: return
        if (place.deleted) return
        db.exec("UPDATE pages SET deleted_at = ? WHERE source = ? AND id = ?", deletedAt.coerceAtLeast(1L), source, pageId)
        db.exec(
            "UPDATE pages SET page_index = page_index - 1 WHERE source = ? AND ${place.owner} = ? AND page_index > ? AND deleted_at = 0",
            source, place.ownerId, place.index,
        )
    }

    private fun restorePage(pageId: String) {
        val place = placeOf(pageId) ?: return
        if (!place.deleted) return
        val live = "source = ? AND ${place.owner} = ? AND deleted_at = 0"
        val index = place.index.coerceAtMost(db.intOf("SELECT COUNT(*) FROM pages WHERE $live", source, place.ownerId))
        db.exec("UPDATE pages SET page_index = page_index + 1 WHERE $live AND page_index >= ?", source, place.ownerId, index)
        db.exec("UPDATE pages SET deleted_at = 0, page_index = ? WHERE source = ? AND id = ?", index, source, pageId)
    }

    private fun addStrokes(op: WbOpPayload.AddStrokes) {
        var z = if (op.startZOrder > 0) op.startZOrder else {
            db.intOf("SELECT COALESCE(MAX(z_order), -1) + 1 FROM strokes WHERE source = ? AND page_id = ?", source, op.pageId)
        }
        for (stroke in op.strokes) {
            val payload = WhiteboardSchema.strokeToDbPayload(stroke)
            db.exec(
                """
                INSERT OR REPLACE INTO strokes(
                    source, page_id, id, z_order, tool, color, size, inputs_blob, shape_points_json, deleted_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                source, op.pageId, stroke.id, z++, WhiteboardSchema.wbToolToDb(stroke.tool), stroke.color, stroke.size,
                payload.inputsBlob, payload.shapePointsJson,
            )
        }
    }

    private fun setActiveState(op: WbOpPayload.SetActiveState) {
        op.activeNotebookId?.let { setMeta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID, it) }
        op.activeNoteId?.let { setMeta(WhiteboardSchema.META_ACTIVE_NOTE_ID, it) }
        op.theme?.let { setMeta(WhiteboardSchema.META_THEME, it) }
        val doc = op.docId ?: return
        op.activePage?.let {
            if (db.exec("UPDATE notes SET active_page = ? WHERE source = ? AND id = ?", it, source, doc) == 0) {
                db.exec("UPDATE problems SET active_page = ? WHERE source = ? AND item_id = ?", it, source, doc)
            }
        }
        op.workedAt?.let {
            if (db.exec("UPDATE notes SET updated_at = ? WHERE source = ? AND id = ?", it, source, doc) == 0) {
                db.exec("UPDATE problems SET worked_at = ? WHERE source = ? AND item_id = ?", it, source, doc)
            }
        }
    }

    private fun setMeta(key: String, value: String) {
        db.exec("INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)", key, value)
    }

    companion object {
        /** Kinds of source that version 1 used for AI courses. Their rows stay, but nothing shows them. */
        internal val LEGACY_COURSE_KINDS = setOf("course_chapter", "course_check")

        /** The first note of a notebook that the hub creates. */
        fun hubNoteId(notebookId: String): String = "sec-$notebookId"
    }
}
