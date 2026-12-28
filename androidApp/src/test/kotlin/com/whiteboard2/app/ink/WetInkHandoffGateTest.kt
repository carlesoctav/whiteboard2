package com.whiteboard2.app.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WetInkHandoffGateTest {

    @Test
    fun surfaceMayChangeBeforeAnyStroke() {
        assertEquals(0L, WetInkHandoffGate().surfaceChangeDelayMs(0L, strokeActive = false, strokesPending = false))
    }

    @Test
    fun resizeRightAfterFirstCommitWaitsUntilHandoffHasResumed() {
        // Timeline from the device log: stroke committed, OCR chip resized the pad 81 ms later.
        val gate = WetInkHandoffGate()
        gate.onPenUp(10_000L)
        gate.onHandoff(10_010L)

        val delay = gate.surfaceChangeDelayMs(10_091L, strokeActive = false, strokesPending = false)

        assertTrue("must outlast ink's 500 ms handoff pause", 10_091L + delay > 10_010L + 500L)
        assertEquals(0L, gate.surfaceChangeDelayMs(10_091L + delay, strokeActive = false, strokesPending = false))
    }

    @Test
    fun surfaceNeverChangesDuringOrBeforeCommitOfAStroke() {
        val gate = WetInkHandoffGate()
        assertTrue(gate.surfaceChangeDelayMs(50_000L, strokeActive = true, strokesPending = true) > 0L)
        gate.onPenUp(50_000L)
        assertTrue(gate.surfaceChangeDelayMs(59_000L, strokeActive = false, strokesPending = true) > 0L)
    }

    @Test
    fun handoffIsStuckOnlyWhenIdleStrokesOutwaitAHealthyHandoff() {
        val gate = WetInkHandoffGate()
        gate.onHandoff(1_000L)
        gate.onPenUp(1_200L)

        assertFalse(gate.isHandoffStuck(1_800L, strokeActive = false, strokesPending = true))
        assertFalse(gate.isHandoffStuck(9_000L, strokeActive = true, strokesPending = true))
        assertFalse(gate.isHandoffStuck(9_000L, strokeActive = false, strokesPending = false))
        assertTrue(gate.isHandoffStuck(2_700L, strokeActive = false, strokesPending = true))
    }
}
