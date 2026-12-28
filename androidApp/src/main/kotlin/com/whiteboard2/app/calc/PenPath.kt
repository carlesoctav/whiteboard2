package com.whiteboard2.app.calc

import androidx.ink.storage.decode
import androidx.ink.strokes.StrokeInput
import androidx.ink.strokes.StrokeInputBatch
import com.whiteboard2.model.WbStroke
import java.io.ByteArrayInputStream
import java.util.Base64

internal data class PenPath(val xs: FloatArray, val ys: FloatArray)

/** The positions of the pen, from the plain points or the encoded ink. Null if there are none. */
internal fun WbStroke.penPath(): PenPath? {
    if (points.isNotEmpty()) {
        return PenPath(FloatArray(points.size) { points[it].x }, FloatArray(points.size) { points[it].y })
    }
    val bytes = Base64.getDecoder().decode(encodedInputs ?: return null)
    val batch = StrokeInputBatch.decode(ByteArrayInputStream(bytes))
    if (batch.isEmpty()) return null
    val scratch = StrokeInput()
    val path = PenPath(FloatArray(batch.size), FloatArray(batch.size))
    for (i in 0 until batch.size) {
        batch.populate(i, scratch)
        path.xs[i] = scratch.x
        path.ys[i] = scratch.y
    }
    return path
}
