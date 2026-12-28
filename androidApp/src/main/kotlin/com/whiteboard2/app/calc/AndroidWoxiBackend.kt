package com.whiteboard2.app.calc

import android.content.Context
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.calc.WoxiEvalResult
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

open class ProcessWoxiBackend(
    val executable: File,
) : WoxiBackend {

    fun isBinaryAvailable(): Boolean = executable.isFile && executable.canExecute()

    override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult =
        withContext(Dispatchers.IO) {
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
                    return@withContext WoxiEvalResult(
                        output = "",
                        error = "Evaluation timed out after ${timeoutMs}ms",
                        elapsedMs = elapsedMs,
                    )
                }

                stdoutReader.join()
                stderrReader.join()
                val exitCode = process.exitValue()
                val out = stdoutText.trim()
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
                        error = null,
                        elapsedMs = elapsedMs,
                    )
                }
            } catch (e: Throwable) {
                process.destroyForcibly()
                throw e
            }
        }
}

class AndroidWoxiBackend(
    context: Context,
) : ProcessWoxiBackend(
    executable = File(context.applicationInfo.nativeLibraryDir, WOXI_LIB_NAME),
) {
    companion object {
        const val WOXI_LIB_NAME = "libwoxi_cli.so"
    }
}
