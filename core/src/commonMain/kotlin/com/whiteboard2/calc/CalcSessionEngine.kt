package com.whiteboard2.calc

class CalcSessionEngine(
    private val woxiBackend: WoxiBackend,
) {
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

    suspend fun evaluateFromCells(
        page: CalcPage,
        changedCellIds: Set<String>,
        timeoutMs: Long = 5_000L,
    ): CalcPage {
        val annotated = CalcDependencyGraph.annotateCells(page.cells)
        val graph = CalcDependencyGraph.build(annotated)
        val executionOrder = graph.downstreamExecutionOrder(changedCellIds, annotated)
        return executeCells(page.copy(cells = annotated), graph, executionOrder, timeoutMs)
    }

    suspend fun evaluateAll(
        page: CalcPage,
        timeoutMs: Long = 5_000L,
    ): CalcPage {
        val annotated = CalcDependencyGraph.annotateCells(page.cells)
        val graph = CalcDependencyGraph.build(annotated)
        val executionOrder = graph.topologicalOrder(annotated)
        return executeCells(page.copy(cells = annotated), graph, executionOrder, timeoutMs)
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

        val updatedPage = page.copy(cells = remaining)
        if (directConsumers.isEmpty()) return updatedPage
        return evaluateFromCells(updatedPage, directConsumers, timeoutMs)
    }

    private suspend fun executeCells(
        page: CalcPage,
        graph: CalcDependencyGraph,
        executionOrder: List<String>,
        timeoutMs: Long,
    ): CalcPage {
        if (executionOrder.isEmpty()) return page
        val cellsById = page.cells.associateByTo(LinkedHashMap()) { it.id }

        for (cellId in executionOrder) {
            val cell = cellsById[cellId] ?: continue
            val expr = cell.effectiveWoxiInput.trim()

            if (expr.isEmpty()) {
                cellsById[cellId] = cell.copy(
                    output = "",
                    error = null,
                    status = CalcCellStatus.IDLE,
                    evalMs = 0L,
                )
                continue
            }

            if (cellId in graph.cyclicCellIds) {
                val cycleSyms = (cell.definedSymbols + cell.referencedSymbols).distinct().joinToString(", ")
                cellsById[cellId] = cell.copy(
                    output = "",
                    error = "Cyclic dependency involving: $cycleSyms",
                    status = CalcCellStatus.ERROR,
                    evalMs = 0L,
                )
                continue
            }

            val currentCells = cellsById.values.toList()
            val program = buildProgram(currentCells, graph, cellId)
            val result = woxiBackend.evaluate(program, timeoutMs)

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

    private fun buildProgram(
        cells: List<CalcCell>,
        graph: CalcDependencyGraph,
        targetCellId: String,
    ): String {
        val cellsById = cells.associateBy { it.id }
        val target = cellsById.getValue(targetCellId)
        val targetExpr = target.effectiveWoxiInput.trim()
        if (targetExpr.isEmpty()) return ""

        val upstreamIds = graph.upstreamAncestorsInOrder(targetCellId, cells)
        val statements = ArrayList<String>(upstreamIds.size + 1)
        for (upId in upstreamIds) {
            val upCell = cellsById[upId] ?: continue
            if (upCell.status == CalcCellStatus.ERROR) continue
            if (upId in graph.cyclicCellIds) continue
            val upExpr = upCell.effectiveWoxiInput.trim()
            if (upExpr.isNotEmpty()) {
                statements.add(upExpr)
            }
        }
        statements.add(targetExpr)
        return statements.joinToString("; ")
    }
}
