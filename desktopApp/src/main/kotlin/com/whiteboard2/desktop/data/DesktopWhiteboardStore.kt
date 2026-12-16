package com.whiteboard2.desktop.data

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
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbStroke
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.UUID
import kotlin.io.encoding.Base64

/** Summary row for a recently modified page across notebooks and sections. */
data class RecentPage(
    val notebookId: String,
    val notebookName: String,
    val sectionId: String,
    val sectionName: String,
    val pageIndex: Int,
    val strokeCount: Int,
    val isActive: Boolean,
)

/** One SQLite WAL workspace file (`local.db` or a mirrored `devices/<id>.db`). */
class WorkspaceDb(val file: Path, private val source: String) : AutoCloseable {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:$file").also { c ->
        c.createStatement().use { st ->
            st.execute(WhiteboardSchema.PRAGMA_WAL)
            st.execute(WhiteboardSchema.PRAGMA_FOREIGN_KEYS)
            WhiteboardSchema.ALL_DDL.forEach { st.execute(it) }
            val cols = st.executeQuery("PRAGMA table_info(notebooks)").use { rs ->
                buildSet { while (rs.next()) add(rs.getString("name")) }
            }
            if ("work_dir" !in cols) {
                st.execute("ALTER TABLE notebooks ADD COLUMN work_dir TEXT NOT NULL DEFAULT ''")
            }
            if ("active_pdf_sha256" !in cols) {
                st.execute("ALTER TABLE notebooks ADD COLUMN active_pdf_sha256 TEXT NOT NULL DEFAULT ''")
            }
            if ("pdf_sha256" in cols) {
                st.execute(
                    """
                    INSERT OR IGNORE INTO notebook_pdfs(source, notebook_id, sha256, name, page_count, last_page, recent_pages, sort_order)
                    SELECT source, id, pdf_sha256, pdf_name, pdf_page_count, pdf_last_page, pdf_recent_pages, 0
                    FROM notebooks
                    WHERE pdf_sha256 != ''
                    """.trimIndent(),
                )
                st.execute(
                    """
                    UPDATE notebooks
                    SET active_pdf_sha256 = CASE WHEN active_pdf_sha256 = '' THEN pdf_sha256 ELSE active_pdf_sha256 END,
                        pdf_sha256 = ''
                    WHERE pdf_sha256 != ''
                    """.trimIndent(),
                )
            }
            st.execute(WhiteboardSchema.CREATE_NOTEBOOK_PDFS)
            st.execute(WhiteboardSchema.CREATE_IDX_NOTEBOOK_PDFS)
            st.execute(WhiteboardSchema.CREATE_PAGE_IMAGES)
            st.execute(WhiteboardSchema.CREATE_IDX_PAGE_IMAGES_PAGE)
        }
    }

    private fun <T> query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }

    private fun exec(sql: String, vararg args: Any?) {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeUpdate()
        }
    }

    private fun now() = System.currentTimeMillis()

    @Synchronized
    fun meta(key: String): String? =
        query("SELECT value FROM app_meta WHERE key = ?", key) { it.getString(1) }.firstOrNull()

    @Synchronized
    fun setMeta(key: String, value: String) =
        exec("INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)", key, value)

    @Synchronized
    fun seedIfEmpty() {
        if (query("SELECT 1 FROM notebooks WHERE source = ? LIMIT 1", source) { 1 }.isNotEmpty()) return
        createNotebook(DEFAULT_NOTEBOOK_ID, DEFAULT_NOTEBOOK_NAME, DEFAULT_NOTEBOOK_COLOR)
        createSection(DEFAULT_SECTION_ID, DEFAULT_NOTEBOOK_ID, DEFAULT_SECTION_NAME)
        setActive(DEFAULT_NOTEBOOK_ID, DEFAULT_SECTION_ID)
    }

    @Synchronized
    fun manifest(): NotebookManifest {
        val sections = query(
            """
            SELECT s.id, s.notebook_id, s.name, s.updated_at,
                   (SELECT COUNT(*) FROM pages p WHERE p.source = s.source AND p.section_id = s.id)
            FROM sections s WHERE s.source = ? ORDER BY s.sort_order, s.updated_at
            """,
            source,
        ) { SectionMeta(it.getString(1), it.getString(2), it.getString(3), it.getInt(5), it.getLong(4)) }
            .groupBy { it.notebookId }
        val pdfsByNotebook = query(
            """
            SELECT notebook_id, sha256, name, page_count, last_page, recent_pages, sort_order
            FROM notebook_pdfs WHERE source = ? ORDER BY sort_order ASC
            """,
            source,
        ) {
            it.getString(1) to NotebookPdfMeta(
                sha256 = it.getString(2),
                name = it.getString(3),
                pageCount = it.getInt(4),
                lastPage = it.getInt(5),
                recentPages = WhiteboardSchema.decodeRecentPages(it.getString(6)),
                sortOrder = it.getInt(7),
            )
        }.groupBy({ it.first }, { it.second })
        val notebooks = query(
            "SELECT id, name, color, updated_at, work_dir, active_pdf_sha256 FROM notebooks WHERE source = ? ORDER BY sort_order, updated_at",
            source,
        ) {
            val id = it.getString(1)
            NotebookMeta(
                id = id,
                name = it.getString(2),
                color = it.getString(3),
                updatedAt = it.getLong(4),
                sections = sections[id].orEmpty(),
                workDir = it.getString(5),
                pdfs = pdfsByNotebook[id].orEmpty(),
                activePdfSha256 = it.getString(6),
            )
        }
        val activeSection = meta(WhiteboardSchema.META_ACTIVE_SECTION_ID)
            ?: notebooks.first().sections.first().id
        val activeNotebook = meta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID)
            ?: notebooks.first { n -> n.sections.any { it.id == activeSection } }.id
        return NotebookManifest(notebooks, activeNotebook, activeSection)
    }

    @Synchronized
    fun setActive(notebookId: String, sectionId: String) {
        setMeta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID, notebookId)
        setMeta(WhiteboardSchema.META_ACTIVE_SECTION_ID, sectionId)
    }

    @Synchronized
    fun document(sectionId: String): WbDocument {
        val (activePage, height) = query(
            "SELECT active_page, portrait_sheet_height FROM sections WHERE source = ? AND id = ?",
            source, sectionId,
        ) { it.getInt(1) to it.getFloat(2) }.single()
        val strokesByPage = query(
            """
            SELECT page_id, id, tool, color, size, inputs_blob, shape_points_json
            FROM strokes WHERE source = ? AND section_id = ? ORDER BY z_order
            """,
            source, sectionId,
        ) {
            it.getString(1) to WhiteboardSchema.dbRowToWbStroke(
                it.getString(2), it.getString(3), it.getString(4), it.getFloat(5), it.getBytes(6), it.getString(7),
            )
        }.groupBy({ it.first }, { it.second })
        val imagesByPage = query(
            """
            SELECT page_id, id, x, y, width, height, png_blob
            FROM page_images WHERE source = ? AND section_id = ? ORDER BY z_order ASC
            """,
            source, sectionId,
        ) {
            it.getString(1) to WbImage(
                id = it.getString(2),
                x = it.getFloat(3),
                y = it.getFloat(4),
                width = it.getFloat(5),
                height = it.getFloat(6),
                pngBase64 = Base64.encode(it.getBytes(7)),
            )
        }.groupBy({ it.first }, { it.second })
        val pages = query(
            "SELECT id, background FROM pages WHERE source = ? AND section_id = ? ORDER BY page_index",
            source, sectionId,
        ) {
            val pageId = it.getString(1)
            WbPage(
                id = pageId,
                background = WhiteboardSchema.paperTemplateFromDb(it.getString(2)),
                strokes = strokesByPage[pageId].orEmpty(),
                images = imagesByPage[pageId].orEmpty(),
            )
        }
        return WbDocument(
            activePage = activePage.coerceIn(0, pages.lastIndex),
            pages = pages,
            canvasHeight = height,
        )
    }

    @Synchronized
    fun recentPages(limit: Int = 5): List<RecentPage> {
        val activeNotebookId = meta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID)
        val activeSectionId = meta(WhiteboardSchema.META_ACTIVE_SECTION_ID)
        return query(
            """
            SELECT n.id, n.name, s.id, s.name, s.active_page, p.page_index,
                   (SELECT COUNT(*) FROM strokes st WHERE st.source = p.source AND st.section_id = p.section_id AND st.page_id = p.id)
            FROM pages p
            JOIN sections s ON s.source = p.source AND s.id = p.section_id
            JOIN notebooks n ON n.source = s.source AND n.id = s.notebook_id
            WHERE p.source = ?
            ORDER BY s.updated_at DESC, (CASE WHEN p.page_index = s.active_page THEN 1 ELSE 0 END) DESC, p.page_index DESC
            LIMIT ?
            """,
            source, limit,
        ) {
            val nbId = it.getString(1)
            val secId = it.getString(3)
            val activePage = it.getInt(5)
            val pageIndex = it.getInt(6)
            RecentPage(
                notebookId = nbId,
                notebookName = it.getString(2),
                sectionId = secId,
                sectionName = it.getString(4),
                pageIndex = pageIndex,
                strokeCount = it.getInt(7),
                isActive = nbId == activeNotebookId && secId == activeSectionId && pageIndex == activePage,
            )
        }
    }

    @Synchronized
    fun pageId(sectionId: String, pageIndex: Int): String =
        query(
            "SELECT id FROM pages WHERE source = ? AND section_id = ? AND page_index = ?",
            source, sectionId, pageIndex,
        ) { it.getString(1) }.single()

    @Synchronized
    fun createNotebook(id: String, name: String, color: String, workDir: String = "") {
        val sort = query("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM notebooks WHERE source = ?", source) { it.getInt(1) }.single()
        exec(
            "INSERT INTO notebooks(source, id, name, color, work_dir, sort_order, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            source, id, name, color, workDir.trim(), sort, now(),
        )
    }

    @Synchronized
    fun setNotebookPath(notebookId: String, workDir: String) {
        exec(
            "UPDATE notebooks SET work_dir = ?, updated_at = ? WHERE source = ? AND id = ?",
            workDir.trim(), now(), source, notebookId,
        )
    }

    @Synchronized
    fun syncNotebookPdfs(
        notebookId: String,
        pdfs: List<NotebookPdfMeta>,
        activePdfSha256: String,
    ) {
        exec("DELETE FROM notebook_pdfs WHERE source = ? AND notebook_id = ?", source, notebookId)
        for (pdf in pdfs) {
            exec(
                """
                INSERT INTO notebook_pdfs(source, notebook_id, sha256, name, page_count, last_page, recent_pages, sort_order)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                source,
                notebookId,
                pdf.sha256,
                pdf.name,
                pdf.pageCount,
                pdf.lastPage,
                WhiteboardSchema.encodeRecentPages(pdf.recentPages),
                pdf.sortOrder,
            )
        }
        exec(
            "UPDATE notebooks SET active_pdf_sha256 = ?, updated_at = ? WHERE source = ? AND id = ?",
            activePdfSha256,
            now(),
            source,
            notebookId,
        )
    }

    @Synchronized
    fun createSection(id: String, notebookId: String, name: String) {
        val sort = query(
            "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM sections WHERE source = ? AND notebook_id = ?",
            source, notebookId,
        ) { it.getInt(1) }.single()
        exec(
            "INSERT INTO sections(source, id, notebook_id, name, active_page, portrait_sheet_height, sort_order, updated_at) VALUES (?, ?, ?, ?, 0, ?, ?, ?)",
            source, id, notebookId, name, DEFAULT_PORTRAIT_SHEET_HEIGHT.toDouble(), sort, now(),
        )
        exec(
            "INSERT INTO pages(source, section_id, page_index, id, background) VALUES (?, ?, 0, ?, ?)",
            source, id, newId("page"), WhiteboardSchema.paperTemplateToDb(WbPaperTemplate.DOTS),
        )
    }

    @Synchronized
    fun deleteSection(sectionId: String) {
        exec("DELETE FROM strokes WHERE source = ? AND section_id = ?", source, sectionId)
        exec("DELETE FROM page_images WHERE source = ? AND section_id = ?", source, sectionId)
        exec("DELETE FROM pages WHERE source = ? AND section_id = ?", source, sectionId)
        exec("DELETE FROM sections WHERE source = ? AND id = ?", source, sectionId)
    }

    @Synchronized
    fun deleteNotebook(notebookId: String) {
        query("SELECT id FROM sections WHERE source = ? AND notebook_id = ?", source, notebookId) { it.getString(1) }
            .forEach(::deleteSection)
        exec("DELETE FROM notebook_pdfs WHERE source = ? AND notebook_id = ?", source, notebookId)
        exec("DELETE FROM notebooks WHERE source = ? AND id = ?", source, notebookId)
    }

    @Synchronized
    fun insertStrokes(sectionId: String, pageId: String, strokes: List<WbStroke>) {
        var z = query(
            "SELECT COALESCE(MAX(z_order), -1) FROM strokes WHERE source = ? AND section_id = ? AND page_id = ?",
            source, sectionId, pageId,
        ) { it.getInt(1) }.single()
        for (stroke in strokes) {
            val payload = WhiteboardSchema.strokeToDbPayload(stroke)
            exec(
                "INSERT OR REPLACE INTO strokes(source, section_id, page_id, id, z_order, tool, color, size, inputs_blob, shape_points_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                source, sectionId, pageId, stroke.id, ++z, WhiteboardSchema.wbToolToDb(stroke.tool),
                stroke.color, stroke.size.toDouble(), payload.inputsBlob, payload.shapePointsJson,
            )
        }
        touch(sectionId)
    }

    @Synchronized
    fun deleteStrokes(sectionId: String, strokeIds: Collection<String>) {
        for (id in strokeIds) exec("DELETE FROM strokes WHERE source = ? AND section_id = ? AND id = ?", source, sectionId, id)
        touch(sectionId)
    }

    @Synchronized
    fun insertPageImage(sectionId: String, pageId: String, image: WbImage) {
        val z = query(
            "SELECT COALESCE(MAX(z_order), -1) + 1 FROM page_images WHERE source = ? AND section_id = ? AND page_id = ?",
            source, sectionId, pageId,
        ) { it.getInt(1) }.single()
        exec(
            """
            INSERT OR REPLACE INTO page_images(source, section_id, page_id, id, x, y, width, height, z_order, png_blob)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            source,
            sectionId,
            pageId,
            image.id,
            image.x.toDouble(),
            image.y.toDouble(),
            image.width.toDouble(),
            image.height.toDouble(),
            z,
            Base64.decode(image.pngBase64),
        )
        touch(sectionId)
    }

    @Synchronized
    fun updatePageImage(sectionId: String, imageId: String, x: Float, y: Float, width: Float, height: Float) {
        exec(
            "UPDATE page_images SET x = ?, y = ?, width = ?, height = ? WHERE source = ? AND section_id = ? AND id = ?",
            x.toDouble(),
            y.toDouble(),
            width.toDouble(),
            height.toDouble(),
            source,
            sectionId,
            imageId,
        )
        touch(sectionId)
    }

    @Synchronized
    fun deletePageImage(sectionId: String, imageId: String) {
        exec(
            "DELETE FROM page_images WHERE source = ? AND section_id = ? AND id = ?",
            source,
            sectionId,
            imageId,
        )
        touch(sectionId)
    }

    @Synchronized
    fun addPage(sectionId: String, pageId: String, background: WbPaperTemplate) {
        val index = query("SELECT COUNT(*) FROM pages WHERE source = ? AND section_id = ?", source, sectionId) { it.getInt(1) }.single()
        exec(
            "INSERT INTO pages(source, section_id, page_index, id, background) VALUES (?, ?, ?, ?, ?)",
            source, sectionId, index, pageId, WhiteboardSchema.paperTemplateToDb(background),
        )
        touch(sectionId)
    }

    @Synchronized
    fun deletePage(sectionId: String, pageIndex: Int) {
        clearPage(sectionId, pageIndex)
        exec("DELETE FROM pages WHERE source = ? AND section_id = ? AND page_index = ?", source, sectionId, pageIndex)
        exec("UPDATE pages SET page_index = -page_index WHERE source = ? AND section_id = ? AND page_index > ?", source, sectionId, pageIndex)
        exec("UPDATE pages SET page_index = -page_index - 1 WHERE source = ? AND section_id = ? AND page_index < 0", source, sectionId)
    }

    @Synchronized
    fun clearPage(sectionId: String, pageIndex: Int) {
        exec(
            "DELETE FROM strokes WHERE source = ? AND section_id = ? AND page_id = (SELECT id FROM pages WHERE source = ? AND section_id = ? AND page_index = ?)",
            source, sectionId, source, sectionId, pageIndex,
        )
        exec(
            "DELETE FROM page_images WHERE source = ? AND section_id = ? AND page_id = (SELECT id FROM pages WHERE source = ? AND section_id = ? AND page_index = ?)",
            source, sectionId, source, sectionId, pageIndex,
        )
        touch(sectionId)
    }

    @Synchronized
    fun setPageBackground(sectionId: String, pageIndex: Int, background: WbPaperTemplate) {
        exec(
            "UPDATE pages SET background = ? WHERE source = ? AND section_id = ?",
            WhiteboardSchema.paperTemplateToDb(background), source, sectionId,
        )
        touch(sectionId)
    }

    @Synchronized
    fun setActivePage(sectionId: String, pageIndex: Int) =
        exec("UPDATE sections SET active_page = ? WHERE source = ? AND id = ?", pageIndex, source, sectionId)

    private fun touch(sectionId: String) =
        exec("UPDATE sections SET updated_at = ? WHERE source = ? AND id = ?", now(), source, sectionId)

    @Synchronized
    override fun close() = conn.close()

    companion object {
        fun newId(prefix: String) = "$prefix-${UUID.randomUUID()}"
    }
}

/**
 * `local.db` = Desktop's own notebooks. `devices/<device_id>.db` = bit-for-bit mirror of a tablet's
 * `whiteboard.db`, replaced atomically on every Android full presync.
 */
class DesktopWhiteboardStore(
    private val root: Path = Path.of(System.getProperty("user.home"), ".local", "share", "whiteboard2"),
) {
    private val devicesDir: Path = root.resolve("devices")

    val local: WorkspaceDb
    var device: WorkspaceDb? = null
        private set
    var deviceLabel: String = ""
        private set
    var activeSource: NotebookSource = NotebookSource.LOCAL

    init {
        Files.createDirectories(devicesDir)
        local = WorkspaceDb(root.resolve("local.db"), WhiteboardSchema.SOURCE_LOCAL).also { it.seedIfEmpty() }
        local.meta(META_LAST_DEVICE_ID)?.let { id ->
            val file = deviceFile(id)
            if (Files.exists(file)) {
                device = WorkspaceDb(file, WhiteboardSchema.SOURCE_LOCAL)
                deviceLabel = local.meta(META_LAST_DEVICE_NAME).orEmpty()
            }
        }
    }

    val active: WorkspaceDb
        get() = if (activeSource == NotebookSource.ANDROID) device!! else local

    private fun deviceFile(deviceId: String): Path =
        devicesDir.resolve(deviceId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".db")

    /** Closes the mirror, drops stale -wal/-shm, atomically swaps in [dbBytes], and reopens. */
    @Synchronized
    fun replaceDeviceDatabaseAtomically(deviceId: String, deviceName: String, dbBytes: ByteArray) {
        device?.close()
        val target = deviceFile(deviceId)
        Files.deleteIfExists(Path.of("$target-wal"))
        Files.deleteIfExists(Path.of("$target-shm"))
        val tmp = Path.of("$target.tmp")
        Files.write(tmp, dbBytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        device = WorkspaceDb(target, WhiteboardSchema.SOURCE_LOCAL)
        deviceLabel = deviceName
        local.setMeta(META_LAST_DEVICE_ID, deviceId)
        local.setMeta(META_LAST_DEVICE_NAME, deviceName)
    }

    companion object {
        private const val META_LAST_DEVICE_ID = "last_device_id"
        private const val META_LAST_DEVICE_NAME = "last_device_name"
    }
}
