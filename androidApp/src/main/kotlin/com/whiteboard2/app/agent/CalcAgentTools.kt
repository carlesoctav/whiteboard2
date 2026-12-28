package com.whiteboard2.app.agent

import com.whiteboard2.app.calc.WoxiLanguageServer
import com.whiteboard2.app.ui.calc.WoxiCalcController
import com.whiteboard2.calc.CalcCell
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.calc.whyNotMathOnly
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_RESULT_LENGTH = 4_000

/** Lets the agent use Calc. [approve] asks the user, and is called before every change to a cell. */
internal fun calcAgentTools(
    calc: WoxiCalcController,
    woxi: WoxiBackend,
    languageServer: WoxiLanguageServer,
    approve: suspend (question: String, detail: String) -> Boolean,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
): List<AgentTool> {
    fun cells() = calc.state.value.activePage.cells

    fun checkMath(expression: String) {
        if (expression.isBlank()) throw ToolException("The expression is empty")
        val ownNames = cells().flatMap { it.definedSymbols }
        whyNotMathOnly(expression, ownNames)?.let { throw ToolException("Only math is allowed: $it") }
    }

    fun findCell(number: String): CalcCell =
        cells().find { it.order + 1 == number.trim().removePrefix("In[").removeSuffix("]").toIntOrNull() }
            ?: throw ToolException("There is no cell $number. Use list_cells to see the cells")

    suspend fun askFirst(question: String, detail: String) {
        if (!approve(question, detail)) throw ToolException("The user did not allow this. Do not try it again")
    }

    val expressionParameter = "expression" to "a Woxi expression (Wolfram Language), such as Integrate[x^2, {x, 1, 2}]"
    val cellParameter = "cell" to "the number of the cell, such as 3 for In[3]"
    return listOf(
        AgentTool("list_cells", "Shows the cells of the calculator with their results.") {
            withContext(mainDispatcher) { cells().joinToString("\n") { it.describe() }.take(MAX_RESULT_LENGTH) }
        },
        AgentTool(
            "run_woxi",
            "Calculates an expression without adding a cell. It cannot use variables that are defined in cells.",
            mapOf(expressionParameter),
        ) { arguments ->
            val expression = arguments.getValue("expression")
            withContext(mainDispatcher) { checkMath(expression) }
            val result = woxi.evaluate(expression)
            listOfNotNull(result.output, result.error?.let { "Error: $it" })
                .filter { it.isNotBlank() }.joinToString("\n").ifEmpty { "No result" }.take(MAX_RESULT_LENGTH)
        },
        AgentTool(
            "woxi_help",
            "Shows the parameters and options of a Woxi function.",
            mapOf("function" to "the name of the function, such as Integrate"),
        ) { arguments ->
            val name = arguments.getValue("function")
            val help = languageServer.help(name) ?: throw ToolException("Woxi has no help for $name")
            (help.forms.map { "$name[${it.label}]" } + help.options.map { "option ${it.name} -> ${it.default}" })
                .joinToString("\n").take(MAX_RESULT_LENGTH)
        },
        AgentTool("add_cell", "Adds a cell to the calculator and runs it.", mapOf(expressionParameter)) { arguments ->
            val expression = arguments.getValue("expression")
            withContext(mainDispatcher) {
                checkMath(expression)
                askFirst("Add a cell?", expression)
                calc.addCell()
                calc.writeAndRun(calc.state.value.activeCellId, expression)?.describe()
                    ?: throw ToolException("The cell was removed")
            }
        },
        AgentTool(
            "edit_cell",
            "Replaces the expression of a cell and runs it.",
            mapOf(cellParameter, expressionParameter),
        ) { arguments ->
            val expression = arguments.getValue("expression")
            withContext(mainDispatcher) {
                val cell = findCell(arguments.getValue("cell"))
                checkMath(expression)
                askFirst("Change In[${cell.order + 1}]?", "${cell.effectiveWoxiInput}\n→ $expression")
                calc.writeAndRun(cell.id, expression)?.describe() ?: throw ToolException("The cell was removed")
            }
        },
        AgentTool("delete_cell", "Deletes a cell.", mapOf(cellParameter)) { arguments ->
            withContext(mainDispatcher) {
                val cell = findCell(arguments.getValue("cell"))
                askFirst("Delete In[${cell.order + 1}]?", cell.effectiveWoxiInput.ifBlank { "An empty cell" })
                calc.deleteCell(cell.id)
                "Deleted. The numbers of the cells after it changed"
            }
        },
    )
}

private fun CalcCell.describe(): String = buildString {
    append("In[${order + 1}]: ")
    append(effectiveWoxiInput.ifBlank { if (strokes.isEmpty()) "(empty)" else "(handwriting that was not read yet)" })
    if (output.isNotBlank()) append("\n  result: $output")
    error?.let { append("\n  error: $it") }
}
