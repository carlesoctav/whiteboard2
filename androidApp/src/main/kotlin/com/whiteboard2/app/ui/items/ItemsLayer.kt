package com.whiteboard2.app.ui.items

import android.view.ViewGroup
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.ui.common.MessageBar
import com.whiteboard2.ui.common.PlatformBackHandler
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import java.util.Locale
import kotlin.math.abs

/** How far the text must be pulled past its end or its top to leave it. */
private val PULL_DISTANCE = 90.dp

/** An item that makes the web process end more often than this isn't tried again by itself. */
private const val MOST_STARTS = 3

/** Fills the screen over the canvas. Shown while the caller composes it. */
@Composable
fun ItemsLayer(
    /** All items of the note, in order. */
    items: List<Item>,
    /** The visible one; the caller holds this state. */
    itemId: String,
    isDark: Boolean,
    /** After a sideways swipe. */
    onShowItem: (itemId: String) -> Unit,
    /** The statement was tapped: show its pages. */
    onOpenProblem: (item: Item) -> Unit,
    /** Swiped up at the end of the text. */
    onOpenSource: (item: Item) -> Unit,
    /** Swiped down at the top. */
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val index = items.indexOfFirst { it.id == itemId }.coerceAtLeast(0)
    val item = items[index]
    PlatformBackHandler(onBack = onClose)

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        ) {
            ItemPosition(
                items = items,
                index = index,
                onShowItem = onShowItem,
                onOpenProblem = onOpenProblem,
                onOpenSource = onOpenSource,
                onClose = onClose,
            )
            if (item.type == ItemType.EXPLANATION) {
                InteractiveTopBar(
                    item = item,
                    hasPrev = index > 0,
                    hasNext = index < items.lastIndex,
                    onPrev = { items.getOrNull(index - 1)?.let { onShowItem(it.id) } },
                    onNext = { items.getOrNull(index + 1)?.let { onShowItem(it.id) } },
                    onOpenSource = { onOpenSource(item) },
                    onClose = onClose,
                )
            }
            ItemsPage(items, index, isDark, onShowItem, { if (item.type == ItemType.PROBLEM) onOpenProblem(item) }) { target ->
                when (target) {
                    PullTarget.SOURCE -> onOpenSource(item)
                    PullTarget.PAGE -> onClose()
                }
            }
        }
    }
}

@Composable
private fun ItemsPage(
    items: List<Item>,
    index: Int,
    isDark: Boolean,
    onShowItem: (itemId: String) -> Unit,
    onOpenProblem: () -> Unit,
    onPulled: (PullTarget) -> Unit,
) {
    val context = LocalContext.current
    val webView = ItemsReader.webView
    var starts by remember(items[index].id) { mutableIntStateOf(0) }
    LaunchedEffect(webView, starts) {
        if (webView != null || starts >= MOST_STARTS) return@LaunchedEffect
        starts += 1
        ItemsReader.start(context)
    }

    val pullDistance = with(LocalDensity.current) { PULL_DISTANCE.toPx() }
    var pull by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(webView, items[index].id) { pull = 0f }
    val listener = object : ItemsWebView.Listener {
        override fun canTurn(direction: Int) = index + direction in items.indices
        override fun onTurn(direction: Int) {
            items.getOrNull(index + direction)?.let { onShowItem(it.id) }
        }
        override fun onPull(px: Float) {
            pull = px
        }
        override fun onPullReleased(px: Float) {
            if (abs(px) >= pullDistance) PullTarget.of(px)?.let(onPulled)
        }
        override fun onStatementTapped() = onOpenProblem()
    }
    val colors = pageColors()
    val background = MaterialTheme.colorScheme.surface.toArgb()

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val fontScale = LocalDensity.current.fontScale
        val column = if (maxWidth > 0.dp) columnFor(maxWidth.value, fontScale) else null
        val stuckBodies = ItemsReader.stuckBodies
        val webItems = remember(items, index, column, isDark, stuckBodies) {
            column?.let { c -> itemsToDraw(items, index).map { webItem(it, c, isDark, stuckBodies) } }.orEmpty()
        }
        if (webView != null) {
            key(webView) {
                AndroidView(
                    factory = {
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        webView
                    },
                    update = {
                        it.setBackgroundColor(background)
                        it.listener = listener
                        if (column != null && webItems.isNotEmpty()) it.show(webItems, column, isDark, colors, fontScale)
                    },
                    // The web view outlives this screen, and must not hold on to it.
                    onRelease = {
                        it.listener = null
                        pull = 0f
                    },
                    // Follows the finger less and less, like the contents of the PDF reader.
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        translationY = pullDistance * pull / (abs(pull) + pullDistance)
                    },
                )
            }
        } else if (starts >= MOST_STARTS) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("This can't be shown right now.", style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { starts = 0 }) { Text("Try again") }
            }
        }
        val target = PullTarget.of(pull)
        MessageBar(
            message = target?.message(isFarEnough = abs(pull) >= pullDistance),
            modifier = Modifier
                .align(if (target == PullTarget.PAGE) Alignment.TopCenter else Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(16.dp),
        )
    }
}

/** An explanation can be one big game, which gets every swipe, so there must be another way out. */
@Composable
private fun InteractiveTopBar(
    item: Item,
    hasPrev: Boolean,
    hasNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onOpenSource: () -> Unit,
    onClose: () -> Unit,
) {
    val subtitle = listOf(item.type.label, item.reference).filter { it.isNotBlank() }.joinToString(" · ")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(onClick = onClose) { Text("Back") }
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            if (item.title.isNotBlank()) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (hasPrev) TextButton(onClick = onPrev) { Text("Prev") }
        if (hasNext) TextButton(onClick = onNext) { Text("Next") }
        TextButton(onClick = onOpenSource) { Text("PDF") }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

/** A thin line that shows which of the items this is. For TalkBack it also has every move that a swipe makes. */
@Composable
private fun ItemPosition(
    items: List<Item>,
    index: Int,
    onShowItem: (itemId: String) -> Unit,
    onOpenProblem: (item: Item) -> Unit,
    onOpenSource: (item: Item) -> Unit,
    onClose: () -> Unit,
) {
    val item = items[index]
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val thumb = MaterialTheme.colorScheme.primary
    fun action(label: String, run: () -> Unit) = CustomAccessibilityAction(label) {
        run()
        true
    }
    Canvas(
        Modifier.fillMaxWidth().height(3.dp).semantics {
            contentDescription = "${item.type.label} ${index + 1} of ${items.size}"
            customActions = listOfNotNull(
                items.getOrNull(index + 1)?.let { action("Next") { onShowItem(it.id) } },
                items.getOrNull(index - 1)?.let { action("Previous") { onShowItem(it.id) } },
                action("Open your pages") { onOpenProblem(item) }.takeIf { item.type == ItemType.PROBLEM },
                action(PullTarget.SOURCE.action) { onOpenSource(item) },
                action(PullTarget.PAGE.action, onClose),
            )
        },
    ) {
        if (items.size < 2) return@Canvas
        val length = (size.width / items.size).coerceAtLeast(24.dp.toPx()).coerceAtMost(size.width)
        drawRect(track)
        drawRect(thumb, topLeft = Offset((size.width - length) * index / (items.size - 1), 0f), size = Size(length, size.height))
    }
}

/** The CSS variables of page.css, from the current theme. */
@Composable
private fun pageColors(): Map<String, String> {
    val scheme = MaterialTheme.colorScheme
    val extended = LocalWhiteboardColors.current
    return remember(scheme, extended) {
        mapOf(
            "surface" to scheme.surface,
            "on-surface" to scheme.onSurface,
            "on-surface-variant" to scheme.onSurfaceVariant,
            "outline-variant" to scheme.outlineVariant,
            "primary" to scheme.primary,
            "success-text" to extended.successText,
            "warning-text" to extended.warningText,
            "danger-text" to extended.dangerText,
        ).mapValues { it.value.toCss() }
    }
}

private fun Color.toCss(): String = String.format(Locale.ROOT, "#%06x", toArgb() and 0xFFFFFF)
