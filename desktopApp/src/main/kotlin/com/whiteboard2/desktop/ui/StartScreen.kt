package com.whiteboard2.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.whiteboard2.desktop.BuildFlags
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.ui.icons.SyncIcons

/** The question at the start: whose notes. */
@Composable
fun StartScreen(serverUrl: String?, onChoose: (NotebookSource) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Box(Modifier.padding(24.dp), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("2Sigma", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(bottom = 12.dp))
                Choice(SyncIcons.MirrorToDesktop, "Mirror my tablet", "Live, over Wi-Fi or USB. This window goes where the tablet goes.") {
                    onChoose(NotebookSource.MIRROR)
                }
                Choice(
                    Icons.Rounded.CloudSync,
                    "Read from the internet",
                    if (serverUrl == null) "The notes on your server. You need an invitation from the tablet first." else "The notes on $serverUrl. The tablet can be off.",
                ) { onChoose(NotebookSource.INTERNET) }
                if (BuildFlags.ENABLE_LOCAL) {
                    Choice(Icons.Rounded.Computer, "Local notebooks", "Only on this computer.") { onChoose(NotebookSource.LOCAL) }
                }
            }
        }
    }
}

@Composable
private fun Choice(icon: ImageVector, title: String, text: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            modifier = Modifier.padding(20.dp),
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
