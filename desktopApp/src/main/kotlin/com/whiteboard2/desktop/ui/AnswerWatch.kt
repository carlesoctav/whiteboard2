package com.whiteboard2.desktop.ui

/**
 * Finds out that a page doesn't answer any more. It counts the calls of [tick] and not the time, since nobody asks
 * while the panel is closed or the computer sleeps.
 */
internal class AnswerWatch(private val mostSilentTicks: Int) {
    private var silentTicks = 0
    private var isAsking = false

    /** Call it once a second. [ask] must lead to [answered]. Returns whether the page is silent for too long. */
    @Synchronized
    fun tick(ask: () -> Unit): Boolean {
        if (isAsking) {
            silentTicks += 1
        } else {
            isAsking = true
            ask()
        }
        return silentTicks >= mostSilentTicks
    }

    /** On any thread. */
    @Synchronized
    fun answered() {
        isAsking = false
        silentTicks = 0
    }
}
