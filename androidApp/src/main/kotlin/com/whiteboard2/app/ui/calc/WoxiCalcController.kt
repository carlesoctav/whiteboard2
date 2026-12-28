package com.whiteboard2.app.ui.calc

import com.whiteboard2.calc.CalcActionSuggestion
import com.whiteboard2.calc.CalcCell
import com.whiteboard2.calc.CalcCellStatus
import com.whiteboard2.calc.CalcDependencyGraph
import com.whiteboard2.calc.CalcDocument
import com.whiteboard2.calc.CalcModifier
import com.whiteboard2.calc.CalcPage
import com.whiteboard2.calc.CalcSessionEngine
import com.whiteboard2.calc.EMPTY_BOX
import com.whiteboard2.calc.LatexToWoxiTranspiler
import com.whiteboard2.calc.MathOcrBackend
import com.whiteboard2.calc.TranspileResult
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.model.WbStroke
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class WoxiCalcUiState(
    val document: CalcDocument = CalcDocument(notebookId = "", sectionId = ""),
    val activeCellId: String = "",
    val padLoadVersion: Long = 0L,
    val autoOcrEnabled: Boolean = true,
    val autoOcrDelayMs: Long = DEFAULT_AUTO_OCR_DELAY_MS,
    val suggestedActions: List<CalcActionSuggestion> = emptyList(),
    val isWriting: Boolean = false,
    val isRecognizing: Boolean = false,
    val isEvaluating: Boolean = false,
    val ocrError: String? = null,
) {
    val activePage: CalcPage
        get() = document.activePage

    val activeCell: CalcCell?
        get() = activePage.cells.firstOrNull { it.id == activeCellId }

    companion object {
        const val DEFAULT_AUTO_OCR_DELAY_MS = 1_200L
        val AUTO_OCR_INTERVAL_OPTIONS_MS = listOf(800L, 1_200L, 2_000L)
    }
}

/**
 * All public functions, and [scope], must run on one thread (Main in the app).
 *
 * OCR and evaluation work on a snapshot. Their results are merged by cell id into the latest state,
 * and dropped when the input they were computed from has changed.
 */
class WoxiCalcController(
    private val scope: CoroutineScope,
    private val ocrBackend: MathOcrBackend,
    woxiBackend: WoxiBackend,
    private val isOcrModelReady: () -> Boolean,
    private val onPersist: suspend (CalcDocument) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { "cell-${UUID.randomUUID().toString().take(8)}" },
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val sessionEngine = CalcSessionEngine(woxiBackend)

    private var debounceJob: Job? = null
    private var manualOcrJob: Job? = null
    private var persistJob: Job? = null
    private var matrixJob: Job? = null

    // The newest OCR and evaluation per cell. Work that is no longer listed here must not touch the state.
    private val ocrJobs = HashMap<String, Job>()
    private val evalJobs = HashMap<String, Job>()
    private val evalMutex = Mutex()
    private var pendingEvals = 0

    // The matrix names that the recognized cells were last transpiled with.
    private var knownMatrices: Set<String> = emptySet()
    private val matrixMutex = Mutex()

    private var lastSavedDocument: CalcDocument? = null

    /**
     * Set by the writing pad while it is shown. Has to report, through [onCellStrokesChanged] and
     * before it returns, the strokes that the pad has not reported yet. Called before the pad gets
     * another cell or document.
     */
    var commitPadStrokes: (() -> Unit)? = null

    private val _state = MutableStateFlow(WoxiCalcUiState())
    val state: StateFlow<WoxiCalcUiState> = _state.asStateFlow()

    fun loadDocument(doc: CalcDocument) {
        commitPadStrokes?.invoke()
        cancelAsyncWork()
        flushSave()

        val normalizedDoc = ensureNonEmptyActivePage(doc)
        val cells = CalcDependencyGraph.annotateCells(normalizedDoc.activePage.cells).map { cell ->
            // Work that was running when the document was saved is gone.
            if (cell.status == CalcCellStatus.EVALUATING || cell.status == CalcCellStatus.RECOGNIZING) {
                cell.copy(status = CalcCellStatus.IDLE)
            } else {
                cell
            }
        }
        val loadedDoc = replaceActiveCells(normalizedDoc, cells)
        lastSavedDocument = loadedDoc
        knownMatrices = emptySet()

        updateState { prev ->
            prev.copy(
                document = loadedDoc,
                activeCellId = cells.last().id,
                padLoadVersion = prev.padLoadVersion + 1L,
                isWriting = false,
                ocrError = null,
            ).withSuggestions()
        }
        refreshMatricesSoon()
    }

    fun selectCell(cellId: String) {
        if (cellId == _state.value.activeCellId || findCell(cellId) == null) return
        commitPadStrokes?.invoke()
        updateState { prev ->
            prev.copy(
                activeCellId = cellId,
                padLoadVersion = prev.padLoadVersion + 1L,
                ocrError = null,
            ).withSuggestions()
        }
        recognizeLeftCells()
    }

    fun addCell() {
        commitPadStrokes?.invoke()
        val newCell = CalcCell(
            id = idGenerator(),
            order = _state.value.activePage.cells.size,
            updatedAt = nowMs(),
        )
        updateState { prev ->
            prev.copy(
                document = replaceActiveCells(prev.document, prev.activePage.cells + newCell),
                activeCellId = newCell.id,
                padLoadVersion = prev.padLoadVersion + 1L,
                suggestedActions = emptyList(),
                ocrError = null,
            )
        }
        persistSoon()
        recognizeLeftCells()
    }

    fun deleteCell(cellId: String) {
        val cellsBefore = _state.value.activePage.cells
        if (cellsBefore.none { it.id == cellId }) return
        cancelOcr(cellId)
        cancelEval(cellId)

        val remaining = cellsBefore
            .filter { it.id != cellId }
            .sortedBy { it.order }
            .mapIndexed { idx, cell -> cell.copy(order = idx) }
            .ifEmpty { listOf(CalcCell(id = idGenerator(), order = 0, updatedAt = nowMs())) }
        updateState { prev ->
            val wasActive = cellId == prev.activeCellId
            prev.copy(
                document = replaceActiveCells(prev.document, remaining),
                activeCellId = if (wasActive) remaining.last().id else prev.activeCellId,
                padLoadVersion = if (wasActive) prev.padLoadVersion + 1L else prev.padLoadVersion,
                ocrError = null,
            ).withSuggestions()
        }
        persistSoon()
        refreshMatricesSoon()

        launchEval(cellId) {
            val consumers = withContext(computeDispatcher) {
                CalcDependencyGraph.build(cellsBefore).edges[cellId].orEmpty().filter { it != cellId }.toSet()
            }
            if (consumers.isNotEmpty()) evaluate(consumers)
        }
    }

    fun setAutoOcrEnabled(enabled: Boolean) {
        if (!enabled) cancelAutoOcr()
        updateState { it.copy(autoOcrEnabled = enabled) }
    }

    fun cycleAutoOcrDelay() {
        val options = WoxiCalcUiState.AUTO_OCR_INTERVAL_OPTIONS_MS
        val current = _state.value.autoOcrDelayMs
        val nextIdx = (options.indexOf(current) + 1) % options.size
        updateState { it.copy(autoOcrDelayMs = options[nextIdx]) }
    }

    fun onWritingStateChanged(writing: Boolean) {
        updateState { it.copy(isWriting = writing) }
        if (writing) cancelAutoOcr() else scheduleAutoOcr()
    }

    fun onActiveCellStrokesChanged(strokes: List<WbStroke>) =
        onCellStrokesChanged(_state.value.activeCellId, strokes)

    /** Also accepts strokes for a cell that is no longer active, such as a late pen-up. */
    fun onCellStrokesChanged(cellId: String, strokes: List<WbStroke>) {
        if (findCell(cellId) == null) return
        cancelAutoOcr()
        cancelOcr(cellId)

        if (strokes.isEmpty()) {
            cancelEval(cellId)
            updateCell(cellId) { CalcCell(id = it.id, order = it.order, updatedAt = nowMs()) }
            updateState { it.copy(ocrError = null).withSuggestions() }
            refreshMatricesSoon()
            // Cells that used its definition have to update.
            launchEval(cellId) { evaluate(setOf(cellId)) }
        } else {
            updateCell(cellId) { it.copy(strokes = strokes, needsOcr = true, updatedAt = nowMs()) }
            updateState { it.copy(ocrError = null) }
        }
        persistSoon()
        scheduleAutoOcr()
    }

    fun recognizeActiveCellNow() {
        val cell = _state.value.activeCell ?: return
        if (cell.status == CalcCellStatus.RECOGNIZING) return
        cancelAutoOcr()
        manualOcrJob?.cancel()
        manualOcrJob = scope.launch {
            recognizeAndUpdateDependents(cell.id)
            scheduleAutoOcr()
        }
    }

    fun updateWoxiOverride(cellId: String, rawText: String) {
        if (findCell(cellId) == null) return
        cancelOcr(cellId)
        cancelEval(cellId)

        val symInfo = CalcDependencyGraph.extractSymbols(rawText)
        updateCell(cellId) { cell ->
            cell.copy(
                woxiOverride = rawText,
                correctedWoxi = rawText,
                needsOcr = false,
                modifier = CalcModifier.AUTO,
                definedSymbols = symInfo.definedSymbols,
                referencedSymbols = symInfo.referencedSymbols,
                error = null, // it was about the previous text
                status = if (cell.status == CalcCellStatus.ERROR) CalcCellStatus.IDLE else cell.status,
                updatedAt = nowMs(),
            )
        }
        updateState { prev ->
            val next = prev.copy(ocrError = null)
            if (cellId == prev.activeCellId) next.withSuggestions() else next
        }
        persistSoon()
        refreshMatricesSoon()
    }

    fun triggerAction(action: CalcActionSuggestion) {
        val cell = _state.value.activeCell ?: return
        val shownBase = baseWoxi(cell)
        runCell(cell.id) { latest ->
            val base = baseWoxi(latest)
            val expr = if (base == shownBase) {
                action.woxiExpression
            } else {
                LatexToWoxiTranspiler.applyModifier(base, action.modifier)
            }
            latest.withExpression(expr, action.modifier)
        }
    }

    fun applyModifierToCell(cellId: String, modifier: CalcModifier) {
        runCell(cellId) { cell ->
            cell.withExpression(LatexToWoxiTranspiler.applyModifier(baseWoxi(cell), modifier), modifier)
        }
    }

    /** Evaluates the active cell as written. Only a handwritten equation gets wrapped, in Solve. */
    fun runActiveCell() {
        val cellId = _state.value.activeCell?.id ?: return
        runCell(cellId) { cell ->
            if (!cell.woxiOverride.isNullOrBlank() || cell.modifier != CalcModifier.AUTO) {
                cell
            } else {
                val base = baseWoxi(cell)
                val expr = LatexToWoxiTranspiler.applyModifier(base, CalcModifier.AUTO)
                cell.withExpression(expr, if (expr == base.trim()) CalcModifier.AUTO else CalcModifier.SOLVE)
            }
        }
    }

    fun runCellDirect(cellId: String) {
        val cell = findCell(cellId) ?: return
        if (cell.effectiveWoxiInput.isBlank()) return
        runCell(cellId) { it }
    }

    /** Replaces the text of a cell, runs it and returns the cell with its result. */
    suspend fun writeAndRun(cellId: String, text: String): CalcCell? {
        updateWoxiOverride(cellId, text)
        runCellDirect(cellId)
        evalJobs[cellId]?.join()
        return findCell(cellId)
    }

    /** The current document if it still has to be saved. For saving synchronously when [scope] has ended. */
    fun unsavedDocument(): CalcDocument? = _state.value.document.takeIf {
        it !== lastSavedDocument && it.notebookId.isNotBlank() && it.sectionId.isNotBlank()
    }

    // ---------------------------------------------------------------------------------------
    // OCR
    // ---------------------------------------------------------------------------------------

    /** Recognizes every cell with new strokes once the pen has been up for [delayMs]. */
    private fun scheduleAutoOcr(delayMs: Long = _state.value.autoOcrDelayMs) {
        cancelAutoOcr()
        val current = _state.value
        if (!current.autoOcrEnabled || current.isWriting) return
        val cellIds = current.activePage.cells.filter { it.needsOcr }.map { it.id }
            .sortedByDescending { it == current.activeCellId }
        if (cellIds.isEmpty()) return
        debounceJob = scope.launch {
            delay(delayMs)
            for (cellId in cellIds) {
                val cell = findCell(cellId) ?: continue
                if (cell.needsOcr && cell.status != CalcCellStatus.RECOGNIZING) {
                    recognizeAndUpdateDependents(cellId)
                }
            }
        }
    }

    private fun recognizeLeftCells() {
        // OCR that is already running continues, and picks up the other cells afterwards.
        if (ocrJobs.isEmpty() && isOcrModelReady()) scheduleAutoOcr(delayMs = 0L)
    }

    /** Without a readable definition, the cells that need it are blocked at once, not at the next run. */
    private suspend fun recognizeAndUpdateDependents(cellId: String) {
        if (recognize(cellId) && findCell(cellId)?.hasLatexError == true) {
            launchEval(cellId) { evaluate(setOf(cellId)) }
        }
    }

    private suspend fun recognize(cellId: String): Boolean {
        val strokes = findCell(cellId)?.strokes.orEmpty()
        if (strokes.isEmpty()) return false
        if (!isOcrModelReady()) {
            updateState { it.copy(ocrError = "Download the handwriting model to recognize handwriting") }
            return false
        }
        return try {
            coroutineScope {
                val job = coroutineContext.job
                ocrJobs.put(cellId, job)?.cancel()
                updateCell(cellId) { it.copy(status = CalcCellStatus.RECOGNIZING, error = null) }
                updateState { it.copy(ocrError = null) }
                try {
                    val ocrResult = ocrBackend.recognize(strokes)
                    val cells = _state.value.activePage.cells
                    val analysis = withContext(computeDispatcher) {
                        analyze(ocrResult.latex, cellId, cells, LatexToWoxiTranspiler.knownMatricesIn(cells, cellId))
                    }
                    ensureActive()
                    updateCell(cellId) { cell ->
                        cell.copy(
                            latex = ocrResult.latex,
                            woxiInput = analysis.baseWoxi,
                            woxiOverride = null,
                            correctedWoxi = null,
                            needsOcr = false,
                            modifier = CalcModifier.AUTO,
                            definedSymbols = analysis.definedSymbols,
                            referencedSymbols = analysis.referencedSymbols,
                            output = if (analysis.parseError == null) cell.output else "",
                            status = if (analysis.parseError == null) CalcCellStatus.IDLE else CalcCellStatus.ERROR,
                            error = analysis.parseError,
                            ocrMs = ocrResult.elapsedMs,
                            updatedAt = nowMs(),
                        )
                    }
                    updateState { if (it.activeCellId == cellId) it.withSuggestions() else it }
                    persistSoon()
                    refreshMatricesSoon()
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val msg = e.message ?: e::class.java.simpleName
                    updateCell(cellId) { it.copy(status = CalcCellStatus.ERROR, error = "OCR: $msg") }
                    updateState { it.copy(ocrError = msg) }
                    false
                } finally {
                    if (ocrJobs.remove(cellId, job)) clearStatus(cellId, CalcCellStatus.RECOGNIZING)
                }
            }
        } catch (e: CancellationException) {
            // Newer input replaced this OCR. Rethrow only if the caller itself was cancelled.
            currentCoroutineContext().ensureActive()
            false
        }
    }

    private fun cancelAutoOcr() {
        debounceJob?.cancel()
        debounceJob = null
    }

    private fun cancelOcr(cellId: String) {
        val job = ocrJobs.remove(cellId) ?: return
        job.cancel()
        clearStatus(cellId, CalcCellStatus.RECOGNIZING)
    }

    // ---------------------------------------------------------------------------------------
    // Evaluation
    // ---------------------------------------------------------------------------------------

    /** Recognizes the cell first if needed, applies [prepare] to the latest cell and evaluates it. */
    private fun runCell(cellId: String, prepare: (CalcCell) -> CalcCell) {
        val cell = findCell(cellId) ?: return
        // Recognizing LaTeX that could not be parsed again would only give the same error.
        val hasNoFormula = cell.effectiveWoxiInput.isBlank() && (cell.latex.isBlank() || cell.woxiOverride != null)
        val needsOcr = cell.strokes.isNotEmpty() &&
            (cell.needsOcr || cell.status == CalcCellStatus.RECOGNIZING || hasNoFormula) &&
            isOcrModelReady()
        cancelAutoOcr()
        launchEval(cellId) {
            if (needsOcr) {
                val recognized = recognize(cellId)
                scheduleAutoOcr()
                if (!recognized) return@launchEval
            }
            val prepared = findCell(cellId)?.let(prepare) ?: return@launchEval
            if (prepared.effectiveWoxiInput.isBlank()) {
                if (prepared.hasLatexError) evaluate(setOf(cellId))
                return@launchEval
            }
            cancelOcr(cellId)
            if (EMPTY_BOX in prepared.effectiveWoxiInput) {
                updateCell(cellId) {
                    it.copy(status = CalcCellStatus.ERROR, error = "Fill in the empty boxes ($EMPTY_BOX) first")
                }
                return@launchEval
            }
            updateCell(cellId) {
                prepared.copy(status = CalcCellStatus.EVALUATING, error = null, updatedAt = nowMs())
            }
            evaluate(setOf(cellId))
        }
        // Cells other than this one may still wait for recognition.
        if (!needsOcr) scheduleAutoOcr()
    }

    private fun launchEval(cellId: String, block: suspend () -> Unit) {
        cancelEval(cellId)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                if (evalJobs.remove(cellId, currentCoroutineContext().job)) {
                    clearStatus(cellId, CalcCellStatus.EVALUATING)
                }
            }
        }
        evalJobs[cellId] = job
        job.start()
    }

    /** Evaluations run one after another, so each one sees the results of those before it. */
    private suspend fun evaluate(cellIds: Set<String>) {
        pendingEvals++
        try {
            updateState { it }
            evalMutex.withLock {
                refreshMatrices()
                val snapshot = _state.value.activePage
                val evaluated = withContext(computeDispatcher) {
                    sessionEngine.evaluateFromCells(snapshot, cellIds)
                }
                mergeResults(snapshot, evaluated)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: e::class.java.simpleName
            for (cellId in cellIds) {
                updateCell(cellId) { it.copy(status = CalcCellStatus.ERROR, error = msg, updatedAt = nowMs()) }
            }
        } finally {
            pendingEvals--
            updateState { it.withSuggestions() }
        }
        persistSoon()
    }

    private fun mergeResults(snapshot: CalcPage, evaluated: CalcPage) {
        val before = snapshot.cells.associateBy { it.id }
        for (result in evaluated.cells) {
            val old = before.getValue(result.id)
            val isUnchanged = result.output == old.output && result.error == old.error &&
                result.status == old.status && result.evalMs == old.evalMs
            if (isUnchanged) continue
            updateCell(result.id) { latest ->
                if (latest.effectiveWoxiInput != old.effectiveWoxiInput) return@updateCell latest
                latest.copy(
                    output = result.output,
                    error = result.error,
                    status = if (latest.status == CalcCellStatus.RECOGNIZING) latest.status else result.status,
                    evalMs = result.evalMs,
                    updatedAt = nowMs(),
                )
            }
        }
    }

    private fun cancelEval(cellId: String) {
        val job = evalJobs.remove(cellId) ?: return
        job.cancel()
        clearStatus(cellId, CalcCellStatus.EVALUATING)
    }

    private fun CalcCell.withExpression(expr: String, modifier: CalcModifier): CalcCell {
        if (expr.isBlank()) return this
        val symInfo = CalcDependencyGraph.extractSymbols(expr)
        return copy(
            woxiInput = expr,
            woxiOverride = null,
            modifier = modifier,
            definedSymbols = symInfo.definedSymbols,
            referencedSymbols = symInfo.referencedSymbols,
        )
    }

    // ---------------------------------------------------------------------------------------
    // Matrices: a product like A B depends on whether other cells define A and B as matrices
    // ---------------------------------------------------------------------------------------

    private fun refreshMatricesSoon() {
        matrixJob?.cancel()
        matrixJob = scope.launch { refreshMatrices() }
    }

    /** Transpiles recognized cells again if the set of known matrices changed. */
    private suspend fun refreshMatrices() = matrixMutex.withLock {
        val cells = _state.value.activePage.cells
        val before = knownMatrices
        val (after, changed) = withContext(computeDispatcher) {
            val after = LatexToWoxiTranspiler.knownMatricesIn(cells)
            after to if (after == before) emptyList() else cells.mapNotNull { retranspile(it, cells, before, after) }
        }
        knownMatrices = after
        if (changed.isEmpty()) return@withLock

        val snapshot = cells.associateBy { it.id }
        for (new in changed) {
            val old = snapshot.getValue(new.id)
            updateCell(new.id) { latest ->
                val isSameInput = latest.latex == old.latex && latest.woxiInput == old.woxiInput &&
                    latest.woxiOverride == old.woxiOverride && latest.modifier == old.modifier
                if (!isSameInput) return@updateCell latest
                val isBusy = latest.status == CalcCellStatus.EVALUATING || latest.status == CalcCellStatus.RECOGNIZING
                latest.copy(
                    woxiInput = new.woxiInput,
                    definedSymbols = new.definedSymbols,
                    referencedSymbols = new.referencedSymbols,
                    output = "",
                    error = new.error,
                    status = if (isBusy && new.error == null) latest.status else new.status,
                    updatedAt = nowMs(),
                )
            }
        }
        updateState { it.withSuggestions() }
        persistSoon()
    }

    /** The cell with its new input, or null if the matrices make no difference or the user typed the text. */
    private fun retranspile(
        cell: CalcCell,
        cells: List<CalcCell>,
        before: Set<String>,
        after: Set<String>,
    ): CalcCell? {
        if (cell.latex.isBlank() || cell.woxiOverride != null || cell.correctedWoxi != null) return null
        val own = cell.definedSymbols.toSet()
        val old = analyze(cell.latex, cell.id, cells, before - own)
        val new = analyze(cell.latex, cell.id, cells, after - own)
        if (old.baseWoxi == new.baseWoxi && old.parseError == new.parseError) return null
        val input = when (cell.woxiInput) {
            old.baseWoxi -> new.baseWoxi
            LatexToWoxiTranspiler.applyModifier(old.baseWoxi, cell.modifier) ->
                LatexToWoxiTranspiler.applyModifier(new.baseWoxi, cell.modifier)
            else -> return null
        }
        val symInfo = CalcDependencyGraph.extractSymbols(input)
        return cell.copy(
            woxiInput = input,
            definedSymbols = symInfo.definedSymbols,
            referencedSymbols = symInfo.referencedSymbols,
            error = new.parseError,
            status = if (new.parseError == null) CalcCellStatus.IDLE else CalcCellStatus.ERROR,
        )
    }

    // ---------------------------------------------------------------------------------------
    // State
    // ---------------------------------------------------------------------------------------

    private fun updateState(transform: (WoxiCalcUiState) -> WoxiCalcUiState) {
        _state.update { prev ->
            val next = transform(prev)
            next.copy(
                isRecognizing = next.activePage.cells.any { it.status == CalcCellStatus.RECOGNIZING },
                isEvaluating = pendingEvals > 0,
            )
        }
    }

    private fun findCell(cellId: String): CalcCell? =
        _state.value.activePage.cells.firstOrNull { it.id == cellId }

    private fun updateCell(cellId: String, transform: (CalcCell) -> CalcCell) {
        updateState { prev ->
            val cells = prev.activePage.cells.map { if (it.id == cellId) transform(it) else it }
            prev.copy(document = replaceActiveCells(prev.document, cells))
        }
    }

    private val CalcCell.hasLatexError: Boolean
        get() = status == CalcCellStatus.ERROR && latex.isNotBlank() && woxiOverride == null && woxiInput.isBlank()

    private fun clearStatus(cellId: String, status: CalcCellStatus) {
        if (findCell(cellId)?.status == status) {
            updateCell(cellId) { it.copy(status = CalcCellStatus.IDLE) }
        }
    }

    private fun WoxiCalcUiState.withSuggestions(): WoxiCalcUiState {
        val cell = activeCell
        val base = if (cell == null) "" else baseWoxi(cell, activePage.cells)
        return copy(
            suggestedActions = if (cell == null || base.isBlank()) {
                emptyList()
            } else {
                val knownFns = CalcDependencyGraph.knownFunctionsIn(activePage.cells, excludeCellId = cell.id)
                LatexToWoxiTranspiler.suggestActions(cell.latex, base, knownFns)
            },
        )
    }

    /** The expression that modifiers apply to: what the user typed, or else the recognized formula. */
    private fun baseWoxi(cell: CalcCell, cells: List<CalcCell> = _state.value.activePage.cells): String {
        val typed = cell.correctedWoxi ?: cell.woxiOverride
        if (typed != null) return typed
        if (cell.latex.isBlank()) return cell.woxiInput
        return analyze(cell.latex, cell.id, cells, knownMatrices - cell.definedSymbols.toSet()).baseWoxi
    }

    private fun analyze(
        latex: String,
        cellId: String,
        cells: List<CalcCell>,
        matrices: Set<String>,
    ): TranspileResult {
        val knownFns = CalcDependencyGraph.knownFunctionsIn(cells, excludeCellId = cellId)
        return LatexToWoxiTranspiler.analyze(latex, CalcModifier.AUTO, knownFns, matrices)
    }

    private fun ensureNonEmptyActivePage(doc: CalcDocument): CalcDocument {
        val pages = if (doc.pages.isEmpty()) listOf(CalcPage()) else doc.pages
        val activeIdx = doc.activePageIndex.coerceIn(0, pages.lastIndex)
        val activePage = pages[activeIdx]
        val fixedPage = if (activePage.cells.isEmpty()) {
            activePage.copy(cells = listOf(CalcCell(id = idGenerator(), order = 0, updatedAt = nowMs())))
        } else {
            activePage
        }
        val fixedPages = pages.toMutableList().apply { this[activeIdx] = fixedPage }
        return doc.copy(activePageIndex = activeIdx, pages = fixedPages)
    }

    private fun replaceActiveCells(doc: CalcDocument, cells: List<CalcCell>): CalcDocument {
        val updatedPages = doc.pages.toMutableList()
        updatedPages[doc.activePageIndex] = doc.activePage.copy(cells = cells)
        return doc.copy(pages = updatedPages, updatedAt = nowMs())
    }

    // ---------------------------------------------------------------------------------------
    // Saving
    // ---------------------------------------------------------------------------------------

    /** Saves the latest document at most once per [SAVE_INTERVAL_MS], because a save writes all strokes. */
    private fun persistSoon() {
        if (persistJob != null) return
        persistJob = scope.launch {
            delay(SAVE_INTERVAL_MS)
            persistJob = null
            saveNow()
        }
    }

    private fun flushSave() {
        if (persistJob == null) return
        persistJob?.cancel()
        persistJob = null
        val doc = unsavedDocument() ?: return
        scope.launch { onPersist(doc) }
    }

    private suspend fun saveNow() {
        val doc = unsavedDocument() ?: return
        val previous = lastSavedDocument
        onPersist(doc)
        // Another document may have been loaded meanwhile.
        if (lastSavedDocument === previous) lastSavedDocument = doc
    }

    private fun cancelAsyncWork() {
        cancelAutoOcr()
        manualOcrJob?.cancel()
        manualOcrJob = null
        matrixJob?.cancel()
        matrixJob = null
        ocrJobs.keys.toList().forEach(::cancelOcr)
        evalJobs.keys.toList().forEach(::cancelEval)
    }

    private companion object {
        const val SAVE_INTERVAL_MS = 500L
    }
}
