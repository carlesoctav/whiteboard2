package com.whiteboard2.app.ink

import kotlin.math.max

/**
 * Decides when the wet-ink surface may be resized or detached.
 *
 * androidx.ink 1.0.0 pauses stroke handoff for ~500 ms after each handoff and only resumes it from
 * a callback owned by the current surface. Resizing or destroying the surface in that window drops
 * the callback, so no later stroke is ever delivered to the finished-strokes listener.
 */
internal class WetInkHandoffGate {
    private var lastPenUpMs = NEVER
    private var lastHandoffMs = NEVER

    fun onPenUp(nowMs: Long) {
        lastPenUpMs = nowMs
    }

    fun onHandoff(nowMs: Long) {
        lastHandoffMs = nowMs
    }

    /** Returns 0 when the surface may change now, otherwise how long to wait before asking again. */
    fun surfaceChangeDelayMs(nowMs: Long, strokeActive: Boolean, strokesPending: Boolean): Long = when {
        strokeActive || strokesPending -> BUSY_RECHECK_MS
        else -> max(0L, lastHandoffMs + HANDOFF_SETTLE_MS - nowMs)
    }

    /** True when finished strokes have waited far longer than a healthy handoff takes. */
    fun isHandoffStuck(nowMs: Long, strokeActive: Boolean, strokesPending: Boolean): Boolean =
        strokesPending && !strokeActive && nowMs - max(lastPenUpMs, lastHandoffMs) >= HANDOFF_STUCK_MS

    companion object {
        const val BUSY_RECHECK_MS = 100L
        const val HANDOFF_SETTLE_MS = 1_000L
        const val HANDOFF_STUCK_MS = 1_500L
        private const val NEVER = -1_000_000L
    }
}
