package com.whiteboard2.app

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whiteboard2.app.export.buildWhiteboardShareContext
import com.whiteboard2.app.export.cleanupStaleExports
import com.whiteboard2.app.export.copyWhiteboardContextToClipboard
import com.whiteboard2.app.export.exportWhiteboardToPdf
import com.whiteboard2.app.export.shareWhiteboardPdf
import com.whiteboard2.app.ink.InkCanvasView
import com.whiteboard2.app.ink.InkDocument
import com.whiteboard2.app.ink.InkImage
import com.whiteboard2.app.ink.InkPoint
import com.whiteboard2.app.ink.InkStroke
import com.whiteboard2.app.ink.InkTool
import com.whiteboard2.app.ink.PageRef
import com.whiteboard2.app.ink.PaperTemplate
import com.whiteboard2.app.notebooklm.NotebookLmAuthConfig
import com.whiteboard2.app.notebooklm.NotebookLmAuthStore
import com.whiteboard2.app.notebooklm.NotebookLmSyncManager
import com.whiteboard2.app.notebooklm.NotebookLmSyncProgress
import com.whiteboard2.app.sync.AndroidSyncClient
import com.whiteboard2.app.sync.INTERNET_SYNC_PREFS_NAME
import com.whiteboard2.app.sync.InternetWriterSyncClient
import com.whiteboard2.app.sync.InternetWriterSyncState
import com.whiteboard2.app.sync.LanDiscoveryClient
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.whiteboard2.db.DeletedPage
import com.whiteboard2.model.Item
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.sync.DiscoveredHost
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.SyncPage
import com.whiteboard2.sync.SyncStroke
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.ui.connect.InternetSyncDeviceItem
import com.whiteboard2.ui.connect.InternetSyncUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The list of deleted pages that is open. */
data class DeletedPagesState(val docId: String, val title: String, val pages: List<DeletedPage>)

data class AndroidWhiteboardUiState(
    val notebooks: List<Notebook> = emptyList(),
    val activeNotebookId: String = "",
    val activeNoteId: String = "",
    /** Set while the canvas shows the pages of a problem. They are not the pages of its note. */
    val activeProblemId: String? = null,
    /** What the AI attached to the open note. */
    val items: List<Item> = emptyList(),
    val isDark: Boolean = true,
    val showNotebooksDrawer: Boolean = false,
    val showMirrorModal: Boolean = false,
    val showInternetSyncModal: Boolean = false,
    val showNotebookLmDialog: Boolean = false,
    val showNotebookLmAuthDialog: Boolean = false,
    val exportPreviewDocument: InkDocument? = null,
    val isExporting: Boolean = false,
    val snackbarMessage: String? = null,
    /** Stays on the screen until the user closes it. */
    val notice: String? = null,
    val deletedPages: DeletedPagesState? = null,
) {
    val activeNotebook: Notebook? get() = notebooks.firstOrNull { it.id == activeNotebookId }

    val docTitle: String
        get() {
            val problem = activeNotebook?.problems?.firstOrNull { it.id == activeProblemId }
            val note = activeNotebook?.notes?.firstOrNull { it.id == activeNoteId }
                ?.takeIf { problem == null || problem in it.items }
            return listOfNotNull(activeNotebook?.name, note?.name, problem?.title).joinToString(" · ").ifEmpty { "2Sigma" }
        }
}

class AndroidWhiteboardViewModel(application: Application, private val notes: Notes) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val store = notes.store
    val syncClient = AndroidSyncClient(
        prefs = prefs,
        deviceName = Build.MODEL,
        dbBytesProvider = store::exportDatabaseBytes,
    )
    private val lanDiscovery = LanDiscoveryClient(application)

    val internetSyncClient = InternetWriterSyncClient(
        prefs = application.getSharedPreferences(INTERNET_SYNC_PREFS_NAME, Context.MODE_PRIVATE),
        pdfsDir = File(application.filesDir, "pdfs"),
        cacheDir = application.cacheDir,
        store = store,
        deviceName = Build.MODEL,
        onManifestUpdated = {
            refresh()
            // The desktop that mirrors this tablet doesn't listen to the hub itself.
            viewModelScope.launch {
                readNotes {}
                syncClient.sendDatabaseSnapshot()
            }
        },
        onToast = { msg ->
            _pdfTransferToasts.trySend(msg)
        },
    )

    val notebookLmAuthStore = NotebookLmAuthStore(application)
    val notebookLmSyncManager = NotebookLmSyncManager(
        authStore = notebookLmAuthStore,
        store = store,
        pdfFileResolver = ::pdfFileFor,
        onManifestUpdated = { manifest ->
            launchChange {
                applyManifest(manifest)
                pushWorkspaceSync(manifest)
                syncClient.sendDatabaseSnapshot()
            }
        },
    )

    private val _uiState = MutableStateFlow(
        AndroidWhiteboardUiState(
            isDark = prefs.getBoolean(KEY_IS_DARK, true),
            notice = prefs.getString(KEY_CONVERSION_NOTICE, null),
        ),
    )
    val uiState: StateFlow<AndroidWhiteboardUiState> = _uiState.asStateFlow()

    /** The view that shows the pages. Null while there is no screen. */
    private var canvas: InkCanvasView? = null

    private val switcher = DocSwitcher(
        commitInk = { canvas?.commitPendingStrokes() },
        load = { docId -> readNotes { store.document(docId)?.toInk() } },
    )

    /** The document that the canvas must take now, with [takeDocument]. */
    val nextDocument: StateFlow<DocumentLoad?> = switcher.next

    val syncState: StateFlow<SyncConnectionState> = syncClient.connectionState
    val discoveredHosts: StateFlow<List<DiscoveredHost>> = lanDiscovery.discoveredHosts

    val internetSyncRawState: StateFlow<InternetWriterSyncState> = internetSyncClient.state
    val internetSyncUiState: StateFlow<InternetSyncUiState> = internetSyncClient.state
        .map(::toInternetSyncUiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, toInternetSyncUiState(internetSyncClient.state.value))

    private val _notebookLmAuthConfig = MutableStateFlow(notebookLmAuthStore.load())
    val notebookLmAuthConfig: StateFlow<NotebookLmAuthConfig> = _notebookLmAuthConfig.asStateFlow()
    val notebookLmProgress: StateFlow<NotebookLmSyncProgress> = notebookLmSyncManager.progress

    private val _notebookLmTestStatus = MutableStateFlow<String?>(null)
    val notebookLmTestStatus: StateFlow<String?> = _notebookLmTestStatus.asStateFlow()

    private val _notebookLmIsTesting = MutableStateFlow(false)
    val notebookLmIsTesting: StateFlow<Boolean> = _notebookLmIsTesting.asStateFlow()

    private val _remoteCanvasEvents = MutableSharedFlow<Pair<String, SyncMessage>>(extraBufferCapacity = 256)
    val remoteCanvasEvents: SharedFlow<Pair<String, SyncMessage>> = _remoteCanvasEvents.asSharedFlow()

    private val _qalcErrors = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val qalcErrors: SharedFlow<String> = _qalcErrors.asSharedFlow()

    /** Messages wait here until the screen is up: sync often brings news before that. */
    private val _pdfTransferToasts = Channel<String>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val pdfTransferToasts: Flow<String> = _pdfTransferToasts.receiveAsFlow()

    private val pdfHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val snapshotRevCounter = AtomicLong(0L)

    init {
        viewModelScope.launch(Dispatchers.IO) { cleanupStaleExports(application) }

        launchChange { applyManifest(readNotes { store.loadManifest() }) }

        viewModelScope.launch {
            for (problem in notes.saver.problems) showSnackbar(problem)
        }

        viewModelScope.launch {
            syncClient.connectedEvents.collect {
                pushWorkspaceSync(readNotes { store.loadManifest() })
                resyncDocument()
                place?.let(syncClient::send)
            }
        }

        viewModelScope.launch {
            syncClient.inboundMessages.collect {
                try {
                    handleInbound(it)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e(TAG, "Can't apply what the desktop sent", e)
                    showSnackbar("Couldn't save a change from the desktop.")
                }
            }
        }
    }

    /** Where the user is, also for a desktop that connects later. */
    private var place: SyncMessage.Place? = null

    fun showPlace(place: SyncMessage.Place) {
        this.place = place
        syncClient.send(place)
    }

    fun attachCanvas(view: InkCanvasView) {
        canvas = view
        viewModelScope.launch { switcher.reload() }
    }

    fun detachCanvas(view: InkCanvasView) {
        if (canvas !== view) return
        view.commitPendingStrokes()
        canvas = null
        switcher.canvasClosed()
    }

    /** Puts [load] on the canvas, unless something else was opened in the meantime. */
    fun takeDocument(load: DocumentLoad): Boolean {
        val canvas = canvas ?: return false
        return switcher.take(load) { canvas.loadDocument(it) }.also { if (it) resyncDocument() }
    }

    /** The note or problem on the canvas. */
    val shownDocId: String? get() = switcher.shown?.docId

    private suspend fun <T> readNotes(read: () -> T): T = withContext(notes.dispatcher) {
        notes.saver.retry() // What is read must include every stroke so far.
        read()
    }

    fun savedSyncUrl(): String = syncClient.savedUrl()

    fun connectToDesktop(url: String) {
        try {
            syncClient.connect(url)
        } catch (e: IllegalArgumentException) {
            showSnackbar(e.message!!)
        }
    }

    fun disconnectFromDesktop() = syncClient.disconnect()

    fun startDiscovery() = lanDiscovery.start()

    fun stopDiscovery() = lanDiscovery.stop()

    fun onAppBackgrounded() {
        flushActiveDocument()
        syncClient.pauseForBackground()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { internetSyncClient.flushOutboxNow() }
            internetSyncClient.pauseForBackground()
        }
    }

    fun onAppForegrounded() {
        notes.saver.save {} // What couldn't be saved before may fit now.
        syncClient.resumeFromBackground()
        internetSyncClient.resumeFromBackground()
    }

    // ---------------------------------------------------------------------------------------
    // Internet Sync actions
    // ---------------------------------------------------------------------------------------

    fun pairInternetSync(token: String) {
        viewModelScope.launch {
            try {
                internetSyncClient.pairWithToken(token.trim())
            } catch (t: Throwable) {
                showSnackbar(t.message ?: "Internet Sync pairing failed")
            }
        }
    }

    fun createInternetInvite() {
        viewModelScope.launch {
            try {
                internetSyncClient.createReaderInvite(autoAdmit = true)
            } catch (t: Throwable) {
                showSnackbar(t.message ?: "Failed to create invite")
            }
        }
    }

    fun refreshInternetDevices() {
        viewModelScope.launch {
            runCatching { internetSyncClient.listDevices() }
        }
    }

    fun revokeInternetDevice(deviceId: String) {
        viewModelScope.launch {
            try {
                internetSyncClient.revokeDevice(deviceId)
            } catch (t: Throwable) {
                showSnackbar(t.message ?: "Revoke failed")
            }
        }
    }

    fun handoffInternetWriter(targetDeviceId: String) {
        viewModelScope.launch {
            try {
                val creds = internetSyncClient.state.value.credentials
                if (creds.role == DeviceRole.WRITER && targetDeviceId != creds.deviceId) {
                    internetSyncClient.handoffWriter(targetDeviceId)
                } else {
                    internetSyncClient.promoteDevice(targetDeviceId, force = false)
                }
            } catch (t: Throwable) {
                showSnackbar(t.message ?: "Handoff failed")
            }
        }
    }

    fun promoteInternetWriter(targetDeviceId: String) {
        viewModelScope.launch {
            try {
                internetSyncClient.promoteDevice(targetDeviceId, force = true)
            } catch (t: Throwable) {
                showSnackbar(t.message ?: "Promote Writer failed")
            }
        }
    }

    fun syncInternetNow() {
        viewModelScope.launch {
            try {
                internetSyncClient.syncNow()
            } catch (t: Throwable) {
                showSnackbar(t.message ?: "Sync failed")
            }
        }
    }

    fun unbindInternetSync() {
        viewModelScope.launch(notes.dispatcher) {
            internetSyncClient.unpair()
            showSnackbar("Unbound from sync server. Local notes stay safe.")
        }
    }

    fun copyTextToClipboard(text: String) {
        val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("2Sigma", text))
        showSnackbar("Copied to clipboard")
    }

    // ---------------------------------------------------------------------------------------
    // Mobile-Only NotebookLM Sync actions (gated behind BuildConfig.ENABLE_NOTEBOOKLM)
    // ---------------------------------------------------------------------------------------

    fun openNotebookLmDialog() {
        if (!BuildConfig.ENABLE_NOTEBOOKLM) return
        _notebookLmAuthConfig.value = notebookLmAuthStore.load()
        _uiState.update { it.copy(showNotebookLmDialog = true) }
    }

    fun dismissNotebookLmDialog() = _uiState.update { it.copy(showNotebookLmDialog = false) }

    fun openNotebookLmAuthDialog() {
        if (!BuildConfig.ENABLE_NOTEBOOKLM) return
        _notebookLmAuthConfig.value = notebookLmAuthStore.load()
        _notebookLmTestStatus.value = null
        _uiState.update { it.copy(showNotebookLmAuthDialog = true) }
    }

    fun dismissNotebookLmAuthDialog() = _uiState.update { it.copy(showNotebookLmAuthDialog = false) }

    fun importNotebookLmAdcJson(rawJson: String) {
        if (!BuildConfig.ENABLE_NOTEBOOKLM) return
        try {
            val saved = notebookLmAuthStore.importAdcJson(rawJson)
            _notebookLmAuthConfig.value = saved
            _notebookLmTestStatus.value = "Imported credentials for project ${saved.projectId}"
        } catch (t: Throwable) {
            _notebookLmTestStatus.value = "Failed to import ADC JSON: ${t.message}"
        }
    }

    fun saveNotebookLmAuth(projectId: String, clientId: String, clientSecret: String, refreshToken: String) {
        if (!BuildConfig.ENABLE_NOTEBOOKLM) return
        val saved = notebookLmAuthStore.save(projectId, clientId, clientSecret, refreshToken)
        _notebookLmAuthConfig.value = saved
        _notebookLmTestStatus.value = "Saved credentials"
    }

    fun clearNotebookLmAuth() {
        if (!BuildConfig.ENABLE_NOTEBOOKLM) return
        notebookLmAuthStore.clear()
        _notebookLmAuthConfig.value = notebookLmAuthStore.load()
        _notebookLmTestStatus.value = "Cleared credentials"
    }

    fun testNotebookLmConnection() {
        if (!BuildConfig.ENABLE_NOTEBOOKLM) return
        viewModelScope.launch {
            _notebookLmIsTesting.value = true
            _notebookLmTestStatus.value = null
            try {
                val count = notebookLmSyncManager.testConnection()
                _notebookLmTestStatus.value = "Connected ($count notebooks found)"
            } catch (t: Throwable) {
                _notebookLmTestStatus.value = "Failed: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                _notebookLmIsTesting.value = false
            }
        }
    }

    fun syncNotebookToNotebookLm(notebookId: String) {
        if (!BuildConfig.ENABLE_NOTEBOOKLM) return
        viewModelScope.launch {
            try {
                notebookLmSyncManager.syncNotebook(notebookId)
                _pdfTransferToasts.trySend("NotebookLM sync complete")
            } catch (t: Throwable) {
                showSnackbar("NotebookLM sync failed: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // UI overlays & theme
    // ---------------------------------------------------------------------------------------

    fun openNotebooksDrawer() {
        canvas?.commitPendingStrokes()
        _uiState.update { it.copy(showNotebooksDrawer = true) }
        refresh() // Writing on a problem changes how it is listed.
    }

    fun dismissNotebooksDrawer() = _uiState.update { it.copy(showNotebooksDrawer = false) }
    fun openMirrorModal() {
        canvas?.commitPendingStrokes()
        _uiState.update { it.copy(showMirrorModal = true, showInternetSyncModal = false) }
    }
    fun dismissMirrorModal() = _uiState.update { it.copy(showMirrorModal = false) }
    fun openInternetSyncModal() {
        canvas?.commitPendingStrokes()
        _uiState.update { it.copy(showInternetSyncModal = true, showMirrorModal = false) }
        if (internetSyncClient.state.value.credentials.isPaired) {
            refreshInternetDevices()
        }
    }
    fun dismissInternetSyncModal() = _uiState.update { it.copy(showInternetSyncModal = false) }
    fun showSnackbar(message: String) = _uiState.update { it.copy(snackbarMessage = message) }
    fun clearSnackbar() = _uiState.update { it.copy(snackbarMessage = null) }
    fun dismissNotice() {
        prefs.edit { remove(KEY_CONVERSION_NOTICE) }
        _uiState.update { it.copy(notice = null) }
    }

    fun toggleTheme() {
        val next = !_uiState.value.isDark
        val themeStr = if (next) "dark" else "light"
        prefs.edit { putBoolean(KEY_IS_DARK, next) }
        _uiState.update { it.copy(isDark = next) }
        syncClient.send(SyncMessage.SetTheme(theme = themeStr))
        notes.saver.save { store.setTheme(themeStr) }
    }

    // ---------------------------------------------------------------------------------------
    // Notebooks, notes and problems (Android-authoritative)
    // ---------------------------------------------------------------------------------------

    fun selectNote(notebookId: String, noteId: String) {
        dismissNotebooksDrawer()
        launchChange { openNote(notebookId, noteId) }
    }

    /** Opens the pages of a problem. A note becomes the open one too, and Back returns to it. */
    fun openProblem(notebookId: String, problemId: String) {
        dismissNotebooksDrawer()
        launchChange {
            val notebook = _uiState.value.notebooks.firstOrNull { it.id == notebookId }
            val noteId = notebook?.noteFor(problemId, _uiState.value.activeNoteId)?.id ?: return@launchChange
            if (switcher.wanted?.noteId != noteId) {
                val manifest = readNotes { store.setActiveNote(notebookId, noteId) }
                _uiState.update { it.copy(notebooks = manifest.notebooks) }
                syncClient.send(SyncMessage.SelectNote(manifest.activeNotebookId, manifest.activeNoteId))
                if (manifest.activeNoteId != noteId) {
                    openDoc(DocKey(manifest.activeNotebookId, manifest.activeNoteId))
                    return@launchChange
                }
            }
            openDoc(DocKey(notebookId, noteId, problemId))
        }
    }

    fun closeProblem() = launchChange { switcher.wanted?.let { openDoc(it.copy(problemId = null)) } }

    fun createNotebook(name: String, color: String, workDir: String = "") {
        if (name.isBlank()) return
        changeNotebooks { store.createNotebook(name = name, color = color, workDir = workDir) }
    }

    fun setNotebookPath(notebookId: String, workDir: String) = changeNotebooks { store.setNotebookPath(notebookId, workDir) }

    fun renameNotebook(notebookId: String, name: String) {
        if (name.isNotBlank()) changeNotebooks { store.renameNotebook(notebookId, name) }
    }

    fun deleteNotebook(notebookId: String) = changeNotebooks { store.deleteNotebook(notebookId) }

    fun createNote(notebookId: String, name: String, type: NoteType) {
        if (name.isNotBlank()) changeNotebooks { store.createNote(notebookId, name, type) }
    }

    fun renameNote(noteId: String, name: String) {
        if (name.isNotBlank()) changeNotebooks { store.renameNote(noteId, name) }
    }

    fun deleteNote(noteId: String) = changeNotebooks { store.deleteNote(noteId) }

    fun addNotebookSource(notebookId: String, sourceName: String, sourceSha256: String, pageCount: Int) = launchChange {
        changeSources(notebookId) {
            store.addNotebookSource(notebookId = notebookId, sha256 = sourceSha256, name = sourceName, pageCount = pageCount)
        }
        syncClient.sendDatabaseSnapshot()
        internetSyncClient.uploadSourceBlobAsync(notebookId, sourceSha256)
    }

    fun selectNotebookSource(notebookId: String, sourceSha256: String) = launchChange {
        changeSources(notebookId) { store.selectNotebookSource(notebookId, sourceSha256) }
    }

    /**
     * Makes [sourceSha256] the current PDF and its notebook the open one, because the reader and its
     * crop-to-canvas action both work on the open notebook. [onReady] runs once both are in place.
     */
    fun openNotebookSource(notebookId: String, sourceSha256: String, onReady: () -> Unit) = launchChange {
        if (notebookId != _uiState.value.activeNotebookId) {
            val notebook = _uiState.value.notebooks.firstOrNull { it.id == notebookId } ?: return@launchChange
            openNote(notebookId, notebook.notes.firstOrNull()?.id.orEmpty())
        }
        changeSources(notebookId) { store.selectNotebookSource(notebookId, sourceSha256) }
        onReady()
    }

    fun removeNotebookSource(notebookId: String, sourceSha256: String) = launchChange {
        changeSources(notebookId) { store.removeNotebookSource(notebookId, sourceSha256) }
        syncClient.sendDatabaseSnapshot()
    }

    fun recordSourcePageOpened(notebookId: String, sourceSha256: String, pageIndex: Int) = launchChange {
        changeSources(notebookId) { store.recordSourcePageOpened(notebookId, sourceSha256, pageIndex) }
    }

    /** Runs a change of the database. One that fails changes nothing and is reported. */
    private fun launchChange(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: SQLiteException) {
                Log.e(TAG, "Can't change the notes", e)
                showSnackbar("Couldn't do that. The tablet may be full. (${e.message})")
            }
        }
    }

    private fun changeNotebooks(change: () -> NotebookManifest) = launchChange {
        canvas?.commitPendingStrokes() // Before a note with ink that is still wet can go away.
        val manifest = readNotes(change)
        applyManifest(manifest)
        pushWorkspaceSync(manifest)
        syncClient.sendDatabaseSnapshot()
    }

    private suspend fun changeSources(notebookId: String, change: () -> NotebookManifest) {
        val manifest = readNotes(change)
        applyManifest(manifest)
        val notebook = manifest.notebooks.firstOrNull { it.id == notebookId } ?: return
        syncClient.send(SyncMessage.SyncNotebookSources(notebook.id, notebook.sources, notebook.activeSourceSha256))
    }

    /** Shows what the database has now, for example after the hub changed something. */
    private fun refresh() = launchChange {
        applyManifest(readNotes { store.loadManifest() })
        loadItems()
    }

    /** Shows the notebooks. Opens the active note if another one was open, or if what was open is gone. */
    private suspend fun applyManifest(manifest: NotebookManifest) {
        _uiState.update { it.copy(notebooks = manifest.notebooks) }
        val open = switcher.wanted
        val notebook = manifest.notebooks.firstOrNull { it.id == open?.notebookId }
        val isThere = open?.noteId == manifest.activeNoteId && notebook?.notes.orEmpty().any { it.id == open.noteId } &&
            (open.problemId == null || notebook?.problems.orEmpty().any { it.id == open.problemId })
        if (!isThere) openDoc(DocKey(manifest.activeNotebookId, manifest.activeNoteId))
    }

    private suspend fun openNote(notebookId: String, noteId: String) {
        val manifest = readNotes { store.setActiveNote(notebookId, noteId) }
        _uiState.update { it.copy(notebooks = manifest.notebooks) }
        syncClient.send(SyncMessage.SelectNote(manifest.activeNotebookId, manifest.activeNoteId))
        openDoc(DocKey(manifest.activeNotebookId, manifest.activeNoteId))
    }

    private suspend fun openDoc(key: DocKey) {
        _uiState.update {
            it.copy(
                activeNotebookId = key.notebookId,
                activeNoteId = key.noteId,
                activeProblemId = key.problemId,
                items = if (it.activeNoteId == key.noteId) it.items else emptyList(),
            )
        }
        if (!switcher.open(key)) {
            if (key.problemId != null) {
                showSnackbar("This problem isn't there any more.")
                openDoc(key.copy(problemId = null))
            } else {
                val current = switcher.wanted
                if (current != null) {
                    _uiState.update {
                        it.copy(
                            activeNotebookId = current.notebookId,
                            activeNoteId = current.noteId,
                            activeProblemId = current.problemId,
                        )
                    }
                    loadItems()
                }
                showSnackbar("Couldn't open this note.")
            }
            return
        }
        loadItems()
    }

    private suspend fun loadItems() {
        val open = _uiState.value
        val items = readNotes { store.items(open.activeNoteId, open.activeProblemId) }
        _uiState.update {
            if (it.activeNoteId == open.activeNoteId && it.activeProblemId == open.activeProblemId) it.copy(items = items) else it
        }
    }

    // ---------------------------------------------------------------------------------------
    // Deleted pages
    // ---------------------------------------------------------------------------------------

    fun showDeletedPages(docId: String, title: String) = launchChange {
        val pages = readNotes { store.deletedPages(docId) }
        _uiState.update { it.copy(deletedPages = DeletedPagesState(docId, title, pages)) }
    }

    fun dismissDeletedPages() = _uiState.update { it.copy(deletedPages = null) }

    fun restorePage(pageId: String) = launchChange {
        canvas?.commitPendingStrokes()
        val restored = readNotes { store.restorePage(pageId) } ?: return@launchChange
        if (shownDocId == restored.docId) {
            canvas?.insertPage(restored.index, restored.page.toInk())
        } else {
            switcher.reload()
            showSnackbar("Page restored")
        }
        applyManifest(readNotes { store.loadManifest() })
        val dialog = _uiState.value.deletedPages
        if (dialog != null) showDeletedPages(dialog.docId, dialog.title)
        syncClient.sendDatabaseSnapshot()
        resyncDocument()
    }

    /** Saves what only the screen knows. */
    fun flushActiveDocument() {
        val canvas = canvas ?: return
        canvas.commitPendingStrokes()
        val docId = shownDocId ?: return
        val height = canvas.pageHeight()
        notes.saver.save { store.setPageHeight(docId, height) }
    }

    // ---------------------------------------------------------------------------------------
    // PDF export
    // ---------------------------------------------------------------------------------------

    fun requestExportPdf() {
        val canvas = canvas ?: return
        canvas.commitPendingStrokes()
        val doc = canvas.exportDocument()
        _uiState.update { it.copy(exportPreviewDocument = doc) }
    }

    fun dismissExportModal() = _uiState.update { it.copy(exportPreviewDocument = null) }

    fun confirmExportPdf(context: Context, selectedPageIndices: List<Int>) {
        val state = _uiState.value
        val doc = state.exportPreviewDocument!!
        val title = state.docTitle
        val notebook = state.activeNotebook ?: return
        val shareContext = buildWhiteboardShareContext(notebook)
        _uiState.update { it.copy(exportPreviewDocument = null, isExporting = true) }
        viewModelScope.launch {
            val pdfFile = withContext(Dispatchers.IO) {
                exportWhiteboardToPdf(context, doc, title, selectedPageIndices)
            }
            _uiState.update { it.copy(isExporting = false) }
            if (shareContext != null) {
                copyWhiteboardContextToClipboard(context, shareContext)
            }
            shareWhiteboardPdf(context, pdfFile, title)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Outbound: local InkCanvasView -> SQLite + desktop + internet outbox
    // ---------------------------------------------------------------------------------------

    // Ink is saved by the id of its page. The desktop counts pages instead, and gets the id of the
    // note or problem that is on the canvas, also while another one is being opened.
    private val docId: String get() = shownDocId.orEmpty()

    fun sendWetStrokeBegin(page: PageRef, strokeId: String, tool: InkTool, color: String, size: Float, point: InkPoint) =
        syncClient.sendStrokeBegin(docId, page.index, strokeId, tool.toWb(), color, size, point.toWb())

    fun sendWetStrokePoints(page: PageRef, strokeId: String, points: List<InkPoint>) =
        syncClient.queueStrokePoints(docId, page.index, strokeId, points.map { it.toWb() })

    fun sendWetStrokeEnd(page: PageRef, strokeId: String) = syncClient.sendStrokeEnd(docId, page.index, strokeId)

    fun sendStrokeCommitted(page: PageRef, stroke: InkStroke) {
        val wb = stroke.toWb()
        notes.saver.save { store.addStrokes(page.id, listOf(wb)) }
        syncClient.send(SyncMessage.AddStrokes(docId, page.index, listOf(SyncStroke.fromWbStroke(wb))))
    }

    /** Also for a cleared page. `ClearPage` would remove its pictures too. */
    fun sendStrokesErased(page: PageRef, strokeIds: List<String>) {
        notes.saver.save { store.deleteStrokes(page.id, strokeIds) }
        syncClient.send(SyncMessage.EraseStrokes(docId, page.index, strokeIds))
    }

    fun sendUndoRedoDelta(page: PageRef, added: List<InkStroke>, removedIds: List<String>) {
        val wbAdded = added.map { it.toWb() }
        notes.saver.save { store.replaceStrokes(page.id, removedIds, wbAdded) }
        if (removedIds.isNotEmpty()) syncClient.send(SyncMessage.EraseStrokes(docId, page.index, removedIds))
        if (wbAdded.isNotEmpty()) {
            syncClient.send(SyncMessage.AddStrokes(docId, page.index, wbAdded.map(SyncStroke::fromWbStroke)))
        }
    }

    fun sendImageAdded(page: PageRef, image: InkImage) {
        val wb = image.toWb()
        notes.saver.save {
            val sha = store.addImage(page.id, wb)
            internetSyncClient.uploadImageBlobAsync(sha, image.pngBytes)
        }
        syncClient.send(SyncMessage.AddImage(docId, page.index, wb))
    }

    fun sendImageMovedAcrossPages(from: PageRef, to: PageRef, image: InkImage) {
        val wb = image.toWb()
        notes.saver.save { store.moveImageToPage(from.id, to.id, wb) }
        syncClient.send(SyncMessage.DeleteImage(docId, from.index, image.id))
        syncClient.send(SyncMessage.AddImage(docId, to.index, wb))
    }

    fun sendImageUpdated(page: PageRef, image: InkImage) {
        notes.saver.save { store.moveImage(page.id, image.id, image.x, image.y, image.width, image.height) }
        syncClient.send(
            SyncMessage.UpdateImage(
                docId = docId,
                pageIndex = page.index,
                imageId = image.id,
                x = image.x,
                y = image.y,
                width = image.width,
                height = image.height,
            ),
        )
    }

    fun sendImageDeleted(page: PageRef, imageId: String) {
        notes.saver.save { store.deleteImage(page.id, imageId) }
        syncClient.send(SyncMessage.DeleteImage(docId, page.index, imageId))
    }

    fun sendPageAdded(pageId: String, background: PaperTemplate) {
        val docId = docId
        notes.saver.save { store.addPage(docId, pageId, background.toWb(), select = true) }
        syncClient.send(SyncMessage.AddPage(docId, pageId, background.toWb()))
        refresh()
    }

    fun sendPageDeleted(page: PageRef) {
        notes.saver.save { store.deletePage(page.id) }
        syncClient.send(SyncMessage.DeletePage(docId, page.index))
        refresh()
    }

    fun sendPageSelected(pageIndex: Int) {
        val docId = docId
        notes.saver.save { store.setActivePage(docId, pageIndex) }
        syncClient.send(SyncMessage.SelectPage(docId, pageIndex))
    }

    fun sendPaperTemplateChanged(pageIndex: Int, background: PaperTemplate) {
        val docId = docId
        notes.saver.save { store.setBackground(docId, background.toWb()) }
        syncClient.send(SyncMessage.SetBackground(docId, pageIndex, background.toWb()))
    }

    fun openQalcOnDesktop(pageIndex: Int) {
        if (!syncClient.isConnected()) return
        val notebook = _uiState.value.activeNotebook ?: return
        val note = notebook.notes.firstOrNull { it.id == _uiState.value.activeNoteId } ?: return
        syncClient.send(
            SyncMessage.OpenQalc(
                notebookName = notebook.name,
                noteName = note.name,
                pageIndex = pageIndex,
                notebookPath = notebook.workDir,
            ),
        )
    }

    /** Sends the desktop everything that is on the canvas. */
    fun resyncDocument() {
        if (!syncClient.isConnected()) return
        val key = switcher.shown ?: return
        val document = canvas?.exportSyncDocument() ?: return
        val title = _uiState.value.docTitle
        viewModelScope.launch(Dispatchers.IO) {
            val wb = document.toWb()
            syncClient.send(
                SyncMessage.DocSnapshot(
                    notebookId = key.notebookId,
                    docId = key.docId,
                    title = title,
                    activePage = wb.activePage,
                    pages = wb.pages.map(SyncPage::fromWbPage),
                    rev = snapshotRevCounter.incrementAndGet(),
                    portraitSheetHeight = wb.canvasHeight,
                ),
            )
        }
    }

    private suspend fun pushWorkspaceSync(manifest: NotebookManifest) {
        if (!syncClient.isConnected()) return
        val theme = if (_uiState.value.isDark) "dark" else "light"
        withContext(Dispatchers.IO) {
            syncClient.send(
                SyncMessage.WorkspaceSync(
                    notebooks = manifest.notebooks,
                    activeNotebookId = manifest.activeNotebookId,
                    activeNoteId = manifest.activeNoteId,
                    theme = theme,
                ),
            )
        }
    }

    // ---------------------------------------------------------------------------------------
    // Inbound: desktop -> Android
    // ---------------------------------------------------------------------------------------

    private suspend fun handleInbound(message: SyncMessage) {
        when (message) {
            is SyncMessage.CreateNotebook -> inboundNotebooks {
                store.createNotebook(name = message.name, color = message.color, workDir = message.workDir, id = message.id)
            }
            is SyncMessage.SetNotebookPath -> inboundNotebooks { store.setNotebookPath(message.notebookId, message.workDir) }
            is SyncMessage.RenameNotebook -> inboundNotebooks { store.renameNotebook(message.notebookId, message.name) }
            is SyncMessage.DeleteNotebook -> inboundNotebooks { store.deleteNotebook(message.notebookId) }
            is SyncMessage.CreateNote -> inboundNotebooks {
                store.createNote(message.notebookId, message.name, type = message.type, id = message.id)
            }
            is SyncMessage.RenameNote -> inboundNotebooks { store.renameNote(message.noteId, message.name) }
            is SyncMessage.DeleteNote -> inboundNotebooks { store.deleteNote(message.noteId) }
            is SyncMessage.SelectNote -> openNote(message.notebookId, message.noteId)
            is SyncMessage.SetTheme -> {
                val dark = message.theme != "light"
                prefs.edit { putBoolean(KEY_IS_DARK, dark) }
                _uiState.update { it.copy(isDark = dark) }
            }
            is SyncMessage.StrokeBegin -> showInbound(message.docId, message)
            is SyncMessage.StrokePoints -> showInbound(message.docId, message)
            is SyncMessage.StrokeEnd -> showInbound(message.docId, message)
            is SyncMessage.AddStrokes -> inboundPage(message.docId, message.pageIndex, message) { pageId ->
                store.addStrokes(pageId, message.strokes.map { it.toWbStroke() })
            }
            is SyncMessage.EraseStrokes -> inboundPage(message.docId, message.pageIndex, message) { pageId ->
                store.deleteStrokes(pageId, message.strokeIds)
            }
            is SyncMessage.AddPage -> {
                readNotes { store.addPage(message.docId, message.pageId, message.background, select = false) }
                showInbound(message.docId, message)
                refresh()
            }
            is SyncMessage.DeletePage -> {
                inboundPage(message.docId, message.pageIndex, message) { pageId -> store.deletePage(pageId) }
                refresh()
            }
            is SyncMessage.SelectPage -> {
                readNotes { store.setActivePage(message.docId, message.pageIndex) }
                showInbound(message.docId, message)
            }
            is SyncMessage.ClearPage -> inboundPage(message.docId, message.pageIndex, message) { pageId -> store.clearInk(pageId) }
            is SyncMessage.SetBackground -> {
                readNotes { store.setBackground(message.docId, message.background) }
                showInbound(message.docId, message)
            }
            is SyncMessage.AddImage -> inboundPage(message.docId, message.pageIndex, message) { pageId ->
                store.addImage(pageId, message.image)
            }
            is SyncMessage.UpdateImage -> inboundPage(message.docId, message.pageIndex, message) { pageId ->
                store.moveImage(pageId, message.imageId, message.x, message.y, message.width, message.height)
            }
            is SyncMessage.DeleteImage -> inboundPage(message.docId, message.pageIndex, message) { pageId ->
                store.deleteImage(pageId, message.imageId)
            }
            is SyncMessage.RequestSource -> {
                viewModelScope.launch(Dispatchers.IO) {
                    streamPdfToDesktop(message.notebookId, message.sourceSha256)
                }
            }
            is SyncMessage.QalcError -> _qalcErrors.emit(message.message)
            is SyncMessage.SyncNotebookSources,
            is SyncMessage.WorkspaceSync,
            is SyncMessage.DocSnapshot,
            is SyncMessage.Hello,
            is SyncMessage.Ping,
            is SyncMessage.Pong,
            is SyncMessage.OpenQalc,
            is SyncMessage.Place,
            -> Unit
        }
    }

    private suspend fun inboundNotebooks(change: () -> NotebookManifest) {
        canvas?.commitPendingStrokes()
        val manifest = readNotes(change)
        applyManifest(manifest)
        pushWorkspaceSync(manifest)
    }

    /** Saves a change of a page, then shows it. A page that doesn't exist here is left out. */
    private suspend fun inboundPage(docId: String, pageIndex: Int, message: SyncMessage, change: (pageId: String) -> Unit) {
        val found = readNotes { store.pageIdAt(docId, pageIndex)?.also(change) != null }
        if (found) showInbound(docId, message)
    }

    /** The canvas may show something else by now. Its collector compares [shownDocId] again. */
    private suspend fun showInbound(docId: String, message: SyncMessage) {
        if (shownDocId == docId) {
            _remoteCanvasEvents.emit(docId to message)
        } else {
            switcher.reload() // It may have been read already, without this change.
        }
    }

    fun persistRemoteStroke(pageId: String, stroke: InkStroke) = notes.saver.save { store.addStrokes(pageId, listOf(stroke.toWb())) }

    private fun pdfFileFor(notebookId: String, sha256: String): File {
        val pdfsDir = File(getApplication<Application>().filesDir, "pdfs")
        val bySha = File(pdfsDir, "$sha256.pdf")
        return if (bySha.isFile) bySha else File(pdfsDir, "$notebookId.pdf")
    }

    private fun streamPdfToDesktop(notebookId: String, expectedSha256: String) {
        val pdfFile = pdfFileFor(notebookId, expectedSha256)
        if (!pdfFile.isFile) return
        val baseUrl = syncClient.currentHttpBaseUrl() ?: return
        _pdfTransferToasts.trySend("Syncing source to desktop...")
        val request = Request.Builder()
            .url("$baseUrl/pdf/$expectedSha256")
            .put(pdfFile.asRequestBody("application/pdf".toMediaType()))
            .build()
        try {
            pdfHttpClient.newCall(request).execute().use { response ->
                _pdfTransferToasts.trySend(
                    if (response.isSuccessful) "Source synced to desktop" else "Couldn't sync the source to desktop",
                )
            }
        } catch (_: IOException) {
            _pdfTransferToasts.trySend("Couldn't sync the source to desktop")
        }
    }

    private fun toInternetSyncUiState(s: InternetWriterSyncState): InternetSyncUiState {
        val creds = s.credentials
        val statusText = when {
            !creds.isPaired -> "Not paired"
            s.isDemotedConflict -> "Demoted (Epoch Conflict · Local DB Safe)"
            s.isBusy -> "Syncing…"
            s.isSseConnected -> buildString {
                append("Live · seq ${creds.lastAckSeq}")
                if (s.pendingOutboxCount > 0) append(" (${s.pendingOutboxCount} queued)")
            }
            else -> "Paired · Offline (${s.pendingOutboxCount} queued)"
        }
        val fmt = SimpleDateFormat("MMM d HH:mm", Locale.US)
        return InternetSyncUiState(
            paired = creds.isPaired,
            role = creds.role?.name ?: "Not Paired",
            writerEpoch = creds.writerEpoch,
            serverUrl = creds.serverOrigin,
            statusText = statusText,
            isConnected = creds.isPaired && s.isSseConnected && !s.isDemotedConflict,
            isBusy = s.isBusy,
            error = s.conflictMessage ?: s.lastError,
            selfDeviceId = creds.deviceId,
            activeInviteCode = s.activeInviteToken,
            activeInviteQr = s.activeInviteToken?.let(::encodeQrMatrix),
            devices = s.devices.map { d ->
                InternetSyncDeviceItem(
                    deviceId = d.deviceId,
                    deviceName = d.deviceName,
                    role = d.role.name,
                    lastSeenLabel = if (d.lastSeenAt > 0L) fmt.format(Date(d.lastSeenAt)) else "never",
                    isSelf = d.deviceId == creds.deviceId,
                )
            },
        )
    }

    override fun onCleared() {
        lanDiscovery.stop()
        syncClient.close()
        internetSyncClient.close()
        super.onCleared()
    }

    private companion object {
        const val TAG = "Whiteboard"
    }
}

internal fun encodeQrMatrix(content: String): List<BooleanArray> {
    val hints = mapOf(EncodeHintType.MARGIN to 0)
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
    return List(matrix.height) { row ->
        BooleanArray(matrix.width) { col -> matrix.get(col, row) }
    }
}
