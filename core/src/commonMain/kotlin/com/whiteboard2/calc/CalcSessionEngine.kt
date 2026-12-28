package com.whiteboard2.calc

class CalcSessionEngine(
    private val woxiBackend: WoxiBackend,
) {
    private data class Evaluation(val program: String, val output: String, val error: String?)

    /** The last evaluation of each cell, to find cells that show the result of an older program. */
    private val evaluations = HashMap<String, Evaluation>()

    fun buildProgram(
        page: CalcPage,
        targetCellId: String,
    ): String {
        val annotated = CalcDependencyGraph.annotateCells(page.cells)
        val graph = CalcDependencyGraph.build(annotated)
        return buildProgram(annotated, graph, targetCellId)
    }

    suspend fun evaluateFromCell(
        page: CalcPage,
        changedCellId: String,
        timeoutMs: Long = 5_000L,
    ): CalcPage = evaluateFromCells(page, setOf(changedCellId), timeoutMs)

    /**
     * Evaluates the given cells and everything that uses them. Also evaluates cells that show an outdated result, for
     * example because the definition they used was renamed or cleared.
     */
    suspend fun evaluateFromCells(
        page: CalcPage,
        changedCellIds: Set<String>,
        timeoutMs: Long = 5_000L,
    ): CalcPage {
        val annotated = CalcDependencyGraph.annotateCells(page.cells)
        val graph = CalcDependencyGraph.build(annotated)
        val requested = graph.downstreamExecutionOrder(changedCellIds, annotated).toSet()
        return executeCells(page.copy(cells = annotated), graph, requested, timeoutMs)
    }

    suspend fun evaluateAll(
        page: CalcPage,
        timeoutMs: Long = 5_000L,
    ): CalcPage {
        val annotated = CalcDependencyGraph.annotateCells(page.cells)
        val graph = CalcDependencyGraph.build(annotated)
        val requested = graph.topologicalOrder(annotated).toSet()
        return executeCells(page.copy(cells = annotated), graph, requested, timeoutMs)
    }

    suspend fun removeCellAndRecompute(
        page: CalcPage,
        removedCellId: String,
        timeoutMs: Long = 5_000L,
    ): CalcPage {
        val oldAnnotated = CalcDependencyGraph.annotateCells(page.cells)
        val oldGraph = CalcDependencyGraph.build(oldAnnotated)
        val directConsumers = oldGraph.edges[removedCellId].orEmpty().filter { it != removedCellId }.toSet()

        val remaining = oldAnnotated
            .filter { it.id != removedCellId }
            .sortedBy { it.order }
            .mapIndexed { idx, cell -> cell.copy(order = idx) }

        return evaluateFromCells(page.copy(cells = remaining), directConsumers, timeoutMs)
    }

    private suspend fun executeCells(
        page: CalcPage,
        graph: CalcDependencyGraph,
        requestedCellIds: Set<String>,
        timeoutMs: Long,
    ): CalcPage {
        val cellsById = page.cells.associateByTo(LinkedHashMap()) { it.id }
        evaluations.keys.retainAll(cellsById.keys)

        for (cellId in graph.topologicalOrder(page.cells)) {
            val cell = cellsById.getValue(cellId)
            val isRequested = cellId in requestedCellIds

            if (cell.effectiveWoxiInput.isBlank()) {
                if (!cell.hasLatexError && (isRequested || cell.showsEvaluation)) {
                    cellsById[cellId] = cell.copy(
                        output = "",
                        error = null,
                        status = CalcCellStatus.IDLE,
                        evalMs = 0L,
                    )
                }
                continue
            }

            val currentCells = cellsById.values.toList()
            val blockedError = blockedError(cell, currentCells, graph)
            if (blockedError != null) {
                if (isRequested || (cell.showsEvaluation && cell.error != blockedError)) {
                    cellsById[cellId] = cell.copy(
                        output = "",
                        error = blockedError,
                        status = CalcCellStatus.ERROR,
                        evalMs = 0L,
                    )
                }
                continue
            }

            val program = buildProgram(currentCells, graph, cellId)
            if (!isRequested && !(cell.showsEvaluation && isOutdated(cell, program, graph))) continue

            val result = woxiBackend.evaluate(program, timeoutMs)
            evaluations[cellId] = Evaluation(program, result.output, result.error)
            cellsById[cellId] = cell.copy(
                output = result.output,
                error = result.error,
                status = if (result.error == null) CalcCellStatus.OK else CalcCellStatus.ERROR,
                evalMs = result.elapsedMs,
            )
        }

        val orderedCells = page.cells.map { cellsById.getValue(it.id) }
        return page.copy(cells = orderedCells)
    }

    /** Why the cell cannot be evaluated, or null. Cells above it in execution order must be up to date. */
    private fun blockedError(cell: CalcCell, cells: List<CalcCell>, graph: CalcDependencyGraph): String? {
        if (cell.id in graph.cyclicCellIds) {
            val cycleSyms = (cell.definedSymbols + cell.referencedSymbols).distinct().joinToString(", ")
            return "Cyclic dependency involving: $cycleSyms"
        }
        val upstreamIds = graph.upstreamCells[cell.id].orEmpty()
        val failed = cells.filter { it.id in upstreamIds }.sortedBy { it.order }.firstOrNull {
            it.id in graph.cyclicCellIds || (it.status == CalcCellStatus.ERROR && !it.hasOcrError)
        }
        return failed?.let { "Blocked by In[${it.order + 1}]" }
    }

    private fun isOutdated(cell: CalcCell, program: String, graph: CalcDependencyGraph): Boolean {
        val last = evaluations[cell.id]
            // Evaluated before this document was opened. Only a cell without symbols can be trusted then.
            ?: return cell.error != null || cell.referencedSymbols.isNotEmpty() ||
                graph.upstreamCells[cell.id].orEmpty().isNotEmpty()
        // The caller may have dropped the last result, so what the cell shows counts too.
        return last != Evaluation(program, cell.output, cell.error)
    }

    /** False for cells that were never run, or whose handwriting could not be read. */
    private val CalcCell.showsEvaluation: Boolean
        get() = status == CalcCellStatus.OK || (status == CalcCellStatus.ERROR && !hasOcrError)

    private val CalcCell.hasOcrError: Boolean
        get() = error?.startsWith("OCR:") == true

    private fun buildProgram(
        cells: List<CalcCell>,
        graph: CalcDependencyGraph,
        targetCellId: String,
    ): String {
        val cellsById = cells.associateBy { it.id }
        val targetExpr = cellsById.getValue(targetCellId).effectiveWoxiInput.trim()
        if (targetExpr.isEmpty()) return ""

        // `a = 5;` must not become `a = 5;;`, which is a Span
        val upstreamExprs = graph.upstreamAncestorsInOrder(targetCellId, cells)
            .map { id -> cellsById.getValue(id).effectiveWoxiInput.trimEnd { it == ';' || it.isWhitespace() }.trim() }
            .filter { it.isNotEmpty() }
        return (upstreamExprs + targetExpr).joinToString("; ")
    }
}
