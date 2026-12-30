package com.whiteboard2.app.ui.pdf

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Toc
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whiteboard2.model.Source
import kotlin.math.roundToInt

internal fun stripPdfExtension(name: String): String =
    if (name.endsWith(".pdf", ignoreCase = true)) name.dropLast(4) else name

@Composable
internal fun PdfTopBar(
    title: String,
    pdfPosition: Int,
    pdfCount: Int,
    colorMode: PdfColorMode,
    stackOpen: Boolean,
    onClose: () -> Unit,
    onToggleStack: () -> Unit,
    onOpenContents: () -> Unit,
    onCrop: () -> Unit,
    onOpenColorMenu: () -> Unit,
    onSelectColorMode: (PdfColorMode) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(color = scheme.surfaceContainer, contentColor = scheme.onSurface) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .heightIn(min = 64.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to canvas")
            }
            Box(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Surface(
                    onClick = onToggleStack,
                    color = if (stackOpen) scheme.surfaceContainerHighest else Color.Transparent,
                    contentColor = scheme.onSurface,
                    shape = CircleShape,
                ) {
                    Row(
                        modifier = Modifier.heightIn(min = 48.dp).padding(start = 16.dp, end = 12.dp),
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
                        if (pdfCount > 1) {
                            Text(
                                text = "$pdfPosition of $pdfCount",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        Icon(
                            imageVector = if (stackOpen) {
                                Icons.Rounded.KeyboardArrowUp
                            } else {
                                Icons.Rounded.KeyboardArrowDown
                            },
                            contentDescription = "Switch source",
                            tint = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
            IconButton(onClick = onOpenContents) {
                Icon(Icons.AutoMirrored.Rounded.Toc, contentDescription = "Table of contents")
            }
            IconButton(onClick = onCrop) {
                Icon(Icons.Rounded.Crop, contentDescription = "Crop to canvas")
            }
            Box {
                var expanded by remember { mutableStateOf(false) }
                IconButton(
                    onClick = {
                        onOpenColorMenu()
                        expanded = true
                    },
                ) {
                    Icon(Icons.Rounded.Brightness6, contentDescription = "Page color: ${colorMode.label}")
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    shape = MaterialTheme.shapes.medium,
                ) {
                    for (mode in PdfColorMode.entries) {
                        DropdownMenuItem(
                            text = { Text(mode.label) },
                            leadingIcon = {
                                Box(
                                    Modifier
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(mode.bgColor)
                                        .border(1.dp, scheme.outline, CircleShape),
                                )
                            },
                            trailingIcon = if (colorMode == mode) {
                                { Icon(Icons.Rounded.Check, contentDescription = "Selected") }
                            } else {
                                null
                            },
                            onClick = {
                                onSelectColorMode(mode)
                                expanded = false
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Shows the zoom level; tapping it locks the zoom so sideways swipes only turn pages. */
@Composable
internal fun PdfZoomPill(percent: Int, locked: Boolean, onToggleLock: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onToggleLock,
        color = if (locked) scheme.primaryContainer else scheme.surfaceContainerHigh,
        contentColor = if (locked) scheme.onPrimaryContainer else scheme.onSurface,
        shape = CircleShape,
        shadowElevation = 3.dp,
    ) {
        Row(
            modifier = Modifier.heightIn(min = 48.dp).padding(start = 16.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (locked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = if (locked) "$percent% · Locked" else "$percent% · Tap to lock",
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
internal fun PdfPageBar(
    pageIndex: Int,
    pageCount: Int,
    onGoToPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
    canGoBack: Boolean = pageIndex > 0,
    canGoOn: Boolean = pageIndex < pageCount - 1,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = CircleShape,
        shadowElevation = 3.dp,
        modifier = modifier
            .navigationBarsPadding()
            .padding(16.dp)
            .widthIn(max = 640.dp),
    ) {
        Row(
            modifier = Modifier.heightIn(min = 56.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { onGoToPage(pageIndex - 1) }, enabled = canGoBack) {
                Icon(Icons.Rounded.ChevronLeft, contentDescription = "Previous page")
            }
            Text(
                text = "${pageIndex + 1} / $pageCount",
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
            )
            if (pageCount > 1) {
                Slider(
                    value = pageIndex.toFloat(),
                    onValueChange = { target ->
                        val index = target.roundToInt().coerceIn(0, pageCount - 1)
                        if (index != pageIndex) onGoToPage(index)
                    },
                    valueRange = 0f..(pageCount - 1).toFloat(),
                    modifier = Modifier.weight(1f).padding(horizontal = 16.dp),
                )
            }
            IconButton(onClick = { onGoToPage(pageIndex + 1) }, enabled = canGoOn) {
                Icon(Icons.Rounded.ChevronRight, contentDescription = "Next page")
            }
        }
    }
}

@Composable
internal fun PdfStackPopover(
    pdfs: List<Source>,
    activePdfSha256: String,
    isImporting: Boolean,
    onSelectPdf: (String) -> Unit,
    onRemovePdf: (String) -> Unit,
    onAddPdf: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.scrim.copy(alpha = 0.4f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onDismiss,
            ),
    ) {
        Surface(
            color = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
            shape = MaterialTheme.shapes.extraLarge,
            shadowElevation = 3.dp,
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(top = 72.dp, start = 16.dp, end = 16.dp)
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                ),
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Sources in this notebook",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(onClick = onAddPdf, enabled = !isImporting) {
                        if (isImporting) {
                            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        } else {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(8.dp))
                        Text("Add")
                    }
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(items = pdfs, key = { it.sha256 }) { pdf ->
                        PdfStackRow(
                            pdf = pdf,
                            active = pdf.sha256 == activePdfSha256,
                            onClick = { onSelectPdf(pdf.sha256) },
                            onRemove = { onRemovePdf(pdf.sha256) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfStackRow(pdf: Source, active: Boolean, onClick: () -> Unit, onRemove: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val totalPages = pdf.pageCount.coerceAtLeast(1)
    val currentPage = (pdf.lastPage + 1).coerceIn(1, totalPages)
    val content = if (active) scheme.onPrimaryContainer else scheme.onSurface
    Surface(
        onClick = onClick,
        color = if (active) scheme.primaryContainer else Color.Transparent,
        contentColor = content,
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Rounded.PictureAsPdf, contentDescription = null)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stripPdfExtension(pdf.name.ifBlank { pdf.sha256.take(8) }),
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text("Page $currentPage of $totalPages", style = MaterialTheme.typography.bodySmall)
                LinearProgressIndicator(
                    progress = { currentPage.toFloat() / totalPages },
                    color = if (active) content else scheme.primary,
                    trackColor = content.copy(alpha = 0.2f),
                    drawStopIndicator = {},
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            IconButton(onClick = onRemove) {
                Icon(Icons.Rounded.Close, contentDescription = "Remove ${pdf.name}")
            }
        }
    }
}

@Composable
internal fun PdfTocRow(
    node: TocNode,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSelectPage: (Int) -> Unit,
) {
    val hasChildren = node.children.isNotEmpty()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = (node.depth * 24).dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable {
                if (hasChildren) onToggle() else if (node.pageIndex >= 0) onSelectPage(node.pageIndex)
            }
            .heightIn(min = 56.dp)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = node.title,
            style = if (node.depth == 0) {
                MaterialTheme.typography.titleSmall
            } else {
                MaterialTheme.typography.bodyMedium
            },
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp),
        )
        if (hasChildren) {
            Icon(
                imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (node.pageIndex >= 0) {
            Box(
                modifier = Modifier
                    .size(56.dp, 48.dp)
                    .clip(CircleShape)
                    .clickable(onClickLabel = "Go to page") { onSelectPage(node.pageIndex) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "${node.pageIndex + 1}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
