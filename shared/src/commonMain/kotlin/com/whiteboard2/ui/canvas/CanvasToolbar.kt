package com.whiteboard2.ui.canvas

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoFixOff
import androidx.compose.material.icons.rounded.BlurOn
import androidx.compose.material.icons.rounded.BorderColor
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FormatAlignJustify
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import com.whiteboard2.model.INK_PALETTE
import com.whiteboard2.model.INK_SIZES
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.common.InWindowDialog
import com.whiteboard2.ui.icons.SyncIcons
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** From this width the buttons of [ToolbarView] have their names in them. */
private val ViewLabelsMinWidth = 1180.dp

/** Below this width the two sync buttons move into the overflow menu. */
private val SyncButtonsMinWidth = 960.dp

/** Below this width buttons shrink so the toolbar still fits on one row. */
private val RegularButtonsMinWidth = 760.dp

/** Below this width (phones) the toolbar scrolls sideways. */
private val NoScrollMinWidth = 552.dp

/** A press that closes a menu also clicks its button; ignore that click instead of reopening. */
private val ReopenGuard = 300.milliseconds

fun WbPaperTemplate.icon(): ImageVector = when (this) {
    WbPaperTemplate.DOTS -> Icons.Rounded.BlurOn
    WbPaperTemplate.GRID -> Icons.Rounded.GridOn
    WbPaperTemplate.RULED -> Icons.Rounded.FormatAlignJustify
    WbPaperTemplate.AXES -> Icons.Rounded.ShowChart
    WbPaperTemplate.BLANK -> Icons.Rounded.CheckBoxOutlineBlank
}

/** A button that shows something beside the page. */
class ToolbarView(val icon: ImageVector, val label: String, val selected: Boolean, val enabled: Boolean, val onClick: () -> Unit)

@Composable
fun CanvasToolbar(
    title: String,
    isVisible: Boolean,
    activeTool: WbTool,
    activeSwatchIndex: Int,
    activeSizeIndex: Int,
    paperTemplate: WbPaperTemplate,
    activePageIndex: Int,
    pageCount: Int,
    canUndo: Boolean,
    canRedo: Boolean,
    isDark: Boolean,
    isExporting: Boolean,
    syncState: SyncConnectionState,
    onOpenNotebooks: () -> Unit,
    onSelectTool: (WbTool) -> Unit,
    onSelectSwatch: (Int) -> Unit,
    onSelectSize: (Int) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onCyclePaper: () -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onAddPage: () -> Unit,
    onRequestDeletePage: () -> Unit,
    onOpenMirror: () -> Unit,
    onOpenInternetSync: () -> Unit,
    onToggleTheme: () -> Unit,
    modifier: Modifier = Modifier,
    internetSyncPaired: Boolean = false,
    internetSyncConnected: Boolean = false,
    internetSyncHasConflict: Boolean = false,
    onExportPdf: (() -> Unit)? = null,
    onExportPng: (() -> Unit)? = null,
    showStylusControls: Boolean = false,
    penOnlyMode: Boolean = false,
    onTogglePenOnly: () -> Unit = {},
    onOpenPenConfig: () -> Unit = {},
    views: List<ToolbarView> = emptyList(),
    /** Changes how much of the page is in view. */
    pageSize: ToolbarView? = null,
    /** False leaves out everything that changes the note. */
    canEdit: Boolean = true,
    onMenuOpen: (Boolean) -> Unit = {},
) {
    val extended = LocalWhiteboardColors.current
    val scheme = MaterialTheme.colorScheme
    val inkMenu = rememberToolbarMenuState()
    val moreMenu = rememberToolbarMenuState()
    val isMenuOpen = inkMenu.expanded || moreMenu.expanded
    LaunchedEffect(isMenuOpen) { onMenuOpen(isMenuOpen) }
    val mirror = SyncEntry(
        label = "Mirror to desktop",
        status = when (syncState) {
            is SyncConnectionState.Connected -> "Connected"
            is SyncConnectionState.Connecting -> "Connecting"
            is SyncConnectionState.Disconnected -> "Off"
        },
        icon = SyncIcons.MirrorToDesktop,
        dot = when (syncState) {
            is SyncConnectionState.Connected -> extended.success
            is SyncConnectionState.Connecting -> extended.warning
            is SyncConnectionState.Disconnected -> null
        },
        onClick = onOpenMirror,
    )
    val internet = SyncEntry(
        label = "Internet sync",
        status = when {
            internetSyncHasConflict -> "Conflict"
            internetSyncConnected -> "Connected"
            internetSyncPaired -> "Paired, offline"
            else -> "Off"
        },
        icon = when {
            internetSyncHasConflict -> Icons.Rounded.CloudOff
            internetSyncConnected -> Icons.Rounded.CloudDone
            else -> Icons.Rounded.CloudSync
        },
        dot = when {
            internetSyncHasConflict -> scheme.error
            internetSyncConnected -> extended.success
            internetSyncPaired -> extended.warning
            else -> null
        },
        onClick = onOpenInternetSync,
    )

    AnimatedVisibility(
        visible = isVisible,
        enter = fadeIn() + expandVertically(expandFrom = Alignment.Top),
        exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Top),
        modifier = modifier,
    ) {
        BoxWithConstraints {
            val showSyncButtons = maxWidth >= SyncButtonsMinWidth
            val buttonSize = if (maxWidth >= RegularButtonsMinWidth) 48.dp else 40.dp
            val scrolls = maxWidth < NoScrollMinWidth

            Row(
                modifier = if (scrolls) Modifier.horizontalScroll(rememberScrollState()) else Modifier,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NotebookPill(
                    label = title,
                    height = buttonSize + 8.dp,
                    onClick = onOpenNotebooks,
                    modifier = if (scrolls) Modifier else Modifier.weight(1f, fill = false),
                )

                if (canEdit) {
                    ToolbarPill {
                        ToolbarButton(
                            icon = Icons.Rounded.Edit,
                            label = "Pen",
                            size = buttonSize,
                            selected = activeTool == WbTool.PEN,
                            onClick = { onSelectTool(WbTool.PEN) },
                        )
                        ToolbarButton(
                            icon = Icons.Rounded.BorderColor,
                            label = "Highlighter",
                            size = buttonSize,
                            selected = activeTool == WbTool.HIGHLIGHTER,
                            onClick = { onSelectTool(WbTool.HIGHLIGHTER) },
                        )
                        ToolbarButton(
                            icon = Icons.Rounded.AutoFixOff,
                            label = "Eraser",
                            size = buttonSize,
                            selected = activeTool == WbTool.ERASER,
                            onClick = { onSelectTool(WbTool.ERASER) },
                        )
                        InkStyleButton(
                            activeSwatchIndex = activeSwatchIndex,
                            activeSizeIndex = activeSizeIndex,
                            isDark = isDark,
                            size = buttonSize,
                            onSelectSwatch = onSelectSwatch,
                            onSelectSize = onSelectSize,
                            menu = inkMenu,
                        )
                        PillDivider()
                        ToolbarButton(
                            icon = Icons.AutoMirrored.Rounded.Undo,
                            label = "Undo",
                            size = buttonSize,
                            enabled = canUndo,
                            onClick = onUndo,
                        )
                        ToolbarButton(
                            icon = Icons.AutoMirrored.Rounded.Redo,
                            label = "Redo",
                            size = buttonSize,
                            enabled = canRedo,
                            onClick = onRedo,
                        )
                    }
                }

                ToolbarPill {
                    ToolbarButton(
                        icon = Icons.Rounded.ChevronLeft,
                        label = "Previous page",
                        size = buttonSize,
                        enabled = activePageIndex > 0,
                        onClick = onPrevPage,
                    )
                    Text(
                        text = "${activePageIndex + 1} / $pageCount",
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.onSurface,
                        maxLines = 1,
                    )
                    ToolbarButton(
                        icon = Icons.Rounded.ChevronRight,
                        label = "Next page",
                        size = buttonSize,
                        enabled = activePageIndex < pageCount - 1,
                        onClick = onNextPage,
                    )
                    if (canEdit) {
                        ToolbarButton(
                            icon = Icons.Rounded.Add,
                            label = "Add page",
                            size = buttonSize,
                            onClick = onAddPage,
                        )
                    }
                    if (pageSize != null) {
                        ToolbarButton(
                            icon = pageSize.icon,
                            label = pageSize.label,
                            size = buttonSize,
                            selected = pageSize.selected,
                            enabled = pageSize.enabled,
                            onClick = pageSize.onClick,
                        )
                    }
                    PillDivider()
                    if (showSyncButtons) {
                        for (entry in listOf(mirror, internet)) {
                            ToolbarButton(
                                icon = entry.icon,
                                label = "${entry.label}: ${entry.status}",
                                size = buttonSize,
                                dot = entry.dot,
                                onClick = entry.onClick,
                            )
                        }
                    }
                    Box {
                        val menu = moreMenu
                        ToolbarButton(
                            icon = Icons.Rounded.MoreVert,
                            label = "More",
                            size = buttonSize,
                            dot = if (!showSyncButtons && internetSyncHasConflict) scheme.error else null,
                            onClick = menu::toggle,
                        )
                        DropdownMenu(
                            expanded = menu.expanded,
                            onDismissRequest = menu::dismiss,
                            offset = DpOffset(0.dp, 8.dp),
                            shape = MaterialTheme.shapes.medium,
                            properties = PopupProperties(focusable = false),
                        ) {
                            ToolbarMenuContent(
                                paperTemplate = paperTemplate,
                                isDark = isDark,
                                isExporting = isExporting,
                                canEdit = canEdit,
                                canDeletePage = pageCount > 1,
                                syncEntries = if (showSyncButtons) emptyList() else listOf(mirror, internet),
                                showStylusControls = showStylusControls,
                                penOnlyMode = penOnlyMode,
                                onCyclePaper = onCyclePaper,
                                onTogglePenOnly = onTogglePenOnly,
                                onOpenPenConfig = onOpenPenConfig,
                                onExportPdf = onExportPdf,
                                onExportPng = onExportPng,
                                onToggleTheme = onToggleTheme,
                                onRequestDeletePage = onRequestDeletePage,
                                onClose = menu::close,
                            )
                        }
                    }
                }

                if (views.isNotEmpty()) {
                    ToolbarPill {
                        for (view in views) {
                            ToolbarButton(
                                icon = view.icon,
                                label = view.label,
                                size = buttonSize,
                                selected = view.selected,
                                enabled = view.enabled,
                                onClick = view.onClick,
                                showLabel = this@BoxWithConstraints.maxWidth >= ViewLabelsMinWidth,
                            )
                        }
                    }
                }
            }
        }
    }
}

data class SyncEntry(
    val label: String,
    val status: String,
    val icon: ImageVector,
    val dot: Color?,
    val onClick: () -> Unit,
)

/**
 * Open state for menus that do not take window focus. They stay unfocusable so that the Android
 * system bars stay hidden and a pen stroke outside the menu closes it and still draws.
 */
private class ToolbarMenuState {
    var expanded by mutableStateOf(false)
        private set
    private var dismissedAt: TimeSource.Monotonic.ValueTimeMark? = null

    fun toggle() {
        val justDismissed = dismissedAt?.let { it.elapsedNow() < ReopenGuard } ?: false
        dismissedAt = null
        expanded = !expanded && !justDismissed
    }

    fun dismiss() {
        if (expanded) dismissedAt = TimeSource.Monotonic.markNow()
        expanded = false
    }

    fun close() {
        expanded = false
    }
}

@Composable
private fun rememberToolbarMenuState() = remember { ToolbarMenuState() }

@Composable
private fun ToolbarPill(content: @Composable RowScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = CircleShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 3.dp,
    ) {
        Row(
            // Wider at the ends so the selected tool's square corners stay inside the pill.
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
private fun PillDivider() {
    VerticalDivider(
        color = MaterialTheme.colorScheme.outline,
        modifier = Modifier.padding(horizontal = 6.dp).height(20.dp),
    )
}

@Composable
private fun NotebookPill(label: String, height: Dp, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = CircleShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shadowElevation = 3.dp,
        modifier = modifier.height(height),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                contentDescription = "Notebooks",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).widthIn(max = 220.dp),
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.UnfoldMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun ToolbarButton(
    icon: ImageVector,
    label: String,
    size: Dp,
    onClick: () -> Unit,
    selected: Boolean = false,
    enabled: Boolean = true,
    dot: Color? = null,
    showLabel: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val corner by animateDpAsState(
        targetValue = if (selected) 14.dp else size / 2,
        animationSpec = spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium),
    )
    val container by animateColorAsState(
        if (selected) scheme.primaryContainer else scheme.primaryContainer.copy(alpha = 0f),
    )
    val color = when {
        !enabled -> scheme.onSurface.copy(alpha = 0.38f)
        selected -> scheme.onPrimaryContainer
        else -> scheme.onSurface
    }
    Box(
        modifier = Modifier
            .then(if (showLabel) Modifier.height(size) else Modifier.size(size))
            .clip(RoundedCornerShape(corner.coerceAtLeast(0.dp)))
            .background(container)
            .selectable(selected = selected, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (showLabel) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 14.dp),
            ) {
                Icon(imageVector = icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
                Text(label, style = MaterialTheme.typography.labelLarge, color = color, maxLines = 1)
            }
        } else {
            Icon(imageVector = icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
        }
        if (dot != null) {
            Box(
                modifier = Modifier
                    .offset(x = 9.dp, y = 9.dp)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(scheme.surfaceContainerHigh)
                    .padding(1.5.dp)
                    .clip(CircleShape)
                    .background(dot),
            )
        }
    }
}

/** One button showing the current ink; opens [InkStylePanel]. */
@Composable
private fun InkStyleButton(
    activeSwatchIndex: Int,
    activeSizeIndex: Int,
    isDark: Boolean,
    size: Dp,
    onSelectSwatch: (Int) -> Unit,
    onSelectSize: (Int) -> Unit,
    menu: ToolbarMenuState,
) {
    val swatch = INK_PALETTE[activeSwatchIndex]
    Box {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = menu::toggle)
                .semantics {
                    contentDescription = "Ink: ${swatch.name}, size ${INK_SIZES[activeSizeIndex].label}"
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .border(2.dp, MaterialTheme.colorScheme.onSurfaceVariant, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                // The dot grows with the stroke size, so the button shows both settings.
                val dotSize by animateDpAsState(listOf(10.dp, 14.dp, 20.dp)[activeSizeIndex])
                Box(
                    modifier = Modifier
                        .size(dotSize)
                        .clip(CircleShape)
                        .background(Color(swatch.argbFor(isLight = !isDark))),
                )
            }
        }
        DropdownMenu(
            expanded = menu.expanded,
            onDismissRequest = menu::dismiss,
            offset = DpOffset(0.dp, 8.dp),
            shape = MaterialTheme.shapes.large,
            properties = PopupProperties(focusable = false),
        ) {
            InkStylePanel(
                activeSwatchIndex = activeSwatchIndex,
                activeSizeIndex = activeSizeIndex,
                isDark = isDark,
                onSelectSwatch = {
                    onSelectSwatch(it)
                    menu.close()
                },
                onSelectSize = onSelectSize,
            )
        }
    }
}

@Composable
fun InkStylePanel(
    activeSwatchIndex: Int,
    activeSizeIndex: Int,
    isDark: Boolean,
    onSelectSwatch: (Int) -> Unit,
    onSelectSize: (Int) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val activeInk = Color(INK_PALETTE[activeSwatchIndex].argbFor(isLight = !isDark))
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Color", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
        INK_PALETTE.indices.chunked(3).forEach { rowIndices ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (index in rowIndices) {
                    val swatch = INK_PALETTE[index]
                    val color = Color(swatch.argbFor(isLight = !isDark))
                    val selected = index == activeSwatchIndex
                    Box(
                        modifier = Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .selectable(
                                selected = selected,
                                role = Role.RadioButton,
                                onClick = { onSelectSwatch(index) },
                            )
                            .semantics { contentDescription = swatch.name },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Box(Modifier.size(52.dp).border(2.5.dp, scheme.onSurface, CircleShape))
                        }
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(color)
                                .border(1.dp, scheme.outline, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = if (color.luminance() > 0.2f) Color.Black else Color.White,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        Text("Thickness", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            INK_SIZES.forEachIndexed { index, preset ->
                val selected = index == activeSizeIndex
                Box(
                    modifier = Modifier
                        .size(width = 56.dp, height = 48.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .background(if (selected) scheme.surfaceContainerHighest else Color.Transparent)
                        .border(
                            width = if (selected) 2.dp else 1.dp,
                            color = if (selected) scheme.onSurface else scheme.outline,
                            shape = MaterialTheme.shapes.medium,
                        )
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelectSize(index) },
                        )
                        .semantics { contentDescription = "Size ${preset.label}" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 28.dp, height = preset.size.dp)
                            .clip(CircleShape)
                            .background(activeInk),
                    )
                }
            }
        }
    }
}

@Composable
fun ToolbarMenuContent(
    paperTemplate: WbPaperTemplate,
    isDark: Boolean,
    isExporting: Boolean,
    canEdit: Boolean,
    canDeletePage: Boolean,
    syncEntries: List<SyncEntry>,
    showStylusControls: Boolean,
    penOnlyMode: Boolean,
    onCyclePaper: () -> Unit,
    onTogglePenOnly: () -> Unit,
    onOpenPenConfig: () -> Unit,
    onExportPdf: (() -> Unit)?,
    onExportPng: (() -> Unit)?,
    onToggleTheme: () -> Unit,
    onRequestDeletePage: () -> Unit,
    onClose: () -> Unit,
) {
    fun closing(action: () -> Unit): () -> Unit = {
        onClose()
        action()
    }

    // Stays open so that repeated taps step through the paper styles.
    if (canEdit) MenuRow(paperTemplate.icon(), "Paper", trailing = paperTemplate.label, onClick = onCyclePaper)
    if (showStylusControls) {
        MenuRow(
            icon = Icons.Rounded.Draw,
            label = "Pen-only drawing",
            trailing = if (penOnlyMode) "On" else "Off",
            onClick = onTogglePenOnly,
        )
        MenuRow(Icons.Rounded.Tune, "Stylus buttons", onClick = closing(onOpenPenConfig))
    }
    if (syncEntries.isNotEmpty()) {
        MenuDivider()
        for (entry in syncEntries) {
            MenuRow(entry.icon, entry.label, trailing = entry.status, onClick = closing(entry.onClick))
        }
    }
    if (canEdit || syncEntries.isNotEmpty()) MenuDivider()
    if (onExportPdf != null) {
        MenuRow(Icons.Rounded.PictureAsPdf, "Export PDF", enabled = !isExporting, onClick = closing(onExportPdf))
    }
    if (onExportPng != null) {
        MenuRow(Icons.Rounded.Image, "Export page as PNG", enabled = !isExporting, onClick = closing(onExportPng))
    }
    MenuRow(
        icon = if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
        label = if (isDark) "Light theme" else "Dark theme",
        onClick = closing(onToggleTheme),
    )
    if (!canEdit) return
    MenuDivider()
    MenuRow(
        icon = Icons.Rounded.DeleteOutline,
        label = "Delete page",
        enabled = canDeletePage,
        destructive = true,
        onClick = closing(onRequestDeletePage),
    )
}

@Composable
private fun MenuDivider() {
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(vertical = 8.dp),
    )
}

@Composable
private fun MenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    trailing: String? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp)) },
        trailingIcon = trailing?.let {
            { Text(it, style = MaterialTheme.typography.labelMedium, maxLines = 1) }
        },
        enabled = enabled,
        colors = if (destructive) {
            MenuDefaults.itemColors(textColor = scheme.error, leadingIconColor = scheme.error)
        } else {
            MenuDefaults.itemColors()
        },
        onClick = onClick,
    )
}

@Composable
fun DeletePageConfirmModal(
    pageNumber: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    InWindowDialog(
        title = "Delete page $pageNumber?",
        confirmLabel = "Delete page",
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    ) {
        Text(
            text = "You can bring it back from \"Deleted pages\" in your notebooks.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
