package com.whiteboard2.app.ui.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.ColorMatrix as AndroidColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint as AndroidPaint
import android.graphics.Rect as AndroidRect
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.whiteboard2.app.ink.DEFAULT_PORTRAIT_SHEET_HEIGHT
import com.whiteboard2.app.ink.PORTRAIT_SHEET_WIDTH
import com.whiteboard2.model.NotebookMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

private const val PDF_PREFS_NAME = "whiteboard2_pdf_reader_prefs"
private const val KEY_COLOR_MODE = "pdf_color_mode"
private const val MAX_CROP_BITMAP_WIDTH = 1000

private const val SWIPE_AXIS_BIAS = 1.4f
private const val SWIPE_SLOP_DP = 16f
private const val HORIZONTAL_SWIPE_COMMIT_DP = 56f
private const val VERTICAL_SWIPE_COMMIT_DP = 72f
private const val MAX_PULL_VISUAL_DP = 72f
private const val TOC_OVERSCROLL_CLOSE_DP = 90f
private const val TOC_OVERSCROLL_MAX_VISUAL_DP = 110f

private val CHROME_BAR_BG = Color(0xEB181A1F)
private val CHROME_FG = Color(0xFFEAECEF)
private val CHROME_MUTED = Color(0xFF9AA0A6)
private val TOC_BG = Color(0xFF121316)
private val TOC_ROW_BG = Color(0xFF1C1E24)
private val TOC_DIVIDER = Color(0xFF2B2E36)

enum class PdfColorMode(
    val label: String,
    val bgColor: Color,
    val matrix: FloatArray,
) {
    DAY(
        label = "Day",
        bgColor = Color(0xFFF5F5F5),
        matrix = floatArrayOf(
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
    NIGHT(
        label = "Night",
        bgColor = Color(0xFF121212),
        matrix = floatArrayOf(
            -0.776f, 0f, 0f, 0f, 216f,
            0f, -0.776f, 0f, 0f, 216f,
            0f, 0f, -0.776f, 0f, 216f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
    NIGHT_CONTRAST(
        label = "Night Contrast",
        bgColor = Color(0xFF000000),
        matrix = floatArrayOf(
            -1.15f, 0f, 0f, 0f, 275f,
            0f, -1.15f, 0f, 0f, 275f,
            0f, 0f, -1.15f, 0f, 275f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
    SEPIA(
        label = "Sepia",
        bgColor = Color(0xFFF4ECD8),
        matrix = floatArrayOf(
            0.88f, 0f, 0f, 0f, 20f,
            0f, 0.86f, 0f, 0f, 16f,
            0f, 0f, 0.81f, 0f, 10f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
    TWILIGHT(
        label = "Twilight",
        bgColor = Color(0xFF1E1B24),
        matrix = floatArrayOf(
            -0.78f, 0f, 0f, 0f, 228f,
            0f, -0.75f, 0f, 0f, 218f,
            0f, 0f, -0.68f, 0f, 210f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
    CONSOLE(
        label = "Console",
        bgColor = Color(0xFF0D1117),
        matrix = floatArrayOf(
            -0.35f, 0f, 0f, 0f, 102f,
            0f, -0.84f, 0f, 0f, 231f,
            0f, 0f, -0.50f, 0f, 150f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
}

private enum class PdfGestureAxis {
    UNDECIDED,
    VERTICAL_LOCKED,
    HORIZONTAL_LOCKED,
}

private enum class CropDragHandle {
    NONE,
    MOVE,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
}

private class PdfRenderSession(
    val pfd: ParcelFileDescriptor,
    val renderer: PdfRenderer,
) {
    val mutex = Mutex()
    val pageCount: Int = renderer.pageCount

    fun close() {
        renderer.close()
        pfd.close()
    }
}

private fun computeRubberBand(rawDeltaPx: Float, maxVisualPx: Float): Float {
    if (maxVisualPx <= 0f || rawDeltaPx == 0f) return 0f
    val absDelta = abs(rawDeltaPx)
    val magnitude = maxVisualPx * (absDelta / (absDelta + maxVisualPx))
    return if (rawDeltaPx > 0f) magnitude else -magnitude
}

private fun resolveNotebookPdfFile(
    pdfsDir: File,
    notebookId: String,
    pdfSha256: String,
): File {
    if (pdfSha256.isNotBlank()) {
        val bySha = File(pdfsDir, "$pdfSha256.pdf")
        if (bySha.exists() && bySha.length() > 0L) return bySha
    }
    return File(pdfsDir, "$notebookId.pdf")
}

@Composable
fun PdfReaderOverlay(
    notebook: NotebookMeta,
    onAttachPdf: (notebookId: String, pdfName: String, pdfSha256: String, pageCount: Int) -> Unit,
    onPageOpened: (pageIndex: Int) -> Unit,
    onPasteImage: (pngBytes: ByteArray, x: Float, y: Float, w: Float, h: Float) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences(PDF_PREFS_NAME, Context.MODE_PRIVATE) }
    val pdfsDir = remember(context) { File(context.filesDir, "pdfs") }

    var colorMode by remember {
        val saved = prefs.getString(KEY_COLOR_MODE, PdfColorMode.NIGHT.name)!!
        mutableStateOf(PdfColorMode.valueOf(saved))
    }

    var fileReloadNonce by remember(notebook.id) { mutableIntStateOf(0) }
    var localImportedSha by remember(notebook.id) { mutableStateOf<String?>(null) }
    var isImporting by remember { mutableStateOf(false) }

    val effectiveSha = localImportedSha ?: notebook.pdfSha256
    val pdfFile = remember(notebook.id, effectiveSha, fileReloadNonce) {
        resolveNotebookPdfFile(pdfsDir, notebook.id, effectiveSha)
    }
    val hasLocalPdf = remember(pdfFile.absolutePath, fileReloadNonce) {
        pdfFile.exists() && pdfFile.length() > 0L
    }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isImporting = true
        scope.launch {
            val imported = withContext(Dispatchers.IO) {
                importPdfFromUri(context, uri, pdfsDir)
            }
            isImporting = false
            localImportedSha = imported.sha256
            onAttachPdf(notebook.id, imported.displayName, imported.sha256, imported.pageCount)
            fileReloadNonce += 1
        }
    }

    if (!hasLocalPdf) {
        EmptyPdfOverlay(
            notebookName = notebook.name,
            isImporting = isImporting,
            onPickPdf = { openDocLauncher.launch(arrayOf("application/pdf")) },
            onClose = onClose,
        )
        return
    }

    var session by remember(pdfFile.absolutePath, fileReloadNonce) { mutableStateOf<PdfRenderSession?>(null) }

    DisposableEffect(pdfFile.absolutePath, fileReloadNonce) {
        val pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val created = PdfRenderSession(pfd, PdfRenderer(pfd))
        session = created
        onDispose {
            session = null
            created.close()
        }
    }

    val activeSession = session
    if (activeSession == null || activeSession.pageCount <= 0) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colorMode.bgColor),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator()
        }
        return
    }

    val initialPage = notebook.pdfLastPage.coerceIn(0, activeSession.pageCount - 1)
    val pagerState = rememberPagerState(
        initialPage = initialPage,
        pageCount = { activeSession.pageCount },
    )

    var showChrome by remember { mutableStateOf(true) }
    var cropMode by remember { mutableStateOf(false) }
    var showToc by remember { mutableStateOf(false) }
    var colorMenuExpanded by remember { mutableStateOf(false) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var verticalPullOffset by remember { mutableFloatStateOf(0f) }
    var horizontalPullOffset by remember { mutableFloatStateOf(0f) }
    var isPasting by remember { mutableStateOf(false) }

    val pageBitmaps = remember(activeSession) { mutableStateMapOf<Int, Bitmap>() }
    val density = LocalDensity.current
    val pdfTitle = notebook.pdfName.ifBlank { "${notebook.name}.pdf" }

    DisposableEffect(activeSession) {
        onDispose {
            for (bmp in pageBitmaps.values) {
                if (!bmp.isRecycled) bmp.recycle()
            }
            pageBitmaps.clear()
        }
    }

    LaunchedEffect(pagerState.settledPage) {
        zoomScale = 1f
        panOffset = Offset.Zero
        onPageOpened(pagerState.settledPage)
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(colorMode.bgColor),
    ) {
        val containerWidthPx = with(density) { maxWidth.toPx() }.roundToInt().coerceAtLeast(1)
        val containerHeightPx = with(density) { maxHeight.toPx() }.roundToInt().coerceAtLeast(1)
        val renderTargetWidth = min(containerWidthPx, 1600)

        // Render current page + neighbors (3-page sliding window) on Dispatchers.IO
        LaunchedEffect(activeSession, pagerState.currentPage, renderTargetWidth) {
            val current = pagerState.currentPage
            val keep = ((current - 1).coerceAtLeast(0)..(current + 1).coerceAtMost(activeSession.pageCount - 1)).toSet()
            val toEvict = pageBitmaps.keys.filter { it !in keep }
            for (idx in toEvict) {
                pageBitmaps.remove(idx)?.recycle()
            }
            val renderOrder = listOf(current, current + 1, current - 1).filter { it in keep && it !in pageBitmaps }
            for (idx in renderOrder) {
                val bmp = withContext(Dispatchers.IO) {
                    activeSession.mutex.withLock {
                        renderPdfPageBitmap(activeSession.renderer, idx, renderTargetWidth)
                    }
                }
                pageBitmaps[idx] = bmp
            }
        }

        val colorFilter = remember(colorMode) {
            ColorFilter.colorMatrix(ColorMatrix(colorMode.matrix))
        }

        val transformState = rememberTransformableState { zoomChange, panChange, _ ->
            if (cropMode || showToc) return@rememberTransformableState
            val nextZoom = (zoomScale * zoomChange).coerceIn(1f, 4f)
            zoomScale = nextZoom
            if (nextZoom <= 1.01f) {
                zoomScale = 1f
                panOffset = Offset.Zero
            } else {
                val maxPanX = (containerWidthPx * (nextZoom - 1f)) / 2f
                val maxPanY = (containerHeightPx * (nextZoom - 1f)) / 2f
                panOffset = Offset(
                    x = (panOffset.x + panChange.x).coerceIn(-maxPanX, maxPanX),
                    y = (panOffset.y + panChange.y).coerceIn(-maxPanY, maxPanY),
                )
            }
        }

        val slopPx = with(density) { SWIPE_SLOP_DP.dp.toPx() }
        val horizontalCommitPx = with(density) { HORIZONTAL_SWIPE_COMMIT_DP.dp.toPx() }
        val verticalCommitPx = with(density) { VERTICAL_SWIPE_COMMIT_DP.dp.toPx() }
        val maxPullVisualPx = with(density) { MAX_PULL_VISUAL_DP.dp.toPx() }

        HorizontalPager(
            state = pagerState,
            userScrollEnabled = false,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(cropMode, showToc) {
                    if (!cropMode && !showToc) {
                        detectTapGestures(
                            onTap = { showChrome = !showChrome },
                            onDoubleTap = {
                                if (zoomScale > 1.01f) {
                                    zoomScale = 1f
                                    panOffset = Offset.Zero
                                } else {
                                    zoomScale = 2f
                                }
                            },
                        )
                    }
                }
                .pointerInput(cropMode, showToc, activeSession) {
                    if (cropMode || showToc) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downPos = down.position
                        var axis = PdfGestureAxis.UNDECIDED
                        var totalDx = 0f
                        var totalDy = 0f
                        var isMultiTouch = false
                        val effectiveSlop = maxOf(viewConfiguration.touchSlop, slopPx)

                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.size > 1) {
                                isMultiTouch = true
                                verticalPullOffset = 0f
                                horizontalPullOffset = 0f
                                continue
                            }
                            if (pressed.isEmpty()) break
                            if (isMultiTouch || zoomScale > 1.01f) continue

                            val change = pressed.first()
                            val dx = change.position.x - downPos.x
                            val dy = change.position.y - downPos.y
                            val absDx = abs(dx)
                            val absDy = abs(dy)

                            if (axis == PdfGestureAxis.UNDECIDED) {
                                if (absDy > effectiveSlop && absDy > absDx * SWIPE_AXIS_BIAS) {
                                    axis = PdfGestureAxis.VERTICAL_LOCKED
                                } else if (absDx > effectiveSlop && absDx > absDy * SWIPE_AXIS_BIAS) {
                                    axis = PdfGestureAxis.HORIZONTAL_LOCKED
                                }
                            }

                            when (axis) {
                                PdfGestureAxis.VERTICAL_LOCKED -> {
                                    change.consume()
                                    totalDx = dx
                                    totalDy = dy
                                    verticalPullOffset = computeRubberBand(dy, maxPullVisualPx)
                                }
                                PdfGestureAxis.HORIZONTAL_LOCKED -> {
                                    change.consume()
                                    totalDx = dx
                                    totalDy = dy
                                    horizontalPullOffset = computeRubberBand(dx, maxPullVisualPx)
                                }
                                PdfGestureAxis.UNDECIDED -> Unit
                            }
                        }

                        verticalPullOffset = 0f
                        horizontalPullOffset = 0f

                        if (!isMultiTouch && zoomScale <= 1.01f) {
                            val absDx = abs(totalDx)
                            val absDy = abs(totalDy)
                            when (axis) {
                                PdfGestureAxis.VERTICAL_LOCKED -> {
                                    if (absDy >= verticalCommitPx && absDy > absDx * SWIPE_AXIS_BIAS) {
                                        if (totalDy > 0f) {
                                            onClose()
                                        } else {
                                            showToc = true
                                        }
                                    }
                                }
                                PdfGestureAxis.HORIZONTAL_LOCKED -> {
                                    if (absDx >= horizontalCommitPx && absDx > absDy * SWIPE_AXIS_BIAS) {
                                        val current = pagerState.currentPage
                                        if (totalDx < 0f && current < activeSession.pageCount - 1) {
                                            scope.launch { pagerState.animateScrollToPage(current + 1) }
                                        } else if (totalDx > 0f && current > 0) {
                                            scope.launch { pagerState.animateScrollToPage(current - 1) }
                                        }
                                    }
                                }
                                PdfGestureAxis.UNDECIDED -> Unit
                            }
                        }
                    }
                }
                .then(
                    if (!cropMode && !showToc) {
                        Modifier.transformable(
                            state = transformState,
                            canPan = { zoomScale > 1.01f },
                        )
                    } else {
                        Modifier
                    },
                ),
        ) { pageIdx ->
            val bmp = pageBitmaps[pageIdx]
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                if (bmp != null && !bmp.isRecycled) {
                    val isCurrent = pageIdx == pagerState.currentPage
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "PDF page ${pageIdx + 1}",
                        contentScale = ContentScale.Fit,
                        colorFilter = colorFilter,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                if (isCurrent) {
                                    scaleX = zoomScale
                                    scaleY = zoomScale
                                    translationX = panOffset.x + horizontalPullOffset
                                    translationY = panOffset.y + verticalPullOffset
                                }
                            },
                    )
                } else {
                    CircularProgressIndicator()
                }
            }
        }

        // Interactive Crop / Screenshot Overlay
        if (cropMode) {
            val currentBmp = pageBitmaps[pagerState.currentPage]
            CropSelectionOverlay(
                containerWidthPx = containerWidthPx.toFloat(),
                containerHeightPx = containerHeightPx.toFloat(),
                isPasting = isPasting,
                onCancel = { cropMode = false },
                onConfirmCrop = { cropRect ->
                    if (currentBmp == null || currentBmp.isRecycled || isPasting) return@CropSelectionOverlay
                    isPasting = true
                    scope.launch {
                        val result = withContext(Dispatchers.Default) {
                            cropAndEncodeForCanvas(
                                source = currentBmp,
                                containerW = containerWidthPx.toFloat(),
                                containerH = containerHeightPx.toFloat(),
                                cropRect = cropRect,
                                colorMode = colorMode,
                            )
                        }
                        isPasting = false
                        cropMode = false
                        if (result != null) {
                            onPasteImage(result.pngBytes, result.x, result.y, result.w, result.h)
                        }
                    }
                },
            )
        }

        // Slim ReadEra Top Bar
        AnimatedVisibility(
            visible = showChrome && !cropMode && !showToc,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth(),
        ) {
            Surface(
                color = CHROME_BAR_BG,
                tonalElevation = 2.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to canvas",
                            tint = CHROME_FG,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        text = pdfTitle,
                        style = MaterialTheme.typography.titleSmall,
                        color = CHROME_FG,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 6.dp),
                    )
                    IconButton(
                        onClick = {
                            zoomScale = 1f
                            panOffset = Offset.Zero
                            cropMode = true
                        },
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Crop,
                            contentDescription = "Crop screenshot to canvas",
                            tint = CHROME_FG,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = { openDocLauncher.launch(arrayOf("application/pdf")) },
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.UploadFile,
                            contentDescription = "Change PDF",
                            tint = CHROME_FG,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Box {
                        IconButton(
                            onClick = { colorMenuExpanded = true },
                            modifier = Modifier.size(38.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Brightness6,
                                contentDescription = "Color mode",
                                tint = CHROME_FG,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = colorMenuExpanded,
                            onDismissRequest = { colorMenuExpanded = false },
                        ) {
                            for (mode in PdfColorMode.entries) {
                                DropdownMenuItem(
                                    text = { Text(mode.label) },
                                    leadingIcon = {
                                        Box(
                                            modifier = Modifier
                                                .size(14.dp)
                                                .clip(CircleShape)
                                                .background(mode.bgColor)
                                                .border(1.dp, CHROME_MUTED, CircleShape),
                                        )
                                    },
                                    trailingIcon = if (colorMode == mode) {
                                        {
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        colorMode = mode
                                        prefs.edit { putString(KEY_COLOR_MODE, mode.name) }
                                        colorMenuExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // Slim ReadEra Bottom Bar (Compact Page Counter + Slider)
        AnimatedVisibility(
            visible = showChrome && !cropMode && !showToc,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
        ) {
            Surface(
                color = CHROME_BAR_BG,
                tonalElevation = 2.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .heightIn(min = 44.dp)
                        .padding(horizontal = 14.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "p ${pagerState.currentPage + 1} / ${activeSession.pageCount}",
                        style = MaterialTheme.typography.labelMedium,
                        color = CHROME_FG,
                    )
                    if (activeSession.pageCount > 1) {
                        Slider(
                            value = pagerState.currentPage.toFloat(),
                            onValueChange = { target ->
                                val targetIdx = target.roundToInt().coerceIn(0, activeSession.pageCount - 1)
                                if (targetIdx != pagerState.currentPage) {
                                    scope.launch { pagerState.scrollToPage(targetIdx) }
                                }
                            },
                            valueRange = 0f..(activeSession.pageCount - 1).toFloat(),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // Full-Screen ReadEra-Style Table of Contents Overlay
        AnimatedVisibility(
            visible = showToc,
            enter = slideInVertically(initialOffsetY = { it / 3 }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it / 3 }) + fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            PdfTocOverlay(
                pdfTitle = pdfTitle,
                pdfFile = pdfFile,
                cacheKey = effectiveSha.ifBlank { pdfFile.absolutePath },
                onSelectPage = { pageIdx ->
                    showToc = false
                    val target = pageIdx.coerceIn(0, activeSession.pageCount - 1)
                    scope.launch { pagerState.scrollToPage(target) }
                },
                onClose = { showToc = false },
            )
        }
    }
}

private fun flattenVisibleToc(
    nodes: List<TocNode>,
    expandedIds: Map<String, Boolean>,
): List<TocNode> {
    val result = ArrayList<TocNode>()
    fun visit(list: List<TocNode>) {
        for (node in list) {
            result.add(node)
            if (node.children.isNotEmpty() && expandedIds[node.id] == true) {
                visit(node.children)
            }
        }
    }
    visit(nodes)
    return result
}

@Composable
private fun PdfTocOverlay(
    pdfTitle: String,
    pdfFile: File,
    cacheKey: String,
    onSelectPage: (Int) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current

    var tocNodes by remember(cacheKey) { mutableStateOf<List<TocNode>?>(null) }
    val expandedIds = remember(cacheKey) { mutableStateMapOf<String, Boolean>() }

    LaunchedEffect(pdfFile.absolutePath, cacheKey) {
        tocNodes = PdfOutlineExtractor.extract(context, pdfFile, cacheKey)
    }

    val listState = rememberLazyListState()
    var overscrollUpPx by remember { mutableFloatStateOf(0f) }
    val closeThresholdPx = with(density) { TOC_OVERSCROLL_CLOSE_DP.dp.toPx() }
    val maxOverscrollVisualPx = with(density) { TOC_OVERSCROLL_MAX_VISUAL_DP.dp.toPx() }

    val bottomOverscrollConnection = remember(listState, closeThresholdPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f && overscrollUpPx > 0f) {
                    val consumedY = min(available.y, overscrollUpPx)
                    overscrollUpPx -= consumedY
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (source == NestedScrollSource.UserInput && available.y < 0f && !listState.canScrollForward) {
                    overscrollUpPx += -available.y
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val shouldClose = overscrollUpPx >= closeThresholdPx
                overscrollUpPx = 0f
                if (shouldClose) {
                    onClose()
                }
                return Velocity.Zero
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = TOC_BG,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // TOC Top Bar
            Surface(color = CHROME_BAR_BG, tonalElevation = 2.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Close table of contents",
                            tint = CHROME_FG,
                        )
                    }
                    Text(
                        text = pdfTitle,
                        style = MaterialTheme.typography.titleSmall,
                        color = CHROME_FG,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp),
                    )
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = TOC_DIVIDER)

            val loadedNodes = tocNodes
            if (loadedNodes == null) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = CHROME_FG)
                }
            } else {
                val visibleNodes = flattenVisibleToc(loadedNodes, expandedIds)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .nestedScroll(bottomOverscrollConnection),
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .navigationBarsPadding()
                            .graphicsLayer {
                                translationY = -computeRubberBand(overscrollUpPx, maxOverscrollVisualPx)
                            },
                    ) {
                        if (visibleNodes.isEmpty()) {
                            item(key = "empty_toc") {
                                Box(
                                    modifier = Modifier
                                        .fillParentMaxSize()
                                        .padding(32.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "No table of contents in this PDF",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = CHROME_MUTED,
                                    )
                                }
                            }
                        } else {
                            items(
                                items = visibleNodes,
                                key = { it.id },
                            ) { node ->
                                val hasChildren = node.children.isNotEmpty()
                                val isExpanded = expandedIds[node.id] == true
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = (node.depth * 16).dp)
                                        .background(TOC_ROW_BG),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                if (hasChildren) {
                                                    expandedIds[node.id] = !isExpanded
                                                } else if (node.pageIndex >= 0) {
                                                    onSelectPage(node.pageIndex)
                                                }
                                            }
                                            .padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = node.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = CHROME_FG,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (hasChildren) {
                                            Icon(
                                                imageVector = if (isExpanded) {
                                                    Icons.Rounded.KeyboardArrowUp
                                                } else {
                                                    Icons.Rounded.KeyboardArrowDown
                                                },
                                                contentDescription = if (isExpanded) "Collapse" else "Expand",
                                                tint = CHROME_MUTED,
                                                modifier = Modifier
                                                    .padding(horizontal = 4.dp)
                                                    .size(20.dp),
                                            )
                                        }
                                        if (node.pageIndex >= 0) {
                                            Text(
                                                text = "${node.pageIndex + 1}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = CHROME_MUTED,
                                                modifier = Modifier
                                                    .clickable { onSelectPage(node.pageIndex) }
                                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                            )
                                        }
                                    }
                                    HorizontalDivider(thickness = 0.5.dp, color = TOC_DIVIDER)
                                }
                            }
                        }
                    }

                    if (overscrollUpPx > 12f) {
                        val ready = overscrollUpPx >= closeThresholdPx
                        Surface(
                            color = CHROME_BAR_BG,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                                .padding(bottom = 16.dp),
                        ) {
                            Text(
                                text = if (ready) "Release to return to PDF" else "Pull up to return to PDF",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (ready) CHROME_FG else CHROME_MUTED,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyPdfOverlay(
    notebookName: String,
    isImporting: Boolean,
    onPickPdf: () -> Unit,
    onClose: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            IconButton(
                onClick = onClose,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp),
            ) {
                Icon(Icons.Rounded.Close, contentDescription = "Close")
            }

            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.PictureAsPdf,
                    contentDescription = null,
                    modifier = Modifier.size(56.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "No PDF attached to $notebookName",
                    style = MaterialTheme.typography.titleMedium,
                )
                if (isImporting) {
                    CircularProgressIndicator()
                } else {
                    Button(onClick = onPickPdf) {
                        Icon(Icons.Rounded.UploadFile, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Attach PDF")
                    }
                }
            }
        }
    }
}

@Composable
private fun CropSelectionOverlay(
    containerWidthPx: Float,
    containerHeightPx: Float,
    isPasting: Boolean,
    onCancel: () -> Unit,
    onConfirmCrop: (Rect) -> Unit,
) {
    val minSizePx = 80f
    var left by remember(containerWidthPx) { mutableFloatStateOf(containerWidthPx * 0.15f) }
    var top by remember(containerHeightPx) { mutableFloatStateOf(containerHeightPx * 0.2f) }
    var right by remember(containerWidthPx) { mutableFloatStateOf(containerWidthPx * 0.85f) }
    var bottom by remember(containerHeightPx) { mutableFloatStateOf(containerHeightPx * 0.65f) }
    var activeHandle by remember { mutableStateOf(CropDragHandle.NONE) }

    Box(modifier = Modifier.fillMaxSize()) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(containerWidthPx, containerHeightPx) {
                    detectDragGestures(
                        onDragStart = { pos ->
                            val cornerRadius = 56f
                            activeHandle = when {
                                hypot((pos.x - left).toDouble(), (pos.y - top).toDouble()) <= cornerRadius ->
                                    CropDragHandle.TOP_LEFT
                                hypot((pos.x - right).toDouble(), (pos.y - top).toDouble()) <= cornerRadius ->
                                    CropDragHandle.TOP_RIGHT
                                hypot((pos.x - left).toDouble(), (pos.y - bottom).toDouble()) <= cornerRadius ->
                                    CropDragHandle.BOTTOM_LEFT
                                hypot((pos.x - right).toDouble(), (pos.y - bottom).toDouble()) <= cornerRadius ->
                                    CropDragHandle.BOTTOM_RIGHT
                                pos.x in left..right && pos.y in top..bottom ->
                                    CropDragHandle.MOVE
                                else -> CropDragHandle.NONE
                            }
                        },
                        onDragEnd = { activeHandle = CropDragHandle.NONE },
                        onDragCancel = { activeHandle = CropDragHandle.NONE },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            val dx = dragAmount.x
                            val dy = dragAmount.y
                            when (activeHandle) {
                                CropDragHandle.MOVE -> {
                                    val w = right - left
                                    val h = bottom - top
                                    val newLeft = (left + dx).coerceIn(0f, containerWidthPx - w)
                                    val newTop = (top + dy).coerceIn(0f, containerHeightPx - h)
                                    left = newLeft
                                    top = newTop
                                    right = newLeft + w
                                    bottom = newTop + h
                                }
                                CropDragHandle.TOP_LEFT -> {
                                    left = (left + dx).coerceIn(0f, right - minSizePx)
                                    top = (top + dy).coerceIn(0f, bottom - minSizePx)
                                }
                                CropDragHandle.TOP_RIGHT -> {
                                    right = (right + dx).coerceIn(left + minSizePx, containerWidthPx)
                                    top = (top + dy).coerceIn(0f, bottom - minSizePx)
                                }
                                CropDragHandle.BOTTOM_LEFT -> {
                                    left = (left + dx).coerceIn(0f, right - minSizePx)
                                    bottom = (bottom + dy).coerceIn(top + minSizePx, containerHeightPx)
                                }
                                CropDragHandle.BOTTOM_RIGHT -> {
                                    right = (right + dx).coerceIn(left + minSizePx, containerWidthPx)
                                    bottom = (bottom + dy).coerceIn(top + minSizePx, containerHeightPx)
                                }
                                CropDragHandle.NONE -> Unit
                            }
                        },
                    )
                },
        ) {
            val scrim = Color(0x99000000)
            drawRect(scrim, topLeft = Offset.Zero, size = Size(size.width, top))
            drawRect(scrim, topLeft = Offset(0f, bottom), size = Size(size.width, size.height - bottom))
            drawRect(scrim, topLeft = Offset(0f, top), size = Size(left, bottom - top))
            drawRect(scrim, topLeft = Offset(right, top), size = Size(size.width - right, bottom - top))

            drawRect(
                color = Color.White,
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
                style = Stroke(width = 3f),
            )

            val handleRadius = 14f
            for (pt in listOf(
                Offset(left, top),
                Offset(right, top),
                Offset(left, bottom),
                Offset(right, bottom),
            )) {
                drawCircle(color = Color.White, radius = handleRadius, center = pt)
                drawCircle(color = Color(0xFF3B82F6), radius = handleRadius - 3f, center = pt)
            }
        }

        // Floating Paste / Cancel Controls
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 6.dp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(onClick = onCancel, enabled = !isPasting) {
                    Icon(Icons.Rounded.Close, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Cancel")
                }
                Button(
                    onClick = { onConfirmCrop(Rect(left, top, right, bottom)) },
                    enabled = !isPasting,
                ) {
                    if (isPasting) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.Check, contentDescription = null)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text("Paste to Canvas")
                }
            }
        }
    }
}

private data class ImportedPdfInfo(
    val displayName: String,
    val sha256: String,
    val pageCount: Int,
)

private fun importPdfFromUri(context: Context, uri: Uri, pdfsDir: File): ImportedPdfInfo {
    pdfsDir.mkdirs()
    val tmpFile = File(pdfsDir, "import_${System.nanoTime()}.tmp")
    val digest = MessageDigest.getInstance("SHA-256")
    context.contentResolver.openInputStream(uri)!!.use { input ->
        FileOutputStream(tmpFile).use { output ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
                output.write(buf, 0, read)
            }
            output.flush()
        }
    }

    val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
    val destFile = File(pdfsDir, "$sha256.pdf")
    if (destFile.exists() && destFile.length() > 0L) {
        tmpFile.delete()
    } else {
        tmpFile.renameTo(destFile)
    }

    val pageCount = ParcelFileDescriptor.open(destFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
        PdfRenderer(pfd).use { it.pageCount }
    }
    val displayName = resolveDocumentDisplayName(context, uri)
    return ImportedPdfInfo(displayName, sha256, pageCount)
}

private fun resolveDocumentDisplayName(context: Context, uri: Uri): String {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst() && !c.isNull(0)) {
            val name = c.getString(0)
            if (name.isNotBlank()) return name
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "document.pdf" } ?: "document.pdf"
}

private fun renderPdfPageBitmap(renderer: PdfRenderer, pageIndex: Int, targetWidthPx: Int): Bitmap {
    renderer.openPage(pageIndex).use { page ->
        val scale = targetWidthPx.toFloat() / page.width.toFloat().coerceAtLeast(1f)
        val width = targetWidthPx.coerceAtLeast(1)
        val height = (page.height * scale).roundToInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(AndroidColor.WHITE)
        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bmp
    }
}

private data class CroppedCanvasImage(
    val pngBytes: ByteArray,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
)

private fun cropAndEncodeForCanvas(
    source: Bitmap,
    containerW: Float,
    containerH: Float,
    cropRect: Rect,
    colorMode: PdfColorMode,
): CroppedCanvasImage? {
    val bmpW = source.width.toFloat()
    val bmpH = source.height.toFloat()
    val fitScale = min(containerW / bmpW, containerH / bmpH)
    val fittedW = bmpW * fitScale
    val fittedH = bmpH * fitScale
    val offsetX = (containerW - fittedW) / 2f
    val offsetY = (containerH - fittedH) / 2f

    val srcLeft = ((cropRect.left - offsetX) / fitScale).roundToInt().coerceIn(0, source.width - 1)
    val srcTop = ((cropRect.top - offsetY) / fitScale).roundToInt().coerceIn(0, source.height - 1)
    val srcRight = ((cropRect.right - offsetX) / fitScale).roundToInt().coerceIn(srcLeft + 1, source.width)
    val srcBottom = ((cropRect.bottom - offsetY) / fitScale).roundToInt().coerceIn(srcTop + 1, source.height)
    val cropW = srcRight - srcLeft
    val cropH = srcBottom - srcTop
    if (cropW <= 2 || cropH <= 2) return null

    val outScale = if (cropW > MAX_CROP_BITMAP_WIDTH) MAX_CROP_BITMAP_WIDTH.toFloat() / cropW else 1f
    val outW = (cropW * outScale).roundToInt().coerceAtLeast(1)
    val outH = (cropH * outScale).roundToInt().coerceAtLeast(1)

    val filtered = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(filtered)
    val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG or AndroidPaint.FILTER_BITMAP_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(AndroidColorMatrix(colorMode.matrix))
    }
    canvas.drawBitmap(
        source,
        AndroidRect(srcLeft, srcTop, srcRight, srcBottom),
        AndroidRect(0, 0, outW, outH),
        paint,
    )

    val pngBytes = ByteArrayOutputStream().use { out ->
        filtered.compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }
    filtered.recycle()

    val cropWidthFraction = cropW.toFloat() / source.width.toFloat()
    var logicalW = (cropWidthFraction * PORTRAIT_SHEET_WIDTH).coerceIn(60f, PORTRAIT_SHEET_WIDTH)
    var logicalH = logicalW * (outH.toFloat() / outW.toFloat())
    if (logicalH > DEFAULT_PORTRAIT_SHEET_HEIGHT) {
        val ratio = DEFAULT_PORTRAIT_SHEET_HEIGHT / logicalH
        logicalW *= ratio
        logicalH = DEFAULT_PORTRAIT_SHEET_HEIGHT
    }
    val x = (PORTRAIT_SHEET_WIDTH - logicalW) / 2f
    val y = 120f.coerceAtMost((DEFAULT_PORTRAIT_SHEET_HEIGHT - logicalH).coerceAtLeast(0f))
    return CroppedCanvasImage(pngBytes, x, y, logicalW, logicalH)
}
