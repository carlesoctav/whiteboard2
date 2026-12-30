package com.whiteboard2.db

import com.whiteboard2.model.ItemType
import com.whiteboard2.sync.wire.WbOpPayload

/**
 * In version 2 an item was in one note, at a number, and `items` had its texts. SQLite can't take the columns
 * out again, and `problems`, `pages` and the ink point to that table, so all of these are written anew.
 */
internal object SchemaV2 {
    /** Those that point to others first, so that they can be dropped in this order. */
    private val TABLES = listOf("strokes", "page_images", "pages", "marks", "problems", "items")
    private val INDEXES = listOf(
        "idx_strokes_page", "idx_page_images_page", "idx_pages_note", "idx_pages_problem", "idx_marks_problem", "idx_items_note",
    )
    private const val STROKES = "source, page_id, id, z_order, tool, color, size, inputs_blob, shape_points_json, deleted_at"
    private const val IMAGES = "source, page_id, id, x, y, width, height, z_order, png_blob, image_sha256, deleted_at"
    private const val PAGES = "source, id, note_id, problem_id, page_index, background, deleted_at"
    private const val MARKS = "source, id, problem_id, verdict, feedback, created_at"

    /** Frees the table names. */
    fun setAside(db: SqlDb) {
        INDEXES.forEach { db.exec("DROP INDEX IF EXISTS $it") }
        TABLES.forEach { db.exec("ALTER TABLE $it RENAME TO v2_$it") }
    }

    fun moveIn(db: SqlDb): MigrationReport {
        db.exec(
            "INSERT INTO items(source, id, type, notebook_id) SELECT i.source, i.id, i.type, n.notebook_id " +
                "FROM v2_items i JOIN notes n ON n.source = i.source AND n.id = i.note_id",
        )
        val shared = "title, reference, source_sha256, source_page, created_at, updated_at, deleted_at, body"
        db.exec(
            """
            INSERT INTO problems(source, item_id, $shared, solution, solution_unlocked_at, active_page, worked_at, portrait_sheet_height)
            SELECT i.source, i.id, ${shared.split(", ").joinToString { "i.$it" }}, COALESCE(p.solution, ''),
                   COALESCE(p.solution_unlocked_at, 0), COALESCE(p.active_page, 0), COALESCE(p.worked_at, 0), n.portrait_sheet_height
            FROM v2_items i JOIN notes n ON n.source = i.source AND n.id = i.note_id
            LEFT JOIN v2_problems p ON p.source = i.source AND p.item_id = i.id
            WHERE i.type = ?
            """,
            ItemType.PROBLEM.dbValue,
        )
        db.exec(
            "INSERT INTO explanations(source, item_id, $shared) SELECT source, id, $shared FROM v2_items WHERE type = ?",
            ItemType.EXPLANATION.dbValue,
        )
        placeItems(db)
        move(db, "marks", MARKS)
        move(db, "pages", PAGES)
        val strokes = move(db, "strokes", STROKES)
        val images = move(db, "page_images", IMAGES)
        TABLES.forEach { db.exec("DROP TABLE v2_$it") }
        return MigrationReport(strokes, images, recoveredPages = 0, strayStrokes = 0, strayImages = 0)
    }

    private class Place(val source: String, val noteId: String, val itemId: String, val position: Int, val updatedAt: Long)

    private fun placeItems(db: SqlDb) {
        val places = db.query(
            "SELECT source, note_id, id, position, updated_at FROM v2_items ORDER BY source, note_id, position, created_at, id",
        ) { Place(it.string(0), it.string(1), it.string(2), it.int(3), it.long(4)) }
        for ((note, items) in places.groupBy { it.source to it.noteId }) {
            val applier = WbOpApplier(db, note.first)
            var last: String? = null
            for (item in items) {
                // The same as for an old op, so that both agree. Only a bug gave two items one number.
                val rank = Rank.ofPosition(item.position).takeIf { it > last.orEmpty() } ?: Rank.between(last, null)
                applier.apply(WbOpPayload.PutNoteItem(note.second, item.itemId, rank, item.updatedAt))
                last = rank
            }
        }
    }

    /** Throws unless every row was moved. */
    private fun move(db: SqlDb, table: String, columns: String): Int {
        db.exec("INSERT INTO $table($columns) SELECT $columns FROM v2_$table")
        val old = db.intOf("SELECT COUNT(*) FROM v2_$table")
        val new = db.intOf("SELECT COUNT(*) FROM $table")
        check(old == new) { "Moving $table: $old rows became $new" }
        return new
    }
}
