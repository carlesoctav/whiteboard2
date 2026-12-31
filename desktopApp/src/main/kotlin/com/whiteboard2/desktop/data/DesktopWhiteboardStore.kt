package com.whiteboard2.desktop.data

import com.whiteboard2.db.DeletedPage
import com.whiteboard2.db.JdbcSqlDb
import com.whiteboard2.db.RecentPage
import com.whiteboard2.db.WbOpApplier
import com.whiteboard2.db.WbReader
import com.whiteboard2.db.WhiteboardSchema
import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.DEFAULT_NOTEBOOK_ID
import com.whiteboard2.model.DEFAULT_NOTEBOOK_NAME
import com.whiteboard2.model.DEFAULT_NOTE_ID
import com.whiteboard2.model.DEFAULT_NOTE_NAME
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Item
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbDocument
import com.whiteboard2.model.WbPage
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.VaultOpEnvelope
import com.whiteboard2.sync.wire.WbOpPayload
import com.whiteboard2.sync.wire.decodeWbOp
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteOpenMode
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import kotlin.io.encoding.Base64

/** The database can't be used here. The message is for the user. */
class UnsupportedDatabaseException(message: String) : RuntimeException(message)

/** One SQLite workspace file (`local.db` or a mirrored `devices/<id>.db`). */
class WorkspaceDb(
    val file: Path,
    val readOnly: Boolean = false,
) : AutoCloseable {
    private val conn: Connection = if (readOnly) openForReading(file) else openAndConvert(file)
    private val db = JdbcSqlDb(conn)
    private val read = WbReader(db)
    private val applier = WbOpApplier(db)

    private fun <T> write(block: () -> T): T {
        check(!readOnly) { "Cannot write to read-only SQLite database: $file" }
        return db.transaction { block() }
    }

    @Synchronized
    fun meta(key: String): String? = read.meta(key)

    @Synchronized
    fun setMeta(key: String, value: String) {
        write { db.exec("INSERT OR REPLACE INTO app_meta(key, value) VALUES (?, ?)", key, value) }
    }

    @Synchronized
    fun manifest(): NotebookManifest = read.manifest()

    /** The pages of a note or a problem, at least one. Null when there is no such note or problem. */
    @Synchronized
    fun document(docId: String): WbDocument? =
        read.document(docId)?.let { if (it.pages.isEmpty()) it.copy(pages = listOf(WbPage())) else it }

    /** What belongs to the open pages: only the problem when they are a problem's, or else the items of the note. */
    @Synchronized
    fun items(noteId: String, problemId: String? = null): List<Item> =
        if (problemId == null) read.itemsOf(noteId) else listOfNotNull(read.item(problemId))

    @Synchronized
    fun recentPages(limit: Int): List<RecentPage> = read.recentPages(limit)

    @Synchronized
    fun deletedPages(docId: String): List<DeletedPage> = read.deletedPages(docId)

    @Synchronized
    fun pageId(docId: String, pageIndex: Int): String? = read.pageId(docId, pageIndex)

    @Synchronized
    fun isProblem(docId: String): Boolean = read.item(docId) != null

    /** Applies all of [ops] or, when it throws, none. */
    @Synchronized
    fun apply(vararg ops: WbOpPayload) = write { ops.forEach(applier::apply) }

    @Synchronized
    fun seedIfEmpty() {
        if (manifest().notebooks.isNotEmpty()) return
        createNotebook(DEFAULT_NOTEBOOK_ID, DEFAULT_NOTEBOOK_NAME, DEFAULT_NOTEBOOK_COLOR)
        createNote(DEFAULT_NOTE_ID, DEFAULT_NOTEBOOK_ID, DEFAULT_NOTE_NAME)
        apply(WbOpPayload.SetActiveState(activeNotebookId = DEFAULT_NOTEBOOK_ID, activeNoteId = DEFAULT_NOTE_ID))
    }

    @Synchronized
    fun createNotebook(id: String, name: String, color: String, workDir: String = "") = apply(
        WbOpPayload.UpsertNotebook(
            id = id, name = name, color = color, workDir = workDir, sortOrder = read.nextNotebookOrder(), updatedAt = now(),
        ),
    )

    @Synchronized
    fun createNote(id: String, notebookId: String, name: String, type: NoteType = NoteType.NOTE) = apply(
        WbOpPayload.UpsertNote(
            id = id, notebookId = notebookId, name = name, type = type,
            sortOrder = read.nextNoteOrder(notebookId), updatedAt = now(),
        ),
    )

    @Synchronized
    fun setNotebookPath(notebookId: String, workDir: String) {
        write { db.exec("UPDATE notebooks SET work_dir = ?, updated_at = ? WHERE id = ?", workDir, now(), notebookId) }
    }

    @Synchronized
    fun setNotebookSources(notebookId: String, sources: List<Source>, activeSourceSha256: String) {
        val notebook = manifest().notebooks.firstOrNull { it.id == notebookId } ?: return
        val gone = notebook.sources.map { it.sha256 } - sources.map { it.sha256 }.toSet()
        apply(
            *gone.map { WbOpPayload.DeleteSource(notebookId, it, now()) }.toTypedArray(),
            *sources.map { WbOpPayload.UpsertSource(notebookId, it) }.toTypedArray(),
            WbOpPayload.SetActiveSource(notebookId, activeSourceSha256, now()),
        )
    }

    /** Applies the writer's ops from the hub's log. */
    @Synchronized
    fun applyVaultOps(ops: List<VaultOpEnvelope>, resolveImageBytes: (sha256: String) -> ByteArray?) = write {
        for (envelope in ops) {
            val op = decodeWbOp(envelope.payloadJson)
            applier.apply(if (op is WbOpPayload.UpsertPageImage) op.withPicture(resolveImageBytes) else op)
        }
    }

    private fun WbOpPayload.UpsertPageImage.withPicture(resolveImageBytes: (sha256: String) -> ByteArray?): WbOpPayload {
        if (image.pngBase64.isNotEmpty() || image.imageSha256.isEmpty()) return this
        val bytes = resolveImageBytes(image.imageSha256) ?: return this
        return copy(image = image.copy(pngBase64 = Base64.encode(bytes)))
    }

    /**
     * Applies what the hub added for the AI. Stops at a change of something that isn't here, such as a new
     * problem in an unknown note, and returns that change and the ones after it.
     */
    @Synchronized
    fun applySourceOps(ops: List<SourceOpEnvelope>): List<SourceOpEnvelope> = write {
        ops.dropWhile { op -> hasTarget(op).also { if (it) applier.applyHub(op) } }
    }

    private fun hasTarget(op: SourceOpEnvelope): Boolean {
        fun exists(table: String, column: String, id: String) =
            db.query("SELECT 1 FROM $table WHERE $column = ?", id) { true }.isNotEmpty()
        return when (op.opType) {
            SourceOpType.CREATE_NOTEBOOK -> true
            SourceOpType.ATTACH_SOURCE -> exists("notebooks", "id", op.notebookId)
            SourceOpType.CHANGE -> when (val change = op.change) {
                is WbOpPayload.UpsertNote -> exists("notebooks", "id", change.notebookId)
                is WbOpPayload.PutItem -> exists("notebooks", "id", change.item.notebookId.ifEmpty { op.notebookId }) || exists("items", "id", change.item.id)
                is WbOpPayload.PutNoteItem -> exists("notes", "id", change.noteId) && exists("items", "id", change.itemId)
                is WbOpPayload.UpsertItemV2 -> exists("notes", "id", change.item.noteId)
                is WbOpPayload.DeleteItem -> exists("items", "id", change.id)
                is WbOpPayload.AddMark -> exists("problems", "item_id", change.mark.problemId)
                is WbOpPayload.UnlockSolution -> exists("problems", "item_id", change.problemId)
                else -> true
            }
        }
    }

    private fun now() = System.currentTimeMillis()

    @Synchronized
    override fun close() = conn.close()

    companion object {
        fun newId(prefix: String) = "$prefix-${UUID.randomUUID()}"

        private fun openAndConvert(file: Path): Connection {
            val config = SQLiteConfig().apply {
                setJournalMode(SQLiteConfig.JournalMode.WAL)
                enforceForeignKeys(true)
                // The app and the CLI can open the same file at once, and both may want to convert it.
                setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
                busyTimeout = 5_000
            }
            val conn = DriverManager.getConnection("jdbc:sqlite:$file", config.toProperties())
            return conn.closeOnError {
                checkNotNewer(JdbcSqlDb(conn))
                JdbcSqlDb(conn).transaction { db ->
                    WhiteboardSchema.ensureUpToDate(db)
                    db.exec("PRAGMA user_version = ${WhiteboardSchema.DB_VERSION}")
                }
            }
        }

        /**
         * Opens [file] without ever changing it. The CLI may run while an older app still uses the file,
         * so a database of an older version is converted in memory.
         */
        fun openForReading(file: Path): Connection {
            val config = SQLiteConfig().apply {
                setReadOnly(true)
                setOpenMode(SQLiteOpenMode.OPEN_URI)
            }
            val uri = "jdbc:sqlite:file:${file.toAbsolutePath().toUri().rawPath}?mode=ro"
            val conn = DriverManager.getConnection(uri, config.toProperties())
            conn.closeOnError {
                conn.createStatement().use { it.execute("PRAGMA query_only=ON") }
                checkNotNewer(JdbcSqlDb(conn))
            }
            if (WhiteboardSchema.olderVersion(JdbcSqlDb(conn)) == null) return conn
            conn.close()
            val copy = DriverManager.getConnection("jdbc:sqlite::memory:")
            return copy.closeOnError {
                copy.createStatement().use { it.executeUpdate("restore from '${file.toAbsolutePath().toString().replace("'", "''")}'") }
                copy.createStatement().use { it.execute(WhiteboardSchema.PRAGMA_FOREIGN_KEYS) }
                JdbcSqlDb(copy).transaction { WhiteboardSchema.ensureUpToDate(it) }
            }
        }

        /** Keeps a copy of a database as it was before the app converts it. */
        internal fun backUpOlder(file: Path) {
            if (!Files.exists(file)) return
            DriverManager.getConnection("jdbc:sqlite:$file").use { conn ->
                val copy = Path.of("$file.v${WhiteboardSchema.olderVersion(JdbcSqlDb(conn)) ?: return}")
                if (!Files.exists(copy)) JdbcSqlDb(conn).exec("VACUUM INTO ?", copy.toString())
            }
        }

        private fun checkNotNewer(db: JdbcSqlDb) {
            if (db.query("PRAGMA user_version") { it.int(0) }.single() > WhiteboardSchema.DB_VERSION) {
                throw UnsupportedDatabaseException("These notes were saved by a newer version of 2Sigma. Update 2Sigma on this computer.")
            }
        }

        private inline fun Connection.closeOnError(block: () -> Unit): Connection = try {
            block()
            this
        } catch (e: Throwable) {
            close()
            throw e
        }
    }
}

/**
 * Strictly read-only handle used by `wb ls`, `wb context`, and `wb render`.
 * Never creates directories, changes the files, or seeds empty databases.
 */
class ReadOnlyWhiteboardStore(
    val local: WorkspaceDb?,
    val device: WorkspaceDb?,
    val deviceLabel: String,
    val deviceId: String?,
) : AutoCloseable {
    override fun close() {
        device?.close()
        local?.close()
    }
}

/**
 * `local.db` = Desktop's own notebooks. `devices/<device_id>.db` = mirror of a tablet's
 * `whiteboard.db` (LAN presync) or internet-synced vault mirror (`devices/<vault_id>.db`).
 */
class DesktopWhiteboardStore(
    val root: Path = DEFAULT_ROOT,
) {
    private val devicesDir: Path = root.resolve("devices")

    val local: WorkspaceDb

    /** The notes from the server. */
    var device: WorkspaceDb? = null
        private set
    var deviceLabel: String = ""
        private set

    /**
     * The notes of the tablet that is mirrored, which only that tablet changes. There is one: another tablet
     * takes its place. It is apart from [device], or the server would put back what the tablet has just changed.
     */
    var mirror: WorkspaceDb? = null
        private set
    var activeSource: NotebookSource = NotebookSource.LOCAL

    init {
        Files.createDirectories(devicesDir)
        val localFile = root.resolve("local.db")
        WorkspaceDb.backUpOlder(localFile)
        local = WorkspaceDb(localFile).also { it.seedIfEmpty() }
    }

    val active: WorkspaceDb
        get() = when (activeSource) {
            NotebookSource.LOCAL -> local
            NotebookSource.MIRROR -> mirror!!
            NotebookSource.INTERNET -> device!!
        }

    /** Makes [dbBytes] the notes from the server, see [install]. */
    @Synchronized
    fun replaceDeviceDatabase(deviceId: String, deviceName: String, dbBytes: ByteArray) {
        val target = deviceFile(root, deviceId)
        install(dbBytes, target, device) { device = it }
        openDevice(target, deviceId, deviceName)
    }

    /** Makes [dbBytes] the notes of the mirrored tablet, see [install]. */
    @Synchronized
    fun replaceMirror(deviceName: String, dbBytes: ByteArray) {
        val target = deviceFile(root, MIRROR_ID)
        install(dbBytes, target, mirror) { mirror = it }
        mirror = WorkspaceDb(target)
        rememberDevice(MIRROR_ID, deviceName)
    }

    /** What the tablet had when it was last mirrored. */
    @Synchronized
    fun openMirror(): WorkspaceDb? {
        val file = deviceFile(root, MIRROR_ID)
        if (mirror == null && Files.exists(file)) mirror = WorkspaceDb(file)
        return mirror
    }

    /** What came from the server so far. */
    @Synchronized
    fun openDevice(vaultId: String, label: String): WorkspaceDb? =
        if (Files.exists(deviceFile(root, vaultId))) ensureMirrorDatabase(vaultId, label) else null

    /**
     * Puts [dbBytes] at [target]. They are converted and read before they take the place of [current], which stays
     * when this throws.
     */
    private fun install(dbBytes: ByteArray, target: Path, current: WorkspaceDb?, onCurrent: (WorkspaceDb?) -> Unit) {
        Files.createDirectories(target.parent)
        val incoming = Path.of("$target.tmp")
        try {
            deleteDatabase(incoming)
            Files.write(incoming, dbBytes, StandardOpenOption.CREATE_NEW)
            WorkspaceDb(incoming).use { it.manifest() }
            current?.close()
            onCurrent(null)
            try {
                deleteLogs(target)
                Files.move(incoming, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                onCurrent(current?.let { WorkspaceDb(it.file) })
                throw e
            }
        } finally {
            deleteDatabase(incoming)
        }
    }

    private fun openDevice(file: Path, deviceId: String, label: String): WorkspaceDb {
        val opened = device?.takeIf { it.file == file } ?: WorkspaceDb(file).also {
            device?.close()
            device = it
        }
        deviceLabel = label
        rememberDevice(deviceId, label)
        return opened
    }

    /** For the command line, which reads the notes that came last. */
    private fun rememberDevice(deviceId: String, label: String) {
        local.setMeta(META_LAST_DEVICE_ID, deviceId)
        local.setMeta(META_LAST_DEVICE_NAME, label)
    }

    /** Opens or creates an empty mirror database for [vaultId] if no baseline snapshot has been published yet. */
    @Synchronized
    fun ensureMirrorDatabase(vaultId: String, label: String): WorkspaceDb {
        val target = deviceFile(root, vaultId)
        device?.takeIf { it.file == target }?.let {
            deviceLabel = label
            return it
        }
        Files.createDirectories(target.parent)
        return openDevice(target, vaultId, label)
    }

    private fun deleteLogs(database: Path) {
        Files.deleteIfExists(Path.of("$database-wal"))
        Files.deleteIfExists(Path.of("$database-shm"))
    }

    private fun deleteDatabase(database: Path) {
        Files.deleteIfExists(database)
        deleteLogs(database)
    }

    companion object {
        val DEFAULT_ROOT: Path = Path.of(System.getProperty("user.home"), ".local", "share", "whiteboard2")
        private const val MIRROR_ID = "mirror"
        private const val META_LAST_DEVICE_ID = "last_device_id"
        private const val META_LAST_DEVICE_NAME = "last_device_name"

        fun deviceFile(root: Path, deviceId: String): Path =
            root.resolve("devices").resolve(deviceId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".db")

        /** Opens `local.db` and the active remote mirror for reading only. */
        fun openReadOnly(
            root: Path = DEFAULT_ROOT,
            preferredMirrorId: String? = null,
            preferredMirrorLabel: String? = null,
        ): ReadOnlyWhiteboardStore {
            val localFile = root.resolve("local.db")
            val localDb = if (Files.exists(localFile)) WorkspaceDb(localFile, readOnly = true) else null
            val deviceId = preferredMirrorId?.takeIf { it.isNotBlank() && Files.exists(deviceFile(root, it)) }
                ?: localDb?.meta(META_LAST_DEVICE_ID)
            val deviceFile = deviceId?.let { deviceFile(root, it) }?.takeIf { Files.exists(it) }
            val deviceDb = deviceFile?.let { WorkspaceDb(it, readOnly = true) }
            val label = preferredMirrorLabel?.takeIf { it.isNotBlank() }
                ?: localDb?.meta(META_LAST_DEVICE_NAME).orEmpty()
            return ReadOnlyWhiteboardStore(
                local = localDb,
                device = deviceDb,
                deviceLabel = label,
                deviceId = deviceId,
            )
        }
    }
}
