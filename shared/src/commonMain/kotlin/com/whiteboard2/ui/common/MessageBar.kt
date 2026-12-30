package com.whiteboard2.ui.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * Material 3 snackbar that is only as wide as its text, so short messages such as "Page 3 of 13"
 * don't cover the canvas. Shown while [message] is not null; the caller owns the timing.
 */
@Composable
fun MessageBar(
    message: String?,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    // Keeps the text in place while the bar fades out.
    var lastMessage by remember { mutableStateOf("") }
    var lastAction by remember { mutableStateOf<String?>(null) }
    if (message != null) {
        SideEffect {
            lastMessage = message
            lastAction = actionLabel
        }
    }
    val action = if (message != null) actionLabel else lastAction

    AnimatedVisibility(
        visible = message != null,
        enter = fadeIn() + scaleIn(initialScale = 0.9f),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shape = MaterialTheme.shapes.extraSmall,
            shadowElevation = 6.dp,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            Row(
                modifier = Modifier.heightIn(min = 48.dp).widthIn(max = 600.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = message ?: lastMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(start = 16.dp, end = if (onDismiss == null && action == null) 16.dp else 4.dp)
                        .padding(vertical = 14.dp),
                )
                if (action != null) {
                    // Without a message the bar is fading out, and the action would be a surprise.
                    TextButton(
                        onClick = { onAction?.invoke() },
                        enabled = message != null,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.inversePrimary,
                            disabledContentColor = MaterialTheme.colorScheme.inversePrimary,
                        ),
                    ) { Text(action) }
                }
                if (onDismiss != null) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Dismiss")
                    }
                }
            }
        }
    }
}
