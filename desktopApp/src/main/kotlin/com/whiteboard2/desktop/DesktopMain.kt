package com.whiteboard2.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Assignment
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.FitScreen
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
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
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
import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.sync.QalcLauncher
import com.whiteboard2.desktop.ui.BookPanel
import com.whiteboard2.desktop.ui.DesktopInkCanvas
import com.whiteboard2.desktop.ui.ItemBrowser
import com.whiteboard2.desktop.ui.ItemsPanel
import com.whiteboard2.desktop.ui.PageStyle
import com.whiteboard2.desktop.ui.PageZoom
import com.whiteboard2.desktop.ui.PanelKey
import com.whiteboard2.desktop.ui.StartScreen
import com.whiteboard2.desktop.ui.StrokeRenderCache
import com.whiteboard2.desktop.ui.WithSidePanel
import com.whiteboard2.desktop.ui.exportActivePagePng
import com.whiteboard2.desktop.ui.itemsLabel
import com.whiteboard2.desktop.ui.showsBook
import com.whiteboard2.desktop.ui.showsItems
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.TabletScreen
import com.whiteboard2.ui.canvas.CanvasToolbar
import com.whiteboard2.ui.canvas.DeletePageConfirmModal
import com.whiteboard2.ui.canvas.ToolbarView
import com.whiteboard2.ui.common.MessageBar
import com.whiteboard2.ui.connect.InternetSyncCallbacks
import com.whiteboard2.ui.connect.InternetSyncModal
import com.whiteboard2.ui.connect.MirrorModalMode
import com.whiteboard2.ui.connect.MirrorToDesktopModal
import com.whiteboard2.ui.notebook.DeletedPagesDialog
import com.whiteboard2.ui.notebook.NotebookLibrary
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import com.whiteboard2.ui.theme.WhiteboardTheme
import java.awt.Frame
import java.awt.Window as AwtWindow
import java.io.File
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlinx.coroutines.delay

/** The height of the toolbar with its margins. */
private val ToolbarSpace = 76.dp

fun main() {
    val instance = SingleInstance.start(DesktopWhiteboardStore.DEFAULT_ROOT) ?: return
    instance.use { runApp(it) }
    if (ItemBrowser.started) exitProcess(0)
}

private fun runApp(instance: SingleInstance) = application {
    val cache = remember { StrokeRenderCache() }
    val vm = remember { DesktopWhiteboardViewModel() }
    var showNotebooks by remember { mutableStateOf(false) }
    var showMirror by remember { mutableStateOf(false) }
    var showInternetSync by remember { mutableStateOf(false) }
    var showDeletePageConfirm by remember { mutableStateOf(false) }
    val panel = remember { SidePanelState() }
    val zoom = remember { PageZoom() }
    LaunchedEffect(vm.items) { panel.onItems(vm.items) }
    DisposableEffect(Unit) {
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
            // Meta belongs to the desktop, never to this app.
            if (ev.type != KeyEventType.KeyDown || ev.isMetaPressed || !vm.isShown || showNotebooks || showMirror || showInternetSync || showDeletePageConfirm || panel.isTyping) {
                return@Window false
            }
            val panelKey = ev.panelKey()
            when {
                panelKey != null -> panel.onKey(panelKey, vm.items, vm.activeProblemId, vm.activeNotebook)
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
                ev.isCtrlPressed && ev.key in listOf(Key.Minus, Key.NumPadSubtract) -> {
                    zoom.zoomBy(1 / PageZoom.STEP); true
                }
                ev.isCtrlPressed && ev.key in listOf(Key.Equals, Key.Plus, Key.NumPadAdd) -> {
                    zoom.zoomBy(PageZoom.STEP); true
                }
                ev.isCtrlPressed && ev.key in listOf(Key.Zero, Key.NumPad0) -> {
                    zoom.pageWidth(); true
                }
                !ev.isCtrlPressed && !ev.isAltPressed && ev.key == Key.W -> {
                    zoom.toggleWholePage(); true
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
        LaunchedEffect(window) {
            instance.onStartedAgain { SwingUtilities.invokeLater { window.showInFront() } }
        }
        WhiteboardTheme(darkTheme = vm.isDark) {
            DesktopWhiteboardApp(
                vm = vm,
                cache = cache,
                panel = panel,
                zoom = zoom,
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

/** The keys for what a swipe does on the tablet. */
private fun KeyEvent.panelKey(): PanelKey? {
    if (isCtrlPressed || isShiftPressed || isAltPressed || isMetaPressed) return null
    return when (key) {
        Key.Q -> PanelKey.ITEMS
        Key.B -> PanelKey.BOOK
        Key.F -> PanelKey.FULL
        Key.Escape -> PanelKey.CLOSE
        Key.DirectionLeft -> PanelKey.PREVIOUS
        Key.DirectionRight -> PanelKey.NEXT
        else -> null
    }
}

/** The file window of the desktop. [onPicked] gets at least one path, on the Swing thread. */
private fun pickFiles(vararg options: String, onPicked: (List<String>) -> Unit) {
    thread(isDaemon = true, name = "portal-file-picker") {
        val process = ProcessBuilder("zenity", "--file-selection", *options).apply { environment()["GTK_USE_PORTAL"] = "1" }.start()
        val picked = process.inputStream.bufferedReader().readLines().filter { it.isNotBlank() }
        if (process.waitFor() == 0 && picked.isNotEmpty()) SwingUtilities.invokeLater { onPicked(picked) }
    }
}

private fun AwtWindow.showInFront() {
    if (this is Frame) extendedState = extendedState and Frame.ICONIFIED.inv()
    // Many desktops ignore toFront() from an app that isn't in front, but not this.
    isAlwaysOnTop = true
    toFront()
    requestFocus()
    isAlwaysOnTop = false
}

@Composable
private fun DesktopWhiteboardApp(
    vm: DesktopWhiteboardViewModel,
    cache: StrokeRenderCache,
    panel: SidePanelState,
    zoom: PageZoom,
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
    val browser by remember { lazy { ItemBrowser() } }
    var isToolbarMenuOpen by remember { mutableStateOf(false) }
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
        pickFiles("--directory", "--title=Select Notebook Folder", "--filename=${startDir.absolutePath}/") { onPicked(it.first()) }
    }

    fun pickPdfs(onPicked: (List<File>) -> Unit) {
        val home = File(System.getProperty("user.home"))
        val startDir = File(home, "Downloads").takeIf { it.isDirectory } ?: home
        pickFiles("--multiple", "--separator=\n", "--file-filter=PDF | *.pdf *.PDF", "--title=Add PDFs", "--filename=${startDir.absolutePath}/") { paths ->
            onPicked(paths.map(::File))
        }
    }

    fun openBook(notebookId: String, sha256: String) {
        val notebook = vm.manifest.notebooks.firstOrNull { it.id == notebookId } ?: return
        if (notebookId != vm.activeNotebookId) vm.selectNote(notebookId, notebook.notes.firstOrNull()?.id ?: return)
        vm.setActiveBook(notebookId, sha256)
        panel.openBook(notebook, sha256)
        vm.dismissSourceError()
        onShowNotebooksChange(false)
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

    // What the tablet shows over its page is shown here too.
    LaunchedEffect(vm.moved) {
        val place = vm.moved ?: return@LaunchedEffect
        panel.follow(place)
        onShowNotebooksChange(place.screen == TabletScreen.NOTEBOOKS)
    }
    val isTabletThere = vm.syncState is SyncConnectionState.Connected
    LaunchedEffect(isTabletThere) { if (isTabletThere) onShowMirrorChange(false) }

    if (vm.mode == null) {
        StartScreen(vm.internetSyncConfig?.serverOrigin?.substringAfter("://")) { source ->
            vm.choose(source)
            panel.close()
            onShowNotebooksChange(false)
            onShowMirrorChange(source == NotebookSource.MIRROR)
            onShowInternetSyncChange(false)
        }
        return
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (vm.isShown) WithSidePanel(
            state = panel,
            toolbarSpace = ToolbarSpace,
            panel = {
                if (panel.showsBook) {
                    BookPanel(
                        state = panel,
                        notebook = vm.activeNotebook,
                        isDark = vm.isDark,
                        fileOf = vm::sourceFile,
                        onSelect = { vm.setActiveBook(vm.activeNotebookId, it) },
                        onRead = { sha256, page -> vm.saveBookPage(vm.activeNotebookId, sha256, page) },
                    )
                } else {
                    ItemsPanel(
                        state = panel,
                        items = vm.items,
                        openProblemId = vm.activeProblemId,
                        notebook = vm.activeNotebook,
                        isDark = vm.isDark,
                        isCovered = isToolbarMenuOpen || showNotebooks || showMirror || showInternetSync || showDeletePageConfirm || deletedPagesOf != null,
                        browser = browser,
                        onOpenProblem = {
                            if (panel.isFull) panel.toggleFull()
                            vm.selectProblem(vm.activeNotebookId, it.id)
                        },
                        onKey = { panel.onKey(it, vm.items, vm.activeProblemId, vm.activeNotebook) },
                    )
                }
            },
        ) { modifier ->
            // In here, so that the panel doesn't cover the messages.
            Box(modifier) {
                DesktopInkCanvas(vm = vm, cache = cache, zoom = zoom, modifier = Modifier.fillMaxSize())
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
                                text = vm.sourceLabel,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
                MessageBar(
                    message = vm.pdfSyncStatus,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                )
                MessageBar(
                    message = vm.qalcError ?: vm.networkError,
                    onDismiss = { if (vm.qalcError != null) vm.dismissQalcError() else vm.dismissNetworkError() },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                )
            }
        }

        if (vm.isShown) CanvasToolbar(
            title = vm.title,
            isVisible = !panel.isFull,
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
            // The button of what isn't running leads to the choice.
            onOpenMirror = { if (vm.mode == NotebookSource.MIRROR) onShowMirrorChange(true) else vm.leave() },
            onOpenInternetSync = { if (vm.mode == NotebookSource.INTERNET) onShowInternetSyncChange(true) else vm.leave() },
            onToggleTheme = { vm.isDark = !vm.isDark },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 12.dp, start = 16.dp, end = 16.dp),
            internetSyncPaired = vm.internetSyncUiState.paired,
            internetSyncConnected = vm.internetSyncUiState.isConnected,
            pageSize = ToolbarView(Icons.Rounded.FitScreen, "Whole page", zoom.isWholePage, true, zoom::toggleWholePage),
            views = listOf(
                ToolbarView(Icons.AutoMirrored.Rounded.Assignment, itemsLabel(vm.items), panel.showsItems, vm.items.isNotEmpty()) {
                    panel.toggleItems(vm.items, vm.activeProblemId)
                },
                ToolbarView(Icons.Rounded.AutoStories, "Book", panel.showsBook, vm.activeNotebook?.sources?.isNotEmpty() == true) {
                    panel.toggleBook(vm.items, vm.activeNotebook)
                },
            ),
            canEdit = !vm.isActiveSourceReadOnly,
            onMenuOpen = { isToolbarMenuOpen = it },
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
                onPickPath = ::pickNotebookFolder,
                onAddSource = if (vm.canChangeSources) ({ id -> pickPdfs { vm.addSources(id, it) } }) else null,
                onOpenSource = ::openBook,
                onRemoveSource = if (vm.canChangeSources) vm::removeSource else null,
                isImportingSource = vm.isImportingSource,
                readOnly = vm.isActiveSourceReadOnly,
            )
        }

        MessageBar(
            message = vm.sourceError,
            onDismiss = vm::dismissSourceError,
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
        )

        deletedPagesOf?.let { (docId, title) ->
            DeletedPagesDialog(
                title = title,
                pages = remember(docId, vm.manifest) { vm.deletedPages(docId) },
                onRestore = vm::restorePage,
                onDismiss = { deletedPagesOf = null },
            )
        }

        val isWaiting = !vm.isShown // Without notes there is nothing behind the window about the connection.
        if (showMirror || isWaiting && vm.mode == NotebookSource.MIRROR) {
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
                onDismiss = { if (isWaiting) vm.leave() else onShowMirrorChange(false) },
            )
        }

        if (showInternetSync || isWaiting && vm.mode == NotebookSource.INTERNET) {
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
                onDismiss = { if (isWaiting) vm.leave() else onShowInternetSyncChange(false) },
            )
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
    }
}
