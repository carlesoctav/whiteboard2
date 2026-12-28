package com.whiteboard2.app.ui.calc

import com.whiteboard2.calc.CalcCell
import com.whiteboard2.calc.CalcCellStatus
import com.whiteboard2.calc.CalcDocument
import com.whiteboard2.calc.CalcModifier
import com.whiteboard2.calc.CalcPage
import com.whiteboard2.calc.LatexToWoxiTranspiler
import com.whiteboard2.calc.MathOcrBackend
import com.whiteboard2.calc.MathOcrResult
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.calc.WoxiEvalResult
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Input that arrives while OCR or Woxi is still working, on virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class WoxiCalcControllerAsyncTest {

    /** Recognizes the ids of the strokes, so a result shows which strokes produced it. */
    private class SlowOcr(val latexFor: (List<String>) -> String) : MathOcrBackend {
        val started = mutableListOf<List<String>>()
        override suspend fun recognize(strokes: List<WbStroke>): MathOcrResult {
            val ids = strokes.map { it.id }
            started += ids
            delay(OCR_MS)
            return MathOcrResult(latexFor(ids), OCR_MS)
        }
    }

    private class SlowWoxi : WoxiBackend {
        val programs = mutableListOf<String>()
        override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
            programs += program
            delay(EVAL_MS)
            return WoxiEvalResult("out($program)", null, EVAL_MS)
        }
    }

    private class Fixture(scope: TestScope, latexFor: (List<String>) -> String = { it.joinToString("+") }) {
        val ocr = SlowOcr(latexFor)
        val woxi = SlowWoxi()
        val saved = mutableListOf<CalcDocument>()
        private var seq = 0
        val controller = WoxiCalcController(
            // Runs launched work right away, like the app's Main.immediate scope.
            scope = scope.backgroundScope + UnconfinedTestDispatcher(scope.testScheduler),
            ocrBackend = ocr,
            woxiBackend = woxi,
            isOcrModelReady = { true },
            onPersist = { saved += it },
            nowMs = { 1L },
            idGenerator = { "c${seq++}" },
            computeDispatcher = StandardTestDispatcher(scope.testScheduler),
        )
        val state get() = controller.state.value
        val cells get() = state.activePage.cells
        fun cell(id: String) = cells.first { it.id == id }

        init {
            controller.loadDocument(CalcDocument(notebookId = "nb", sectionId = "sec"))
        }

        fun typeCells(vararg exprs: String) {
            exprs.forEachIndexed { i, expr ->
                if (i > 0) controller.addCell()
                controller.updateWoxiOverride("c$i", expr)
            }
        }
    }

    private fun strokes(vararg ids: String) = ids.map {
        WbStroke(id = it, color = "#000000", size = 3f, tool = WbTool.PEN, points = listOf(WbPoint(1f, 1f)))
    }

    /** advanceUntilIdle does not wait for backgroundScope work, so step the clock instead. */
    private fun TestScope.settle() {
        advanceTimeBy(60_000L)
        runCurrent()
    }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun cellAddedAndWrittenDuringEvalSurvives() = runTest {
        val f = Fixture(this)
        f.typeCells("1+1")
        f.controller.runActiveCell()
        advance(EVAL_MS / 2)
        f.controller.addCell()
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        settle()
        assertEquals(listOf("c0", "c1"), f.cells.map { it.id })
        assertEquals("c1", f.state.activeCell?.id)
        assertEquals("out(1+1)", f.cell("c0").output)
        assertEquals(CalcCellStatus.OK, f.cell("c0").status)
        assertEquals(strokes("x"), f.cell("c1").strokes)
        assertEquals("x", f.cell("c1").latex)
        assertEquals(f.state.document, f.saved.last())
    }

    @Test
    fun strokesAddedToEvaluatingCellSurvive() = runTest {
        val f = Fixture(this)
        f.typeCells("1+1")
        f.controller.runActiveCell()
        advance(EVAL_MS / 2)
        f.controller.setAutoOcrEnabled(false)
        f.controller.onActiveCellStrokesChanged(strokes("x", "y"))
        settle()
        assertEquals(strokes("x", "y"), f.cell("c0").strokes)
        assertEquals("out(1+1)", f.cell("c0").output)
        assertFalse(f.state.isEvaluating)
    }

    @Test
    fun textTypedDuringEvalSurvivesAndStaleResultIsDropped() = runTest {
        val f = Fixture(this)
        f.typeCells("a = 1", "a + 1")
        f.controller.runCellDirect("c0")
        advance(EVAL_MS / 2)
        f.controller.updateWoxiOverride("c0", "a = 2")
        f.controller.updateWoxiOverride("c1", "a + 2")
        settle()
        assertEquals("a = 2", f.cell("c0").effectiveWoxiInput)
        assertEquals("a + 2", f.cell("c1").effectiveWoxiInput)
        assertEquals("", f.cell("c0").output)
        assertEquals("", f.cell("c1").output)
        assertEquals(CalcCellStatus.IDLE, f.cell("c0").status)
        assertFalse(f.state.isEvaluating)
    }

    @Test
    fun dependentEditedDuringEvalKeepsItsEditAndNotTheOldResult() = runTest {
        val f = Fixture(this)
        f.typeCells("a = 1", "a + 1")
        f.controller.runCellDirect("c0")
        advance(EVAL_MS / 2)
        f.controller.updateWoxiOverride("c1", "a + 2")
        settle()
        assertEquals("out(a = 1)", f.cell("c0").output)
        assertEquals("a + 2", f.cell("c1").effectiveWoxiInput)
        assertEquals("", f.cell("c1").output)
    }

    @Test
    fun cellDeletedDuringEvalStaysDeleted() = runTest {
        val f = Fixture(this)
        f.typeCells("1", "2")
        f.controller.runCellDirect("c0")
        advance(EVAL_MS / 2)
        f.controller.deleteCell("c1")
        settle()
        assertEquals(listOf("c0"), f.cells.map { it.id })
        assertEquals("out(1)", f.cell("c0").output)
    }

    @Test
    fun runningTwoCellsFinishesBoth() = runTest {
        val f = Fixture(this)
        f.typeCells("1", "2")
        f.controller.runCellDirect("c0")
        advance(EVAL_MS / 2)
        f.controller.runCellDirect("c1")
        assertTrue(f.state.isEvaluating)
        settle()
        assertEquals(listOf("out(1)", "out(2)"), f.cells.map { it.output })
        assertTrue(f.cells.all { it.status == CalcCellStatus.OK })
        assertFalse(f.state.isEvaluating)
    }

    @Test
    fun rerunningACellKeepsOnlyTheNewestRun() = runTest {
        val f = Fixture(this)
        f.typeCells("x")
        f.controller.applyModifierToCell("c0", CalcModifier.FACTOR)
        advance(EVAL_MS / 2)
        f.controller.applyModifierToCell("c0", CalcModifier.EXPAND)
        advance(EVAL_MS / 2 + 1)
        assertTrue(f.state.isEvaluating)
        assertEquals(CalcCellStatus.EVALUATING, f.cell("c0").status)
        settle()
        assertEquals("out(Expand[x])", f.cell("c0").output)
        assertFalse(f.state.isEvaluating)
    }

    @Test
    fun quickDeletesAreBothKeptAndDependentsRecompute() = runTest {
        val f = Fixture(this)
        f.typeCells("a = 1", "b = 2", "a + b")
        f.controller.runCellDirect("c2")
        settle()
        f.controller.deleteCell("c0")
        assertEquals(listOf("c1", "c2"), f.cells.map { it.id })
        advance(EVAL_MS / 2)
        f.controller.deleteCell("c1")
        assertEquals(listOf("c2"), f.cells.map { it.id })
        advance(1L)
        assertTrue(f.state.isEvaluating)
        settle()
        assertEquals(listOf("c2"), f.cells.map { it.id })
        assertEquals(0, f.cell("c2").order)
        assertEquals("out(a + b)", f.cell("c2").output)
        assertFalse(f.state.isEvaluating)
    }

    @Test
    fun loadingResetsSavedTransientStatus() = runTest {
        val f = Fixture(this)
        val cells = listOf(
            CalcCell(id = "a", order = 0, woxiInput = "1", status = CalcCellStatus.EVALUATING),
            CalcCell(id = "b", order = 1, woxiInput = "2", status = CalcCellStatus.RECOGNIZING),
            CalcCell(id = "c", order = 2, woxiInput = "3", status = CalcCellStatus.OK),
        )
        f.controller.loadDocument(CalcDocument(notebookId = "nb", sectionId = "s2", pages = listOf(CalcPage(cells = cells))))
        assertEquals(
            listOf(CalcCellStatus.IDLE, CalcCellStatus.IDLE, CalcCellStatus.OK),
            f.cells.map { it.status },
        )
    }

    @Test
    fun nextCellStillRecognizesTheCellBeingLeft() = runTest {
        val f = Fixture(this)
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        advance(100L)
        f.controller.addCell()
        settle()
        assertEquals("x", f.cell("c0").latex)
        assertEquals("c1", f.state.activeCell?.id)
        assertTrue(f.state.suggestedActions.isEmpty())
    }

    @Test
    fun selectingAnotherCellDuringOcrStillFinishesIt() = runTest {
        val f = Fixture(this)
        f.controller.addCell()
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        advance(f.state.autoOcrDelayMs + OCR_MS / 2)
        assertTrue(f.state.isRecognizing)
        f.controller.selectCell("c0")
        settle()
        assertEquals("x", f.cell("c1").latex)
        assertEquals(1, f.ocr.started.size)
    }

    @Test
    fun leftCellIsRecognizedAfterWritingInTheNextOne() = runTest {
        val f = Fixture(this)
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        f.controller.addCell()
        advance(OCR_MS / 2)
        f.controller.onWritingStateChanged(true)
        advance(5_000L)
        assertEquals("", f.cell("c0").latex)
        f.controller.onActiveCellStrokesChanged(strokes("y"))
        f.controller.onWritingStateChanged(false)
        settle()
        assertEquals("x", f.cell("c0").latex)
        assertEquals("y", f.cell("c1").latex)
        assertFalse(f.state.isRecognizing)
    }

    @Test
    fun runRecognizesNewStrokesOfACellThatWasLeft() = runTest {
        val f = Fixture(this)
        f.controller.setAutoOcrEnabled(false)
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        f.controller.recognizeActiveCellNow()
        settle()
        f.controller.onActiveCellStrokesChanged(strokes("x", "y"))
        f.controller.addCell()
        f.controller.selectCell("c0")
        f.controller.runActiveCell()
        settle()
        assertEquals("out(x + y)", f.cell("c0").output)
    }

    @Test
    fun typedTextIsNotReplacedByPendingOrRunningOcr() = runTest {
        val f = Fixture(this)
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        advance(100L)
        f.controller.updateWoxiOverride("c0", "typed")
        settle()
        assertEquals("typed", f.cell("c0").effectiveWoxiInput)

        f.controller.recognizeActiveCellNow()
        advance(OCR_MS / 2)
        f.controller.updateWoxiOverride("c0", "typed2")
        assertFalse(f.state.isRecognizing)
        settle()
        assertEquals("typed2", f.cell("c0").effectiveWoxiInput)
        assertEquals(CalcCellStatus.IDLE, f.cell("c0").status)
        assertFalse(f.state.isRecognizing)
    }

    @Test
    fun strokesAddedDuringManualOcrAreRecognizedByTheNextRun() = runTest {
        val f = Fixture(this)
        f.controller.setAutoOcrEnabled(false)
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        f.controller.recognizeActiveCellNow()
        advance(OCR_MS / 2)
        f.controller.onActiveCellStrokesChanged(strokes("x", "y"))
        settle()
        assertEquals("", f.cell("c0").latex)
        f.controller.runActiveCell()
        settle()
        assertEquals("x+y", f.cell("c0").latex)
        assertEquals(CalcCellStatus.OK, f.cell("c0").status)
    }

    @Test
    fun correctionIsTheBaseOfEveryLaterModifierAlsoAfterReload() = runTest {
        val f = Fixture(this) { "x+1" }
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        settle()
        f.controller.updateWoxiOverride("c0", "x^2-9")
        f.controller.applyModifierToCell("c0", CalcModifier.FACTOR)
        settle()
        assertEquals("Factor[x^2-9]", f.cell("c0").effectiveWoxiInput)
        f.controller.applyModifierToCell("c0", CalcModifier.EXPAND)
        settle()
        assertEquals("Expand[x^2-9]", f.cell("c0").effectiveWoxiInput)

        f.controller.loadDocument(CalcDocument.fromJson(f.saved.last().toJson()))
        f.controller.applyModifierToCell("c0", CalcModifier.SIMPLIFY)
        settle()
        assertEquals("Simplify[x^2-9]", f.cell("c0").effectiveWoxiInput)

        // New handwriting replaces the correction.
        f.controller.onActiveCellStrokesChanged(strokes("x", "y"))
        settle()
        f.controller.applyModifierToCell("c0", CalcModifier.FACTOR)
        settle()
        assertEquals("Factor[x + 1]", f.cell("c0").effectiveWoxiInput)
    }

    @Test
    fun runEvaluatesAsWrittenAndSolvesOnlyEquations() = runTest {
        var latex = """\begin{pmatrix} 1 & 2 \\ 3 & 4 \end{pmatrix}"""
        val f = Fixture(this) { latex }
        f.controller.onActiveCellStrokesChanged(strokes("m"))
        f.controller.runActiveCell()
        settle()
        assertEquals("{{1, 2}, {3, 4}}", f.woxi.programs.single())
        assertEquals("{{1, 2}, {3, 4}}", f.cell("c0").effectiveWoxiInput)

        latex = "x + x"
        f.controller.addCell()
        f.controller.onActiveCellStrokesChanged(strokes("s"))
        settle()
        f.controller.runActiveCell()
        settle()
        assertEquals("x + x", f.woxi.programs.last())
        assertEquals(CalcModifier.AUTO, f.cell("c1").modifier)
    }

    @Test
    fun runSolvesAHandwrittenEquation() = runTest {
        val f = Fixture(this) { "x^2 - 4 = 0" }
        f.controller.onActiveCellStrokesChanged(strokes("e"))
        f.controller.runActiveCell()
        settle()
        assertEquals("Solve[x^2 - 4 == 0]", f.woxi.programs.single())
        assertEquals(CalcModifier.SOLVE, f.cell("c0").modifier)
    }

    @Test
    fun latexThatCannotBeParsedShowsTheErrorAndIsNotEvaluated() = runTest {
        val f = Fixture(this) { if (it == listOf("good")) "1+1" else BAD_LATEX }
        f.controller.onActiveCellStrokesChanged(strokes("good"))
        f.controller.runActiveCell()
        settle()
        assertEquals("out(1 + 1)", f.cell("c0").output)

        f.controller.onActiveCellStrokesChanged(strokes("good", "bad"))
        f.controller.runActiveCell()
        settle()
        val expected = LatexToWoxiTranspiler.analyze(BAD_LATEX).parseError
        fun assertShowsError() {
            val cell = f.cell("c0")
            assertTrue(!expected.isNullOrBlank())
            assertEquals(expected, cell.error)
            assertEquals(CalcCellStatus.ERROR, cell.status)
            assertEquals(BAD_LATEX, cell.latex)
            assertEquals("", cell.output)
            assertFalse(f.state.isEvaluating)
        }
        assertShowsError()

        // Running it again, or running another cell, keeps the message and evaluates nothing for it.
        f.controller.runActiveCell()
        f.controller.applyModifierToCell("c0", CalcModifier.FACTOR)
        f.controller.addCell()
        f.controller.updateWoxiOverride("c1", "2")
        f.controller.runCellDirect("c1")
        settle()
        assertShowsError()
        assertEquals(listOf("1 + 1", "2"), f.woxi.programs)
        assertEquals(2, f.ocr.started.size)

        f.controller.updateWoxiOverride("c0", "3")
        assertNull(f.cell("c0").error)
        assertEquals(CalcCellStatus.IDLE, f.cell("c0").status)
    }

    @Test
    fun clearingThePadUpdatesDependents() = runTest {
        val f = Fixture(this) { "a = 5" }
        f.controller.onActiveCellStrokesChanged(strokes("d"))
        f.controller.runActiveCell()
        f.controller.addCell()
        f.controller.updateWoxiOverride("c1", "a + 1")
        f.controller.runCellDirect("c1")
        settle()
        assertEquals("out(a = 5; a + 1)", f.cell("c1").output)

        f.controller.selectCell("c0")
        f.controller.onActiveCellStrokesChanged(emptyList())
        settle()
        assertEquals("out(a + 1)", f.cell("c1").output)
        assertEquals("", f.cell("c0").output)
        assertEquals(CalcCellStatus.IDLE, f.cell("c0").status)
        assertFalse(f.state.isEvaluating)
    }

    @Test
    fun unreadableDefinitionBlocksDependentsAtOnce() = runTest {
        for (recognize in listOf<(WoxiCalcController) -> Unit>({}, { it.recognizeActiveCellNow() }, { it.runActiveCell() })) {
            val f = Fixture(this) { if (it == listOf("good")) "a = 5" else "a = $BAD_LATEX" }
            f.controller.onActiveCellStrokesChanged(strokes("good"))
            f.controller.runActiveCell()
            f.controller.addCell()
            f.controller.updateWoxiOverride("c1", "a + 1")
            f.controller.runCellDirect("c1")
            settle()
            assertEquals("out(a = 5; a + 1)", f.cell("c1").output)

            f.controller.selectCell("c0")
            f.controller.onActiveCellStrokesChanged(strokes("bad"))
            recognize(f.controller)
            settle()
            assertEquals("Blocked by In[1]", f.cell("c1").error)
            assertEquals("", f.cell("c1").output)
            assertEquals(CalcCellStatus.ERROR, f.cell("c0").status)
            assertEquals("a = $BAD_LATEX", f.cell("c0").latex)
            assertFalse(f.state.isEvaluating)
        }
    }

    @Test
    fun recognizedCellsFollowTheKnownMatrices() = runTest {
        val f = Fixture(this) { "A A" }
        f.controller.onActiveCellStrokesChanged(strokes("p"))
        settle()
        val scalar = f.cell("c0").woxiInput
        assertEquals(LatexToWoxiTranspiler.transpile("A A"), scalar)
        val matrix = LatexToWoxiTranspiler.transpile("A A", knownMatrices = setOf("A"))
        assertTrue(scalar != matrix)

        f.controller.applyModifierToCell("c0", CalcModifier.SIMPLIFY)
        f.controller.addCell()
        f.controller.updateWoxiOverride("c1", "A = {{1, 2}, {3, 4}}")
        settle()
        assertEquals("Simplify[$matrix]", f.cell("c0").woxiInput)
        assertEquals("the old result was for another formula", "", f.cell("c0").output)

        // The dependent is evaluated with the new input even if the definition is run at once.
        f.controller.updateWoxiOverride("c1", "A = 2")
        f.controller.runCellDirect("c1")
        settle()
        assertEquals("Simplify[$scalar]", f.cell("c0").woxiInput)
        assertEquals("out(A = 2; Simplify[$scalar])", f.cell("c0").output)

        // Typed text is never rewritten.
        f.controller.updateWoxiOverride("c0", "A*A")
        f.controller.updateWoxiOverride("c1", "A = {{1, 2}, {3, 4}}")
        settle()
        assertEquals("A*A", f.cell("c0").effectiveWoxiInput)
    }

    @Test
    fun lateStrokesAreSavedToTheCellTheyBelongTo() = runTest {
        val f = Fixture(this)
        f.controller.onActiveCellStrokesChanged(strokes("x"))
        f.controller.addCell()
        f.controller.updateWoxiOverride("c1", "5")
        f.controller.onCellStrokesChanged("c0", strokes("x", "y"))
        settle()
        assertEquals(strokes("x", "y"), f.cell("c0").strokes)
        assertEquals("x+y", f.cell("c0").latex.replace(" ", ""))
        assertEquals("c1", f.state.activeCellId)
        assertEquals(emptyList<WbStroke>(), f.cell("c1").strokes)
        assertEquals("5", f.cell("c1").effectiveWoxiInput)
        f.controller.onCellStrokesChanged("deleted", strokes("z"))
        assertEquals(2, f.cells.size)
    }

    @Test
    fun savesAreBatchedAndNothingIsLostWhenSwitchingSections() = runTest {
        val f = Fixture(this)
        f.controller.setAutoOcrEnabled(false)
        for (i in 1..20) {
            f.controller.onActiveCellStrokesChanged(strokes(*Array(i) { "s$it" }))
            advance(20L)
        }
        assertTrue("saved ${f.saved.size} times", f.saved.size <= 2)
        f.controller.loadDocument(CalcDocument(notebookId = "nb", sectionId = "other"))
        assertNull(f.controller.unsavedDocument())
        runCurrent()
        assertEquals("sec", f.saved.last().sectionId)
        assertEquals(20, f.saved.last().activePage.cells.single().strokes.size)
        val count = f.saved.size
        settle()
        assertEquals("opening a document must not save it", count, f.saved.size)

        f.controller.onActiveCellStrokesChanged(strokes("last"))
        assertEquals(strokes("last"), f.controller.unsavedDocument()!!.activePage.cells.single().strokes)
        settle()
        assertNull(f.controller.unsavedDocument())
    }

    private companion object {
        const val OCR_MS = 1_000L
        const val EVAL_MS = 200L
        const val BAD_LATEX = "\\frac{1}{"
    }
}
