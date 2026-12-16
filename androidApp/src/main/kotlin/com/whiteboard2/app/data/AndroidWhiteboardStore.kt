package com.whiteboard2.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.DEFAULT_NOTEBOOK_ID
import com.whiteboard2.model.DEFAULT_NOTEBOOK_NAME
import com.whiteboard2.model.DEFAULT_PORTRAIT_SHEET_HEIGHT
import com.whiteboard2.model.DEFAULT_SECTION_ID
import com.whiteboard2.model.DEFAULT_SECTION_NAME
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.NotebookMeta
import com.whiteboard2.model.NotebookPdfMeta
import com.whiteboard2.model.PORTRAIT_SHEET_WIDTH
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbStroke
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private const val LOCAL = WhiteboardSchema.SOURCE_LOCAL

class AndroidWhiteboardStore(context: Context) {
    private val appContext = context.applicationContext
    private val dbHelper = AndroidWhiteboardDatabase(appContext)
    private val dbLock = Any()
    private var seeded = false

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
    ): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            insertNotebook(db, id, name.trim(), color, workDir.trim(), nextSort(db, "notebooks", null), now)
            insertSection(db, initialSectionId, id, DEFAULT_SECTION_NAME, 0, DEFAULT_PORTRAIT_SHEET_HEIGHT, 0, now)
            insertPage(db, initialSectionId, 0, "page-1", WbPaperTemplate.DOTS)
            setActiveMeta(db, id, initialSectionId)
            readManifest(db)
        }
    }

    fun setNotebookPath(notebookId: String, workDir: String): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        db.update(
            "notebooks",
            ContentValues().apply {
                put("work_dir", workDir.trim())
                put("updated_at", System.currentTimeMillis())
            },
            "source = ? AND id = ?",
            arrayOf(LOCAL, notebookId),
        )
        readManifest(db)
    }

    fun addNotebookPdf(
        notebookId: String,
        sha256: String,
        name: String,
        pageCount: Int,
    ): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val exists = db.rawQuery(
                "SELECT 1 FROM notebook_pdfs WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            ).use { it.moveToFirst() }
            if (!exists) {
                val nextOrder = count(
                    db,
                    "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM notebook_pdfs WHERE source = ? AND notebook_id = ?",
                    LOCAL,
                    notebookId,
                )
                val initialRecent = if (pageCount > 0) listOf(0) else emptyList()
                db.insert(
                    "notebook_pdfs",
                    null,
                    ContentValues().apply {
                        put("source", LOCAL)
                        put("notebook_id", notebookId)
                        put("sha256", sha256)
                        put("name", name)
                        put("page_count", pageCount)
                        put("last_page", 0)
                        put("recent_pages", WhiteboardSchema.encodeRecentPages(initialRecent))
                        put("sort_order", nextOrder)
                    },
                )
            }
            db.update(
                "notebooks",
                ContentValues().apply {
                    put("active_pdf_sha256", sha256)
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            )
            readManifest(db)
        }
    }

    fun selectNotebookPdf(notebookId: String, sha256: String): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        db.update(
            "notebooks",
            ContentValues().apply {
                put("active_pdf_sha256", sha256)
                put("updated_at", System.currentTimeMillis())
            },
            "source = ? AND id = ?",
            arrayOf(LOCAL, notebookId),
        )
        readManifest(db)
    }

    fun removeNotebookPdf(notebookId: String, sha256: String): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.delete(
                "notebook_pdfs",
                "source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            )
            val currentActive = db.rawQuery(
                "SELECT active_pdf_sha256 FROM notebooks WHERE source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            ).use { c ->
                c.moveToFirst()
                c.getString(0)
            }
            val nextActive = if (currentActive == sha256) {
                db.rawQuery(
                    "SELECT sha256 FROM notebook_pdfs WHERE source = ? AND notebook_id = ? ORDER BY sort_order ASC, sha256 ASC LIMIT 1",
                    arrayOf(LOCAL, notebookId),
                ).use { c ->
                    if (c.moveToFirst()) c.getString(0) else ""
                }
            } else {
                currentActive
            }
            db.update(
                "notebooks",
                ContentValues().apply {
                    put("active_pdf_sha256", nextActive)
                    put("updated_at", now)
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, notebookId),
            )
            readManifest(db)
        }
    }

    fun recordPdfPageOpened(
        notebookId: String,
        sha256: String,
        pageIndex: Int,
    ): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            val currentRecent = db.rawQuery(
                "SELECT recent_pages FROM notebook_pdfs WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            ).use { c ->
                if (!c.moveToFirst()) return@transaction readManifest(db)
                WhiteboardSchema.decodeRecentPages(c.getString(0))
            }
            val nextRecent = (listOf(pageIndex) + currentRecent.filter { it != pageIndex }).take(5)
            db.update(
                "notebook_pdfs",
                ContentValues().apply {
                    put("last_page", pageIndex)
                    put("recent_pages", WhiteboardSchema.encodeRecentPages(nextRecent))
                },
                "source = ? AND notebook_id = ? AND sha256 = ?",
                arrayOf(LOCAL, notebookId, sha256),
            )
            touchNotebook(db, notebookId, now)
            readManifest(db)
        }
    }

    fun renameNotebook(notebookId: String, name: String): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        db.update(
            "notebooks",
            ContentValues().apply {
                put("name", name.trim())
                put("updated_at", System.currentTimeMillis())
            },
            "source = ? AND id = ?",
            arrayOf(LOCAL, notebookId),
        )
        readManifest(db)
    }

    fun deleteNotebook(notebookId: String): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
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
            if (count(db, "SELECT COUNT(*) FROM notebooks WHERE source = ?", LOCAL) == 0) seedDefault(db)
            normalizeActive(db)
        }
    }

    fun createSection(
        notebookId: String,
        name: String,
        id: String = newId("sec"),
    ): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            insertSection(
                db, id, notebookId, name.trim(), 0, DEFAULT_PORTRAIT_SHEET_HEIGHT,
                nextSort(db, "sections", notebookId), now,
            )
            insertPage(db, id, 0, "page-1", WbPaperTemplate.DOTS)
            touchNotebook(db, notebookId, now)
            setActiveMeta(db, notebookId, id)
            readManifest(db)
        }
    }

    fun renameSection(notebookId: String, sectionId: String, name: String): NotebookManifest =
        synchronized(dbLock) {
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
                readManifest(db)
            }
        }

    fun deleteSection(notebookId: String, sectionId: String): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        val now = System.currentTimeMillis()
        db.transaction {
            db.delete("strokes", "source = ? AND section_id = ?", arrayOf(LOCAL, sectionId))
            db.delete("page_images", "source = ? AND section_id = ?", arrayOf(LOCAL, sectionId))
            db.delete("sections", "source = ? AND id = ? AND notebook_id = ?", arrayOf(LOCAL, sectionId, notebookId))
            val remaining = count(
                db,
                "SELECT COUNT(*) FROM sections WHERE source = ? AND notebook_id = ?",
                LOCAL,
                notebookId,
            )
            if (remaining == 0) {
                val freshId = newId("sec")
                insertSection(db, freshId, notebookId, DEFAULT_SECTION_NAME, 0, DEFAULT_PORTRAIT_SHEET_HEIGHT, 0, now)
                insertPage(db, freshId, 0, "page-1", WbPaperTemplate.DOTS)
            }
            touchNotebook(db, notebookId, now)
            normalizeActive(db)
        }
    }

    fun setActiveSection(notebookId: String, sectionId: String): NotebookManifest = synchronized(dbLock) {
        val db = readyDb()
        db.transaction {
            setActiveMeta(db, notebookId, sectionId)
            normalizeActive(db)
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
            "SELECT id, background FROM pages WHERE source = ? AND section_id = ? ORDER BY page_index ASC",
            arrayOf(LOCAL, sectionId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(c.getString(0) to WhiteboardSchema.paperTemplateFromDb(c.getString(1)))
            }
        }

        val strokesByPage = HashMap<String, MutableList<WbStroke>>()
        db.rawQuery(
            "SELECT page_id, id, tool, color, size, inputs_blob, shape_points_json " +
                "FROM strokes WHERE source = ? AND section_id = ? ORDER BY page_id ASC, z_order ASC",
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
            "SELECT page_id, id, x, y, width, height, png_blob " +
                "FROM page_images WHERE source = ? AND section_id = ? ORDER BY page_id ASC, z_order ASC",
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
                    ),
                )
            }
        }

        val pages = pageRows.map { (id, bg) ->
            WbPage(
                id = id,
                background = bg,
                strokes = strokesByPage[id].orEmpty(),
                images = imagesByPage[id].orEmpty(),
            )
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

    fun insertStroke(sectionId: String, pageId: String, zOrder: Int, stroke: WbStroke) = synchronized(dbLock) {
        val db = readyDb()
        db.transaction {
            insertStrokeRow(db, sectionId, pageId, zOrder, stroke)
            touchSection(db, sectionId, System.currentTimeMillis())
        }
    }

    fun insertStrokesAtPageIndex(sectionId: String, pageIndex: Int, strokes: List<WbStroke>) =
        synchronized(dbLock) {
            val db = readyDb()
            db.transaction {
                val pageId = pageIdAt(db, sectionId, pageIndex)
                var z = db.rawQuery(
                    "SELECT COALESCE(MAX(z_order), -1) + 1 FROM strokes WHERE source = ? AND section_id = ? AND page_id = ?",
                    arrayOf(LOCAL, sectionId, pageId),
                ).use { c ->
                    c.moveToFirst()
                    c.getInt(0)
                }
                for (stroke in strokes) insertStrokeRow(db, sectionId, pageId, z++, stroke)
                touchSection(db, sectionId, System.currentTimeMillis())
            }
        }

    @OptIn(ExperimentalEncodingApi::class)
    fun insertPageImage(sectionId: String, pageIndex: Int, image: WbImage) = synchronized(dbLock) {
        val db = readyDb()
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
                put("id", image.id)
                put("x", image.x)
                put("y", image.y)
                put("width", image.width)
                put("height", image.height)
                put("z_order", z)
                put("png_blob", Base64.decode(image.pngBase64))
            }
            db.insertWithOnConflict("page_images", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            touchSection(db, sectionId, System.currentTimeMillis())
        }
    }

    fun updatePageImage(sectionId: String, imageId: String, x: Float, y: Float, width: Float, height: Float) =
        synchronized(dbLock) {
            val db = readyDb()
            db.transaction {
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
                touchSection(db, sectionId, System.currentTimeMillis())
            }
        }

    fun deletePageImage(sectionId: String, imageId: String) = synchronized(dbLock) {
        val db = readyDb()
        db.transaction {
            db.delete("page_images", "source = ? AND section_id = ? AND id = ?", arrayOf(LOCAL, sectionId, imageId))
            touchSection(db, sectionId, System.currentTimeMillis())
        }
    }

    fun deleteStrokes(sectionId: String, strokeIds: List<String>) = synchronized(dbLock) {
        val db = readyDb()
        db.transaction {
            for (chunk in strokeIds.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.delete(
                    "strokes",
                    "source = ? AND section_id = ? AND id IN ($placeholders)",
                    arrayOf(LOCAL, sectionId, *chunk.toTypedArray()),
                )
            }
            touchSection(db, sectionId, System.currentTimeMillis())
        }
    }

    fun addPage(sectionId: String, pageId: String, background: WbPaperTemplate, selectNewPage: Boolean) =
        synchronized(dbLock) {
            val db = readyDb()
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
                insertPage(db, sectionId, nextIdx, pageId, sectionBackground)
                db.update(
                    "sections",
                    ContentValues().apply {
                        put("updated_at", System.currentTimeMillis())
                        if (selectNewPage) put("active_page", nextIdx)
                    },
                    "source = ? AND id = ?",
                    arrayOf(LOCAL, sectionId),
                )
            }
        }

    fun deletePage(sectionId: String, pageIndex: Int) = synchronized(dbLock) {
        val db = readyDb()
        db.transaction {
            val pageCount = count(db, "SELECT COUNT(*) FROM pages WHERE source = ? AND section_id = ?", LOCAL, sectionId)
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
                    put("updated_at", System.currentTimeMillis())
                },
                "source = ? AND id = ?",
                arrayOf(LOCAL, sectionId),
            )
        }
    }

    fun clearPage(sectionId: String, pageIndex: Int) = synchronized(dbLock) {
        val db = readyDb()
        db.transaction {
            val pageId = pageIdAt(db, sectionId, pageIndex)
            db.delete("strokes", "source = ? AND section_id = ? AND page_id = ?", arrayOf(LOCAL, sectionId, pageId))
            touchSection(db, sectionId, System.currentTimeMillis())
        }
    }

    fun setPageBackground(sectionId: String, pageIndex: Int, background: WbPaperTemplate) =
        synchronized(dbLock) {
            val db = readyDb()
            db.transaction {
                db.update(
                    "pages",
                    ContentValues().apply { put("background", WhiteboardSchema.paperTemplateToDb(background)) },
                    "source = ? AND section_id = ?",
                    arrayOf(LOCAL, sectionId),
                )
                touchSection(db, sectionId, System.currentTimeMillis())
            }
        }

    fun setActivePage(sectionId: String, pageIndex: Int) = synchronized(dbLock) {
        readyDb().update(
            "sections",
            ContentValues().apply { put("active_page", pageIndex) },
            "source = ? AND id = ?",
            arrayOf(LOCAL, sectionId),
        )
    }

    fun updatePortraitSheetHeight(sectionId: String, height: Float) = synchronized(dbLock) {
        readyDb().update(
            "sections",
            ContentValues().apply { put("portrait_sheet_height", height) },
            "source = ? AND id = ?",
            arrayOf(LOCAL, sectionId),
        )
    }

    // ---------------------------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------------------------

    private fun readyDb(): SQLiteDatabase {
        val db = dbHelper.writableDatabase
        if (!seeded) {
            if (count(db, "SELECT COUNT(*) FROM notebooks WHERE source = ?", LOCAL) == 0) {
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
        insertPage(db, DEFAULT_SECTION_ID, 0, "page-1", WbPaperTemplate.DOTS)
        setActiveMeta(db, DEFAULT_NOTEBOOK_ID, DEFAULT_SECTION_ID)
    }

    private fun readManifest(db: SQLiteDatabase): NotebookManifest {
        val sectionsByNotebook = HashMap<String, MutableList<SectionMeta>>()
        db.rawQuery(
            "SELECT s.id, s.notebook_id, s.name, s.updated_at, " +
                "(SELECT COUNT(*) FROM pages p WHERE p.source = s.source AND p.section_id = s.id) " +
                "FROM sections s WHERE s.source = ? ORDER BY s.sort_order ASC, s.id ASC",
            arrayOf(LOCAL),
        ).use { c ->
            while (c.moveToNext()) {
                val section = SectionMeta(
                    id = c.getString(0),
                    notebookId = c.getString(1),
                    name = c.getString(2),
                    pageCount = c.getInt(4),
                    updatedAt = c.getLong(3),
                )
                sectionsByNotebook.getOrPut(section.notebookId) { mutableListOf() }.add(section)
            }
        }

        val pdfsByNotebook = HashMap<String, MutableList<NotebookPdfMeta>>()
        db.rawQuery(
            "SELECT notebook_id, sha256, name, page_count, last_page, recent_pages, sort_order " +
                "FROM notebook_pdfs WHERE source = ? ORDER BY sort_order ASC, sha256 ASC",
            arrayOf(LOCAL),
        ).use { c ->
            while (c.moveToNext()) {
                val notebookId = c.getString(0)
                pdfsByNotebook.getOrPut(notebookId) { mutableListOf() }.add(
                    NotebookPdfMeta(
                        sha256 = c.getString(1),
                        name = c.getString(2),
                        pageCount = c.getInt(3),
                        lastPage = c.getInt(4),
                        recentPages = WhiteboardSchema.decodeRecentPages(c.getString(5)),
                        sortOrder = c.getInt(6),
                    ),
                )
            }
        }

        val notebooks = db.rawQuery(
            "SELECT id, name, color, updated_at, work_dir, active_pdf_sha256 " +
                "FROM notebooks WHERE source = ? ORDER BY sort_order ASC, id ASC",
            arrayOf(LOCAL),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    add(
                        NotebookMeta(
                            id = id,
                            name = c.getString(1),
                            color = c.getString(2),
                            updatedAt = c.getLong(3),
                            sections = sectionsByNotebook[id].orEmpty(),
                            workDir = c.getString(4),
                            pdfs = pdfsByNotebook[id].orEmpty(),
                            activePdfSha256 = c.getString(5),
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
    ) {
        val values = ContentValues().apply {
            put("source", LOCAL)
            put("id", id)
            put("name", name)
            put("color", color)
            put("work_dir", workDir)
            put("sort_order", sortOrder)
            put("updated_at", updatedAt)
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
    ) {
        val values = ContentValues().apply {
            put("source", LOCAL)
            put("id", id)
            put("notebook_id", notebookId)
            put("name", name)
            put("active_page", activePage)
            put("portrait_sheet_height", sheetHeight)
            put("sort_order", sortOrder)
            put("updated_at", updatedAt)
        }
        db.insertWithOnConflict("sections", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun insertPage(db: SQLiteDatabase, sectionId: String, pageIndex: Int, pageId: String, background: WbPaperTemplate) {
        val values = ContentValues().apply {
            put("source", LOCAL)
            put("section_id", sectionId)
            put("page_index", pageIndex)
            put("id", pageId)
            put("background", WhiteboardSchema.paperTemplateToDb(background))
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
            "SELECT id FROM pages WHERE source = ? AND section_id = ? AND page_index = ?",
            arrayOf(LOCAL, sectionId, pageIndex.toString()),
        ).use { c ->
            c.moveToFirst()
            c.getString(0)
        }

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
}
