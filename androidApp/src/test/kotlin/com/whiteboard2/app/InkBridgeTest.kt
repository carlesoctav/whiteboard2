package com.whiteboard2.app

import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.sync.SyncPage
import org.junit.Assert.assertEquals
import org.junit.Test

class InkBridgeTest {
    @Test
    fun aPageKeepsItsIdOnTheWayToTheCanvasAndTheDesktop() {
        val page = WbPage(id = "note/page-1", images = listOf(WbImage("i", 1f, 2f, 3f, 4f, "AQ==")))
        val back = page.toInk().toWb()
        assertEquals(page.id to page.images.map { it.id }, back.id to back.images.map { it.id })
        assertEquals("note/page-1", SyncPage.fromWbPage(back).toWbPage().id)
    }
}
