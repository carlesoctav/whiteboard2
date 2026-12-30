package com.whiteboard2.db

/** One row of a query. Columns count from 0. */
interface SqlRow {
    fun isNull(column: Int): Boolean
    fun string(column: Int): String
    fun int(column: Int): Int
    fun long(column: Int): Long
    fun float(column: Int): Float
    fun blob(column: Int): ByteArray?
}

/**
 * The little of SQLite that the shared code needs, so the tablet, the server and the desktop change and
 * read the database with the same SQL. The oldest SQLite is 3.22 (Android 9): no `ON CONFLICT DO UPDATE`,
 * no window functions, no `RENAME COLUMN`.
 *
 * Callers own the transaction. Foreign keys must be on.
 */
interface SqlDb {
    /** Runs one statement and returns how many rows it changed. */
    fun exec(sql: String, vararg args: Any?): Int

    fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T>
}

internal fun SqlDb.exists(sql: String, vararg args: Any?): Boolean = query(sql, *args) { true }.isNotEmpty()

internal fun SqlDb.intOf(sql: String, vararg args: Any?): Int = query(sql, *args) { it.int(0) }.firstOrNull() ?: 0

internal fun SqlDb.stringOf(sql: String, vararg args: Any?): String? =
    query(sql, *args) { if (it.isNull(0)) null else it.string(0) }.firstOrNull()

internal fun SqlDb.columnsOf(table: String): Set<String> =
    query("PRAGMA table_info($table)") { it.string(1) }.toSet()
