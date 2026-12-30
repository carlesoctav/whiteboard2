package com.whiteboard2.app.ink

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.InputToolType
import androidx.ink.geometry.AffineTransform
import androidx.ink.geometry.Intersection.intersects
import androidx.ink.geometry.MutableParallelogram
import androidx.ink.geometry.MutableSegment
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import androidx.input.motionprediction.MotionEventPredictor
import com.whiteboard2.model.newPageId
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Jetpack Ink (`androidx.ink` 1.0.0) low-latency stylus drawing surface.
 *
 * - Child 0 ([DryInkView]): hardware-accelerated [View] drawing paper templates, committed
 *   Jetpack Ink [Stroke]s via [CanvasStrokeRenderer], vector shapes, and the live eraser ring.
 * - Child 1 ([InProgressStrokesView]): official Jetpack Ink wet-ink overlay with
 *   [requestUnbufferedDispatch] and [MotionEventPredictor], committing finished strokes to
 *   [DryInkView] in the same UI thread run loop for zero-flicker handoff.
 * - Whole-stroke eraser powered by C++ `ink-geometry` [MutableParallelogram] intersection in
 *   logical `860f` sheet coordinates.
 */
class InkCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    companion object {
        private const val ERASER_LOGICAL_RADIUS = 16f
        private const val MAX_LOCAL_HISTORY = 50
        private const val MAX_IMAGE_CACHE_BYTES = 160L * 1024 * 1024

        private const val MIN_IMAGE_WIDTH = 60f
        private const val DELETE_BADGE_RADIUS = 15f
        private const val DELETE_BADGE_HIT_RADIUS = 24f
        private const val RESIZE_HANDLE_RADIUS = 12f
        private const val RESIZE_HANDLE_HIT_RADIUS = 24f
        private const val SELECTION_ACCENT_COLOR = 0xFF3B82F6.toInt()
        private const val DELETE_BADGE_COLOR = 0xFFEF4444.toInt()
        private const val EDGE_HOLD_ZONE_LOGICAL = 48f
        private const val EDGE_HOLD_DURATION_MS = 650L
        private const val EDGE_GLOW_OUTER_COLOR = 0x443B82F6
        private const val EDGE_GLOW_INNER_COLOR = 0xBB3B82F6.toInt()

        private const val FINGER_SWIPE_TOUCH_SLOP_DP = 24f
        private const val FINGER_SWIPE_PREVIEW_MIN_DP = 16f
        private const val HORIZONTAL_SWIPE_COMMIT_DP = 64f
        private const val VERTICAL_SWIPE_COMMIT_DP = 88f
        private const val TOP_BAR_TAP_ZONE_DP = 96f
        private const val TOP_BAR_TAP_SLOP_DP = 18f
        private const val TOP_BAR_TAP_MAX_MS = 300L
        private const val PAGE_SLIDE_INCOMING_FRACTION = 0.22f
        private const val PAGE_SLIDE_COMMIT_DURATION_MS = 180L
        private const val PAGE_SLIDE_CANCEL_DURATION_MS = 140L
        private const val PAGE_SLIDE_COMMIT_INTERPOLATOR_FACTOR = 2.0f
        private const val PAGE_SLIDE_CANCEL_INTERPOLATOR_FACTOR = 1.8f
        private const val MIN_PAGE_SLIDE_DELTA_PX = 0.5f

        private const val DEFAULT_DARK_BG = 0xFF16181C.toInt()
        private const val DEFAULT_DARK_GRID = 0x26ECEEF2
        private const val DEFAULT_DARK_INK = 0xFFECEEF2.toInt()

        private const val DEFAULT_LIGHT_BG = 0xFFFFFFFF.toInt()
        private const val DEFAULT_LIGHT_GRID = 0x241A1A2E
        private const val DEFAULT_LIGHT_INK = 0xFF1A1A2E.toInt()

        /**
         * Thread-private [CanvasStrokeRenderer] instances for off-UI-thread [renderPageToCanvas]
         * calls (e.g. concurrent thumbnail rendering on `Dispatchers.Default` and PDF export on
         * `Dispatchers.IO`).
         */
        private val offscreenStrokeRenderer: ThreadLocal<CanvasStrokeRenderer> =
            ThreadLocal.withInitial { CanvasStrokeRenderer.create() }

        /**
         * Thread-safe rendering of a single [InkPage] onto an arbitrary Android [Canvas]
         * (including software `RGB_565` bitmaps and `PdfDocument.Page.canvas`).
         */
        fun renderPageToCanvas(
            canvas: Canvas,
            page: InkPage,
            widthPx: Float,
            heightPx: Float,
            printLightMode: Boolean = true,
            paperTemplate: PaperTemplate = page.background,
        ) {
            if (widthPx <= 0f || heightPx <= 0f) return
            val paints = RenderPaintSet()
            val bgColor = if (printLightMode) DEFAULT_LIGHT_BG else DEFAULT_DARK_BG
            val gridColor = if (printLightMode) DEFAULT_LIGHT_GRID else DEFAULT_DARK_GRID
            val defaultInk = if (printLightMode) DEFAULT_LIGHT_INK else DEFAULT_DARK_INK

            val strokeCount = page.strokes.size
            val decodedFreehand = arrayOfNulls<Stroke>(strokeCount)
            var maxY = 0f
            for (img in page.images) {
                val bottom = img.y + img.height
                if (bottom.isFinite() && bottom > maxY) maxY = bottom
            }
            for (i in 0 until strokeCount) {
                val stroke = page.strokes[i]
                if (stroke.tool == InkTool.ERASER) continue
                if (isFreehandInkTool(stroke.tool)) {
                    val inkStroke = buildInkStroke(
                        inkStroke = stroke,
                        isLightSurface = printLightMode,
                        defaultInkArgb = defaultInk,
                    ) ?: continue
                    decodedFreehand[i] = inkStroke
                    val yMax = inkStroke.shape.computeBoundingBox()?.yMax
                    if (yMax != null && yMax.isFinite() && yMax > maxY) {
                        maxY = yMax
                    }
                } else {
                    val pts = stroke.points
                    for (j in 0 until pts.size) {
                        val y = pts[j].y
                        if (y.isFinite() && y > maxY) maxY = y
                    }
                }
            }
            val baseScale = widthPx / PORTRAIT_SHEET_WIDTH
            val sheetLogicalH = heightPx / baseScale
            val scale = if (maxY > sheetLogicalH) heightPx / maxY else baseScale
            val logicalToCanvas = Matrix().apply { setScale(scale, scale) }

            paints.fillPaint.color = bgColor
            canvas.drawRect(0f, 0f, widthPx, heightPx, paints.fillPaint)
            drawBackground(
                canvas = canvas,
                w = widthPx,
                h = heightPx,
                scale = scale,
                template = paperTemplate,
                gridColor = gridColor,
                lightTheme = printLightMode,
                paints = paints,
            )

            for (img in page.images) {
                val bmp = BitmapFactory.decodeByteArray(img.pngBytes, 0, img.pngBytes.size) ?: continue
                paints.reusableImageRect.set(
                    img.x * scale,
                    img.y * scale,
                    (img.x + img.width) * scale,
                    (img.y + img.height) * scale,
                )
                canvas.drawBitmap(bmp, null, paints.reusableImageRect, paints.bitmapPaint)
                bmp.recycle()
            }

            val strokeRenderer = offscreenStrokeRenderer.get()!!
            var inLogicalMatrix = false
            for (i in 0 until strokeCount) {
                val stroke = page.strokes[i]
                if (stroke.tool == InkTool.ERASER) continue
                val inkStroke = decodedFreehand[i]
                if (inkStroke != null) {
                    if (!inLogicalMatrix) {
                        canvas.save()
                        canvas.concat(logicalToCanvas)
                        inLogicalMatrix = true
                    }
                    strokeRenderer.draw(canvas, inkStroke, logicalToCanvas)
                } else if (!isFreehandInkTool(stroke.tool) && stroke.points.isNotEmpty()) {
                    if (inLogicalMatrix) {
                        canvas.restore()
                        inLogicalMatrix = false
                    }
                    val argb = resolveStrokeColorArgb(stroke.color, printLightMode, defaultInk)
                    drawShapePrimitives(
                        canvas = canvas,
                        scale = scale,
                        tool = stroke.tool,
                        colorArgb = argb,
                        strokeSize = stroke.size,
                        pts = stroke.points,
                        paints = paints,
                    )
                }
            }
            if (inLogicalMatrix) {
                canvas.restore()
            }
        }

        private fun isColorLight(argb: Int): Boolean {
            val r = Color.red(argb)
            val g = Color.green(argb)
            val b = Color.blue(argb)
            return (0.2126f * r + 0.7152f * g + 0.0722f * b) >= 128f
        }

        private fun drawBackground(
            canvas: Canvas,
            w: Float,
            h: Float,
            scale: Float,
            template: PaperTemplate,
            gridColor: Int,
            lightTheme: Boolean,
            paints: RenderPaintSet,
        ) {
            when (template) {
                PaperTemplate.BLANK -> Unit
                PaperTemplate.DOTS -> {
                    paints.dotPaint.color = gridColor
                    val spacing = 24f * scale
                    val radius = max(1.25f, 1.05f * scale)
                    var x = spacing
                    while (x < w) {
                        var y = spacing
                        while (y < h) {
                            canvas.drawCircle(x, y, radius, paints.dotPaint)
                            y += spacing
                        }
                        x += spacing
                    }
                }
                PaperTemplate.GRID -> {
                    val step = 32f * scale
                    paints.gridPaint.color = gridColor
                    paints.gridPaint.strokeWidth = max(1f, 1.0f * scale)
                    var x = step
                    while (x < w) {
                        canvas.drawLine(x, 0f, x, h, paints.gridPaint)
                        x += step
                    }
                    var y = step
                    while (y < h) {
                        canvas.drawLine(0f, y, w, y, paints.gridPaint)
                        y += step
                    }
                }
                PaperTemplate.RULED -> {
                    val step = 32f * scale
                    paints.gridPaint.color = gridColor
                    paints.gridPaint.strokeWidth = max(1f, 1.0f * scale)
                    var y = step
                    while (y < h) {
                        canvas.drawLine(0f, y, w, y, paints.gridPaint)
                        y += step
                    }
                    val marginX = 64f * scale
                    if (marginX < w) {
                        paints.axesPaint.color = if (lightTheme) 0x38A51C30 else 0x48E85D75
                        paints.axesPaint.strokeWidth = max(1.25f, 1.0f * scale)
                        canvas.drawLine(marginX, 0f, marginX, h, paints.axesPaint)
                    }
                }
                PaperTemplate.AXES -> {
                    val cx = w * 0.5f
                    val cy = h * 0.5f
                    val step = 32f * scale

                    paints.gridPaint.color = gridColor
                    paints.gridPaint.strokeWidth = max(1f, 1.0f * scale)
                    var x = cx % step
                    while (x < w) {
                        canvas.drawLine(x, 0f, x, h, paints.gridPaint)
                        x += step
                    }
                    var y = cy % step
                    while (y < h) {
                        canvas.drawLine(0f, y, w, y, paints.gridPaint)
                        y += step
                    }

                    paints.axesPaint.color = if (lightTheme) 0x4EA51C30 else 0x62E85D75
                    paints.axesPaint.strokeWidth = max(1.5f, 1.25f * scale)
                    canvas.drawLine(0f, cy, w, cy, paints.axesPaint)
                    canvas.drawLine(cx, 0f, cx, h, paints.axesPaint)
                }
            }
        }

        private fun drawShapePrimitives(
            canvas: Canvas,
            scale: Float,
            tool: InkTool,
            colorArgb: Int,
            strokeSize: Float,
            pts: List<InkPoint>,
            paints: RenderPaintSet,
        ) {
            if (pts.isEmpty()) return
            val start = pts.first()
            val end = pts.last()
            val sx = start.x * scale
            val sy = start.y * scale
            val ex = end.x * scale
            val ey = end.y * scale
            paints.strokePaint.color = colorArgb
            paints.strokePaint.strokeWidth = max(2f, strokeSize * 0.55f) * scale

            when (tool) {
                InkTool.LINE -> {
                    canvas.drawLine(sx, sy, ex, ey, paints.strokePaint)
                }
                InkTool.ARROW -> {
                    paints.fillPaint.color = colorArgb
                    canvas.drawLine(sx, sy, ex, ey, paints.strokePaint)

                    val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
                    val headLen = max(10f, strokeSize * 2.4f) * scale
                    val leftX = (ex - headLen * cos(angle - PI / 6.0)).toFloat()
                    val leftY = (ey - headLen * sin(angle - PI / 6.0)).toFloat()
                    val rightX = (ex - headLen * cos(angle + PI / 6.0)).toFloat()
                    val rightY = (ey - headLen * sin(angle + PI / 6.0)).toFloat()

                    paints.reusableHeadPath.reset()
                    paints.reusableHeadPath.moveTo(ex, ey)
                    paints.reusableHeadPath.lineTo(leftX, leftY)
                    paints.reusableHeadPath.lineTo(rightX, rightY)
                    paints.reusableHeadPath.close()
                    canvas.drawPath(paints.reusableHeadPath, paints.fillPaint)
                }
                InkTool.RECT -> {
                    val left = min(sx, ex)
                    val right = max(sx, ex)
                    val top = min(sy, ey)
                    val bottom = max(sy, ey)
                    canvas.drawRect(left, top, max(right, left + 1f), max(bottom, top + 1f), paints.strokePaint)
                }
                InkTool.CIRCLE -> {
                    val left = min(sx, ex)
                    val right = max(sx, ex)
                    val top = min(sy, ey)
                    val bottom = max(sy, ey)
                    canvas.drawOval(left, top, max(right, left + 1f), max(bottom, top + 1f), paints.strokePaint)
                }
                InkTool.PEN, InkTool.HIGHLIGHTER, InkTool.ERASER -> Unit
            }
        }
    }

    // -----------------------------------------------------------------------
    // Public Configuration & Callbacks
    // -----------------------------------------------------------------------

    var activeTool: InkTool = InkTool.PEN
    var activeSwatchIndex: Int = 0
    var activeColorHex: String? = null
    var activeSize: Float = INK_SIZES[0].size // S = 3.0f
    var penOnlyMode: Boolean = true
    var penBindings: PenButtonBindings = PenButtonBindings()
    var captureButtonLearnMode: Boolean = false

    /** Fired on stroke commit, erase, undo, redo, page add/delete, template change, or clear. */
    var onDocumentMutated: (() -> Unit)? = null

    /** Fired with `true` when an active drawing/erasing gesture begins, and `false` when it ends. */
    var onWritingStateChanged: ((Boolean) -> Unit)? = null

    /** Fired when the active page or page count changes (with optional toast message). */
    var onPageChanged: ((activePage: Int, totalPages: Int, toast: String?) -> Unit)? = null

    /** Fired whenever local undo/redo availability changes on the active page. */
    var onUndoRedoStateChanged: ((canUndo: Boolean, canRedo: Boolean) -> Unit)? = null

    /** Fired on a palm-proof two-finger tap in pen-only mode. */
    var onToolbarToggleRequested: (() -> Unit)? = null

    /** Fired on a clean single-finger tap in the top navbar zone in pen-only mode (never triggered by stylus). */
    var onTopBarTapRequested: (() -> Unit)? = null

    /** Fired during a pen-only finger swipe with the preview pill label (or null when cleared). */
    var onSwipePreviewChanged: ((String?) -> Unit)? = null

    /** What a swipe up opens. */
    var swipeUpLabel: String = "Sources"

    /** Fired on a clean single-finger upward swipe in pen-only mode (to open Course Material / Problem Space). */
    var onSwipeUpRequested: (() -> Unit)? = null

    /** Fired on a clean single-finger downward swipe in pen-only mode. */
    var onSwipeDownRequested: (() -> Unit)? = null

    /** Fired when a stylus barrel button mapped to UNDO or REDO is pressed. */
    var onStylusButtonTriggered: ((PenButtonAction) -> Unit)? = null

    /** Fired while [captureButtonLearnMode] is enabled and a stylus MotionEvent button is detected. */
    var onStylusMotionButtonDetected: ((isPrimary: Boolean) -> Unit)? = null

    // Real-time sync outbound callbacks (fired ONLY for local user actions, never from applyRemote* or loadDocument)
    var onWetStrokeBegin: ((page: PageRef, strokeId: String, tool: InkTool, color: String, size: Float, point: InkPoint) -> Unit)? = null
    var onWetStrokePoints: ((page: PageRef, strokeId: String, points: List<InkPoint>) -> Unit)? = null
    var onWetStrokeEnd: ((page: PageRef, strokeId: String) -> Unit)? = null
    var onStrokeCommitted: ((page: PageRef, stroke: InkStroke) -> Unit)? = null
    var onStrokesErased: ((page: PageRef, strokeIds: List<String>) -> Unit)? = null
    var onUndoRedoDelta: ((page: PageRef, added: List<InkStroke>, removedIds: List<String>) -> Unit)? = null
    var onPageAdded: ((pageId: String, background: PaperTemplate) -> Unit)? = null
    var onPageDeleted: ((page: PageRef, wasEmpty: Boolean) -> Unit)? = null
    var onPageSelectedByUser: ((pageIndex: Int) -> Unit)? = null
    var onPageCleared: ((page: PageRef, strokeIds: List<String>) -> Unit)? = null
    var onPaperTemplateChanged: ((pageIndex: Int, background: PaperTemplate) -> Unit)? = null
    var onImageAdded: ((page: PageRef, image: InkImage) -> Unit)? = null
    var onImageUpdated: ((page: PageRef, image: InkImage) -> Unit)? = null
    var onImageDeleted: ((page: PageRef, imageId: String) -> Unit)? = null
    var onImageMovedAcrossPages: ((from: PageRef, to: PageRef, image: InkImage) -> Unit)? = null

    // -----------------------------------------------------------------------
    // Internal Stroke, Page & Renderer State
    // -----------------------------------------------------------------------

    private class CanvasStroke(
        val id: String,
        val tool: InkTool,
        val color: String,
        val size: Float,
        var inkStroke: Stroke?,
        val shapePoints: List<InkPoint>?,
        var cachedEncodedInputs: String? = null,
    ) {
        fun encodedInputsOrNull(): String? {
            val freehand = inkStroke ?: return null
            return cachedEncodedInputs ?: encodeStrokeInputsBase64(freehand.inputs).also {
                cachedEncodedInputs = it
            }
        }

        fun toInkStroke(): InkStroke {
            val freehand = inkStroke
            return if (freehand != null) {
                InkStroke(
                    id = id,
                    color = color,
                    size = size,
                    tool = tool,
                    points = emptyList(),
                    encodedInputs = encodedInputsOrNull(),
                )
            } else {
                InkStroke(
                    id = id,
                    color = color,
                    size = size,
                    tool = tool,
                    points = shapePoints.orEmpty(),
                    encodedInputs = null,
                )
            }
        }
    }

    private class MutablePage(
        val id: String,
        var background: PaperTemplate,
        val strokes: MutableList<CanvasStroke>,
        val images: MutableList<InkImage> = mutableListOf(),
    )

    private class PendingWetStroke(
        val id: String,
        val pageId: String,
        val tool: InkTool,
        val colorHex: String,
        val size: Float,
        val toolType: Int,
        val startTimeMs: Long,
        val viewScale: Float,
        /** Every input so far, to commit the stroke without waiting for ink's handoff. */
        val inputs: MutableList<InkPoint> = ArrayList(),
    )

    private class InFlightShape(
        val id: String,
        val pageId: String,
        val tool: InkTool,
        val colorHex: String,
        val size: Float,
        val points: MutableList<InkPoint>,
    )

    private class RemoteActiveStroke(
        val id: String,
        val pageId: String,
        val tool: InkTool,
        val colorHex: String,
        val size: Float,
        val points: MutableList<InkPoint>,
    )

    private sealed interface LocalUndoDelta {
        data class Added(val strokes: List<CanvasStroke>) : LocalUndoDelta
        data class Removed(val strokes: List<CanvasStroke>) : LocalUndoDelta

        /**
         * A picture was pasted ([before] is null), deleted ([after] is null), moved or resized.
         * The page ids differ if it was dragged to another page.
         */
        data class ImageChanged(
            val before: InkImage?,
            val after: InkImage?,
            val beforePageId: String,
            val afterPageId: String = beforePageId,
        ) : LocalUndoDelta
    }

    private enum class ImageGestureMode {
        NONE,
        DRAGGING,
        RESIZING,
    }

    private class RenderPaintSet {
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val gridPaint = Paint().apply {
            style = Paint.Style.STROKE
            isAntiAlias = false
        }
        val axesPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        val eraserCursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val selectionStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = SELECTION_ACCENT_COLOR
            strokeWidth = 2.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
        }
        val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        val reusableImageRect = RectF()
        val reusableSelectionRect = RectF()
        val reusableHeadPath = Path()
        val reusableStrokePath = Path()
    }

    private inner class DryInkView(context: Context) : View(context) {
        override fun onDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return

            val scale = viewScale
            val page = currentPage()

            canvas.drawBitmap(ensureBackgroundBitmap(w, h, page.background), 0f, 0f, null)

            for (i in 0 until page.images.size) {
                val img = page.images[i]
                val bmp = getOrDecodeImageBitmap(img) ?: continue
                val drawX: Float
                val drawY: Float
                val drawW: Float
                val drawH: Float
                if (img.id == selectedImageId && imageGestureMode == ImageGestureMode.RESIZING) {
                    drawX = img.x
                    drawY = img.y
                    drawW = resizeCurWidth
                    drawH = resizeCurHeight
                } else if (img.id == selectedImageId && imageGestureMode == ImageGestureMode.DRAGGING) {
                    drawX = img.x + imageDragOffsetX
                    drawY = img.y + imageDragOffsetY
                    drawW = img.width
                    drawH = img.height
                } else {
                    drawX = img.x
                    drawY = img.y
                    drawW = img.width
                    drawH = img.height
                }
                uiPaints.reusableImageRect.set(
                    drawX * scale,
                    drawY * scale,
                    (drawX + drawW) * scale,
                    (drawY + drawH) * scale,
                )
                canvas.drawBitmap(bmp, null, uiPaints.reusableImageRect, uiPaints.bitmapPaint)
            }

            var inLogicalMatrix = false
            for (i in 0 until page.strokes.size) {
                val item = page.strokes[i]
                val inkStroke = item.inkStroke
                if (inkStroke != null) {
                    if (!inLogicalMatrix) {
                        canvas.save()
                        canvas.concat(logicalToViewMatrix)
                        inLogicalMatrix = true
                    }
                    dryStrokeRenderer.draw(canvas, inkStroke, logicalToViewMatrix)
                } else {
                    if (inLogicalMatrix) {
                        canvas.restore()
                        inLogicalMatrix = false
                    }
                    val argb = resolveStrokeColorArgb(item.color, isLightTheme, defaultInkColor)
                    drawShapePrimitives(
                        canvas = canvas,
                        scale = scale,
                        tool = item.tool,
                        colorArgb = argb,
                        strokeSize = item.size,
                        pts = item.shapePoints.orEmpty(),
                        paints = uiPaints,
                    )
                }
            }
            if (inLogicalMatrix) {
                canvas.restore()
            }

            val shape = inFlightShape
            if (shape != null && shape.pageId == page.id && shape.points.isNotEmpty()) {
                val argb = resolveStrokeColorArgb(shape.colorHex, isLightTheme, defaultInkColor)
                drawShapePrimitives(
                    canvas = canvas,
                    scale = scale,
                    tool = shape.tool,
                    colorArgb = argb,
                    strokeSize = shape.size,
                    pts = shape.points,
                    paints = uiPaints,
                )
            }

            if (remoteActiveStrokes.isNotEmpty()) {
                for (remote in remoteActiveStrokes.values) {
                    if (remote.pageId != page.id || remote.points.isEmpty()) continue
                    drawRemoteActiveStroke(canvas, scale, remote)
                }
            }

            if (gestureTool == InkTool.ERASER && !currentEraserX.isNaN() && !currentEraserY.isNaN()) {
                uiPaints.eraserCursorPaint.color =
                    if (isLightTheme) 0x88A51C30.toInt() else 0x99E85D75.toInt()
                canvas.drawCircle(
                    currentEraserX,
                    currentEraserY,
                    ERASER_LOGICAL_RADIUS * scale,
                    uiPaints.eraserCursorPaint,
                )
            }

            drawImageSelectionOverlay(canvas, scale, w.toFloat(), h.toFloat())
        }
    }

    private val dryInkView = DryInkView(context)
    private val inProgressStrokesView = InProgressStrokesView(context)
    private val dryStrokeRenderer: CanvasStrokeRenderer = CanvasStrokeRenderer.create()
    private val uiPaints = RenderPaintSet()

    // Cached paper template bitmap for DryInkView (avoid re-drawing 1,000+ dots per frame)
    private var backgroundBitmap: Bitmap? = null
    private var backgroundCanvas: Canvas? = null
    private var cachedBgTemplate: PaperTemplate? = null
    private var cachedBgColor: Int = 0
    private var cachedBgGridColor: Int = 0
    private var cachedBgLightTheme: Boolean = false
    private var finishedListenerRegistered: Boolean = false

    // Logical (860f sheet) <-> View (pixels) transforms
    private val identityMatrix = Matrix()
    private val logicalToViewMatrix = Matrix()
    private val viewToLogicalMatrix = Matrix()
    private var viewScale: Float = 1f

    // Reusable C++ ink-geometry scratch objects for zero-alloc eraser hit-testing
    private val eraserSegment = MutableSegment()
    private val eraserParallelogram = MutableParallelogram()

    private var canvasBgColor: Int = DEFAULT_DARK_BG
    private var gridLineColor: Int = DEFAULT_DARK_GRID
    private var defaultInkColor: Int = DEFAULT_DARK_INK
    private var isLightTheme: Boolean = false

    private var documentVersion: Int = 2
    private var portraitSheetHeight: Float = DEFAULT_PORTRAIT_SHEET_HEIGHT
    /** Only for the moment before the first [loadDocument]. */
    private val pages: MutableList<MutablePage> = mutableListOf(emptyPage())

    /** False until there are pages that ink can be saved to. */
    private var hasDocument: Boolean = false
    private var activePageIndex: Int = 0

    private val localUndoByPage: MutableMap<String, ArrayDeque<LocalUndoDelta>> = mutableMapOf()
    private val localRedoByPage: MutableMap<String, ArrayDeque<LocalUndoDelta>> = mutableMapOf()
    /** Decoded pictures, least recently drawn first. */
    private val imageBitmapCache = LinkedHashMap<String, Bitmap>(16, 0.75f, true)

    // Stylus prediction & active gesture state
    private val motionEventPredictor: MotionEventPredictor = MotionEventPredictor.newInstance(this)
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var gestureTool: InkTool = InkTool.PEN
    private var activeInProgressStrokeId: InProgressStrokeId? = null
    private val pendingWetStrokes = WetStrokeLedger<InProgressStrokeId, PendingWetStroke>()
    private val wetInkGate = WetInkHandoffGate()
    private val resizeWetInkRunnable = Runnable { resizeWetInkWhenIdle() }
    private val recoverStuckHandoffRunnable = Runnable { recoverStuckHandoff() }
    private val remoteActiveStrokes: LinkedHashMap<String, RemoteActiveStroke> = LinkedHashMap()
    private var inFlightShape: InFlightShape? = null

    // Eraser drag tracking
    private var lastEraserX: Float = Float.NaN
    private var lastEraserY: Float = Float.NaN
    private var currentEraserX: Float = Float.NaN
    private var currentEraserY: Float = Float.NaN
    private var eraserPageId: String = ""
    private val erasedInGesture: MutableList<CanvasStroke> = mutableListOf()

    // Direct finger image selection, manipulation & cross-page edge drag (logical 860f coordinates)
    private var selectedImageId: String? = null
    private var imagePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var imageGestureMode: ImageGestureMode = ImageGestureMode.NONE
    private var imageGestureStartLogicalX: Float = 0f
    private var imageGestureStartLogicalY: Float = 0f
    private var imageLastLogicalX: Float = 0f
    private var imageLastLogicalY: Float = 0f

    /** Where a finger went down on an unselected picture, or NaN if none did. */
    private var imageTapStartX: Float = Float.NaN
    private var imageTapStartY: Float = Float.NaN
    private var imageDragOffsetX: Float = 0f
    private var imageDragOffsetY: Float = 0f
    private var resizeOrigWidth: Float = 0f
    private var resizeOrigHeight: Float = 0f
    private var resizeCurWidth: Float = 0f
    private var resizeCurHeight: Float = 0f
    private var edgeHoldSide: Int = 0
    private var edgeHoldRunnable: Runnable? = null

    // Stylus button rising-edge & palm-rejection hover/cooldown tracking
    private var lastStylusButtonState: Int = 0
    private var stylusHovering: Boolean = false
    private var lastStylusEventTimeMs: Long = 0L

    // Finger navigation & two-finger tap tracking (penOnlyMode = true)
    private var fingerPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var fingerStartX: Float = 0f
    private var fingerStartY: Float = 0f
    private var fingerDownTimeMs: Long = 0L
    private var fingerSwipeAxis: FingerSwipeAxis = FingerSwipeAxis.NONE
    private var fingerCanceled: Boolean = false
    private var twoFingerTapCandidate: Boolean = false
    private var secondFingerPointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var secondFingerStartX: Float = 0f
    private var secondFingerStartY: Float = 0f

    // Horizontal page-flip live drag & snap animation state (applied ONLY to dryInkView)
    private var pageSlideOffsetPx: Float = 0f
    private var pageSlideAnimator: ValueAnimator? = null

    private val finishedStrokesListener = object : InProgressStrokesFinishedListener {
        override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
            if (strokes.isEmpty()) return
            wetInkGate.onHandoff(SystemClock.uptimeMillis())
            val waiting = strokes.mapNotNull { (id, stroke) ->
                pendingWetStrokes.onHandoff(id)?.let { meta -> meta to stroke }
            }
            inProgressStrokesView.removeFinishedStrokes(strokes.keys)
            commitWetStrokes(waiting)
        }
    }

    /** Adds finished freehand strokes to the page they were written on and reports them. */
    private fun commitWetStrokes(strokes: List<Pair<PendingWetStroke, Stroke>>) {
        val committed = ArrayList<Pair<Int, CanvasStroke>>(strokes.size)
        for ((meta, finishedStroke) in strokes) {
            val pageIdx = pageIndexById(meta.pageId)
            if (pageIdx < 0) continue
            val page = pages[pageIdx]
            val stroke = CanvasStroke(
                id = meta.id,
                tool = meta.tool,
                color = meta.colorHex,
                size = meta.size,
                inkStroke = recolorInkStroke(
                    stroke = finishedStroke,
                    tool = meta.tool,
                    colorHex = meta.colorHex,
                    isLightSurface = isLightTheme,
                    defaultInkArgb = defaultInkColor,
                ),
                shapePoints = null,
            )
            page.strokes.add(stroke)
            pushUndoDelta(page, LocalUndoDelta.Added(listOf(stroke)))
            committed.add(pageIdx to stroke)
        }
        if (committed.isEmpty()) return

        dryInkView.invalidate()
        val committedCallback = onStrokeCommitted
        if (committedCallback != null) {
            for ((pageIdx, stroke) in committed) {
                committedCallback.invoke(ref(pageIdx), stroke.toInkStroke())
            }
        }
        val (canUndo, canRedo) = undoRedoPair()
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
        onDocumentMutated?.invoke()
    }

    /**
     * Commits every stroke that ink has not handed off yet, to the page it was written on. Call it
     * before this view shows another document. A stroke still being drawn is finished where it is.
     *
     * It never blocks: strokes are rebuilt from their recorded inputs. InProgressStrokesView.flush()
     * cannot be used, as it throws within ~500 ms after a handoff, which is when strokes wait.
     */
    fun commitPendingStrokes() {
        val activeId = activeInProgressStrokeId
        val activeStroke = activeId?.let { pendingWetStrokes.cancel(it) }
        if (activeId != null) {
            activeInProgressStrokeId = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            inProgressStrokesView.cancelStroke(activeId)
        } else if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
            finishActiveGesture(event = null) // keeps a shape, and what the eraser has erased so far
        }

        if (activeStroke != null) {
            val pageIdx = pageIndexById(activeStroke.pageId)
            if (pageIdx >= 0) onWetStrokeEnd?.invoke(ref(pageIdx), activeStroke.id)
        }
        val settled = pendingWetStrokes.settle()
        val unfinished = settled.values + listOfNotNull(activeStroke)
        commitWetStrokes(unfinished.mapNotNull { meta -> strokeFromRecordedInputs(meta)?.let { meta to it } })
        if (settled.isNotEmpty()) {
            val finishedKeys = inProgressStrokesView.getFinishedStrokes().keys
            val removable = settled.keys.filterTo(HashSet()) { it in finishedKeys }
            if (removable.isNotEmpty()) {
                inProgressStrokesView.removeFinishedStrokes(removable)
                removable.forEach { pendingWetStrokes.onHandoff(it) }
            }
        }
        if (activeId != null) onWritingStateChanged?.invoke(false)
    }

    private fun strokeFromRecordedInputs(meta: PendingWetStroke): Stroke? {
        val rawUnitCm = meta.viewScale * 2.54f / resources.displayMetrics.xdpi
        val unitCm = if (rawUnitCm.isFinite() && rawUnitCm > 0f) rawUnitCm else StrokeInput.NO_STROKE_UNIT_LENGTH
        val inputs = buildRecordedInputBatch(
            points = meta.inputs,
            toolType = when (meta.toolType) {
                MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> InputToolType.STYLUS
                MotionEvent.TOOL_TYPE_MOUSE -> InputToolType.MOUSE
                else -> InputToolType.TOUCH
            },
            strokeUnitLengthCm = unitCm,
        ) ?: return null
        val brush = createInkBrush(
            tool = meta.tool,
            colorHex = meta.colorHex,
            size = meta.size,
            isLightSurface = isLightTheme,
            defaultInkArgb = defaultInkColor,
        )
        return Stroke(brush, inputs)
    }

    /** Records the samples that ink receives for the same event; pen-down and pen-up have no history. */
    private fun recordInputs(meta: PendingWetStroke, event: MotionEvent, pointerId: Int, withHistory: Boolean) {
        val idx = event.findPointerIndex(pointerId)
        if (idx < 0) return
        val isStylus = meta.toolType == MotionEvent.TOOL_TYPE_STYLUS
        fun add(x: Float, y: Float, timeMs: Long, pressure: Float, tilt: Float, orientation: Float) {
            meta.inputs.add(
                InkPoint(
                    x = x / meta.viewScale,
                    y = y / meta.viewScale,
                    pressure = if (isStylus) pressure.coerceIn(0f, 1f) else StrokeInput.NO_PRESSURE,
                    elapsedTimeMillis = timeMs - meta.startTimeMs,
                    tiltRadians = if (isStylus) tilt.coerceIn(0f, (PI / 2).toFloat()) else StrokeInput.NO_TILT,
                    orientationRadians = if (isStylus) inkOrientationRadians(orientation) else StrokeInput.NO_ORIENTATION,
                ),
            )
        }
        if (withHistory) {
            for (h in 0 until event.historySize) {
                add(
                    x = event.getHistoricalX(idx, h),
                    y = event.getHistoricalY(idx, h),
                    timeMs = event.getHistoricalEventTime(h),
                    pressure = event.getHistoricalPressure(idx, h),
                    tilt = event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, idx, h),
                    orientation = event.getHistoricalOrientation(idx, h),
                )
            }
        }
        add(
            x = event.getX(idx),
            y = event.getY(idx),
            timeMs = event.eventTime,
            pressure = event.getPressure(idx),
            tilt = event.getAxisValue(MotionEvent.AXIS_TILT, idx),
            orientation = event.getOrientation(idx),
        )
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true

        addView(
            dryInkView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(
            inProgressStrokesView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        inProgressStrokesView.eagerInit()
    }

    // -----------------------------------------------------------------------
    // View Lifecycle
    // -----------------------------------------------------------------------

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!finishedListenerRegistered) {
            inProgressStrokesView.addFinishedStrokesListener(finishedStrokesListener)
            finishedListenerRegistered = true
        }
    }

    override fun onDetachedFromWindow() {
        commitPendingStrokes()
        removeCallbacks(resizeWetInkRunnable)
        removeCallbacks(recoverStuckHandoffRunnable)
        stylusHovering = false
        lastStylusButtonState = 0
        cancelPageSlideAnimation(resetOffset = true)
        if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
            cancelActiveGesture(event = null)
        }
        cancelImageGesture()
        inProgressStrokesView.cancelUnfinishedStrokes()
        val staleFinished = inProgressStrokesView.getFinishedStrokes()
        if (staleFinished.isNotEmpty()) {
            inProgressStrokesView.removeFinishedStrokes(staleFinished.keys)
            staleFinished.keys.forEach { pendingWetStrokes.onHandoff(it) }
        }
        pendingWetStrokes.clear()
        if (finishedListenerRegistered) {
            inProgressStrokesView.removeFinishedStrokesListener(finishedStrokesListener)
            finishedListenerRegistered = false
        }
        resetFingerNav()
        releaseBackgroundBitmap()
        clearImageBitmapCache()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            stylusHovering = false
            lastStylusButtonState = 0
            commitPendingStrokes()
            cancelImageGesture()
            inProgressStrokesView.cancelUnfinishedStrokes()
            resetFingerNav()
            cancelPageSlideAnimation(resetOffset = true)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        // Hiding the window destroys the ink surface: ink loses waiting strokes and can leave handoff
        // paused, like a resize does.
        if (visibility != VISIBLE) commitPendingStrokes()
        if (visibility == VISIBLE && !pendingWetStrokes.isIdle) {
            scheduleStuckHandoffCheck()
        }
    }

    /**
     * Size the wet-ink child explicitly instead of with MATCH_PARENT, so its surface keeps the old
     * size until the strokes on it have been handed off (see [WetInkHandoffGate]).
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val wetParams = inProgressStrokesView.layoutParams
        if (w > 0 && h > 0) {
            removeCallbacks(resizeWetInkRunnable)
            if (wetParams.width != w || wetParams.height != h) {
                if (wetSurfaceChangeDelayMs() == 0L) {
                    wetParams.width = w
                    wetParams.height = h
                } else {
                    post(resizeWetInkRunnable)
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun resizeWetInkWhenIdle() {
        val delayMs = wetSurfaceChangeDelayMs()
        if (delayMs == 0L) requestLayout() else postDelayed(resizeWetInkRunnable, delayMs)
    }

    private fun wetSurfaceChangeDelayMs(): Long = wetInkGate.surfaceChangeDelayMs(
        nowMs = SystemClock.uptimeMillis(),
        strokeActive = activeInProgressStrokeId != null,
        strokesPending = !pendingWetStrokes.isIdle,
    )

    private fun scheduleStuckHandoffCheck() {
        removeCallbacks(recoverStuckHandoffRunnable)
        postDelayed(recoverStuckHandoffRunnable, WetInkHandoffGate.HANDOFF_STUCK_MS)
    }

    /** Safety net: flush() resumes a handoff that was left paused and delivers the waiting strokes. */
    private fun recoverStuckHandoff() {
        if (windowVisibility != VISIBLE) return
        val stuck = wetInkGate.isHandoffStuck(
            nowMs = SystemClock.uptimeMillis(),
            strokeActive = activeInProgressStrokeId != null,
            strokesPending = !pendingWetStrokes.isIdle,
        )
        if (!stuck) return
        val flushed = try {
            inProgressStrokesView.flush(50L, TimeUnit.MILLISECONDS, false)
        } catch (e: IllegalStateException) {
            // Ink has no spare buffer yet. Handoff is resumed, but do not leave the strokes to chance.
            commitPendingStrokes()
            false
        }
        if (flushed) {
            // Everything ink still had is committed by now; anything left here no longer exists.
            pendingWetStrokes.clear()
        } else {
            scheduleStuckHandoffCheck()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (w != oldw || h != oldh) {
            // Pen and shape strokes keep going. The eraser tracks view pixels, whose scale follows width.
            if (w != oldw &&
                activePointerId != MotionEvent.INVALID_POINTER_ID &&
                gestureTool == InkTool.ERASER
            ) {
                cancelActiveGesture(event = null)
            }
            cancelImageGesture()
            cancelPageSlideAnimation(resetOffset = true)
            updateTransformMatrices(w, h)
            dryInkView.invalidate()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

    private fun updateTransformMatrices(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val scale = w.toFloat() / PORTRAIT_SHEET_WIDTH
        viewScale = scale
        logicalToViewMatrix.setScale(scale, scale)
        viewToLogicalMatrix.setScale(1f / scale, 1f / scale)
    }

    // -----------------------------------------------------------------------
    // Public Document, Theme, Page & History API
    // -----------------------------------------------------------------------

    /**
     * Commit the ink that is still wet to the pages it was written on, then
     * replace the active canvas document, clear local undo/redo stacks, reconstruct cached
     * Jetpack Ink [Stroke]s, and fire [onPageChanged] & [onUndoRedoStateChanged].
     */
    fun loadDocument(doc: InkDocument) {
        val wasWriting = activePointerId != MotionEvent.INVALID_POINTER_ID
        commitPendingStrokes()
        hasDocument = true
        cancelPageSlideAnimation(resetOffset = true)
        inProgressStrokesView.cancelUnfinishedStrokes()
        val staleFinished = inProgressStrokesView.getFinishedStrokes()
        if (staleFinished.isNotEmpty()) {
            inProgressStrokesView.removeFinishedStrokes(staleFinished.keys)
            staleFinished.keys.forEach { pendingWetStrokes.onHandoff(it) }
        }
        activeInProgressStrokeId?.let { pendingWetStrokes.cancel(it) }
        pendingWetStrokes.settle()
        remoteActiveStrokes.clear()
        activeInProgressStrokeId = null
        inFlightShape = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        erasedInGesture.clear()
        lastEraserX = Float.NaN
        lastEraserY = Float.NaN
        currentEraserX = Float.NaN
        currentEraserY = Float.NaN
        clearImageSelection()

        localUndoByPage.clear()
        localRedoByPage.clear()

        documentVersion = doc.version
        val coordScale = if (doc.canvasWidth > 0f) PORTRAIT_SHEET_WIDTH / doc.canvasWidth else 1f
        portraitSheetHeight = if (doc.canvasHeight > 0f) {
            doc.canvasHeight * coordScale
        } else {
            DEFAULT_PORTRAIT_SHEET_HEIGHT
        }

        pages.clear()
        clearImageBitmapCache()
        for (page in doc.pages) pages.add(toMutablePage(page, coordScale))
        activePageIndex = doc.activePage.coerceIn(0, pages.lastIndex)

        dryInkView.invalidate()
        if (wasWriting) {
            onWritingStateChanged?.invoke(false)
        }
        val (canUndo, canRedo) = undoRedoPair()
        onPageChanged?.invoke(activePageIndex, pages.size, null)
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
    }

    private fun toMutablePage(page: InkPage, coordScale: Float): MutablePage {
        val loadedStrokes = ArrayList<CanvasStroke>(page.strokes.size)
        for (j in 0 until page.strokes.size) {
            val src = page.strokes[j]
            if (src.tool == InkTool.ERASER) continue
            if (isFreehandInkTool(src.tool)) {
                val inkStroke = buildInkStroke(
                    inkStroke = src,
                    isLightSurface = isLightTheme,
                    defaultInkArgb = defaultInkColor,
                    coordScale = coordScale,
                ) ?: continue
                loadedStrokes.add(
                    CanvasStroke(
                        id = src.id,
                        tool = src.tool,
                        color = src.color,
                        size = src.size,
                        inkStroke = inkStroke,
                        shapePoints = null,
                        cachedEncodedInputs = if (coordScale == 1f) src.encodedInputs else null,
                    )
                )
            } else {
                if (src.points.isEmpty()) continue
                val scaledPoints = if (coordScale == 1f) {
                    src.points
                } else {
                    src.points.map { pt -> pt.copy(x = pt.x * coordScale, y = pt.y * coordScale) }
                }
                loadedStrokes.add(
                    CanvasStroke(
                        id = src.id,
                        tool = src.tool,
                        color = src.color,
                        size = src.size,
                        inkStroke = null,
                        shapePoints = scaledPoints,
                    )
                )
            }
        }
        val loadedImages = ArrayList<InkImage>(page.images.size)
        for (j in 0 until page.images.size) {
            val img = page.images[j]
            loadedImages.add(
                if (coordScale == 1f) {
                    img
                } else {
                    img.copy(
                        x = img.x * coordScale,
                        y = img.y * coordScale,
                        width = img.width * coordScale,
                        height = img.height * coordScale,
                    )
                },
            )
        }
        return MutablePage(id = page.id, background = page.background, strokes = loadedStrokes, images = loadedImages)
    }

    /** The height of a page that is as wide as [PORTRAIT_SHEET_WIDTH] and fills this tablet when it stands upright. */
    fun pageHeight(): Float = if (width > 0 && height > 0) {
        PORTRAIT_SHEET_WIDTH * (max(width, height).toFloat() / min(width, height).toFloat())
    } else {
        portraitSheetHeight
    }

    /** Return a full multi-page [InkDocument] snapshot for disk persistence, sync, or PDF export. */
    fun exportDocument(): InkDocument {
        val finishedWet = inProgressStrokesView.getFinishedStrokes()
        return InkDocument(
            version = documentVersion,
            activePage = activePageIndex,
            pages = pages.map { page ->
                val exportedStrokes = ArrayList<InkStroke>(page.strokes.size + finishedWet.size)
                val exportedIds = HashSet<String>(page.strokes.size)
                for (i in 0 until page.strokes.size) {
                    val s = page.strokes[i]
                    exportedIds.add(s.id)
                    exportedStrokes.add(s.toInkStroke())
                }
                for ((inProgressId, finishedStroke) in finishedWet) {
                    val meta = pendingWetStrokes[inProgressId] ?: continue
                    if (meta.pageId == page.id && exportedIds.add(meta.id)) {
                        exportedStrokes.add(
                            InkStroke(
                                id = meta.id,
                                color = meta.colorHex,
                                size = meta.size,
                                tool = meta.tool,
                                encodedInputs = encodeStrokeInputsBase64(finishedStroke.inputs),
                            )
                        )
                    }
                }
                InkPage(
                    strokes = exportedStrokes,
                    id = page.id,
                    background = page.background,
                    images = page.images.toList(),
                )
            },
            canvasWidth = PORTRAIT_SHEET_WIDTH,
            canvasHeight = pageHeight(),
        )
    }

    /** Return a full multi-page [InkDocument] snapshot for desktop sync (uses cached encodedInputs). */
    fun exportSyncDocument(): InkDocument = exportDocument()

    /** Drive canvas background, paper grid/dots, and default ink color from host theme colors. */
    fun setThemeColors(canvasBg: Int, gridColor: Int, defaultInkColor: Int) {
        val light = isColorLight(canvasBg)
        if (this.canvasBgColor == canvasBg &&
            this.gridLineColor == gridColor &&
            this.defaultInkColor == defaultInkColor &&
            this.isLightTheme == light
        ) {
            return
        }
        this.canvasBgColor = canvasBg
        this.gridLineColor = gridColor
        this.defaultInkColor = defaultInkColor
        this.isLightTheme = light

        for (p in 0 until pages.size) {
            val strokes = pages[p].strokes
            for (s in 0 until strokes.size) {
                recolorCanvasStrokeInPlace(strokes[s])
            }
        }
        dryInkView.invalidate()
    }

    fun activePageIndex(): Int = activePageIndex

    fun pageCount(): Int = pages.size

    fun activePaperTemplate(): PaperTemplate = currentPage().background

    fun isCurrentPageEmpty(): Boolean = isEmpty(currentPage())

    private fun isEmpty(page: MutablePage): Boolean =
        page.strokes.isEmpty() && page.images.isEmpty() && !pendingWetStrokes.any { it.pageId == page.id }

    /** Where the page [pageId] is, or -1. */
    fun indexOfPage(pageId: String): Int = pageIndexById(pageId)

    /**
     * Adds [image] to the first empty space on this page that fits it, or to an empty page at the end
     * if there is none. Returns the index of the page it went to.
     */
    fun pasteImage(image: InkImage): Int {
        var y = freeYFor(image)
        if (y == null) {
            val last = pages.last()
            if (isEmpty(last)) selectPage(pages.lastIndex) else addPage()
            y = freeYFor(image)
        }
        val placed = image.copy(y = y ?: 0f)
        val page = currentPage()
        page.images.add(placed)
        recordImageChange(before = null, after = placed)
        onImageAdded?.invoke(ref(activePageIndex), placed)
        onDocumentMutated?.invoke()
        dryInkView.invalidate()
        return activePageIndex
    }

    private fun freeYFor(image: InkImage): Float? {
        val page = currentPage()
        val taken = ArrayList<ClosedFloatingPointRange<Float>>()
        for (other in page.images) {
            if (other.x < image.x + image.width && other.x + other.width > image.x) {
                taken.add(other.y..other.y + other.height)
            }
        }
        for (stroke in page.strokes) {
            val box = stroke.inkStroke?.shape?.computeBoundingBox()
            val points = stroke.shapePoints.orEmpty()
            val left = box?.xMin ?: points.minOfOrNull { it.x } ?: continue
            val right = box?.xMax ?: points.maxOf { it.x }
            if (left < image.x + image.width && right > image.x) {
                taken.add((box?.yMin ?: points.minOf { it.y })..(box?.yMax ?: points.maxOf { it.y }))
            }
        }
        return findFreeY(taken, image.height, portraitSheetHeight)
    }

    private fun recordImageChange(before: InkImage?, after: InkImage?, beforePageId: String = currentPage().id) {
        val page = currentPage()
        pushUndoDelta(page, LocalUndoDelta.ImageChanged(before, after, beforePageId, page.id))
        val (canUndo, canRedo) = undoRedoPair()
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
    }

    /**
     * Undoes (or redoes) the latest change if it was to a picture. Returns false if it wasn't, so the
     * caller handles strokes. Changes to pictures that have since gone elsewhere are skipped.
     */
    private fun stepImageHistory(isUndo: Boolean): Boolean {
        val stack = (if (isUndo) localUndoByPage else localRedoByPage)[currentPage().id] ?: return false
        while (true) {
            val delta = stack.lastOrNull() as? LocalUndoDelta.ImageChanged ?: return false
            stack.removeLast()
            val applied = if (isUndo) {
                applyImageChange(delta.after, delta.afterPageId, delta.before, delta.beforePageId)
            } else {
                applyImageChange(delta.before, delta.beforePageId, delta.after, delta.afterPageId)
            }
            if (!applied) continue
            // A picture that went back to another page is undone or redone from there.
            val otherStacks = if (isUndo) localRedoByPage else localUndoByPage
            pushCapped(otherStacks.getOrPut(currentPage().id) { ArrayDeque() }, delta)
            clearImageSelection()
            dryInkView.invalidate()
            val (canUndo, canRedo) = undoRedoPair()
            onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            onDocumentMutated?.invoke()
            return true
        }
    }

    private fun applyImageChange(from: InkImage?, fromPageId: String, to: InkImage?, toPageId: String): Boolean {
        val fromIndex = pageIndexById(fromPageId)
        val toIndex = pageIndexById(toPageId)
        if (fromIndex < 0 || toIndex < 0) return false
        val fromImages = pages[fromIndex].images
        val at = fromImages.indexOfFirst { it.id == from?.id }
        when {
            from != null && at < 0 -> return false
            from == null -> {
                if (to == null || pages.any { page -> page.images.any { it.id == to.id } }) return false
                fromImages.add(to)
                onImageAdded?.invoke(ref(toIndex), to)
            }
            to == null -> {
                fromImages.removeAt(at)
                imageBitmapCache.remove(from.id)?.recycle()
                onImageDeleted?.invoke(ref(fromIndex), from.id)
            }
            fromIndex == toIndex -> {
                fromImages[at] = to
                onImageUpdated?.invoke(ref(toIndex), to)
            }
            else -> {
                fromImages.removeAt(at)
                pages[toIndex].images.add(to)
                onImageMovedAcrossPages?.invoke(ref(fromIndex), ref(toIndex), to)
                selectPage(toIndex)
            }
        }
        return true
    }

    fun canUndo(): Boolean = undoRedoPair().first

    fun canRedo(): Boolean = undoRedoPair().second

    fun undo(): Boolean {
        commitPendingStrokes()
        if (stepImageHistory(isUndo = true)) return true
        val page = currentPage()
        val pageIdx = activePageIndex
        val undoStack = localUndoByPage[page.id]
        var addedForSync: List<CanvasStroke> = emptyList()
        var removedIdsForSync: List<String> = emptyList()
        val changed = if (undoStack != null && undoStack.isNotEmpty()) {
            val delta = undoStack.removeLast()
            val redoStack = localRedoByPage.getOrPut(page.id) { ArrayDeque() }
            when (delta) {
                is LocalUndoDelta.Added -> {
                    val idSet = delta.strokes.mapTo(HashSet(delta.strokes.size)) { it.id }
                    page.strokes.removeAll { it.id in idSet }
                    removedIdsForSync = delta.strokes.map { it.id }
                    pushCapped(redoStack, delta)
                }
                is LocalUndoDelta.Removed -> {
                    addedForSync = restoreStrokesDedup(page, delta.strokes)
                    pushCapped(redoStack, delta)
                }
                is LocalUndoDelta.ImageChanged -> Unit // Handled by stepImageHistory.
            }
            true
        } else if (page.strokes.isNotEmpty()) {
            val removed = page.strokes.removeAt(page.strokes.lastIndex)
            val redoStack = localRedoByPage.getOrPut(page.id) { ArrayDeque() }
            removedIdsForSync = listOf(removed.id)
            pushCapped(redoStack, LocalUndoDelta.Added(listOf(removed)))
            true
        } else {
            false
        }

        if (changed) {
            clearImageSelection()
            dryInkView.invalidate()
            val (canUndo, canRedo) = undoRedoPair()
            onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            onUndoRedoDelta?.invoke(ref(pageIdx), addedForSync.map { it.toInkStroke() }, removedIdsForSync)
            onDocumentMutated?.invoke()
        }
        return changed
    }

    fun redo(): Boolean {
        commitPendingStrokes()
        if (stepImageHistory(isUndo = false)) return true
        val page = currentPage()
        val pageIdx = activePageIndex
        val redoStack = localRedoByPage[page.id]
        if (redoStack == null || redoStack.isEmpty()) return false

        val delta = redoStack.removeLast()
        val undoStack = localUndoByPage.getOrPut(page.id) { ArrayDeque() }
        var addedForSync: List<CanvasStroke> = emptyList()
        var removedIdsForSync: List<String> = emptyList()
        when (delta) {
            is LocalUndoDelta.Added -> {
                addedForSync = restoreStrokesDedup(page, delta.strokes)
                pushCapped(undoStack, delta)
            }
            is LocalUndoDelta.Removed -> {
                val idSet = delta.strokes.mapTo(HashSet(delta.strokes.size)) { it.id }
                page.strokes.removeAll { it.id in idSet }
                removedIdsForSync = delta.strokes.map { it.id }
                pushCapped(undoStack, delta)
            }
            is LocalUndoDelta.ImageChanged -> Unit // Handled by stepImageHistory.
        }

        clearImageSelection()
        dryInkView.invalidate()
        val (canUndo, canRedo) = undoRedoPair()
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
        onUndoRedoDelta?.invoke(ref(pageIdx), addedForSync.map { it.toInkStroke() }, removedIdsForSync)
        onDocumentMutated?.invoke()
        return true
    }

    /** Removes the ink of this page, but not its pictures. Undo brings it back. */
    fun clearCurrentPage(): Boolean {
        commitPendingStrokes()
        val page = currentPage()
        val pageIdx = activePageIndex
        val canceledActive = cancelPendingAndActiveForPage(page.id)
        if (canceledActive) {
            onWritingStateChanged?.invoke(false)
        }
        if (page.strokes.isEmpty()) {
            if (canceledActive) {
                dryInkView.invalidate()
            }
            return false
        }

        val cleared = page.strokes.toList()
        pushUndoDelta(page, LocalUndoDelta.Removed(cleared))
        page.strokes.clear()
        clearImageSelection()
        dryInkView.invalidate()

        val (canUndo, canRedo) = undoRedoPair()
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
        onPageCleared?.invoke(ref(pageIdx), cleared.map { it.id })
        onDocumentMutated?.invoke()
        return true
    }

    fun setPaperTemplate(template: PaperTemplate) {
        if (pages.all { it.background == template }) return
        for (p in pages) p.background = template
        dryInkView.invalidate()
        onPaperTemplateChanged?.invoke(activePageIndex, template)
        onDocumentMutated?.invoke()
    }

    fun cyclePaperTemplate(): PaperTemplate {
        val nextTemplate = currentPage().background.next()
        for (p in pages) p.background = nextTemplate
        dryInkView.invalidate()
        onPaperTemplateChanged?.invoke(activePageIndex, nextTemplate)
        onDocumentMutated?.invoke()
        return nextTemplate
    }

    /** Adds a page at the end and shows it. */
    fun addPage(toast: String? = null): Int = addPageInternal(toast = toast, clearSel = true)

    private fun addPageInternal(toast: String? = null, clearSel: Boolean): Int {
        if (!hasDocument) return activePageIndex
        commitPendingStrokes()
        val nextIndex = pages.size
        val newPage = MutablePage(
            id = newPageId(),
            background = currentPage().background,
            strokes = mutableListOf(),
        )
        pages.add(newPage)
        activePageIndex = nextIndex
        if (clearSel) clearImageSelection()
        dryInkView.invalidate()

        val (canUndo, canRedo) = undoRedoPair()
        onPageChanged?.invoke(activePageIndex, pages.size, toast)
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
        onPageAdded?.invoke(newPage.id, newPage.background)
        onPageSelectedByUser?.invoke(activePageIndex)
        onDocumentMutated?.invoke()
        return activePageIndex
    }

    fun selectPage(index: Int, toast: String? = null): Int {
        val clamped = index.coerceIn(0, pages.lastIndex)
        if (clamped != activePageIndex) {
            commitPendingStrokes()
            activePageIndex = clamped
            clearImageSelection()
            dryInkView.invalidate()
            val (canUndo, canRedo) = undoRedoPair()
            onPageChanged?.invoke(activePageIndex, pages.size, toast)
            onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            onPageSelectedByUser?.invoke(activePageIndex)
            onDocumentMutated?.invoke()
        } else if (toast != null) {
            onPageChanged?.invoke(activePageIndex, pages.size, toast)
        }
        return activePageIndex
    }

    fun deletePage(index: Int = activePageIndex, toast: String? = null): Boolean {
        if (pages.size <= 1 || index !in pages.indices) return false
        // The page may be restored, so its last strokes must be saved first.
        commitPendingStrokes()

        val removedRef = ref(index)
        val removed = pages.removeAt(index)
        localUndoByPage.remove(removed.id)
        localRedoByPage.remove(removed.id)
        removeRemoteActiveStrokesForPage(removed.id)

        val canceledActive = cancelPendingAndActiveForPage(removed.id)

        if (activePageIndex > index) {
            activePageIndex -= 1
        }
        activePageIndex = activePageIndex.coerceIn(0, pages.lastIndex)
        clearImageSelection()
        dryInkView.invalidate()
        if (canceledActive) {
            onWritingStateChanged?.invoke(false)
        }

        val (canUndo, canRedo) = undoRedoPair()
        onPageChanged?.invoke(activePageIndex, pages.size, toast)
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
        onPageDeleted?.invoke(removedRef, removed.strokes.isEmpty() && removed.images.isEmpty())
        onDocumentMutated?.invoke()
        return true
    }

    // -----------------------------------------------------------------------
    // Real-Time Remote Sync Apply API (never fires outbound sync callbacks)
    // -----------------------------------------------------------------------

    fun applyRemoteWetBegin(
        pageIndex: Int,
        strokeId: String,
        tool: InkTool,
        color: String,
        size: Float,
        point: InkPoint,
    ) {
        if (pageIndex !in pages.indices || tool == InkTool.ERASER) return
        val page = pages[pageIndex]
        remoteActiveStrokes[strokeId] = RemoteActiveStroke(
            id = strokeId,
            pageId = page.id,
            tool = tool,
            colorHex = color,
            size = size,
            points = mutableListOf(point),
        )
        if (pageIndex == activePageIndex) {
            dryInkView.invalidate()
        }
    }

    fun applyRemoteWetPoints(pageIndex: Int, strokeId: String, points: List<InkPoint>) {
        if (points.isEmpty()) return
        val active = remoteActiveStrokes[strokeId] ?: return
        if (isFreehandInkTool(active.tool)) {
            active.points.addAll(points)
        } else {
            val endPt = points.last()
            if (active.points.size >= 2) {
                active.points[active.points.lastIndex] = endPt
            } else {
                active.points.add(endPt)
            }
        }
        if (active.pageId == currentPage().id) {
            dryInkView.invalidate()
        }
    }

    /** Returns the finished stroke and the id of its page. */
    fun applyRemoteWetEnd(pageIndex: Int, strokeId: String): Pair<String, InkStroke>? {
        val active = remoteActiveStrokes.remove(strokeId) ?: return null
        val page = pages.firstOrNull { it.id == active.pageId } ?: pages.getOrNull(pageIndex) ?: return null
        var committedStroke: CanvasStroke? = null
        if (active.points.isNotEmpty()) {
            committedStroke = addRemoteStrokeToPage(
                page = page,
                src = InkStroke(
                    id = active.id,
                    color = active.colorHex,
                    size = active.size,
                    tool = active.tool,
                    points = active.points,
                ),
            )
        }
        if (page.id == currentPage().id) {
            dryInkView.invalidate()
            if (committedStroke != null) {
                val (canUndo, canRedo) = undoRedoPair()
                onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            }
        }
        return committedStroke?.let { page.id to it.toInkStroke() }
    }

    fun applyRemoteStrokes(pageIndex: Int, strokes: List<InkStroke>) {
        if (pageIndex !in pages.indices || strokes.isEmpty()) return
        val page = pages[pageIndex]
        val existingIds = page.strokes.mapTo(HashSet(page.strokes.size)) { it.id }
        var changed = false
        for (i in 0 until strokes.size) {
            val src = strokes[i]
            if (src.tool == InkTool.ERASER || !existingIds.add(src.id)) continue
            remoteActiveStrokes.remove(src.id)
            if (addRemoteStrokeUnchecked(page, src) != null) {
                changed = true
            }
        }
        if (changed && pageIndex == activePageIndex) {
            dryInkView.invalidate()
            val (canUndo, canRedo) = undoRedoPair()
            onUndoRedoStateChanged?.invoke(canUndo, canRedo)
        }
    }

    fun applyRemoteErase(pageIndex: Int, strokeIds: Collection<String>) {
        if (pageIndex !in pages.indices || strokeIds.isEmpty()) return
        val idSet = if (strokeIds is Set<String>) strokeIds else strokeIds.toHashSet()
        val page = pages[pageIndex]
        val removedFromPage = page.strokes.removeAll { it.id in idSet }
        var removedFromWet = false
        for (id in idSet) {
            if (remoteActiveStrokes.remove(id) != null) {
                removedFromWet = true
            }
        }
        if ((removedFromPage || removedFromWet) && pageIndex == activePageIndex) {
            dryInkView.invalidate()
            if (removedFromPage) {
                val (canUndo, canRedo) = undoRedoPair()
                onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            }
        }
    }

    fun applyRemoteAddPage(pageId: String, background: PaperTemplate) {
        if (pages.any { it.id == pageId }) return
        val bg = if (pages.isNotEmpty()) currentPage().background else background
        pages.add(MutablePage(id = pageId, background = bg, strokes = mutableListOf()))
        onPageChanged?.invoke(activePageIndex, pages.size, null)
    }

    /** Puts a page back that was deleted, and shows it. */
    fun insertPage(index: Int, page: InkPage) {
        if (pages.any { it.id == page.id }) return
        activePageIndex = index.coerceIn(0, pages.size)
        pages.add(activePageIndex, toMutablePage(page, coordScale = 1f))
        clearImageSelection()
        dryInkView.invalidate()
        val (canUndo, canRedo) = undoRedoPair()
        onPageChanged?.invoke(activePageIndex, pages.size, "Page restored")
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
    }

    fun applyRemoteDeletePage(pageIndex: Int) {
        if (pages.size <= 1 || pageIndex !in pages.indices) return
        val removed = pages.removeAt(pageIndex)
        localUndoByPage.remove(removed.id)
        localRedoByPage.remove(removed.id)
        removeRemoteActiveStrokesForPage(removed.id)

        val canceledActive = cancelPendingAndActiveForPage(removed.id)

        if (activePageIndex > pageIndex) {
            activePageIndex -= 1
        }
        activePageIndex = activePageIndex.coerceIn(0, pages.lastIndex)
        clearImageSelection()
        dryInkView.invalidate()
        if (canceledActive) {
            onWritingStateChanged?.invoke(false)
        }

        val (canUndo, canRedo) = undoRedoPair()
        onPageChanged?.invoke(activePageIndex, pages.size, null)
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
    }

    fun applyRemoteSelectPage(pageIndex: Int) {
        if (pageIndex !in pages.indices || activePageIndex == pageIndex) return
        activePageIndex = pageIndex
        clearImageSelection()
        dryInkView.invalidate()
        val (canUndo, canRedo) = undoRedoPair()
        onPageChanged?.invoke(activePageIndex, pages.size, null)
        onUndoRedoStateChanged?.invoke(canUndo, canRedo)
    }

    fun applyRemoteClearPage(pageIndex: Int) {
        if (pageIndex !in pages.indices) return
        val page = pages[pageIndex]
        val hadRemoteWet = removeRemoteActiveStrokesForPage(page.id)
        val hadStrokes = page.strokes.isNotEmpty()
        if (!hadStrokes && !hadRemoteWet) return
        page.strokes.clear()
        if (pageIndex == activePageIndex) {
            dryInkView.invalidate()
            if (hadStrokes) {
                val (canUndo, canRedo) = undoRedoPair()
                onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            }
        }
    }

    fun applyRemoteSetBackground(pageIndex: Int, background: PaperTemplate) {
        if (pages.all { it.background == background }) return
        for (p in pages) p.background = background
        dryInkView.invalidate()
    }

    fun applyRemoteAddImage(pageIndex: Int, image: InkImage) {
        if (pageIndex !in pages.indices) return
        val page = pages[pageIndex]
        if (page.images.any { it.id == image.id }) return
        page.images.add(image)
        if (pageIndex == activePageIndex) dryInkView.invalidate()
    }

    fun applyRemoteUpdateImage(pageIndex: Int, imageId: String, x: Float, y: Float, width: Float, height: Float) {
        if (pageIndex !in pages.indices) return
        val page = pages[pageIndex]
        val idx = page.images.indexOfFirst { it.id == imageId }
        if (idx < 0) return
        page.images[idx] = page.images[idx].copy(x = x, y = y, width = width, height = height)
        if (pageIndex == activePageIndex) {
            dryInkView.invalidate()
        }
    }

    fun applyRemoteDeleteImage(pageIndex: Int, imageId: String) {
        if (pageIndex !in pages.indices) return
        val page = pages[pageIndex]
        if (page.images.removeAll { it.id == imageId }) {
            imageBitmapCache.remove(imageId)?.recycle()
            if (pageIndex == activePageIndex) {
                if (imageId == selectedImageId) {
                    clearImageSelection()
                }
                dryInkView.invalidate()
            }
        }
    }

    // -----------------------------------------------------------------------
    // Low-Latency Stylus Input & Hardware Palm Rejection
    // -----------------------------------------------------------------------

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val hoverTool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        val isStylusHover = hoverTool == MotionEvent.TOOL_TYPE_STYLUS || hoverTool == MotionEvent.TOOL_TYPE_ERASER
        if (isStylusHover) {
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    stylusHovering = true
                    lastStylusEventTimeMs = event.eventTime
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    stylusHovering = false
                    lastStylusEventTimeMs = event.eventTime
                }
            }
        }
        handleStylusButtonState(event)
        if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) {
            lastStylusButtonState = 0
        }
        return super.onGenericMotionEvent(event)
    }

    private fun isFingerNavSuppressed(event: MotionEvent, pointerIndex: Int): Boolean {
        if (stylusHovering) return true
        if (lastStylusEventTimeMs > 0L && (event.eventTime - lastStylusEventTimeMs) in 0L until 550L) {
            return true
        }
        if (event.getTouchMajor(pointerIndex) > dpToPx(42f)) {
            return true
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width <= 0 || height <= 0) return false
        if (!hasDocument) return true
        handleStylusButtonState(event)
        motionEventPredictor.record(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                imageTapStartX = Float.NaN
                imageTapStartY = Float.NaN
                val toolType = event.getToolType(0)
                val isFinger = toolType == MotionEvent.TOOL_TYPE_FINGER
                if (isFinger &&
                    !isFingerNavSuppressed(event, 0) &&
                    tryBeginImageGesture(event, 0)
                ) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    resetFingerNav()
                    return true
                }
                if (!isFinger &&
                    selectedImageId != null &&
                    isToolAllowed(toolType) &&
                    tryBeginImageGesture(event, 0)
                ) {
                    lastStylusEventTimeMs = event.eventTime
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    resetFingerNav()
                    return true
                }
                if (isFinger && !penOnlyMode && !isFingerNavSuppressed(event, 0) && imageAt(event, 0) != null) {
                    // Wait to see whether this is a tap; see ACTION_UP.
                    imagePointerId = event.getPointerId(0)
                    imageTapStartX = event.x
                    imageTapStartY = event.y
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    resetFingerNav()
                    return true
                }
                if (!isToolAllowed(toolType)) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    resetFingerNav()
                    if (penOnlyMode &&
                        toolType == MotionEvent.TOOL_TYPE_FINGER &&
                        !isFingerNavSuppressed(event, 0)
                    ) {
                        cancelPageSlideAnimation()
                        fingerPointerId = event.getPointerId(0)
                        fingerStartX = event.getX(0)
                        fingerStartY = event.getY(0)
                        fingerDownTimeMs = event.eventTime
                    } else {
                        cancelUnfinishedWetStrokes()
                    }
                    return true
                }
                lastStylusEventTimeMs = event.eventTime
                resetFingerNav()
                startActivePointerGesture(event, 0, toolType)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (imagePointerId != MotionEvent.INVALID_POINTER_ID) {
                    return true
                }
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    val idx = event.actionIndex
                    val toolType = event.getToolType(idx)
                    if (isToolAllowed(toolType)) {
                        lastStylusEventTimeMs = event.eventTime
                        resetFingerNav()
                        if (toolType != MotionEvent.TOOL_TYPE_FINGER &&
                            selectedImageId != null &&
                            tryBeginImageGesture(event, idx)
                        ) {
                            return true
                        }
                        startActivePointerGesture(event, idx, toolType)
                    } else if (penOnlyMode &&
                        toolType == MotionEvent.TOOL_TYPE_FINGER &&
                        event.pointerCount == 2 &&
                        fingerSwipeAxis == FingerSwipeAxis.NONE &&
                        !fingerCanceled &&
                        fingerPointerId != MotionEvent.INVALID_POINTER_ID &&
                        !isFingerNavSuppressed(event, idx) &&
                        (event.eventTime - fingerDownTimeMs) in 0L until 180L
                    ) {
                        twoFingerTapCandidate = true
                        secondFingerPointerId = event.getPointerId(idx)
                        secondFingerStartX = event.getX(idx)
                        secondFingerStartY = event.getY(idx)
                    } else {
                        resetFingerNav()
                        fingerCanceled = true
                        cancelUnfinishedWetStrokes()
                        snapBackPageSlideIfNeeded()
                    }
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (imagePointerId != MotionEvent.INVALID_POINTER_ID) {
                    continueImageGesture(event)
                    return true
                }
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                    if (twoFingerTapCandidate) {
                        val fIdx = event.findPointerIndex(fingerPointerId)
                        val sIdx = event.findPointerIndex(secondFingerPointerId)
                        val movedTooFar = (fIdx >= 0 && hypot(
                            (event.getX(fIdx) - fingerStartX).toDouble(),
                            (event.getY(fIdx) - fingerStartY).toDouble(),
                        ) > dpToPx(18f)) || (sIdx >= 0 && hypot(
                            (event.getX(sIdx) - secondFingerStartX).toDouble(),
                            (event.getY(sIdx) - secondFingerStartY).toDouble(),
                        ) > dpToPx(18f))
                        if (movedTooFar || stylusHovering) {
                            twoFingerTapCandidate = false
                            fingerCanceled = true
                        }
                        return true
                    }
                    if (penOnlyMode &&
                        !fingerCanceled &&
                        fingerPointerId != MotionEvent.INVALID_POINTER_ID &&
                        event.pointerCount == 1
                    ) {
                        val fIdx = event.findPointerIndex(fingerPointerId)
                        if (fIdx >= 0) {
                            if (isFingerNavSuppressed(event, fIdx)) {
                                resetFingerNav()
                                fingerCanceled = true
                                cancelUnfinishedWetStrokes()
                                snapBackPageSlideIfNeeded()
                                return true
                            }
                            val dx = event.getX(fIdx) - fingerStartX
                            val dy = event.getY(fIdx) - fingerStartY
                            if (fingerSwipeAxis == FingerSwipeAxis.NONE) {
                                fingerSwipeAxis = classifyFingerSwipeAxis(
                                    dx = dx,
                                    dy = dy,
                                    touchSlopPx = dpToPx(FINGER_SWIPE_TOUCH_SLOP_DP),
                                    swipeUpEnabled = onSwipeUpRequested != null,
                                    swipeDownEnabled = onSwipeDownRequested != null,
                                )
                                if (fingerSwipeAxis != FingerSwipeAxis.NONE) {
                                    cancelUnfinishedWetStrokes()
                                }
                            }
                            when (fingerSwipeAxis) {
                                FingerSwipeAxis.NONE, FingerSwipeAxis.VERTICAL_DOWN -> Unit
                                FingerSwipeAxis.HORIZONTAL -> {
                                    val label = if (abs(dx) < dpToPx(FINGER_SWIPE_PREVIEW_MIN_DP)) {
                                        null
                                    } else {
                                        computeSwipePreviewLabel(dx)
                                    }
                                    onSwipePreviewChanged?.invoke(label)
                                    val slideOffset = computeCanvasSwipeOffsetPx(
                                        dx = dx,
                                        viewWidth = width.toFloat(),
                                        canNavigateInDirection = canNavigateHorizontally(dx),
                                    )
                                    updatePageSlideOffset(slideOffset)
                                }
                                FingerSwipeAxis.VERTICAL_UP -> {
                                    val label = if (dy > -dpToPx(FINGER_SWIPE_PREVIEW_MIN_DP)) {
                                        null
                                    } else {
                                        "Swipe up · $swipeUpLabel"
                                    }
                                    onSwipePreviewChanged?.invoke(label)
                                }
                            }
                        }
                    }
                    return true
                }

                lastStylusEventTimeMs = event.eventTime
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true

                if (gestureTool == InkTool.ERASER) {
                    val histCount = event.historySize
                    for (h in 0 until histCount) {
                        continueEraserGesture(event.getHistoricalX(idx, h), event.getHistoricalY(idx, h))
                    }
                    continueEraserGesture(event.getX(idx), event.getY(idx))
                    dryInkView.invalidate()
                    return true
                }

                val wetStrokeId = activeInProgressStrokeId
                if (wetStrokeId != null) {
                    pendingWetStrokes[wetStrokeId]?.let { meta ->
                        recordInputs(meta, event, activePointerId, withHistory = true)
                    }
                    val predicted = motionEventPredictor.predict()
                    try {
                        inProgressStrokesView.addToStroke(event, activePointerId, wetStrokeId, predicted)
                    } finally {
                        predicted?.recycle()
                    }
                    val ptsCallback = onWetStrokePoints
                    if (ptsCallback != null) {
                        val meta = pendingWetStrokes[wetStrokeId]
                        if (meta != null) {
                            val pageIdx = pageIndexById(meta.pageId)
                            if (pageIdx >= 0) {
                                val invScale = 1f / viewScale
                                val toolType = event.getToolType(idx)
                                val histCount = event.historySize
                                val pts = ArrayList<InkPoint>(histCount + 1)
                                for (h in 0 until histCount) {
                                    pts.add(
                                        InkPoint(
                                            x = event.getHistoricalX(idx, h) * invScale,
                                            y = event.getHistoricalY(idx, h) * invScale,
                                            pressure = sanitizePressure(event.getHistoricalPressure(idx, h), toolType),
                                        )
                                    )
                                }
                                pts.add(
                                    InkPoint(
                                        x = event.getX(idx) * invScale,
                                        y = event.getY(idx) * invScale,
                                        pressure = sanitizePressure(event.getPressure(idx), toolType),
                                    )
                                )
                                ptsCallback.invoke(ref(pageIdx), meta.id, pts)
                            }
                        }
                    }
                    return true
                }

                val shape = inFlightShape ?: return true
                val invScale = 1f / viewScale
                val toolType = event.getToolType(idx)
                val endPt = InkPoint(
                    x = event.getX(idx) * invScale,
                    y = event.getY(idx) * invScale,
                    pressure = extractPressure(event, idx, toolType),
                )
                if (shape.points.size >= 2) {
                    shape.points[shape.points.lastIndex] = endPt
                } else {
                    shape.points.add(endPt)
                }
                val shapePtsCallback = onWetStrokePoints
                if (shapePtsCallback != null) {
                    val pageIdx = pageIndexById(shape.pageId)
                    if (pageIdx >= 0) {
                        shapePtsCallback.invoke(ref(pageIdx), shape.id, listOf(endPt))
                    }
                }
                dryInkView.invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val actionIndex = event.actionIndex
                val liftedId = event.getPointerId(actionIndex)
                val isCanceled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    (event.flags and MotionEvent.FLAG_CANCELED) == MotionEvent.FLAG_CANCELED
                if (liftedId == imagePointerId) {
                    if (isCanceled) {
                        cancelImageGesture()
                    } else {
                        finishImageGesture()
                    }
                } else if (liftedId == activePointerId) {
                    lastStylusEventTimeMs = event.eventTime
                    if (isCanceled) {
                        cancelActiveGesture(event)
                    } else {
                        finishActiveGesture(event)
                    }
                } else if (twoFingerTapCandidate) {
                    if (isCanceled) {
                        twoFingerTapCandidate = false
                        resetFingerNav()
                        fingerCanceled = true
                    }
                } else if (liftedId == fingerPointerId) {
                    resetFingerNav()
                    fingerCanceled = true
                    snapBackPageSlideIfNeeded()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val isCanceled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    (event.flags and MotionEvent.FLAG_CANCELED) == MotionEvent.FLAG_CANCELED
                if (imagePointerId != MotionEvent.INVALID_POINTER_ID) {
                    if (isCanceled) {
                        cancelImageGesture()
                    } else {
                        finishImageGesture()
                        val moved = hypot(event.x - imageTapStartX, event.y - imageTapStartY)
                        if (moved <= dpToPx(TOP_BAR_TAP_SLOP_DP)) selectImageAt(event, 0) // False for NaN.
                    }
                } else if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    lastStylusEventTimeMs = event.eventTime
                    if (isCanceled) {
                        cancelActiveGesture(event)
                    } else {
                        finishActiveGesture(event)
                    }
                } else if (twoFingerTapCandidate && !isCanceled) {
                    val elapsedMs = event.eventTime - fingerDownTimeMs
                    if (elapsedMs in 0L until 280L && !stylusHovering) {
                        onToolbarToggleRequested?.invoke()
                    }
                    twoFingerTapCandidate = false
                    secondFingerPointerId = MotionEvent.INVALID_POINTER_ID
                    resetFingerNav()
                } else if (penOnlyMode &&
                    !isCanceled &&
                    !fingerCanceled &&
                    fingerPointerId != MotionEvent.INVALID_POINTER_ID
                ) {
                    val fIdx = event.findPointerIndex(fingerPointerId)
                    val lockedAxis = fingerSwipeAxis
                    val suppressed = fIdx < 0 || isFingerNavSuppressed(event, fIdx)
                    val dx = if (!suppressed) event.getX(fIdx) - fingerStartX else 0f
                    val dy = if (!suppressed) event.getY(fIdx) - fingerStartY else 0f
                    resetFingerNav(clearPreview = false)
                    if (lockedAxis == FingerSwipeAxis.HORIZONTAL || lockedAxis == FingerSwipeAxis.VERTICAL_UP) {
                        onSwipePreviewChanged?.invoke(null)
                    }
                    if (!suppressed) {
                        when (lockedAxis) {
                            FingerSwipeAxis.HORIZONTAL -> {
                                val committed = shouldCommitHorizontalSwipe(
                                    lockedAxis,
                                    dx,
                                    dy,
                                    dpToPx(HORIZONTAL_SWIPE_COMMIT_DP),
                                ) && handleFingerSwipeCommit(dx)
                                if (committed) {
                                    val incomingStartPx = if (dx < 0f) {
                                        width * PAGE_SLIDE_INCOMING_FRACTION
                                    } else {
                                        -width * PAGE_SLIDE_INCOMING_FRACTION
                                    }
                                    animatePageSlide(
                                        fromPx = incomingStartPx,
                                        durationMs = PAGE_SLIDE_COMMIT_DURATION_MS,
                                        interpolator = DecelerateInterpolator(PAGE_SLIDE_COMMIT_INTERPOLATOR_FACTOR),
                                    )
                                } else {
                                    snapBackPageSlideIfNeeded()
                                }
                            }
                            FingerSwipeAxis.VERTICAL_UP -> {
                                if (shouldCommitSwipeUp(lockedAxis, dx, dy, dpToPx(VERTICAL_SWIPE_COMMIT_DP))) {
                                    onSwipeUpRequested?.invoke()
                                }
                            }
                            FingerSwipeAxis.VERTICAL_DOWN -> {
                                if (shouldCommitSwipeDown(lockedAxis, dx, dy, dpToPx(VERTICAL_SWIPE_COMMIT_DP))) {
                                    onSwipeDownRequested?.invoke()
                                }
                            }
                            FingerSwipeAxis.NONE -> {
                                val elapsedMs = event.eventTime - fingerDownTimeMs
                                val movedPx = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                                if (elapsedMs in 0L until TOP_BAR_TAP_MAX_MS &&
                                    movedPx <= dpToPx(TOP_BAR_TAP_SLOP_DP) &&
                                    fingerStartY <= dpToPx(TOP_BAR_TAP_ZONE_DP)
                                ) {
                                    onTopBarTapRequested?.invoke()
                                }
                                if (elapsedMs in 0L until TOP_BAR_TAP_MAX_MS && movedPx <= dpToPx(TOP_BAR_TAP_SLOP_DP)) {
                                    selectImageAt(event, fIdx)
                                }
                            }
                        }
                    } else {
                        snapBackPageSlideIfNeeded()
                    }
                } else {
                    twoFingerTapCandidate = false
                    secondFingerPointerId = MotionEvent.INVALID_POINTER_ID
                    resetFingerNav()
                    snapBackPageSlideIfNeeded()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (imagePointerId != MotionEvent.INVALID_POINTER_ID) {
                    cancelImageGesture()
                }
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    cancelActiveGesture(event)
                }
                inProgressStrokesView.cancelUnfinishedStrokes()
                resetFingerNav()
                snapBackPageSlideIfNeeded()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun startActivePointerGesture(event: MotionEvent, pointerIndex: Int, toolType: Int) {
        cancelPageSlideAnimation()
        if (selectedImageId != null) {
            clearImageSelection()
            dryInkView.invalidate()
        }
        onWritingStateChanged?.invoke(true)
        requestUnbufferedDispatch(event)
        activePointerId = event.getPointerId(pointerIndex)
        gestureTool = resolveGestureTool(toolType, event.buttonState)
        val x = event.getX(pointerIndex)
        val y = event.getY(pointerIndex)

        when (gestureTool) {
            InkTool.ERASER -> {
                beginEraserGesture(x, y)
                dryInkView.invalidate()
            }
            InkTool.PEN, InkTool.HIGHLIGHTER -> {
                beginWetInkStroke(event, pointerIndex, activePointerId, toolType)
            }
            InkTool.LINE, InkTool.ARROW, InkTool.RECT, InkTool.CIRCLE -> {
                val pressure = extractPressure(event, pointerIndex, toolType)
                beginShapeGesture(x, y, pressure)
                dryInkView.invalidate()
            }
        }
    }

    private fun beginWetInkStroke(event: MotionEvent, pointerIndex: Int, pointerId: Int, toolType: Int) {
        val swatch = INK_PALETTE[activeSwatchIndex.coerceIn(0, INK_PALETTE.lastIndex)]
        val colorHex = activeColorHex ?: swatch.hexFor(isLightTheme)
        val brush = createInkBrush(
            tool = gestureTool,
            colorHex = colorHex,
            size = activeSize,
            isLightSurface = isLightTheme,
            defaultInkArgb = defaultInkColor,
        )
        val strokeId = inProgressStrokesView.startStroke(
            event = event,
            pointerId = pointerId,
            brush = brush,
            motionEventToWorldTransform = viewToLogicalMatrix,
            strokeToWorldTransform = identityMatrix,
        )
        activeInProgressStrokeId = strokeId
        val id = UUID.randomUUID().toString()
        val page = currentPage()
        val pending = PendingWetStroke(
            id = id,
            pageId = page.id,
            tool = gestureTool,
            colorHex = colorHex,
            size = activeSize,
            toolType = toolType,
            startTimeMs = event.eventTime,
            viewScale = viewScale,
        )
        recordInputs(pending, event, pointerId, withHistory = false)
        pendingWetStrokes.add(strokeId, pending)
        val beginCallback = onWetStrokeBegin
        if (beginCallback != null) {
            val invScale = 1f / viewScale
            val startPt = InkPoint(
                x = event.getX(pointerIndex) * invScale,
                y = event.getY(pointerIndex) * invScale,
                pressure = extractPressure(event, pointerIndex, toolType),
            )
            beginCallback.invoke(ref(activePageIndex), id, gestureTool, colorHex, activeSize, startPt)
        }
    }

    private fun beginShapeGesture(xPx: Float, yPx: Float, pressure: Float) {
        val swatch = INK_PALETTE[activeSwatchIndex.coerceIn(0, INK_PALETTE.lastIndex)]
        val colorHex = activeColorHex ?: swatch.hexFor(isLightTheme)
        val invScale = 1f / viewScale
        val startPt = InkPoint(x = xPx * invScale, y = yPx * invScale, pressure = pressure)
        val shape = InFlightShape(
            id = UUID.randomUUID().toString(),
            pageId = currentPage().id,
            tool = gestureTool,
            colorHex = colorHex,
            size = activeSize,
            points = mutableListOf(startPt),
        )
        inFlightShape = shape
        onWetStrokeBegin?.invoke(ref(activePageIndex), shape.id, shape.tool, shape.colorHex, shape.size, startPt)
    }

    private fun cancelUnfinishedWetStrokes() {
        val activeWetId = activeInProgressStrokeId
        if (activeWetId != null) {
            val meta = pendingWetStrokes.cancel(activeWetId)
            activeInProgressStrokeId = null
            if (meta != null) {
                val pageIdx = pageIndexById(meta.pageId)
                if (pageIdx >= 0) {
                    onStrokesErased?.invoke(ref(pageIdx), listOf(meta.id))
                }
            }
        }
        inProgressStrokesView.cancelUnfinishedStrokes()
    }

    private fun isToolAllowed(toolType: Int): Boolean {
        if (!penOnlyMode) return true
        return toolType == MotionEvent.TOOL_TYPE_STYLUS ||
            toolType == MotionEvent.TOOL_TYPE_ERASER ||
            toolType == MotionEvent.TOOL_TYPE_MOUSE
    }

    private fun resolveGestureTool(toolType: Int, buttonState: Int): InkTool {
        val stylusEraser = toolType == MotionEvent.TOOL_TYPE_ERASER ||
            ((buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0 &&
                penBindings.primaryAction == PenButtonAction.ERASER) ||
            ((buttonState and MotionEvent.BUTTON_STYLUS_SECONDARY) != 0 &&
                penBindings.secondaryAction == PenButtonAction.ERASER)
        return if (stylusEraser) InkTool.ERASER else activeTool
    }

    private fun handleStylusButtonState(event: MotionEvent) {
        val current = event.buttonState and
            (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY)
        val rising = current and lastStylusButtonState.inv()
        lastStylusButtonState = current
        if (rising == 0) return
        if ((rising and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) {
            dispatchStylusMotionButton(isPrimary = true)
        }
        if ((rising and MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) {
            dispatchStylusMotionButton(isPrimary = false)
        }
    }

    private fun dispatchStylusMotionButton(isPrimary: Boolean) {
        if (captureButtonLearnMode) {
            onStylusMotionButtonDetected?.invoke(isPrimary)
            return
        }
        val action = if (isPrimary) penBindings.primaryAction else penBindings.secondaryAction
        if (action == PenButtonAction.UNDO || action == PenButtonAction.REDO) {
            onStylusButtonTriggered?.invoke(action)
        }
    }

    private fun computeSwipePreviewLabel(dx: Float): String {
        return if (dx < 0f) {
            if (activePageIndex < pages.lastIndex) {
                "Page ${activePageIndex + 2} / ${pages.size}"
            } else if (!isCurrentPageEmpty()) {
                "New Page · ${pages.size + 1}"
            } else {
                "Page ${pages.size} / ${pages.size} (empty)"
            }
        } else {
            if (activePageIndex > 0) {
                val willRemoveEmpty = activePageIndex == pages.lastIndex &&
                    pages.size > 1 &&
                    isCurrentPageEmpty()
                if (willRemoveEmpty) {
                    "Page $activePageIndex / ${pages.size - 1} · Drop empty"
                } else {
                    "Page $activePageIndex / ${pages.size}"
                }
            } else {
                "Page 1 / ${pages.size}"
            }
        }
    }

    private fun canNavigateHorizontally(dx: Float): Boolean {
        return if (dx < 0f) {
            activePageIndex < pages.lastIndex || !isCurrentPageEmpty()
        } else if (dx > 0f) {
            activePageIndex > 0
        } else {
            false
        }
    }

    private fun handleFingerSwipeCommit(dx: Float): Boolean {
        val curIndex = activePageIndex
        val pageCount = pages.size
        val curEmpty = isCurrentPageEmpty()
        val incomingStartPx = if (dx < 0f) {
            width * PAGE_SLIDE_INCOMING_FRACTION
        } else {
            -width * PAGE_SLIDE_INCOMING_FRACTION
        }
        return if (dx < 0f) {
            if (curIndex < pageCount - 1) {
                val target = curIndex + 1
                applyPageSlideTranslation(incomingStartPx)
                selectPage(target, toast = "Page ${target + 1} of $pageCount")
                true
            } else if (!curEmpty) {
                applyPageSlideTranslation(incomingStartPx)
                addPage(toast = "Added page ${pageCount + 1}")
                true
            } else {
                onPageChanged?.invoke(curIndex, pageCount, "This page is still empty")
                false
            }
        } else {
            if (curIndex > 0) {
                applyPageSlideTranslation(incomingStartPx)
                if (curIndex == pageCount - 1 && pageCount > 1 && curEmpty) {
                    deletePage(
                        index = curIndex,
                        toast = "Empty page removed",
                    )
                } else {
                    selectPage(curIndex - 1, toast = "Page $curIndex of $pageCount")
                    true
                }
            } else {
                onPageChanged?.invoke(0, pageCount, "Page 1 of $pageCount")
                false
            }
        }
    }

    private fun animatePageSlide(
        fromPx: Float,
        durationMs: Long,
        interpolator: DecelerateInterpolator,
    ) {
        cancelPageSlideAnimation(resetOffset = false)
        if (fromPx == 0f) {
            applyPageSlideTranslation(0f)
            return
        }
        applyPageSlideTranslation(fromPx)
        val animator = ValueAnimator.ofFloat(fromPx, 0f).apply {
            duration = durationMs
            this.interpolator = interpolator
            addUpdateListener { anim ->
                updatePageSlideOffset(anim.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (pageSlideAnimator === animation) {
                        pageSlideAnimator = null
                        applyPageSlideTranslation(0f)
                    }
                }
            })
        }
        pageSlideAnimator = animator
        animator.start()
    }

    private fun snapBackPageSlideIfNeeded() {
        val currentOffset = pageSlideOffsetPx
        if (currentOffset != 0f && pageSlideAnimator == null) {
            animatePageSlide(
                fromPx = currentOffset,
                durationMs = PAGE_SLIDE_CANCEL_DURATION_MS,
                interpolator = DecelerateInterpolator(PAGE_SLIDE_CANCEL_INTERPOLATOR_FACTOR),
            )
        }
    }

    private fun applyPageSlideTranslation(offsetPx: Float) {
        pageSlideOffsetPx = offsetPx
        if (dryInkView.translationX != offsetPx) {
            dryInkView.translationX = offsetPx
        }
    }

    private fun updatePageSlideOffset(newOffsetPx: Float) {
        val current = pageSlideOffsetPx
        if (abs(newOffsetPx - current) >= MIN_PAGE_SLIDE_DELTA_PX || (newOffsetPx == 0f && current != 0f)) {
            applyPageSlideTranslation(newOffsetPx)
        }
    }

    private fun cancelPageSlideAnimation(resetOffset: Boolean = true) {
        val running = pageSlideAnimator
        pageSlideAnimator = null
        running?.cancel()
        if (resetOffset && (pageSlideOffsetPx != 0f || dryInkView.translationX != 0f)) {
            applyPageSlideTranslation(0f)
        }
    }

    private fun resetFingerNav(clearPreview: Boolean = true) {
        if (clearPreview &&
            (fingerSwipeAxis == FingerSwipeAxis.HORIZONTAL || fingerSwipeAxis == FingerSwipeAxis.VERTICAL_UP)
        ) {
            onSwipePreviewChanged?.invoke(null)
        }
        fingerPointerId = MotionEvent.INVALID_POINTER_ID
        secondFingerPointerId = MotionEvent.INVALID_POINTER_ID
        twoFingerTapCandidate = false
        fingerSwipeAxis = FingerSwipeAxis.NONE
        fingerCanceled = false
    }

    private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density

    // -----------------------------------------------------------------------
    // Eraser (C++ ink-geometry Parallelogram Intersection + Shape Hit-Test)
    // -----------------------------------------------------------------------

    private fun beginEraserGesture(xPx: Float, yPx: Float) {
        eraserPageId = currentPage().id
        erasedInGesture.clear()
        lastEraserX = xPx
        lastEraserY = yPx
        currentEraserX = xPx
        currentEraserY = yPx
        eraseAlongSegment(xPx, yPx, xPx, yPx)
    }

    private fun continueEraserGesture(xPx: Float, yPx: Float) {
        val prevX = if (lastEraserX.isNaN()) xPx else lastEraserX
        val prevY = if (lastEraserY.isNaN()) yPx else lastEraserY
        eraseAlongSegment(prevX, prevY, xPx, yPx)
        lastEraserX = xPx
        lastEraserY = yPx
        currentEraserX = xPx
        currentEraserY = yPx
    }

    private fun eraseAlongSegment(x0Px: Float, y0Px: Float, x1Px: Float, y1Px: Float) {
        val invScale = 1f / viewScale
        val lx0 = x0Px * invScale
        val ly0 = y0Px * invScale
        val lx1 = x1Px * invScale
        val ly1 = y1Px * invScale

        eraserSegment.start.x = lx0
        eraserSegment.start.y = ly0
        eraserSegment.end.x = lx1
        eraserSegment.end.y = ly1
        eraserParallelogram.populateFromSegmentAndPadding(eraserSegment, ERASER_LOGICAL_RADIUS)

        val page = currentPage()
        val iter = page.strokes.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            val inkStroke = item.inkStroke
            val hit = if (inkStroke != null) {
                inkStroke.shape.intersects(eraserParallelogram, AffineTransform.IDENTITY)
            } else {
                hitTestShapeLogical(item, lx0, ly0, lx1, ly1, ERASER_LOGICAL_RADIUS)
            }
            if (hit) {
                erasedInGesture.add(item)
                iter.remove()
            }
        }
    }

    /** [event] is null when something else than lifting the pen ends a shape or the eraser. */
    private fun finishActiveGesture(event: MotionEvent?) {
        val wetStrokeId = activeInProgressStrokeId
        val pointerId = activePointerId
        val shape = inFlightShape
        var mutated = false
        var committedShapeEvent: Pair<Int, CanvasStroke>? = null
        var erasedSyncEvent: Pair<Int, List<String>>? = null

        activeInProgressStrokeId = null
        inFlightShape = null
        activePointerId = MotionEvent.INVALID_POINTER_ID

        if (wetStrokeId != null && event != null) {
            val wetMeta = pendingWetStrokes[wetStrokeId]
            if (wetMeta != null) recordInputs(wetMeta, event, pointerId, withHistory = false)
            inProgressStrokesView.finishStroke(event, pointerId, wetStrokeId)
            wetInkGate.onPenUp(SystemClock.uptimeMillis())
            scheduleStuckHandoffCheck()
            if (wetMeta != null) {
                val pageIdx = pageIndexById(wetMeta.pageId)
                if (pageIdx >= 0) {
                    onWetStrokeEnd?.invoke(ref(pageIdx), wetMeta.id)
                }
            }
        } else if (shape != null) {
            val pageIdx = pageIndexById(shape.pageId)
            if (pageIdx >= 0 && shape.points.isNotEmpty()) {
                val page = pages[pageIdx]
                val committed = CanvasStroke(
                    id = shape.id,
                    tool = shape.tool,
                    color = shape.colorHex,
                    size = shape.size,
                    inkStroke = null,
                    shapePoints = shape.points.toList(),
                )
                page.strokes.add(committed)
                pushUndoDelta(page, LocalUndoDelta.Added(listOf(committed)))
                committedShapeEvent = pageIdx to committed
                mutated = true
            }
            dryInkView.invalidate()
        } else if (erasedInGesture.isNotEmpty()) {
            val pageIdx = pageIndexById(eraserPageId).let { if (it >= 0) it else activePageIndex }
            val page = pages[pageIdx]
            val erasedCopy = erasedInGesture.toList()
            pushUndoDelta(page, LocalUndoDelta.Removed(erasedCopy))
            erasedSyncEvent = pageIdx to erasedCopy.map { it.id }
            mutated = true
        }

        val hadEraserCursor = !currentEraserX.isNaN() || !currentEraserY.isNaN()
        lastEraserX = Float.NaN
        lastEraserY = Float.NaN
        currentEraserX = Float.NaN
        currentEraserY = Float.NaN
        erasedInGesture.clear()
        if (hadEraserCursor) {
            dryInkView.invalidate()
        }

        onWritingStateChanged?.invoke(false)
        if (committedShapeEvent != null) {
            onWetStrokeEnd?.invoke(ref(committedShapeEvent.first), committedShapeEvent.second.id)
            onStrokeCommitted?.invoke(ref(committedShapeEvent.first), committedShapeEvent.second.toInkStroke())
        }
        if (erasedSyncEvent != null) {
            onStrokesErased?.invoke(ref(erasedSyncEvent.first), erasedSyncEvent.second)
        }
        if (mutated) {
            val (canUndo, canRedo) = undoRedoPair()
            onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            onDocumentMutated?.invoke()
        }
    }

    private fun cancelActiveGesture(event: MotionEvent?) {
        val wetStrokeId = activeInProgressStrokeId
        val shape = inFlightShape
        var erasedMutated = false
        var erasedSyncEvent: Pair<Int, List<String>>? = null

        activeInProgressStrokeId = null
        inFlightShape = null
        activePointerId = MotionEvent.INVALID_POINTER_ID

        if (wetStrokeId != null) {
            val meta = pendingWetStrokes.cancel(wetStrokeId)
            inProgressStrokesView.cancelStroke(wetStrokeId, event)
            if (meta != null) {
                val pageIdx = pageIndexById(meta.pageId)
                if (pageIdx >= 0) {
                    erasedSyncEvent = pageIdx to listOf(meta.id)
                }
            }
        } else if (shape != null) {
            val pageIdx = pageIndexById(shape.pageId)
            if (pageIdx >= 0) {
                erasedSyncEvent = pageIdx to listOf(shape.id)
            }
        } else if (erasedInGesture.isNotEmpty()) {
            val pageIdx = pageIndexById(eraserPageId).let { if (it >= 0) it else activePageIndex }
            val page = pages[pageIdx]
            val erasedCopy = erasedInGesture.toList()
            pushUndoDelta(page, LocalUndoDelta.Removed(erasedCopy))
            erasedSyncEvent = pageIdx to erasedCopy.map { it.id }
            erasedMutated = true
        }

        lastEraserX = Float.NaN
        lastEraserY = Float.NaN
        currentEraserX = Float.NaN
        currentEraserY = Float.NaN
        erasedInGesture.clear()
        dryInkView.invalidate()

        onWritingStateChanged?.invoke(false)
        if (erasedSyncEvent != null) {
            onStrokesErased?.invoke(ref(erasedSyncEvent.first), erasedSyncEvent.second)
        }
        if (erasedMutated) {
            val (canUndo, canRedo) = undoRedoPair()
            onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            onDocumentMutated?.invoke()
        }
    }

    private fun extractPressure(event: MotionEvent, pointerIndex: Int, toolType: Int): Float =
        sanitizePressure(event.getPressure(pointerIndex), toolType)

    private fun sanitizePressure(raw: Float, toolType: Int): Float {
        if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
            return if (raw <= 0f) 0.5f else raw.coerceIn(0.05f, 1f)
        }
        return if (raw <= 0f || raw == 1f) 0.5f else raw.coerceIn(0.05f, 1f)
    }

    // -----------------------------------------------------------------------
    // Shape Hit-Testing in Logical 860f Coordinates
    // -----------------------------------------------------------------------

    private fun hitTestShapeLogical(
        stroke: CanvasStroke,
        ex0: Float,
        ey0: Float,
        ex1: Float,
        ey1: Float,
        hitRadius: Float,
    ): Boolean {
        val pts = stroke.shapePoints
        if (pts.isNullOrEmpty()) return false
        val threshold = hitRadius + stroke.size * 0.5f
        val a = pts.first()
        val b = pts.last()

        return when (stroke.tool) {
            InkTool.LINE, InkTool.ARROW -> {
                segmentToSegmentDist(a.x, a.y, b.x, b.y, ex0, ey0, ex1, ey1) <= threshold
            }
            InkTool.RECT -> {
                val l = min(a.x, b.x)
                val r = max(a.x, b.x)
                val t = min(a.y, b.y)
                val bt = max(a.y, b.y)
                segmentToSegmentDist(l, t, r, t, ex0, ey0, ex1, ey1) <= threshold ||
                    segmentToSegmentDist(r, t, r, bt, ex0, ey0, ex1, ey1) <= threshold ||
                    segmentToSegmentDist(r, bt, l, bt, ex0, ey0, ex1, ey1) <= threshold ||
                    segmentToSegmentDist(l, bt, l, t, ex0, ey0, ex1, ey1) <= threshold
            }
            InkTool.CIRCLE -> {
                val cx = (a.x + b.x) * 0.5f
                val cy = (a.y + b.y) * 0.5f
                val rx = max(1f, abs(b.x - a.x) * 0.5f)
                val ry = max(1f, abs(b.y - a.y) * 0.5f)
                val mx = (ex0 + ex1) * 0.5f
                val my = (ey0 + ey1) * 0.5f
                val nx = (mx - cx) / rx
                val ny = (my - cy) / ry
                val normDist = hypot(nx.toDouble(), ny.toDouble()).toFloat()
                val radialDist = abs(normDist - 1f) * min(rx, ry)
                radialDist <= threshold
            }
            InkTool.PEN, InkTool.HIGHLIGHTER, InkTool.ERASER -> false
        }
    }

    private fun pointToSegmentDist(
        px: Float,
        py: Float,
        ax: Float,
        ay: Float,
        bx: Float,
        by: Float,
    ): Float {
        val abx = bx - ax
        val aby = by - ay
        val lenSq = abx * abx + aby * aby
        if (lenSq <= 1e-6f) {
            return hypot((px - ax).toDouble(), (py - ay).toDouble()).toFloat()
        }
        val t = (((px - ax) * abx + (py - ay) * aby) / lenSq).coerceIn(0f, 1f)
        val projX = ax + t * abx
        val projY = ay + t * aby
        return hypot((px - projX).toDouble(), (py - projY).toDouble()).toFloat()
    }

    private fun segmentToSegmentDist(
        ax: Float,
        ay: Float,
        bx: Float,
        by: Float,
        cx: Float,
        cy: Float,
        dx: Float,
        dy: Float,
    ): Float {
        val d1 = pointToSegmentDist(ax, ay, cx, cy, dx, dy)
        val d2 = pointToSegmentDist(bx, by, cx, cy, dx, dy)
        val d3 = pointToSegmentDist(cx, cy, ax, ay, bx, by)
        val d4 = pointToSegmentDist(dx, dy, ax, ay, bx, by)
        return min(min(d1, d2), min(d3, d4))
    }

    // -----------------------------------------------------------------------
    // Internal Helpers
    // -----------------------------------------------------------------------

    private fun currentPage(): MutablePage {
        if (pages.isEmpty()) {
            pages.add(emptyPage())
            activePageIndex = 0
        }
        activePageIndex = activePageIndex.coerceIn(0, pages.lastIndex)
        return pages[activePageIndex]
    }

    private fun undoRedoPair(): Pair<Boolean, Boolean> {
        val page = currentPage()
        val canUndo = (localUndoByPage[page.id]?.isNotEmpty() == true) || page.strokes.isNotEmpty()
        val canRedo = localRedoByPage[page.id]?.isNotEmpty() == true
        return canUndo to canRedo
    }

    private fun pushUndoDelta(page: MutablePage, delta: LocalUndoDelta) {
        val undoStack = localUndoByPage.getOrPut(page.id) { ArrayDeque() }
        pushCapped(undoStack, delta)
        localRedoByPage[page.id]?.clear()
    }

    private fun pushCapped(stack: ArrayDeque<LocalUndoDelta>, delta: LocalUndoDelta) {
        stack.addLast(delta)
        if (stack.size > MAX_LOCAL_HISTORY) {
            stack.removeFirst()
        }
    }

    private fun emptyPage() = MutablePage(id = newPageId(), background = PaperTemplate.RULED, strokes = mutableListOf())

    private fun ref(pageIndex: Int) = PageRef(pages[pageIndex].id, pageIndex)

    private fun pageIndexById(pageId: String): Int = pages.indexOfFirst { it.id == pageId }

    private fun addRemoteStrokeToPage(page: MutablePage, src: InkStroke): CanvasStroke? {
        if (src.tool == InkTool.ERASER) return null
        if (page.strokes.any { it.id == src.id }) return null
        return addRemoteStrokeUnchecked(page, src)
    }

    private fun buildCanvasStroke(src: InkStroke): CanvasStroke? {
        if (isFreehandInkTool(src.tool)) {
            val inkStroke = buildInkStroke(
                inkStroke = src,
                isLightSurface = isLightTheme,
                defaultInkArgb = defaultInkColor,
            ) ?: return null
            return CanvasStroke(
                id = src.id,
                tool = src.tool,
                color = src.color,
                size = src.size,
                inkStroke = inkStroke,
                shapePoints = null,
                cachedEncodedInputs = src.encodedInputs,
            )
        }
        if (src.points.isEmpty()) return null
        return CanvasStroke(
            id = src.id,
            tool = src.tool,
            color = src.color,
            size = src.size,
            inkStroke = null,
            shapePoints = src.points,
        )
    }

    private fun addRemoteStrokeUnchecked(page: MutablePage, src: InkStroke): CanvasStroke? {
        val added = buildCanvasStroke(src) ?: return null
        page.strokes.add(added)
        return added
    }

    private fun removeRemoteActiveStrokesForPage(pageId: String): Boolean {
        var removed = false
        val iter = remoteActiveStrokes.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.pageId == pageId) {
                iter.remove()
                removed = true
            }
        }
        return removed
    }

    private fun drawRemoteActiveStroke(canvas: Canvas, scale: Float, remote: RemoteActiveStroke) {
        val pts = remote.points
        if (pts.isEmpty()) return
        if (!isFreehandInkTool(remote.tool)) {
            val argb = resolveStrokeColorArgb(remote.colorHex, isLightTheme, defaultInkColor)
            drawShapePrimitives(
                canvas = canvas,
                scale = scale,
                tool = remote.tool,
                colorArgb = argb,
                strokeSize = remote.size,
                pts = pts,
                paints = uiPaints,
            )
            return
        }

        val argb = resolveInkBrushColorArgb(remote.tool, remote.colorHex, isLightTheme, defaultInkColor)
        val widthLogical = when (remote.tool) {
            InkTool.HIGHLIGHTER -> remote.size * HIGHLIGHTER_WIDTH_MULTIPLIER
            InkTool.PEN -> remote.size * PEN_WIDTH_MULTIPLIER
            else -> remote.size
        }.coerceAtLeast(1f)

        if (pts.size == 1) {
            uiPaints.fillPaint.color = argb
            val p0 = pts[0]
            canvas.drawCircle(p0.x * scale, p0.y * scale, widthLogical * 0.5f * scale, uiPaints.fillPaint)
            return
        }

        val path = uiPaints.reusableStrokePath
        path.reset()
        val p0 = pts[0]
        var prevX = p0.x * scale
        var prevY = p0.y * scale
        path.moveTo(prevX, prevY)
        for (i in 1 until pts.size) {
            val pt = pts[i]
            val curX = pt.x * scale
            val curY = pt.y * scale
            val midX = (prevX + curX) * 0.5f
            val midY = (prevY + curY) * 0.5f
            path.quadTo(prevX, prevY, midX, midY)
            prevX = curX
            prevY = curY
        }
        path.lineTo(prevX, prevY)

        uiPaints.strokePaint.color = argb
        uiPaints.strokePaint.strokeWidth = widthLogical * scale
        canvas.drawPath(path, uiPaints.strokePaint)
    }

    private fun restoreStrokesDedup(page: MutablePage, strokes: List<CanvasStroke>): List<CanvasStroke> {
        val existingIds = page.strokes.mapTo(HashSet(page.strokes.size)) { it.id }
        val restored = ArrayList<CanvasStroke>(strokes.size)
        for (stroke in strokes) {
            if (existingIds.add(stroke.id)) {
                recolorCanvasStrokeInPlace(stroke)
                page.strokes.add(stroke)
                restored.add(stroke)
            }
        }
        return restored
    }

    private fun recolorCanvasStrokeInPlace(stroke: CanvasStroke) {
        val current = stroke.inkStroke ?: return
        stroke.inkStroke = recolorInkStroke(
            stroke = current,
            tool = stroke.tool,
            colorHex = stroke.color,
            isLightSurface = isLightTheme,
            defaultInkArgb = defaultInkColor,
        )
    }

    private fun cancelPendingAndActiveForPage(pageId: String): Boolean {
        var canceledActive = false
        if (inFlightShape?.pageId == pageId) {
            inFlightShape = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            canceledActive = true
        }
        val activeWetId = activeInProgressStrokeId
        if (activeWetId != null && pendingWetStrokes[activeWetId]?.pageId == pageId) {
            inProgressStrokesView.cancelStroke(activeWetId)
            pendingWetStrokes.cancel(activeWetId)
            activeInProgressStrokeId = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            canceledActive = true
        }
        if (gestureTool == InkTool.ERASER &&
            activePointerId != MotionEvent.INVALID_POINTER_ID &&
            eraserPageId == pageId
        ) {
            activePointerId = MotionEvent.INVALID_POINTER_ID
            lastEraserX = Float.NaN
            lastEraserY = Float.NaN
            currentEraserX = Float.NaN
            currentEraserY = Float.NaN
            erasedInGesture.clear()
            canceledActive = true
        }
        val finishedIdsToDrop = pendingWetStrokes.settle { it.pageId == pageId }.keys
        if (finishedIdsToDrop.isNotEmpty()) {
            val finishedKeys = inProgressStrokesView.getFinishedStrokes().keys
            val removable = finishedIdsToDrop.filterTo(HashSet()) { it in finishedKeys }
            if (removable.isNotEmpty()) {
                inProgressStrokesView.removeFinishedStrokes(removable)
                removable.forEach { pendingWetStrokes.onHandoff(it) }
            }
        }
        return canceledActive
    }

    private fun ensureBackgroundBitmap(w: Int, h: Int, template: PaperTemplate): Bitmap {
        val existing = backgroundBitmap
        if (existing != null &&
            !existing.isRecycled &&
            existing.width == w &&
            existing.height == h &&
            cachedBgTemplate == template &&
            cachedBgColor == canvasBgColor &&
            cachedBgGridColor == gridLineColor &&
            cachedBgLightTheme == isLightTheme
        ) {
            return existing
        }

        val target: Bitmap
        val targetCanvas: Canvas
        if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h) {
            target = existing
            targetCanvas = backgroundCanvas ?: Canvas(target).also { backgroundCanvas = it }
        } else {
            existing?.recycle()
            target = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            targetCanvas = Canvas(target)
            backgroundBitmap = target
            backgroundCanvas = targetCanvas
        }

        targetCanvas.drawColor(canvasBgColor)
        drawBackground(
            canvas = targetCanvas,
            w = w.toFloat(),
            h = h.toFloat(),
            scale = viewScale,
            template = template,
            gridColor = gridLineColor,
            lightTheme = isLightTheme,
            paints = uiPaints,
        )

        cachedBgTemplate = template
        cachedBgColor = canvasBgColor
        cachedBgGridColor = gridLineColor
        cachedBgLightTheme = isLightTheme
        return target
    }

    private fun releaseBackgroundBitmap() {
        backgroundBitmap?.recycle()
        backgroundBitmap = null
        backgroundCanvas = null
        cachedBgTemplate = null
    }

    private fun getOrDecodeImageBitmap(image: InkImage): Bitmap? {
        val cached = imageBitmapCache[image.id]
        if (cached != null && !cached.isRecycled) return cached
        val decoded = BitmapFactory.decodeByteArray(image.pngBytes, 0, image.pngBytes.size) ?: return null
        decoded.setHasMipMap(true) // Crops hold more pixels than the page shows.
        imageBitmapCache[image.id] = decoded
        val oldest = imageBitmapCache.values.iterator()
        var bytes = imageBitmapCache.values.sumOf { it.allocationByteCount.toLong() }
        while (bytes > MAX_IMAGE_CACHE_BYTES && imageBitmapCache.size > 1) {
            bytes -= oldest.next().allocationByteCount
            oldest.remove()
        }
        return decoded
    }

    private fun clearImageBitmapCache() {
        for (bmp in imageBitmapCache.values) {
            if (!bmp.isRecycled) bmp.recycle()
        }
        imageBitmapCache.clear()
    }

    // -----------------------------------------------------------------------
    // Direct Finger Image Selection, Manipulation & Cross-Page Edge Drag
    // -----------------------------------------------------------------------

    private fun clearImageSelection() {
        cancelEdgeHoldTimer()
        selectedImageId = null
        imagePointerId = MotionEvent.INVALID_POINTER_ID
        imageGestureMode = ImageGestureMode.NONE
        imageDragOffsetX = 0f
        imageDragOffsetY = 0f
    }

    private fun cancelEdgeHoldTimer() {
        edgeHoldRunnable?.let { removeCallbacks(it) }
        edgeHoldRunnable = null
        edgeHoldSide = 0
    }

    private fun tryBeginImageGesture(
        event: MotionEvent,
        pointerIndex: Int,
    ): Boolean {
        val invScale = 1f / viewScale
        val lx = event.getX(pointerIndex) * invScale
        val ly = event.getY(pointerIndex) * invScale
        val page = currentPage()

        val sel = selectedImageId?.let { id -> page.images.firstOrNull { it.id == id } }
        if (sel != null) {
            // 1. Delete × badge (top-right)
            if (hypot((lx - (sel.x + sel.width)).toDouble(), (ly - sel.y).toDouble()) <= DELETE_BADGE_HIT_RADIUS) {
                page.images.removeAll { it.id == sel.id }
                imageBitmapCache.remove(sel.id)?.recycle()
                clearImageSelection()
                imagePointerId = event.getPointerId(pointerIndex)
                recordImageChange(before = sel, after = null)
                onImageDeleted?.invoke(ref(activePageIndex), sel.id)
                onDocumentMutated?.invoke()
                dryInkView.invalidate()
                return true
            }

            // 2. Aspect-ratio resize handle (bottom-right)
            if (hypot((lx - (sel.x + sel.width)).toDouble(), (ly - (sel.y + sel.height)).toDouble()) <= RESIZE_HANDLE_HIT_RADIUS) {
                cancelPageSlideAnimation()
                imagePointerId = event.getPointerId(pointerIndex)
                imageGestureMode = ImageGestureMode.RESIZING
                imageGestureStartLogicalX = lx
                imageGestureStartLogicalY = ly
                resizeOrigWidth = sel.width
                resizeOrigHeight = sel.height
                resizeCurWidth = sel.width
                resizeCurHeight = sel.height
                dryInkView.invalidate()
                return true
            }

            // 3. Drag the currently selected image (both finger and pen)
            if (lx >= sel.x && lx <= sel.x + sel.width && ly >= sel.y && ly <= sel.y + sel.height) {
                cancelPageSlideAnimation()
                cancelEdgeHoldTimer()
                imagePointerId = event.getPointerId(pointerIndex)
                imageGestureMode = ImageGestureMode.DRAGGING
                imageGestureStartLogicalX = lx
                imageGestureStartLogicalY = ly
                imageLastLogicalX = lx
                imageLastLogicalY = ly
                imageDragOffsetX = 0f
                imageDragOffsetY = 0f
                dryInkView.invalidate()
                return true
            }
        }

        // 4. Touch outside selected image & handles -> clear image selection cleanly
        if (selectedImageId != null) {
            clearImageSelection()
            dryInkView.invalidate()
        }
        return false
    }

    private fun imageAt(event: MotionEvent, pointerIndex: Int): InkImage? {
        val lx = event.getX(pointerIndex) / viewScale
        val ly = event.getY(pointerIndex) / viewScale
        return currentPage().images.lastOrNull {
            lx >= it.x && lx <= it.x + it.width && ly >= it.y && ly <= it.y + it.height
        }
    }

    /** A picture is selected by tapping it, so that swiping over one doesn't move it. */
    private fun selectImageAt(event: MotionEvent, pointerIndex: Int) {
        selectedImageId = (imageAt(event, pointerIndex) ?: return).id
        dryInkView.invalidate()
    }

    private fun continueImageGesture(event: MotionEvent) {
        val idx = event.findPointerIndex(imagePointerId)
        if (idx < 0) return
        if (event.getToolType(idx) != MotionEvent.TOOL_TYPE_FINGER) {
            lastStylusEventTimeMs = event.eventTime
        }
        val invScale = 1f / viewScale
        val lx = event.getX(idx) * invScale
        val ly = event.getY(idx) * invScale

        when (imageGestureMode) {
            ImageGestureMode.DRAGGING -> {
                imageLastLogicalX = lx
                imageLastLogicalY = ly
                imageDragOffsetX = lx - imageGestureStartLogicalX
                imageDragOffsetY = ly - imageGestureStartLogicalY
                updateCrossPageEdgeHold(lx)
                dryInkView.invalidate()
            }
            ImageGestureMode.RESIZING -> {
                val img = currentPage().images.firstOrNull { it.id == selectedImageId } ?: return
                val aspect = if (resizeOrigWidth > 0f) resizeOrigHeight / resizeOrigWidth else 1f
                val newWidth = max(MIN_IMAGE_WIDTH, lx - img.x)
                resizeCurWidth = newWidth
                resizeCurHeight = newWidth * aspect
                dryInkView.invalidate()
            }
            ImageGestureMode.NONE -> Unit
        }
    }

    private fun canCrossPageMoveRight(pageIndex: Int): Boolean {
        if (pageIndex < pages.lastIndex) return true
        val page = pages[pageIndex]
        return page.strokes.isNotEmpty() || page.images.size > 1
    }

    private fun updateCrossPageEdgeHold(lx: Float) {
        val targetSide = when {
            lx <= EDGE_HOLD_ZONE_LOGICAL && activePageIndex > 0 -> -1
            lx >= PORTRAIT_SHEET_WIDTH - EDGE_HOLD_ZONE_LOGICAL && canCrossPageMoveRight(activePageIndex) -> 1
            else -> 0
        }
        if (targetSide == edgeHoldSide) return
        cancelEdgeHoldTimer()
        edgeHoldSide = targetSide
        if (targetSide != 0) {
            val side = targetSide
            val runnable = Runnable {
                edgeHoldRunnable = null
                performCrossPageImageMove(side)
            }
            edgeHoldRunnable = runnable
            postDelayed(runnable, EDGE_HOLD_DURATION_MS)
        }
    }

    private fun performCrossPageImageMove(side: Int) {
        if (imageGestureMode != ImageGestureMode.DRAGGING) return
        val imgId = selectedImageId ?: return
        val fromPageIndex = activePageIndex
        val fromPage = pages[fromPageIndex]
        val imgIdx = fromPage.images.indexOfFirst { it.id == imgId }
        if (imgIdx < 0) {
            cancelEdgeHoldTimer()
            dryInkView.invalidate()
            return
        }
        val toPageIndex = if (side < 0) {
            if (fromPageIndex <= 0) {
                cancelEdgeHoldTimer()
                dryInkView.invalidate()
                return
            }
            fromPageIndex - 1
        } else {
            if (!canCrossPageMoveRight(fromPageIndex)) {
                cancelEdgeHoldTimer()
                dryInkView.invalidate()
                return
            }
            fromPageIndex + 1
        }

        val originalImg = fromPage.images[imgIdx]
        val movedImg = fromPage.images.removeAt(imgIdx).let {
            it.copy(x = it.x + imageDragOffsetX, y = it.y + imageDragOffsetY)
        }
        imageGestureStartLogicalX = imageLastLogicalX
        imageGestureStartLogicalY = imageLastLogicalY
        imageDragOffsetX = 0f
        imageDragOffsetY = 0f
        edgeHoldSide = 0

        if (toPageIndex >= pages.size) {
            addPageInternal(toast = "Added page ${pages.size + 1}", clearSel = false)
        } else {
            activePageIndex = toPageIndex
            val (canUndo, canRedo) = undoRedoPair()
            onPageChanged?.invoke(activePageIndex, pages.size, "Page ${toPageIndex + 1} / ${pages.size}")
            onUndoRedoStateChanged?.invoke(canUndo, canRedo)
            onPageSelectedByUser?.invoke(activePageIndex)
        }

        pages[toPageIndex].images.add(movedImg)
        recordImageChange(before = originalImg, after = movedImg, beforePageId = fromPage.id)
        onImageMovedAcrossPages?.invoke(ref(fromPageIndex), ref(toPageIndex), movedImg)
        onDocumentMutated?.invoke()
        dryInkView.invalidate()
    }

    private fun finishImageGesture() {
        cancelEdgeHoldTimer()
        val mode = imageGestureMode
        imageGestureMode = ImageGestureMode.NONE
        imagePointerId = MotionEvent.INVALID_POINTER_ID
        val imgId = selectedImageId

        when (mode) {
            ImageGestureMode.DRAGGING -> {
                val dx = imageDragOffsetX
                val dy = imageDragOffsetY
                imageDragOffsetX = 0f
                imageDragOffsetY = 0f
                if (imgId != null && hypot(dx.toDouble(), dy.toDouble()) > 0.5) {
                    val page = currentPage()
                    val idx = page.images.indexOfFirst { it.id == imgId }
                    if (idx >= 0) {
                        val before = page.images[idx]
                        val updated = before.copy(x = before.x + dx, y = before.y + dy)
                        page.images[idx] = updated
                        recordImageChange(before, updated)
                        onImageUpdated?.invoke(ref(activePageIndex), updated)
                        onDocumentMutated?.invoke()
                    }
                }
            }
            ImageGestureMode.RESIZING -> {
                if (imgId != null) {
                    val page = currentPage()
                    val idx = page.images.indexOfFirst { it.id == imgId }
                    if (idx >= 0) {
                        val before = page.images[idx]
                        val updated = before.copy(width = resizeCurWidth, height = resizeCurHeight)
                        page.images[idx] = updated
                        recordImageChange(before, updated)
                        onImageUpdated?.invoke(ref(activePageIndex), updated)
                        onDocumentMutated?.invoke()
                    }
                }
            }
            ImageGestureMode.NONE -> Unit
        }
        dryInkView.invalidate()
    }

    private fun cancelImageGesture() {
        cancelEdgeHoldTimer()
        imageGestureMode = ImageGestureMode.NONE
        imagePointerId = MotionEvent.INVALID_POINTER_ID
        imageDragOffsetX = 0f
        imageDragOffsetY = 0f
        dryInkView.invalidate()
    }

    private fun drawImageSelectionOverlay(canvas: Canvas, scale: Float, viewW: Float, viewH: Float) {
        if (edgeHoldSide != 0 && imageGestureMode == ImageGestureMode.DRAGGING) {
            val outerW = 18f * scale
            val innerW = 5f * scale
            if (edgeHoldSide < 0) {
                uiPaints.fillPaint.color = EDGE_GLOW_OUTER_COLOR
                canvas.drawRect(0f, 0f, outerW, viewH, uiPaints.fillPaint)
                uiPaints.fillPaint.color = EDGE_GLOW_INNER_COLOR
                canvas.drawRect(0f, 0f, innerW, viewH, uiPaints.fillPaint)
            } else {
                uiPaints.fillPaint.color = EDGE_GLOW_OUTER_COLOR
                canvas.drawRect(viewW - outerW, 0f, viewW, viewH, uiPaints.fillPaint)
                uiPaints.fillPaint.color = EDGE_GLOW_INNER_COLOR
                canvas.drawRect(viewW - innerW, 0f, viewW, viewH, uiPaints.fillPaint)
            }
        }

        val sel = selectedImageId?.let { id -> currentPage().images.firstOrNull { it.id == id } } ?: return
        val rect = uiPaints.reusableSelectionRect
        when (imageGestureMode) {
            ImageGestureMode.RESIZING -> rect.set(
                sel.x * scale,
                sel.y * scale,
                (sel.x + resizeCurWidth) * scale,
                (sel.y + resizeCurHeight) * scale,
            )
            ImageGestureMode.DRAGGING -> rect.set(
                (sel.x + imageDragOffsetX) * scale,
                (sel.y + imageDragOffsetY) * scale,
                (sel.x + imageDragOffsetX + sel.width) * scale,
                (sel.y + imageDragOffsetY + sel.height) * scale,
            )
            ImageGestureMode.NONE -> rect.set(
                sel.x * scale,
                sel.y * scale,
                (sel.x + sel.width) * scale,
                (sel.y + sel.height) * scale,
            )
        }
        canvas.drawRect(rect, uiPaints.selectionStrokePaint)

        if (imageGestureMode != ImageGestureMode.NONE) return

        // Delete badge (×) at top-right
        val delR = DELETE_BADGE_RADIUS * scale
        val delX = rect.right
        val delY = rect.top
        uiPaints.badgeFillPaint.color = DELETE_BADGE_COLOR
        canvas.drawCircle(delX, delY, delR, uiPaints.badgeFillPaint)
        uiPaints.badgeStrokePaint.color = Color.WHITE
        uiPaints.badgeStrokePaint.strokeWidth = max(2f, 2.2f * scale)
        val cross = delR * 0.42f
        canvas.drawLine(delX - cross, delY - cross, delX + cross, delY + cross, uiPaints.badgeStrokePaint)
        canvas.drawLine(delX + cross, delY - cross, delX - cross, delY + cross, uiPaints.badgeStrokePaint)

        // Aspect-ratio resize handle at bottom-right
        val resR = RESIZE_HANDLE_RADIUS * scale
        val resX = rect.right
        val resY = rect.bottom
        uiPaints.badgeFillPaint.color = Color.WHITE
        canvas.drawCircle(resX, resY, resR, uiPaints.badgeFillPaint)
        uiPaints.badgeStrokePaint.color = SELECTION_ACCENT_COLOR
        uiPaints.badgeStrokePaint.strokeWidth = max(2f, 2.4f * scale)
        canvas.drawCircle(resX, resY, resR, uiPaints.badgeStrokePaint)
        uiPaints.badgeFillPaint.color = SELECTION_ACCENT_COLOR
        canvas.drawCircle(resX, resY, resR * 0.36f, uiPaints.badgeFillPaint)
    }
}

internal enum class FingerSwipeAxis {
    NONE,
    HORIZONTAL,
    VERTICAL_UP,
    VERTICAL_DOWN,
}

private const val HORIZONTAL_SWIPE_AXIS_RATIO = 1.4f
private const val VERTICAL_SWIPE_AXIS_RATIO = 1.6f
private const val HORIZONTAL_SWIPE_DAMPING = 0.42f
private const val HORIZONTAL_SWIPE_MAX_FRACTION = 0.35f
private const val HORIZONTAL_SWIPE_EDGE_DAMPING = 0.14f
private const val HORIZONTAL_SWIPE_EDGE_MAX_FRACTION = 0.12f

internal fun computeCanvasSwipeOffsetPx(
    dx: Float,
    viewWidth: Float,
    canNavigateInDirection: Boolean,
): Float {
    if (viewWidth <= 0f) return 0f
    val damping = if (canNavigateInDirection) HORIZONTAL_SWIPE_DAMPING else HORIZONTAL_SWIPE_EDGE_DAMPING
    val maxOffset = viewWidth * if (canNavigateInDirection) {
        HORIZONTAL_SWIPE_MAX_FRACTION
    } else {
        HORIZONTAL_SWIPE_EDGE_MAX_FRACTION
    }
    return (dx * damping).coerceIn(-maxOffset, maxOffset)
}

internal fun classifyFingerSwipeAxis(
    dx: Float,
    dy: Float,
    touchSlopPx: Float,
    swipeUpEnabled: Boolean,
    swipeDownEnabled: Boolean = false,
): FingerSwipeAxis {
    val absDx = abs(dx)
    val absDy = abs(dy)
    if (absDx > touchSlopPx && absDx > absDy * HORIZONTAL_SWIPE_AXIS_RATIO) {
        return FingerSwipeAxis.HORIZONTAL
    }
    if (swipeUpEnabled && dy < -touchSlopPx && absDy > absDx * VERTICAL_SWIPE_AXIS_RATIO) {
        return FingerSwipeAxis.VERTICAL_UP
    }
    if (swipeDownEnabled && dy > touchSlopPx && absDy > absDx * VERTICAL_SWIPE_AXIS_RATIO) {
        return FingerSwipeAxis.VERTICAL_DOWN
    }
    return FingerSwipeAxis.NONE
}

internal fun shouldCommitHorizontalSwipe(
    lockedAxis: FingerSwipeAxis,
    dx: Float,
    dy: Float,
    thresholdPx: Float,
): Boolean = lockedAxis == FingerSwipeAxis.HORIZONTAL &&
    abs(dx) >= thresholdPx &&
    abs(dx) > abs(dy) * HORIZONTAL_SWIPE_AXIS_RATIO

internal fun shouldCommitSwipeUp(
    lockedAxis: FingerSwipeAxis,
    dx: Float,
    dy: Float,
    thresholdPx: Float,
): Boolean = lockedAxis == FingerSwipeAxis.VERTICAL_UP &&
    dy <= -thresholdPx &&
    abs(dy) > abs(dx) * HORIZONTAL_SWIPE_AXIS_RATIO

internal fun shouldCommitSwipeDown(
    lockedAxis: FingerSwipeAxis,
    dx: Float,
    dy: Float,
    thresholdPx: Float,
): Boolean = lockedAxis == FingerSwipeAxis.VERTICAL_DOWN &&
    dy >= thresholdPx &&
    abs(dy) > abs(dx) * HORIZONTAL_SWIPE_AXIS_RATIO
