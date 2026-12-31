package com.whiteboard2.ui.items

import com.whiteboard2.model.Item
import com.whiteboard2.model.Notebook

enum class Layer { CANVAS, ITEMS, PDF }

/** Where the PDF reader opens. [page] counts from 0, and is null for the page where the PDF was left. */
data class PdfTarget(val sha256: String, val page: Int?)

/** What covers the canvas. A swipe up goes from the canvas to the items to the PDF, a swipe down back. */
data class Layers(
    val top: Layer = Layer.CANVAS,
    /** The item that [Layer.ITEMS] shows, or showed last. */
    val itemId: String? = null,
    private val pdfFrom: Layer = Layer.CANVAS,
) {
    /** [items] are those of the open note or only the open problem, and [problemId] is the open problem. */
    fun swipeUpOnCanvas(items: List<Item>, problemId: String?): Layers {
        val item = items.firstOrNull { it.id == problemId } ?: items.firstOrNull { it.id == itemId } ?: items.firstOrNull()
        return if (item == null) openPdf() else copy(top = Layer.ITEMS, itemId = item.id)
    }

    fun showItem(id: String): Layers = copy(itemId = id)

    fun openPdf(): Layers = if (top == Layer.PDF) this else copy(top = Layer.PDF, pdfFrom = top)

    /** One step down: from the PDF back to where it was opened. */
    fun down(): Layers = copy(top = if (top == Layer.PDF) pdfFrom else Layer.CANVAS)

    fun toCanvas(): Layers = copy(top = Layer.CANVAS)

    /** The hub can take away the item that is shown. */
    fun without(items: List<Item>): Layers = when {
        items.any { it.id == itemId } -> this
        top == Layer.ITEMS -> copy(top = if (items.isEmpty()) Layer.CANVAS else Layer.ITEMS, itemId = items.firstOrNull()?.id)
        else -> copy(pdfFrom = if (items.isEmpty()) Layer.CANVAS else pdfFrom, itemId = items.firstOrNull()?.id)
    }

    companion object {
        /** The textbook page that [item] names, or the active PDF where it was. */
        fun pdfFor(item: Item, notebook: Notebook): PdfTarget? {
            val sha256 = item.sourceSha256.ifBlank { notebook.activeSource?.sha256.orEmpty() }
            val source = notebook.sources.firstOrNull { it.sha256 == sha256 }
                ?: return notebook.activeSource?.let { PdfTarget(it.sha256, null) }
            val page = (item.sourcePage - 1).takeIf { it >= 0 && (source.pageCount == 0 || it < source.pageCount) }
            return PdfTarget(source.sha256, page)
        }
    }
}
