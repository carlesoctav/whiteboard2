package com.whiteboard2.app.data

import com.whiteboard2.db.DeletedPage
import com.whiteboard2.db.WbOpApplier
import com.whiteboard2.db.WbReader
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.DEFAULT_NOTEBOOK_ID
import com.whiteboard2.model.DEFAULT_NOTEBOOK_NAME
import com.whiteboard2.model.DEFAULT_NOTE_ID
import com.whiteboard2.model.DEFAULT_NOTE_NAME
import com.whiteboard2.model.DEFAULT_PAPER_TEMPLATE
import com.whiteboard2.model.Item
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.newPageId
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.sync.wire.decodeWbOp
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.encoding.Base64

private const val LOCAL = WhiteboardSchema.SOURCE_LOCAL

data class OutboxEntry(
    val seq: Long,
    val opId: String,
    val opType: String,
    val payloadJson: String,
    val createdAt: Long,
)

data class PageImageBlobRef(
    val sha256: String,
    val pngBytes: ByteArray,
)

/** A page that is back in the note or problem [docId], at [index]. */
class RestoredPage(val docId: String, val index: Int, val page: WbPage)

/** Ink can't be saved, because its page isn't in the database (any more). */
class MissingPageException(pageId: String) : Exception("Page $pageId isn't in the database")

/** The hub sent something that will never fit. Trying again gives the same error. */
class BadHubOpException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The notes on this tablet. Every change is an op: it is applied, and while [recordOutboxOps] is on
 * also put in the outbox, in one transaction.
 */
class AndroidWhiteboardStore(private val db: LocalDatabase) {
    private val dbLock = Any()
    private val reader = WbReader(db)
    private val applier = WbOpApplier(db)

    @Volatile
    var recordOutboxOps: Boolean = false

    @Volatile
    var onOutboxAppended: ((opType: String) -> Unit)? = null

    init {
        change {
            if (manifest().notebooks.isEmpty()) addDefaultNotebook()
            fixActiveNote()
        }
    }

    fun close() = synchronized(dbLock) { db.close() }

    /** The whole `whiteboard.db`, so the desktop gets an exact copy in one binary WebSocket frame. */
    fun exportDatabaseBytes(): ByteArray = synchronized(dbLock) {
        db.checkpoint()
        db.file.readBytes()
    }

    /**
     * Writes a copy of `whiteboard.db` to [destFile] without the outbox, which is only for this tablet.
     * When [startRecordingOutbox] is true, clears the outbox and turns on [recordOutboxOps] under
     * [dbLock] right alongside the snapshot so there is zero overlap and zero gap between baseline and tail.
     */
    fun exportCleanSnapshotFile(destFile: File, startRecordingOutbox: Boolean = false): File = synchronized(dbLock) {
        if (startRecordingOutbox) {
            db.exec("DELETE FROM sync_outbox")
            recordOutboxOps = true
        }
        db.checkpoint()
        destFile.parentFile?.mkdirs()
        db.file.copyTo(destFile, overwrite = true)
        db.editCopy(destFile) { it.exec("DROP TABLE IF EXISTS sync_outbox") }
        destFile
    }

    // ---------------------------------------------------------------------------------------
    // Outbox
    // ---------------------------------------------------------------------------------------

    /** The oldest ops. Those that an older version of the app stored are given in the form of this one. */
    fun peekOutbox(limit: Int = 100): List<OutboxEntry> = synchronized(dbLock) {
        db.query("SELECT seq, op_id, payload_json, created_at FROM sync_outbox ORDER BY seq LIMIT ?", limit) {
            val op = decodeWbOp(it.string(2))
            OutboxEntry(it.long(0), it.string(1), op.opTypeName(), encodeOp(op), it.long(3))
        }
    }

    fun deleteOutboxUpTo(maxSeq: Long): Int = synchronized(dbLock) {
        db.exec("DELETE FROM sync_outbox WHERE seq <= ?", maxSeq)
    }

    fun deleteOutboxByOpIds(opIds: Collection<String>): Int = synchronized(dbLock) {
        db.transaction { opIds.sumOf { db.exec("DELETE FROM sync_outbox WHERE op_id = ?", it) } }
    }

    fun countOutbox(): Int = synchronized(dbLock) {
        db.query("SELECT COUNT(*) FROM sync_outbox") { it.int(0) }.first()
    }

    fun clearOutbox() {
        synchronized(dbLock) { db.exec("DELETE FROM sync_outbox") }
    }

    /** Every attached PDF. */
    fun listAllSourceBlobs(): List<String> =
        loadManifest().notebooks.flatMap { it.sources }.map { it.sha256 }.filter { it.isNotEmpty() }.distinct()

    fun listAllPageImageBlobs(): List<PageImageBlobRef> = synchronized(dbLock) {
        db.query(
            "SELECT page_id, id, image_sha256, png_blob FROM page_images WHERE source = ? AND deleted_at = 0", LOCAL,
        ) {
            val png = it.blob(3) ?: ByteArray(0)
            val known = it.string(2)
            Triple(it.string(0) to it.string(1), known, PageImageBlobRef(known.ifBlank { sha256Hex(png) }, png))
        }.onEach { (key, known, blob) ->
            if (known.isBlank()) {
                db.exec(
                    "UPDATE page_images SET image_sha256 = ? WHERE source = ? AND page_id = ? AND id = ?",
                    blob.sha256, LOCAL, key.first, key.second,
                )
            }
        }.map { it.third }.distinctBy { it.sha256 }
    }

    // ---------------------------------------------------------------------------------------
    // Notebooks, notes and sources
    // ---------------------------------------------------------------------------------------

    fun loadManifest(): NotebookManifest = synchronized(dbLock) { reader.manifest() }

    fun setTheme(theme: String) = change { send(WbOpPayload.SetActiveState(theme = theme)) }

    /** Makes a notebook with one note and opens it. A notebook that exists already stays as it is. */
    fun createNotebook(
        name: String,
        color: String = DEFAULT_NOTEBOOK_COLOR,
        workDir: String = "",
        id: String = newId("nb"),
        initialNoteId: String = newId("sec"),
    ): NotebookManifest = change {
        if (!exists("notebooks", id)) {
            send(
                WbOpPayload.UpsertNotebook(
                    id = id, name = name.trim(), color = color, workDir = workDir.trim(),
                    sortOrder = nextSortOrder("notebooks"), updatedAt = now,
                ),
            )
            addNote(initialNoteId, id, DEFAULT_NOTE_NAME, NoteType.NOTE)
            open(id, initialNoteId)
        }
        manifest()
    }

    fun setNotebookPath(notebookId: String, workDir: String): NotebookManifest =
        updateNotebook(notebookId) { it.copy(workDir = workDir.trim()) }

    fun renameNotebook(notebookId: String, name: String): NotebookManifest =
        updateNotebook(notebookId) { it.copy(name = name.trim()) }

    fun updateNotebookExternalMeta(
        notebookId: String,
        origin: String,
        externalNotebookId: String,
        externalSyncedAt: Long,
    ): NotebookManifest = updateNotebook(notebookId) {
        it.copy(origin = origin, externalNotebookId = externalNotebookId, externalSyncedAt = externalSyncedAt)
    }

    fun deleteNotebook(notebookId: String): NotebookManifest = change {
        send(WbOpPayload.DeleteNotebook(notebookId, now))
        if (manifest().notebooks.isEmpty()) addDefaultNotebook()
        fixActiveNote()
    }

    /** Makes a note and opens it. A note that exists already stays as it is. */
    fun createNote(
        notebookId: String,
        name: String,
        type: NoteType = NoteType.NOTE,
        id: String = newId("sec"),
    ): NotebookManifest = change {
        if (exists("notebooks", notebookId) && !exists("notes", id)) {
            addNote(id, notebookId, name.trim(), type)
            open(notebookId, id)
        }
        manifest()
    }

    fun renameNote(noteId: String, name: String): NotebookManifest = change {
        noteRow(noteId)?.let { send(it.copy(name = name.trim(), updatedAt = now)) }
        manifest()
    }

    /** A notebook always keeps one note. */
    fun deleteNote(noteId: String): NotebookManifest = change {
        val notebookId = noteRow(noteId)?.notebookId ?: return@change manifest()
        send(WbOpPayload.DeleteNote(noteId, now))
        if (notebook(notebookId)?.notes?.isEmpty() == true) addNote(newId("sec"), notebookId, DEFAULT_NOTE_NAME, NoteType.NOTE)
        fixActiveNote()
    }

    fun setActiveNote(notebookId: String, noteId: String): NotebookManifest = change {
        open(notebookId, noteId)
        fixActiveNote()
    }

    fun addNotebookSource(
        notebookId: String,
        sha256: String,
        name: String,
        kind: String = "pdf",
        pageCount: Int,
    ): NotebookManifest = change {
        val sources = notebook(notebookId)?.sources ?: return@change manifest()
        if (sources.none { it.sha256 == sha256 }) {
            val source = Source(
                sha256 = sha256, name = name, kind = kind, pageCount = pageCount,
                recentPages = if (pageCount > 0) listOf(0) else emptyList(),
                sortOrder = (sources.maxOfOrNull { it.sortOrder } ?: -1) + 1,
            )
            send(WbOpPayload.UpsertSource(notebookId, source))
        }
        send(WbOpPayload.SetActiveSource(notebookId, sha256, now))
        manifest()
    }

    fun updateNotebookSourceExternalMeta(
        notebookId: String,
        sha256: String,
        origin: String,
        externalSourceId: String,
        externalUrl: String = "",
    ): NotebookManifest = change {
        notebook(notebookId)?.sources?.firstOrNull { it.sha256 == sha256 }?.let {
            val linked = it.copy(origin = origin, externalSourceId = externalSourceId, externalUrl = externalUrl)
            send(WbOpPayload.UpsertSource(notebookId, linked))
        }
        manifest()
    }

    fun selectNotebookSource(notebookId: String, sha256: String): NotebookManifest = change {
        send(WbOpPayload.SetActiveSource(notebookId, sha256, now))
        manifest()
    }

    fun removeNotebookSource(notebookId: String, sha256: String): NotebookManifest = change {
        val before = notebook(notebookId) ?: return@change manifest()
        send(WbOpPayload.DeleteSource(notebookId, sha256, now))
        if (before.activeSourceSha256 == sha256) {
            val next = before.sources.firstOrNull { it.sha256 != sha256 }?.sha256.orEmpty()
            send(WbOpPayload.SetActiveSource(notebookId, next, now))
        }
        manifest()
    }

    fun recordSourcePageOpened(notebookId: String, sha256: String, pageIndex: Int): NotebookManifest = change {
        notebook(notebookId)?.sources?.firstOrNull { it.sha256 == sha256 }?.let { source ->
            val recent = (listOf(pageIndex) + source.recentPages.filter { it != pageIndex }).take(5)
            send(WbOpPayload.UpdateSourceProgress(notebookId, sha256, pageIndex, recent))
        }
        manifest()
    }

    // ---------------------------------------------------------------------------------------
    // Notes and problems: their pages
    // ---------------------------------------------------------------------------------------

    /** The pages of a note or problem, at least one. Null when it doesn't exist (any more). */
    fun document(docId: String): WbDocument? {
        val document = synchronized(dbLock) { reader.document(docId) } ?: return null
        if (document.pages.isNotEmpty()) return document
        addPage(docId, newPageId(), DEFAULT_PAPER_TEMPLATE, select = true)
        return synchronized(dbLock) { reader.document(docId) }
    }

    /** The items of a note. When [problemId] isn't one of them, only that problem. */
    fun items(noteId: String, problemId: String? = null): List<Item> = synchronized(dbLock) {
        val items = reader.itemsOf(noteId)
        if (problemId == null || items.any { it.id == problemId }) items else listOfNotNull(reader.item(problemId))
    }

    fun deletedPages(docId: String): List<DeletedPage> = synchronized(dbLock) { reader.deletedPages(docId) }

    /** The page a desktop means, which names pages by their place. Null when there is no such page. */
    fun pageIdAt(docId: String, pageIndex: Int): String? = synchronized(dbLock) { pagesOf(docId).getOrNull(pageIndex)?.pageId }

    fun addStrokes(pageId: String, strokes: List<WbStroke>) = changePage(pageId) {
        if (strokes.isNotEmpty()) send(WbOpPayload.AddStrokes(pageId, strokes, nextZOrder("strokes", pageId)))
    }

    /** Ids that aren't there are fine: the canvas also names strokes that were cancelled halfway. */
    fun deleteStrokes(pageId: String, strokeIds: List<String>) = change {
        val present = strokeIds.filter { id ->
            db.query("SELECT 1 FROM strokes WHERE source = ? AND page_id = ? AND id = ?", LOCAL, pageId, id) { true }.isNotEmpty()
        }
        if (present.isEmpty()) return@change
        send(WbOpPayload.EraseStrokes(pageId, present, now))
        touch(docOf(pageId))
    }

    /** Undo and redo, as one change. */
    fun replaceStrokes(pageId: String, removedIds: List<String>, added: List<WbStroke>) = changePage(pageId) {
        if (removedIds.isNotEmpty()) send(WbOpPayload.EraseStrokes(pageId, removedIds, now))
        if (added.isNotEmpty()) send(WbOpPayload.AddStrokes(pageId, added, nextZOrder("strokes", pageId)))
    }

    /** Removes the ink. Pictures stay, as on the canvas, so this isn't [WbOpPayload.ClearPage]. */
    fun clearInk(pageId: String) = deleteStrokes(
        pageId,
        synchronized(dbLock) {
            db.query("SELECT id FROM strokes WHERE source = ? AND page_id = ?", LOCAL, pageId) { it.string(0) }
        },
    )

    /** Returns the SHA-256 of the picture. */
    fun addImage(pageId: String, image: WbImage): String {
        val sha256 = image.imageSha256.ifBlank { sha256Hex(Base64.decode(image.pngBase64)) }
        changePage(pageId) {
            send(WbOpPayload.UpsertPageImage(pageId, image.copy(imageSha256 = sha256), nextZOrder("page_images", pageId)))
        }
        return sha256
    }

    fun moveImage(pageId: String, imageId: String, x: Float, y: Float, width: Float, height: Float) = changePage(pageId) {
        send(WbOpPayload.UpdatePageImage(pageId, imageId, x, y, width, height))
    }

    fun moveImageToPage(fromPageId: String, toPageId: String, image: WbImage): String {
        val sha256 = sha256Hex(Base64.decode(image.pngBase64))
        changePage(toPageId) {
            send(WbOpPayload.UpsertPageImage(toPageId, image.copy(imageSha256 = sha256), nextZOrder("page_images", toPageId)))
            send(WbOpPayload.DeletePageImage(fromPageId, image.id, now))
        }
        return sha256
    }

    fun deleteImage(pageId: String, imageId: String) = changePage(pageId) {
        send(WbOpPayload.DeletePageImage(pageId, imageId, now))
    }

    /** Adds a page at the end, with the paper of the others. Nothing happens when it exists already. */
    fun addPage(docId: String, pageId: String, background: WbPaperTemplate, select: Boolean) = change {
        if (exists("pages", pageId)) return@change
        val pages = pagesOf(docId)
        val isNote = exists("notes", docId)
        send(
            WbOpPayload.UpsertPage(
                pageId = pageId,
                pageIndex = pages.size,
                noteId = docId.takeIf { isNote },
                problemId = docId.takeIf { !isNote },
                background = pages.firstOrNull()?.background ?: background,
            ),
        )
        touch(docId, activePage = pages.size.takeIf { select })
    }

    /** Hides a page until [restorePage]. False when it is the only one, which can't be deleted. */
    fun deletePage(pageId: String): Boolean = change {
        val docId = docOf(pageId)
        val pages = pagesOf(docId)
        val index = pages.indexOfFirst { it.pageId == pageId }
        if (index < 0 || pages.size <= 1) return@change false
        send(WbOpPayload.DeletePage(pageId, now))
        val active = activePage(docId)
        touch(docId, activePage = (if (active > index) active - 1 else active).coerceIn(0, pages.size - 2))
        true
    }

    /** Brings a deleted page back with its ink and shows it. Null when it isn't there or isn't deleted. */
    fun restorePage(pageId: String): RestoredPage? = change {
        val deletedAt = db.query("SELECT deleted_at FROM pages WHERE source = ? AND id = ?", LOCAL, pageId) { it.long(0) }.firstOrNull()
        if (deletedAt == null || deletedAt == 0L) return@change null
        val docId = docOf(pageId)
        send(WbOpPayload.RestorePage(pageId))
        val index = pagesOf(docId).indexOfFirst { it.pageId == pageId }
        touch(docId, activePage = index)
        reader.document(docId)?.pages?.getOrNull(index)?.let { RestoredPage(docId, index, it) }
    }

    /** The paper is the same on all pages of a note or problem. */
    fun setBackground(docId: String, background: WbPaperTemplate) = change {
        pagesOf(docId).forEach { send(it.copy(background = background)) }
        touch(docId)
    }

    fun setActivePage(docId: String, pageIndex: Int) = change {
        send(WbOpPayload.SetActiveState(docId = docId, activePage = pageIndex))
    }

    /** Of a note or a problem. A problem can be in several notes, so it has a height of its own. */
    fun setPageHeight(docId: String, height: Float) = change {
        val note = noteRow(docId)
        when {
            note == null -> send(WbOpPayload.SetActiveState(docId = docId, pageHeight = height))
            note.portraitSheetHeight != height -> send(note.copy(portraitSheetHeight = height))
        }
    }

    // ---------------------------------------------------------------------------------------
    // What the hub adds for the AI
    // ---------------------------------------------------------------------------------------

    /**
     * Applies [op] and sends it on as the writer's own. Doing it twice changes nothing more.
     * Throws [BadHubOpException] when it can never be applied.
     */
    fun applyHub(op: SourceOpEnvelope): NotebookManifest = try {
        change {
            val known = (op.change as? WbOpPayload.UpsertNote)?.let { noteRow(it.id) }
            applier.applyHub(op)
            when (op.opType) {
                SourceOpType.CREATE_NOTEBOOK -> {
                    notebookRow(op.notebookId)?.let(::record)
                    noteRow(WbOpApplier.hubNoteId(op.notebookId))?.let(::record)
                }
                SourceOpType.ATTACH_SOURCE -> notebook(op.notebookId)?.let { nb ->
                    nb.sources.firstOrNull { it.sha256 == op.sha256 }?.let {
                        record(WbOpPayload.UpsertSource(nb.id, it))
                        record(WbOpPayload.SetActiveSource(nb.id, nb.activeSourceSha256, op.createdAt))
                    }
                }
                SourceOpType.CHANGE -> {
                    record(op.change!!)
                    // The hub can only guess where the user is in a note.
                    val note = known?.let { noteRow(it.id) }
                    if (note != null) send(note.copy(activePage = known.activePage, portraitSheetHeight = known.portraitSheetHeight))
                }
            }
            manifest()
        }
    } catch (e: Exception) {
        if (isStorageProblem(e)) throw e
        throw BadHubOpException("Can't apply ${op.opType} ${op.opId}: ${e.message}", e)
    }

    // ---------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------

    /** One change of the notes: all its ops happen or none. */
    private inner class Change(val now: Long) {
        val recorded = mutableListOf<String>()

        fun send(op: WbOpPayload) {
            applier.apply(op)
            record(op)
        }

        fun record(op: WbOpPayload) {
            if (!recordOutboxOps) return
            db.exec(
                "INSERT INTO sync_outbox(op_id, op_type, payload_json, created_at) VALUES (?, ?, ?, ?)",
                UUID.randomUUID().toString(), op.opTypeName(), encodeOp(op), now,
            )
            recorded += op.opTypeName()
        }

        /** Says that the pages of [docId] changed. */
        fun touch(docId: String, activePage: Int? = null) =
            send(WbOpPayload.SetActiveState(docId = docId, activePage = activePage, workedAt = now))

        fun open(notebookId: String, noteId: String) =
            send(WbOpPayload.SetActiveState(activeNotebookId = notebookId, activeNoteId = noteId))

        fun addNote(id: String, notebookId: String, name: String, type: NoteType) = send(
            WbOpPayload.UpsertNote(
                id = id, notebookId = notebookId, name = name, type = type,
                sortOrder = nextSortOrder("notes", notebookId), updatedAt = now,
            ),
        )

        fun addDefaultNotebook() {
            send(WbOpPayload.UpsertNotebook(DEFAULT_NOTEBOOK_ID, DEFAULT_NOTEBOOK_NAME, updatedAt = now))
            addNote(DEFAULT_NOTE_ID, DEFAULT_NOTEBOOK_ID, DEFAULT_NOTE_NAME, NoteType.NOTE)
        }

        /** Makes sure that a note that exists is the open one. */
        fun fixActiveNote(): NotebookManifest {
            var manifest = manifest()
            if (manifest.activeNoteId.isEmpty()) {
                addNote(newId("sec"), manifest.activeNotebookId, DEFAULT_NOTE_NAME, NoteType.NOTE)
                manifest = manifest()
            }
            val isStored = reader.meta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID) == manifest.activeNotebookId &&
                reader.meta(WhiteboardSchema.META_ACTIVE_NOTE_ID) == manifest.activeNoteId
            if (!isStored) open(manifest.activeNotebookId, manifest.activeNoteId)
            return manifest
        }
    }

    private fun <T> change(block: Change.() -> T): T {
        val change = Change(System.currentTimeMillis())
        val result = synchronized(dbLock) { db.transaction { change.block() } }
        onOutboxAppended?.let { change.recorded.forEach(it) }
        return result
    }

    /** Changes what is on a page. Throws [MissingPageException] when it isn't in the database. */
    private fun changePage(pageId: String, block: Change.() -> Unit) = change {
        val docId = docOf(pageId)
        block()
        touch(docId)
    }

    private fun updateNotebook(id: String, edit: (WbOpPayload.UpsertNotebook) -> WbOpPayload.UpsertNotebook): NotebookManifest =
        change {
            notebookRow(id)?.let { send(edit(it).copy(updatedAt = now)) }
            manifest()
        }

    private fun manifest(): NotebookManifest = reader.manifest()

    private fun notebook(id: String): Notebook? = manifest().notebooks.firstOrNull { it.id == id }

    private fun exists(table: String, id: String): Boolean =
        db.query("SELECT 1 FROM $table WHERE source = ? AND id = ?", LOCAL, id) { true }.isNotEmpty()

    private fun docOf(pageId: String): String =
        db.query("SELECT COALESCE(note_id, problem_id) FROM pages WHERE source = ? AND id = ?", LOCAL, pageId) { it.string(0) }
            .firstOrNull() ?: throw MissingPageException(pageId)

    private fun activePage(docId: String): Int = db.query(
        """
        SELECT active_page FROM notes WHERE source = ? AND id = ?
        UNION ALL SELECT active_page FROM problems WHERE source = ? AND item_id = ?
        """,
        LOCAL, docId, LOCAL, docId,
    ) { it.int(0) }.firstOrNull() ?: 0

    /** The pages that aren't deleted, in order. */
    private fun pagesOf(docId: String): List<WbOpPayload.UpsertPage> = db.query(
        """
        SELECT id, page_index, note_id, problem_id, background FROM pages
        WHERE source = ? AND (note_id = ? OR problem_id = ?) AND deleted_at = 0 ORDER BY page_index
        """,
        LOCAL, docId, docId,
    ) {
        WbOpPayload.UpsertPage(
            pageId = it.string(0),
            pageIndex = it.int(1),
            noteId = if (it.isNull(2)) null else it.string(2),
            problemId = if (it.isNull(3)) null else it.string(3),
            background = WhiteboardSchema.paperTemplateFromDb(it.string(4)),
        )
    }

    private fun notebookRow(id: String): WbOpPayload.UpsertNotebook? = db.query(
        """
        SELECT name, color, work_dir, active_source_sha256, sort_order, updated_at, origin, external_notebook_id, external_synced_at
        FROM notebooks WHERE source = ? AND id = ?
        """,
        LOCAL, id,
    ) {
        WbOpPayload.UpsertNotebook(
            id = id, name = it.string(0), color = it.string(1), workDir = it.string(2), activeSourceSha256 = it.string(3),
            sortOrder = it.int(4), updatedAt = it.long(5), origin = it.string(6), externalNotebookId = it.string(7),
            externalSyncedAt = it.long(8),
        )
    }.firstOrNull()

    private fun noteRow(id: String): WbOpPayload.UpsertNote? = db.query(
        """
        SELECT notebook_id, name, type, active_page, portrait_sheet_height, sort_order, updated_at
        FROM notes WHERE source = ? AND id = ?
        """,
        LOCAL, id,
    ) {
        WbOpPayload.UpsertNote(
            id = id, notebookId = it.string(0), name = it.string(1), type = NoteType.fromDb(it.string(2)), activePage = it.int(3),
            portraitSheetHeight = it.float(4), sortOrder = it.int(5), updatedAt = it.long(6),
        )
    }.firstOrNull()

    private fun nextZOrder(table: String, pageId: String): Int =
        db.query("SELECT COALESCE(MAX(z_order), -1) + 1 FROM $table WHERE source = ? AND page_id = ?", LOCAL, pageId) { it.int(0) }.first()

    private fun nextSortOrder(table: String, notebookId: String? = null): Int {
        val where = if (notebookId == null) "" else " AND notebook_id = ?"
        val args = listOfNotNull(LOCAL, notebookId).toTypedArray()
        return db.query("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM $table WHERE source = ?$where", *args) { it.int(0) }.first()
    }

    private fun encodeOp(op: WbOpPayload): String = InternetSyncJson.encodeToString(WbOpPayload.serializer(), op)

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
}

fun WbOpPayload.opTypeName(): String = when (this) {
    is WbOpPayload.UpsertNotebook -> "upsert_notebook"
    is WbOpPayload.DeleteNotebook -> "delete_notebook"
    is WbOpPayload.UpsertNote -> "upsert_note"
    is WbOpPayload.DeleteNote -> "delete_note"
    is WbOpPayload.PutItem -> "put_item"
    is WbOpPayload.PutNoteItem -> "put_note_item"
    is WbOpPayload.RemoveNoteItem -> "remove_note_item"
    is WbOpPayload.UpsertItemV2 -> "upsert_item"
    is WbOpPayload.DeleteItem -> "delete_item"
    is WbOpPayload.AddMark -> "add_mark"
    is WbOpPayload.UnlockSolution -> "unlock_solution"
    is WbOpPayload.UpsertPage -> "upsert_page"
    is WbOpPayload.DeletePage -> "delete_page"
    is WbOpPayload.DeletePageAt -> "delete_page_at"
    is WbOpPayload.RestorePage -> "restore_page"
    is WbOpPayload.ClearPage -> "clear_page"
    is WbOpPayload.AddStrokes -> "add_strokes"
    is WbOpPayload.EraseStrokes -> "erase_strokes"
    is WbOpPayload.UpsertPageImage -> "upsert_page_image"
    is WbOpPayload.UpdatePageImage -> "update_page_image"
    is WbOpPayload.DeletePageImage -> "delete_page_image"
    is WbOpPayload.UpsertSource -> "upsert_source"
    is WbOpPayload.DeleteSource -> "delete_source"
    is WbOpPayload.SetActiveSource -> "set_active_source"
    is WbOpPayload.UpdateSourceProgress -> "update_source_progress"
    is WbOpPayload.SetActiveState -> "set_active_state"
}

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
