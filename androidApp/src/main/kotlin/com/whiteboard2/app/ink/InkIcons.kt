package com.whiteboard2.app.ink

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

object InkIcons {

    val Pen: ImageVector by lazy {
        lucideIcon("Pen") {
            strokePath {
                moveTo(17f, 3f)
                arcTo(2.83f, 2.83f, 0f, false, true, 21f, 7f)
                lineTo(7.5f, 20.5f)
                lineTo(2f, 22f)
                lineTo(3.5f, 16.5f)
                close()
            }
            strokePath {
                moveTo(15f, 5f)
                lineTo(19f, 9f)
            }
        }
    }

    val Highlighter: ImageVector by lazy {
        lucideIcon("Highlighter") {
            strokePath {
                moveTo(9f, 11f)
                lineTo(15f, 17f)
            }
            strokePath {
                moveTo(22f, 12f)
                lineTo(17.4f, 16.6f)
                arcTo(2f, 2f, 0f, false, true, 14.6f, 16.6f)
                lineTo(10.4f, 12.4f)
                arcTo(2f, 2f, 0f, false, true, 10.4f, 9.6f)
                lineTo(15f, 5f)
            }
            strokePath {
                moveTo(10.5f, 12.5f)
                lineTo(6f, 17f)
                lineTo(4f, 21f)
                lineTo(8f, 19f)
                lineTo(12.5f, 14.5f)
            }
        }
    }

    val Eraser: ImageVector by lazy {
        lucideIcon("Eraser") {
            strokePath {
                moveTo(7f, 21f)
                horizontalLineTo(21f)
            }
            strokePath {
                moveTo(2.7f, 13.7f)
                arcTo(2.4f, 2.4f, 0f, false, true, 2.7f, 10.3f)
                lineTo(10.3f, 2.7f)
                arcTo(2.4f, 2.4f, 0f, false, true, 13.7f, 2.7f)
                lineTo(20.3f, 9.3f)
                arcTo(2.4f, 2.4f, 0f, false, true, 20.3f, 12.7f)
                lineTo(12f, 21f)
                horizontalLineTo(7f)
                close()
            }
            strokePath {
                moveTo(8f, 5f)
                lineTo(17f, 14f)
            }
        }
    }

    val Line: ImageVector by lazy {
        lucideIcon("Line") {
            strokePath {
                moveTo(5f, 19f)
                lineTo(19f, 5f)
            }
        }
    }

    val Arrow: ImageVector by lazy {
        lucideIcon("Arrow") {
            strokePath {
                moveTo(5f, 19f)
                lineTo(19f, 5f)
            }
            strokePath {
                moveTo(10f, 5f)
                horizontalLineTo(19f)
                verticalLineTo(14f)
            }
        }
    }

    val Rect: ImageVector by lazy {
        lucideIcon("Rect") {
            strokePath {
                moveTo(5f, 5f)
                horizontalLineTo(19f)
                arcTo(2f, 2f, 0f, false, true, 21f, 7f)
                verticalLineTo(17f)
                arcTo(2f, 2f, 0f, false, true, 19f, 19f)
                horizontalLineTo(5f)
                arcTo(2f, 2f, 0f, false, true, 3f, 17f)
                verticalLineTo(7f)
                arcTo(2f, 2f, 0f, false, true, 5f, 5f)
                close()
            }
        }
    }

    val Circle: ImageVector by lazy {
        lucideIcon("Circle") {
            strokePath {
                moveTo(21f, 12f)
                arcTo(9f, 9f, 0f, true, true, 3f, 12f)
                arcTo(9f, 9f, 0f, true, true, 21f, 12f)
                close()
            }
        }
    }

    val Undo: ImageVector by lazy {
        lucideIcon("Undo") {
            strokePath {
                moveTo(9f, 14f)
                lineTo(4f, 9f)
                lineTo(9f, 4f)
            }
            strokePath {
                moveTo(4f, 9f)
                horizontalLineTo(14.5f)
                arcTo(5.5f, 5.5f, 0f, false, true, 20f, 14.5f)
                arcTo(5.5f, 5.5f, 0f, false, true, 14.5f, 20f)
                horizontalLineTo(11f)
            }
        }
    }

    val Redo: ImageVector by lazy {
        lucideIcon("Redo") {
            strokePath {
                moveTo(15f, 14f)
                lineTo(20f, 9f)
                lineTo(15f, 4f)
            }
            strokePath {
                moveTo(20f, 9f)
                horizontalLineTo(9.5f)
                arcTo(5.5f, 5.5f, 0f, false, false, 4f, 14.5f)
                arcTo(5.5f, 5.5f, 0f, false, false, 9.5f, 20f)
                horizontalLineTo(13f)
            }
        }
    }

    val Clear: ImageVector by lazy {
        lucideIcon("Clear") {
            strokePath {
                moveTo(3f, 6f)
                horizontalLineTo(21f)
            }
            strokePath {
                moveTo(8f, 6f)
                verticalLineTo(4f)
                arcTo(2f, 2f, 0f, false, true, 10f, 2f)
                horizontalLineTo(14f)
                arcTo(2f, 2f, 0f, false, true, 16f, 4f)
                verticalLineTo(6f)
            }
            strokePath {
                moveTo(19f, 6f)
                lineTo(18f, 20f)
                arcTo(2f, 2f, 0f, false, true, 16f, 22f)
                horizontalLineTo(8f)
                arcTo(2f, 2f, 0f, false, true, 6f, 20f)
                lineTo(5f, 6f)
            }
            strokePath {
                moveTo(10f, 11f)
                verticalLineTo(17f)
            }
            strokePath {
                moveTo(14f, 11f)
                verticalLineTo(17f)
            }
        }
    }

    val PenConfig: ImageVector by lazy {
        lucideIcon("PenConfig") {
            strokePath {
                moveTo(21f, 5f)
                horizontalLineTo(14f)
                moveTo(10f, 5f)
                horizontalLineTo(3f)
                moveTo(14f, 3f)
                verticalLineTo(7f)
            }
            strokePath {
                moveTo(21f, 12f)
                horizontalLineTo(12f)
                moveTo(8f, 12f)
                horizontalLineTo(3f)
                moveTo(8f, 10f)
                verticalLineTo(14f)
            }
            strokePath {
                moveTo(21f, 19f)
                horizontalLineTo(16f)
                moveTo(12f, 19f)
                horizontalLineTo(3f)
                moveTo(16f, 17f)
                verticalLineTo(21f)
            }
        }
    }

    val ChevronLeft: ImageVector by lazy {
        lucideIcon("ChevronLeft") {
            strokePath {
                moveTo(15f, 18f)
                lineTo(9f, 12f)
                lineTo(15f, 6f)
            }
        }
    }

    val ChevronRight: ImageVector by lazy {
        lucideIcon("ChevronRight") {
            strokePath {
                moveTo(9f, 18f)
                lineTo(15f, 12f)
                lineTo(9f, 6f)
            }
        }
    }

    val Plus: ImageVector by lazy {
        lucideIcon("Plus") {
            strokePath {
                moveTo(12f, 5f)
                verticalLineTo(19f)
            }
            strokePath {
                moveTo(5f, 12f)
                horizontalLineTo(19f)
            }
        }
    }

    val Minus: ImageVector by lazy {
        lucideIcon("Minus") {
            strokePath {
                moveTo(5f, 12f)
                horizontalLineTo(19f)
            }
        }
    }

    val ChevronUp: ImageVector by lazy {
        lucideIcon("ChevronUp") {
            strokePath {
                moveTo(18f, 15f)
                lineTo(12f, 9f)
                lineTo(6f, 15f)
            }
        }
    }

    val ChevronDown: ImageVector by lazy {
        lucideIcon("ChevronDown") {
            strokePath {
                moveTo(6f, 9f)
                lineTo(12f, 15f)
                lineTo(18f, 9f)
            }
        }
    }

    val BgBlank: ImageVector by lazy {
        lucideIcon("BgBlank") {
            strokePath {
                moveTo(6f, 4f)
                horizontalLineTo(18f)
                arcTo(2f, 2f, 0f, false, true, 20f, 6f)
                verticalLineTo(18f)
                arcTo(2f, 2f, 0f, false, true, 18f, 20f)
                horizontalLineTo(6f)
                arcTo(2f, 2f, 0f, false, true, 4f, 18f)
                verticalLineTo(6f)
                arcTo(2f, 2f, 0f, false, true, 6f, 4f)
                close()
            }
        }
    }

    val BgDots: ImageVector by lazy {
        lucideIcon("BgDots") {
            val coords = floatArrayOf(6f, 12f, 18f)
            val r = 1.4f
            fillPath {
                for (cx in coords) {
                    for (cy in coords) {
                        moveTo(cx + r, cy)
                        arcTo(r, r, 0f, true, true, cx - r, cy)
                        arcTo(r, r, 0f, true, true, cx + r, cy)
                        close()
                    }
                }
            }
        }
    }

    val BgGrid: ImageVector by lazy {
        lucideIcon("BgGrid") {
            strokePath {
                moveTo(3f, 9f)
                horizontalLineTo(21f)
                moveTo(3f, 15f)
                horizontalLineTo(21f)
                moveTo(9f, 3f)
                verticalLineTo(21f)
                moveTo(15f, 3f)
                verticalLineTo(21f)
            }
        }
    }

    val BgRuled: ImageVector by lazy {
        lucideIcon("BgRuled") {
            strokePath {
                moveTo(4f, 6f)
                horizontalLineTo(20f)
                moveTo(4f, 12f)
                horizontalLineTo(20f)
                moveTo(4f, 18f)
                horizontalLineTo(20f)
            }
        }
    }

    val BgAxes: ImageVector by lazy {
        lucideIcon("BgAxes") {
            strokePath {
                moveTo(3f, 12f)
                horizontalLineTo(21f)
            }
            strokePath {
                moveTo(12f, 21f)
                verticalLineTo(3f)
            }
            strokePath {
                moveTo(9.5f, 5.5f)
                lineTo(12f, 3f)
                lineTo(14.5f, 5.5f)
            }
            strokePath {
                moveTo(18.5f, 9.5f)
                lineTo(21f, 12f)
                lineTo(18.5f, 14.5f)
            }
        }
    }

    private inline fun lucideIcon(
        name: String,
        block: ImageVector.Builder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(block).build()

    private inline fun ImageVector.Builder.strokePath(
        strokeWidth: Float = 2f,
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

    val Lasso: ImageVector by lazy {
        lucideIcon("Lasso") {
            strokePath {
                moveTo(7f, 22f)
                arcTo(5f, 5f, 0f, false, true, 5f, 18f)
                arcTo(7f, 5f, 0f, true, true, 19f, 11f)
                arcTo(7f, 5f, 0f, false, true, 9f, 15.8f)
            }
            strokePath {
                moveTo(5f, 16f)
                arcTo(2f, 2f, 0f, true, true, 5f, 20f)
                arcTo(2f, 2f, 0f, true, true, 5f, 16f)
            }
        }
    }

    private inline fun ImageVector.Builder.fillPath(
        block: PathBuilder.() -> Unit,
    ) {
        path(
            fill = SolidColor(Color.Black),
            stroke = null,
            pathBuilder = block,
        )
    }
}

fun InkTool.icon(): ImageVector = when (this) {
    InkTool.PEN -> InkIcons.Pen
    InkTool.HIGHLIGHTER -> InkIcons.Highlighter
    InkTool.ERASER -> InkIcons.Eraser
    InkTool.LASSO -> InkIcons.Lasso
    InkTool.LINE -> InkIcons.Line
    InkTool.ARROW -> InkIcons.Arrow
    InkTool.RECT -> InkIcons.Rect
    InkTool.CIRCLE -> InkIcons.Circle
}

fun PaperTemplate.icon(): ImageVector = when (this) {
    PaperTemplate.BLANK -> InkIcons.BgBlank
    PaperTemplate.DOTS -> InkIcons.BgDots
    PaperTemplate.GRID -> InkIcons.BgGrid
    PaperTemplate.RULED -> InkIcons.BgRuled
    PaperTemplate.AXES -> InkIcons.BgAxes
}
