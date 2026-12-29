package com.whiteboard2.app.ink

private const val TOP_MARGIN = 72f // Clears the toolbar.
private const val GAP = 16f

/**
 * The first y at which something [height] tall fits on the page without touching any of the [taken]
 * vertical ranges, or null if it fits nowhere. On an empty page it always fits.
 */
internal fun findFreeY(taken: List<ClosedFloatingPointRange<Float>>, height: Float, pageHeight: Float): Float? {
    if (taken.isEmpty()) return TOP_MARGIN.coerceAtMost((pageHeight - height).coerceAtLeast(0f))
    var y = TOP_MARGIN
    for (range in taken.sortedBy { it.start }) {
        if (range.start - GAP >= y + height) break
        y = maxOf(y, range.endInclusive + GAP)
    }
    return y.takeIf { it + height <= pageHeight }
}
