package com.whiteboard2.calc

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalcDependencyAndSessionTest {

    @Test
    fun symbolExtractionIgnoresBuiltinsAndHandlesBoundVariables() {
        val assign = CalcDependencyGraph.extractSymbols("a = 5")
        assertEquals(listOf("a"), assign.definedSymbols)
        assertEquals(emptyList(), assign.referencedSymbols)

        val fnDef = CalcDependencyGraph.extractSymbols("f[x_, y_] := Sin[x] + a*y + Pi + E")
        assertEquals(listOf("f"), fnDef.definedSymbols)
        assertEquals(setOf("f"), fnDef.definedFunctions)
        assertEquals(listOf("a"), fnDef.referencedSymbols)

        val sumExpr = CalcDependencyGraph.extractSymbols("Sum[i^2 + k, {i, 1, n}]")
        assertEquals(emptyList(), sumExpr.definedSymbols)
        assertEquals(listOf("k", "n"), sumExpr.referencedSymbols)

        val matrixDef = CalcDependencyGraph.extractSymbols("A = {{1, 2}, {3, 4}}")
        assertEquals(listOf("A"), matrixDef.definedSymbols)
        assertEquals(emptyList(), matrixDef.referencedSymbols)

        val detCall = CalcDependencyGraph.extractSymbols("Det[A]")
        assertEquals(listOf("A"), detCall.referencedSymbols)
    }

    @Test
    fun dependencyGraphComputesEdgesOrderAndDetectsCycles() {
        val cells = listOf(
            CalcCell(id = "c1", order = 0, woxiInput = "a = 5"),
            CalcCell(id = "c2", order = 1, woxiInput = "b = 2*a"),
            CalcCell(id = "c3", order = 2, woxiInput = "f[x_] := x^2 + a"),
            CalcCell(id = "c4", order = 3, woxiInput = "f[3] + b"),
            CalcCell(id = "c5", order = 4, woxiInput = "1 + 1"),
        )
        val graph = CalcDependencyGraph.build(cells)
        assertTrue(graph.cyclicCellIds.isEmpty())
        assertEquals(listOf("c2", "c3"), graph.edges["c1"])
        assertEquals(listOf("c4"), graph.edges["c2"])
        assertEquals(listOf("c4"), graph.edges["c3"])
        assertEquals(listOf("c1", "c2", "c3", "c4"), graph.downstreamExecutionOrder(setOf("c1"), cells))
        assertEquals(listOf("c2", "c4"), graph.downstreamExecutionOrder(setOf("c2"), cells))

        val cyclicCells = listOf(
            CalcCell(id = "x", order = 0, woxiInput = "a = b + 1"),
            CalcCell(id = "y", order = 1, woxiInput = "b = a + 1"),
        )
        val cyclicGraph = CalcDependencyGraph.build(cyclicCells)
        assertEquals(setOf("x", "y"), cyclicGraph.cyclicCellIds)
    }

    @Test
    fun sessionEngineCascadesDownstreamAndSkipsUnrelatedCells() = runBlocking {
        val evaluatedPrograms = mutableListOf<String>()
        val fakeBackend = object : WoxiBackend {
            override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
                evaluatedPrograms.add(program)
                return WoxiEvalResult(output = "ok:$program", error = null, elapsedMs = 2L)
            }
        }
        val engine = CalcSessionEngine(fakeBackend)

        val page = CalcPage(
            cells = listOf(
                CalcCell(id = "c1", order = 0, woxiInput = "a = 10"),
                CalcCell(id = "c2", order = 1, woxiInput = "b = 2*a"),
                CalcCell(id = "c3", order = 2, woxiInput = "b + 1"),
                CalcCell(id = "c4", order = 3, woxiInput = "42", output = "42", status = CalcCellStatus.OK),
            ),
        )

        val updated = engine.evaluateFromCell(page, "c1")
        assertEquals(
            listOf(
                "a = 10",
                "a = 10; b = 2*a",
                "a = 10; b = 2*a; b + 1",
            ),
            evaluatedPrograms,
        )
        assertEquals(CalcCellStatus.OK, updated.cells[0].status)
        assertEquals(CalcCellStatus.OK, updated.cells[1].status)
        assertEquals(CalcCellStatus.OK, updated.cells[2].status)
        // c4 was unrelated so it stays untouched
        assertEquals("42", updated.cells[3].output)
    }

    @Test
    fun sessionEngineMarksCyclicCellsAsErrorWithoutCallingBackend() = runBlocking {
        var calls = 0
        val backend = object : WoxiBackend {
            override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
                calls++
                return WoxiEvalResult("0", null, 1L)
            }
        }
        val engine = CalcSessionEngine(backend)
        val page = CalcPage(
            cells = listOf(
                CalcCell(id = "c1", order = 0, woxiInput = "a = b + 1"),
                CalcCell(id = "c2", order = 1, woxiInput = "b = a + 1"),
            ),
        )
        val updated = engine.evaluateFromCell(page, "c1")
        assertEquals(0, calls)
        assertEquals(CalcCellStatus.ERROR, updated.cells[0].status)
        assertEquals(CalcCellStatus.ERROR, updated.cells[1].status)
        assertNotNull(updated.cells[0].error)
        assertTrue(updated.cells[0].error!!.contains("Cyclic"))
    }

    @Test
    fun removeCellAndRecomputeReEvaluatesConsumersWithoutStaleState() = runBlocking {
        val evaluatedPrograms = mutableListOf<String>()
        val backend = object : WoxiBackend {
            override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
                evaluatedPrograms.add(program)
                return WoxiEvalResult(output = program, error = null, elapsedMs = 1L)
            }
        }
        val engine = CalcSessionEngine(backend)
        val page = CalcPage(
            cells = listOf(
                CalcCell(id = "c1", order = 0, woxiInput = "a = 5", output = "5", status = CalcCellStatus.OK),
                CalcCell(id = "c2", order = 1, woxiInput = "a + 1", output = "6", status = CalcCellStatus.OK),
            ),
        )

        val afterRemove = engine.removeCellAndRecompute(page, "c1")
        assertEquals(1, afterRemove.cells.size)
        assertEquals("c2", afterRemove.cells[0].id)
        assertEquals(0, afterRemove.cells[0].order)
        assertEquals(listOf("a + 1"), evaluatedPrograms)
        assertNull(afterRemove.cells[0].error)
    }
}
