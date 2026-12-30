package com.whiteboard2.app

import com.whiteboard2.model.WbPage
import com.whiteboard2.sync.SyncPage
import org.junit.Assert.assertEquals
import org.junit.Test

class InkBridgeTest {
    @Test
    fun aScratchPageKeepsItsProblemOnTheWayToTheCanvasAndTheDesktop() {
        val page = WbPage(id = "p", problemId = "ito-1", scratch = 2)
        assertEquals(page, page.toInk().toWb())
        assertEquals(page, SyncPage.fromWbPage(page.toInk().toWb()).toWbPage())
    }
}
