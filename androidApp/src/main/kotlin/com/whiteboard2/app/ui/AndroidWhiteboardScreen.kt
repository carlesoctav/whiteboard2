package com.whiteboard2.app.ui

import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Calculate
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.whiteboard2.app.AndroidWhiteboardViewModel
import com.whiteboard2.app.BuildConfig
import com.whiteboard2.app.notebooklm.NotebookLmAuthSettingsDialog
import com.whiteboard2.app.notebooklm.NotebookLmSyncDialog
import com.whiteboard2.app.toInk
import com.whiteboard2.app.toWb
import com.whiteboard2.app.ui.calc.AgentActions
import com.whiteboard2.app.ui.calc.WoxiCalcOverlay
import com.whiteboard2.app.ui.calc.ignoringPenState
import com.whiteboard2.app.ui.canvas.PenButtonLearnModal
import com.whiteboard2.app.ui.export.PageSelectionModal
import com.whiteboard2.app.ui.pdf.PdfReaderOverlay
import com.whiteboard2.sync.DEFAULT_USB_SYNC_URL
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.ui.canvas.CanvasToolbar
import com.whiteboard2.ui.canvas.DeletePageConfirmModal
import com.whiteboard2.ui.common.PlatformBackHandler
import com.whiteboard2.ui.connect.InternetSyncCallbacks
import com.whiteboard2.ui.connect.InternetSyncModal
import com.whiteboard2.ui.connect.MirrorModalMode
import com.whiteboard2.ui.connect.MirrorToDesktopModal
import com.whiteboard2.ui.notebook.NotebooksDrawerSheet
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import com.whiteboard2.app.ink.INK_PALETTE
import com.whiteboard2.app.ink.INK_SIZES
import com.whiteboard2.app.ink.InkCanvasView
import com.whiteboard2.app.ink.InkDocument
import com.whiteboard2.app.ink.InkTool
import com.whiteboard2.app.ink.PaperTemplate
import com.whiteboard2.app.ink.PenButtonAction
import com.whiteboard2.app.ink.PenButtonBindings
import com.whiteboard2.app.ink.PenConfigStore
import com.whiteboard2.app.ink.resolvePenButtonActionForKeyCode
import kotlinx.coroutines.delay

@Composable
fun AndroidWhiteboardScreen(
    viewModel: AndroidWhiteboardViewModel,
    onRegisterPenKeyHandler: (((KeyEvent) -> Boolean)?) -> Unit,
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val internetSyncUiState by viewModel.internetSyncUiState.collectAsStateWithLifecycle()
    val internetSyncRawState by viewModel.internetSyncRawState.collectAsStateWithLifecycle()
    val notebookLmAuthConfig by viewModel.notebookLmAuthConfig.collectAsStateWithLifecycle()
    val notebookLmProgress by viewModel.notebookLmProgress.collectAsStateWithLifecycle()
    val notebookLmTestStatus by viewModel.notebookLmTestStatus.collectAsStateWithLifecycle()
    val notebookLmIsTesting by viewModel.notebookLmIsTesting.collectAsStateWithLifecycle()
    val discoveredHosts by viewModel.discoveredHosts.collectAsStateWithLifecycle()
    val docLoadEvent by viewModel.documentLoadEvent.collectAsStateWithLifecycle()
    val extendedColors = LocalWhiteboardColors.current

    val penConfigStore = remember(context) { PenConfigStore(context) }
    var penBindings by remember { mutableStateOf(penConfigStore.load()) }

    var canvasViewRef by remember { mutableStateOf<InkCanvasView?>(null) }
    var lastAppliedDocVersion by remember { mutableLongStateOf(-1L) }

    var activeTool by remember { mutableStateOf(InkTool.PEN) }
    var previousNonEraserTool by remember { mutableStateOf(InkTool.PEN) }
    var activeSwatchIndex by remember { mutableIntStateOf(0) }
    var activeSizeIndex by remember { mutableIntStateOf(0) } // Default S (3.0f)
    var paperTemplate by remember { mutableStateOf(PaperTemplate.DOTS) }
    var activePageIndex by remember { mutableIntStateOf(0) }
    var pageCount by remember { mutableIntStateOf(1) }
    var canUndo by remember { mutableStateOf(false) }
    var canRedo by remember { mutableStateOf(false) }
    var penOnlyMode by remember { mutableStateOf(true) }
    var isToolbarVisible by remember { mutableStateOf(true) }
    var showQuickUtils by remember { mutableStateOf(false) }

    var pageToastText by remember { mutableStateOf<String?>(null) }
    var pageToastNonce by remember { mutableLongStateOf(0L) }
    var pageToastDurationMs by remember { mutableLongStateOf(1600L) }

    var showDeletePageConfirm by remember { mutableStateOf(false) }
    var showPenConfigModal by remember { mutableStateOf(false) }
    var showPdfReader by remember { mutableStateOf(false) }
    var showWoxiCalc by remember { mutableStateOf(false) }
    var calcPenActionHandler by remember { mutableStateOf<((PenButtonAction) -> Unit)?>(null) }
    var showQrScanner by remember { mutableStateOf(false) }
    var learningTarget by remember { mutableStateOf<String?>(null) }
    var lastDetectedNote by remember { mutableStateOf<String?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }

    fun showPageToast(msg: String?, durationMs: Long = 1600L) {
        if (msg.isNullOrBlank()) return
        pageToastDurationMs = durationMs
        pageToastText = msg
        pageToastNonce += 1L
    }

    LaunchedEffect(pageToastNonce) {
        if (pageToastText != null) {
            delay(pageToastDurationMs)
            pageToastText = null
        }
    }

    LaunchedEffect(syncState) {
        if (syncState !is SyncConnectionState.Connected) {
            showQuickUtils = false
        }
    }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearSnackbar()
    }

    LaunchedEffect(Unit) {
        viewModel.qalcErrors.collect { errorMsg ->
            showPageToast(errorMsg, durationMs = 2500L)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.pdfTransferToasts.collect { msg ->
            showPageToast(msg, durationMs = 2000L)
        }
    }

    fun applyTool(tool: InkTool) {
        if (tool != InkTool.ERASER) {
            previousNonEraserTool = tool
        }
        activeTool = tool
        canvasViewRef?.activeTool = tool
    }

    fun refreshCanvasCounters(canvas: InkCanvasView) {
        activePageIndex = canvas.activePageIndex()
        pageCount = canvas.pageCount()
        paperTemplate = canvas.activePaperTemplate()
        canUndo = canvas.canUndo()
        canRedo = canvas.canRedo()
    }

    fun executePenButtonAction(action: PenButtonAction) {
        val canvas = canvasViewRef ?: return
        when (action) {
            PenButtonAction.NONE -> Unit
            PenButtonAction.UNDO -> {
                if (canvas.undo()) {
                    canUndo = canvas.canUndo()
                    canRedo = canvas.canRedo()
                    showPageToast("Undo")
                }
            }
            PenButtonAction.REDO -> {
                if (canvas.redo()) {
                    canUndo = canvas.canUndo()
                    canRedo = canvas.canRedo()
                    showPageToast("Redo")
                }
            }
            PenButtonAction.ERASER -> {
                val next = if (activeTool == InkTool.ERASER) previousNonEraserTool else InkTool.ERASER
                applyTool(next)
                showPageToast(next.label)
            }
        }
    }

    fun applyDocumentToCanvas(canvas: InkCanvasView, doc: InkDocument) {
        canvas.loadDocument(doc)
        refreshCanvasCounters(canvas)
    }

    LaunchedEffect(canvasViewRef, docLoadEvent) {
        val canvas = canvasViewRef ?: return@LaunchedEffect
        val event = docLoadEvent ?: return@LaunchedEffect
        if (event.version != lastAppliedDocVersion) {
            lastAppliedDocVersion = event.version
            applyDocumentToCanvas(canvas, event.document)
            viewModel.markDocumentApplied(event.sectionKey)
        }
    }

    // Apply inbound real-time sync deltas directly to InkCanvasView
    LaunchedEffect(canvasViewRef) {
        val canvas = canvasViewRef ?: return@LaunchedEffect
        viewModel.remoteCanvasEvents.collect { msg ->
            val currentPages = canvas.pageCount()
            when (msg) {
                is SyncMessage.StrokeBegin -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteWetBegin(
                            pageIndex = msg.pageIndex,
                            strokeId = msg.strokeId,
                            tool = msg.tool.toInk(),
                            color = msg.color,
                            size = msg.size,
                            point = msg.point.toWbPoint().toInk(),
                        )
                    }
                }
                is SyncMessage.StrokePoints -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteWetPoints(
                            pageIndex = msg.pageIndex,
                            strokeId = msg.strokeId,
                            points = msg.points.map { it.toWbPoint().toInk() },
                        )
                    }
                }
                is SyncMessage.StrokeEnd -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        val committed = canvas.applyRemoteWetEnd(msg.pageIndex, msg.strokeId)
                        if (committed != null) {
                            viewModel.persistRemoteStroke(msg.sectionId, msg.pageIndex, committed)
                        }
                    }
                }
                is SyncMessage.AddStrokes -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteStrokes(
                            pageIndex = msg.pageIndex,
                            strokes = msg.strokes.map { it.toWbStroke().toInk() },
                        )
                    }
                }
                is SyncMessage.EraseStrokes -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteErase(msg.pageIndex, msg.strokeIds)
                    }
                }
                is SyncMessage.AddPage -> {
                    canvas.applyRemoteAddPage(msg.pageId, msg.background.toInk())
                    refreshCanvasCounters(canvas)
                }
                is SyncMessage.DeletePage -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteDeletePage(msg.pageIndex)
                        refreshCanvasCounters(canvas)
                    }
                }
                is SyncMessage.SelectPage -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteSelectPage(msg.pageIndex)
                        refreshCanvasCounters(canvas)
                    }
                }
                is SyncMessage.ClearPage -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteClearPage(msg.pageIndex)
                    }
                }
                is SyncMessage.SetBackground -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteSetBackground(msg.pageIndex, msg.background.toInk())
                        refreshCanvasCounters(canvas)
                    }
                }
                is SyncMessage.AddImage -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteAddImage(msg.pageIndex, msg.image.toInk())
                    }
                }
                is SyncMessage.UpdateImage -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteUpdateImage(msg.pageIndex, msg.imageId, msg.x, msg.y, msg.width, msg.height)
                    }
                }
                is SyncMessage.DeleteImage -> {
                    if (msg.pageIndex !in 0 until currentPages) {
                        viewModel.requestActiveSectionResync()
                    } else {
                        canvas.applyRemoteDeleteImage(msg.pageIndex, msg.imageId)
                    }
                }
                else -> Unit
            }
        }
    }

    LaunchedEffect(canvasViewRef, extendedColors, uiState.isDark) {
        val canvas = canvasViewRef ?: return@LaunchedEffect
        canvas.setThemeColors(
            canvasBg = extendedColors.whiteboardCanvasBgArgb,
            gridColor = extendedColors.whiteboardGridArgb,
            defaultInkColor = extendedColors.whiteboardDefaultInkArgb,
        )
        canvas.activeColorHex = INK_PALETTE[activeSwatchIndex].hexFor(isLight = !uiState.isDark)
    }

    LaunchedEffect(canvasViewRef, penBindings, learningTarget) {
        val canvas = canvasViewRef ?: return@LaunchedEffect
        canvas.penBindings = penBindings
        canvas.captureButtonLearnMode = learningTarget != null
    }

    // Calc covers the whole canvas: stop drawing it, but keep it attached for saving and sync.
    // DisposableEffect runs before the next draw, so closing Calc never shows an empty frame.
    DisposableEffect(canvasViewRef, showWoxiCalc) {
        canvasViewRef?.setCoveredByOverlay(showWoxiCalc)
        onDispose {}
    }

    val currentUiState by rememberUpdatedState(uiState)
    val currentPenBindings by rememberUpdatedState(penBindings)
    val currentLearningTarget by rememberUpdatedState(learningTarget)
    val currentShowPenConfig by rememberUpdatedState(showPenConfigModal)
    val currentShowDeleteConfirm by rememberUpdatedState(showDeletePageConfirm)
    val currentShowPdfReader by rememberUpdatedState(showPdfReader)
    val currentShowWoxiCalc by rememberUpdatedState(showWoxiCalc)
    val currentShowQrScanner by rememberUpdatedState(showQrScanner)

    DisposableEffect(Unit) {
        onRegisterPenKeyHandler { event ->
            val keyCode = event.keyCode
            if (isSystemReservedKey(keyCode)) {
                return@onRegisterPenKeyHandler false
            }

            val learning = currentLearningTarget
            if (currentShowPenConfig && learning != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val action = when (learning.lowercase()) {
                        "primary" -> currentPenBindings.primaryAction
                        "secondary" -> currentPenBindings.secondaryAction
                        else -> PenButtonAction.fromKey(learning)
                    }
                    val updatedCustom = LinkedHashMap(currentPenBindings.customKeyBindings)
                    updatedCustom[keyCode] = action
                    val nextBindings = currentPenBindings.copy(customKeyBindings = updatedCustom)
                    penBindings = nextBindings
                    penConfigStore.save(nextBindings)
                    lastDetectedNote = "Mapped ${penConfigStore.describeKeyCode(keyCode)} -> ${action.label}"
                    learningTarget = null
                }
                return@onRegisterPenKeyHandler true
            }

            val noOtherOverlay = currentUiState.exportPreviewDocument == null &&
                !currentUiState.showNotebooksDrawer &&
                !currentUiState.showMirrorModal &&
                !currentUiState.showInternetSyncModal &&
                !currentUiState.showNotebookLmDialog &&
                !currentUiState.showNotebookLmAuthDialog &&
                !currentShowPenConfig &&
                !currentShowDeleteConfirm &&
                !currentShowPdfReader &&
                !currentShowQrScanner
            val target = penKeyTarget(otherOverlayOpen = !noOtherOverlay, calcOpen = currentShowWoxiCalc)
            if (target == PenKeyTarget.NONE) {
                return@onRegisterPenKeyHandler false
            }

            val resolved = resolvePenButtonActionForKeyCode(currentPenBindings, keyCode)
                ?: return@onRegisterPenKeyHandler false
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                when (target) {
                    PenKeyTarget.CALC_PAD -> calcPenActionHandler?.invoke(resolved)
                    else -> executePenButtonAction(resolved)
                }
            }
            true
        }
        onDispose {
            onRegisterPenKeyHandler(null)
            viewModel.activeDocumentProvider = null
            viewModel.activeSyncDocumentProvider = null
            viewModel.commitCanvasStrokes = null
            viewModel.markDocumentApplied(null)
        }
    }

    DisposableEffect(uiState.showMirrorModal) {
        if (uiState.showMirrorModal) {
            viewModel.startDiscovery()
        }
        onDispose {
            if (uiState.showMirrorModal) {
                viewModel.stopDiscovery()
            }
        }
    }

    val anyOverlayOpen = showDeletePageConfirm ||
        showPenConfigModal ||
        showPdfReader ||
        showWoxiCalc ||
        showQrScanner ||
        uiState.exportPreviewDocument != null ||
        uiState.showMirrorModal ||
        uiState.showInternetSyncModal ||
        uiState.showNotebooksDrawer ||
        uiState.showNotebookLmDialog ||
        uiState.showNotebookLmAuthDialog

    PlatformBackHandler(enabled = anyOverlayOpen) {
        when {
            showQrScanner -> showQrScanner = false
            showDeletePageConfirm -> showDeletePageConfirm = false
            showPenConfigModal -> {
                learningTarget = null
                showPenConfigModal = false
            }
            showPdfReader -> showPdfReader = false
            showWoxiCalc -> showWoxiCalc = false
            uiState.showNotebookLmAuthDialog -> viewModel.dismissNotebookLmAuthDialog()
            uiState.showNotebookLmDialog -> viewModel.dismissNotebookLmDialog()
            uiState.exportPreviewDocument != null -> viewModel.dismissExportModal()
            uiState.showMirrorModal -> viewModel.dismissMirrorModal()
            uiState.showInternetSyncModal -> viewModel.dismissInternetSyncModal()
            uiState.showNotebooksDrawer -> viewModel.dismissNotebooksDrawer()
        }
    }

    val canvasFocused = !anyOverlayOpen

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Full-Screen 120 FPS InkCanvasView
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                InkCanvasView(ctx).apply {
                    activeTool = InkTool.PEN
                    activeSwatchIndex = 0
                    activeColorHex = INK_PALETTE[0].hexFor(isLight = !uiState.isDark)
                    activeSize = INK_SIZES[0].size
                    penOnlyMode = true
                    this.penBindings = penBindings
                    setThemeColors(
                        canvasBg = extendedColors.whiteboardCanvasBgArgb,
                        gridColor = extendedColors.whiteboardGridArgb,
                        defaultInkColor = extendedColors.whiteboardDefaultInkArgb,
                    )

                    // Non-blinking pen-mode toolbar: hide only while actively writing in pen-only mode
                    onWritingStateChanged = { writing ->
                        if (writing) {
                            showQuickUtils = false
                            if (penOnlyMode) {
                                isToolbarVisible = false
                            }
                        }
                    }
                    onPageChanged = { pageIdx, total, toast ->
                        activePageIndex = pageIdx
                        pageCount = total
                        paperTemplate = activePaperTemplate()
                        canUndo = canUndo()
                        canRedo = canRedo()
                        showPageToast(toast)
                    }
                    onUndoRedoStateChanged = { undoAvail, redoAvail ->
                        canUndo = undoAvail
                        canRedo = redoAvail
                    }
                    // 2-finger tap toggles toolbar; top-96dp finger tap reveals toolbar
                    onToolbarToggleRequested = {
                        isToolbarVisible = !isToolbarVisible
                        showQuickUtils = isToolbarVisible
                    }
                    onTopBarTapRequested = {
                        isToolbarVisible = true
                        showQuickUtils = true
                    }
                    onSwipeUpRequested = { showWoxiCalc = true }
                    onSwipeDownRequested = null
                    onStylusButtonTriggered = { action ->
                        executePenButtonAction(action)
                    }
                    onStylusMotionButtonDetected = { isPrimary ->
                        val label = if (isPrimary) "Stylus Primary" else "Stylus Secondary"
                        lastDetectedNote = "Detected $label button"
                        learningTarget = null
                    }

                    // Outbound real-time sync hooks
                    onWetStrokeBegin = { pageIdx, strokeId, tool, color, size, point ->
                        showQuickUtils = false
                        viewModel.sendWetStrokeBegin(pageIdx, strokeId, tool, color, size, point)
                    }
                    onWetStrokePoints = { pageIdx, strokeId, points ->
                        viewModel.sendWetStrokePoints(pageIdx, strokeId, points)
                    }
                    onWetStrokeEnd = { pageIdx, strokeId ->
                        viewModel.sendWetStrokeEnd(pageIdx, strokeId)
                    }
                    onStrokeCommitted = { pageIdx, stroke ->
                        viewModel.sendStrokeCommitted(pageIdx, stroke)
                    }
                    onStrokesErased = { pageIdx, strokeIds ->
                        viewModel.sendStrokesErased(pageIdx, strokeIds)
                    }
                    onUndoRedoDelta = { pageIdx, added, removedIds ->
                        viewModel.sendUndoRedoDelta(pageIdx, added, removedIds)
                    }
                    onPageAdded = { pageId, bg ->
                        viewModel.sendPageAdded(pageId, bg)
                    }
                    onPageDeleted = { pageIdx ->
                        viewModel.sendPageDeleted(pageIdx)
                    }
                    onPageSelectedByUser = { pageIdx ->
                        viewModel.sendPageSelected(pageIdx)
                    }
                    onPageCleared = { pageIdx ->
                        viewModel.sendPageCleared(pageIdx)
                    }
                    onPaperTemplateChanged = { pageIdx, bg ->
                        viewModel.sendPaperTemplateChanged(pageIdx, bg)
                    }
                    onImageUpdated = { pageIdx, image ->
                        viewModel.sendImageUpdated(pageIdx, image)
                    }
                    onImageDeleted = { pageIdx, imageId ->
                        viewModel.sendImageDeleted(pageIdx, imageId)
                    }
                    onImageMovedAcrossPages = { fromIdx, toIdx, image ->
                        viewModel.sendImageMovedAcrossPages(fromIdx, toIdx, image)
                    }

                    canvasViewRef = this
                    viewModel.activeDocumentProvider = { exportDocument() }
                    viewModel.activeSyncDocumentProvider = { exportSyncDocument() }
                    viewModel.commitCanvasStrokes = { commitPendingStrokes() }
                }
            },
        )

        // Side-edge system gesture exclusion strips
        if (canvasFocused) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(24.dp)
                    .height(190.dp)
                    .systemGestureExclusion(),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .width(24.dp)
                    .height(190.dp)
                    .systemGestureExclusion(),
            )
        }

        // Top Floating Canvas Toolbar
        CanvasToolbar(
            notebookSectionLabel = uiState.notebookSectionLabel,
            isVisible = isToolbarVisible && canvasFocused,
            activeTool = activeTool.toWb(),
            activeSwatchIndex = activeSwatchIndex,
            activeSizeIndex = activeSizeIndex,
            paperTemplate = paperTemplate.toWb(),
            activePageIndex = activePageIndex,
            pageCount = pageCount,
            canUndo = canUndo,
            canRedo = canRedo,
            showStylusControls = true,
            penOnlyMode = penOnlyMode,
            isDark = uiState.isDark,
            isExporting = uiState.isExporting,
            syncState = syncState,
            onOpenNotebooks = {
                showQuickUtils = true
                viewModel.openNotebooksDrawer()
            },
            onSelectTool = { tool -> applyTool(tool.toInk()) },
            onSelectSwatch = { idx ->
                val clamped = idx.coerceIn(0, INK_PALETTE.lastIndex)
                activeSwatchIndex = clamped
                canvasViewRef?.let { canvas ->
                    canvas.activeSwatchIndex = clamped
                    canvas.activeColorHex = INK_PALETTE[clamped].hexFor(isLight = !uiState.isDark)
                }
            },
            onCycleSize = {
                val next = (activeSizeIndex + 1) % INK_SIZES.size
                activeSizeIndex = next
                canvasViewRef?.activeSize = INK_SIZES[next].size
            },
            onUndo = {
                canvasViewRef?.let { canvas ->
                    if (canvas.undo()) {
                        canUndo = canvas.canUndo()
                        canRedo = canvas.canRedo()
                    }
                }
            },
            onRedo = {
                canvasViewRef?.let { canvas ->
                    if (canvas.redo()) {
                        canUndo = canvas.canUndo()
                        canRedo = canvas.canRedo()
                    }
                }
            },
            onCyclePaper = {
                canvasViewRef?.let { canvas ->
                    paperTemplate = canvas.cyclePaperTemplate()
                }
            },
            onPrevPage = {
                canvasViewRef?.let { canvas ->
                    if (canvas.activePageIndex() > 0) {
                        val nextIdx = canvas.selectPage(canvas.activePageIndex() - 1)
                        showPageToast("Page ${nextIdx + 1} / ${canvas.pageCount()}")
                    }
                }
            },
            onNextPage = {
                canvasViewRef?.let { canvas ->
                    val nextIdx = canvas.activePageIndex() + 1
                    if (nextIdx < canvas.pageCount()) {
                        val selected = canvas.selectPage(nextIdx)
                        showPageToast("Page ${selected + 1} / ${canvas.pageCount()}")
                    } else {
                        val added = canvas.addPage("New page")
                        activePageIndex = added
                        pageCount = canvas.pageCount()
                    }
                }
            },
            onAddPage = {
                canvasViewRef?.let { canvas ->
                    val added = canvas.addPage("New page")
                    activePageIndex = added
                    pageCount = canvas.pageCount()
                }
            },
            onRequestDeletePage = {
                val canvas = canvasViewRef ?: return@CanvasToolbar
                if (canvas.isCurrentPageEmpty()) {
                    if (canvas.deletePage(canvas.activePageIndex(), "Removed empty page")) {
                        activePageIndex = canvas.activePageIndex()
                        pageCount = canvas.pageCount()
                    } else {
                        canvas.clearCurrentPage()
                        showPageToast("Cleared page")
                    }
                } else {
                    showDeletePageConfirm = true
                }
            },
            onTogglePenOnly = {
                penOnlyMode = !penOnlyMode
                canvasViewRef?.penOnlyMode = penOnlyMode
                showPageToast(if (penOnlyMode) "Pen-only mode ON" else "Finger drawing ON")
            },
            onOpenPenConfig = {
                learningTarget = null
                lastDetectedNote = null
                showPenConfigModal = true
            },
            onExportPdf = viewModel::requestExportPdf,
            onOpenMirror = viewModel::openMirrorModal,
            onOpenInternetSync = viewModel::openInternetSyncModal,
            onToggleTheme = viewModel::toggleTheme,
            internetSyncPaired = internetSyncUiState.paired,
            internetSyncConnected = internetSyncUiState.isConnected,
            internetSyncHasConflict = internetSyncRawState.isDemotedConflict,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 8.dp, start = 12.dp, end = 12.dp)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type == PointerEventType.Press) {
                                showQuickUtils = true
                            }
                        }
                    }
                },
        )

        // Stale Writer Fencing Banner (local whiteboard.db preserved untouched)
        AnimatedVisibility(
            visible = internetSyncRawState.isDemotedConflict && canvasFocused,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 84.dp, start = 16.dp, end = 16.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                tonalElevation = 3.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        text = "Writer conflict (epoch ${internetSyncRawState.credentials.writerEpoch}) · Local notes safe",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    TextButton(onClick = viewModel::openInternetSyncModal) {
                        Text("Manage")
                    }
                }
            }
        }

        // Floating Quick-Actions Pill (top-right, directly below top navbar)
        val showNlmAction = BuildConfig.ENABLE_NOTEBOOKLM && isToolbarVisible
        val showQalcAction = syncState is SyncConnectionState.Connected && showQuickUtils
        AnimatedVisibility(
            visible = (showNlmAction || showQalcAction) && canvasFocused,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(top = 84.dp, end = 16.dp),
        ) {
            val activeNotebook = uiState.notebooks.firstOrNull { it.id == uiState.activeNotebookId }
            val activeLinkedNlm = activeNotebook?.externalNotebookId?.isNotBlank() == true
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                tonalElevation = 2.dp,
            ) {
                Row(
                    modifier = Modifier.padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (showNlmAction) {
                        IconButton(onClick = viewModel::openNotebookLmDialog) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = "NotebookLM Sync",
                                tint = if (activeLinkedNlm) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                    if (showQalcAction) {
                        IconButton(
                            onClick = {
                                showPageToast("Qalc · Page ${activePageIndex + 1}", durationMs = 1200L)
                                viewModel.openQalcOnDesktop(activePageIndex)
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Calculate,
                                contentDescription = "Open Qalc on Desktop",
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }

        // Ephemeral Page Toast Pill
        AnimatedVisibility(
            visible = pageToastText != null && canvasFocused,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.inverseSurface,
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                shape = RoundedCornerShape(20.dp),
                tonalElevation = 4.dp,
            ) {
                Text(
                    text = pageToastText.orEmpty(),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }

        // Unified Notebooks & Sections Drawer Sheet
        if (uiState.showNotebooksDrawer) {
            Box(modifier = Modifier.fillMaxSize()) {
                NotebooksDrawerSheet(
                    notebooks = uiState.notebooks,
                    activeNotebookId = uiState.activeNotebookId,
                    activeSectionId = uiState.activeSectionId,
                    syncState = syncState,
                    onSelectSection = viewModel::selectSection,
                    onCreateNotebook = viewModel::createNotebook,
                    onSetNotebookPath = viewModel::setNotebookPath,
                    onDeleteNotebook = viewModel::deleteNotebook,
                    onCreateSection = viewModel::createSection,
                    onDeleteSection = viewModel::deleteSection,
                    onDismiss = viewModel::dismissNotebooksDrawer,
                )
                if (BuildConfig.ENABLE_NOTEBOOKLM) {
                    ExtendedFloatingActionButton(
                        onClick = {
                            viewModel.dismissNotebooksDrawer()
                            viewModel.openNotebookLmDialog()
                        },
                        icon = {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                            )
                        },
                        text = { Text("NotebookLM Sync") },
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .navigationBarsPadding()
                            .padding(20.dp),
                    )
                }
            }
        }

        // Tool 1: Mirror to Desktop Modal (LAN WS + mDNS + USB)
        if (uiState.showMirrorModal) {
            var modalInitialUrl by remember { mutableStateOf(viewModel.savedSyncUrl()) }
            LaunchedEffect(discoveredHosts) {
                if ((modalInitialUrl.isBlank() || modalInitialUrl == DEFAULT_USB_SYNC_URL) && discoveredHosts.isNotEmpty()) {
                    modalInitialUrl = discoveredHosts.first().url
                }
            }
            MirrorToDesktopModal(
                syncState = syncState,
                mode = MirrorModalMode.AndroidClient(
                    initialUrl = modalInitialUrl,
                    onConnect = viewModel::connectToDesktop,
                    onDisconnect = viewModel::disconnectFromDesktop,
                    discoveredHosts = discoveredHosts,
                ),
                onDismiss = viewModel::dismissMirrorModal,
            )
        }

        // Tool 2: Internet Sync Modal (Self-hosted QR / Token pairing + Device Management)
        if (uiState.showInternetSyncModal) {
            InternetSyncModal(
                state = internetSyncUiState,
                callbacks = InternetSyncCallbacks(
                    onPairWithToken = viewModel::pairInternetSync,
                    onCreateInvite = viewModel::createInternetInvite,
                    onRefreshDevices = viewModel::refreshInternetDevices,
                    onRevokeDevice = viewModel::revokeInternetDevice,
                    onRequestHandoff = viewModel::handoffInternetWriter,
                    onForceTakeover = viewModel::promoteInternetWriter,
                    onCopyText = viewModel::copyTextToClipboard,
                    onSyncNow = viewModel::syncInternetNow,
                    onUnbind = viewModel::unbindInternetSync,
                    onScanQrCode = { showQrScanner = true },
                ),
                onDismiss = viewModel::dismissInternetSyncModal,
            )
        }

        if (showQrScanner) {
            QrScannerOverlay(
                onScanned = { token ->
                    showQrScanner = false
                    viewModel.pairInternetSync(token)
                },
                onDismiss = { showQrScanner = false },
            )
        }

        // Mobile-Only NotebookLM Sync Modal (hidden when BuildConfig.ENABLE_NOTEBOOKLM == false)
        if (BuildConfig.ENABLE_NOTEBOOKLM && uiState.showNotebookLmDialog) {
            NotebookLmSyncDialog(
                notebooks = uiState.notebooks,
                activeNotebookId = uiState.activeNotebookId,
                isAuthConfigured = notebookLmAuthConfig.isConfigured,
                progress = notebookLmProgress,
                onSyncNotebook = viewModel::syncNotebookToNotebookLm,
                onOpenAuthSettings = viewModel::openNotebookLmAuthDialog,
                onDismiss = viewModel::dismissNotebookLmDialog,
            )
        }

        // Mobile-Only NotebookLM Auth Settings Modal (hidden when BuildConfig.ENABLE_NOTEBOOKLM == false)
        if (BuildConfig.ENABLE_NOTEBOOKLM && uiState.showNotebookLmAuthDialog) {
            NotebookLmAuthSettingsDialog(
                initialConfig = notebookLmAuthConfig,
                testStatus = notebookLmTestStatus,
                isTesting = notebookLmIsTesting,
                onImportAdcJson = viewModel::importNotebookLmAdcJson,
                onSaveManual = viewModel::saveNotebookLmAuth,
                onTestConnection = viewModel::testNotebookLmConnection,
                onClearCredentials = viewModel::clearNotebookLmAuth,
                onDismiss = viewModel::dismissNotebookLmAuthDialog,
            )
        }

        // Export PDF Page Selection Modal
        val exportDoc = uiState.exportPreviewDocument
        if (exportDoc != null) {
            PageSelectionModal(
                document = exportDoc,
                title = "Export PDF · ${uiState.notebookSectionLabel}",
                confirmLabel = "Export PDF",
                onConfirmSelectedIndices = { indices ->
                    viewModel.confirmExportPdf(context, indices)
                },
                onDismiss = viewModel::dismissExportModal,
            )
        }

        // Delete Page Confirmation Modal
        if (showDeletePageConfirm) {
            DeletePageConfirmModal(
                pageNumber = activePageIndex + 1,
                onConfirm = {
                    showDeletePageConfirm = false
                    canvasViewRef?.let { canvas ->
                        if (canvas.deletePage(canvas.activePageIndex(), "Deleted page")) {
                            activePageIndex = canvas.activePageIndex()
                            pageCount = canvas.pageCount()
                        }
                    }
                },
                onDismiss = { showDeletePageConfirm = false },
            )
        }

        // Stylus Button Settings Modal
        if (showPenConfigModal) {
            PenButtonLearnModal(
                bindings = penBindings,
                learningTarget = learningTarget,
                lastDetectedNote = lastDetectedNote,
                onSetPrimaryAction = { action ->
                    val next = penBindings.copy(primaryAction = action)
                    penBindings = next
                    penConfigStore.save(next)
                },
                onSetSecondaryAction = { action ->
                    val next = penBindings.copy(secondaryAction = action)
                    penBindings = next
                    penConfigStore.save(next)
                },
                onStartLearn = { target ->
                    learningTarget = if (learningTarget == target) null else target
                },
                onResetDefaults = {
                    val defaults = PenButtonBindings()
                    penBindings = defaults
                    penConfigStore.save(defaults)
                    learningTarget = null
                    lastDetectedNote = "Reset to defaults"
                },
                onDismiss = {
                    learningTarget = null
                    showPenConfigModal = false
                },
            )
        }

        // Swipe-Up 2-Part Scientific / Woxi Calc Sheet Overlay
        if (showWoxiCalc) {
            WoxiCalcHost(
                viewModel = viewModel,
                isDark = uiState.isDark,
                penOnlyMode = penOnlyMode,
                penBindings = penBindings,
                onRegisterPenActionHandler = { handler -> calcPenActionHandler = handler },
                onSwitchToPdf = {
                    showWoxiCalc = false
                    showPdfReader = true
                },
                onClose = { showWoxiCalc = false },
            )
        }

        // ReadEra-Style Stacked PDF Reader Overlay
        if (showPdfReader) {
            val activeNotebook = uiState.notebooks.firstOrNull { it.id == uiState.activeNotebookId }
            if (activeNotebook != null) {
                PdfReaderOverlay(
                    notebookId = activeNotebook.id,
                    notebookName = activeNotebook.name,
                    pdfs = activeNotebook.sources,
                    activePdf = activeNotebook.activeSource,
                    onAddPdf = { name, sha256, count ->
                        viewModel.addNotebookSource(activeNotebook.id, name, sha256, count)
                    },
                    onSelectPdf = { sha256 ->
                        viewModel.selectNotebookSource(activeNotebook.id, sha256)
                    },
                    onRemovePdf = { sha256 ->
                        viewModel.removeNotebookSource(activeNotebook.id, sha256)
                    },
                    onPageOpened = { sha256, pageIndex ->
                        viewModel.recordSourcePageOpened(activeNotebook.id, sha256, pageIndex)
                    },
                    onPasteImage = { pngBytes, x, y, w, h ->
                        val pageIdx = canvasViewRef?.activePageIndex() ?: activePageIndex
                        viewModel.pasteImageToActivePage(pageIdx, pngBytes, x, y, w, h)
                        showPdfReader = false
                        showPageToast("Pasted to Page ${pageIdx + 1}")
                    },
                    onClose = { showPdfReader = false },
                )
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        )
    }
}

/** Collects Calc state in its own scope, so Calc updates never recompose [AndroidWhiteboardScreen]. */
@Composable
private fun WoxiCalcHost(
    viewModel: AndroidWhiteboardViewModel,
    isDark: Boolean,
    penOnlyMode: Boolean,
    penBindings: PenButtonBindings,
    onRegisterPenActionHandler: (((PenButtonAction) -> Unit)?) -> Unit,
    onSwitchToPdf: () -> Unit,
    onClose: () -> Unit,
) {
    val calc = viewModel.calcController
    val calcUiState by remember(viewModel) { viewModel.calcUiState.ignoringPenState() }
        .collectAsStateWithLifecycle(initialValue = viewModel.calcUiState.value)
    val ocrModelState by viewModel.ocrModelState.collectAsStateWithLifecycle()
    val agent = viewModel.agent
    val agentState by agent.state.collectAsStateWithLifecycle()
    val agentActions = remember(agent) {
        AgentActions(
            open = agent::open,
            install = { agent.install() },
            signIn = { agent.signIn() },
            submitCode = agent::submitSignInCode,
            cancelSignIn = agent::cancelSignIn,
            send = agent::send,
            interrupt = agent::interrupt,
            answerApproval = agent::answerApproval,
        )
    }
    DisposableEffect(agent) { onDispose { agent.close() } }

    WoxiCalcOverlay(
        agentState = agentState,
        agentActions = agentActions,
        uiState = calcUiState,
        modelState = ocrModelState,
        languageServer = viewModel.woxiLanguageServer,
        isDark = isDark,
        penOnlyMode = penOnlyMode,
        penBindings = penBindings,
        onDownloadModel = viewModel::downloadOcrModel,
        onToggleAutoOcr = calc::setAutoOcrEnabled,
        onCycleAutoOcrDelay = calc::cycleAutoOcrDelay,
        onRunActiveCell = calc::runActiveCell,
        onRecognizeNow = calc::recognizeActiveCellNow,
        onAddCell = calc::addCell,
        onSelectCell = calc::selectCell,
        onDeleteCell = calc::deleteCell,
        onUpdateWoxiOverride = calc::updateWoxiOverride,
        onRunCellDirect = calc::runCellDirect,
        onApplyModifierToCell = calc::applyModifierToCell,
        onTriggerAction = calc::triggerAction,
        onWritingStateChanged = calc::onWritingStateChanged,
        onStrokesChanged = calc::onCellStrokesChanged,
        onRegisterStrokeCommitter = { calc.commitPadStrokes = it },
        onCopyOutput = viewModel::copyTextToClipboard,
        onRegisterPenActionHandler = onRegisterPenActionHandler,
        onSwitchToPdf = onSwitchToPdf,
        onClose = onClose,
    )
}

internal enum class PenKeyTarget { MAIN_CANVAS, CALC_PAD, NONE }

/** Which ink surface receives pen-button key events. */
internal fun penKeyTarget(otherOverlayOpen: Boolean, calcOpen: Boolean): PenKeyTarget = when {
    otherOverlayOpen -> PenKeyTarget.NONE
    calcOpen -> PenKeyTarget.CALC_PAD
    else -> PenKeyTarget.MAIN_CANVAS
}

private fun isSystemReservedKey(keyCode: Int): Boolean = when (keyCode) {
    KeyEvent.KEYCODE_BACK,
    KeyEvent.KEYCODE_HOME,
    KeyEvent.KEYCODE_APP_SWITCH,
    KeyEvent.KEYCODE_POWER,
    KeyEvent.KEYCODE_VOLUME_UP,
    KeyEvent.KEYCODE_VOLUME_DOWN,
    KeyEvent.KEYCODE_VOLUME_MUTE,
    -> true
    else -> false
}
