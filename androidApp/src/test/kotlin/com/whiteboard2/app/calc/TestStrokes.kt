package com.whiteboard2.app.calc

import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import kotlin.math.cos
import kotlin.math.sin

private fun stroke(id: String, vararg coords: Pair<Float, Float>): WbStroke = WbStroke(
    id = id,
    color = "#1a1a2e",
    size = 6f,
    tool = WbTool.PEN,
    points = coords.map { (x, y) -> WbPoint(x, y) },
)

private fun digitTwo(id: String, x0: Float, y0: Float, w: Float, h: Float): WbStroke {
    val pts = mutableListOf<Pair<Float, Float>>()
    for (i in 0..12) {
        val angle = Math.PI * 1.05 + Math.PI * 1.1 * (i / 12.0)
        val x = x0 + w * 0.5f + (w * 0.45f) * cos(angle).toFloat()
        val y = y0 + h * 0.28f + (h * 0.26f) * sin(angle).toFloat()
        pts.add(x to y)
    }
    pts.add((x0 + w * 0.65f) to (y0 + h * 0.60f))
    pts.add((x0 + w * 0.05f) to (y0 + h))
    pts.add((x0 + w) to (y0 + h))
    return stroke(id, *pts.toTypedArray())
}

private fun digitThree(id: String, x0: Float, y0: Float, w: Float, h: Float): WbStroke {
    val pts = mutableListOf<Pair<Float, Float>>()
    for (i in 0..10) {
        val angle = -Math.PI * 0.75 + Math.PI * 1.25 * (i / 10.0)
        val x = x0 + w * 0.45f + (w * 0.45f) * cos(angle).toFloat()
        val y = y0 + h * 0.26f + (h * 0.24f) * sin(angle).toFloat()
        pts.add(x to y)
    }
    for (i in 0..10) {
        val angle = -Math.PI * 0.5 + Math.PI * 1.25 * (i / 10.0)
        val x = x0 + w * 0.45f + (w * 0.48f) * cos(angle).toFloat()
        val y = y0 + h * 0.74f + (h * 0.26f) * sin(angle).toFloat()
        pts.add(x to y)
    }
    return stroke(id, *pts.toTypedArray())
}

private fun digitFive(id: String, x0: Float, y0: Float, w: Float, h: Float): List<WbStroke> {
    val body = mutableListOf<Pair<Float, Float>>(
        (x0 + w * 0.15f) to y0,
        (x0 + w * 0.10f) to (y0 + h * 0.45f),
    )
    for (i in 0..12) {
        val angle = -Math.PI * 0.6 + Math.PI * 1.35 * (i / 12.0)
        val x = x0 + w * 0.45f + (w * 0.48f) * cos(angle).toFloat()
        val y = y0 + h * 0.70f + (h * 0.30f) * sin(angle).toFloat()
        body.add(x to y)
    }
    return listOf(
        stroke("${id}_top", (x0 + w * 0.15f) to y0, (x0 + w * 0.90f) to y0),
        stroke("${id}_body", *body.toTypedArray()),
    )
}

internal fun buildTwoPlusThreeStrokes(): List<WbStroke> = listOf(
    digitTwo("two", 20f, 30f, 55f, 90f),
    stroke("plus_v", 130f to 50f, 130f to 105f),
    stroke("plus_h", 102f to 77f, 158f to 77f),
    digitThree("three", 190f, 30f, 55f, 90f),
)

internal fun buildFracThreeHalvesStrokes(): List<WbStroke> = listOf(
    digitThree("num", 70f, 15f, 55f, 75f),
    stroke("bar", 35f to 112f, 160f to 112f),
    digitTwo("den", 70f, 132f, 55f, 75f),
)

internal fun buildFiveMinusThreeStrokes(): List<WbStroke> =
    digitFive("five", 20f, 30f, 55f, 90f) + listOf(
        stroke("minus", 105f to 77f, 160f to 77f),
        digitThree("three", 190f, 30f, 55f, 90f),
    )

/** Writes [text] on one line, with the size of the thinnest pen. */
internal fun writeLine(text: String): List<WbStroke> {
    val h = 90f
    val w = h * 0.6f
    val y = 30f
    var x = 20f
    val out = mutableListOf<WbStroke>()
    text.forEachIndexed { i, c ->
        fun add(vararg points: Pair<Float, Float>) {
            out += stroke("g$i-${out.size}", *points.map { (px, py) -> (x + px * w) to (y + py * h) }.toTypedArray())
        }
        when (c) {
            '1' -> add(0.3f to 0.15f, 0.5f to 0f, 0.5f to 1f)
            '2' -> out += digitTwo("g$i", x, y, w, h)
            '3' -> out += digitThree("g$i", x, y, w, h)
            '4' -> {
                add(0.6f to 0f, 0f to 0.65f, 1f to 0.65f)
                add(0.7f to 0.3f, 0.7f to 1f)
            }
            '5' -> out += digitFive("g$i", x, y, w, h)
            '7' -> add(0f to 0f, 1f to 0f, 0.35f to 1f)
            '+' -> {
                add(0.5f to 0.25f, 0.5f to 0.8f)
                add(0f to 0.52f, 1f to 0.52f)
            }
            '-' -> add(0f to 0.52f, 1f to 0.52f)
            '=' -> {
                add(0f to 0.4f, 1f to 0.4f)
                add(0f to 0.65f, 1f to 0.65f)
            }
            'x' -> {
                add(0f to 0.4f, 0.9f to 1f)
                add(0.9f to 0.4f, 0f to 1f)
            }
            else -> error("No shape for $c")
        }
        x += w + h * 0.22f
    }
    return out.map { it.copy(size = 3f) }
}
