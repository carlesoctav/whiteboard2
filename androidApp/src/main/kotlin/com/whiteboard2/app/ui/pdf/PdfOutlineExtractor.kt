package com.whiteboard2.app.ui.pdf

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class TocNode(
    val id: String,
    val title: String,
    val pageIndex: Int,
    val depth: Int,
    val children: List<TocNode>,
)

object PdfOutlineExtractor {
    private val initialized = AtomicBoolean(false)
    private val cache = ConcurrentHashMap<String, List<TocNode>>()

    private fun ensureInitialized(context: Context) {
        if (initialized.compareAndSet(false, true)) {
            PDFBoxResourceLoader.init(context.applicationContext)
        }
    }

    suspend fun extract(
        context: Context,
        pdfFile: File,
        cacheKey: String,
    ): List<TocNode> {
        cache[cacheKey]?.let { return it }
        return withContext(Dispatchers.IO) {
            ensureInitialized(context)
            val nodes = PDDocument.load(pdfFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                val outline = doc.documentCatalog.documentOutline ?: return@use emptyList()
                val pageIndexByCos = HashMap<COSDictionary, Int>(doc.numberOfPages)
                doc.pages.forEachIndexed { idx, page ->
                    pageIndexByCos[page.cosObject] = idx
                }
                extractChildren(
                    parent = outline,
                    doc = doc,
                    pageIndexByCos = pageIndexByCos,
                    depth = 0,
                    idPrefix = "",
                )
            }
            cache[cacheKey] = nodes
            nodes
        }
    }

    private fun extractChildren(
        parent: PDOutlineNode,
        doc: PDDocument,
        pageIndexByCos: Map<COSDictionary, Int>,
        depth: Int,
        idPrefix: String,
    ): List<TocNode> {
        val result = ArrayList<TocNode>()
        var item: PDOutlineItem? = parent.firstChild
        var index = 0
        while (item != null) {
            val nodeId = if (idPrefix.isEmpty()) "$index" else "$idPrefix.$index"
            val title = item.title?.trim().orEmpty().ifBlank { "Untitled" }
            val page = item.findDestinationPage(doc)
            val pageIndex = if (page != null) pageIndexByCos[page.cosObject] ?: -1 else -1
            val children = extractChildren(
                parent = item,
                doc = doc,
                pageIndexByCos = pageIndexByCos,
                depth = depth + 1,
                idPrefix = nodeId,
            )
            result.add(
                TocNode(
                    id = nodeId,
                    title = title,
                    pageIndex = pageIndex,
                    depth = depth,
                    children = children,
                ),
            )
            item = item.nextSibling
            index += 1
        }
        return result
    }
}
