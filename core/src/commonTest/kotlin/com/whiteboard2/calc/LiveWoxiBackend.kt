package com.whiteboard2.calc

import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs the real `woxi` from `WOXI_BIN` or the `PATH`. */
class LiveWoxiBackend private constructor(private val executable: File) : WoxiBackend {
    override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
        val start = System.nanoTime()
        val proc = ProcessBuilder(executable.absolutePath, "eval", program)
            .redirectErrorStream(true)
            .start()
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        if (!finished) {
            proc.destroyForcibly()
            return WoxiEvalResult("", "Timed out after ${timeoutMs}ms", elapsedMs)
        }
        val text = proc.inputStream.bufferedReader().readText().trim()
        val isError = proc.exitValue() != 0 || text.startsWith("Error:")
        return if (isError) {
            WoxiEvalResult("", text, elapsedMs)
        } else {
            WoxiEvalResult(text, null, elapsedMs)
        }
    }

    companion object {
        /** Reports the test as skipped, not passed, if there is no `woxi`. */
        fun orSkipTest(): LiveWoxiBackend {
            val candidates = System.getenv("WOXI_BIN")?.let { listOf(File(it)) }
                ?: System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "woxi") }
            val executable = candidates.firstOrNull { it.isFile && it.canExecute() }
            assumeTrue("woxi not found, set WOXI_BIN or add it to PATH", executable != null)
            return LiveWoxiBackend(executable!!)
        }
    }
}
