package com.whiteboard2.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke as DrawStroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.ink.strokes.Stroke
import com.whiteboard2.desktop.DesktopWhiteboardViewModel
import com.whiteboard2.desktop.RemoteStroke
import com.whiteboard2.desktop.data.WorkspaceDb
import com.whiteboard2.ink.buildWbInkStroke
import com.whiteboard2.ink.isFreehandTool
import com.whiteboard2.ink.resolveWbBrushColorArgb
import com.whiteboard2.ink.strokeIntersectsEraserSegment
import com.whiteboard2.ink.toComposePaths
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.PORTRAIT_SHEET_WIDTH
import com.whiteboard2.model.WbImage
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import java.io.File
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.jetbrains.skia.Image as SkiaImage

private const val ERASER_RADIUS = 12f
private const val PAPER_STEP = 32f

/** A stroke's C++ `androidx.ink` mesh converted once to Compose paths (colour is applied at draw time). */
class StrokeRender(val stroke: Stroke?, val paths: List<Path>)

class StrokeRenderCache {
    private val map = HashMap<String, StrokeRender>()
    private val imageMap = HashMap<String, ImageBitmap>()

    fun get(stroke: WbStroke): StrokeRender = map.getOrPut(stroke.id) { build(stroke) }

    fun getImage(image: WbImage): ImageBitmap = imageMap.getOrPut(image.id) {
        SkiaImage.makeFromEncoded(Base64.decode(image.pngBase64)).toComposeImageBitmap()
    }

    companion object {
        fun build(stroke: WbStroke): StrokeRender {
            val ink = buildWbInkStroke(stroke, isLightSurface = false)
            return StrokeRender(ink, ink?.shape?.toComposePaths().orEmpty())
        }
    }
}

class PageStyle(val bgArgb: Int, val gridArgb: Int, val borderArgb: Int, val defaultInkArgb: Int, val isLight: Boolean)

private fun DrawScope.drawPaper(template: WbPaperTemplate, w: Float, h: Float, style: PageStyle) {
    val grid = Color(style.gridArgb)
    when (template) {
        WbPaperTemplate.BLANK -> Unit
        WbPaperTemplate.DOTS -> {
            val dots = buildList {
                var y = PAPER_STEP
                while (y < h) {
                    var x = PAPER_STEP
                    while (x < w) { add(Offset(x, y)); x += PAPER_STEP }
                    y += PAPER_STEP
                }
            }
            drawPoints(dots, PointMode.Points, grid, strokeWidth = 3.2f, cap = StrokeCap.Round)
        }
        WbPaperTemplate.GRID -> {
            var x = PAPER_STEP
            while (x < w) { drawLine(grid, Offset(x, 0f), Offset(x, h), 1f); x += PAPER_STEP }
            var y = PAPER_STEP
            while (y < h) { drawLine(grid, Offset(0f, y), Offset(w, y), 1f); y += PAPER_STEP }
        }
        WbPaperTemplate.RULED -> {
            var y = 64f
            while (y < h) { drawLine(grid, Offset(0f, y), Offset(w, y), 1.2f); y += 40f }
        }
        WbPaperTemplate.AXES -> {
            val cx = w / 2
            val cy = h / 2
            var x = cx % PAPER_STEP
            while (x < w) { drawLine(grid.copy(alpha = grid.alpha * 0.4f), Offset(x, 0f), Offset(x, h), 1f); x += PAPER_STEP }
            var y = cy % PAPER_STEP
            while (y < h) { drawLine(grid.copy(alpha = grid.alpha * 0.4f), Offset(0f, y), Offset(w, y), 1f); y += PAPER_STEP }
            drawLine(grid, Offset(0f, cy), Offset(w, cy), 2.4f)
            drawLine(grid, Offset(cx, 0f), Offset(cx, h), 2.4f)
        }
    }
}

private fun DrawScope.drawInk(tool: WbTool, colorHex: String, render: StrokeRender, style: PageStyle) {
    val color = Color(resolveWbBrushColorArgb(tool, colorHex, style.isLight, style.defaultInkArgb))
    render.paths.forEach { drawPath(it, color) }
}

/** Draws one fixed portrait page straight onto the GPU canvas: paper + cached ink meshes. No bitmaps. */
private fun DrawScope.drawPageContent(
    page: WbPage,
    canvasHeight: Float,
    hidden: Set<String>,
    cache: StrokeRenderCache,
    style: PageStyle,
    remote: List<RemoteStroke>,
    live: WbStroke?,
) {
    val w = PORTRAIT_SHEET_WIDTH
    clipRect(0f, 0f, w, canvasHeight) {
        drawRect(Color(style.bgArgb), size = Size(w, canvasHeight))
        drawPaper(page.background, w, canvasHeight, style)
        for (img in page.images) {
            drawImage(
                image = cache.getImage(img),
                dstOffset = IntOffset(img.x.roundToInt(), img.y.roundToInt()),
                dstSize = IntSize(img.width.roundToInt(), img.height.roundToInt()),
            )
        }
        for (s in page.strokes) if (s.id !in hidden) drawInk(s.tool, s.color, cache.get(s), style)
        for (r in remote) {
            val ws = WbStroke("remote", r.color, r.size, r.tool, r.points)
            drawInk(r.tool, r.color, StrokeRenderCache.build(ws), style)
        }
        if (live != null) drawInk(live.tool, live.color, StrokeRenderCache.build(live), style)
    }
    drawRect(Color(style.borderArgb), size = Size(w, canvasHeight), style = DrawStroke(2f))
}

private fun densify(poly: List<Offset>, step: Float = 8f): List<Offset> {
    val out = ArrayList<Offset>()
    out.add(poly.first())
    for (i in 1 until poly.size) {
        val a = poly[i - 1]
        val b = poly[i]
        val n = max(1, (hypot(b.x - a.x, b.y - a.y) / step).toInt())
        for (k in 1..n) out.add(Offset(a.x + (b.x - a.x) * k / n, a.y + (b.y - a.y) * k / n))
    }
    return out
}

private fun shapeOutline(tool: WbTool, a: Offset, b: Offset): List<Offset> = densify(
    when (tool) {
        WbTool.LINE -> listOf(a, b)
        WbTool.ARROW -> {
            val ang = atan2(b.y - a.y, b.x - a.x)
            val head = 22f
            val h1 = Offset(b.x - head * cos(ang - PI.toFloat() / 6), b.y - head * sin(ang - PI.toFloat() / 6))
            val h2 = Offset(b.x - head * cos(ang + PI.toFloat() / 6), b.y - head * sin(ang + PI.toFloat() / 6))
            listOf(a, b, h1, b, h2)
        }
        WbTool.RECT -> listOf(a, Offset(b.x, a.y), b, Offset(a.x, b.y), a)
        WbTool.CIRCLE -> {
            val cx = (a.x + b.x) / 2
            val cy = (a.y + b.y) / 2
            val rx = kotlin.math.abs(b.x - a.x) / 2
            val ry = kotlin.math.abs(b.y - a.y) / 2
            List(73) { i ->
                val t = 2 * PI.toFloat() * i / 72
                Offset(cx + rx * cos(t), cy + ry * sin(t))
            }
        }
        else -> error("Not a shape tool: $tool")
    },
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PageCanvas(
    page: WbPage,
    canvasHeight: Float,
    scale: Float,
    tool: WbTool,
    colorHex: String,
    size: Float,
    style: PageStyle,
    cache: StrokeRenderCache,
    remote: List<RemoteStroke>,
    readOnly: Boolean,
    onCommit: (WbStroke) -> Unit,
    onErase: (Set<String>) -> Unit,
) {
    val density = LocalDensity.current
    val livePoints = remember { ArrayList<WbPoint>() }
    var liveVersion by remember { mutableIntStateOf(0) }
    var hidden by remember { mutableStateOf<Set<String>>(emptySet()) }

    val pageNow by rememberUpdatedState(page)
    val colorNow by rememberUpdatedState(colorHex)
    val sizeNow by rememberUpdatedState(size)
    val onCommitNow by rememberUpdatedState(onCommit)
    val onEraseNow by rememberUpdatedState(onErase)

    // Strokes committed by the erase gesture are already gone from the page once the VM updates.
    LaunchedEffect(page.strokes) { hidden = emptySet() }

    val baseModifier = Modifier.size(
        with(density) { (PORTRAIT_SHEET_WIDTH * scale).toDp() },
        with(density) { (canvasHeight * scale).toDp() },
    )
    val canvasModifier = if (readOnly) {
        baseModifier
    } else {
        baseModifier.pointerInput(tool, scale) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                down.consume()
                val t0 = down.uptimeMillis
                val start = down.position / scale
                var last = start
                val erased = HashSet<String>()

                fun sample(pos: Offset, uptime: Long, pressure: Float, type: PointerType) {
                    val p = pos / scale
                    when {
                        tool == WbTool.ERASER -> {
                            for (s in pageNow.strokes) {
                                if (s.id in erased) continue
                                val ink = cache.get(s).stroke ?: continue
                                if (strokeIntersectsEraserSegment(ink, last.x, last.y, p.x, p.y, ERASER_RADIUS)) erased.add(s.id)
                            }
                            hidden = erased.toSet()
                        }
                        isFreehandTool(tool) -> {
                            val pr = if (type == PointerType.Mouse || pressure <= 0f) 0.5f else pressure.coerceIn(0f, 1f)
                            livePoints.add(WbPoint(p.x, p.y, pr, uptime - t0))
                            liveVersion++
                        }
                        else -> {
                            livePoints.clear()
                            shapeOutline(tool, start, p).forEach { livePoints.add(WbPoint(it.x, it.y)) }
                            liveVersion++
                        }
                    }
                    last = p
                }

                sample(down.position, down.uptimeMillis, down.pressure, down.type)
                while (true) {
                    val event = awaitPointerEvent()
                    val c = event.changes.first { it.id == down.id }
                    c.historical.forEach { sample(it.position, it.uptimeMillis, c.pressure, c.type) }
                    sample(c.position, c.uptimeMillis, c.pressure, c.type)
                    c.consume()
                    if (!c.pressed) break
                }

                if (tool == WbTool.ERASER) {
                    if (erased.isNotEmpty()) onEraseNow(erased) else hidden = emptySet()
                } else if (livePoints.isNotEmpty()) {
                    val points = livePoints.toList()
                    livePoints.clear()
                    liveVersion++
                    onCommitNow(WbStroke(WorkspaceDb.newId("s"), colorNow, sizeNow, tool, points))
                }
            }
        }
    }

    Canvas(canvasModifier) {
        liveVersion
        val live = if (livePoints.isEmpty()) null else WbStroke("live", colorNow, sizeNow, tool, livePoints.toList())
        scale(scale, Offset.Zero) {
            drawPageContent(page, canvasHeight, hidden, cache, style, remote, live)
        }
    }
}

/** Around the pages, with room for the toolbar. */
private val PagesTop = 96.dp
private val PagesBottom = 48.dp

/** How far to scroll for ink at [y] to be in the middle of a view that is [height] high. 0 when it is well in view. */
internal fun scrollToInk(y: Float, height: Float): Float =
    if (y in 0f..height * 0.85f) 0f else y - height / 2

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
fun DesktopInkCanvas(vm: DesktopWhiteboardViewModel, cache: StrokeRenderCache, zoom: PageZoom, modifier: Modifier = Modifier) {
    val ext = LocalWhiteboardColors.current
    val style = PageStyle(
        ext.whiteboardCanvasBgArgb,
        ext.whiteboardGridArgb,
        ext.borderDivider.toArgb(),
        ext.whiteboardDefaultInkArgb,
        isLight = !vm.isDark,
    )
    val listState = rememberLazyListState()
    var programmaticScroll by remember { mutableStateOf(false) }

    LaunchedEffect(vm.activeDocId, vm.activeSource) {
        programmaticScroll = true
        try {
            listState.scrollToItem(vm.activePageIndex)
        } finally {
            programmaticScroll = false
        }
    }
    LaunchedEffect(vm.activePageIndex) {
        if (listState.firstVisibleItemIndex != vm.activePageIndex) {
            programmaticScroll = true
            try {
                listState.scrollToItem(vm.activePageIndex)
            } finally {
                programmaticScroll = false
            }
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.firstVisibleItemIndex }
            .collect { (scrolling, index) ->
                if (scrolling && !programmaticScroll && index != vm.activePageIndex) {
                    vm.setActivePage(index)
                }
            }
    }

    BoxWithConstraints(
        modifier
            .background(MaterialTheme.colorScheme.background)
            .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                if (!event.keyboardModifiers.isCtrlPressed) return@onPointerEvent
                val change = event.changes.first()
                if (change.scrollDelta.y != 0f) zoom.zoomBy(if (change.scrollDelta.y < 0) PageZoom.STEP else 1 / PageZoom.STEP)
                change.consume()
            },
    ) {
        val scale = with(LocalDensity.current) {
            zoom.scale(
                width = ((constraints.maxWidth - 48.dp.toPx()) / PORTRAIT_SHEET_WIDTH).coerceIn(0.3f, 1.6f),
                height = (constraints.maxHeight - (PagesTop + PagesBottom).toPx()) / vm.document.canvasHeight,
            )
        }
        // The same part of the page stays in view when the size changes.
        var scrolledScale by remember { mutableStateOf(scale) }
        LaunchedEffect(scale, zoom.isWholePage) {
            val ratio = scale / scrolledScale
            scrolledScale = scale
            programmaticScroll = true
            try {
                if (zoom.isWholePage) {
                    listState.scrollToItem(vm.activePageIndex)
                } else if (ratio != 1f) {
                    listState.scrollToItem(listState.firstVisibleItemIndex, (listState.firstVisibleItemScrollOffset * ratio).toInt())
                }
            } finally {
                programmaticScroll = false
            }
        }
        // Ink that the tablet writes outside the visible part comes into view.
        val currentScale by rememberUpdatedState(scale)
        LaunchedEffect(listState) {
            snapshotFlow { vm.remoteStrokes.values.lastOrNull()?.takeIf { it.docId == vm.activeDocId } }
                .filterNotNull()
                .collect { stroke ->
                    val layout = listState.layoutInfo
                    val page = layout.visibleItemsInfo.firstOrNull { it.index == stroke.pageIndex } ?: return@collect
                    val isWhole = page.offset >= layout.viewportStartOffset && page.offset + page.size <= layout.viewportEndOffset
                    if (isWhole) return@collect
                    val distance = scrollToInk(page.offset + stroke.points.last().y * currentScale, layout.viewportEndOffset.toFloat())
                    if (distance == 0f) return@collect
                    programmaticScroll = true
                    // On its own, so that a hand on the wheel stops this scroll and not the next ones.
                    launch { listState.animateScrollBy(distance) }.join()
                    programmaticScroll = false
                }
        }
        LazyColumn(
            state = listState,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
            contentPadding = PaddingValues(top = PagesTop, bottom = PagesBottom),
            modifier = Modifier.matchParentSize(),
        ) {
            itemsIndexed(vm.document.pages, key = { _, p -> p.id }) { index, page ->
                val remote = if (vm.activeSource == NotebookSource.MIRROR) {
                    vm.remoteStrokes.values.filter { it.docId == vm.activeDocId && it.pageIndex == index }
                } else {
                    emptyList()
                }
                PageCanvas(
                    page = page,
                    canvasHeight = vm.document.canvasHeight,
                    scale = scale,
                    tool = vm.tool,
                    colorHex = vm.strokeColorHex,
                    size = vm.strokeSize,
                    style = style,
                    cache = cache,
                    remote = remote,
                    readOnly = vm.isReadOnly,
                    onCommit = { vm.commitStroke(index, it) },
                    onErase = { vm.eraseStrokes(index, it) },
                )
            }
        }
    }
}

/** Renders the active page at 2x through the same draw path as the screen and writes a PNG. */
fun exportActivePagePng(vm: DesktopWhiteboardViewModel, cache: StrokeRenderCache, style: PageStyle, file: File) {
    val factor = 2
    val w = (PORTRAIT_SHEET_WIDTH * factor).toInt()
    val h = (vm.document.canvasHeight * factor).toInt()
    val bitmap = ImageBitmap(w, h)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, androidx.compose.ui.graphics.Canvas(bitmap), Size(w.toFloat(), h.toFloat())) {
        scale(factor.toFloat(), Offset.Zero) {
            drawPageContent(vm.activePage, vm.document.canvasHeight, emptySet(), cache, style, emptyList(), null)
        }
    }
    ImageIO.write(bitmap.toAwtImage(), "png", file)
}
