package com.whiteboard2.server.render

import androidx.ink.geometry.MutableVec
import com.whiteboard2.db.JdbcSqlDb
import com.whiteboard2.db.RecentPage
import com.whiteboard2.db.WbReader
import com.whiteboard2.ink.buildWbInkStroke
import com.whiteboard2.ink.resolveWbBrushColorArgb
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.PORTRAIT_SHEET_WIDTH
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.server.sync.MirrorAccess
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
    val target: RenderTarget,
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
)

data class RenderedPdfPageInfo(
    val pageId: String,
    val pageNumber: Int,
    val strokeCount: Int,
    val imageCount: Int,
)

data class RenderedPdfBundle(
    val target: RenderTarget,
    val totalPages: Int,
    val pages: List<RenderedPdfPageInfo>,
    val width: Int,
    val height: Int,
    val file: File,
    val cacheHit: Boolean,
)

class JdbcWhiteboardReadStore(
    private val mirrorAccess: MirrorAccess,
) : WhiteboardReadStore {
    /** In a transaction, so that all of [block] sees the same notes. */
    private fun <T> read(vaultId: String, block: (WbReader) -> T): T =
        mirrorAccess.openReadOnlyConnection(vaultId).use { conn -> JdbcSqlDb(conn).transaction { block(WbReader(it)) } }

    override fun readManifest(vaultId: String): NotebookManifest =
        if (mirrorAccess.mirrorDbFile(vaultId) == null) NotebookManifest() else read(vaultId) { it.manifest() }

    override fun readRecentPages(vaultId: String, limit: Int): List<RecentPage> =
        if (mirrorAccess.mirrorDbFile(vaultId) == null) emptyList() else read(vaultId) { it.recentPages(limit) }

    override fun readDocument(vaultId: String, docId: String): WbDocument =
        read(vaultId) { it.document(docId) } ?: throw IllegalArgumentException("No note or problem has the id $docId")

    override fun readItems(vaultId: String, noteId: String): List<Item> = read(vaultId) { it.itemsOf(noteId) }

    override fun readItem(vaultId: String, itemId: String): Item? = read(vaultId) { it.item(itemId) }
}

/** The note whose pages are drawn, or the [problem]. Only a problem can be without a note. */
data class RenderTarget(val notebook: Notebook, val note: NoteMeta?, val problem: ItemMeta? = null) {
    val docId: String = requireNotNull(problem?.id ?: note?.id) { "Nothing to draw" }
    val title: String get() = problem?.title ?: note?.name.orEmpty()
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

    fun readRecentPages(vaultId: String, limit: Int = 5): List<RecentPage> {
        require(limit in 1..50) { "limit must be between 1 and 50" }
        return readStore.readRecentPages(vaultId, limit)
    }

    fun readDocument(vaultId: String, docId: String): WbDocument = readStore.readDocument(vaultId, docId)

    fun readItems(vaultId: String, noteId: String): List<Item> = readStore.readItems(vaultId, noteId)

    fun readItem(vaultId: String, itemId: String): Item? = readStore.readItem(vaultId, itemId)

    private class Selection(val tenantId: String, val writerEpoch: Long, val doc: WbDocument, val pageNumbers: List<Int>)

    private fun select(vaultId: String, target: RenderTarget, pageSpec: String?, maxPages: Int): Selection {
        val meta = mirrorAccess.getMirrorMeta(vaultId)
        val doc = readDocument(vaultId, target.docId)
        check(doc.pages.isNotEmpty()) { "'${target.title}' has no pages." }
        val pageNumbers = if (pageSpec != null) parsePageSpec(pageSpec, doc.pages.size) else listOf(doc.activePage + 1)
        require(pageNumbers.size <= maxPages) { "You asked for ${pageNumbers.size} pages, but one call returns at most $maxPages" }
        return Selection(meta.tenantId, meta.writerEpoch, doc, pageNumbers)
    }

    suspend fun renderPages(
        vaultId: String,
        target: RenderTarget,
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

        val selection = select(vaultId, target, pageSpec, maxPages)
        val targetW = (PORTRAIT_SHEET_WIDTH * scale).toInt()
        val targetH = (selection.doc.canvasHeight * scale).toInt()

        return selection.pageNumbers.map { pageNum ->
            val page = selection.doc.pages[pageNum - 1]
            val contentHash = pageContentHash(page, selection.doc.canvasHeight)
            val cacheKey = sha256Hex("${selection.tenantId}:${selection.writerEpoch}:${page.id}:$contentHash:$normTheme:$scale:$fileExt")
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
                                canvasHeight = selection.doc.canvasHeight,
                                colors = colors,
                                scale = scale,
                                opaqueRgb = fileExt == "jpg",
                                tenantId = selection.tenantId,
                            )
                            val tmp = File(pagesCacheDir, "$cacheKey.$fileExt.tmp-${System.nanoTime()}")
                            try {
                                ImageIO.write(img, fileExt, tmp)
                                Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                                evictLru(pagesCacheDir, maxCacheFiles)
                            } finally {
                                tmp.delete()
                            }
                        }
                    }
                }
                false
            }

            RenderedPage(
                target = target,
                pageId = page.id,
                pageNumber = pageNum,
                totalPages = selection.doc.pages.size,
                strokeCount = page.strokes.size,
                imageCount = page.images.size,
                width = targetW,
                height = targetH,
                format = canonicalFormat,
                mimeType = mimeType,
                file = cacheFile,
                cacheHit = cacheHit,
            )
        }
    }

    suspend fun renderPagesToPdf(
        vaultId: String,
        target: RenderTarget,
        pageSpec: String? = null,
        theme: String = "dark",
        scale: Double = 1.5,
        maxPages: Int = 20,
    ): RenderedPdfBundle {
        val normTheme = theme.lowercase()
        val colors = RenderThemeColors.fromName(normTheme)
        require(scale in 0.5..3.0) { "scale must be between 0.5 and 3.0" }

        val selection = select(vaultId, target, pageSpec, maxPages)
        val targetW = (PORTRAIT_SHEET_WIDTH * scale).toInt()
        val targetH = (selection.doc.canvasHeight * scale).toInt()

        val selected = selection.pageNumbers.map { pageNum ->
            val page = selection.doc.pages[pageNum - 1]
            pageNum to page
        }
        val hashInput = buildString {
            append(selection.tenantId).append(':').append(selection.writerEpoch)
            append(':').append(target.docId)
            append(':').append(normTheme).append(':').append(scale).append(":pdf")
            for ((pageNum, page) in selected) {
                append('|').append(pageNum).append(':').append(page.id).append(':').append(pageContentHash(page, selection.doc.canvasHeight))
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
                        try {
                            PDDocument().use { pdfDoc ->
                                for ((_, page) in selected) {
                                    val img = renderPageToImage(
                                        page = page,
                                        canvasHeight = selection.doc.canvasHeight,
                                        colors = colors,
                                        scale = scale,
                                        opaqueRgb = false,
                                        tenantId = selection.tenantId,
                                    )
                                    val pdPage = PDPage(PDRectangle(PORTRAIT_SHEET_WIDTH, selection.doc.canvasHeight))
                                    pdfDoc.addPage(pdPage)
                                    val pdImg = LosslessFactory.createFromImage(pdfDoc, img)
                                    PDPageContentStream(pdfDoc, pdPage).use { cs ->
                                        cs.drawImage(pdImg, 0f, 0f, PORTRAIT_SHEET_WIDTH, selection.doc.canvasHeight)
                                    }
                                }
                                pdfDoc.save(tmp)
                            }
                            Files.move(tmp.toPath(), cacheFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                            evictLru(pagesCacheDir, maxCacheFiles)
                        } finally {
                            tmp.delete()
                        }
                    }
                }
            }
            false
        }

        return RenderedPdfBundle(
            target = target,
            totalPages = selection.doc.pages.size,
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
