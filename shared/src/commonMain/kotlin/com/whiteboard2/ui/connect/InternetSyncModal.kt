package com.whiteboard2.ui.connect

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.whiteboard2.ui.common.InWindowPanel
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import com.whiteboard2.ui.theme.WhiteboardExtendedColors

data class InternetSyncDeviceItem(
    val deviceId: String,
    val deviceName: String,
    val role: String,
    val lastSeenLabel: String,
    val isSelf: Boolean = false,
)

data class InternetSyncUiState(
    val paired: Boolean = false,
    val role: String = "Not Paired",
    val writerEpoch: Long = 0L,
    val serverUrl: String = "",
    val statusText: String = "Not paired",
    val isConnected: Boolean = false,
    val isBusy: Boolean = false,
    val error: String? = null,
    val selfDeviceId: String = "",
    val activeInviteCode: String? = null,
    val activeInviteQr: List<BooleanArray>? = null,
    val devices: List<InternetSyncDeviceItem> = emptyList(),
)

data class InternetSyncCallbacks(
    val onPairWithToken: (token: String) -> Unit,
    val onCreateInvite: () -> Unit,
    val onRefreshDevices: () -> Unit = {},
    val onRevokeDevice: (deviceId: String) -> Unit,
    val onRequestHandoff: (targetDeviceId: String) -> Unit,
    val onForceTakeover: (targetDeviceId: String) -> Unit,
    val onCopyText: ((String) -> Unit)? = null,
    val onSyncNow: (() -> Unit)? = null,
    val onUnbind: (() -> Unit)? = null,
    val onScanQrCode: (() -> Unit)? = null,
)

@Composable
fun InternetSyncModal(
    state: InternetSyncUiState,
    callbacks: InternetSyncCallbacks,
    onDismiss: () -> Unit,
) {
    val extended = LocalWhiteboardColors.current

    InWindowPanel(title = "Internet sync", icon = Icons.Rounded.CloudSync, onDismiss = onDismiss) {
        if (state.paired) {
            PairedInternetSyncContent(
                state = state,
                callbacks = callbacks,
                extended = extended,
            )
        } else {
            UnpairedInternetSyncContent(
                state = state,
                callbacks = callbacks,
            )
        }
    }
}

@Composable
private fun UnpairedInternetSyncContent(
    state: InternetSyncUiState,
    callbacks: InternetSyncCallbacks,
) {
    var tokenInput by remember { mutableStateOf("") }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Pair with your self-hosted Whiteboard2 sync server by scanning its setup QR code or pasting an invitation token.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!state.error.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = state.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            if (callbacks.onScanQrCode != null) {
                Button(
                    onClick = callbacks.onScanQrCode,
                    enabled = !state.isBusy,
                    modifier = Modifier
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Scan QR code")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = "or paste token",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HorizontalDivider(modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
                }
            }

            OutlinedTextField(
                value = tokenInput,
                onValueChange = { tokenInput = it },
                label = { Text("Invitation token") },
                placeholder = { Text("wb2-setup:... or WB2:...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            val pairEnabled = tokenInput.isNotBlank() && !state.isBusy
            if (callbacks.onScanQrCode != null) {
                OutlinedButton(
                    onClick = {
                        val trimmed = tokenInput.trim()
                        if (trimmed.isNotEmpty()) {
                            callbacks.onPairWithToken(trimmed)
                            tokenInput = ""
                        }
                    },
                    enabled = pairEnabled,
                    modifier = Modifier
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Key,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isBusy) "Pairing…" else "Pair")
                }
            } else {
                Button(
                    onClick = {
                        val trimmed = tokenInput.trim()
                        if (trimmed.isNotEmpty()) {
                            callbacks.onPairWithToken(trimmed)
                            tokenInput = ""
                        }
                    },
                    enabled = pairEnabled,
                    modifier = Modifier
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Key,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isBusy) "Pairing…" else "Pair")
                }
            }
        }
    }
}

@Composable
private fun PairedInternetSyncContent(
    state: InternetSyncUiState,
    callbacks: InternetSyncCallbacks,
    extended: WhiteboardExtendedColors,
) {
    var confirmUnbind by remember(state.paired) { mutableStateOf(false) }

    // Status + Server Origin Badge + Role
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (state.isConnected) extended.success else extended.warning),
                    )
                    Text(
                        text = state.statusText,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                RolePill(role = state.role)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = CircleShape,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.weight(1f, fill = false),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Cloud,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = state.serverUrl,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "epoch ${state.writerEpoch}",
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (!state.error.isNullOrBlank()) {
                Text(
                    text = state.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (callbacks.onSyncNow != null) {
                Button(
                    onClick = callbacks.onSyncNow,
                    enabled = !state.isBusy,
                    modifier = Modifier
                        .fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.isBusy) "Syncing…" else "Sync now")
                }
            }
        }
    }

    // Create Reader Invite (QR + copyable WB2:... token)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Reader invite",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            OutlinedButton(
                onClick = callbacks.onCreateInvite,
                enabled = !state.isBusy,
            ) {
                Icon(
                    imageVector = Icons.Rounded.QrCode2,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Create invite")
            }
        }

        if (!state.activeInviteCode.isNullOrBlank()) {
            if (state.activeInviteQr != null && state.activeInviteQr.isNotEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        color = Color.White,
                        shape = MaterialTheme.shapes.medium,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.size(184.dp),
                    ) {
                        QrMatrixCanvas(
                            matrix = state.activeInviteQr,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                        )
                    }
                }
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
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
                        text = state.activeInviteCode,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (callbacks.onCopyText != null) {
                        IconButton(
                            onClick = { callbacks.onCopyText.invoke(state.activeInviteCode) },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "Copy invite token",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

    // Paired Devices list
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Devices,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Paired devices (${state.devices.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            IconButton(
                onClick = callbacks.onRefreshDevices,
                enabled = !state.isBusy,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "Refresh paired devices",
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        if (state.devices.isEmpty()) {
            Text(
                text = "No paired devices loaded.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            state.devices.forEach { device ->
                PairedDeviceCard(
                    device = device,
                    selfRole = state.role,
                    isBusy = state.isBusy,
                    onRevoke = { callbacks.onRevokeDevice(device.deviceId) },
                    onHandoff = { callbacks.onRequestHandoff(device.deviceId) },
                    onForceTakeover = { callbacks.onForceTakeover(device.deviceId) },
                )
            }
        }
    }

    // 2-step Unbind server (keeps local DB untouched)
    if (callbacks.onUnbind != null) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (confirmUnbind) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "Unbind this server? Local notes stay completely untouched.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { confirmUnbind = false },
                            modifier = Modifier
                                .weight(1f),
                        ) {
                            Text("Cancel")
                        }
                        Button(
                            onClick = {
                                confirmUnbind = false
                                callbacks.onUnbind.invoke()
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            modifier = Modifier
                                .weight(1f),
                        ) {
                            Text("Unbind")
                        }
                    }
                }
            }
        } else {
            OutlinedButton(
                onClick = { confirmUnbind = true },
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.7f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier
                    .fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Rounded.LinkOff,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Unbind server")
            }
        }
    }
}

@Composable
private fun RolePill(role: String) {
    val isWriter = role.equals("WRITER", ignoreCase = true)
    val bg = if (isWriter) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val fg = if (isWriter) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        color = bg,
        shape = CircleShape,
    ) {
        Text(
            text = role,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PairedDeviceCard(
    device: InternetSyncDeviceItem,
    selfRole: String,
    isBusy: Boolean,
    onRevoke: () -> Unit,
    onHandoff: () -> Unit,
    onForceTakeover: () -> Unit,
) {
    val isWriter = device.role.equals("WRITER", ignoreCase = true)
    val selfIsWriter = selfRole.equals("WRITER", ignoreCase = true)

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (device.isSelf) "${device.deviceName} (This device)" else device.deviceName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "Last seen: ${device.lastSeenLabel}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                RolePill(role = device.role)
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isWriter && selfIsWriter && !device.isSelf) {
                    OutlinedButton(
                        onClick = onHandoff,
                        enabled = !isBusy,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Hand off")
                    }
                }
                if (!isWriter && (!selfIsWriter || device.isSelf)) {
                    OutlinedButton(
                        onClick = onHandoff,
                        enabled = !isBusy,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SwapHoriz,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Accept handoff")
                    }
                }
                if (!isWriter) {
                    TextButton(
                        onClick = onForceTakeover,
                        enabled = !isBusy,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Promote")
                    }
                }
                if (!device.isSelf) {
                    TextButton(
                        onClick = onRevoke,
                        enabled = !isBusy,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text("Revoke")
                    }
                }
            }
        }
    }
}
