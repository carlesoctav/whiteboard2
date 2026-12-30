package com.whiteboard2.app.ui

import kotlin.math.abs

/** How a sideways swipe turns a page. The PDF reader and the course share it, so they feel the same. */
internal object PageTurn {
    const val SLIDE_MS = 160L
    private const val FLICK_DP_PER_S = 300f
    private const val TURN_FRACTION = 0.2f
    private const val END_RESISTANCE = 0.25f

    /** How far the page moves with a finger that moved [dx]. Where there is no page to turn to, it resists. */
    fun offset(dx: Float, hasPage: Boolean): Float = if (hasPage) dx else dx * END_RESISTANCE

    /** Whether lifting the finger turns the page: after a flick, or once it moved far enough. */
    fun turns(dx: Float, velocityX: Float, width: Int, density: Float): Boolean =
        if (abs(velocityX) > FLICK_DP_PER_S * density) velocityX * dx > 0 else abs(dx) > width * TURN_FRACTION
}
