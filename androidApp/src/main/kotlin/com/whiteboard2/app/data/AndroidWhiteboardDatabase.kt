package com.whiteboard2.app.data

import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteProgram
import android.util.Log
import com.whiteboard2.db.MigrationReport
import com.whiteboard2.db.SqlDb
import com.whiteboard2.db.SqlRow
import com.whiteboard2.db.WhiteboardSchema
import java.io.File

/** Android's own handler deletes a damaged database. This one leaves it where it is. */
private val keepDamagedDatabase = DatabaseErrorHandler { Log.e("WhiteboardDb", "The database is damaged") }

/** [SqlDb] on Android's SQLite. */
private class AndroidSqlDb(private val db: SQLiteDatabase) : SqlDb {
    override fun exec(sql: String, vararg args: Any?): Int = db.compileStatement(sql).use { statement ->
        statement.bindAll(args)
        statement.executeUpdateDelete()
    }

    override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> {
        // rawQuery binds only text, and text doesn't equal a number everywhere in SQL.
        val cursor = db.rawQueryWithFactory(
            { _, driver, editTable, query ->
                query.bindAll(args)
                SQLiteCursor(driver, editTable, query)
            },
            sql, null, "",
        )
        return cursor.use {
            val row = Row(it)
            buildList { while (it.moveToNext()) add(map(row)) }
        }
    }

    private fun SQLiteProgram.bindAll(args: Array<out Any?>) = args.forEachIndexed { i, arg ->
        when (arg) {
            null -> bindNull(i + 1)
            is ByteArray -> bindBlob(i + 1, arg)
            is Double, is Float -> bindDouble(i + 1, (arg as Number).toDouble())
            is Number -> bindLong(i + 1, arg.toLong())
            is Boolean -> bindLong(i + 1, if (arg) 1L else 0L)
            else -> bindString(i + 1, arg.toString())
        }
    }

    private class Row(private val cursor: Cursor) : SqlRow {
        override fun isNull(column: Int): Boolean = cursor.isNull(column)
        override fun string(column: Int): String = cursor.getString(column).orEmpty()
        override fun int(column: Int): Int = cursor.getInt(column)
        override fun long(column: Int): Long = cursor.getLong(column)
        override fun float(column: Int): Float = cursor.getFloat(column)
        override fun blob(column: Int): ByteArray? = cursor.getBlob(column)
    }
}

class AndroidWhiteboardDatabase private constructor(
    override val file: File,
    private val helper: Helper,
) : LocalDatabase, SqlDb by AndroidSqlDb(helper.writableDatabase) {

    /** What the conversion found, when this start converted the database. */
    val conversion: MigrationReport? = helper.conversion

    private val db: SQLiteDatabase get() = helper.writableDatabase

    override fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            return block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    override fun checkpoint() = checkpoint(db)

    override fun editCopy(copy: File, block: (SqlDb) -> Unit) = openFile(copy).use { block(AndroidSqlDb(it)) }

    override fun close() = helper.close()

    private class Helper(context: Context) : SQLiteOpenHelper(
        context, WhiteboardSchema.DB_NAME, null, WhiteboardSchema.DB_VERSION, keepDamagedDatabase,
    ) {
        var conversion: MigrationReport? = null

        override fun onConfigure(db: SQLiteDatabase) {
            db.enableWriteAheadLogging()
            db.setForeignKeyConstraintsEnabled(true)
        }

        // Android runs these two in a transaction, so a failure leaves the old database as it was.
        override fun onCreate(db: SQLiteDatabase) = prepare(db)

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = prepare(db)

        override fun onOpen(db: SQLiteDatabase) {
            db.beginTransaction()
            try {
                prepare(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        private fun prepare(db: SQLiteDatabase) {
            conversion = prepareTables(AndroidSqlDb(db)) ?: conversion
        }
    }

    companion object {
        /** Opens the notes, and converts them first when they are from version 1. Slow then. */
        fun open(context: Context): AndroidWhiteboardDatabase {
            val file = context.getDatabasePath(WhiteboardSchema.DB_NAME)
            var helper: Helper? = null
            try {
                if (file.exists() && isVersion1(file)) {
                    backUpBeforeConversion(file, File(file.parentFile, V1_BACKUP_NAME), file.parentFile!!.usableSpace)
                }
                helper = Helper(context.applicationContext)
                return AndroidWhiteboardDatabase(file, helper)
            } catch (e: Exception) {
                helper?.close()
                Log.e("WhiteboardDb", "Can't open the notes", e)
                throw e as? CannotOpenNotesException ?: CannotOpenNotesException(
                    when (e) {
                        is SQLiteFullException -> "This tablet is full. Free up some space, then try again."
                        is SQLiteDatabaseCorruptException -> "The file with your notes is damaged. It was not changed."
                        else -> "Your notes are still on this tablet and were not changed. (${e.message})"
                    },
                    e,
                )
            }
        }

        /** Also moves what is still in the log into [file], so that it can be copied. */
        private fun isVersion1(file: File): Boolean = openFile(file).use { db ->
            val old = AndroidSqlDb(db).query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'sections'") { true }
                .isNotEmpty()
            if (old) checkpoint(db)
            old
        }

        private fun openFile(file: File): SQLiteDatabase =
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE, keepDamagedDatabase)

        private fun checkpoint(db: SQLiteDatabase) {
            val busy = AndroidSqlDb(db).query("PRAGMA wal_checkpoint(TRUNCATE)") { it.int(0) != 0 }.firstOrNull() ?: false
            if (busy) throw SQLiteException("The database log is still in use")
        }
    }
}
