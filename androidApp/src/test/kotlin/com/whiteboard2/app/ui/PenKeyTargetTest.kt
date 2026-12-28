package com.whiteboard2.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PenKeyTargetTest {

    @Test
    fun penKeysGoToThePadWhileCalcIsOpen() {
        assertEquals(PenKeyTarget.CALC_PAD, penKeyTarget(otherOverlayOpen = false, calcOpen = true))
        assertEquals(PenKeyTarget.MAIN_CANVAS, penKeyTarget(otherOverlayOpen = false, calcOpen = false))
        assertEquals(PenKeyTarget.NONE, penKeyTarget(otherOverlayOpen = true, calcOpen = true))
    }
}
