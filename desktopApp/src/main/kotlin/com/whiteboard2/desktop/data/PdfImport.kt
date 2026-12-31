package com.whiteboard2.desktop.data

import com.whiteboard2.model.Source
import org.apache.pdfbox.Loader
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * Copies [file] to where all PDFs are, under the name that the tablet and the server would give it too.
 * Throws an [IOException] when it can't be read as a PDF.
 */
fun importPdf(file: File, pdfsDir: File): Source {
    pdfsDir.mkdirs()
    val copy = File.createTempFile("import", ".tmp", pdfsDir)
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(file.inputStream(), digest).use { Files.copy(it, copy.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        val pageCount = Loader.loadPDF(copy).use { it.numberOfPages }
        if (pageCount == 0) throw IOException("${file.name} has no pages")
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val target = File(pdfsDir, "$sha256.pdf")
        if (!target.isFile) Files.move(copy.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return Source(sha256 = sha256, name = file.name, pageCount = pageCount)
    } finally {
        copy.delete()
    }
}
