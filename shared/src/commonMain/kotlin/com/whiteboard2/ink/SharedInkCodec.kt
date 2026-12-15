package com.whiteboard2.ink

import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.ink.brush.Brush
import androidx.ink.brush.BrushFamily
import androidx.ink.brush.InputToolType
import androidx.ink.brush.SelfOverlap
import androidx.ink.brush.StockBrushes
import androidx.ink.geometry.AffineTransform
import androidx.ink.geometry.Intersection.intersects
import androidx.ink.geometry.MutableParallelogram
import androidx.ink.geometry.MutableSegment
import androidx.ink.geometry.MutableVec
import androidx.ink.geometry.PartitionedMesh
import androidx.ink.storage.decode
import androidx.ink.storage.encode
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import androidx.ink.strokes.StrokeInputBatch
import com.whiteboard2.model.HIGHLIGHTER_ALPHA
import com.whiteboard2.model.HIGHLIGHTER_WIDTH_MULTIPLIER
import com.whiteboard2.model.PEN_WIDTH_MULTIPLIER
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.model.resolveStrokeColorArgb
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.min

private const val SYNTHETIC_POINT_STEP_MS = 8L
private const val MIN_BRUSH_SIZE = 1f
private const val DEFAULT_BRUSH_EPSILON = 0.1f
private const val MAX_TILT_RADIANS = (PI / 2.0).toFloat()
private const val MAX_ORIENTATION_RADIANS = (PI * 2.0).toFloat()

private val penBrushFamily: BrushFamily = StockBrushes.pressurePen()
private val highlighterBrushFamily: BrushFamily =
    StockBrushes.highlighter(selfOverlap = SelfOverlap.DISCARD)

fun isFreehandTool(tool: WbTool): Boolean =
    tool == WbTool.PEN || tool == WbTool.HIGHLIGHTER

fun resolveWbBrushColorArgb(
    tool: WbTool,
    colorHex: String,
    isLightSurface: Boolean,
    defaultInkArgb: Int? = null,
): Int {
    val base = resolveStrokeColorArgb(colorHex, isLightSurface, defaultInkArgb)
    return if (tool == WbTool.HIGHLIGHTER) {
        (base and 0x00FFFFFF) or (HIGHLIGHTER_ALPHA shl 24)
    } else {
        base
    }
}

fun createWbBrush(
    tool: WbTool,
    colorHex: String,
    size: Float,
    isLightSurface: Boolean,
    defaultInkArgb: Int? = null,
): Brush {
    val argb = resolveWbBrushColorArgb(tool, colorHex, isLightSurface, defaultInkArgb)
    val family = if (tool == WbTool.HIGHLIGHTER) highlighterBrushFamily else penBrushFamily
    val rawSize = when (tool) {
        WbTool.HIGHLIGHTER -> size * HIGHLIGHTER_WIDTH_MULTIPLIER
        WbTool.PEN -> size * PEN_WIDTH_MULTIPLIER
        else -> size
    }
    val brushSize = rawSize.coerceAtLeast(MIN_BRUSH_SIZE)
    val epsilon = min(DEFAULT_BRUSH_EPSILON, brushSize * 0.5f)
    return Brush.createWithColorIntArgb(
        family = family,
        colorIntArgb = argb,
        size = brushSize,
        epsilon = epsilon,
    )
}

fun recolorWbInkStroke(
    stroke: Stroke,
    tool: WbTool,
    colorHex: String,
    isLightSurface: Boolean,
    defaultInkArgb: Int? = null,
): Stroke {
    val targetArgb = resolveWbBrushColorArgb(tool, colorHex, isLightSurface, defaultInkArgb)
    if (stroke.brush.colorIntArgb == targetArgb) return stroke
    return stroke.copy(stroke.brush.copyWithColorIntArgb(targetArgb))
}

fun encodeInputsToBytes(inputs: StrokeInputBatch): ByteArray {
    val out = ByteArrayOutputStream()
    inputs.encode(out)
    return out.toByteArray()
}

fun decodeInputsFromBytes(bytes: ByteArray): StrokeInputBatch =
    StrokeInputBatch.decode(ByteArrayInputStream(bytes))

fun encodeInputsBase64(inputs: StrokeInputBatch): String =
    Base64.encode(encodeInputsToBytes(inputs))

fun decodeInputsBase64(encoded: String): StrokeInputBatch =
    decodeInputsFromBytes(Base64.decode(encoded))

fun encodeWbPointsToBytes(points: List<WbPoint>, coordScale: Float = 1f): ByteArray? {
    val batch = buildStrokeInputBatch(points, coordScale) ?: return null
    return encodeInputsToBytes(batch)
}

private fun scaleStrokeInputBatch(
    inputs: StrokeInputBatch,
    coordScale: Float,
): StrokeInputBatch {
    val scaled = MutableStrokeInputBatch()
    val scratch = StrokeInput()
    val hasUnitLength = inputs.hasStrokeUnitLength()
    for (i in 0 until inputs.size) {
        inputs.populate(i, scratch)
        val strokeUnitLengthCm = if (hasUnitLength) {
            scratch.strokeUnitLengthCm / coordScale
        } else {
            StrokeInput.NO_STROKE_UNIT_LENGTH
        }
        scaled.add(
            type = scratch.toolType,
            x = scratch.x * coordScale,
            y = scratch.y * coordScale,
            elapsedTimeMillis = scratch.elapsedTimeMillis,
            strokeUnitLengthCm = strokeUnitLengthCm,
            pressure = if (scratch.hasPressure) scratch.pressure else StrokeInput.NO_PRESSURE,
            tiltRadians = if (scratch.hasTilt) scratch.tiltRadians else StrokeInput.NO_TILT,
            orientationRadians = if (scratch.hasOrientation) scratch.orientationRadians else StrokeInput.NO_ORIENTATION,
        )
    }
    return scaled
}

fun buildWbInkStroke(
    stroke: WbStroke,
    isLightSurface: Boolean,
    defaultInkArgb: Int? = null,
    coordScale: Float = 1f,
): Stroke? {
    val encoded = stroke.encodedInputs
    val batch = if (encoded != null) {
        val decoded = decodeInputsBase64(encoded)
        if (decoded.isEmpty()) return null
        if (coordScale == 1f) decoded else scaleStrokeInputBatch(decoded, coordScale)
    } else {
        buildStrokeInputBatch(stroke.points, coordScale) ?: return null
    }
    val brush = createWbBrush(
        tool = stroke.tool,
        colorHex = stroke.color,
        size = stroke.size,
        isLightSurface = isLightSurface,
        defaultInkArgb = defaultInkArgb,
    )
    return Stroke(brush, batch)
}

fun buildStrokeInputBatch(
    points: List<WbPoint>,
    coordScale: Float = 1f,
): StrokeInputBatch? {
    if (points.isEmpty()) return null

    var allHaveTilt = true
    var allHaveOrientation = true
    var validPointCount = 0
    for (i in 0 until points.size) {
        val pt = points[i]
        if (!pt.x.isFinite() || !pt.y.isFinite()) continue
        validPointCount += 1
        if (!pt.tiltRadians.isFinite() || pt.tiltRadians < 0f || pt.tiltRadians > MAX_TILT_RADIANS) {
            allHaveTilt = false
        }
        if (!pt.orientationRadians.isFinite() ||
            pt.orientationRadians < 0f ||
            pt.orientationRadians >= MAX_ORIENTATION_RADIANS
        ) {
            allHaveOrientation = false
        }
    }
    if (validPointCount == 0) return null

    val batch = MutableStrokeInputBatch()
    var hasPrev = false
    var lastX = 0f
    var lastY = 0f
    var lastT = 0L

    for (i in 0 until points.size) {
        val pt = points[i]
        if (!pt.x.isFinite() || !pt.y.isFinite()) continue

        val x = pt.x * coordScale
        val y = pt.y * coordScale
        if (!x.isFinite() || !y.isFinite()) continue

        val t = if (pt.elapsedTimeMillis >= 0L) {
            if (hasPrev) max(pt.elapsedTimeMillis, lastT) else pt.elapsedTimeMillis
        } else {
            if (hasPrev) lastT + SYNTHETIC_POINT_STEP_MS else 0L
        }

        if (hasPrev && x == lastX && y == lastY && t == lastT) continue

        val pressure = if (pt.pressure.isFinite()) pt.pressure.coerceIn(0f, 1f) else 0.5f
        val tilt = if (allHaveTilt) pt.tiltRadians else StrokeInput.NO_TILT
        val orientation = if (allHaveOrientation) pt.orientationRadians else StrokeInput.NO_ORIENTATION

        batch.add(
            type = InputToolType.STYLUS,
            x = x,
            y = y,
            elapsedTimeMillis = t,
            pressure = pressure,
            tiltRadians = tilt,
            orientationRadians = orientation,
        )
        hasPrev = true
        lastX = x
        lastY = y
        lastT = t
    }

    return if (batch.isEmpty()) null else batch
}

fun extractWbPoints(stroke: Stroke): List<WbPoint> {
    val inputs = stroke.inputs
    val count = inputs.size
    val result = ArrayList<WbPoint>(count)
    val scratch = StrokeInput()
    for (i in 0 until count) {
        inputs.populate(i, scratch)
        result.add(
            WbPoint(
                x = scratch.x,
                y = scratch.y,
                pressure = if (scratch.hasPressure) scratch.pressure else 0.5f,
                elapsedTimeMillis = scratch.elapsedTimeMillis,
                tiltRadians = if (scratch.hasTilt) scratch.tiltRadians else -1f,
                orientationRadians = if (scratch.hasOrientation) scratch.orientationRadians else -1f,
            ),
        )
    }
    return result
}

fun PartitionedMesh.toComposePaths(): List<Path> {
    val out = MutableVec()
    return List(getRenderGroupCount()) { g ->
        Path().apply {
            fillType = PathFillType.NonZero
            for (o in 0 until getOutlineCount(g)) {
                val n = getOutlineVertexCount(g, o)
                if (n < 3) continue
                populateOutlinePosition(g, o, 0, out)
                moveTo(out.x, out.y)
                for (v in 1 until n) {
                    populateOutlinePosition(g, o, v, out)
                    lineTo(out.x, out.y)
                }
                close()
            }
        }
    }
}

fun strokeIntersectsEraserSegment(
    stroke: Stroke,
    x0: Float,
    y0: Float,
    x1: Float,
    y1: Float,
    eraserRadius: Float,
    scratchSegment: MutableSegment = MutableSegment(),
    scratchEraser: MutableParallelogram = MutableParallelogram(),
): Boolean {
    scratchSegment.start.x = x0
    scratchSegment.start.y = y0
    scratchSegment.end.x = x1
    scratchSegment.end.y = y1
    scratchEraser.populateFromSegmentAndPadding(scratchSegment, eraserRadius)
    return stroke.shape.intersects(scratchEraser, AffineTransform.IDENTITY)
}
