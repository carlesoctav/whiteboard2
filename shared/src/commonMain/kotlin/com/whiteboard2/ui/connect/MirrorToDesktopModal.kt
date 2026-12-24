package com.whiteboard2.ui.connect

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whiteboard2.sync.DEFAULT_USB_SYNC_URL
import com.whiteboard2.sync.DiscoveredHost
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.common.PlatformBackHandler
import com.whiteboard2.ui.icons.SyncIcons
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import com.whiteboard2.ui.theme.WhiteboardExtendedColors

sealed interface MirrorModalMode {
    data class AndroidClient(
        val initialUrl: String,
        val onConnect: (String) -> Unit,
        val onDisconnect: () -> Unit,
        val discoveredHosts: List<DiscoveredHost> = emptyList(),
    ) : MirrorModalMode

    data class DesktopServer(
        val lanUrls: List<String>,
        val qrMatrix: List<BooleanArray>?,
        val adbReverseStatus: String? = null,
        val isRunningAdbReverse: Boolean = false,
        val onRunAdbReverse: () -> Unit,
        val onCopyUrl: ((String) -> Unit)? = null,
    ) : MirrorModalMode
}

@Composable
fun MirrorToDesktopModal(
    syncState: SyncConnectionState,
    mode: MirrorModalMode,
    onDismiss: () -> Unit,
) {
    PlatformBackHandler(onBack = onDismiss)
    val extended = LocalWhiteboardColors.current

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
                .padding(20.dp)
                .widthIn(max = 540.dp)
                .fillMaxWidth()
                .imePadding()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = SyncIcons.MirrorToDesktop,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = when (mode) {
                            is MirrorModalMode.AndroidClient -> "Mirror to Desktop"
                            is MirrorModalMode.DesktopServer -> "Mirror from Tablet"
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                        )
                    }
                }

                LanStatusCard(syncState = syncState, extended = extended)

                when (mode) {
                    is MirrorModalMode.AndroidClient -> AndroidMirrorClientContent(
                        syncState = syncState,
                        mode = mode,
                    )
                    is MirrorModalMode.DesktopServer -> DesktopMirrorServerContent(
                        mode = mode,
                    )
                }
            }
        }
    }
}

@Composable
private fun LanStatusCard(
    syncState: SyncConnectionState,
    extended: WhiteboardExtendedColors,
) {
    val (statusDotColor, statusLabel) = when (syncState) {
        is SyncConnectionState.Disconnected -> MaterialTheme.colorScheme.onSurfaceVariant to "Disconnected"
        is SyncConnectionState.Connecting -> extended.warning to "Connecting…"
        is SyncConnectionState.Connected -> {
            val peer = if (syncState.peerName.isNotBlank()) " · ${syncState.peerName}" else ""
            val latency = syncState.latencyMs?.let { " · $it ms" }.orEmpty()
            extended.success to "Connected$peer$latency"
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusDotColor),
                )
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            val errorMessage = (syncState as? SyncConnectionState.Disconnected)?.error
            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun AndroidMirrorClientContent(
    syncState: SyncConnectionState,
    mode: MirrorModalMode.AndroidClient,
) {
    var urlText by remember(mode.initialUrl) { mutableStateOf(mode.initialUrl) }

    Text(
        text = "Real-time ink streaming and local notebook mirroring over Wi-Fi or USB (adb reverse tcp:9876 tcp:9876).",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    if (mode.discoveredHosts.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "Found on Wi-Fi",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            mode.discoveredHosts.forEach { host ->
                Surface(
                    onClick = {
                        urlText = host.url
                        mode.onConnect(host.url)
                    },
                    enabled = syncState !is SyncConnectionState.Connecting,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Wifi,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = host.name,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = host.url,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = "Connect",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    } else if (syncState is SyncConnectionState.Disconnected) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Found on Wi-Fi",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                )
                Text(
                    text = "Scanning Wi-Fi for Whiteboard Desktop...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = urlText,
            onValueChange = { urlText = it },
            label = { Text("WebSocket URL") },
            placeholder = { Text("ws://192.168.x.x:9876") },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth(),
        )

        AssistChip(
            onClick = { urlText = DEFAULT_USB_SYNC_URL },
            label = { Text("USB (127.0.0.1:9876)") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Usb,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            },
            modifier = Modifier.heightIn(min = 44.dp),
        )
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val isActive = syncState is SyncConnectionState.Connected ||
            syncState is SyncConnectionState.Connecting
        if (isActive) {
            OutlinedButton(
                onClick = mode.onDisconnect,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.LinkOff,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Disconnect")
            }
        }

        Button(
            onClick = { mode.onConnect(urlText.trim()) },
            enabled = urlText.isNotBlank() && syncState !is SyncConnectionState.Connecting,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Link,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(if (syncState is SyncConnectionState.Connected) "Reconnect" else "Connect")
        }
    }
}

@Composable
private fun DesktopMirrorServerContent(
    mode: MirrorModalMode.DesktopServer,
) {
    Text(
        text = "Connect from Whiteboard2 on your Android tablet using a LAN URL below, or tap USB adb reverse for zero-latency wired sync.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    if (mode.qrMatrix != null && mode.qrMatrix.isNotEmpty()) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                color = Color.White,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.size(188.dp),
            ) {
                QrMatrixCanvas(
                    matrix = mode.qrMatrix,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(12.dp),
                )
            }
        }
    }

    if (mode.lanUrls.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Listening URLs",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            mode.lanUrls.forEach { url ->
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = url,
                            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (mode.onCopyUrl != null) {
                            IconButton(
                                onClick = { mode.onCopyUrl.invoke(url) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy $url",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = mode.onRunAdbReverse,
            enabled = !mode.isRunningAdbReverse,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Usb,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (mode.isRunningAdbReverse) {
                    "Running adb reverse…"
                } else {
                    "Enable USB Sync (adb reverse tcp:9876)"
                },
            )
        }
        if (!mode.adbReverseStatus.isNullOrBlank()) {
            Text(
                text = mode.adbReverseStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun QrMatrixCanvas(
    matrix: List<BooleanArray>,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.aspectRatio(1f)) {
        val rows = matrix.size
        if (rows == 0) return@Canvas
        val cols = matrix[0].size
        if (cols == 0) return@Canvas
        val cellW = size.width / cols
        val cellH = size.height / rows
        for (r in 0 until rows) {
            val row = matrix[r]
            for (c in 0 until cols) {
                if (row[c]) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(c * cellW, r * cellH),
                        size = Size(cellW + 0.5f, cellH + 0.5f),
                    )
                }
            }
        }
    }
}
