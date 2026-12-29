package com.whiteboard2.server.render

import java.awt.Color
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class WebpPictureTest {
    @Test
    fun `lossless WebP pictures decode exactly`() {
        val image = assertNotNull(ImageIO.read(javaClass.getResource("/lossless.webp")))
        assertEquals(40 to 30, image.width to image.height)
        assertEquals(Color(0x12, 0x12, 0x12), Color(image.getRGB(0, 0)))
        assertEquals(Color(0xD8, 0xD8, 0xD8), Color(image.getRGB(10, 10)))
    }
}
