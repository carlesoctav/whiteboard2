package com.whiteboard2.app.ui.calc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WoxiCalcLayoutTest {

    @Test
    fun padHeightDependsOnWindowOnlyAndLeavesRoomForCells() {
        assertEquals(1_254, calcPadSectionHeightPx(2_560))
        assertEquals(784, calcPadSectionHeightPx(1_600))
        assertTrue(calcPadSectionHeightPx(2_560) < 2_560 / 2)
    }
}
