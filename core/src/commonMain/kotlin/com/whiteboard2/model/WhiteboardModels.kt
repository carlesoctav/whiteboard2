package com.whiteboard2.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val PORTRAIT_SHEET_WIDTH = 860f
const val DEFAULT_PORTRAIT_SHEET_HEIGHT = 1216f
const val PEN_WIDTH_MULTIPLIER = 0.45f
const val HIGHLIGHTER_WIDTH_MULTIPLIER = 2.8f
const val HIGHLIGHTER_ALPHA = 0x55

const val DEFAULT_NOTEBOOK_ID = "nb-general"
const val DEFAULT_NOTEBOOK_NAME = "General"
const val DEFAULT_NOTEBOOK_COLOR = "#E85D75"
const val DEFAULT_SECTION_ID = "sec-quick-notes"
const val DEFAULT_SECTION_NAME = "Quick Notes"

val NOTEBOOK_ACCENT_COLORS: List<String> = listOf(
    "#E85D75",
    "#7AA2CC",
    "#34D399",
    "#F0C966",
    "#B794F4",
    "#F97316",
)

val WhiteboardJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Serializable
enum class WbTool(val label: String) {
    @SerialName("pen")
    PEN("Pen"),

    @SerialName("highlighter")
    HIGHLIGHTER("Highlighter"),

    @SerialName("eraser")
    ERASER("Eraser"),

    @SerialName("line")
    LINE("Line"),

    @SerialName("arrow")
    ARROW("Arrow"),

    @SerialName("rect")
    RECT("Rect"),

    @SerialName("circle")
    CIRCLE("Circle"),
}

/** Paper for the first page of a new section. Later pages copy the page they are added from. */
val DEFAULT_PAPER_TEMPLATE: WbPaperTemplate get() = WbPaperTemplate.RULED

@Serializable
enum class WbPaperTemplate(val label: String) {
    @SerialName("blank")
    BLANK("Blank"),

    @SerialName("dots")
    DOTS("Dots"),

    @SerialName("grid")
    GRID("Grid"),

    @SerialName("ruled")
    RULED("Ruled"),

    @SerialName("axes")
    AXES("Axes");

    fun next(): WbPaperTemplate = when (this) {
        DOTS -> GRID
        GRID -> RULED
        RULED -> AXES
        AXES -> BLANK
        BLANK -> DOTS
    }
}

@Serializable
data class WbPoint(
    val x: Float,
    val y: Float,
    val pressure: Float = 0.5f,
    val elapsedTimeMillis: Long = -1L,
    val tiltRadians: Float = -1f,
    val orientationRadians: Float = -1f,
)

@Serializable
data class WbStroke(
    val id: String,
    val color: String,
    val size: Float,
    val tool: WbTool = WbTool.PEN,
    val points: List<WbPoint> = emptyList(),
    val encodedInputs: String? = null,
)

@Serializable
data class WbImage(
    val id: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    @SerialName("png_base64")
    val pngBase64: String,
    @SerialName("image_sha256")
    val imageSha256: String = "",
)

@Serializable
data class WbPage(
    val id: String = "page-1",
    val background: WbPaperTemplate = WbPaperTemplate.DOTS,
    val strokes: List<WbStroke> = emptyList(),
    val images: List<WbImage> = emptyList(),
    /** The course problem this page answers: a problem id, "example:<step id>", or blank for an ordinary page. */
    @SerialName("problem_id")
    val problemId: String = "",
    /** Which attempt at that problem, from 1. Pages with the same problem and scratch are one attempt. 0 when ordinary. */
    val scratch: Int = 0,
)

@Serializable
data class WbDocument(
    val version: Int = 2,
    val activePage: Int = 0,
    val pages: List<WbPage> = listOf(WbPage()),
    val canvasWidth: Float = PORTRAIT_SHEET_WIDTH,
    val canvasHeight: Float = DEFAULT_PORTRAIT_SHEET_HEIGHT,
) {
    fun toJson(): String = WhiteboardJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(raw: String): WbDocument = WhiteboardJson.decodeFromString(serializer(), raw)
    }
}

@Serializable
data class SectionMeta(
    val id: String,
    @SerialName("notebook_id")
    val notebookId: String,
    val name: String,
    @SerialName("page_count")
    val pageCount: Int = 1,
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
    /** "chapter", "quiz" or "review" for a course note, blank for an ordinary one. See [NoteTag]. */
    val tag: String = "",
    /** The `external_source_id` of the course chapter this note belongs to. */
    @SerialName("course_ref")
    val courseRef: String = "",
)

object NoteTag {
    const val CHAPTER = "chapter"
    const val QUIZ = "quiz"
    const val REVIEW = "review"
}

@Serializable
data class Source(
    val sha256: String,
    val name: String,
    val kind: String = "pdf",
    @SerialName("page_count")
    val pageCount: Int = 0,
    @SerialName("last_page")
    val lastPage: Int = 0,
    @SerialName("recent_pages")
    val recentPages: List<Int> = emptyList(),
    @SerialName("sort_order")
    val sortOrder: Int = 0,
    val origin: String = "local",
    @SerialName("external_source_id")
    val externalSourceId: String = "",
    @SerialName("external_url")
    val externalUrl: String = "",
)

@Serializable
data class Notebook(
    val id: String,
    val name: String,
    val color: String = DEFAULT_NOTEBOOK_COLOR,
    @SerialName("updated_at")
    val updatedAt: Long = 0L,
    val sections: List<SectionMeta> = emptyList(),
    @SerialName("work_dir")
    val workDir: String = "",
    val sources: List<Source> = emptyList(),
    @SerialName("active_source_sha256")
    val activeSourceSha256: String = "",
    val origin: String = "local",
    @SerialName("external_notebook_id")
    val externalNotebookId: String = "",
    @SerialName("external_synced_at")
    val externalSyncedAt: Long = 0L,
) {
    /** Sources that open in the PDF reader. The rest are course chapters and check results. */
    val pdfSources: List<Source>
        get() = sources.filter { it.kind == "pdf" }

    val activeSource: Source?
        get() = pdfSources.firstOrNull { it.sha256 == activeSourceSha256 } ?: pdfSources.firstOrNull()
}

@Serializable
data class NotebookManifest(
    val notebooks: List<Notebook> = emptyList(),
    @SerialName("active_notebook_id")
    val activeNotebookId: String = "",
    @SerialName("active_section_id")
    val activeSectionId: String = "",
)

@Serializable
enum class NotebookSource(val dbValue: String, val label: String) {
    @SerialName("local")
    LOCAL("local", "Local"),

    @SerialName("android")
    ANDROID("android", "Android"),
}

data class InkSwatch(
    val name: String,
    val darkHex: String,
    val lightHex: String,
    val darkArgb: Int,
    val lightArgb: Int,
) {
    fun hexFor(isLight: Boolean): String = if (isLight) lightHex else darkHex
    fun argbFor(isLight: Boolean): Int = if (isLight) lightArgb else darkArgb
}

val INK_PALETTE: List<InkSwatch> = listOf(
    InkSwatch("Ink", "#eceef2", "#1a1a2e", 0xFFECEEF2.toInt(), 0xFF1A1A2E.toInt()),
    InkSwatch("Crimson", "#e85d75", "#a51c30", 0xFFE85D75.toInt(), 0xFFA51C30.toInt()),
    InkSwatch("Steel Blue", "#7aa2cc", "#1f407a", 0xFF7AA2CC.toInt(), 0xFF1F407A.toInt()),
    InkSwatch("Teal", "#34d399", "#0f6b59", 0xFF34D399.toInt(), 0xFF0F6B59.toInt()),
    InkSwatch("Amber", "#f0c966", "#b8860b", 0xFFF0C966.toInt(), 0xFFB8860B.toInt()),
    InkSwatch("Violet", "#b794f4", "#6b46c1", 0xFFB794F4.toInt(), 0xFF6B46C1.toInt()),
)

data class InkSizePreset(val label: String, val size: Float)

val INK_SIZES: List<InkSizePreset> = listOf(
    InkSizePreset("S", 3.0f),
    InkSizePreset("M", 6.0f),
    InkSizePreset("L", 11.0f),
)

fun resolveStrokeColorArgb(
    hex: String,
    isLightSurface: Boolean,
    defaultInkArgb: Int? = null,
): Int {
    val norm = hex.trim().lowercase()
    val fallbackInk = defaultInkArgb ?: if (isLightSurface) 0xFF1A1A2E.toInt() else 0xFFECEEF2.toInt()
    if (norm == "#f1f5f9" || norm == "#eceef2" || norm == "#1a1a2e") {
        return fallbackInk
    }
    for (i in 1 until INK_PALETTE.size) {
        val swatch = INK_PALETTE[i]
        if (swatch.darkHex == norm || swatch.lightHex == norm) {
            return swatch.argbFor(isLightSurface)
        }
    }
    val digits = norm.removePrefix("#")
    val parsed = when (digits.length) {
        6 -> digits.toIntOrNull(16)?.let { (0xFF shl 24) or it }
        8 -> digits.toLongOrNull(16)?.let { rgba ->
            val r = ((rgba shr 24) and 0xFF).toInt()
            val g = ((rgba shr 16) and 0xFF).toInt()
            val b = ((rgba shr 8) and 0xFF).toInt()
            val a = (rgba and 0xFF).toInt()
            (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        else -> null
    }
    return parsed ?: fallbackInk
}
