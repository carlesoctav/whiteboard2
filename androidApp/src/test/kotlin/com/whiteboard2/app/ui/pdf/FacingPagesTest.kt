package com.whiteboard2.app.ui.pdf

import org.junit.Assert.assertEquals
import org.junit.Test

class FacingPagesTest {
    private fun textColumn(from: Int, to: Int) = FloatArray(200) { if (it in from..to) 10f + (it - from) % 3 else 0f }

    @Test
    fun findsMirroredMargins() {
        assertEquals(22, bestShift(textColumn(22, 156), textColumn(44, 178), maxShift = 50))
        assertEquals(-22, bestShift(textColumn(44, 178), textColumn(22, 156), maxShift = 50))
    }

    @Test
    fun leavesAlignedOrBlankPagesAlone() {
        assertEquals(0, bestShift(textColumn(30, 170), textColumn(31, 171), maxShift = 50))
        assertEquals(0, bestShift(FloatArray(200), FloatArray(200), maxShift = 50))
    }
}
