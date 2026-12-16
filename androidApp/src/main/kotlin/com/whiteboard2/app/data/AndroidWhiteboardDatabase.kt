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
        if ("active_pdf_sha256" !in cols) {
            db.execSQL("ALTER TABLE notebooks ADD COLUMN active_pdf_sha256 TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL(WhiteboardSchema.CREATE_PAGE_IMAGES)
        db.execSQL(WhiteboardSchema.CREATE_IDX_PAGE_IMAGES_PAGE)
        db.execSQL(WhiteboardSchema.CREATE_NOTEBOOK_PDFS)
        db.execSQL(WhiteboardSchema.CREATE_IDX_NOTEBOOK_PDFS)

        if ("pdf_sha256" in cols) {
            db.execSQL(
                """
                INSERT OR IGNORE INTO notebook_pdfs (source, notebook_id, sha256, name, page_count, last_page, recent_pages, sort_order)
                SELECT source, id, pdf_sha256, pdf_name, pdf_page_count, pdf_last_page, pdf_recent_pages, 0
                FROM notebooks
                WHERE pdf_sha256 != ''
                """.trimIndent(),
            )
            db.execSQL(
                """
                UPDATE notebooks
                SET active_pdf_sha256 = pdf_sha256
                WHERE active_pdf_sha256 = '' AND pdf_sha256 != ''
                """.trimIndent(),
            )
            db.execSQL("UPDATE notebooks SET pdf_sha256 = '' WHERE pdf_sha256 != ''")
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
}
