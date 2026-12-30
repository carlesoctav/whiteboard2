package com.whiteboard2.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageTurnTest {
    private fun turns(dx: Float, velocity: Float) = PageTurn.turns(dx, velocity, width = 1000, density = 2f)

    @Test
    fun aLongDragOrAFlickTurnsThePage() {
        assertTrue(turns(dx = -201f, velocity = 0f))
        assertFalse(turns(dx = -199f, velocity = 0f))
        assertTrue(turns(dx = -30f, velocity = -700f))
        assertFalse("a flick back cancels", turns(dx = -500f, velocity = 700f))
    }

    @Test
    fun thePageResistsWhereThereIsNothingToTurnTo() {
        assertEquals(100f, PageTurn.offset(100f, hasPage = true), 0f)
        assertEquals(25f, PageTurn.offset(100f, hasPage = false), 0f)
    }
}
