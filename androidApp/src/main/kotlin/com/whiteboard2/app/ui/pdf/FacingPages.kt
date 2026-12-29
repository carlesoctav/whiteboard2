package com.whiteboard2.app.ui.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Size
import androidx.pdf.PdfDocument
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val PROFILE_WIDTH = 200
private const val PAGES_PER_SIDE = 4
private const val MAX_SHIFT = PROFILE_WIDTH / 4
private const val INK_LUMINANCE = 0.6f

/** A shifted match must beat the unshifted one by this much, or the pages count as aligned. */
private const val MIN_GAIN = 0.05f

/**
 * Books often mirror their margins, so the text sits further right on every second page. Returns how
 * far right the text on odd-indexed pages is compared to even-indexed ones, as a fraction of the page
 * width, judged from a few pages around [nearPage].
 */
internal suspend fun measureFacingPageShift(document: PdfDocument, nearPage: Int): Float {
    val span = PAGES_PER_SIDE * 2
    if (document.pageCount < span) return 0f
    val first = (nearPage - span / 2).coerceIn(0, document.pageCount - span)
    val even = FloatArray(PROFILE_WIDTH)
    val odd = FloatArray(PROFILE_WIDTH)
    for (page in first until first + span) {
        val info = document.getPageInfo(page)
        val size = Size(PROFILE_WIDTH, (info.height * PROFILE_WIDTH / info.width.toFloat()).roundToInt())
        val bitmap = document.getPageBitmapSource(page).use { it.getBitmap(size) }
        addInkPerColumn(bitmap, if (page % 2 == 0) even else odd)
    }
    return bestShift(even, odd, MAX_SHIFT) / PROFILE_WIDTH.toFloat()
}

private fun addInkPerColumn(bitmap: Bitmap, into: FloatArray) {
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    for (i in pixels.indices) {
        if (Color.luminance(pixels[i]) < INK_LUMINANCE) into[i % bitmap.width] += 1f
    }
}

/** How many places [b] is shifted right compared to [a]; 0 unless a shift clearly fits better. */
internal fun bestShift(a: FloatArray, b: FloatArray, maxShift: Int): Int {
    fun similarity(shift: Int): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b.getOrElse(i + shift) { 0f }
        val norm = sqrt(a.sumOf { (it * it).toDouble() } * b.sumOf { (it * it).toDouble() }).toFloat()
        return if (norm > 0f) dot / norm else 0f
    }
    val best = (-maxShift..maxShift).maxBy { similarity(it) }
    return if (similarity(best) - similarity(0) >= MIN_GAIN) best else 0
}
