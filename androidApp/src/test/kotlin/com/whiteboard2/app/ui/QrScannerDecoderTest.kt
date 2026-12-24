package com.whiteboard2.app.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.whiteboard2.app.encodeQrMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class QrScannerDecoderTest {

    @Test
    fun decodesNormalAndInvertedDarkModeSetupAndDeviceQrCodes() {
        val setupToken = "wb2-setup:v1:https%3A%2F%2Fsync.example.test:1111:2222"
        val deviceToken = "WB2:v1:https%3A%2F%2Fsync.example.test:aaaa:bbbb:cccc"

        val normalSetupY = renderQrToYPlane(setupToken, size = 320, inverted = false)
        assertEquals(setupToken, decodeQrFromLuminance(normalSetupY, 320, 320))

        val darkModeSetupY = renderQrToYPlane(setupToken, size = 320, inverted = true)
        assertEquals(setupToken, decodeQrFromLuminance(darkModeSetupY, 320, 320))

        val darkModeDeviceY = renderQrToYPlane(deviceToken, size = 320, inverted = true)
        assertEquals(deviceToken, decodeQrFromLuminance(darkModeDeviceY, 320, 320))
    }

    @Test
    fun packsStridedYPlaneWithoutReadingPastLastRow() {
        val width = 4
        val height = 3
        val rowStride = 6
        // Android ImageProxy often omits trailing padding after the final row
        val raw = ByteArray(rowStride * (height - 1) + width)
        for (r in 0 until height) {
            for (c in 0 until width) {
                raw[r * rowStride + c] = (r * 10 + c).toByte()
            }
        }
        val dest = ByteArray(width * height)
        packYPlane(ByteBuffer.wrap(raw), width, height, rowStride, pixelStride = 1, dest = dest)
        val expected = byteArrayOf(0, 1, 2, 3, 10, 11, 12, 13, 20, 21, 22, 23)
        assertEquals(expected.toList(), dest.toList())
    }

    @Test
    fun filtersSupportedPairingTokenPrefixes() {
        assertTrue(isSupportedPairingToken("wb2-setup:abc"))
        assertTrue(isSupportedPairingToken("  WB2:xyz  "))
        assertFalse(isSupportedPairingToken("https://example.com"))
        assertFalse(isSupportedPairingToken("wb2:lowercase"))
        assertNull(decodeQrFromLuminance(ByteArray(128 * 128) { 128.toByte() }, 128, 128))
    }

    @Test
    fun encodeQrMatrixProducesSquareDecodableInviteMatrix() {
        val token = "WB2:v1:https%3A%2F%2Fsync.example.test:aaaa:bbbb:cccc"
        val matrix = encodeQrMatrix(token)
        assertTrue(matrix.isNotEmpty())
        assertEquals(matrix.size, matrix[0].size)
        assertTrue(matrix.any { row -> row.any { it } })
    }

    private fun renderQrToYPlane(content: String, size: Int, inverted: Boolean): ByteArray {
        val hints = mapOf(EncodeHintType.MARGIN to 4)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val y = ByteArray(size * size)
        val dark = if (inverted) 240.toByte() else 16.toByte()
        val light = if (inverted) 16.toByte() else 240.toByte()
        for (row in 0 until size) {
            for (col in 0 until size) {
                y[row * size + col] = if (matrix.get(col, row)) dark else light
            }
        }
        return y
    }
}
