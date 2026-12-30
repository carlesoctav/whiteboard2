package com.whiteboard2.app.data

import com.whiteboard2.db.MigrationReport
import com.whiteboard2.db.SqlDb
import com.whiteboard2.db.SqlRow
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/** The tablet's database without Android. */
class JdbcDatabase(override val file: File) : LocalDatabase {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:$file")

    init {
        query("PRAGMA journal_mode=WAL") { }
        exec("PRAGMA foreign_keys=ON")
    }

    fun prepare(): MigrationReport? = transaction { prepareTables(this) }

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

    override fun <T> transaction(block: () -> T): T {
        if (!connection.autoCommit) return block()
        connection.autoCommit = false
        try {
            return block().also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    override fun checkpoint() {
        check(query("PRAGMA wal_checkpoint(TRUNCATE)") { it.int(0) } == listOf(0))
    }

    override fun editCopy(copy: File, block: (SqlDb) -> Unit) = JdbcDatabase(copy).run {
        block(this)
        checkpoint()
        close()
    }

    override fun close() = connection.close()

    private class Row(private val rows: ResultSet) : SqlRow {
        override fun isNull(column: Int): Boolean = rows.getObject(column + 1) == null
        override fun string(column: Int): String = rows.getString(column + 1).orEmpty()
        override fun int(column: Int): Int = rows.getInt(column + 1)
        override fun long(column: Int): Long = rows.getLong(column + 1)
        override fun float(column: Int): Float = rows.getFloat(column + 1)
        override fun blob(column: Int): ByteArray? = rows.getBytes(column + 1)
    }
}

fun line(id: String) = WbStroke(id, "#1a1a2e", 3f, WbTool.LINE, listOf(WbPoint(0f, 0f), WbPoint(1f, 1f)))
