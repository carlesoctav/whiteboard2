package com.whiteboard2.desktop.ui

import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class PdfBookTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `pages are drawn as wide as asked and lying pages lie`() = runBlocking {
        val file = root.resolve("a.pdf").toFile()
        PDDocument().use { document ->
            document.addPage(PDPage(PDRectangle(200f, 300f)))
            document.addPage(PDPage(PDRectangle(200f, 300f)).apply { rotation = 90 })
            document.save(file)
        }
        val book = PdfBook.open(file)
        assertEquals(listOf(Size(200f, 300f), Size(300f, 200f)), book.pageSizes)
        assertNull(book.picture(0))
        val first = book.draw(0, 400)!!
        assertEquals(400 to 600, first.width to first.height)
        assertSame(first, book.draw(0, 400))
        assertEquals(600 to 400, book.draw(1, 600)!!.let { it.width to it.height })
        book.close()
        assertNull(book.draw(0, 500))
    }
}
