package com.whiteboard2.app.ui.canvas

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.whiteboard2.app.ink.PenButtonAction
import com.whiteboard2.app.ink.PenButtonBindings
import com.whiteboard2.ui.common.InWindowPanel
import com.whiteboard2.ui.theme.LocalWhiteboardColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PenButtonLearnModal(
    bindings: PenButtonBindings,
    learningTarget: String?,
    lastDetectedNote: String?,
    onSetPrimaryAction: (PenButtonAction) -> Unit,
    onSetSecondaryAction: (PenButtonAction) -> Unit,
    onStartLearn: (String) -> Unit,
    onResetDefaults: () -> Unit,
    onDismiss: () -> Unit,
) {
    val extended = LocalWhiteboardColors.current

    InWindowPanel(title = "Stylus buttons", onDismiss = onDismiss) {
        if (learningTarget != null) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Listening for stylus button press for \"$learningTarget\"… Press your pen button now.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(14.dp),
                )
            }
        }

        if (!lastDetectedNote.isNullOrBlank()) {
            Surface(
                color = extended.infoSoft,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, extended.infoBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = lastDetectedNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = extended.infoText,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Primary button",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                OutlinedButton(
                    onClick = { onStartLearn("primary") },
                ) {
                    Text(if (learningTarget == "primary") "Listening..." else "Detect button")
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (action in PenButtonAction.entries) {
                    FilterChip(
                        selected = bindings.primaryAction == action,
                        onClick = { onSetPrimaryAction(action) },
                        label = { Text(action.label) },
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Secondary button",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                OutlinedButton(
                    onClick = { onStartLearn("secondary") },
                ) {
                    Text(if (learningTarget == "secondary") "Listening..." else "Detect button")
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (action in PenButtonAction.entries) {
                    FilterChip(
                        selected = bindings.secondaryAction == action,
                        onClick = { onSetSecondaryAction(action) },
                        label = { Text(action.label) },
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onResetDefaults,
            ) {
                Text("Reset to defaults")
            }
            Button(
                onClick = onDismiss,
            ) {
                Text("Done")
            }
        }
    }
}
