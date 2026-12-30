package com.whiteboard2.server.sync

import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.DEFAULT_PORTRAIT_SHEET_HEIGHT
import com.whiteboard2.model.DEFAULT_SECTION_NAME
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.WbDocument
import com.whiteboard2.server.render.JdbcWhiteboardReadStore
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.synccore.BlobStore
import com.whiteboard2.synccore.CryptoUtil
import com.whiteboard2.synccore.SyncEvent
import com.whiteboard2.synccore.SyncEventBus
import com.whiteboard2.synccore.SyncException
import com.whiteboard2.synccore.SyncStore
import com.whiteboard2.synccore.VaultOpRecord
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.encoding.Base64

private const val SQLITE_MAGIC = "SQLite format 3\u0000"
private const val LOCAL = WhiteboardSchema.SOURCE_LOCAL
private const val WRITER_ONLINE_WINDOW_MS = 90_000L

class Whiteboard2Projector(
    private val config: ServerConfig,
    private val store: SyncStore,
    private val blobStore: BlobStore,
    private val eventBus: SyncEventBus,
    private val isDeviceOnline: (vaultId: String, deviceId: String) -> Boolean = { _, _ -> false },
    private val clock: () -> Long = System::currentTimeMillis,
) : VaultMirrorProjector {

    private val vaultLocks = ConcurrentHashMap<String, Any>()
    private val readStore = JdbcWhiteboardReadStore(this)
    private val migratedFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        config.vaultsDir.mkdirs()
    }

    private fun lockFor(vaultId: String): Any = vaultLocks.computeIfAbsent(vaultId) { Any() }

    private fun vaultDir(vaultId: String): File = File(config.vaultsDir, vaultId)

    fun epochDbFile(vaultId: String, writerEpoch: Long): File =
        File(vaultDir(vaultId), "epoch-$writerEpoch.sqlite")

    override fun defaultVaultId(): String = config.defaultVaultId

    override fun readManifest(vaultId: String): NotebookManifest = readStore.readManifest(vaultId)

    override fun readRecentPages(vaultId: String, limit: Int): List<RecentPageSummary> =
        readStore.readRecentPages(vaultId, limit)

    override fun readDocument(vaultId: String, sectionId: String): WbDocument =
        readStore.readDocument(vaultId, sectionId)

    override fun getMirrorMeta(vaultId: String): MirrorMeta {
        val vault = store.getVault(vaultId)
        val writer = vault.activeWriterDeviceId?.let { store.getDevice(it) }
        val lastSyncedAt = writer?.lastSeenAt ?: 0L
        val online = writer != null && (
            isDeviceOnline(vaultId, writer.deviceId) ||
                (clock() - writer.lastSeenAt) <= WRITER_ONLINE_WINDOW_MS
            )
        return MirrorMeta(
            tenantId = vault.tenantId,
            vaultId = vault.vaultId,
            writerDeviceId = writer?.deviceId,
            writerDeviceName = writer?.deviceName,
            writerEpoch = vault.writerEpoch,
            syncSeq = vault.headSeq,
            sourceSeq = vault.sourceSeq,
            lastSyncedAt = lastSyncedAt,
            writerOnline = online,
        )
    }

    override fun mirrorDbFile(vaultId: String): File? {
        val vault = store.getVault(vaultId)
        val exact = epochDbFile(vaultId, vault.writerEpoch)
        if (exact.isFile) return exact
        val dir = vaultDir(vaultId)
        if (!dir.isDirectory) return null
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("epoch-") && it.name.endsWith(".sqlite") }
            .maxByOrNull { it.name.removePrefix("epoch-").removeSuffix(".sqlite").toLongOrNull() ?: -1L }
    }

    override fun createConsistentSnapshot(vaultId: String): MirrorSnapshot = synchronized(lockFor(vaultId)) {
        val file = mirrorDbFile(vaultId)
            ?: throw SyncException(404, "NOT_FOUND", "No baseline published yet")
        val vault = store.getVault(vaultId)
        val tmp = File.createTempFile("wb2-snap-", ".sqlite", config.dataDir)
        tmp.delete()
        try {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("PRAGMA busy_timeout=5000")
                    st.execute("VACUUM INTO '${tmp.absolutePath.replace("'", "''")}'")
                }
            }
            val bytes = tmp.readBytes()
            MirrorSnapshot(
                bytes = bytes,
                sha256 = CryptoUtil.sha256Hex(bytes),
                writerEpoch = vault.writerEpoch,
                syncSeq = vault.headSeq,
                sourceSeq = vault.sourceSeq,
            )
        } finally {
            tmp.delete()
        }
    }

    override fun openReadOnlyConnection(vaultId: String): Connection {
        val file = mirrorDbFile(vaultId)
            ?: throw SyncException(404, "NOT_FOUND", "No materialized mirror database for vault '$vaultId'")
        migrateOnce(vaultId, file)
        val conn = DriverManager.getConnection("jdbc:sqlite:file:${file.absolutePath}?mode=ro")
        conn.createStatement().use { st ->
            st.execute("PRAGMA query_only=ON")
            st.execute("PRAGMA busy_timeout=5000")
        }
        return conn
    }

    override fun resolveBlobFile(tenantId: String, sha256: String): File? =
        blobStore.resolve(tenantId, sha256)

    override fun putBlobBytes(
        tenantId: String,
        sha256: String,
        contentType: String,
        bytes: ByteArray,
    ): File {
        val file = blobStore.putBytes(tenantId, sha256, bytes)
        store.upsertBlobMeta(
            tenantId = tenantId,
            vaultId = "",
            sha256 = sha256,
            contentType = contentType,
            totalBytes = bytes.size.toLong(),
            chunkSize = bytes.size.coerceAtLeast(1),
            totalChunks = 1,
            status = "complete",
        )
        return file
    }

    override fun appendCreateNotebookSourceOp(
        vaultId: String,
        notebookId: String,
        name: String,
        colorHex: String,
        origin: String,
    ): SourceOpEnvelope {
        val opId = "src-${CryptoUtil.randomHex(16)}"
        val now = clock()
        val provisional = SourceOpEnvelope(
            sourceSeq = 0L,
            opId = opId,
            opType = SourceOpType.CREATE_NOTEBOOK,
            notebookId = notebookId,
            name = name.trim(),
            color = colorHex,
            origin = origin,
            createdAt = now,
        )
        val payloadJson = InternetSyncJson.encodeToString(SourceOpEnvelope.serializer(), provisional)
        val record = store.appendSourceOp(vaultId, opId, SourceOpType.CREATE_NOTEBOOK.name, payloadJson)
        val envelope = provisional.copy(sourceSeq = record.sourceSeq, createdAt = record.createdAt)
        applySourceOpToMirror(vaultId, envelope)
        eventBus.emit(SyncEvent.SourceHead(vaultId, record.sourceSeq))
        return envelope
    }

    override fun appendAttachSourceOp(
        vaultId: String,
        notebookId: String,
        sha256: String,
        filename: String,
        pageCount: Int,
        kind: String,
        origin: String,
        externalSourceId: String,
        externalUrl: String,
    ): SourceOpEnvelope {
        CryptoUtil.validateSha256Hex(sha256)
        val opId = "src-${CryptoUtil.randomHex(16)}"
        val now = clock()
        val provisional = SourceOpEnvelope(
            sourceSeq = 0L,
            opId = opId,
            opType = SourceOpType.ATTACH_SOURCE,
            notebookId = notebookId,
            sha256 = sha256,
            filename = filename,
            kind = kind,
            pageCount = pageCount,
            origin = origin,
            externalSourceId = externalSourceId,
            externalUrl = externalUrl,
            createdAt = now,
        )
        val payloadJson = InternetSyncJson.encodeToString(SourceOpEnvelope.serializer(), provisional)
        // One lock for both steps: a replacement must reach the mirror in the order other devices replay it.
        val envelope = synchronized(lockFor(vaultId)) {
            val record = store.appendSourceOp(vaultId, opId, SourceOpType.ATTACH_SOURCE.name, payloadJson)
            provisional.copy(sourceSeq = record.sourceSeq, createdAt = record.createdAt)
                .also { applySourceOpToMirror(vaultId, it) }
        }
        eventBus.emit(SyncEvent.SourceHead(vaultId, envelope.sourceSeq))
        return envelope
    }

    /**
     * Atomically installs a verified SQLite baseline snapshot for `(vaultId, writerEpoch)`,
     * ensures schema columns are up to date, and replays hub `source_ops`.
     */
    override fun publishBaseline(vaultId: String, writerEpoch: Long, sourceFile: File) {
        synchronized(lockFor(vaultId)) {
            verifySqliteMagic(sourceFile)
            val dir = vaultDir(vaultId).apply { mkdirs() }
            val tmp = File(dir, "epoch-$writerEpoch.sqlite.tmp")
            val dst = epochDbFile(vaultId, writerEpoch)
            Files.copy(sourceFile.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            withWritableConnection(tmp) { conn ->
                ensureSchema(conn)
                replayAllSourceOps(vaultId, conn)
                conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
            }
            File(tmp.parentFile, "${tmp.name}-wal").delete()
            File(tmp.parentFile, "${tmp.name}-shm").delete()
            Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            File(dst.parentFile, "${dst.name}-wal").delete()
            File(dst.parentFile, "${dst.name}-shm").delete()
        }
    }

    /**
     * Materializes incremental writer `vault_ops` into `epoch-<writerEpoch>.sqlite`.
     * Creates an initialized mirror DB if no baseline was published yet for this epoch.
     */
    override fun applyVaultOps(vaultId: String, writerEpoch: Long, ops: List<VaultOpRecord>) {
        if (ops.isEmpty()) return
        synchronized(lockFor(vaultId)) {
            val dbFile = ensureWritableMirrorFile(vaultId, writerEpoch)
            withWritableConnection(dbFile) { conn ->
                conn.autoCommit = false
                try {
                    for (op in ops) {
                        val payload = InternetSyncJson.decodeFromString(WbOpPayload.serializer(), op.payloadJson)
                        applyWbOp(conn, payload)
                    }
                    conn.commit()
                } catch (t: Throwable) {
                    conn.rollback()
                    throw t
                } finally {
                    conn.autoCommit = true
                }
            }
        }
    }

    /**
     * Copies the previous epoch's mirror DB forward when writer epoch bumps (handoff/promote)
     * so readers/MCP always have a seamless mirror while the new writer prepares its epoch.
     */
    override fun carryForwardMirrorOnEpochBump(vaultId: String, newEpoch: Long) {
        synchronized(lockFor(vaultId)) {
            val target = epochDbFile(vaultId, newEpoch)
            if (target.isFile) return
            val existing = mirrorDbFile(vaultId) ?: return
            if (existing.absolutePath == target.absolutePath) return
            target.parentFile.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            Files.copy(existing.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private fun applySourceOpToMirror(vaultId: String, envelope: SourceOpEnvelope) {
        synchronized(lockFor(vaultId)) {
            val vault = store.getVault(vaultId)
            val dbFile = ensureWritableMirrorFile(vaultId, vault.writerEpoch)
            withWritableConnection(dbFile) { conn ->
                conn.autoCommit = false
                try {
                    applySourceOp(conn, envelope)
                    conn.commit()
                } catch (t: Throwable) {
                    conn.rollback()
                    throw t
                } finally {
                    conn.autoCommit = true
                }
            }
        }
    }

    private fun ensureWritableMirrorFile(vaultId: String, writerEpoch: Long): File {
        val target = epochDbFile(vaultId, writerEpoch)
        if (!target.isFile) {
            target.parentFile.mkdirs()
            withWritableConnection(target) { conn ->
                ensureSchema(conn)
                replayAllSourceOps(vaultId, conn)
            }
        }
        migrateOnce(vaultId, target)
        return target
    }

    /** A mirror written by an older server lacks the newer columns. */
    private fun migrateOnce(vaultId: String, file: File) {
        if (file.absolutePath in migratedFiles) return
        synchronized(lockFor(vaultId)) {
            if (file.absolutePath in migratedFiles) return
            withWritableConnection(file) { conn -> ensureSchema(conn) }
            migratedFiles += file.absolutePath
        }
    }

    private fun replayAllSourceOps(vaultId: String, conn: Connection) {
        var cursor = 0L
        while (true) {
            val batch = store.pullSourceOps(vaultId, cursor, 500)
            for (rec in batch.ops) {
                val env = InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), rec.payloadJson)
                    .copy(sourceSeq = rec.sourceSeq, createdAt = rec.createdAt)
                applySourceOp(conn, env)
                cursor = rec.sourceSeq
            }
            if (!batch.hasMore || batch.ops.isEmpty()) break
        }
    }

    private fun verifySqliteMagic(file: File) {
        if (!file.isFile || file.length() < 16) {
            throw SyncException(400, "BAD_REQUEST", "Baseline snapshot is not a valid SQLite file")
        }
        val header = ByteArray(16)
        file.inputStream().use { it.read(header) }
        if (header.decodeToString() != SQLITE_MAGIC) {
            throw SyncException(400, "BAD_REQUEST", "Baseline snapshot failed SQLite magic header check")
        }
    }

    private fun <T> withWritableConnection(file: File, block: (Connection) -> T): T {
        val conn = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")
        return conn.use { c ->
            c.createStatement().use { st ->
                st.execute(WhiteboardSchema.PRAGMA_WAL)
                st.execute(WhiteboardSchema.PRAGMA_FOREIGN_KEYS)
                st.execute("PRAGMA busy_timeout=5000")
            }
            block(c)
        }
    }

    private fun ensureSchema(conn: Connection) {
        conn.createStatement().use { st ->
            WhiteboardSchema.ensureSchemaUpToDate(
                tableColumns = { table ->
                    st.executeQuery("PRAGMA table_info($table)").use { rs ->
                        buildSet { while (rs.next()) add(rs.getString("name")) }
                    }
                },
                execSql = { sql -> st.execute(sql) },
            )
        }
    }

    private fun exec(conn: Connection, sql: String, vararg args: Any?) {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { idx, arg -> ps.setObject(idx + 1, arg) }
            ps.executeUpdate()
        }
    }

    private fun exists(conn: Connection, sql: String, vararg args: Any?): Boolean =
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { idx, arg -> ps.setObject(idx + 1, arg) }
            ps.executeQuery().use { it.next() }
        }

    private fun applySourceOp(conn: Connection, op: SourceOpEnvelope) {
        when (op.opType) {
            SourceOpType.CREATE_NOTEBOOK -> {
                val exists = conn.prepareStatement("SELECT 1 FROM notebooks WHERE source = ? AND id = ?").use { ps ->
                    ps.setString(1, LOCAL)
                    ps.setString(2, op.notebookId)
                    ps.executeQuery().use { it.next() }
                }
                if (!exists) {
                    val sortOrder = conn.prepareStatement("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM notebooks WHERE source = ?").use { ps ->
                        ps.setString(1, LOCAL)
                        ps.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
                    }
                    exec(
                        conn,
                        """
                        INSERT INTO notebooks(
                            source, id, name, color, work_dir, active_source_sha256, sort_order, updated_at,
                            origin, external_notebook_id, external_synced_at, deleted_at
                        ) VALUES (?, ?, ?, ?, '', '', ?, ?, ?, '', 0, 0)
                        """.trimIndent(),
                        LOCAL,
                        op.notebookId,
                        op.name,
                        op.color,
                        sortOrder,
                        op.createdAt,
                        op.origin,
                    )
                    val secId = "sec-${op.notebookId}"
                    exec(
                        conn,
                        """
                        INSERT OR IGNORE INTO sections(
                            source, id, notebook_id, name, active_page, portrait_sheet_height, sort_order, updated_at, deleted_at
                        ) VALUES (?, ?, ?, ?, 0, ?, 0, ?, 0)
                        """.trimIndent(),
                        LOCAL,
                        secId,
                        op.notebookId,
                        DEFAULT_SECTION_NAME,
                        DEFAULT_PORTRAIT_SHEET_HEIGHT,
                        op.createdAt,
                    )
                    exec(
                        conn,
                        "INSERT OR IGNORE INTO pages(source, section_id, page_index, id, background, deleted_at) VALUES (?, ?, 0, 'page-1', 'dots', 0)",
                        LOCAL,
                        secId,
                    )
                }
            }

            SourceOpType.ATTACH_SOURCE -> {
                val sortOrder = conn.prepareStatement(
                    "SELECT COALESCE(MAX(sort_order), -1) + 1 FROM sources WHERE source = ? AND notebook_id = ?",
                ).use { ps ->
                    ps.setString(1, LOCAL)
                    ps.setString(2, op.notebookId)
                    ps.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
                }
                exec(
                    conn,
                    """
                    INSERT INTO sources(
                        source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                        origin, external_source_id, external_url, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT(source, notebook_id, sha256) DO UPDATE SET
                        name = excluded.name,
                        kind = excluded.kind,
                        page_count = excluded.page_count,
                        origin = excluded.origin,
                        external_source_id = excluded.external_source_id,
                        external_url = excluded.external_url,
                        deleted_at = 0
                    """.trimIndent(),
                    LOCAL,
                    op.notebookId,
                    op.sha256,
                    op.filename,
                    op.kind,
                    op.pageCount,
                    if (op.pageCount > 0) "0" else "",
                    sortOrder,
                    op.origin,
                    op.externalSourceId,
                    op.externalUrl,
                )
                val isCourse = isCourseKind(op.kind)
                if (isCourse) {
                    exec(
                        conn,
                        REPLACE_COURSE_SOURCE_SQL,
                        op.createdAt.coerceAtLeast(1L),
                        LOCAL,
                        op.notebookId,
                        op.externalSourceId,
                        op.sha256,
                    )
                }
                exec(
                    conn,
                    """
                    UPDATE notebooks
                    SET active_source_sha256 = CASE WHEN active_source_sha256 = '' THEN ? ELSE active_source_sha256 END,
                        updated_at = ?
                    WHERE source = ? AND id = ?
                    """.trimIndent(),
                    if (isCourse) "" else op.sha256,
                    op.createdAt,
                    LOCAL,
                    op.notebookId,
                )
            }
        }
    }

    private fun applyWbOp(conn: Connection, op: WbOpPayload) {
        when (op) {
            is WbOpPayload.UpsertNotebook -> {
                exec(
                    conn,
                    """
                    INSERT INTO notebooks(
                        source, id, name, color, work_dir, active_source_sha256, sort_order, updated_at,
                        origin, external_notebook_id, external_synced_at, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT(source, id) DO UPDATE SET
                        name = excluded.name,
                        color = excluded.color,
                        work_dir = excluded.work_dir,
                        active_source_sha256 = excluded.active_source_sha256,
                        sort_order = excluded.sort_order,
                        updated_at = excluded.updated_at,
                        origin = excluded.origin,
                        external_notebook_id = excluded.external_notebook_id,
                        external_synced_at = excluded.external_synced_at,
                        deleted_at = 0
                    """.trimIndent(),
                    LOCAL,
                    op.id,
                    op.name,
                    op.color,
                    op.workDir,
                    op.activeSourceSha256,
                    op.sortOrder,
                    op.updatedAt,
                    op.origin,
                    op.externalNotebookId,
                    op.externalSyncedAt,
                )
                exec(conn, CLEAR_COURSE_ACTIVE_SOURCE_SQL, LOCAL, op.id)
            }

            is WbOpPayload.DeleteNotebook -> {
                exec(conn, "UPDATE notebooks SET deleted_at = ? WHERE source = ? AND id = ?", op.deletedAt, LOCAL, op.id)
                exec(conn, "DELETE FROM notebooks WHERE source = ? AND id = ?", LOCAL, op.id)
            }

            is WbOpPayload.UpsertSection -> {
                exec(
                    conn,
                    """
                    INSERT INTO sections(
                        source, id, notebook_id, name, active_page, portrait_sheet_height, sort_order, updated_at,
                        tag, course_ref, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT(source, id) DO UPDATE SET
                        notebook_id = excluded.notebook_id,
                        name = excluded.name,
                        active_page = excluded.active_page,
                        portrait_sheet_height = excluded.portrait_sheet_height,
                        sort_order = excluded.sort_order,
                        updated_at = excluded.updated_at,
                        tag = excluded.tag,
                        course_ref = excluded.course_ref,
                        deleted_at = 0
                    """.trimIndent(),
                    LOCAL,
                    op.id,
                    op.notebookId,
                    op.name,
                    op.activePage,
                    op.portraitSheetHeight,
                    op.sortOrder,
                    op.updatedAt,
                    op.tag,
                    op.courseRef,
                )
            }

            is WbOpPayload.DeleteSection -> {
                exec(conn, "DELETE FROM strokes WHERE source = ? AND section_id = ?", LOCAL, op.id)
                exec(conn, "DELETE FROM page_images WHERE source = ? AND section_id = ?", LOCAL, op.id)
                exec(conn, "DELETE FROM sections WHERE source = ? AND id = ?", LOCAL, op.id)
            }

            is WbOpPayload.UpsertPage -> {
                exec(
                    conn,
                    """
                    INSERT INTO pages(source, section_id, page_index, id, background, problem_id, scratch, deleted_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 0)
                    ON CONFLICT(source, section_id, page_index) DO UPDATE SET
                        id = excluded.id,
                        background = excluded.background,
                        problem_id = excluded.problem_id,
                        scratch = excluded.scratch,
                        deleted_at = 0
                    """.trimIndent(),
                    LOCAL,
                    op.sectionId,
                    op.pageIndex,
                    op.pageId,
                    WhiteboardSchema.paperTemplateToDb(op.background),
                    op.problemId,
                    op.scratch,
                )
            }

            is WbOpPayload.DeletePage -> {
                val pageId = conn.prepareStatement(
                    "SELECT id FROM pages WHERE source = ? AND section_id = ? AND page_index = ?",
                ).use { ps ->
                    ps.setString(1, LOCAL)
                    ps.setString(2, op.sectionId)
                    ps.setInt(3, op.pageIndex)
                    ps.executeQuery().use { if (it.next()) it.getString(1) else null }
                }
                if (pageId != null) {
                    exec(conn, "DELETE FROM strokes WHERE source = ? AND section_id = ? AND page_id = ?", LOCAL, op.sectionId, pageId)
                    exec(conn, "DELETE FROM page_images WHERE source = ? AND section_id = ? AND page_id = ?", LOCAL, op.sectionId, pageId)
                }
                exec(conn, "DELETE FROM pages WHERE source = ? AND section_id = ? AND page_index = ?", LOCAL, op.sectionId, op.pageIndex)
                exec(
                    conn,
                    "UPDATE pages SET page_index = page_index - 1 WHERE source = ? AND section_id = ? AND page_index > ?",
                    LOCAL,
                    op.sectionId,
                    op.pageIndex,
                )
            }

            is WbOpPayload.ClearPage -> {
                exec(conn, "DELETE FROM strokes WHERE source = ? AND section_id = ? AND page_id = ?", LOCAL, op.sectionId, op.pageId)
                exec(conn, "DELETE FROM page_images WHERE source = ? AND section_id = ? AND page_id = ?", LOCAL, op.sectionId, op.pageId)
            }

            is WbOpPayload.AddStrokes -> {
                var z = if (op.startZOrder > 0) op.startZOrder else {
                    conn.prepareStatement(
                        "SELECT COALESCE(MAX(z_order), -1) + 1 FROM strokes WHERE source = ? AND section_id = ? AND page_id = ?",
                    ).use { ps ->
                        ps.setString(1, LOCAL)
                        ps.setString(2, op.sectionId)
                        ps.setString(3, op.pageId)
                        ps.executeQuery().use { if (it.next()) it.getInt(1) else 0 }
                    }
                }
                for (stroke in op.strokes) {
                    val payload = WhiteboardSchema.strokeToDbPayload(stroke)
                    exec(
                        conn,
                        """
                        INSERT OR REPLACE INTO strokes(
                            source, section_id, page_id, id, z_order, tool, color, size, inputs_blob, shape_points_json, deleted_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                        """.trimIndent(),
                        LOCAL,
                        op.sectionId,
                        op.pageId,
                        stroke.id,
                        z++,
                        WhiteboardSchema.wbToolToDb(stroke.tool),
                        stroke.color,
                        stroke.size,
                        payload.inputsBlob,
                        payload.shapePointsJson,
                    )
                }
            }

            is WbOpPayload.EraseStrokes -> {
                for (strokeId in op.strokeIds) {
                    exec(
                        conn,
                        "DELETE FROM strokes WHERE source = ? AND section_id = ? AND page_id = ? AND id = ?",
                        LOCAL,
                        op.sectionId,
                        op.pageId,
                        strokeId,
                    )
                }
            }

            is WbOpPayload.UpsertPageImage -> {
                val pngBytes = if (op.image.pngBase64.isNotEmpty()) Base64.decode(op.image.pngBase64) else ByteArray(0)
                exec(
                    conn,
                    """
                    INSERT OR REPLACE INTO page_images(
                        source, section_id, page_id, id, x, y, width, height, z_order, png_blob, image_sha256, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    """.trimIndent(),
                    LOCAL,
                    op.sectionId,
                    op.pageId,
                    op.image.id,
                    op.image.x,
                    op.image.y,
                    op.image.width,
                    op.image.height,
                    op.zOrder,
                    pngBytes,
                    op.image.imageSha256,
                )
            }

            is WbOpPayload.UpdatePageImage -> {
                exec(
                    conn,
                    """
                    UPDATE page_images
                    SET x = ?, y = ?, width = ?, height = ?
                    WHERE source = ? AND section_id = ? AND page_id = ? AND id = ?
                    """.trimIndent(),
                    op.x,
                    op.y,
                    op.width,
                    op.height,
                    LOCAL,
                    op.sectionId,
                    op.pageId,
                    op.imageId,
                )
            }

            is WbOpPayload.DeletePageImage -> {
                exec(
                    conn,
                    "DELETE FROM page_images WHERE source = ? AND section_id = ? AND page_id = ? AND id = ?",
                    LOCAL,
                    op.sectionId,
                    op.pageId,
                    op.imageId,
                )
            }

            is WbOpPayload.UpsertSource -> {
                val src = op.source
                // The hub owns course sources, so a different live blob here is newer than the writer's.
                if (isCourseKind(src.kind) && exists(
                        conn, OTHER_COURSE_SOURCE_SQL, LOCAL, op.notebookId, src.externalSourceId, src.sha256,
                    )
                ) {
                    return
                }
                exec(
                    conn,
                    """
                    INSERT OR REPLACE INTO sources(
                        source, notebook_id, sha256, name, kind, page_count, last_page, recent_pages, sort_order,
                        origin, external_source_id, external_url, deleted_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
                    """.trimIndent(),
                    LOCAL,
                    op.notebookId,
                    src.sha256,
                    src.name,
                    src.kind,
                    src.pageCount,
                    src.lastPage,
                    WhiteboardSchema.encodeRecentPages(src.recentPages),
                    src.sortOrder,
                    src.origin,
                    src.externalSourceId,
                    src.externalUrl,
                )
            }

            is WbOpPayload.DeleteSource -> {
                exec(
                    conn,
                    "DELETE FROM sources WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                    LOCAL,
                    op.notebookId,
                    op.sha256,
                )
            }

            is WbOpPayload.SetActiveSource -> {
                exec(
                    conn,
                    "UPDATE notebooks SET active_source_sha256 = ?, updated_at = ? WHERE source = ? AND id = ?",
                    op.sha256,
                    op.updatedAt,
                    LOCAL,
                    op.notebookId,
                )
                exec(conn, CLEAR_COURSE_ACTIVE_SOURCE_SQL, LOCAL, op.notebookId)
            }

            is WbOpPayload.UpdateSourceProgress -> {
                exec(
                    conn,
                    "UPDATE sources SET last_page = ?, recent_pages = ? WHERE source = ? AND notebook_id = ? AND sha256 = ?",
                    op.lastPage,
                    WhiteboardSchema.encodeRecentPages(op.recentPages),
                    LOCAL,
                    op.notebookId,
                    op.sha256,
                )
            }

            is WbOpPayload.SetActiveState -> {
                op.activeNotebookId?.let {
                    exec(conn, "INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)", WhiteboardSchema.META_ACTIVE_NOTEBOOK_ID, it)
                }
                op.activeSectionId?.let {
                    exec(conn, "INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)", WhiteboardSchema.META_ACTIVE_SECTION_ID, it)
                }
                op.theme?.let {
                    exec(conn, "INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)", WhiteboardSchema.META_THEME, it)
                }
                if (op.sectionId != null && op.activePage != null) {
                    exec(conn, "UPDATE sections SET active_page = ? WHERE source = ? AND id = ?", op.activePage, LOCAL, op.sectionId)
                }
            }
        }
    }
}
