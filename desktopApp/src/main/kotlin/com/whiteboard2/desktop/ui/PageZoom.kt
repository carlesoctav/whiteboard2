package com.whiteboard2.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** How large the pages are: as wide as the window, smaller, or so that a whole page is in view. */
class PageZoom {
    /** Stays true when the window or the panel changes its size. */
    var isWholePage by mutableStateOf(false)
        private set

    /** 1 is as wide as the window. */
    private var factor by mutableFloatStateOf(1f)

    /** What the last [scale] came to, for the next step to start from. */
    private var shown = 1f

    fun toggleWholePage() {
        isWholePage = !isWholePage
        factor = 1f
    }

    fun pageWidth() {
        isWholePage = false
        factor = 1f
    }

    fun zoomBy(by: Float) {
        factor = (shown * by).coerceIn(LEAST, 1f)
        shown = factor
        isWholePage = false
    }

    /** [width] and [height] are the scales at which a page is as wide and as high as the view. */
    fun scale(width: Float, height: Float): Float {
        val scale = if (isWholePage) minOf(width, height.coerceAtLeast(width * LEAST)) else width * factor
        shown = scale / width
        return scale
    }

    companion object {
        const val STEP = 1.15f
        private const val LEAST = 0.2f
    }
}
