package com.whiteboard2.app.calc

import androidx.ink.storage.decode
import androidx.ink.strokes.StrokeInput
import androidx.ink.strokes.StrokeInputBatch
import com.whiteboard2.model.PEN_WIDTH_MULTIPLIER
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlin.math.abs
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
    const val DEFAULT_MAX_DIMENSION = 384
    const val MIN_RENDER_DIMENSION = 64
    const val DEFAULT_PADDING_FRACTION = 0.14f

    fun renderToRgb(
        strokes: List<WbStroke>,
        maxDimension: Int = DEFAULT_MAX_DIMENSION,
        paddingFraction: Float = DEFAULT_PADDING_FRACTION,
    ): RgbImage {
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
        val pad = max(18f, max(rawW, rawH) * paddingFraction)
        val srcW = rawW + pad * 2f
        val srcH = rawH + pad * 2f

        val scale = maxDimension.toFloat() / max(srcW, srcH)
        val width = max(MIN_RENDER_DIMENSION, (srcW * scale).roundToInt())
        val height = max(MIN_RENDER_DIMENSION, (srcH * scale).roundToInt())

        val centerX = (minX + maxX) * 0.5f
        val centerY = (minY + maxY) * 0.5f
        val offsetX = width * 0.5f - centerX * scale
        val offsetY = height * 0.5f - centerY * scale

        val gray = FloatArray(width * height) { 1f }
        for (line in polylines) {
            val radius = (line.strokeWidth * scale * 0.55f).coerceIn(2.0f, 6.0f)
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

    fun renderToPng(
        strokes: List<WbStroke>,
        maxDimension: Int = DEFAULT_MAX_DIMENSION,
        paddingFraction: Float = DEFAULT_PADDING_FRACTION,
    ): ByteArray = PngCodec.encodeRgbPng(renderToRgb(strokes, maxDimension, paddingFraction))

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

internal object PngCodec {
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    fun encodeRgbPng(image: RgbImage): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(PNG_SIGNATURE)

        val ihdr = ByteArrayOutputStream(13)
        DataOutputStream(ihdr).use { dos ->
            dos.writeInt(image.width)
            dos.writeInt(image.height)
            dos.writeByte(8) // bit depth
            dos.writeByte(2) // color type: RGB
            dos.writeByte(0) // compression
            dos.writeByte(0) // filter
            dos.writeByte(0) // interlace: none
        }
        writeChunk(out, "IHDR", ihdr.toByteArray())

        val idat = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        DeflaterOutputStream(idat, deflater).use { zos ->
            val rowStride = image.width * 3
            for (y in 0 until image.height) {
                zos.write(0) // filter type 0 (None)
                zos.write(image.rgb, y * rowStride, rowStride)
            }
        }
        deflater.end()
        writeChunk(out, "IDAT", idat.toByteArray())
        writeChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    fun decodePng(pngBytes: ByteArray): RgbImage {
        require(pngBytes.size >= 8 && pngBytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) {
            "Invalid PNG signature"
        }
        val dis = DataInputStream(ByteArrayInputStream(pngBytes, 8, pngBytes.size - 8))
        var width = 0
        var height = 0
        var bitDepth = 0
        var colorType = -1
        var interlace = 0
        var palette: ByteArray? = null
        val idatStream = ByteArrayOutputStream()

        while (dis.available() >= 12) {
            val length = dis.readInt()
            val typeBytes = ByteArray(4)
            dis.readFully(typeBytes)
            val type = String(typeBytes, Charsets.US_ASCII)
            val data = ByteArray(length)
            dis.readFully(data)
            dis.readInt() // CRC

            when (type) {
                "IHDR" -> {
                    val ihdr = DataInputStream(ByteArrayInputStream(data))
                    width = ihdr.readInt()
                    height = ihdr.readInt()
                    bitDepth = ihdr.readUnsignedByte()
                    colorType = ihdr.readUnsignedByte()
                    ihdr.readUnsignedByte() // compression
                    ihdr.readUnsignedByte() // filter
                    interlace = ihdr.readUnsignedByte()
                }
                "PLTE" -> palette = data
                "IDAT" -> idatStream.write(data)
                "IEND" -> break
            }
        }

        require(width > 0 && height > 0) { "Missing PNG IHDR chunk" }
        require(bitDepth == 8) { "Unsupported PNG bit depth: $bitDepth" }
        require(interlace == 0) { "Interlaced PNG is not supported" }

        val bpp = when (colorType) {
            0 -> 1 // Grayscale
            2 -> 3 // RGB
            3 -> 1 // Indexed palette
            4 -> 2 // Grayscale + Alpha
            6 -> 4 // RGBA
            else -> throw IllegalArgumentException("Unsupported PNG color type: $colorType")
        }
        val rowBytes = width * bpp
        val raw = InflaterInputStream(ByteArrayInputStream(idatStream.toByteArray())).use { it.readBytes() }
        require(raw.size >= height * (rowBytes + 1)) {
            "Truncated PNG IDAT stream: got ${raw.size} bytes for ${width}x$height"
        }

        val prevRow = ByteArray(rowBytes)
        val currRow = ByteArray(rowBytes)
        val rgb = ByteArray(width * height * 3)
        var rawOffset = 0

        for (y in 0 until height) {
            val filterType = raw[rawOffset++].toInt() and 0xFF
            for (i in 0 until rowBytes) {
                val x = raw[rawOffset++].toInt() and 0xFF
                val a = if (i >= bpp) currRow[i - bpp].toInt() and 0xFF else 0
                val b = prevRow[i].toInt() and 0xFF
                val c = if (i >= bpp) prevRow[i - bpp].toInt() and 0xFF else 0
                val recon = when (filterType) {
                    0 -> x
                    1 -> (x + a) and 0xFF
                    2 -> (x + b) and 0xFF
                    3 -> (x + ((a + b) ushr 1)) and 0xFF
                    4 -> (x + paeth(a, b, c)) and 0xFF
                    else -> throw IllegalArgumentException("Invalid PNG filter type: $filterType")
                }
                currRow[i] = recon.toByte()
            }

            val dstRow = y * width * 3
            when (colorType) {
                0 -> for (x in 0 until width) {
                    val v = currRow[x]
                    val o = dstRow + x * 3
                    rgb[o] = v; rgb[o + 1] = v; rgb[o + 2] = v
                }
                2 -> System.arraycopy(currRow, 0, rgb, dstRow, width * 3)
                3 -> {
                    val plte = requireNotNull(palette) { "Indexed PNG missing PLTE chunk" }
                    for (x in 0 until width) {
                        val idx = (currRow[x].toInt() and 0xFF) * 3
                        val o = dstRow + x * 3
                        rgb[o] = plte[idx]; rgb[o + 1] = plte[idx + 1]; rgb[o + 2] = plte[idx + 2]
                    }
                }
                4 -> for (x in 0 until width) {
                    val g = currRow[x * 2].toInt() and 0xFF
                    val alpha = currRow[x * 2 + 1].toInt() and 0xFF
                    val blended = ((g * alpha + 255 * (255 - alpha)) / 255).toByte()
                    val o = dstRow + x * 3
                    rgb[o] = blended; rgb[o + 1] = blended; rgb[o + 2] = blended
                }
                6 -> for (x in 0 until width) {
                    val s = x * 4
                    val r = currRow[s].toInt() and 0xFF
                    val g = currRow[s + 1].toInt() and 0xFF
                    val b = currRow[s + 2].toInt() and 0xFF
                    val alpha = currRow[s + 3].toInt() and 0xFF
                    val o = dstRow + x * 3
                    rgb[o] = ((r * alpha + 255 * (255 - alpha)) / 255).toByte()
                    rgb[o + 1] = ((g * alpha + 255 * (255 - alpha)) / 255).toByte()
                    rgb[o + 2] = ((b * alpha + 255 * (255 - alpha)) / 255).toByte()
                }
            }
            System.arraycopy(currRow, 0, prevRow, 0, rowBytes)
        }
        return RgbImage(width, height, rgb)
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val dos = DataOutputStream(out)
        dos.writeInt(data.size)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        dos.writeInt(crc.value.toInt())
    }
}
