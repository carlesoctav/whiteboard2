package com.whiteboard2.server.typst

import com.whiteboard2.typst.TypstPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

class CheckedTypst(
    /** False when this server has no Typst program. */
    val checked: Boolean,
    /** A PNG of the text on white. Null when it wasn't checked, or is too long for a picture. */
    val preview: ByteArray? = null,
    val warnings: List<String> = emptyList(),
)

/** What is wrong with the text, in words for the AI that wrote it. */
class TypstException(message: String) : IllegalArgumentException(message)

/**
 * Compiles the texts of the AI the way the tablet does. A text is a program that anybody may have
 * written: it gets an empty folder, no network, and little time and memory.
 */
class TypstChecker(
    private val binary: String = "typst",
    private val timeLimitMs: Long = 10_000,
) {
    private val log = LoggerFactory.getLogger(TypstChecker::class.java)
    private val running = Semaphore(MAX_RUNNING)

    @Volatile
    private var foundVersion: String? = null

    /** Null when the program can't be started. It may be installed while the server runs, so that isn't remembered. */
    fun version(): String? = foundVersion ?: try {
        val process = ProcessBuilder(binary, "--version").redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        if (process.waitFor() != 0) null
        else text.trim().removePrefix("typst ").substringBefore(' ').takeIf { it.isNotEmpty() }?.also { foundVersion = it }
    } catch (_: IOException) {
        null
    }

    fun logVersion() {
        val version = version()
        when {
            version == null -> log.warn("'{}' can't be started, so the texts of the AI aren't checked. Install Typst {}.", binary, TypstPage.TYPST_VERSION)
            version != TypstPage.TYPST_VERSION -> log.warn("Typst here is {}, but the tablet has {}: a text may look different there.", version, TypstPage.TYPST_VERSION)
        }
    }

    /** [name] says which text it is, such as "solution". Throws [TypstException] when it doesn't compile. */
    suspend fun check(name: String, text: String): CheckedTypst {
        if (text.isBlank()) throw TypstException("The $name is empty.")
        if (text.length > MAX_LENGTH) throw TypstException("The $name is longer than $MAX_LENGTH characters. Split it.")
        if (runInterruptible(Dispatchers.IO) { version() } == null) return CheckedTypst(checked = false)
        withTimeoutOrNull(WAIT_LIMIT_MS) { running.acquire() }
            ?: throw TypstException("The server is busy checking other texts. Try again in a moment.")
        return try {
            runInterruptible(Dispatchers.IO) { compile(name, text) }
        } finally {
            running.release()
        }
    }

    private fun compile(name: String, text: String): CheckedTypst {
        val dir = Files.createTempDirectory("wb2-typst-").toFile()
        try {
            val root = File(dir, "root").apply { mkdir() }
            val input = File(dir, "in.typ").apply { writeText(TypstPage.document(text)) }
            val errors = File(dir, "errors.txt")
            val command = listOf(
                "sh", "-c", LIMITS + "exec \"$0\" \"$@\"", binary, "compile", "-", "page-{p}.png", "--format", "png",
                "--root", root.path, "--package-path", root.path, "--package-cache-path", root.path,
                "--ignore-system-fonts", "--jobs", "1", "--ppi", PPI.toString(),
            )
            val process = ProcessBuilder(command).directory(dir)
                .redirectInput(input).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(errors)
                .apply {
                    val path = environment()["PATH"]
                    environment().clear()
                    path?.let { environment()["PATH"] = it }
                    for (key in listOf("HTTPS_PROXY", "HTTP_PROXY", "ALL_PROXY")) environment()[key] = NOWHERE
                }
                .start()
            try {
                if (!process.waitFor(timeLimitMs, TimeUnit.MILLISECONDS)) {
                    throw TypstException(
                        "The $name took longer than ${timeLimitMs / 1000} seconds to compile. " +
                            "Look for a loop that doesn't end, or draw something simpler.",
                    )
                }
            } finally {
                process.destroyForcibly().waitFor()
            }
            val messages = readMessages(errors.inputStream().use { it.readNBytes(MAX_MESSAGE_BYTES) }.decodeToString())
            if (process.exitValue() != 0) throw TypstException(explain(name, text, messages.filter { it.isError }))
            return CheckedTypst(true, preview(name, dir), messages.filter { !it.isError }.map { it.describe(text) })
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun preview(name: String, dir: File): ByteArray? {
        val pages = dir.listFiles { file -> file.name.startsWith("page-") }.orEmpty()
        val page = pages.singleOrNull()
        val (width, height) = page?.let(::pngSize) ?: (0 to 0)
        if (page == null || width != TypstPage.DEFAULT_WIDTH_PT * PPI / 72) {
            throw TypstException("The $name must stay on the one page it gets. Remove #set page, #page and #pagebreak.")
        }
        if (height > MAX_PREVIEW_HEIGHT) return null
        val drawn = ImageIO.read(page)
        val flat = BufferedImage(drawn.width, drawn.height, BufferedImage.TYPE_INT_RGB)
        val graphics = flat.createGraphics()
        graphics.drawImage(drawn, 0, 0, Color.WHITE, null)
        graphics.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(flat, "png", it) }.toByteArray()
    }

    /** Reads only the header, because a picture can be too big to load. */
    private fun pngSize(file: File): Pair<Int, Int> = file.inputStream().buffered().use { stream ->
        val header = java.io.DataInputStream(stream)
        header.skipNBytes(16)
        header.readInt() to header.readInt()
    }

    private class Message(val isError: Boolean, val text: String, val line: Int?, val column: Int, val hints: List<String>) {
        /** With the line of the AI's own text, not of the document around it. */
        fun describe(source: String): String = buildString {
            val lines = source.trimEnd().lines()
            if (line != null) {
                val own = (line - TypstPage.linesBefore).coerceIn(1, lines.size)
                append("Line ").append(own).append(", column ").append(column).append(": ").append(text)
                append("\n    ").append(lines[own - 1].trim().take(200))
            } else {
                append(text)
            }
            hints.forEach { append("\n  Hint: ").append(it) }
        }
    }

    private fun readMessages(output: String): List<Message> {
        val starts = output.lines().withIndex().filter { MESSAGE.containsMatchIn(it.value) }.map { it.index }
        val lines = output.lines()
        return starts.mapIndexed { i, start ->
            val block = lines.subList(start, starts.getOrElse(i + 1) { lines.size })
            // A "help:" part tells where a function was called from. The first place is the mistake.
            val place = block.firstNotNullOfOrNull { PLACE.find(it) }
            Message(
                isError = lines[start].startsWith("error"),
                text = lines[start].substringAfter(": "),
                line = place?.groupValues?.get(1)?.toInt(),
                column = place?.groupValues?.get(2)?.toInt() ?: 0,
                hints = block.mapNotNull { HINT.find(it)?.groupValues?.get(1) },
            )
        }
    }

    private fun explain(name: String, text: String, errors: List<Message>): String {
        if (errors.isEmpty()) return "The $name needs too much memory or time to compile. Make it simpler."
        if (errors.any { PACKAGE.containsMatchIn(it.text) }) {
            return "The $name imports a package. The tablet is offline and has none, so @preview and @local don't work. " +
                "Use only what is built into Typst."
        }
        return buildString {
            append("The ").append(name).append(" doesn't compile, so nothing was saved.")
            errors.take(5).forEach { append('\n').append(it.describe(text)) }
            if (LATEX.containsMatchIn(text)) {
                append("\nTypst math isn't LaTeX: write alpha, (a)/(b), sqrt(x), integral_0^1, RR, not \\alpha, \\frac{a}{b}, \\sqrt{x}, \\int, \\mathbb{R}.")
            }
        }
    }

    private companion object {
        const val MAX_RUNNING = 2
        const val WAIT_LIMIT_MS = 30_000L
        const val MAX_LENGTH = 30_000
        const val MAX_MESSAGE_BYTES = 64 * 1024
        const val PPI = 144
        const val MAX_PREVIEW_HEIGHT = 5_000

        /** Nothing listens there, so a download fails at once. */
        const val NOWHERE = "http://127.0.0.1:9"

        /** 2 GB of memory, 40 MB of output, no core dump. */
        const val LIMITS = "ulimit -c 0; ulimit -v 2000000 2>/dev/null; ulimit -f 80000; "

        val MESSAGE = Regex("^(error|warning): ")
        val PLACE = Regex("<stdin>:(\\d+):(\\d+)")
        val HINT = Regex("^\\s*= hint: (.*)")
        val PACKAGE = Regex("package not found|download package|package (specification|namespace|name|version)")
        val LATEX = Regex("\\\\[a-zA-Z]{2,}")
    }
}
