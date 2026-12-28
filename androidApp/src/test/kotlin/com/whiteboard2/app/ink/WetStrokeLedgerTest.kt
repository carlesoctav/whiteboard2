package com.whiteboard2.app.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WetStrokeLedgerTest {

    @Test
    fun earlyCommittedStrokeIsNotCommittedAgainByTheLateHandoff() {
        val ledger = WetStrokeLedger<Int, String>()
        ledger.add(1, "x")
        ledger.add(2, "y")

        assertEquals(listOf("x", "y"), ledger.settle().values.toList())
        assertFalse("ink still holds both strokes", ledger.isIdle)
        assertTrue(ledger.settle().isEmpty())

        assertNull(ledger.onHandoff(1))
        assertNull(ledger.onHandoff(2))
        assertTrue(ledger.isIdle)
    }

    @Test
    fun normalHandoffCommitsOnce() {
        val ledger = WetStrokeLedger<Int, String>()
        ledger.add(1, "x")
        assertEquals("x", ledger.onHandoff(1))
        assertNull(ledger.onHandoff(1))
        assertTrue(ledger.isIdle)
    }

    @Test
    fun cancelledStrokeDoesNotKeepInkBusy() {
        val ledger = WetStrokeLedger<Int, String>()
        ledger.add(1, "x")
        ledger.cancel(1)
        assertTrue(ledger.isIdle)
    }

    @Test
    fun settlingOnePageLeavesTheOtherWaiting() {
        val ledger = WetStrokeLedger<Int, String>()
        ledger.add(1, "page-1")
        ledger.add(2, "page-2")
        assertEquals(setOf(1), ledger.settle { it == "page-1" }.keys)
        assertEquals("page-2", ledger[2])
    }

    @Test
    fun orientationFollowsInkConvention() {
        // MotionEvent: 0 = up, clockwise. Ink: 0 = positive x axis, in [0, 2 pi).
        assertEquals((Math.PI / 2).toFloat(), inkOrientationRadians(0f), 1e-4f)
        assertEquals(0f, inkOrientationRadians((-Math.PI / 2).toFloat()), 1e-4f)
        assertTrue(inkOrientationRadians((-Math.PI).toFloat()) in 0f..(2 * Math.PI).toFloat())
    }
}
