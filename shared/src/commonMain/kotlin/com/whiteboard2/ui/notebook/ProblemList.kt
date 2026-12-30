package com.whiteboard2.ui.notebook

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteMeta
import com.whiteboard2.model.ProblemStatus
import com.whiteboard2.ui.theme.LocalWhiteboardColors

/** With more problems than this, the header of the list links to what comes after it. */
internal const val LONG_PROBLEM_LIST = 12

private val StatusBesideTitleMinWidth = 480.dp

/** The problems of a notebook under the name of their note, as rows of the grid that holds the whole page. */
internal fun LazyGridScope.problemRows(
    notes: List<NoteMeta>,
    openProblemId: String?,
    actions: (ItemMeta) -> List<MenuAction>,
    onOpen: (ItemMeta) -> Unit,
) {
    val groups = notes.map { note -> note to note.items.filter { it.type == ItemType.PROBLEM } }
        .filter { (_, problems) -> problems.isNotEmpty() }
    if (groups.isEmpty()) {
        item(key = "no-problems", span = { GridItemSpan(maxLineSpan) }) {
            Box(Modifier.padding(bottom = 20.dp)) { SupportingText("No problems yet. Ask your AI to add some.") }
        }
        return
    }
    for ((note, problems) in groups) {
        item(key = "problems-of-${note.id}", span = { GridItemSpan(maxLineSpan) }) {
            Text(
                text = note.name,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp).semantics { heading() },
            )
        }
        itemsIndexed(
            items = problems,
            key = { _, problem -> "problem-${problem.id}" },
            span = { _, _ -> GridItemSpan(maxLineSpan) },
            contentType = { _, _ -> "problem" },
        ) { index, problem ->
            ProblemRow(
                problem = problem,
                isOpen = problem.id == openProblemId,
                isFirst = index == 0,
                isLast = index == problems.lastIndex,
                actions = actions(problem),
                onClick = { onOpen(problem) },
            )
        }
    }
}

@Composable
private fun ProblemRow(
    problem: ItemMeta,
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
                    val details = listOf(if (statusBesideTitle) "" else status, problem.reference)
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
