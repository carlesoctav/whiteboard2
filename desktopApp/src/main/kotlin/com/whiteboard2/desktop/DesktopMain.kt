package com.whiteboard2.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.whiteboard2.desktop.sync.QalcLauncher
import com.whiteboard2.desktop.ui.DesktopInkCanvas
import com.whiteboard2.desktop.ui.PageStyle
import com.whiteboard2.desktop.ui.StrokeRenderCache
import com.whiteboard2.desktop.ui.exportActivePagePng
import com.whiteboard2.model.WbTool
import com.whiteboard2.ui.canvas.CanvasToolbar
import com.whiteboard2.ui.canvas.DeletePageConfirmModal
import com.whiteboard2.ui.common.MessageBar
import com.whiteboard2.ui.connect.InternetSyncCallbacks
import com.whiteboard2.ui.connect.InternetSyncModal
import com.whiteboard2.ui.connect.MirrorModalMode
import com.whiteboard2.ui.connect.MirrorToDesktopModal
import com.whiteboard2.ui.notebook.DeletedPagesDialog
import com.whiteboard2.ui.notebook.NotebookLibrary
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import com.whiteboard2.ui.theme.WhiteboardTheme
import kotlinx.coroutines.delay
import java.io.File
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter
import kotlin.concurrent.thread

fun main() = application {
    val cache = remember { StrokeRenderCache() }
    val vm = remember { DesktopWhiteboardViewModel() }
    var showNotebooks by remember { mutableStateOf(false) }
    var showMirror by remember { mutableStateOf(false) }
    var showInternetSync by remember { mutableStateOf(false) }
    var showDeletePageConfirm by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        vm.start()
        onDispose { vm.shutdown() }
    }

    Window(
        onCloseRequest = {
            vm.shutdown()
            exitApplication()
        },
        title = "2Sigma",
        state = rememberWindowState(size = DpSize(1280.dp, 860.dp)),
        onPreviewKeyEvent = { ev ->
            if (ev.type != KeyEventType.KeyDown || showNotebooks || showMirror || showInternetSync || showDeletePageConfirm) {
                return@Window false
            }
            when {
                ev.isCtrlPressed && ev.isShiftPressed && ev.key == Key.Z -> {
                    if (!vm.isReadOnly) vm.redo(); true
                }
                ev.isCtrlPressed && ev.key == Key.Z -> {
                    if (!vm.isReadOnly) vm.undo(); true
                }
                !ev.isCtrlPressed && ev.key == Key.One -> {
                    if (!vm.isReadOnly) vm.tool = WbTool.PEN; true
                }
                !ev.isCtrlPressed && ev.key == Key.Two -> {
                    if (!vm.isReadOnly) vm.tool = WbTool.HIGHLIGHTER; true
                }
                !ev.isCtrlPressed && ev.key == Key.Three -> {
                    if (!vm.isReadOnly) vm.tool = WbTool.ERASER; true
                }
                ev.key == Key.PageUp -> {
                    vm.setActivePage(vm.activePageIndex - 1); true
                }
                ev.key == Key.PageDown -> {
                    vm.setActivePage(vm.activePageIndex + 1); true
                }
                else -> false
            }
        },
    ) {
        WhiteboardTheme(darkTheme = vm.isDark) {
            DesktopWhiteboardApp(
                vm = vm,
                cache = cache,
                showNotebooks = showNotebooks,
                onShowNotebooksChange = { showNotebooks = it },
                showMirror = showMirror,
                onShowMirrorChange = { showMirror = it },
                showInternetSync = showInternetSync,
                onShowInternetSyncChange = { showInternetSync = it },
                showDeletePageConfirm = showDeletePageConfirm,
                onShowDeletePageConfirmChange = { showDeletePageConfirm = it },
            )
        }
    }
}

@Composable
private fun DesktopWhiteboardApp(
    vm: DesktopWhiteboardViewModel,
    cache: StrokeRenderCache,
    showNotebooks: Boolean,
    onShowNotebooksChange: (Boolean) -> Unit,
    showMirror: Boolean,
    onShowMirrorChange: (Boolean) -> Unit,
    showInternetSync: Boolean,
    onShowInternetSyncChange: (Boolean) -> Unit,
    showDeletePageConfirm: Boolean,
    onShowDeletePageConfirmChange: (Boolean) -> Unit,
) {

    val ext = LocalWhiteboardColors.current
    val clipboard = LocalClipboardManager.current
    var deletedPagesOf by remember { mutableStateOf<Pair<String, String>?>(null) }

    fun saveActivePagePng() {
        val chooser = JFileChooser().apply {
            dialogTitle = "Export Page as PNG"
            fileFilter = FileNameExtensionFilter("PNG Image", "png")
            selectedFile = File("2sigma-page-${vm.activePageIndex + 1}.png")
        }
        if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
            val f = chooser.selectedFile.let { if (it.name.endsWith(".png", ignoreCase = true)) it else File("${it.path}.png") }
            val style = PageStyle(
                ext.whiteboardCanvasBgArgb,
                ext.whiteboardGridArgb,
                ext.borderDivider.toArgb(),
                ext.whiteboardDefaultInkArgb,
                isLight = !vm.isDark,
            )
            exportActivePagePng(vm, cache, style, f)
        }
    }

    fun pickNotebookFolder(currentPath: String, onPicked: (String) -> Unit) {
        val home = File(System.getProperty("user.home"))
        val personal = File(home, "personal")
        val current = currentPath.takeIf { it.isNotBlank() }?.let { File(QalcLauncher.expandHome(it)) }
        val startDir = when {
            current != null && current.isDirectory -> current
            personal.isDirectory -> personal
            else -> home
        }
        thread(isDaemon = true, name = "portal-folder-picker") {
            val process = ProcessBuilder(
                "zenity",
                "--file-selection",
                "--directory",
                "--title=Select Notebook Folder",
                "--filename=${startDir.absolutePath}/",
            ).apply {
                environment()["GTK_USE_PORTAL"] = "1"
            }.start()
            val picked = process.inputStream.bufferedReader().readText().trim()
            if (process.waitFor() == 0 && picked.isNotBlank()) {
                SwingUtilities.invokeLater { onPicked(picked) }
            }
        }
    }

    LaunchedEffect(vm.qalcError) {
        if (vm.qalcError != null) {
            delay(5000)
            vm.dismissQalcError()
        }
    }

    LaunchedEffect(vm.pdfSyncStatus) {
        val status = vm.pdfSyncStatus ?: return@LaunchedEffect
        delay(if (status == "Source synced") 2500 else 15_000)
        if (vm.pdfSyncStatus == status) vm.dismissPdfSyncStatus()
    }

    Box(Modifier.fillMaxSize()) {
        DesktopInkCanvas(
            vm = vm,
            cache = cache,
            modifier = Modifier.fillMaxSize(),
        )

        CanvasToolbar(
            title = vm.title,
            isVisible = true,
            activeTool = vm.tool,
            activeSwatchIndex = vm.swatchIndex,
            activeSizeIndex = vm.sizeIndex,
            paperTemplate = vm.activePage.background,
            activePageIndex = vm.activePageIndex,
            pageCount = vm.document.pages.size,
            canUndo = vm.canUndo,
            canRedo = vm.canRedo,
            isDark = vm.isDark,
            isExporting = false,
            syncState = vm.syncState,
            onOpenNotebooks = {
                vm.refreshNotebooks()
                onShowNotebooksChange(true)
            },
            onSelectTool = { if (!vm.isReadOnly) vm.tool = it },
            onSelectSwatch = { if (!vm.isReadOnly) vm.swatchIndex = it },
            onSelectSize = { if (!vm.isReadOnly) vm.sizeIndex = it },
            onUndo = { vm.undo() },
            onRedo = { vm.redo() },
            onCyclePaper = { vm.cyclePaper() },
            onPrevPage = { vm.setActivePage(vm.activePageIndex - 1) },
            onNextPage = { vm.setActivePage(vm.activePageIndex + 1) },
            onAddPage = { vm.addPage() },
            onRequestDeletePage = { if (!vm.isReadOnly) onShowDeletePageConfirmChange(true) },
            onExportPng = ::saveActivePagePng,
            onOpenMirror = { onShowMirrorChange(true) },
            onOpenInternetSync = { onShowInternetSyncChange(true) },
            onToggleTheme = { vm.isDark = !vm.isDark },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 12.dp, start = 16.dp, end = 16.dp),
            internetSyncPaired = vm.internetSyncUiState.paired,
            internetSyncConnected = vm.internetSyncUiState.isConnected,
        )

        if (showNotebooks) {
            NotebookLibrary(
                notebooks = vm.manifest.notebooks,
                activeNotebookId = vm.activeNotebookId,
                activeNoteId = vm.activeNoteId,
                activeProblemId = vm.activeProblemId,
                syncState = vm.effectiveSyncState,
                onSelectNote = { nbId, noteId ->
                    vm.selectNote(nbId, noteId)
                    onShowNotebooksChange(false)
                },
                onSelectProblem = { nbId, problem ->
                    vm.selectProblem(nbId, problem)
                    onShowNotebooksChange(false)
                },
                onCreateNotebook = { name, color, workDir -> vm.createNotebook(name, color, workDir) },
                onSetNotebookPath = { nbId, workDir -> vm.setNotebookPath(nbId, workDir) },
                onDeleteNotebook = { vm.deleteNotebook(it) },
                onCreateNote = { nbId, name, type -> vm.createNote(nbId, name, type) },
                onDeleteNote = { nbId, noteId -> vm.deleteNote(nbId, noteId) },
                onShowDeletedPages = if (vm.canRestorePages) ({ docId, title -> deletedPagesOf = docId to title }) else null,
                onDismiss = { onShowNotebooksChange(false) },
                showSourceSwitcher = true,
                selectedSource = vm.activeSource,
                onSelectSource = { vm.selectSource(it) },
                onPickPath = ::pickNotebookFolder,
                readOnly = vm.isActiveSourceReadOnly,
            )
        }

        deletedPagesOf?.let { (docId, title) ->
            DeletedPagesDialog(
                title = title,
                pages = remember(docId, vm.manifest) { vm.deletedPages(docId) },
                onRestore = vm::restorePage,
                onDismiss = { deletedPagesOf = null },
            )
        }

        if (showMirror) {
            MirrorToDesktopModal(
                syncState = vm.syncState,
                mode = MirrorModalMode.DesktopServer(
                    lanUrls = vm.lanUrls,
                    qrMatrix = vm.qr,
                    adbReverseStatus = vm.adbStatus,
                    isRunningAdbReverse = vm.isRunningAdb,
                    onRunAdbReverse = { vm.runAdb() },
                    onCopyUrl = { clipboard.setText(AnnotatedString(it)) },
                ),
                onDismiss = { onShowMirrorChange(false) },
            )
        }

        if (showInternetSync) {
            InternetSyncModal(
                state = vm.internetSyncUiState,
                callbacks = InternetSyncCallbacks(
                    onPairWithToken = { vm.pairInternetSync(it) },
                    onCreateInvite = { vm.createInternetSyncInvite() },
                    onRefreshDevices = { vm.refreshInternetSyncDevices() },
                    onRevokeDevice = { vm.revokeInternetSyncDevice(it) },
                    onRequestHandoff = { vm.handoffInternetSyncWriter(it) },
                    onForceTakeover = { vm.promoteInternetSyncWriter(it, force = true) },
                    onCopyText = { clipboard.setText(AnnotatedString(it)) },
                    onSyncNow = { vm.syncInternetNow() },
                    onUnbind = vm::unbindInternetSync,
                ),
                onDismiss = { onShowInternetSyncChange(false) },
            )
        }

        if (vm.isReadOnly) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shadowElevation = 2.dp,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 20.dp, bottom = 20.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (vm.isActiveSourceReadOnly) "Read-only mirror (writer: ${vm.remoteWriterName})" else "Read-only problem",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }

        if (showDeletePageConfirm) {
            DeletePageConfirmModal(
                pageNumber = vm.activePageIndex + 1,
                onConfirm = {
                    vm.deleteActivePage()
                    onShowDeletePageConfirmChange(false)
                },
                onDismiss = { onShowDeletePageConfirmChange(false) },
            )
        }

        MessageBar(
            message = vm.pdfSyncStatus,
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
        )
        MessageBar(
            message = vm.qalcError,
            onDismiss = { vm.dismissQalcError() },
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
        )
    }
}
