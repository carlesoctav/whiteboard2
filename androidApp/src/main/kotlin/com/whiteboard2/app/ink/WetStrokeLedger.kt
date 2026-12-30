package com.whiteboard2.app.ink

import kotlin.math.PI

/**
 * Strokes that androidx.ink still holds, by its stroke id.
 *
 * A stroke can be committed early, before ink hands it off. It then stays registered as settled, so
 * the late handoff is ignored and callers still know that ink is busy.
 */
internal class WetStrokeLedger<K : Any, S : Any> {
    private val waiting = LinkedHashMap<K, S>()
    private val settled = HashSet<K>()

    /** True when ink has nothing left to hand off. */
    val isIdle: Boolean get() = waiting.isEmpty() && settled.isEmpty()

    operator fun get(id: K): S? = waiting[id]

    /** True when a stroke that matches still has to be committed. */
    fun any(matching: (S) -> Boolean): Boolean = waiting.values.any(matching)

    fun add(id: K, stroke: S) {
        waiting[id] = stroke
    }

    /** Forgets a stroke that ink will never hand off because it was cancelled. */
    fun cancel(id: K): S? = waiting.remove(id)

    /** Ink handed off [id]. Returns the stroke if it still has to be committed. */
    fun onHandoff(id: K): S? {
        settled.remove(id)
        return waiting.remove(id)
    }

    /** Settles every waiting stroke that matches and returns them by id, in writing order. */
    fun settle(matching: (S) -> Boolean = { true }): Map<K, S> {
        val result = waiting.filterValues(matching)
        waiting.keys.removeAll(result.keys)
        settled.addAll(result.keys)
        return result
    }

    fun clear() {
        waiting.clear()
        settled.clear()
    }
}

/** Same conversion as androidx.ink: MotionEvent orientation to [0, 2 pi) from the positive x axis. */
internal fun inkOrientationRadians(motionEventOrientation: Float): Float =
    (motionEventOrientation + 2.5f * PI.toFloat()).mod(2f * PI.toFloat())
