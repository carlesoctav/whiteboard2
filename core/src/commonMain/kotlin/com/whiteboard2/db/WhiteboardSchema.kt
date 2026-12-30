package com.whiteboard2.db

import com.whiteboard2.ink.encodeWbPointsToBytes
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64

data class StrokeDbPayload(
    val inputsBlob: ByteArray?,
    val shapePointsJson: String?,
)

data class ColumnMigration(
    val table: String,
    val column: String,
    val definition: String,
)

object WhiteboardSchema {
    const val DB_NAME = "whiteboard.db"
    const val DB_VERSION = 4
    const val SOURCE_LOCAL = "local"
    const val SOURCE_ANDROID = "android"

    const val META_ACTIVE_NOTEBOOK_ID = "active_notebook_id"
    const val META_ACTIVE_NOTE_ID = "active_note_id"
    const val META_THEME = "theme"

    const val PRAGMA_WAL = "PRAGMA journal_mode=WAL"
    const val PRAGMA_FOREIGN_KEYS = "PRAGMA foreign_keys=ON"

    const val CREATE_NOTEBOOKS = """
        CREATE TABLE IF NOT EXISTS notebooks (
            source TEXT NOT NULL DEFAULT 'local',
            id TEXT NOT NULL,
            name TEXT NOT NULL,
            color TEXT NOT NULL,
            work_dir TEXT NOT NULL DEFAULT '',
            active_source_sha256 TEXT NOT NULL DEFAULT '',
            sort_order INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL,
            origin TEXT NOT NULL DEFAULT 'local',
            external_notebook_id TEXT NOT NULL DEFAULT '',
            external_synced_at INTEGER NOT NULL DEFAULT 0,
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, id)
        )
    """

    const val CREATE_SOURCES = """
        CREATE TABLE IF NOT EXISTS sources (
            source TEXT NOT NULL DEFAULT 'local',
            notebook_id TEXT NOT NULL,
            sha256 TEXT NOT NULL,
            name TEXT NOT NULL,
            kind TEXT NOT NULL DEFAULT 'pdf',
            page_count INTEGER NOT NULL DEFAULT 0,
            last_page INTEGER NOT NULL DEFAULT 0,
            recent_pages TEXT NOT NULL DEFAULT '',
            sort_order INTEGER NOT NULL DEFAULT 0,
            origin TEXT NOT NULL DEFAULT 'local',
            external_source_id TEXT NOT NULL DEFAULT '',
            external_url TEXT NOT NULL DEFAULT '',
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, notebook_id, sha256),
            FOREIGN KEY (source, notebook_id) REFERENCES notebooks(source, id) ON DELETE CASCADE
        )
    """

    const val CREATE_IDX_SOURCES = """
        CREATE INDEX IF NOT EXISTS idx_sources
            ON sources(source, notebook_id, sort_order)
    """

    const val CREATE_NOTES = """
        CREATE TABLE IF NOT EXISTS notes (
            source TEXT NOT NULL DEFAULT 'local',
            id TEXT NOT NULL,
            notebook_id TEXT NOT NULL,
            type TEXT NOT NULL DEFAULT 'note',
            name TEXT NOT NULL,
            active_page INTEGER NOT NULL DEFAULT 0,
            portrait_sheet_height REAL NOT NULL DEFAULT 1216.0,
            sort_order INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL,
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, id),
            FOREIGN KEY (source, notebook_id) REFERENCES notebooks(source, id) ON DELETE CASCADE
        )
    """

    const val CREATE_IDX_NOTES = """
        CREATE INDEX IF NOT EXISTS idx_notes_notebook
            ON notes(source, notebook_id, sort_order)
    """

    /** Holds the values of `items.type`. See [com.whiteboard2.model.ItemType]. */
    const val CREATE_ITEM_TYPES = """
        CREATE TABLE IF NOT EXISTS item_types (
            name TEXT PRIMARY KEY
        )
    """

    /**
     * A problem or an explanation, which has the rest in `problems` or `explanations`. It is always in one
     * notebook, and in as many notes of it as you like, or none, see [CREATE_NOTE_ITEMS].
     */
    const val CREATE_ITEMS = """
        CREATE TABLE IF NOT EXISTS items (
            source TEXT NOT NULL DEFAULT 'local',
            id TEXT NOT NULL,
            type TEXT NOT NULL REFERENCES item_types(name),
            notebook_id TEXT NOT NULL,
            PRIMARY KEY (source, id),
            FOREIGN KEY (source, notebook_id) REFERENCES notebooks(source, id) ON DELETE CASCADE
        )
    """

    const val CREATE_IDX_ITEMS_NOTEBOOK = """
        CREATE INDEX IF NOT EXISTS idx_items_notebook ON items(source, notebook_id)
    """

    /**
     * Its marks, pages and unlocked solution are the same in every note that has it. `portrait_sheet_height`
     * is 0 until the tablet has shown it, and then its note's height counts.
     */
    const val CREATE_PROBLEMS = """
        CREATE TABLE IF NOT EXISTS problems (
            source TEXT NOT NULL DEFAULT 'local',
            item_id TEXT NOT NULL,
            title TEXT NOT NULL,
            reference TEXT NOT NULL DEFAULT '',
            source_sha256 TEXT NOT NULL DEFAULT '',
            source_page INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            deleted_at INTEGER NOT NULL DEFAULT 0,
            solution_unlocked_at INTEGER NOT NULL DEFAULT 0,
            active_page INTEGER NOT NULL DEFAULT 0,
            portrait_sheet_height REAL NOT NULL DEFAULT 0,
            worked_at INTEGER NOT NULL DEFAULT 0,
            body TEXT NOT NULL,
            body_html TEXT NOT NULL DEFAULT '',
            solution TEXT NOT NULL DEFAULT '',
            solution_html TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (source, item_id),
            FOREIGN KEY (source, item_id) REFERENCES items(source, id) ON DELETE CASCADE
        )
    """

    const val CREATE_EXPLANATIONS = """
        CREATE TABLE IF NOT EXISTS explanations (
            source TEXT NOT NULL DEFAULT 'local',
            item_id TEXT NOT NULL,
            title TEXT NOT NULL,
            reference TEXT NOT NULL DEFAULT '',
            source_sha256 TEXT NOT NULL DEFAULT '',
            source_page INTEGER NOT NULL DEFAULT 0,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            deleted_at INTEGER NOT NULL DEFAULT 0,
            body TEXT NOT NULL,
            body_html TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (source, item_id),
            FOREIGN KEY (source, item_id) REFERENCES items(source, id) ON DELETE CASCADE
        )
    """

    /**
     * Which items a note has. They are sorted by `rank`, see [Rank]. An item that was taken out of the note
     * keeps its row with `deleted_at`, so that an older op can't put it back.
     */
    const val CREATE_NOTE_ITEMS = """
        CREATE TABLE IF NOT EXISTS note_items (
            source TEXT NOT NULL DEFAULT 'local',
            note_id TEXT NOT NULL,
            item_id TEXT NOT NULL,
            rank TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, note_id, item_id),
            FOREIGN KEY (source, note_id) REFERENCES notes(source, id) ON DELETE CASCADE,
            FOREIGN KEY (source, item_id) REFERENCES items(source, id) ON DELETE CASCADE
        )
    """

    const val CREATE_IDX_NOTE_ITEMS_RANK = """
        CREATE UNIQUE INDEX IF NOT EXISTS idx_note_items_rank
            ON note_items(source, note_id, rank) WHERE deleted_at = 0
    """

    const val CREATE_IDX_NOTE_ITEMS_ITEM = """
        CREATE INDEX IF NOT EXISTS idx_note_items_item ON note_items(source, item_id)
    """

    const val CREATE_MARKS = """
        CREATE TABLE IF NOT EXISTS marks (
            source TEXT NOT NULL DEFAULT 'local',
            id TEXT NOT NULL,
            problem_id TEXT NOT NULL,
            verdict TEXT NOT NULL,
            feedback TEXT NOT NULL DEFAULT '',
            feedback_html TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL,
            PRIMARY KEY (source, id),
            FOREIGN KEY (source, problem_id) REFERENCES problems(source, item_id) ON DELETE CASCADE
        )
    """

    const val CREATE_IDX_MARKS = """
        CREATE INDEX IF NOT EXISTS idx_marks_problem
            ON marks(source, problem_id, created_at)
    """

    /**
     * A page belongs to a note or to a problem, never both. Its place is `page_index`, from 0
     * without gaps among the pages that aren't deleted. A deleted page keeps its row, ink and old place.
     */
    const val CREATE_PAGES = """
        CREATE TABLE IF NOT EXISTS pages (
            source TEXT NOT NULL DEFAULT 'local',
            id TEXT NOT NULL,
            note_id TEXT,
            problem_id TEXT,
            page_index INTEGER NOT NULL,
            background TEXT NOT NULL DEFAULT 'dots',
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, id),
            FOREIGN KEY (source, note_id) REFERENCES notes(source, id) ON DELETE CASCADE,
            FOREIGN KEY (source, problem_id) REFERENCES problems(source, item_id) ON DELETE CASCADE,
            CHECK ((note_id IS NULL) <> (problem_id IS NULL))
        )
    """

    const val CREATE_IDX_PAGES_NOTE = """
        CREATE INDEX IF NOT EXISTS idx_pages_note ON pages(source, note_id, page_index)
    """

    const val CREATE_IDX_PAGES_PROBLEM = """
        CREATE INDEX IF NOT EXISTS idx_pages_problem ON pages(source, problem_id, page_index)
    """

    /** RESTRICT: a bug that removes a page must fail, not erase handwriting. */
    const val CREATE_STROKES = """
        CREATE TABLE IF NOT EXISTS strokes (
            source TEXT NOT NULL DEFAULT 'local',
            page_id TEXT NOT NULL,
            id TEXT NOT NULL,
            z_order INTEGER NOT NULL,
            tool TEXT NOT NULL,
            color TEXT NOT NULL,
            size REAL NOT NULL,
            inputs_blob BLOB,
            shape_points_json TEXT,
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, page_id, id),
            FOREIGN KEY (source, page_id) REFERENCES pages(source, id) ON DELETE RESTRICT
        )
    """

    const val CREATE_IDX_STROKES_PAGE = """
        CREATE INDEX IF NOT EXISTS idx_strokes_page
            ON strokes(source, page_id, z_order)
    """

    const val CREATE_PAGE_IMAGES = """
        CREATE TABLE IF NOT EXISTS page_images (
            source TEXT NOT NULL DEFAULT 'local',
            page_id TEXT NOT NULL,
            id TEXT NOT NULL,
            x REAL NOT NULL,
            y REAL NOT NULL,
            width REAL NOT NULL,
            height REAL NOT NULL,
            z_order INTEGER NOT NULL,
            png_blob BLOB NOT NULL,
            image_sha256 TEXT NOT NULL DEFAULT '',
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, page_id, id),
            FOREIGN KEY (source, page_id) REFERENCES pages(source, id) ON DELETE RESTRICT
        )
    """

    const val CREATE_IDX_PAGE_IMAGES_PAGE = """
        CREATE INDEX IF NOT EXISTS idx_page_images_page
            ON page_images(source, page_id, z_order)
    """

    const val CREATE_APP_META = """
        CREATE TABLE IF NOT EXISTS app_meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        )
    """

    internal val ALL_DDL: List<String> = listOf(
        CREATE_NOTEBOOKS,
        CREATE_SOURCES,
        CREATE_IDX_SOURCES,
        CREATE_NOTES,
        CREATE_IDX_NOTES,
        CREATE_ITEM_TYPES,
        CREATE_ITEMS,
        CREATE_IDX_ITEMS_NOTEBOOK,
        CREATE_PROBLEMS,
        CREATE_EXPLANATIONS,
        CREATE_NOTE_ITEMS,
        CREATE_IDX_NOTE_ITEMS_RANK,
        CREATE_IDX_NOTE_ITEMS_ITEM,
        CREATE_MARKS,
        CREATE_IDX_MARKS,
        CREATE_PAGES,
        CREATE_IDX_PAGES_NOTE,
        CREATE_IDX_PAGES_PROBLEM,
        CREATE_STROKES,
        CREATE_IDX_STROKES_PAGE,
        CREATE_PAGE_IMAGES,
        CREATE_IDX_PAGE_IMAGES_PAGE,
        CREATE_APP_META,
    )

    private val ADDITIVE_COLUMNS: List<ColumnMigration> = listOf(
        ColumnMigration("notebooks", "work_dir", "TEXT NOT NULL DEFAULT ''"),
        ColumnMigration("notebooks", "active_source_sha256", "TEXT NOT NULL DEFAULT ''"),
        ColumnMigration("notebooks", "origin", "TEXT NOT NULL DEFAULT 'local'"),
        ColumnMigration("notebooks", "external_notebook_id", "TEXT NOT NULL DEFAULT ''"),
        ColumnMigration("notebooks", "external_synced_at", "INTEGER NOT NULL DEFAULT 0"),
        ColumnMigration("notebooks", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
        ColumnMigration("sources", "kind", "TEXT NOT NULL DEFAULT 'pdf'"),
        ColumnMigration("sources", "origin", "TEXT NOT NULL DEFAULT 'local'"),
        ColumnMigration("sources", "external_source_id", "TEXT NOT NULL DEFAULT ''"),
        ColumnMigration("sources", "external_url", "TEXT NOT NULL DEFAULT ''"),
        ColumnMigration("sources", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
    )

    /** The version of a database that [ensureUpToDate] would convert, or null when it is empty or up to date. */
    fun olderVersion(db: SqlDb): Int? {
        val items = db.columnsOf("items")
        return when {
            db.columnsOf("sections").isNotEmpty() -> 1
            "note_id" in items -> 2
            items.isNotEmpty() && "notebook_id" !in items -> 3
            else -> null
        }
    }

    /**
     * Creates the tables, or brings a database of any older version up to date. Safe to run on every
     * start. Run it in a transaction: when it throws, the old database must stay as it was.
     */
    fun ensureUpToDate(db: SqlDb): MigrationReport? {
        val older = olderVersion(db)
        when (older) {
            1 -> SchemaV1.setAside(db)
            2 -> SchemaV2.setAside(db)
            3 -> SchemaV3.setAside(db)
        }
        ALL_DDL.forEach { db.exec(it) }
        for (type in ItemType.entries) {
            db.exec("INSERT OR IGNORE INTO item_types(name) VALUES (?)", type.dbValue)
        }
        addColumns(db, ADDITIVE_COLUMNS)
        return when (older) {
            1 -> SchemaV1.moveIn(db)
            2 -> SchemaV2.moveIn(db)
            3 -> SchemaV3.moveIn(db)
            else -> null
        }
    }

    internal fun addColumns(db: SqlDb, migrations: List<ColumnMigration>) {
        for ((table, columns) in migrations.groupBy { it.table }) {
            val present = db.columnsOf(table)
            if (present.isEmpty()) continue
            for (c in columns) {
                if (c.column !in present) db.exec("ALTER TABLE $table ADD COLUMN ${c.column} ${c.definition}")
            }
        }
    }

    private val CompactJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val PointsListSerializer = ListSerializer(WbPoint.serializer())

    fun wbToolToDb(tool: WbTool): String = when (tool) {
        WbTool.PEN -> "pen"
        WbTool.HIGHLIGHTER -> "highlighter"
        WbTool.ERASER -> "eraser"
        WbTool.LINE -> "line"
        WbTool.ARROW -> "arrow"
        WbTool.RECT -> "rect"
        WbTool.CIRCLE -> "circle"
    }

    fun wbToolFromDb(raw: String): WbTool = when (raw) {
        "pen" -> WbTool.PEN
        "highlighter" -> WbTool.HIGHLIGHTER
        "eraser" -> WbTool.ERASER
        "line" -> WbTool.LINE
        "arrow" -> WbTool.ARROW
        "rect" -> WbTool.RECT
        "circle" -> WbTool.CIRCLE
        else -> error("Unknown ink tool in SQLite: '$raw'")
    }

    fun paperTemplateToDb(template: WbPaperTemplate): String = when (template) {
        WbPaperTemplate.BLANK -> "blank"
        WbPaperTemplate.DOTS -> "dots"
        WbPaperTemplate.GRID -> "grid"
        WbPaperTemplate.RULED -> "ruled"
        WbPaperTemplate.AXES -> "axes"
    }

    fun paperTemplateFromDb(raw: String): WbPaperTemplate = when (raw) {
        "blank" -> WbPaperTemplate.BLANK
        "dots" -> WbPaperTemplate.DOTS
        "grid" -> WbPaperTemplate.GRID
        "ruled" -> WbPaperTemplate.RULED
        "axes" -> WbPaperTemplate.AXES
        else -> error("Unknown paper template in SQLite: '$raw'")
    }

    fun strokeToDbPayload(
        stroke: WbStroke,
        pointsEncoder: (List<WbPoint>) -> ByteArray? = ::encodeWbPointsToBytes,
    ): StrokeDbPayload {
        val isFreehand = stroke.tool == WbTool.PEN || stroke.tool == WbTool.HIGHLIGHTER
        if (isFreehand) {
            val encoded = stroke.encodedInputs
            if (encoded != null) {
                return StrokeDbPayload(
                    inputsBlob = Base64.decode(encoded),
                    shapePointsJson = null,
                )
            }
            if (stroke.points.isNotEmpty()) {
                val blob = pointsEncoder(stroke.points)
                if (blob != null) {
                    return StrokeDbPayload(inputsBlob = blob, shapePointsJson = null)
                }
                return StrokeDbPayload(
                    inputsBlob = null,
                    shapePointsJson = CompactJson.encodeToString(PointsListSerializer, stroke.points),
                )
            }
            return StrokeDbPayload(inputsBlob = null, shapePointsJson = null)
        }
        return StrokeDbPayload(
            inputsBlob = null,
            shapePointsJson = CompactJson.encodeToString(PointsListSerializer, stroke.points),
        )
    }

    fun dbRowToWbStroke(
        id: String,
        toolRaw: String,
        color: String,
        size: Float,
        inputsBlob: ByteArray?,
        shapePointsJson: String?,
    ): WbStroke {
        val tool = wbToolFromDb(toolRaw)
        if (inputsBlob != null && inputsBlob.isNotEmpty()) {
            return WbStroke(
                id = id,
                color = color,
                size = size,
                tool = tool,
                points = emptyList(),
                encodedInputs = Base64.encode(inputsBlob),
            )
        }
        val pts = if (shapePointsJson.isNullOrBlank()) {
            emptyList()
        } else {
            CompactJson.decodeFromString(PointsListSerializer, shapePointsJson)
        }
        return WbStroke(
            id = id,
            color = color,
            size = size,
            tool = tool,
            points = pts,
            encodedInputs = null,
        )
    }

    fun encodeRecentPages(pages: List<Int>): String = pages.joinToString(",")

    fun decodeRecentPages(raw: String): List<Int> =
        raw.split(",").mapNotNull { it.trim().toIntOrNull() }
}
