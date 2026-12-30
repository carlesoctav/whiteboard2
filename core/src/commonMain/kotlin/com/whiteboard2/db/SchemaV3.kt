package com.whiteboard2.db

/**
 * In version 3 an item didn't know its notebook. SQLite can't add a foreign key of two columns to a table, and
 * every other table here points to `items`, some through others, so all of them are written anew.
 */
internal object SchemaV3 {
    /** Those that point to others first, so that they can be dropped in this order. */
    private val TABLES = listOf("strokes", "page_images", "pages", "marks", "note_items", "problems", "explanations", "items")
    private val INDEXES = listOf(
        "idx_strokes_page", "idx_page_images_page", "idx_pages_note", "idx_pages_problem", "idx_marks_problem",
        "idx_note_items_rank", "idx_note_items_item",
    )

    /** Frees the table names. */
    fun setAside(db: SqlDb) {
        INDEXES.forEach { db.exec("DROP INDEX IF EXISTS $it") }
        TABLES.forEach { db.exec("ALTER TABLE $it RENAME TO v3_$it") }
    }

    fun moveIn(db: SqlDb): MigrationReport {
        // The notebook of its note. An item that is in no note any more goes into the first notebook.
        db.exec(
            """
            INSERT INTO items(source, id, type, notebook_id)
            SELECT i.source, i.id, i.type, COALESCE(
                (SELECT n.notebook_id FROM v3_note_items l JOIN notes n ON n.source = l.source AND n.id = l.note_id
                 WHERE l.source = i.source AND l.item_id = i.id ORDER BY l.deleted_at <> 0, l.updated_at, l.note_id LIMIT 1),
                (SELECT b.id FROM notebooks b WHERE b.source = i.source ORDER BY b.sort_order, b.id LIMIT 1))
            FROM v3_items i
            """,
        )
        val moved = (TABLES - "items").reversed().associateWith { move(db, it) }
        TABLES.forEach { db.exec("DROP TABLE v3_$it") }
        return MigrationReport(moved.getValue("strokes"), moved.getValue("page_images"), recoveredPages = 0, strayStrokes = 0, strayImages = 0)
    }

    /** Throws unless every row was moved. */
    private fun move(db: SqlDb, table: String): Int {
        val columns = db.columnsOf("v3_$table").joinToString()
        db.exec("INSERT INTO $table($columns) SELECT $columns FROM v3_$table")
        val old = db.intOf("SELECT COUNT(*) FROM v3_$table")
        val new = db.intOf("SELECT COUNT(*) FROM $table")
        check(old == new) { "Moving $table: $old rows became $new" }
        return new
    }
}
