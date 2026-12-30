package com.whiteboard2.desktop.sync

import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.sync.wire.BlobCompleteRequest
import com.whiteboard2.sync.wire.BlobDeclareRequest
import com.whiteboard2.sync.wire.BlobDeclareResponse
import com.whiteboard2.sync.wire.DEFAULT_BLOB_CHUNK_BYTES
import com.whiteboard2.sync.wire.DeviceInfo
import com.whiteboard2.sync.wire.DeviceListResponse
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.EpochTransitionResponse
import com.whiteboard2.sync.wire.HandoffRequest
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.InvitationCodec
import com.whiteboard2.sync.wire.InvitationKind
import com.whiteboard2.sync.wire.InviteAdmitRequest
import com.whiteboard2.sync.wire.InviteMailboxResponse
import com.whiteboard2.sync.wire.InvitePostRequest
import com.whiteboard2.sync.wire.InviteRegisterRequest
import com.whiteboard2.sync.wire.InviteRegisterResponse
import com.whiteboard2.sync.wire.PromoteWriterRequest
import com.whiteboard2.sync.wire.RevokeDeviceRequest
import com.whiteboard2.sync.wire.SetupClaimRequest
import com.whiteboard2.sync.wire.SetupClaimResponse
import com.whiteboard2.sync.wire.SourceAttachRequest
import com.whiteboard2.sync.wire.SourceCreateNotebookRequest
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourcePullResponse
import com.whiteboard2.sync.wire.SyncErrorBody
import com.whiteboard2.sync.wire.SyncPaths
import com.whiteboard2.sync.wire.SyncSseEvent
import com.whiteboard2.sync.wire.TailPullResponse
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.sync.wire.decodeWbOp
import kotlinx.serialization.Serializable
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

@Serializable
data class InternetSyncConfig(
    val serverOrigin: String,
    val vaultId: String,
    val deviceId: String,
    val deviceToken: String,
    val deviceName: String,
    val role: DeviceRole,
    val writerEpoch: Long = 0L,
    val lastSeq: Long = 0L,
    val lastSourceSeq: Long = 0L,
    val writerDeviceId: String = "",
    val writerDeviceName: String = "",
)

data class InternetSyncStatusSnapshot(
    val config: InternetSyncConfig?,
    val sseConnected: Boolean,
    val statusText: String,
    val error: String? = null,
    val devices: List<DeviceInfo> = emptyList(),
)

class InternetSyncHttpException(
    val statusCode: Int,
    val errorCode: String,
    val detail: String?,
) : RuntimeException(
    buildString {
        append("HTTP $statusCode ($errorCode)")
        if (!detail.isNullOrBlank()) append(": $detail")
    },
)

/**
 * Desktop read-only Internet Sync client powered by JDK 21 [HttpClient] (HTTP/2 + SSE).
 * Persists credentials in `~/.local/share/whiteboard2/internet-sync.json` (`0600`) and
 * materializes the remote vault mirror into `devices/<vault_id>.db`.
 */
class InternetSyncClient(
    private val store: DesktopWhiteboardStore? = null,
    private val rootDir: Path = DesktopWhiteboardStore.DEFAULT_ROOT,
    private val onStatusChanged: (InternetSyncStatusSnapshot) -> Unit = {},
    private val onMirrorUpdated: () -> Unit = {},
) : AutoCloseable {

    private val configPath: Path = rootDir.resolve(CONFIG_FILE_NAME)
    private val pdfsDir: Path = rootDir.resolve("pdfs")
    private val imagesDir: Path = rootDir.resolve("images")

    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    private val noRedirectHttp: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_2)
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    private val running = AtomicBoolean(false)
    private val syncLock = Any()

    @Volatile
    private var sseThread: Thread? = null

    @Volatile
    private var sseConnected: Boolean = false

    @Volatile
    private var pollingMode: Boolean = false

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var cachedDevices: List<DeviceInfo> = emptyList()

    @Volatile
    var config: InternetSyncConfig? = loadConfig(rootDir)
        private set

    fun startIfPaired() {
        val cfg = config ?: return
        emitStatus("Connecting to ${cfg.serverOrigin}...")
        startSseLoop()
    }

    fun stop() {
        running.set(false)
        sseThread?.interrupt()
        sseThread = null
        sseConnected = false
        pollingMode = false
    }

    fun unpair() {
        stop()
        synchronized(syncLock) {
            Files.deleteIfExists(configPath)
            config = null
            lastError = null
            cachedDevices = emptyList()
        }
        emitStatus("Not paired")
    }

    override fun close() = stop()

    // -------------------------------------------------------------------------
    // Pairing & Invitations
    // -------------------------------------------------------------------------

    fun pairWithToken(token: String, deviceName: String = defaultDeviceName()): InternetSyncConfig {
        val kind = InvitationKind.ofPrefix(token)
            ?: error("Unrecognized pairing token (expected WB2:... or wb2-setup:...)")
        return when (kind) {
            InvitationKind.SETUP -> claimSetup(token, deviceName)
            InvitationKind.DEVICE -> joinWithInvite(token, deviceName)
        }
    }

    fun claimSetup(token: String, deviceName: String = defaultDeviceName()): InternetSyncConfig {
        val inv = InvitationCodec.decode(token) ?: error("Invalid wb2-setup token")
        require(inv.kind == InvitationKind.SETUP) { "Expected wb2-setup:... token" }
        val reqBody = InternetSyncJson.encodeToString(
            SetupClaimRequest.serializer(),
            SetupClaimRequest(
                setupId = inv.setupIdHex,
                setupSecret = inv.setupSecretHex,
                deviceName = deviceName,
            ),
        )
        val raw = sendJson("POST", inv.server + SyncPaths.BOOTSTRAP_CLAIM, reqBody, authToken = null)
        val resp = InternetSyncJson.decodeFromString(SetupClaimResponse.serializer(), raw)
        val cfg = InternetSyncConfig(
            serverOrigin = inv.server,
            vaultId = resp.vaultId,
            deviceId = resp.deviceId,
            deviceToken = resp.deviceToken,
            deviceName = deviceName,
            role = resp.role,
            writerEpoch = resp.writerEpoch,
            lastSeq = resp.headSeq,
            lastSourceSeq = resp.sourceSeq,
            writerDeviceId = if (resp.role == DeviceRole.WRITER) resp.deviceId else "",
            writerDeviceName = if (resp.role == DeviceRole.WRITER) deviceName else "",
        )
        saveConfig(cfg)
        refreshDevices()
        if (store != null) {
            pullOnce(downloadBaselineIfMissing = true)
        }
        return config!!
    }

    fun joinWithInvite(
        token: String,
        deviceName: String = defaultDeviceName(),
        pollTimeoutMs: Long = 120_000L,
    ): InternetSyncConfig {
        val inv = InvitationCodec.decode(token) ?: error("Invalid WB2:... invite token")
        require(inv.kind == InvitationKind.DEVICE) { "Expected WB2:... invite token" }

        val postBody = InternetSyncJson.encodeToString(
            InvitePostRequest.serializer(),
            InvitePostRequest(
                vaultId = inv.vaultIdHex,
                inviteHandle = inv.inviteHandleHex,
                deviceName = deviceName,
                requestPayload = inv.pskHex,
            ),
        )
        sendJson("POST", inv.server + SyncPaths.ENROLLMENT_POST, postBody, authToken = null)

        val deadline = System.currentTimeMillis() + pollTimeoutMs
        val mailboxUrl = inv.server + SyncPaths.enrollmentMailbox(inv.inviteHandleHex)
        var mailbox: InviteMailboxResponse? = null
        while (System.currentTimeMillis() < deadline) {
            val raw = sendJson("GET", mailboxUrl, body = null, authToken = null)
            val resp = InternetSyncJson.decodeFromString(InviteMailboxResponse.serializer(), raw)
            when (resp.status.lowercase()) {
                "admitted" -> {
                    mailbox = resp
                    break
                }
                "cancelled", "canceled", "expired", "rejected" -> {
                    error("Invite ${resp.status}")
                }
                else -> Thread.sleep(1000L)
            }
        }
        val admitted = mailbox ?: error("Timed out waiting for invite approval")
        val cfg = InternetSyncConfig(
            serverOrigin = inv.server,
            vaultId = inv.vaultIdHex,
            deviceId = admitted.admittedDeviceId ?: error("Missing admitted_device_id in mailbox response"),
            deviceToken = admitted.deviceToken ?: error("Missing device_token in mailbox response"),
            deviceName = deviceName,
            role = admitted.role ?: DeviceRole.READER,
            writerEpoch = admitted.writerEpoch,
            lastSeq = 0L,
            lastSourceSeq = 0L,
        )
        saveConfig(cfg)
        refreshDevices()
        if (store != null) {
            pullOnce(downloadBaselineIfMissing = true)
        }
        return config!!
    }

    fun createInvite(
        role: DeviceRole = DeviceRole.READER,
        ttlSeconds: Long = 600L,
        autoAdmit: Boolean = true,
    ): String {
        val cfg = requireConfig()
        val rng = SecureRandom()
        val handleBytes = ByteArray(32).also(rng::nextBytes)
        val pskBytes = ByteArray(32).also(rng::nextBytes)
        val handleHex = handleBytes.toHexString()
        val pskHex = pskBytes.toHexString()
        val pskHash = sha256Hex(pskBytes)

        val body = InternetSyncJson.encodeToString(
            InviteRegisterRequest.serializer(),
            InviteRegisterRequest(
                inviteHandle = handleHex,
                role = role,
                ttlSeconds = ttlSeconds,
                pskHash = pskHash,
            ),
        )
        val raw = sendJson("POST", cfg.serverOrigin + SyncPaths.ENROLLMENT_REGISTER, body, cfg.deviceToken)
        val reg = InternetSyncJson.decodeFromString(InviteRegisterResponse.serializer(), raw)
        val inviteCode = InvitationCodec.encodeDeviceHex(cfg.serverOrigin, reg.vaultId, reg.inviteHandle, pskHex)

        if (autoAdmit) {
            watchAndAdmitInvite(cfg, reg.inviteHandle, role, reg.expiresAt)
        }
        return inviteCode
    }

    private fun watchAndAdmitInvite(
        cfg: InternetSyncConfig,
        inviteHandle: String,
        role: DeviceRole,
        expiresAt: Long,
    ) {
        thread(isDaemon = true, name = "wb2-invite-admit-$inviteHandle") {
            val mailboxUrl = cfg.serverOrigin + SyncPaths.enrollmentMailbox(inviteHandle)
            while (System.currentTimeMillis() < expiresAt) {
                try {
                    val raw = sendJson("GET", mailboxUrl, body = null, authToken = cfg.deviceToken)
                    val mb = InternetSyncJson.decodeFromString(InviteMailboxResponse.serializer(), raw)
                    val st = mb.status.lowercase()
                    if (st == "admitted" || st == "cancelled" || st == "canceled" || st == "expired") {
                        break
                    }
                    if (!mb.deviceName.isNullOrBlank()) {
                        val admitBody = InternetSyncJson.encodeToString(
                            InviteAdmitRequest.serializer(),
                            InviteAdmitRequest(inviteHandle = inviteHandle, role = role),
                        )
                        sendJson("POST", cfg.serverOrigin + SyncPaths.ENROLLMENT_ADMIT, admitBody, cfg.deviceToken)
                        refreshDevices()
                        break
                    }
                } catch (_: InterruptedException) {
                    return@thread
                } catch (_: Exception) {
                    // Retry until invite expires
                }
                try {
                    Thread.sleep(1500L)
                } catch (_: InterruptedException) {
                    return@thread
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Device Management
    // -------------------------------------------------------------------------

    fun listDevices(): DeviceListResponse {
        val cfg = requireConfig()
        val raw = sendJson("GET", cfg.serverOrigin + SyncPaths.DEVICES, body = null, authToken = cfg.deviceToken)
        val resp = InternetSyncJson.decodeFromString(DeviceListResponse.serializer(), raw)
        cachedDevices = resp.devices
        val selfInfo = resp.devices.firstOrNull { it.deviceId == cfg.deviceId }
        val writerInfo = resp.devices.firstOrNull { it.deviceId == resp.activeWriterDeviceId }
        val updated = cfg.copy(
            role = selfInfo?.role ?: cfg.role,
            writerEpoch = resp.writerEpoch,
            writerDeviceId = resp.activeWriterDeviceId.orEmpty(),
            writerDeviceName = writerInfo?.deviceName.orEmpty(),
        )
        if (updated != cfg) saveConfig(updated)
        emitStatus(if (sseConnected) "Connected" else "Synced")
        return resp
    }

    fun refreshDevices() {
        runCatching { listDevices() }
    }

    fun revokeDevice(deviceId: String) {
        val cfg = requireConfig()
        val body = InternetSyncJson.encodeToString(
            RevokeDeviceRequest.serializer(),
            RevokeDeviceRequest(deviceId = deviceId),
        )
        sendJson("POST", cfg.serverOrigin + SyncPaths.DEVICES_REVOKE, body, cfg.deviceToken)
        refreshDevices()
    }

    fun handoffWriter(targetDeviceId: String): EpochTransitionResponse {
        val cfg = requireConfig()
        val body = InternetSyncJson.encodeToString(
            HandoffRequest.serializer(),
            HandoffRequest(
                targetDeviceId = targetDeviceId,
                expectedEpoch = cfg.writerEpoch,
                finalSeq = cfg.lastSeq,
            ),
        )
        val raw = sendJson("POST", cfg.serverOrigin + SyncPaths.HANDOFF, body, cfg.deviceToken)
        val resp = InternetSyncJson.decodeFromString(EpochTransitionResponse.serializer(), raw)
        saveConfig(
            cfg.copy(
                writerEpoch = resp.writerEpoch,
                writerDeviceId = resp.activeWriterDeviceId,
            ),
        )
        refreshDevices()
        return resp
    }

    fun promoteWriter(targetDeviceId: String, force: Boolean): EpochTransitionResponse {
        val cfg = requireConfig()
        val body = InternetSyncJson.encodeToString(
            PromoteWriterRequest.serializer(),
            PromoteWriterRequest(
                targetDeviceId = targetDeviceId,
                force = force,
                expectedEpoch = if (force) null else cfg.writerEpoch,
            ),
        )
        val raw = sendJson("POST", cfg.serverOrigin + SyncPaths.PROMOTE, body, cfg.deviceToken)
        val resp = InternetSyncJson.decodeFromString(EpochTransitionResponse.serializer(), raw)
        saveConfig(
            cfg.copy(
                writerEpoch = resp.writerEpoch,
                writerDeviceId = resp.activeWriterDeviceId,
            ),
        )
        refreshDevices()
        return resp
    }

    // -------------------------------------------------------------------------
    // Hub-Managed Source Writes (Notebooks & Sources)
    // -------------------------------------------------------------------------

    fun createRemoteNotebook(
        notebookId: String,
        name: String,
        colorHex: String,
        origin: String = "mcp",
    ): SourceOpEnvelope {
        val cfg = requireConfig()
        val body = InternetSyncJson.encodeToString(
            SourceCreateNotebookRequest.serializer(),
            SourceCreateNotebookRequest(
                notebookId = notebookId,
                name = name,
                color = colorHex,
                origin = origin,
            ),
        )
        val raw = sendJson("POST", cfg.serverOrigin + SyncPaths.SOURCES_NOTEBOOK, body, cfg.deviceToken)
        val env = InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), raw)
        if (store != null) {
            pullOnce(downloadBaselineIfMissing = false)
        }
        return env
    }

    fun uploadBlob(
        sha256: String,
        contentType: String,
        bytes: ByteArray,
    ): Path {
        val cfg = requireConfig()
        val chunkSize = DEFAULT_BLOB_CHUNK_BYTES
        val totalChunks = maxOf(1, ((bytes.size.toLong() + chunkSize - 1L) / chunkSize).toInt())
        val declareBody = InternetSyncJson.encodeToString(
            BlobDeclareRequest.serializer(),
            BlobDeclareRequest(
                sha256 = sha256,
                contentType = contentType,
                totalBytes = bytes.size.toLong(),
                chunkSize = chunkSize,
                totalChunks = totalChunks,
            ),
        )
        val declareRaw = sendJson("POST", cfg.serverOrigin + SyncPaths.BLOBS_DECLARE, declareBody, cfg.deviceToken)
        val declared = InternetSyncJson.decodeFromString(BlobDeclareResponse.serializer(), declareRaw)

        if (!declared.alreadyComplete) {
            val presigned = declared.uploadUrl
            if (!presigned.isNullOrBlank()) {
                val putReq = HttpRequest.newBuilder(URI.create(presigned))
                    .header("Content-Type", contentType)
                    .timeout(Duration.ofSeconds(120))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build()
                val putResp = http.send(putReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                if (putResp.statusCode() !in 200..299) {
                    throw parseHttpError(putResp.statusCode(), putResp.body())
                }
            } else {
                val uploaded = declared.uploadedChunks.toSet()
                val actualChunkSize = declared.chunkSize
                for (index in 0 until declared.totalChunks) {
                    if (index in uploaded) continue
                    val start = index * actualChunkSize
                    val end = minOf(bytes.size, start + actualChunkSize)
                    val slice = bytes.copyOfRange(start, end)
                    val chunkReq = HttpRequest.newBuilder(URI.create(cfg.serverOrigin + SyncPaths.blobChunk(sha256, index)))
                        .header("Authorization", "Bearer ${cfg.deviceToken}")
                        .header("Content-Type", "application/octet-stream")
                        .timeout(Duration.ofSeconds(120))
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(slice))
                        .build()
                    val chunkResp = http.send(chunkReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                    if (chunkResp.statusCode() !in 200..299) {
                        throw parseHttpError(chunkResp.statusCode(), chunkResp.body())
                    }
                }
            }

            val completeBody = InternetSyncJson.encodeToString(
                BlobCompleteRequest.serializer(),
                BlobCompleteRequest(sha256 = sha256),
            )
            sendJson("POST", cfg.serverOrigin + SyncPaths.blobComplete(sha256), completeBody, cfg.deviceToken)
        }

        val target = if (contentType.startsWith("image/")) {
            Files.createDirectories(imagesDir)
            imagesDir.resolve("$sha256.png")
        } else {
            Files.createDirectories(pdfsDir)
            pdfsDir.resolve("$sha256.pdf")
        }
        if (!Files.exists(target)) {
            writeAtomically(target, bytes)
        }
        return target
    }

    fun attachRemoteSource(
        notebookId: String,
        sha256: String,
        filename: String,
        pageCount: Int,
        kind: String = "pdf",
        bytes: ByteArray,
        origin: String = "mcp",
        externalSourceId: String = "",
        externalUrl: String = "",
    ): Pair<SourceOpEnvelope, Path> {
        val cfg = requireConfig()
        val localFile = uploadBlob(sha256, "application/pdf", bytes)
        val body = InternetSyncJson.encodeToString(
            SourceAttachRequest.serializer(),
            SourceAttachRequest(
                notebookId = notebookId,
                sha256 = sha256,
                filename = filename,
                kind = kind,
                pageCount = pageCount,
                origin = origin,
                externalSourceId = externalSourceId,
                externalUrl = externalUrl,
            ),
        )
        val raw = sendJson("POST", cfg.serverOrigin + SyncPaths.SOURCES_ATTACH, body, cfg.deviceToken)
        val env = InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), raw)
        if (store != null) {
            pullOnce(downloadBaselineIfMissing = false)
        }
        return env to localFile
    }

    // -------------------------------------------------------------------------
    // Baseline, Delta Tail, Hub Sources, and Blobs
    // -------------------------------------------------------------------------

    fun pullOnce(
        downloadBaselineIfMissing: Boolean = true,
        timeoutSeconds: Long = 30L,
    ): InternetSyncConfig = synchronized(syncLock) {
        val s = store ?: error("DesktopWhiteboardStore is required for pullOnce")
        var cfg = requireConfig()
        val mirrorPath = DesktopWhiteboardStore.deviceFile(rootDir, cfg.vaultId)
        var changed = false

        if (downloadBaselineIfMissing && !Files.exists(mirrorPath)) {
            if (downloadAndSwapBaseline(cfg, s, timeoutSeconds)) {
                cfg = requireConfig()
                changed = true
            } else {
                s.ensureMirrorDatabase(cfg.vaultId, writerLabel(cfg))
            }
        } else {
            s.ensureMirrorDatabase(cfg.vaultId, writerLabel(cfg))
        }

        // 1. What the hub added. It goes before the writer's ops, which repeat it and may then change it.
        val hubOps = ArrayList<SourceOpEnvelope>()
        var sourceSeq = cfg.lastSourceSeq
        while (true) {
            val url = "${cfg.serverOrigin}${SyncPaths.SOURCES_PULL}?after=$sourceSeq"
            val raw = sendJson("GET", url, body = null, authToken = cfg.deviceToken, timeoutSeconds = timeoutSeconds)
            val resp = InternetSyncJson.decodeFromString(SourcePullResponse.serializer(), raw)
            hubOps += resp.ops
            sourceSeq = resp.ops.lastOrNull()?.sourceSeq ?: maxOf(sourceSeq, resp.sourceSeq)
            if (!resp.hasMore) break
        }
        var waiting = s.ensureMirrorDatabase(cfg.vaultId, writerLabel(cfg)).applySourceOps(hubOps)
        // Saved before the writer's ops, so that an interrupted pull doesn't undo a later rename.
        if (waiting.isEmpty() && sourceSeq != cfg.lastSourceSeq) {
            cfg = cfg.copy(lastSourceSeq = sourceSeq)
            saveConfig(cfg)
        }

        // 2. Pull incremental writer tail ops
        while (true) {
            val url = "${cfg.serverOrigin}${SyncPaths.TAIL}?after=${cfg.lastSeq}&limit=500"
            val raw = sendJson("GET", url, body = null, authToken = cfg.deviceToken, timeoutSeconds = timeoutSeconds)
            val resp = InternetSyncJson.decodeFromString(TailPullResponse.serializer(), raw)

            if (cfg.writerEpoch > 0L && resp.writerEpoch > cfg.writerEpoch) {
                // The new writer starts from its own snapshot, so everything is pulled again on top of that.
                handleEpochChangeLocked(cfg, s, resp.writerEpoch, resp.activeWriterDeviceId, timeoutSeconds)
                return@synchronized pullOnce(downloadBaselineIfMissing, timeoutSeconds).also { onMirrorUpdated() }
            }

            if (resp.ops.isNotEmpty()) {
                val mirror = s.ensureMirrorDatabase(cfg.vaultId, writerLabel(cfg))
                prefetchOpImageBlobs(cfg, resp.ops.map { it.payloadJson }, timeoutSeconds)
                mirror.applyVaultOps(resp.ops) { sha -> loadOrDownloadImageBlob(cfg, sha, timeoutSeconds) }
                changed = true
            }

            val nextSeq = resp.ops.lastOrNull()?.seq ?: maxOf(cfg.lastSeq, resp.headSeq)
            val nextCfg = cfg.copy(
                writerEpoch = resp.writerEpoch,
                lastSeq = nextSeq,
                writerDeviceId = resp.activeWriterDeviceId ?: cfg.writerDeviceId,
            )
            if (nextCfg != cfg) {
                saveConfig(nextCfg)
                cfg = nextCfg
            }
            if (!resp.hasMore) break
        }

        // Now the notes that the writer made are here too. What still has no place was deleted by the writer.
        while (waiting.isNotEmpty()) {
            waiting = s.ensureMirrorDatabase(cfg.vaultId, writerLabel(cfg)).applySourceOps(waiting).drop(1)
        }
        if (hubOps.isNotEmpty()) changed = true
        if (sourceSeq != cfg.lastSourceSeq) {
            cfg = cfg.copy(lastSourceSeq = sourceSeq)
            saveConfig(cfg)
        }

        // 3. Ensure any referenced source blobs in the mirror manifest are downloaded locally
        val mirror = s.device
        if (mirror != null) {
            val manifest = mirror.manifest()
            for (nb in manifest.notebooks) {
                for (src in nb.sources) {
                    if (src.sha256.isNotBlank()) {
                        ensureSourceBlob(cfg, src.sha256, timeoutSeconds)
                    }
                }
            }
        }

        lastError = null
        val prefix = when {
            sseConnected -> "Live"
            pollingMode -> "Polling"
            else -> "Synced"
        }
        emitStatus("$prefix · seq ${cfg.lastSeq}")
        if (changed) onMirrorUpdated()
        cfg
    }

    private fun handleEpochChangeLocked(
        cfg: InternetSyncConfig,
        s: DesktopWhiteboardStore,
        newEpoch: Long,
        newWriterDeviceId: String?,
        timeoutSeconds: Long = 60L,
    ): InternetSyncConfig {
        val updated = cfg.copy(
            writerEpoch = newEpoch,
            lastSeq = 0L,
            writerDeviceId = newWriterDeviceId ?: cfg.writerDeviceId,
        )
        saveConfig(updated)
        downloadAndSwapBaseline(updated, s, timeoutSeconds)
        refreshDevices()
        return requireConfig()
    }

    private fun downloadAndSwapBaseline(
        cfg: InternetSyncConfig,
        s: DesktopWhiteboardStore,
        timeoutSeconds: Long = 60L,
    ): Boolean {
        val req = HttpRequest.newBuilder(URI.create(cfg.serverOrigin + SyncPaths.BOOTSTRAP_LATEST))
            .header("Authorization", "Bearer ${cfg.deviceToken}")
            .timeout(Duration.ofSeconds(timeoutSeconds))
            .GET()
            .build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray())
        if (resp.statusCode() == 404) return false
        if (resp.statusCode() !in 200..299) {
            throw parseHttpError(resp.statusCode(), resp.body().decodeToString())
        }
        val bytes = resp.body()
        if (bytes.isEmpty()) return false
        val headerEpoch = resp.headers().firstValue("X-Writer-Epoch").orElse(null)?.toLongOrNull()
        val headerSyncSeq = resp.headers().firstValue("X-Sync-Seq").orElse(null)?.toLongOrNull()
        val headerSourceSeq = resp.headers().firstValue("X-Source-Seq").orElse(null)?.toLongOrNull()
        val headerSha256 = resp.headers().firstValue("X-Sha256").orElse(null)
        if (!headerSha256.isNullOrBlank()) {
            val actualSha256 = sha256Hex(bytes)
            check(actualSha256.equals(headerSha256, ignoreCase = true)) {
                "Bootstrap snapshot SHA-256 mismatch: expected $headerSha256, got $actualSha256"
            }
        }
        s.replaceDeviceDatabase(cfg.vaultId, writerLabel(cfg), bytes)
        saveConfig(
            cfg.copy(
                writerEpoch = headerEpoch ?: cfg.writerEpoch,
                lastSeq = headerSyncSeq ?: 0L,
                lastSourceSeq = headerSourceSeq ?: cfg.lastSourceSeq,
            ),
        )
        return true
    }

    private fun prefetchOpImageBlobs(
        cfg: InternetSyncConfig,
        payloadJsons: List<String>,
        timeoutSeconds: Long = 60L,
    ) {
        for (raw in payloadJsons) {
            val payload = decodeWbOp(raw)
            if (payload is WbOpPayload.UpsertPageImage &&
                payload.image.pngBase64.isBlank() &&
                payload.image.imageSha256.isNotBlank()
            ) {
                loadOrDownloadImageBlob(cfg, payload.image.imageSha256, timeoutSeconds)
            }
        }
    }

    private fun loadOrDownloadImageBlob(
        cfg: InternetSyncConfig,
        sha256: String,
        timeoutSeconds: Long = 60L,
    ): ByteArray? {
        Files.createDirectories(imagesDir)
        val file = imagesDir.resolve("$sha256.png")
        if (Files.exists(file)) return Files.readAllBytes(file)
        val bytes = downloadBlobBytes(cfg, sha256, timeoutSeconds) ?: return null
        writeAtomically(file, bytes)
        return bytes
    }

    private fun ensureSourceBlob(
        cfg: InternetSyncConfig,
        sha256: String,
        timeoutSeconds: Long = 60L,
    ) {
        Files.createDirectories(pdfsDir)
        val file = pdfsDir.resolve("$sha256.pdf")
        if (Files.exists(file)) return
        val bytes = downloadBlobBytes(cfg, sha256, timeoutSeconds) ?: return
        writeAtomically(file, bytes)
    }

    private fun downloadBlobBytes(
        cfg: InternetSyncConfig,
        sha256: String,
        timeoutSeconds: Long = 60L,
    ): ByteArray? {
        val initialUri = URI.create(cfg.serverOrigin + SyncPaths.blobDownload(sha256))
        val req = HttpRequest.newBuilder(initialUri)
            .header("Authorization", "Bearer ${cfg.deviceToken}")
            .timeout(Duration.ofSeconds(timeoutSeconds))
            .GET()
            .build()
        val resp = noRedirectHttp.send(req, HttpResponse.BodyHandlers.ofByteArray())
        if (resp.statusCode() == 404) return null
        if (resp.statusCode() == 302 || resp.statusCode() == 307) {
            val location = resp.headers().firstValue("Location").orElseThrow {
                IllegalStateException("Blob redirect ${resp.statusCode()} missing Location header")
            }
            val redirectReq = HttpRequest.newBuilder(initialUri.resolve(location))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .GET()
                .build()
            val redirectResp = http.send(redirectReq, HttpResponse.BodyHandlers.ofByteArray())
            if (redirectResp.statusCode() == 404) return null
            if (redirectResp.statusCode() !in 200..299) {
                throw parseHttpError(redirectResp.statusCode(), redirectResp.body().decodeToString())
            }
            return redirectResp.body()
        }
        if (resp.statusCode() !in 200..299) {
            throw parseHttpError(resp.statusCode(), resp.body().decodeToString())
        }
        return resp.body()
    }

    // -------------------------------------------------------------------------
    // SSE Streaming Loop (auto-reconnect with backoff; 20s poll fallback on 405/501)
    // -------------------------------------------------------------------------

    fun startSseLoop() {
        if (!running.compareAndSet(false, true)) return
        sseThread = thread(isDaemon = true, name = "wb2-internet-sync-sse") {
            var backoffMs = 1000L
            while (running.get()) {
                val cfg = config
                if (cfg == null) {
                    running.set(false)
                    return@thread
                }
                try {
                    refreshDevices()
                    if (store != null) {
                        pullOnce(downloadBaselineIfMissing = true)
                    }
                    val sseSupported = connectSseStream(cfg)
                    backoffMs = 1000L
                    if (!sseSupported) {
                        sseConnected = false
                        pollingMode = true
                        lastError = null
                        emitStatus("Polling · seq ${config?.lastSeq ?: cfg.lastSeq}")
                        runPollingLoop(cfg.serverOrigin)
                        pollingMode = false
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    sseConnected = false
                    pollingMode = false
                    if (!running.get()) break
                    lastError = e.message ?: e.javaClass.simpleName
                    emitStatus("Reconnecting...")
                    try {
                        Thread.sleep(backoffMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                    backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
                }
            }
            sseConnected = false
            pollingMode = false
        }
    }

    private fun runPollingLoop(origin: String) {
        while (running.get()) {
            Thread.sleep(POLL_INTERVAL_MS)
            val current = config ?: return
            if (current.serverOrigin != origin) return
            try {
                refreshDevices()
                if (store != null) {
                    pullOnce(downloadBaselineIfMissing = true)
                }
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                if (!running.get()) return
                lastError = e.message ?: e.javaClass.simpleName
                emitStatus("Polling · retrying...")
            }
        }
    }

    private fun connectSseStream(cfg: InternetSyncConfig): Boolean {
        val req = HttpRequest.newBuilder(URI.create(cfg.serverOrigin + SyncPaths.EVENTS))
            .header("Authorization", "Bearer ${cfg.deviceToken}")
            .header("Accept", "text/event-stream")
            .GET()
            .build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream())
        if (resp.statusCode() == 405 || resp.statusCode() == 501) {
            resp.body().close()
            return false
        }
        if (resp.statusCode() !in 200..299) {
            val errBody = resp.body().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            throw parseHttpError(resp.statusCode(), errBody)
        }

        sseConnected = true
        pollingMode = false
        lastError = null
        emitStatus("Live · seq ${config?.lastSeq ?: cfg.lastSeq}")

        BufferedReader(InputStreamReader(resp.body(), StandardCharsets.UTF_8)).use { reader ->
            var eventType: String? = null
            val dataLines = StringBuilder()
            while (running.get()) {
                val line = reader.readLine() ?: break
                when {
                    line.isEmpty() -> {
                        if (dataLines.isNotEmpty()) {
                            handleSseFrame(eventType, dataLines.toString())
                            dataLines.setLength(0)
                        }
                        eventType = null
                    }
                    line.startsWith(":") -> Unit // keepalive ping
                    line.startsWith("event:") -> eventType = line.removePrefix("event:").trim()
                    line.startsWith("data:") -> {
                        if (dataLines.isNotEmpty()) dataLines.append('\n')
                        dataLines.append(line.removePrefix("data:").trim())
                    }
                }
            }
        }
        sseConnected = false
        return true
    }

    private fun handleSseFrame(eventType: String?, data: String) {
        val ev = decodeSseEvent(eventType, data) ?: return
        val cfg = config ?: return
        when (ev) {
            is SyncSseEvent.Head -> {
                if (cfg.writerEpoch > 0L && ev.writerEpoch > cfg.writerEpoch) {
                    val s = store ?: return
                    synchronized(syncLock) {
                        handleEpochChangeLocked(requireConfig(), s, ev.writerEpoch, ev.writerDeviceId)
                    }
                    pullOnce(downloadBaselineIfMissing = false)
                } else if (ev.headSeq > cfg.lastSeq) {
                    pullOnce(downloadBaselineIfMissing = false)
                }
            }
            is SyncSseEvent.SourceHead -> {
                if (ev.sourceSeq > cfg.lastSourceSeq) {
                    pullOnce(downloadBaselineIfMissing = false)
                }
            }
            is SyncSseEvent.EpochChange -> {
                val s = store ?: return
                synchronized(syncLock) {
                    handleEpochChangeLocked(requireConfig(), s, ev.writerEpoch, ev.activeWriterDeviceId)
                }
                pullOnce(downloadBaselineIfMissing = false)
            }
        }
    }

    private fun decodeSseEvent(eventType: String?, data: String): SyncSseEvent? = when {
        data.contains("\"event\"") -> InternetSyncJson.decodeFromString(SyncSseEvent.serializer(), data)
        eventType == "head" -> InternetSyncJson.decodeFromString(SyncSseEvent.Head.serializer(), data)
        eventType == "source_head" -> InternetSyncJson.decodeFromString(SyncSseEvent.SourceHead.serializer(), data)
        eventType == "epoch_change" -> InternetSyncJson.decodeFromString(SyncSseEvent.EpochChange.serializer(), data)
        else -> null
    }

    // -------------------------------------------------------------------------
    // HTTP & Config Persistence Helpers
    // -------------------------------------------------------------------------

    private fun sendJson(
        method: String,
        url: String,
        body: String?,
        authToken: String?,
        timeoutSeconds: Long = 30L,
    ): String {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(timeoutSeconds))
            .header("Accept", "application/json")
        if (authToken != null) {
            builder.header("Authorization", "Bearer $authToken")
        }
        if (body != null) {
            builder.header("Content-Type", "application/json")
            builder.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody())
        }
        val resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (resp.statusCode() !in 200..299) {
            throw parseHttpError(resp.statusCode(), resp.body())
        }
        return resp.body()
    }

    private fun parseHttpError(status: Int, body: String): InternetSyncHttpException {
        val parsed = runCatching {
            InternetSyncJson.decodeFromString(SyncErrorBody.serializer(), body)
        }.getOrNull()
        return InternetSyncHttpException(
            statusCode = status,
            errorCode = parsed?.error ?: "HTTP_$status",
            detail = parsed?.detail ?: body.take(300).ifBlank { null },
        )
    }

    private fun requireConfig(): InternetSyncConfig =
        config ?: error("Not paired with an Internet Sync server. Pair with a WB2:... or wb2-setup:... token first.")

    private fun writerLabel(cfg: InternetSyncConfig): String =
        cfg.writerDeviceName.ifBlank { cfg.writerDeviceId.ifBlank { "Remote Writer" } }

    private fun saveConfig(cfg: InternetSyncConfig) {
        Files.createDirectories(rootDir)
        val json = InternetSyncJson.encodeToString(InternetSyncConfig.serializer(), cfg)
        val tmp = rootDir.resolve("$CONFIG_FILE_NAME.tmp")
        Files.writeString(
            tmp,
            json,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
        )
        runCatching { Files.setPosixFilePermissions(tmp, OWNER_READ_WRITE) }
        Files.move(tmp, configPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        runCatching { Files.setPosixFilePermissions(configPath, OWNER_READ_WRITE) }
        config = cfg
    }

    private fun writeAtomically(target: Path, bytes: ByteArray) {
        Files.createDirectories(target.parent)
        val tmp = target.resolveSibling("${target.fileName}.tmp")
        Files.write(tmp, bytes, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun emitStatus(text: String) {
        onStatusChanged(
            InternetSyncStatusSnapshot(
                config = config,
                sseConnected = sseConnected,
                statusText = text,
                error = lastError,
                devices = cachedDevices,
            ),
        )
    }

    companion object {
        const val CONFIG_FILE_NAME = "internet-sync.json"
        private const val POLL_INTERVAL_MS = 20_000L
        private val OWNER_READ_WRITE = PosixFilePermissions.fromString("rw-------")

        fun loadConfig(rootDir: Path = DesktopWhiteboardStore.DEFAULT_ROOT): InternetSyncConfig? {
            val file = rootDir.resolve(CONFIG_FILE_NAME)
            if (!Files.exists(file)) return null
            return InternetSyncJson.decodeFromString(
                InternetSyncConfig.serializer(),
                Files.readString(file, StandardCharsets.UTF_8),
            )
        }

        fun defaultDeviceName(): String =
            runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "2Sigma on a computer"

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }
}
