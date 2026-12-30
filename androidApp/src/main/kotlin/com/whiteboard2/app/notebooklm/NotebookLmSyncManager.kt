package com.whiteboard2.app.notebooklm

import com.whiteboard2.app.data.AndroidWhiteboardStore
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

data class NotebookLmSyncProgress(
    val notebookId: String = "",
    val isRunning: Boolean = false,
    val statusText: String = "",
    val error: String? = null,
    val uploadedCount: Int = 0,
    val totalPendingCount: Int = 0,
)

/**
 * Mobile-only orchestrator for syncing a Whiteboard2 notebook + its attached PDFs to Google NotebookLM:
 * - Creates a NotebookLM notebook only if `externalNotebookId` is blank.
 * - Uploads only attached PDFs whose `externalSourceId` is blank (idempotent, zero duplicates).
 * - Persists `origin = "notebooklm"`, `externalNotebookId`, `externalSyncedAt`, and `externalSourceId`
 *   in `AndroidWhiteboardStore` (which also enqueues sync ops so readers see the NotebookLM/NLM badges).
 */
class NotebookLmSyncManager(
    private val authStore: NotebookLmAuthStore,
    private val store: AndroidWhiteboardStore,
    private val pdfFileResolver: (notebookId: String, sha256: String) -> File,
    private val httpClient: OkHttpClient = NotebookLmClient.defaultHttpClient(),
    private val client: NotebookLmClient = NotebookLmClient(httpClient = httpClient),
    private val onManifestUpdated: (NotebookManifest) -> Unit = {},
) {
    private val _progress = MutableStateFlow(NotebookLmSyncProgress())
    val progress: StateFlow<NotebookLmSyncProgress> = _progress.asStateFlow()

    suspend fun testConnection(): Int = withContext(Dispatchers.IO) {
        val (token, projectId) = authStore.getValidAccessToken(httpClient)
        client.listNotebooks(token, projectId).size
    }

    suspend fun syncNotebook(notebookId: String): Notebook = withContext(Dispatchers.IO) {
        _progress.value = NotebookLmSyncProgress(
            notebookId = notebookId,
            isRunning = true,
            statusText = "Authenticating...",
        )
        try {
            val (token, projectId) = authStore.getValidAccessToken(httpClient)
            var manifest = store.loadManifest()
            var notebook = manifest.notebooks.first { it.id == notebookId }

            var externalNotebookId = notebook.externalNotebookId
            if (externalNotebookId.isBlank()) {
                _progress.update { it.copy(statusText = "Creating notebook...") }
                val created = client.createNotebook(token, projectId, notebook.name)
                externalNotebookId = created.name
                manifest = store.updateNotebookExternalMeta(
                    notebookId = notebook.id,
                    origin = ORIGIN_NOTEBOOKLM,
                    externalNotebookId = externalNotebookId,
                    externalSyncedAt = System.currentTimeMillis(),
                )
                onManifestUpdated(manifest)
                notebook = manifest.notebooks.first { it.id == notebookId }
            }

            val pendingSources = notebook.pdfSources.filter { it.externalSourceId.isBlank() }
            _progress.update {
                it.copy(
                    uploadedCount = 0,
                    totalPendingCount = pendingSources.size,
                )
            }

            pendingSources.forEachIndexed { idx, source ->
                val step = "${idx + 1}/${pendingSources.size}"
                val pdfFile = pdfFileResolver(notebook.id, source.sha256)
                _progress.update { it.copy(statusText = "Uploading $step: ${source.name}...") }

                val uploaded = client.uploadSource(
                    accessToken = token,
                    projectId = projectId,
                    notebookName = externalNotebookId,
                    pdfFile = pdfFile,
                    displayName = source.name,
                    onProgress = { uploadedBytes, totalBytes, phase ->
                        val text = if (phase == "Processing") {
                            "Processing $step: ${source.name}..."
                        } else {
                            val pct = ((uploadedBytes * 100L) / totalBytes.coerceAtLeast(1L)).toInt()
                            "Uploading $step ($pct%): ${source.name}"
                        }
                        _progress.update { it.copy(statusText = text) }
                    },
                )

                manifest = store.updateNotebookSourceExternalMeta(
                    notebookId = notebook.id,
                    sha256 = source.sha256,
                    origin = ORIGIN_NOTEBOOKLM,
                    externalSourceId = uploaded.name,
                )
                onManifestUpdated(manifest)
                _progress.update { it.copy(uploadedCount = idx + 1) }
            }

            manifest = store.updateNotebookExternalMeta(
                notebookId = notebook.id,
                origin = ORIGIN_NOTEBOOKLM,
                externalNotebookId = externalNotebookId,
                externalSyncedAt = System.currentTimeMillis(),
            )
            onManifestUpdated(manifest)
            val updated = manifest.notebooks.first { it.id == notebookId }

            _progress.value = NotebookLmSyncProgress(
                notebookId = notebookId,
                isRunning = false,
                statusText = if (pendingSources.isEmpty()) "Synced" else "Synced (${pendingSources.size} source uploaded)",
                uploadedCount = pendingSources.size,
                totalPendingCount = pendingSources.size,
            )
            updated
        } catch (t: Throwable) {
            _progress.update {
                it.copy(
                    isRunning = false,
                    error = t.message ?: t.javaClass.simpleName,
                )
            }
            throw t
        }
    }

    fun clearStatus() {
        _progress.value = NotebookLmSyncProgress()
    }

    companion object {
        const val ORIGIN_NOTEBOOKLM = "notebooklm"
    }
}
