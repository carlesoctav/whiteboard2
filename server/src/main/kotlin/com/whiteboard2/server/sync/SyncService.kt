package com.whiteboard2.server.sync

import com.whiteboard2.sync.wire.InvitationCodec
import com.whiteboard2.synccore.AdmissionGate
import com.whiteboard2.synccore.BlobStore
import com.whiteboard2.synccore.CryptoUtil
import com.whiteboard2.synccore.LocalFsBlobStore
import com.whiteboard2.synccore.SqliteSyncStore
import com.whiteboard2.synccore.SyncEventBus
import com.whiteboard2.synccore.SyncException
import com.whiteboard2.synccore.SyncStore
import com.whiteboard2.synccore.WritePolicy
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class SyncService(
    val config: ServerConfig,
    val store: SyncStore,
    val blobStore: BlobStore,
    val eventBus: SyncEventBus = SyncEventBus(),
    val admission: AdmissionGate = AdmissionGate(),
    clock: () -> Long = System::currentTimeMillis,
    projectorFactory: ((SyncService) -> VaultMirrorProjector)? = null,
) : AutoCloseable {

    private val onlineDevices = ConcurrentHashMap<String, MutableSet<String>>()
    private val bootstrapStageRoot = File(config.dataDir, "bootstrap-staging").apply { mkdirs() }

    init {
        store.ensureTenantAndVault(
            tenantId = config.defaultTenantId,
            tenantName = config.defaultTenantId,
            vaultId = config.defaultVaultId,
            appKind = "whiteboard2",
            writePolicy = WritePolicy.SINGLE_WRITER,
        )
    }

    fun isDeviceOnline(vaultId: String, deviceId: String): Boolean =
        onlineDevices[vaultId]?.contains(deviceId) == true

    val projector: VaultMirrorProjector = projectorFactory?.invoke(this) ?: Whiteboard2Projector(
        config = config,
        store = store,
        blobStore = blobStore,
        eventBus = eventBus,
        isDeviceOnline = ::isDeviceOnline,
        clock = clock,
    )

    val mirrorAccess: MirrorAccess get() = projector

    /** Called after a tablet has sent its whole database. */
    @Volatile
    var onBaseline: (vaultId: String) -> Unit = {}

    fun markSseConnected(vaultId: String, deviceId: String) {
        onlineDevices.computeIfAbsent(vaultId) { ConcurrentHashMap.newKeySet() }.add(deviceId)
    }

    fun markSseDisconnected(vaultId: String, deviceId: String) {
        onlineDevices[vaultId]?.remove(deviceId)
    }

    fun bootstrapChunkDir(sessionId: String): File = File(bootstrapStageRoot, sessionId)

    fun writeBootstrapChunk(sessionId: String, chunkIndex: Int, bytes: ByteArray) {
        val dir = bootstrapChunkDir(sessionId).apply { mkdirs() }
        File(dir, "chunk-$chunkIndex").writeBytes(bytes)
    }

    fun assembleBootstrapSession(sessionId: String, totalChunks: Int, expectedSha256: String, expectedTotalBytes: Long): File {
        val dir = bootstrapChunkDir(sessionId)
        val assembled = File(dir, "assembled.sqlite")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val buf = ByteArray(64 * 1024)
        assembled.outputStream().use { out ->
            for (i in 0 until totalChunks) {
                val chunk = File(dir, "chunk-$i")
                if (!chunk.isFile) {
                    throw SyncException(400, "BAD_REQUEST", "Missing bootstrap chunk $i")
                }
                chunk.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        total += n
                    }
                }
            }
        }
        if (total != expectedTotalBytes) {
            assembled.delete()
            throw SyncException(400, "HASH_MISMATCH", "Assembled bootstrap size $total != $expectedTotalBytes")
        }
        val actualSha = digest.digest().toHexString()
        if (actualSha != expectedSha256) {
            assembled.delete()
            throw SyncException(400, "HASH_MISMATCH", "Bootstrap sha256 mismatch: expected $expectedSha256 got $actualSha")
        }
        return assembled
    }

    fun cleanupBootstrapStage(sessionId: String) {
        bootstrapChunkDir(sessionId).deleteRecursively()
    }

    fun generateSetupToken(publicOrigin: String = config.publicOrigin, ttlSeconds: Long = 3600L): String {
        val created = store.createSetupToken(config.defaultVaultId, ttlSeconds)
        return InvitationCodec.encodeSetupHex(publicOrigin.trimEnd('/'), created.setupId, created.setupSecret)
    }

    override fun close() {
        store.close()
    }

    companion object {
        fun open(
            config: ServerConfig,
            projectorFactory: ((SyncService) -> VaultMirrorProjector)? = null,
        ): SyncService {
            config.dataDir.mkdirs()
            val store = SqliteSyncStore(config.controlPlaneDbFile)
            val blobStore = LocalFsBlobStore(config.blobsDir)
            return SyncService(config, store, blobStore, projectorFactory = projectorFactory)
        }
    }
}

object SyncCliBootstrap {
    /**
     * Handles `java -jar wb2-server.jar setup [--url <origin>] [--ttl <seconds>] [--invitation-only]`.
     */
    fun runSetupCommand(args: List<String>, config: ServerConfig = ServerConfig.fromEnv()): String {
        var origin = config.publicOrigin
        var ttl = 3600L
        var invitationOnly = false
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "--url" -> {
                    origin = args.getOrNull(++i) ?: error("Missing value for --url")
                    i++
                }
                "--ttl" -> {
                    ttl = (args.getOrNull(++i) ?: error("Missing value for --ttl")).toLong()
                    i++
                }
                "--invitation-only" -> {
                    invitationOnly = true
                    i++
                }
                else -> error("Unknown setup option: '$a'")
            }
        }
        val token = SyncService.open(config).use { svc ->
            svc.generateSetupToken(publicOrigin = origin, ttlSeconds = ttl)
        }
        return if (invitationOnly) token else "${TerminalQr.render(token)}\n$token"
    }

    /**
     * Handles `java -jar wb2-server.jar invite [--url <origin>] [--ttl <seconds>] [--invitation-only]`.
     * Registers a READER invite, prints its QR + WB2:... token, and waits to auto-admit the joiner.
     */
    fun runInviteCommand(args: List<String>, config: ServerConfig = ServerConfig.fromEnv()) {
        var origin = config.publicOrigin
        var ttl = 600L
        var invitationOnly = false
        var i = 0
        while (i < args.size) {
            when (val a = args[i]) {
                "--url" -> {
                    origin = args.getOrNull(++i) ?: error("Missing value for --url")
                    i++
                }
                "--ttl" -> {
                    ttl = (args.getOrNull(++i) ?: error("Missing value for --ttl")).toLong()
                    i++
                }
                "--invitation-only" -> {
                    invitationOnly = true
                    i++
                }
                else -> error("Unknown invite option: '$a'")
            }
        }
        val handle = CryptoUtil.randomHex(32)
        val psk = CryptoUtil.randomHex(32)
        val pskHash = CryptoUtil.sha256Hex(psk)
        val vaultId = config.defaultVaultId
        SyncService.open(config).use { svc ->
            svc.store.registerInvitation(
                vaultId = vaultId,
                inviterDeviceId = "server-cli",
                inviteHandle = handle,
                role = com.whiteboard2.synccore.SyncRole.READER,
                ttlSeconds = ttl,
                pskHash = pskHash,
            )
            val token = InvitationCodec.encodeDeviceHex(origin.trimEnd('/'), vaultId, handle, psk)
            if (invitationOnly) {
                println(token)
            } else {
                println("${TerminalQr.render(token)}\n$token")
            }
            System.out.flush()

            val deadline = System.currentTimeMillis() + ttl * 1000L
            while (System.currentTimeMillis() < deadline) {
                val box = svc.store.getInvitationMailbox(handle)
                if (box.status == "pending") {
                    val admitted = svc.store.admitInvitation(
                        vaultId = vaultId,
                        inviterDeviceId = "server-cli",
                        inviteHandle = handle,
                        role = com.whiteboard2.synccore.SyncRole.READER,
                    )
                    System.err.println("Admitted READER device '${admitted.device.deviceName}' (${admitted.device.deviceId}).")
                    return
                }
                if (box.status != "open") error("Invite ended with status '${box.status}'")
                Thread.sleep(300L)
            }
            error("Timed out waiting for reader device to join")
        }
    }
}
