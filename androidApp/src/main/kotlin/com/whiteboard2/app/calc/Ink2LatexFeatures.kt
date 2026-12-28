package com.whiteboard2.app.calc

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

/**
 * Turns pen strokes into the input of the ink2latex model: [COLUMNS] numbers per point, which are
 * x, y, step to the next point (2), stroke start, stroke end, and offset to the middle of the stroke (2).
 *
 * The numbers must match those the model was trained with. Ported from demo/features.js of ink2latex,
 * Copyright (c) 2026 Kazi Abu Rousan, MIT License: https://github.com/aburousan/ink2latex/blob/main/demo/LICENSE-MIT
 */
internal object Ink2LatexFeatures {
    const val COLUMNS = 8
    const val MAX_POINTS = 1600
    private const val STEP = 0.05

    /** The points of all strokes, one row after the other. */
    fun extract(strokes: List<PenPath>): FloatArray {
        val paths = strokes.filter { it.xs.isNotEmpty() }
        if (paths.isEmpty()) return FloatArray(0)
        val allX = paths.flatMap { it.xs.asList() }.map { it.toDouble() }.sorted()
        val allY = paths.flatMap { it.ys.asList() }.map { it.toDouble() }.sorted()
        // Percentiles, so that one stray point does not change the scale.
        val height = percentile(allY, 0.95) - percentile(allY, 0.05)
        val width = percentile(allX, 0.95) - percentile(allX, 0.05)
        val scale = max(if (height >= 1e-6) height else width, 1e-6)

        val rows = ArrayList<FloatArray>()
        for (path in paths) {
            val xs = DoubleArray(path.xs.size) { (path.xs[it] - allX.first()) / scale }
            val ys = DoubleArray(path.ys.size) { (path.ys[it] - allY.first()) / scale }
            addStroke(resample(xs, ys), rows)
        }
        val kept = if (rows.size <= MAX_POINTS) {
            rows
        } else {
            List(MAX_POINTS) { rows[floor(it * (rows.size - 1.0) / (MAX_POINTS - 1) + 0.5).toInt()] }
        }
        return FloatArray(kept.size * COLUMNS) { kept[it / COLUMNS][it % COLUMNS] }
    }

    private fun addStroke(points: List<Point>, rows: MutableList<FloatArray>) {
        val centerX = points.sumOf { it.x } / points.size
        val centerY = points.sumOf { it.y } / points.size
        points.forEachIndexed { i, p ->
            val next = points.getOrElse(i + 1) { p }
            rows += floatArrayOf(
                p.x.toFloat(),
                p.y.toFloat(),
                (next.x - p.x).toFloat(),
                (next.y - p.y).toFloat(),
                if (i == 0) 1f else 0f,
                if (i == points.lastIndex) 1f else 0f,
                (centerX - p.x).toFloat(),
                (centerY - p.y).toFloat(),
            )
        }
    }

    /** Points at equal distances along the stroke, so that the writing speed does not matter. */
    private fun resample(xs: DoubleArray, ys: DoubleArray): List<Point> {
        val corners = arrayListOf(Point(xs[0], ys[0]))
        val distances = arrayListOf(0.0)
        for (i in 1 until xs.size) {
            val step = hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1])
            if (step > 0.0) {
                corners += Point(xs[i], ys[i])
                distances += distances.last() + step
            }
        }
        val length = distances.last()
        if (length < STEP) return corners.take(1)

        val targets = generateSequence(0) { it + 1 }.map { it * STEP }.takeWhile { it < length } + length
        var end = 1
        return targets.map { target ->
            while (end < distances.lastIndex && distances[end] < target) end++
            val ratio = (target - distances[end - 1]) / (distances[end] - distances[end - 1])
            val a = corners[end - 1]
            val b = corners[end]
            Point(a.x + ratio * (b.x - a.x), a.y + ratio * (b.y - a.y))
        }.toList()
    }

    private fun percentile(sorted: List<Double>, fraction: Double): Double {
        val index = (sorted.size - 1) * fraction
        val low = sorted[floor(index).toInt()]
        return low + (sorted[ceil(index).toInt()] - low) * (index - floor(index))
    }

    private class Point(val x: Double, val y: Double)
}
