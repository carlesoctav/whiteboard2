package com.whiteboard2.desktop.data

import com.whiteboard2.desktop.DesktopWhiteboardViewModel
import com.whiteboard2.model.NotebookSource
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PdfImportTest {
    @TempDir
    lateinit var root: Path

    private fun pdf(name: String, pages: Int): File = root.resolve(name).toFile().also { file ->
        PDDocument().use { document ->
            repeat(pages) { document.addPage(PDPage()) }
            document.save(file)
        }
    }

    @Test
    fun `a PDF is copied and anything else leaves nothing behind`() {
        val pdfs = root.resolve("pdfs").toFile()
        val file = pdf("Rudin.pdf", 3)
        val source = importPdf(file, pdfs)
        assertEquals(source, importPdf(file, pdfs))
        assertEquals("Rudin.pdf" to 3, source.name to source.pageCount)
        assertContentEquals(file.readBytes(), File(pdfs, "${source.sha256}.pdf").readBytes())

        val text = root.resolve("notes.pdf").toFile().apply { writeText("not a PDF") }
        assertFailsWith<IOException> { importPdf(text, pdfs) }
        assertEquals(listOf("${source.sha256}.pdf"), pdfs.list()!!.toList())
    }

    @Test
    fun `a local notebook keeps its PDFs and their pages`() {
        val vm = DesktopWhiteboardViewModel(root)
        assertEquals(NotebookSource.LOCAL, vm.activeSource)
        val id = vm.activeNotebookId
        val a = importPdf(pdf("a.pdf", 3), vm.sourceFile("x").parentFile)
        val b = importPdf(pdf("b.pdf", 5), vm.sourceFile("x").parentFile)
        vm.attachSources(id, listOf(a))
        vm.saveBookPage(id, a.sha256, 2)
        vm.attachSources(id, listOf(a, b))
        vm.setActiveBook(id, b.sha256)
        assertEquals(listOf("a.pdf" to 2, "b.pdf" to 0), vm.activeNotebook!!.sources.map { it.name to it.lastPage })
        assertEquals(b.sha256, vm.activeNotebook!!.activeSource?.sha256)

        vm.removeSource(id, b.sha256)
        assertEquals(a.sha256, vm.activeNotebook!!.activeSource?.sha256)
        assertTrue(vm.sourceFile(b.sha256).isFile)
    }
}
