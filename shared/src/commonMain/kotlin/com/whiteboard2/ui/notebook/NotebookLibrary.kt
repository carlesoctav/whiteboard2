package com.whiteboard2.ui.notebook

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.RestoreFromTrash
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.whiteboard2.model.DEFAULT_NOTEBOOK_COLOR
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.NOTEBOOK_ACCENT_COLORS
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.ProblemStatus
import com.whiteboard2.model.Source
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.common.InWindowDialog
import com.whiteboard2.ui.common.PlatformBackHandler
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import kotlinx.coroutines.launch

private val TwoPaneMinWidth = 720.dp
private val NotebookPaneWidth = 320.dp
private val CardGap = 12.dp

private sealed interface LibraryDialog {
    data object NewNotebook : LibraryDialog
    data class NewNote(val notebook: Notebook) : LibraryDialog
    data class RenameNotebook(val notebook: Notebook) : LibraryDialog
    data class RenameNote(val notebook: Notebook, val note: NoteMeta) : LibraryDialog
    data class EditPath(val notebook: Notebook) : LibraryDialog
    data class DeleteNotebook(val notebook: Notebook) : LibraryDialog
    data class DeleteNote(val notebook: Notebook, val note: NoteMeta) : LibraryDialog
    data class RemoveSource(val notebook: Notebook, val source: Source) : LibraryDialog
}

internal data class MenuAction(
    val label: String,
    val icon: ImageVector,
    val destructive: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * Full-screen notebook browser. Wide windows show notebooks beside the notes, problems and sources of
 * the one being browsed; narrow windows show one pane at a time. Browsing never changes what is open:
 * that happens only when a note or a problem is tapped.
 */
@Composable
fun NotebookLibrary(
    notebooks: List<Notebook>,
    activeNotebookId: String,
    activeNoteId: String,
    activeProblemId: String?,
    syncState: SyncConnectionState,
    onSelectNote: (notebookId: String, noteId: String) -> Unit,
    onSelectProblem: (notebookId: String, problem: ItemMeta) -> Unit,
    onCreateNotebook: (name: String, color: String, workDir: String) -> Unit,
    onSetNotebookPath: (notebookId: String, workDir: String) -> Unit,
    onDeleteNotebook: (notebookId: String) -> Unit,
    onCreateNote: (notebookId: String, name: String, type: NoteType) -> Unit,
    onDeleteNote: (notebookId: String, noteId: String) -> Unit,
    onDismiss: () -> Unit,
    onRenameNotebook: ((notebookId: String, name: String) -> Unit)? = null,
    onRenameNote: ((notebookId: String, noteId: String, name: String) -> Unit)? = null,
    onShowDeletedPages: ((docId: String, title: String) -> Unit)? = null,
    onAddSource: ((notebookId: String) -> Unit)? = null,
    onOpenSource: ((notebookId: String, sourceSha256: String) -> Unit)? = null,
    onRemoveSource: ((notebookId: String, sourceSha256: String) -> Unit)? = null,
    isImportingSource: Boolean = false,
    showSourceSwitcher: Boolean = false,
    selectedSource: NotebookSource = NotebookSource.LOCAL,
    onSelectSource: (NotebookSource) -> Unit = {},
    onPickPath: ((currentPath: String, onPicked: (String) -> Unit) -> Unit)? = null,
    readOnly: Boolean = false,
) {
    var dialog by remember { mutableStateOf<LibraryDialog?>(null) }
    // Null means "nothing picked yet": the wide layout then shows the open notebook.
    var browsedId by remember(selectedSource) { mutableStateOf<String?>(null) }

    PlatformBackHandler(onBack = onDismiss)

    Surface(
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxSize()
            // Keep taps on empty space away from the canvas underneath.
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = {}),
    ) {
        BoxWithConstraints(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            val twoPane = maxWidth >= TwoPaneMinWidth
            val browsed = notebooks.firstOrNull { it.id == browsedId }
                ?: if (twoPane) {
                    notebooks.firstOrNull { it.id == activeNotebookId } ?: notebooks.firstOrNull()
                } else {
                    null
                }
            val showingDetailOnly = !twoPane && browsed != null
            PlatformBackHandler(enabled = showingDetailOnly) { browsedId = null }

            Column(Modifier.fillMaxSize()) {
                LibraryTopBar(
                    syncState = syncState,
                    showLabels = twoPane,
                    canCreate = !readOnly,
                    onBack = if (showingDetailOnly) ({ browsedId = null }) else onDismiss,
                    onNewNotebook = { dialog = LibraryDialog.NewNotebook },
                )
                if (showSourceSwitcher) {
                    SourceSwitcher(selectedSource, onSelectSource)
                }

                val list: @Composable (Modifier) -> Unit = { modifier ->
                    NotebookList(
                        notebooks = notebooks,
                        selectedId = browsed?.id,
                        openId = activeNotebookId,
                        onSelect = { browsedId = it },
                        modifier = modifier,
                    )
                }
                val detail: @Composable (Notebook, Modifier) -> Unit = { notebook, modifier ->
                    val actions = if (readOnly) {
                        emptyList()
                    } else {
                        buildList {
                            if (onRenameNotebook != null) {
                                add(
                                    MenuAction("Rename", Icons.Rounded.DriveFileRenameOutline) {
                                        dialog = LibraryDialog.RenameNotebook(notebook)
                                    },
                                )
                            }
                            if (onPickPath != null) {
                                add(
                                    MenuAction("Set folder", Icons.Rounded.FolderOpen) {
                                        dialog = LibraryDialog.EditPath(notebook)
                                    },
                                )
                            }
                            add(
                                MenuAction("Delete notebook", Icons.Rounded.DeleteOutline, destructive = true) {
                                    dialog = LibraryDialog.DeleteNotebook(notebook)
                                },
                            )
                        }
                    }
                    NotebookDetail(
                        notebook = notebook,
                        openNoteId = activeNoteId.takeIf { notebook.id == activeNotebookId && activeProblemId == null },
                        openProblemId = activeProblemId,
                        readOnly = readOnly,
                        notebookActions = actions,
                        onOpenNote = { onSelectNote(notebook.id, it) },
                        onOpenProblem = { onSelectProblem(notebook.id, it) },
                        onNewNote = { dialog = LibraryDialog.NewNote(notebook) },
                        onRenameNote = if (onRenameNote != null) {
                            { dialog = LibraryDialog.RenameNote(notebook, it) }
                        } else {
                            null
                        },
                        onDeleteNote = { dialog = LibraryDialog.DeleteNote(notebook, it) },
                        onShowDeletedPages = if (readOnly) null else onShowDeletedPages,
                        isImportingSource = isImportingSource,
                        onAddSource = if (readOnly) null else onAddSource?.let { add -> { add(notebook.id) } },
                        onOpenSource = onOpenSource?.let { open -> { open(notebook.id, it.sha256) } },
                        onRemoveSource = if (readOnly || onRemoveSource == null) {
                            null
                        } else {
                            { dialog = LibraryDialog.RemoveSource(notebook, it) }
                        },
                        shape = if (twoPane) MaterialTheme.shapes.extraLarge else RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                        modifier = modifier,
                    )
                }

                if (twoPane) {
                    Row(Modifier.weight(1f).fillMaxWidth()) {
                        list(Modifier.width(NotebookPaneWidth).fillMaxHeight())
                        if (browsed != null) {
                            detail(
                                browsed,
                                Modifier.weight(1f).fillMaxHeight().padding(end = 16.dp, bottom = 16.dp),
                            )
                        }
                    }
                } else if (browsed != null) {
                    detail(browsed, Modifier.weight(1f).fillMaxWidth())
                } else {
                    list(Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
    }

    val close = { dialog = null }
    when (val current = dialog) {
        null -> Unit
        LibraryDialog.NewNotebook -> NewNotebookDialog(
            onPickPath = onPickPath,
            onConfirm = { name, color, workDir ->
                onCreateNotebook(name, color, workDir)
                browsedId = null
                close()
            },
            onDismiss = close,
        )
        is LibraryDialog.NewNote -> NewNoteDialog(
            onConfirm = { name, type ->
                onCreateNote(current.notebook.id, name, type)
                close()
            },
            onDismiss = close,
        )
        is LibraryDialog.RenameNotebook -> NameDialog(
            title = "Rename notebook",
            label = "Notebook name",
            confirmLabel = "Rename",
            initialName = current.notebook.name,
            onConfirm = {
                onRenameNotebook?.invoke(current.notebook.id, it)
                close()
            },
            onDismiss = close,
        )
        is LibraryDialog.RenameNote -> NameDialog(
            title = "Rename note",
            label = "Note name",
            confirmLabel = "Rename",
            initialName = current.note.name,
            onConfirm = {
                onRenameNote?.invoke(current.notebook.id, current.note.id, it)
                close()
            },
            onDismiss = close,
        )
        is LibraryDialog.EditPath -> PathDialog(
            notebook = current.notebook,
            onPickPath = onPickPath!!,
            onConfirm = {
                onSetNotebookPath(current.notebook.id, it)
                close()
            },
            onDismiss = close,
        )
        is LibraryDialog.DeleteNotebook -> DeleteNotebookDialog(
            notebook = current.notebook,
            onConfirm = {
                onDeleteNotebook(current.notebook.id)
                browsedId = null
                close()
            },
            onDismiss = close,
        )
        is LibraryDialog.DeleteNote -> InWindowDialog(
            title = "Delete \"${current.note.name}\"?",
            confirmLabel = "Delete note",
            destructive = true,
            onConfirm = {
                onDeleteNote(current.notebook.id, current.note.id)
                close()
            },
            onDismiss = close,
        ) {
            SupportingText(
                "This permanently deletes the note and its ${countLabel(current.note.pageCount, "page")}, with everything you wrote there. " +
                    "You can't undo this." + if (current.note.items.any { it.type == ItemType.PROBLEM }) {
                        " Its problems, with your work on them, stay in the notebook."
                    } else {
                        ""
                    },
            )
        }
        is LibraryDialog.RemoveSource -> InWindowDialog(
            title = "Remove \"${current.source.name}\"?",
            confirmLabel = "Remove source",
            destructive = true,
            onConfirm = {
                onRemoveSource?.invoke(current.notebook.id, current.source.sha256)
                close()
            },
            onDismiss = close,
        ) {
            SupportingText("This removes the source from ${current.notebook.name}. Your notes stay.")
        }
    }
}

@Composable
private fun LibraryTopBar(
    syncState: SyncConnectionState,
    showLabels: Boolean,
    canCreate: Boolean,
    onBack: () -> Unit,
    onNewNotebook: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 8.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
        }
        Text("Notebooks", style = MaterialTheme.typography.headlineSmall, maxLines = 1)
        Spacer(Modifier.width(4.dp))
        SyncStatus(syncState, Modifier.weight(1f))
        if (canCreate) {
            Button(onClick = onNewNotebook) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (showLabels) "New notebook" else "New")
            }
        }
    }
}

@Composable
private fun SyncStatus(syncState: SyncConnectionState, modifier: Modifier = Modifier) {
    val extended = LocalWhiteboardColors.current
    val (dot, label) = when (syncState) {
        is SyncConnectionState.Connected ->
            extended.success to syncState.peerName.ifBlank { "Connected" }
        is SyncConnectionState.Connecting -> extended.warning to "Connecting"
        is SyncConnectionState.Disconnected -> return Spacer(modifier)
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourceSwitcher(selected: NotebookSource, onSelect: (NotebookSource) -> Unit) {
    val sources = NotebookSource.entries
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).widthIn(max = 288.dp).fillMaxWidth(),
    ) {
        sources.forEachIndexed { index, source ->
            SegmentedButton(
                selected = selected == source,
                onClick = { onSelect(source) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = sources.size),
            ) {
                Text(source.label)
            }
        }
    }
}

@Composable
private fun NotebookList(
    notebooks: List<Notebook>,
    selectedId: String?,
    openId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(items = notebooks, key = { it.id }) { notebook ->
            val selected = notebook.id == selectedId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .background(
                        if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent,
                    )
                    .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(notebook.id) })
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                NotebookCover(notebook, size = 48.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        text = notebook.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SupportingText(notebookSummary(notebook), maxLines = 1)
                }
                if (notebook.id == openId) OpenLabel()
            }
        }
    }
}

@Composable
private fun NotebookCover(notebook: Notebook, size: Dp) {
    val color = parseHexColor(notebook.color, MaterialTheme.colorScheme.primary)
    Box(
        modifier = Modifier.size(size).clip(MaterialTheme.shapes.medium).background(color),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.MenuBook,
            contentDescription = null,
            tint = contentColorOn(color),
            modifier = Modifier.size(size / 2),
        )
    }
}

@Composable
private fun OpenLabel() = SmallLabel(
    text = "Open",
    color = MaterialTheme.colorScheme.primaryContainer,
    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
)

@Composable
private fun TagLabel(text: String) = SmallLabel(
    text = text,
    color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
)

@Composable
private fun SmallLabel(text: String, color: Color, contentColor: Color) {
    Surface(color = color, contentColor = contentColor, shape = CircleShape) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun NotebookDetail(
    notebook: Notebook,
    openNoteId: String?,
    openProblemId: String?,
    readOnly: Boolean,
    notebookActions: List<MenuAction>,
    onOpenNote: (String) -> Unit,
    onOpenProblem: (ItemMeta) -> Unit,
    onNewNote: () -> Unit,
    onRenameNote: ((NoteMeta) -> Unit)?,
    onDeleteNote: (NoteMeta) -> Unit,
    onShowDeletedPages: ((docId: String, title: String) -> Unit)?,
    isImportingSource: Boolean,
    onAddSource: (() -> Unit)?,
    onOpenSource: ((Source) -> Unit)?,
    onRemoveSource: ((Source) -> Unit)?,
    shape: Shape = MaterialTheme.shapes.extraLarge,
    modifier: Modifier = Modifier,
) {
    val problems = notebook.problems
    val showSources = notebook.sources.isNotEmpty() || onAddSource != null
    val gridState = key(notebook.id) { rememberLazyGridState() }
    val scope = rememberCoroutineScope()

    fun deletedPagesAction(docId: String, title: String): MenuAction? = onShowDeletedPages?.let { show ->
        MenuAction("Deleted pages", Icons.Rounded.RestoreFromTrash) { show(docId, title) }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = shape,
        modifier = modifier,
    ) {
        Column(Modifier.padding(top = 20.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NotebookCover(notebook, size = 56.dp)
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(
                        text = notebook.name,
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SupportingText(
                        text = notebook.workDir.ifBlank { notebookSummary(notebook) },
                        maxLines = 1,
                    )
                }
                if (isNotebookLm(notebook)) NotebookLmChip()
                OverflowMenu("Options for ${notebook.name}", notebookActions)
            }

            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Adaptive(minSize = 200.dp),
                contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(CardGap),
                modifier = Modifier.fillMaxSize(),
            ) {
                gridHeader("Notes")
                items(items = notebook.notes, key = { "note-${it.id}" }) { note ->
                    val isOpen = note.id == openNoteId
                    LibraryCard(
                        icon = Icons.Rounded.Description,
                        tag = note.type.label.takeIf { note.type != NoteType.NOTE },
                        title = note.name,
                        subtitle = noteSummary(note, isOpen),
                        highlighted = isOpen,
                        menuLabel = "Options for ${note.name}",
                        actions = if (readOnly) {
                            emptyList()
                        } else {
                            listOfNotNull(
                                onRenameNote?.let { rename ->
                                    MenuAction("Rename", Icons.Rounded.DriveFileRenameOutline) { rename(note) }
                                },
                                deletedPagesAction(note.id, note.name),
                                if (notebook.notes.size > 1) {
                                    MenuAction("Delete note", Icons.Rounded.DeleteOutline, destructive = true) {
                                        onDeleteNote(note)
                                    }
                                } else {
                                    null
                                },
                            )
                        },
                        onClick = { onOpenNote(note.id) },
                    )
                }
                if (!readOnly) {
                    item(key = "add-note") { AddCard("New note", onClick = onNewNote) }
                }

                val solved = problems.count { it.status == ProblemStatus.SOLVED }
                gridHeader(
                    text = "Problems",
                    detail = if (problems.isEmpty()) "" else "$solved of ${problems.size} solved",
                    // The list can be long, and the sources come after it.
                    action = if (showSources && problems.size > LONG_PROBLEM_LIST) "Go to sources" else null,
                    onAction = { scope.launch { gridState.scrollToItem(gridState.layoutInfo.totalItemsCount - 1) } },
                )
                problemRows(
                    notebook = notebook,
                    openProblemId = openProblemId,
                    actions = { listOfNotNull(deletedPagesAction(it.id, it.title)) },
                    onOpen = onOpenProblem,
                )

                if (showSources) {
                    gridHeader("Sources")
                    items(items = notebook.sources, key = { "source-${it.sha256}" }) { source ->
                        LibraryCard(
                            icon = if (source.kind == "pdf") Icons.Rounded.PictureAsPdf else Icons.Rounded.Description,
                            title = source.name.removeSuffix(".pdf"),
                            subtitle = sourceSummary(source),
                            menuLabel = "Options for ${source.name}",
                            actions = if (onRemoveSource == null) {
                                emptyList()
                            } else {
                                listOf(
                                    MenuAction("Remove source", Icons.Rounded.DeleteOutline, destructive = true) {
                                        onRemoveSource(source)
                                    },
                                )
                            },
                            onClick = if (onOpenSource != null && source.kind == "pdf") {
                                { onOpenSource(source) }
                            } else {
                                null
                            },
                        )
                    }
                    if (onAddSource != null) {
                        item(key = "add-source") {
                            AddCard("Add source", onClick = onAddSource, busy = isImportingSource)
                        }
                    }
                }
            }
        }
    }
}

private fun LazyGridScope.gridHeader(
    text: String,
    detail: String = "",
    action: String? = null,
    onAction: () -> Unit = {},
) {
    item(key = "header-$text", span = { GridItemSpan(maxLineSpan) }) {
        Row(
            modifier = Modifier.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { heading() },
            )
            if (detail.isNotEmpty()) SupportingText(detail, maxLines = 1)
            if (action != null) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onAction) { Text(action) }
            }
        }
    }
}

@Composable
internal fun cardColor(highlighted: Boolean): Color = when {
    highlighted -> MaterialTheme.colorScheme.primaryContainer
    LocalWhiteboardColors.current.isDark -> MaterialTheme.colorScheme.surfaceContainerHighest
    else -> MaterialTheme.colorScheme.surface
}

@Composable
internal fun cardContentColor(highlighted: Boolean): Color =
    if (highlighted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface

private fun noteSummary(note: NoteMeta, isOpen: Boolean) = listOfNotNull(
    "Open now".takeIf { isOpen },
    countLabel(note.pageCount, "page"),
    countLabel(note.items.size, "item").takeIf { note.items.isNotEmpty() },
).joinToString(" · ")

/** Shared by notes and sources. A null [onClick] makes the card informational. */
@Composable
private fun LibraryCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    menuLabel: String,
    actions: List<MenuAction>,
    onClick: (() -> Unit)?,
    highlighted: Boolean = false,
    tag: String? = null,
) {
    Surface(
        color = cardColor(highlighted),
        contentColor = cardContentColor(highlighted),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.padding(bottom = CardGap),
    ) {
        CardLayout(
            title = title,
            subtitle = subtitle,
            leading = {
                if (tag != null) TagLabel(tag) else Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            },
            trailing = { OverflowMenu(menuLabel, actions) },
            modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier,
        )
    }
}

@Composable
private fun AddCard(label: String, onClick: () -> Unit, busy: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = !busy,
        color = Color.Transparent,
        contentColor = scheme.primary,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, scheme.outline),
        modifier = Modifier.padding(bottom = CardGap),
    ) {
        CardLayout(
            title = if (busy) "Adding..." else label,
            subtitle = "",
            leading = {
                if (busy) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                } else {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(22.dp))
                }
            },
        )
    }
}

/** One layout for every card, so all cards in the grid are the same height. */
@Composable
private fun CardLayout(
    title: String,
    subtitle: String,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit = {},
) {
    Column(modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) { leading() }
            trailing()
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            minLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp, end = 12.dp),
        )
    }
}

@Composable
internal fun OverflowMenu(label: String, actions: List<MenuAction>) {
    if (actions.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Rounded.MoreVert, contentDescription = label)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = MaterialTheme.shapes.medium,
        ) {
            for (action in actions) {
                DropdownMenuItem(
                    text = { Text(action.label) },
                    leadingIcon = { Icon(action.icon, contentDescription = null) },
                    colors = if (action.destructive) {
                        MenuDefaults.itemColors(
                            textColor = MaterialTheme.colorScheme.error,
                            leadingIconColor = MaterialTheme.colorScheme.error,
                        )
                    } else {
                        MenuDefaults.itemColors()
                    },
                    onClick = {
                        expanded = false
                        action.onClick()
                    },
                )
            }
        }
    }
}

@Composable
private fun NotebookLmChip() {
    Text(
        text = "NotebookLM",
        style = MaterialTheme.typography.labelMedium,
        maxLines = 1,
        modifier = Modifier
            .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

@Composable
internal fun SupportingText(text: String, maxLines: Int = Int.MAX_VALUE) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
fun DeleteNotebookDialog(notebook: Notebook, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    InWindowDialog(
        title = "Delete \"${notebook.name}\"?",
        confirmLabel = "Delete notebook",
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    ) {
        SupportingText(
            "This permanently deletes ${notebookSummary(notebook)} of notes" +
                (if (notebook.problems.isEmpty()) "" else " and ${countLabel(notebook.problems.size, "problem")} with your work on them") +
                ", here and on any synced devices. You can't undo this.",
        )
    }
}

@Composable
private fun NameDialog(
    title: String,
    label: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    initialName: String = "",
) {
    var name by remember { mutableStateOf(initialName) }
    InWindowDialog(
        title = title,
        confirmLabel = confirmLabel,
        confirmEnabled = name.isNotBlank(),
        onConfirm = { onConfirm(name.trim()) },
        onDismiss = onDismiss,
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NewNoteDialog(onConfirm: (name: String, type: NoteType) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(NoteType.NOTE) }
    InWindowDialog(
        title = "New note",
        confirmLabel = "Create",
        confirmEnabled = name.isNotBlank(),
        onConfirm = { onConfirm(name.trim(), type) },
        onDismiss = onDismiss,
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Note name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in NoteType.entries) {
                FilterChip(selected = option == type, onClick = { type = option }, label = { Text(option.label) })
            }
        }
    }
}

@Composable
private fun NewNotebookDialog(
    onPickPath: ((currentPath: String, onPicked: (String) -> Unit) -> Unit)?,
    onConfirm: (name: String, color: String, workDir: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var workDir by remember { mutableStateOf("") }
    var color by remember { mutableStateOf(DEFAULT_NOTEBOOK_COLOR) }
    InWindowDialog(
        title = "New notebook",
        confirmLabel = "Create",
        confirmEnabled = name.isNotBlank(),
        onConfirm = { onConfirm(name.trim(), color, workDir.trim()) },
        onDismiss = onDismiss,
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Notebook name") },
            placeholder = { Text("e.g. Linear Algebra") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NOTEBOOK_ACCENT_COLORS.forEachIndexed { index, hex ->
                val swatch = parseHexColor(hex, MaterialTheme.colorScheme.primary)
                val selected = hex.equals(color, ignoreCase = true)
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .selectable(selected = selected, role = Role.RadioButton, onClick = { color = hex })
                        .semantics { contentDescription = "Cover color ${index + 1}" }
                        .padding(4.dp)
                        .clip(CircleShape)
                        .background(swatch),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) Icon(Icons.Rounded.Check, contentDescription = null, tint = contentColorOn(swatch))
                }
            }
        }
        if (onPickPath != null) {
            WorkDirField(workDir, { workDir = it }, onPickPath)
        }
    }
}

@Composable
private fun PathDialog(
    notebook: Notebook,
    onPickPath: (currentPath: String, onPicked: (String) -> Unit) -> Unit,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var workDir by remember { mutableStateOf(notebook.workDir) }
    InWindowDialog(
        title = "Folder for ${notebook.name}",
        confirmLabel = "Save",
        onConfirm = { onConfirm(workDir.trim()) },
        onDismiss = onDismiss,
    ) {
        WorkDirField(workDir, { workDir = it }, onPickPath)
    }
}

@Composable
private fun WorkDirField(
    value: String,
    onValueChange: (String) -> Unit,
    onPickPath: (currentPath: String, onPicked: (String) -> Unit) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text("Folder (optional)") },
            supportingText = { Text("Qalc saves to <folder>/wb2/qalc/<page>.qalc") },
            singleLine = true,
            trailingIcon = if (value.isEmpty()) {
                null
            } else {
                {
                    IconButton(onClick = { onValueChange("") }) {
                        Icon(Icons.Rounded.Close, contentDescription = "Clear folder")
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(onClick = { onPickPath(value, onValueChange) }) {
            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Browse")
        }
    }
}

private fun isNotebookLm(notebook: Notebook) =
    notebook.origin == "notebooklm" || notebook.externalNotebookId.isNotBlank()

private fun sourceSummary(source: Source): String {
    val fromNotebookLm = source.origin == "notebooklm" || source.externalSourceId.isNotBlank()
    val position = when {
        source.pageCount <= 0 -> source.kind.uppercase()
        else -> "Page ${(source.lastPage + 1).coerceIn(1, source.pageCount)} of ${source.pageCount}"
    }
    return if (fromNotebookLm) "$position · NotebookLM" else position
}

internal fun countLabel(count: Int, noun: String) = if (count == 1) "1 $noun" else "$count ${noun}s"

private fun notebookSummary(notebook: Notebook) =
    "${countLabel(notebook.notes.size, "note")}, ${countLabel(notebook.notes.sumOf { it.pageCount }, "page")}"

private fun contentColorOn(color: Color) = if (color.luminance() > 0.2f) Color.Black else Color.White

private fun parseHexColor(hex: String, fallback: Color): Color {
    val clean = hex.trim().removePrefix("#")
    val rgb = clean.toLongOrNull(16) ?: return fallback
    return when (clean.length) {
        6 -> Color((0xFF000000L or rgb).toInt())
        8 -> Color(rgb.toInt())
        else -> fallback
    }
}
