package com.whiteboard2.app.ui.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PullMessageTest {
    @Test
    fun theMessageSaysWhereASwipeDownLeads() {
        assertNull(pullMessage(10f, "your page"))
        assertEquals("Swipe down to go back to your page", pullMessage(60f, "your page"))
        assertEquals("Release to go back to the problem", pullMessage(120f, "the problem"))
    }

    @Test
    fun aSwipeUpSaysHowToTurnThePage() {
        assertNull(pullMessage(-10f, "your page"))
        assertEquals("Swipe left or right to turn the page", pullMessage(-300f, "your page"))
    }
}
