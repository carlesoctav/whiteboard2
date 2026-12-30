package com.whiteboard2.app.ui.items

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Decides what one finger does, from its first movement. A drag that starts as scrolling stays that,
 * also when it arrives at the end of the text, so only a new swipe leaves the item.
 */
internal class ItemDrag(private val touchSlop: Float) {
    enum class Kind { UNDECIDED, SCROLL, TURN, PULL_UP, PULL_DOWN, IGNORE }

    var kind = Kind.UNDECIDED
        private set
    private var downX = 0f
    private var downY = 0f
    private var isPlaceKnown = false
    private var atTop = false
    private var atEnd = false

    /** How far the finger went sideways. */
    var dx = 0f
        private set

    /** How far the text is pulled past its end (negative) or its top (positive). */
    var pull = 0f
        private set

    fun down(x: Float, y: Float, atTop: Boolean, atEnd: Boolean) {
        kind = Kind.UNDECIDED
        downX = x
        downY = y
        isPlaceKnown = true
        this.atTop = atTop
        this.atEnd = atEnd
        dx = 0f
        pull = 0f
    }

    /** In an explanation only its page knows what is under the finger. Nothing is decided until [found]. */
    fun downSomewhere(x: Float, y: Float) {
        down(x, y, atTop = false, atEnd = false)
        isPlaceKnown = false
    }

    /** The answer for [downSomewhere]. A finger that isn't [free] is on a button or a game, which gets the whole drag. */
    fun found(free: Boolean, atTop: Boolean, atEnd: Boolean) {
        if (kind != Kind.UNDECIDED || isPlaceKnown) return
        if (!free) return leaveToPage()
        isPlaceKnown = true
        this.atTop = atTop
        this.atEnd = atEnd
    }

    /** The page gets the rest of this touch. */
    fun leaveToPage() {
        kind = Kind.SCROLL
        pull = 0f
    }

    fun move(x: Float, y: Float) {
        dx = x - downX
        val dy = y - downY
        if (kind == Kind.UNDECIDED && isPlaceKnown && hypot(dx, dy) > touchSlop) {
            kind = when {
                abs(dx) > abs(dy) -> Kind.TURN
                dy < 0 && atEnd -> Kind.PULL_UP
                dy > 0 && atTop -> Kind.PULL_DOWN
                else -> Kind.SCROLL
            }
        }
        pull = when (kind) {
            Kind.PULL_UP -> dy.coerceAtMost(0f)
            Kind.PULL_DOWN -> dy.coerceAtLeast(0f)
            else -> 0f
        }
    }

    /** Nothing here uses two fingers. */
    fun ignore() {
        kind = Kind.IGNORE
        pull = 0f
    }
}

/** What pulling past the end or the top of the text leads to. */
internal enum class PullTarget(val action: String, private val hint: String, private val release: String) {
    SOURCE("Open the textbook", "Pull up to open the textbook", "Release to open the textbook"),
    PAGE("Back to your page", "Pull down to go back to your page", "Release to go back to your page");

    fun message(isFarEnough: Boolean) = if (isFarEnough) release else hint

    companion object {
        fun of(pull: Float): PullTarget? = when {
            pull < 0 -> SOURCE
            pull > 0 -> PAGE
            else -> null
        }
    }
}
