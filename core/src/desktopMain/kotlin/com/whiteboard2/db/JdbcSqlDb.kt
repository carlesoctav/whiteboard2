package com.whiteboard2.db

import java.sql.Connection
import java.sql.ResultSet

/** [SqlDb] for the server and the desktop. */
class JdbcSqlDb(private val connection: Connection) : SqlDb {
    override fun exec(sql: String, vararg args: Any?): Int = connection.prepareStatement(sql).use { statement ->
        args.forEachIndexed { i, arg -> statement.setObject(i + 1, arg) }
        statement.executeUpdate()
    }

    override fun <T> query(sql: String, vararg args: Any?, map: (SqlRow) -> T): List<T> =
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { i, arg -> statement.setObject(i + 1, arg) }
            statement.executeQuery().use { rows ->
                val row = Row(rows)
                buildList { while (rows.next()) add(map(row)) }
            }
        }

    /** Runs [block] so that all of it happens or nothing. */
    fun <T> transaction(block: (SqlDb) -> T): T {
        if (!connection.autoCommit) return block(this)
        connection.autoCommit = false
        try {
            return block(this).also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    private class Row(private val rows: ResultSet) : SqlRow {
        override fun isNull(column: Int): Boolean = rows.getObject(column + 1) == null
        override fun string(column: Int): String = rows.getString(column + 1).orEmpty()
        override fun int(column: Int): Int = rows.getInt(column + 1)
        override fun long(column: Int): Long = rows.getLong(column + 1)
        override fun float(column: Int): Float = rows.getFloat(column + 1)
        override fun blob(column: Int): ByteArray? = rows.getBytes(column + 1)
    }
}
