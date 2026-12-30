package com.whiteboard2.server.source

import com.whiteboard2.server.render.evictLru
import com.whiteboard2.server.render.parsePageSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.apache.pdfbox.Loader
import org.apache.pdfbox.io.IOUtils
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.imageio.ImageIO

@Serializable
data class SourceOutlineEntry(
    val title: String,
    val page: Int?,
    val level: Int,
)

@Serializable
data class SourceInfo(
    val pageCount: Int,
    val title: String,
    val author: String,
    val subject: String,
    val fileSizeBytes: Long,
    val outline: List<SourceOutlineEntry>,
)

data class SourcePageResult(
    val pageNumber: Int,
    val text: String?,
    val imageFile: File?,
    val mimeType: String?,
)

class SourceInspector(
    cacheRoot: File,
    private val maxPageCacheFiles: Int = 256,
) {
    private val sourcePagesCacheDir = File(cacheRoot, "source-pages").apply { mkdirs() }
    private val rasterSemaphore = Semaphore(2)

    fun countPages(bytes: ByteArray): Int =
        Loader.loadPDF(bytes, "", null, null, IOUtils.createTempFileOnlyStreamCache()).use { it.numberOfPages }

    suspend fun getSourceInfo(file: File, maxOutlineEntries: Int = 200): SourceInfo =
        withContext(Dispatchers.IO) {
            Loader.loadPDF(file, IOUtils.createTempFileOnlyStreamCache()).use { doc ->
                val info = doc.documentInformation
                val outline = ArrayList<SourceOutlineEntry>()
                val root = doc.documentCatalog.documentOutline
                if (root != null) {
                    collectOutline(doc, root.firstChild, level = 0, maxDepth = 4, maxEntries = maxOutlineEntries, out = outline)
                }
                SourceInfo(
                    pageCount = doc.numberOfPages,
                    title = info?.title.orEmpty(),
                    author = info?.author.orEmpty(),
                    subject = info?.subject.orEmpty(),
                    fileSizeBytes = file.length(),
                    outline = outline,
                )
            }
        }

    suspend fun readSourcePages(
        file: File,
        sha256: String,
        pageSpec: String,
        mode: String = "text",
        dpi: Int = 150,
    ): List<SourcePageResult> {
        val normMode = mode.lowercase()
        require(normMode in setOf("text", "image", "both")) {
            "Invalid mode '$mode' (expected 'text', 'image', or 'both')"
        }
        require(dpi in 72..300) { "dpi must be between 72 and 300" }
        val wantText = normMode == "text" || normMode == "both"
        val wantImage = normMode == "image" || normMode == "both"
        val maxPages = if (wantImage) 3 else 10

        return withContext(Dispatchers.IO) {
            Loader.loadPDF(file, IOUtils.createTempFileOnlyStreamCache()).use { doc ->
                val pages = parsePageSpec(pageSpec, doc.numberOfPages)
                require(pages.size <= maxPages) {
                    "Requested ${pages.size} source pages for mode='$normMode', exceeding limit of $maxPages"
                }

                val stripper = if (wantText) PDFTextStripper() else null
                val renderer = if (wantImage) PDFRenderer(doc) else null

                pages.map { pageNum ->
                    val text = if (stripper != null) {
                        stripper.startPage = pageNum
                        stripper.endPage = pageNum
                        stripper.getText(doc).trim()
                    } else {
                        null
                    }

                    val imgFile = if (renderer != null) {
                        val cached = File(sourcePagesCacheDir, "${sha256}-p${pageNum}-dpi${dpi}.png")
                        if (cached.exists() && cached.length() > 0L) {
                            cached.setLastModified(System.currentTimeMillis())
                        } else {
                            rasterSemaphore.withPermit {
                                if (!cached.exists() || cached.length() == 0L) {
                                    val rendered = renderer.renderImageWithDPI(pageNum - 1, dpi.toFloat(), ImageType.RGB)
                                    val tmp = File(sourcePagesCacheDir, "${sha256}-p${pageNum}-dpi${dpi}.png.tmp-${System.nanoTime()}")
                                    try {
                                        ImageIO.write(rendered, "png", tmp)
                                        Files.move(tmp.toPath(), cached.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                                        evictLru(sourcePagesCacheDir, maxPageCacheFiles)
                                    } finally {
                                        tmp.delete()
                                    }
                                }
                            }
                        }
                        cached
                    } else {
                        null
                    }

                    SourcePageResult(
                        pageNumber = pageNum,
                        text = text,
                        imageFile = imgFile,
                        mimeType = if (imgFile != null) "image/png" else null,
                    )
                }
            }
        }
    }

    private fun collectOutline(
        doc: PDDocument,
        first: PDOutlineItem?,
        level: Int,
        maxDepth: Int,
        maxEntries: Int,
        out: MutableList<SourceOutlineEntry>,
    ) {
        if (level > maxDepth) return
        var item = first
        while (item != null && out.size < maxEntries) {
            val destPage = item.findDestinationPage(doc)
            val pageNum = if (destPage != null) {
                val idx = doc.pages.indexOf(destPage)
                if (idx >= 0) idx + 1 else null
            } else {
                null
            }
            out.add(SourceOutlineEntry(title = item.title.orEmpty().trim(), page = pageNum, level = level))
            if (item.hasChildren()) {
                collectOutline(doc, item.firstChild, level + 1, maxDepth, maxEntries, out)
            }
            item = item.nextSibling
        }
    }
}
