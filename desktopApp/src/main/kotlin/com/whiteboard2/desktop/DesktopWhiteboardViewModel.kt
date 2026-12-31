package com.whiteboard2.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.whiteboard2.db.DeletedPage
import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.data.UnsupportedDatabaseException
import com.whiteboard2.desktop.data.WorkspaceDb
import com.whiteboard2.desktop.data.importPdf
import com.whiteboard2.desktop.sync.DesktopSyncServer
import com.whiteboard2.desktop.sync.InternetSyncClient
import com.whiteboard2.desktop.sync.InternetSyncConfig
import com.whiteboard2.desktop.sync.InternetSyncStatusSnapshot
import com.whiteboard2.desktop.sync.LanDiscoveryBeacon
import com.whiteboard2.desktop.sync.PdfHttpServer
import com.whiteboard2.desktop.sync.QalcLauncher
import com.whiteboard2.desktop.sync.lanSyncUrls
import com.whiteboard2.desktop.sync.qrMatrix
import com.whiteboard2.desktop.sync.runAdbReverse
import com.whiteboard2.model.DEFAULT_NOTE_NAME
import com.whiteboard2.model.INK_PALETTE
import com.whiteboard2.model.INK_SIZES
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.model.newPageId
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.SyncPoint
import com.whiteboard2.sync.SyncStroke
import com.whiteboard2.sync.wire.DeviceInfo
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.ui.connect.InternetSyncDeviceItem
import com.whiteboard2.ui.connect.InternetSyncUiState
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/** A tablet stroke that is still being drawn (StrokeBegin/StrokePoints, not yet StrokeEnd). */
data class RemoteStroke(
    val docId: String,
    val pageIndex: Int,
    val tool: WbTool,
    val color: String,
    val size: Float,
    val points: List<WbPoint>,
)

/** One undoable step on a page: strokes [added] and strokes [removed] (undo does the inverse). */
private class Edit(val pageId: String, val added: List<WbStroke>, val removed: List<WbStroke>)

private class PageHistory {
    val undo = ArrayDeque<Edit>()
    val redo = ArrayDeque<Edit>()
}

/** What is on the screen when that isn't the note that is active in the database. */
private data class View(val notebookId: String, val noteId: String, val problemId: String? = null, val pageIndex: Int? = null)

class DesktopWhiteboardViewModel(root: Path = DesktopWhiteboardStore.DEFAULT_ROOT) {
    val store = DesktopWhiteboardStore(root)

    var manifest by mutableStateOf(NotebookManifest())
        private set
    var document by mutableStateOf(WbDocument())
        private set

    /** The items of the open note, or only the open problem. */
    var items by mutableStateOf<List<Item>>(emptyList())
        private set
    var activeSource by mutableStateOf(NotebookSource.LOCAL)
        private set
    var deviceLabel by mutableStateOf("")
        private set
    var syncState by mutableStateOf<SyncConnectionState>(SyncConnectionState.Disconnected())
        private set
    var remoteStrokes by mutableStateOf<Map<String, RemoteStroke>>(emptyMap())
        private set
    var internetSyncUiState by mutableStateOf(InternetSyncUiState())
        private set

    var tool by mutableStateOf(WbTool.PEN)
    var swatchIndex by mutableIntStateOf(0)
    var sizeIndex by mutableIntStateOf(1)
    var isDark by mutableStateOf(true)
    var adbStatus by mutableStateOf<String?>(null)
        private set
    var isRunningAdb by mutableStateOf(false)
        private set
    var qalcError by mutableStateOf<String?>(null)
        private set
    var pdfSyncStatus by mutableStateOf<String?>(null)
        private set
    var networkError by mutableStateOf<String?>(null)
        private set

    /** Set while looking at a problem or at the notes of the tablet, which must not change the database. */
    private var view by mutableStateOf<View?>(null)

    fun dismissQalcError() {
        qalcError = null
    }

    fun dismissNetworkError() {
        networkError = null
    }

    fun dismissPdfSyncStatus() {
        pdfSyncStatus = null
    }

    val lanUrls = lanSyncUrls()
    val qr = lanUrls.firstOrNull()?.let(::qrMatrix)

    private val histories = HashMap<String, PageHistory>()
    private var historyTick by mutableIntStateOf(0)

    private val pdfsDir = root.resolve("pdfs").toFile()
    private val inFlightPdfRequests = HashSet<String>()

    /** The network that the tablet connects to. It is only there while the tablet is mirrored. */
    private var wifi: Wifi? = null

    private inner class Wifi {
        val server = DesktopSyncServer(
            onDatabase = { _, name, bytes ->
                var failure: Exception? = null
                SwingUtilities.invokeAndWait {
                    if (wifi !== this) return@invokeAndWait // The user has just left.
                    try {
                        store.replaceMirror(name, bytes)
                        onMirrorLoaded(name)
                    } catch (e: UnsupportedDatabaseException) {
                        failure = e
                    } catch (e: Exception) {
                        failure = IllegalStateException("The notes from \"$name\" can't be read: ${e.message}", e)
                    }
                }
                failure?.let { throw it }
            },
            onSyncMessage = { msg -> SwingUtilities.invokeLater { if (wifi === this) onRemoteMessage(msg) } },
            onState = { st ->
                SwingUtilities.invokeLater {
                    if (wifi !== this) return@invokeLater
                    syncState = st
                    if (st is SyncConnectionState.Disconnected) {
                        inFlightPdfRequests.clear()
                    }
                }
            },
        )

        private val pdfHttpServer = PdfHttpServer(
            pdfsDir = pdfsDir,
            onPdfTransferStarted = {
                SwingUtilities.invokeLater { pdfSyncStatus = "Syncing source..." }
            },
            onPdfReceived = { sha256 ->
                SwingUtilities.invokeLater {
                    inFlightPdfRequests.remove(sha256)
                    pdfSyncStatus = "Source synced"
                }
            },
        )

        private val beacon = LanDiscoveryBeacon()

        fun open() {
            server.start()
            try {
                pdfHttpServer.start()
                beacon.start()
            } catch (e: IOException) {
                networkError = "Another program uses the network port of 2Sigma, so your tablet can't connect. (${e.message})"
            }
        }

        fun close() {
            beacon.stop()
            pdfHttpServer.stop()
            server.stop(200)
        }
    }

    private val internetSyncClient: InternetSyncClient = InternetSyncClient(
        store = store,
        rootDir = root,
        onStatusChanged = { snapshot ->
            SwingUtilities.invokeLater { applyInternetStatus(snapshot) }
        },
        onMirrorUpdated = {
            SwingUtilities.invokeLater {
                val cfg = internetSyncClient.config
                if (cfg != null) {
                    deviceLabel = cfg.writerDeviceName.ifBlank { cfg.writerDeviceId.ifBlank { "Remote Writer" } }
                    if (activeSource == NotebookSource.INTERNET) reload() else if (mode == NotebookSource.INTERNET) show(NotebookSource.INTERNET)
                }
            }
        },
    )

    val internetSyncConfig: InternetSyncConfig?
        get() = internetSyncClient.config

    /** The tablet writes, and this computer reads. */
    val isActiveSourceReadOnly: Boolean get() = activeSource != NotebookSource.LOCAL

    /** Problems are solved on the tablet too. */
    val isReadOnly: Boolean
        get() = isActiveSourceReadOnly || activeProblemId != null

    /** What the notes on the screen are, for the reader. */
    val sourceLabel: String
        get() = when (mode) {
            NotebookSource.MIRROR -> if (syncState is SyncConnectionState.Connected) "Following ${deviceLabel.ifBlank { "your tablet" }}" else "Waiting for your tablet"
            NotebookSource.INTERNET -> if (internetSyncUiState.isConnected) "From the internet" else "From the internet, offline"
            else -> "Only for reading"
        }

    val effectiveSyncState: SyncConnectionState
        get() = when {
            syncState !is SyncConnectionState.Disconnected -> syncState
            internetSyncUiState.isConnected -> SyncConnectionState.Connected(
                url = internetSyncUiState.serverUrl,
                peerName = "Cloud · ${internetSyncUiState.role}",
            )
            else -> syncState
        }

    val activeNotebookId: String get() = view?.notebookId ?: manifest.activeNotebookId
    val activeNoteId: String get() = view?.noteId ?: manifest.activeNoteId
    val activeProblemId: String? get() = view?.problemId

    val activeNotebook: Notebook? get() = manifest.notebooks.firstOrNull { it.id == activeNotebookId }

    /** Where the PDF is once it has come from the tablet or the server. */
    fun sourceFile(sha256: String): File = File(pdfsDir, "$sha256.pdf")

    /** The note or problem whose pages are on the screen. */
    val activeDocId: String get() = activeProblemId ?: activeNoteId

    val activePageIndex get() = document.activePage
    val activePage: WbPage get() = document.pages[document.activePage]

    val title: String
        get() {
            val nb = manifest.notebooks.firstOrNull { it.id == activeNotebookId } ?: return "Empty Mirror"
            val note = nb.notes.firstOrNull { it.id == activeNoteId } ?: return nb.name
            val problem = nb.problems.firstOrNull { it.id == activeProblemId }
            return "${nb.name} / ${problem?.title ?: note.name}"
        }

    val canUndo: Boolean get() = !isReadOnly && historyTick >= 0 && histories[activePage.id]?.undo?.isNotEmpty() == true
    val canRedo: Boolean get() = !isReadOnly && historyTick >= 0 && histories[activePage.id]?.redo?.isNotEmpty() == true

    init {
        store.device?.let { deviceLabel = store.deviceLabel }
        reload()
    }

    /** What the user chose at the start. Null while they are asked. Never two at once: they would undo each other. */
    var mode by mutableStateOf<NotebookSource?>(null)
        private set

    /** False until there are notes, for example before the tablet connects for the first time. */
    val isShown: Boolean get() = mode != null && mode == activeSource

    fun choose(source: NotebookSource) {
        leave()
        mode = source
        when (source) {
            NotebookSource.LOCAL -> show(source)
            NotebookSource.MIRROR -> {
                if (store.openMirror() != null) show(source)
                wifi = Wifi().also { it.open() }
            }
            NotebookSource.INTERNET -> internetSyncClient.config?.let { cfg ->
                internetSyncUiState = buildInternetUiState(
                    config = cfg,
                    sseConnected = false,
                    statusText = "Connecting...",
                    error = null,
                    devices = emptyList(),
                )
                if (store.openDevice(cfg.vaultId, cfg.writerDeviceName) != null) show(source)
                internetSyncClient.startIfPaired()
            }
        }
    }

    /** Back to the question at the start. */
    fun leave() {
        closeNetwork()
        mode = null
        syncState = SyncConnectionState.Disconnected()
        networkError = null
        place = null
        moved = null
        show(NotebookSource.LOCAL)
    }

    fun shutdown() = closeNetwork()

    private fun closeNetwork() {
        internetSyncClient.stop()
        wifi?.let { open ->
            wifi = null
            open.close()
        }
    }

    // ---- internet sync actions --------------------------------------------------------------

    private fun applyInternetStatus(snapshot: InternetSyncStatusSnapshot) {
        internetSyncUiState = buildInternetUiState(
            config = snapshot.config,
            sseConnected = snapshot.sseConnected,
            statusText = snapshot.statusText,
            error = snapshot.error,
            devices = snapshot.devices,
            keepInvite = true,
        )
    }

    private fun buildInternetUiState(
        config: InternetSyncConfig?,
        sseConnected: Boolean,
        statusText: String,
        error: String?,
        devices: List<DeviceInfo>,
        isBusy: Boolean = false,
        keepInvite: Boolean = false,
    ): InternetSyncUiState {
        val current = internetSyncUiState
        return InternetSyncUiState(
            paired = config != null,
            role = config?.role?.name ?: "Not Paired",
            writerEpoch = config?.writerEpoch ?: 0L,
            serverUrl = config?.serverOrigin.orEmpty(),
            statusText = statusText,
            isConnected = sseConnected,
            isBusy = isBusy,
            error = error,
            selfDeviceId = config?.deviceId.orEmpty(),
            activeInviteCode = if (keepInvite && config != null) current.activeInviteCode else null,
            activeInviteQr = if (keepInvite && config != null) current.activeInviteQr else null,
            devices = devices.filter { it.revokedAt == 0L }.map { d ->
                InternetSyncDeviceItem(
                    deviceId = d.deviceId,
                    deviceName = d.deviceName,
                    role = d.role.name,
                    lastSeenLabel = formatTimestamp(d.lastSeenAt),
                    isSelf = d.deviceId == config?.deviceId,
                )
            },
        )
    }

    fun unbindInternetSync() {
        internetSyncClient.unpair()
        internetSyncUiState = InternetSyncUiState()
        leave()
    }

    fun pairInternetSync(token: String) {
        internetSyncUiState = internetSyncUiState.copy(isBusy = true, error = null)
        thread(isDaemon = true, name = "wb2-internet-pair") {
            try {
                val cfg = internetSyncClient.pairWithToken(token)
                val devices = runCatching { internetSyncClient.listDevices().devices }.getOrDefault(emptyList())
                internetSyncClient.startSseLoop()
                SwingUtilities.invokeLater {
                    deviceLabel = cfg.writerDeviceName.ifBlank { cfg.writerDeviceId.ifBlank { "Remote Writer" } }
                    if (mode == NotebookSource.INTERNET && store.device != null) show(NotebookSource.INTERNET)
                    internetSyncUiState = buildInternetUiState(
                        config = internetSyncClient.config,
                        sseConnected = true,
                        statusText = "Paired (${cfg.role.name})",
                        error = null,
                        devices = devices,
                    )
                }
            } catch (e: Exception) {
                SwingUtilities.invokeLater {
                    internetSyncUiState = internetSyncUiState.copy(
                        isBusy = false,
                        error = e.message ?: e.toString(),
                    )
                }
            }
        }
    }

    fun createInternetSyncInvite() {
        internetSyncUiState = internetSyncUiState.copy(isBusy = true, error = null)
        thread(isDaemon = true, name = "wb2-internet-invite") {
            try {
                val code = internetSyncClient.createInvite(role = DeviceRole.READER)
                val matrix = qrMatrix(code)
                SwingUtilities.invokeLater {
                    internetSyncUiState = internetSyncUiState.copy(
                        isBusy = false,
                        error = null,
                        activeInviteCode = code,
                        activeInviteQr = matrix,
                    )
                }
            } catch (e: Exception) {
                SwingUtilities.invokeLater {
                    internetSyncUiState = internetSyncUiState.copy(
                        isBusy = false,
                        error = e.message ?: e.toString(),
                    )
                }
            }
        }
    }

    fun refreshInternetSyncDevices() {
        internetSyncUiState = internetSyncUiState.copy(isBusy = true, error = null)
        thread(isDaemon = true, name = "wb2-internet-devices") {
            try {
                val resp = internetSyncClient.listDevices()
                SwingUtilities.invokeLater {
                    internetSyncUiState = buildInternetUiState(
                        config = internetSyncClient.config,
                        sseConnected = internetSyncUiState.isConnected,
                        statusText = internetSyncUiState.statusText,
                        error = null,
                        devices = resp.devices,
                        keepInvite = true,
                    )
                }
            } catch (e: Exception) {
                SwingUtilities.invokeLater {
                    internetSyncUiState = internetSyncUiState.copy(
                        isBusy = false,
                        error = e.message ?: e.toString(),
                    )
                }
            }
        }
    }

    fun syncInternetNow() {
        internetSyncUiState = internetSyncUiState.copy(isBusy = true, error = null)
        thread(isDaemon = true, name = "wb2-internet-pull") {
            try {
                internetSyncClient.pullOnce(downloadBaselineIfMissing = true)
                val devices = runCatching { internetSyncClient.listDevices().devices }.getOrDefault(emptyList())
                SwingUtilities.invokeLater {
                    if (activeSource == NotebookSource.INTERNET) reload()
                    internetSyncUiState = buildInternetUiState(
                        config = internetSyncClient.config,
                        sseConnected = internetSyncUiState.isConnected,
                        statusText = "Synced · seq ${internetSyncClient.config?.lastSeq ?: 0L}",
                        error = null,
                        devices = devices,
                        keepInvite = true,
                    )
                }
            } catch (e: Exception) {
                SwingUtilities.invokeLater {
                    internetSyncUiState = internetSyncUiState.copy(
                        isBusy = false,
                        error = e.message ?: e.toString(),
                    )
                }
            }
        }
    }

    fun revokeInternetSyncDevice(deviceId: String) {
        internetSyncUiState = internetSyncUiState.copy(isBusy = true, error = null)
        thread(isDaemon = true, name = "wb2-internet-revoke") {
            try {
                internetSyncClient.revokeDevice(deviceId)
                val devices = internetSyncClient.listDevices().devices
                SwingUtilities.invokeLater {
                    internetSyncUiState = buildInternetUiState(
                        config = internetSyncClient.config,
                        sseConnected = internetSyncUiState.isConnected,
                        statusText = internetSyncUiState.statusText,
                        error = null,
                        devices = devices,
                        keepInvite = true,
                    )
                }
            } catch (e: Exception) {
                SwingUtilities.invokeLater {
                    internetSyncUiState = internetSyncUiState.copy(
                        isBusy = false,
                        error = e.message ?: e.toString(),
                    )
                }
            }
        }
    }

    fun handoffInternetSyncWriter(targetDeviceId: String) {
        internetSyncUiState = internetSyncUiState.copy(isBusy = true, error = null)
        thread(isDaemon = true, name = "wb2-internet-handoff") {
            try {
                val cfg = internetSyncClient.config ?: error("Not paired")
                if (cfg.role == DeviceRole.WRITER) {
                    internetSyncClient.handoffWriter(targetDeviceId)
                } else {
                    internetSyncClient.promoteWriter(targetDeviceId, force = false)
                }
                val devices = internetSyncClient.listDevices().devices
                SwingUtilities.invokeLater {
                    internetSyncUiState = buildInternetUiState(
                        config = internetSyncClient.config,
                        sseConnected = internetSyncUiState.isConnected,
                        statusText = "Epoch ${internetSyncClient.config?.writerEpoch ?: 0L}",
                        error = null,
                        devices = devices,
                        keepInvite = true,
                    )
                }
            } catch (e: Exception) {
                SwingUtilities.invokeLater {
                    internetSyncUiState = internetSyncUiState.copy(
                        isBusy = false,
                        error = e.message ?: e.toString(),
                    )
                }
            }
        }
    }

    fun promoteInternetSyncWriter(targetDeviceId: String, force: Boolean) {
        internetSyncUiState = internetSyncUiState.copy(isBusy = true, error = null)
        thread(isDaemon = true, name = "wb2-internet-promote") {
            try {
                internetSyncClient.promoteWriter(targetDeviceId, force = force)
                val devices = internetSyncClient.listDevices().devices
                SwingUtilities.invokeLater {
                    internetSyncUiState = buildInternetUiState(
                        config = internetSyncClient.config,
                        sseConnected = internetSyncUiState.isConnected,
                        statusText = "Promoted · epoch ${internetSyncClient.config?.writerEpoch ?: 0L}",
                        error = null,
                        devices = devices,
                        keepInvite = true,
                    )
                }
            } catch (e: Exception) {
                SwingUtilities.invokeLater {
                    internetSyncUiState = internetSyncUiState.copy(
                        isBusy = false,
                        error = e.message ?: e.toString(),
                    )
                }
            }
        }
    }

    // ---- loading ----------------------------------------------------------------------------

    private fun db(source: NotebookSource): WorkspaceDb = when (source) {
        NotebookSource.LOCAL -> store.local
        NotebookSource.MIRROR -> store.mirror!!
        NotebookSource.INTERNET -> store.device!!
    }

    private fun reload() {
        val loaded = store.active.manifest()
        manifest = loaded
        activeSource = store.activeSource
        val shown = view ?: View(loaded.activeNotebookId, loaded.activeNoteId)
        val note = loaded.notebooks.flatMap { it.notes }.firstOrNull { it.id == shown.noteId }
        view = when {
            note == null -> null
            // The problem was deleted.
            shown.problemId != null && loaded.notebooks.none { nb -> nb.problems.any { it.id == shown.problemId } } -> View(note.notebookId, note.id).takeIf { isActiveSourceReadOnly }
            else -> shown.copy(notebookId = note.notebookId).takeIf { isActiveSourceReadOnly || it.problemId != null }
        }
        val doc = store.active.document(activeDocId) ?: WbDocument()
        document = doc.copy(activePage = (view?.pageIndex ?: doc.activePage).coerceIn(0, doc.pages.lastIndex))
        view = view?.copy(pageIndex = document.activePage)
        items = store.active.items(activeNoteId, activeProblemId)
        histories.clear()
        historyTick++
        remoteStrokes = emptyMap()
    }

    /** Ink changes what the notebooks say about problems, but isn't worth reading them all for each stroke. */
    fun refreshNotebooks() {
        manifest = store.active.manifest()
    }

    /** Its database must be open. */
    internal fun show(source: NotebookSource) {
        store.activeSource = source
        view = null
        reload()
    }

    fun selectNote(notebookId: String, noteId: String) {
        if (isActiveSourceReadOnly) {
            view = View(notebookId, noteId)
            reload()
            return
        }
        view = null
        store.active.apply(WbOpPayload.SetActiveState(activeNotebookId = notebookId, activeNoteId = noteId))
        reload()
    }

    fun selectProblem(notebookId: String, problem: ItemMeta) = selectProblem(notebookId, problem.id)

    fun selectProblem(notebookId: String, problemId: String) {
        val note = manifest.notebooks.firstOrNull { it.id == notebookId }?.noteFor(problemId, activeNoteId) ?: return
        view = View(notebookId, note.id, problemId)
        reload()
    }

    // ---- notebooks --------------------------------------------------------------------------

    fun createNotebook(name: String, color: String, workDir: String = "") {
        if (isActiveSourceReadOnly) return
        val nbId = WorkspaceDb.newId("nb")
        val noteId = WorkspaceDb.newId("note")
        val trimmed = workDir.trim()
        store.active.createNotebook(nbId, name, color, trimmed)
        store.active.createNote(noteId, nbId, DEFAULT_NOTE_NAME)
        selectNote(nbId, noteId)
    }

    fun setNotebookPath(notebookId: String, workDir: String) {
        if (isActiveSourceReadOnly) return
        val trimmed = workDir.trim()
        store.active.setNotebookPath(notebookId, trimmed)
        manifest = store.active.manifest()
    }

    fun createNote(notebookId: String, name: String, type: NoteType) {
        if (isActiveSourceReadOnly) return
        val noteId = WorkspaceDb.newId("note")
        store.active.createNote(noteId, notebookId, name, type)
        selectNote(notebookId, noteId)
    }

    fun deleteNotebook(notebookId: String) {
        if (isActiveSourceReadOnly) return
        store.active.apply(WbOpPayload.DeleteNotebook(notebookId, now()))
        store.active.seedIfEmpty()
        reload()
    }

    fun deleteNote(notebookId: String, noteId: String) {
        if (isActiveSourceReadOnly) return
        store.active.apply(WbOpPayload.DeleteNote(noteId, now()))
        reload()
    }

    // ---- PDFs ---------------------------------------------------------------------------------

    /** The PDFs of the tablet are added there. */
    val canChangeSources: Boolean get() = activeSource == NotebookSource.LOCAL

    var isImportingSource by mutableStateOf(false)
        private set
    var sourceError by mutableStateOf<String?>(null)
        private set

    fun dismissSourceError() {
        sourceError = null
    }

    fun addSources(notebookId: String, files: List<File>) {
        if (!canChangeSources || isImportingSource || files.isEmpty()) return
        isImportingSource = true
        sourceError = null
        thread(isDaemon = true, name = "pdf-import") {
            val unreadable = mutableListOf<String>()
            val sources = files.mapNotNull { file ->
                try {
                    importPdf(file, pdfsDir)
                } catch (_: Exception) {
                    unreadable += file.name
                    null
                }
            }
            SwingUtilities.invokeLater {
                isImportingSource = false
                attachSources(notebookId, sources)
                if (unreadable.isNotEmpty()) sourceError = "Can't be read as a PDF: ${unreadable.joinToString()}"
            }
        }
    }

    /** The user may look at the tablet's notebooks by now, so this doesn't use the active store. */
    internal fun attachSources(notebookId: String, sources: List<Source>) {
        val notebook = store.local.manifest().notebooks.firstOrNull { it.id == notebookId } ?: return
        val known = notebook.sources.map { it.sha256 }.toSet()
        val firstOrder = (notebook.sources.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val added = sources.distinctBy { it.sha256 }.filter { it.sha256 !in known }
        store.local.apply(
            *added.mapIndexed { i, source -> WbOpPayload.UpsertSource(notebookId, source.copy(sortOrder = firstOrder + i)) }.toTypedArray(),
        )
        refreshNotebooks()
    }

    /** The PDF stays on the disk, since another notebook or the tablet may have the same one. */
    fun removeSource(notebookId: String, sha256: String) {
        if (!canChangeSources) return
        store.local.apply(WbOpPayload.DeleteSource(notebookId, sha256, now()))
        refreshNotebooks()
    }

    /** The one that the Book button opens. */
    fun setActiveBook(notebookId: String, sha256: String) {
        if (!canChangeSources) return
        store.local.apply(WbOpPayload.SetActiveSource(notebookId, sha256, now()))
        refreshNotebooks()
    }

    fun saveBookPage(notebookId: String, sha256: String, page: Int) {
        if (!canChangeSources) return
        val source = store.local.manifest().notebooks.firstOrNull { it.id == notebookId }?.sources?.firstOrNull { it.sha256 == sha256 } ?: return
        store.local.apply(WbOpPayload.UpdateSourceProgress(notebookId, sha256, page, source.recentPages))
    }

    /** A mirrored tablet restores its own pages: the Wi-Fi sync has no message for it. */
    val canRestorePages: Boolean get() = activeSource == NotebookSource.LOCAL

    fun deletedPages(docId: String): List<DeletedPage> = store.active.deletedPages(docId)

    fun restorePage(pageId: String) {
        if (!canRestorePages) return
        store.active.apply(WbOpPayload.RestorePage(pageId))
        reload()
    }

    // ---- page / stroke operations (shared by UI + remote messages) ---------------------------

    private fun viewing(source: NotebookSource, docId: String) =
        activeSource == source && activeDocId == docId

    private fun updatePage(index: Int, transform: (WbPage) -> WbPage) {
        document = document.copy(pages = document.pages.mapIndexed { i, p -> if (i == index) transform(p) else p })
    }

    /**
     * Changes one page in the database, and with [show] on the screen when it is there. A tablet can name
     * a note or problem that it made after it sent its database. Those come with its next database.
     */
    private fun changePage(
        source: NotebookSource,
        docId: String,
        pageIndex: Int,
        op: (pageId: String) -> WbOpPayload,
        show: (WbPage) -> WbPage,
    ) {
        val db = db(source)
        val pageId = db.pageId(docId, pageIndex) ?: return
        db.apply(op(pageId), touch(docId))
        if (viewing(source, docId)) updatePage(pageIndex, show)
    }

    private fun touch(docId: String) = WbOpPayload.SetActiveState(docId = docId, workedAt = now())

    private fun now() = System.currentTimeMillis()

    private fun applyAddStrokes(source: NotebookSource, docId: String, pageIndex: Int, strokes: List<WbStroke>) =
        changePage(source, docId, pageIndex, { WbOpPayload.AddStrokes(it, strokes) }) { it.copy(strokes = it.strokes + strokes) }

    private fun applyEraseStrokes(source: NotebookSource, docId: String, pageIndex: Int, ids: Set<String>) =
        changePage(source, docId, pageIndex, { WbOpPayload.EraseStrokes(it, ids.toList(), now()) }) { p ->
            p.copy(strokes = p.strokes.filter { it.id !in ids })
        }

    private fun applyAddPage(source: NotebookSource, docId: String, pageId: String, background: WbPaperTemplate) {
        val db = db(source)
        val index = db.document(docId)?.pages?.size ?: return
        val isProblem = db.isProblem(docId)
        db.apply(
            WbOpPayload.UpsertPage(
                pageId, index, noteId = docId.takeIf { !isProblem }, problemId = docId.takeIf { isProblem }, background = background,
            ),
            touch(docId),
        )
        if (viewing(source, docId)) document = document.copy(pages = document.pages + WbPage(pageId, background))
        if (activeSource == source) manifest = db.manifest()
    }

    private fun applyDeletePage(source: NotebookSource, docId: String, pageIndex: Int) {
        val db = db(source)
        val pageId = db.pageId(docId, pageIndex) ?: return
        db.apply(WbOpPayload.DeletePage(pageId, now()), touch(docId))
        if (viewing(source, docId)) {
            val pages = document.pages.filterIndexed { i, _ -> i != pageIndex }.ifEmpty { listOf(WbPage()) }
            document = document.copy(pages = pages, activePage = document.activePage.coerceAtMost(pages.lastIndex))
            if (view == null) db.apply(WbOpPayload.SetActiveState(docId = docId, activePage = document.activePage))
            view = view?.copy(pageIndex = document.activePage)
        }
        if (activeSource == source) manifest = db.manifest()
    }

    private fun applyClearPage(source: NotebookSource, docId: String, pageIndex: Int) =
        changePage(source, docId, pageIndex, { WbOpPayload.ClearPage(it, now()) }) {
            it.copy(strokes = emptyList(), images = emptyList())
        }

    private fun applyAddImage(source: NotebookSource, docId: String, pageIndex: Int, image: WbImage) {
        val order = db(source).document(docId)?.pages?.getOrNull(pageIndex)?.images?.size ?: return
        changePage(source, docId, pageIndex, { WbOpPayload.UpsertPageImage(it, image, order) }) { p ->
            p.copy(images = p.images.filter { it.id != image.id } + image)
        }
    }

    private fun applyUpdateImage(source: NotebookSource, msg: SyncMessage.UpdateImage) = changePage(
        source, msg.docId, msg.pageIndex,
        { WbOpPayload.UpdatePageImage(it, msg.imageId, msg.x, msg.y, msg.width, msg.height) },
    ) { p ->
        p.copy(
            images = p.images.map {
                if (it.id == msg.imageId) it.copy(x = msg.x, y = msg.y, width = msg.width, height = msg.height) else it
            },
        )
    }

    private fun applyDeleteImage(source: NotebookSource, docId: String, pageIndex: Int, imageId: String) =
        changePage(source, docId, pageIndex, { WbOpPayload.DeletePageImage(it, imageId, now()) }) { p ->
            p.copy(images = p.images.filter { it.id != imageId })
        }

    /** All pages of a note or problem have the same paper. */
    private fun applySetBackground(source: NotebookSource, docId: String, bg: WbPaperTemplate) {
        val db = db(source)
        val pages = db.document(docId)?.pages ?: return
        val isProblem = db.isProblem(docId)
        db.apply(
            *pages.mapIndexed { i, page ->
                WbOpPayload.UpsertPage(
                    page.id, i,
                    noteId = docId.takeIf { !isProblem },
                    problemId = docId.takeIf { isProblem },
                    background = bg,
                )
            }.toTypedArray(),
            touch(docId),
        )
        if (viewing(source, docId)) document = document.copy(pages = document.pages.map { it.copy(background = bg) })
    }

    private fun applySelectPage(source: NotebookSource, docId: String, pageIndex: Int) {
        db(source).apply(WbOpPayload.SetActiveState(docId = docId, activePage = pageIndex))
        // Someone reading a problem here keeps their place.
        if (viewing(source, docId) && view == null && pageIndex in document.pages.indices) {
            document = document.copy(activePage = pageIndex)
        }
    }

    private fun record(edit: Edit) {
        val h = histories.getOrPut(edit.pageId) { PageHistory() }
        h.undo.addLast(edit)
        h.redo.clear()
        historyTick++
    }

    // ---- UI actions -------------------------------------------------------------------------

    fun commitStroke(pageIndex: Int, stroke: WbStroke) {
        if (isReadOnly) return
        val page = document.pages[pageIndex]
        applyAddStrokes(activeSource, activeDocId, pageIndex, listOf(stroke))
        record(Edit(page.id, listOf(stroke), emptyList()))
    }

    fun eraseStrokes(pageIndex: Int, ids: Set<String>) {
        if (isReadOnly) return
        val page = document.pages[pageIndex]
        val removed = page.strokes.filter { it.id in ids }
        applyEraseStrokes(activeSource, activeDocId, pageIndex, ids)
        record(Edit(page.id, emptyList(), removed))
    }

    private fun applyEdit(edit: Edit, forward: Boolean) {
        val pageIndex = document.pages.indexOfFirst { it.id == edit.pageId }
        val toAdd = if (forward) edit.added else edit.removed
        val toRemove = if (forward) edit.removed else edit.added
        if (toRemove.isNotEmpty()) {
            val ids = toRemove.map { it.id }.toSet()
            applyEraseStrokes(activeSource, activeDocId, pageIndex, ids)
        }
        if (toAdd.isNotEmpty()) {
            applyAddStrokes(activeSource, activeDocId, pageIndex, toAdd)
        }
    }

    fun undo() {
        if (isReadOnly) return
        val h = histories[activePage.id] ?: return
        val edit = h.undo.removeLastOrNull() ?: return
        applyEdit(edit, forward = false)
        h.redo.addLast(edit)
        historyTick++
    }

    fun redo() {
        if (isReadOnly) return
        val h = histories[activePage.id] ?: return
        val edit = h.redo.removeLastOrNull() ?: return
        applyEdit(edit, forward = true)
        h.undo.addLast(edit)
        historyTick++
    }

    fun addPage() {
        if (isReadOnly) return
        val pageId = newPageId()
        val bg = activePage.background
        applyAddPage(activeSource, activeDocId, pageId, bg)
        setActivePage(document.pages.lastIndex)
    }

    fun deleteActivePage() {
        if (isReadOnly || document.pages.size == 1) return
        val i = activePageIndex
        histories.remove(activePage.id)
        applyDeletePage(activeSource, activeDocId, i)
        historyTick++
    }

    fun setActivePage(index: Int) {
        val i = index.coerceIn(0, document.pages.lastIndex)
        if (i == document.activePage) return
        val shown = view
        if (shown != null) {
            view = shown.copy(pageIndex = i)
            document = document.copy(activePage = i)
            return
        }
        applySelectPage(activeSource, activeDocId, i)
    }

    fun cyclePaper() {
        if (isReadOnly) return
        val bg = activePage.background.next()
        applySetBackground(activeSource, activeDocId, bg)
    }

    val strokeColorHex: String get() = INK_PALETTE[swatchIndex].hexFor(!isDark)
    val strokeSize: Float get() = INK_SIZES[sizeIndex].size

    fun runAdb() {
        isRunningAdb = true
        thread {
            adbStatus = runCatching(::runAdbReverse).getOrElse { it.message ?: it.toString() }
            isRunningAdb = false
        }
    }

    // ---- sync callbacks (WebSocket thread) --------------------------------------------------

    /** Where the tablet is. */
    private var place: SyncMessage.Place? = null

    /** Set when the tablet shows something else over its page, for the window to do the same. */
    var moved by mutableStateOf<SyncMessage.Place?>(null)
        private set

    /** The latest changes of ink with their time, see [onMirrorLoaded]. */
    private val latestInk = ArrayDeque<Pair<Long, SyncMessage>>()

    internal fun onMirrorLoaded(deviceName: String) {
        deviceLabel = deviceName
        // The tablet reads its database a moment before it sends it. What was written in between came already.
        latestInk.removeAll { (at, _) -> at < now() - INK_KEPT_MS }
        latestInk.forEach { (_, ink) -> applyInk(ink) }
        store.activeSource = NotebookSource.MIRROR
        view = null
        reload()
        place?.let(::goTo)
        inFlightPdfRequests.clear()
        requestMissingSources()
    }

    /** The user can look around here, until the tablet moves on. */
    private fun follow(next: SyncMessage.Place) {
        val before = place
        place = next
        if (activeSource != NotebookSource.MIRROR) return
        goTo(next)
        fun over(place: SyncMessage.Place?) = place?.copy(notebookId = "", noteId = "", problemId = null, pageIndex = 0)
        if (over(before) != over(next)) moved = next
    }

    private fun goTo(place: SyncMessage.Place) {
        if (view == null || activeNoteId != place.noteId || activeProblemId != place.problemId) {
            view = View(place.notebookId, place.noteId, place.problemId, place.pageIndex)
            reload()
        } else {
            setActivePage(place.pageIndex)
        }
    }

    private fun applyInk(msg: SyncMessage) = when (msg) {
        is SyncMessage.AddStrokes -> applyAddStrokes(NotebookSource.MIRROR, msg.docId, msg.pageIndex, msg.strokes.map(SyncStroke::toWbStroke))
        is SyncMessage.EraseStrokes -> applyEraseStrokes(NotebookSource.MIRROR, msg.docId, msg.pageIndex, msg.strokeIds.toSet())
        else -> Unit
    }

    private fun keepInk(msg: SyncMessage) {
        val now = now()
        latestInk.addLast(now to msg)
        while (latestInk.first().first < now - INK_KEPT_MS) latestInk.removeFirst()
    }

    private fun requestMissingSources() {
        val deviceDb = store.mirror ?: return
        pdfsDir.mkdirs()
        val m = deviceDb.manifest()
        val notebooks = m.notebooks.sortedByDescending { it.id == m.activeNotebookId }
        for (nb in notebooks) {
            val activeSha = nb.activeSource?.sha256
            val orderedSources = nb.sources.sortedByDescending { it.sha256 == activeSha }
            for (src in orderedSources) {
                val sha = src.sha256
                if (sha.isBlank()) continue
                val target = File(pdfsDir, "$sha.pdf")
                if (!target.exists() && sha !in inFlightPdfRequests) {
                    inFlightPdfRequests.add(sha)
                    wifi?.server?.sendToTablet(SyncMessage.RequestSource(nb.id, sha))
                }
            }
        }
    }

    internal fun onRemoteMessage(msg: SyncMessage) {
        val src = NotebookSource.MIRROR
        val device = store.mirror ?: return
        when (msg) {
            is SyncMessage.Place -> follow(msg)
            is SyncMessage.SelectNote -> {
                device.apply(WbOpPayload.SetActiveState(activeNotebookId = msg.notebookId, activeNoteId = msg.noteId))
                if (activeSource == src && view == null) reload()
            }
            is SyncMessage.StrokeBegin -> {
                remoteStrokes = remoteStrokes + (
                    msg.strokeId to RemoteStroke(
                        msg.docId, msg.pageIndex, msg.tool, msg.color, msg.size, listOf(msg.point.toWbPoint()),
                    )
                    )
                // Someone who looked around here wants to see what is written now.
                place?.takeIf { activeSource == src && it.docId == msg.docId }?.let { goTo(it.copy(pageIndex = msg.pageIndex)) }
            }
            is SyncMessage.StrokePoints -> remoteStrokes[msg.strokeId]?.let { s ->
                remoteStrokes = remoteStrokes + (msg.strokeId to s.copy(points = s.points + msg.points.map(SyncPoint::toWbPoint)))
            }
            is SyncMessage.AddStrokes -> {
                applyInk(msg)
                keepInk(msg)
                remoteStrokes = remoteStrokes.filterKeys { it !in msg.strokes.map(SyncStroke::id) }
            }
            is SyncMessage.EraseStrokes -> {
                applyInk(msg)
                keepInk(msg)
            }
            is SyncMessage.AddPage -> applyAddPage(src, msg.docId, msg.pageId, msg.background)
            is SyncMessage.DeletePage -> applyDeletePage(src, msg.docId, msg.pageIndex)
            is SyncMessage.SelectPage -> applySelectPage(src, msg.docId, msg.pageIndex)
            is SyncMessage.ClearPage -> applyClearPage(src, msg.docId, msg.pageIndex)
            is SyncMessage.SetBackground -> applySetBackground(src, msg.docId, msg.background)
            is SyncMessage.SetNotebookPath -> {
                device.setNotebookPath(msg.notebookId, msg.workDir)
                if (activeSource == src) manifest = device.manifest()
            }
            is SyncMessage.AddImage -> applyAddImage(src, msg.docId, msg.pageIndex, msg.image)
            is SyncMessage.UpdateImage -> applyUpdateImage(src, msg)
            is SyncMessage.DeleteImage -> applyDeleteImage(src, msg.docId, msg.pageIndex, msg.imageId)
            is SyncMessage.SyncNotebookSources -> {
                device.setNotebookSources(msg.notebookId, msg.sources, msg.activeSourceSha256)
                if (activeSource == src) manifest = device.manifest()
                requestMissingSources()
            }
            is SyncMessage.SetTheme -> isDark = msg.theme == "dark"
            is SyncMessage.OpenQalc -> {
                val notebooks = device.manifest().notebooks
                val matched = notebooks.firstOrNull { it.name == msg.notebookName }
                val resolvedPath = msg.notebookPath.ifBlank {
                    (matched ?: notebooks.firstOrNull { it.id == activeNotebookId })?.workDir.orEmpty()
                }
                val error = QalcLauncher.open(deviceLabel, msg.notebookName, msg.noteName, msg.pageIndex, resolvedPath)
                if (error != null) {
                    qalcError = error
                    wifi?.server?.sendToTablet(SyncMessage.QalcError(error))
                } else {
                    qalcError = null
                }
            }
            // Changes of notebooks, notes and items arrive with the next full database presync.
            else -> Unit
        }
    }

    companion object {
        private const val INK_KEPT_MS = 5_000L
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())

        private fun formatTimestamp(epochMs: Long): String =
            if (epochMs <= 0L) "never" else TIME_FMT.format(Instant.ofEpochMilli(epochMs))
    }
}
