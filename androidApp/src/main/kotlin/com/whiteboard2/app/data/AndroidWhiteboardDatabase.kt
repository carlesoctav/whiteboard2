package com.whiteboard2.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.whiteboard2.db.WhiteboardSchema

const val CREATE_SYNC_OUTBOX_DDL = """
    CREATE TABLE IF NOT EXISTS sync_outbox (
        seq INTEGER PRIMARY KEY AUTOINCREMENT,
        op_id TEXT NOT NULL UNIQUE,
        op_type TEXT NOT NULL,
        payload_json TEXT NOT NULL,
        created_at INTEGER NOT NULL
    )
"""

class AndroidWhiteboardDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    WhiteboardSchema.DB_NAME,
    null,
    WhiteboardSchema.DB_VERSION,
) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (sql in WhiteboardSchema.ALL_DDL) {
            db.execSQL(sql)
        }
        db.execSQL(CREATE_SYNC_OUTBOX_DDL)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        WhiteboardSchema.ensureSchemaUpToDate(
            tableColumns = { table ->
                buildSet {
                    db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                        while (c.moveToNext()) add(c.getString(1))
                    }
                }
            },
            execSql = db::execSQL,
        )
        db.execSQL(CREATE_SYNC_OUTBOX_DDL)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        for (sql in WhiteboardSchema.ALL_DDL) {
            db.execSQL(sql)
        }
        db.execSQL(CREATE_SYNC_OUTBOX_DDL)
    }
}
