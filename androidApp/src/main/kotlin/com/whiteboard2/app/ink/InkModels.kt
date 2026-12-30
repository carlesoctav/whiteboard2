package com.whiteboard2.app.ink

import com.whiteboard2.model.newPageId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val PORTRAIT_SHEET_WIDTH = 860f
const val DEFAULT_PORTRAIT_SHEET_HEIGHT = 1216f

val InkJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Serializable
data class InkPoint(
    val x: Float,
    val y: Float,
    val pressure: Float = 0.5f,
    val elapsedTimeMillis: Long = -1L,
    val tiltRadians: Float = -1f,
    val orientationRadians: Float = -1f,
)

@Serializable
enum class InkTool(val label: String) {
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

@Serializable
enum class PaperTemplate(val label: String) {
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

    fun next(): PaperTemplate = when (this) {
        DOTS -> GRID
        GRID -> RULED
        RULED -> AXES
        AXES -> BLANK
        BLANK -> DOTS
    }
}

@Serializable
data class InkStroke(
    val id: String,
    val color: String,
    val size: Float,
    val tool: InkTool = InkTool.PEN,
    val points: List<InkPoint> = emptyList(),
    val encodedInputs: String? = null,
)

@Serializable
data class InkImage(
    val id: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val pngBytes: ByteArray,
)

/** A page as the canvas names it: ink is saved by [id], the desktop counts pages by [index]. */
data class PageRef(val id: String, val index: Int)

@Serializable
data class InkPage(
    val strokes: List<InkStroke> = emptyList(),
    val id: String = newPageId(),
    val background: PaperTemplate = PaperTemplate.DOTS,
    val images: List<InkImage> = emptyList(),
)

@Serializable
data class InkDocument(
    val version: Int = 2,
    val activePage: Int = 0,
    val pages: List<InkPage> = listOf(InkPage()),
    val canvasWidth: Float = PORTRAIT_SHEET_WIDTH,
    val canvasHeight: Float = DEFAULT_PORTRAIT_SHEET_HEIGHT,
) {
    fun toJson(): String = InkJson.encodeToString(serializer(), this)

    companion object {
        fun fromJson(raw: String): InkDocument = InkJson.decodeFromString(serializer(), raw)
    }
}

// ---------------------------------------------------------------------------
// Adaptive Ink Palette & Sizes (1:1 parity with yavcc-gpui / mathforge-gpui)
// ---------------------------------------------------------------------------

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

/**
 * Resolve any `#RRGGBB` or `#RRGGBBAA` hex color with automatic dark/light surface ink adaptation.
 * When [defaultInkArgb] is provided, default ink swatch strokes map to it directly.
 */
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
