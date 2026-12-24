package com.whiteboard2.synccore

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

data class BlobStageStatus(
    val sha256: String,
    val status: String,
    val contentType: String,
    val totalBytes: Long,
    val chunkSize: Int,
    val totalChunks: Int,
    val uploadedChunks: List<Int>,
)

interface BlobStore {
    fun declare(
        tenantId: String,
        sha256: String,
        contentType: String,
        totalBytes: Long,
        chunkSize: Int,
        totalChunks: Int,
    ): BlobStageStatus

    fun putChunk(tenantId: String, sha256: String, chunkIndex: Int, bytes: ByteArray): List<Int>
    fun uploadedChunks(tenantId: String, sha256: String): List<Int>
    fun complete(tenantId: String, sha256: String, totalChunks: Int, expectedTotalBytes: Long): File
    fun resolve(tenantId: String, sha256: String): File?
    fun putBytes(tenantId: String, sha256: String, bytes: ByteArray): File
}

class LocalFsBlobStore(
    private val rootDir: File,
    private val maxBlobBytes: Long = 200L * 1024 * 1024,
) : BlobStore {

    init {
        rootDir.mkdirs()
    }

    private fun validateTenantId(tenantId: String) {
        if (tenantId.isBlank() || tenantId.any { it == '/' || it == '\\' || it == '.' }) {
            throw SyncException(400, "BAD_REQUEST", "Invalid tenantId: '$tenantId'")
        }
    }

    private fun finalFile(tenantId: String, sha256: String): File {
        validateTenantId(tenantId)
        CryptoUtil.validateSha256Hex(sha256)
        return File(File(File(rootDir, tenantId), sha256.substring(0, 2)), sha256)
    }

    private fun stageDir(tenantId: String, sha256: String): File {
        validateTenantId(tenantId)
        CryptoUtil.validateSha256Hex(sha256)
        return File(File(File(rootDir, ".staging"), tenantId), sha256)
    }

    override fun declare(
        tenantId: String,
        sha256: String,
        contentType: String,
        totalBytes: Long,
        chunkSize: Int,
        totalChunks: Int,
    ): BlobStageStatus {
        validateTenantId(tenantId)
        CryptoUtil.validateSha256Hex(sha256)
        if (totalBytes < 0 || totalBytes > maxBlobBytes) {
            throw SyncException(400, "BAD_REQUEST", "Blob totalBytes $totalBytes out of bounds (max $maxBlobBytes)")
        }
        if (chunkSize <= 0 || totalChunks <= 0) {
            throw SyncException(400, "BAD_REQUEST", "Invalid chunkSize=$chunkSize / totalChunks=$totalChunks")
        }
        val target = finalFile(tenantId, sha256)
        if (target.isFile) {
            return BlobStageStatus(
                sha256 = sha256,
                status = "complete",
                contentType = contentType,
                totalBytes = target.length(),
                chunkSize = chunkSize,
                totalChunks = totalChunks,
                uploadedChunks = (0 until totalChunks).toList(),
            )
        }
        stageDir(tenantId, sha256).mkdirs()
        return BlobStageStatus(
            sha256 = sha256,
            status = "staging",
            contentType = contentType,
            totalBytes = totalBytes,
            chunkSize = chunkSize,
            totalChunks = totalChunks,
            uploadedChunks = uploadedChunks(tenantId, sha256),
        )
    }

    override fun putChunk(tenantId: String, sha256: String, chunkIndex: Int, bytes: ByteArray): List<Int> {
        if (chunkIndex < 0) throw SyncException(400, "BAD_REQUEST", "Negative chunk index: $chunkIndex")
        val dir = stageDir(tenantId, sha256)
        dir.mkdirs()
        val tmp = File(dir, "chunk-$chunkIndex.tmp")
        val dst = File(dir, "chunk-$chunkIndex")
        tmp.writeBytes(bytes)
        Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return uploadedChunks(tenantId, sha256)
    }

    override fun uploadedChunks(tenantId: String, sha256: String): List<Int> {
        val dir = stageDir(tenantId, sha256)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles().orEmpty()
            .mapNotNull { file ->
                if (!file.name.startsWith("chunk-") || file.name.endsWith(".tmp")) null
                else file.name.removePrefix("chunk-").toIntOrNull()
            }
            .sorted()
    }

    override fun complete(tenantId: String, sha256: String, totalChunks: Int, expectedTotalBytes: Long): File {
        val target = finalFile(tenantId, sha256)
        if (target.isFile) return target
        val dir = stageDir(tenantId, sha256)
        target.parentFile.mkdirs()
        val tmp = File(target.parentFile, "$sha256.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        val buf = ByteArray(64 * 1024)
        try {
            tmp.outputStream().use { out ->
                for (i in 0 until totalChunks) {
                    val chunk = File(dir, "chunk-$i")
                    if (!chunk.isFile) {
                        throw SyncException(400, "BAD_REQUEST", "Missing chunk $i for blob $sha256")
                    }
                    chunk.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            written += n
                            if (written > maxBlobBytes) {
                                throw SyncException(400, "BAD_REQUEST", "Blob exceeds maxBlobBytes=$maxBlobBytes")
                            }
                        }
                    }
                }
            }
            if (expectedTotalBytes >= 0 && written != expectedTotalBytes) {
                throw SyncException(
                    400,
                    "HASH_MISMATCH",
                    "Assembled size $written != declared $expectedTotalBytes",
                )
            }
            val actualSha = digest.digest().toHexString()
            if (actualSha != sha256) {
                throw SyncException(400, "HASH_MISMATCH", "Expected sha256=$sha256 got $actualSha")
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            dir.deleteRecursively()
            return target
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    override fun resolve(tenantId: String, sha256: String): File? {
        val file = finalFile(tenantId, sha256)
        return if (file.isFile) file else null
    }

    override fun putBytes(tenantId: String, sha256: String, bytes: ByteArray): File {
        if (bytes.size.toLong() > maxBlobBytes) {
            throw SyncException(400, "BAD_REQUEST", "Blob size ${bytes.size} exceeds maxBlobBytes=$maxBlobBytes")
        }
        val target = finalFile(tenantId, sha256)
        val actualSha = CryptoUtil.sha256Hex(bytes)
        if (actualSha != sha256) {
            throw SyncException(400, "HASH_MISMATCH", "Expected sha256=$sha256 got $actualSha")
        }
        if (target.isFile) return target
        target.parentFile.mkdirs()
        val tmp = File(target.parentFile, "$sha256.tmp")
        tmp.writeBytes(bytes)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return target
    }
}
