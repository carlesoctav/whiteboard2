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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}
