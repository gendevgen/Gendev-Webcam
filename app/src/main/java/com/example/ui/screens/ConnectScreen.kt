package com.example.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cable
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.engine.LanStreamServer
import com.example.engine.QrCodeHelper
import com.example.model.ConnectionMode
import com.example.ui.MainUiState
import com.example.ui.WebcamViewModel
import com.example.ui.components.StudioCard
import com.example.ui.components.StudioSectionHeader

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConnectScreen(
    state: MainUiState,
    viewModel: WebcamViewModel,
    onRequestCameraPermission: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    var nameDraft by remember(state.settings.deviceName) { mutableStateOf(state.settings.deviceName) }
    var ipDraft by remember(state.settings.manualHost) { mutableStateOf(state.settings.manualHost) }
    var portDraft by remember(state.settings.manualPort) { mutableStateOf(state.settings.manualPort.toString()) }
    var passwordDraft by remember(state.settings.pairingPassword) { mutableStateOf(state.settings.pairingPassword) }

    val httpVideoUrl = "http://${state.telemetry.localIp}:${LanStreamServer.HTTP_MJPEG_PORT}/video"
    val h264TcpUrl = "${state.telemetry.localIp}:${LanStreamServer.H264_TCP_PORT}"
    val adbCommand = "adb forward tcp:${LanStreamServer.H264_TCP_PORT} tcp:${LanStreamServer.H264_TCP_PORT} && adb forward tcp:${LanStreamServer.HTTP_MJPEG_PORT} tcp:${LanStreamServer.HTTP_MJPEG_PORT}"

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Connect & Pairing",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = state.statusMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
        )

        // Device Identity & Virtual Camera Slot (1..8)
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Devices,
                    title = stringResource(R.string.connect_identity_title),
                    subtitle = "Appears in Windows as \"Gendev Webcam ${state.settings.cameraSlot}\"",
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it },
                        label = { Text(stringResource(R.string.connect_device_name_label)) },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("device_name_input"),
                    )
                    Button(
                        onClick = {
                            viewModel.updateDeviceName(nameDraft)
                            viewModel.showToast("Device renamed to \"${nameDraft.trim()}\"")
                        },
                        modifier = Modifier.height(54.dp),
                    ) {
                        Text("Save")
                    }
                }
                Text(
                    text = stringResource(R.string.connect_camera_slot_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (1..8).forEach { slot ->
                        FilterChip(
                            selected = state.settings.cameraSlot == slot,
                            onClick = { viewModel.updateCameraSlot(slot) },
                            label = { Text("CAM $slot") },
                        )
                    }
                }
            }
        }

        // QR Code Pairing Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = { viewModel.setShowQrDialog(true) },
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp)
                    .testTag("show_qr_button"),
            ) {
                Icon(Icons.Rounded.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_show_qr))
            }
            OutlinedButton(
                onClick = {
                    if (!state.hasCameraPermission) {
                        onRequestCameraPermission()
                    } else {
                        viewModel.setScanQrDialog(true)
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp)
                    .testTag("scan_qr_button"),
            ) {
                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_scan_qr))
            }
        }

        // Direct LAN Endpoints (Zero-Cloud, Instant OBS/VLC/Browser/Windows Access)
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Router,
                    title = stringResource(R.string.connect_endpoints_title),
                    subtitle = stringResource(R.string.connect_endpoints_subtitle),
                )
                EndpointCopyRow(
                    label = "HTTP MJPEG (Browser / OBS / VLC)",
                    value = httpVideoUrl,
                    onCopy = {
                        clipboard.setText(AnnotatedString(httpVideoUrl))
                        viewModel.showToast("Copied $httpVideoUrl")
                    },
                )
                EndpointCopyRow(
                    label = "H.264 TCP (Gendev Desktop / Low Latency)",
                    value = h264TcpUrl,
                    onCopy = {
                        clipboard.setText(AnnotatedString(h264TcpUrl))
                        viewModel.showToast("Copied $h264TcpUrl")
                    },
                )
            }
        }

        // Connection Mode Selector
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ConnectionMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.connectionMode == mode,
                    onClick = { viewModel.setConnectionMode(mode) },
                    leadingIcon = {
                        Icon(
                            imageVector = when (mode) {
                                ConnectionMode.WIFI_AUTO -> Icons.Rounded.Wifi
                                ConnectionMode.DIRECT_SERVER -> Icons.Rounded.Router
                                ConnectionMode.USB_ADB -> Icons.Rounded.Usb
                                ConnectionMode.MANUAL_IP -> Icons.Rounded.Link
                            },
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = { Text(mode.label) },
                )
            }
        }

        // Auto-Discovered PCs on Local Network
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Computer,
                    title = stringResource(R.string.connect_discovered_title),
                    subtitle = "UDP 47470 + mDNS (_gendevcam._tcp.)",
                    trailing = {
                        IconButton(
                            onClick = { viewModel.startDiscovery() },
                            modifier = Modifier.testTag("scan_lan_button"),
                        ) {
                            if (state.isScanningLan) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.action_scan_lan))
                            }
                        }
                    },
                )

                if (state.discoveredPcs.isEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.connect_no_pcs),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Tip: You can also open $httpVideoUrl directly on your PC.",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                } else {
                    state.discoveredPcs.forEach { pc ->
                        val isActive = state.activeTargetHost == pc.host && state.activeTargetPort == pc.port
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (isActive) viewModel.disconnectFromPc()
                                    else viewModel.connectToPc(pc.host, pc.port, pc.name)
                                },
                            color = if (isActive) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(pc.name, style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "${pc.host}:${pc.port} • ${pc.source} • ${pc.activeSlots}/${pc.maxSlots} slots",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    text = if (isActive) "Connected" else "Connect",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isActive) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Manual IP Connection
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Link,
                    title = stringResource(R.string.connect_manual_title),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = ipDraft,
                        onValueChange = { ipDraft = it },
                        label = { Text("PC IP Address") },
                        placeholder = { Text("192.168.1.50") },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1.7f)
                            .testTag("manual_ip_input"),
                    )
                    OutlinedTextField(
                        value = portDraft,
                        onValueChange = { portDraft = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Port") },
                        singleLine = true,
                        modifier = Modifier.weight(0.9f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val port = portDraft.toIntOrNull() ?: LanStreamServer.H264_TCP_PORT
                            viewModel.connectToPc(ipDraft, port, "Manual PC")
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("manual_connect_button"),
                    ) {
                        Text(stringResource(R.string.action_connect))
                    }
                    if (!state.activeTargetHost.isNullOrBlank()) {
                        OutlinedButton(
                            onClick = { viewModel.disconnectFromPc() },
                            modifier = Modifier.height(48.dp),
                        ) {
                            Text(stringResource(R.string.action_disconnect))
                        }
                    }
                }
            }
        }

        // USB ADB Low-Latency Mode
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Cable,
                    title = stringResource(R.string.connect_usb_title),
                    subtitle = stringResource(R.string.connect_usb_desc),
                )
                EndpointCopyRow(
                    label = "Run on Windows terminal",
                    value = adbCommand,
                    onCopy = {
                        clipboard.setText(AnnotatedString(adbCommand))
                        viewModel.showToast("Copied ADB forward command")
                    },
                )
            }
        }

        // Pairing Password & Trusted PCs
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Lock,
                    title = "Pairing Password & Trusted PCs",
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = passwordDraft,
                        onValueChange = { passwordDraft = it },
                        label = { Text(stringResource(R.string.connect_pairing_password)) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = {
                            viewModel.updatePairingPassword(passwordDraft)
                            viewModel.showToast(
                                if (passwordDraft.isBlank()) "Pairing password cleared"
                                else "Pairing password saved",
                            )
                        },
                        modifier = Modifier.height(54.dp),
                    ) {
                        Text("Set")
                    }
                }

                if (state.settings.trustedPcs.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.connect_trusted_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    state.settings.trustedPcs.forEach { pc ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    Icons.Rounded.VerifiedUser,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Column {
                                    Text(pc.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                    Text("${pc.host}:${pc.port}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            TextButton(onClick = { viewModel.connectToPc(pc.host, pc.port, pc.name) }) {
                                Text("Connect")
                            }
                            IconButton(onClick = { viewModel.forgetTrustedPc(pc) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.action_forget))
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }

    if (state.showQrShowDialog) {
        val qrBitmap = remember(state.qrPayload) {
            QrCodeHelper.generatePairingBitmap(state.qrPayload, 512)
        }
        AlertDialog(
            onDismissRequest = { viewModel.setShowQrDialog(false) },
            title = { Text("Pair Gendev Webcam ${state.settings.cameraSlot}") },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (qrBitmap != null) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.White)
                                .padding(12.dp),
                        ) {
                            Image(
                                bitmap = qrBitmap.asImageBitmap(),
                                contentDescription = "Device pairing QR code",
                                modifier = Modifier.size(210.dp),
                            )
                        }
                    }
                    Text(
                        text = "Scan from Gendev Desktop to auto-connect ${state.settings.deviceName} at $h264TcpUrl",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.setShowQrDialog(false) }) {
                    Text(stringResource(R.string.action_close))
                }
            },
        )
    }

    if (state.showQrScanDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.setScanQrDialog(false) },
            title = { Text("Scanning PC Pairing QR") },
            text = {
                Text(
                    "Point your camera at the QR code shown inside Gendev Desktop on Windows. Keep the Camera tab active to scan live frames automatically.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.selectTab(com.example.model.AppTab.CAMERA)
                }) {
                    Text("Open Camera View")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.setScanQrDialog(false) }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun EndpointCopyRow(
    label: String,
    value: String,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }
        IconButton(onClick = onCopy) {
            Icon(
                imageVector = Icons.Rounded.ContentCopy,
                contentDescription = stringResource(R.string.action_copy),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
