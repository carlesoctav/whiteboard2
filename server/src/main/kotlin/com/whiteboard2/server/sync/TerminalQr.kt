package com.whiteboard2.server.sync

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

object TerminalQr {
    /**
     * Renders [content] as a scannable Unicode half-block (`▀`, `▄`, `█`, ` `) QR code.
     *
     * By default [invert] is true so dark terminals display dark QR modules (` `) inside
     * a bright quiet-zone frame (`█`).
     */
    fun render(content: String, quietZone: Int = 2, invert: Boolean = true): String {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L,
            EncodeHintType.MARGIN to quietZone,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
        val width = matrix.width
        val height = matrix.height
        val sb = StringBuilder((width + 1) * ((height + 1) / 2))
        var y = 0
        while (y < height) {
            if (y > 0) sb.append('\n')
            for (x in 0 until width) {
                val topModule = matrix.get(x, y)
                val bottomModule = if (y + 1 < height) matrix.get(x, y + 1) else false
                val topLit = if (invert) !topModule else topModule
                val bottomLit = if (invert) !bottomModule else bottomModule
                sb.append(
                    when {
                        topLit && bottomLit -> '█'
                        topLit -> '▀'
                        bottomLit -> '▄'
                        else -> ' '
                    },
                )
            }
            y += 2
        }
        return sb.toString()
    }
}
