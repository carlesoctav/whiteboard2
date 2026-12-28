package com.whiteboard2.app.ui.calc

import com.whiteboard2.calc.CalcCellStatus
import com.whiteboard2.calc.CalcDocument
import com.whiteboard2.calc.CalcModifier
import com.whiteboard2.calc.MathOcrBackend
import com.whiteboard2.calc.MathOcrResult
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.calc.WoxiEvalResult
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WoxiCalcControllerTest {

    private class FakeOcrBackend(
        var nextLatex: String = "",
        var delayMs: Long = 0L,
    ) : MathOcrBackend {
        var callCount: Int = 0
        override suspend fun recognize(pngBytes: ByteArray): MathOcrResult {
            callCount++
            if (delayMs > 0L) delay(delayMs)
            return MathOcrResult(latex = nextLatex, elapsedMs = 42L)
        }
    }

    private class FakeWoxiBackend(
        private val evaluator: (String) -> WoxiEvalResult,
    ) : WoxiBackend {
        val evaluatedPrograms = mutableListOf<String>()
        override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
            evaluatedPrograms.add(program)
            return evaluator(program)
        }
    }

    private fun sampleStroke(id: String = "s1"): WbStroke = WbStroke(
        id = id,
        color = "#eceef2",
        size = 3f,
        tool = WbTool.PEN,
        points = listOf(WbPoint(10f, 10f), WbPoint(50f, 50f)),
    )

    private fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) = runBlocking {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", predicate())
    }

    @Test
    fun autoOcrDebounceRecognizesWithoutAutoRunningWoxi() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ocr = FakeOcrBackend(nextLatex = "x^2 - 4 = 0")
            val woxi = FakeWoxiBackend { WoxiEvalResult(output = "{{x -> -2}, {x -> 2}}", error = null, elapsedMs = 12L) }
            val persisted = mutableListOf<CalcDocument>()
            var seq = 0
            val controller = WoxiCalcController(
                scope = scope,
                ocrBackend = ocr,
                woxiBackend = woxi,
                strokeRenderer = { byteArrayOf(1) },
                isOcrModelReady = { true },
                onPersist = { persisted.add(it) },
                nowMs = { 1_000L },
                idGenerator = { "cell-${++seq}" },
            )
            controller.loadDocument(CalcDocument(notebookId = "nb-1", sectionId = "sec-1"))
            controller.cycleAutoOcrDelay() // 2000ms
            controller.cycleAutoOcrDelay() // 800ms

            controller.onActiveCellStrokesChanged(listOf(sampleStroke()))

            // Should not have run OCR immediately
            assertEquals(0, ocr.callCount)
            assertEquals(0, woxi.evaluatedPrograms.size)

            waitUntil(timeoutMs = 2_000L) { ocr.callCount == 1 && !controller.state.value.isRecognizing }

            // OCR ran and suggested context-aware equation actions, but Woxi did NOT auto-run!
            assertEquals(0, woxi.evaluatedPrograms.size)
            val state = controller.state.value
            val cell = state.activeCell!!
            assertEquals("x^2 - 4 = 0", cell.latex)
            assertEquals("x^2 - 4 == 0", cell.woxiInput)
            assertEquals(42L, cell.ocrMs)
            assertEquals(
                listOf(CalcModifier.SOLVE, CalcModifier.NSOLVE, CalcModifier.SIMPLIFY, CalcModifier.FACTOR),
                state.suggestedActions.map { it.modifier },
            )

            // Tapping Solve runs Woxi cleanly
            val solveAction = state.suggestedActions.first { it.modifier == CalcModifier.SOLVE }
            controller.triggerAction(solveAction)
            waitUntil { woxi.evaluatedPrograms.size == 1 && !controller.state.value.isEvaluating }

            assertEquals("Solve[x^2 - 4 == 0]", woxi.evaluatedPrograms.single())
            assertEquals("{{x -> -2}, {x -> 2}}", controller.state.value.activeCell!!.output)
            assertEquals(CalcCellStatus.OK, controller.state.value.activeCell!!.status)
            assertTrue(persisted.isNotEmpty())

            // Tapping Factor next applies to base expression, NOT double-wrapped Solve[...]
            val factorAction = controller.state.value.suggestedActions.first { it.modifier == CalcModifier.FACTOR }
            controller.triggerAction(factorAction)
            waitUntil { woxi.evaluatedPrograms.size == 2 && !controller.state.value.isEvaluating }
            assertEquals("Factor[x^2 - 4 == 0]", woxi.evaluatedPrograms.last())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun writingStateCancelsPendingDebounceUntilPenLifts() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ocr = FakeOcrBackend(nextLatex = "2 + 3")
            val woxi = FakeWoxiBackend { WoxiEvalResult("5", null, 5L) }
            val controller = WoxiCalcController(
                scope = scope,
                ocrBackend = ocr,
                woxiBackend = woxi,
                strokeRenderer = { byteArrayOf(1) },
                isOcrModelReady = { true },
                onPersist = {},
            )
            controller.loadDocument(CalcDocument(notebookId = "nb-1", sectionId = "sec-1"))
            controller.cycleAutoOcrDelay() // 2000ms
            controller.cycleAutoOcrDelay() // 800ms

            controller.onActiveCellStrokesChanged(listOf(sampleStroke("s1")))
            delay(300L)
            // User begins writing another stroke before 800ms elapses -> cancels debounce!
            controller.onWritingStateChanged(true)
            delay(700L)
            assertEquals("OCR must not fire while user is actively writing", 0, ocr.callCount)

            // Pen lifts -> reschedules debounce and runs OCR cleanly
            controller.onWritingStateChanged(false)
            waitUntil(timeoutMs = 2_000L) { ocr.callCount == 1 && !controller.state.value.isRecognizing }
            assertEquals("2 + 3", controller.state.value.activeCell!!.latex)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun selectingEarlierCellAndEditingCascadesToDownstreamDependents() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ocr = FakeOcrBackend()
            val woxi = FakeWoxiBackend { program ->
                when (program) {
                    "a = 5" -> WoxiEvalResult("5", null, 5L)
                    "a = 5; a^2 + 1" -> WoxiEvalResult("26", null, 6L)
                    "a = 10" -> WoxiEvalResult("10", null, 5L)
                    "a = 10; a^2 + 1" -> WoxiEvalResult("101", null, 6L)
                    "a^2 + 1" -> WoxiEvalResult("a^2 + 1", null, 4L)
                    else -> WoxiEvalResult("", "Unexpected program: $program", 1L)
                }
            }
            val persisted = mutableListOf<CalcDocument>()
            var seq = 0
            val controller = WoxiCalcController(
                scope = scope,
                ocrBackend = ocr,
                woxiBackend = woxi,
                strokeRenderer = { byteArrayOf(1) },
                isOcrModelReady = { true },
                onPersist = { persisted.add(it) },
                idGenerator = { "cell-${++seq}" },
            )
            controller.loadDocument(CalcDocument(notebookId = "nb-1", sectionId = "sec-1"))
            val cell1Id = controller.state.value.activeCellId

            // Cell 1: a = 5
            controller.updateWoxiOverride(cell1Id, "a = 5")
            val defineAction = controller.state.value.suggestedActions.first { it.modifier == CalcModifier.DEFINE }
            controller.triggerAction(defineAction)
            waitUntil { controller.state.value.activePage.cells[0].output == "5" && !controller.state.value.isEvaluating }
            assertEquals(listOf("a"), controller.state.value.activePage.cells[0].definedSymbols)

            // Add Cell 2: a^2 + 1
            controller.addCell()
            val cell2Id = controller.state.value.activeCellId
            controller.updateWoxiOverride(cell2Id, "a^2 + 1")
            controller.runCellDirect(cell2Id)
            waitUntil { controller.state.value.activePage.cells[1].output == "26" && !controller.state.value.isEvaluating }
            assertEquals(listOf("a"), controller.state.value.activePage.cells[1].referencedSymbols)

            // Select Cell 1 -> padLoadVersion bumps so strokes reload into drawing pad
            val versionBeforeSelect = controller.state.value.padLoadVersion
            controller.selectCell(cell1Id)
            assertEquals(cell1Id, controller.state.value.activeCellId)
            assertEquals(versionBeforeSelect + 1L, controller.state.value.padLoadVersion)

            // Edit Cell 1 from a = 5 to a = 10 -> cascades and recomputes Cell 2!
            controller.updateWoxiOverride(cell1Id, "a = 10")
            val defineAction2 = controller.state.value.suggestedActions.first { it.modifier == CalcModifier.DEFINE }
            controller.triggerAction(defineAction2)
            waitUntil {
                val cells = controller.state.value.activePage.cells
                cells[0].output == "10" && cells[1].output == "101" && !controller.state.value.isEvaluating
            }

            // Delete Cell 1 -> Cell 2 shifts to order 0 and recomputes without `a = 10` preamble!
            controller.deleteCell(cell1Id)
            waitUntil {
                val cells = controller.state.value.activePage.cells
                cells.size == 1 && cells[0].id == cell2Id && cells[0].output == "a^2 + 1" && !controller.state.value.isEvaluating
            }
            assertEquals(0, controller.state.value.activePage.cells.single().order)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun manualWoxiTypingWorksWhenModelNotDownloadedAndClearResetsCell() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ocr = FakeOcrBackend(nextLatex = "should not run")
            val woxi = FakeWoxiBackend { program ->
                when (program) {
                    "Det[{{1, 2}, {3, 4}}]" -> WoxiEvalResult("-2", null, 8L)
                    else -> WoxiEvalResult(program, null, 2L)
                }
            }
            val controller = WoxiCalcController(
                scope = scope,
                ocrBackend = ocr,
                woxiBackend = woxi,
                strokeRenderer = { byteArrayOf(1) },
                isOcrModelReady = { false },
                onPersist = {},
            )
            controller.loadDocument(CalcDocument(notebookId = "nb-1", sectionId = "sec-1"))
            val cellId = controller.state.value.activeCellId

            // Writing triggers non-blocking error when trying OCR manually, without crashing
            controller.setAutoOcrEnabled(false)
            controller.onActiveCellStrokesChanged(listOf(sampleStroke()))
            controller.recognizeActiveCellNow()
            waitUntil { controller.state.value.ocrError != null }
            assertEquals(0, ocr.callCount)
            assertFalse(controller.state.value.isRecognizing)

            // Manual Woxi matrix typing immediately suggests matrix actions and evaluates cleanly
            controller.updateWoxiOverride(cellId, "{{1, 2}, {3, 4}}")
            assertNull(controller.state.value.ocrError)
            assertTrue(controller.state.value.suggestedActions.any { it.modifier == CalcModifier.DET })
            assertTrue(controller.state.value.suggestedActions.any { it.modifier == CalcModifier.EIGENVALUES })

            val detAction = controller.state.value.suggestedActions.first { it.modifier == CalcModifier.DET }
            controller.triggerAction(detAction)
            waitUntil { controller.state.value.activeCell?.output == "-2" && !controller.state.value.isEvaluating }

            // Clearing strokes resets cell state cleanly
            controller.onActiveCellStrokesChanged(emptyList())
            val cleared = controller.state.value.activeCell
            assertNotNull(cleared)
            assertTrue(cleared!!.strokes.isEmpty())
            assertEquals("", cleared.output)
            assertEquals("", cleared.effectiveWoxiInput)
            assertTrue(controller.state.value.suggestedActions.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun applyingNonSuggestedModifierToManualWoxiFunctionDefClassifiesWoxiCleanly() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val ocr = FakeOcrBackend()
            val woxi = FakeWoxiBackend { program -> WoxiEvalResult(program, null, 4L) }
            val controller = WoxiCalcController(
                scope = scope,
                ocrBackend = ocr,
                woxiBackend = woxi,
                strokeRenderer = { byteArrayOf(1) },
                isOcrModelReady = { false },
                onPersist = {},
            )
            controller.loadDocument(CalcDocument(notebookId = "nb-1", sectionId = "sec-1"))
            val cellId = controller.state.value.activeCellId

            controller.updateWoxiOverride(cellId, "f[x_] := (x + 1)^2")
            controller.applyModifierToCell(cellId, CalcModifier.EXPAND)
            waitUntil { woxi.evaluatedPrograms.size == 1 && !controller.state.value.isEvaluating }
            assertEquals("f[x_] := Expand[(x + 1)^2]", woxi.evaluatedPrograms.last())

            controller.applyModifierToCell(cellId, CalcModifier.SOLVE)
            waitUntil { woxi.evaluatedPrograms.size == 2 && !controller.state.value.isEvaluating }
            assertEquals("Solve[f[x] == (x + 1)^2]", woxi.evaluatedPrograms.last())
        } finally {
            scope.cancel()
        }
    }
}
