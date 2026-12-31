package com.whiteboard2.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whiteboard2.desktop.SidePanelState
import com.whiteboard2.model.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.roundToInt

private const val ZOOM_STEP = 1.2f
private val ZOOMS = 0.5f..4f

/** A page isn't wider than this by itself, or in full screen only a third of it would be in the window. */
private val PageMaxWidth = 1000.dp

/** Pages that only fly by while scrolling aren't drawn. */
private const val BEFORE_DRAWING_MS = 80L

/** The tablet's night colors, so that a book at night isn't a white wall here either. */
private val NightColors = ColorFilter.colorMatrix(
    ColorMatrix(
        floatArrayOf(
            -0.776f, 0f, 0f, 0f, 216f,
            0f, -0.776f, 0f, 0f, 216f,
            0f, 0f, -0.776f, 0f, 216f,
            0f, 0f, 0f, 1f, 0f,
        ),
    ),
)
private val NightPaper = Color(0xFF121212)

private sealed interface Opened {
    data object Loading : Opened
    data object Missing : Opened
    data object Broken : Opened
    class Ready(val book: PdfBook) : Opened
}

@Composable
internal fun BookView(
    state: SidePanelState,
    sources: List<Source>,
    source: Source,
    file: File,
    isDark: Boolean,
    onSelect: (sha256: String) -> Unit,
) {
    var opened by remember(source.sha256) { mutableStateOf<Opened>(Opened.Loading) }
    LaunchedEffect(source.sha256) {
        // It may still be on its way from the server.
        while (!file.isFile) {
            opened = Opened.Missing
            delay(1000)
        }
        opened = Opened.Loading
        opened = try {
            Opened.Ready(PdfBook.open(file))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Opened.Broken
        }
    }
    val now = opened
    DisposableEffect(now) {
        onDispose { if (now is Opened.Ready) CoroutineScope(Dispatchers.IO).launch { now.book.close() } }
    }

    val pageCount = (now as? Opened.Ready)?.book?.pageSizes?.size ?: source.pageCount
    val page = state.bookPages[source.sha256] ?: source.lastPage
    var zoom by remember { mutableFloatStateOf(1f) }
    fun zoomBy(factor: Float) {
        zoom = (zoom * factor).coerceIn(ZOOMS)
    }

    Column(Modifier.fillMaxSize()) {
        PanelHeader(state) {
            Box(Modifier.weight(1f)) {
                var isChoosing by remember { mutableStateOf(false) }
                if (sources.size > 1) {
                    TextButton(onClick = { isChoosing = true }) {
                        Text(source.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        Icon(Icons.Rounded.ArrowDropDown, contentDescription = "Other books")
                    }
                } else {
                    Text(source.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DropdownMenu(expanded = isChoosing, onDismissRequest = { isChoosing = false }) {
                    for (other in sources) {
                        DropdownMenuItem(
                            text = { Text(other.name) },
                            onClick = {
                                isChoosing = false
                                onSelect(other.sha256)
                            },
                        )
                    }
                }
            }
            PageField(page, pageCount, onTyping = { state.isTyping = it }) { state.goTo(source.sha256, it) }
            PanelButton(Icons.Rounded.Remove, "Smaller", enabled = zoom > ZOOMS.start) { zoomBy(1 / ZOOM_STEP) }
            PanelButton(Icons.Rounded.Add, "Larger", enabled = zoom < ZOOMS.endInclusive) { zoomBy(ZOOM_STEP) }
        }
        when (now) {
            Opened.Loading -> Message("Opening the book…")
            Opened.Missing -> Message("This book isn't on this computer yet. It comes with the next sync.")
            Opened.Broken -> Message("This PDF can't be read.")
            is Opened.Ready -> BookPages(state, source.sha256, page, now.book, zoom, ::zoomBy, isDark)
        }
    }
}

@Composable
private fun Message(text: String) = Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
}

/** Shows the page number, from 1, and goes to the one that is typed. */
@Composable
private fun PageField(page: Int, pageCount: Int, onTyping: (Boolean) -> Unit, onGo: (page: Int) -> Unit) {
    var text by remember { mutableStateOf<String?>(null) }
    val outside = remember { FocusRequester() }
    fun leave() {
        text = null
        outside.requestFocus()
    }
    DisposableEffect(Unit) { onDispose { onTyping(false) } }
    Box(Modifier.focusRequester(outside).focusable())
    BasicTextField(
        value = text ?: "${page + 1}",
        onValueChange = { text = it.filter(Char::isDigit) },
        singleLine = true,
        textStyle = MaterialTheme.typography.labelLarge.copy(color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.End),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = Modifier
            .width(52.dp)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .onFocusChanged {
                onTyping(it.isFocused)
                text = if (it.isFocused) "" else null
            }
            .onPreviewKeyEvent {
                if (it.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (it.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        text?.toIntOrNull()?.let { typed -> onGo((typed - 1).coerceIn(0, (pageCount - 1).coerceAtLeast(0))) }
                        leave()
                        true
                    }
                    Key.Escape -> {
                        leave()
                        true
                    }
                    else -> false
                }
            },
    )
    Text(" / $pageCount", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun BookPages(
    state: SidePanelState,
    sha256: String,
    page: Int,
    book: PdfBook,
    zoom: Float,
    onZoom: (factor: Float) -> Unit,
    isDark: Boolean,
) {
    val list = rememberLazyListState(initialFirstVisibleItemIndex = page.coerceIn(0, book.pageSizes.lastIndex))
    LaunchedEffect(state.jump) {
        val jump = state.jump?.takeIf { it.sha256 == sha256 } ?: return@LaunchedEffect
        list.scrollToItem(jump.page.coerceIn(0, book.pageSizes.lastIndex))
        state.jumped()
    }
    LaunchedEffect(list) {
        // The page that is in the middle of the panel.
        snapshotFlow {
            val layout = list.layoutInfo
            val middle = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
            layout.visibleItemsInfo.lastOrNull { it.offset <= middle }?.index
        }.collect { if (it != null) state.bookPages[sha256] = it }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(if (isDark) NightPaper else MaterialTheme.colorScheme.surfaceContainerHighest)
            .onPointerEvent(PointerEventType.Scroll, PointerEventPass.Initial) { event ->
                if (!event.keyboardModifiers.isCtrlPressed) return@onPointerEvent
                val change = event.changes.first()
                if (change.scrollDelta.y != 0f) onZoom(if (change.scrollDelta.y < 0) ZOOM_STEP else 1 / ZOOM_STEP)
                event.changes.forEach { it.consume() }
            },
    ) {
        val pageWidth = maxWidth.coerceAtMost(PageMaxWidth) * zoom
        val widthPx = with(LocalDensity.current) { pageWidth.toPx() }.roundToInt()
        LazyColumn(
            state = list,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxHeight().align(Alignment.TopCenter)
                .then(if (zoom > 1f) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
        ) {
            items(book.pageSizes.size, key = { it }) { index ->
                val size = book.pageSizes[index]
                val drawn by produceState<ImageBitmap?>(book.picture(index), book, index, widthPx) {
                    delay(BEFORE_DRAWING_MS)
                    book.draw(index, widthPx)?.let { value = it }
                }
                Box(
                    Modifier.width(pageWidth).height(pageWidth * (size.height / size.width)).background(if (isDark) NightPaper else Color.White),
                ) {
                    drawn?.let {
                        Image(
                            bitmap = it,
                            contentDescription = "Page ${index + 1}",
                            contentScale = ContentScale.FillBounds,
                            colorFilter = if (isDark) NightColors else null,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}
