package com.whiteboard2.app.ui.calc

import com.whiteboard2.calc.CalcActionSuggestion
import com.whiteboard2.calc.CalcCell
import com.whiteboard2.calc.CalcCellStatus
import com.whiteboard2.calc.CalcDependencyGraph
import com.whiteboard2.calc.CalcDocument
import com.whiteboard2.calc.CalcModifier
import com.whiteboard2.calc.CalcPage
import com.whiteboard2.calc.CalcSessionEngine
import com.whiteboard2.calc.LatexToWoxiTranspiler
import com.whiteboard2.calc.MathOcrBackend
import com.whiteboard2.calc.WoxiBackend
import com.whiteboard2.model.WbStroke
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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

class WoxiCalcController(
    private val scope: CoroutineScope,
    private val ocrBackend: MathOcrBackend,
    woxiBackend: WoxiBackend,
    private val strokeRenderer: (List<WbStroke>) -> ByteArray,
    private val isOcrModelReady: () -> Boolean,
    private val onPersist: suspend (CalcDocument) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { "cell-${UUID.randomUUID().toString().take(8)}" },
) {
    private val sessionEngine = CalcSessionEngine(woxiBackend)
    private val baseWoxiByCellId = HashMap<String, String>()

    private var debounceJob: Job? = null
    private var ocrJob: Job? = null
    private var evalJob: Job? = null
    private var dirtyOcrCellId: String? = null

    private val _state = MutableStateFlow(WoxiCalcUiState())
    val state: StateFlow<WoxiCalcUiState> = _state.asStateFlow()

    fun loadDocument(doc: CalcDocument) {
        cancelAsyncWork()
        baseWoxiByCellId.clear()

        val normalizedDoc = ensureNonEmptyActivePage(doc)
        val page = normalizedDoc.activePage
        val annotated = CalcDependencyGraph.annotateCells(page.cells)
        val annotatedDoc = replaceActivePage(normalizedDoc, page.copy(cells = annotated))
        val selectedId = annotated.last().id

        for (cell in annotated) {
            val base = deriveBaseWoxi(cell, CalcDependencyGraph.knownFunctionsIn(annotated, excludeCellId = cell.id))
            if (base.isNotEmpty()) {
                baseWoxiByCellId[cell.id] = base
            }
        }

        val activeCell = annotated.first { it.id == selectedId }
        val suggestions = computeSuggestions(annotated, activeCell)

        _state.update { prev ->
            prev.copy(
                document = annotatedDoc,
                activeCellId = selectedId,
                padLoadVersion = prev.padLoadVersion + 1L,
                suggestedActions = suggestions,
                isWriting = false,
                isRecognizing = false,
                isEvaluating = false,
                ocrError = null,
            )
        }
    }

    fun selectCell(cellId: String) {
        val current = _state.value
        if (cellId == current.activeCellId) return
        val target = current.activePage.cells.firstOrNull { it.id == cellId } ?: return
        debounceJob?.cancel()
        debounceJob = null
        dirtyOcrCellId = null

        val suggestions = computeSuggestions(current.activePage.cells, target)
        _state.update { prev ->
            prev.copy(
                activeCellId = cellId,
                padLoadVersion = prev.padLoadVersion + 1L,
                suggestedActions = suggestions,
                ocrError = null,
            )
        }
    }

    fun addCell() {
        debounceJob?.cancel()
        debounceJob = null
        dirtyOcrCellId = null

        val current = _state.value
        val page = current.activePage
        val newCell = CalcCell(
            id = idGenerator(),
            order = page.cells.size,
            updatedAt = nowMs(),
        )
        val updatedDoc = replaceActivePage(
            current.document,
            page.copy(cells = page.cells + newCell),
        )
        _state.update { prev ->
            prev.copy(
                document = updatedDoc,
                activeCellId = newCell.id,
                padLoadVersion = prev.padLoadVersion + 1L,
                suggestedActions = emptyList(),
                ocrError = null,
            )
        }
        persistAsync(updatedDoc)
    }

    fun deleteCell(cellId: String) {
        val current = _state.value
        if (cellId == current.activeCellId) {
            debounceJob?.cancel()
            debounceJob = null
            dirtyOcrCellId = null
        }
        baseWoxiByCellId.remove(cellId)
        evalJob?.cancel()

        evalJob = scope.launch {
            _state.update { it.copy(isEvaluating = true) }
            try {
                val recomputedPage = sessionEngine.removeCellAndRecompute(current.activePage, cellId)
                val finalPage = if (recomputedPage.cells.isEmpty()) {
                    recomputedPage.copy(cells = listOf(CalcCell(id = idGenerator(), order = 0, updatedAt = nowMs())))
                } else {
                    recomputedPage
                }
                val updatedDoc = replaceActivePage(_state.value.document, finalPage)
                val nextActiveId = if (finalPage.cells.any { it.id == _state.value.activeCellId }) {
                    _state.value.activeCellId
                } else {
                    finalPage.cells.last().id
                }
                val nextActiveCell = finalPage.cells.first { it.id == nextActiveId }
                val needsPadReload = nextActiveId != _state.value.activeCellId || cellId == _state.value.activeCellId

                _state.update { prev ->
                    prev.copy(
                        document = updatedDoc,
                        activeCellId = nextActiveId,
                        padLoadVersion = if (needsPadReload) prev.padLoadVersion + 1L else prev.padLoadVersion,
                        suggestedActions = computeSuggestions(finalPage.cells, nextActiveCell),
                        isEvaluating = false,
                        ocrError = null,
                    )
                }
                persistAsync(updatedDoc)
            } catch (e: CancellationException) {
                throw e
            } finally {
                _state.update { it.copy(isEvaluating = false) }
            }
        }
    }

    fun setAutoOcrEnabled(enabled: Boolean) {
        if (!enabled) {
            debounceJob?.cancel()
            debounceJob = null
        }
        _state.update { it.copy(autoOcrEnabled = enabled) }
    }

    fun cycleAutoOcrDelay() {
        val options = WoxiCalcUiState.AUTO_OCR_INTERVAL_OPTIONS_MS
        val current = _state.value.autoOcrDelayMs
        val nextIdx = (options.indexOf(current) + 1) % options.size
        _state.update { it.copy(autoOcrDelayMs = options[nextIdx]) }
    }

    fun onWritingStateChanged(writing: Boolean) {
        if (writing) {
            debounceJob?.cancel()
            debounceJob = null
            _state.update { it.copy(isWriting = true) }
        } else {
            _state.update { it.copy(isWriting = false) }
            val dirtyId = dirtyOcrCellId
            val current = _state.value
            if (dirtyId != null && dirtyId == current.activeCellId && current.autoOcrEnabled) {
                scheduleAutoOcr(dirtyId)
            }
        }
    }

    fun onActiveCellStrokesChanged(strokes: List<WbStroke>) {
        val current = _state.value
        val activeId = current.activeCellId
        val activeCell = current.activeCell ?: return

        debounceJob?.cancel()
        debounceJob = null

        if (strokes.isEmpty()) {
            ocrJob?.cancel()
            ocrJob = null
            dirtyOcrCellId = null
            baseWoxiByCellId.remove(activeId)

            val clearedCell = activeCell.copy(
                strokes = emptyList(),
                latex = "",
                woxiInput = "",
                woxiOverride = null,
                modifier = CalcModifier.AUTO,
                definedSymbols = emptyList(),
                referencedSymbols = emptyList(),
                output = "",
                error = null,
                status = CalcCellStatus.IDLE,
                ocrMs = 0L,
                evalMs = 0L,
                updatedAt = nowMs(),
            )
            val updatedDoc = updateCellInDoc(current.document, clearedCell)
            _state.update { prev ->
                prev.copy(
                    document = updatedDoc,
                    suggestedActions = emptyList(),
                    isRecognizing = false,
                    ocrError = null,
                )
            }
            persistAsync(updatedDoc)
            return
        }

        val updatedCell = activeCell.copy(
            strokes = strokes,
            updatedAt = nowMs(),
        )
        val updatedDoc = updateCellInDoc(current.document, updatedCell)
        dirtyOcrCellId = activeId

        _state.update { prev ->
            prev.copy(
                document = updatedDoc,
                ocrError = null,
            )
        }
        persistAsync(updatedDoc)

        if (_state.value.autoOcrEnabled && !_state.value.isWriting) {
            scheduleAutoOcr(activeId)
        }
    }

    fun recognizeActiveCellNow() {
        debounceJob?.cancel()
        debounceJob = null
        val cellId = _state.value.activeCellId
        if (cellId.isNotEmpty()) {
            launchOcr(cellId)
        }
    }

    fun updateWoxiOverride(cellId: String, rawText: String) {
        val current = _state.value
        val cell = current.activePage.cells.firstOrNull { it.id == cellId } ?: return
        baseWoxiByCellId[cellId] = rawText

        val symInfo = CalcDependencyGraph.extractSymbols(rawText)
        val updatedCell = cell.copy(
            woxiOverride = rawText,
            definedSymbols = symInfo.definedSymbols,
            referencedSymbols = symInfo.referencedSymbols,
            updatedAt = nowMs(),
        )
        val updatedDoc = updateCellInDoc(current.document, updatedCell)
        val suggestions = if (cellId == current.activeCellId) {
            val knownFns = CalcDependencyGraph.knownFunctionsIn(updatedDoc.activePage.cells, excludeCellId = cellId)
            LatexToWoxiTranspiler.suggestActions("", rawText, knownFns)
        } else {
            current.suggestedActions
        }

        _state.update { prev ->
            prev.copy(
                document = updatedDoc,
                suggestedActions = suggestions,
                ocrError = null,
            )
        }
        persistAsync(updatedDoc)
    }

    fun triggerAction(action: CalcActionSuggestion) {
        val current = _state.value
        val cellId = current.activeCellId
        val cell = current.activeCell ?: return
        evaluateCellWithExpression(
            cellId = cellId,
            modifier = action.modifier,
            woxiExpression = action.woxiExpression,
            clearOverride = true,
            preserveBase = baseWoxiByCellId[cellId] ?: deriveBaseWoxi(
                cell,
                CalcDependencyGraph.knownFunctionsIn(current.activePage.cells, excludeCellId = cellId),
            ),
        )
    }

    fun applyModifierToCell(cellId: String, modifier: CalcModifier) {
        val current = _state.value
        val cell = current.activePage.cells.firstOrNull { it.id == cellId } ?: return
        val knownFns = CalcDependencyGraph.knownFunctionsIn(current.activePage.cells, excludeCellId = cellId)
        val baseWoxi = baseWoxiByCellId[cellId] ?: deriveBaseWoxi(cell, knownFns)
        if (baseWoxi.isBlank()) return

        val expr = if (cell.woxiOverride == null && cell.latex.isNotBlank()) {
            LatexToWoxiTranspiler.transpile(cell.latex, modifier, knownFns)
        } else {
            LatexToWoxiTranspiler.applyModifier(baseWoxi, modifier)
        }
        evaluateCellWithExpression(
            cellId = cellId,
            modifier = modifier,
            woxiExpression = expr,
            clearOverride = true,
            preserveBase = baseWoxi,
        )
    }

    fun runActiveCell() {
        debounceJob?.cancel()
        debounceJob = null
        val current = _state.value
        val cell = current.activeCell ?: return

        val needsOcr = cell.strokes.isNotEmpty() &&
            (dirtyOcrCellId == cell.id || cell.effectiveWoxiInput.isBlank()) &&
            isOcrModelReady()

        if (needsOcr) {
            ocrJob?.cancel()
            evalJob?.cancel()
            evalJob = scope.launch {
                val ok = performOcrSuspend(cell.id)
                if (!ok) return@launch
                val refreshed = _state.value
                val target = refreshed.activePage.cells.firstOrNull { it.id == cell.id } ?: return@launch
                val primary = refreshed.suggestedActions.firstOrNull()
                if (primary != null) {
                    runEvaluationSuspend(
                        cellId = target.id,
                        modifier = primary.modifier,
                        woxiExpression = primary.woxiExpression,
                        clearOverride = true,
                    )
                } else if (target.effectiveWoxiInput.isNotBlank()) {
                    runEvaluationSuspend(
                        cellId = target.id,
                        modifier = target.modifier,
                        woxiExpression = target.effectiveWoxiInput,
                        clearOverride = false,
                    )
                }
            }
            return
        }

        if (cell.woxiOverride != null && cell.woxiOverride!!.isNotBlank()) {
            evaluateCellWithExpression(
                cellId = cell.id,
                modifier = cell.modifier,
                woxiExpression = cell.woxiOverride!!,
                clearOverride = false,
                preserveBase = baseWoxiByCellId[cell.id] ?: cell.woxiOverride!!,
            )
            return
        }

        val primary = current.suggestedActions.firstOrNull()
        if (primary != null && cell.modifier == CalcModifier.AUTO) {
            triggerAction(primary)
        } else if (cell.effectiveWoxiInput.isNotBlank()) {
            evaluateCellWithExpression(
                cellId = cell.id,
                modifier = cell.modifier,
                woxiExpression = cell.effectiveWoxiInput,
                clearOverride = false,
                preserveBase = baseWoxiByCellId[cell.id] ?: cell.effectiveWoxiInput,
            )
        }
    }

    fun runCellDirect(cellId: String) {
        val current = _state.value
        val cell = current.activePage.cells.firstOrNull { it.id == cellId } ?: return
        val expr = cell.effectiveWoxiInput.trim()
        if (expr.isEmpty()) return
        evaluateCellWithExpression(
            cellId = cellId,
            modifier = cell.modifier,
            woxiExpression = expr,
            clearOverride = false,
            preserveBase = baseWoxiByCellId[cellId] ?: expr,
        )
    }

    private fun scheduleAutoOcr(cellId: String) {
        debounceJob?.cancel()
        val delayMs = _state.value.autoOcrDelayMs
        debounceJob = scope.launch {
            delay(delayMs)
            if (_state.value.isWriting) return@launch
            if (_state.value.activeCellId != cellId) return@launch
            performOcrSuspend(cellId)
        }
    }

    private fun launchOcr(cellId: String) {
        ocrJob?.cancel()
        ocrJob = scope.launch {
            performOcrSuspend(cellId)
        }
    }

    private suspend fun performOcrSuspend(cellId: String): Boolean {
        val snapshot = _state.value
        val cell = snapshot.activePage.cells.firstOrNull { it.id == cellId } ?: return false
        if (cell.strokes.isEmpty()) return false

        if (!isOcrModelReady()) {
            _state.update {
                it.copy(
                    isRecognizing = false,
                    ocrError = "Download Pix2Text model to recognize handwriting",
                )
            }
            return false
        }

        val strokesSnapshot = cell.strokes
        val recognizingCell = cell.copy(status = CalcCellStatus.RECOGNIZING, error = null)
        _state.update { prev ->
            prev.copy(
                document = updateCellInDoc(prev.document, recognizingCell),
                isRecognizing = true,
                ocrError = null,
            )
        }

        return try {
            val pngBytes = strokeRenderer(strokesSnapshot)
            val ocrResult = ocrBackend.recognize(pngBytes)

            val latest = _state.value
            val latestCell = latest.activePage.cells.firstOrNull { it.id == cellId } ?: return false
            val knownFns = CalcDependencyGraph.knownFunctionsIn(latest.activePage.cells, excludeCellId = cellId)
            val analysis = LatexToWoxiTranspiler.analyze(ocrResult.latex, CalcModifier.AUTO, knownFns)
            baseWoxiByCellId[cellId] = analysis.baseWoxi

            val recognizedCell = latestCell.copy(
                latex = ocrResult.latex,
                woxiInput = analysis.baseWoxi,
                woxiOverride = null,
                modifier = CalcModifier.AUTO,
                definedSymbols = analysis.definedSymbols,
                referencedSymbols = analysis.referencedSymbols,
                status = CalcCellStatus.IDLE,
                error = null,
                ocrMs = ocrResult.elapsedMs,
                updatedAt = nowMs(),
            )
            val updatedDoc = updateCellInDoc(latest.document, recognizedCell)
            if (dirtyOcrCellId == cellId) {
                dirtyOcrCellId = null
            }

            _state.update { prev ->
                prev.copy(
                    document = updatedDoc,
                    suggestedActions = if (prev.activeCellId == cellId) analysis.suggestedActions else prev.suggestedActions,
                    isRecognizing = false,
                    ocrError = null,
                )
            }
            persistAsync(updatedDoc)
            true
        } catch (e: CancellationException) {
            _state.update { prev ->
                val cur = prev.activePage.cells.firstOrNull { it.id == cellId }
                val reverted = if (cur != null && cur.status == CalcCellStatus.RECOGNIZING) {
                    updateCellInDoc(prev.document, cur.copy(status = CalcCellStatus.IDLE))
                } else {
                    prev.document
                }
                prev.copy(document = reverted, isRecognizing = false)
            }
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: e::class.java.simpleName
            _state.update { prev ->
                val cur = prev.activePage.cells.firstOrNull { it.id == cellId }
                val errored = if (cur != null) {
                    updateCellInDoc(prev.document, cur.copy(status = CalcCellStatus.ERROR, error = "OCR: $msg"))
                } else {
                    prev.document
                }
                prev.copy(
                    document = errored,
                    isRecognizing = false,
                    ocrError = msg,
                )
            }
            false
        }
    }

    private fun evaluateCellWithExpression(
        cellId: String,
        modifier: CalcModifier,
        woxiExpression: String,
        clearOverride: Boolean,
        preserveBase: String,
    ) {
        if (preserveBase.isNotBlank()) {
            baseWoxiByCellId[cellId] = preserveBase
        }
        evalJob?.cancel()
        evalJob = scope.launch {
            runEvaluationSuspend(cellId, modifier, woxiExpression, clearOverride)
        }
    }

    private suspend fun runEvaluationSuspend(
        cellId: String,
        modifier: CalcModifier,
        woxiExpression: String,
        clearOverride: Boolean,
    ) {
        val current = _state.value
        val cell = current.activePage.cells.firstOrNull { it.id == cellId } ?: return
        val preparingCell = cell.copy(
            modifier = modifier,
            woxiInput = if (clearOverride) woxiExpression else cell.woxiInput,
            woxiOverride = if (clearOverride) null else woxiExpression,
            status = CalcCellStatus.EVALUATING,
            error = null,
            updatedAt = nowMs(),
        )
        val preparingDoc = updateCellInDoc(current.document, preparingCell)
        _state.update { prev ->
            prev.copy(
                document = preparingDoc,
                isEvaluating = true,
            )
        }

        try {
            val evaluatedPage = sessionEngine.evaluateFromCell(preparingDoc.activePage, cellId)
            val stampedPage = evaluatedPage.copy(
                cells = evaluatedPage.cells.map { c ->
                    if (c.id == cellId) c.copy(updatedAt = nowMs()) else c
                },
            )
            val updatedDoc = replaceActivePage(_state.value.document, stampedPage)
            val activeCell = stampedPage.cells.firstOrNull { it.id == _state.value.activeCellId }
            val nextSuggestions = if (activeCell != null) {
                computeSuggestions(stampedPage.cells, activeCell)
            } else {
                emptyList()
            }
            _state.update { prev ->
                prev.copy(
                    document = updatedDoc,
                    suggestedActions = nextSuggestions,
                    isEvaluating = false,
                )
            }
            persistAsync(updatedDoc)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: e::class.java.simpleName
            _state.update { prev ->
                val cur = prev.activePage.cells.firstOrNull { it.id == cellId }
                val erroredDoc = if (cur != null) {
                    updateCellInDoc(
                        prev.document,
                        cur.copy(status = CalcCellStatus.ERROR, error = msg, updatedAt = nowMs()),
                    )
                } else {
                    prev.document
                }
                prev.copy(
                    document = erroredDoc,
                    isEvaluating = false,
                )
            }
        }
    }

    private fun computeSuggestions(
        cells: List<CalcCell>,
        target: CalcCell,
    ): List<CalcActionSuggestion> {
        val knownFns = CalcDependencyGraph.knownFunctionsIn(cells, excludeCellId = target.id)
        val base = baseWoxiByCellId[target.id] ?: deriveBaseWoxi(target, knownFns)
        if (base.isBlank() && target.latex.isBlank()) return emptyList()
        return LatexToWoxiTranspiler.suggestActions(target.latex, base, knownFns)
    }

    private fun deriveBaseWoxi(cell: CalcCell, knownFunctions: Set<String>): String {
        val override = cell.woxiOverride
        if (override != null) return override
        if (cell.latex.isNotBlank()) {
            return LatexToWoxiTranspiler.analyze(cell.latex, CalcModifier.AUTO, knownFunctions).baseWoxi
        }
        return cell.woxiInput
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

    private fun updateCellInDoc(doc: CalcDocument, updatedCell: CalcCell): CalcDocument {
        val page = doc.activePage
        val updatedCells = page.cells.map { if (it.id == updatedCell.id) updatedCell else it }
        return replaceActivePage(doc, page.copy(cells = updatedCells))
    }

    private fun replaceActivePage(doc: CalcDocument, updatedPage: CalcPage): CalcDocument {
        val updatedPages = doc.pages.toMutableList()
        updatedPages[doc.activePageIndex] = updatedPage
        return doc.copy(pages = updatedPages, updatedAt = nowMs())
    }

    private fun persistAsync(doc: CalcDocument) {
        if (doc.notebookId.isBlank() || doc.sectionId.isBlank()) return
        scope.launch {
            onPersist(doc)
        }
    }

    private fun cancelAsyncWork() {
        debounceJob?.cancel()
        debounceJob = null
        ocrJob?.cancel()
        ocrJob = null
        evalJob?.cancel()
        evalJob = null
        dirtyOcrCellId = null
    }
}
