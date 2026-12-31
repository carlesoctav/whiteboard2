package com.whiteboard2.desktop.ui

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ScrollToInkTest {
    @Test
    fun `only ink outside the view scrolls, to the middle`() {
        assertEquals(0f, scrollToInk(400f, 1000f))
        assertEquals(700f, scrollToInk(1200f, 1000f))
        assertEquals(-600f, scrollToInk(-100f, 1000f))
    }
}
