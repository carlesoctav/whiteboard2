package com.whiteboard2.server.sync

import com.whiteboard2.db.JdbcSqlDb
import com.whiteboard2.db.RecentPage
import com.whiteboard2.db.SqlDb
import com.whiteboard2.db.WbOpApplier
import com.whiteboard2.db.WbReader
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.Item
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.WbDocument
import com.whiteboard2.server.render.JdbcWhiteboardReadStore
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.sync.wire.decodeWbOp
import com.whiteboard2.synccore.BlobStore
import com.whiteboard2.synccore.CryptoUtil
import com.whiteboard2.synccore.SyncEvent
import com.whiteboard2.synccore.SyncEventBus
import com.whiteboard2.synccore.SyncException
import com.whiteboard2.synccore.SyncStore
import com.whiteboard2.synccore.VaultOpRecord
import org.slf4j.LoggerFactory
import org.sqlite.SQLiteErrorCode
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap

private const val SQLITE_MAGIC = "SQLite format 3\u0000"
private const val LOCAL = WhiteboardSchema.SOURCE_LOCAL
private const val WRITER_ONLINE_WINDOW_MS = 90_000L

/** The last op of the writer's log that is in the mirror. In `app_meta`, so it changes together with the notes. */
private const val META_MIRROR_SEQ = "mirror_seq"

private val DELETE_OPS = setOf("delete_notebook", "delete_note", "delete_section", "delete_source")

class Whiteboard2Projector(
    private val config: ServerConfig,
    private val store: SyncStore,
    private val blobStore: BlobStore,
    private val eventBus: SyncEventBus,
    private val isDeviceOnline: (vaultId: String, deviceId: String) -> Boolean = { _, _ -> false },
    private val clock: () -> Long = System::currentTimeMillis,
) : VaultMirrorProjector {

    private val log = LoggerFactory.getLogger(Whiteboard2Projector::class.java)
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

    override fun readRecentPages(vaultId: String, limit: Int): List<RecentPage> =
        readStore.readRecentPages(vaultId, limit)

    override fun readDocument(vaultId: String, docId: String): WbDocument = readStore.readDocument(vaultId, docId)

    override fun readItems(vaultId: String, noteId: String): List<Item> = readStore.readItems(vaultId, noteId)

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
        migrateOnce(vaultId, file)
        // The reader pulls the log from `syncSeq` on, so everything before it must be in the copy.
        val vault = store.getVault(vaultId)
        openWritable(file) { conn -> JdbcSqlDb(conn).transaction { catchUp(vaultId, it) } }
        val tmp = File.createTempFile("wb2-snap-", ".sqlite", config.dataDir)
        tmp.delete()
        try {
            copyDatabase(file, tmp)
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
    ): SourceOpEnvelope = sendFromHub(vaultId) {
        listOf(
            hubOp(SourceOpType.CREATE_NOTEBOOK, notebookId).copy(name = name.trim(), color = colorHex, origin = origin),
        )
    }.single()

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
        return sendFromHub(vaultId) {
            listOf(
                hubOp(SourceOpType.ATTACH_SOURCE, notebookId).copy(
                    sha256 = sha256,
                    filename = filename,
                    kind = kind,
                    pageCount = pageCount,
                    origin = origin,
                    externalSourceId = externalSourceId,
                    externalUrl = externalUrl,
                ),
            )
        }.single()
    }

    override fun change(
        vaultId: String,
        notebookId: String,
        make: (WbReader) -> List<WbOpPayload>,
    ): List<SourceOpEnvelope> = sendFromHub(vaultId) { db ->
        make(WbReader(db)).map { hubOp(SourceOpType.CHANGE, notebookId).copy(change = it) }
    }

    private fun hubOp(type: SourceOpType, notebookId: String) = SourceOpEnvelope(
        sourceSeq = 0L, opId = "src-${CryptoUtil.randomHex(16)}", opType = type, notebookId = notebookId, createdAt = clock(),
    )

    /**
     * Applies ops of the hub to the mirror and puts them in the log for the writer. An op that the mirror
     * refuses never reaches the log, because the writer would refuse it too.
     */
    private fun sendFromHub(vaultId: String, make: (SqlDb) -> List<SourceOpEnvelope>): List<SourceOpEnvelope> {
        val sent = try {
            write(vaultId) { db ->
                val ops = make(db)
                val applier = WbOpApplier(db)
                ops.forEach(applier::applyHub)
                ops.map { op ->
                    val json = InternetSyncJson.encodeToString(SourceOpEnvelope.serializer(), op)
                    val record = store.appendSourceOp(vaultId, op.opId, op.opType.name, json)
                    op.copy(sourceSeq = record.sourceSeq, createdAt = record.createdAt)
                }
            }
        } catch (e: SQLException) {
            if (!e.isConstraint()) throw e
            throw SyncException(404, "NOT_FOUND", "The notebook, note or problem this belongs to doesn't exist any more")
        }
        sent.lastOrNull()?.let { eventBus.emit(SyncEvent.SourceHead(vaultId, it.sourceSeq)) }
        return sent
    }

    /**
     * Replaces the mirror by the writer's own database, which may be of an older version. [baseSeq] is the
     * last op of the log that the writer had sent when it made the copy.
     */
    override fun publishBaseline(vaultId: String, writerEpoch: Long, sourceFile: File, baseSeq: Long) {
        synchronized(lockFor(vaultId)) {
            verifySqliteMagic(sourceFile)
            install(vaultId, writerEpoch) { tmp ->
                Files.copy(sourceFile.toPath(), tmp.toPath())
                openWritable(tmp) { conn -> JdbcSqlDb(conn).transaction { fill(vaultId, it, baseSeq) } }
            }
        }
    }

    /** Brings the mirror up to the end of the log, which already has [ops]. */
    override fun applyVaultOps(vaultId: String, writerEpoch: Long, ops: List<VaultOpRecord>) {
        if (ops.isEmpty()) return
        write(vaultId, writerEpoch) { db ->
            if (WbReader(db).meta(META_MIRROR_SEQ) == null) setMirrorSeq(db, ops.first().seq - 1)
            catchUp(vaultId, db)
        }
    }

    /**
     * Copies the previous epoch's mirror DB forward when writer epoch bumps (handoff/promote)
     * so readers/MCP always have a seamless mirror while the new writer prepares its epoch.
     */
    override fun carryForwardMirrorOnEpochBump(vaultId: String, newEpoch: Long) {
        synchronized(lockFor(vaultId)) {
            if (mirrorDbFile(vaultId) != null) mirrorForEpoch(vaultId, newEpoch)
        }
    }

    /** All of [block] happens or nothing. */
    private fun <T> write(
        vaultId: String,
        writerEpoch: Long = store.getVault(vaultId).writerEpoch,
        block: (SqlDb) -> T,
    ): T = synchronized(lockFor(vaultId)) {
        openWritable(mirrorForEpoch(vaultId, writerEpoch)) { conn -> JdbcSqlDb(conn).transaction(block) }
    }

    /** The mirror of [writerEpoch]. A new one starts as a copy of the last one, or from the logs. */
    private fun mirrorForEpoch(vaultId: String, writerEpoch: Long): File {
        val target = epochDbFile(vaultId, writerEpoch)
        if (!target.isFile) {
            val last = mirrorDbFile(vaultId)
            install(vaultId, writerEpoch) { tmp ->
                if (last != null) copyDatabase(last, tmp)
                else openWritable(tmp) { conn -> JdbcSqlDb(conn).transaction { fill(vaultId, it, baseSeq = 0L) } }
            }
        }
        migrateOnce(vaultId, target)
        return target
    }

    /** [make] builds the mirror in a file beside its place, so a mirror that is half written is never read. */
    private fun install(vaultId: String, writerEpoch: Long, make: (File) -> Unit) {
        val dir = vaultDir(vaultId).apply { mkdirs() }
        val target = epochDbFile(vaultId, writerEpoch)
        val tmp = File(dir, "${target.name}.tmp")
        deleteDatabase(tmp)
        try {
            make(tmp)
            // Nothing may stay in the old file's WAL: SQLite would read it as part of the new file.
            if (target.isFile) openWritable(target) { it.truncateWal() }
            openWritable(tmp) { it.truncateWal() }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            sideFiles(target).forEach(File::delete)
            migratedFiles -= target.absolutePath
        } finally {
            deleteDatabase(tmp)
        }
    }

    private fun Connection.truncateWal() = createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") }

    private fun sideFiles(file: File) = listOf("-wal", "-shm", "-journal").map { File(file.path + it) }

    private fun deleteDatabase(file: File) = (sideFiles(file) + file).forEach(File::delete)

    /** Unlike a copy of the file, this has what is still in the WAL. [target] must not exist. */
    private fun copyDatabase(from: File, target: File) = openWritable(from) { conn ->
        conn.createStatement().use { it.execute("VACUUM INTO '${target.absolutePath.replace("'", "''")}'") }
    }

    /** Brings a mirror that an older server wrote up to date. */
    private fun migrateOnce(vaultId: String, file: File) {
        if (file.absolutePath in migratedFiles) return
        synchronized(lockFor(vaultId)) {
            if (file.absolutePath in migratedFiles) return
            val report = openWritable(file) { conn -> JdbcSqlDb(conn).transaction(WhiteboardSchema::ensureUpToDate) }
            if (report != null) log.info("Moved the mirror {} to the new tables: {}", file.name, report)
            migratedFiles += file.absolutePath
        }
    }

    /** Turns the writer's database, or an empty one, into a mirror. */
    private fun fill(vaultId: String, db: SqlDb, baseSeq: Long) {
        WhiteboardSchema.ensureUpToDate(db)
        setMirrorSeq(db, baseSeq)
        replayHubOps(vaultId, db)
        catchUp(vaultId, db)
        replayHubOps(vaultId, db) // Again, for what belongs to a notebook that only the writer's log had.
    }

    private fun setMirrorSeq(db: SqlDb, seq: Long) {
        db.exec("INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)", META_MIRROR_SEQ, seq.toString())
    }

    /** Applies the ops of the writer's log that aren't in the mirror yet. */
    private fun catchUp(vaultId: String, db: SqlDb) {
        var seq = WbReader(db).meta(META_MIRROR_SEQ)?.toLongOrNull() ?: return
        val applier = WbOpApplier(db)
        while (true) {
            val batch = store.pullTailOps(vaultId, seq, 500)
            for (record in batch.ops) {
                applyOrSkip(db, "op ${record.seq} (${record.opType})") {
                    val op = decodeWbOp(record.payloadJson)
                    // The writer sends back what the hub added. By then the AI may have changed or deleted it.
                    val isOld = op is WbOpPayload.UpsertItem && itemState(db, op.item.id)?.let {
                        it.updatedAt > op.item.updatedAt || (it.deletedAt > 0L && it.deletedAt >= op.item.updatedAt)
                    } == true
                    if (!isOld) applier.apply(op)
                }
                seq = record.seq
            }
            if (!batch.hasMore) break
        }
        setMirrorSeq(db, seq)
    }

    /**
     * Adds what the hub made and the writer's database doesn't have yet. What is there stays as the writer
     * has it, and what the writer deleted stays away.
     */
    private fun replayHubOps(vaultId: String, db: SqlDb) {
        val notes = db.query("SELECT id FROM notes WHERE source = ?", LOCAL) { it.string(0) }.toSet()
        val sources = db.query("SELECT notebook_id, sha256 FROM sources WHERE source = ?", LOCAL) { it.string(0) to it.string(1) }.toSet()
        val deletedAt = HashMap<Any, Long>()
        for (record in store.tailOpsOfTypes(vaultId, DELETE_OPS)) {
            when (val op = runCatching { decodeWbOp(record.payloadJson) }.getOrNull()) {
                is WbOpPayload.DeleteNotebook -> deletedAt[op.id] = record.createdAt
                is WbOpPayload.DeleteNote -> deletedAt[op.id] = record.createdAt
                is WbOpPayload.DeleteSource -> deletedAt[op.notebookId to op.sha256] = record.createdAt
                else -> Unit
            }
        }

        fun isWanted(op: SourceOpEnvelope): Boolean {
            val change = op.change
            val key: Any = when {
                op.opType == SourceOpType.CREATE_NOTEBOOK -> op.notebookId
                op.opType == SourceOpType.ATTACH_SOURCE -> (op.notebookId to op.sha256).also { if (it in sources) return false }
                change is WbOpPayload.UpsertNote -> change.id.also { if (it in notes) return false }
                change is WbOpPayload.UpsertItem -> return itemState(db, change.item.id).let {
                    it == null || (it.updatedAt < change.item.updatedAt && (it.deletedAt == 0L || it.deletedAt < change.item.updatedAt))
                }
                else -> return true
            }
            return (deletedAt[key] ?: -1L) < op.createdAt
        }

        val applier = WbOpApplier(db)
        var cursor = 0L
        while (true) {
            val batch = store.pullSourceOps(vaultId, cursor, 500)
            for (record in batch.ops) {
                applyOrSkip(db, "hub op ${record.sourceSeq} (${record.opType})") {
                    val op = InternetSyncJson.decodeFromString(SourceOpEnvelope.serializer(), record.payloadJson)
                        .copy(sourceSeq = record.sourceSeq, createdAt = record.createdAt)
                    if (isWanted(op)) applier.applyHub(op)
                }
                cursor = record.sourceSeq
            }
            if (!batch.hasMore) break
        }
    }

    private class ItemState(val updatedAt: Long, val deletedAt: Long)

    private fun itemState(db: SqlDb, itemId: String): ItemState? =
        db.query("SELECT updated_at, deleted_at FROM items WHERE source = ? AND id = ?", LOCAL, itemId) {
            ItemState(it.long(0), it.long(1))
        }.firstOrNull()

    /**
     * One op that can never be applied, such as a note for a notebook that was deleted, must not hold up
     * the ones after it. Other errors, such as a full disk, undo everything and are tried again.
     */
    private fun applyOrSkip(db: SqlDb, name: String, apply: () -> Unit) {
        db.exec("SAVEPOINT one_op")
        try {
            apply()
        } catch (e: Exception) {
            if (e is SQLException && !e.isConstraint()) throw e
            db.exec("ROLLBACK TO one_op")
            log.warn("The mirror skips {}: {}", name, e.message)
        }
        db.exec("RELEASE one_op")
    }

    private fun SQLException.isConstraint(): Boolean = errorCode and 0xFF == SQLiteErrorCode.SQLITE_CONSTRAINT.code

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

    private fun <T> openWritable(file: File, block: (Connection) -> T): T =
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(WhiteboardSchema.PRAGMA_WAL)
                st.execute(WhiteboardSchema.PRAGMA_FOREIGN_KEYS)
                st.execute("PRAGMA busy_timeout=5000")
            }
            block(conn)
        }
}
