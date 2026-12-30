package com.whiteboard2.server.render

import androidx.ink.geometry.MutableVec
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.ink.buildWbInkStroke
import com.whiteboard2.ink.resolveWbBrushColorArgb
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.PORTRAIT_SHEET_WIDTH
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.server.sync.MirrorAccess
import com.whiteboard2.server.sync.RecentPageSummary
import com.whiteboard2.server.sync.WhiteboardReadStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.ResultSet
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.math.roundToInt

private const val PAPER_STEP = 32f

data class RenderThemeColors(
    val isDark: Boolean,
    val canvasBgArgb: Int,
    val gridArgb: Int,
    val defaultInkArgb: Int,
) {
    companion object {
        val DARK = RenderThemeColors(
            isDark = true,
            canvasBgArgb = 0xFF16181C.toInt(),
            gridArgb = 0x26ECEEF2,
            defaultInkArgb = 0xFFECEEF2.toInt(),
        )
        val LIGHT = RenderThemeColors(
            isDark = false,
            canvasBgArgb = 0xFFFFFFFF.toInt(),
            gridArgb = 0x241A1A2E,
            defaultInkArgb = 0xFF1A1A2E.toInt(),
        )

        fun fromName(theme: String): RenderThemeColors = when (theme.lowercase()) {
            "dark" -> DARK
            "light" -> LIGHT
            else -> throw IllegalArgumentException("Invalid theme '$theme' (expected 'dark' or 'light')")
        }
    }
}

data class RenderedPage(
    val notebookId: String,
    val notebookName: String,
    val sectionId: String,
    val sectionName: String,
    val pageId: String,
    val pageNumber: Int,
    val totalPages: Int,
    val strokeCount: Int,
    val imageCount: Int,
    val width: Int,
    val height: Int,
    val format: String,
    val mimeType: String,
    val file: File,
    val cacheHit: Boolean,
    val updatedAt: Long,
)

data class RenderedPdfPageInfo(
    val pageId: String,
    val pageNumber: Int,
    val strokeCount: Int,
    val imageCount: Int,
)

data class RenderedPdfBundle(
    val notebookId: String,
    val notebookName: String,
    val sectionId: String,
    val sectionName: String,
    val totalPages: Int,
    val pages: List<RenderedPdfPageInfo>,
    val width: Int,
    val height: Int,
    val file: File,
    val cacheHit: Boolean,
    val updatedAt: Long,
)

class JdbcWhiteboardReadStore(
    private val mirrorAccess: MirrorAccess,
) : WhiteboardReadStore {
    override fun readManifest(vaultId: String): NotebookManifest {
        if (mirrorAccess.mirrorDbFile(vaultId) == null) return NotebookManifest()
        return mirrorAccess.openReadOnlyConnection(vaultId).use { conn ->
            // The desktop reads its mirror without migrating it, so an old one may lack the course columns.
            val courseCols = if (conn.hasColumn("sections", "course_ref")) "s.tag, s.course_ref" else "'', ''"
            val sections = conn.query(
                """
                SELECT s.id, s.notebook_id, s.name, s.updated_at,
                       (SELECT COUNT(*) FROM pages p WHERE p.source = s.source AND p.section_id = s.id AND p.deleted_at = 0),
                       $courseCols
                FROM sections s
                WHERE s.deleted_at = 0
                ORDER BY s.sort_order, s.updated_at
                """.trimIndent(),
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

            val sourcesByNotebook = conn.query(
                """
                SELECT notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                       origin, external_source_id, external_url
                FROM sources
                WHERE deleted_at = 0
                ORDER BY sort_order ASC
                """.trimIndent(),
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

            val notebooks = conn.query(
                """
                SELECT id, name, color, updated_at, work_dir, active_source_sha256,
                       origin, external_notebook_id, external_synced_at
                FROM notebooks
                WHERE deleted_at = 0
                ORDER BY sort_order, updated_at
                """.trimIndent(),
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

            val activeSection = conn.meta(WhiteboardSchema.META_ACTIVE_SECTION_ID)
                ?: notebooks.firstOrNull()?.sections?.firstOrNull()?.id.orEmpty()
            val activeNotebook = conn.meta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID)
                ?: notebooks.firstOrNull { nb -> nb.sections.any { it.id == activeSection } }?.id
                ?: notebooks.firstOrNull()?.id.orEmpty()
            NotebookManifest(notebooks, activeNotebook, activeSection)
        }
    }

    override fun readRecentPages(vaultId: String, limit: Int): List<RecentPageSummary> {
        require(limit in 1..50) { "limit must be between 1 and 50" }
        if (mirrorAccess.mirrorDbFile(vaultId) == null) return emptyList()
        return mirrorAccess.openReadOnlyConnection(vaultId).use { conn ->
            val activeNotebookId = conn.meta(WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID)
            val activeSectionId = conn.meta(WhiteboardSchema.META_ACTIVE_SECTION_ID)
            conn.query(
                """
                SELECT n.id, n.name, s.id, s.name, s.active_page, p.id, p.page_index, s.updated_at,
                       (SELECT COUNT(*) FROM strokes st WHERE st.source = p.source AND st.section_id = p.section_id AND st.page_id = p.id AND st.deleted_at = 0),
                       (SELECT COUNT(*) FROM page_images im WHERE im.source = p.source AND im.section_id = p.section_id AND im.page_id = p.id AND im.deleted_at = 0)
                FROM pages p
                JOIN sections s ON s.source = p.source AND s.id = p.section_id AND s.deleted_at = 0
                JOIN notebooks n ON n.source = s.source AND n.id = s.notebook_id AND n.deleted_at = 0
                WHERE p.deleted_at = 0
                ORDER BY s.updated_at DESC, (CASE WHEN p.page_index = s.active_page THEN 1 ELSE 0 END) DESC, p.page_index DESC
                LIMIT ?
                """.trimIndent(),
                limit,
            ) {
                val nbId = it.getString(1)
                val secId = it.getString(3)
                val activePage = it.getInt(5)
                val pageIndex = it.getInt(7)
                RecentPageSummary(
                    notebookId = nbId,
                    notebookName = it.getString(2),
                    sectionId = secId,
                    sectionName = it.getString(4),
                    pageId = it.getString(6),
                    pageNumber = pageIndex + 1,
                    strokeCount = it.getInt(9),
                    imageCount = it.getInt(10),
                    isActive = nbId == activeNotebookId && secId == activeSectionId && pageIndex == activePage,
                    updatedAt = it.getLong(8),
                )
            }
        }
    }

    override fun readDocument(vaultId: String, sectionId: String): WbDocument =
        mirrorAccess.openReadOnlyConnection(vaultId).use { conn ->
            val (activePage, height) = conn.query(
                "SELECT active_page, portrait_sheet_height FROM sections WHERE id = ? AND deleted_at = 0",
                sectionId,
            ) { it.getInt(1) to it.getFloat(2) }.single()

            val strokesByPage = conn.query(
                """
                SELECT page_id, id, tool, color, size, inputs_blob, shape_points_json
                FROM strokes
                WHERE section_id = ? AND deleted_at = 0
                ORDER BY z_order ASC
                """.trimIndent(),
                sectionId,
            ) {
                it.getString(1) to WhiteboardSchema.dbRowToWbStroke(
                    id = it.getString(2),
                    toolRaw = it.getString(3),
                    color = it.getString(4),
                    size = it.getFloat(5),
                    inputsBlob = it.getBytes(6),
                    shapePointsJson = it.getString(7),
                )
            }.groupBy({ it.first }, { it.second })

            val imagesByPage = conn.query(
                """
                SELECT page_id, id, x, y, width, height, png_blob, image_sha256
                FROM page_images
                WHERE section_id = ? AND deleted_at = 0
                ORDER BY z_order ASC
                """.trimIndent(),
                sectionId,
            ) {
                val blob = it.getBytes(7)
                val sha = it.getString(8)
                it.getString(1) to WbImage(
                    id = it.getString(2),
                    x = it.getFloat(3),
                    y = it.getFloat(4),
                    width = it.getFloat(5),
                    height = it.getFloat(6),
                    pngBase64 = if (blob != null && blob.isNotEmpty()) Base64.encode(blob) else "",
                    imageSha256 = sha,
                )
            }.groupBy({ it.first }, { it.second })

            val courseCols = if (conn.hasColumn("pages", "scratch")) "problem_id, scratch" else "'', 0"
            val pages = conn.query(
                """
                SELECT id, background, $courseCols
                FROM pages
                WHERE section_id = ? AND deleted_at = 0
                ORDER BY page_index ASC
                """.trimIndent(),
                sectionId,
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

            WbDocument(
                activePage = if (pages.isEmpty()) 0 else activePage.coerceIn(0, pages.lastIndex),
                pages = pages,
                canvasHeight = height,
            )
        }
}

class Wb2Renderer(
    private val mirrorAccess: MirrorAccess,
    cacheRoot: File,
    private val maxCacheFiles: Int = 256,
    private val readStore: WhiteboardReadStore = (mirrorAccess as? WhiteboardReadStore) ?: JdbcWhiteboardReadStore(mirrorAccess),
) {
    private val pagesCacheDir = File(cacheRoot, "pages").apply { mkdirs() }
    private val renderSemaphore = Semaphore(2)

    fun readManifest(vaultId: String): NotebookManifest = readStore.readManifest(vaultId)

    fun readRecentPages(vaultId: String, limit: Int = 5): List<RecentPageSummary> {
        require(limit in 1..50) { "limit must be between 1 and 50" }
        return readStore.readRecentPages(vaultId, limit)
    }

    fun readDocument(vaultId: String, sectionId: String): WbDocument = readStore.readDocument(vaultId, sectionId)

    private data class ResolvedRenderTarget(
        val tenantId: String,
        val writerEpoch: Long,
        val notebook: Notebook,
        val section: SectionMeta,
        val doc: WbDocument,
        val pageNumbers: List<Int>,
    )

    private fun resolveRenderTarget(
        vaultId: String,
        notebookOpt: String?,
        sectionOpt: String?,
        pageSpec: String?,
        maxPages: Int,
    ): ResolvedRenderTarget {
        val meta = mirrorAccess.getMirrorMeta(vaultId)
        val manifest = readManifest(vaultId)
        if (manifest.notebooks.isEmpty()) {
            throw IllegalStateException("Mirror database has no notebooks yet.")
        }

        val notebook = if (notebookOpt != null) {
            manifest.notebooks.firstOrNull {
                it.id == notebookOpt || it.name.equals(notebookOpt, ignoreCase = true)
            } ?: throw IllegalArgumentException("Notebook not found: $notebookOpt")
        } else {
            manifest.notebooks.firstOrNull { it.id == manifest.activeNotebookId } ?: manifest.notebooks.first()
        }

        val section = when {
            sectionOpt != null -> {
                val pool = if (notebookOpt != null) notebook.sections else notebook.sections + manifest.notebooks.flatMap { it.sections }
                pool.firstOrNull { it.id == sectionOpt || it.name.equals(sectionOpt, ignoreCase = true) }
                    ?: throw IllegalArgumentException("Section not found: $sectionOpt")
            }
            else -> notebook.sections.firstOrNull { it.id == manifest.activeSectionId }
                ?: notebook.sections.firstOrNull()
                ?: throw IllegalArgumentException("Notebook '${notebook.name}' has no sections")
        }

        val doc = readDocument(vaultId, section.id)
        if (doc.pages.isEmpty()) {
            throw IllegalStateException("Section '${section.name}' has no pages.")
        }

        val pageNumbers = if (pageSpec != null) {
            parsePageSpec(pageSpec, doc.pages.size)
        } else {
            listOf(doc.activePage + 1)
        }
        require(pageNumbers.size <= maxPages) {
            "Requested ${pageNumbers.size} pages, exceeding max_pages=$maxPages"
        }

        return ResolvedRenderTarget(
            tenantId = meta.tenantId,
            writerEpoch = meta.writerEpoch,
            notebook = notebook,
            section = section,
            doc = doc,
            pageNumbers = pageNumbers,
        )
    }

    suspend fun renderPages(
        vaultId: String,
        notebookOpt: String? = null,
        sectionOpt: String? = null,
        pageSpec: String? = null,
        theme: String = "dark",
        scale: Double = 1.5,
        format: String = "png",
        maxPages: Int = 4,
    ): List<RenderedPage> {
        val normTheme = theme.lowercase()
        val colors = RenderThemeColors.fromName(normTheme)
        val normFormat = format.lowercase()
        val (mimeType, fileExt, canonicalFormat) = when (normFormat) {
            "png" -> Triple("image/png", "png", "png")
            "jpeg", "jpg" -> Triple("image/jpeg", "jpg", "jpeg")
            else -> throw IllegalArgumentException("Invalid image format '$format' (expected 'png' or 'jpeg')")
        }
        require(scale in 0.5..3.0) { "scale must be between 0.5 and 3.0" }

        val target = resolveRenderTarget(vaultId, notebookOpt, sectionOpt, pageSpec, maxPages)
        val targetW = (PORTRAIT_SHEET_WIDTH * scale).toInt()
        val targetH = (target.doc.canvasHeight * scale).toInt()

        return target.pageNumbers.map { pageNum ->
            val page = target.doc.pages[pageNum - 1]
            val contentHash = pageContentHash(page, target.doc.canvasHeight)
            val cacheKey = sha256Hex("${target.tenantId}:${target.writerEpoch}:${page.id}:$contentHash:$normTheme:$scale:$fileExt")
            val cacheFile = File(pagesCacheDir, "$cacheKey.$fileExt")

            val cacheHit = if (cacheFile.exists() && cacheFile.length() > 0L) {
                cacheFile.setLastModified(System.currentTimeMillis())
                true
            } else {
                renderSemaphore.withPermit {
                    withContext(Dispatchers.IO) {
                        if (!cacheFile.exists() || cacheFile.length() == 0L) {
                            val img = renderPageToImage(
                                page = page,
                                canvasHeight = target.doc.canvasHeight,
                                colors = colors,
                                scale = scale,
                                opaqueRgb = fileExt == "jpg",
                                tenantId = target.tenantId,
                            )
                            val tmp = File(pagesCacheDir, "$cacheKey.$fileExt.tmp-${System.nanoTime()}")
                            ImageIO.write(img, fileExt, tmp)
                            Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                            evictLru(pagesCacheDir, maxCacheFiles)
                        }
                    }
                }
                false
            }

            RenderedPage(
                notebookId = target.notebook.id,
                notebookName = target.notebook.name,
                sectionId = target.section.id,
                sectionName = target.section.name,
                pageId = page.id,
                pageNumber = pageNum,
                totalPages = target.doc.pages.size,
                strokeCount = page.strokes.size,
                imageCount = page.images.size,
                width = targetW,
                height = targetH,
                format = canonicalFormat,
                mimeType = mimeType,
                file = cacheFile,
                cacheHit = cacheHit,
                updatedAt = target.section.updatedAt,
            )
        }
    }

    suspend fun renderPagesToPdf(
        vaultId: String,
        notebookOpt: String? = null,
        sectionOpt: String? = null,
        pageSpec: String? = null,
        theme: String = "dark",
        scale: Double = 1.5,
        maxPages: Int = 20,
    ): RenderedPdfBundle {
        val normTheme = theme.lowercase()
        val colors = RenderThemeColors.fromName(normTheme)
        require(scale in 0.5..3.0) { "scale must be between 0.5 and 3.0" }

        val target = resolveRenderTarget(vaultId, notebookOpt, sectionOpt, pageSpec, maxPages)
        val targetW = (PORTRAIT_SHEET_WIDTH * scale).toInt()
        val targetH = (target.doc.canvasHeight * scale).toInt()

        val selected = target.pageNumbers.map { pageNum ->
            val page = target.doc.pages[pageNum - 1]
            pageNum to page
        }
        val hashInput = buildString {
            append(target.tenantId).append(':').append(target.writerEpoch)
            append(':').append(target.section.id)
            append(':').append(normTheme).append(':').append(scale).append(":pdf")
            for ((pageNum, page) in selected) {
                append('|').append(pageNum).append(':').append(page.id).append(':').append(pageContentHash(page, target.doc.canvasHeight))
            }
        }
        val cacheKey = sha256Hex(hashInput)
        val cacheFile = File(pagesCacheDir, "$cacheKey.pdf")

        val cacheHit = if (cacheFile.exists() && cacheFile.length() > 0L) {
            cacheFile.setLastModified(System.currentTimeMillis())
            true
        } else {
            renderSemaphore.withPermit {
                withContext(Dispatchers.IO) {
                    if (!cacheFile.exists() || cacheFile.length() == 0L) {
                        val tmp = File(pagesCacheDir, "$cacheKey.pdf.tmp-${System.nanoTime()}")
                        PDDocument().use { pdfDoc ->
                            for ((_, page) in selected) {
                                val img = renderPageToImage(
                                    page = page,
                                    canvasHeight = target.doc.canvasHeight,
                                    colors = colors,
                                    scale = scale,
                                    opaqueRgb = false,
                                    tenantId = target.tenantId,
                                )
                                val pdPage = PDPage(PDRectangle(PORTRAIT_SHEET_WIDTH, target.doc.canvasHeight))
                                pdfDoc.addPage(pdPage)
                                val pdImg = LosslessFactory.createFromImage(pdfDoc, img)
                                PDPageContentStream(pdfDoc, pdPage).use { cs ->
                                    cs.drawImage(pdImg, 0f, 0f, PORTRAIT_SHEET_WIDTH, target.doc.canvasHeight)
                                }
                            }
                            pdfDoc.save(tmp)
                        }
                        Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        evictLru(pagesCacheDir, maxCacheFiles)
                    }
                }
            }
            false
        }

        return RenderedPdfBundle(
            notebookId = target.notebook.id,
            notebookName = target.notebook.name,
            sectionId = target.section.id,
            sectionName = target.section.name,
            totalPages = target.doc.pages.size,
            pages = selected.map { (pageNum, page) ->
                RenderedPdfPageInfo(
                    pageId = page.id,
                    pageNumber = pageNum,
                    strokeCount = page.strokes.size,
                    imageCount = page.images.size,
                )
            },
            width = targetW,
            height = targetH,
            file = cacheFile,
            cacheHit = cacheHit,
            updatedAt = target.section.updatedAt,
        )
    }

    private fun renderPageToImage(
        page: WbPage,
        canvasHeight: Float,
        colors: RenderThemeColors,
        scale: Double,
        opaqueRgb: Boolean,
        tenantId: String,
    ): BufferedImage {
        val w = PORTRAIT_SHEET_WIDTH
        val h = canvasHeight
        val imageType = if (opaqueRgb) BufferedImage.TYPE_INT_RGB else BufferedImage.TYPE_INT_ARGB
        val img = BufferedImage((w * scale).toInt(), (h * scale).toInt(), imageType)
        val g2 = img.createGraphics()
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g2.scale(scale, scale)

            g2.color = Color(colors.canvasBgArgb, true)
            g2.fill(Rectangle2D.Float(0f, 0f, w, h))

            drawPaper(g2, page.background, w, h, colors.gridArgb)

            for (pageImg in page.images) {
                val bytes = resolvePageImageBytes(tenantId, pageImg) ?: continue
                val decoded = ImageIO.read(ByteArrayInputStream(bytes)) ?: continue
                g2.drawImage(
                    decoded,
                    pageImg.x.roundToInt(),
                    pageImg.y.roundToInt(),
                    pageImg.width.roundToInt(),
                    pageImg.height.roundToInt(),
                    null,
                )
            }

            val isLight = !colors.isDark
            val vec = MutableVec()
            for (stroke in page.strokes) {
                val ink = buildWbInkStroke(
                    stroke = stroke,
                    isLightSurface = isLight,
                    defaultInkArgb = colors.defaultInkArgb,
                ) ?: continue
                val shape = ink.shape
                g2.color = Color(
                    resolveWbBrushColorArgb(stroke.tool, stroke.color, isLight, colors.defaultInkArgb),
                    true,
                )
                for (g in 0 until shape.getRenderGroupCount()) {
                    val path = Path2D.Float(Path2D.WIND_NON_ZERO)
                    for (o in 0 until shape.getOutlineCount(g)) {
                        val n = shape.getOutlineVertexCount(g, o)
                        if (n < 3) continue
                        shape.populateOutlinePosition(g, o, 0, vec)
                        path.moveTo(vec.x, vec.y)
                        for (v in 1 until n) {
                            shape.populateOutlinePosition(g, o, v, vec)
                            path.lineTo(vec.x, vec.y)
                        }
                        path.closePath()
                    }
                    g2.fill(path)
                }
            }
        } finally {
            g2.dispose()
        }
        return img
    }

    private fun resolvePageImageBytes(tenantId: String, pageImg: WbImage): ByteArray? {
        if (pageImg.imageSha256.isNotBlank()) {
            val blob = mirrorAccess.resolveBlobFile(tenantId, pageImg.imageSha256)
            if (blob != null && blob.exists()) return blob.readBytes()
        }
        if (pageImg.pngBase64.isNotBlank()) {
            return Base64.decode(pageImg.pngBase64)
        }
        return null
    }

    private fun pageContentHash(page: WbPage, canvasHeight: Float): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(page.id.toByteArray())
        md.update(page.background.name.toByteArray())
        md.update(ByteBuffer.allocate(4).putFloat(canvasHeight).array())
        for (s in page.strokes) {
            md.update(s.id.toByteArray())
            md.update(s.tool.name.toByteArray())
            md.update(s.color.toByteArray())
            md.update(ByteBuffer.allocate(4).putFloat(s.size).array())
            s.encodedInputs?.let { md.update(it.toByteArray()) }
            for (pt in s.points) {
                md.update(ByteBuffer.allocate(12).putFloat(pt.x).putFloat(pt.y).putFloat(pt.pressure).array())
            }
        }
        for (im in page.images) {
            md.update(im.id.toByteArray())
            md.update(ByteBuffer.allocate(16).putFloat(im.x).putFloat(im.y).putFloat(im.width).putFloat(im.height).array())
            if (im.imageSha256.isNotBlank()) {
                md.update(im.imageSha256.toByteArray())
            } else {
                md.update(im.pngBase64.toByteArray())
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

internal fun drawPaper(g2: Graphics2D, template: WbPaperTemplate, w: Float, h: Float, gridArgb: Int) {
    val gridColor = Color(gridArgb, true)
    when (template) {
        WbPaperTemplate.BLANK -> Unit
        WbPaperTemplate.DOTS -> {
            g2.color = gridColor
            val r = 1.6f
            var y = PAPER_STEP
            while (y < h) {
                var x = PAPER_STEP
                while (x < w) {
                    g2.fill(Ellipse2D.Float(x - r, y - r, r * 2f, r * 2f))
                    x += PAPER_STEP
                }
                y += PAPER_STEP
            }
        }
        WbPaperTemplate.GRID -> {
            g2.color = gridColor
            g2.stroke = BasicStroke(1f)
            var x = PAPER_STEP
            while (x < w) { g2.draw(Line2D.Float(x, 0f, x, h)); x += PAPER_STEP }
            var y = PAPER_STEP
            while (y < h) { g2.draw(Line2D.Float(0f, y, w, y)); y += PAPER_STEP }
        }
        WbPaperTemplate.RULED -> {
            g2.color = gridColor
            g2.stroke = BasicStroke(1.2f)
            var y = 64f
            while (y < h) { g2.draw(Line2D.Float(0f, y, w, y)); y += 40f }
        }
        WbPaperTemplate.AXES -> {
            val cx = w / 2f
            val cy = h / 2f
            val faintAlpha = (((gridArgb ushr 24) and 0xFF) * 0.4f).toInt()
            g2.color = Color((faintAlpha shl 24) or (gridArgb and 0x00FFFFFF), true)
            g2.stroke = BasicStroke(1f)
            var x = cx % PAPER_STEP
            while (x < w) { g2.draw(Line2D.Float(x, 0f, x, h)); x += PAPER_STEP }
            var y = cy % PAPER_STEP
            while (y < h) { g2.draw(Line2D.Float(0f, y, w, y)); y += PAPER_STEP }
            g2.color = gridColor
            g2.stroke = BasicStroke(2.4f)
            g2.draw(Line2D.Float(0f, cy, w, cy))
            g2.draw(Line2D.Float(cx, 0f, cx, h))
        }
    }
}

fun parsePageSpec(spec: String, maxPage: Int): List<Int> {
    require(maxPage >= 1) { "Document has no pages" }
    if (spec.trim().equals("all", ignoreCase = true)) {
        return (1..maxPage).toList()
    }
    val result = LinkedHashSet<Int>()
    for (part in spec.split(",")) {
        val token = part.trim()
        require(token.isNotEmpty()) { "Invalid page spec: '$spec'" }
        val dash = token.indexOf('-')
        if (dash >= 0) {
            val start = token.substring(0, dash).toIntOrNull()
                ?: throw IllegalArgumentException("Invalid page range: '$token'")
            val end = token.substring(dash + 1).toIntOrNull()
                ?: throw IllegalArgumentException("Invalid page range: '$token'")
            require(start in 1..end && end <= maxPage) {
                "Page range $start-$end out of range (1..$maxPage)"
            }
            for (p in start..end) result.add(p)
        } else {
            val p = token.toIntOrNull()
                ?: throw IllegalArgumentException("Invalid page number: '$token'")
            require(p in 1..maxPage) { "Page $p out of range (1..$maxPage)" }
            result.add(p)
        }
    }
    return result.toList()
}

internal fun sha256Hex(input: String): String =
    sha256Hex(input.toByteArray())

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun evictLru(dir: File, maxFiles: Int) {
    val files = dir.listFiles { f -> f.isFile && !f.name.contains(".tmp-") } ?: return
    if (files.size <= maxFiles) return
    files.sortBy { it.lastModified() }
    val toDelete = files.size - maxFiles
    for (i in 0 until toDelete) {
        files[i].delete()
    }
}

private fun <T> Connection.query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { ps ->
        args.forEachIndexed { idx, arg -> ps.setObject(idx + 1, arg) }
        ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
    }

private fun Connection.hasColumn(table: String, column: String): Boolean =
    query("SELECT 1 FROM pragma_table_info(?) WHERE name = ?", table, column) { true }.isNotEmpty()

private fun Connection.meta(key: String): String? =
    query("SELECT value FROM app_meta WHERE key = ?", key) { it.getString(1) }.firstOrNull()
