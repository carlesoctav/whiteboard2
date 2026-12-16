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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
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
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

private const val PDF_PREFS_NAME = "whiteboard2_pdf_reader_prefs"
private const val KEY_COLOR_MODE = "pdf_color_mode"
private const val MAX_CROP_BITMAP_WIDTH = 1000
private const val DEFAULT_PASTE_WIDTH = 520f
private const val MAX_PASTE_HEIGHT = 960f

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

    var colorMode by remember {
        val saved = prefs.getString(KEY_COLOR_MODE, PdfColorMode.NIGHT.name)!!
        mutableStateOf(PdfColorMode.valueOf(saved))
    }

    var fileReloadNonce by remember(notebook.id) { mutableIntStateOf(0) }
    var isImporting by remember { mutableStateOf(false) }

    val pdfFile = remember(notebook.id) {
        File(File(context.filesDir, "pdfs"), "${notebook.id}.pdf")
    }
    val hasLocalPdf = remember(notebook.id, notebook.pdfSha256, fileReloadNonce) {
        pdfFile.exists() && pdfFile.length() > 0L
    }

    val openDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isImporting = true
        scope.launch {
            val imported = withContext(Dispatchers.IO) {
                importPdfFromUri(context, uri, pdfFile)
            }
            isImporting = false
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

    var session by remember(notebook.id, fileReloadNonce) { mutableStateOf<PdfRenderSession?>(null) }

    DisposableEffect(notebook.id, fileReloadNonce) {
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
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var isPasting by remember { mutableStateOf(false) }

    val pageBitmaps = remember(activeSession) { mutableStateMapOf<Int, Bitmap>() }
    val density = LocalDensity.current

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
            if (cropMode) return@rememberTransformableState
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

        HorizontalPager(
            state = pagerState,
            userScrollEnabled = !cropMode && zoomScale <= 1.01f,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(cropMode) {
                    if (!cropMode) {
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
                .then(
                    if (!cropMode) {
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
                                    translationX = panOffset.x
                                    translationY = panOffset.y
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

        // Top ReadEra Toolbar
        AnimatedVisibility(
            visible = showChrome && !cropMode,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth(),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
                tonalElevation = 4.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close PDF reader",
                        )
                    }
                    Text(
                        text = notebook.pdfName.ifBlank { "${notebook.name}.pdf" },
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp),
                    )
                    IconButton(
                        onClick = {
                            zoomScale = 1f
                            panOffset = Offset.Zero
                            cropMode = true
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Crop,
                            contentDescription = "Crop screenshot to canvas",
                        )
                    }
                    IconButton(
                        onClick = { openDocLauncher.launch(arrayOf("application/pdf")) },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.UploadFile,
                            contentDescription = "Replace PDF",
                        )
                    }
                }
            }
        }

        // Bottom ReadEra Toolbar (Page Scrubber + 6 Color Mode Chips)
        AnimatedVisibility(
            visible = showChrome && !cropMode,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
                tonalElevation = 4.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "Page ${pagerState.currentPage + 1} / ${activeSession.pageCount}",
                            style = MaterialTheme.typography.labelLarge,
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

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (mode in PdfColorMode.entries) {
                            FilterChip(
                                selected = colorMode == mode,
                                onClick = {
                                    colorMode = mode
                                    prefs.edit { putString(KEY_COLOR_MODE, mode.name) }
                                },
                                label = { Text(mode.label) },
                                colors = FilterChipDefaults.filterChipColors(),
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
            // Top scrim
            drawRect(scrim, topLeft = Offset.Zero, size = Size(size.width, top))
            // Bottom scrim
            drawRect(scrim, topLeft = Offset(0f, bottom), size = Size(size.width, size.height - bottom))
            // Left scrim
            drawRect(scrim, topLeft = Offset(0f, top), size = Size(left, bottom - top))
            // Right scrim
            drawRect(scrim, topLeft = Offset(right, top), size = Size(size.width - right, bottom - top))

            // Crop border
            drawRect(
                color = Color.White,
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
                style = Stroke(width = 3f),
            )

            // 4 corner handles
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

private fun importPdfFromUri(context: Context, uri: Uri, destFile: File): ImportedPdfInfo {
    destFile.parentFile!!.mkdirs()
    val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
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
    if (destFile.exists()) destFile.delete()
    tmpFile.renameTo(destFile)

    val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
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

    var logicalW = min(DEFAULT_PASTE_WIDTH, PORTRAIT_SHEET_WIDTH - 40f)
    var logicalH = logicalW * (outH.toFloat() / outW.toFloat())
    if (logicalH > MAX_PASTE_HEIGHT) {
        val ratio = MAX_PASTE_HEIGHT / logicalH
        logicalW *= ratio
        logicalH = MAX_PASTE_HEIGHT
    }
    val x = (PORTRAIT_SHEET_WIDTH - logicalW) / 2f
    val y = 120f
    return CroppedCanvasImage(pngBytes, x, y, logicalW, logicalH)
}
