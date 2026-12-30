package com.whiteboard2.server.typst

import com.whiteboard2.typst.TypstPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class CheckedTypst(
    /** The page that the tablet keeps and shows, see [TypstHtml]. */
    val html: String,
    /** A PNG of the text in dark mode, see [TypstPage.previewDocument]. Null when there is none, such as for a very long text. */
    val preview: ByteArray? = null,
    val warnings: List<String> = emptyList(),
)

/** What is wrong with the text, in words for the AI that wrote it. */
class TypstException(message: String) : IllegalArgumentException(message)

/**
 * Compiles the texts of the AI to HTML for the tablet, and draws a picture for the AI.
 * A text is a program that anybody may have written: it gets an empty folder, no network, and
 * little time and memory.
 */
class TypstChecker(
    private val binary: String = "typst",
    private val timeLimitMs: Long = 10_000,
    private val maxHtmlBytes: Long = MAX_HTML_BYTES,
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
            version == null -> log.warn("'{}' can't be started, so the AI can't add problems or explanations. Install Typst {}.", binary, TypstPage.TYPST_VERSION)
            version != TypstPage.TYPST_VERSION -> log.warn("Typst here is {}, but 2Sigma was tested with {}.", version, TypstPage.TYPST_VERSION)
        }
    }

    /**
     * [name] says which text it is, such as "solution". Throws [TypstException] when it doesn't compile, and when
     * this server has no Typst, since the tablet can't show a text without its page. [mayLoseParts] is for a text
     * that is saved already: it is better shown without a part than not at all.
     */
    suspend fun check(name: String, text: String, withPreview: Boolean = true, mayLoseParts: Boolean = false): CheckedTypst {
        if (text.isBlank()) throw TypstException("The $name is empty.")
        if (text.length > MAX_LENGTH) throw TypstException("The $name is longer than $MAX_LENGTH characters. Split it.")
        if (runInterruptible(Dispatchers.IO) { version() } == null) {
            throw TypstException("This server has no Typst, so it can't make the page of the $name. Ask the user to install Typst ${TypstPage.TYPST_VERSION} on the server.")
        }
        withTimeoutOrNull(WAIT_LIMIT_MS) { running.acquire() }
            ?: throw TypstException("The server is busy checking other texts. Try again in a moment.")
        return try {
            runInterruptible(Dispatchers.IO) { inTemporaryFolder { compile(it, name, text, withPreview, mayLoseParts) } }
        } finally {
            running.release()
        }
    }

    private fun <T> inTemporaryFolder(block: (File) -> T): T {
        val dir = Files.createTempDirectory("wb2-typst-").toFile()
        try {
            return block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun compile(dir: File, name: String, text: String, withPreview: Boolean, mayLoseParts: Boolean): CheckedTypst {
        val output = File(dir, "out.html")
        val errors = File(dir, "errors.txt")
        val exitCode = run(dir, TypstPage.htmlDocument(text), errors, output.name, "--format", "html")
            ?: throw TypstException(
                "The $name took longer than ${timeLimitMs / 1000} seconds to compile. " +
                    "Look for a loop that doesn't end, or draw something simpler.",
            )
        val messages = readMessages(errors.inputStream().use { it.readNBytes(MAX_MESSAGE_BYTES) }.decodeToString())
        if (exitCode != 0) throw TypstException(explain(name, text, messages.filter { it.isError }))
        if (!output.isFile || output.length() == 0L) {
            throw TypstException("The $name produced no HTML output.")
        }
        if (output.length() > maxHtmlBytes) {
            throw TypstException("The compiled $name is larger than $maxHtmlBytes bytes. Make it simpler or smaller.")
        }
        val lost = messages.filter { message -> LOST.find(message.text)?.let { it.groupValues[1] !in ONLY_SPACING } == true }
        if (lost.isNotEmpty() && !mayLoseParts) {
            throw TypstException(
                buildString {
                    append("The ").append(name).append(" has parts that HTML can't show, so nothing was saved. ")
                    append("Put drawings and layout (shapes, grid, align, place) inside #html.frame[...].")
                    lost.take(5).forEach { append('\n').append(it.describe(text)) }
                },
            )
        }
        val page = TypstHtml(output.readText(), inDarkMode(dir, text))
        val warnings = messages
            .filter { !it.isError && !it.text.startsWith(HTML_EXPERIMENTAL_WARNING, ignoreCase = true) }
            .map { it.describe(text) } +
            listOfNotNull(
                DARK_MODE_WARNING.takeUnless { page.followsDarkMode },
                COLORED_TEXT_WARNING.takeIf { hasColoredText(text) },
            )
        return CheckedTypst(page.html, preview = if (withPreview) preview(dir, text) else null, warnings = warnings)
    }

    /** Null when it only compiles in light mode. */
    private fun inDarkMode(dir: File, text: String): String? {
        val output = File(dir, "dark.html")
        val exitCode = run(dir, TypstPage.htmlDocument(text, dark = true), File(dir, "dark-errors.txt"), output.name, "--format", "html")
        return output.takeIf { exitCode == 0 && it.isFile && it.length() <= maxHtmlBytes }?.readText()
    }

    /** The text is fine already, so without a picture it is only harder to check. */
    private fun preview(dir: File, text: String): ByteArray? {
        val picture = File(dir, "preview.png")
        val exitCode = run(
            dir, TypstPage.previewDocument(text), File(dir, "preview-errors.txt"),
            picture.name, "--format", "png", "--pages", "1", "--ppi", PREVIEW_PPI.toString(),
        )
        if (exitCode != 0 || !picture.isFile) return null
        val (width, height) = pngSize(picture)
        return picture.takeIf { width <= MAX_PREVIEW_SIDE && height <= MAX_PREVIEW_SIDE }?.readBytes()
    }

    /** Reads only the header, because a picture can be too big to load. */
    private fun pngSize(file: File): Pair<Int, Int> = DataInputStream(file.inputStream().buffered()).use { header ->
        header.skipNBytes(16)
        header.readInt() to header.readInt()
    }

    /** The exit code, or null when it took too long. */
    private fun run(dir: File, document: String, errors: File, vararg outputArgs: String): Int? {
        val root = File(dir, "root").apply { mkdir() }
        val input = File(dir, "in.typ").apply { writeText(document) }
        val command = listOf("sh", "-c", LIMITS + "exec \"$0\" \"$@\"", binary, "compile", "-") + outputArgs + listOf(
            "--features", "html", "--root", root.path, "--package-path", root.path, "--package-cache-path", root.path,
            "--ignore-system-fonts", "--jobs", "1",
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
            return if (process.waitFor(timeLimitMs, TimeUnit.MILLISECONDS)) process.exitValue() else null
        } finally {
            process.destroyForcibly().waitFor()
        }
    }

    private class Message(val isError: Boolean, val text: String, val line: Int?, val column: Int, val hints: List<String>) {
        /** With the line of the AI's own text, not of the document around it. */
        fun describe(source: String): String = buildString {
            val lines = source.trimEnd().lines()
            if (line != null) {
                val own = (line - TypstPage.htmlLinesBefore).coerceIn(1, lines.size)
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

    internal companion object {
        const val MAX_RUNNING = 2
        const val WAIT_LIMIT_MS = 30_000L
        const val MAX_LENGTH = 100_000

        /** Android can't read a row of more than 2 MB, and a problem has two pages in one. */
        const val MAX_HTML_BYTES = 600_000L
        const val MAX_MESSAGE_BYTES = 64 * 1024
        const val PREVIEW_PPI = 144
        const val MAX_PREVIEW_SIDE = 5_000
        const val HTML_EXPERIMENTAL_WARNING = "html export is under active development"

        const val DARK_MODE_WARNING = "Outside #html.frame this uses 'dark' or a color like fg or accent, and those stay as in light mode. " +
            "In CSS and scripts use var(--fg), var(--accent) and so on, which follow the student's mode."
        const val COLORED_TEXT_WARNING = "Outside #html.frame Typst leaves out the color of text(fill: ...), so that text will look like the rest. " +
            "Use #html.elem(\"span\", attrs: (style: \"color:var(--accent)\"))[...] there."
        private val COLORED_TEXT = Regex("\\btext\\([^()]*\\bfill\\s*:")
        private const val FRAME = "html.frame"

        /** Whether text gets a color outside of a drawing. Only a guess, which is enough for a warning. */
        fun hasColoredText(text: String): Boolean {
            val outside = StringBuilder()
            var rest = text
            while (true) {
                val start = rest.indexOf(FRAME)
                if (start < 0) return COLORED_TEXT.containsMatchIn(outside.append(rest))
                outside.append(rest, 0, start)
                rest = rest.substring(start + FRAME.length)
                var depth = 0
                val end = rest.indexOfFirst { c ->
                    if (c in "([{") depth += 1
                    if (c in ")]}") depth -= 1
                    depth <= 0
                }
                rest = if (end < 0) "" else rest.substring(end + 1)
            }
        }

        /** Nothing listens there, so a download fails at once. */
        const val NOWHERE = "http://127.0.0.1:9"

        /** 2 GB of memory, 40 MB of output, no core dump. */
        const val LIMITS = "ulimit -c 0; ulimit -v 2000000 2>/dev/null; ulimit -f 80000; "

        val MESSAGE = Regex("^(error|warning): ")

        /** What Typst leaves out of the HTML with only a warning. Without these few, nothing of the text is missing. */
        val LOST = Regex("^(.+) was ignored during HTML export")
        val ONLY_SPACING = setOf("h", "v", "pagebreak", "colbreak", "page set rule", "hide")
        val PLACE = Regex("<stdin>:(\\d+):(\\d+)")
        val HINT = Regex("^\\s*= hint: (.*)")
        val PACKAGE = Regex("package not found|download package|package (specification|namespace|name|version)")
        val LATEX = Regex("\\\\[a-zA-Z]{2,}")
    }
}
