package com.whiteboard2.app.ui.pdf

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.ColorMatrix as AndroidColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint as AndroidPaint
import android.graphics.Rect as AndroidRect
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import android.util.Size as AndroidSize
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.core.graphics.scale
import androidx.pdf.PdfDocument
import androidx.pdf.PdfPasswordException
import androidx.pdf.PdfPoint
import androidx.pdf.SandboxedPdfLoader
import androidx.pdf.content.ExternalLink
import androidx.pdf.view.PdfView
import com.whiteboard2.app.ink.DEFAULT_PORTRAIT_SHEET_HEIGHT
import com.whiteboard2.app.ink.InkImage
import com.whiteboard2.app.ink.PORTRAIT_SHEET_WIDTH
import com.whiteboard2.model.Source
import com.whiteboard2.ui.common.MessageBar
import com.whiteboard2.ui.items.PdfTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

private const val PDF_PREFS_NAME = "whiteboard2_pdf_reader_prefs"
private const val KEY_COLOR_MODE = "pdf_color_mode"
/** Pixels for a crop as wide as the page, enough to be sharp on the tablet held sideways. */
private const val MAX_CROP_BITMAP_WIDTH = 2500f
private const val MAX_CROP_BITMAP_HEIGHT = 3600f

/** Narrower crops get this many times the pixels they need, so they can be enlarged. */
private const val CROP_ENLARGE_ROOM = 2f

/** Android can't read a database row over 2 MB, and the picture is stored in one. */
private const val MAX_CROP_BYTES = 1_500_000
private const val LOSSLESS_EFFORT = 40

private const val KEY_POSITION_PREFIX = "pdf_position_"
private const val SAVE_DELAY_MS = 400L
private const val ZOOM_PILL_MS = 3_000L

/** How far to swipe down to leave the reader. */
private const val PULL_CLOSE_DP = 120f

/** A shorter pull shows no message, so a tap that slips doesn't flash one. */
private const val PULL_MESSAGE_DP = 24f

private const val TOC_OVERSCROLL_CLOSE_DP = 90f
private const val TOC_OVERSCROLL_MAX_VISUAL_DP = 110f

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
    notebookId: String,
    notebookName: String,
    pdfs: List<Source>,
    activePdf: Source?,
    /** Where to open. Null opens [activePdf] where it was. */
    target: PdfTarget?,
    onAddPdf: (pdfName: String, pdfSha256: String, pageCount: Int) -> Unit,
    onSelectPdf: (pdfSha256: String) -> Unit,
    onRemovePdf: (pdfSha256: String) -> Unit,
    onPageOpened: (pdfSha256: String, pageIndex: Int) -> Unit,
    /** Like [onPageOpened], but at once and not only for a page where the reader stays. */
    onPageShown: (pdfSha256: String, pageIndex: Int) -> Unit,
    onPasteImage: (InkImage) -> Unit,
    /** Where [onClose] leads, such as "your page". */
    closesTo: String,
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

    var fileReloadNonce by remember(notebookId) { mutableIntStateOf(0) }
    var isImporting by remember { mutableStateOf(false) }
    var showStackPopover by remember { mutableStateOf(false) }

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
            showStackPopover = false
            onAddPdf(imported.displayName, imported.sha256, imported.pageCount)
            fileReloadNonce += 1
        }
    }

    val pdfFile = remember(notebookId, activePdf?.sha256, fileReloadNonce) {
        if (activePdf == null) null else resolveNotebookPdfFile(pdfsDir, notebookId, activePdf.sha256)
    }
    val hasLocalPdf = remember(pdfFile?.absolutePath, fileReloadNonce) {
        pdfFile != null && pdfFile.exists() && pdfFile.length() > 0L
    }

    if (activePdf == null || !hasLocalPdf) {
        EmptyPdfOverlay(
            notebookName = notebookName,
            isImporting = isImporting,
            onPickPdf = { openDocLauncher.launch(arrayOf("application/pdf")) },
            onClose = onClose,
        )
        return
    }

    key(activePdf.sha256) {
        PdfDocumentReader(
            pdfFile = pdfFile!!,
            fileReloadNonce = fileReloadNonce,
            pdfs = pdfs,
            activePdf = activePdf,
            startPage = target?.takeIf { it.sha256 == activePdf.sha256 }?.page ?: activePdf.lastPage,
            notebookName = notebookName,
            colorMode = colorMode,
            isImporting = isImporting,
            showStackPopover = showStackPopover,
            onSelectColorMode = { mode ->
                colorMode = mode
                prefs.edit { putString(KEY_COLOR_MODE, mode.name) }
            },
            onToggleStackPopover = { showStackPopover = !showStackPopover },
            onDismissStackPopover = { showStackPopover = false },
            onPickPdf = { openDocLauncher.launch(arrayOf("application/pdf")) },
            onSelectPdf = { sha256 ->
                showStackPopover = false
                if (sha256 != activePdf.sha256) onSelectPdf(sha256)
            },
            onRemovePdf = { sha256 ->
                if (pdfs.size <= 1) showStackPopover = false
                onRemovePdf(sha256)
            },
            onPageOpened = { pageIndex -> onPageOpened(activePdf.sha256, pageIndex) },
            onPageShown = { pageIndex -> onPageShown(activePdf.sha256, pageIndex) },
            onPasteImage = onPasteImage,
            closesTo = closesTo,
            onClose = onClose,
        )
    }
}

private sealed interface PdfLoad {
    data object Loading : PdfLoad
    data class Ready(val document: PdfDocument) : PdfLoad
    data class Failed(val message: String) : PdfLoad
}

private fun SharedPreferences.pdfPosition(sha256: String): PdfViewPosition {
    val saved = getString(KEY_POSITION_PREFIX + sha256, null) ?: return PdfViewPosition()
    val (zoom, xFraction, locked) = saved.split(',')
    return PdfViewPosition(zoom.toFloat(), xFraction.toFloat(), locked.toBoolean())
}

private fun SharedPreferences.savePdfPosition(sha256: String, position: PdfViewPosition) = edit {
    putString(KEY_POSITION_PREFIX + sha256, "${position.zoom},${position.xFraction},${position.locked}")
}

@Composable
private fun PdfDocumentReader(
    pdfFile: File,
    fileReloadNonce: Int,
    pdfs: List<Source>,
    activePdf: Source,
    startPage: Int,
    notebookName: String,
    colorMode: PdfColorMode,
    isImporting: Boolean,
    showStackPopover: Boolean,
    onSelectColorMode: (PdfColorMode) -> Unit,
    onToggleStackPopover: () -> Unit,
    onDismissStackPopover: () -> Unit,
    onPickPdf: () -> Unit,
    onSelectPdf: (String) -> Unit,
    onRemovePdf: (String) -> Unit,
    onPageOpened: (Int) -> Unit,
    onPageShown: (Int) -> Unit,
    onPasteImage: (InkImage) -> Unit,
    closesTo: String,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var load by remember(pdfFile.absolutePath, fileReloadNonce) { mutableStateOf<PdfLoad>(PdfLoad.Loading) }

    LaunchedEffect(pdfFile.absolutePath, fileReloadNonce) {
        load = try {
            PdfLoad.Ready(SandboxedPdfLoader(context).openDocument(Uri.fromFile(pdfFile), null))
        } catch (e: CancellationException) {
            throw e
        } catch (e: PdfPasswordException) {
            PdfLoad.Failed("This PDF is password-protected, so it can't be opened here.")
        } catch (e: Exception) {
            Log.e("PdfReader", "Failed to open PDF", e)
            PdfLoad.Failed("This PDF couldn't be opened. The file may be damaged.")
        }
    }
    val current = load
    DisposableEffect(current) {
        onDispose { (current as? PdfLoad.Ready)?.document?.close() }
    }

    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences(PDF_PREFS_NAME, Context.MODE_PRIVATE) }
    val pdfTitle = stripPdfExtension(activePdf.name.ifBlank { notebookName })
    val pageCount = (current as? PdfLoad.Ready)?.document?.pageCount ?: 0

    var pdfView by remember { mutableStateOf<LockablePdfView?>(null) }
    var page by remember { mutableIntStateOf(startPage) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var locked by remember { mutableStateOf(false) }
    var restored by remember { mutableStateOf(false) }
    var showZoomPill by remember { mutableStateOf(false) }

    val density = LocalDensity.current.density
    var pullDp by remember { mutableFloatStateOf(0f) }
    // The PDF view keeps the callbacks it was made with.
    val currentOnClose by rememberUpdatedState(onClose)

    var showChrome by remember { mutableStateOf(true) }
    var cropMode by remember { mutableStateOf(false) }
    var showToc by remember { mutableStateOf(false) }
    var isPasting by remember { mutableStateOf(false) }

    LaunchedEffect(page, restored) {
        if (!restored) return@LaunchedEffect
        onPageShown(page)
        delay(SAVE_DELAY_MS)
        onPageOpened(page)
    }
    LaunchedEffect(current, restored) {
        if (!restored || current !is PdfLoad.Ready) return@LaunchedEffect
        val shift = withContext(Dispatchers.Default) { measureFacingPageShift(current.document, activePdf.lastPage) }
        pdfView?.facingPageShift = shift
    }
    val zoomPercent = (zoom * 100).roundToInt()
    LaunchedEffect(zoomPercent, locked, restored) {
        if (!restored) return@LaunchedEffect
        showZoomPill = true
        delay(ZOOM_PILL_MS)
        showZoomPill = false
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colorMode.bgColor),
    ) {
        when (current) {
            PdfLoad.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            is PdfLoad.Failed -> Text(
                text = current.message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.medium)
                    .padding(24.dp),
            )
            is PdfLoad.Ready -> AndroidView(
                factory = { ctx ->
                    LockablePdfView(
                        context = ctx,
                        onTap = { showChrome = !showChrome },
                        onMoved = { newPage, newZoom ->
                            page = newPage
                            zoom = newZoom
                        },
                        onPull = { pullDp = it / density },
                        onPullReleased = { if (it / density >= PULL_CLOSE_DP) currentOnClose() },
                    ).apply {
                        setLinkClickListener(
                            object : PdfView.LinkClickListener {
                                override fun onLinkClicked(externalLink: ExternalLink): Boolean {
                                    try {
                                        ctx.startActivity(Intent(Intent.ACTION_VIEW, externalLink.uri))
                                    } catch (e: ActivityNotFoundException) {
                                        Log.w("PdfReader", "No app opens this link", e)
                                    }
                                    return true
                                }
                            },
                        )
                        addOnFirstContentLoadListener {
                            val saved = prefs.pdfPosition(activePdf.sha256)
                            restore(startPage, saved)
                            locked = saved.locked
                            restored = true
                        }
                        pdfView = this
                    }
                },
                update = { view ->
                    view.show(current.document)
                    view.setLayerType(
                        View.LAYER_TYPE_HARDWARE,
                        AndroidPaint().apply {
                            colorFilter = ColorMatrixColorFilter(AndroidColorMatrix(colorMode.matrix))
                        },
                    )
                },
                onRelease = { view ->
                    if (restored) prefs.savePdfPosition(activePdf.sha256, view.position)
                    pdfView = null
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (cropMode && current is PdfLoad.Ready) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                CropSelectionOverlay(
                    containerWidthPx = constraints.maxWidth.toFloat(),
                    containerHeightPx = constraints.maxHeight.toFloat(),
                    isPasting = isPasting,
                    onCancel = { cropMode = false },
                    onConfirmCrop = { cropRect ->
                        val view = pdfView
                        if (view != null && !isPasting) {
                            isPasting = true
                            scope.launch {
                                val image = cropForCanvas(current.document, view, cropRect, colorMode)
                                isPasting = false
                                cropMode = false
                                if (image != null) onPasteImage(image)
                            }
                        }
                    },
                )
            }
        }

        AnimatedVisibility(
            visible = (showChrome || showStackPopover) && !cropMode && !showToc,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth(),
        ) {
            PdfTopBar(
                title = pdfTitle,
                pdfPosition = pdfs.indexOfFirst { it.sha256 == activePdf.sha256 }.coerceAtLeast(0) + 1,
                pdfCount = pdfs.size,
                colorMode = colorMode,
                stackOpen = showStackPopover,
                onClose = onClose,
                onToggleStack = onToggleStackPopover,
                onOpenContents = {
                    onDismissStackPopover()
                    showToc = true
                },
                onCrop = {
                    onDismissStackPopover()
                    cropMode = true
                },
                onOpenColorMenu = onDismissStackPopover,
                onSelectColorMode = onSelectColorMode,
            )
        }

        AnimatedVisibility(
            visible = restored && !cropMode && !showToc && !showStackPopover &&
                (showZoomPill || (showChrome && (locked || zoomPercent > 100))),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = animateDpAsState(if (showChrome) 80.dp else 16.dp).value),
        ) {
            PdfZoomPill(
                percent = zoomPercent,
                locked = locked,
                onToggleLock = {
                    locked = !locked
                    pdfView?.locked = locked
                },
            )
        }

        AnimatedVisibility(
            visible = showChrome && pageCount > 0 && !cropMode && !showToc && !showStackPopover,
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            PdfPageBar(
                pageIndex = page,
                pageCount = pageCount,
                onGoToPage = { target -> pdfView?.goToPage(target) },
            )
        }

        MessageBar(
            message = pullMessage(pullDp, closesTo),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = if (showChrome) 104.dp else 16.dp),
        )

        AnimatedVisibility(
            visible = showStackPopover && !cropMode && !showToc,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            PdfStackPopover(
                pdfs = pdfs,
                activePdfSha256 = activePdf.sha256,
                isImporting = isImporting,
                onSelectPdf = onSelectPdf,
                onRemovePdf = onRemovePdf,
                onAddPdf = onPickPdf,
                onDismiss = onDismissStackPopover,
            )
        }

        AnimatedVisibility(
            visible = showToc,
            enter = slideInVertically(initialOffsetY = { it / 3 }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it / 3 }) + fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            PdfTocOverlay(
                pdfTitle = pdfTitle,
                pdfFile = pdfFile,
                cacheKey = activePdf.sha256.ifBlank { pdfFile.absolutePath },
                onSelectPage = { pageIdx ->
                    showToc = false
                    pdfView?.goToPage(pageIdx)
                },
                onClose = { showToc = false },
            )
        }
    }
}

/** [pullDp] is positive for a finger that moves down, which leaves the reader. Up leads nowhere. */
internal fun pullMessage(pullDp: Float, closesTo: String): String? = when {
    pullDp >= PULL_CLOSE_DP -> "Release to go back to $closesTo"
    pullDp >= PULL_MESSAGE_DP -> "Swipe down to go back to $closesTo"
    pullDp <= -PULL_MESSAGE_DP -> "Swipe left or right to turn the page"
    else -> null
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
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .heightIn(min = 64.dp)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Close table of contents",
                    )
                }
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(text = "Contents", style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = pdfTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val loadedNodes = tocNodes
            if (loadedNodes == null) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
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
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .widthIn(max = 840.dp)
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
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        } else {
                            items(
                                items = visibleNodes,
                                key = { it.id },
                            ) { node ->
                                val isExpanded = expandedIds[node.id] == true
                                PdfTocRow(
                                    node = node,
                                    expanded = isExpanded,
                                    onToggle = { expandedIds[node.id] = !isExpanded },
                                    onSelectPage = onSelectPage,
                                )
                            }
                        }
                    }

                    MessageBar(
                        message = when {
                            overscrollUpPx <= 12f -> null
                            overscrollUpPx >= closeThresholdPx -> "Release to return to the source"
                            else -> "Pull up to return to the source"
                        },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(16.dp),
                    )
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
                    text = "No sources in $notebookName",
                    style = MaterialTheme.typography.titleMedium,
                )
                if (isImporting) {
                    CircularProgressIndicator()
                } else {
                    Button(onClick = onPickPdf) {
                        Icon(Icons.Rounded.UploadFile, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Add source")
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
    val handleColor = MaterialTheme.colorScheme.primary
    val scrim = MaterialTheme.colorScheme.scrim.copy(alpha = 0.6f)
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
                drawCircle(color = handleColor, radius = handleRadius - 3f, center = pt)
            }
        }

        // Floating Paste / Cancel Controls
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = CircleShape,
            shadowElevation = 3.dp,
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
                    Text("Paste to canvas")
                }
            }
        }
    }
}

internal data class ImportedPdfInfo(
    val displayName: String,
    val sha256: String,
    val pageCount: Int,
)

internal fun importPdfFromUri(context: Context, uri: Uri, pdfsDir: File): ImportedPdfInfo {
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

/** Renders the selected part of the page from the PDF itself, so it is sharp at any zoom. */
private suspend fun cropForCanvas(
    document: PdfDocument,
    view: LockablePdfView,
    cropRect: Rect,
    colorMode: PdfColorMode,
): InkImage? {
    val pageNum = view.shownPage
    val pageOrigin = view.pdfToViewPoint(PdfPoint(pageNum, 0f, 0f)) ?: return null
    val viewZoom = view.zoom
    val info = document.getPageInfo(pageNum)
    val left = ((cropRect.left - pageOrigin.x) / viewZoom).coerceIn(0f, info.width.toFloat())
    val top = ((cropRect.top - pageOrigin.y) / viewZoom).coerceIn(0f, info.height.toFloat())
    val right = ((cropRect.right - pageOrigin.x) / viewZoom).coerceIn(0f, info.width.toFloat())
    val bottom = ((cropRect.bottom - pageOrigin.y) / viewZoom).coerceIn(0f, info.height.toFloat())
    if (right - left < 1f || bottom - top < 1f) return null

    val scale = minOf(
        MAX_CROP_BITMAP_WIDTH / info.width * CROP_ENLARGE_ROOM,
        MAX_CROP_BITMAP_WIDTH / (right - left),
        MAX_CROP_BITMAP_HEIGHT / (bottom - top),
    )
    val region = AndroidRect(
        (left * scale).toInt(),
        (top * scale).toInt(),
        (right * scale).toInt(),
        (bottom * scale).toInt(),
    )
    val pageSize = AndroidSize((info.width * scale).roundToInt(), (info.height * scale).roundToInt())
    val source = document.getPageBitmapSource(pageNum).use { it.getBitmap(pageSize, region) }
    return withContext(Dispatchers.Default) {
        encodeForCanvas(source, widthFraction = (right - left) / info.width, colorMode)
    }
}

private fun encodeForCanvas(source: Bitmap, widthFraction: Float, colorMode: PdfColorMode): InkImage {
    val outW = source.width
    val outH = source.height
    val filtered = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    val paint = AndroidPaint().apply {
        colorFilter = ColorMatrixColorFilter(AndroidColorMatrix(colorMode.matrix))
    }
    AndroidCanvas(filtered).drawBitmap(source, 0f, 0f, paint)

    val bytes = compressPicture(filtered)

    var logicalW = (widthFraction * PORTRAIT_SHEET_WIDTH).coerceIn(60f, PORTRAIT_SHEET_WIDTH)
    var logicalH = logicalW * (outH.toFloat() / outW.toFloat())
    if (logicalH > DEFAULT_PORTRAIT_SHEET_HEIGHT) {
        val ratio = DEFAULT_PORTRAIT_SHEET_HEIGHT / logicalH
        logicalW *= ratio
        logicalH = DEFAULT_PORTRAIT_SHEET_HEIGHT
    }
    val x = (PORTRAIT_SHEET_WIDTH - logicalW) / 2f
    // The canvas picks y, where there is room.
    return InkImage("img-${UUID.randomUUID()}", x, y = 0f, logicalW, logicalH, bytes)
}

private fun compressPicture(picture: Bitmap): ByteArray {
    fun Bitmap.encode(format: Bitmap.CompressFormat, quality: Int) =
        ByteArrayOutputStream().also { compress(format, quality, it) }.toByteArray()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val lossless = picture.encode(Bitmap.CompressFormat.WEBP_LOSSLESS, LOSSLESS_EFFORT)
        if (lossless.size <= MAX_CROP_BYTES) return lossless
        val lossy = picture.encode(Bitmap.CompressFormat.WEBP_LOSSY, 90)
        if (lossy.size <= MAX_CROP_BYTES) return lossy
    }
    var current = picture
    while (true) {
        val png = current.encode(Bitmap.CompressFormat.PNG, 100)
        if (png.size <= MAX_CROP_BYTES) return png
        current = current.scale(current.width * 3 / 4, current.height * 3 / 4)
    }
}
