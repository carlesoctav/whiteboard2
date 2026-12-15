package com.whiteboard2.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.whiteboard2.db.WhiteboardSchema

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
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        val hasWorkDir = db.rawQuery("PRAGMA table_info(notebooks)", null).use { c ->
            var found = false
            while (c.moveToNext()) {
                if (c.getString(1) == "work_dir") {
                    found = true
                    break
                }
            }
            found
        }
        if (!hasWorkDir) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN work_dir TEXT NOT NULL DEFAULT ''")
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}
