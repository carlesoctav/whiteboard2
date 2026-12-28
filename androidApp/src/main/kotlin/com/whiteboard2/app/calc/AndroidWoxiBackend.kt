package com.whiteboard2.app.calc

import android.content.Context
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.calc.WoxiEvalResult
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

open class ProcessWoxiBackend(
    val executable: File,
) : WoxiBackend {

    fun isBinaryAvailable(): Boolean = executable.isFile && executable.canExecute()

    override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult =
        // Cancelling interrupts the blocking wait below, which then kills the process.
        runInterruptible(Dispatchers.IO) {
            require(executable.isFile) { "Woxi binary not found: ${executable.absolutePath}" }
            val startNanos = System.nanoTime()
            val process = ProcessBuilder(executable.absolutePath, "eval", "-")
                .start()

            var stdoutText = ""
            var stderrText = ""
            val stdoutReader = thread(name = "woxi-stdout", isDaemon = true) {
                stdoutText = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            val stderrReader = thread(name = "woxi-stderr", isDaemon = true) {
                stderrText = process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }

            try {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(program)
                }

                val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                if (!finished) {
                    process.destroyForcibly()
                    stdoutReader.join(500)
                    stderrReader.join(500)
                    return@runInterruptible WoxiEvalResult(
                        output = "",
                        error = "Evaluation timed out after ${timeoutMs}ms",
                        elapsedMs = elapsedMs,
                    )
                }

                stdoutReader.join()
                stderrReader.join()
                val exitCode = process.exitValue()
                val (out, messages) = splitKernelMessages(stdoutText)
                val err = stderrText.trim()

                if (exitCode != 0 || err.isNotEmpty()) {
                    WoxiEvalResult(
                        output = out,
                        error = err.ifEmpty { "Woxi exited with code $exitCode" },
                        elapsedMs = elapsedMs,
                    )
                } else {
                    WoxiEvalResult(
                        output = out,
                        error = messages.distinct().joinToString("\n").ifEmpty { null },
                        elapsedMs = elapsedMs,
                    )
                }
            } catch (e: Throwable) {
                process.destroyForcibly()
                throw e
            }
        }
}

private val KERNEL_MESSAGE = Regex("""[A-Za-z$][\w$`]*::[A-Za-z]\w*: """)

/**
 * Separates kernel messages from the result, because Woxi prints both to stdout and exits with 0.
 *
 * A message is a blank line and then `Symbol::tag: text`. Fractions and powers in the text use extra
 * lines above and below it, which are indented at least as far as the text:
 *
 *                                      1
 *     Power::infy: Infinite expression - encountered.
 *                                      0
 *     ComplexInfinity
 */
internal fun splitKernelMessages(stdout: String): Pair<String, List<String>> {
    val lines = stdout.lines()
    val output = ArrayList<String>()
    val messages = ArrayList<String>()
    var i = 0
    while (i < lines.size) {
        var head = i + 1
        while (head < lines.size && lines[head].startsWith(" ")) head++
        val prefix = lines.getOrNull(head)?.let { KERNEL_MESSAGE.matchAt(it, 0) }?.value
        fun belongsToText(line: String) = prefix != null && line.isNotBlank() && line.indentWidth() >= prefix.length

        if (lines[i].isEmpty() && prefix != null && (i + 1 until head).all { belongsToText(lines[it]) }) {
            var end = head + 1
            while (end < lines.size && belongsToText(lines[end])) end++
            messages.add(lines.subList(i + 1, end).joinToString("\n"))
            i = end
        } else {
            output.add(lines[i])
            i++
        }
    }
    return output.joinToString("\n").trim() to messages
}

private fun String.indentWidth(): Int = length - trimStart().length

class AndroidWoxiBackend(
    context: Context,
) : ProcessWoxiBackend(
    executable = File(context.applicationInfo.nativeLibraryDir, WOXI_LIB_NAME),
) {
    companion object {
        const val WOXI_LIB_NAME = "libwoxi_cli.so"
    }
}
