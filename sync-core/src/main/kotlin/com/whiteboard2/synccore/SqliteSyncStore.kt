package com.whiteboard2.synccore

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

interface SyncStore : AutoCloseable {
    fun ensureTenantAndVault(
        tenantId: String,
        tenantName: String,
        vaultId: String,
        appKind: String,
        writePolicy: WritePolicy = WritePolicy.SINGLE_WRITER,
        encryptionMode: String = "plaintext_tls",
    ): VaultRecord

    fun getVault(vaultId: String): VaultRecord
    fun authenticateDevice(bearerToken: String): AuthenticatedDevice
    fun listDevices(vaultId: String): List<DeviceRecord>
    fun getDevice(deviceId: String): DeviceRecord?

    fun createSetupToken(vaultId: String, ttlSeconds: Long = 3600L): CreatedSetupToken
    fun claimSetupToken(setupId: String, setupSecret: String, deviceName: String): ClaimedSetupResult

    fun registerInvitation(
        vaultId: String,
        inviterDeviceId: String,
        inviteHandle: String,
        role: SyncRole,
        ttlSeconds: Long,
        pskHash: String,
    ): PairingInvitationRecord

    fun postInvitationJoin(
        vaultId: String,
        inviteHandle: String,
        deviceName: String,
        requestPayload: String,
    ): PairingInvitationRecord

    fun getInvitationMailbox(inviteHandle: String): PairingInvitationRecord

    fun admitInvitation(
        vaultId: String,
        inviterDeviceId: String,
        inviteHandle: String,
        role: SyncRole,
    ): AdmittedInvitationResult

    fun cancelInvitation(vaultId: String, inviteHandle: String): PairingInvitationRecord

    fun revokeDevice(vaultId: String, targetDeviceId: String): Pair<DeviceRecord, VaultRecord>

    fun handoffWriter(
        vaultId: String,
        callerDeviceId: String,
        targetDeviceId: String,
        expectedEpoch: Long,
        finalSeq: Long,
    ): EpochTransitionResult

    fun promoteWriter(
        vaultId: String,
        callerDeviceId: String,
        targetDeviceId: String,
        force: Boolean,
        expectedEpoch: Long?,
    ): EpochTransitionResult

    fun declareBootstrap(
        vaultId: String,
        writerEpoch: Long,
        totalBytes: Long,
        chunkSize: Int,
        totalChunks: Int,
        sha256: String,
        baseSeq: Long,
        ttlSeconds: Long = 86400L,
    ): BootstrapSessionRecord

    fun recordBootstrapChunk(sessionId: String, chunkIndex: Int, sizeBytes: Int): BootstrapSessionRecord
    fun getBootstrapSession(sessionId: String): BootstrapSessionRecord
    fun markBootstrapPublished(sessionId: String, sha256: String, headSeq: Long): BootstrapSessionRecord
    fun latestPublishedBootstrap(vaultId: String): BootstrapSessionRecord?

    fun appendTailOps(
        auth: AuthenticatedDevice,
        writerEpoch: Long,
        baseSeq: Long,
        ops: List<TailOpInput>,
    ): TailAppendResult

    fun pullTailOps(vaultId: String, afterSeq: Long, limit: Int): TailPullResult

    /** All ops of these types, in order. */
    fun tailOpsOfTypes(vaultId: String, opTypes: Set<String>): List<VaultOpRecord>
    fun resolveTailOps(vaultId: String, opIds: List<String>): TailResolveResult

    fun appendSourceOp(
        vaultId: String,
        opId: String,
        opType: String,
        payloadJson: String,
    ): SourceOpRecord

    fun pullSourceOps(vaultId: String, afterSeq: Long, limit: Int): SourcePullResult

    fun upsertBlobMeta(
        tenantId: String,
        vaultId: String,
        sha256: String,
        contentType: String,
        totalBytes: Long,
        chunkSize: Int,
        totalChunks: Int,
        status: String,
    ): BlobMetaRecord

    fun getBlobMeta(tenantId: String, sha256: String): BlobMetaRecord?
    fun markBlobComplete(tenantId: String, sha256: String): BlobMetaRecord
}

class SqliteSyncStore(
    val dbFile: File,
    private val clock: () -> Long = System::currentTimeMillis,
) : SyncStore {
    private val conn: Connection

    init {
        dbFile.parentFile?.mkdirs()
        conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}")
        conn.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA foreign_keys=ON")
            st.execute("PRAGMA busy_timeout=5000")
            DDL.forEach(st::execute)
        }
    }

    override fun close() {
        conn.close()
    }

    private fun <T> inTransaction(block: () -> T): T {
        conn.autoCommit = false
        try {
            val result = block()
            conn.commit()
            return result
        } catch (t: Throwable) {
            conn.rollback()
            throw t
        } finally {
            conn.autoCommit = true
        }
    }

    private fun <T> query(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { idx, arg -> ps.setObject(idx + 1, arg) }
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(map(rs)) }
            }
        }

    private fun exec(sql: String, vararg args: Any?): Int =
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { idx, arg -> ps.setObject(idx + 1, arg) }
            ps.executeUpdate()
        }

    private fun readVault(rs: ResultSet) = VaultRecord(
        vaultId = rs.getString("vault_id"),
        tenantId = rs.getString("tenant_id"),
        appKind = rs.getString("app_kind"),
        writePolicy = WritePolicy.fromDb(rs.getString("write_policy")),
        encryptionMode = rs.getString("encryption_mode"),
        activeWriterDeviceId = rs.getString("active_writer_device_id"),
        writerEpoch = rs.getLong("writer_epoch"),
        headSeq = rs.getLong("head_seq"),
        sourceSeq = rs.getLong("source_seq"),
        createdAt = rs.getLong("created_at"),
    )

    private fun readDevice(rs: ResultSet) = DeviceRecord(
        deviceId = rs.getString("device_id"),
        vaultId = rs.getString("vault_id"),
        deviceName = rs.getString("device_name"),
        role = SyncRole.fromDb(rs.getString("role")),
        lastSeenAt = rs.getLong("last_seen_at"),
        createdAt = rs.getLong("created_at"),
        revokedAt = rs.getLong("revoked_at"),
    )

    private fun readInvitation(rs: ResultSet, now: Long): PairingInvitationRecord {
        val rawStatus = rs.getString("status")
        val expiresAt = rs.getLong("expires_at")
        val effectiveStatus = if ((rawStatus == "open" || rawStatus == "pending") && now > expiresAt) {
            "expired"
        } else {
            rawStatus
        }
        return PairingInvitationRecord(
            inviteHandle = rs.getString("invite_handle"),
            vaultId = rs.getString("vault_id"),
            inviterDeviceId = rs.getString("inviter_device_id"),
            role = SyncRole.fromDb(rs.getString("role")),
            pskHash = rs.getString("psk_hash"),
            status = effectiveStatus,
            joinerDeviceName = rs.getString("joiner_device_name"),
            requestPayload = rs.getString("request_payload"),
            admittedDeviceId = rs.getString("admitted_device_id"),
            issuedTokenPlaintext = if (effectiveStatus == "admitted") rs.getString("issued_token_plaintext") else null,
            expiresAt = expiresAt,
            createdAt = rs.getLong("created_at"),
        )
    }

    private fun readBootstrap(rs: ResultSet): BootstrapSessionRecord {
        val sessionId = rs.getString("session_id")
        val chunks = query(
            "SELECT chunk_index FROM bootstrap_chunks WHERE session_id = ? ORDER BY chunk_index",
            sessionId,
        ) { it.getInt(1) }
        return BootstrapSessionRecord(
            sessionId = sessionId,
            vaultId = rs.getString("vault_id"),
            writerEpoch = rs.getLong("writer_epoch"),
            status = rs.getString("status"),
            totalBytes = rs.getLong("total_bytes"),
            chunkSize = rs.getInt("chunk_size"),
            totalChunks = rs.getInt("total_chunks"),
            sha256 = rs.getString("sha256"),
            baseSeq = rs.getLong("base_seq"),
            headSeq = rs.getLong("head_seq"),
            uploadedChunks = chunks,
            expiresAt = rs.getLong("expires_at"),
            publishedAt = rs.getLong("published_at"),
        )
    }

    @Synchronized
    override fun ensureTenantAndVault(
        tenantId: String,
        tenantName: String,
        vaultId: String,
        appKind: String,
        writePolicy: WritePolicy,
        encryptionMode: String,
    ): VaultRecord = inTransaction {
        val now = clock()
        exec(
            "INSERT OR IGNORE INTO tenants(tenant_id, name, created_at) VALUES (?, ?, ?)",
            tenantId,
            tenantName,
            now,
        )
        exec(
            """
            INSERT OR IGNORE INTO vaults(
                vault_id, tenant_id, app_kind, write_policy, encryption_mode,
                active_writer_device_id, writer_epoch, head_seq, source_seq, created_at
            ) VALUES (?, ?, ?, ?, ?, NULL, 0, 0, 0, ?)
            """.trimIndent(),
            vaultId,
            tenantId,
            appKind,
            writePolicy.dbValue,
            encryptionMode,
            now,
        )
        getVault(vaultId)
    }

    @Synchronized
    override fun getVault(vaultId: String): VaultRecord =
        query("SELECT * FROM vaults WHERE vault_id = ?", vaultId, map = ::readVault).firstOrNull()
            ?: throw SyncException(404, "NOT_FOUND", "Unknown vault '$vaultId'")

    @Synchronized
    override fun authenticateDevice(bearerToken: String): AuthenticatedDevice {
        if (bearerToken.isBlank()) {
            throw SyncException(401, "UNAUTHORIZED", "Missing bearer token")
        }
        val tokenHash = CryptoUtil.sha256Hex(bearerToken)
        val device = query("SELECT * FROM devices WHERE token_sha256 = ?", tokenHash, map = ::readDevice)
            .firstOrNull()
            ?: throw SyncException(401, "UNAUTHORIZED", "Invalid device token")
        if (device.revokedAt != 0L) {
            throw SyncException(401, "UNAUTHORIZED", "Device '${device.deviceId}' has been revoked")
        }
        val now = clock()
        exec("UPDATE devices SET last_seen_at = ? WHERE device_id = ?", now, device.deviceId)
        val vault = getVault(device.vaultId)
        return AuthenticatedDevice(device.copy(lastSeenAt = now), vault)
    }

    @Synchronized
    override fun listDevices(vaultId: String): List<DeviceRecord> =
        query("SELECT * FROM devices WHERE vault_id = ? ORDER BY created_at", vaultId, map = ::readDevice)

    @Synchronized
    override fun getDevice(deviceId: String): DeviceRecord? =
        query("SELECT * FROM devices WHERE device_id = ?", deviceId, map = ::readDevice).firstOrNull()

    @Synchronized
    override fun createSetupToken(vaultId: String, ttlSeconds: Long): CreatedSetupToken = inTransaction {
        getVault(vaultId)
        val now = clock()
        val setupId = CryptoUtil.randomHex(32)
        val setupSecret = CryptoUtil.randomHex(32)
        val expiresAt = now + ttlSeconds * 1000L
        exec(
            """
            INSERT INTO setup_tokens(setup_id, vault_id, secret_sha256, expires_at, consumed_at, created_at)
            VALUES (?, ?, ?, ?, 0, ?)
            """.trimIndent(),
            setupId,
            vaultId,
            CryptoUtil.sha256Hex(setupSecret),
            expiresAt,
            now,
        )
        CreatedSetupToken(setupId, setupSecret, vaultId, expiresAt)
    }

    @Synchronized
    override fun claimSetupToken(
        setupId: String,
        setupSecret: String,
        deviceName: String,
    ): ClaimedSetupResult = inTransaction {
        val now = clock()
        val row = query(
            "SELECT vault_id, secret_sha256, expires_at, consumed_at FROM setup_tokens WHERE setup_id = ?",
            setupId,
        ) { rs ->
            SetupRow(
                vaultId = rs.getString(1),
                secretSha256 = rs.getString(2),
                expiresAt = rs.getLong(3),
                consumedAt = rs.getLong(4),
            )
        }.firstOrNull() ?: throw SyncException(401, "INVALID_TOKEN", "Unknown setup token")

        if (row.consumedAt != 0L) {
            throw SyncException(409, "CONFLICT", "Setup token already consumed")
        }
        if (now > row.expiresAt) {
            throw SyncException(410, "EXPIRED", "Setup token expired")
        }
        if (!CryptoUtil.constantTimeEquals(CryptoUtil.sha256Hex(setupSecret), row.secretSha256)) {
            throw SyncException(401, "INVALID_TOKEN", "Setup secret mismatch")
        }

        val vault = getVault(row.vaultId)
        val deviceId = "dev-${CryptoUtil.randomHex(12)}"
        val deviceToken = "wb2d_${CryptoUtil.randomHex(32)}"
        val nextEpoch = vault.writerEpoch + 1L

        exec("UPDATE setup_tokens SET consumed_at = ? WHERE setup_id = ?", now, setupId)
        if (vault.activeWriterDeviceId != null) {
            exec(
                "UPDATE devices SET role = ? WHERE device_id = ?",
                SyncRole.READER.dbValue,
                vault.activeWriterDeviceId,
            )
        }
        exec(
            """
            INSERT INTO devices(device_id, vault_id, device_name, role, token_sha256, last_seen_at, created_at, revoked_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, 0)
            """.trimIndent(),
            deviceId,
            vault.vaultId,
            deviceName.trim().ifEmpty { "Device" },
            SyncRole.WRITER.dbValue,
            CryptoUtil.sha256Hex(deviceToken),
            now,
            now,
        )
        exec(
            "UPDATE vaults SET active_writer_device_id = ?, writer_epoch = ? WHERE vault_id = ?",
            deviceId,
            nextEpoch,
            vault.vaultId,
        )
        val device = DeviceRecord(deviceId, vault.vaultId, deviceName.trim().ifEmpty { "Device" }, SyncRole.WRITER, now, now, 0L)
        ClaimedSetupResult(
            tenantId = vault.tenantId,
            vaultId = vault.vaultId,
            device = device,
            deviceToken = deviceToken,
            writerEpoch = nextEpoch,
            headSeq = vault.headSeq,
            sourceSeq = vault.sourceSeq,
        )
    }

    @Synchronized
    override fun registerInvitation(
        vaultId: String,
        inviterDeviceId: String,
        inviteHandle: String,
        role: SyncRole,
        ttlSeconds: Long,
        pskHash: String,
    ): PairingInvitationRecord = inTransaction {
        if (inviteHandle.isBlank()) throw SyncException(400, "BAD_REQUEST", "Empty invite_handle")
        if (role == SyncRole.WRITER) {
            throw SyncException(400, "BAD_REQUEST", "Invitations cannot directly assign WRITER; join as READER then handoff/promote")
        }
        val now = clock()
        val expiresAt = now + ttlSeconds.coerceIn(30L, 3600L) * 1000L
        exec(
            """
            INSERT INTO pairing_invitations(
                invite_handle, vault_id, inviter_device_id, role, psk_hash, status,
                joiner_device_name, request_payload, admitted_device_id, issued_token_plaintext,
                expires_at, created_at
            ) VALUES (?, ?, ?, ?, ?, 'open', NULL, NULL, NULL, NULL, ?, ?)
            """.trimIndent(),
            inviteHandle,
            vaultId,
            inviterDeviceId,
            role.dbValue,
            pskHash,
            expiresAt,
            now,
        )
        getInvitationMailbox(inviteHandle)
    }

    @Synchronized
    override fun postInvitationJoin(
        vaultId: String,
        inviteHandle: String,
        deviceName: String,
        requestPayload: String,
    ): PairingInvitationRecord = inTransaction {
        val inv = getInvitationMailbox(inviteHandle)
        if (inv.vaultId != vaultId) throw SyncException(404, "NOT_FOUND", "Invitation not found for vault")
        if (inv.status == "expired") throw SyncException(410, "EXPIRED", "Invitation expired")
        if (inv.status != "open" && inv.status != "pending") {
            throw SyncException(409, "CONFLICT", "Invitation is ${inv.status}")
        }
        exec(
            """
            UPDATE pairing_invitations
            SET status = 'pending', joiner_device_name = ?, request_payload = ?
            WHERE invite_handle = ?
            """.trimIndent(),
            deviceName.trim().ifEmpty { "Device" },
            requestPayload,
            inviteHandle,
        )
        getInvitationMailbox(inviteHandle)
    }

    @Synchronized
    override fun getInvitationMailbox(inviteHandle: String): PairingInvitationRecord {
        val now = clock()
        return query(
            "SELECT * FROM pairing_invitations WHERE invite_handle = ?",
            inviteHandle,
        ) { readInvitation(it, now) }.firstOrNull()
            ?: throw SyncException(404, "NOT_FOUND", "Invitation '$inviteHandle' not found")
    }

    @Synchronized
    override fun admitInvitation(
        vaultId: String,
        inviterDeviceId: String,
        inviteHandle: String,
        role: SyncRole,
    ): AdmittedInvitationResult = inTransaction {
        if (role == SyncRole.WRITER) {
            throw SyncException(400, "BAD_REQUEST", "Admit as READER or SERVICE_READER; use handoff/promote for WRITER")
        }
        val inv = getInvitationMailbox(inviteHandle)
        if (inv.vaultId != vaultId) throw SyncException(404, "NOT_FOUND", "Invitation not in vault")
        if (inv.status == "expired") throw SyncException(410, "EXPIRED", "Invitation expired")
        if (inv.status != "pending") {
            throw SyncException(409, "CONFLICT", "Invitation must be 'pending' to admit (was '${inv.status}')")
        }
        val now = clock()
        val deviceId = "dev-${CryptoUtil.randomHex(12)}"
        val deviceToken = "wb2d_${CryptoUtil.randomHex(32)}"
        val name = inv.joinerDeviceName ?: "Device"
        exec(
            """
            INSERT INTO devices(device_id, vault_id, device_name, role, token_sha256, last_seen_at, created_at, revoked_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, 0)
            """.trimIndent(),
            deviceId,
            vaultId,
            name,
            role.dbValue,
            CryptoUtil.sha256Hex(deviceToken),
            now,
            now,
        )
        exec(
            """
            UPDATE pairing_invitations
            SET status = 'admitted', role = ?, admitted_device_id = ?, issued_token_plaintext = ?
            WHERE invite_handle = ?
            """.trimIndent(),
            role.dbValue,
            deviceId,
            deviceToken,
            inviteHandle,
        )
        AdmittedInvitationResult(
            inviteHandle = inviteHandle,
            device = DeviceRecord(deviceId, vaultId, name, role, now, now, 0L),
            deviceToken = deviceToken,
        )
    }

    @Synchronized
    override fun cancelInvitation(vaultId: String, inviteHandle: String): PairingInvitationRecord = inTransaction {
        val inv = getInvitationMailbox(inviteHandle)
        if (inv.vaultId != vaultId) throw SyncException(404, "NOT_FOUND", "Invitation not in vault")
        if (inv.status == "open" || inv.status == "pending") {
            exec(
                "UPDATE pairing_invitations SET status = 'cancelled', issued_token_plaintext = NULL WHERE invite_handle = ?",
                inviteHandle,
            )
        }
        getInvitationMailbox(inviteHandle)
    }

    @Synchronized
    override fun revokeDevice(vaultId: String, targetDeviceId: String): Pair<DeviceRecord, VaultRecord> = inTransaction {
        val vault = getVault(vaultId)
        val device = getDevice(targetDeviceId)
            ?: throw SyncException(404, "NOT_FOUND", "Unknown device '$targetDeviceId'")
        if (device.vaultId != vaultId) throw SyncException(404, "NOT_FOUND", "Device not in vault")
        val now = clock()
        exec("UPDATE devices SET revoked_at = ? WHERE device_id = ?", now, targetDeviceId)
        if (vault.activeWriterDeviceId == targetDeviceId) {
            exec(
                "UPDATE vaults SET active_writer_device_id = NULL, writer_epoch = writer_epoch + 1 WHERE vault_id = ?",
                vaultId,
            )
        }
        getDevice(targetDeviceId)!! to getVault(vaultId)
    }

    @Synchronized
    override fun handoffWriter(
        vaultId: String,
        callerDeviceId: String,
        targetDeviceId: String,
        expectedEpoch: Long,
        finalSeq: Long,
    ): EpochTransitionResult = inTransaction {
        val vault = getVault(vaultId)
        if (vault.activeWriterDeviceId != callerDeviceId) {
            throw SyncException(403, "WRITER_ROLE_REQUIRED", "Only active writer may initiate graceful handoff")
        }
        if (expectedEpoch != vault.writerEpoch) {
            throw SyncException(409, "STALE_WRITER_EPOCH", "Expected epoch ${vault.writerEpoch}", currentEpoch = vault.writerEpoch)
        }
        if (finalSeq != vault.headSeq) {
            throw SyncException(409, "SEQ_GAP", "Flush outbox before handoff", expectedSeq = vault.headSeq, currentEpoch = vault.writerEpoch)
        }
        val target = getDevice(targetDeviceId)
            ?: throw SyncException(404, "NOT_FOUND", "Target device '$targetDeviceId' not found")
        if (target.vaultId != vaultId || target.revokedAt != 0L) {
            throw SyncException(400, "BAD_REQUEST", "Target device is invalid or revoked")
        }
        val nextEpoch = vault.writerEpoch + 1L
        exec("UPDATE devices SET role = ? WHERE device_id = ?", SyncRole.READER.dbValue, callerDeviceId)
        exec("UPDATE devices SET role = ? WHERE device_id = ?", SyncRole.WRITER.dbValue, targetDeviceId)
        exec(
            "UPDATE vaults SET active_writer_device_id = ?, writer_epoch = ? WHERE vault_id = ?",
            targetDeviceId,
            nextEpoch,
            vaultId,
        )
        EpochTransitionResult(vaultId, targetDeviceId, nextEpoch, vault.headSeq)
    }

    @Synchronized
    override fun promoteWriter(
        vaultId: String,
        callerDeviceId: String,
        targetDeviceId: String,
        force: Boolean,
        expectedEpoch: Long?,
    ): EpochTransitionResult = inTransaction {
        val vault = getVault(vaultId)
        val caller = getDevice(callerDeviceId)
            ?: throw SyncException(401, "UNAUTHORIZED", "Caller device not found")
        if (caller.role == SyncRole.SERVICE_READER) {
            throw SyncException(403, "WRITER_ROLE_REQUIRED", "SERVICE_READER cannot promote writer")
        }
        if (!force) {
            if (vault.activeWriterDeviceId != null && vault.activeWriterDeviceId != callerDeviceId) {
                throw SyncException(403, "WRITER_ROLE_REQUIRED", "Use force=true to take over from active writer")
            }
            if (expectedEpoch != null && expectedEpoch != vault.writerEpoch) {
                throw SyncException(409, "STALE_WRITER_EPOCH", "Expected epoch ${vault.writerEpoch}", currentEpoch = vault.writerEpoch)
            }
        }
        val target = getDevice(targetDeviceId)
            ?: throw SyncException(404, "NOT_FOUND", "Target device '$targetDeviceId' not found")
        if (target.vaultId != vaultId || target.revokedAt != 0L) {
            throw SyncException(400, "BAD_REQUEST", "Target device is invalid or revoked")
        }
        val nextEpoch = vault.writerEpoch + 1L
        if (vault.activeWriterDeviceId != null && vault.activeWriterDeviceId != targetDeviceId) {
            exec("UPDATE devices SET role = ? WHERE device_id = ?", SyncRole.READER.dbValue, vault.activeWriterDeviceId)
        }
        exec("UPDATE devices SET role = ? WHERE device_id = ?", SyncRole.WRITER.dbValue, targetDeviceId)
        exec(
            "UPDATE vaults SET active_writer_device_id = ?, writer_epoch = ? WHERE vault_id = ?",
            targetDeviceId,
            nextEpoch,
            vaultId,
        )
        EpochTransitionResult(vaultId, targetDeviceId, nextEpoch, vault.headSeq)
    }

    @Synchronized
    override fun declareBootstrap(
        vaultId: String,
        writerEpoch: Long,
        totalBytes: Long,
        chunkSize: Int,
        totalChunks: Int,
        sha256: String,
        baseSeq: Long,
        ttlSeconds: Long,
    ): BootstrapSessionRecord = inTransaction {
        CryptoUtil.validateSha256Hex(sha256)
        val now = clock()
        val sessionId = "bs-${CryptoUtil.randomHex(16)}"
        val expiresAt = now + ttlSeconds * 1000L
        exec(
            """
            INSERT INTO bootstrap_sessions(
                session_id, vault_id, writer_epoch, status, total_bytes, chunk_size,
                total_chunks, sha256, base_seq, head_seq, expires_at, published_at, created_at
            ) VALUES (?, ?, ?, 'staging', ?, ?, ?, ?, ?, ?, ?, 0, ?)
            """.trimIndent(),
            sessionId,
            vaultId,
            writerEpoch,
            totalBytes,
            chunkSize,
            totalChunks,
            sha256,
            baseSeq,
            baseSeq,
            expiresAt,
            now,
        )
        getBootstrapSession(sessionId)
    }

    @Synchronized
    override fun recordBootstrapChunk(sessionId: String, chunkIndex: Int, sizeBytes: Int): BootstrapSessionRecord =
        inTransaction {
            val session = getBootstrapSession(sessionId)
            if (session.status != "staging") {
                throw SyncException(409, "CONFLICT", "Bootstrap session is ${session.status}")
            }
            if (chunkIndex !in 0 until session.totalChunks) {
                throw SyncException(400, "BAD_REQUEST", "Chunk index $chunkIndex out of 0..${session.totalChunks - 1}")
            }
            exec(
                "INSERT OR REPLACE INTO bootstrap_chunks(session_id, chunk_index, size_bytes) VALUES (?, ?, ?)",
                sessionId,
                chunkIndex,
                sizeBytes,
            )
            getBootstrapSession(sessionId)
        }

    @Synchronized
    override fun getBootstrapSession(sessionId: String): BootstrapSessionRecord =
        query("SELECT * FROM bootstrap_sessions WHERE session_id = ?", sessionId, map = ::readBootstrap)
            .firstOrNull()
            ?: throw SyncException(404, "NOT_FOUND", "Unknown bootstrap session '$sessionId'")

    @Synchronized
    override fun markBootstrapPublished(sessionId: String, sha256: String, headSeq: Long): BootstrapSessionRecord =
        inTransaction {
            val session = getBootstrapSession(sessionId)
            if (session.sha256 != sha256) {
                throw SyncException(400, "HASH_MISMATCH", "Session sha256 mismatch")
            }
            val now = clock()
            exec(
                "UPDATE bootstrap_sessions SET status = 'published', head_seq = ?, published_at = ? WHERE session_id = ?",
                headSeq,
                now,
                sessionId,
            )
            val vault = getVault(session.vaultId)
            if (headSeq > vault.headSeq) {
                exec("UPDATE vaults SET head_seq = ? WHERE vault_id = ?", headSeq, session.vaultId)
            }
            getBootstrapSession(sessionId)
        }

    @Synchronized
    override fun latestPublishedBootstrap(vaultId: String): BootstrapSessionRecord? =
        query(
            """
            SELECT * FROM bootstrap_sessions
            WHERE vault_id = ? AND status = 'published'
            ORDER BY writer_epoch DESC, published_at DESC
            LIMIT 1
            """.trimIndent(),
            vaultId,
            map = ::readBootstrap,
        ).firstOrNull()

    @Synchronized
    override fun appendTailOps(
        auth: AuthenticatedDevice,
        writerEpoch: Long,
        baseSeq: Long,
        ops: List<TailOpInput>,
    ): TailAppendResult = inTransaction {
        val vault = getVault(auth.vault.vaultId)
        val device = auth.device
        if (vault.writePolicy == WritePolicy.SINGLE_WRITER) {
            if (device.role != SyncRole.WRITER || vault.activeWriterDeviceId != device.deviceId) {
                throw SyncException(
                    403,
                    "WRITER_ROLE_REQUIRED",
                    "Device '${device.deviceId}' is ${device.role}, active writer is '${vault.activeWriterDeviceId}'",
                    currentEpoch = vault.writerEpoch,
                )
            }
            if (writerEpoch != vault.writerEpoch) {
                throw SyncException(
                    409,
                    "STALE_WRITER_EPOCH",
                    "Client epoch $writerEpoch != current epoch ${vault.writerEpoch}",
                    currentEpoch = vault.writerEpoch,
                )
            }
        } else if (device.role != SyncRole.WRITER) {
            throw SyncException(403, "WRITER_ROLE_REQUIRED", "Device '${device.deviceId}' is ${device.role}")
        }

        if (ops.isEmpty()) {
            return@inTransaction TailAppendResult(vault.writerEpoch, vault.headSeq, emptyList(), emptyList())
        }

        val existing = HashMap<String, Long>()
        for (op in ops) {
            val found = query(
                "SELECT seq FROM vault_ops WHERE vault_id = ? AND op_id = ?",
                vault.vaultId,
                op.opId,
            ) { it.getLong(1) }.firstOrNull()
            if (found != null) existing[op.opId] = found
        }

        val fresh = ops.filter { it.opId !in existing }
        if (fresh.isEmpty()) {
            val accepted = ops.map { it.opId to existing.getValue(it.opId) }
            return@inTransaction TailAppendResult(vault.writerEpoch, vault.headSeq, accepted, emptyList())
        }

        if (vault.writePolicy == WritePolicy.SINGLE_WRITER) {
            val expectedBase = baseSeq + (ops.size - fresh.size)
            if (expectedBase != vault.headSeq) {
                throw SyncException(
                    409,
                    "SEQ_GAP",
                    "Expected base_seq=${vault.headSeq}, got $baseSeq (alreadyApplied=${ops.size - fresh.size})",
                    expectedSeq = vault.headSeq,
                    currentEpoch = vault.writerEpoch,
                )
            }
        }

        var nextSeq = vault.headSeq
        val newlyAppended = ArrayList<VaultOpRecord>(fresh.size)
        val now = clock()
        for (op in fresh) {
            nextSeq += 1L
            val ts = if (op.createdAt > 0L) op.createdAt else now
            exec(
                """
                INSERT INTO vault_ops(vault_id, seq, op_id, device_id, writer_epoch, op_type, payload_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                vault.vaultId,
                nextSeq,
                op.opId,
                device.deviceId,
                vault.writerEpoch,
                op.opType,
                op.payloadJson,
                ts,
            )
            existing[op.opId] = nextSeq
            newlyAppended.add(
                VaultOpRecord(
                    vaultId = vault.vaultId,
                    seq = nextSeq,
                    opId = op.opId,
                    deviceId = device.deviceId,
                    writerEpoch = vault.writerEpoch,
                    opType = op.opType,
                    payloadJson = op.payloadJson,
                    createdAt = ts,
                ),
            )
        }
        exec("UPDATE vaults SET head_seq = ? WHERE vault_id = ?", nextSeq, vault.vaultId)
        val accepted = ops.map { it.opId to existing.getValue(it.opId) }
        TailAppendResult(vault.writerEpoch, nextSeq, accepted, newlyAppended)
    }

    @Synchronized
    override fun pullTailOps(vaultId: String, afterSeq: Long, limit: Int): TailPullResult {
        val vault = getVault(vaultId)
        val capped = limit.coerceIn(1, 500)
        val rows = query(
            """
            SELECT vault_id, seq, op_id, device_id, writer_epoch, op_type, payload_json, created_at
            FROM vault_ops
            WHERE vault_id = ? AND seq > ?
            ORDER BY seq ASC
            LIMIT ?
            """.trimIndent(),
            vaultId,
            afterSeq,
            capped + 1,
            map = ::readVaultOp,
        )
        val hasMore = rows.size > capped
        return TailPullResult(
            vault = vault,
            ops = if (hasMore) rows.subList(0, capped) else rows,
            hasMore = hasMore,
        )
    }

    @Synchronized
    override fun tailOpsOfTypes(vaultId: String, opTypes: Set<String>): List<VaultOpRecord> = query(
        """
        SELECT vault_id, seq, op_id, device_id, writer_epoch, op_type, payload_json, created_at
        FROM vault_ops
        WHERE vault_id = ? AND op_type IN (${opTypes.joinToString { "?" }})
        ORDER BY seq ASC
        """.trimIndent(),
        vaultId,
        *opTypes.toTypedArray(),
        map = ::readVaultOp,
    )

    private fun readVaultOp(rs: ResultSet) = VaultOpRecord(
        vaultId = rs.getString(1),
        seq = rs.getLong(2),
        opId = rs.getString(3),
        deviceId = rs.getString(4),
        writerEpoch = rs.getLong(5),
        opType = rs.getString(6),
        payloadJson = rs.getString(7),
        createdAt = rs.getLong(8),
    )

    @Synchronized
    override fun resolveTailOps(vaultId: String, opIds: List<String>): TailResolveResult {
        val vault = getVault(vaultId)
        val found = LinkedHashMap<String, Long>()
        val absent = ArrayList<String>()
        for (opId in opIds) {
            val seq = query(
                "SELECT seq FROM vault_ops WHERE vault_id = ? AND op_id = ?",
                vaultId,
                opId,
            ) { it.getLong(1) }.firstOrNull()
            if (seq != null) found[opId] = seq else absent.add(opId)
        }
        return TailResolveResult(found, absent, vault.headSeq, vault.writerEpoch)
    }

    @Synchronized
    override fun appendSourceOp(
        vaultId: String,
        opId: String,
        opType: String,
        payloadJson: String,
    ): SourceOpRecord = inTransaction {
        val vault = getVault(vaultId)
        val existing = query(
            "SELECT vault_id, source_seq, op_id, op_type, payload_json, created_at FROM source_ops WHERE vault_id = ? AND op_id = ?",
            vaultId,
            opId,
        ) { rs ->
            SourceOpRecord(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6))
        }.firstOrNull()
        if (existing != null) return@inTransaction existing

        val nextSeq = vault.sourceSeq + 1L
        val now = clock()
        exec(
            """
            INSERT INTO source_ops(vault_id, source_seq, op_id, op_type, payload_json, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            vaultId,
            nextSeq,
            opId,
            opType,
            payloadJson,
            now,
        )
        exec("UPDATE vaults SET source_seq = ? WHERE vault_id = ?", nextSeq, vaultId)
        SourceOpRecord(vaultId, nextSeq, opId, opType, payloadJson, now)
    }

    @Synchronized
    override fun pullSourceOps(vaultId: String, afterSeq: Long, limit: Int): SourcePullResult {
        val vault = getVault(vaultId)
        val capped = limit.coerceIn(1, 500)
        val rows = query(
            """
            SELECT vault_id, source_seq, op_id, op_type, payload_json, created_at
            FROM source_ops
            WHERE vault_id = ? AND source_seq > ?
            ORDER BY source_seq ASC
            LIMIT ?
            """.trimIndent(),
            vaultId,
            afterSeq,
            capped + 1,
        ) { rs ->
            SourceOpRecord(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6))
        }
        val hasMore = rows.size > capped
        return SourcePullResult(
            sourceSeq = vault.sourceSeq,
            ops = if (hasMore) rows.subList(0, capped) else rows,
            hasMore = hasMore,
        )
    }

    @Synchronized
    override fun upsertBlobMeta(
        tenantId: String,
        vaultId: String,
        sha256: String,
        contentType: String,
        totalBytes: Long,
        chunkSize: Int,
        totalChunks: Int,
        status: String,
    ): BlobMetaRecord = inTransaction {
        val now = clock()
        val completedAt = if (status == "complete") now else 0L
        exec(
            """
            INSERT INTO blobs(tenant_id, sha256, content_type, total_bytes, chunk_size, total_chunks, status, created_at, completed_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(tenant_id, sha256) DO UPDATE SET
                content_type = excluded.content_type,
                total_bytes = excluded.total_bytes,
                chunk_size = excluded.chunk_size,
                total_chunks = excluded.total_chunks,
                status = CASE WHEN blobs.status = 'complete' THEN 'complete' ELSE excluded.status END,
                completed_at = CASE WHEN blobs.status = 'complete' THEN blobs.completed_at ELSE excluded.completed_at END
            """.trimIndent(),
            tenantId,
            sha256,
            contentType,
            totalBytes,
            chunkSize,
            totalChunks,
            status,
            now,
            completedAt,
        )
        if (vaultId.isNotBlank()) {
            exec(
                "INSERT OR IGNORE INTO blob_refs(tenant_id, vault_id, sha256, created_at) VALUES (?, ?, ?, ?)",
                tenantId,
                vaultId,
                sha256,
                now,
            )
        }
        getBlobMeta(tenantId, sha256)!!
    }

    @Synchronized
    override fun getBlobMeta(tenantId: String, sha256: String): BlobMetaRecord? =
        query(
            "SELECT tenant_id, sha256, content_type, total_bytes, chunk_size, total_chunks, status, created_at, completed_at FROM blobs WHERE tenant_id = ? AND sha256 = ?",
            tenantId,
            sha256,
        ) { rs ->
            BlobMetaRecord(
                tenantId = rs.getString(1),
                sha256 = rs.getString(2),
                contentType = rs.getString(3),
                totalBytes = rs.getLong(4),
                chunkSize = rs.getInt(5),
                totalChunks = rs.getInt(6),
                status = rs.getString(7),
                createdAt = rs.getLong(8),
                completedAt = rs.getLong(9),
            )
        }.firstOrNull()

    @Synchronized
    override fun markBlobComplete(tenantId: String, sha256: String): BlobMetaRecord = inTransaction {
        val now = clock()
        exec(
            "UPDATE blobs SET status = 'complete', completed_at = ? WHERE tenant_id = ? AND sha256 = ?",
            now,
            tenantId,
            sha256,
        )
        getBlobMeta(tenantId, sha256)
            ?: throw SyncException(404, "NOT_FOUND", "Blob '$sha256' not declared")
    }

    private data class SetupRow(
        val vaultId: String,
        val secretSha256: String,
        val expiresAt: Long,
        val consumedAt: Long,
    )

    companion object {
        private val DDL = listOf(
            """
            CREATE TABLE IF NOT EXISTS tenants (
                tenant_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS users (
                user_id TEXT PRIMARY KEY,
                tenant_id TEXT NOT NULL REFERENCES tenants(tenant_id) ON DELETE CASCADE,
                email TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS vaults (
                vault_id TEXT PRIMARY KEY,
                tenant_id TEXT NOT NULL REFERENCES tenants(tenant_id) ON DELETE CASCADE,
                app_kind TEXT NOT NULL,
                write_policy TEXT NOT NULL DEFAULT 'single_writer',
                encryption_mode TEXT NOT NULL DEFAULT 'plaintext_tls',
                active_writer_device_id TEXT,
                writer_epoch INTEGER NOT NULL DEFAULT 0,
                head_seq INTEGER NOT NULL DEFAULT 0,
                source_seq INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                vault_id TEXT NOT NULL REFERENCES vaults(vault_id) ON DELETE CASCADE,
                device_name TEXT NOT NULL,
                role TEXT NOT NULL,
                token_sha256 TEXT NOT NULL UNIQUE,
                last_seen_at INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                revoked_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS setup_tokens (
                setup_id TEXT PRIMARY KEY,
                vault_id TEXT NOT NULL REFERENCES vaults(vault_id) ON DELETE CASCADE,
                secret_sha256 TEXT NOT NULL,
                expires_at INTEGER NOT NULL,
                consumed_at INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS pairing_invitations (
                invite_handle TEXT PRIMARY KEY,
                vault_id TEXT NOT NULL REFERENCES vaults(vault_id) ON DELETE CASCADE,
                inviter_device_id TEXT NOT NULL,
                role TEXT NOT NULL,
                psk_hash TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL,
                joiner_device_name TEXT,
                request_payload TEXT,
                admitted_device_id TEXT,
                issued_token_plaintext TEXT,
                expires_at INTEGER NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS bootstrap_sessions (
                session_id TEXT PRIMARY KEY,
                vault_id TEXT NOT NULL REFERENCES vaults(vault_id) ON DELETE CASCADE,
                writer_epoch INTEGER NOT NULL,
                status TEXT NOT NULL,
                total_bytes INTEGER NOT NULL,
                chunk_size INTEGER NOT NULL,
                total_chunks INTEGER NOT NULL,
                sha256 TEXT NOT NULL,
                base_seq INTEGER NOT NULL DEFAULT 0,
                head_seq INTEGER NOT NULL DEFAULT 0,
                expires_at INTEGER NOT NULL,
                published_at INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS bootstrap_chunks (
                session_id TEXT NOT NULL REFERENCES bootstrap_sessions(session_id) ON DELETE CASCADE,
                chunk_index INTEGER NOT NULL,
                size_bytes INTEGER NOT NULL,
                PRIMARY KEY (session_id, chunk_index)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS vault_ops (
                vault_id TEXT NOT NULL REFERENCES vaults(vault_id) ON DELETE CASCADE,
                seq INTEGER NOT NULL,
                op_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                writer_epoch INTEGER NOT NULL,
                op_type TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                PRIMARY KEY (vault_id, seq),
                UNIQUE (vault_id, op_id)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS source_ops (
                vault_id TEXT NOT NULL REFERENCES vaults(vault_id) ON DELETE CASCADE,
                source_seq INTEGER NOT NULL,
                op_id TEXT NOT NULL,
                op_type TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                PRIMARY KEY (vault_id, source_seq),
                UNIQUE (vault_id, op_id)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS blobs (
                tenant_id TEXT NOT NULL REFERENCES tenants(tenant_id) ON DELETE CASCADE,
                sha256 TEXT NOT NULL,
                content_type TEXT NOT NULL,
                total_bytes INTEGER NOT NULL,
                chunk_size INTEGER NOT NULL,
                total_chunks INTEGER NOT NULL,
                status TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                completed_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (tenant_id, sha256)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS blob_refs (
                tenant_id TEXT NOT NULL,
                vault_id TEXT NOT NULL REFERENCES vaults(vault_id) ON DELETE CASCADE,
                sha256 TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                PRIMARY KEY (tenant_id, vault_id, sha256)
            )
            """.trimIndent(),
        )
    }
}
