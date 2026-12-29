package com.whiteboard2.app.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.whiteboard2.app.ink.InkDocument
import com.whiteboard2.app.ink.PenButtonBindings
import com.whiteboard2.app.notebooklm.NotebookLmAuthConfig
import com.whiteboard2.app.notebooklm.NotebookLmAuthSettingsDialog
import com.whiteboard2.app.notebooklm.NotebookLmSyncDialog
import com.whiteboard2.app.notebooklm.NotebookLmSyncProgress
import com.whiteboard2.app.ui.canvas.PenButtonLearnModal
import com.whiteboard2.app.ui.export.PageSelectionModal
import com.whiteboard2.model.Notebook
import com.whiteboard2.sync.DiscoveredHost
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.common.MessageBar
import com.whiteboard2.ui.connect.InternetSyncCallbacks
import com.whiteboard2.ui.connect.InternetSyncDeviceItem
import com.whiteboard2.ui.connect.InternetSyncModal
import com.whiteboard2.ui.connect.InternetSyncUiState
import com.whiteboard2.ui.connect.MirrorModalMode
import com.whiteboard2.ui.connect.MirrorToDesktopModal
import com.whiteboard2.ui.theme.WhiteboardTheme

@Composable
private fun Sample(dark: Boolean, content: @Composable () -> Unit) = WhiteboardTheme(darkTheme = dark) {
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
}

@Composable
private fun Messages(dark: Boolean) = Sample(dark) {
    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        MessageBar("Page 13 of 13")
        MessageBar("Couldn't open Qalc on the desktop", onDismiss = {})
    }
}

@Preview(widthDp = 480, heightDp = 170)
@Composable
fun MessagesDark() = Messages(true)

@Preview(widthDp = 480, heightDp = 170)
@Composable
fun MessagesLight() = Messages(false)

@Composable
private fun Mirror() = MirrorToDesktopModal(
    syncState = SyncConnectionState.Disconnected(),
    mode = MirrorModalMode.AndroidClient(
        initialUrl = "ws://192.168.1.20:9876",
        onConnect = {},
        onDisconnect = {},
        discoveredHosts = listOf(DiscoveredHost("desktop", "ws://192.168.1.20:9876")),
    ),
    onDismiss = {},
)

private val callbacks = InternetSyncCallbacks(
    onPairWithToken = {},
    onCreateInvite = {},
    onRevokeDevice = {},
    onRequestHandoff = {},
    onForceTakeover = {},
    onCopyText = {},
    onSyncNow = {},
    onUnbind = {},
    onScanQrCode = {},
)

@Composable
private fun PairedSync() = InternetSyncModal(
    state = InternetSyncUiState(
        paired = true,
        role = "WRITER",
        writerEpoch = 4,
        serverUrl = "https://sync.example.com",
        statusText = "Up to date",
        isConnected = true,
        devices = listOf(
            InternetSyncDeviceItem("1", "Tablet", "WRITER", "now", isSelf = true),
            InternetSyncDeviceItem("2", "Laptop", "READER", "5 min ago"),
        ),
    ),
    callbacks = callbacks,
    onDismiss = {},
)

@Preview(widthDp = 711, heightDp = 1000)
@Composable
fun MirrorDark() = Sample(true) { Mirror() }

@Preview(widthDp = 711, heightDp = 1000)
@Composable
fun MirrorLight() = Sample(false) { Mirror() }

@Preview(widthDp = 711, heightDp = 1000)
@Composable
fun InternetPairedDark() = Sample(true) { PairedSync() }

@Preview(widthDp = 380, heightDp = 1000)
@Composable
fun InternetPairedNarrow() = Sample(false) { PairedSync() }

@Preview(widthDp = 711, heightDp = 1000)
@Composable
fun InternetUnpairedDark() = Sample(true) {
    InternetSyncModal(InternetSyncUiState(error = "That token has expired."), callbacks, onDismiss = {})
}

@Preview(widthDp = 711, heightDp = 1000)
@Composable
fun StylusDark() = Sample(true) {
    PenButtonLearnModal(PenButtonBindings(), "primary", null, {}, {}, {}, {}, {})
}

@Preview(widthDp = 711, heightDp = 1000)
@Composable
// No pages: thumbnails need the native ink library, which previews can't load.
fun ExportDark() = Sample(true) {
    PageSelectionModal(
        document = InkDocument(pages = emptyList()),
        title = "Export PDF",
        confirmLabel = "Export PDF",
        onConfirmSelectedIndices = {},
        onDismiss = {},
    )
}

@Preview(widthDp = 711, heightDp = 1000)
@Composable
fun NotebookLmDark() = Sample(true) {
    NotebookLmSyncDialog(
        notebooks = listOf(Notebook("a", "Linear Algebra", "#7AA2CC"), Notebook("b", "General", "#E85D75")),
        activeNotebookId = "a",
        isAuthConfigured = false,
        progress = NotebookLmSyncProgress(),
        onSyncNotebook = {},
        onOpenAuthSettings = {},
        onDismiss = {},
    )
}

@Preview(widthDp = 711, heightDp = 1000)
@Composable
fun NotebookLmAuthDark() = Sample(true) {
    NotebookLmAuthSettingsDialog(NotebookLmAuthConfig(), null, false, {}, { _, _, _, _ -> }, {}, {}, {})
}
