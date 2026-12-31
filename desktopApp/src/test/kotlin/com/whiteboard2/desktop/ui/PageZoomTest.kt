package com.whiteboard2.desktop.ui

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PageZoomTest {
    private val zoom = PageZoom()

    @Test
    fun `a whole page fits, also after the window changes`() {
        assertEquals(1.6f, zoom.scale(1.6f, 0.7f))
        zoom.toggleWholePage()
        assertEquals(0.7f, zoom.scale(1.6f, 0.7f))
        assertEquals(0.5f, zoom.scale(0.5f, 0.7f), "a narrow view")
        zoom.toggleWholePage()
        assertEquals(1.6f, zoom.scale(1.6f, 0.7f))
    }

    @Test
    fun `steps go on from what is shown and end at the width`() {
        zoom.toggleWholePage()
        zoom.scale(1f, 0.5f)
        zoom.zoomBy(0.8f)
        assertFalse(zoom.isWholePage)
        assertEquals(0.4f, zoom.scale(1f, 0.5f))
        repeat(20) { zoom.zoomBy(PageZoom.STEP) }
        assertEquals(1f, zoom.scale(1f, 0.5f))
        repeat(40) { zoom.zoomBy(1 / PageZoom.STEP) }
        assertEquals(0.2f, zoom.scale(1f, 0.5f))
    }
}
