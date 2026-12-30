package com.whiteboard2.ui.notebook

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.ProblemStatus
import com.whiteboard2.ui.theme.LocalWhiteboardColors

private const val PROBLEMS_HEADER = "header-Problems"
private const val PROBLEM_SEARCH = "problem-search"
private val StatusBesideTitleMinWidth = 480.dp

/** The list of one notebook. It starts closed, because it can be long. */
internal class ProblemListState {
    var expanded by mutableStateOf(false)
    var query by mutableStateOf("")

    /** Null shows every status. */
    var status by mutableStateOf<ProblemStatus?>(null)
}

/** The problems with every word of [query] in their title, their reference or the name of a note they are in. */
internal fun Notebook.findProblems(query: String, status: ProblemStatus?): List<ItemMeta> {
    val words = query.split(' ').filter { it.isNotBlank() }
    return problems.filter { problem ->
        val texts = listOf(problem.title, problem.reference) + notesWith(problem.id).map { it.name }
        (status == null || problem.status == status) &&
            words.all { word -> texts.any { it.contains(word, ignoreCase = true) } }
    }
}

/** Every problem of a notebook once, also those in no note, as rows of the grid that holds the whole page. */
internal fun LazyGridScope.problemSection(
    notebook: Notebook,
    state: ProblemListState,
    gridState: LazyGridState,
    openProblemId: String?,
    actions: (ItemMeta) -> List<MenuAction>,
    onOpen: (ItemMeta) -> Unit,
) {
    val fullWidth: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
    val total = notebook.problems.size

    // The page ends with this list. Without this, a list that grows does so below the screen.
    fun showFrom(key: String) {
        val item = gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
        if (item != null) gridState.requestScrollToItem(item.index)
    }

    item(key = PROBLEMS_HEADER, span = fullWidth) {
        ProblemsHeader(
            detail = if (total == 0) "" else "${notebook.problems.count { it.status == ProblemStatus.SOLVED }} of $total solved",
            expanded = state.expanded.takeIf { total > 0 },
            onToggle = {
                state.expanded = !state.expanded
                if (state.expanded) showFrom(PROBLEMS_HEADER)
            },
        )
    }
    if (total == 0) {
        item(key = "no-problems", span = fullWidth) { SupportingText("No problems yet. Ask your AI to add some.") }
        return
    }
    if (!state.expanded) return

    item(key = PROBLEM_SEARCH, span = fullWidth) { ProblemSearch(state, onChange = { showFrom(PROBLEM_SEARCH) }) }
    val found = notebook.findProblems(state.query, state.status)
    if (found.isEmpty()) {
        item(key = "no-match", span = fullWidth) { SupportingText("No problem matches.") }
    }
    itemsIndexed(
        items = found,
        key = { _, problem -> "problem-${problem.id}" },
        span = { _, _ -> GridItemSpan(maxLineSpan) },
        contentType = { _, _ -> "problem" },
    ) { index, problem ->
        ProblemRow(
            problem = problem,
            noteNames = notebook.notesWith(problem.id).map { it.name },
            isOpen = problem.id == openProblemId,
            isFirst = index == 0,
            isLast = index == found.lastIndex,
            actions = actions(problem),
            onClick = { onOpen(problem) },
        )
    }
}

/** [expanded] is null when there is nothing to open. */
@Composable
private fun ProblemsHeader(detail: String, expanded: Boolean?, onToggle: () -> Unit) {
    val toggle = if (expanded == null) {
        Modifier
    } else {
        Modifier
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClickLabel = if (expanded) "Close" else "Open", onClick = onToggle)
            .semantics { stateDescription = if (expanded) "Open" else "Closed" }
    }
    Row(
        modifier = toggle.fillMaxWidth().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionTitle("Problems")
        Box(Modifier.weight(1f)) { if (detail.isNotEmpty()) SupportingText(detail, maxLines = 1) }
        if (expanded != null) {
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 16.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProblemSearch(state: ProblemListState, onChange: () -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    fun search(query: String = state.query, status: ProblemStatus? = state.status) {
        state.query = query
        state.status = status
        onChange()
    }
    Column(Modifier.padding(bottom = 8.dp)) {
        OutlinedTextField(
            value = state.query,
            onValueChange = { search(query = it) },
            placeholder = { Text("Search problems") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = if (state.query.isEmpty()) {
                null
            } else {
                {
                    IconButton(onClick = { search(query = "") }) {
                        Icon(Icons.Rounded.Close, contentDescription = "Clear the search")
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (status in listOf(null) + ProblemStatus.entries) {
                FilterChip(
                    selected = state.status == status,
                    onClick = { search(status = status) },
                    label = { Text(status?.label ?: "All") },
                )
            }
        }
    }
}

@Composable
private fun ProblemRow(
    problem: ItemMeta,
    noteNames: List<String>,
    isOpen: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    actions: List<MenuAction>,
    onClick: () -> Unit,
) {
    val top = if (isFirst) 20.dp else 4.dp
    val bottom = if (isLast) 20.dp else 4.dp
    Surface(
        color = cardColor(isOpen),
        contentColor = cardContentColor(isOpen),
        shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
        modifier = Modifier.padding(bottom = if (isLast) 16.dp else 2.dp),
    ) {
        BoxWithConstraints(Modifier.clickable(onClick = onClick).semantics { selected = isOpen }) {
            val statusBesideTitle = maxWidth >= StatusBesideTitleMinWidth
            val status = if (isOpen) "Open now · ${problem.status.label}" else problem.status.label
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .padding(start = 16.dp, end = if (actions.isEmpty()) 16.dp else 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                StatusIcon(problem.status, isOpen)
                Column(Modifier.weight(1f)) {
                    Text(
                        text = problem.title,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val details = (listOf(if (statusBesideTitle) "" else status, problem.reference) + noteNames)
                        .filter { it.isNotBlank() }.joinToString(" · ")
                    if (details.isNotEmpty()) RowDetail(details, isOpen, maxLines = if (statusBesideTitle) 1 else 2)
                }
                if (statusBesideTitle) RowDetail(status, isOpen, maxLines = 1)
                OverflowMenu("Options for ${problem.title}", actions)
            }
        }
    }
}

@Composable
private fun RowDetail(text: String, isOpen: Boolean, maxLines: Int) = Text(
    text = text,
    style = MaterialTheme.typography.bodyMedium,
    color = if (isOpen) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    maxLines = maxLines,
    overflow = TextOverflow.Ellipsis,
)

/** Each status has its own shape, so it doesn't depend on color. The row has the words. */
@Composable
private fun StatusIcon(status: ProblemStatus, isOpen: Boolean) {
    val colors = LocalWhiteboardColors.current
    val (icon, tint, background) = when (status) {
        ProblemStatus.NEW ->
            StatusLook(Icons.Rounded.RadioButtonUnchecked, MaterialTheme.colorScheme.outline, Color.Transparent)
        ProblemStatus.STARTED -> StatusLook(Icons.Rounded.Edit, colors.infoText, colors.infoSoft)
        ProblemStatus.TRY_AGAIN -> StatusLook(Icons.Rounded.Replay, colors.warningText, colors.warningSoft)
        ProblemStatus.SOLVED -> StatusLook(Icons.Rounded.Check, colors.successText, colors.successSoft)
    }
    Box(
        modifier = Modifier.size(36.dp).clip(CircleShape).background(if (isOpen) Color.Transparent else background),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isOpen) MaterialTheme.colorScheme.onPrimaryContainer else tint,
            modifier = Modifier.size(20.dp),
        )
    }
}

private data class StatusLook(val icon: ImageVector, val tint: Color, val background: Color)
