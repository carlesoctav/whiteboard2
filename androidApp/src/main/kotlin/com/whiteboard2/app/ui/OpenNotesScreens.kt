package com.whiteboard2.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Opening takes long only when the notes are converted to a new version. */
@Composable
fun OpeningScreen() = CenteredScreen {
    var isSlow by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(500)
        isSlow = true
    }
    if (isSlow) {
        CircularProgressIndicator()
        Text("Updating your notes. Keep the app open.", style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
fun OpenFailedScreen(message: String, onRetry: () -> Unit) = CenteredScreen {
    Text("Couldn't open your notes", style = MaterialTheme.typography.headlineSmall)
    Text(
        message,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.widthIn(max = 480.dp),
    )
    Button(onClick = onRetry) { Text("Try again") }
}

@Composable
private fun CenteredScreen(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) { content() }
    }
}
