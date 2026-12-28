package com.whiteboard2.db

import com.whiteboard2.ink.encodeWbPointsToBytes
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
    const val DB_VERSION = 1
    const val SOURCE_LOCAL = "local"
    const val SOURCE_ANDROID = "android"

    const val META_ACTIVE_NOTEBOOK_ID = "active_notebook_id"
    const val META_ACTIVE_SECTION_ID = "active_section_id"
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

    const val CREATE_SECTIONS = """
        CREATE TABLE IF NOT EXISTS sections (
            source TEXT NOT NULL DEFAULT 'local',
            id TEXT NOT NULL,
            notebook_id TEXT NOT NULL,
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

    const val CREATE_PAGES = """
        CREATE TABLE IF NOT EXISTS pages (
            source TEXT NOT NULL DEFAULT 'local',
            section_id TEXT NOT NULL,
            page_index INTEGER NOT NULL,
            id TEXT NOT NULL,
            background TEXT NOT NULL DEFAULT 'dots',
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, section_id, page_index),
            FOREIGN KEY (source, section_id) REFERENCES sections(source, id) ON DELETE CASCADE
        )
    """

    const val CREATE_STROKES = """
        CREATE TABLE IF NOT EXISTS strokes (
            source TEXT NOT NULL DEFAULT 'local',
            section_id TEXT NOT NULL,
            page_id TEXT NOT NULL,
            id TEXT NOT NULL,
            z_order INTEGER NOT NULL,
            tool TEXT NOT NULL,
            color TEXT NOT NULL,
            size REAL NOT NULL,
            inputs_blob BLOB,
            shape_points_json TEXT,
            deleted_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source, section_id, id)
        )
    """

    const val CREATE_IDX_STROKES_PAGE = """
        CREATE INDEX IF NOT EXISTS idx_strokes_page
            ON strokes(source, section_id, page_id, z_order)
    """

    const val CREATE_PAGE_IMAGES = """
        CREATE TABLE IF NOT EXISTS page_images (
            source TEXT NOT NULL DEFAULT 'local',
            section_id TEXT NOT NULL,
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
            PRIMARY KEY (source, section_id, id)
        )
    """

    const val CREATE_IDX_PAGE_IMAGES_PAGE = """
        CREATE INDEX IF NOT EXISTS idx_page_images_page
            ON page_images(source, section_id, page_id, z_order)
    """

    const val CREATE_APP_META = """
        CREATE TABLE IF NOT EXISTS app_meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        )
    """

    const val CREATE_CALC_DOCUMENTS = """
        CREATE TABLE IF NOT EXISTS calc_documents (
            notebook_id TEXT NOT NULL,
            section_id TEXT NOT NULL,
            doc_json TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (notebook_id, section_id)
        )
    """

    /** Copies of calc documents that could not be read, kept because the next save replaces the original row. */
    const val CREATE_CALC_DOCUMENTS_UNREADABLE = """
        CREATE TABLE IF NOT EXISTS calc_documents_unreadable (
            notebook_id TEXT NOT NULL,
            section_id TEXT NOT NULL,
            doc_json TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (notebook_id, section_id, updated_at)
        )
    """

    /** Arguments: notebook id, section id. */
    const val KEEP_UNREADABLE_CALC_DOCUMENT = """
        INSERT OR IGNORE INTO calc_documents_unreadable (notebook_id, section_id, doc_json, updated_at)
            SELECT notebook_id, section_id, doc_json, updated_at FROM calc_documents
            WHERE notebook_id = ? AND section_id = ?
    """

    val ALL_DDL: List<String> = listOf(
        CREATE_NOTEBOOKS,
        CREATE_SOURCES,
        CREATE_IDX_SOURCES,
        CREATE_SECTIONS,
        CREATE_PAGES,
        CREATE_STROKES,
        CREATE_IDX_STROKES_PAGE,
        CREATE_PAGE_IMAGES,
        CREATE_IDX_PAGE_IMAGES_PAGE,
        CREATE_APP_META,
        CREATE_CALC_DOCUMENTS,
        CREATE_CALC_DOCUMENTS_UNREADABLE,
    )

    val ADDITIVE_COLUMNS: List<ColumnMigration> = listOf(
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
        ColumnMigration("sections", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
        ColumnMigration("pages", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
        ColumnMigration("strokes", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
        ColumnMigration("page_images", "image_sha256", "TEXT NOT NULL DEFAULT ''"),
        ColumnMigration("page_images", "deleted_at", "INTEGER NOT NULL DEFAULT 0"),
    )

    fun ensureSchemaUpToDate(
        tableColumns: (table: String) -> Set<String>,
        execSql: (sql: String) -> Unit,
    ) {
        ALL_DDL.forEach(execSql)
        val cached = HashMap<String, Set<String>>()
        for (mig in ADDITIVE_COLUMNS) {
            val cols = cached.getOrPut(mig.table) { tableColumns(mig.table) }
            if (mig.column !in cols) {
                execSql("ALTER TABLE ${mig.table} ADD COLUMN ${mig.column} ${mig.definition}")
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
