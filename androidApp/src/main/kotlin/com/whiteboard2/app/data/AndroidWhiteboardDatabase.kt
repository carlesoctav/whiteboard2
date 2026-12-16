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
        val cols = HashSet<String>()
        db.rawQuery("PRAGMA table_info(notebooks)", null).use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        if ("work_dir" !in cols) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN work_dir TEXT NOT NULL DEFAULT ''")
        }
        if ("pdf_name" !in cols) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN pdf_name TEXT NOT NULL DEFAULT ''")
        }
        if ("pdf_sha256" !in cols) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN pdf_sha256 TEXT NOT NULL DEFAULT ''")
        }
        if ("pdf_page_count" !in cols) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN pdf_page_count INTEGER NOT NULL DEFAULT 0")
        }
        if ("pdf_last_page" !in cols) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN pdf_last_page INTEGER NOT NULL DEFAULT 0")
        }
        if ("pdf_recent_pages" !in cols) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN pdf_recent_pages TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL(WhiteboardSchema.CREATE_PAGE_IMAGES)
        db.execSQL(WhiteboardSchema.CREATE_IDX_PAGE_IMAGES_PAGE)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}
