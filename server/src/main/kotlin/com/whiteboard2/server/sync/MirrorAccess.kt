package com.whiteboard2.server.sync

import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.WbDocument
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.synccore.VaultOpRecord
import java.io.File
import java.sql.Connection

data class MirrorMeta(
    val tenantId: String,
    val vaultId: String,
    val writerDeviceId: String?,
    val writerDeviceName: String?,
    val writerEpoch: Long,
    val syncSeq: Long,
    val sourceSeq: Long,
    val lastSyncedAt: Long,
    val writerOnline: Boolean,
)

data class RecentPageSummary(
    val notebookId: String,
    val notebookName: String,
    val sectionId: String,
    val sectionName: String,
    val pageId: String,
    val pageNumber: Int,
    val strokeCount: Int,
    val imageCount: Int,
    val isActive: Boolean,
    val updatedAt: Long,
)

data class MirrorSnapshot(
    val bytes: ByteArray,
    val sha256: String,
    val writerEpoch: Long,
    val syncSeq: Long,
    val sourceSeq: Long,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is MirrorSnapshot &&
                bytes.contentEquals(other.bytes) &&
                sha256 == other.sha256 &&
                writerEpoch == other.writerEpoch &&
                syncSeq == other.syncSeq &&
                sourceSeq == other.sourceSeq
            )

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + sha256.hashCode()
        result = 31 * result + writerEpoch.hashCode()
        result = 31 * result + syncSeq.hashCode()
        result = 31 * result + sourceSeq.hashCode()
        return result
    }
}

interface WhiteboardReadStore {
    fun readManifest(vaultId: String): NotebookManifest
    fun readRecentPages(vaultId: String, limit: Int): List<RecentPageSummary>
    fun readDocument(vaultId: String, sectionId: String): WbDocument
}

interface MirrorAccess {
    fun defaultVaultId(): String
    fun getMirrorMeta(vaultId: String): MirrorMeta
    fun mirrorDbFile(vaultId: String): File?
    fun openReadOnlyConnection(vaultId: String): Connection
    fun resolveBlobFile(tenantId: String, sha256: String): File?
    fun putBlobBytes(tenantId: String, sha256: String, contentType: String, bytes: ByteArray): File

    fun appendCreateNotebookSourceOp(
        vaultId: String,
        notebookId: String,
        name: String,
        colorHex: String,
        origin: String = "mcp",
    ): SourceOpEnvelope

    fun appendAttachSourceOp(
        vaultId: String,
        notebookId: String,
        sha256: String,
        filename: String,
        pageCount: Int,
        kind: String = "pdf",
        origin: String = "mcp",
        externalSourceId: String = "",
        externalUrl: String = "",
    ): SourceOpEnvelope
}

interface VaultMirrorProjector : MirrorAccess, WhiteboardReadStore {
    fun publishBaseline(vaultId: String, writerEpoch: Long, sourceFile: File)
    fun createConsistentSnapshot(vaultId: String): MirrorSnapshot
    fun applyVaultOps(vaultId: String, writerEpoch: Long, ops: List<VaultOpRecord>)
    fun carryForwardMirrorOnEpochBump(vaultId: String, newEpoch: Long)
}
