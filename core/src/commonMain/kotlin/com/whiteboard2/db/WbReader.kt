package com.whiteboard2.db

import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Mark
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Source
import com.whiteboard2.model.Verdict
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbStroke
import kotlin.io.encoding.Base64

/** A page of a note, or of a problem of that note when [problemId] is set. */
data class RecentPage(
    val notebookId: String,
    val notebookName: String,
    val noteId: String,
    val noteName: String,
    val noteType: NoteType,
    val problemId: String?,
    val problemTitle: String?,
    val pageId: String,
    /** From 1. */
    val pageNumber: Int,
    val strokeCount: Int,
    val imageCount: Int,
    /** The page that is open, or was last open, on the tablet. Never set for a page of a problem. */
    val isActive: Boolean,
    val updatedAt: Long,
)

data class DeletedPage(
    val id: String,
    /** Where it was, from 0. */
    val pageIndex: Int,
    val deletedAt: Long,
    val strokeCount: Int,
    val imageCount: Int,
)

/** Reads the notes, the same way on every device. */
class WbReader(private val db: SqlDb, private val source: String = WhiteboardSchema.SOURCE_LOCAL) {

    fun manifest(): NotebookManifest {
        val items = itemMetas().groupBy { it.noteId }
        val notes = db.query(
            """
            SELECT n.id, n.notebook_id, n.name, n.type, n.updated_at,
                   (SELECT COUNT(*) FROM pages p WHERE p.source = n.source AND p.note_id = n.id AND p.deleted_at = 0)
            FROM notes n WHERE n.source = ? AND n.deleted_at = 0
            ORDER BY n.sort_order, n.updated_at
            """,
            source,
        ) {
            NoteMeta(
                id = it.string(0),
                notebookId = it.string(1),
                name = it.string(2),
                type = NoteType.fromDb(it.string(3)),
                updatedAt = it.long(4),
                pageCount = it.int(5),
                items = items[it.string(0)].orEmpty(),
            )
        }.groupBy { it.notebookId }

        val sources = db.query(
            """
            SELECT notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                   origin, external_source_id, external_url
            FROM sources WHERE source = ? AND deleted_at = 0 ORDER BY sort_order
            """,
            source,
        ) {
            it.string(0) to Source(
                sha256 = it.string(1),
                name = it.string(2),
                kind = it.string(3),
                pageCount = it.int(4),
                lastPage = it.int(5),
                recentPages = WhiteboardSchema.decodeRecentPages(it.string(6)),
                sortOrder = it.int(7),
                origin = it.string(8),
                externalSourceId = it.string(9),
                externalUrl = it.string(10),
            )
        }.filter { (_, src) -> src.kind !in WbOpApplier.LEGACY_COURSE_KINDS }.groupBy({ it.first }, { it.second })

        val notebooks = db.query(
            """
            SELECT id, name, color, updated_at, work_dir, active_source_sha256, origin, external_notebook_id, external_synced_at
            FROM notebooks WHERE source = ? AND deleted_at = 0 ORDER BY sort_order, updated_at
            """,
            source,
        ) {
            val id = it.string(0)
            Notebook(
                id = id,
                name = it.string(1),
                color = it.string(2),
                updatedAt = it.long(3),
                notes = notes[id].orEmpty(),
                workDir = it.string(4),
                sources = sources[id].orEmpty(),
                activeSourceSha256 = it.string(5),
                origin = it.string(6),
                externalNotebookId = it.string(7),
                externalSyncedAt = it.long(8),
            )
        }

        val wantedNotebook = meta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID)
        val wantedNote = meta(WhiteboardSchema.META_ACTIVE_NOTE_ID)
        val active = notebooks.firstOrNull { nb -> nb.notes.any { it.id == wantedNote } }
            ?: notebooks.firstOrNull { it.id == wantedNotebook }
            ?: notebooks.firstOrNull()
        return NotebookManifest(
            notebooks = notebooks,
            activeNotebookId = active?.id.orEmpty(),
            activeNoteId = active?.notes?.let { all -> all.firstOrNull { it.id == wantedNote } ?: all.firstOrNull() }?.id.orEmpty(),
        )
    }

    /** The pages of a note or a problem, or null when there is no such one. A problem uses the page height of its note. */
    fun document(docId: String): WbDocument? {
        val (activePage, height, owner) = db.query(
            "SELECT active_page, portrait_sheet_height FROM notes WHERE source = ? AND id = ? AND deleted_at = 0", source, docId,
        ) { Triple(it.int(0), it.float(1), "note_id") }.firstOrNull()
            ?: db.query(
                """
                SELECT p.active_page, n.portrait_sheet_height FROM problems p
                JOIN items i ON i.source = p.source AND i.id = p.item_id AND i.deleted_at = 0
                JOIN notes n ON n.source = i.source AND n.id = i.note_id AND n.deleted_at = 0
                WHERE p.source = ? AND p.item_id = ?
                """,
                source, docId,
            ) { Triple(it.int(0), it.float(1), "problem_id") }.firstOrNull()
            ?: return null

        val onPages = "JOIN pages p ON p.source = k.source AND p.id = k.page_id AND p.deleted_at = 0 " +
            "WHERE k.source = ? AND p.$owner = ? AND k.deleted_at = 0 ORDER BY k.z_order"
        val strokes: Map<String, List<WbStroke>> = db.query(
            "SELECT k.page_id, k.id, k.tool, k.color, k.size, k.inputs_blob, k.shape_points_json FROM strokes k $onPages", source, docId,
        ) {
            it.string(0) to WhiteboardSchema.dbRowToWbStroke(
                id = it.string(1),
                toolRaw = it.string(2),
                color = it.string(3),
                size = it.float(4),
                inputsBlob = it.blob(5),
                shapePointsJson = if (it.isNull(6)) null else it.string(6),
            )
        }.groupBy({ it.first }, { it.second })
        val images: Map<String, List<WbImage>> = db.query(
            "SELECT k.page_id, k.id, k.x, k.y, k.width, k.height, k.png_blob, k.image_sha256 FROM page_images k $onPages", source, docId,
        ) {
            it.string(0) to WbImage(
                id = it.string(1),
                x = it.float(2),
                y = it.float(3),
                width = it.float(4),
                height = it.float(5),
                pngBase64 = it.blob(6)?.takeIf { png -> png.isNotEmpty() }?.let(Base64::encode).orEmpty(),
                imageSha256 = it.string(7),
            )
        }.groupBy({ it.first }, { it.second })
        val pages = db.query(
            "SELECT id, background FROM pages WHERE source = ? AND $owner = ? AND deleted_at = 0 ORDER BY page_index", source, docId,
        ) {
            val id = it.string(0)
            WbPage(id, WhiteboardSchema.paperTemplateFromDb(it.string(1)), strokes[id].orEmpty(), images[id].orEmpty())
        }
        return WbDocument(
            activePage = activePage.coerceIn(0, (pages.size - 1).coerceAtLeast(0)),
            pages = pages,
            canvasHeight = height,
        )
    }

    /** The deleted pages of a note or a problem, last deleted first. */
    fun deletedPages(docId: String): List<DeletedPage> = db.query(
        """
        SELECT p.id, p.page_index, p.deleted_at,
               (SELECT COUNT(*) FROM strokes k WHERE k.source = p.source AND k.page_id = p.id AND k.deleted_at = 0),
               (SELECT COUNT(*) FROM page_images k WHERE k.source = p.source AND k.page_id = p.id AND k.deleted_at = 0)
        FROM pages p WHERE p.source = ? AND (p.note_id = ? OR p.problem_id = ?) AND p.deleted_at <> 0
        ORDER BY p.deleted_at DESC
        """,
        source, docId, docId,
    ) { DeletedPage(it.string(0), it.int(1), it.long(2), it.int(3), it.int(4)) }

    /** The page of a note or a problem that is at [pageIndex] now, from 0. */
    fun pageId(docId: String, pageIndex: Int): String? = db.stringOf(
        "SELECT id FROM pages WHERE source = ? AND (note_id = ? OR problem_id = ?) AND page_index = ? AND deleted_at = 0",
        source, docId, docId, pageIndex,
    )

    /** The place of a notebook that is added to the end. */
    fun nextNotebookOrder(): Int = db.intOf("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM notebooks WHERE source = ?", source)

    /** The place of a note that is added to the end of a notebook. */
    fun nextNoteOrder(notebookId: String): Int =
        db.intOf("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM notes WHERE source = ? AND notebook_id = ?", source, notebookId)

    fun item(itemId: String): Item? = items("i.id = ?", itemId).firstOrNull()

    /** The items of a note in order, problems and explanations mixed. */
    fun itemsOf(noteId: String): List<Item> = items("i.note_id = ?", noteId)

    private fun items(where: String, id: String): List<Item> {
        val marks = db.query(
            """
            SELECT m.id, m.problem_id, m.verdict, m.feedback, m.created_at FROM marks m
            JOIN items i ON i.source = m.source AND i.id = m.problem_id
            WHERE m.source = ? AND $where ORDER BY m.created_at DESC, m.id
            """,
            source, id,
        ) { row -> Verdict.fromDb(row.string(2))?.let { Mark(row.string(0), row.string(1), it, row.string(3), row.long(4)) } }
            .filterNotNull().groupBy { it.problemId }
        return db.query(
            """
            SELECT i.id, i.note_id, i.type, i.title, i.body, i.reference, i.source_sha256, i.source_page, i.position,
                   i.created_at, i.updated_at, COALESCE(p.solution, ''), COALESCE(p.solution_unlocked_at, 0)
            FROM items i LEFT JOIN problems p ON p.source = i.source AND p.item_id = i.id
            WHERE i.source = ? AND $where AND i.deleted_at = 0 ORDER BY i.position, i.created_at, i.id
            """,
            source, id,
        ) { row ->
            ItemType.fromDb(row.string(2))?.let { type ->
                Item(
                    id = row.string(0), noteId = row.string(1), type = type, title = row.string(3), body = row.string(4),
                    reference = row.string(5), sourceSha256 = row.string(6), sourcePage = row.int(7), position = row.int(8),
                    createdAt = row.long(9), updatedAt = row.long(10), solution = row.string(11), solutionUnlockedAt = row.long(12),
                    marks = marks[row.string(0)].orEmpty(),
                )
            }
        }.filterNotNull()
    }

    private fun itemMetas(): List<ItemMeta> {
        val newest = db.query(
            "SELECT problem_id, verdict, created_at FROM marks WHERE source = ? ORDER BY created_at, id DESC", source,
        ) { Triple(it.string(0), Verdict.fromDb(it.string(1)), it.long(2)) }.associateBy { it.first }
        return db.query(
            """
            SELECT i.id, i.note_id, i.type, i.title, i.reference, i.source_sha256, i.source_page, i.position, i.updated_at,
                   COALESCE(p.worked_at, 0), COALESCE(p.solution_unlocked_at, 0),
                   (SELECT COUNT(*) FROM pages g WHERE g.source = i.source AND g.problem_id = i.id AND g.deleted_at = 0 AND (
                       EXISTS (SELECT 1 FROM strokes k WHERE k.source = g.source AND k.page_id = g.id AND k.deleted_at = 0)
                       OR EXISTS (SELECT 1 FROM page_images k WHERE k.source = g.source AND k.page_id = g.id AND k.deleted_at = 0)))
            FROM items i LEFT JOIN problems p ON p.source = i.source AND p.item_id = i.id
            WHERE i.source = ? AND i.deleted_at = 0 ORDER BY i.position, i.created_at, i.id
            """,
            source,
        ) { row ->
            ItemType.fromDb(row.string(2))?.let { type ->
                val mark = newest[row.string(0)]
                ItemMeta(
                    id = row.string(0), noteId = row.string(1), type = type, title = row.string(3), reference = row.string(4),
                    sourceSha256 = row.string(5), sourcePage = row.int(6), position = row.int(7), updatedAt = row.long(8),
                    workedAt = row.long(9), solutionUnlocked = row.long(10) != 0L, writtenPages = row.int(11),
                    verdict = mark?.second, markedAt = mark?.third ?: 0L,
                )
            }
        }.filterNotNull()
    }

    /** The pages of notes and problems, those changed last first. */
    fun recentPages(limit: Int): List<RecentPage> {
        val activeNote = meta(WhiteboardSchema.META_ACTIVE_NOTE_ID)
        return db.query(
            """
            SELECT b.id, b.name, n.id, n.name, n.type, i.id, i.title, p.id, p.page_index,
                   (SELECT COUNT(*) FROM strokes k WHERE k.source = p.source AND k.page_id = p.id AND k.deleted_at = 0),
                   (SELECT COUNT(*) FROM page_images k WHERE k.source = p.source AND k.page_id = p.id AND k.deleted_at = 0),
                   COALESCE(m.active_page, n.active_page) AS active_page,
                   COALESCE(m.worked_at, n.updated_at) AS changed_at
            FROM pages p
            LEFT JOIN problems m ON m.source = p.source AND m.item_id = p.problem_id
            LEFT JOIN items i ON i.source = p.source AND i.id = p.problem_id
            JOIN notes n ON n.source = p.source AND n.id = COALESCE(p.note_id, i.note_id) AND n.deleted_at = 0
            JOIN notebooks b ON b.source = n.source AND b.id = n.notebook_id AND b.deleted_at = 0
            WHERE p.source = ? AND p.deleted_at = 0 AND (i.id IS NULL OR (i.deleted_at = 0 AND m.worked_at > 0))
            ORDER BY changed_at DESC, p.page_index = COALESCE(m.active_page, n.active_page) DESC, p.page_index DESC
            LIMIT ?
            """,
            source, limit,
        ) {
            RecentPage(
                notebookId = it.string(0), notebookName = it.string(1), noteId = it.string(2), noteName = it.string(3),
                noteType = NoteType.fromDb(it.string(4)),
                problemId = if (it.isNull(5)) null else it.string(5),
                problemTitle = if (it.isNull(6)) null else it.string(6),
                pageId = it.string(7), pageNumber = it.int(8) + 1, strokeCount = it.int(9), imageCount = it.int(10),
                isActive = it.isNull(5) && it.string(2) == activeNote && it.int(8) == it.int(11),
                updatedAt = it.long(12),
            )
        }
    }

    fun meta(key: String): String? = db.stringOf("SELECT value FROM app_meta WHERE key = ?", key)
}
