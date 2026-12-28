package com.whiteboard2.app.agent

import com.whiteboard2.app.calc.WoxiLanguageServer
import com.whiteboard2.app.ui.calc.WoxiCalcController
import com.whiteboard2.calc.CalcDocument
import com.whiteboard2.calc.MathOcrBackend
import com.whiteboard2.calc.MathOcrResult
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.calc.WoxiEvalResult
import com.whiteboard2.model.WbStroke
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CalcAgentToolsTest {
    @Test
    fun changesNeedApprovalAndOnlyMathReachesWoxi() = runTest {
        val programs = mutableListOf<String>()
        val woxi = object : WoxiBackend {
            override suspend fun evaluate(program: String, timeoutMs: Long): WoxiEvalResult {
                programs += program
                return WoxiEvalResult(output = "7/3", error = null, elapsedMs = 1L)
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calc = WoxiCalcController(
            scope = backgroundScope,
            ocrBackend = object : MathOcrBackend {
                override suspend fun recognize(strokes: List<WbStroke>) = MathOcrResult(latex = "", elapsedMs = 0L)
            },
            woxiBackend = woxi,
            isOcrModelReady = { false },
            onPersist = {},
            computeDispatcher = dispatcher,
        )
        calc.loadDocument(CalcDocument(notebookId = "n", sectionId = "s"))
        val questions = mutableListOf<String>()
        var isAllowed = false
        val tools = calcAgentTools(
            calc, woxi, WoxiLanguageServer(File("/missing")),
            approve = { question, detail -> questions += "$question $detail"; isAllowed },
            mainDispatcher = dispatcher,
        ).associateBy { it.name }
        suspend fun call(tool: String, vararg arguments: Pair<String, String>): String = try {
            tools.getValue(tool).run(mapOf(*arguments))
        } catch (e: ToolException) {
            "refused: ${e.message}"
        }
        fun texts() = calc.state.value.activePage.cells.map { it.effectiveWoxiInput }

        assertTrue(call("add_cell", "expression" to "1+1").startsWith("refused"))
        assertEquals(listOf(""), texts())

        isAllowed = true
        for (tool in listOf("run_woxi", "add_cell")) {
            assertTrue(call(tool, "expression" to "Run[a]").startsWith("refused: Only math"))
        }
        assertTrue(call("edit_cell", "cell" to "1", "expression" to "ReadString[a]").startsWith("refused: Only math"))
        assertEquals(1, questions.size)
        assertTrue(programs.isEmpty())

        assertEquals("In[2]: Integrate[x^2, {x, 1, 2}]\n  result: 7/3", call("add_cell", "expression" to "Integrate[x^2, {x, 1, 2}]"))
        assertEquals("In[2]: 2+2\n  result: 7/3", call("edit_cell", "cell" to "In[2]", "expression" to "2+2"))
        assertTrue(call("delete_cell", "cell" to "9").startsWith("refused: There is no cell 9"))

        isAllowed = false
        call("delete_cell", "cell" to "2")
        assertEquals(listOf("", "2+2"), texts())
        isAllowed = true
        call("delete_cell", "cell" to "2")
        assertEquals(listOf(""), texts())
        assertEquals("7/3", call("run_woxi", "expression" to "1+1"))
    }
}
