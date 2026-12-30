package com.whiteboard2.ui.notebook

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.whiteboard2.db.DeletedPage
import com.whiteboard2.ui.common.InWindowPanel
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime

/** The deleted pages of a note or a problem called [title], each with a button that brings it back. */
@OptIn(ExperimentalTime::class)
@Composable
fun DeletedPagesDialog(
    title: String,
    pages: List<DeletedPage>,
    onRestore: (pageId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val now = Clock.System.now().toEpochMilliseconds()
    InWindowPanel(title = "Deleted pages", onDismiss = onDismiss) {
        SupportingText(if (pages.isEmpty()) "\"$title\" has no deleted pages." else "From \"$title\". A restored page goes back to its place.")
        for (page in pages) {
            val name = "Page ${page.pageIndex + 1}"
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
                    val whenDeleted = if (page.deletedAt > 0L) ", deleted ${timeAgo(now - page.deletedAt)}" else ""
                    SupportingText("${pageContents(page)}$whenDeleted")
                }
                FilledTonalButton(
                    onClick = { onRestore(page.id) },
                    modifier = Modifier.semantics { contentDescription = "Restore $name" },
                ) { Text("Restore") }
            }
        }
    }
}

private fun pageContents(page: DeletedPage): String = listOfNotNull(
    countLabel(page.strokeCount, "stroke").takeIf { page.strokeCount > 0 },
    countLabel(page.imageCount, "picture").takeIf { page.imageCount > 0 },
).joinToString(" and ").ifEmpty { "Empty" }

private fun timeAgo(millis: Long): String = millis.milliseconds.let {
    when {
        it.inWholeMinutes < 1 -> "just now"
        it.inWholeHours < 1 -> countLabel(it.inWholeMinutes.toInt(), "minute") + " ago"
        it.inWholeDays < 1 -> countLabel(it.inWholeHours.toInt(), "hour") + " ago"
        else -> countLabel(it.inWholeDays.toInt(), "day") + " ago"
    }
}
