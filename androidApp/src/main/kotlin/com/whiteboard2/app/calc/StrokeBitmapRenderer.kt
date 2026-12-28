package com.whiteboard2.app.calc

import androidx.ink.storage.decode
import androidx.ink.strokes.StrokeInput
import androidx.ink.strokes.StrokeInputBatch
import com.whiteboard2.model.PEN_WIDTH_MULTIPLIER
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import java.io.ByteArrayInputStream
import java.util.Base64
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class RgbImage(
    val width: Int,
    val height: Int,
    val rgb: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "Invalid image dimensions: ${width}x$height" }
        require(rgb.size == width * height * 3) {
            "Expected ${width * height * 3} RGB bytes, got ${rgb.size}"
        }
    }
}

object StrokeBitmapRenderer {
    /** Size of the short side, unless that makes the long side exceed [MAX_LONG_SIDE]. */
    const val SHORT_SIDE = 384
    const val MAX_LONG_SIDE = 1536

    // The model stretches every image to a square. These keep single characters from being blown up
    // and long formulas from being flattened. Chosen by comparing recognition of synthetic formulas.
    private const val PADDING_PER_LENGTH = 0.14f
    private const val PADDING_PER_HEIGHT = 0.5f
    private const val MIN_ASPECT_RATIO = 1.6f
    private const val MIN_RADIUS_PER_SHORT_SIDE = 0.016f

    fun renderToRgb(strokes: List<WbStroke>): RgbImage {
        val polylines = extractPolylines(strokes)
        require(polylines.isNotEmpty()) { "Cannot render empty stroke list" }

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (line in polylines) {
            val halfW = line.strokeWidth * 0.5f
            for (i in line.xs.indices) {
                val x = line.xs[i]
                val y = line.ys[i]
                if (x - halfW < minX) minX = x - halfW
                if (x + halfW > maxX) maxX = x + halfW
                if (y - halfW < minY) minY = y - halfW
                if (y + halfW > maxY) maxY = y + halfW
            }
        }

        val rawW = max(maxX - minX, 36f)
        val rawH = max(maxY - minY, 36f)
        val pad = max(max(rawW, rawH) * PADDING_PER_LENGTH, rawH * PADDING_PER_HEIGHT)
        val srcH = rawH + pad * 2f
        val srcW = max(rawW + pad * 2f, srcH * MIN_ASPECT_RATIO)

        val scale = min(SHORT_SIDE / min(srcW, srcH), MAX_LONG_SIDE / max(srcW, srcH))
        val width = (srcW * scale).roundToInt()
        val height = (srcH * scale).roundToInt()
        val minRadius = min(width, height) * MIN_RADIUS_PER_SHORT_SIDE

        val centerX = (minX + maxX) * 0.5f
        val centerY = (minY + maxY) * 0.5f
        val offsetX = width * 0.5f - centerX * scale
        val offsetY = height * 0.5f - centerY * scale

        val gray = FloatArray(width * height) { 1f }
        for (line in polylines) {
            val radius = (line.strokeWidth * scale * 0.55f).coerceIn(minRadius, 6.2f)
            val n = line.xs.size
            if (n == 1) {
                rasterizeCapsule(
                    gray = gray,
                    width = width,
                    height = height,
                    x0 = line.xs[0] * scale + offsetX,
                    y0 = line.ys[0] * scale + offsetY,
                    x1 = line.xs[0] * scale + offsetX,
                    y1 = line.ys[0] * scale + offsetY,
                    radius = radius,
                )
            } else {
                for (i in 0 until n - 1) {
                    rasterizeCapsule(
                        gray = gray,
                        width = width,
                        height = height,
                        x0 = line.xs[i] * scale + offsetX,
                        y0 = line.ys[i] * scale + offsetY,
                        x1 = line.xs[i + 1] * scale + offsetX,
                        y1 = line.ys[i + 1] * scale + offsetY,
                        radius = radius,
                    )
                }
            }
        }

        val rgb = ByteArray(width * height * 3)
        for (i in gray.indices) {
            val v = (gray[i].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
            val idx = i * 3
            rgb[idx] = v
            rgb[idx + 1] = v
            rgb[idx + 2] = v
        }
        return RgbImage(width, height, rgb)
    }

    private class Polyline(
        val xs: FloatArray,
        val ys: FloatArray,
        val strokeWidth: Float,
    )

    private fun extractPolylines(strokes: List<WbStroke>): List<Polyline> {
        val result = ArrayList<Polyline>(strokes.size)
        for (stroke in strokes) {
            if (stroke.tool == WbTool.ERASER) continue
            val strokeWidth = max(2f, stroke.size * PEN_WIDTH_MULTIPLIER)
            if (stroke.points.isNotEmpty()) {
                val pts = stroke.points
                val xs = FloatArray(pts.size)
                val ys = FloatArray(pts.size)
                for (i in pts.indices) {
                    xs[i] = pts[i].x
                    ys[i] = pts[i].y
                }
                result.add(Polyline(xs, ys, strokeWidth))
            } else if (stroke.encodedInputs != null) {
                val bytes = Base64.getDecoder().decode(stroke.encodedInputs)
                val batch = StrokeInputBatch.decode(ByteArrayInputStream(bytes))
                if (batch.isEmpty()) continue
                val scratch = StrokeInput()
                val xs = FloatArray(batch.size)
                val ys = FloatArray(batch.size)
                for (i in 0 until batch.size) {
                    batch.populate(i, scratch)
                    xs[i] = scratch.x
                    ys[i] = scratch.y
                }
                result.add(Polyline(xs, ys, strokeWidth))
            }
        }
        return result
    }

    private fun rasterizeCapsule(
        gray: FloatArray,
        width: Int,
        height: Int,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        radius: Float,
    ) {
        val margin = radius + 1.5f
        val minPx = max(0, floor(min(x0, x1) - margin).toInt())
        val maxPx = min(width - 1, ceil(max(x0, x1) + margin).toInt())
        val minPy = max(0, floor(min(y0, y1) - margin).toInt())
        val maxPy = min(height - 1, ceil(max(y0, y1) + margin).toInt())

        val dx = x1 - x0
        val dy = y1 - y0
        val lenSq = dx * dx + dy * dy

        for (py in minPy..maxPy) {
            val cy = py + 0.5f
            val rowOffset = py * width
            for (px in minPx..maxPx) {
                val cx = px + 0.5f
                val dist = if (lenSq == 0f) {
                    hypot(cx - x0, cy - y0)
                } else {
                    val t = (((cx - x0) * dx + (cy - y0) * dy) / lenSq).coerceIn(0f, 1f)
                    hypot(cx - (x0 + t * dx), cy - (y0 + t * dy))
                }
                val coverage = (radius + 0.5f - dist).coerceIn(0f, 1f)
                if (coverage > 0f) {
                    val idx = rowOffset + px
                    val target = 1f - coverage
                    if (target < gray[idx]) {
                        gray[idx] = target
                    }
                }
            }
        }
    }
}
