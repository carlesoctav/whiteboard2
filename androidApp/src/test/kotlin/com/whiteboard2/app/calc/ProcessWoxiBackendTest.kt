package com.whiteboard2.app.calc

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class ProcessWoxiBackendTest {
    /** `woxi` from `WOXI_BIN` or the `PATH`. Skips the test if there is none. */
    private val woxiBin: File by lazy {
        val candidates = System.getenv("WOXI_BIN")?.let { listOf(File(it)) }
            ?: System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "woxi") }
        val executable = candidates.firstOrNull { it.isFile && it.canExecute() }
        assumeTrue("woxi not found, set WOXI_BIN or add it to PATH", executable != null)
        executable!!
    }

    @Test
    fun evaluatesArithmeticSolveIntegrateAndVariables() = runBlocking {
        val backend = ProcessWoxiBackend(woxiBin)
        assertTrue(backend.isBinaryAvailable())

        val arith = backend.evaluate("2 + 3 * 4")
        assertNull(arith.error)
        assertEquals("14", arith.output)

        val solve = backend.evaluate("Solve[x^2 - 4 == 0, x]")
        assertNull(solve.error)
        assertEquals("{{x -> -2}, {x -> 2}}", solve.output)

        val integral = backend.evaluate("Integrate[x^2, x]")
        assertNull(integral.error)
        assertEquals("x^3/3", integral.output)

        val multiCell = backend.evaluate("a = 5; b = a^2 + 1; b")
        assertNull(multiCell.error)
        assertEquals("26", multiCell.output)

        val fnDef = backend.evaluate("f[x_] := x^2 + 1; f[4]")
        assertNull(fnDef.error)
        assertEquals("17", fnDef.output)
    }

    @Test
    fun surfacesParseErrorsAndEnforcesTimeout() = runBlocking {
        val backend = ProcessWoxiBackend(woxiBin)

        val parseErr = backend.evaluate("1 +")
        assertNotNull("Expected parse error for invalid expression", parseErr.error)
        assertTrue(parseErr.error!!.contains("Parse error"))

        val timeout = backend.evaluate("Pause[5]; 42", timeoutMs = 250L)
        assertNotNull("Expected timeout error", timeout.error)
        assertTrue(timeout.error!!.contains("timed out"))
        assertTrue("Timeout took too long: ${timeout.elapsedMs}ms", timeout.elapsedMs < 2_500L)
    }

    @Test
    fun kernelMessagesAreErrorsAndNotPartOfTheOutput() = runBlocking {
        val backend = ProcessWoxiBackend(woxiBin)
        val expected = mapOf(
            "1/0" to ("Power::infy" to "ComplexInfinity"),
            "Det[{{1, 2, 3}, {4, 5, 6}}]" to ("Det::matsq" to "Det[{{1, 2, 3}, {4, 5, 6}}]"),
            "Inverse[{{1/2, 2/3}, {1/2, 2/3}}]" to ("Inverse::sing" to "Inverse[{{1/2, 2/3}, {1/2, 2/3}}]"),
            "N = 5" to ("Set::wrsym" to "5"),
            "0/0" to ("Infinity::indet" to "Indeterminate"),
            "Integrate[(x+1)/(x (x-2)), {x, 0, 1}]" to
                ("Integrate::idiv" to "Integrate[(1 + x)/((-2 + x)*x), {x, 0, 1}]"),
        )
        for ((program, want) in expected) {
            val result = backend.evaluate(program)
            assertTrue("$program: ${result.error}", result.error.orEmpty().contains(want.first))
            assertEquals(program, want.second, result.output)
        }
        val repeated = backend.evaluate("{1/0, 2/0}")
        assertEquals(1, Regex("Power::infy: ").findAll(repeated.error!!).count())
    }

    @Test
    fun splitsMultiLineMessagesFromPrintedTextAndResult() {
        val stdout = """
            |hi
            |
            |                                 1
            |Power::infy: Infinite expression - encountered.
            |                                 0
            |
            |f::foo: a 3
            |        b
            |Foo::bar: printed
            |   x
            |
        """.trimMargin()
        val (output, messages) = splitKernelMessages(stdout)
        assertEquals("hi\nFoo::bar: printed\n   x", output)
        assertEquals(2, messages.size)
        assertEquals("f::foo: a 3\n        b", messages[1])
        assertEquals("Power::infy: x" to emptyList<String>(), splitKernelMessages("Power::infy: x\n"))
    }

    @Test
    fun cancellingKillsTheProcess() = runBlocking {
        val dir = Files.createTempDirectory("woxi-cancel").toFile()
        try {
            val pidFile = File(dir, "pid")
            val script = File(dir, "slow").apply {
                writeText("#!/bin/sh\necho $$ > '${pidFile.absolutePath}'\nexec sleep 30\n")
                setExecutable(true)
            }
            val job = launch(Dispatchers.Default) { ProcessWoxiBackend(script).evaluate("1", timeoutMs = 30_000L) }
            withTimeout(5_000L) { while (!pidFile.isFile || pidFile.readText().isBlank()) delay(10L) }
            val process = ProcessHandle.of(pidFile.readText().trim().toLong()).get()
            withTimeout(2_000L) {
                job.cancelAndJoin()
                while (process.isAlive) delay(10L)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
