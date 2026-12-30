package com.whiteboard2.app.sync

import android.content.SharedPreferences
import androidx.core.content.edit
import com.whiteboard2.app.data.AndroidWhiteboardStore
import com.whiteboard2.app.data.BadHubOpException
import com.whiteboard2.app.data.sha256Hex
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.sync.wire.BlobCompleteRequest
import com.whiteboard2.sync.wire.BlobDeclareRequest
import com.whiteboard2.sync.wire.BlobDeclareResponse
import com.whiteboard2.sync.wire.BootstrapDeclareRequest
import com.whiteboard2.sync.wire.BootstrapDeclareResponse
import com.whiteboard2.sync.wire.BootstrapPublishRequest
import com.whiteboard2.sync.wire.DEFAULT_BLOB_CHUNK_BYTES
import com.whiteboard2.sync.wire.DeviceInfo
import com.whiteboard2.sync.wire.DeviceListResponse
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.EpochTransitionResponse
import com.whiteboard2.sync.wire.HandoffRequest
import com.whiteboard2.sync.wire.INTERNET_SYNC_PROTOCOL_VERSION
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.InvitationCodec
import com.whiteboard2.sync.wire.InvitationKind
import com.whiteboard2.sync.wire.InviteAdmitRequest
import com.whiteboard2.sync.wire.InviteAdmitResponse
import com.whiteboard2.sync.wire.InviteMailboxResponse
import com.whiteboard2.sync.wire.InvitePostRequest
import com.whiteboard2.sync.wire.InviteRegisterRequest
import com.whiteboard2.sync.wire.InviteRegisterResponse
import com.whiteboard2.sync.wire.PromoteWriterRequest
import com.whiteboard2.sync.wire.RevokeDeviceRequest
import com.whiteboard2.sync.wire.SetupClaimRequest
import com.whiteboard2.sync.wire.SetupClaimResponse
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.SyncErrorBody
import com.whiteboard2.sync.wire.SyncErrorCode
import com.whiteboard2.sync.wire.SyncFeaturesResponse
import com.whiteboard2.sync.wire.SyncPaths
import com.whiteboard2.sync.wire.SyncSseEvent
import com.whiteboard2.sync.wire.TailAppendItem
import com.whiteboard2.sync.wire.TailAppendRequest
import com.whiteboard2.sync.wire.TailAppendResponse
import com.whiteboard2.sync.wire.TailResolveRequest
import com.whiteboard2.sync.wire.TailResolveResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

const val INTERNET_SYNC_PREFS_NAME = "wb2_internet_sync"
private const val STROKE_DEBOUNCE_MS = 350L
private const val SSE_MIN_BACKOFF_MS = 1_000L
private const val SSE_MAX_BACKOFF_MS = 30_000L
private const val SSE_POLL_FALLBACK_INTERVAL_MS = 20_000L
private const val INVITE_POLL_INTERVAL_MS = 1_500L
private const val INVITE_POLL_TIMEOUT_MS = 120_000L
private const val TAIL_BATCH_SIZE = 50

private val DEBOUNCED_OP_TYPES = setOf("add_strokes", "erase_strokes", "update_page_image")

data class InternetSyncCredentials(
    val serverOrigin: String = "",
    val vaultId: String = "",
    val deviceId: String = "",
    val deviceToken: String = "",
    val role: DeviceRole? = null,
    val writerEpoch: Long = 0L,
    val lastAckSeq: Long = 0L,
    val lastSourceSeq: Long = 0L,
) {
    val isPaired: Boolean
        get() = serverOrigin.isNotBlank() &&
            vaultId.isNotBlank() &&
            deviceId.isNotBlank() &&
            deviceToken.isNotBlank() &&
            role != null
}

data class InternetWriterSyncState(
    val credentials: InternetSyncCredentials = InternetSyncCredentials(),
    val isSseConnected: Boolean = false,
    val isBusy: Boolean = false,
    val pendingOutboxCount: Int = 0,
    val isDemotedConflict: Boolean = false,
    val conflictMessage: String? = null,
    val lastError: String? = null,
    val activeInviteToken: String? = null,
    val activeInviteHandle: String? = null,
    val inviteStatus: String? = null,
    val devices: List<DeviceInfo> = emptyList(),
    val activeWriterDeviceId: String? = null,
)

class SyncHttpException(
    val code: Int,
    val errorBody: SyncErrorBody?,
    message: String,
) : IOException(message)

/** The server answered, but the blob is gone or damaged. Trying again gives the same answer. */
private class BadBlobException(message: String) : IOException(message)

/** The server runs a version that doesn't know notes and problems. */
class OldServerException : IOException("Update the server")

/** One op of a pull, or null in [op] when this version of the app can't read it. */
internal class PulledOp(val sourceSeq: Long, val op: SourceOpEnvelope?)

/** Reads the ops one by one, so that one that is unreadable doesn't take the others with it. */
internal fun decodeHubPull(body: String): Pair<List<PulledOp>, Boolean> {
    val json = InternetSyncJson.parseToJsonElement(body).jsonObject
    val ops = json.getValue("ops").jsonArray.map { element ->
        val op = try {
            InternetSyncJson.decodeFromJsonElement(SourceOpEnvelope.serializer(), element)
        } catch (_: SerializationException) {
            null
        }
        PulledOp((element as JsonObject).getValue("source_seq").jsonPrimitive.long, op)
    }
    return ops to (json["has_more"]?.jsonPrimitive?.boolean ?: false)
}

/**
 * Private SharedPreferences store for Internet Sync credentials (`wb2_internet_sync`).
 * Never stored inside `whiteboard.db`.
 */
class InternetSyncCredentialStore(private val prefs: SharedPreferences) {
    private val lock = Any()

    fun load(): InternetSyncCredentials = synchronized(lock) {
        val roleRaw = prefs.getString(KEY_ROLE, "")!!
        val role = if (roleRaw.isBlank()) null else DeviceRole.valueOf(roleRaw)
        InternetSyncCredentials(
            serverOrigin = prefs.getString(KEY_SERVER_ORIGIN, "")!!,
            vaultId = prefs.getString(KEY_VAULT_ID, "")!!,
            deviceId = prefs.getString(KEY_DEVICE_ID, "")!!,
            deviceToken = prefs.getString(KEY_DEVICE_TOKEN, "")!!,
            role = role,
            writerEpoch = prefs.getLong(KEY_WRITER_EPOCH, 0L),
            lastAckSeq = prefs.getLong(KEY_LAST_ACK_SEQ, 0L),
            lastSourceSeq = prefs.getLong(KEY_LAST_SOURCE_SEQ, 0L),
        )
    }

    fun save(creds: InternetSyncCredentials): InternetSyncCredentials = synchronized(lock) {
        prefs.edit {
            putString(KEY_SERVER_ORIGIN, creds.serverOrigin)
            putString(KEY_VAULT_ID, creds.vaultId)
            putString(KEY_DEVICE_ID, creds.deviceId)
            putString(KEY_DEVICE_TOKEN, creds.deviceToken)
            putString(KEY_ROLE, creds.role?.name.orEmpty())
            putLong(KEY_WRITER_EPOCH, creds.writerEpoch)
            putLong(KEY_LAST_ACK_SEQ, creds.lastAckSeq)
            putLong(KEY_LAST_SOURCE_SEQ, creds.lastSourceSeq)
        }
        creds
    }

    fun updateSeqs(
        writerEpoch: Long? = null,
        lastAckSeq: Long? = null,
        lastSourceSeq: Long? = null,
        role: DeviceRole? = null,
    ): InternetSyncCredentials = synchronized(lock) {
        val cur = load()
        save(
            cur.copy(
                writerEpoch = writerEpoch ?: cur.writerEpoch,
                lastAckSeq = lastAckSeq ?: cur.lastAckSeq,
                lastSourceSeq = lastSourceSeq ?: cur.lastSourceSeq,
                role = role ?: cur.role,
            ),
        )
    }

    /**
     * How far this tablet has applied the hub's own changes to [vaultId], also when it was unpaired since then.
     * Applying them a second time would bring back what was deleted or renamed after them.
     */
    fun appliedSourceSeq(vaultId: String): Long = synchronized(lock) {
        if (prefs.getString(KEY_APPLIED_VAULT_ID, "") == vaultId) return prefs.getLong(KEY_APPLIED_SOURCE_SEQ, 0L)
        // From a version that didn't keep it. A reader skips the changes from before it joined, so its number doesn't count.
        load().takeIf { it.vaultId == vaultId && it.role == DeviceRole.WRITER }?.lastSourceSeq ?: 0L
    }

    /** The changes after [from], up to [to], are applied. Without the ones before [from], that says nothing. */
    fun addApplied(vaultId: String, from: Long, to: Long) = synchronized(lock) {
        val applied = appliedSourceSeq(vaultId)
        if (from > applied) return
        prefs.edit {
            putString(KEY_APPLIED_VAULT_ID, vaultId)
            putLong(KEY_APPLIED_SOURCE_SEQ, maxOf(applied, to))
        }
    }

    /** Forgets the pairing, but not [appliedSourceSeq]. */
    fun clear() = synchronized(lock) {
        val vaultId = load().vaultId.ifBlank { prefs.getString(KEY_APPLIED_VAULT_ID, "")!! }
        val applied = appliedSourceSeq(vaultId)
        prefs.edit {
            clear()
            if (vaultId.isNotBlank()) {
                putString(KEY_APPLIED_VAULT_ID, vaultId)
                putLong(KEY_APPLIED_SOURCE_SEQ, applied)
            }
        }
    }

    private companion object {
        const val KEY_SERVER_ORIGIN = "server_origin"
        const val KEY_VAULT_ID = "vault_id"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_DEVICE_TOKEN = "device_token"
        const val KEY_ROLE = "role"
        const val KEY_WRITER_EPOCH = "writer_epoch"
        const val KEY_LAST_ACK_SEQ = "last_ack_seq"
        const val KEY_LAST_SOURCE_SEQ = "last_source_seq"
        const val KEY_APPLIED_VAULT_ID = "applied_vault_id"
        const val KEY_APPLIED_SOURCE_SEQ = "applied_source_seq"
    }
}

/**
 * Android Writer Internet Sync Client (OkHttp 4.12.0, HTTP/2 + SSE).
 *
 * - Single-writer fenced tail push (`writer_epoch`, `base_seq`) backed by local `sync_outbox`.
 * - Debounces stroke ops 350ms after pen-up; pushes structural/PDF ops immediately.
 * - Reconciles uncertain network errors via `POST /sync/v1/tail/resolve`.
 * - On `409 STALE_WRITER_EPOCH`: immediately halts push, surfaces demoted warning, preserves local DB untouched.
 * - Subscribes to SSE `/sync/v1/events` and pulls what the hub added for the AI (`/sync/v1/sources/pull`, never strokes).
 *   It then goes back to the server as an op of this writer.
 * - Sends nothing to a server older than protocol 2. The outbox waits until the server is updated.
 * - Chunked 4 MiB upload for baseline snapshot, attached PDFs, and `page_images`.
 */
class InternetWriterSyncClient(
    prefs: SharedPreferences,
    private val pdfsDir: File,
    private val cacheDir: File,
    private val store: AndroidWhiteboardStore,
    private val deviceName: String,
    private val onManifestUpdated: (NotebookManifest) -> Unit = {},
    private val onToast: (String) -> Unit = {},
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val sseClient: OkHttpClient = defaultSseClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val chunkSizeBytes: Int = DEFAULT_BLOB_CHUNK_BYTES,
) {
    private val credentialStore = InternetSyncCredentialStore(prefs)

    private val pushMutex = Mutex()
    private val sourceMutex = Mutex()
    private val secureRandom = SecureRandom()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val octetStreamType = "application/octet-stream".toMediaType()
    private val noRedirectHttpClient: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val _state = MutableStateFlow(InternetWriterSyncState(credentials = credentialStore.load()))
    val state: StateFlow<InternetWriterSyncState> = _state.asStateFlow()

    private var debouncePushJob: Job? = null
    private var sseJob: Job? = null
    private var initialSyncJob: Job? = null
    private var invitePollJob: Job? = null
    @Volatile
    private var activeSseCall: Call? = null

    /** The server that is known to be new enough. */
    @Volatile
    private var checkedOrigin: String? = null
    private var toldToUpdateServer = false

    private val onOutboxAppended: (String) -> Unit = ::schedulePushForOpType

    init {
        store.onOutboxAppended = onOutboxAppended
        val initial = _state.value.credentials
        store.recordOutboxOps = initial.isPaired && initial.role == DeviceRole.WRITER
        if (initial.isPaired) {
            scope.launch {
                refreshPendingCount()
                startLoops()
                runCatching { listDevices() }
            }
        }
    }

    fun startLoops() {
        val creds = credentialStore.load()
        if (!creds.isPaired) return
        startSseLoop()
        initialSyncJob?.cancel()
        initialSyncJob = scope.launch {
            runCatching { pullHubSources() }
            if (creds.role == DeviceRole.WRITER && !_state.value.isDemotedConflict) {
                runCatching { flushOutboxNow() }
            }
        }
    }

    fun pauseForBackground() {
        sseJob?.cancel()
        sseJob = null
        initialSyncJob?.cancel()
        initialSyncJob = null
        activeSseCall?.cancel()
        activeSseCall = null
        _state.update { it.copy(isSseConnected = false) }
    }

    fun resumeFromBackground() {
        val creds = credentialStore.load()
        if (creds.isPaired) {
            startLoops()
        }
    }

    fun close() {
        // The next client may have started already.
        if (store.onOutboxAppended === onOutboxAppended) store.onOutboxAppended = null
        pauseForBackground()
        invitePollJob?.cancel()
        debouncePushJob?.cancel()
        scope.cancel()
    }

    // ---------------------------------------------------------------------------------------
    // Pairing & Setup
    // ---------------------------------------------------------------------------------------

    suspend fun pairWithToken(token: String, name: String = deviceName) {
        when (InvitationKind.ofPrefix(token)) {
            InvitationKind.SETUP -> claimSetup(token, name)
            InvitationKind.DEVICE -> joinAsReader(token, name)
            null -> throw IllegalArgumentException("Unrecognized token. Expected wb2-setup:... or WB2:...")
        }
    }

    suspend fun claimSetup(token: String, name: String = deviceName): SetupClaimResponse = withContext(Dispatchers.IO) {
        val decoded = InvitationCodec.decode(token)
            ?: throw IllegalArgumentException("Invalid setup token")
        require(decoded.kind == InvitationKind.SETUP) { "Expected a wb2-setup:... setup token" }

        setBusy(true, clearError = true)
        try {
            requireNewServer(decoded.server)
            val resp = postJson(
                url = "${decoded.server}${SyncPaths.BOOTSTRAP_CLAIM}",
                token = null,
                body = SetupClaimRequest(
                    setupId = decoded.setupIdHex,
                    setupSecret = decoded.setupSecretHex,
                    deviceName = name,
                ),
                reqSerializer = SetupClaimRequest.serializer(),
                respSerializer = SetupClaimResponse.serializer(),
            )
            val creds = credentialStore.save(
                InternetSyncCredentials(
                    serverOrigin = decoded.server,
                    vaultId = resp.vaultId,
                    deviceId = resp.deviceId,
                    deviceToken = resp.deviceToken,
                    role = resp.role,
                    writerEpoch = resp.writerEpoch,
                    lastAckSeq = resp.headSeq,
                    // 0 on a new tablet, so it gets everything that the hub made. A restored server can be behind.
                    lastSourceSeq = minOf(credentialStore.appliedSourceSeq(resp.vaultId), resp.sourceSeq),
                ),
            )
            pushMutex.withLock {
                _state.update {
                    it.copy(
                        credentials = creds,
                        isDemotedConflict = false,
                        conflictMessage = null,
                        pendingOutboxCount = 0,
                    )
                }

                if (creds.role != DeviceRole.WRITER) {
                    store.recordOutboxOps = false
                    store.clearOutbox()
                }
                // Atomically clear outbox + start recording at the exact baseline snapshot boundary
                // while holding pushMutex so strokes drawn mid-upload push only after bootstrapPublish.
                uploadBaselineSnapshot(creds, startRecordingOutbox = creds.role == DeviceRole.WRITER)
            }
            scope.launch { uploadAllExistingBlobsAsync(creds) }
            startLoops()
            runCatching { listDevices() }
            onToast("Paired. This device is the writer.")
            resp
        } catch (t: Throwable) {
            recordError(t)
            throw t
        } finally {
            setBusy(false)
        }
    }

    suspend fun joinAsReader(token: String, name: String = deviceName): InternetSyncCredentials =
        withContext(Dispatchers.IO) {
            val decoded = InvitationCodec.decode(token)
                ?: throw IllegalArgumentException("Invalid invite token")
            require(decoded.kind == InvitationKind.DEVICE) { "Expected a WB2:... device invite token" }

            setBusy(true, clearError = true)
            try {
                postJsonNoResponse(
                    url = "${decoded.server}${SyncPaths.ENROLLMENT_POST}",
                    token = null,
                    body = InvitePostRequest(
                        vaultId = decoded.vaultIdHex,
                        inviteHandle = decoded.inviteHandleHex,
                        deviceName = name,
                    ),
                    reqSerializer = InvitePostRequest.serializer(),
                )

                val deadline = System.currentTimeMillis() + INVITE_POLL_TIMEOUT_MS
                val admitted = pollUntilAdmitted(decoded.server, decoded.inviteHandleHex, deadline)
                val deviceId = admitted.admittedDeviceId
                    ?: throw IOException("Admitted mailbox response missing admitted_device_id")
                val deviceToken = admitted.deviceToken
                    ?: throw IOException("Admitted mailbox response missing device_token")

                val creds = credentialStore.save(
                    InternetSyncCredentials(
                        serverOrigin = decoded.server,
                        vaultId = decoded.vaultIdHex,
                        deviceId = deviceId,
                        deviceToken = deviceToken,
                        role = admitted.role ?: DeviceRole.READER,
                        writerEpoch = admitted.writerEpoch,
                        lastAckSeq = admitted.headSeq,
                        lastSourceSeq = admitted.sourceSeq,
                    ),
                )
                // The changes from before this moment are skipped, so they don't count as applied.
                credentialStore.addApplied(creds.vaultId, from = 0L, to = 0L)
                store.clearOutbox()
                store.recordOutboxOps = creds.role == DeviceRole.WRITER
                _state.update {
                    it.copy(
                        credentials = creds,
                        isDemotedConflict = false,
                        conflictMessage = null,
                        pendingOutboxCount = 0,
                    )
                }
                startLoops()
                runCatching { listDevices() }
                onToast(if (creds.role == DeviceRole.WRITER) "Joined. This device is the writer." else "Joined as a reader")
                creds
            } catch (t: Throwable) {
                recordError(t)
                throw t
            } finally {
                setBusy(false)
            }
        }

    suspend fun createReaderInvite(autoAdmit: Boolean = true): String = withContext(Dispatchers.IO) {
        val creds = requirePaired()
        setBusy(true, clearError = true)
        try {
            val handleBytes = randomBytes(32)
            val pskBytes = randomBytes(32)
            val handleHex = handleBytes.toHexString()
            val pskHex = pskBytes.toHexString()
            val pskHash = sha256Hex(pskBytes)

            postJson(
                url = "${creds.serverOrigin}${SyncPaths.ENROLLMENT_REGISTER}",
                token = creds.deviceToken,
                body = InviteRegisterRequest(
                    inviteHandle = handleHex,
                    role = DeviceRole.READER,
                    ttlSeconds = 600L,
                    pskHash = pskHash,
                ),
                reqSerializer = InviteRegisterRequest.serializer(),
                respSerializer = InviteRegisterResponse.serializer(),
            )

            val inviteToken = InvitationCodec.encodeDeviceHex(
                server = creds.serverOrigin,
                vaultIdHex = creds.vaultId,
                inviteHandleHex = handleHex,
                pskHex = pskHex,
            )
            _state.update {
                it.copy(
                    activeInviteToken = inviteToken,
                    activeInviteHandle = handleHex,
                    inviteStatus = "Waiting for device to join...",
                )
            }

            startInviteMailboxMonitor(creds, handleHex, autoAdmit)
            inviteToken
        } catch (t: Throwable) {
            recordError(t)
            throw t
        } finally {
            setBusy(false)
        }
    }

    suspend fun admitInvite(inviteHandle: String): InviteAdmitResponse = withContext(Dispatchers.IO) {
        val creds = requirePaired()
        val resp = postJson(
            url = "${creds.serverOrigin}${SyncPaths.ENROLLMENT_ADMIT}",
            token = creds.deviceToken,
            body = InviteAdmitRequest(inviteHandle = inviteHandle, role = DeviceRole.READER),
            reqSerializer = InviteAdmitRequest.serializer(),
            respSerializer = InviteAdmitResponse.serializer(),
        )
        _state.update {
            it.copy(
                activeInviteToken = null,
                activeInviteHandle = null,
                inviteStatus = "Admitted ${resp.device.deviceName} as ${resp.device.role}",
            )
        }
        runCatching { listDevices() }
        resp
    }

    // ---------------------------------------------------------------------------------------
    // Writer Push Loop & Outbox Flushing
    // ---------------------------------------------------------------------------------------

    private fun schedulePushForOpType(opType: String) {
        val creds = credentialStore.load()
        if (!creds.isPaired || creds.role != DeviceRole.WRITER || _state.value.isDemotedConflict) return

        refreshPendingCountAsync()
        val delayMs = if (opType in DEBOUNCED_OP_TYPES) STROKE_DEBOUNCE_MS else 0L
        debouncePushJob?.cancel()
        debouncePushJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            runCatching { flushOutboxNow() }
        }
    }

    suspend fun flushOutboxNow(): Int = withContext(Dispatchers.IO) {
        pushMutex.withLock {
            var creds = credentialStore.load()
            if (!creds.isPaired || creds.role != DeviceRole.WRITER || _state.value.isDemotedConflict) {
                return@withLock 0
            }

            var totalPushed = 0
            while (true) {
                val batch = try {
                    store.peekOutbox(TAIL_BATCH_SIZE).also { if (it.isNotEmpty()) requireNewServer(creds.serverOrigin) }
                } catch (e: Exception) {
                    recordError(e)
                    throw e
                }
                if (batch.isEmpty()) break

                val reqBody = TailAppendRequest(
                    writerEpoch = creds.writerEpoch,
                    baseSeq = creds.lastAckSeq,
                    ops = batch.map {
                        TailAppendItem(
                            opId = it.opId,
                            opType = it.opType,
                            payloadJson = it.payloadJson,
                            createdAt = it.createdAt,
                        )
                    },
                )

                try {
                    val resp = postJson(
                        url = "${creds.serverOrigin}${SyncPaths.TAIL}",
                        token = creds.deviceToken,
                        body = reqBody,
                        reqSerializer = TailAppendRequest.serializer(),
                        respSerializer = TailAppendResponse.serializer(),
                    )
                    store.deleteOutboxUpTo(batch.last().seq)
                    creds = credentialStore.updateSeqs(
                        writerEpoch = resp.writerEpoch,
                        lastAckSeq = resp.headSeq,
                    )
                    totalPushed += batch.size
                    _state.update {
                        it.copy(
                            credentials = creds,
                            pendingOutboxCount = store.countOutbox(),
                            lastError = null,
                        )
                    }
                } catch (e: SyncHttpException) {
                    val errCode = e.errorBody?.error
                    when {
                        e.code == 409 && errCode == SyncErrorCode.STALE_WRITER_EPOCH -> {
                            handleStaleWriterDemotion(
                                currentEpoch = e.errorBody.currentEpoch,
                                detail = e.errorBody.detail,
                            )
                            return@withLock totalPushed
                        }
                        e.code == 403 && errCode == SyncErrorCode.WRITER_ROLE_REQUIRED -> {
                            handleStaleWriterDemotion(
                                currentEpoch = e.errorBody.currentEpoch,
                                detail = e.errorBody.detail ?: "This device is no longer the active WRITER",
                            )
                            return@withLock totalPushed
                        }
                        e.code == 409 && errCode == SyncErrorCode.SEQ_GAP -> {
                            creds = reconcileOutboxWithResolve(creds, batch.map { it.opId })
                                ?: return@withLock totalPushed
                        }
                        else -> {
                            recordError(e)
                            throw e
                        }
                    }
                } catch (e: IOException) {
                    // Uncertain delivery: reconcile with /sync/v1/tail/resolve before retrying or surfacing
                    val reconciled = runCatching { reconcileOutboxWithResolve(creds, batch.map { it.opId }) }.getOrNull()
                    if (reconciled == null) {
                        recordError(e)
                        throw e
                    }
                    creds = reconciled
                }
            }
            totalPushed
        }
    }

    /** Throws [OldServerException] when the server must be updated first, and tells the user once. */
    private fun requireNewServer(origin: String) {
        if (checkedOrigin == origin) return
        val version = try {
            getJson("$origin${SyncPaths.FEATURES}", token = null, SyncFeaturesResponse.serializer()).protocolVersion
        } catch (e: SyncHttpException) {
            if (e.code != 404) throw e
            1
        }
        if (version >= INTERNET_SYNC_PROTOCOL_VERSION) {
            checkedOrigin = origin
            return
        }
        if (!toldToUpdateServer) {
            toldToUpdateServer = true
            onToast("Update the server. Your notes are safe here and will sync after that.")
        }
        throw OldServerException()
    }

    private fun reconcileOutboxWithResolve(
        creds: InternetSyncCredentials,
        opIds: List<String>,
    ): InternetSyncCredentials? {
        val resp = postJson(
            url = "${creds.serverOrigin}${SyncPaths.TAIL_RESOLVE}",
            token = creds.deviceToken,
            body = TailResolveRequest(opIds = opIds),
            reqSerializer = TailResolveRequest.serializer(),
            respSerializer = TailResolveResponse.serializer(),
        )
        if (resp.writerEpoch != creds.writerEpoch) {
            handleStaleWriterDemotion(
                currentEpoch = resp.writerEpoch,
                detail = "Server moved to writer epoch ${resp.writerEpoch}",
            )
            return null
        }
        if (resp.found.isNotEmpty()) {
            store.deleteOutboxByOpIds(resp.found.keys)
        }
        val updated = credentialStore.updateSeqs(lastAckSeq = resp.headSeq)
        _state.update {
            it.copy(
                credentials = updated,
                pendingOutboxCount = store.countOutbox(),
            )
        }
        return updated
    }

    private fun handleStaleWriterDemotion(currentEpoch: Long?, detail: String?) {
        debouncePushJob?.cancel()
        debouncePushJob = null
        store.recordOutboxOps = false
        val updated = credentialStore.updateSeqs(
            role = DeviceRole.READER,
            writerEpoch = currentEpoch ?: credentialStore.load().writerEpoch,
        )
        val msg = detail ?: "Another device became Writer (epoch ${updated.writerEpoch}). Local whiteboard.db preserved untouched."
        _state.update {
            it.copy(
                credentials = updated,
                isDemotedConflict = true,
                conflictMessage = msg,
                lastError = msg,
            )
        }
        onToast("Another device is now the writer. Your notes here are safe.")
    }

    // ---------------------------------------------------------------------------------------
    // Baseline Snapshot & Chunked Blob Uploads (4 MiB chunks)
    // ---------------------------------------------------------------------------------------

    private fun uploadBaselineSnapshot(creds: InternetSyncCredentials, startRecordingOutbox: Boolean = false) {
        val snapshotFile = File(cacheDir, "wb2_baseline_${System.nanoTime()}.sqlite")
        try {
            store.exportCleanSnapshotFile(snapshotFile, startRecordingOutbox = startRecordingOutbox)
            val totalBytes = snapshotFile.length()
            val sha256 = sha256File(snapshotFile)
            val totalChunks = ((totalBytes + chunkSizeBytes - 1L) / chunkSizeBytes).toInt().coerceAtLeast(1)

            val declared = postJson(
                url = "${creds.serverOrigin}${SyncPaths.BOOTSTRAP_DECLARE}",
                token = creds.deviceToken,
                body = BootstrapDeclareRequest(
                    writerEpoch = creds.writerEpoch,
                    totalBytes = totalBytes,
                    chunkSize = chunkSizeBytes,
                    totalChunks = totalChunks,
                    sha256 = sha256,
                    baseSeq = creds.lastAckSeq,
                ),
                reqSerializer = BootstrapDeclareRequest.serializer(),
                respSerializer = BootstrapDeclareResponse.serializer(),
            )

            val alreadyUploaded = declared.uploadedChunks.toHashSet()
            streamFileChunks(
                file = snapshotFile,
                chunkSize = declared.chunkSize,
                skipIndices = alreadyUploaded,
                onChunk = { index, bytes, length ->
                    putChunk(
                        url = "${creds.serverOrigin}${SyncPaths.bootstrapChunk(declared.sessionId, index)}",
                        token = creds.deviceToken,
                        bytes = bytes,
                        length = length,
                    )
                },
            )

            postJsonNoResponse(
                url = "${creds.serverOrigin}${SyncPaths.bootstrapPublish(declared.sessionId)}",
                token = creds.deviceToken,
                body = BootstrapPublishRequest(sha256 = sha256, headSeq = creds.lastAckSeq),
                reqSerializer = BootstrapPublishRequest.serializer(),
            )
        } finally {
            snapshotFile.delete()
        }
    }

    fun uploadSourceBlobAsync(notebookId: String, sha256: String) {
        val creds = credentialStore.load()
        if (!creds.isPaired || creds.role != DeviceRole.WRITER || _state.value.isDemotedConflict) return
        scope.launch {
            val file = resolveLocalPdfFile(notebookId, sha256)
            if (file.isFile) {
                runCatching { uploadBlobFile(creds, sha256, "application/pdf", file) }
            }
        }
    }

    fun uploadImageBlobAsync(sha256: String, pngBytes: ByteArray) {
        val creds = credentialStore.load()
        if (!creds.isPaired || creds.role != DeviceRole.WRITER || _state.value.isDemotedConflict) return
        scope.launch {
            runCatching { uploadBlobBytes(creds, sha256, imageContentType(pngBytes), pngBytes) }
        }
    }

    private fun imageContentType(bytes: ByteArray): String =
        if (bytes.size > 12 && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP") "image/webp" else "image/png"

    private fun uploadAllExistingBlobsAsync(creds: InternetSyncCredentials) {
        for (sha in store.listAllSourceBlobs()) {
            val file = File(pdfsDir, "$sha.pdf")
            if (file.isFile) {
                runCatching { uploadBlobFile(creds, sha, "application/pdf", file) }
            }
        }
        for (img in store.listAllPageImageBlobs()) {
            runCatching { uploadBlobBytes(creds, img.sha256, imageContentType(img.pngBytes), img.pngBytes) }
        }
    }

    private fun uploadBlobFile(
        creds: InternetSyncCredentials,
        sha256: String,
        contentType: String,
        file: File,
    ) {
        val totalBytes = file.length()
        if (totalBytes <= 0L) return
        val totalChunks = ((totalBytes + chunkSizeBytes - 1L) / chunkSizeBytes).toInt().coerceAtLeast(1)
        val declared = postJson(
            url = "${creds.serverOrigin}${SyncPaths.BLOBS_DECLARE}",
            token = creds.deviceToken,
            body = BlobDeclareRequest(
                sha256 = sha256,
                contentType = contentType,
                totalBytes = totalBytes,
                chunkSize = chunkSizeBytes,
                totalChunks = totalChunks,
            ),
            reqSerializer = BlobDeclareRequest.serializer(),
            respSerializer = BlobDeclareResponse.serializer(),
        )
        if (declared.alreadyComplete) return

        val skip = declared.uploadedChunks.toHashSet()
        streamFileChunks(
            file = file,
            chunkSize = declared.chunkSize,
            skipIndices = skip,
            onChunk = { index, bytes, length ->
                putChunk(
                    url = "${creds.serverOrigin}${SyncPaths.blobChunk(sha256, index)}",
                    token = creds.deviceToken,
                    bytes = bytes,
                    length = length,
                )
            },
        )
        postJsonNoResponse(
            url = "${creds.serverOrigin}${SyncPaths.blobComplete(sha256)}",
            token = creds.deviceToken,
            body = BlobCompleteRequest(sha256 = sha256),
            reqSerializer = BlobCompleteRequest.serializer(),
        )
    }

    private fun uploadBlobBytes(
        creds: InternetSyncCredentials,
        sha256: String,
        contentType: String,
        bytes: ByteArray,
    ) {
        if (bytes.isEmpty()) return
        val totalChunks = ((bytes.size.toLong() + chunkSizeBytes - 1L) / chunkSizeBytes).toInt().coerceAtLeast(1)
        val declared = postJson(
            url = "${creds.serverOrigin}${SyncPaths.BLOBS_DECLARE}",
            token = creds.deviceToken,
            body = BlobDeclareRequest(
                sha256 = sha256,
                contentType = contentType,
                totalBytes = bytes.size.toLong(),
                chunkSize = chunkSizeBytes,
                totalChunks = totalChunks,
            ),
            reqSerializer = BlobDeclareRequest.serializer(),
            respSerializer = BlobDeclareResponse.serializer(),
        )
        if (declared.alreadyComplete) return

        val skip = declared.uploadedChunks.toHashSet()
        var offset = 0
        var index = 0
        while (offset < bytes.size) {
            val len = minOf(declared.chunkSize, bytes.size - offset)
            if (index !in skip) {
                val slice = if (offset == 0 && len == bytes.size) bytes else bytes.copyOfRange(offset, offset + len)
                putChunk(
                    url = "${creds.serverOrigin}${SyncPaths.blobChunk(sha256, index)}",
                    token = creds.deviceToken,
                    bytes = slice,
                    length = slice.size,
                )
            }
            offset += len
            index += 1
        }
        postJsonNoResponse(
            url = "${creds.serverOrigin}${SyncPaths.blobComplete(sha256)}",
            token = creds.deviceToken,
            body = BlobCompleteRequest(sha256 = sha256),
            reqSerializer = BlobCompleteRequest.serializer(),
        )
    }

    // ---------------------------------------------------------------------------------------
    // What the hub added for the AI (never strokes) + SSE Events
    // ---------------------------------------------------------------------------------------

    private fun startSseLoop() {
        sseJob?.cancel()
        sseJob = scope.launch {
            var backoffMs = SSE_MIN_BACKOFF_MS
            while (isActive) {
                val creds = credentialStore.load()
                if (!creds.isPaired) break
                try {
                    val sseSupported = consumeSseStream(creds)
                    backoffMs = SSE_MIN_BACKOFF_MS
                    if (!sseSupported) {
                        _state.update { it.copy(isSseConnected = false) }
                        runPollingFallbackLoop(creds.serverOrigin)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    _state.update { it.copy(isSseConnected = false) }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2L).coerceAtMost(SSE_MAX_BACKOFF_MS)
                }
            }
        }
    }

    private suspend fun runPollingFallbackLoop(origin: String) {
        while (true) {
            delay(SSE_POLL_FALLBACK_INTERVAL_MS)
            val current = credentialStore.load()
            if (!current.isPaired || current.serverOrigin != origin) return
            runCatching { pullHubSources() }
            if (current.role == DeviceRole.WRITER && !_state.value.isDemotedConflict && store.countOutbox() > 0) {
                runCatching { flushOutboxNow() }
            }
        }
    }

    private suspend fun consumeSseStream(creds: InternetSyncCredentials): Boolean {
        val request = Request.Builder()
            .url("${creds.serverOrigin}${SyncPaths.EVENTS}")
            .header("Authorization", "Bearer ${creds.deviceToken}")
            .header("Accept", "text/event-stream")
            .get()
            .build()

        val call = sseClient.newCall(request)
        activeSseCall = call
        call.execute().use { response ->
            if (response.code == 405 || response.code == 501) {
                return false
            }
            if (!response.isSuccessful) {
                throw IOException("SSE stream failed (${response.code})")
            }
            _state.update { it.copy(isSseConnected = true) }
            val reader = response.body!!.charStream().buffered()
            var eventName: String? = null
            val dataLines = StringBuilder()

            while (true) {
                val line = reader.readLine() ?: break
                when {
                    line.startsWith(":") -> Unit // 30s `: ping` keepalive comment
                    line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                    line.startsWith("data:") -> {
                        if (dataLines.isNotEmpty()) dataLines.append('\n')
                        dataLines.append(line.removePrefix("data:").trim())
                    }
                    line.isEmpty() -> {
                        if (dataLines.isNotEmpty()) {
                            handleSseEvent(eventName, dataLines.toString())
                            dataLines.clear()
                        }
                        eventName = null
                    }
                }
            }
        }
        _state.update { it.copy(isSseConnected = false) }
        return true
    }

    private suspend fun handleSseEvent(eventName: String?, dataJson: String) {
        val parsed = runCatching {
            InternetSyncJson.decodeFromString(SyncSseEvent.serializer(), dataJson)
        }.getOrNull()

        when {
            parsed is SyncSseEvent.SourceHead || eventName == "source_head" -> {
                runCatching { pullHubSources() }
            }
            parsed is SyncSseEvent.EpochChange -> {
                val creds = credentialStore.load()
                if (creds.role == DeviceRole.WRITER &&
                    parsed.writerEpoch > creds.writerEpoch &&
                    parsed.activeWriterDeviceId != creds.deviceId
                ) {
                    handleStaleWriterDemotion(
                        currentEpoch = parsed.writerEpoch,
                        detail = "Writer epoch advanced to ${parsed.writerEpoch} by another device.",
                    )
                }
                runCatching { listDevices() }
            }
            parsed is SyncSseEvent.Head || eventName == "head" -> Unit // Writer never pulls strokes!
        }
    }

    suspend fun pullHubSources(): Int = withContext(Dispatchers.IO) {
        sourceMutex.withLock {
            var creds = credentialStore.load()
            if (!creds.isPaired) return@withLock 0

            var applied = 0
            var skipped = 0
            try {
                while (true) {
                    val (ops, hasMore) = decodeHubPull(
                        getText("${creds.serverOrigin}${SyncPaths.SOURCES_PULL}?after=${creds.lastSourceSeq}", creds.deviceToken),
                    )
                    if (ops.isEmpty()) break
                    var maxSeq = creds.lastSourceSeq
                    var manifest: NotebookManifest? = null
                    try {
                        for (pulled in ops) {
                            try {
                                val op = pulled.op ?: throw BadHubOpException("Op ${pulled.sourceSeq} is unreadable")
                                if (op.opType == SourceOpType.ATTACH_SOURCE && op.kind == "pdf") {
                                    downloadBlobIfMissing(creds, op.sha256, File(pdfsDir, "${op.sha256}.pdf"))
                                }
                                manifest = store.applyHub(op)
                                applied += 1
                            } catch (_: BadHubOpException) {
                                skipped += 1
                            } catch (_: BadBlobException) {
                                skipped += 1
                            }
                            // Anything else, such as no network, stops here: the next pull tries this op again.
                            maxSeq = maxOf(maxSeq, pulled.sourceSeq)
                        }
                    } finally {
                        credentialStore.addApplied(creds.vaultId, from = creds.lastSourceSeq, to = maxSeq)
                        creds = credentialStore.updateSeqs(lastSourceSeq = maxSeq)
                        _state.update { it.copy(credentials = creds) }
                        manifest?.let(onManifestUpdated)
                    }
                    if (!hasMore) break
                }
            } finally {
                if (skipped > 0) onToast("Couldn't add something from Claude. Ask Claude to send it again.")
            }
            applied
        }
    }

    private fun downloadBlobIfMissing(creds: InternetSyncCredentials, sha256: String, destFile: File) {
        val dir = destFile.parentFile!!
        dir.mkdirs()
        if (destFile.isFile && sha256File(destFile) == sha256) return

        val tmpFile = File(dir, "$sha256.${System.nanoTime()}.tmp")
        val initialRequest = Request.Builder()
            .url("${creds.serverOrigin}${SyncPaths.blobDownload(sha256)}")
            .header("Authorization", "Bearer ${creds.deviceToken}")
            .get()
            .build()

        try {
            val redirectUrl = noRedirectHttpClient.newCall(initialRequest).execute().use { response ->
                when (response.code) {
                    302, 307 -> {
                        val location = response.header("Location")
                            ?: throw IOException("Blob redirect ${response.code} missing Location header")
                        response.request.url.resolve(location)
                            ?: throw IOException("Invalid blob redirect Location: $location")
                    }
                    else -> {
                        if (!response.isSuccessful) throw blobError(sha256, response.code)
                        writeVerifiedBlob(response.body!!.byteStream(), tmpFile, sha256)
                        null
                    }
                }
            }
            if (redirectUrl != null) {
                val redirectRequest = Request.Builder()
                    .url(redirectUrl)
                    .get()
                    .build()
                httpClient.newCall(redirectRequest).execute().use { response ->
                    if (!response.isSuccessful) throw blobError(sha256, response.code)
                    writeVerifiedBlob(response.body!!.byteStream(), tmpFile, sha256)
                }
            }
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    private fun blobError(sha256: String, code: Int): IOException {
        val message = "Failed to download blob $sha256 ($code)"
        return if (code == 404 || code == 410) BadBlobException(message) else IOException(message)
    }

    private fun writeVerifiedBlob(input: InputStream, tmpFile: File, expectedSha256: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        input.use { stream ->
            FileOutputStream(tmpFile).use { output ->
                while (true) {
                    val read = stream.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                    output.write(buf, 0, read)
                }
            }
        }
        val actualSha = digest.digest().toHexString()
        if (actualSha != expectedSha256) {
            throw BadBlobException("Blob hash mismatch for $expectedSha256 (got $actualSha)")
        }
    }

    // ---------------------------------------------------------------------------------------
    // Device Management & Graceful Handoff / Force Takeover
    // ---------------------------------------------------------------------------------------

    suspend fun listDevices(): DeviceListResponse = withContext(Dispatchers.IO) {
        val creds = requirePaired()
        val resp = getJson(
            url = "${creds.serverOrigin}${SyncPaths.DEVICES}",
            token = creds.deviceToken,
            respSerializer = DeviceListResponse.serializer(),
        )
        _state.update {
            it.copy(
                devices = resp.devices.filter { d -> d.revokedAt == 0L },
                activeWriterDeviceId = resp.activeWriterDeviceId,
            )
        }
        resp
    }

    suspend fun revokeDevice(deviceId: String) = withContext(Dispatchers.IO) {
        val creds = requirePaired()
        setBusy(true, clearError = true)
        try {
            postJsonNoResponse(
                url = "${creds.serverOrigin}${SyncPaths.DEVICES_REVOKE}",
                token = creds.deviceToken,
                body = RevokeDeviceRequest(deviceId = deviceId),
                reqSerializer = RevokeDeviceRequest.serializer(),
            )
            listDevices()
        } catch (t: Throwable) {
            recordError(t)
            throw t
        } finally {
            setBusy(false)
        }
    }

    suspend fun handoffWriter(targetDeviceId: String): EpochTransitionResponse = withContext(Dispatchers.IO) {
        setBusy(true, clearError = true)
        try {
            flushOutboxNow()
            val creds = requirePaired()
            val resp = postJson(
                url = "${creds.serverOrigin}${SyncPaths.HANDOFF}",
                token = creds.deviceToken,
                body = HandoffRequest(
                    targetDeviceId = targetDeviceId,
                    expectedEpoch = creds.writerEpoch,
                    finalSeq = creds.lastAckSeq,
                ),
                reqSerializer = HandoffRequest.serializer(),
                respSerializer = EpochTransitionResponse.serializer(),
            )
            val demoted = credentialStore.updateSeqs(
                role = DeviceRole.READER,
                writerEpoch = resp.writerEpoch,
                lastAckSeq = resp.headSeq,
            )
            store.recordOutboxOps = false
            _state.update {
                it.copy(
                    credentials = demoted,
                    isDemotedConflict = false,
                    conflictMessage = null,
                    activeWriterDeviceId = resp.activeWriterDeviceId,
                )
            }
            listDevices()
            onToast("Writer role handed off")
            resp
        } catch (t: Throwable) {
            recordError(t)
            throw t
        } finally {
            setBusy(false)
        }
    }

    suspend fun promoteSelf(force: Boolean = true): EpochTransitionResponse =
        promoteDevice(requirePaired().deviceId, force = force)

    suspend fun promoteDevice(targetDeviceId: String, force: Boolean = true): EpochTransitionResponse =
        withContext(Dispatchers.IO) {
            val creds = requirePaired()
            setBusy(true, clearError = true)
            try {
                requireNewServer(creds.serverOrigin)
                val resp = postJson(
                    url = "${creds.serverOrigin}${SyncPaths.PROMOTE}",
                    token = creds.deviceToken,
                    body = PromoteWriterRequest(
                        targetDeviceId = targetDeviceId,
                        force = force,
                        expectedEpoch = creds.writerEpoch,
                    ),
                    reqSerializer = PromoteWriterRequest.serializer(),
                    respSerializer = EpochTransitionResponse.serializer(),
                )
                val isSelfNewWriter = resp.activeWriterDeviceId == creds.deviceId
                val updated = credentialStore.updateSeqs(
                    role = if (isSelfNewWriter) DeviceRole.WRITER else DeviceRole.READER,
                    writerEpoch = resp.writerEpoch,
                    lastAckSeq = resp.headSeq,
                )
                _state.update {
                    it.copy(
                        credentials = updated,
                        isDemotedConflict = false,
                        conflictMessage = null,
                        activeWriterDeviceId = resp.activeWriterDeviceId,
                    )
                }
                if (isSelfNewWriter) {
                    pushMutex.withLock {
                        uploadBaselineSnapshot(updated, startRecordingOutbox = true)
                    }
                    runCatching { flushOutboxNow() }
                    refreshPendingCount()
                    scope.launch { uploadAllExistingBlobsAsync(updated) }
                    onToast("This device is now the writer")
                } else {
                    store.recordOutboxOps = false
                }
                listDevices()
                resp
            } catch (t: Throwable) {
                recordError(t)
                throw t
            } finally {
                setBusy(false)
            }
        }

    suspend fun syncNow() = withContext(Dispatchers.IO) {
        val creds = requirePaired()
        setBusy(true, clearError = true)
        try {
            if (creds.role == DeviceRole.WRITER && !_state.value.isDemotedConflict) {
                flushOutboxNow()
            }
            pullHubSources()
            listDevices()
        } catch (t: Throwable) {
            recordError(t)
            throw t
        } finally {
            setBusy(false)
        }
    }

    fun unpair() {
        pauseForBackground()
        invitePollJob?.cancel()
        invitePollJob = null
        debouncePushJob?.cancel()
        debouncePushJob = null
        store.recordOutboxOps = false
        store.clearOutbox()
        credentialStore.clear()
        _state.value = InternetWriterSyncState()
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun startInviteMailboxMonitor(
        creds: InternetSyncCredentials,
        inviteHandle: String,
        autoAdmit: Boolean,
    ) {
        invitePollJob?.cancel()
        invitePollJob = scope.launch {
            val deadline = System.currentTimeMillis() + 600_000L
            while (isActive && System.currentTimeMillis() < deadline) {
                delay(INVITE_POLL_INTERVAL_MS)
                val mailbox = runCatching {
                    getJson(
                        url = "${creds.serverOrigin}${SyncPaths.enrollmentMailbox(inviteHandle)}",
                        token = creds.deviceToken,
                        respSerializer = InviteMailboxResponse.serializer(),
                    )
                }.getOrNull() ?: continue

                when (mailbox.status.lowercase()) {
                    "pending" -> {
                        if (autoAdmit) {
                            runCatching { admitInvite(inviteHandle) }
                            break
                        } else {
                            _state.update {
                                it.copy(inviteStatus = "Join request from ${mailbox.deviceName ?: "device"}")
                            }
                        }
                    }
                    "admitted" -> {
                        _state.update {
                            it.copy(
                                activeInviteToken = null,
                                activeInviteHandle = null,
                                inviteStatus = "Device admitted",
                            )
                        }
                        runCatching { listDevices() }
                        break
                    }
                    "cancelled", "expired" -> {
                        _state.update {
                            it.copy(
                                activeInviteToken = null,
                                activeInviteHandle = null,
                                inviteStatus = "Invite ${mailbox.status.lowercase()}",
                            )
                        }
                        break
                    }
                }
            }
        }
    }

    private suspend fun pollUntilAdmitted(
        serverOrigin: String,
        inviteHandle: String,
        deadlineMs: Long,
    ): InviteMailboxResponse {
        while (System.currentTimeMillis() < deadlineMs) {
            val mailbox = getJson(
                url = "$serverOrigin${SyncPaths.enrollmentMailbox(inviteHandle)}",
                token = null,
                respSerializer = InviteMailboxResponse.serializer(),
            )
            when (mailbox.status.lowercase()) {
                "admitted" -> return mailbox
                "cancelled", "expired" -> throw IOException("Invite ${mailbox.status.lowercase()}")
            }
            delay(INVITE_POLL_INTERVAL_MS)
        }
        throw IOException("Timed out waiting for invite admission")
    }

    private fun requirePaired(): InternetSyncCredentials {
        val creds = credentialStore.load()
        check(creds.isPaired) { "Device is not paired with an Internet Sync server" }
        return creds
    }

    private fun resolveLocalPdfFile(notebookId: String, sha256: String): File {
        val bySha = File(pdfsDir, "$sha256.pdf")
        return if (bySha.isFile) bySha else File(pdfsDir, "$notebookId.pdf")
    }

    private fun refreshPendingCount() {
        _state.update { it.copy(pendingOutboxCount = store.countOutbox()) }
    }

    private fun refreshPendingCountAsync() {
        scope.launch { refreshPendingCount() }
    }

    private fun setBusy(busy: Boolean, clearError: Boolean = false) {
        _state.update {
            it.copy(
                isBusy = busy,
                lastError = if (clearError) null else it.lastError,
            )
        }
    }

    private fun recordError(t: Throwable) {
        _state.update { it.copy(lastError = t.message ?: t.javaClass.simpleName) }
    }

    private fun <Req, Resp> postJson(
        url: String,
        token: String?,
        body: Req,
        reqSerializer: KSerializer<Req>,
        respSerializer: KSerializer<Resp>,
    ): Resp {
        val raw = InternetSyncJson.encodeToString(reqSerializer, body)
        val builder = Request.Builder()
            .url(url)
            .post(raw.toRequestBody(jsonMediaType))
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
        return httpClient.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw parseHttpError(response.code, text)
            InternetSyncJson.decodeFromString(respSerializer, text)
        }
    }

    private fun <Req> postJsonNoResponse(
        url: String,
        token: String?,
        body: Req,
        reqSerializer: KSerializer<Req>,
    ) {
        val raw = InternetSyncJson.encodeToString(reqSerializer, body)
        val builder = Request.Builder()
            .url(url)
            .post(raw.toRequestBody(jsonMediaType))
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
        httpClient.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw parseHttpError(response.code, text)
        }
    }

    private fun <Resp> getJson(
        url: String,
        token: String?,
        respSerializer: KSerializer<Resp>,
    ): Resp = InternetSyncJson.decodeFromString(respSerializer, getText(url, token))

    private fun getText(url: String, token: String?): String {
        val builder = Request.Builder().url(url).get()
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
        return httpClient.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw parseHttpError(response.code, text)
            text
        }
    }

    private fun putChunk(url: String, token: String, bytes: ByteArray, length: Int) {
        val body = object : RequestBody() {
            override fun contentType() = octetStreamType
            override fun contentLength(): Long = length.toLong()
            override fun writeTo(sink: BufferedSink) {
                sink.write(bytes, 0, length)
            }
        }
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .put(body)
            .build()
        httpClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw parseHttpError(response.code, text)
        }
    }

    private fun parseHttpError(code: Int, rawBody: String): SyncHttpException {
        val parsed = runCatching {
            InternetSyncJson.decodeFromString(SyncErrorBody.serializer(), rawBody)
        }.getOrNull()
        val msg = parsed?.let { "${it.error}${it.detail?.let { d -> ": $d" }.orEmpty()}" }
            ?: "HTTP $code: $rawBody"
        return SyncHttpException(code = code, errorBody = parsed, message = msg)
    }

    private fun streamFileChunks(
        file: File,
        chunkSize: Int,
        skipIndices: Set<Int>,
        onChunk: (index: Int, buffer: ByteArray, length: Int) -> Unit,
    ) {
        val buffer = ByteArray(chunkSize)
        var index = 0
        FileInputStream(file).use { input ->
            while (true) {
                var filled = 0
                while (filled < chunkSize) {
                    val read = input.read(buffer, filled, chunkSize - filled)
                    if (read <= 0) break
                    filled += read
                }
                if (filled <= 0) break
                if (index !in skipIndices) {
                    onChunk(index, buffer, filled)
                }
                index += 1
            }
        }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    private fun randomBytes(size: Int): ByteArray = ByteArray(size).also(secureRandom::nextBytes)

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        fun defaultSseClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
}
