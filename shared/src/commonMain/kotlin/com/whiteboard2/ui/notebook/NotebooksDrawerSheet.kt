package com.whiteboard2.ui.notebook

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Book
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.NOTEBOOK_ACCENT_COLORS
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.Source
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.common.InWindowBottomSheet
import com.whiteboard2.ui.theme.LocalWhiteboardColors

private sealed interface NamePromptState {
    data object None : NamePromptState
    data object NewNotebook : NamePromptState
    data class NewSection(val notebook: Notebook) : NamePromptState
    data class EditNotebookPath(val notebook: Notebook) : NamePromptState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotebooksDrawerSheet(
    notebooks: List<Notebook>,
    activeNotebookId: String,
    activeSectionId: String,
    syncState: SyncConnectionState,
    onSelectSection: (notebookId: String, sectionId: String) -> Unit,
    onCreateNotebook: (name: String, color: String, workDir: String) -> Unit,
    onSetNotebookPath: (notebookId: String, workDir: String) -> Unit,
    onDeleteNotebook: (notebookId: String) -> Unit,
    onCreateSection: (notebookId: String, name: String) -> Unit,
    onDeleteSection: (notebookId: String, sectionId: String) -> Unit,
    onDismiss: () -> Unit,
    showSourceSwitcher: Boolean = false,
    selectedSource: NotebookSource = NotebookSource.LOCAL,
    onSelectSource: (NotebookSource) -> Unit = {},
    onPickPath: ((currentPath: String, onPicked: (String) -> Unit) -> Unit)? = null,
    readOnly: Boolean = false,
) {
    var promptState by remember { mutableStateOf<NamePromptState>(NamePromptState.None) }
    val extendedColors = LocalWhiteboardColors.current

    Box(modifier = Modifier.fillMaxSize()) {
        InWindowBottomSheet(
            onDismiss = onDismiss,
            maxWidth = 680.dp,
            heightFraction = 0.88f,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "Notebooks",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val totalSections = notebooks.sumOf { it.sections.size }
                        Text(
                            text = "${notebooks.size} notebooks · $totalSections sections",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SyncAuthorityBadge(
                            syncState = syncState,
                            successDot = extendedColors.success,
                            successText = extendedColors.successText,
                            successSoft = extendedColors.successSoft,
                            successBorder = extendedColors.successBorder,
                            warningDot = extendedColors.warning,
                            warningText = extendedColors.warningText,
                            warningSoft = extendedColors.warningSoft,
                            warningBorder = extendedColors.warningBorder,
                            mutedDot = extendedColors.textMuted,
                        )
                    }
                }

                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close notebooks",
                    )
                }
            }

            if (showSourceSwitcher) {
                val sources = NotebookSource.entries
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp)
                        .padding(bottom = 8.dp),
                ) {
                    sources.forEachIndexed { index, source ->
                        SegmentedButton(
                            selected = selectedSource == source,
                            onClick = { onSelectSource(source) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = sources.size,
                            ),
                        ) {
                            Text(source.label)
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 14.dp,
                        bottom = 88.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(
                        items = notebooks,
                        key = { it.id },
                    ) { notebook ->
                        NotebookCard(
                            notebook = notebook,
                            activeNotebookId = activeNotebookId,
                            activeSectionId = activeSectionId,
                            canDeleteNotebook = !readOnly && notebooks.size > 1,
                            readOnly = readOnly,
                            onSelectSection = { sectionId ->
                                onSelectSection(notebook.id, sectionId)
                            },
                            onRequestEditPath = if (readOnly) {
                                null
                            } else {
                                onPickPath?.let {
                                    { promptState = NamePromptState.EditNotebookPath(notebook) }
                                }
                            },
                            onRequestNewSection = {
                                promptState = NamePromptState.NewSection(notebook)
                            },
                            onDeleteNotebook = { onDeleteNotebook(notebook.id) },
                            onDeleteSection = { sectionId ->
                                onDeleteSection(notebook.id, sectionId)
                            },
                        )
                    }
                }

                if (!readOnly) {
                    ExtendedFloatingActionButton(
                        onClick = { promptState = NamePromptState.NewNotebook },
                        icon = {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = null,
                            )
                        },
                        text = { Text("New Notebook") },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(20.dp),
                    )
                }
            }
        }

        when (val prompt = promptState) {
            NamePromptState.None -> Unit
            NamePromptState.NewNotebook -> {
                NamePromptModal(
                    title = "New Notebook",
                    label = "Notebook name",
                    placeholder = "e.g. Linear Algebra",
                    showColorPicker = true,
                    onPickPath = onPickPath,
                    onConfirm = { name, color, workDir ->
                        onCreateNotebook(name, color, workDir)
                        promptState = NamePromptState.None
                    },
                    onDismiss = { promptState = NamePromptState.None },
                )
            }
            is NamePromptState.NewSection -> {
                NamePromptModal(
                    title = "New Section",
                    subtitle = "Inside \"${prompt.notebook.name}\"",
                    label = "Section name",
                    placeholder = "e.g. Lecture 1",
                    showColorPicker = false,
                    onConfirm = { name, _, _ ->
                        onCreateSection(prompt.notebook.id, name)
                        promptState = NamePromptState.None
                    },
                    onDismiss = { promptState = NamePromptState.None },
                )
            }
            is NamePromptState.EditNotebookPath -> {
                NotebookPathModal(
                    notebookName = prompt.notebook.name,
                    initialWorkDir = prompt.notebook.workDir,
                    onPickPath = onPickPath!!,
                    onConfirm = { workDir ->
                        onSetNotebookPath(prompt.notebook.id, workDir)
                        promptState = NamePromptState.None
                    },
                    onDismiss = { promptState = NamePromptState.None },
                )
            }
        }
    }
}

@Composable
private fun SyncAuthorityBadge(
    syncState: SyncConnectionState,
    successDot: Color,
    successText: Color,
    successSoft: Color,
    successBorder: Color,
    warningDot: Color,
    warningText: Color,
    warningSoft: Color,
    warningBorder: Color,
    mutedDot: Color,
) {
    val style = when (syncState) {
        is SyncConnectionState.Connected -> BadgeStyle(
            bg = successSoft,
            border = successBorder,
            dot = successDot,
            text = successText,
            label = if (syncState.peerName.isNotBlank()) "Live · ${syncState.peerName}" else "Sync · Live",
        )
        is SyncConnectionState.Connecting -> BadgeStyle(
            bg = warningSoft,
            border = warningBorder,
            dot = warningDot,
            text = warningText,
            label = "Connecting…",
        )
        is SyncConnectionState.Disconnected -> BadgeStyle(
            bg = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = MaterialTheme.colorScheme.outlineVariant,
            dot = mutedDot,
            text = MaterialTheme.colorScheme.onSurfaceVariant,
            label = "Offline",
        )
    }

    Surface(
        color = style.bg,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, style.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(style.dot),
            )
            Text(
                text = style.label,
                style = MaterialTheme.typography.labelSmall,
                color = style.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class BadgeStyle(
    val bg: Color,
    val border: Color,
    val dot: Color,
    val text: Color,
    val label: String,
)

@Composable
private fun NotebookCard(
    notebook: Notebook,
    activeNotebookId: String,
    activeSectionId: String,
    canDeleteNotebook: Boolean,
    readOnly: Boolean,
    onSelectSection: (sectionId: String) -> Unit,
    onRequestEditPath: (() -> Unit)?,
    onRequestNewSection: () -> Unit,
    onDeleteNotebook: () -> Unit,
    onDeleteSection: (sectionId: String) -> Unit,
) {
    val accentColor = parseHexColor(notebook.color, MaterialTheme.colorScheme.primary)
    val isActiveNotebook = notebook.id == activeNotebookId
    val isNotebookLm = notebook.origin == "notebooklm" || notebook.externalNotebookId.isNotBlank()

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(
            width = if (isActiveNotebook) 1.5.dp else 1.dp,
            color = if (isActiveNotebook) accentColor.copy(alpha = 0.65f) else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
                Icon(
                    imageVector = Icons.Rounded.Book,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = notebook.name,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isNotebookLm) {
                            OriginPillBadge(label = "NotebookLM")
                        }
                    }
                    if (notebook.workDir.isNotBlank()) {
                        Text(
                            text = notebook.workDir,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (onRequestEditPath != null) {
                    IconButton(
                        onClick = onRequestEditPath,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FolderOpen,
                            contentDescription = "Set path for ${notebook.name}",
                            tint = if (notebook.workDir.isNotBlank()) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                if (!readOnly) {
                    IconButton(
                        onClick = onRequestNewSection,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = "New section in ${notebook.name}",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (canDeleteNotebook) {
                    IconButton(
                        onClick = onDeleteNotebook,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "Delete notebook ${notebook.name}",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            if (notebook.sources.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    notebook.sources.forEach { source ->
                        NotebookSourceRow(source = source)
                    }
                }
            }

            if (notebook.sections.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    notebook.sections.forEach { section ->
                        SectionRow(
                            section = section,
                            isSelected = notebook.id == activeNotebookId && section.id == activeSectionId,
                            canDelete = !readOnly && notebook.sections.size > 1,
                            onClick = { onSelectSection(section.id) },
                            onDelete = { onDeleteSection(section.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OriginPillBadge(label: String) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun NotebookSourceRow(source: Source) {
    val isNlm = source.origin == "notebooklm" || source.externalSourceId.isNotBlank()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = if (source.kind == "pdf") Icons.Rounded.PictureAsPdf else Icons.Rounded.Description,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = source.name,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (isNlm) {
            OriginPillBadge(label = "NLM")
        }
    }
}

@Composable
private fun SectionRow(
    section: SectionMeta,
    isSelected: Boolean,
    canDelete: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val bgColor = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }
    val borderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    }

    Surface(
        color = bgColor,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Description,
                contentDescription = null,
                tint = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = section.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val pageLabel = if (section.pageCount == 1) "1 page" else "${section.pageCount} pages"
                Text(
                    text = pageLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (canDelete) {
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Delete section ${section.name}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun NamePromptModal(
    title: String,
    label: String,
    placeholder: String,
    showColorPicker: Boolean,
    onPickPath: ((currentPath: String, onPicked: (String) -> Unit) -> Unit)? = null,
    subtitle: String? = null,
    onConfirm: (name: String, color: String, workDir: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var nameText by remember { mutableStateOf("") }
    var workDirText by remember { mutableStateOf("") }
    var selectedColor by remember { mutableStateOf(DEFAULT_NOTEBOOK_COLOR) }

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
                .widthIn(max = 440.dp)
                .fillMaxWidth()
                .imePadding()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedTextField(
                    value = nameText,
                    onValueChange = { nameText = it },
                    label = { Text(label) },
                    placeholder = { Text(placeholder) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (onPickPath != null) {
                    WorkDirField(
                        value = workDirText,
                        onValueChange = { workDirText = it },
                        onBrowse = { onPickPath(workDirText) { workDirText = it } },
                    )
                }

                if (showColorPicker) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        NOTEBOOK_ACCENT_COLORS.forEach { hex ->
                            val swatchColor = parseHexColor(hex, MaterialTheme.colorScheme.primary)
                            val selected = hex.equals(selectedColor, ignoreCase = true)
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(swatchColor)
                                    .border(
                                        width = if (selected) 2.5.dp else 1.dp,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.outline
                                        },
                                        shape = CircleShape,
                                    )
                                    .clickable { selectedColor = hex },
                            )
                        }
                    }
                }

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
                        onClick = { onConfirm(nameText.trim(), selectedColor, workDirText.trim()) },
                        enabled = nameText.trim().isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Create")
                    }
                }
            }
        }
    }
}

@Composable
private fun NotebookPathModal(
    notebookName: String,
    initialWorkDir: String,
    onPickPath: (currentPath: String, onPicked: (String) -> Unit) -> Unit,
    onConfirm: (workDir: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var workDirText by remember(initialWorkDir) { mutableStateOf(initialWorkDir) }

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
                .widthIn(max = 440.dp)
                .fillMaxWidth()
                .imePadding()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Notebook Path",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = notebookName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                WorkDirField(
                    value = workDirText,
                    onValueChange = { workDirText = it },
                    onBrowse = { onPickPath(workDirText) { workDirText = it } },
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
                        onClick = { onConfirm(workDirText.trim()) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Save")
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkDirField(
    value: String,
    onValueChange: (String) -> Unit,
    onBrowse: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                label = { Text("Path (optional)") },
                placeholder = { Text("/home/carlesoctav/personal/myproject") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = onBrowse,
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                modifier = Modifier.padding(top = 6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.FolderOpen,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text("Browse")
            }
        }
        Text(
            text = "Qalc saves to <path>/wb2/qalc/<page>.qalc",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    }
}

private fun parseHexColor(hex: String, fallback: Color): Color {
    val clean = hex.trim().removePrefix("#")
    val rgb = clean.toIntOrNull(16) ?: return fallback
    return when (clean.length) {
        6 -> Color((0xFF000000L or rgb.toLong()).toInt())
        8 -> Color(rgb)
        else -> fallback
    }
}
