package com.whiteboard2.server

import com.whiteboard2.db.JdbcSqlDb
import com.whiteboard2.db.WbReader
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.server.sync.ServerConfig
import com.whiteboard2.server.sync.SyncService
import com.whiteboard2.server.sync.VaultMirrorProjector
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.synccore.TailOpInput
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

fun testConfig(dir: File, pat: String = "test-pat") = ServerConfig(
    bindHost = "127.0.0.1", bindPort = 8080, dataDir = dir, publicOrigin = "https://wb.example.test",
    mcpPat = pat, adminPassword = "pass", hmacSecret = "fedcba9876543210fedcba9876543210",
)

fun lineStroke(id: String) = WbStroke(id, "#eceef2", 4f, WbTool.LINE, listOf(WbPoint(100f, 100f), WbPoint(340f, 260f)))

/** A vault of a real server with a tablet that writes to it. */
class TestVault(
    val service: SyncService,
    val vaultId: String = service.config.defaultVaultId,
    tenantId: String = service.config.defaultTenantId,
    tablet: String = "Galaxy Tab",
) {
    init {
        service.store.ensureTenantAndVault(tenantId, tenantId, vaultId, "whiteboard2")
    }

    private val token = service.store.createSetupToken(vaultId).let {
        service.store.claimSetupToken(it.setupId, it.setupSecret, tablet).deviceToken
    }
    private var count = 0
    val mirror: VaultMirrorProjector get() = service.projector

    val epoch: Long get() = service.store.getVault(vaultId).writerEpoch

    /** Sends ops as the tablet does. They are in the log even when the mirror isn't told. */
    fun pushJson(vararg ops: String, applyToMirror: Boolean = true) {
        val auth = service.store.authenticateDevice(token)
        val result = service.store.appendTailOps(
            auth, auth.vault.writerEpoch, auth.vault.headSeq,
            ops.map { TailOpInput("op-${count++}", Json.parseToJsonElement(it).jsonObject["op"]!!.jsonPrimitive.content, it, System.currentTimeMillis()) },
        )
        if (applyToMirror) mirror.applyVaultOps(vaultId, result.writerEpoch, result.newlyAppended)
    }

    fun push(vararg ops: WbOpPayload, applyToMirror: Boolean = true) =
        pushJson(*ops.map { InternetSyncJson.encodeToString(WbOpPayload.serializer(), it) }.toTypedArray(), applyToMirror = applyToMirror)

    fun <T> read(block: (WbReader) -> T): T =
        mirror.openReadOnlyConnection(vaultId).use { block(WbReader(JdbcSqlDb(it))) }
}
