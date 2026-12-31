package com.whiteboard2.desktop.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.io.File

/** Pages kept as pictures: what is on the screen and a few around it. */
private const val KEPT_PAGES = 8

/** A PDF whose pages are drawn one after the other, since PDFBox can't do two at once. */
class PdfBook private constructor(private val document: PDDocument, /** In points. */ val pageSizes: List<Size>) {
    private val renderer = PDFRenderer(document).apply { isSubsamplingAllowed = true }
    private var isClosed = false
    private val pictures = object : LinkedHashMap<Int, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Int, ImageBitmap>) = size > KEPT_PAGES
    }

    /** The page in any size, to have something while the right one is drawn. */
    fun picture(page: Int): ImageBitmap? = synchronized(pictures) { pictures[page] }

    /** Null when the page can't be drawn or the book is closed. */
    suspend fun draw(page: Int, widthPx: Int): ImageBitmap? {
        picture(page)?.takeIf { it.width == widthPx }?.let { return it }
        return withContext(oneAtATime) {
            if (isClosed) return@withContext null
            val drawn = try {
                renderer.renderImage(page, widthPx / pageSizes[page].width, ImageType.RGB).toComposeImageBitmap()
            } catch (_: Exception) {
                return@withContext null // One broken page is no reason to lose the others.
            }
            synchronized(pictures) { pictures[page] = drawn }
            drawn
        }
    }

    suspend fun close() = withContext(oneAtATime) {
        isClosed = true
        document.close()
    }

    companion object {
        private val oneAtATime = Dispatchers.IO.limitedParallelism(1)

        suspend fun open(file: File): PdfBook = withContext(oneAtATime) {
            val document = Loader.loadPDF(file)
            PdfBook(
                document,
                document.pages.map { page ->
                    val box = page.cropBox
                    if (page.rotation % 180 == 0) Size(box.width, box.height) else Size(box.height, box.width)
                },
            )
        }
    }
}
