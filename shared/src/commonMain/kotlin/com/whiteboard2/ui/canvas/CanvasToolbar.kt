package com.whiteboard2.ui.canvas

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Draw
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FormatAlignJustify
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whiteboard2.model.INK_PALETTE
import com.whiteboard2.model.INK_SIZES
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.icons.SyncIcons
import com.whiteboard2.ui.theme.LocalWhiteboardColors

fun WbPaperTemplate.icon(): ImageVector = when (this) {
    WbPaperTemplate.DOTS -> Icons.Rounded.BlurOn
    WbPaperTemplate.GRID -> Icons.Rounded.GridOn
    WbPaperTemplate.RULED -> Icons.Rounded.FormatAlignJustify
    WbPaperTemplate.AXES -> Icons.Rounded.ShowChart
    WbPaperTemplate.BLANK -> Icons.Rounded.CheckBoxOutlineBlank
}

@Composable
fun CanvasToolbar(
    notebookSectionLabel: String,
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
    onCycleSize: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onCyclePaper: () -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit,
    onAddPage: () -> Unit,
    onRequestDeletePage: () -> Unit,
    onExportPdf: () -> Unit,
    onOpenMirror: () -> Unit,
    onOpenInternetSync: () -> Unit,
    onToggleTheme: () -> Unit,
    modifier: Modifier = Modifier,
    internetSyncPaired: Boolean = false,
    internetSyncConnected: Boolean = false,
    internetSyncHasConflict: Boolean = false,
    onExportPng: (() -> Unit)? = null,
    showStylusControls: Boolean = false,
    penOnlyMode: Boolean = false,
    onTogglePenOnly: () -> Unit = {},
    onOpenPenConfig: () -> Unit = {},
) {
    val extended = LocalWhiteboardColors.current
    val toolToggleColors = IconButtonDefaults.filledIconToggleButtonColors(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
        checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
        checkedContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    )

    AnimatedVisibility(
        visible = isVisible,
        enter = fadeIn() + expandVertically(expandFrom = Alignment.Top),
        exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Top),
        modifier = modifier,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            tonalElevation = 2.dp,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier
                        .heightIn(min = 44.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenNotebooks),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                            contentDescription = "Notebooks",
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = notebookSectionLabel,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 220.dp),
                        )
                        Icon(
                            imageVector = Icons.Rounded.UnfoldMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                OutlinedButton(
                    onClick = onExportPdf,
                    enabled = !isExporting,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.heightIn(min = 42.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PictureAsPdf,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("PDF")
                }

                VerticalDivider(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .height(24.dp),
                )

                FilledIconToggleButton(
                    checked = activeTool == WbTool.PEN,
                    onCheckedChange = { onSelectTool(WbTool.PEN) },
                    colors = toolToggleColors,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Pen",
                        modifier = Modifier.size(20.dp),
                    )
                }
                FilledIconToggleButton(
                    checked = activeTool == WbTool.HIGHLIGHTER,
                    onCheckedChange = { onSelectTool(WbTool.HIGHLIGHTER) },
                    colors = toolToggleColors,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.BorderColor,
                        contentDescription = "Highlighter",
                        modifier = Modifier.size(20.dp),
                    )
                }
                FilledIconToggleButton(
                    checked = activeTool == WbTool.ERASER,
                    onCheckedChange = { onSelectTool(WbTool.ERASER) },
                    colors = toolToggleColors,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoFixOff,
                        contentDescription = "Eraser",
                        modifier = Modifier.size(20.dp),
                    )
                }

                VerticalDivider(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .height(24.dp),
                )

                INK_PALETTE.forEachIndexed { idx, swatch ->
                    val dotColor = Color(swatch.argbFor(isLight = !isDark))
                    val selected = idx == activeSwatchIndex
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .clickable { onSelectSwatch(idx) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (selected) 26.dp else 22.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                                .border(
                                    width = if (selected) 2.5.dp else 1.dp,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    shape = CircleShape,
                                ),
                        )
                    }
                }

                val sizeLabel = INK_SIZES[activeSizeIndex].label
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .size(width = 44.dp, height = 38.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onCycleSize),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = sizeLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                VerticalDivider(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .height(24.dp),
                )

                IconButton(
                    onClick = onUndo,
                    enabled = canUndo,
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Undo,
                        contentDescription = "Undo",
                        modifier = Modifier.size(20.dp),
                    )
                }
                IconButton(
                    onClick = onRedo,
                    enabled = canRedo,
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Redo,
                        contentDescription = "Redo",
                        modifier = Modifier.size(20.dp),
                    )
                }

                IconButton(
                    onClick = onCyclePaper,
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        imageVector = paperTemplate.icon(),
                        contentDescription = "Paper: ${paperTemplate.label}",
                        modifier = Modifier.size(20.dp),
                    )
                }

                VerticalDivider(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .height(24.dp),
                )

                IconButton(
                    onClick = onPrevPage,
                    enabled = activePageIndex > 0,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronLeft,
                        contentDescription = "Previous page",
                        modifier = Modifier.size(18.dp),
                    )
                }

                Text(
                    text = "${activePageIndex + 1}/$pageCount",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )

                IconButton(
                    onClick = onNextPage,
                    enabled = activePageIndex < pageCount - 1,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = "Next page",
                        modifier = Modifier.size(18.dp),
                    )
                }

                IconButton(
                    onClick = onAddPage,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "Add page",
                        modifier = Modifier.size(18.dp),
                    )
                }

                IconButton(
                    onClick = onRequestDeletePage,
                    enabled = pageCount > 1,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Remove,
                        contentDescription = "Delete page",
                        modifier = Modifier.size(18.dp),
                    )
                }

                if (showStylusControls) {
                    VerticalDivider(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .height(24.dp),
                    )

                    FilledIconToggleButton(
                        checked = penOnlyMode,
                        onCheckedChange = { onTogglePenOnly() },
                        colors = toolToggleColors,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Draw,
                            contentDescription = if (penOnlyMode) "Pen-only mode on" else "Pen-only mode off",
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    IconButton(
                        onClick = onOpenPenConfig,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = "Stylus button settings",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                VerticalDivider(
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .height(24.dp),
                )

                if (onExportPng != null) {
                    OutlinedButton(
                        onClick = onExportPng,
                        enabled = !isExporting,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.heightIn(min = 42.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Image,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("PNG")
                    }
                }

                // Tool 1: Mirror to Desktop (LAN / USB)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .heightIn(min = 42.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenMirror),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val mirrorDotColor = when (syncState) {
                            is SyncConnectionState.Connected -> extended.success
                            is SyncConnectionState.Connecting -> extended.warning
                            is SyncConnectionState.Disconnected -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        }
                        Icon(
                            imageVector = SyncIcons.MirrorToDesktop,
                            contentDescription = "Mirror to Desktop",
                            tint = if (syncState is SyncConnectionState.Connected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.size(18.dp),
                        )
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(mirrorDotColor),
                        )
                    }
                }

                // Tool 2: Internet Sync (Self-Hosted)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (internetSyncHasConflict) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                    modifier = Modifier
                        .heightIn(min = 42.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenInternetSync),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val cloudIcon = when {
                            internetSyncHasConflict -> Icons.Rounded.CloudOff
                            internetSyncConnected -> Icons.Rounded.CloudDone
                            internetSyncPaired -> Icons.Rounded.CloudSync
                            else -> Icons.Rounded.CloudSync
                        }
                        val cloudTint = when {
                            internetSyncHasConflict -> MaterialTheme.colorScheme.error
                            internetSyncConnected -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                        val cloudDotColor = when {
                            internetSyncHasConflict -> MaterialTheme.colorScheme.error
                            internetSyncConnected -> extended.success
                            internetSyncPaired -> extended.warning
                            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        }
                        Icon(
                            imageVector = cloudIcon,
                            contentDescription = "Internet Sync",
                            tint = cloudTint,
                            modifier = Modifier.size(18.dp),
                        )
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(cloudDotColor),
                        )
                    }
                }

                IconButton(
                    onClick = onToggleTheme,
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        imageVector = if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        contentDescription = if (isDark) "Switch to light theme" else "Switch to dark theme",
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun DeletePageConfirmModal(
    pageNumber: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.56f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .padding(24.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "Delete page $pageNumber?",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "This permanently removes all ink strokes on page $pageNumber.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Cancel")
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = onConfirm,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Delete Page")
                    }
                }
            }
        }
    }
}
