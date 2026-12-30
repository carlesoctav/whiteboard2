package com.whiteboard2.app.ui.course

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.view.ViewGroup
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloseFullscreen
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.whiteboard2.app.course.CourseAction
import com.whiteboard2.app.course.CoursePage
import com.whiteboard2.app.ui.pdf.PdfPageBar
import com.whiteboard2.ui.common.MessageBar
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.course.FigurePage
import kotlinx.coroutines.delay
import java.util.Locale

private const val PULL_CLOSE_DP = 90
private const val PULL_HINT_PX = 12f

/**
 * How much of [screen] the panel covers: a side panel when the tablet is held sideways, the lower part
 * when it is upright. It lies over the canvas instead of shrinking it, since the paper size follows the
 * canvas size and a resize would also disturb wet ink.
 */
fun coursePanelSize(screen: DpSize, expanded: Boolean): DpSize = when {
    expanded -> screen
    screen.width > screen.height -> DpSize((screen.width * 0.42f).coerceIn(minOf(360.dp, screen.width), 600.dp), screen.height)
    else -> DpSize(screen.width, screen.height * 0.52f)
}

/** Where the shown step is in its kp, and what the page bar can do. */
data class StepPosition(val index: Int, val count: Int, val canGoBack: Boolean, val canGoOn: Boolean)

/** The frame of the course. [body] is the page. Full screen it has the bars of the PDF reader. */
@Composable
fun CoursePanelFrame(
    title: String,
    expanded: Boolean,
    sideways: Boolean,
    /** Null while the contents show. */
    position: StepPosition?,
    /** An index of -1 or [StepPosition.count] goes to the kp before or after this one. */
    onGoToStep: (index: Int) -> Unit,
    onToggleContents: () -> Unit,
    onToggleExpanded: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    body: @Composable (Modifier) -> Unit,
) {
    val corner = 28.dp
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surface,
        contentColor = scheme.onSurface,
        shape = when {
            expanded -> RoundedCornerShape(0.dp)
            sideways -> RoundedCornerShape(topStart = corner, bottomStart = corner)
            else -> RoundedCornerShape(topStart = corner, topEnd = corner)
        },
        border = if (expanded) null else BorderStroke(1.dp, scheme.outlineVariant),
        shadowElevation = if (expanded) 0.dp else 6.dp,
        modifier = modifier,
    ) {
        val sides = if (expanded || sideways) WindowInsetsSides.Top else WindowInsetsSides.Bottom
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(sides + WindowInsetsSides.Horizontal)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClose) {
                    Icon(
                        if (expanded) Icons.AutoMirrored.Rounded.ArrowBack else Icons.Rounded.Close,
                        contentDescription = "Back to canvas",
                    )
                }
                Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                    Surface(
                        onClick = onToggleContents,
                        color = if (position == null) scheme.surfaceContainerHighest else Color.Transparent,
                        contentColor = scheme.onSurface,
                        shape = CircleShape,
                    ) {
                        Row(
                            modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (position != null && !expanded) {
                                Text(
                                    text = "${position.index + 1} / ${position.count}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                IconButton(onClick = onToggleContents) {
                    Icon(Icons.AutoMirrored.Rounded.List, contentDescription = "Contents")
                }
                IconButton(onClick = onToggleExpanded) {
                    Icon(
                        if (expanded) Icons.Rounded.CloseFullscreen else Icons.Rounded.OpenInFull,
                        contentDescription = if (expanded) "Show beside the page" else "Full screen",
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                body(Modifier.fillMaxSize())
                if (position != null && expanded) {
                    PdfPageBar(
                        pageIndex = position.index,
                        pageCount = position.count,
                        onGoToPage = onGoToStep,
                        canGoBack = position.canGoBack,
                        canGoOn = position.canGoOn,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }
    }
}

/** Says what the visible page is for, and opens the panel. */
@Composable
fun CourseLabel(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = CircleShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier,
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Rounded.MenuBook, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/** How long a closed course keeps its web view, so opening it again is instant. */
private const val KEEP_MS = 3 * 60_000L

/**
 * The web view of the course. Starting one takes a noticeable moment, so it is made as soon as a course
 * note is open. While the course is closed it goes after a few minutes, or at once when the tablet runs
 * low on memory. It is then null until the course opens again.
 */
@Composable
fun rememberCourseWebView(
    open: Boolean,
    /** These figures ended the web process and must not be shown again. */
    onFiguresStopped: (Set<CourseFigure>) -> Unit,
): CourseWebView? {
    val context = LocalContext.current
    var webView by remember { mutableStateOf<CourseWebView?>(null) }
    val isOpen by rememberUpdatedState(open)

    fun release() {
        val old = webView ?: return
        webView = null
        (old.parent as? ViewGroup)?.removeView(old)
        old.destroy()
    }

    // The count makes a new one after the web process has died.
    var deaths by remember { mutableIntStateOf(0) }
    LaunchedEffect(open, deaths) {
        if (webView == null) {
            webView = CourseWebView(context, onGone = { figures ->
                onFiguresStopped(figures)
                release()
                if (isOpen) deaths += 1
            })
        }
        if (!open) {
            delay(KEEP_MS)
            release()
        }
    }
    DisposableEffect(context) {
        val memory = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (!isOpen) release()
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                if (!isOpen) release()
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit
        }
        context.registerComponentCallbacks(memory)
        onDispose {
            context.unregisterComponentCallbacks(memory)
            release()
        }
    }
    return webView
}

/** What the page needs from the course around it. */
class CoursePageCallbacks(
    val onAction: (CourseAction) -> Unit,
    val canTurn: (direction: Int) -> Boolean,
    val onTurn: (direction: Int) -> Boolean,
    /** Called when the page is pulled up past its end. */
    val onPullClose: () -> Unit,
    /** Where the page with this key starts, in CSS pixels. */
    val scrollOf: (pageKey: String) -> Int,
    val onScrolled: (pageKey: String, y: Int) -> Unit,
)

@Composable
fun CoursePageView(
    webView: CourseWebView,
    page: CoursePage,
    /** The pages a swipe can turn to. */
    neighbours: List<CoursePage>,
    callbacks: CoursePageCallbacks,
    /** Where pulling up goes, such as "your page". */
    pullTarget: String,
    modifier: Modifier = Modifier,
) {
    val closeAt = with(LocalDensity.current) { PULL_CLOSE_DP.dp.toPx() }
    var pull by remember { mutableFloatStateOf(0f) }
    val look = courseLook()
    val background = MaterialTheme.colorScheme.surface.toArgb()
    key(webView) {
        Box(modifier.clipToBounds()) {
            AndroidView(
                factory = {
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    webView
                },
                update = {
                    it.setBackgroundColor(background)
                    it.onAction = callbacks.onAction
                    it.canTurn = callbacks.canTurn
                    it.onTurn = callbacks.onTurn
                    it.onPullPastEnd = { px -> pull = px }
                    it.onPullReleased = { px -> if (px >= closeAt) callbacks.onPullClose() }
                    it.onScrolled = callbacks.onScrolled
                    it.show(page, neighbours, look) { callbacks.scrollOf(page.key) }
                },
                // Follows the finger less and less, like the contents of the PDF reader.
                modifier = Modifier.fillMaxSize().graphicsLayer { translationY = -closeAt * pull / (pull + closeAt) },
            )
            MessageBar(
                message = when {
                    pull <= PULL_HINT_PX -> null
                    pull >= closeAt -> "Release to return to $pullTarget"
                    else -> "Pull up to return to $pullTarget"
                },
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp),
            )
        }
    }
}

/** The CSS variables of course.css and of the figures, from the current theme. */
@Composable
private fun courseLook(): CourseLook {
    val scheme = MaterialTheme.colorScheme
    val extended = LocalWhiteboardColors.current
    return remember(scheme, extended) {
        val page = mapOf(
            "surface" to scheme.surface,
            "on-surface" to scheme.onSurface,
            "on-surface-variant" to scheme.onSurfaceVariant,
            "card" to scheme.surfaceContainer,
            "code" to scheme.surfaceContainerHighest,
            "outline" to scheme.outline,
            "outline-variant" to scheme.outlineVariant,
            "primary" to scheme.primary,
            "on-primary" to scheme.onPrimary,
            "tonal" to scheme.secondaryContainer,
            "on-tonal" to scheme.onSecondaryContainer,
            "secondary-container" to scheme.secondaryContainer,
            "on-secondary-container" to scheme.onSecondaryContainer,
            "disabled" to scheme.onSurface.copy(alpha = 0.1f),
            "on-disabled" to scheme.onSurface.copy(alpha = 0.45f),
            "success-text" to extended.successText,
            "danger-text" to extended.dangerText,
            "warning-text" to extended.warningText,
            "warning-soft" to extended.warningSoft,
            "info-text" to extended.infoText,
            "info-soft" to extended.infoSoft,
        ).mapValues { it.value.toCss() }
        CourseLook(page, figureColors(scheme))
    }
}

/** The names of [FigurePage]. Its blue and green are clearer in a graph than those of the theme. */
private fun figureColors(scheme: ColorScheme): Map<String, String> {
    val base = if (scheme.surface.luminance() < 0.5f) FigurePage.DARK else FigurePage.LIGHT
    val own = mapOf(
        "bg" to scheme.surface,
        "fg" to scheme.onSurface,
        "muted" to scheme.onSurfaceVariant,
        "grid" to scheme.outlineVariant,
        "accent" to scheme.primary,
    )
    return base + own.mapValues { it.value.toCss().take(7) } // Without alpha: scripts may add their own.
}

private fun Color.toCss(): String {
    val argb = toArgb()
    return String.format(Locale.ROOT, "#%06x%02x", argb and 0xFFFFFF, argb ushr 24)
}

/** Room that the closed or docked panel leaves for the toolbar. */
fun toolbarEndInset(panel: DpSize?, screen: DpSize): Dp =
    if (panel != null && panel.width < screen.width) panel.width else 0.dp
