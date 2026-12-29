package com.whiteboard2.app.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImagePlacementTest {
    @Test
    fun emptyPageStartsBelowToolbarOrMovesUpToFit() {
        assertEquals(72f, findFreeY(emptyList(), 300f, 1376f))
        assertEquals(26f, findFreeY(emptyList(), 1350f, 1376f))
    }

    @Test
    fun goesBelowWhatIsThere() {
        assertEquals(516f, findFreeY(listOf(300f..400f, 100f..500f), 300f, 1376f))
    }

    @Test
    fun usesFirstGapThatIsBigEnough() {
        assertEquals(216f, findFreeY(listOf(600f..900f, 100f..200f), 300f, 1376f))
        assertEquals(72f, findFreeY(listOf(600f..900f), 300f, 1376f))
    }

    @Test
    fun fullPageHasNoRoom() {
        assertNull(findFreeY(listOf(50f..1200f), 300f, 1376f))
    }
}
