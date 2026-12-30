package com.whiteboard2.server.sync

import com.whiteboard2.sync.wire.AcceptedOp
import com.whiteboard2.sync.wire.BlobCompleteRequest
import com.whiteboard2.sync.wire.BlobDeclareRequest
import com.whiteboard2.sync.wire.BlobDeclareResponse
import com.whiteboard2.sync.wire.BlobStatusResponse
import com.whiteboard2.sync.wire.BootstrapDeclareRequest
import com.whiteboard2.sync.wire.BootstrapDeclareResponse
import com.whiteboard2.sync.wire.BootstrapPublishRequest
import com.whiteboard2.sync.wire.BootstrapStatusResponse
import com.whiteboard2.sync.wire.DeviceInfo
import com.whiteboard2.sync.wire.DeviceListResponse
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.EpochTransitionResponse
import com.whiteboard2.sync.wire.HandoffRequest
import com.whiteboard2.sync.wire.INTERNET_SYNC_PROTOCOL_VERSION
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.InviteAdmitRequest
import com.whiteboard2.sync.wire.InviteAdmitResponse
import com.whiteboard2.sync.wire.InviteCancelResponse
import com.whiteboard2.sync.wire.InviteMailboxResponse
import com.whiteboard2.sync.wire.InvitePostRequest
import com.whiteboard2.sync.wire.InviteRegisterRequest
import com.whiteboard2.sync.wire.InviteRegisterResponse
import com.whiteboard2.sync.wire.MAX_BLOB_BYTES
import com.whiteboard2.sync.wire.PromoteWriterRequest
import com.whiteboard2.sync.wire.RevokeDeviceRequest
import com.whiteboard2.sync.wire.SetupClaimRequest
import com.whiteboard2.sync.wire.SetupClaimResponse
import com.whiteboard2.sync.wire.SourceAttachRequest
import com.whiteboard2.sync.wire.SourceCreateNotebookRequest
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourcePullResponse
import com.whiteboard2.sync.wire.SyncErrorBody
import com.whiteboard2.sync.wire.SyncErrorCode
import com.whiteboard2.sync.wire.SyncFeaturesResponse
import com.whiteboard2.sync.wire.SyncPaths
import com.whiteboard2.sync.wire.SyncSseEvent
import com.whiteboard2.sync.wire.TailAppendRequest
import com.whiteboard2.sync.wire.TailAppendResponse
import com.whiteboard2.sync.wire.TailPullResponse
import com.whiteboard2.sync.wire.TailResolveRequest
import com.whiteboard2.sync.wire.TailResolveResponse
import com.whiteboard2.sync.wire.VaultOpEnvelope
import com.whiteboard2.synccore.AuthenticatedDevice
import com.whiteboard2.synccore.BootstrapSessionRecord
import com.whiteboard2.synccore.CryptoUtil
import com.whiteboard2.synccore.DeviceRecord
import com.whiteboard2.synccore.SyncEvent
import com.whiteboard2.synccore.SyncException
import com.whiteboard2.synccore.SyncRole
import com.whiteboard2.synccore.TailOpInput
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.toByteArray
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer

private const val SSE_PING_INTERVAL_MS = 30_000L

data class SyncRouteOptions(
    val sseEnabled: Boolean = true,
    val presignedBlobs: Boolean = false,
    val presignedUploadUrl: ((tenantId: String, sha256: String, contentType: String, totalBytes: Long) -> String?)? = null,
    val presignedDownloadUrl: ((tenantId: String, sha256: String) -> String?)? = null,
)

fun Route.installSyncRoutes(service: SyncService, options: SyncRouteOptions = SyncRouteOptions()) {
    // -------------------------------------------------------------------------
    // Capability Probe
    // -------------------------------------------------------------------------
    get(SyncPaths.FEATURES) {
        call.handleSync(service) {
            call.respondWire(
                SyncFeaturesResponse.serializer(),
                SyncFeaturesResponse(
                    protocolVersion = INTERNET_SYNC_PROTOCOL_VERSION,
                    maxBlobBytes = MAX_BLOB_BYTES,
                    presignedBlobs = options.presignedBlobs,
                    sseEnabled = options.sseEnabled,
                ),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Bootstrap & Setup
    // -------------------------------------------------------------------------
    post(SyncPaths.BOOTSTRAP_CLAIM) {
        call.handleSync(service) {
            val req = call.receiveWire(SetupClaimRequest.serializer())
            val claimed = service.store.claimSetupToken(req.setupId, req.setupSecret, req.deviceName)
            service.eventBus.emit(
                SyncEvent.EpochChange(
                    vaultId = claimed.vaultId,
                    writerEpoch = claimed.writerEpoch,
                    activeWriterDeviceId = claimed.device.deviceId,
                    headSeq = claimed.headSeq,
                ),
            )
            call.respondWire(
                SetupClaimResponse.serializer(),
                SetupClaimResponse(
                    tenantId = claimed.tenantId,
                    vaultId = claimed.vaultId,
                    deviceId = claimed.device.deviceId,
                    deviceToken = claimed.deviceToken,
                    role = claimed.device.role.toWire(),
                    writerEpoch = claimed.writerEpoch,
                    headSeq = claimed.headSeq,
                    sourceSeq = claimed.sourceSeq,
                ),
            )
        }
    }

    post(SyncPaths.BOOTSTRAP_DECLARE) {
        call.handleSync(service) {
            val auth = call.requireWriterAuth(service)
            val req = call.receiveWire(BootstrapDeclareRequest.serializer())
            if (req.writerEpoch != auth.vault.writerEpoch) {
                throw SyncException(
                    409,
                    "STALE_WRITER_EPOCH",
                    "Epoch ${req.writerEpoch} != ${auth.vault.writerEpoch}",
                    currentEpoch = auth.vault.writerEpoch,
                )
            }
            val session = service.store.declareBootstrap(
                vaultId = auth.vault.vaultId,
                writerEpoch = req.writerEpoch,
                totalBytes = req.totalBytes,
                chunkSize = req.chunkSize,
                totalChunks = req.totalChunks,
                sha256 = req.sha256,
                baseSeq = req.baseSeq,
            )
            call.respondWire(
                BootstrapDeclareResponse.serializer(),
                BootstrapDeclareResponse(
                    sessionId = session.sessionId,
                    writerEpoch = session.writerEpoch,
                    chunkSize = session.chunkSize,
                    totalChunks = session.totalChunks,
                    uploadedChunks = session.uploadedChunks,
                    expiresAt = session.expiresAt,
                ),
            )
        }
    }

    put("/sync/v1/bootstrap/{sessionId}/chunks/{index}") {
        call.handleSyncOp(service) {
            val auth = call.requireWriterAuth(service)
            val sessionId = call.parameters["sessionId"]!!
            val index = call.parameters["index"]!!.toIntOrNull()
                ?: throw SyncException(400, "BAD_REQUEST", "Invalid chunk index")
            val session = service.store.getBootstrapSession(sessionId)
            if (session.vaultId != auth.vault.vaultId) {
                throw SyncException(404, "NOT_FOUND", "Session not in vault")
            }
            if (session.writerEpoch != auth.vault.writerEpoch) {
                throw SyncException(409, "STALE_WRITER_EPOCH", currentEpoch = auth.vault.writerEpoch)
            }
            val bytes = call.receiveChannel().toByteArray()
            service.writeBootstrapChunk(sessionId, index, bytes)
            val updated = service.store.recordBootstrapChunk(sessionId, index, bytes.size)
            call.respondWire(BootstrapStatusResponse.serializer(), updated.toWireStatus())
        }
    }

    get("/sync/v1/bootstrap/{sessionId}/status") {
        call.handleSync(service) {
            val auth = call.requireAuth(service)
            val sessionId = call.parameters["sessionId"]!!
            val session = service.store.getBootstrapSession(sessionId)
            if (session.vaultId != auth.vault.vaultId) {
                throw SyncException(404, "NOT_FOUND", "Session not in vault")
            }
            call.respondWire(BootstrapStatusResponse.serializer(), session.toWireStatus())
        }
    }

    post("/sync/v1/bootstrap/{sessionId}/publish") {
        call.handleSyncOp(service) {
            val auth = call.requireWriterAuth(service)
            val sessionId = call.parameters["sessionId"]!!
            val req = call.receiveWire(BootstrapPublishRequest.serializer())
            val session = service.store.getBootstrapSession(sessionId)
            if (session.vaultId != auth.vault.vaultId) {
                throw SyncException(404, "NOT_FOUND", "Session not in vault")
            }
            if (session.writerEpoch != auth.vault.writerEpoch) {
                throw SyncException(409, "STALE_WRITER_EPOCH", currentEpoch = auth.vault.writerEpoch)
            }
            if (session.status == "published") {
                if (session.sha256 != req.sha256) {
                    throw SyncException(400, "HASH_MISMATCH", "Session sha256 mismatch")
                }
                call.respondWire(BootstrapStatusResponse.serializer(), session.toWireStatus())
                return@handleSyncOp
            }
            val assembled = service.assembleBootstrapSession(
                sessionId = sessionId,
                totalChunks = session.totalChunks,
                expectedSha256 = req.sha256,
                expectedTotalBytes = session.totalBytes,
            )
            service.projector.publishBaseline(auth.vault.vaultId, session.writerEpoch, assembled, session.baseSeq)
            val published = service.store.markBootstrapPublished(sessionId, req.sha256, req.headSeq)
            service.cleanupBootstrapStage(sessionId)
            val currentHeadSeq = service.store.getVault(auth.vault.vaultId).headSeq
            service.eventBus.emit(
                SyncEvent.Head(
                    vaultId = auth.vault.vaultId,
                    writerEpoch = published.writerEpoch,
                    headSeq = currentHeadSeq,
                    writerDeviceId = auth.device.deviceId,
                ),
            )
            service.onBaseline(auth.vault.vaultId)
            call.respondWire(BootstrapStatusResponse.serializer(), published.toWireStatus())
        }
    }

    get(SyncPaths.BOOTSTRAP_LATEST) {
        call.handleSyncOp(service) {
            val auth = call.requireAuth(service)
            val snap = service.projector.createConsistentSnapshot(auth.vault.vaultId)
            call.response.header("X-Writer-Epoch", snap.writerEpoch.toString())
            call.response.header("X-Sync-Seq", snap.syncSeq.toString())
            call.response.header("X-Source-Seq", snap.sourceSeq.toString())
            call.response.header("X-Sha256", snap.sha256)
            call.respondBytes(snap.bytes, ContentType.Application.OctetStream)
        }
    }

    // -------------------------------------------------------------------------
    // Enrollment / Pairing
    // -------------------------------------------------------------------------
    post(SyncPaths.ENROLLMENT_REGISTER) {
        call.handleSync(service) {
            val auth = call.requireNonServiceAuth(service)
            val req = call.receiveWire(InviteRegisterRequest.serializer())
            val inv = service.store.registerInvitation(
                vaultId = auth.vault.vaultId,
                inviterDeviceId = auth.device.deviceId,
                inviteHandle = req.inviteHandle,
                role = req.role.toCore(),
                ttlSeconds = req.ttlSeconds,
                pskHash = req.pskHash,
            )
            call.respondWire(
                InviteRegisterResponse.serializer(),
                InviteRegisterResponse(
                    inviteHandle = inv.inviteHandle,
                    vaultId = inv.vaultId,
                    role = inv.role.toWire(),
                    expiresAt = inv.expiresAt,
                ),
            )
        }
    }

    post(SyncPaths.ENROLLMENT_POST) {
        call.handleSync(service) {
            val req = call.receiveWire(InvitePostRequest.serializer())
            val inv = service.store.postInvitationJoin(
                vaultId = req.vaultId,
                inviteHandle = req.inviteHandle,
                deviceName = req.deviceName,
                requestPayload = req.requestPayload,
            )
            val vault = service.store.getVault(inv.vaultId)
            call.respondWire(
                InviteMailboxResponse.serializer(),
                InviteMailboxResponse(
                    inviteHandle = inv.inviteHandle,
                    status = inv.status,
                    deviceName = inv.joinerDeviceName,
                    requestPayload = inv.requestPayload,
                    role = inv.role.toWire(),
                    writerEpoch = vault.writerEpoch,
                    headSeq = vault.headSeq,
                    sourceSeq = vault.sourceSeq,
                    expiresAt = inv.expiresAt,
                ),
            )
        }
    }

    get("/sync/v1/enrollment/{handle}/mailbox") {
        call.handleSync(service) {
            val handle = call.parameters["handle"]!!
            val inv = service.store.getInvitationMailbox(handle)
            val vault = service.store.getVault(inv.vaultId)
            call.respondWire(
                InviteMailboxResponse.serializer(),
                InviteMailboxResponse(
                    inviteHandle = inv.inviteHandle,
                    status = inv.status,
                    deviceName = inv.joinerDeviceName,
                    requestPayload = inv.requestPayload,
                    admittedDeviceId = inv.admittedDeviceId,
                    deviceToken = inv.issuedTokenPlaintext,
                    role = inv.role.toWire(),
                    writerEpoch = vault.writerEpoch,
                    headSeq = vault.headSeq,
                    sourceSeq = vault.sourceSeq,
                    expiresAt = inv.expiresAt,
                ),
            )
        }
    }

    post(SyncPaths.ENROLLMENT_ADMIT) {
        call.handleSync(service) {
            val auth = call.requireNonServiceAuth(service)
            val req = call.receiveWire(InviteAdmitRequest.serializer())
            val admitted = service.store.admitInvitation(
                vaultId = auth.vault.vaultId,
                inviterDeviceId = auth.device.deviceId,
                inviteHandle = req.inviteHandle,
                role = req.role.toCore(),
            )
            call.respondWire(
                InviteAdmitResponse.serializer(),
                InviteAdmitResponse(
                    inviteHandle = admitted.inviteHandle,
                    device = admitted.device.toWire(),
                ),
            )
        }
    }

    post("/sync/v1/enrollment/{handle}/cancel") {
        call.handleSync(service) {
            val auth = call.requireNonServiceAuth(service)
            val handle = call.parameters["handle"]!!
            val inv = service.store.cancelInvitation(auth.vault.vaultId, handle)
            call.respondWire(
                InviteCancelResponse.serializer(),
                InviteCancelResponse(inv.inviteHandle, inv.status),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Tail Ops (Single-Writer Fenced Append, Pull, Resolve)
    // -------------------------------------------------------------------------
    post(SyncPaths.TAIL) {
        call.handleSyncOp(service) {
            val auth = call.requireAuth(service)
            val req = call.receiveWire(TailAppendRequest.serializer())
            val result = service.store.appendTailOps(
                auth = auth,
                writerEpoch = req.writerEpoch,
                baseSeq = req.baseSeq,
                ops = req.ops.map { TailOpInput(it.opId, it.opType, it.payloadJson, it.createdAt) },
            )
            if (result.newlyAppended.isNotEmpty()) {
                service.projector.applyVaultOps(auth.vault.vaultId, result.writerEpoch, result.newlyAppended)
                service.eventBus.emit(
                    SyncEvent.Head(
                        vaultId = auth.vault.vaultId,
                        writerEpoch = result.writerEpoch,
                        headSeq = result.headSeq,
                        writerDeviceId = auth.device.deviceId,
                    ),
                )
            }
            call.respondWire(
                TailAppendResponse.serializer(),
                TailAppendResponse(
                    writerEpoch = result.writerEpoch,
                    headSeq = result.headSeq,
                    accepted = result.accepted.map { (opId, seq) -> AcceptedOp(opId, seq) },
                ),
            )
        }
    }

    get(SyncPaths.TAIL) {
        call.handleSync(service) {
            val auth = call.requireAuth(service)
            val after = call.request.queryParameters["after"]?.toLongOrNull() ?: 0L
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
            val pulled = service.store.pullTailOps(auth.vault.vaultId, after, limit)
            call.respondWire(
                TailPullResponse.serializer(),
                TailPullResponse(
                    writerEpoch = pulled.vault.writerEpoch,
                    headSeq = pulled.vault.headSeq,
                    sourceSeq = pulled.vault.sourceSeq,
                    activeWriterDeviceId = pulled.vault.activeWriterDeviceId,
                    ops = pulled.ops.map {
                        VaultOpEnvelope(
                            seq = it.seq,
                            opId = it.opId,
                            deviceId = it.deviceId,
                            writerEpoch = it.writerEpoch,
                            opType = it.opType,
                            payloadJson = it.payloadJson,
                            createdAt = it.createdAt,
                        )
                    },
                    hasMore = pulled.hasMore,
                ),
            )
        }
    }

    post(SyncPaths.TAIL_RESOLVE) {
        call.handleSync(service) {
            val auth = call.requireAuth(service)
            val req = call.receiveWire(TailResolveRequest.serializer())
            val resolved = service.store.resolveTailOps(auth.vault.vaultId, req.opIds)
            call.respondWire(
                TailResolveResponse.serializer(),
                TailResolveResponse(
                    found = resolved.found,
                    absent = resolved.absent,
                    headSeq = resolved.headSeq,
                    writerEpoch = resolved.writerEpoch,
                ),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Content-Addressed Blobs (PDFs & Page Images)
    // -------------------------------------------------------------------------
    post(SyncPaths.BLOBS_DECLARE) {
        call.handleSync(service) {
            val auth = call.requireAuth(service)
            val req = call.receiveWire(BlobDeclareRequest.serializer())
            val stage = service.blobStore.declare(
                tenantId = auth.vault.tenantId,
                sha256 = req.sha256,
                contentType = req.contentType,
                totalBytes = req.totalBytes,
                chunkSize = req.chunkSize,
                totalChunks = req.totalChunks,
            )
            service.store.upsertBlobMeta(
                tenantId = auth.vault.tenantId,
                vaultId = auth.vault.vaultId,
                sha256 = req.sha256,
                contentType = req.contentType,
                totalBytes = stage.totalBytes,
                chunkSize = req.chunkSize,
                totalChunks = req.totalChunks,
                status = stage.status,
            )
            val alreadyComplete = stage.status == "complete"
            val uploadUrl = if (!alreadyComplete) {
                options.presignedUploadUrl?.invoke(auth.vault.tenantId, req.sha256, req.contentType, req.totalBytes)
            } else {
                null
            }
            call.respondWire(
                BlobDeclareResponse.serializer(),
                BlobDeclareResponse(
                    sha256 = stage.sha256,
                    alreadyComplete = alreadyComplete,
                    chunkSize = stage.chunkSize,
                    totalChunks = stage.totalChunks,
                    uploadedChunks = stage.uploadedChunks,
                    uploadUrl = uploadUrl,
                ),
            )
        }
    }

    put("/sync/v1/blobs/{sha256}/chunks/{index}") {
        call.handleSyncOp(service) {
            val auth = call.requireAuth(service)
            val sha256 = call.parameters["sha256"]!!
            val index = call.parameters["index"]!!.toIntOrNull()
                ?: throw SyncException(400, "BAD_REQUEST", "Invalid chunk index")
            val meta = service.store.getBlobMeta(auth.vault.tenantId, sha256)
                ?: throw SyncException(404, "NOT_FOUND", "Blob '$sha256' not declared")
            if (index !in 0 until meta.totalChunks) {
                throw SyncException(400, "BAD_REQUEST", "Chunk index $index out of range")
            }
            val bytes = call.receiveChannel().toByteArray()
            val uploaded = service.blobStore.putChunk(auth.vault.tenantId, sha256, index, bytes)
            call.respondWire(
                BlobStatusResponse.serializer(),
                BlobStatusResponse(
                    sha256 = sha256,
                    status = meta.status,
                    contentType = meta.contentType,
                    totalBytes = meta.totalBytes,
                    totalChunks = meta.totalChunks,
                    uploadedChunks = uploaded,
                ),
            )
        }
    }

    get("/sync/v1/blobs/{sha256}/status") {
        call.handleSync(service) {
            val auth = call.requireAuth(service)
            val sha256 = call.parameters["sha256"]!!
            val meta = service.store.getBlobMeta(auth.vault.tenantId, sha256)
                ?: throw SyncException(404, "NOT_FOUND", "Blob '$sha256' not found")
            val uploaded = if (meta.status == "complete") {
                (0 until meta.totalChunks).toList()
            } else {
                service.blobStore.uploadedChunks(auth.vault.tenantId, sha256)
            }
            call.respondWire(
                BlobStatusResponse.serializer(),
                BlobStatusResponse(
                    sha256 = sha256,
                    status = meta.status,
                    contentType = meta.contentType,
                    totalBytes = meta.totalBytes,
                    totalChunks = meta.totalChunks,
                    uploadedChunks = uploaded,
                ),
            )
        }
    }

    post("/sync/v1/blobs/{sha256}/complete") {
        call.handleSyncOp(service) {
            val auth = call.requireAuth(service)
            val sha256 = call.parameters["sha256"]!!
            val req = call.receiveWire(BlobCompleteRequest.serializer())
            if (req.sha256 != sha256) {
                throw SyncException(400, "BAD_REQUEST", "Path sha256 != body sha256")
            }
            val meta = service.store.getBlobMeta(auth.vault.tenantId, sha256)
                ?: throw SyncException(404, "NOT_FOUND", "Blob '$sha256' not declared")
            service.blobStore.complete(auth.vault.tenantId, sha256, meta.totalChunks, meta.totalBytes)
            val completed = service.store.markBlobComplete(auth.vault.tenantId, sha256)
            call.respondWire(
                BlobStatusResponse.serializer(),
                BlobStatusResponse(
                    sha256 = completed.sha256,
                    status = completed.status,
                    contentType = completed.contentType,
                    totalBytes = completed.totalBytes,
                    totalChunks = completed.totalChunks,
                    uploadedChunks = (0 until completed.totalChunks).toList(),
                ),
            )
        }
    }

    get("/sync/v1/blobs/{sha256}") {
        call.handleSyncOp(service) {
            val auth = call.requireAuth(service)
            val sha256 = call.parameters["sha256"]!!
            val redirectUrl = options.presignedDownloadUrl?.invoke(auth.vault.tenantId, sha256)
            if (redirectUrl != null) {
                call.response.header(HttpHeaders.Location, redirectUrl)
                call.respondText("", ContentType.Text.Plain, HttpStatusCode.TemporaryRedirect)
                return@handleSyncOp
            }
            val file = service.blobStore.resolve(auth.vault.tenantId, sha256)
                ?: throw SyncException(404, "NOT_FOUND", "Blob '$sha256' not found")
            val contentType = service.store.getBlobMeta(auth.vault.tenantId, sha256)?.contentType
                ?.let { ContentType.parse(it) }
                ?: ContentType.Application.OctetStream
            call.response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
            call.respondBytes(file.readBytes(), contentType)
        }
    }

    // -------------------------------------------------------------------------
    // What the hub adds for the AI: notebooks, sources, notes and items. Never strokes.
    // -------------------------------------------------------------------------
    get(SyncPaths.SOURCES_PULL) {
        call.handleSync(service) {
            val auth = call.requireAuth(service)
            val after = call.request.queryParameters["after"]?.toLongOrNull() ?: 0L
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
            val pulled = service.store.pullSourceOps(auth.vault.vaultId, after, limit)
            // An older app would skip what it can't read, and never ask for it again.
            val version = call.request.queryParameters["protocol"]?.toIntOrNull() ?: 0
            if (pulled.ops.isNotEmpty() && version < INTERNET_SYNC_PROTOCOL_VERSION) {
                throw SyncException(426, SyncErrorCode.UPDATE_APP, "Update 2Sigma on this device to get what the AI added")
            }
            val ops = pulled.ops.map { rec ->
                InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), rec.payloadJson)
                    .copy(sourceSeq = rec.sourceSeq, createdAt = rec.createdAt)
            }
            call.respondWire(
                SourcePullResponse.serializer(),
                SourcePullResponse(
                    sourceSeq = pulled.sourceSeq,
                    ops = ops,
                    hasMore = pulled.hasMore,
                ),
            )
        }
    }

    post(SyncPaths.SOURCES_NOTEBOOK) {
        call.handleSyncOp(service) {
            val auth = call.requireNonServiceAuth(service)
            val req = call.receiveWire(SourceCreateNotebookRequest.serializer())
            val env = service.projector.appendCreateNotebookSourceOp(
                vaultId = auth.vault.vaultId,
                notebookId = req.notebookId,
                name = req.name,
                colorHex = req.color,
                origin = req.origin,
            )
            call.respondWire(SourceOpEnvelope.serializer(), env)
        }
    }

    post(SyncPaths.SOURCES_ATTACH) {
        call.handleSyncOp(service) {
            val auth = call.requireNonServiceAuth(service)
            val req = call.receiveWire(SourceAttachRequest.serializer())
            val env = service.projector.appendAttachSourceOp(
                vaultId = auth.vault.vaultId,
                notebookId = req.notebookId,
                sha256 = req.sha256,
                filename = req.filename,
                pageCount = req.pageCount,
                kind = req.kind,
                origin = req.origin,
                externalSourceId = req.externalSourceId,
                externalUrl = req.externalUrl,
            )
            call.respondWire(SourceOpEnvelope.serializer(), env)
        }
    }

    // -------------------------------------------------------------------------
    // Devices, Revoke, Graceful Handoff & Force Promote
    // -------------------------------------------------------------------------
    get(SyncPaths.DEVICES) {
        call.handleSync(service) {
            val auth = call.requireAuth(service)
            val vault = service.store.getVault(auth.vault.vaultId)
            val devices = service.store.listDevices(vault.vaultId)
            call.respondWire(
                DeviceListResponse.serializer(),
                DeviceListResponse(
                    vaultId = vault.vaultId,
                    activeWriterDeviceId = vault.activeWriterDeviceId,
                    writerEpoch = vault.writerEpoch,
                    headSeq = vault.headSeq,
                    sourceSeq = vault.sourceSeq,
                    devices = devices.map { it.toWire() },
                ),
            )
        }
    }

    post(SyncPaths.DEVICES_REVOKE) {
        call.handleSync(service) {
            val auth = call.requireNonServiceAuth(service)
            val req = call.receiveWire(RevokeDeviceRequest.serializer())
            val (revoked, updatedVault) = service.store.revokeDevice(auth.vault.vaultId, req.deviceId)
            if (updatedVault.writerEpoch != auth.vault.writerEpoch) {
                service.eventBus.emit(
                    SyncEvent.EpochChange(
                        vaultId = updatedVault.vaultId,
                        writerEpoch = updatedVault.writerEpoch,
                        activeWriterDeviceId = updatedVault.activeWriterDeviceId,
                        headSeq = updatedVault.headSeq,
                    ),
                )
            }
            call.respondWire(DeviceInfo.serializer(), revoked.toWire())
        }
    }

    post(SyncPaths.HANDOFF) {
        call.handleSyncOp(service) {
            val auth = call.requireAuth(service)
            val req = call.receiveWire(HandoffRequest.serializer())
            val transitioned = service.store.handoffWriter(
                vaultId = auth.vault.vaultId,
                callerDeviceId = auth.device.deviceId,
                targetDeviceId = req.targetDeviceId,
                expectedEpoch = req.expectedEpoch,
                finalSeq = req.finalSeq,
            )
            service.projector.carryForwardMirrorOnEpochBump(transitioned.vaultId, transitioned.writerEpoch)
            service.eventBus.emit(
                SyncEvent.EpochChange(
                    vaultId = transitioned.vaultId,
                    writerEpoch = transitioned.writerEpoch,
                    activeWriterDeviceId = transitioned.activeWriterDeviceId,
                    headSeq = transitioned.headSeq,
                ),
            )
            call.respondWire(
                EpochTransitionResponse.serializer(),
                EpochTransitionResponse(
                    vaultId = transitioned.vaultId,
                    activeWriterDeviceId = transitioned.activeWriterDeviceId,
                    writerEpoch = transitioned.writerEpoch,
                    headSeq = transitioned.headSeq,
                ),
            )
        }
    }

    post(SyncPaths.PROMOTE) {
        call.handleSyncOp(service) {
            val auth = call.requireNonServiceAuth(service)
            val req = call.receiveWire(PromoteWriterRequest.serializer())
            val transitioned = service.store.promoteWriter(
                vaultId = auth.vault.vaultId,
                callerDeviceId = auth.device.deviceId,
                targetDeviceId = req.targetDeviceId,
                force = req.force,
                expectedEpoch = req.expectedEpoch,
            )
            service.projector.carryForwardMirrorOnEpochBump(transitioned.vaultId, transitioned.writerEpoch)
            service.eventBus.emit(
                SyncEvent.EpochChange(
                    vaultId = transitioned.vaultId,
                    writerEpoch = transitioned.writerEpoch,
                    activeWriterDeviceId = transitioned.activeWriterDeviceId,
                    headSeq = transitioned.headSeq,
                ),
            )
            call.respondWire(
                EpochTransitionResponse.serializer(),
                EpochTransitionResponse(
                    vaultId = transitioned.vaultId,
                    activeWriterDeviceId = transitioned.activeWriterDeviceId,
                    writerEpoch = transitioned.writerEpoch,
                    headSeq = transitioned.headSeq,
                ),
            )
        }
    }

    // -------------------------------------------------------------------------
    // SSE Stream (event: head | source_head | epoch_change + 30s `: ping`)
    // -------------------------------------------------------------------------
    get(SyncPaths.EVENTS) {
        if (!options.sseEnabled) {
            call.respondSyncError(SyncException(405, "SSE_DISABLED", "SSE is disabled; poll /sync/v1/tail"))
            return@get
        }
        val auth = try {
            call.requireAuth(service)
        } catch (ex: SyncException) {
            call.respondSyncError(ex)
            return@get
        }
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header("X-Accel-Buffering", "no")
        service.markSseConnected(auth.vault.vaultId, auth.device.deviceId)
        try {
            call.respondTextWriter(contentType = ContentType.Text.EventStream) {
                val writeLock = Mutex()
                val initial = service.store.getVault(auth.vault.vaultId)
                writeLock.withLock {
                    writeSseEvent(
                        "head",
                        InternetSyncJson.encodeToString(
                            SyncSseEvent.serializer(),
                            SyncSseEvent.Head(initial.writerEpoch, initial.headSeq, initial.activeWriterDeviceId),
                        ),
                    )
                    if (initial.sourceSeq > 0L) {
                        writeSseEvent(
                            "source_head",
                            InternetSyncJson.encodeToString(
                                SyncSseEvent.serializer(),
                                SyncSseEvent.SourceHead(initial.sourceSeq),
                            ),
                        )
                    }
                    flush()
                }
                coroutineScope {
                    val pinger = launch {
                        while (true) {
                            delay(SSE_PING_INTERVAL_MS)
                            writeLock.withLock {
                                write(": ping\n\n")
                                flush()
                            }
                        }
                    }
                    try {
                        service.eventBus.eventsForVault(auth.vault.vaultId).collect { ev ->
                            val (eventName, wire) = when (ev) {
                                is SyncEvent.Head -> "head" to SyncSseEvent.Head(ev.writerEpoch, ev.headSeq, ev.writerDeviceId)
                                is SyncEvent.SourceHead -> "source_head" to SyncSseEvent.SourceHead(ev.sourceSeq)
                                is SyncEvent.EpochChange -> "epoch_change" to SyncSseEvent.EpochChange(
                                    ev.writerEpoch,
                                    ev.activeWriterDeviceId,
                                    ev.headSeq,
                                )
                            }
                            val data = InternetSyncJson.encodeToString(SyncSseEvent.serializer(), wire)
                            writeLock.withLock {
                                writeSseEvent(eventName, data)
                                flush()
                            }
                        }
                    } finally {
                        pinger.cancel()
                    }
                }
            }
        } finally {
            service.markSseDisconnected(auth.vault.vaultId, auth.device.deviceId)
        }
    }
}

private fun java.io.Writer.writeSseEvent(eventName: String, jsonData: String) {
    write("event: $eventName\n")
    write("data: $jsonData\n\n")
}

private suspend fun ApplicationCall.handleSync(service: SyncService, block: suspend () -> Unit) {
    try {
        service.admission.withIngress { block() }
    } catch (ex: SyncException) {
        respondSyncError(ex)
    }
}

private suspend fun ApplicationCall.handleSyncOp(service: SyncService, block: suspend () -> Unit) {
    try {
        service.admission.withOperation { block() }
    } catch (ex: SyncException) {
        respondSyncError(ex)
    }
}

private suspend fun ApplicationCall.respondSyncError(ex: SyncException) {
    val body = InternetSyncJson.encodeToString(
        SyncErrorBody.serializer(),
        SyncErrorBody(
            error = ex.code,
            detail = ex.detail,
            expectedSeq = ex.expectedSeq,
            currentEpoch = ex.currentEpoch,
        ),
    )
    respondText(body, ContentType.Application.Json, HttpStatusCode.fromValue(ex.httpStatus))
}

private suspend fun <T> ApplicationCall.receiveWire(serializer: KSerializer<T>): T {
    val raw = receiveText()
    return try {
        InternetSyncJson.decodeFromString(serializer, raw)
    } catch (e: Exception) {
        throw SyncException(400, "BAD_REQUEST", "Invalid JSON body: ${e.message}")
    }
}

private suspend fun <T> ApplicationCall.respondWire(
    serializer: KSerializer<T>,
    value: T,
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    val json = InternetSyncJson.encodeToString(serializer, value)
    respondText(json, ContentType.Application.Json, status)
}

private fun ApplicationCall.requireAuth(service: SyncService): AuthenticatedDevice {
    val authHeader = request.headers[HttpHeaders.Authorization]
        ?: throw SyncException(401, "UNAUTHORIZED", "Missing Authorization header")
    if (!authHeader.startsWith("Bearer ")) {
        throw SyncException(401, "UNAUTHORIZED", "Expected Bearer token")
    }
    return service.store.authenticateDevice(authHeader.removePrefix("Bearer ").trim())
}

private fun ApplicationCall.requireNonServiceAuth(service: SyncService): AuthenticatedDevice {
    val auth = requireAuth(service)
    if (auth.device.role == SyncRole.SERVICE_READER) {
        throw SyncException(403, "WRITER_ROLE_REQUIRED", "SERVICE_READER is not permitted for this operation")
    }
    return auth
}

private fun ApplicationCall.requireWriterAuth(service: SyncService): AuthenticatedDevice {
    val auth = requireAuth(service)
    if (auth.device.role != SyncRole.WRITER || auth.vault.activeWriterDeviceId != auth.device.deviceId) {
        throw SyncException(403, "WRITER_ROLE_REQUIRED", "Active WRITER role required", currentEpoch = auth.vault.writerEpoch)
    }
    return auth
}

private fun SyncRole.toWire(): DeviceRole = when (this) {
    SyncRole.WRITER -> DeviceRole.WRITER
    SyncRole.READER -> DeviceRole.READER
    SyncRole.SERVICE_READER -> DeviceRole.SERVICE_READER
}

private fun DeviceRole.toCore(): SyncRole = when (this) {
    DeviceRole.WRITER -> SyncRole.WRITER
    DeviceRole.READER -> SyncRole.READER
    DeviceRole.SERVICE_READER -> SyncRole.SERVICE_READER
}

private fun DeviceRecord.toWire() = DeviceInfo(
    deviceId = deviceId,
    vaultId = vaultId,
    deviceName = deviceName,
    role = role.toWire(),
    lastSeenAt = lastSeenAt,
    createdAt = createdAt,
    revokedAt = revokedAt,
)

private fun BootstrapSessionRecord.toWireStatus() = BootstrapStatusResponse(
    sessionId = sessionId,
    writerEpoch = writerEpoch,
    status = status,
    totalBytes = totalBytes,
    totalChunks = totalChunks,
    uploadedChunks = uploadedChunks,
    sha256 = sha256,
    publishedAt = publishedAt,
)
