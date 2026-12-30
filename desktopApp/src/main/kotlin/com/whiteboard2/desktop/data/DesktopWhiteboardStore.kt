package com.whiteboard2.desktop.data

import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.DEFAULT_PAPER_TEMPLATE
import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.DEFAULT_NOTEBOOK_ID
import com.whiteboard2.model.DEFAULT_NOTEBOOK_NAME
import com.whiteboard2.model.DEFAULT_PORTRAIT_SHEET_HEIGHT
import com.whiteboard2.model.DEFAULT_SECTION_ID
import com.whiteboard2.model.DEFAULT_SECTION_NAME
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbStroke
import com.whiteboard2.server.sync.CLEAR_COURSE_ACTIVE_SOURCE_SQL
import com.whiteboard2.server.sync.OTHER_COURSE_SOURCE_SQL
import com.whiteboard2.server.sync.REPLACE_COURSE_SOURCE_SQL
import com.whiteboard2.server.sync.isCourseKind
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.VaultOpEnvelope
import com.whiteboard2.sync.wire.WbOpPayload
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.UUID
import kotlin.io.encoding.Base64
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteOpenMode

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

/** One SQLite workspace file (`local.db` or a mirrored `devices/<id>.db`). */
class WorkspaceDb(
    val file: Path,
    private val source: String,
    val readOnly: Boolean = false,
) : AutoCloseable {
    private val conn: Connection = if (readOnly) {
        val uri = "jdbc:sqlite:file:${file.toAbsolutePath().toUri().rawPath}?mode=ro"
        val config = SQLiteConfig().apply {
            setReadOnly(true)
            setOpenMode(SQLiteOpenMode.OPEN_URI)
        }
        DriverManager.getConnection(uri, config.toProperties()).also { c ->
            c.createStatement().use { st ->
                st.execute("PRAGMA query_only=ON")
            }
        }
    } else {
        DriverManager.getConnection("jdbc:sqlite:$file").also { c ->
            c.createStatement().use { st ->
                st.execute(WhiteboardSchema.PRAGMA_WAL)
                st.execute(WhiteboardSchema.PRAGMA_FOREIGN_KEYS)
                WhiteboardSchema.ensureSchemaUpToDate(
                    tableColumns = { table ->
                        st.executeQuery("PRAGMA table_info($table)").use { rs ->
                            buildSet { while (rs.next()) add(rs.getString("name")) }
                        }
                    },
                    execSql = { sql -> st.execute(sql) },
                )
            }
        }
    }

    private fun <T> query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }

    private fun exec(sql: String, vararg args: Any?) {
        check(!readOnly) { "Cannot write to read-only SQLite database: $file" }
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeUpdate()
        }
    }

    private fun now() = System.currentTimeMillis()

    /** A read-only database isn't migrated, so an old one may lack the course columns. */
    private fun hasColumn(table: String, column: String): Boolean =
        query("SELECT 1 FROM pragma_table_info(?) WHERE name = ?", table, column) { true }.isNotEmpty()

    @Synchronized
    fun meta(key: String): String? =
        query("SELECT value FROM app_meta WHERE key = ?", key) { it.getString(1) }.firstOrNull()

    @Synchronized
    fun setMeta(key: String, value: String) =
        exec("INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)", key, value)

    @Synchronized
    fun seedIfEmpty() {
        check(!readOnly) { "Cannot seed read-only database: $file" }
        if (query("SELECT 1 FROM notebooks WHERE source = ? AND deleted_at = 0 LIMIT 1", source) { 1 }.isNotEmpty()) return
        createNotebook(DEFAULT_NOTEBOOK_ID, DEFAULT_NOTEBOOK_NAME, DEFAULT_NOTEBOOK_COLOR)
        createSection(DEFAULT_SECTION_ID, DEFAULT_NOTEBOOK_ID, DEFAULT_SECTION_NAME)
        setActive(DEFAULT_NOTEBOOK_ID, DEFAULT_SECTION_ID)
    }

    @Synchronized
    fun manifest(): NotebookManifest {
        val courseCols = if (hasColumn("sections", "course_ref")) "s.tag, s.course_ref" else "'', ''"
        val sections = query(
            """
            SELECT s.id, s.notebook_id, s.name, s.updated_at,
                   (SELECT COUNT(*) FROM pages p WHERE p.source = s.source AND p.section_id = s.id AND p.deleted_at = 0),
                   $courseCols
            FROM sections s WHERE s.source = ? AND s.deleted_at = 0 ORDER BY s.sort_order, s.updated_at
            """,
            source,
        ) {
            SectionMeta(
                id = it.getString(1),
                notebookId = it.getString(2),
                name = it.getString(3),
                pageCount = it.getInt(5),
                updatedAt = it.getLong(4),
                tag = it.getString(6),
                courseRef = it.getString(7),
            )
        }.groupBy { it.notebookId }

        val sourcesByNotebook = query(
            """
            SELECT notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                   origin, external_source_id, external_url
            FROM sources WHERE source = ? AND deleted_at = 0 ORDER BY sort_order ASC
            """,
            source,
        ) {
            it.getString(1) to Source(
                sha256 = it.getString(2),
                name = it.getString(3),
                kind = it.getString(4),
                pageCount = it.getInt(5),
                lastPage = it.getInt(6),
                recentPages = WhiteboardSchema.decodeRecentPages(it.getString(7)),
                sortOrder = it.getInt(8),
                origin = it.getString(9),
                externalSourceId = it.getString(10),
                externalUrl = it.getString(11),
            )
        }.groupBy({ it.first }, { it.second })

        val notebooks = query(
            """
            SELECT id, name, color, updated_at, work_dir, active_source_sha256,
                   origin, external_notebook_id, external_synced_at
            FROM notebooks WHERE source = ? AND deleted_at = 0 ORDER BY sort_order, updated_at
            """,
            source,
        ) {
            val id = it.getString(1)
            Notebook(
                id = id,
                name = it.getString(2),
                color = it.getString(3),
                updatedAt = it.getLong(4),
                sections = sections[id].orEmpty(),
                workDir = it.getString(5),
                sources = sourcesByNotebook[id].orEmpty(),
                activeSourceSha256 = it.getString(6),
                origin = it.getString(7),
                externalNotebookId = it.getString(8),
                externalSyncedAt = it.getLong(9),
            )
        }

        if (notebooks.isEmpty()) return NotebookManifest()

        val storedSection = meta(WhiteboardSchema.META_ACTIVE_SECTION_ID)
        val validSection = storedSection?.takeIf { sid -> notebooks.any { n -> n.sections.any { it.id == sid } } }
            ?: notebooks.first { it.sections.isNotEmpty() }.sections.first().id
        val storedNotebook = meta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID)
        val validNotebook = storedNotebook?.takeIf { nid ->
            notebooks.any { it.id == nid && it.sections.any { s -> s.id == validSection } }
        } ?: notebooks.first { n -> n.sections.any { it.id == validSection } }.id
        return NotebookManifest(notebooks, validNotebook, validSection)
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
            FROM strokes WHERE source = ? AND section_id = ? AND deleted_at = 0 ORDER BY z_order
            """,
            source, sectionId,
        ) {
            it.getString(1) to WhiteboardSchema.dbRowToWbStroke(
                it.getString(2), it.getString(3), it.getString(4), it.getFloat(5), it.getBytes(6), it.getString(7),
            )
        }.groupBy({ it.first }, { it.second })

        val imagesByPage = query(
            """
            SELECT page_id, id, x, y, width, height, png_blob, image_sha256
            FROM page_images WHERE source = ? AND section_id = ? AND deleted_at = 0 ORDER BY z_order ASC
            """,
            source, sectionId,
        ) {
            val bytes = it.getBytes(7)
            it.getString(1) to WbImage(
                id = it.getString(2),
                x = it.getFloat(3),
                y = it.getFloat(4),
                width = it.getFloat(5),
                height = it.getFloat(6),
                pngBase64 = if (bytes != null && bytes.isNotEmpty()) Base64.encode(bytes) else "",
                imageSha256 = it.getString(8),
            )
        }.groupBy({ it.first }, { it.second })

        val courseCols = if (hasColumn("pages", "scratch")) "problem_id, scratch" else "'', 0"
        val pages = query(
            "SELECT id, background, $courseCols FROM pages WHERE source = ? AND section_id = ? AND deleted_at = 0 ORDER BY page_index",
            source, sectionId,
        ) {
            val pageId = it.getString(1)
            WbPage(
                id = pageId,
                background = WhiteboardSchema.paperTemplateFromDb(it.getString(2)),
                strokes = strokesByPage[pageId].orEmpty(),
                images = imagesByPage[pageId].orEmpty(),
                problemId = it.getString(3),
                scratch = it.getInt(4),
            )
        }
        return WbDocument(
            activePage = activePage.coerceIn(0, (pages.size - 1).coerceAtLeast(0)),
            pages = pages.ifEmpty { listOf(WbPage()) },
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
                   (SELECT COUNT(*) FROM strokes st WHERE st.source = p.source AND st.section_id = p.section_id AND st.page_id = p.id AND st.deleted_at = 0)
            FROM pages p
            JOIN sections s ON s.source = p.source AND s.id = p.section_id
            JOIN notebooks n ON n.source = s.source AND n.id = s.notebook_id
            WHERE p.source = ? AND p.deleted_at = 0 AND s.deleted_at = 0 AND n.deleted_at = 0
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
    fun syncNotebookSources(
        notebookId: String,
        sources: List<Source>,
        activeSourceSha256: String,
    ) {
        exec("DELETE FROM sources WHERE source = ? AND notebook_id = ?", source, notebookId)
        for (src in sources) {
            exec(
                """
                INSERT INTO sources(
                    source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                    origin, external_source_id, external_url, deleted_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                source,
                notebookId,
                src.sha256,
                src.name,
                src.kind,
                src.pageCount,
                src.lastPage,
                WhiteboardSchema.encodeRecentPages(src.recentPages),
                src.sortOrder,
                src.origin,
                src.externalSourceId,
                src.externalUrl,
            )
        }
        exec(
            "UPDATE notebooks SET active_source_sha256 = ?, updated_at = ? WHERE source = ? AND id = ?",
            activeSourceSha256,
            now(),
            source,
            notebookId,
        )
        exec(CLEAR_COURSE_ACTIVE_SOURCE_SQL, source, notebookId)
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
            source, id, newId("page"), WhiteboardSchema.paperTemplateToDb(DEFAULT_PAPER_TEMPLATE),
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
        exec("DELETE FROM sources WHERE source = ? AND notebook_id = ?", source, notebookId)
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
                "INSERT OR REPLACE INTO strokes(source, section_id, page_id, id, z_order, tool, color, size, inputs_blob, shape_points_json, deleted_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)",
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
            INSERT OR REPLACE INTO page_images(source, section_id, page_id, id, x, y, width, height, z_order, png_blob, image_sha256, deleted_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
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
            image.imageSha256,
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
        val index = query("SELECT COUNT(*) FROM pages WHERE source = ? AND section_id = ? AND deleted_at = 0", source, sectionId) { it.getInt(1) }.single()
        exec(
            "INSERT INTO pages(source, section_id, page_index, id, background, deleted_at) VALUES (?, ?, ?, ?, ?, 0)",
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

    /** Applies incremental Internet Sync writer ops atomically in a single transaction. */
    @Synchronized
    fun applyVaultOps(
        ops: List<VaultOpEnvelope>,
        resolveImageBytes: (sha256: String) -> ByteArray?,
    ) {
        if (ops.isEmpty()) return
        check(!readOnly) { "Cannot apply ops to read-only database: $file" }
        val prevAutoCommit = conn.autoCommit
        conn.autoCommit = false
        try {
            for (env in ops) {
                val payload = InternetSyncJson.decodeFromString(WbOpPayload.serializer(), env.payloadJson)
                applyWbOp(payload, resolveImageBytes)
            }
            conn.commit()
        } catch (t: Throwable) {
            conn.rollback()
            throw t
        } finally {
            conn.autoCommit = prevAutoCommit
        }
    }

    private fun applyWbOp(
        op: WbOpPayload,
        resolveImageBytes: (sha256: String) -> ByteArray?,
    ) {
        when (op) {
            is WbOpPayload.UpsertNotebook -> {
                exec(
                    """
                    INSERT INTO notebooks(
                        source, id, name, color, work_dir, active_source_sha256, sort_order, updated_at,
                        origin, external_notebook_id, external_synced_at, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT(source, id) DO UPDATE SET
                        name = excluded.name,
                        color = excluded.color,
                        work_dir = excluded.work_dir,
                        active_source_sha256 = excluded.active_source_sha256,
                        sort_order = excluded.sort_order,
                        updated_at = excluded.updated_at,
                        origin = excluded.origin,
                        external_notebook_id = excluded.external_notebook_id,
                        external_synced_at = excluded.external_synced_at,
                        deleted_at = 0
                    """,
                    source,
                    op.id,
                    op.name,
                    op.color,
                    op.workDir,
                    op.activeSourceSha256,
                    op.sortOrder,
                    op.updatedAt,
                    op.origin,
                    op.externalNotebookId,
                    op.externalSyncedAt,
                )
                exec(CLEAR_COURSE_ACTIVE_SOURCE_SQL, source, op.id)
            }

            is WbOpPayload.DeleteNotebook -> {
                exec(
                    "UPDATE notebooks SET deleted_at = ? WHERE source = ? AND id = ?",
                    op.deletedAt, source, op.id,
                )
            }

            is WbOpPayload.UpsertSection -> {
                // Not INSERT OR REPLACE: that deletes the old row first, and its pages with it.
                exec(
                    """
                    INSERT INTO sections(
                        source, id, notebook_id, name, active_page, portrait_sheet_height, sort_order, updated_at,
                        tag, course_ref, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT(source, id) DO UPDATE SET
                        notebook_id = excluded.notebook_id,
                        name = excluded.name,
                        active_page = excluded.active_page,
                        portrait_sheet_height = excluded.portrait_sheet_height,
                        sort_order = excluded.sort_order,
                        updated_at = excluded.updated_at,
                        tag = excluded.tag,
                        course_ref = excluded.course_ref,
                        deleted_at = 0
                    """,
                    source,
                    op.id,
                    op.notebookId,
                    op.name,
                    op.activePage,
                    op.portraitSheetHeight.toDouble(),
                    op.sortOrder,
                    op.updatedAt,
                    op.tag,
                    op.courseRef,
                )
            }

            is WbOpPayload.DeleteSection -> {
                exec(
                    "UPDATE sections SET deleted_at = ? WHERE source = ? AND id = ?",
                    op.deletedAt, source, op.id,
                )
            }

            is WbOpPayload.UpsertPage -> {
                exec(
                    """
                    INSERT OR REPLACE INTO pages(
                        source, section_id, page_index, id, background, problem_id, scratch, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, 0)
                    """,
                    source,
                    op.sectionId,
                    op.pageIndex,
                    op.pageId,
                    WhiteboardSchema.paperTemplateToDb(op.background),
                    op.problemId,
                    op.scratch,
                )
            }

            is WbOpPayload.DeletePage -> {
                deletePage(op.sectionId, op.pageIndex)
            }

            is WbOpPayload.ClearPage -> {
                exec(
                    "UPDATE strokes SET deleted_at = ? WHERE source = ? AND section_id = ? AND page_id = ?",
                    op.deletedAt, source, op.sectionId, op.pageId,
                )
                exec(
                    "UPDATE page_images SET deleted_at = ? WHERE source = ? AND section_id = ? AND page_id = ?",
                    op.deletedAt, source, op.sectionId, op.pageId,
                )
            }

            is WbOpPayload.AddStrokes -> {
                val maxZ = query(
                    "SELECT COALESCE(MAX(z_order), -1) FROM strokes WHERE source = ? AND section_id = ? AND page_id = ?",
                    source, op.sectionId, op.pageId,
                ) { it.getInt(1) }.single()
                var z = maxOf(maxZ + 1, op.startZOrder)
                for (stroke in op.strokes) {
                    val payload = WhiteboardSchema.strokeToDbPayload(stroke)
                    exec(
                        """
                        INSERT OR REPLACE INTO strokes(
                            source, section_id, page_id, id, z_order, tool, color, size, inputs_blob, shape_points_json, deleted_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                        """,
                        source,
                        op.sectionId,
                        op.pageId,
                        stroke.id,
                        z++,
                        WhiteboardSchema.wbToolToDb(stroke.tool),
                        stroke.color,
                        stroke.size.toDouble(),
                        payload.inputsBlob,
                        payload.shapePointsJson,
                    )
                }
                touch(op.sectionId)
            }

            is WbOpPayload.EraseStrokes -> {
                for (strokeId in op.strokeIds) {
                    exec(
                        "UPDATE strokes SET deleted_at = ? WHERE source = ? AND section_id = ? AND page_id = ? AND id = ?",
                        op.deletedAt, source, op.sectionId, op.pageId, strokeId,
                    )
                }
                touch(op.sectionId)
            }

            is WbOpPayload.UpsertPageImage -> {
                val bytes = when {
                    op.image.pngBase64.isNotBlank() -> Base64.decode(op.image.pngBase64)
                    op.image.imageSha256.isNotBlank() -> resolveImageBytes(op.image.imageSha256) ?: ByteArray(0)
                    else -> ByteArray(0)
                }
                exec(
                    """
                    INSERT OR REPLACE INTO page_images(
                        source, section_id, page_id, id, x, y, width, height, z_order, png_blob, image_sha256, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    """,
                    source,
                    op.sectionId,
                    op.pageId,
                    op.image.id,
                    op.image.x.toDouble(),
                    op.image.y.toDouble(),
                    op.image.width.toDouble(),
                    op.image.height.toDouble(),
                    op.zOrder,
                    bytes,
                    op.image.imageSha256,
                )
                touch(op.sectionId)
            }

            is WbOpPayload.UpdatePageImage -> {
                exec(
                    "UPDATE page_images SET x = ?, y = ?, width = ?, height = ? WHERE source = ? AND section_id = ? AND page_id = ? AND id = ?",
                    op.x.toDouble(),
                    op.y.toDouble(),
                    op.width.toDouble(),
                    op.height.toDouble(),
                    source,
                    op.sectionId,
                    op.pageId,
                    op.imageId,
                )
                touch(op.sectionId)
            }

            is WbOpPayload.DeletePageImage -> {
                exec(
                    "UPDATE page_images SET deleted_at = ? WHERE source = ? AND section_id = ? AND page_id = ? AND id = ?",
                    op.deletedAt, source, op.sectionId, op.pageId, op.imageId,
                )
                touch(op.sectionId)
            }

            is WbOpPayload.UpsertSource -> {
                val src = op.source
                // The hub owns course sources, so a different live blob here is newer than the writer's.
                if (isCourseKind(src.kind) && query(
                        OTHER_COURSE_SOURCE_SQL, source, op.notebookId, src.externalSourceId, src.sha256,
                    ) { true }.isNotEmpty()
                ) {
                    return
                }
                exec(
                    """
                    INSERT OR REPLACE INTO sources(
                        source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                        origin, external_source_id, external_url, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    """,
                    source,
                    op.notebookId,
                    src.sha256,
                    src.name,
                    src.kind,
                    src.pageCount,
                    src.lastPage,
                    WhiteboardSchema.encodeRecentPages(src.recentPages),
                    src.sortOrder,
                    src.origin,
                    src.externalSourceId,
                    src.externalUrl,
                )
            }

            is WbOpPayload.DeleteSource -> {
                exec(
                    "UPDATE sources SET deleted_at = ? WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                    op.deletedAt, source, op.notebookId, op.sha256,
                )
            }

            is WbOpPayload.SetActiveSource -> {
                exec(
                    "UPDATE notebooks SET active_source_sha256 = ?, updated_at = ? WHERE source = ? AND id = ?",
                    op.sha256, op.updatedAt, source, op.notebookId,
                )
                exec(CLEAR_COURSE_ACTIVE_SOURCE_SQL, source, op.notebookId)
            }

            is WbOpPayload.UpdateSourceProgress -> {
                exec(
                    "UPDATE sources SET last_page = ?, recent_pages = ? WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                    op.lastPage,
                    WhiteboardSchema.encodeRecentPages(op.recentPages),
                    source,
                    op.notebookId,
                    op.sha256,
                )
            }

            is WbOpPayload.SetActiveState -> {
                op.activeNotebookId?.let { setMeta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID, it) }
                op.activeSectionId?.let { setMeta(WhiteboardSchema.META_ACTIVE_SECTION_ID, it) }
                op.theme?.let { setMeta(WhiteboardSchema.META_THEME, it) }
                if (op.sectionId != null && op.activePage != null) {
                    setActivePage(op.sectionId!!, op.activePage!!)
                }
            }
        }
    }

    /** Applies hub-managed source ops (`CREATE_NOTEBOOK`, `ATTACH_SOURCE`) cleanly without touching strokes. */
    @Synchronized
    fun applySourceOps(ops: List<SourceOpEnvelope>) {
        if (ops.isEmpty()) return
        check(!readOnly) { "Cannot apply source ops to read-only database: $file" }
        val prevAutoCommit = conn.autoCommit
        conn.autoCommit = false
        try {
            for (op in ops) {
                when (op.opType) {
                    SourceOpType.CREATE_NOTEBOOK -> {
                        val exists = query(
                            "SELECT 1 FROM notebooks WHERE source = ? AND id = ?",
                            source, op.notebookId,
                        ) { 1 }.isNotEmpty()
                        if (!exists) {
                            val sort = query(
                                "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM notebooks WHERE source = ?",
                                source,
                            ) { it.getInt(1) }.single()
                            exec(
                                """
                                INSERT INTO notebooks(
                                    source, id, name, color, work_dir, active_source_sha256, sort_order, updated_at,
                                    origin, external_notebook_id, external_synced_at, deleted_at
                                ) VALUES (?, ?, ?, ?, '', '', ?, ?, ?, '', 0, 0)
                                """,
                                source,
                                op.notebookId,
                                op.name,
                                op.color,
                                sort,
                                op.createdAt,
                                op.origin,
                            )
                            createSection("sec-${op.notebookId}", op.notebookId, DEFAULT_SECTION_NAME)
                        }
                    }

                    SourceOpType.ATTACH_SOURCE -> {
                        val sort = query(
                            "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM sources WHERE source = ? AND notebook_id = ?",
                            source, op.notebookId,
                        ) { it.getInt(1) }.single()
                        exec(
                            """
                            INSERT OR REPLACE INTO sources(
                                source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                                origin, external_source_id, external_url, deleted_at
                            ) VALUES (?, ?, ?, ?, ?, ?, 0, '', ?, ?, ?, ?, 0)
                            """,
                            source,
                            op.notebookId,
                            op.sha256,
                            op.filename,
                            op.kind,
                            op.pageCount,
                            sort,
                            op.origin,
                            op.externalSourceId,
                            op.externalUrl,
                        )
                        val isCourse = isCourseKind(op.kind)
                        if (isCourse) {
                            exec(
                                REPLACE_COURSE_SOURCE_SQL,
                                op.createdAt.coerceAtLeast(1L), source, op.notebookId, op.externalSourceId, op.sha256,
                            )
                        }
                        exec(
                            """
                            UPDATE notebooks
                            SET active_source_sha256 = CASE WHEN active_source_sha256 = '' THEN ? ELSE active_source_sha256 END,
                                updated_at = ?
                            WHERE source = ? AND id = ?
                            """,
                            if (isCourse) "" else op.sha256, op.createdAt, source, op.notebookId,
                        )
                    }
                }
            }
            conn.commit()
        } catch (t: Throwable) {
            conn.rollback()
            throw t
        } finally {
            conn.autoCommit = prevAutoCommit
        }
    }

    @Synchronized
    override fun close() = conn.close()

    companion object {
        fun newId(prefix: String) = "$prefix-${UUID.randomUUID()}"
    }
}

/**
 * Strictly read-only handle used by `wb2 ls`, `wb2 context`, and `wb2 render`.
 * Opens SQLite files with `?mode=ro` + `PRAGMA query_only=ON`; never creates directories,
 * runs DDL, switches WAL mode, or seeds empty databases.
 */
class ReadOnlyWhiteboardStore(
    val local: WorkspaceDb?,
    val device: WorkspaceDb?,
    val deviceLabel: String,
    val deviceId: String?,
) : AutoCloseable {
    override fun close() {
        device?.close()
        local?.close()
    }
}

/**
 * `local.db` = Desktop's own notebooks. `devices/<device_id>.db` = bit-for-bit mirror of a tablet's
 * `whiteboard.db` (LAN presync) or internet-synced vault mirror (`devices/<vault_id>.db`).
 */
class DesktopWhiteboardStore(
    val root: Path = DEFAULT_ROOT,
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
            val file = deviceFile(root, id)
            if (Files.exists(file)) {
                device = WorkspaceDb(file, WhiteboardSchema.SOURCE_LOCAL)
                deviceLabel = local.meta(META_LAST_DEVICE_NAME).orEmpty()
            }
        }
    }

    val active: WorkspaceDb
        get() = if (activeSource == NotebookSource.ANDROID) device!! else local

    /** Closes the mirror, drops stale -wal/-shm, atomically swaps in [dbBytes], and reopens. */
    @Synchronized
    fun replaceDeviceDatabaseAtomically(deviceId: String, deviceName: String, dbBytes: ByteArray) {
        device?.close()
        val target = deviceFile(root, deviceId)
        Files.createDirectories(target.parent)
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

    /** Opens or creates an empty mirror database for [vaultId] if no baseline snapshot has been published yet. */
    @Synchronized
    fun ensureMirrorDatabase(vaultId: String, label: String): WorkspaceDb {
        val target = deviceFile(root, vaultId)
        val current = device
        if (current != null && current.file == target) {
            deviceLabel = label
            return current
        }
        current?.close()
        Files.createDirectories(target.parent)
        val opened = WorkspaceDb(target, WhiteboardSchema.SOURCE_LOCAL)
        device = opened
        deviceLabel = label
        local.setMeta(META_LAST_DEVICE_ID, vaultId)
        local.setMeta(META_LAST_DEVICE_NAME, label)
        return opened
    }

    companion object {
        val DEFAULT_ROOT: Path = Path.of(System.getProperty("user.home"), ".local", "share", "whiteboard2")
        private const val META_LAST_DEVICE_ID = "last_device_id"
        private const val META_LAST_DEVICE_NAME = "last_device_name"

        fun deviceFile(root: Path, deviceId: String): Path =
            root.resolve("devices").resolve(deviceId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".db")

        /**
         * Opens `local.db` and the active remote mirror strictly read-only (`?mode=ro` + `PRAGMA query_only=ON`).
         * Never creates files/directories, runs DDL, changes journal_mode, or seeds empty databases.
         */
        fun openReadOnly(
            root: Path = DEFAULT_ROOT,
            preferredMirrorId: String? = null,
            preferredMirrorLabel: String? = null,
        ): ReadOnlyWhiteboardStore {
            val localFile = root.resolve("local.db")
            val localDb = if (Files.exists(localFile)) {
                WorkspaceDb(localFile, WhiteboardSchema.SOURCE_LOCAL, readOnly = true)
            } else {
                null
            }
            val deviceId = preferredMirrorId?.takeIf { it.isNotBlank() && Files.exists(deviceFile(root, it)) }
                ?: localDb?.meta(META_LAST_DEVICE_ID)
            val deviceFile = deviceId?.let { deviceFile(root, it) }?.takeIf { Files.exists(it) }
            val deviceDb = deviceFile?.let { WorkspaceDb(it, WhiteboardSchema.SOURCE_LOCAL, readOnly = true) }
            val label = preferredMirrorLabel?.takeIf { it.isNotBlank() }
                ?: localDb?.meta(META_LAST_DEVICE_NAME).orEmpty()
            return ReadOnlyWhiteboardStore(
                local = localDb,
                device = deviceDb,
                deviceLabel = label,
                deviceId = deviceId,
            )
        }
    }
}
