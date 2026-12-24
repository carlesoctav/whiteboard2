package com.whiteboard2.synccore

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

const val SYNC_CORE_VERSION = 1

enum class WritePolicy(val dbValue: String) {
    SINGLE_WRITER("single_writer"),
    MULTI_WRITER("multi_writer");

    companion object {
        fun fromDb(raw: String): WritePolicy = entries.first { it.dbValue == raw }
    }
}

enum class SyncRole(val dbValue: String) {
    WRITER("WRITER"),
    READER("READER"),
    SERVICE_READER("SERVICE_READER");

    companion object {
        fun fromDb(raw: String): SyncRole = entries.first { it.dbValue == raw }
    }
}

class SyncException(
    val httpStatus: Int,
    val code: String,
    val detail: String? = null,
    val expectedSeq: Long? = null,
    val currentEpoch: Long? = null,
) : RuntimeException(if (detail != null) "$code: $detail" else code)

data class VaultRecord(
    val vaultId: String,
    val tenantId: String,
    val appKind: String,
    val writePolicy: WritePolicy,
    val encryptionMode: String,
    val activeWriterDeviceId: String?,
    val writerEpoch: Long,
    val headSeq: Long,
    val sourceSeq: Long,
    val createdAt: Long,
)

data class DeviceRecord(
    val deviceId: String,
    val vaultId: String,
    val deviceName: String,
    val role: SyncRole,
    val lastSeenAt: Long,
    val createdAt: Long,
    val revokedAt: Long = 0L,
)

data class AuthenticatedDevice(
    val device: DeviceRecord,
    val vault: VaultRecord,
)

data class CreatedSetupToken(
    val setupId: String,
    val setupSecret: String,
    val vaultId: String,
    val expiresAt: Long,
)

data class ClaimedSetupResult(
    val tenantId: String,
    val vaultId: String,
    val device: DeviceRecord,
    val deviceToken: String,
    val writerEpoch: Long,
    val headSeq: Long,
    val sourceSeq: Long,
)

data class PairingInvitationRecord(
    val inviteHandle: String,
    val vaultId: String,
    val inviterDeviceId: String,
    val role: SyncRole,
    val pskHash: String,
    val status: String,
    val joinerDeviceName: String?,
    val requestPayload: String?,
    val admittedDeviceId: String?,
    val issuedTokenPlaintext: String?,
    val expiresAt: Long,
    val createdAt: Long,
)

data class AdmittedInvitationResult(
    val inviteHandle: String,
    val device: DeviceRecord,
    val deviceToken: String,
)

data class BootstrapSessionRecord(
    val sessionId: String,
    val vaultId: String,
    val writerEpoch: Long,
    val status: String,
    val totalBytes: Long,
    val chunkSize: Int,
    val totalChunks: Int,
    val sha256: String,
    val baseSeq: Long,
    val headSeq: Long,
    val uploadedChunks: List<Int>,
    val expiresAt: Long,
    val publishedAt: Long,
)

data class TailOpInput(
    val opId: String,
    val opType: String,
    val payloadJson: String,
    val createdAt: Long,
)

data class VaultOpRecord(
    val vaultId: String,
    val seq: Long,
    val opId: String,
    val deviceId: String,
    val writerEpoch: Long,
    val opType: String,
    val payloadJson: String,
    val createdAt: Long,
)

data class TailAppendResult(
    val writerEpoch: Long,
    val headSeq: Long,
    val accepted: List<Pair<String, Long>>,
    val newlyAppended: List<VaultOpRecord>,
)

data class TailPullResult(
    val vault: VaultRecord,
    val ops: List<VaultOpRecord>,
    val hasMore: Boolean,
)

data class TailResolveResult(
    val found: Map<String, Long>,
    val absent: List<String>,
    val headSeq: Long,
    val writerEpoch: Long,
)

data class SourceOpRecord(
    val vaultId: String,
    val sourceSeq: Long,
    val opId: String,
    val opType: String,
    val payloadJson: String,
    val createdAt: Long,
)

data class SourcePullResult(
    val sourceSeq: Long,
    val ops: List<SourceOpRecord>,
    val hasMore: Boolean,
)

data class BlobMetaRecord(
    val tenantId: String,
    val sha256: String,
    val contentType: String,
    val totalBytes: Long,
    val chunkSize: Int,
    val totalChunks: Int,
    val status: String,
    val createdAt: Long,
    val completedAt: Long,
)

data class EpochTransitionResult(
    val vaultId: String,
    val activeWriterDeviceId: String,
    val writerEpoch: Long,
    val headSeq: Long,
)

sealed interface SyncEvent {
    val vaultId: String

    data class Head(
        override val vaultId: String,
        val writerEpoch: Long,
        val headSeq: Long,
        val writerDeviceId: String?,
    ) : SyncEvent

    data class SourceHead(
        override val vaultId: String,
        val sourceSeq: Long,
    ) : SyncEvent

    data class EpochChange(
        override val vaultId: String,
        val writerEpoch: Long,
        val activeWriterDeviceId: String?,
        val headSeq: Long,
    ) : SyncEvent
}

object CryptoUtil {
    private val rng = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(rng::nextBytes)

    fun randomHex(byteCount: Int): String = randomBytes(byteCount).toHexString()

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    fun sha256Hex(text: String): String = sha256Hex(text.encodeToByteArray())

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().toHexString()
    }

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.encodeToByteArray(), b.encodeToByteArray())

    fun validateSha256Hex(sha256: String) {
        if (sha256.length != 64 || !sha256.all { it in '0'..'9' || it in 'a'..'f' }) {
            throw SyncException(400, "BAD_REQUEST", "Invalid lowercase sha256 hex: '$sha256'")
        }
    }
}
