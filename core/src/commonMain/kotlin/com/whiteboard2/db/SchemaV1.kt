package com.whiteboard2.db

import com.whiteboard2.model.uniquePageId

/** What moving a version 1 database found. All ink was moved, or [ensureUpToDate][WhiteboardSchema.ensureUpToDate] threw. */
data class MigrationReport(
    val strokes: Int,
    val images: Int,
    /** Pages made for ink whose page was missing. They are the last pages of their note. */
    val recoveredPages: Int,
    /** Ink whose note was missing too. It stays in the tables `stray_strokes` and `stray_page_images`. */
    val strayStrokes: Int,
    val strayImages: Int,
)

/**
 * Version 1 had `sections` for notes, page ids that were unique only within a section, and no foreign
 * key from ink to pages. Its course notes become ordinary ones and keep their ink.
 */
internal object SchemaV1 {
    private val COLUMNS = listOf(
        ColumnMigration("sections", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
        ColumnMigration("sections", "tag", "TEXT NOT NULL DEFAULT ''"),
        ColumnMigration("pages", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
        ColumnMigration("strokes", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
        ColumnMigration("page_images", "image_sha256", "TEXT NOT NULL DEFAULT ''"),
        ColumnMigration("page_images", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
    )

    /** Frees the table names that version 2 uses for something else. False when [db] isn't version 1. */
    fun setAside(db: SqlDb): Boolean {
        if (db.columnsOf("sections").isEmpty()) return false
        WhiteboardSchema.addColumns(db, COLUMNS)
        db.exec("DROP INDEX IF EXISTS idx_strokes_page")
        db.exec("DROP INDEX IF EXISTS idx_page_images_page")
        for (table in listOf("pages", "strokes", "page_images")) {
            if (db.columnsOf(table).isNotEmpty()) db.exec("ALTER TABLE $table RENAME TO v1_$table")
        }
        return true
    }

    fun moveIn(db: SqlDb): MigrationReport {
        db.exec(
            """
            INSERT INTO notes(source, id, notebook_id, type, name, active_page, portrait_sheet_height, sort_order, updated_at, deleted_at)
            SELECT source, id, notebook_id, CASE WHEN tag IN ('quiz', 'review') THEN tag ELSE 'note' END,
                   name, active_page, portrait_sheet_height, sort_order, updated_at, deleted_at
            FROM sections
            """,
        )
        // Two rows with one id can only come from a bug. Their ink was shown on both, so one page is enough.
        db.exec(
            """
            INSERT OR IGNORE INTO pages(source, id, note_id, page_index, background, deleted_at)
            SELECT source, section_id || '/' || id, section_id, page_index, background, deleted_at
            FROM v1_pages ORDER BY deleted_at, page_index
            """,
        )
        val recovered = recoverPages(db)
        val strokes = moveInk(
            db, "strokes", "id, z_order, tool, color, size, inputs_blob, shape_points_json, deleted_at",
        )
        val images = moveInk(
            db, "page_images", "id, x, y, width, height, z_order, png_blob, image_sha256, deleted_at",
        )
        db.exec("DROP TABLE v1_pages")
        db.exec("DROP TABLE sections")
        db.exec("DELETE FROM app_meta WHERE key = ?", WhiteboardSchema.META_ACTIVE_NOTE_ID)
        db.exec("UPDATE app_meta SET key = ? WHERE key = 'active_section_id'", WhiteboardSchema.META_ACTIVE_NOTE_ID)
        return MigrationReport(strokes.first, images.first, recovered, strokes.second, images.second)
    }

    private fun recoverPages(db: SqlDb): Int {
        val missing = listOf("v1_strokes", "v1_page_images").flatMap { table ->
            db.query(
                """
                SELECT DISTINCT i.source, i.section_id, i.page_id FROM $table i
                JOIN notes n ON n.source = i.source AND n.id = i.section_id
                WHERE NOT EXISTS (SELECT 1 FROM pages p WHERE p.source = i.source AND p.id = i.section_id || '/' || i.page_id)
                ORDER BY 1, 2, 3
                """,
            ) { Triple(it.string(0), it.string(1), it.string(2)) }
        }.distinct()
        for ((source, note, page) in missing) {
            db.exec(
                "INSERT INTO pages(source, id, note_id, page_index) VALUES (?, ?, ?, " +
                    "(SELECT COALESCE(MAX(page_index), -1) + 1 FROM pages WHERE source = ? AND note_id = ? AND deleted_at = 0))",
                source, uniquePageId(note, page), note, source, note,
            )
        }
        return missing.size
    }

    /** Returns how many rows were moved and how many have no note. */
    private fun moveInk(db: SqlDb, table: String, columns: String): Pair<Int, Int> {
        if (db.columnsOf("v1_$table").isEmpty()) return 0 to 0
        val all = db.intOf("SELECT COUNT(*) FROM v1_$table")
        db.exec(
            """
            INSERT INTO $table(source, page_id, $columns)
            SELECT source, section_id || '/' || page_id, $columns FROM v1_$table v
            WHERE EXISTS (SELECT 1 FROM pages p WHERE p.source = v.source AND p.id = v.section_id || '/' || v.page_id)
            """,
        )
        val moved = db.intOf("SELECT COUNT(*) FROM $table")
        val stray = all - moved
        if (stray > 0) {
            db.exec(
                """
                CREATE TABLE stray_$table AS SELECT * FROM v1_$table v
                WHERE NOT EXISTS (SELECT 1 FROM pages p WHERE p.source = v.source AND p.id = v.section_id || '/' || v.page_id)
                """,
            )
            val kept = db.intOf("SELECT COUNT(*) FROM stray_$table")
            check(kept == stray) { "Moving $table: $all rows, but only $moved moved and $kept kept" }
        }
        check(stray >= 0) { "Moving $table: $all rows became $moved" }
        db.exec("DROP TABLE v1_$table")
        return moved to stray
    }
}
