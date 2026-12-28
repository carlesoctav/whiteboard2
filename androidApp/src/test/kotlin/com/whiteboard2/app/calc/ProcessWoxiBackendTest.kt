package com.whiteboard2.app.calc

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessWoxiBackendTest {
    private val woxiBin = File("/home/carlesoctav/.local/bin/woxi")

    @Test
    fun evaluatesArithmeticSolveIntegrateAndVariables() = runBlocking {
        assertTrue("Host woxi binary missing at ${woxiBin.absolutePath}", woxiBin.isFile)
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
}
