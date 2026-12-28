package com.whiteboard2.calc

import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WoxiLiveIntegrationTest {

    private val woxiBin = File("/home/carlesoctav/.local/bin/woxi")

    private val liveWoxiBackend = object : WoxiBackend {
        override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
            val start = System.nanoTime()
            val proc = ProcessBuilder(woxiBin.absolutePath, "eval", program)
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
    }

    @Test
    fun transpiledLatexEvaluatesCorrectlyInRealWoxi() = runBlocking {
        if (!woxiBin.exists()) return@runBlocking

        val cases = listOf(
            Triple("""\frac{1}{2} + \frac{1}{3}""", CalcModifier.AUTO, "5/6"),
            Triple("""\sqrt[3]{8} + \sqrt{9}""", CalcModifier.AUTO, "5"),
            Triple("""\sin\left(\frac{\pi}{2}\right) + \cos(\pi)""", CalcModifier.AUTO, "0"),
            Triple("""\ln(e^3) + \log_{10}(100)""", CalcModifier.AUTO, "5"),
            Triple("""x^2 - 4 = 0""", CalcModifier.AUTO, "{{x -> -2}, {x -> 2}}"),
            Triple("""2x + 3 = 7""", CalcModifier.AUTO, "{{x -> 2}}"),
            Triple("""\frac{d}{dx} (x^3 + \sin(x))""", CalcModifier.AUTO, "3*x^2 + Cos[x]"),
            Triple("""\frac{d^2}{dx^2} x^3""", CalcModifier.AUTO, "6*x"),
            Triple("""\int_{0}^{1} x^2 \, dx""", CalcModifier.AUTO, "1/3"),
            Triple("""\int_{0}^{\pi} \sin(x) \, dx""", CalcModifier.AUTO, "2"),
            Triple("""\sum_{i=1}^{5} i^2""", CalcModifier.AUTO, "55"),
            Triple("""\prod_{k=1}^{5} k""", CalcModifier.AUTO, "120"),
            Triple("""\lim_{x \to 0} \frac{\sin x}{x}""", CalcModifier.AUTO, "1"),
            Triple("""\begin{vmatrix} 1 & 2 \\ 3 & 4 \end{vmatrix}""", CalcModifier.AUTO, "-2"),
            Triple("""\begin{pmatrix} 1 & 2 \\ 2 & 1 \end{pmatrix}""", CalcModifier.EIGENVALUES, "{3, -1}"),
            Triple("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}""", CalcModifier.INVERSE, "{{-2, 1}, {3/2, -1/2}}"),
            Triple("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}""", CalcModifier.TRANSPOSE, "{{1, 3}, {2, 4}}"),
            Triple("""\frac{x^2 - 1}{x - 1}""", CalcModifier.SIMPLIFY, "1 + x"),
            Triple("""x^2 - 4""", CalcModifier.FACTOR, "(-2 + x)*(2 + x)"),
            Triple("""(x + 1)^3""", CalcModifier.EXPAND, "1 + 3*x + 3*x^2 + x^3"),
            Triple("""\frac { 1 2 } { 5 } + 1 . 5""", CalcModifier.AUTO, "3.9"),
            Triple("""1 , 0 0 0 + 1""", CalcModifier.AUTO, "1001"),
            Triple("""5 0 \% \cdot 8 0""", CalcModifier.AUTO, "40"),
            Triple("""\sin 3 0 ^ { \circ } \cdot 2""", CalcModifier.AUTO, "1"),
            Triple("""\left| \begin{array} { c c } { 1 } & { 2 } \\ { 3 } & { 4 } \end{array} \right|""", CalcModifier.AUTO, "-2"),
            Triple("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}^{-1} \begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}""", CalcModifier.AUTO, "{{1, 0}, {0, 1}}"),
            Triple("""\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}^2""", CalcModifier.AUTO, "{{7, 10}, {15, 22}}"),
            Triple("""\left| \begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix} - \lambda I \right|""", CalcModifier.AUTO, "-2 - 5*lambda + lambda^2"),
            Triple("""\int_0^1 \int_0^x x y dy dx""", CalcModifier.AUTO, "1/8"),
            Triple("""\int \frac{x dx}{1+x^2}""", CalcModifier.AUTO, "Log[1 + x^2]/2"),
            Triple("""\begin{cases} x+y=3 \\ x-y=1 \end{cases}""", CalcModifier.AUTO, "{{x -> 2, y -> 1}}"),
            Triple("""e^{i\pi}""", CalcModifier.AUTO, "-1"),
            Triple("""\log 100""", CalcModifier.AUTO, "2"),
            Triple("""\Gamma(5)""", CalcModifier.AUTO, "24"),
            Triple("""\sum_{i=1}^{3} a_i""", CalcModifier.AUTO, "a[1] + a[2] + a[3]"),
        )

        for ((latex, mod, expected) in cases) {
            val woxi = LatexToWoxiTranspiler.transpile(latex, mod)
            val res = liveWoxiBackend.evaluate(woxi)
            assertNull(res.error, "Woxi error for `$latex` -> `$woxi`: ${res.error}")
            assertEquals(expected, res.output, "Mismatch for `$latex` -> `$woxi`")
        }
    }

    @Test
    fun marimoMultiCellCascadeAndDeleteWithRealWoxi() = runBlocking {
        if (!woxiBin.exists()) return@runBlocking

        val engine = CalcSessionEngine(liveWoxiBackend)

        // Cell 1: a = 5, Cell 2: f(x) = x^2 + a, Cell 3: f(3)
        val initialPage = CalcPage(
            cells = listOf(
                CalcCell(id = "c1", order = 0, latex = "a = 5", woxiInput = LatexToWoxiTranspiler.transpile("a = 5")),
                CalcCell(id = "c2", order = 1, latex = "f(x) = x^2 + a", woxiInput = LatexToWoxiTranspiler.transpile("f(x) = x^2 + a")),
                CalcCell(id = "c3", order = 2, latex = "f(3)", woxiInput = LatexToWoxiTranspiler.transpile("f(3)")),
            ),
        )

        val evaluated = engine.evaluateAll(initialPage)
        assertEquals("5", evaluated.cells[0].output)
        assertEquals(CalcCellStatus.OK, evaluated.cells[1].status)
        assertEquals("14", evaluated.cells[2].output)

        // Edit Cell 1 from `a = 5` to `a = 10` -> automatically recomputes c2 & c3 -> f(3) becomes 19!
        val editedPage = evaluated.copy(
            cells = evaluated.cells.map { c ->
                if (c.id == "c1") c.copy(latex = "a = 10", woxiInput = LatexToWoxiTranspiler.transpile("a = 10")) else c
            },
        )
        val cascaded = engine.evaluateFromCell(editedPage, "c1")
        assertEquals("10", cascaded.cells[0].output)
        assertEquals("19", cascaded.cells[2].output)

        // Delete Cell 1 (`a = 10`) -> c3 recomputes statelessly without stale `a = 10` -> `9 + a`
        val afterDelete = engine.removeCellAndRecompute(cascaded, "c1")
        assertEquals(2, afterDelete.cells.size)
        assertTrue(afterDelete.cells[1].output == "9 + a" || afterDelete.cells[1].output == "a + 9")
    }
}
