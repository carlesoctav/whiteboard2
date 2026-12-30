package com.whiteboard2.app

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.whiteboard2.app.course.CourseController
import com.whiteboard2.app.course.CourseFiles
import com.whiteboard2.app.course.CourseNote
import com.whiteboard2.app.course.OpenNote
import com.whiteboard2.app.course.ScratchTag
import com.whiteboard2.app.course.checkPrompt
import com.whiteboard2.app.course.isCourseKind
import com.whiteboard2.app.data.AndroidWhiteboardStore
import com.whiteboard2.app.export.buildWhiteboardShareContext
import com.whiteboard2.app.export.cleanupStaleExports
import com.whiteboard2.app.export.copyWhiteboardContextToClipboard
import com.whiteboard2.app.export.exportWhiteboardToPdf
import com.whiteboard2.app.export.shareWhiteboardPdf
import com.whiteboard2.app.ink.InkDocument
import com.whiteboard2.app.ink.InkImage
import com.whiteboard2.app.ink.InkPoint
import com.whiteboard2.app.ink.InkStroke
import com.whiteboard2.app.ink.InkTool
import com.whiteboard2.app.ink.PaperTemplate
import com.whiteboard2.app.notebooklm.NotebookLmAuthConfig
import com.whiteboard2.app.notebooklm.NotebookLmAuthStore
import com.whiteboard2.app.notebooklm.NotebookLmSyncManager
import com.whiteboard2.app.notebooklm.NotebookLmSyncProgress
import com.whiteboard2.app.sync.AndroidSyncClient
import com.whiteboard2.app.sync.InternetWriterSyncClient
import com.whiteboard2.app.sync.InternetWriterSyncState
import com.whiteboard2.app.sync.LanDiscoveryClient
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.WbDocument
import com.whiteboard2.sync.DiscoveredHost
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.SyncPage
import com.whiteboard2.sync.SyncStroke
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.ui.connect.InternetSyncDeviceItem
import com.whiteboard2.ui.connect.InternetSyncUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

data class SectionKey(val notebookId: String, val sectionId: String)

data class DocumentLoadEvent(val version: Long, val sectionKey: SectionKey, val document: InkDocument)

data class AndroidWhiteboardUiState(
    val notebooks: List<Notebook> = emptyList(),
    val activeNotebookId: String = "",
    val activeSectionId: String = "",
    val isDark: Boolean = true,
    val showNotebooksDrawer: Boolean = false,
    val showMirrorModal: Boolean = false,
    val showInternetSyncModal: Boolean = false,
    val showNotebookLmDialog: Boolean = false,
    val showNotebookLmAuthDialog: Boolean = false,
    val exportPreviewDocument: InkDocument? = null,
    val isExporting: Boolean = false,
    val snackbarMessage: String? = null,
) {
    val notebookSectionLabel: String
        get() {
            val notebook = notebooks.firstOrNull { it.id == activeNotebookId }
            val section = notebook?.sections?.firstOrNull { it.id == activeSectionId }
            return when {
                notebook != null && section != null -> "${notebook.name} · ${section.name}"
                notebook != null -> notebook.name
                else -> "Whiteboard 2"
            }
        }
}

class AndroidWhiteboardViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val store = AndroidWhiteboardStore(application)
    val syncClient = AndroidSyncClient(
        prefs = prefs,
        deviceName = Build.MODEL,
        dbBytesProvider = store::exportDatabaseBytes,
    )
    private val lanDiscovery = LanDiscoveryClient(application)

    private val courseFiles = CourseFiles(File(application.filesDir, "course"))

    val internetSyncClient = InternetWriterSyncClient(
        context = application,
        store = store,
        deviceName = Build.MODEL,
        courseFiles = courseFiles,
        onManifestUpdated = { refreshNotebooks() },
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
            applyManifestToState(manifest)
            viewModelScope.launch {
                pushWorkspaceSync(manifest)
                syncClient.sendDatabaseSnapshot()
            }
        },
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val dbDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _uiState = MutableStateFlow(AndroidWhiteboardUiState(isDark = prefs.getBoolean(KEY_IS_DARK, true)))
    val uiState: StateFlow<AndroidWhiteboardUiState> = _uiState.asStateFlow()

    val course = CourseController(
        store = store,
        files = courseFiles,
        openNote = _uiState.map { OpenNote(it.notebooks, it.activeNotebookId, it.activeSectionId) },
        scope = viewModelScope,
        dbDispatcher = dbDispatcher,
    )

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

    private val _documentLoadEvent = MutableStateFlow<DocumentLoadEvent?>(null)
    val documentLoadEvent: StateFlow<DocumentLoadEvent?> = _documentLoadEvent.asStateFlow()

    private val _remoteCanvasEvents = MutableSharedFlow<SyncMessage>(extraBufferCapacity = 256)
    val remoteCanvasEvents: SharedFlow<SyncMessage> = _remoteCanvasEvents.asSharedFlow()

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

    private val docVersionCounter = AtomicLong(0L)
    private val snapshotRevCounter = AtomicLong(0L)
    private var appliedSectionKey: SectionKey? = null

    @Volatile
    private var pendingSnapshotKey: SectionKey? = null

    @Volatile
    var activeDocumentProvider: (() -> InkDocument)? = null

    @Volatile
    var activeSyncDocumentProvider: (() -> InkDocument)? = null

    /** Commits canvas strokes that ink still holds. Runs on Main, before the active section changes. */
    @Volatile
    var commitCanvasStrokes: (() -> Unit)? = null

    init {
        viewModelScope.launch(dbDispatcher) {
            cleanupStaleExports(application)
            val manifest = store.loadManifest()
            val key = SectionKey(manifest.activeNotebookId, manifest.activeSectionId)
            val doc = store.loadSectionDocument(key.sectionId)
            applyManifestToState(manifest)
            emitDocumentLoad(key, doc)
        }

        viewModelScope.launch {
            syncClient.connectedEvents.collect { pushAuthoritativeWorkspaceAndSnapshot() }
        }

        viewModelScope.launch {
            syncClient.inboundMessages.collect { handleInbound(it) }
        }
    }

    fun markDocumentApplied(key: SectionKey?) {
        appliedSectionKey = key
        if (key != null && pendingSnapshotKey == key) {
            pendingSnapshotKey = null
            if (syncClient.isConnected()) {
                val doc = activeSyncDocumentProvider!!.invoke().toWb()
                val title = sectionTitle(_uiState.value.notebooks, key)
                viewModelScope.launch(Dispatchers.IO) { sendSectionSnapshot(key, title, doc) }
            }
        }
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
        viewModelScope.launch(dbDispatcher) {
            internetSyncClient.unpair()
            showSnackbar("Unbound from sync server. Local notes stay safe.")
        }
    }

    fun copyTextToClipboard(text: String) {
        val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Whiteboard2", text))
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

    fun openNotebooksDrawer() = _uiState.update { it.copy(showNotebooksDrawer = true) }
    fun dismissNotebooksDrawer() = _uiState.update { it.copy(showNotebooksDrawer = false) }
    fun openMirrorModal() = _uiState.update { it.copy(showMirrorModal = true, showInternetSyncModal = false) }
    fun dismissMirrorModal() = _uiState.update { it.copy(showMirrorModal = false) }
    fun openInternetSyncModal() {
        _uiState.update { it.copy(showInternetSyncModal = true, showMirrorModal = false) }
        if (internetSyncClient.state.value.credentials.isPaired) {
            refreshInternetDevices()
        }
    }
    fun dismissInternetSyncModal() = _uiState.update { it.copy(showInternetSyncModal = false) }
    fun showSnackbar(message: String) = _uiState.update { it.copy(snackbarMessage = message) }
    fun clearSnackbar() = _uiState.update { it.copy(snackbarMessage = null) }

    fun toggleTheme() {
        val next = !_uiState.value.isDark
        val themeStr = if (next) "dark" else "light"
        prefs.edit { putBoolean(KEY_IS_DARK, next) }
        _uiState.update { it.copy(isDark = next) }
        syncClient.send(SyncMessage.SetTheme(theme = themeStr))
        if (store.recordOutboxOps) {
            viewModelScope.launch(dbDispatcher) {
                store.enqueueOutboxOp(WbOpPayload.SetActiveState(theme = themeStr))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Notebook & section CRUD (Android-authoritative)
    // ---------------------------------------------------------------------------------------

    fun selectSection(notebookId: String, sectionId: String) {
        _uiState.update { it.copy(showNotebooksDrawer = false) }
        viewModelScope.launch { activateSection(withContext(dbDispatcher) { store.setActiveSection(notebookId, sectionId) }) }
    }

    fun createNotebook(name: String, color: String, workDir: String = "") {
        if (name.isBlank()) return
        mutateHierarchy { store.createNotebook(name = name, color = color, workDir = workDir) }
    }

    fun setNotebookPath(notebookId: String, workDir: String) {
        viewModelScope.launch {
            val manifest = withContext(dbDispatcher) { store.setNotebookPath(notebookId, workDir) }
            applyManifestToState(manifest)
            pushWorkspaceSync(manifest)
            syncClient.sendDatabaseSnapshot()
        }
    }

    fun addNotebookSource(notebookId: String, sourceName: String, sourceSha256: String, pageCount: Int, kind: String = "pdf") {
        viewModelScope.launch {
            val manifest = withContext(dbDispatcher) {
                store.addNotebookSource(
                    notebookId = notebookId,
                    sha256 = sourceSha256,
                    name = sourceName,
                    kind = kind,
                    pageCount = pageCount,
                )
            }
            applyManifestToState(manifest)
            val nb = manifest.notebooks.first { it.id == notebookId }
            syncClient.send(SyncMessage.SyncNotebookSources(nb.id, nb.sources, nb.activeSourceSha256))
            syncClient.sendDatabaseSnapshot()
            internetSyncClient.uploadSourceBlobAsync(notebookId, sourceSha256)
        }
    }

    fun selectNotebookSource(notebookId: String, sourceSha256: String) {
        viewModelScope.launch {
            val manifest = withContext(dbDispatcher) { store.selectNotebookSource(notebookId, sourceSha256) }
            applyManifestToState(manifest)
            val nb = manifest.notebooks.first { it.id == notebookId }
            syncClient.send(SyncMessage.SyncNotebookSources(nb.id, nb.sources, nb.activeSourceSha256))
        }
    }

    /**
     * Makes [sourceSha256] the current PDF and its notebook the open one, because the reader and its
     * crop-to-canvas action both work on the open notebook. [onReady] runs once both are in place.
     */
    fun openNotebookSource(notebookId: String, sourceSha256: String, onReady: () -> Unit) {
        viewModelScope.launch {
            if (notebookId != _uiState.value.activeNotebookId) {
                val sectionId = _uiState.value.notebooks.first { it.id == notebookId }.sections.first().id
                activateSection(withContext(dbDispatcher) { store.setActiveSection(notebookId, sectionId) })
            }
            val manifest = withContext(dbDispatcher) { store.selectNotebookSource(notebookId, sourceSha256) }
            applyManifestToState(manifest)
            val nb = manifest.notebooks.first { it.id == notebookId }
            syncClient.send(SyncMessage.SyncNotebookSources(nb.id, nb.sources, nb.activeSourceSha256))
            onReady()
        }
    }

    fun removeNotebookSource(notebookId: String, sourceSha256: String) {
        viewModelScope.launch {
            val manifest = withContext(dbDispatcher) { store.removeNotebookSource(notebookId, sourceSha256) }
            applyManifestToState(manifest)
            val nb = manifest.notebooks.first { it.id == notebookId }
            syncClient.send(SyncMessage.SyncNotebookSources(nb.id, nb.sources, nb.activeSourceSha256))
            syncClient.sendDatabaseSnapshot()
        }
    }

    fun recordSourcePageOpened(notebookId: String, sourceSha256: String, pageIndex: Int) {
        if (notebookId.isBlank() || sourceSha256.isBlank()) return
        viewModelScope.launch {
            val manifest = withContext(dbDispatcher) { store.recordSourcePageOpened(notebookId, sourceSha256, pageIndex) }
            applyManifestToState(manifest)
            val nb = manifest.notebooks.firstOrNull { it.id == notebookId } ?: return@launch
            syncClient.send(SyncMessage.SyncNotebookSources(nb.id, nb.sources, nb.activeSourceSha256))
        }
    }

    fun renameNotebook(notebookId: String, name: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            val manifest = withContext(dbDispatcher) { store.renameNotebook(notebookId, name) }
            applyManifestToState(manifest)
            pushWorkspaceSync(manifest)
            syncClient.sendDatabaseSnapshot()
        }
    }

    fun deleteNotebook(notebookId: String) = mutateHierarchy { store.deleteNotebook(notebookId) }

    fun createSection(notebookId: String, name: String) {
        if (name.isBlank()) return
        mutateHierarchy { store.createSection(notebookId, name) }
    }

    fun renameSection(notebookId: String, sectionId: String, name: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            val manifest = withContext(dbDispatcher) { store.renameSection(notebookId, sectionId, name) }
            applyManifestToState(manifest)
            pushWorkspaceSync(manifest)
            syncClient.sendDatabaseSnapshot()
        }
    }

    fun deleteSection(notebookId: String, sectionId: String) =
        mutateHierarchy { store.deleteSection(notebookId, sectionId) }

    // ---------------------------------------------------------------------------------------
    // Courses
    // ---------------------------------------------------------------------------------------

    /** Opens the note of a published chapter, or makes it the first time. */
    fun openChapter(notebookId: String, courseRef: String) {
        dismissNotebooksDrawer()
        val title = course.libraryChapters.value[notebookId]?.firstOrNull { it.ref == courseRef }?.title ?: return
        mutateHierarchy { store.openCourseSection(notebookId, courseRef, NoteTag.CHAPTER, title) }
    }

    /** Opens the quiz note of the chapter that is open, or makes it the first time. */
    fun startQuiz() {
        val state = _uiState.value
        val section = state.notebooks.firstOrNull { it.id == state.activeNotebookId }
            ?.sections?.firstOrNull { it.id == state.activeSectionId } ?: return
        mutateHierarchy {
            store.openCourseSection(state.activeNotebookId, section.courseRef, NoteTag.QUIZ, "Quiz: ${section.name}")
        }
    }

    /** Also true in the moment before [CourseController.note] has loaded. */
    fun isCourseNoteOpen(): Boolean = with(_uiState.value) {
        OpenNote(notebooks, activeNotebookId, activeSectionId).section?.tag?.isNotBlank() == true
    }

    /** False while another note is still loading. Pages must not be added then. */
    fun isOnCanvas(sectionId: String): Boolean =
        appliedSectionKey?.sectionId == sectionId && _uiState.value.activeSectionId == sectionId

    /**
     * Copies the prompt that asks Claude to check, sends the newest strokes to the server, then calls
     * [onReady] so the prompt can be shared.
     */
    fun checkWithClaude(note: CourseNote, kpId: String?, onReady: (prompt: String) -> Unit) {
        val prompt = checkPrompt(note, kpId)
        commitCanvasStrokes?.invoke()
        val clipboard = getApplication<Application>().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Whiteboard2", prompt))
        viewModelScope.launch {
            withContext(dbDispatcher) {} // the strokes above are in the outbox after this
            val sync = internetSyncClient.state.value
            val problem = when {
                !sync.credentials.isPaired -> "Internet Sync is off, so Claude can't see this note."
                sync.credentials.role != DeviceRole.WRITER -> "Another device is the writer, so Claude can't see this note."
                else -> {
                    val sent = viewModelScope.async(Dispatchers.IO) {
                        runCatching { internetSyncClient.flushOutboxNow() }.isSuccess && store.countOutbox() == 0
                    }
                    if (withTimeoutOrNull(SEND_WAIT_MS) { sent.await() } == true) {
                        null
                    } else {
                        "Your last strokes aren't on the server yet. Wait for sync before you send this."
                    }
                }
            }
            showSnackbar(problem ?: "Copied. Send it to Claude.")
            onReady(prompt)
        }
    }

    private fun mutateHierarchy(mutation: () -> NotebookManifest) {
        viewModelScope.launch {
            val prevKey = currentSectionKey()
            applyHierarchyMutation(withContext(dbDispatcher) { mutation() }, prevKey)
            syncClient.sendDatabaseSnapshot()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Persistence (O(1) incremental SQLite WAL)
    // ---------------------------------------------------------------------------------------

    fun flushActiveDocument() {
        val key = appliedSectionKey ?: return
        val doc = activeDocumentProvider?.invoke() ?: return
        viewModelScope.launch(dbDispatcher) { store.updatePortraitSheetHeight(key.sectionId, doc.canvasHeight) }
    }

    fun persistRemoteStroke(sectionId: String, pageIndex: Int, stroke: InkStroke) {
        viewModelScope.launch(dbDispatcher) {
            store.insertStrokesAtPageIndex(sectionId, pageIndex, listOf(stroke.toWb()))
        }
    }

    // ---------------------------------------------------------------------------------------
    // PDF export
    // ---------------------------------------------------------------------------------------

    fun requestExportPdf() {
        val doc = activeDocumentProvider?.invoke() ?: return
        _uiState.update { it.copy(exportPreviewDocument = doc) }
    }

    fun dismissExportModal() = _uiState.update { it.copy(exportPreviewDocument = null) }

    fun confirmExportPdf(context: Context, selectedPageIndices: List<Int>) {
        val state = _uiState.value
        val doc = state.exportPreviewDocument!!
        val title = state.notebookSectionLabel
        val notebook = state.notebooks.first { it.id == state.activeNotebookId }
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

    private fun sectionId(): String = _uiState.value.activeSectionId

    fun sendWetStrokeBegin(pageIndex: Int, strokeId: String, tool: InkTool, color: String, size: Float, point: InkPoint) =
        syncClient.sendStrokeBegin(sectionId(), pageIndex, strokeId, tool.toWb(), color, size, point.toWb())

    fun sendWetStrokePoints(pageIndex: Int, strokeId: String, points: List<InkPoint>) =
        syncClient.queueStrokePoints(sectionId(), pageIndex, strokeId, points.map { it.toWb() })

    fun sendWetStrokeEnd(pageIndex: Int, strokeId: String) =
        syncClient.sendStrokeEnd(sectionId(), pageIndex, strokeId)

    fun sendStrokeCommitted(pageIndex: Int, stroke: InkStroke) {
        val section = sectionId()
        val wb = stroke.toWb()
        viewModelScope.launch(dbDispatcher) { store.insertStrokesAtPageIndex(section, pageIndex, listOf(wb)) }
        syncClient.send(SyncMessage.AddStrokes(section, pageIndex, listOf(SyncStroke.fromWbStroke(wb))))
    }

    fun sendStrokesErased(pageIndex: Int, strokeIds: List<String>) {
        val section = sectionId()
        viewModelScope.launch(dbDispatcher) { store.deleteStrokes(section, strokeIds) }
        syncClient.send(SyncMessage.EraseStrokes(section, pageIndex, strokeIds))
    }

    fun sendImageAdded(pageIndex: Int, image: InkImage) {
        val section = sectionId()
        val wb = image.toWb()
        viewModelScope.launch(dbDispatcher) {
            val sha = store.insertPageImage(section, pageIndex, wb)
            internetSyncClient.uploadImageBlobAsync(sha, image.pngBytes)
        }
        syncClient.send(SyncMessage.AddImage(section, pageIndex, wb))
    }

    fun sendImageMovedAcrossPages(fromPageIndex: Int, toPageIndex: Int, image: InkImage) {
        val section = sectionId()
        val wb = image.toWb()
        viewModelScope.launch(dbDispatcher) {
            store.deletePageImage(section, image.id)
            val sha = store.insertPageImage(section, toPageIndex, wb)
            internetSyncClient.uploadImageBlobAsync(sha, image.pngBytes)
        }
        syncClient.send(SyncMessage.DeleteImage(section, fromPageIndex, image.id))
        syncClient.send(SyncMessage.AddImage(section, toPageIndex, wb))
    }

    fun sendImageUpdated(pageIndex: Int, image: InkImage) {
        val section = sectionId()
        viewModelScope.launch(dbDispatcher) {
            store.updatePageImage(section, image.id, image.x, image.y, image.width, image.height)
        }
        syncClient.send(
            SyncMessage.UpdateImage(
                sectionId = section,
                pageIndex = pageIndex,
                imageId = image.id,
                x = image.x,
                y = image.y,
                width = image.width,
                height = image.height,
            ),
        )
    }

    fun sendImageDeleted(pageIndex: Int, imageId: String) {
        val section = sectionId()
        viewModelScope.launch(dbDispatcher) { store.deletePageImage(section, imageId) }
        syncClient.send(SyncMessage.DeleteImage(section, pageIndex, imageId))
    }

    fun sendUndoRedoDelta(pageIndex: Int, added: List<InkStroke>, removedIds: List<String>) {
        val section = sectionId()
        val wbAdded = added.map { it.toWb() }
        viewModelScope.launch(dbDispatcher) {
            if (removedIds.isNotEmpty()) store.deleteStrokes(section, removedIds)
            if (wbAdded.isNotEmpty()) store.insertStrokesAtPageIndex(section, pageIndex, wbAdded)
        }
        if (removedIds.isNotEmpty()) syncClient.send(SyncMessage.EraseStrokes(section, pageIndex, removedIds))
        if (wbAdded.isNotEmpty()) {
            syncClient.send(SyncMessage.AddStrokes(section, pageIndex, wbAdded.map(SyncStroke::fromWbStroke)))
        }
    }

    fun sendPageAdded(pageId: String, background: PaperTemplate, tag: ScratchTag) {
        val section = sectionId()
        viewModelScope.launch(dbDispatcher) {
            store.addPage(section, pageId, background.toWb(), selectNewPage = true, tag = tag)
            applyManifestToState(store.loadManifest())
        }
        syncClient.send(SyncMessage.AddPage(section, pageId, background.toWb()))
        // AddPage can't say which problem the page is for, a snapshot can.
        // Posted, because the canvas may be in the middle of moving a picture to this page.
        if (tag.isScratch) viewModelScope.launch(Dispatchers.Main) { requestActiveSectionResync() }
    }

    fun sendPageDeleted(pageIndex: Int) {
        val section = sectionId()
        viewModelScope.launch(dbDispatcher) {
            store.deletePage(section, pageIndex)
            applyManifestToState(store.loadManifest())
        }
        syncClient.send(SyncMessage.DeletePage(section, pageIndex))
    }

    fun sendPageSelected(pageIndex: Int) {
        val section = sectionId()
        viewModelScope.launch(dbDispatcher) { store.setActivePage(section, pageIndex) }
        syncClient.send(SyncMessage.SelectPage(section, pageIndex))
    }

    fun sendPageCleared(pageIndex: Int) {
        val section = sectionId()
        viewModelScope.launch(dbDispatcher) { store.clearPage(section, pageIndex) }
        syncClient.send(SyncMessage.ClearPage(section, pageIndex))
    }

    fun sendPaperTemplateChanged(pageIndex: Int, background: PaperTemplate) {
        val section = sectionId()
        viewModelScope.launch(dbDispatcher) { store.setPageBackground(section, pageIndex, background.toWb()) }
        syncClient.send(SyncMessage.SetBackground(section, pageIndex, background.toWb()))
    }

    fun openQalcOnDesktop(pageIndex: Int) {
        if (!syncClient.isConnected()) return
        val state = _uiState.value
        val notebook = state.notebooks.first { it.id == state.activeNotebookId }
        val section = notebook.sections.first { it.id == state.activeSectionId }
        syncClient.send(
            SyncMessage.OpenQalc(
                notebookName = notebook.name,
                sectionName = section.name,
                pageIndex = pageIndex,
                notebookPath = notebook.workDir,
            ),
        )
    }

    fun requestActiveSectionResync() {
        val key = currentSectionKey()
        if (!syncClient.isConnected()) return
        viewModelScope.launch {
            val doc = withContext(Dispatchers.Main.immediate) { activeSyncDocumentProvider!!.invoke().toWb() }
            withContext(Dispatchers.IO) { sendSectionSnapshot(key, sectionTitle(_uiState.value.notebooks, key), doc) }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Android -> desktop authoritative sync helpers
    // ---------------------------------------------------------------------------------------

    private fun currentSectionKey(): SectionKey =
        _uiState.value.let { SectionKey(it.activeNotebookId, it.activeSectionId) }

    private fun sectionTitle(notebooks: List<Notebook>, key: SectionKey): String =
        notebooks.first { it.id == key.notebookId }.sections.first { it.id == key.sectionId }.name

    private fun sendSectionSnapshot(key: SectionKey, title: String, document: WbDocument) {
        syncClient.send(
            SyncMessage.SectionSnapshot(
                notebookId = key.notebookId,
                sectionId = key.sectionId,
                title = title,
                activePage = document.activePage,
                pages = document.pages.map(SyncPage::fromWbPage),
                rev = snapshotRevCounter.incrementAndGet(),
                portraitSheetHeight = document.canvasHeight,
            ),
        )
    }

    private suspend fun pushAuthoritativeWorkspaceAndSnapshot() {
        val manifest = withContext(dbDispatcher) { store.loadManifest() }
        applyManifestToState(manifest)
        pushWorkspaceSync(manifest)
        val key = SectionKey(manifest.activeNotebookId, manifest.activeSectionId)
        if (appliedSectionKey == key) {
            requestActiveSectionResync()
        } else {
            pendingSnapshotKey = key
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
                    activeSectionId = manifest.activeSectionId,
                    theme = theme,
                ),
            )
        }
    }

    private suspend fun activateSection(manifest: NotebookManifest) {
        val key = SectionKey(manifest.activeNotebookId, manifest.activeSectionId)
        if (key != currentSectionKey()) commitCanvasStrokes?.invoke()
        applyManifestToState(manifest)
        if (syncClient.isConnected()) {
            syncClient.send(SyncMessage.SelectSection(key.notebookId, key.sectionId))
        }
        if (appliedSectionKey == key) {
            requestActiveSectionResync()
        } else {
            val doc = withContext(dbDispatcher) { store.loadSectionDocument(key.sectionId) }
            if (syncClient.isConnected()) pendingSnapshotKey = key
            emitDocumentLoad(key, doc)
        }
    }

    private suspend fun applyHierarchyMutation(manifest: NotebookManifest, prevKey: SectionKey) {
        val nextKey = SectionKey(manifest.activeNotebookId, manifest.activeSectionId)
        val prevSectionExists = manifest.notebooks.any { nb ->
            nb.id == prevKey.notebookId && nb.sections.any { it.id == prevKey.sectionId }
        }
        if (nextKey != prevKey && prevSectionExists) commitCanvasStrokes?.invoke()
        applyManifestToState(manifest)
        pushWorkspaceSync(manifest)
        if (nextKey != prevKey) {
            val doc = withContext(dbDispatcher) { store.loadSectionDocument(nextKey.sectionId) }
            if (syncClient.isConnected()) pendingSnapshotKey = nextKey
            emitDocumentLoad(nextKey, doc)
        }
    }

    // ---------------------------------------------------------------------------------------
    // Inbound: desktop -> Android
    // ---------------------------------------------------------------------------------------

    private suspend fun handleInbound(message: SyncMessage) {
        when (message) {
            is SyncMessage.CreateNotebook -> {
                val prevKey = currentSectionKey()
                val manifest = withContext(dbDispatcher) {
                    store.createNotebook(
                        name = message.name,
                        color = message.color,
                        workDir = message.workDir,
                        id = message.id,
                    )
                }
                applyHierarchyMutation(manifest, prevKey)
            }
            is SyncMessage.SetNotebookPath -> {
                val manifest = withContext(dbDispatcher) { store.setNotebookPath(message.notebookId, message.workDir) }
                applyManifestToState(manifest)
                pushWorkspaceSync(manifest)
            }
            is SyncMessage.RenameNotebook -> {
                val manifest = withContext(dbDispatcher) { store.renameNotebook(message.notebookId, message.name) }
                applyManifestToState(manifest)
                pushWorkspaceSync(manifest)
            }
            is SyncMessage.DeleteNotebook -> {
                val prevKey = currentSectionKey()
                applyHierarchyMutation(withContext(dbDispatcher) { store.deleteNotebook(message.notebookId) }, prevKey)
            }
            is SyncMessage.CreateSection -> {
                val prevKey = currentSectionKey()
                val manifest = withContext(dbDispatcher) {
                    store.createSection(message.notebookId, message.name, message.id)
                }
                applyHierarchyMutation(manifest, prevKey)
            }
            is SyncMessage.RenameSection -> {
                val manifest = withContext(dbDispatcher) {
                    store.renameSection(message.notebookId, message.sectionId, message.name)
                }
                applyManifestToState(manifest)
                pushWorkspaceSync(manifest)
            }
            is SyncMessage.DeleteSection -> {
                val prevKey = currentSectionKey()
                val manifest = withContext(dbDispatcher) { store.deleteSection(message.notebookId, message.sectionId) }
                applyHierarchyMutation(manifest, prevKey)
            }
            is SyncMessage.SelectSection ->
                activateSection(withContext(dbDispatcher) { store.setActiveSection(message.notebookId, message.sectionId) })
            is SyncMessage.SetTheme -> {
                val dark = message.theme != "light"
                prefs.edit { putBoolean(KEY_IS_DARK, dark) }
                _uiState.update { it.copy(isDark = dark) }
            }
            is SyncMessage.StrokeBegin -> emitIfActiveSection(message.sectionId, message)
            is SyncMessage.StrokePoints -> emitIfActiveSection(message.sectionId, message)
            is SyncMessage.StrokeEnd -> emitIfActiveSection(message.sectionId, message)
            is SyncMessage.AddStrokes -> {
                withContext(dbDispatcher) {
                    store.insertStrokesAtPageIndex(message.sectionId, message.pageIndex, message.strokes.map { it.toWbStroke() })
                }
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.EraseStrokes -> {
                withContext(dbDispatcher) { store.deleteStrokes(message.sectionId, message.strokeIds) }
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.AddPage -> {
                val manifest = withContext(dbDispatcher) {
                    store.addPage(message.sectionId, message.pageId, message.background, selectNewPage = false)
                    store.loadManifest()
                }
                applyManifestToState(manifest)
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.DeletePage -> {
                val manifest = withContext(dbDispatcher) {
                    store.deletePage(message.sectionId, message.pageIndex)
                    store.loadManifest()
                }
                applyManifestToState(manifest)
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.SelectPage -> {
                withContext(dbDispatcher) { store.setActivePage(message.sectionId, message.pageIndex) }
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.ClearPage -> {
                withContext(dbDispatcher) { store.clearPage(message.sectionId, message.pageIndex) }
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.SetBackground -> {
                withContext(dbDispatcher) { store.setPageBackground(message.sectionId, message.pageIndex, message.background) }
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.AddImage -> {
                withContext(dbDispatcher) { store.insertPageImage(message.sectionId, message.pageIndex, message.image) }
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.UpdateImage -> {
                withContext(dbDispatcher) {
                    store.updatePageImage(message.sectionId, message.imageId, message.x, message.y, message.width, message.height)
                }
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.DeleteImage -> {
                withContext(dbDispatcher) { store.deletePageImage(message.sectionId, message.imageId) }
                emitIfActiveSection(message.sectionId, message)
            }
            is SyncMessage.RequestSource -> {
                viewModelScope.launch(Dispatchers.IO) {
                    streamPdfToDesktop(message.notebookId, message.sourceSha256)
                }
            }
            is SyncMessage.QalcError -> _qalcErrors.emit(message.message)
            is SyncMessage.SyncNotebookSources,
            is SyncMessage.WorkspaceSync,
            is SyncMessage.SectionSnapshot,
            is SyncMessage.Hello,
            is SyncMessage.Ping,
            is SyncMessage.Pong,
            is SyncMessage.OpenQalc,
            -> Unit
        }
    }

    private fun pdfFileFor(notebookId: String, sha256: String): File {
        val pdfsDir = File(getApplication<Application>().filesDir, "pdfs")
        val bySha = File(pdfsDir, "$sha256.pdf")
        return if (bySha.isFile) bySha else File(pdfsDir, "$notebookId.pdf")
    }

    private fun streamPdfToDesktop(notebookId: String, expectedSha256: String) {
        val source = _uiState.value.notebooks.firstOrNull { it.id == notebookId }
            ?.sources?.firstOrNull { it.sha256 == expectedSha256 }
        if (source != null && isCourseKind(source.kind)) return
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

    private suspend fun emitIfActiveSection(sectionId: String, message: SyncMessage) {
        if (sectionId == _uiState.value.activeSectionId) _remoteCanvasEvents.emit(message)
    }

    private fun applyManifestToState(manifest: NotebookManifest) {
        _uiState.update {
            it.copy(
                notebooks = manifest.notebooks,
                activeNotebookId = manifest.activeNotebookId,
                activeSectionId = manifest.activeSectionId,
            )
        }
    }

    /**
     * Shows notebooks and sources that the hub changed. The open note is left alone: it may be changing
     * right now, and strokes are saved to the note that the state names.
     */
    private fun refreshNotebooks() {
        viewModelScope.launch(dbDispatcher) {
            val manifest = store.loadManifest()
            _uiState.update { it.copy(notebooks = manifest.notebooks) }
        }
    }

    private fun emitDocumentLoad(key: SectionKey, doc: WbDocument) {
        _documentLoadEvent.value = DocumentLoadEvent(docVersionCounter.incrementAndGet(), key, doc.toInk())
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
        store.close()
        super.onCleared()
    }

    private companion object {
        const val PREFS_NAME = "whiteboard2_app_prefs"
        const val KEY_IS_DARK = "is_dark"
        const val SEND_WAIT_MS = 8_000L
    }
}

internal fun encodeQrMatrix(content: String): List<BooleanArray> {
    val hints = mapOf(EncodeHintType.MARGIN to 0)
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
    return List(matrix.height) { row ->
        BooleanArray(matrix.width) { col -> matrix.get(col, row) }
    }
}
