package com.whiteboard2.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.data.WorkspaceDb
import com.whiteboard2.desktop.sync.DesktopSyncServer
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
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.io.encoding.Base64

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

private class PdfTransfer(
    val tempFile: File,
    val totalChunks: Int,
    val receivedChunks: HashMap<Int, ByteArray> = HashMap(),
)

class DesktopWhiteboardViewModel(
    private val onEvictStrokes: (Collection<String>) -> Unit = {},
) {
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

    fun dismissQalcError() {
        qalcError = null
    }

    val lanUrls = lanSyncUrls()
    val qr = lanUrls.firstOrNull()?.let(::qrMatrix)

    private val histories = HashMap<String, PageHistory>()
    private var historyTick by mutableIntStateOf(0)

    private val pdfsDir = File(System.getProperty("user.home"), ".local/share/whiteboard2/pdfs")
    private val pdfTransfers = HashMap<String, PdfTransfer>()
    private val inFlightPdfRequests = HashSet<String>()

    private val server = DesktopSyncServer(
        onDatabase = { id, name, bytes ->
            SwingUtilities.invokeLater {
                store.replaceDeviceDatabaseAtomically(id, name, bytes)
                onDeviceDatabaseLoaded(name)
            }
        },
        onSyncMessage = { msg -> SwingUtilities.invokeLater { onRemoteMessage(msg) } },
        onState = { st -> SwingUtilities.invokeLater { syncState = st } },
    )

    val activeNotebookId get() = manifest.activeNotebookId
    val activeSectionId get() = manifest.activeSectionId
    val activePageIndex get() = document.activePage
    val activePage: WbPage get() = document.pages[document.activePage]

    val sectionLabel: String
        get() {
            val nb = manifest.notebooks.first { it.id == activeNotebookId }
            return "${nb.name} / ${nb.sections.first { it.id == activeSectionId }.name}"
        }

    val canUndo: Boolean get() = historyTick >= 0 && histories[activePage.id]?.undo?.isNotEmpty() == true
    val canRedo: Boolean get() = historyTick >= 0 && histories[activePage.id]?.redo?.isNotEmpty() == true

    init {
        server.start()
        store.device?.let { deviceLabel = store.deviceLabel }
        reload()
    }

    fun shutdown() {
        server.stop(200)
    }

    // ---- loading ----------------------------------------------------------------------------

    private fun db(source: NotebookSource): WorkspaceDb =
        if (source == NotebookSource.ANDROID) store.device!! else store.local

    private fun reload() {
        manifest = store.active.manifest()
        document = store.active.document(manifest.activeSectionId)
        activeSource = store.activeSource
        histories.clear()
        historyTick++
        remoteStrokes = emptyMap()
    }

    fun selectSource(source: NotebookSource) {
        if (source == NotebookSource.ANDROID && store.device == null) return
        store.activeSource = source
        reload()
    }

    fun selectSection(notebookId: String, sectionId: String) {
        store.active.setActive(notebookId, sectionId)
        reload()
        if (activeSource == NotebookSource.ANDROID) {
            server.broadcast(SyncMessage.SelectSection(notebookId, sectionId))
        }
    }

    // ---- notebooks --------------------------------------------------------------------------

    fun createNotebook(name: String, color: String, workDir: String = "") {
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
        val trimmed = workDir.trim()
        store.active.setNotebookPath(notebookId, trimmed)
        manifest = store.active.manifest()
        sendIfAndroid(SyncMessage.SetNotebookPath(notebookId, trimmed))
    }

    fun createSection(notebookId: String, name: String) {
        val secId = WorkspaceDb.newId("sec")
        store.active.createSection(secId, notebookId, name)
        if (activeSource == NotebookSource.ANDROID) {
            server.broadcast(SyncMessage.CreateSection(secId, notebookId, name))
        }
        selectSection(notebookId, secId)
    }

    fun deleteNotebook(notebookId: String) {
        store.active.deleteNotebook(notebookId)
        if (activeSource == NotebookSource.ANDROID) server.broadcast(SyncMessage.DeleteNotebook(notebookId))
        afterStructuralDelete()
    }

    fun deleteSection(notebookId: String, sectionId: String) {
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

    private fun applyReplaceStrokes(source: NotebookSource, sectionId: String, pageIndex: Int, strokes: List<WbStroke>) {
        if (strokes.isEmpty()) return
        val db = db(source)
        db.replaceStrokes(sectionId, db.pageId(sectionId, pageIndex), strokes)
        val byId = strokes.associateBy { it.id }
        onEvictStrokes(byId.keys)
        if (viewing(source, sectionId)) {
            updatePage(pageIndex) { p ->
                p.copy(strokes = p.strokes.map { s -> byId[s.id] ?: s })
            }
        }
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
        val page = document.pages[pageIndex]
        applyAddStrokes(activeSource, activeSectionId, pageIndex, listOf(stroke))
        record(Edit(page.id, listOf(stroke), emptyList()))
        sendIfAndroid(SyncMessage.AddStrokes(activeSectionId, pageIndex, listOf(SyncStroke.fromWbStroke(stroke))))
    }

    fun eraseStrokes(pageIndex: Int, ids: Set<String>) {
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
        val h = histories[activePage.id] ?: return
        val edit = h.undo.removeLastOrNull() ?: return
        applyEdit(edit, forward = false)
        h.redo.addLast(edit)
        historyTick++
    }

    fun redo() {
        val h = histories[activePage.id] ?: return
        val edit = h.redo.removeLastOrNull() ?: return
        applyEdit(edit, forward = true)
        h.undo.addLast(edit)
        historyTick++
    }

    fun addPage() {
        val pageId = WorkspaceDb.newId("page")
        val bg = activePage.background
        applyAddPage(activeSource, activeSectionId, pageId, bg)
        sendIfAndroid(SyncMessage.AddPage(activeSectionId, pageId, bg))
        setActivePage(document.pages.lastIndex)
    }

    fun deleteActivePage() {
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
        applySelectPage(activeSource, activeSectionId, i)
        sendIfAndroid(SyncMessage.SelectPage(activeSectionId, i))
    }

    fun cyclePaper() {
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
        reload()
        pdfTransfers.values.forEach { it.tempFile.delete() }
        pdfTransfers.clear()
        inFlightPdfRequests.clear()
        requestMissingPdfs()
    }

    private fun requestMissingPdfs() {
        val deviceDb = store.device ?: return
        pdfsDir.mkdirs()
        for (nb in deviceDb.manifest().notebooks) {
            val sha = nb.pdfSha256
            if (sha.isBlank()) continue
            val target = File(pdfsDir, "$sha.pdf")
            if (!target.exists() && sha !in inFlightPdfRequests) {
                inFlightPdfRequests.add(sha)
                server.broadcast(SyncMessage.RequestPdf(nb.id, sha))
            }
        }
    }

    private fun onPdfChunk(msg: SyncMessage.PdfChunk) {
        pdfsDir.mkdirs()
        val transfer = pdfTransfers.getOrPut(msg.pdfSha256) {
            PdfTransfer(
                tempFile = File(pdfsDir, "${msg.pdfSha256}.pdf.tmp"),
                totalChunks = msg.totalChunks,
            )
        }
        transfer.receivedChunks[msg.chunkIndex] = Base64.decode(msg.dataBase64)
        if (transfer.receivedChunks.size == transfer.totalChunks) {
            pdfTransfers.remove(msg.pdfSha256)
            inFlightPdfRequests.remove(msg.pdfSha256)
            val target = File(pdfsDir, "${msg.pdfSha256}.pdf")
            transfer.tempFile.outputStream().buffered().use { out ->
                for (i in 0 until transfer.totalChunks) {
                    out.write(transfer.receivedChunks[i]!!)
                }
            }
            Files.move(
                transfer.tempFile.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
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
            is SyncMessage.ReplaceStrokes -> applyReplaceStrokes(src, msg.sectionId, msg.pageIndex, msg.strokes.map(SyncStroke::toWbStroke))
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
            is SyncMessage.UpdatePdfState -> {
                store.device!!.updateNotebookPdf(
                    msg.notebookId,
                    msg.pdfName,
                    msg.pdfSha256,
                    msg.pdfPageCount,
                    msg.pdfLastPage,
                    msg.pdfRecentPages,
                )
                if (activeSource == src) manifest = store.device!!.manifest()
                requestMissingPdfs()
            }
            is SyncMessage.PdfChunk -> onPdfChunk(msg)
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
}
