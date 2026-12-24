package com.whiteboard2.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.data.WorkspaceDb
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
import com.whiteboard2.model.INK_PALETTE
import com.whiteboard2.model.INK_SIZES
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.SyncPoint
import com.whiteboard2.sync.SyncStroke
import com.whiteboard2.sync.wire.DeviceInfo
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.ui.connect.InternetSyncDeviceItem
import com.whiteboard2.ui.connect.InternetSyncUiState
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/** A tablet stroke that is still being drawn (StrokeBegin/StrokePoints, not yet StrokeEnd). */
data class RemoteStroke(
    val sectionId: String,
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

class DesktopWhiteboardViewModel {
    val store = DesktopWhiteboardStore()

    var manifest by mutableStateOf(NotebookManifest())
        private set
    var document by mutableStateOf(WbDocument())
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

    // Local viewing overrides when browsing a read-only remote mirror (never mutates mirror SQLite)
    private var readOnlyNotebookId: String? = null
    private var readOnlySectionId: String? = null
    private var readOnlyPageIndex: Int? = null

    fun dismissQalcError() {
        qalcError = null
    }

    fun dismissPdfSyncStatus() {
        pdfSyncStatus = null
    }

    val lanUrls = lanSyncUrls()
    val qr = lanUrls.firstOrNull()?.let(::qrMatrix)

    private val histories = HashMap<String, PageHistory>()
    private var historyTick by mutableIntStateOf(0)

    private val pdfsDir = File(System.getProperty("user.home"), ".local/share/whiteboard2/pdfs")
    private val inFlightPdfRequests = HashSet<String>()

    private val server = DesktopSyncServer(
        onDatabase = { id, name, bytes ->
            SwingUtilities.invokeLater {
                store.replaceDeviceDatabaseAtomically(id, name, bytes)
                onDeviceDatabaseLoaded(name)
            }
        },
        onSyncMessage = { msg -> SwingUtilities.invokeLater { onRemoteMessage(msg) } },
        onState = { st ->
            SwingUtilities.invokeLater {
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
            SwingUtilities.invokeLater { pdfSyncStatus = "Syncing PDF..." }
        },
        onPdfReceived = { sha256 ->
            SwingUtilities.invokeLater {
                inFlightPdfRequests.remove(sha256)
                pdfSyncStatus = "PDF synced"
            }
        },
    )

    private val beacon = LanDiscoveryBeacon()

    private val internetSyncClient: InternetSyncClient = InternetSyncClient(
        store = store,
        onStatusChanged = { snapshot ->
            SwingUtilities.invokeLater { applyInternetStatus(snapshot) }
        },
        onMirrorUpdated = {
            SwingUtilities.invokeLater {
                val cfg = internetSyncClient.config
                if (cfg != null) {
                    deviceLabel = cfg.writerDeviceName.ifBlank { cfg.writerDeviceId.ifBlank { "Remote Writer" } }
                    if (activeSource == NotebookSource.ANDROID) {
                        reload()
                    }
                }
            }
        },
    )

    val internetSyncConfig: InternetSyncConfig?
        get() = internetSyncClient.config

    val isRemoteMirrorReadOnly: Boolean
        get() {
            val role = internetSyncConfig?.role ?: return false
            return role == DeviceRole.READER || role == DeviceRole.SERVICE_READER
        }

    val isActiveSourceReadOnly: Boolean
        get() = activeSource == NotebookSource.ANDROID && isRemoteMirrorReadOnly

    val remoteWriterName: String
        get() = internetSyncConfig?.writerDeviceName?.ifBlank { null }
            ?: internetSyncConfig?.writerDeviceId?.ifBlank { null }
            ?: deviceLabel.ifBlank { "Remote" }

    val effectiveSyncState: SyncConnectionState
        get() = when {
            syncState !is SyncConnectionState.Disconnected -> syncState
            internetSyncUiState.isConnected -> SyncConnectionState.Connected(
                url = internetSyncUiState.serverUrl,
                peerName = "Cloud · ${internetSyncUiState.role}",
            )
            else -> syncState
        }

    val activeNotebookId: String
        get() = if (isActiveSourceReadOnly) {
            readOnlyNotebookId ?: manifest.activeNotebookId
        } else {
            manifest.activeNotebookId
        }

    val activeSectionId: String
        get() = if (isActiveSourceReadOnly) {
            readOnlySectionId ?: manifest.activeSectionId
        } else {
            manifest.activeSectionId
        }

    val activePageIndex get() = document.activePage
    val activePage: WbPage get() = document.pages[document.activePage]

    val sectionLabel: String
        get() {
            val nb = manifest.notebooks.firstOrNull { it.id == activeNotebookId } ?: return "Empty Mirror"
            val sec = nb.sections.firstOrNull { it.id == activeSectionId } ?: return nb.name
            return "${nb.name} / ${sec.name}"
        }

    val canUndo: Boolean get() = !isActiveSourceReadOnly && historyTick >= 0 && histories[activePage.id]?.undo?.isNotEmpty() == true
    val canRedo: Boolean get() = !isActiveSourceReadOnly && historyTick >= 0 && histories[activePage.id]?.redo?.isNotEmpty() == true

    init {
        server.start()
        pdfHttpServer.start()
        beacon.start()
        store.device?.let { deviceLabel = store.deviceLabel }
        internetSyncClient.config?.let { cfg ->
            internetSyncUiState = buildInternetUiState(
                config = cfg,
                sseConnected = false,
                statusText = "Connecting...",
                error = null,
                devices = emptyList(),
            )
            internetSyncClient.startIfPaired()
        }
        reload()
    }

    fun shutdown() {
        internetSyncClient.stop()
        beacon.stop()
        pdfHttpServer.stop()
        server.stop(200)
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
        readOnlyNotebookId = null
        readOnlySectionId = null
        readOnlyPageIndex = null
        internetSyncUiState = InternetSyncUiState()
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
                    if (store.device != null) {
                        store.activeSource = NotebookSource.ANDROID
                        readOnlyNotebookId = null
                        readOnlySectionId = null
                        readOnlyPageIndex = null
                        reload()
                    }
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
                    if (activeSource == NotebookSource.ANDROID) reload()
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

    private fun db(source: NotebookSource): WorkspaceDb =
        if (source == NotebookSource.ANDROID) store.device!! else store.local

    private fun reload() {
        val loadedManifest = store.active.manifest()
        manifest = loadedManifest
        activeSource = store.activeSource
        if (loadedManifest.notebooks.isEmpty()) {
            document = WbDocument()
        } else if (isActiveSourceReadOnly) {
            val secId = readOnlySectionId?.takeIf { sid ->
                loadedManifest.notebooks.any { n -> n.sections.any { it.id == sid } }
            } ?: loadedManifest.activeSectionId
            val nbId = loadedManifest.notebooks.first { n -> n.sections.any { it.id == secId } }.id
            readOnlyNotebookId = nbId
            readOnlySectionId = secId
            val doc = store.active.document(secId)
            val pageIdx = readOnlyPageIndex?.coerceIn(0, doc.pages.lastIndex) ?: doc.activePage
            readOnlyPageIndex = pageIdx
            document = doc.copy(activePage = pageIdx)
        } else {
            document = store.active.document(loadedManifest.activeSectionId)
        }
        histories.clear()
        historyTick++
        remoteStrokes = emptyMap()
    }

    fun selectSource(source: NotebookSource) {
        if (source == NotebookSource.ANDROID && store.device == null) return
        store.activeSource = source
        readOnlyNotebookId = null
        readOnlySectionId = null
        readOnlyPageIndex = null
        reload()
    }

    fun selectSection(notebookId: String, sectionId: String) {
        if (isActiveSourceReadOnly) {
            readOnlyNotebookId = notebookId
            readOnlySectionId = sectionId
            readOnlyPageIndex = null
            reload()
            return
        }
        store.active.setActive(notebookId, sectionId)
        reload()
        if (activeSource == NotebookSource.ANDROID) {
            server.broadcast(SyncMessage.SelectSection(notebookId, sectionId))
        }
    }

    // ---- notebooks --------------------------------------------------------------------------

    fun createNotebook(name: String, color: String, workDir: String = "") {
        if (isActiveSourceReadOnly) return
        val nbId = WorkspaceDb.newId("nb")
        val secId = WorkspaceDb.newId("sec")
        val trimmed = workDir.trim()
        store.active.createNotebook(nbId, name, color, trimmed)
        store.active.createSection(secId, nbId, "Quick Notes")
        if (activeSource == NotebookSource.ANDROID) {
            server.broadcast(SyncMessage.CreateNotebook(nbId, name, color, trimmed))
            server.broadcast(SyncMessage.CreateSection(secId, nbId, "Quick Notes"))
        }
        selectSection(nbId, secId)
    }

    fun setNotebookPath(notebookId: String, workDir: String) {
        if (isActiveSourceReadOnly) return
        val trimmed = workDir.trim()
        store.active.setNotebookPath(notebookId, trimmed)
        manifest = store.active.manifest()
        sendIfAndroid(SyncMessage.SetNotebookPath(notebookId, trimmed))
    }

    fun createSection(notebookId: String, name: String) {
        if (isActiveSourceReadOnly) return
        val secId = WorkspaceDb.newId("sec")
        store.active.createSection(secId, notebookId, name)
        if (activeSource == NotebookSource.ANDROID) {
            server.broadcast(SyncMessage.CreateSection(secId, notebookId, name))
        }
        selectSection(notebookId, secId)
    }

    fun deleteNotebook(notebookId: String) {
        if (isActiveSourceReadOnly) return
        store.active.deleteNotebook(notebookId)
        if (activeSource == NotebookSource.ANDROID) server.broadcast(SyncMessage.DeleteNotebook(notebookId))
        afterStructuralDelete()
    }

    fun deleteSection(notebookId: String, sectionId: String) {
        if (isActiveSourceReadOnly) return
        store.active.deleteSection(sectionId)
        if (activeSource == NotebookSource.ANDROID) server.broadcast(SyncMessage.DeleteSection(notebookId, sectionId))
        afterStructuralDelete()
    }

    private fun afterStructuralDelete() {
        val db = store.active
        db.seedIfEmpty()
        val m = db.manifest()
        if (m.notebooks.none { nb -> nb.sections.any { it.id == m.activeSectionId } }) {
            val nb = m.notebooks.first { it.sections.isNotEmpty() }
            db.setActive(nb.id, nb.sections.first().id)
        }
        reload()
    }

    // ---- page / stroke operations (shared by UI + remote messages) ---------------------------

    private fun viewing(source: NotebookSource, sectionId: String) =
        activeSource == source && activeSectionId == sectionId

    private fun updatePage(index: Int, transform: (WbPage) -> WbPage) {
        document = document.copy(pages = document.pages.mapIndexed { i, p -> if (i == index) transform(p) else p })
    }

    private fun applyAddStrokes(source: NotebookSource, sectionId: String, pageIndex: Int, strokes: List<WbStroke>) {
        val db = db(source)
        db.insertStrokes(sectionId, db.pageId(sectionId, pageIndex), strokes)
        if (viewing(source, sectionId)) updatePage(pageIndex) { it.copy(strokes = it.strokes + strokes) }
    }

    private fun applyEraseStrokes(source: NotebookSource, sectionId: String, pageIndex: Int, ids: Set<String>) {
        db(source).deleteStrokes(sectionId, ids)
        if (viewing(source, sectionId)) updatePage(pageIndex) { p -> p.copy(strokes = p.strokes.filter { it.id !in ids }) }
    }

    private fun applyAddPage(source: NotebookSource, sectionId: String, pageId: String, background: WbPaperTemplate) {
        val db = db(source)
        db.addPage(sectionId, pageId, background)
        if (viewing(source, sectionId)) document = document.copy(pages = document.pages + WbPage(pageId, background))
        if (activeSource == source) manifest = db.manifest()
    }

    private fun applyDeletePage(source: NotebookSource, sectionId: String, pageIndex: Int) {
        val db = db(source)
        db.deletePage(sectionId, pageIndex)
        if (viewing(source, sectionId)) {
            val pages = document.pages.filterIndexed { i, _ -> i != pageIndex }
            val active = document.activePage.coerceAtMost(pages.lastIndex)
            document = document.copy(pages = pages, activePage = active)
            db.setActivePage(sectionId, active)
        }
        if (activeSource == source) manifest = db.manifest()
    }

    private fun applyClearPage(source: NotebookSource, sectionId: String, pageIndex: Int) {
        db(source).clearPage(sectionId, pageIndex)
        if (viewing(source, sectionId)) updatePage(pageIndex) { it.copy(strokes = emptyList(), images = emptyList()) }
    }

    private fun applyAddImage(source: NotebookSource, sectionId: String, pageIndex: Int, image: WbImage) {
        val db = db(source)
        db.insertPageImage(sectionId, db.pageId(sectionId, pageIndex), image)
        if (viewing(source, sectionId)) {
            updatePage(pageIndex) { p -> p.copy(images = p.images.filter { it.id != image.id } + image) }
        }
    }

    private fun applyUpdateImage(
        source: NotebookSource,
        sectionId: String,
        pageIndex: Int,
        imageId: String,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
    ) {
        db(source).updatePageImage(sectionId, imageId, x, y, width, height)
        if (viewing(source, sectionId)) {
            updatePage(pageIndex) { p ->
                p.copy(
                    images = p.images.map { img ->
                        if (img.id == imageId) img.copy(x = x, y = y, width = width, height = height) else img
                    },
                )
            }
        }
    }

    private fun applyDeleteImage(source: NotebookSource, sectionId: String, pageIndex: Int, imageId: String) {
        db(source).deletePageImage(sectionId, imageId)
        if (viewing(source, sectionId)) {
            updatePage(pageIndex) { p -> p.copy(images = p.images.filter { it.id != imageId }) }
        }
    }

    private fun applySetBackground(source: NotebookSource, sectionId: String, pageIndex: Int, bg: WbPaperTemplate) {
        db(source).setPageBackground(sectionId, pageIndex, bg)
        if (viewing(source, sectionId)) {
            document = document.copy(pages = document.pages.map { it.copy(background = bg) })
        }
    }

    private fun applySelectPage(source: NotebookSource, sectionId: String, pageIndex: Int) {
        db(source).setActivePage(sectionId, pageIndex)
        if (viewing(source, sectionId)) document = document.copy(activePage = pageIndex)
    }

    private fun sendIfAndroid(msg: SyncMessage) {
        if (activeSource == NotebookSource.ANDROID) server.broadcast(msg)
    }

    private fun record(edit: Edit) {
        val h = histories.getOrPut(edit.pageId) { PageHistory() }
        h.undo.addLast(edit)
        h.redo.clear()
        historyTick++
    }

    // ---- UI actions -------------------------------------------------------------------------

    fun commitStroke(pageIndex: Int, stroke: WbStroke) {
        if (isActiveSourceReadOnly) return
        val page = document.pages[pageIndex]
        applyAddStrokes(activeSource, activeSectionId, pageIndex, listOf(stroke))
        record(Edit(page.id, listOf(stroke), emptyList()))
        sendIfAndroid(SyncMessage.AddStrokes(activeSectionId, pageIndex, listOf(SyncStroke.fromWbStroke(stroke))))
    }

    fun eraseStrokes(pageIndex: Int, ids: Set<String>) {
        if (isActiveSourceReadOnly) return
        val page = document.pages[pageIndex]
        val removed = page.strokes.filter { it.id in ids }
        applyEraseStrokes(activeSource, activeSectionId, pageIndex, ids)
        record(Edit(page.id, emptyList(), removed))
        sendIfAndroid(SyncMessage.EraseStrokes(activeSectionId, pageIndex, ids.toList()))
    }

    private fun applyEdit(edit: Edit, forward: Boolean) {
        val pageIndex = document.pages.indexOfFirst { it.id == edit.pageId }
        val toAdd = if (forward) edit.added else edit.removed
        val toRemove = if (forward) edit.removed else edit.added
        if (toRemove.isNotEmpty()) {
            val ids = toRemove.map { it.id }.toSet()
            applyEraseStrokes(activeSource, activeSectionId, pageIndex, ids)
            sendIfAndroid(SyncMessage.EraseStrokes(activeSectionId, pageIndex, ids.toList()))
        }
        if (toAdd.isNotEmpty()) {
            applyAddStrokes(activeSource, activeSectionId, pageIndex, toAdd)
            sendIfAndroid(SyncMessage.AddStrokes(activeSectionId, pageIndex, toAdd.map(SyncStroke::fromWbStroke)))
        }
    }

    fun undo() {
        if (isActiveSourceReadOnly) return
        val h = histories[activePage.id] ?: return
        val edit = h.undo.removeLastOrNull() ?: return
        applyEdit(edit, forward = false)
        h.redo.addLast(edit)
        historyTick++
    }

    fun redo() {
        if (isActiveSourceReadOnly) return
        val h = histories[activePage.id] ?: return
        val edit = h.redo.removeLastOrNull() ?: return
        applyEdit(edit, forward = true)
        h.undo.addLast(edit)
        historyTick++
    }

    fun addPage() {
        if (isActiveSourceReadOnly) return
        val pageId = WorkspaceDb.newId("page")
        val bg = activePage.background
        applyAddPage(activeSource, activeSectionId, pageId, bg)
        sendIfAndroid(SyncMessage.AddPage(activeSectionId, pageId, bg))
        setActivePage(document.pages.lastIndex)
    }

    fun deleteActivePage() {
        if (isActiveSourceReadOnly) return
        if (document.pages.size == 1) {
            val i = activePageIndex
            applyClearPage(activeSource, activeSectionId, i)
            sendIfAndroid(SyncMessage.ClearPage(activeSectionId, i))
            return
        }
        val i = activePageIndex
        histories.remove(activePage.id)
        applyDeletePage(activeSource, activeSectionId, i)
        sendIfAndroid(SyncMessage.DeletePage(activeSectionId, i))
        historyTick++
    }

    fun setActivePage(index: Int) {
        val i = index.coerceIn(0, document.pages.lastIndex)
        if (i == document.activePage) return
        if (isActiveSourceReadOnly) {
            readOnlyPageIndex = i
            document = document.copy(activePage = i)
            return
        }
        applySelectPage(activeSource, activeSectionId, i)
        sendIfAndroid(SyncMessage.SelectPage(activeSectionId, i))
    }

    fun cyclePaper() {
        if (isActiveSourceReadOnly) return
        val bg = activePage.background.next()
        applySetBackground(activeSource, activeSectionId, activePageIndex, bg)
        sendIfAndroid(SyncMessage.SetBackground(activeSectionId, activePageIndex, bg))
    }

    fun cycleSize() {
        sizeIndex = (sizeIndex + 1) % INK_SIZES.size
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

    private fun onDeviceDatabaseLoaded(deviceName: String) {
        deviceLabel = deviceName
        store.activeSource = NotebookSource.ANDROID
        readOnlyNotebookId = null
        readOnlySectionId = null
        readOnlyPageIndex = null
        reload()
        inFlightPdfRequests.clear()
        requestMissingSources()
    }

    private fun requestMissingSources() {
        val deviceDb = store.device ?: return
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
                    server.broadcast(SyncMessage.RequestSource(nb.id, sha))
                }
            }
        }
    }

    private fun onRemoteMessage(msg: SyncMessage) {
        val src = NotebookSource.ANDROID
        when (msg) {
            is SyncMessage.SelectSection -> if (activeSource == src) {
                store.device!!.setActive(msg.notebookId, msg.sectionId)
                reload()
            }
            is SyncMessage.StrokeBegin -> remoteStrokes = remoteStrokes + (
                msg.strokeId to RemoteStroke(
                    msg.sectionId, msg.pageIndex, msg.tool, msg.color, msg.size, listOf(msg.point.toWbPoint()),
                )
                )
            is SyncMessage.StrokePoints -> remoteStrokes[msg.strokeId]?.let { s ->
                remoteStrokes = remoteStrokes + (msg.strokeId to s.copy(points = s.points + msg.points.map(SyncPoint::toWbPoint)))
            }
            is SyncMessage.AddStrokes -> {
                applyAddStrokes(src, msg.sectionId, msg.pageIndex, msg.strokes.map(SyncStroke::toWbStroke))
                remoteStrokes = remoteStrokes.filterKeys { it !in msg.strokes.map(SyncStroke::id) }
            }
            is SyncMessage.EraseStrokes -> applyEraseStrokes(src, msg.sectionId, msg.pageIndex, msg.strokeIds.toSet())
            is SyncMessage.AddPage -> applyAddPage(src, msg.sectionId, msg.pageId, msg.background)
            is SyncMessage.DeletePage -> applyDeletePage(src, msg.sectionId, msg.pageIndex)
            is SyncMessage.SelectPage -> applySelectPage(src, msg.sectionId, msg.pageIndex)
            is SyncMessage.ClearPage -> applyClearPage(src, msg.sectionId, msg.pageIndex)
            is SyncMessage.SetBackground -> applySetBackground(src, msg.sectionId, msg.pageIndex, msg.background)
            is SyncMessage.SetNotebookPath -> {
                store.device!!.setNotebookPath(msg.notebookId, msg.workDir)
                if (activeSource == src) manifest = store.device!!.manifest()
            }
            is SyncMessage.AddImage -> applyAddImage(src, msg.sectionId, msg.pageIndex, msg.image)
            is SyncMessage.UpdateImage -> applyUpdateImage(
                src, msg.sectionId, msg.pageIndex, msg.imageId, msg.x, msg.y, msg.width, msg.height,
            )
            is SyncMessage.DeleteImage -> applyDeleteImage(src, msg.sectionId, msg.pageIndex, msg.imageId)
            is SyncMessage.SyncNotebookSources -> {
                store.device!!.syncNotebookSources(
                    msg.notebookId,
                    msg.sources,
                    msg.activeSourceSha256,
                )
                if (activeSource == src) manifest = store.device!!.manifest()
                requestMissingSources()
            }
            is SyncMessage.SetTheme -> isDark = msg.theme == "dark"
            is SyncMessage.OpenQalc -> {
                val notebooks = (store.device?.manifest() ?: manifest).notebooks
                val matched = notebooks.firstOrNull { it.name == msg.notebookName }
                val resolvedPath = msg.notebookPath.ifBlank {
                    (matched ?: notebooks.firstOrNull { it.id == activeNotebookId })?.workDir.orEmpty()
                }
                val error = QalcLauncher.open(deviceLabel, msg.notebookName, msg.sectionName, msg.pageIndex, resolvedPath)
                if (error != null) {
                    qalcError = error
                    server.broadcast(SyncMessage.QalcError(error))
                } else {
                    qalcError = null
                }
            }
            // Notebook/section structure changes arrive with the next full database presync.
            else -> Unit
        }
    }

    companion object {
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())

        private fun formatTimestamp(epochMs: Long): String =
            if (epochMs <= 0L) "never" else TIME_FMT.format(Instant.ofEpochMilli(epochMs))
    }
}
