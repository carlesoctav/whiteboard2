package com.whiteboard2.app.ui.calc

import com.whiteboard2.calc.CalcCell
import com.whiteboard2.calc.CalcDocument
import com.whiteboard2.calc.CalcPage
import com.whiteboard2.calc.MathOcrBackend
import com.whiteboard2.calc.MathOcrResult
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.calc.WoxiEvalResult
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Strokes that the pad still holds when it is about to show another cell or document. */
@OptIn(ExperimentalCoroutinesApi::class)
class WoxiCalcPadCommitTest {

    /** Like the overlay: reports the whole page under the id it has loaded, and reloads late. */
    private class Pad(private val controller: WoxiCalcController) {
        var pageId = ""
        private var strokes = emptyList<WbStroke>()
        private var waiting = emptyList<WbStroke>()

        init {
            controller.commitPadStrokes = ::commit
            reload()
        }

        fun write(id: String) {
            waiting = waiting + stroke(id)
        }

        fun commit() {
            if (waiting.isEmpty()) return
            strokes = strokes + waiting
            waiting = emptyList()
            controller.onCellStrokesChanged(pageId, strokes)
        }

        fun reload() {
            commit()
            pageId = controller.state.value.activeCellId
            strokes = controller.state.value.activeCell?.strokes.orEmpty()
        }
    }

    private class Fixture(scope: TestScope) {
        val saved = mutableListOf<CalcDocument>()
        private var seq = 0
        val controller = WoxiCalcController(
            scope = scope.backgroundScope + UnconfinedTestDispatcher(scope.testScheduler),
            ocrBackend = object : MathOcrBackend {
                override suspend fun recognize(strokes: List<WbStroke>) =
                    MathOcrResult(strokes.joinToString("+") { it.id }, 1L)
            },
            woxiBackend = object : WoxiBackend {
                override suspend fun evaluate(program: String, timeoutMs: Long) = WoxiEvalResult("0", null, 1L)
            },
            isOcrModelReady = { true },
            onPersist = { saved += it },
            nowMs = { 1L },
            idGenerator = { "c${seq++}" },
            computeDispatcher = StandardTestDispatcher(scope.testScheduler),
        ).apply { loadDocument(CalcDocument(notebookId = "nb", sectionId = "sec")) }
        val pad = Pad(controller)

        fun strokesOf(cellId: String) =
            controller.state.value.activePage.cells.first { it.id == cellId }.strokes.map { it.id }
    }

    @Test
    fun nextCellKeepsTheWaitingStrokeInTheOldCell() = runTest {
        val f = Fixture(this)
        val loads = f.controller.state.value.padLoadVersion
        f.pad.write("x")
        f.controller.addCell()

        assertEquals(listOf("x"), f.strokesOf("c0"))
        assertEquals("one reload for one switch", loads + 1, f.controller.state.value.padLoadVersion)
        f.pad.reload()
        f.pad.write("y")
        f.pad.commit()
        assertEquals(listOf("x"), f.strokesOf("c0"))
        assertEquals(listOf("y"), f.strokesOf("c1"))
    }

    @Test
    fun strokeBetweenSwitchAndReloadStaysInTheCellThePadShows() = runTest {
        val f = Fixture(this)
        f.pad.write("x")
        f.controller.addCell()
        f.pad.write("late")
        f.pad.reload()

        assertEquals(listOf("x", "late"), f.strokesOf("c0"))
        assertEquals(emptyList<String>(), f.strokesOf("c1"))
    }

    @Test
    fun selectingACellLoadsItWithEverythingWrittenInIt() = runTest {
        val f = Fixture(this)
        f.pad.write("x")
        f.controller.addCell()
        f.pad.reload()
        f.pad.write("y")
        f.controller.selectCell("c0")
        f.pad.reload()
        f.pad.write("x2")
        f.pad.commit()

        assertEquals(listOf("x", "x2"), f.strokesOf("c0"))
        assertEquals(listOf("y"), f.strokesOf("c1"))
    }

    @Test
    fun deletingTheActiveCellDoesNotMoveItsStrokes() = runTest {
        val f = Fixture(this)
        f.controller.addCell()
        f.pad.reload()
        f.pad.write("y")
        f.controller.deleteCell("c1")
        f.pad.reload()

        assertEquals(emptyList<String>(), f.strokesOf("c0"))
    }

    @Test
    fun switchingSectionSavesTheWaitingStrokeInTheOldSection() = runTest {
        val f = Fixture(this)
        f.pad.write("x")
        f.controller.loadDocument(
            CalcDocument(notebookId = "nb", sectionId = "other", pages = listOf(CalcPage(cells = listOf(CalcCell(id = "o", order = 0))))),
        )
        f.pad.reload()
        advanceTimeBy(5_000L)
        runCurrent()

        val old = f.saved.last { it.sectionId == "sec" }
        assertEquals(listOf("x"), old.activePage.cells.single().strokes.map { it.id })
        assertEquals(emptyList<String>(), f.strokesOf("o"))
    }

    private companion object {
        fun stroke(id: String) =
            WbStroke(id = id, color = "#000000", size = 3f, tool = WbTool.PEN, points = listOf(WbPoint(1f, 1f)))
    }
}
