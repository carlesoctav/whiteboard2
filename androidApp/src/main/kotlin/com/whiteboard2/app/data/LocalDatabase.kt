package com.whiteboard2.app.data

import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import com.whiteboard2.db.MigrationReport
import com.whiteboard2.db.SqlDb
import com.whiteboard2.db.WhiteboardSchema
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

const val V1_BACKUP_NAME = "whiteboard-v1-backup.db"
const val V2_BACKUP_NAME = "whiteboard-v2-backup.db"

private const val CREATE_SYNC_OUTBOX_DDL = """
    CREATE TABLE IF NOT EXISTS sync_outbox (
        seq INTEGER PRIMARY KEY AUTOINCREMENT,
        op_id TEXT NOT NULL UNIQUE,
        op_type TEXT NOT NULL,
        payload_json TEXT NOT NULL,
        created_at INTEGER NOT NULL
    )
"""

/** `whiteboard.db` on this tablet. The tests have one that runs without Android. */
interface LocalDatabase : SqlDb {
    val file: File

    /** Runs [block] so that all of it happens or nothing. */
    fun <T> transaction(block: () -> T): T

    /** Moves everything written so far into [file]. */
    fun checkpoint()

    /** Opens a copy of [file] to change it. */
    fun editCopy(copy: File, block: (SqlDb) -> Unit)

    fun close()
}

/** The notes can't be opened. [message] is for the user. The database file is as it was. */
class CannotOpenNotesException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Creates or updates all tables, also the tablet's own. Run it in a transaction. */
internal fun prepareTables(db: SqlDb): MigrationReport? {
    val report = WhiteboardSchema.ensureUpToDate(db)
    db.exec(CREATE_SYNC_OUTBOX_DDL)
    return report
}

/** The name for a copy of a database that an older app made, or null when this one needs no conversion. */
internal fun backupNameFor(db: SqlDb): String? {
    fun has(table: String, column: String) = db.query("PRAGMA table_info($table)") { it.string(1) }.contains(column)
    return when {
        has("sections", "id") -> V1_BACKUP_NAME
        has("items", "note_id") -> V2_BACKUP_NAME
        else -> null
    }
}

/**
 * Copies an older database before it is converted. [database] must be closed and checkpointed.
 * An older copy is replaced only after the new one is complete.
 */
internal fun backUpBeforeConversion(database: File, backup: File, freeBytes: Long) {
    val wal = File("${database.path}-wal")
    if (wal.length() > 0L) throw CannotOpenNotesException("Your notes couldn't be copied before the update. Restart the tablet and try again.")
    // The copy, and the conversion, which writes everything once more to the log and once to the file.
    val needed = database.length() * 4 + SPARE_BYTES
    if (freeBytes < needed) {
        val missing = (needed - freeBytes) / BYTES_PER_MB + 1
        throw CannotOpenNotesException("This tablet is almost full. Free up $missing MB, then try again.")
    }
    val temp = File("${backup.path}.tmp")
    try {
        FileOutputStream(temp).use { output ->
            database.inputStream().use { it.copyTo(output) }
            output.fd.sync()
        }
        if (temp.length() != database.length()) throw IOException("Only ${temp.length()} of ${database.length()} bytes were copied")
        if (!temp.renameTo(backup)) throw IOException("The copy couldn't be renamed")
    } catch (e: IOException) {
        temp.delete()
        throw CannotOpenNotesException("Your notes couldn't be copied before the update, so nothing was changed.", e)
    }
}

/** What to tell the user after a conversion, or null when every stroke found its place. */
internal fun conversionMessage(report: MigrationReport): String? {
    val recovered = when (report.recoveredPages) {
        0 -> null
        1 -> "One lost page with ink was found. It is now the last page of its note."
        else -> "${report.recoveredPages} lost pages with ink were found. They are now the last pages of their notes."
    }
    val stray = listOfNotNull(
        report.strayStrokes.takeIf { it > 0 }?.let { if (it == 1) "1 stroke" else "$it strokes" },
        report.strayImages.takeIf { it > 0 }?.let { if (it == 1) "1 picture" else "$it pictures" },
    ).takeIf { it.isNotEmpty() }?.joinToString(" and ")?.let {
        "$it of notes that no longer exist can't be shown. They are kept in the database."
    }
    return listOfNotNull(recovered, stray).joinToString(" ").ifEmpty { null }
}

/** The tablet is in trouble, not the change: trying it again later can work. */
internal fun isStorageProblem(e: Throwable): Boolean =
    e is SQLiteFullException || e is SQLiteDiskIOException || e is SQLiteDatabaseLockedException || e is SQLiteCantOpenDatabaseException

private const val BYTES_PER_MB = 1024L * 1024L
private const val SPARE_BYTES = 16 * BYTES_PER_MB
