package com.whiteboard2.app.export

import android.content.Context
import android.graphics.pdf.PdfDocument
import androidx.core.util.AtomicFile
import com.whiteboard2.app.ink.InkCanvasView
import com.whiteboard2.app.ink.InkDocument
import com.whiteboard2.app.ink.InkPage
import com.whiteboard2.app.ink.PORTRAIT_SHEET_WIDTH
import java.io.File
import kotlin.math.roundToInt

const val EXPORTS_DIR_NAME = "exports"
private const val MIN_PDF_HEIGHT_PT = 400

fun resolvePdfPageDimensions(document: InkDocument): Pair<Int, Int> {
    val width = PORTRAIT_SHEET_WIDTH.toInt()
    val height = document.canvasHeight.roundToInt().coerceAtLeast(MIN_PDF_HEIGHT_PT)
    return width to height
}

fun safePdfSlug(raw: String): String {
    val slug = raw.trim()
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
    return slug.ifEmpty { "whiteboard" }
}

fun trimTrailingEmptyPages(pages: List<InkPage>): List<InkPage> {
    if (pages.isEmpty()) return listOf(InkPage())
    val lastNonEmptyIndex = pages.indexOfLast { it.strokes.isNotEmpty() || it.images.isNotEmpty() }
    if (lastNonEmptyIndex < 0) return listOf(pages.first())
    return pages.subList(0, lastNonEmptyIndex + 1).toList()
}

fun selectPagesForExport(
    pages: List<InkPage>,
    selectedPageIndices: List<Int>?,
): List<Pair<Int, InkPage>> {
    if (selectedPageIndices == null) {
        return trimTrailingEmptyPages(pages).mapIndexed { idx, page -> (idx + 1) to page }
    }
    val validIndices = selectedPageIndices
        .filter { it in pages.indices }
        .distinct()
        .sorted()
    if (validIndices.isEmpty()) {
        val fallback = pages.firstOrNull() ?: InkPage()
        return listOf(1 to fallback)
    }
    return validIndices.map { idx -> (idx + 1) to pages[idx] }
}

fun exportWhiteboardToPdf(
    context: Context,
    document: InkDocument,
    fileStem: String = "whiteboard",
    selectedPageIndices: List<Int>? = null,
): File {
    val selectedPages = selectPagesForExport(document.pages, selectedPageIndices)
    val (pageWidth, pageHeight) = resolvePdfPageDimensions(document)

    val exportsDir = File(context.cacheDir, EXPORTS_DIR_NAME).apply { mkdirs() }
    val outFile = File(exportsDir, "${safePdfSlug(fileStem)}.pdf")
    val atomicFile = AtomicFile(outFile)

    val pdf = PdfDocument()
    try {
        selectedPages.forEachIndexed { exportIndex, (_, inkPage) ->
            val pageInfo = PdfDocument.PageInfo.Builder(
                pageWidth,
                pageHeight,
                exportIndex + 1,
            ).create()
            val pdfPage = pdf.startPage(pageInfo)
            InkCanvasView.renderPageToCanvas(
                canvas = pdfPage.canvas,
                page = inkPage,
                widthPx = pageWidth.toFloat(),
                heightPx = pageHeight.toFloat(),
                printLightMode = true,
                paperTemplate = inkPage.background,
            )
            pdf.finishPage(pdfPage)
        }

        val stream = atomicFile.startWrite()
        try {
            pdf.writeTo(stream)
            stream.flush()
            atomicFile.finishWrite(stream)
        } catch (t: Throwable) {
            atomicFile.failWrite(stream)
            throw t
        }
    } finally {
        pdf.close()
    }

    return outFile
}
