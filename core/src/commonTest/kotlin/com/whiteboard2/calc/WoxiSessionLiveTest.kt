package com.whiteboard2.calc

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Multi-cell pages in the real Woxi. */
class WoxiSessionLiveTest {

    private fun assertOutputs(vararg cells: Pair<String, String?>) = runBlocking {
        val engine = CalcSessionEngine(LiveWoxiBackend.orSkipTest())
        val page = CalcPage(
            cells = cells.mapIndexed { idx, (woxi, _) -> CalcCell(id = "c$idx", order = idx, woxiInput = woxi) },
        )
        val evaluated = engine.evaluateAll(page).cells
        for ((cell, expected) in evaluated.zip(cells.map { it.second })) {
            assertNull(cell.error, "Error in `${cell.woxiInput}`")
            if (expected != null) assertEquals(expected, cell.output, "Output of `${cell.woxiInput}`")
        }
    }

    @Test
    fun capitalizedNamesFromOtherCells() {
        assertOutputs("F[x_] := x^2" to null, "F[3]" to "9")
        assertOutputs("X1 = 5" to "5", "X1 + 1" to "6")
        assertOutputs("cUpper = 2" to "2", "R1 = 3" to "3", "cUpper*R1" to "6")
        assertOutputs("K[x_] := x^3" to null, "K'[2]" to "12")
        assertOutputs("A = {{1, 2}, {3, 4}}" to null, "xHat = {1, 1}" to null, "A . xHat" to "{3, 7}")
        assertOutputs("Rate = 2" to "2", "Rate*3" to "6")
    }

    @Test
    fun functionDefinedOverSeveralCells() {
        assertOutputs("f[0] = 1" to "1", "f[n_] := n*f[n-1]" to null, "f[5]" to "120")
        assertOutputs("f[0] = 1; f[n_] := n*f[n-1]" to null, "f[5]" to "120")
        assertOutputs("f[n_] := n*f[n-1]" to null, "f[5]" to "120", "f[0] = 1" to "1")
        assertOutputs("f[0] = 1" to "1", "f[n_] := n*f[n-1]; f[5]" to "120")
        assertOutputs("f[x_] := x^2" to null, "f[2]" to "4", "f[x_] := x^3" to null, "f[2]" to "8")
        assertOutputs("f[x_] := x^2" to null, "f[3] = f[2] + 1" to "5", "f[3] + f[1]" to "6")
    }

    @Test
    fun mutuallyRecursiveFunctions() {
        assertOutputs("e[0] = 1; e[n_] := 2*o[n-1]" to null, "o[n_] := 3*e[n-1]" to null, "e[4]" to "36")
    }

    @Test
    fun trailingSemicolonAndNestedDefinitions() {
        assertOutputs("a = 5;" to null, "a + 1" to "6")
        assertOutputs("{a, b} = {1, 2}" to "{1, 2}", "a + b" to "3")
        assertOutputs("a = b = 5" to "5", "a + b" to "10")
        assertOutputs("Det[A = {{1, 2}, {3, 4}}]" to "-2", "A[[2, 1]]" to "3")
    }

    @Test
    fun iteratorVariableThatHasAValueInAnotherCell() {
        assertOutputs(
            "x = 5" to "5",
            "y = x^2" to "25",
            "Integrate[y, {x, 0, 1}]" to "1/3",
            "D[y, x]" to "2*x",
            "Solve[y == 4, x]" to "{{x -> -2}, {x -> 2}}",
            "z = Integrate[y, {x, 0, 1}]" to "1/3",
            "3*z" to "1",
            "y + 1" to "26",
        )
    }
}
