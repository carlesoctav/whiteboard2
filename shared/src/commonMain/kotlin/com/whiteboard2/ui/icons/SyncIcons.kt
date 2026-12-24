package com.whiteboard2.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

object SyncIcons {

    /**
     * Crisp tablet-to-desktop-monitor mirror/cast vector icon (24x24 viewport).
     * Foreground tablet (bottom-left) casting via a diagonal arrow into a desktop monitor (top-right).
     */
    val MirrorToDesktop: ImageVector by lazy {
        ImageVector.Builder(
            name = "MirrorToDesktop",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            // Desktop monitor frame (open bottom-left around the foreground tablet)
            strokePath {
                moveTo(7f, 9f)
                verticalLineTo(5.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 8.5f, 4f)
                horizontalLineTo(20f)
                arcTo(1.5f, 1.5f, 0f, false, true, 21.5f, 5.5f)
                verticalLineTo(13.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 20f, 15f)
                horizontalLineTo(12.5f)
            }
            // Monitor stand stem & base
            strokePath {
                moveTo(15.5f, 15f)
                verticalLineTo(18f)
                moveTo(12.5f, 18f)
                horizontalLineTo(18.5f)
            }
            // Foreground tablet slate (bottom-left)
            strokePath {
                moveTo(3.5f, 11f)
                horizontalLineTo(8.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 10f, 12.5f)
                verticalLineTo(19.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 8.5f, 21f)
                horizontalLineTo(3.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 2f, 19.5f)
                verticalLineTo(12.5f)
                arcTo(1.5f, 1.5f, 0f, false, true, 3.5f, 11f)
                close()
            }
            // Diagonal cast/mirror arrow inside monitor pointing up-right
            strokePath(strokeWidth = 1.8f) {
                moveTo(13f, 11.5f)
                lineTo(17.5f, 7f)
                moveTo(14.5f, 7f)
                horizontalLineTo(17.5f)
                verticalLineTo(10f)
            }
        }.build()
    }

    private inline fun ImageVector.Builder.strokePath(
        strokeWidth: Float = 1.9f,
        block: PathBuilder.() -> Unit,
    ) {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block,
        )
    }
}
