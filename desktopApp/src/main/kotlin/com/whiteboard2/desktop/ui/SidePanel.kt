package com.whiteboard2.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.whiteboard2.desktop.SidePanelState
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.Notebook
import com.whiteboard2.ui.items.Layer
import com.whiteboard2.ui.items.itemPage
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import java.awt.Cursor
import java.awt.KeyboardFocusManager
import java.io.File
import java.util.Locale
import javax.swing.SwingUtilities
import kotlinx.coroutines.delay

/** In a narrower window the panel covers the page, like on the tablet. */
private val BesideMinWidth = 900.dp
private val PanelMinWidth = 320.dp
private val DividerWidth = 10.dp

/** Puts what [state] shows beside [page]. [top] is the space of the toolbar, which stays free unless the panel is full. */
@Composable
fun WithSidePanel(
    state: SidePanelState,
    toolbarSpace: Dp,
    panel: @Composable () -> Unit,
    page: @Composable (Modifier) -> Unit,
) {
    var share by remember { mutableFloatStateOf(0.5f) }
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val fitsBeside = maxWidth >= BesideMinWidth
        SideEffect { state.fitsBeside = fitsBeside }
        val isBeside = fitsBeside && !state.isFull
        val top = if (state.isFull) 0.dp else toolbarSpace
        val width = maxWidth
        val panelWidth = when {
            !state.isOpen -> 0.dp
            isBeside -> (width * share).coerceIn(PanelMinWidth, width - PanelMinWidth)
            else -> width
        }
        page(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(if (state.isOpen && isBeside) width - panelWidth - DividerWidth else width))
        if (state.isOpen) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.padding(top = top).width(panelWidth).fillMaxHeight(),
            ) { panel() }
            if (isBeside) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .padding(start = panelWidth, top = top)
                        .width(DividerWidth)
                        .fillMaxHeight()
                        .pointerHoverIcon(PointerIcon(Cursor(Cursor.E_RESIZE_CURSOR)))
                        .pointerInput(width) {
                            detectHorizontalDragGestures { change, dx ->
                                change.consume()
                                val least = PanelMinWidth / width
                                share = (share + dx.toDp() / width).coerceIn(least, 1f - least)
                            }
                        },
                ) {
                    Box(Modifier.size(width = 4.dp, height = 48.dp).background(MaterialTheme.colorScheme.outline, CircleShape))
                }
            }
        }
    }
}

@Composable
internal fun PanelHeader(state: SidePanelState, content: @Composable RowScope.() -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxWidth().height(48.dp).padding(start = 16.dp, end = 4.dp),
    ) {
        content()
        if (state.isFull) {
            PanelButton(Icons.Rounded.FullscreenExit, "Beside the page", onClick = state::toggleFull)
        } else {
            PanelButton(Icons.Rounded.Fullscreen, "Full screen", onClick = state::toggleFull)
        }
        PanelButton(Icons.Rounded.Close, "Close", onClick = state::close)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun PanelButton(icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(40.dp)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(20.dp))
    }
}

/** The problems and explanations of the open note, or only the open problem. */
@Composable
fun ItemsPanel(
    state: SidePanelState,
    items: List<Item>,
    openProblemId: String?,
    notebook: Notebook?,
    isDark: Boolean,
    /** Something of the app is over the panel. A Swing component would cover that, so a picture takes its place. */
    isCovered: Boolean,
    browser: ItemBrowser,
    onOpenProblem: (Item) -> Unit,
    /** Pressed while the web view has the focus, so the window doesn't see it. */
    onKey: (PanelKey) -> Unit,
) {
    val item = state.shownItem(items) ?: return
    val index = items.indexOf(item)
    Column(Modifier.fillMaxSize()) {
        PanelHeader(state) {
            Text(
                text = if (items.size > 1) "${item.type.label} · ${index + 1} of ${items.size}" else item.type.label,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
            )
            if (items.size > 1) {
                PanelButton(Icons.Rounded.ChevronLeft, "Previous", enabled = index > 0) { state.step(items, -1) }
                PanelButton(Icons.Rounded.ChevronRight, "Next", enabled = index < items.lastIndex) { state.step(items, 1) }
            }
            // The page of a problem has its title already.
            Text(
                text = if (item.type == ItemType.EXPLANATION) item.title else "",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            if (notebook?.sources?.isNotEmpty() == true) {
                TextButton(onClick = { state.toggleBook(items, notebook) }) { Text("Open in book") }
            }
        }

        val colors = pageColors()
        val background = MaterialTheme.colorScheme.surface.toArgb() and 0xFFFFFF
        val currentItem by rememberUpdatedState(item)
        val currentOnKey by rememberUpdatedState(onKey)
        LaunchedEffect(browser, browser.stuckBody, item, isDark, colors, openProblemId) {
            browser.onKey = { currentOnKey(it) }
            browser.onStatementClicked = { if (currentItem.id != openProblemId) onOpenProblem(currentItem) }
            val hint = if (item.id == openProblemId) "" else "Click to open your pages"
            browser.show(itemPage(item, isDark, colors, openHint = hint), background)
        }
        // The web view takes the focus with it when it goes, and then no key would do anything.
        DisposableEffect(Unit) {
            val before = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.takeIf { it !== browser.component }
            onDispose { SwingUtilities.invokeLater { before?.requestFocusInWindow() } }
        }
        LaunchedEffect(browser) {
            while (true) {
                delay(1000)
                browser.checkAnswers()
            }
        }

        var picture by remember { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(isCovered) { if (isCovered) browser.takePicture { picture = it } else picture = null }
        Box(Modifier.fillMaxSize().padding(start = 4.dp), contentAlignment = Alignment.Center) {
            val covering = picture
            when {
                browser.stuckBody != null -> Text(
                    text = if (browser.stuckBody == item.body) {
                        "This explanation is broken: its script never ends. Ask the AI to fix it, then start 2Sigma again."
                    } else {
                        "An explanation stopped working, so nothing more can be shown here. Start 2Sigma again."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(24.dp),
                )
                isCovered -> if (covering != null) {
                    Image(covering, contentDescription = null, contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize())
                }
                else -> SwingPanel(factory = { browser.component }, background = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

/** The colors in page.css, from the current theme. */
@Composable
private fun pageColors(): Map<String, String> {
    val scheme = MaterialTheme.colorScheme
    val extended = LocalWhiteboardColors.current
    return remember(scheme, extended) {
        mapOf(
            "page" to scheme.surface,
            "text" to scheme.onSurface,
            "quiet" to scheme.onSurfaceVariant,
            "line" to scheme.outlineVariant,
            "link" to scheme.primary,
            "good" to extended.successText,
            "almost" to extended.warningText,
            "bad" to extended.dangerText,
        ).mapValues { it.value.toCss() }
    }
}

private fun Color.toCss(): String = String.format(Locale.ROOT, "#%06x", toArgb() and 0xFFFFFF)

/** The book of [notebook], at the page where it was left. */
@Composable
fun BookPanel(
    state: SidePanelState,
    notebook: Notebook?,
    isDark: Boolean,
    fileOf: (sha256: String) -> File,
    /** Another book was chosen. */
    onSelect: (sha256: String) -> Unit,
    /** The reader stays at a page, from 0. */
    onRead: (sha256: String, page: Int) -> Unit,
) {
    val source = notebook?.let(state::book)
    if (source == null) {
        LaunchedEffect(Unit) { state.close() } // Another notebook, without a book.
        return
    }
    val page = state.bookPages[source.sha256]
    LaunchedEffect(notebook.id, source.sha256, page) {
        if (page == null || page == source.lastPage) return@LaunchedEffect
        delay(1000)
        onRead(source.sha256, page)
    }
    BookView(
        state = state,
        sources = notebook.sources,
        source = source,
        file = fileOf(source.sha256),
        isDark = isDark,
        onSelect = {
            state.selectBook(notebook, it)
            onSelect(it)
        },
    )
}

/** What the buttons in the toolbar and the keys Q and B do. */
fun itemsLabel(items: List<Item>): String {
    val types = items.map { it.type }.distinct()
    return when {
        types.size > 1 -> "Items"
        types.singleOrNull() == ItemType.EXPLANATION -> if (items.size > 1) "Explanations" else "Explanation"
        else -> if (items.size > 1) "Problems" else "Problem"
    }
}

internal val SidePanelState.showsItems get() = layers.top == Layer.ITEMS
internal val SidePanelState.showsBook get() = layers.top == Layer.PDF
