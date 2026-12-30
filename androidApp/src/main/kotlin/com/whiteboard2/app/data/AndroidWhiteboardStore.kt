package com.whiteboard2.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.whiteboard2.app.course.ScratchPage
import com.whiteboard2.app.course.ScratchTag
import com.whiteboard2.app.course.courseSectionId
import com.whiteboard2.app.course.isCourseKind
import com.whiteboard2.course.KIND_COURSE_CHAPTER
import com.whiteboard2.course.KIND_COURSE_CHECK
import com.whiteboard2.course.KIND_PDF
import com.whiteboard2.course.checkSourceId
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.DEFAULT_PAPER_TEMPLATE
import com.whiteboard2.model.DEFAULT_NOTEBOOK_ID
import com.whiteboard2.model.DEFAULT_NOTEBOOK_NAME
import com.whiteboard2.model.DEFAULT_PORTRAIT_SHEET_HEIGHT
import com.whiteboard2.model.DEFAULT_SECTION_ID
import com.whiteboard2.model.DEFAULT_SECTION_NAME
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.PORTRAIT_SHEET_WIDTH
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbStroke
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.WbOpPayload
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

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

class AndroidWhiteboardStore(context: Context) {
    private val appContext = context.applicationContext
    private val dbHelper = AndroidWhiteboardDatabase(appContext)
    private val dbLock = Any()
    private var seeded = false

    @Volatile
    var recordOutboxOps: Boolean = false

    @Volatile
    var onOutboxAppended: ((opType: String) -> Unit)? = null

    /**
     * Pages were added, removed or changed, on the calling thread. [strokesAddedAt] is the page index
     * when the only change is new strokes on that page.
     */
    @Volatile
    var onPagesChanged: ((sectionId: String, strokesAddedAt: Int?) -> Unit)? = null

    fun close() = synchronized(dbLock) { dbHelper.close() }

    /**
     * Checkpoints the WAL into the main file under [dbLock] and returns the whole `whiteboard.db`
     * so the desktop receives a bit-for-bit copy in a single binary WebSocket frame.
     */
    fun exportDatabaseBytes(): ByteArray = synchronized(dbLock) {
        val db = readyDb()
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        appContext.getDatabasePath(WhiteboardSchema.DB_NAME).readBytes()
    }

    /**
     * Writes a checkpointed snapshot copy of `whiteboard.db` to [destFile] with local-only
     * `sync_outbox` dropped so it is never synced to the remote mirror.
     */
    fun exportCleanSnapshotFile(destFile: File): File = synchronized(dbLock) {
        val db = readyDb()
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        destFile.parentFile?.mkdirs()
        appContext.getDatabasePath(WhiteboardSchema.DB_NAME).copyTo(destFile, overwrite = true)
        SQLiteDatabase.openDatabase(destFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { snap ->
            snap.execSQL("DROP TABLE IF EXISTS sync_outbox")
        }
        destFile
    }

    // ---------------------------------------------------------------------------------------
    // Outbox
    // ---------------------------------------------------------------------------------------

    fun enqueueOutboxOp(payload: WbOpPayload, now: Long = System.currentTimeMillis()): OutboxEntry =
        synchronized(dbLock) {
            val db = readyDb()
            val entry = db.transaction { insertOutboxRow(db, payload, now) }
            onOutboxAppended?.invoke(entry.opType)
            entry
        }

    fun peekOutbox(limit: Int = 100): List<OutboxEntry> = synchronized(dbLock) {
        val db = readyDb()
        db.rawQuery(
            "SELECT seq, op_id, op_type, payload_json, created_at FROM sync_outbox ORDER BY seq ASC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        OutboxEntry(
                            seq = c.getLong(0),
                            opId = c.getString(1),
                            opType = c.getString(2),
                            payloadJson = c.getString(3),
                            createdAt = c.getLong(4),
                        ),
                    )
                }
            }
        }
    }

    fun deleteOutboxUpTo(maxSeq: Long): Int = synchronized(dbLock) {
        readyDb().delete("sync_outbox", "seq <= ?", arrayOf(maxSeq.toString()))
    }

    fun deleteOutboxByOpIds(opIds: Collection<String>): Int = synchronized(dbLock) {
        if (opIds.isEmpty()) return 0
        val db = readyDb()
        var deleted = 0
        db.transaction {
            for (chunk in opIds.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                deleted += db.delete("sync_outbox", "op_id IN ($placeholders)", chunk.toTypedArray())
            }
        }
        deleted
    }

    fun countOutbox(): Int = synchronized(dbLock) {
        val db = readyDb()
        db.rawQuery("SELECT COUNT(*) FROM sync_outbox", null).use { c ->
            c.moveToFirst()
            c.getInt(0)
        }
    }

    fun clearOutbox() = synchronized(dbLock) {
        readyDb().delete("sync_outbox", null, null)
        Unit
    }

    /** Every attached blob and its kind, which decides where its file is and how it is uploaded. */
    fun listAllSourceBlobs(): List<Pair<String, String>> = synchronized(dbLock) {
        val db = readyDb()
        db.rawQuery(
            "SELECT DISTINCT sha256, kind FROM sources WHERE source = ? AND deleted_at = 0 AND sha256 != ''",
            arrayOf(LOCAL),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(c.getString(0) to c.getString(1))
            }
        }
    }

    fun listAllPageImageBlobs(): List<PageImageBlobRef> = synchronized(dbLock) {
        val db = readyDb()
        val seen = HashSet<String>()
        db.rawQuery(
            "SELECT id, section_id, image_sha256, png_blob FROM page_images WHERE source = ? AND deleted_at = 0",
            arrayOf(LOCAL),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val pngBytes = c.getBlob(3)
                    var sha = c.getString(2)
                    if (sha.isBlank()) {
                        sha = sha256Hex(pngBytes)
                        db.update(
                            "page_images",
                            ContentValues().apply { put("image_sha256", sha) },
                            "source = ? AND section_id = ? AND id = ?",
                            arrayOf(LOCAL, c.getString(1), c.getString(0)),
                        )
                    }
                    if (seen.add(sha)) {
                        add(PageImageBlobRef(sha256 = sha, pngBytes = pngBytes))
                    }
                }
            }
        }
    }

    fun getPageImageBlobBySha256(sha256: String): ByteArray? = synchronized(dbLock) {
        val db = readyDb()
        db.rawQuery(
            "SELECT png_blob FROM page_images WHERE source = ? AND image_sha256 = ? AND deleted_at = 0 LIMIT 1",
            arrayOf(LOCAL, sha256),
        ).use { c ->
            if (c.moveToFirst()) c.getBlob(0) else null
        }
    }

    // ---------------------------------------------------------------------------------------
    // Hierarchy
    // ---------------------------------------------------------------------------------------

    fun loadManifest(): NotebookManifest = synchronized(dbLock) { readManifest(readyDb()) }

    fun createNotebook(
        name: String,
        color: String = DEFAULT_NOTEBOOK_COLOR,
        workDir: String = "",
        id: String = newId("nb"),
        initialSectionId: String = newId("sec"),
    ): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val cleanName = name.trim()
            val cleanWorkDir = workDir.trim()
            val sortOrder = nextSort(db, "notebooks", null)
            insertNotebook(db, id, cleanName, color, cleanWorkDir, sortOrder, now)
            insertSection(db, initialSectionId, id, DEFAULT_SECTION_NAME, 0, DEFAULT_PORTRAIT_SHEET_HEIGHT, 0, now)
            insertPage(db, initialSectionId, 0, "page-1", DEFAULT_PAPER_TEMPLATE)
            setActiveMeta(db, id, initialSectionId)
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.UpsertNotebook(
                    id = id,
                    name = cleanName,
                    color = color,
                    workDir = cleanWorkDir,
                    sortOrder = sortOrder,
                    updatedAt = now,
                ),
                now,
            )
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.UpsertSection(
                    id = initialSectionId,
                    notebookId = id,
                    name = DEFAULT_SECTION_NAME,
                    activePage = 0,
                    portraitSheetHeight = DEFAULT_PORTRAIT_SHEET_HEIGHT,
                    sortOrder = 0,
                    updatedAt = now,
                ),
                now,
            )
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.UpsertPage(
                    sectionId = initialSectionId,
                    pageIndex = 0,
                    pageId = "page-1",
                    background = DEFAULT_PAPER_TEMPLATE,
                ),
                now,
            )
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.SetActiveState(
                    activeNotebookId = id,
                    activeSectionId = initialSectionId,
                ),
                now,
            )
            readManifest(db)
        }
    }

    fun setNotebookPath(notebookId: String, workDir: String): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.update(
                "notebooks",
                ContentValues().apply {
                    put("work_dir", workDir.trim())
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            )
            enqueueNotebookRow(db, pending, notebookId, now)
            readManifest(db)
        }
    }

    fun updateNotebookExternalMeta(
        notebookId: String,
        origin: String,
        externalNotebookId: String,
        externalSyncedAt: Long,
    ): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.update(
                "notebooks",
                ContentValues().apply {
                    put("origin", origin)
                    put("external_notebook_id", externalNotebookId)
                    put("external_synced_at", externalSyncedAt)
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            )
            enqueueNotebookRow(db, pending, notebookId, now)
            readManifest(db)
        }
    }

    fun updateNotebookSourceExternalMeta(
        notebookId: String,
        sha256: String,
        origin: String,
        externalSourceId: String,
        externalUrl: String = "",
    ): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.update(
                "sources",
                ContentValues().apply {
                    put("origin", origin)
                    put("external_source_id", externalSourceId)
                    put("external_url", externalUrl)
                },
                "source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            )
            touchNotebook(db, notebookId, now)
            enqueueSourceRow(db, pending, notebookId, sha256, now)
            readManifest(db)
        }
    }

    /**
     * Non-destructive merge for hub-managed `CREATE_NOTEBOOK` source op.
     * Never modifies existing strokes/pages and does NOT enqueue back to outbox.
     */
    fun mergeHubNotebook(
        id: String,
        name: String,
        color: String = DEFAULT_NOTEBOOK_COLOR,
        origin: String = "mcp",
    ): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val exists = db.rawQuery(
                "SELECT 1 FROM notebooks WHERE source = ? AND id = ?",
                arrayOf(LOCAL, id),
            ).use { it.moveToFirst() }
            if (!exists) {
                insertNotebook(
                    db = db,
                    id = id,
                    name = name.trim(),
                    color = color,
                    workDir = "",
                    sortOrder = nextSort(db, "notebooks", null),
                    updatedAt = now,
                    origin = origin,
                )
            }
            val sectionCount = count(
                db,
                "SELECT COUNT(*) FROM sections WHERE source = ? AND notebook_id = ? AND deleted_at = 0",
                LOCAL,
                id,
            )
            if (sectionCount == 0) {
                val secId = "sec-$id"
                insertSection(db, secId, id, DEFAULT_SECTION_NAME, 0, DEFAULT_PORTRAIT_SHEET_HEIGHT, 0, now)
                insertPage(db, secId, 0, "page-1", WbPaperTemplate.DOTS)
            }
            readManifest(db)
        }
    }

    /**
     * Non-destructive merge for hub-managed `ATTACH_SOURCE` source op.
     * Never modifies strokes/pages and does NOT enqueue back to outbox. A course blob replaces the
     * older one with the same [externalSourceId] and never becomes the active source.
     */
    fun mergeHubSource(
        notebookId: String,
        sha256: String,
        name: String,
        kind: String = "pdf",
        pageCount: Int,
        origin: String = "mcp",
        externalSourceId: String = "",
        externalUrl: String = "",
    ): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val nbActiveSource = db.rawQuery(
                "SELECT active_source_sha256 FROM notebooks WHERE source = ? AND id = ? AND deleted_at = 0",
                arrayOf(LOCAL, notebookId),
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (nbActiveSource == null) return@transaction readManifest(db)

            val sourceExists = db.rawQuery(
                "SELECT 1 FROM sources WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            ).use { it.moveToFirst() }
            if (!sourceExists) {
                val nextOrder = count(
                    db,
                    "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM sources WHERE source = ? AND notebook_id = ?",
                    LOCAL,
                    notebookId,
                )
                val initialRecent = if (pageCount > 0) listOf(0) else emptyList()
                db.insert(
                    "sources",
                    null,
                    ContentValues().apply {
                        put("source", LOCAL)
                        put("notebook_id", notebookId)
                        put("sha256", sha256)
                        put("name", name)
                        put("kind", kind)
                        put("page_count", pageCount)
                        put("last_page", 0)
                        put("recent_pages", WhiteboardSchema.encodeRecentPages(initialRecent))
                        put("sort_order", nextOrder)
                        put("origin", origin)
                        put("external_source_id", externalSourceId)
                        put("external_url", externalUrl)
                        put("deleted_at", 0)
                    },
                )
            } else {
                db.update(
                    "sources",
                    ContentValues().apply {
                        put("deleted_at", 0)
                        put("kind", kind)
                        if (isCourseKind(kind)) put("name", name)
                        if (externalSourceId.isNotBlank()) put("external_source_id", externalSourceId)
                        if (externalUrl.isNotBlank()) put("external_url", externalUrl)
                    },
                    "source = ? AND notebook_id = ? AND sha256 = ?",
                    arrayOf(LOCAL, notebookId, sha256),
                )
            }
            if (isCourseKind(kind) && externalSourceId.isNotBlank()) {
                db.update(
                    "sources",
                    ContentValues().apply { put("deleted_at", now) },
                    "source = ? AND notebook_id = ? AND external_source_id = ? AND sha256 != ? AND deleted_at = 0 " +
                        "AND kind IN (?, ?)",
                    arrayOf(LOCAL, notebookId, externalSourceId, sha256, KIND_COURSE_CHAPTER, KIND_COURSE_CHECK),
                )
            }
            if (nbActiveSource.isBlank() && !isCourseKind(kind)) {
                db.update(
                    "notebooks",
                    ContentValues().apply {
                        put("active_source_sha256", sha256)
                        put("updated_at", now)
                    },
                    "source = ? AND id = ?",
                    arrayOf(LOCAL, notebookId),
                )
            }
            readManifest(db)
        }
    }

    fun addNotebookSource(
        notebookId: String,
        sha256: String,
        name: String,
        kind: String = "pdf",
        pageCount: Int,
        origin: String = "local",
        externalSourceId: String = "",
        externalUrl: String = "",
    ): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val exists = db.rawQuery(
                "SELECT 1 FROM sources WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            ).use { it.moveToFirst() }
            if (!exists) {
                val nextOrder = count(
                    db,
                    "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM sources WHERE source = ? AND notebook_id = ?",
                    LOCAL,
                    notebookId,
                )
                val initialRecent = if (pageCount > 0) listOf(0) else emptyList()
                db.insert(
                    "sources",
                    null,
                    ContentValues().apply {
                        put("source", LOCAL)
                        put("notebook_id", notebookId)
                        put("sha256", sha256)
                        put("name", name)
                        put("kind", kind)
                        put("page_count", pageCount)
                        put("last_page", 0)
                        put("recent_pages", WhiteboardSchema.encodeRecentPages(initialRecent))
                        put("sort_order", nextOrder)
                        put("origin", origin)
                        put("external_source_id", externalSourceId)
                        put("external_url", externalUrl)
                        put("deleted_at", 0)
                    },
                )
            }
            db.update(
                "notebooks",
                ContentValues().apply {
                    put("active_source_sha256", sha256)
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            )
            enqueueSourceRow(db, pending, notebookId, sha256, now)
            maybeEnqueue(db, pending, WbOpPayload.SetActiveSource(notebookId, sha256, now), now)
            readManifest(db)
        }
    }

    fun selectNotebookSource(notebookId: String, sha256: String): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.update(
                "notebooks",
                ContentValues().apply {
                    put("active_source_sha256", sha256)
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            )
            maybeEnqueue(db, pending, WbOpPayload.SetActiveSource(notebookId, sha256, now), now)
            readManifest(db)
        }
    }

    fun removeNotebookSource(notebookId: String, sha256: String): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.delete(
                "sources",
                "source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            )
            val currentActive = db.rawQuery(
                "SELECT active_source_sha256 FROM notebooks WHERE source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            ).use { c ->
                c.moveToFirst()
                c.getString(0)
            }
            val nextActive = if (currentActive == sha256) {
                db.rawQuery(
                    "SELECT sha256 FROM sources WHERE source = ? AND notebook_id = ? AND deleted_at = 0 AND kind = ? ORDER BY sort_order ASC, sha256 ASC LIMIT 1",
                    arrayOf(LOCAL, notebookId, KIND_PDF),
                ).use { c ->
                    if (c.moveToFirst()) c.getString(0) else ""
                }
            } else {
                currentActive
            }
            db.update(
                "notebooks",
                ContentValues().apply {
                    put("active_source_sha256", nextActive)
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            )
            maybeEnqueue(db, pending, WbOpPayload.DeleteSource(notebookId, sha256, now), now)
            maybeEnqueue(db, pending, WbOpPayload.SetActiveSource(notebookId, nextActive, now), now)
            readManifest(db)
        }
    }

    fun recordSourcePageOpened(
        notebookId: String,
        sha256: String,
        pageIndex: Int,
    ): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val currentRecent = db.rawQuery(
                "SELECT recent_pages FROM sources WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            ).use { c ->
                if (!c.moveToFirst()) return@transaction readManifest(db)
                WhiteboardSchema.decodeRecentPages(c.getString(0))
            }
            val nextRecent = (listOf(pageIndex) + currentRecent.filter { it != pageIndex }).take(5)
            db.update(
                "sources",
                ContentValues().apply {
                    put("last_page", pageIndex)
                    put("recent_pages", WhiteboardSchema.encodeRecentPages(nextRecent))
                },
                "source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            )
            touchNotebook(db, notebookId, now)
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.UpdateSourceProgress(notebookId, sha256, pageIndex, nextRecent),
                now,
            )
            readManifest(db)
        }
    }

    fun renameNotebook(notebookId: String, name: String): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.update(
                "notebooks",
                ContentValues().apply {
                    put("name", name.trim())
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            )
            enqueueNotebookRow(db, pending, notebookId, now)
            readManifest(db)
        }
    }

    fun deleteNotebook(notebookId: String): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.execSQL(
                "DELETE FROM strokes WHERE source = ? AND section_id IN " +
                    "(SELECT id FROM sections WHERE source = ? AND notebook_id = ?)",
                arrayOf(LOCAL, LOCAL, notebookId),
            )
            db.execSQL(
                "DELETE FROM page_images WHERE source = ? AND section_id IN " +
                    "(SELECT id FROM sections WHERE source = ? AND notebook_id = ?)",
                arrayOf(LOCAL, LOCAL, notebookId),
            )
            db.delete("notebooks", "source = ? AND id = ?", arrayOf(LOCAL, notebookId))
            maybeEnqueue(db, pending, WbOpPayload.DeleteNotebook(notebookId, now), now)
            if (count(db, "SELECT COUNT(*) FROM notebooks WHERE source = ? AND deleted_at = 0", LOCAL) == 0) {
                seedDefault(db)
                enqueueNotebookRow(db, pending, DEFAULT_NOTEBOOK_ID, now)
                enqueueSectionRow(db, pending, DEFAULT_SECTION_ID, now)
                maybeEnqueue(db, pending, WbOpPayload.UpsertPage(DEFAULT_SECTION_ID, 0, "page-1", DEFAULT_PAPER_TEMPLATE), now)
            }
            val manifest = normalizeActive(db)
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.SetActiveState(manifest.activeNotebookId, manifest.activeSectionId),
                now,
            )
            manifest
        }
    }

    fun createSection(
        notebookId: String,
        name: String,
        id: String = newId("sec"),
        tag: String = "",
        courseRef: String = "",
    ): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val cleanName = name.trim()
            val sortOrder = nextSort(db, "sections", notebookId)
            insertSection(db, id, notebookId, cleanName, 0, DEFAULT_PORTRAIT_SHEET_HEIGHT, sortOrder, now, tag, courseRef)
            insertPage(db, id, 0, "page-1", DEFAULT_PAPER_TEMPLATE)
            touchNotebook(db, notebookId, now)
            setActiveMeta(db, notebookId, id)
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.UpsertSection(
                    id = id,
                    notebookId = notebookId,
                    name = cleanName,
                    activePage = 0,
                    portraitSheetHeight = DEFAULT_PORTRAIT_SHEET_HEIGHT,
                    sortOrder = sortOrder,
                    updatedAt = now,
                    tag = tag,
                    courseRef = courseRef,
                ),
                now,
            )
            maybeEnqueue(db, pending, WbOpPayload.UpsertPage(id, 0, "page-1", DEFAULT_PAPER_TEMPLATE), now)
            maybeEnqueue(db, pending, WbOpPayload.SetActiveState(notebookId, id), now)
            readManifest(db)
        }
    }

    /**
     * Makes the course note for [courseRef] and [tag] the open one, creating it the first time. The
     * id depends only on the arguments, so opening a chapter twice never makes two notes.
     */
    fun openCourseSection(notebookId: String, courseRef: String, tag: String, name: String): NotebookManifest =
        courseSectionId(notebookId, courseRef, tag).let { id ->
            val exists = synchronized(dbLock) {
                count(readyDb(), "SELECT COUNT(*) FROM sections WHERE source = ? AND id = ? AND deleted_at = 0", LOCAL, id) > 0
            }
            if (exists) setActiveSection(notebookId, id) else createSection(notebookId, name, id, tag, courseRef)
        }

    /** The last version of a chapter that was removed from the course, or null. Its file is still here. */
    fun removedChapterSha(notebookId: String, courseRef: String): String? = synchronized(dbLock) {
        readyDb().rawQuery(
            "SELECT sha256 FROM sources WHERE source = ? AND notebook_id = ? AND external_source_id = ? AND kind = ? " +
                "AND deleted_at > 0 ORDER BY deleted_at DESC LIMIT 1",
            arrayOf(LOCAL, notebookId, courseRef, KIND_COURSE_CHAPTER),
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }

    /** The pages of a course note: which problem and scratch each one is, and whether it has ink. */
    fun scratchPages(sectionId: String): List<ScratchPage> = synchronized(dbLock) {
        readyDb().rawQuery(
            "SELECT p.problem_id, p.scratch, EXISTS(SELECT 1 FROM strokes s WHERE s.source = p.source " +
                "AND s.section_id = p.section_id AND s.page_id = p.id AND s.deleted_at = 0) " +
                "FROM pages p WHERE p.source = ? AND p.section_id = ? AND p.deleted_at = 0 ORDER BY p.page_index ASC",
            arrayOf(LOCAL, sectionId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(ScratchPage(size, ScratchTag(c.getString(0), c.getInt(1)), c.getInt(2) != 0))
            }
        }
    }

    fun renameSection(notebookId: String, sectionId: String, name: String): NotebookManifest =
        withOutboxNotify { pending ->
            val db = readyDb()
            val now = System.currentTimeMillis()
            db.transaction {
                db.update(
                    "sections",
                    ContentValues().apply {
                        put("name", name.trim())
                        put("updated_at", now)
                    },
                    "source = ? AND id = ? AND notebook_id = ?",
                    arrayOf(LOCAL, sectionId, notebookId),
                )
                touchNotebook(db, notebookId, now)
                enqueueSectionRow(db, pending, sectionId, now)
                readManifest(db)
            }
        }

    fun deleteSection(notebookId: String, sectionId: String): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.delete("strokes", "source = ? AND section_id = ?", arrayOf(LOCAL, sectionId))
            db.delete("page_images", "source = ? AND section_id = ?", arrayOf(LOCAL, sectionId))
            db.delete("sections", "source = ? AND id = ? AND notebook_id = ?", arrayOf(LOCAL, sectionId, notebookId))
            maybeEnqueue(db, pending, WbOpPayload.DeleteSection(sectionId, now), now)
            deleteChecksOf(db, pending, notebookId, sectionId, now)
            val remaining = count(
                db,
                "SELECT COUNT(*) FROM sections WHERE source = ? AND notebook_id = ? AND deleted_at = 0",
                LOCAL,
                notebookId,
            )
            if (remaining == 0) {
                val freshId = newId("sec")
                insertSection(db, freshId, notebookId, DEFAULT_SECTION_NAME, 0, DEFAULT_PORTRAIT_SHEET_HEIGHT, 0, now)
                insertPage(db, freshId, 0, "page-1", DEFAULT_PAPER_TEMPLATE)
                enqueueSectionRow(db, pending, freshId, now)
                maybeEnqueue(db, pending, WbOpPayload.UpsertPage(freshId, 0, "page-1", DEFAULT_PAPER_TEMPLATE), now)
            }
            touchNotebook(db, notebookId, now)
            val manifest = normalizeActive(db)
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.SetActiveState(manifest.activeNotebookId, manifest.activeSectionId),
                now,
            )
            manifest
        }
    }

    /** A course note has the same id when it is opened again, so its old check results must go with it. */
    private fun deleteChecksOf(
        db: SQLiteDatabase,
        pending: MutableList<String>,
        notebookId: String,
        sectionId: String,
        now: Long,
    ) {
        val prefix = checkSourceId(sectionId, "")
        val shas = db.rawQuery(
            "SELECT sha256 FROM sources WHERE source = ? AND notebook_id = ? AND kind = ? AND substr(external_source_id, 1, ?) = ?",
            arrayOf(LOCAL, notebookId, KIND_COURSE_CHECK, prefix.length.toString(), prefix),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
        for (sha in shas) {
            db.delete("sources", "source = ? AND notebook_id = ? AND sha256 = ?", arrayOf(LOCAL, notebookId, sha))
            maybeEnqueue(db, pending, WbOpPayload.DeleteSource(notebookId, sha, now), now)
        }
    }

    fun setActiveSection(notebookId: String, sectionId: String): NotebookManifest = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            setActiveMeta(db, notebookId, sectionId)
            val manifest = normalizeActive(db)
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.SetActiveState(manifest.activeNotebookId, manifest.activeSectionId),
                now,
            )
            manifest
        }
    }

    // ---------------------------------------------------------------------------------------
    // Section document load
    // ---------------------------------------------------------------------------------------

    @OptIn(ExperimentalEncodingApi::class)
    fun loadSectionDocument(sectionId: String): WbDocument = synchronized(dbLock) {
        val db = readyDb()
        val (activePage, sheetHeight) = db.rawQuery(
            "SELECT active_page, portrait_sheet_height FROM sections WHERE source = ? AND id = ?",
            arrayOf(LOCAL, sectionId),
        ).use { c ->
            c.moveToFirst()
            c.getInt(0) to c.getFloat(1)
        }

        val pageRows = db.rawQuery(
            "SELECT id, background, problem_id, scratch FROM pages " +
                "WHERE source = ? AND section_id = ? AND deleted_at = 0 ORDER BY page_index ASC",
            arrayOf(LOCAL, sectionId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        WbPage(
                            id = c.getString(0),
                            background = WhiteboardSchema.paperTemplateFromDb(c.getString(1)),
                            problemId = c.getString(2),
                            scratch = c.getInt(3),
                        ),
                    )
                }
            }
        }

        val strokesByPage = HashMap<String, MutableList<WbStroke>>()
        db.rawQuery(
            "SELECT page_id, id, tool, color, size, inputs_blob, shape_points_json " +
                "FROM strokes WHERE source = ? AND section_id = ? AND deleted_at = 0 ORDER BY page_id ASC, z_order ASC",
            arrayOf(LOCAL, sectionId),
        ).use { c ->
            while (c.moveToNext()) {
                strokesByPage.getOrPut(c.getString(0)) { mutableListOf() }.add(
                    WhiteboardSchema.dbRowToWbStroke(
                        id = c.getString(1),
                        toolRaw = c.getString(2),
                        color = c.getString(3),
                        size = c.getFloat(4),
                        inputsBlob = if (c.isNull(5)) null else c.getBlob(5),
                        shapePointsJson = if (c.isNull(6)) null else c.getString(6),
                    ),
                )
            }
        }

        val imagesByPage = HashMap<String, MutableList<WbImage>>()
        db.rawQuery(
            "SELECT page_id, id, x, y, width, height, png_blob, image_sha256 " +
                "FROM page_images WHERE source = ? AND section_id = ? AND deleted_at = 0 ORDER BY page_id ASC, z_order ASC",
            arrayOf(LOCAL, sectionId),
        ).use { c ->
            while (c.moveToNext()) {
                imagesByPage.getOrPut(c.getString(0)) { mutableListOf() }.add(
                    WbImage(
                        id = c.getString(1),
                        x = c.getFloat(2),
                        y = c.getFloat(3),
                        width = c.getFloat(4),
                        height = c.getFloat(5),
                        pngBase64 = Base64.encode(c.getBlob(6)),
                        imageSha256 = c.getString(7),
                    ),
                )
            }
        }

        val pages = pageRows.map { page ->
            page.copy(strokes = strokesByPage[page.id].orEmpty(), images = imagesByPage[page.id].orEmpty())
        }
        WbDocument(
            activePage = activePage.coerceIn(0, pages.lastIndex),
            pages = pages,
            canvasWidth = PORTRAIT_SHEET_WIDTH,
            canvasHeight = sheetHeight,
        )
    }

    // ---------------------------------------------------------------------------------------
    // O(1) incremental persistence
    // ---------------------------------------------------------------------------------------

    fun insertStroke(sectionId: String, pageId: String, zOrder: Int, stroke: WbStroke) = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            insertStrokeRow(db, sectionId, pageId, zOrder, stroke)
            touchSection(db, sectionId, now)
            maybeEnqueue(db, pending, WbOpPayload.AddStrokes(sectionId, pageId, listOf(stroke), zOrder), now)
        }
    }

    fun insertStrokesAtPageIndex(sectionId: String, pageIndex: Int, strokes: List<WbStroke>) =
        withOutboxNotify { pending ->
            val db = readyDb()
            val now = System.currentTimeMillis()
            db.transaction {
                val pageId = pageIdAt(db, sectionId, pageIndex)
                val startZ = db.rawQuery(
                    "SELECT COALESCE(MAX(z_order), -1) + 1 FROM strokes WHERE source = ? AND section_id = ? AND page_id = ?",
                    arrayOf(LOCAL, sectionId, pageId),
                ).use { c ->
                    c.moveToFirst()
                    c.getInt(0)
                }
                var z = startZ
                for (stroke in strokes) insertStrokeRow(db, sectionId, pageId, z++, stroke)
                touchSection(db, sectionId, now)
                if (strokes.isNotEmpty()) {
                    maybeEnqueue(db, pending, WbOpPayload.AddStrokes(sectionId, pageId, strokes, startZ), now)
                }
            }
        }.also { onPagesChanged?.invoke(sectionId, pageIndex) }

    @OptIn(ExperimentalEncodingApi::class)
    fun insertPageImage(sectionId: String, pageIndex: Int, image: WbImage): String = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        val pngBytes = Base64.decode(image.pngBase64)
        val sha256 = image.imageSha256.ifBlank { sha256Hex(pngBytes) }
        val normalized = if (image.imageSha256 == sha256) image else image.copy(imageSha256 = sha256)
        db.transaction {
            val pageId = pageIdAt(db, sectionId, pageIndex)
            val z = db.rawQuery(
                "SELECT COALESCE(MAX(z_order), -1) + 1 FROM page_images WHERE source = ? AND section_id = ? AND page_id = ?",
                arrayOf(LOCAL, sectionId, pageId),
            ).use { c ->
                c.moveToFirst()
                c.getInt(0)
            }
            val values = ContentValues().apply {
                put("source", LOCAL)
                put("section_id", sectionId)
                put("page_id", pageId)
                put("id", normalized.id)
                put("x", normalized.x)
                put("y", normalized.y)
                put("width", normalized.width)
                put("height", normalized.height)
                put("z_order", z)
                put("png_blob", pngBytes)
                put("image_sha256", sha256)
                put("deleted_at", 0)
            }
            db.insertWithOnConflict("page_images", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            touchSection(db, sectionId, now)
            maybeEnqueue(db, pending, WbOpPayload.UpsertPageImage(sectionId, pageId, normalized, z), now)
            sha256
        }
    }

    fun updatePageImage(sectionId: String, imageId: String, x: Float, y: Float, width: Float, height: Float) =
        withOutboxNotify { pending ->
            val db = readyDb()
            val now = System.currentTimeMillis()
            db.transaction {
                val pageId = db.rawQuery(
                    "SELECT page_id FROM page_images WHERE source = ? AND section_id = ? AND id = ?",
                    arrayOf(LOCAL, sectionId, imageId),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else "" }
                db.update(
                    "page_images",
                    ContentValues().apply {
                        put("x", x)
                        put("y", y)
                        put("width", width)
                        put("height", height)
                    },
                    "source = ? AND section_id = ? AND id = ?",
                    arrayOf(LOCAL, sectionId, imageId),
                )
                touchSection(db, sectionId, now)
                if (pageId.isNotBlank()) {
                    maybeEnqueue(
                        db,
                        pending,
                        WbOpPayload.UpdatePageImage(sectionId, pageId, imageId, x, y, width, height),
                        now,
                    )
                }
            }
        }

    fun deletePageImage(sectionId: String, imageId: String) = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val pageId = db.rawQuery(
                "SELECT page_id FROM page_images WHERE source = ? AND section_id = ? AND id = ?",
                arrayOf(LOCAL, sectionId, imageId),
            ).use { c -> if (c.moveToFirst()) c.getString(0) else "" }
            db.delete("page_images", "source = ? AND section_id = ? AND id = ?", arrayOf(LOCAL, sectionId, imageId))
            touchSection(db, sectionId, now)
            if (pageId.isNotBlank()) {
                maybeEnqueue(db, pending, WbOpPayload.DeletePageImage(sectionId, pageId, imageId, now), now)
            }
        }
    }

    fun deleteStrokes(sectionId: String, strokeIds: List<String>) = withOutboxNotify { pending ->
        if (strokeIds.isEmpty()) return@withOutboxNotify
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val byPage = HashMap<String, MutableList<String>>()
            if (recordOutboxOps) {
                for (chunk in strokeIds.chunked(500)) {
                    val placeholders = chunk.joinToString(",") { "?" }
                    db.rawQuery(
                        "SELECT page_id, id FROM strokes WHERE source = ? AND section_id = ? AND id IN ($placeholders)",
                        arrayOf(LOCAL, sectionId, *chunk.toTypedArray()),
                    ).use { c ->
                        while (c.moveToNext()) {
                            byPage.getOrPut(c.getString(0)) { mutableListOf() }.add(c.getString(1))
                        }
                    }
                }
            }
            for (chunk in strokeIds.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.delete(
                    "strokes",
                    "source = ? AND section_id = ? AND id IN ($placeholders)",
                    arrayOf(LOCAL, sectionId, *chunk.toTypedArray()),
                )
            }
            touchSection(db, sectionId, now)
            for ((pageId, ids) in byPage) {
                maybeEnqueue(db, pending, WbOpPayload.EraseStrokes(sectionId, pageId, ids, now), now)
            }
        }
    }.also { onPagesChanged?.invoke(sectionId, null) }

    fun addPage(
        sectionId: String,
        pageId: String,
        background: WbPaperTemplate,
        selectNewPage: Boolean,
        tag: ScratchTag = ScratchTag(),
    ) = withOutboxNotify { pending ->
            val db = readyDb()
            val now = System.currentTimeMillis()
            db.transaction {
                val existing = db.rawQuery(
                    "SELECT 1 FROM pages WHERE source = ? AND section_id = ? AND id = ?",
                    arrayOf(LOCAL, sectionId, pageId),
                ).use { it.moveToFirst() }
                if (existing) return@transaction
                val nextIdx = db.rawQuery(
                    "SELECT COALESCE(MAX(page_index), -1) + 1 FROM pages WHERE source = ? AND section_id = ?",
                    arrayOf(LOCAL, sectionId),
                ).use { c ->
                    c.moveToFirst()
                    c.getInt(0)
                }
                val sectionBackground = db.rawQuery(
                    "SELECT background FROM pages WHERE source = ? AND section_id = ? ORDER BY page_index ASC LIMIT 1",
                    arrayOf(LOCAL, sectionId),
                ).use { c ->
                    if (c.moveToFirst()) WhiteboardSchema.paperTemplateFromDb(c.getString(0)) else background
                }
                insertPage(db, sectionId, nextIdx, pageId, sectionBackground, tag)
                db.update(
                    "sections",
                    ContentValues().apply {
                        put("updated_at", now)
                        if (selectNewPage) put("active_page", nextIdx)
                    },
                    "source = ? AND id = ?",
                    arrayOf(LOCAL, sectionId),
                )
                maybeEnqueue(
                    db,
                    pending,
                    WbOpPayload.UpsertPage(sectionId, nextIdx, pageId, sectionBackground, tag.problemId, tag.scratch),
                    now,
                )
                if (selectNewPage) {
                    maybeEnqueue(db, pending, WbOpPayload.SetActiveState(sectionId = sectionId, activePage = nextIdx), now)
                }
            }
        }.also { onPagesChanged?.invoke(sectionId, null) }

    fun deletePage(sectionId: String, pageIndex: Int) = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val pageCount = count(db, "SELECT COUNT(*) FROM pages WHERE source = ? AND section_id = ? AND deleted_at = 0", LOCAL, sectionId)
            if (pageCount <= 1) return@transaction
            val pageId = pageIdAt(db, sectionId, pageIndex)
            db.delete("strokes", "source = ? AND section_id = ? AND page_id = ?", arrayOf(LOCAL, sectionId, pageId))
            db.delete("page_images", "source = ? AND section_id = ? AND page_id = ?", arrayOf(LOCAL, sectionId, pageId))
            db.delete(
                "pages",
                "source = ? AND section_id = ? AND page_index = ?",
                arrayOf(LOCAL, sectionId, pageIndex.toString()),
            )
            db.execSQL(
                "UPDATE pages SET page_index = page_index - 1 WHERE source = ? AND section_id = ? AND page_index > ?",
                arrayOf<Any>(LOCAL, sectionId, pageIndex),
            )
            val currentActive = db.rawQuery(
                "SELECT active_page FROM sections WHERE source = ? AND id = ?",
                arrayOf(LOCAL, sectionId),
            ).use { c ->
                c.moveToFirst()
                c.getInt(0)
            }
            val nextActive = (if (currentActive > pageIndex) currentActive - 1 else currentActive)
                .coerceIn(0, pageCount - 2)
            db.update(
                "sections",
                ContentValues().apply {
                    put("active_page", nextActive)
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, sectionId),
            )
            maybeEnqueue(db, pending, WbOpPayload.DeletePage(sectionId, pageIndex, now), now)
            maybeEnqueue(db, pending, WbOpPayload.SetActiveState(sectionId = sectionId, activePage = nextActive), now)
        }
    }.also { onPagesChanged?.invoke(sectionId, null) }

    fun clearPage(sectionId: String, pageIndex: Int) = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val pageId = pageIdAt(db, sectionId, pageIndex)
            db.delete("strokes", "source = ? AND section_id = ? AND page_id = ?", arrayOf(LOCAL, sectionId, pageId))
            touchSection(db, sectionId, now)
            maybeEnqueue(db, pending, WbOpPayload.ClearPage(sectionId, pageId, now), now)
        }
    }.also { onPagesChanged?.invoke(sectionId, null) }

    fun setPageBackground(sectionId: String, pageIndex: Int, background: WbPaperTemplate) =
        withOutboxNotify { pending ->
            val db = readyDb()
            val now = System.currentTimeMillis()
            db.transaction {
                db.update(
                    "pages",
                    ContentValues().apply { put("background", WhiteboardSchema.paperTemplateToDb(background)) },
                    "source = ? AND section_id = ?",
                    arrayOf(LOCAL, sectionId),
                )
                touchSection(db, sectionId, now)
                if (recordOutboxOps) {
                    db.rawQuery(
                        "SELECT page_index, id, problem_id, scratch FROM pages " +
                            "WHERE source = ? AND section_id = ? AND deleted_at = 0 ORDER BY page_index ASC",
                        arrayOf(LOCAL, sectionId),
                    ).use { c ->
                        while (c.moveToNext()) {
                            maybeEnqueue(
                                db,
                                pending,
                                WbOpPayload.UpsertPage(
                                    sectionId = sectionId,
                                    pageIndex = c.getInt(0),
                                    pageId = c.getString(1),
                                    background = background,
                                    problemId = c.getString(2),
                                    scratch = c.getInt(3),
                                ),
                                now,
                            )
                        }
                    }
                }
            }
        }

    fun setActivePage(sectionId: String, pageIndex: Int) = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.update(
                "sections",
                ContentValues().apply { put("active_page", pageIndex) },
                "source = ? AND id = ?",
                arrayOf(LOCAL, sectionId),
            )
            maybeEnqueue(db, pending, WbOpPayload.SetActiveState(sectionId = sectionId, activePage = pageIndex), now)
        }
    }

    fun updatePortraitSheetHeight(sectionId: String, height: Float) = withOutboxNotify { pending ->
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.update(
                "sections",
                ContentValues().apply { put("portrait_sheet_height", height) },
                "source = ? AND id = ?",
                arrayOf(LOCAL, sectionId),
            )
            enqueueSectionRow(db, pending, sectionId, now)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------

    private inline fun <T> withOutboxNotify(block: (pendingOpTypes: MutableList<String>) -> T): T {
        val pending = mutableListOf<String>()
        val result = synchronized(dbLock) { block(pending) }
        val cb = onOutboxAppended
        if (cb != null) {
            for (opType in pending) cb(opType)
        }
        return result
    }

    private fun maybeEnqueue(
        db: SQLiteDatabase,
        pending: MutableList<String>,
        payload: WbOpPayload,
        now: Long,
    ) {
        if (!recordOutboxOps) return
        val entry = insertOutboxRow(db, payload, now)
        pending.add(entry.opType)
    }

    private fun insertOutboxRow(db: SQLiteDatabase, payload: WbOpPayload, now: Long): OutboxEntry {
        val opId = UUID.randomUUID().toString()
        val opType = payload.opTypeName()
        val payloadJson = InternetSyncJson.encodeToString(WbOpPayload.serializer(), payload)
        val seq = db.insertOrThrow(
            "sync_outbox",
            null,
            ContentValues().apply {
                put("op_id", opId)
                put("op_type", opType)
                put("payload_json", payloadJson)
                put("created_at", now)
            },
        )
        return OutboxEntry(seq = seq, opId = opId, opType = opType, payloadJson = payloadJson, createdAt = now)
    }

    private fun enqueueNotebookRow(db: SQLiteDatabase, pending: MutableList<String>, notebookId: String, now: Long) {
        if (!recordOutboxOps) return
        db.rawQuery(
            "SELECT id, name, color, work_dir, active_source_sha256, sort_order, updated_at, origin, external_notebook_id, external_synced_at " +
                "FROM notebooks WHERE source = ? AND id = ?",
            arrayOf(LOCAL, notebookId),
        ).use { c ->
            if (!c.moveToFirst()) return
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.UpsertNotebook(
                    id = c.getString(0),
                    name = c.getString(1),
                    color = c.getString(2),
                    workDir = c.getString(3),
                    activeSourceSha256 = c.getString(4),
                    sortOrder = c.getInt(5),
                    updatedAt = c.getLong(6),
                    origin = c.getString(7),
                    externalNotebookId = c.getString(8),
                    externalSyncedAt = c.getLong(9),
                ),
                now,
            )
        }
    }

    private fun enqueueSectionRow(db: SQLiteDatabase, pending: MutableList<String>, sectionId: String, now: Long) {
        if (!recordOutboxOps) return
        db.rawQuery(
            "SELECT id, notebook_id, name, active_page, portrait_sheet_height, sort_order, updated_at, tag, course_ref " +
                "FROM sections WHERE source = ? AND id = ?",
            arrayOf(LOCAL, sectionId),
        ).use { c ->
            if (!c.moveToFirst()) return
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.UpsertSection(
                    id = c.getString(0),
                    notebookId = c.getString(1),
                    name = c.getString(2),
                    activePage = c.getInt(3),
                    portraitSheetHeight = c.getFloat(4),
                    sortOrder = c.getInt(5),
                    updatedAt = c.getLong(6),
                    tag = c.getString(7),
                    courseRef = c.getString(8),
                ),
                now,
            )
        }
    }

    private fun enqueueSourceRow(
        db: SQLiteDatabase,
        pending: MutableList<String>,
        notebookId: String,
        sha256: String,
        now: Long,
    ) {
        if (!recordOutboxOps) return
        db.rawQuery(
            "SELECT sha256, name, kind, page_count, last_page, recent_pages, sort_order, origin, external_source_id, external_url " +
                "FROM sources WHERE source = ? AND notebook_id = ? AND sha256 = ?",
            arrayOf(LOCAL, notebookId, sha256),
        ).use { c ->
            if (!c.moveToFirst()) return
            maybeEnqueue(
                db,
                pending,
                WbOpPayload.UpsertSource(
                    notebookId = notebookId,
                    source = Source(
                        sha256 = c.getString(0),
                        name = c.getString(1),
                        kind = c.getString(2),
                        pageCount = c.getInt(3),
                        lastPage = c.getInt(4),
                        recentPages = WhiteboardSchema.decodeRecentPages(c.getString(5)),
                        sortOrder = c.getInt(6),
                        origin = c.getString(7),
                        externalSourceId = c.getString(8),
                        externalUrl = c.getString(9),
                    ),
                ),
                now,
            )
        }
    }

    private fun readyDb(): SQLiteDatabase {
        val db = dbHelper.writableDatabase
        if (!seeded) {
            if (count(db, "SELECT COUNT(*) FROM notebooks WHERE source = ? AND deleted_at = 0", LOCAL) == 0) {
                db.transaction {
                    seedDefault(db)
                    normalizeActive(db)
                }
            }
            seeded = true
        }
        return db
    }

    private fun <T> SQLiteDatabase.transaction(block: () -> T): T {
        beginTransaction()
        try {
            val result = block()
            setTransactionSuccessful()
            return result
        } finally {
            endTransaction()
        }
    }

    private fun seedDefault(db: SQLiteDatabase) {
        val now = System.currentTimeMillis()
        insertNotebook(db, DEFAULT_NOTEBOOK_ID, DEFAULT_NOTEBOOK_NAME, DEFAULT_NOTEBOOK_COLOR, "", 0, now)
        insertSection(db, DEFAULT_SECTION_ID, DEFAULT_NOTEBOOK_ID, DEFAULT_SECTION_NAME, 0, DEFAULT_PORTRAIT_SHEET_HEIGHT, 0, now)
        insertPage(db, DEFAULT_SECTION_ID, 0, "page-1", DEFAULT_PAPER_TEMPLATE)
        setActiveMeta(db, DEFAULT_NOTEBOOK_ID, DEFAULT_SECTION_ID)
    }

    private fun readManifest(db: SQLiteDatabase): NotebookManifest {
        val sectionsByNotebook = HashMap<String, MutableList<SectionMeta>>()
        db.rawQuery(
            "SELECT s.id, s.notebook_id, s.name, s.updated_at, " +
                "(SELECT COUNT(*) FROM pages p WHERE p.source = s.source AND p.section_id = s.id AND p.deleted_at = 0), " +
                "s.tag, s.course_ref " +
                "FROM sections s WHERE s.source = ? AND s.deleted_at = 0 ORDER BY s.sort_order ASC, s.id ASC",
            arrayOf(LOCAL),
        ).use { c ->
            while (c.moveToNext()) {
                val section = SectionMeta(
                    id = c.getString(0),
                    notebookId = c.getString(1),
                    name = c.getString(2),
                    pageCount = c.getInt(4),
                    updatedAt = c.getLong(3),
                    tag = c.getString(5),
                    courseRef = c.getString(6),
                )
                sectionsByNotebook.getOrPut(section.notebookId) { mutableListOf() }.add(section)
            }
        }

        val sourcesByNotebook = HashMap<String, MutableList<Source>>()
        db.rawQuery(
            "SELECT notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order, origin, external_source_id, external_url " +
                "FROM sources WHERE source = ? AND deleted_at = 0 ORDER BY sort_order ASC, sha256 ASC",
            arrayOf(LOCAL),
        ).use { c ->
            while (c.moveToNext()) {
                val notebookId = c.getString(0)
                sourcesByNotebook.getOrPut(notebookId) { mutableListOf() }.add(
                    Source(
                        sha256 = c.getString(1),
                        name = c.getString(2),
                        kind = c.getString(3),
                        pageCount = c.getInt(4),
                        lastPage = c.getInt(5),
                        recentPages = WhiteboardSchema.decodeRecentPages(c.getString(6)),
                        sortOrder = c.getInt(7),
                        origin = c.getString(8),
                        externalSourceId = c.getString(9),
                        externalUrl = c.getString(10),
                    ),
                )
            }
        }

        val notebooks = db.rawQuery(
            "SELECT id, name, color, updated_at, work_dir, active_source_sha256, origin, external_notebook_id, external_synced_at " +
                "FROM notebooks WHERE source = ? AND deleted_at = 0 ORDER BY sort_order ASC, id ASC",
            arrayOf(LOCAL),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    add(
                        Notebook(
                            id = id,
                            name = c.getString(1),
                            color = c.getString(2),
                            updatedAt = c.getLong(3),
                            sections = sectionsByNotebook[id].orEmpty(),
                            workDir = c.getString(4),
                            sources = sourcesByNotebook[id].orEmpty(),
                            activeSourceSha256 = c.getString(5),
                            origin = c.getString(6),
                            externalNotebookId = c.getString(7),
                            externalSyncedAt = c.getLong(8),
                        ),
                    )
                }
            }
        }

        val activeNotebook = notebooks.firstOrNull { it.id == meta(db, WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID) }
            ?: notebooks.first()
        val activeSection = activeNotebook.sections.firstOrNull { it.id == meta(db, WhiteboardSchema.META_ACTIVE_SECTION_ID) }
            ?: activeNotebook.sections.first()
        return NotebookManifest(notebooks, activeNotebook.id, activeSection.id)
    }

    private fun normalizeActive(db: SQLiteDatabase): NotebookManifest {
        val manifest = readManifest(db)
        setActiveMeta(db, manifest.activeNotebookId, manifest.activeSectionId)
        return manifest
    }

    private fun insertNotebook(
        db: SQLiteDatabase,
        id: String,
        name: String,
        color: String,
        workDir: String,
        sortOrder: Int,
        updatedAt: Long,
        origin: String = "local",
    ) {
        val values = ContentValues().apply {
            put("source", LOCAL)
            put("id", id)
            put("name", name)
            put("color", color)
            put("work_dir", workDir)
            put("sort_order", sortOrder)
            put("updated_at", updatedAt)
            put("origin", origin)
            put("deleted_at", 0)
        }
        db.insertWithOnConflict("notebooks", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun insertSection(
        db: SQLiteDatabase,
        id: String,
        notebookId: String,
        name: String,
        activePage: Int,
        sheetHeight: Float,
        sortOrder: Int,
        updatedAt: Long,
        tag: String = "",
        courseRef: String = "",
    ) {
        val values = ContentValues().apply {
            put("source", LOCAL)
            put("id", id)
            put("notebook_id", notebookId)
            put("tag", tag)
            put("course_ref", courseRef)
            put("name", name)
            put("active_page", activePage)
            put("portrait_sheet_height", sheetHeight)
            put("sort_order", sortOrder)
            put("updated_at", updatedAt)
            put("deleted_at", 0)
        }
        db.insertWithOnConflict("sections", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun insertPage(
        db: SQLiteDatabase,
        sectionId: String,
        pageIndex: Int,
        pageId: String,
        background: WbPaperTemplate,
        tag: ScratchTag = ScratchTag(),
    ) {
        val values = ContentValues().apply {
            put("problem_id", tag.problemId)
            put("scratch", tag.scratch)
            put("source", LOCAL)
            put("section_id", sectionId)
            put("page_index", pageIndex)
            put("id", pageId)
            put("background", WhiteboardSchema.paperTemplateToDb(background))
            put("deleted_at", 0)
        }
        db.insertWithOnConflict("pages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun insertStrokeRow(db: SQLiteDatabase, sectionId: String, pageId: String, zOrder: Int, stroke: WbStroke) {
        val payload = WhiteboardSchema.strokeToDbPayload(stroke)
        val values = ContentValues().apply {
            put("source", LOCAL)
            put("section_id", sectionId)
            put("page_id", pageId)
            put("id", stroke.id)
            put("z_order", zOrder)
            put("tool", WhiteboardSchema.wbToolToDb(stroke.tool))
            put("color", stroke.color)
            put("size", stroke.size)
            put("inputs_blob", payload.inputsBlob)
            put("shape_points_json", payload.shapePointsJson)
            put("deleted_at", 0)
        }
        db.insertWithOnConflict("strokes", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun touchNotebook(db: SQLiteDatabase, notebookId: String, now: Long) {
        db.update(
            "notebooks",
            ContentValues().apply { put("updated_at", now) },
            "source = ? AND id = ?",
            arrayOf(LOCAL, notebookId),
        )
    }

    private fun touchSection(db: SQLiteDatabase, sectionId: String, now: Long) {
        db.update(
            "sections",
            ContentValues().apply { put("updated_at", now) },
            "source = ? AND id = ?",
            arrayOf(LOCAL, sectionId),
        )
    }

    private fun setActiveMeta(db: SQLiteDatabase, notebookId: String, sectionId: String) {
        putMeta(db, WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID, notebookId)
        putMeta(db, WhiteboardSchema.META_ACTIVE_SECTION_ID, sectionId)
    }

    private fun putMeta(db: SQLiteDatabase, key: String, value: String) {
        val values = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        db.insertWithOnConflict("app_meta", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun meta(db: SQLiteDatabase, key: String): String? =
        db.rawQuery("SELECT value FROM app_meta WHERE key = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private fun count(db: SQLiteDatabase, sql: String, vararg args: String): Int =
        db.rawQuery(sql, args).use { c ->
            c.moveToFirst()
            c.getInt(0)
        }

    private fun nextSort(db: SQLiteDatabase, table: String, notebookId: String?): Int =
        if (notebookId == null) {
            count(db, "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM $table WHERE source = ?", LOCAL)
        } else {
            count(db, "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM $table WHERE source = ? AND notebook_id = ?", LOCAL, notebookId)
        }

    private fun pageIdAt(db: SQLiteDatabase, sectionId: String, pageIndex: Int): String =
        db.rawQuery(
            "SELECT id FROM pages WHERE source = ? AND section_id = ? AND page_index = ? AND deleted_at = 0",
            arrayOf(LOCAL, sectionId, pageIndex.toString()),
        ).use { c ->
            c.moveToFirst()
            c.getString(0)
        }

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
}

fun WbOpPayload.opTypeName(): String = when (this) {
    is WbOpPayload.UpsertNotebook -> "upsert_notebook"
    is WbOpPayload.DeleteNotebook -> "delete_notebook"
    is WbOpPayload.UpsertSection -> "upsert_section"
    is WbOpPayload.DeleteSection -> "delete_section"
    is WbOpPayload.UpsertPage -> "upsert_page"
    is WbOpPayload.DeletePage -> "delete_page"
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
