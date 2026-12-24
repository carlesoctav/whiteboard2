package com.whiteboard2.app.notebooklm

import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

const val DEFAULT_NOTEBOOKLM_API_ORIGIN = "https://notebook.googleapis.com"
const val NOTEBOOKLM_UPLOAD_CHUNK_BYTES = 4 * 1024 * 1024 // 4 MiB

@Serializable
data class NotebookLmNotebook(
    val name: String,
    val displayName: String = "",
)

@Serializable
data class NotebookLmSource(
    val name: String,
    val displayName: String = "",
    val state: String = "",
)

@Serializable
private data class CreateNotebookRequest(
    val displayName: String,
)

@Serializable
private data class ListNotebooksResponse(
    val notebooks: List<NotebookLmNotebook> = emptyList(),
)

@Serializable
private data class UploadSourceStartRequest(
    val source: UploadSourceMetadata,
)

@Serializable
private data class UploadSourceMetadata(
    val displayName: String,
)

/**
 * Mobile-only OkHttp client for Google NotebookLM Enterprise / Consumer v1 API:
 * - `POST /v1/notebooks`
 * - `GET /v1/notebooks?pageSize=100`
 * - Resumable `UploadSource` (`POST /upload/v1/{notebookName}/sources:upload` -> 4 MiB chunk streaming
 *   WITHOUT Authorization header -> `GET /v1/{sourceName}` poll until `ACTIVE`).
 */
class NotebookLmClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val apiOrigin: String = DEFAULT_NOTEBOOKLM_API_ORIGIN,
    private val chunkSizeBytes: Int = NOTEBOOKLM_UPLOAD_CHUNK_BYTES,
    private val pollTimeoutMs: Long = 90_000L,
    private val pollInitialDelayMs: Long = 1_000L,
    private val pollMaxDelayMs: Long = 5_000L,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val pdfMediaType = "application/pdf".toMediaType()

    fun createNotebook(
        accessToken: String,
        projectId: String,
        displayName: String,
    ): NotebookLmNotebook {
        val body = json.encodeToString(CreateNotebookRequest.serializer(), CreateNotebookRequest(displayName))
            .toRequestBody(jsonMediaType)
        val request = Request.Builder()
            .url("${apiOrigin.trimEnd('/')}/v1/notebooks")
            .header("Authorization", "Bearer $accessToken")
            .header("x-goog-user-project", projectId)
            .post(body)
            .build()

        return httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("NotebookLM createNotebook failed (${response.code}): $text")
            }
            json.decodeFromString(NotebookLmNotebook.serializer(), text)
        }
    }

    fun listNotebooks(
        accessToken: String,
        projectId: String,
        pageSize: Int = 100,
    ): List<NotebookLmNotebook> {
        val request = Request.Builder()
            .url("${apiOrigin.trimEnd('/')}/v1/notebooks?pageSize=$pageSize")
            .header("Authorization", "Bearer $accessToken")
            .header("x-goog-user-project", projectId)
            .get()
            .build()

        return httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("NotebookLM listNotebooks failed (${response.code}): $text")
            }
            json.decodeFromString(ListNotebooksResponse.serializer(), text).notebooks
        }
    }

    suspend fun uploadSource(
        accessToken: String,
        projectId: String,
        notebookName: String,
        pdfFile: File,
        displayName: String,
        onProgress: (uploadedBytes: Long, totalBytes: Long, phase: String) -> Unit = { _, _, _ -> },
    ): NotebookLmSource {
        require(pdfFile.isFile) { "PDF file does not exist: ${pdfFile.absolutePath}" }
        val totalBytes = pdfFile.length()
        require(totalBytes > 0L) { "PDF file is empty: ${pdfFile.absolutePath}" }

        // Step 1: Start resumable upload session
        val uploadUrl = startResumableUpload(
            accessToken = accessToken,
            projectId = projectId,
            notebookName = notebookName,
            displayName = displayName,
            totalBytes = totalBytes,
        )

        // Step 2: Stream file in 4 MiB chunks WITHOUT Authorization header
        val uploadedSource = streamResumableChunks(
            uploadUrl = uploadUrl,
            pdfFile = pdfFile,
            totalBytes = totalBytes,
            onProgress = onProgress,
        )

        if (uploadedSource.state == "ACTIVE") {
            return uploadedSource
        }
        if (uploadedSource.state == "FAILED") {
            throw IOException("NotebookLM source processing failed for ${uploadedSource.name}")
        }

        // Step 3: Poll GET /v1/{sourceName} with backoff 1s..5s up to 90s
        onProgress(totalBytes, totalBytes, "Processing")
        return pollSourceUntilActive(
            accessToken = accessToken,
            projectId = projectId,
            sourceName = uploadedSource.name,
        )
    }

    private fun startResumableUpload(
        accessToken: String,
        projectId: String,
        notebookName: String,
        displayName: String,
        totalBytes: Long,
    ): String {
        val cleanNotebook = notebookName.trimStart('/')
        val body = json.encodeToString(
            UploadSourceStartRequest.serializer(),
            UploadSourceStartRequest(UploadSourceMetadata(displayName)),
        ).toRequestBody(jsonMediaType)

        val request = Request.Builder()
            .url("${apiOrigin.trimEnd('/')}/upload/v1/$cleanNotebook/sources:upload")
            .header("Authorization", "Bearer $accessToken")
            .header("x-goog-user-project", projectId)
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Header-Content-Length", totalBytes.toString())
            .header("X-Goog-Upload-Header-Content-Type", "application/pdf")
            .post(body)
            .build()

        return httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("NotebookLM resumable start failed (${response.code}): $text")
            }
            response.header("X-Goog-Upload-URL")
                ?: throw IOException("NotebookLM resumable start missing X-Goog-Upload-URL header")
        }
    }

    private fun streamResumableChunks(
        uploadUrl: String,
        pdfFile: File,
        totalBytes: Long,
        onProgress: (uploadedBytes: Long, totalBytes: Long, phase: String) -> Unit,
    ): NotebookLmSource {
        val buffer = ByteArray(chunkSizeBytes)
        var offset = 0L
        var finalBody: String? = null

        FileInputStream(pdfFile).use { input ->
            while (offset < totalBytes) {
                val toRead = minOf(chunkSizeBytes.toLong(), totalBytes - offset).toInt()
                var filled = 0
                while (filled < toRead) {
                    val read = input.read(buffer, filled, toRead - filled)
                    if (read <= 0) break
                    filled += read
                }
                if (filled <= 0) {
                    throw IOException("Unexpected EOF reading ${pdfFile.name} at offset $offset/$totalBytes")
                }

                val isLast = offset + filled >= totalBytes
                val command = if (isLast) "upload, finalize" else "upload"
                val chunkLength = filled

                val chunkBody = object : RequestBody() {
                    override fun contentType() = pdfMediaType
                    override fun contentLength(): Long = chunkLength.toLong()
                    override fun writeTo(sink: BufferedSink) {
                        sink.write(buffer, 0, chunkLength)
                    }
                }

                // Intentionally OMIT Authorization header on resumable upload URL chunks.
                val request = Request.Builder()
                    .url(uploadUrl)
                    .header("X-Goog-Upload-Command", command)
                    .header("X-Goog-Upload-Offset", offset.toString())
                    .post(chunkBody)
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw IOException(
                            "NotebookLM chunk upload failed at offset $offset (${response.code}): $text",
                        )
                    }
                    if (isLast) {
                        finalBody = text
                    }
                }

                offset += filled
                onProgress(offset, totalBytes, "Uploading")
            }
        }

        return parseSourceResponse(finalBody!!)
    }

    private suspend fun pollSourceUntilActive(
        accessToken: String,
        projectId: String,
        sourceName: String,
    ): NotebookLmSource {
        val cleanSource = sourceName.trimStart('/')
        val deadline = System.currentTimeMillis() + pollTimeoutMs
        var delayMs = pollInitialDelayMs

        while (true) {
            val source = getSource(accessToken, projectId, cleanSource)
            when (source.state) {
                "ACTIVE" -> return source
                "FAILED" -> throw IOException("NotebookLM source failed processing: $cleanSource")
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) {
                throw IOException("Timed out waiting for NotebookLM source $cleanSource (last state=${source.state})")
            }
            delay(minOf(delayMs, remaining))
            delayMs = (delayMs * 2L).coerceAtMost(pollMaxDelayMs)
        }
    }

    private fun getSource(
        accessToken: String,
        projectId: String,
        cleanSourceName: String,
    ): NotebookLmSource {
        val request = Request.Builder()
            .url("${apiOrigin.trimEnd('/')}/v1/$cleanSourceName")
            .header("Authorization", "Bearer $accessToken")
            .header("x-goog-user-project", projectId)
            .get()
            .build()

        return httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("NotebookLM getSource failed (${response.code}): $text")
            }
            parseSourceResponse(text)
        }
    }

    private fun parseSourceResponse(raw: String): NotebookLmSource {
        val root = json.parseToJsonElement(raw).jsonObject
        val sourceObj: JsonObject = root["source"]?.jsonObject ?: root
        return NotebookLmSource(
            name = sourceObj.getValue("name").jsonPrimitive.content,
            displayName = sourceObj["displayName"]?.jsonPrimitive?.content.orEmpty(),
            state = sourceObj["state"]?.jsonPrimitive?.content.orEmpty(),
        )
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
