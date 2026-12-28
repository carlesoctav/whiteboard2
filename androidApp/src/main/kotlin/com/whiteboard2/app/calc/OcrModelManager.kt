package com.whiteboard2.app.calc

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

sealed interface OcrModelState {
    data object NotDownloaded : OcrModelState
    data class Downloading(val progress: Float, val currentFile: String) : OcrModelState
    data object Ready : OcrModelState
    data class Error(val message: String) : OcrModelState
}

class OcrModelManager internal constructor(
    val modelDir: File,
    private val model: OcrModel,
    private val client: OkHttpClient = defaultHttpClient(),
) {
    internal constructor(context: Context, model: OcrModel) :
        this(File(context.filesDir, "models/${model.directory}"), model)

    private val files = model.files

    private val downloadMutex = Mutex()
    private val _state = MutableStateFlow(
        if (isReady()) OcrModelState.Ready else OcrModelState.NotDownloaded,
    )
    val state: StateFlow<OcrModelState> = _state.asStateFlow()

    // The hash is checked when downloading; hashing the files here would be too slow.
    fun isReady(): Boolean = files.all { it.isDownloaded() }

    private fun ModelFileSpec.isDownloaded(): Boolean = File(modelDir, name).length() == expectedBytes

    suspend fun download(): Boolean = downloadMutex.withLock {
        if (isReady()) {
            _state.value = OcrModelState.Ready
            return true
        }
        return withContext(Dispatchers.IO) {
            try {
                if (!modelDir.exists() && !modelDir.mkdirs()) {
                    throw IOException("Failed to create model directory: ${modelDir.absolutePath}")
                }
                val totalExpectedBytes = files.sumOf { it.expectedBytes }
                var completedBytes = 0L

                for (spec in files) {
                    ensureActive()
                    val target = File(modelDir, spec.name)
                    if (spec.isDownloaded()) {
                        completedBytes += spec.expectedBytes
                        continue
                    }
                    _state.value = OcrModelState.Downloading(
                        progress = (completedBytes.toFloat() / totalExpectedBytes).coerceIn(0f, 1f),
                        currentFile = spec.name,
                    )
                    downloadFileAtomically(
                        url = "${model.baseUrl.trimEnd('/')}/${spec.name}",
                        target = target,
                        spec = spec,
                        completedBefore = completedBytes,
                        totalExpectedBytes = totalExpectedBytes,
                    )
                    completedBytes += spec.expectedBytes
                }

                _state.value = OcrModelState.Ready
                true
            } catch (e: CancellationException) {
                _state.value = if (isReady()) OcrModelState.Ready else OcrModelState.NotDownloaded
                throw e
            } catch (e: Exception) {
                _state.value = OcrModelState.Error(e.message ?: e::class.java.simpleName)
                false
            }
        }
    }

    fun deleteModels() {
        for (spec in files) {
            File(modelDir, spec.name).delete()
            File(modelDir, "${spec.name}.tmp").delete()
        }
        _state.value = OcrModelState.NotDownloaded
    }

    private suspend fun downloadFileAtomically(
        url: String,
        target: File,
        spec: ModelFileSpec,
        completedBefore: Long,
        totalExpectedBytes: Long,
    ) {
        val tmp = File(modelDir, "${target.name}.tmp")
        tmp.delete()
        val request = Request.Builder().url(url).build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} downloading ${target.name}")
                }
                val body = response.body ?: throw IOException("Empty response body for ${target.name}")
                val fileTotal = body.contentLength().takeIf { it > 0L } ?: spec.expectedBytes
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var downloaded = 0L
                var lastReportedProgress = -1f

                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { output ->
                        while (true) {
                            kotlin.coroutines.coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read

                            val fileFraction = (downloaded.toFloat() / fileTotal).coerceIn(0f, 1f)
                            val overall = ((completedBefore + fileFraction * spec.expectedBytes) / totalExpectedBytes)
                                .coerceIn(0f, 0.999f)
                            if (overall - lastReportedProgress >= 0.005f) {
                                lastReportedProgress = overall
                                _state.value = OcrModelState.Downloading(overall, target.name)
                            }
                        }
                        output.flush()
                    }
                }
                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (sha256 != spec.sha256) {
                    throw IOException("${target.name} is damaged or is not the expected version")
                }
            }
            if (!tmp.renameTo(target)) {
                throw IOException("Failed to move ${tmp.name} into place as ${target.name}")
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
