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

sealed interface Pix2TextModelState {
    data object NotDownloaded : Pix2TextModelState
    data class Downloading(val progress: Float, val currentFile: String) : Pix2TextModelState
    data object Ready : Pix2TextModelState
    data class Error(val message: String) : Pix2TextModelState
}

class Pix2TextModelManager internal constructor(
    val modelDir: File,
    private val client: OkHttpClient = defaultHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val files: List<ModelFileSpec> = REQUIRED_FILES,
) {
    constructor(context: Context) : this(File(context.filesDir, "models/pix2text-mfr-1.5"))

    val encoderFile: File = File(modelDir, ENCODER_FILENAME)
    val decoderFile: File = File(modelDir, DECODER_FILENAME)
    val tokenizerFile: File = File(modelDir, TOKENIZER_FILENAME)

    private val downloadMutex = Mutex()
    private val _state = MutableStateFlow(
        if (isReady()) Pix2TextModelState.Ready else Pix2TextModelState.NotDownloaded,
    )
    val state: StateFlow<Pix2TextModelState> = _state.asStateFlow()

    // The hash is checked when downloading; hashing 76 MB here would be too slow.
    fun isReady(): Boolean = files.all { it.isDownloaded() }

    private fun ModelFileSpec.isDownloaded(): Boolean = File(modelDir, name).length() == expectedBytes

    suspend fun download(): Boolean = downloadMutex.withLock {
        if (isReady()) {
            _state.value = Pix2TextModelState.Ready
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
                    _state.value = Pix2TextModelState.Downloading(
                        progress = (completedBytes.toFloat() / totalExpectedBytes).coerceIn(0f, 1f),
                        currentFile = spec.name,
                    )
                    downloadFileAtomically(
                        url = "${baseUrl.trimEnd('/')}/${spec.name}",
                        target = target,
                        spec = spec,
                        completedBefore = completedBytes,
                        totalExpectedBytes = totalExpectedBytes,
                    )
                    completedBytes += spec.expectedBytes
                }

                _state.value = Pix2TextModelState.Ready
                true
            } catch (e: CancellationException) {
                _state.value = if (isReady()) Pix2TextModelState.Ready else Pix2TextModelState.NotDownloaded
                throw e
            } catch (e: Exception) {
                _state.value = Pix2TextModelState.Error(e.message ?: e::class.java.simpleName)
                false
            }
        }
    }

    fun deleteModels() {
        for (spec in files) {
            File(modelDir, spec.name).delete()
            File(modelDir, "${spec.name}.tmp").delete()
        }
        _state.value = Pix2TextModelState.NotDownloaded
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
                                _state.value = Pix2TextModelState.Downloading(overall, target.name)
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

    internal data class ModelFileSpec(val name: String, val expectedBytes: Long, val sha256: String)

    companion object {
        private const val REVISION = "928261a34750281cffa45927c743468453486907"
        const val DEFAULT_BASE_URL =
            "https://huggingface.co/strangelab/pix2text-mfr-1.5-onnx-cache-fp16-storage/resolve/$REVISION"
        const val ENCODER_FILENAME = "encoder_model.onnx"
        const val DECODER_FILENAME = "decoder_model_merged.onnx"
        const val TOKENIZER_FILENAME = "tokenizer.json"

        private val REQUIRED_FILES = listOf(
            ModelFileSpec(ENCODER_FILENAME, 43_908_677L, "f8d8123a6cbfbbf6fc3c6a128a0b22813969e6ed76e3db53afe0a380e69a844e"),
            ModelFileSpec(DECODER_FILENAME, 32_196_694L, "bdaca28c930e12a3d1149cac5327047fc3e63f32ea62c3cd88f578b74199662f"),
            ModelFileSpec(TOKENIZER_FILENAME, 113_168L, "4ffbeb2143e6a38324bb6111b7a8109530d38a076a8439aa5777535f0a32758a"),
        )

        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
