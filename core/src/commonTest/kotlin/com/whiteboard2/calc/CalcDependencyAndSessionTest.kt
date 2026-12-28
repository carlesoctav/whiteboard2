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

    @Test
    fun symbolExtractionHandlesUserNamesPatternsAndNestedAssignments() {
        fun defined(woxi: String) = CalcDependencyGraph.extractSymbols(woxi).definedSymbols
        fun referenced(woxi: String) = CalcDependencyGraph.extractSymbols(woxi).referencedSymbols

        assertEquals(listOf("F"), referenced("F[3]"))
        assertEquals(listOf("X1"), referenced("X1 + Sin[Pi]"))
        assertEquals(listOf("A"), referenced("Eigenvalues[A]"))
        assertEquals(listOf("cUpper", "xHat", "R1", "qrevUpper"), referenced("cUpper*xHat + R1/qrevUpper"))
        assertEquals(listOf("K", "x"), referenced("K'[x]"))
        assertEquals(listOf("A", "aHUpper"), referenced("A . aHUpper"))
        // Woxi refuses to assign these
        assertEquals(emptyList(), defined("N = 5"))

        assertEquals(setOf("f"), CalcDependencyGraph.extractSymbols("f[0] = 1").definedFunctions)
        assertEquals(emptyList(), referenced("f[n_] := n*f[n-1]"))
        assertEquals(listOf("k"), referenced("f[n_Integer, {a_, b_}] := n*a*b + k"))
        assertEquals(listOf("a", "b", "c"), defined("{a, {b, c}} = {1, {2, 3}}"))
        assertEquals(listOf("A"), defined("Det[A = {{1, 2}, {3, 4}}]"))
        assertEquals(emptyList(), defined("a =!= b"))
        assertEquals(emptyList(), referenced("a = 1; a = a + 1"))
        assertEquals(listOf("a"), referenced("Integrate[a*x*y, {x, 0, 1}, {y, 0, x}]"))
        assertEquals(listOf("a"), referenced("Solve[{x + y == a, x == y}, {x, y}]"))
    }

    @Test
    fun recursionAcrossCellsIsOnlyCyclicWhenItRunsImmediately() {
        fun cyclic(vararg woxi: String) = CalcDependencyGraph.build(cells(*woxi)).cyclicCellIds

        assertEquals(emptySet(), cyclic("f[0] = 1", "f[n_] := n*f[n-1]", "f[5]"))
        assertEquals(emptySet(), cyclic("e[n_] := o[n-1]", "o[n_] := e[n-1]"))
        assertEquals(setOf("c0"), cyclic("a = a + 1"))
        assertEquals(setOf("c0", "c1"), cyclic("a = f[3]", "f[x_] := x + a"))
        assertEquals(setOf("c0", "c1"), cyclic("a := b", "b := a"))
    }

    @Test
    fun differentPatternsOfAFunctionAreNotDuplicates() {
        val graph = CalcDependencyGraph.build(cells("f[0] = 1", "f[n_] := n", "a = 1", "f[m_] := 2*m", "a = 2"))
        assertEquals(mapOf("f" to listOf("c1", "c3"), "a" to listOf("c2", "c4")), graph.duplicateDefinitions)
    }

    @Test
    fun renamingOrClearingADefinitionRecomputesItsOldConsumers() = runBlocking {
        for (edited in listOf("b = 5", "")) {
            val backend = EchoBackend()
            val engine = CalcSessionEngine(backend)
            val page = engine.evaluateAll(CalcPage(cells = cells("a = 5", "a + 1", "7")))
            assertEquals("a = 5; a + 1", page.cells[1].output)

            backend.programs.clear()
            val updated = engine.evaluateFromCell(page.withInput("c0", edited), "c0")
            assertEquals("a + 1", updated.cells[1].output)
            assertEquals(listOf(edited, "a + 1").filter { it.isNotEmpty() }, backend.programs)
        }
    }

    @Test
    fun resultsFromBeforeTheDocumentWasOpenedAreNotTrusted() = runBlocking {
        val page = CalcSessionEngine(EchoBackend()).evaluateAll(CalcPage(cells = cells("a = 5", "a + 1")))
        val updated = CalcSessionEngine(EchoBackend()).evaluateFromCell(page.withInput("c0", "b = 5"), "c0")
        assertEquals("a + 1", updated.cells[1].output)
    }

    @Test
    fun resultsTheCallerDroppedAreEvaluatedAgain() = runBlocking {
        val engine = CalcSessionEngine(EchoBackend())
        val page = engine.evaluateAll(CalcPage(cells = cells("a = 5", "a + 1", "2")))
        val edited = page.withInput("c0", "a = 6")
        engine.evaluateFromCell(edited, "c0")
        // The result above is ignored, so c1 still shows the value for a = 5
        val updated = engine.evaluateFromCell(edited, "c2")
        assertEquals("a = 6; a + 1", updated.cells[1].output)
    }

    @Test
    fun failedUpstreamCellBlocksItsDependentsUntilItIsFixed() = runBlocking {
        val engine = CalcSessionEngine(EchoBackend())
        val page = engine.evaluateAll(CalcPage(cells = cells("a = bad", "b = a + 1", "b + 1", "7")))
        assertEquals(listOf("failed", "Blocked by In[1]", "Blocked by In[1]", null), page.cells.map { it.error })
        assertEquals(CalcCellStatus.ERROR, page.cells[2].status)

        // Running a dependent also picks up the corrected definition
        val fixed = engine.evaluateFromCell(page.withInput("c0", "a = 5"), "c2")
        assertEquals(listOf(null, null, null, null), fixed.cells.map { it.error })
        assertEquals("a = 5; b = a + 1; b + 1", fixed.cells[2].output)
    }

    @Test
    fun dependentsOfACycleAreBlocked() = runBlocking {
        val page = CalcSessionEngine(EchoBackend()).evaluateAll(CalcPage(cells = cells("a = b", "b = a", "a + 1")))
        assertEquals("Blocked by In[1]", page.cells[2].error)
    }

    @Test
    fun ocrErrorDoesNotBlockTheLastRecognizedDefinition() = runBlocking {
        val cells = cells("a = 5", "a + 1")
        val ocrFailed = cells[0].copy(status = CalcCellStatus.ERROR, error = "OCR: no model")
        val updated = CalcSessionEngine(EchoBackend())
            .evaluateFromCell(CalcPage(cells = listOf(ocrFailed, cells[1])), "c1")
        assertEquals("a = 5; a + 1", updated.cells[1].output)
        assertNull(updated.cells[1].error)
        assertEquals("OCR: no model", updated.cells[0].error)
    }

    @Test
    fun latexErrorIsKeptAndBlocksDependentsOfWhatItDefines() = runBlocking {
        fun failed(id: String, order: Int, latex: String) =
            CalcCell(id = id, order = order, latex = latex, status = CalcCellStatus.ERROR, error = "Cannot read this")
        val page = CalcPage(
            cells = listOf(
                failed("c0", 0, """a = 5 \foo"""),
                failed("c1", 1, """f(x) = \foo"""),
                failed("c2", 2, """\foo + 1"""),
                CalcCell(id = "c3", order = 3, woxiInput = "a + 1"),
                CalcCell(id = "c4", order = 4, woxiInput = "f[2]"),
                CalcCell(id = "c5", order = 5, woxiInput = "x + 1"),
                CalcCell(id = "c6", order = 6, output = "6", error = "old", status = CalcCellStatus.ERROR),
                failed("c7", 7, "b = 5").copy(woxiOverride = ""),
            ),
        )
        val updated = CalcSessionEngine(EchoBackend()).evaluateAll(page).cells
        assertEquals(page.cells.take(3), updated.take(3))
        assertEquals("Blocked by In[1]", updated[3].error)
        assertEquals("Blocked by In[2]", updated[4].error)
        assertEquals("x + 1", updated[5].output)
        for (empty in updated.takeLast(2)) {
            assertEquals(CalcCellStatus.IDLE, empty.status)
            assertNull(empty.error)
        }
    }

    private fun cells(vararg woxi: String): List<CalcCell> =
        woxi.mapIndexed { idx, input -> CalcCell(id = "c$idx", order = idx, woxiInput = input) }

    private fun CalcPage.withInput(cellId: String, woxi: String): CalcPage =
        copy(cells = cells.map { if (it.id == cellId) it.copy(woxiInput = woxi) else it })

    /** Returns the program as its output, and fails programs that contain `bad`. */
    private class EchoBackend : WoxiBackend {
        val programs = mutableListOf<String>()

        override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
            programs.add(program)
            return if ("bad" in program) WoxiEvalResult("", "failed", 1L) else WoxiEvalResult(program, null, 1L)
        }
    }
}
