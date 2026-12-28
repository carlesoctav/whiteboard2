package com.whiteboard2.app.ui.calc

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.whiteboard2.app.agent.AgentUiState
import com.whiteboard2.app.calc.OcrModelState
import com.whiteboard2.app.calc.WoxiLanguageServer
import com.whiteboard2.app.ink.INK_PALETTE
import com.whiteboard2.app.ink.INK_SIZES
import com.whiteboard2.app.ink.InkCanvasView
import com.whiteboard2.app.ink.InkDocument
import com.whiteboard2.app.ink.InkPage
import com.whiteboard2.app.ink.InkTool
import com.whiteboard2.app.ink.PaperTemplate
import com.whiteboard2.app.ink.PenButtonAction
import com.whiteboard2.app.ink.PenButtonBindings
import com.whiteboard2.app.toInk
import com.whiteboard2.app.toWb
import com.whiteboard2.calc.CalcActionSuggestion
import com.whiteboard2.calc.CalcCell
import com.whiteboard2.calc.CalcCellStatus
import com.whiteboard2.calc.CalcModifier
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val QUICK_CARD_MODIFIERS = listOf(
    CalcModifier.AUTO,
    CalcModifier.NUMERIC,
    CalcModifier.SOLVE,
    CalcModifier.SIMPLIFY,
    CalcModifier.FACTOR,
    CalcModifier.EXPAND,
    CalcModifier.DET,
    CalcModifier.EIGENVALUES,
)

private const val PAD_SECTION_WINDOW_FRACTION = 0.49f

/**
 * Height of the writing pad row. It depends on the window only, never on banners, previews, cells
 * or keyboard insets: resizing the ink surface while writing can lose strokes.
 */
internal fun calcPadSectionHeightPx(windowHeightPx: Int): Int =
    (windowHeightPx * PAD_SECTION_WINDOW_FRACTION).roundToInt()

/** The overlay never shows [WoxiCalcUiState.isWriting], so pen-down and pen-up must not recompose it. */
internal fun Flow<WoxiCalcUiState>.ignoringPenState(): Flow<WoxiCalcUiState> =
    map { it.copy(isWriting = false) }.distinctUntilChanged()

@Composable
fun WoxiCalcOverlay(
    uiState: WoxiCalcUiState,
    agentState: AgentUiState,
    agentActions: AgentActions,
    modelState: OcrModelState,
    languageServer: WoxiLanguageServer,
    isDark: Boolean,
    penOnlyMode: Boolean,
    penBindings: PenButtonBindings,
    onDownloadModel: () -> Unit,
    onToggleAutoOcr: (Boolean) -> Unit,
    onCycleAutoOcrDelay: () -> Unit,
    onRunActiveCell: () -> Unit,
    onRecognizeNow: () -> Unit,
    onAddCell: () -> Unit,
    onSelectCell: (String) -> Unit,
    onDeleteCell: (String) -> Unit,
    onUpdateWoxiOverride: (cellId: String, text: String) -> Unit,
    onRunCellDirect: (cellId: String) -> Unit,
    onApplyModifierToCell: (cellId: String, modifier: CalcModifier) -> Unit,
    onTriggerAction: (CalcActionSuggestion) -> Unit,
    onWritingStateChanged: (Boolean) -> Unit,
    onStrokesChanged: (cellId: String, strokes: List<com.whiteboard2.model.WbStroke>) -> Unit,
    onRegisterStrokeCommitter: ((() -> Unit)?) -> Unit,
    onCopyOutput: (String) -> Unit,
    onRegisterPenActionHandler: (((PenButtonAction) -> Unit)?) -> Unit,
    onSwitchToPdf: () -> Unit,
    onClose: () -> Unit,
) {
    val extendedColors = LocalWhiteboardColors.current
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 72.dp.toPx() }
    val padSectionHeight = with(density) {
        calcPadSectionHeightPx(LocalWindowInfo.current.containerSize.height).toDp()
    }
    val listState = rememberLazyListState()

    var padCanvasRef by remember { mutableStateOf<InkCanvasView?>(null) }
    var padTool by remember { mutableStateOf(InkTool.PEN) }
    var padCanUndo by remember { mutableStateOf(false) }

    val currentOnWritingStateChanged by rememberUpdatedState(onWritingStateChanged)
    val currentOnStrokesChanged by rememberUpdatedState(onStrokesChanged)

    val cells = uiState.activePage.cells
    val activeCell = uiState.activeCell

    var isTyping by rememberSaveable { mutableStateOf(true) }
    var showAgent by rememberSaveable { mutableStateOf(false) }
    val currentOnUpdateWoxi by rememberUpdatedState(onUpdateWoxiOverride)
    val activeText = activeCell?.effectiveWoxiInput.orEmpty()
    val editor = remember(uiState.activeCellId) {
        val cellId = uiState.activeCellId
        WoxiEditorState(activeText) { currentOnUpdateWoxi(cellId, it) }
    }
    LaunchedEffect(editor, activeText) { editor.onCellText(activeText) }

    fun startTyping() {
        padCanvasRef?.commitPendingStrokes()
        isTyping = true
        showAgent = false
    }

    fun executePadAction(action: PenButtonAction) {
        val canvas = padCanvasRef ?: return
        when (action) {
            PenButtonAction.UNDO -> if (canvas.undo()) padCanUndo = canvas.canUndo()
            PenButtonAction.REDO -> if (canvas.redo()) padCanUndo = canvas.canUndo()
            PenButtonAction.ERASER -> padTool = if (padTool == InkTool.ERASER) InkTool.PEN else InkTool.ERASER
            PenButtonAction.NONE -> Unit
        }
    }

    // Pen buttons delivered as key events reach the pad through the screen's key handler.
    DisposableEffect(Unit) {
        onRegisterPenActionHandler(::executePadAction)
        onDispose { onRegisterPenActionHandler(null) }
    }

    // The controller asks for waiting strokes before it switches cells or documents. Closing Calc
    // detaches the pad, which commits them as well.
    DisposableEffect(Unit) {
        onRegisterStrokeCommitter { padCanvasRef?.commitPendingStrokes() }
        onDispose { onRegisterStrokeCommitter(null) }
    }

    // Reload active cell's strokes into InkCanvasView whenever selection/document changes.
    LaunchedEffect(padCanvasRef, uiState.padLoadVersion) {
        val canvas = padCanvasRef ?: return@LaunchedEffect
        canvas.commitPendingStrokes() // written after the switch, on the cell that was still shown
        val strokes = uiState.activeCell?.strokes.orEmpty().map { it.toInk() }
        canvas.loadDocument(
            InkDocument(
                activePage = 0,
                pages = listOf(
                    InkPage(
                        id = uiState.activeCellId.ifBlank { "calc-cell" },
                        background = PaperTemplate.DOTS,
                        strokes = strokes,
                    ),
                ),
            ),
        )
        padCanUndo = canvas.canUndo()
    }

    // Keep embedded InkCanvasView theme, pen-only mode, tool, and bindings in sync.
    LaunchedEffect(padCanvasRef, extendedColors, isDark) {
        val canvas = padCanvasRef ?: return@LaunchedEffect
        canvas.setThemeColors(
            canvasBg = extendedColors.whiteboardCanvasBgArgb,
            gridColor = extendedColors.whiteboardGridArgb,
            defaultInkColor = extendedColors.whiteboardDefaultInkArgb,
        )
        canvas.activeColorHex = INK_PALETTE[0].hexFor(isLight = !isDark)
    }

    LaunchedEffect(padCanvasRef, penOnlyMode, penBindings, padTool) {
        val canvas = padCanvasRef ?: return@LaunchedEffect
        canvas.penOnlyMode = penOnlyMode
        canvas.penBindings = penBindings
        canvas.activeTool = padTool
    }

    // Scroll to active cell when it changes or new cells are appended.
    LaunchedEffect(uiState.activeCellId, cells.size) {
        val idx = cells.indexOfFirst { it.id == uiState.activeCellId }
        if (idx >= 0) {
            listState.animateScrollToItem(idx)
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                // Only the agent panel uses the Android keyboard. The pad must never move while writing.
                .then(if (showAgent) Modifier.imePadding() else Modifier),
        ) {
            // Compact Top Header Bar (swipe down on header to dismiss)
            WoxiCalcHeaderBar(
                pageNumber = uiState.document.activePageIndex + 1,
                autoOcrEnabled = uiState.autoOcrEnabled,
                autoOcrDelayMs = uiState.autoOcrDelayMs,
                isBusy = uiState.isRecognizing || uiState.isEvaluating,
                dismissThresholdPx = dismissThresholdPx,
                onToggleAutoOcr = { onToggleAutoOcr(!uiState.autoOcrEnabled) },
                onCycleAutoOcrDelay = onCycleAutoOcrDelay,
                onRun = onRunActiveCell,
                onAddCell = onAddCell,
                onSwitchToPdf = onSwitchToPdf,
                isAgentShown = showAgent,
                onToggleAgent = {
                    padCanvasRef?.commitPendingStrokes()
                    showAgent = !showAgent
                },
                onClose = onClose,
            )

            // Non-blocking OCR Model Status Banner
            if (!isTyping && !showAgent && modelState !is OcrModelState.Ready) {
                OcrModelBanner(
                    modelState = modelState,
                    onDownload = onDownloadModel,
                )
            }

            HorizontalDivider(color = extendedColors.borderDivider)

            // Part 1 (Top): Calculation History & Output Cells, absorbing every height change
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(cells, key = { it.id }) { cell ->
                    CalcCellCard(
                        cell = cell,
                        isActive = cell.id == uiState.activeCellId,
                        onSelect = { onSelectCell(cell.id) },
                        onDelete = { onDeleteCell(cell.id) },
                        editor = editor.takeIf { cell.id == uiState.activeCellId },
                        onStartTyping = ::startTyping,
                        onSelectModifier = { mod -> onApplyModifierToCell(cell.id, mod) },
                        onCopyOutput = { onCopyOutput(cell.output) },
                    )
                }
            }

            HorizontalDivider(color = extendedColors.borderDivider)

            if (!isTyping && !showAgent) {
                // Live Recognized LaTeX & Woxi Preview Strip right above the writing pad
                ActiveCellPreviewStrip(
                    activeCell = activeCell,
                    isRecognizing = uiState.isRecognizing,
                    ocrError = uiState.ocrError,
                    onRecognizeNow = onRecognizeNow,
                )

                HorizontalDivider(color = extendedColors.borderDivider)
            }

            // Part 2 (Bottom, fixed height): androidx.ink Drawing Section (left) + Context-Aware Woxi Triggers (right)
            if (showAgent) {
                AgentPanel(
                    state = agentState,
                    actions = agentActions,
                    onClose = { showAgent = false },
                    modifier = Modifier.fillMaxWidth().height(padSectionHeight),
                )
            } else if (isTyping) {
                WoxiKeyboard(
                    editor = editor,
                    ownNames = cells.filter { it.id != uiState.activeCellId }.flatMap { it.definedSymbols }.distinct(),
                    languageServer = languageServer,
                    onRun = { onRunCellDirect(uiState.activeCellId) },
                    onNextCell = onAddCell,
                    onSwitchToPen = { isTyping = false },
                    modifier = Modifier.fillMaxWidth().height(padSectionHeight),
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(padSectionHeight),
                ) {
                    // Left/Main Writing Area: Mini tool strip + real InkCanvasView
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                    ) {
                        DrawingPadMiniBar(
                            activeTool = padTool,
                            canUndo = padCanUndo,
                            hasStrokes = activeCell?.strokes?.isNotEmpty() == true,
                            onSelectPen = { padTool = InkTool.PEN },
                            onSelectEraser = { padTool = InkTool.ERASER },
                            onUndo = {
                                padCanvasRef?.let { canvas ->
                                    if (canvas.undo()) {
                                        padCanUndo = canvas.canUndo()
                                    }
                                }
                            },
                            onClear = {
                                padCanvasRef?.let { canvas ->
                                    canvas.clearCurrentPage()
                                    padCanUndo = canvas.canUndo()
                                }
                            },
                            onRecognizeNow = onRecognizeNow,
                            onCommitAndNext = onAddCell,
                            onStartTyping = ::startTyping,
                        )

                        HorizontalDivider(color = extendedColors.borderDivider)

                        Box(
                            modifier = Modifier
                                .fillMaxSize(),
                        ) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                onRelease = { if (padCanvasRef === it) padCanvasRef = null },
                                factory = { ctx ->
                                    InkCanvasView(ctx).apply {
                                        activeTool = padTool
                                        activeSwatchIndex = 0
                                        activeColorHex = INK_PALETTE[0].hexFor(isLight = !isDark)
                                        activeSize = INK_SIZES[0].size
                                        this.penOnlyMode = penOnlyMode
                                        this.fingerNavigationEnabled = false
                                        this.penBindings = penBindings
                                        setThemeColors(
                                            canvasBg = extendedColors.whiteboardCanvasBgArgb,
                                            gridColor = extendedColors.whiteboardGridArgb,
                                            defaultInkColor = extendedColors.whiteboardDefaultInkArgb,
                                        )
                                        this.onWritingStateChanged = { writing ->
                                            currentOnWritingStateChanged(writing)
                                        }
                                        this.onDocumentMutated = {
                                            // The page id is the cell the pad has loaded. After a cell switch that
                                            // is not yet the active cell. Ids that are no cell are ignored.
                                            val page = exportDocument().pages.first()
                                            currentOnStrokesChanged(page.id, page.strokes.map { it.toWb() })
                                        }
                                        this.onUndoRedoStateChanged = { canUndo, _ ->
                                            padCanUndo = canUndo
                                        }
                                        this.onStylusButtonTriggered = ::executePadAction
                                        padCanvasRef = this
                                    }
                                },
                            )

                            if (activeCell != null && activeCell.strokes.isEmpty() && activeCell.effectiveWoxiInput.isBlank()) {
                                Text(
                                    text = "Write expression for In[${activeCell.order + 1}]",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = extendedColors.textFaint,
                                    modifier = Modifier
                                        .align(Alignment.Center)
                                        .padding(16.dp),
                                )
                            }
                        }
                    }

                    VerticalDivider(color = extendedColors.borderDivider)

                    // Right Strip: Context-Aware Woxi Action Triggers
                    WoxiActionTriggerStrip(
                        suggestions = uiState.suggestedActions,
                        hasInput = activeCell?.effectiveWoxiInput?.isNotBlank() == true,
                        isEvaluating = uiState.isEvaluating,
                        onTriggerAction = onTriggerAction,
                        onRunDirect = onRunActiveCell,
                    )
                }
            }
        }
    }
}

@Composable
private fun WoxiCalcHeaderBar(
    pageNumber: Int,
    autoOcrEnabled: Boolean,
    autoOcrDelayMs: Long,
    isBusy: Boolean,
    dismissThresholdPx: Float,
    onToggleAutoOcr: () -> Unit,
    onCycleAutoOcrDelay: () -> Unit,
    onRun: () -> Unit,
    onAddCell: () -> Unit,
    onSwitchToPdf: () -> Unit,
    isAgentShown: Boolean,
    onToggleAgent: () -> Unit,
    onClose: () -> Unit,
) {
    val extendedColors = LocalWhiteboardColors.current
    var dragAccumulatedPx by remember { mutableFloatStateOf(0f) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .pointerInput(dismissThresholdPx) {
                detectVerticalDragGestures(
                    onDragStart = { dragAccumulatedPx = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        if (dragAmount > 0f) {
                            dragAccumulatedPx += dragAmount
                        }
                    },
                    onDragEnd = {
                        if (dragAccumulatedPx >= dismissThresholdPx) {
                            onClose()
                        }
                        dragAccumulatedPx = 0f
                    },
                    onDragCancel = { dragAccumulatedPx = 0f },
                )
            },
    ) {
        // Subtle dismiss handle pill
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .width(36.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Calc · Page $pageNumber",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = extendedColors.textHeading,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (isAgentShown) extendedColors.infoSoft else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    if (isAgentShown) extendedColors.infoBorder else MaterialTheme.colorScheme.outlineVariant,
                ),
                modifier = Modifier.clickable(onClick = onToggleAgent),
            ) {
                Text(
                    text = "✦ Ask agy",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isAgentShown) extendedColors.infoText else extendedColors.textMuted,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                )
            }

            // Auto-OCR toggle pill
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (autoOcrEnabled) extendedColors.infoSoft else MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    if (autoOcrEnabled) extendedColors.infoBorder else MaterialTheme.colorScheme.outlineVariant,
                ),
                modifier = Modifier.clickable(onClick = onToggleAutoOcr),
            ) {
                Text(
                    text = if (autoOcrEnabled) "Auto-OCR: ON" else "Auto-OCR: OFF",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (autoOcrEnabled) extendedColors.infoText else extendedColors.textMuted,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                )
            }

            // Interval pill when Auto-OCR is ON
            if (autoOcrEnabled) {
                val secondsLabel = formatDelaySeconds(autoOcrDelayMs)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.clickable(onClick = onCycleAutoOcrDelay),
                ) {
                    Text(
                        text = secondsLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Run button
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.clickable(enabled = !isBusy, onClick = onRun),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = "Run",
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "Run",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // + Cell button
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.clickable(onClick = onAddCell),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "New Cell",
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Cell",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }

            // Segmented Calc | PDF quick switcher
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(2.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Text(
                            text = "Calc",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    Text(
                        text = "PDF",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(onClick = onSwitchToPdf)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            IconButton(
                onClick = onClose,
                modifier = Modifier.size(30.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Close Calc",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun OcrModelBanner(
    modelState: OcrModelState,
    onDownload: () -> Unit,
) {
    val extendedColors = LocalWhiteboardColors.current
    val bgColor = when (modelState) {
        is OcrModelState.Error -> extendedColors.dangerSoft
        else -> extendedColors.warningSoft
    }
    val borderColor = when (modelState) {
        is OcrModelState.Error -> extendedColors.dangerBorder
        else -> extendedColors.warningBorder
    }

    Surface(
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        shape = RoundedCornerShape(10.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val message = when (modelState) {
                    OcrModelState.NotDownloaded ->
                        "Handwriting model (~40 MB) not downloaded · Manual Woxi input still works"
                    is OcrModelState.Downloading ->
                        "Downloading ${modelState.currentFile} · ${(modelState.progress * 100).toInt()}%"
                    is OcrModelState.Error ->
                        "OCR model download failed: ${modelState.message}"
                    OcrModelState.Ready -> ""
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (modelState is OcrModelState.Error) {
                        extendedColors.dangerText
                    } else {
                        extendedColors.warningText
                    },
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                if (modelState !is OcrModelState.Downloading) {
                    Button(
                        onClick = onDownload,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Download,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (modelState is OcrModelState.Error) "Retry" else "Download model",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }

            if (modelState is OcrModelState.Downloading) {
                LinearProgressIndicator(
                    progress = { modelState.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape),
                )
            }
        }
    }
}

@Composable
private fun CalcCellCard(
    cell: CalcCell,
    isActive: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
    editor: WoxiEditorState?,
    onStartTyping: () -> Unit,
    onSelectModifier: (CalcModifier) -> Unit,
    onCopyOutput: () -> Unit,
) {
    val extendedColors = LocalWhiteboardColors.current

    val borderColor = if (isActive) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isActive) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(if (isActive) 1.5.dp else 1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Row 1: Badge + Status + Dependency Pills + Latency + Copy + Delete
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isActive) extendedColors.accentSoft else MaterialTheme.colorScheme.surfaceContainerHighest,
                ) {
                    Text(
                        text = "In[${cell.order + 1}]",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = if (isActive) MaterialTheme.colorScheme.primary else extendedColors.textHeading,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }

                // Status indicator
                when (cell.status) {
                    CalcCellStatus.RECOGNIZING, CalcCellStatus.EVALUATING -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.8.dp,
                        )
                    }
                    CalcCellStatus.OK -> {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(extendedColors.success),
                        )
                    }
                    CalcCellStatus.ERROR -> {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(extendedColors.danger),
                        )
                    }
                    CalcCellStatus.IDLE -> {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(extendedColors.textFaint),
                        )
                    }
                }

                // Defined & referenced symbol pills
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (sym in cell.definedSymbols) {
                        SymbolPill(
                            text = sym,
                            bg = extendedColors.infoSoft,
                            fg = extendedColors.infoText,
                            border = extendedColors.infoBorder,
                        )
                    }
                    for (ref in cell.referencedSymbols) {
                        SymbolPill(
                            text = "<- $ref",
                            bg = MaterialTheme.colorScheme.surfaceContainerHighest,
                            fg = extendedColors.textMuted,
                            border = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                }

                // Latency pill
                val latencyText = formatLatencyPill(cell.ocrMs, cell.evalMs)
                if (latencyText != null) {
                    Text(
                        text = latencyText,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = extendedColors.textMuted,
                    )
                }

                if (cell.output.isNotBlank()) {
                    IconButton(
                        onClick = onCopyOutput,
                        modifier = Modifier.size(24.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = "Copy Output",
                            modifier = Modifier.size(14.dp),
                            tint = extendedColors.textMuted,
                        )
                    }
                }

                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Delete Cell",
                        modifier = Modifier.size(15.dp),
                        tint = extendedColors.textMuted,
                    )
                }
            }

            // Recognized LaTeX line (subtle monospace)
            if (cell.latex.isNotBlank()) {
                Text(
                    text = "LaTeX: ${cell.latex}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = extendedColors.textMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Editable Woxi InputForm field
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    if (cell.effectiveWoxiInput.isEmpty() && editor?.edit?.text.isNullOrEmpty()) {
                        Text(
                            text = "Type or write an expression, such as Integrate[x^2, x]",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = extendedColors.textFaint,
                        )
                    }
                    if (editor != null) {
                        WoxiExpressionField(
                            edit = editor.edit,
                            onPlaceCaret = { offset ->
                                editor.update(editor.edit.moveTo(offset))
                                onStartTyping()
                            },
                        )
                    } else {
                        Text(
                            text = cell.effectiveWoxiInput,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            // Quick modifier chips on active cell card
            if (isActive && (cell.effectiveWoxiInput.isNotBlank() || cell.latex.isNotBlank())) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    for (mod in QUICK_CARD_MODIFIERS) {
                        val selected = cell.modifier == mod
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) extendedColors.accentSoft else MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(
                                1.dp,
                                if (selected) extendedColors.accentBorder else MaterialTheme.colorScheme.outlineVariant,
                            ),
                            modifier = Modifier.clickable { onSelectModifier(mod) },
                        ) {
                            Text(
                                text = mod.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
            }

            // Woxi Output or Error
            if (cell.error != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = extendedColors.dangerSoft,
                    border = BorderStroke(1.dp, extendedColors.dangerBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = cell.error!!,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = extendedColors.dangerText,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
            } else if (cell.output.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = extendedColors.successSoft,
                    border = BorderStroke(1.dp, extendedColors.successBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onCopyOutput),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Out[${cell.order + 1}] =",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = extendedColors.successText,
                        )
                        Text(
                            text = cell.output,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = extendedColors.textHeading,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SymbolPill(
    text: String,
    bg: Color,
    fg: Color,
    border: Color,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            color = fg,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

@Composable
private fun ActiveCellPreviewStrip(
    activeCell: CalcCell?,
    isRecognizing: Boolean,
    ocrError: String?,
    onRecognizeNow: () -> Unit,
) {
    val extendedColors = LocalWhiteboardColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val label = if (activeCell != null) "In[${activeCell.order + 1}]" else "Pad"
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )

        if (isRecognizing) {
            CircularProgressIndicator(
                modifier = Modifier.size(13.dp),
                strokeWidth = 1.8.dp,
            )
            Text(
                text = "Recognizing handwriting…",
                style = MaterialTheme.typography.bodySmall,
                color = extendedColors.infoText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else if (ocrError != null) {
            Text(
                text = ocrError,
                style = MaterialTheme.typography.bodySmall,
                color = extendedColors.dangerText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else if (activeCell != null && (activeCell.latex.isNotBlank() || activeCell.effectiveWoxiInput.isNotBlank())) {
            val preview = buildString {
                if (activeCell.latex.isNotBlank()) {
                    append(activeCell.latex)
                }
                val woxi = activeCell.effectiveWoxiInput
                if (woxi.isNotBlank() && woxi != activeCell.latex) {
                    if (isNotEmpty()) append("  ->  ")
                    append(woxi)
                }
            }
            Text(
                text = preview,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = extendedColors.textHeading,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Text(
                text = "Handwrite below · tap a Woxi action on the right to evaluate",
                style = MaterialTheme.typography.bodySmall,
                color = extendedColors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        // Always laid out, so the strip keeps one height through the OCR cycle.
        val canRecognize = activeCell != null && activeCell.strokes.isNotEmpty() && !isRecognizing
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .alpha(if (canRecognize) 1f else 0f)
                .clickable(enabled = canRecognize, onClick = onRecognizeNow),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Visibility,
                    contentDescription = "Recognize Now",
                    modifier = Modifier.size(13.dp),
                    tint = extendedColors.infoText,
                )
                Text(
                    text = "OCR",
                    style = MaterialTheme.typography.labelSmall,
                    color = extendedColors.infoText,
                )
            }
        }
    }
}

@Composable
private fun DrawingPadMiniBar(
    activeTool: InkTool,
    canUndo: Boolean,
    hasStrokes: Boolean,
    onSelectPen: () -> Unit,
    onSelectEraser: () -> Unit,
    onUndo: () -> Unit,
    onClear: () -> Unit,
    onRecognizeNow: () -> Unit,
    onCommitAndNext: () -> Unit,
    onStartTyping: () -> Unit,
) {
    val extendedColors = LocalWhiteboardColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PadToolChip(
            label = "Pen",
            selected = activeTool == InkTool.PEN,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Draw,
                    contentDescription = "Pen",
                    modifier = Modifier.size(14.dp),
                )
            },
            onClick = onSelectPen,
        )
        PadToolChip(
            label = "Eraser",
            selected = activeTool == InkTool.ERASER,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.CleaningServices,
                    contentDescription = "Eraser",
                    modifier = Modifier.size(14.dp),
                )
            },
            onClick = onSelectEraser,
        )

        IconButton(
            onClick = onUndo,
            enabled = canUndo,
            modifier = Modifier.size(28.dp),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Undo,
                contentDescription = "Undo",
                modifier = Modifier.size(16.dp),
            )
        }

        IconButton(
            onClick = onClear,
            enabled = hasStrokes,
            modifier = Modifier.size(28.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = "Clear Pad",
                modifier = Modifier.size(16.dp),
            )
        }

        IconButton(
            onClick = onRecognizeNow,
            enabled = hasStrokes,
            modifier = Modifier.size(28.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoFixHigh,
                contentDescription = "Recognize Handwriting",
                modifier = Modifier.size(16.dp),
                tint = if (hasStrokes) extendedColors.infoText else extendedColors.textFaint,
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        PadToolChip(
            label = "Keyboard",
            selected = false,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Keyboard,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            },
            onClick = onStartTyping,
        )

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = extendedColors.accentSoft,
            border = BorderStroke(1.dp, extendedColors.accentBorder),
            modifier = Modifier.clickable(onClick = onCommitAndNext),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "Next Cell",
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "Next Cell",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun PadToolChip(
    label: String,
    selected: Boolean,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val extendedColors = LocalWhiteboardColors.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) extendedColors.accentSoft else MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(
            1.dp,
            if (selected) extendedColors.accentBorder else MaterialTheme.colorScheme.outlineVariant,
        ),
        contentColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            icon()
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun WoxiActionTriggerStrip(
    suggestions: List<CalcActionSuggestion>,
    hasInput: Boolean,
    isEvaluating: Boolean,
    onTriggerAction: (CalcActionSuggestion) -> Unit,
    onRunDirect: () -> Unit,
) {
    val extendedColors = LocalWhiteboardColors.current
    Column(
        modifier = Modifier
            .width(120.dp)
            .fillMaxHeight()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "WOXI ACTIONS",
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = extendedColors.textMuted,
        )

        if (isEvaluating) {
            CircularProgressIndicator(
                modifier = Modifier
                    .padding(vertical = 8.dp)
                    .size(18.dp),
                strokeWidth = 2.dp,
            )
        }

        if (suggestions.isEmpty()) {
            if (hasInput) {
                Button(
                    onClick = onRunDirect,
                    enabled = !isEvaluating,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = "Eval",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            } else {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Write math\nor type Woxi\nto see actions",
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.sp,
                    color = extendedColors.textFaint,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            suggestions.forEachIndexed { index, suggestion ->
                val isPrimary = index == 0
                if (isPrimary) {
                    Button(
                        onClick = { onTriggerAction(suggestion) },
                        enabled = !isEvaluating,
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 7.dp),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text(
                            text = suggestion.label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !isEvaluating) { onTriggerAction(suggestion) },
                    ) {
                        Text(
                            text = suggestion.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun formatDelaySeconds(delayMs: Long): String {
    val tenths = delayMs / 100L
    return "${tenths / 10}.${tenths % 10}s"
}

private fun formatLatencyPill(ocrMs: Long, evalMs: Long): String? = when {
    ocrMs > 0L && evalMs > 0L -> "OCR ${ocrMs}ms · Woxi ${evalMs}ms"
    ocrMs > 0L -> "OCR ${ocrMs}ms"
    evalMs > 0L -> "Woxi ${evalMs}ms"
    else -> null
}
