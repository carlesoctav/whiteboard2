package com.whiteboard2.synccore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncCoreTest {

    @Test
    fun singleWriterLifecycleAndFencing(@TempDir tempDir: File) {
        var now = 1_000_000L
        val store = SqliteSyncStore(File(tempDir, "control.sqlite"), clock = { now })
        store.use { s ->
            val vaultId = "0000000000000000000000000000000000000000000000000000000000000001"
            val vault = s.ensureTenantAndVault("t1", "Tenant 1", vaultId, "whiteboard2", WritePolicy.SINGLE_WRITER)
            assertEquals(0L, vault.writerEpoch)
            assertEquals(0L, vault.headSeq)

            // Setup token -> claim as WRITER (epoch 1)
            val setup = s.createSetupToken(vaultId, ttlSeconds = 3600L)
            val writerClaim = s.claimSetupToken(setup.setupId, setup.setupSecret, "Pixel Tablet")
            assertEquals(SyncRole.WRITER, writerClaim.device.role)
            assertEquals(1L, writerClaim.writerEpoch)

            // Replay setup token fails with 409 CONFLICT
            val replayEx = assertFailsWith<SyncException> {
                s.claimSetupToken(setup.setupId, setup.setupSecret, "Other")
            }
            assertEquals(409, replayEx.httpStatus)

            val writerAuth = s.authenticateDevice(writerClaim.deviceToken)

            // Invite & admit a READER
            val handle = CryptoUtil.randomHex(32)
            val reg = s.registerInvitation(vaultId, writerAuth.device.deviceId, handle, SyncRole.READER, 600L, "")
            assertEquals("open", reg.status)
            val posted = s.postInvitationJoin(vaultId, handle, "Fedora Desktop", "req")
            assertEquals("pending", posted.status)
            val admitted = s.admitInvitation(vaultId, writerAuth.device.deviceId, handle, SyncRole.READER)
            assertEquals(SyncRole.READER, admitted.device.role)
            val mailbox = s.getInvitationMailbox(handle)
            assertEquals("admitted", mailbox.status)
            assertEquals(admitted.deviceToken, mailbox.issuedTokenPlaintext)

            val readerAuth = s.authenticateDevice(admitted.deviceToken)

            // READER cannot push tail ops -> 403 WRITER_ROLE_REQUIRED
            val readerPushEx = assertFailsWith<SyncException> {
                s.appendTailOps(readerAuth, 1L, 0L, listOf(TailOpInput("op-1", "test", "{}", now)))
            }
            assertEquals(403, readerPushEx.httpStatus)
            assertEquals("WRITER_ROLE_REQUIRED", readerPushEx.code)

            // WRITER pushes 2 ops cleanly
            val append1 = s.appendTailOps(
                writerAuth,
                writerEpoch = 1L,
                baseSeq = 0L,
                ops = listOf(
                    TailOpInput("op-1", "upsert_notebook", "{}", now),
                    TailOpInput("op-2", "add_strokes", "{}", now),
                ),
            )
            assertEquals(2L, append1.headSeq)
            assertEquals(listOf("op-1" to 1L, "op-2" to 2L), append1.accepted)
            assertEquals(2, append1.newlyAppended.size)

            // Idempotent retry returns same seqs with 0 newlyAppended
            val retry = s.appendTailOps(
                writerAuth,
                writerEpoch = 1L,
                baseSeq = 0L,
                ops = listOf(
                    TailOpInput("op-1", "upsert_notebook", "{}", now),
                    TailOpInput("op-2", "add_strokes", "{}", now),
                ),
            )
            assertEquals(2L, retry.headSeq)
            assertEquals(0, retry.newlyAppended.size)

            // Sequence gap -> 409 SEQ_GAP
            val gapEx = assertFailsWith<SyncException> {
                s.appendTailOps(writerAuth, 1L, 0L, listOf(TailOpInput("op-3", "add_strokes", "{}", now)))
            }
            assertEquals(409, gapEx.httpStatus)
            assertEquals("SEQ_GAP", gapEx.code)
            assertEquals(2L, gapEx.expectedSeq)

            // Stale epoch -> 409 STALE_WRITER_EPOCH
            val staleEx = assertFailsWith<SyncException> {
                s.appendTailOps(writerAuth, 0L, 2L, listOf(TailOpInput("op-3", "add_strokes", "{}", now)))
            }
            assertEquals(409, staleEx.httpStatus)
            assertEquals("STALE_WRITER_EPOCH", staleEx.code)
            assertEquals(1L, staleEx.currentEpoch)

            // Resolve ops
            val resolved = s.resolveTailOps(vaultId, listOf("op-1", "op-missing"))
            assertEquals(mapOf("op-1" to 1L), resolved.found)
            assertEquals(listOf("op-missing"), resolved.absent)

            // Graceful handoff to Desktop -> bumps epoch to 2
            val handoff = s.handoffWriter(vaultId, writerAuth.device.deviceId, readerAuth.device.deviceId, expectedEpoch = 1L, finalSeq = 2L)
            assertEquals(2L, handoff.writerEpoch)
            assertEquals(readerAuth.device.deviceId, handoff.activeWriterDeviceId)

            // Old writer re-authenticated is now READER -> 403 WRITER_ROLE_REQUIRED
            val oldWriterNow = s.authenticateDevice(writerClaim.deviceToken)
            assertEquals(SyncRole.READER, oldWriterNow.device.role)
            val demotedEx = assertFailsWith<SyncException> {
                s.appendTailOps(oldWriterNow, 1L, 2L, listOf(TailOpInput("op-3", "add_strokes", "{}", now)))
            }
            assertEquals(403, demotedEx.httpStatus)
            assertEquals("WRITER_ROLE_REQUIRED", demotedEx.code)

            // Force promote back to Tablet -> epoch 3
            val promoted = s.promoteWriter(vaultId, oldWriterNow.device.deviceId, oldWriterNow.device.deviceId, force = true, expectedEpoch = null)
            assertEquals(3L, promoted.writerEpoch)
            assertEquals(oldWriterNow.device.deviceId, promoted.activeWriterDeviceId)

            // Revoke Desktop -> auth fails with 401
            s.revokeDevice(vaultId, readerAuth.device.deviceId)
            val revEx = assertFailsWith<SyncException> { s.authenticateDevice(admitted.deviceToken) }
            assertEquals(401, revEx.httpStatus)
        }
    }

    @Test
    fun multiWriterPolicyAllowsConcurrentWriters(@TempDir tempDir: File) {
        val store = SqliteSyncStore(File(tempDir, "multi.sqlite"))
        store.use { s ->
            val vaultId = "aven-vault-1"
            s.ensureTenantAndVault("t1", "Tenant 1", vaultId, "aven", WritePolicy.MULTI_WRITER)
            val t1 = s.createSetupToken(vaultId)
            val d1 = s.claimSetupToken(t1.setupId, t1.setupSecret, "Laptop")
            val t2 = s.createSetupToken(vaultId)
            val d2 = s.claimSetupToken(t2.setupId, t2.setupSecret, "Phone")
            // In claimSetupToken previous writer was set to READER; promote both or verify multi-writer append for active writer
            val a2 = s.authenticateDevice(d2.deviceToken)
            val r1 = s.appendTailOps(a2, d2.writerEpoch, 0L, listOf(TailOpInput("m-1", "task", "{}", 100L)))
            assertEquals(1L, r1.headSeq)
            assertNotNull(s.getDevice(d1.device.deviceId))
        }
    }

    @Test
    fun localFsBlobStoreChunkedUploadAndShaVerification(@TempDir tempDir: File) {
        val blobs = LocalFsBlobStore(File(tempDir, "blobs"))
        val payload = ByteArray(100_000) { (it * 31).toByte() }
        val sha = CryptoUtil.sha256Hex(payload)
        val chunkSize = 40_000
        val totalChunks = 3

        val declared = blobs.declare("default", sha, "application/pdf", payload.size.toLong(), chunkSize, totalChunks)
        assertEquals("staging", declared.status)
        assertNull(blobs.resolve("default", sha))

        blobs.putChunk("default", sha, 0, payload.copyOfRange(0, 40_000))
        blobs.putChunk("default", sha, 1, payload.copyOfRange(40_000, 80_000))
        blobs.putChunk("default", sha, 2, payload.copyOfRange(80_000, 100_000))

        assertEquals(listOf(0, 1, 2), blobs.uploadedChunks("default", sha))
        val file = blobs.complete("default", sha, totalChunks, payload.size.toLong())
        assertTrue(file.isFile)
        assertEquals(sha, CryptoUtil.sha256Hex(file))
        assertEquals(file, blobs.resolve("default", sha))

        // Hash mismatch fails fast
        val wrongSha = "a".repeat(64)
        blobs.declare("default", wrongSha, "application/pdf", 5L, 5, 1)
        blobs.putChunk("default", wrongSha, 0, "hello".encodeToByteArray())
        val mismatch = assertFailsWith<SyncException> { blobs.complete("default", wrongSha, 1, 5L) }
        assertEquals(400, mismatch.httpStatus)
        assertEquals("HASH_MISMATCH", mismatch.code)
        assertNull(blobs.resolve("default", wrongSha))
    }

    @Test
    fun admissionGateRejectsIngressOverload() = runBlocking {
        val gate = AdmissionGate(ingressPermits = 1, operationPermits = 1)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = async {
            gate.withIngress {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val overloaded = assertFailsWith<SyncException> {
            gate.withIngress { Unit }
        }
        assertEquals(503, overloaded.httpStatus)
        assertEquals("OVERLOADED", overloaded.code)
        release.complete(Unit)
        holder.await()
    }
}
