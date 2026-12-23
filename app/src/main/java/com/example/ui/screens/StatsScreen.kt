package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.PerformanceProfile
import com.example.model.ThemePreference
import com.example.ui.MainUiState
import com.example.ui.WebcamViewModel
import com.example.ui.components.SparklineChart
import com.example.ui.components.StudioCard
import com.example.ui.components.StudioSectionHeader

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StatsScreen(
    state: MainUiState,
    viewModel: WebcamViewModel,
    modifier: Modifier = Modifier,
) {
    var presetName by remember { mutableStateOf("") }
    val t = state.telemetry

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Diagnostics",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "Real-time hardware encoding, network latency, and performance profiles.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Hardware Codec Pipeline
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Memory,
                    title = stringResource(R.string.stats_codec_title),
                    subtitle = state.codecInfo.codecName,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BadgePill(
                        label = if (state.codecInfo.isHardwareAccelerated) "HW Accelerated" else "SW Fallback",
                        highlight = state.codecInfo.isHardwareAccelerated,
                    )
                    BadgePill(
                        label = "Max ${state.codecInfo.maxWidth}×${state.codecInfo.maxHeight}",
                        highlight = true,
                    )
                    BadgePill(
                        label = "${state.codecInfo.maxFps} FPS cap",
                        highlight = state.codecInfo.maxFps >= 60,
                    )
                    if (state.codecInfo.supportsLowLatency) {
                        BadgePill(label = "Low-Latency Mode", highlight = true)
                    }
                }
            }
        }

        // Live Telemetry Grid
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MetricTile(
                title = "FPS",
                value = if (state.isLive) String.format("%.1f", t.actualFps) else "0.0",
                sub = "Target ${state.camera.fps.fps}",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                title = "BITRATE",
                value = "${t.actualBitrateKbps}",
                sub = "kbps (cap ${t.targetBitrateKbps})",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                title = "RTT",
                value = if (t.rttMs > 0) "${t.rttMs}ms" else "—",
                sub = t.networkQualityLabel,
                modifier = Modifier.weight(1f),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            MetricTile(
                title = "ENCODE",
                value = "${String.format("%.1f", t.encodeTimeMs)}ms",
                sub = "Drops ${String.format("%.2f", t.dropPercent)}%",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                title = "RAM / CPU",
                value = "${t.ramUsedMb}MB",
                sub = "CPU ${t.cpuLoadPercent}%",
                modifier = Modifier.weight(1f),
            )
            MetricTile(
                title = "BATTERY",
                value = "${t.batteryPercent}%",
                sub = "${String.format("%.1f", t.batteryTempC)}°C${if (t.isCharging) " ⚡" else ""}",
                modifier = Modifier.weight(1f),
            )
        }

        // Sparklines
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.NetworkCheck,
                    title = stringResource(R.string.stats_perf_title),
                    subtitle = "Wi-Fi ${t.wifiRssiDbm} dBm • Link ${t.linkSpeedMbps} Mbps • IP ${t.localIp}",
                )
                Text("Frame Rate Stability (FPS)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SparklineChart(
                    values = t.fpsHistory,
                    lineColor = MaterialTheme.colorScheme.secondary,
                )
                Text("Outbound Bitrate (kbps)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SparklineChart(
                    values = t.bitrateHistory,
                    lineColor = MaterialTheme.colorScheme.primary,
                )
            }
        }

        // Performance Profiles
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Speed,
                    title = stringResource(R.string.stats_profiles_title),
                )
                PerformanceProfile.entries.forEach { profile ->
                    val selected = state.camera.profile == profile
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.setPerformanceProfile(profile) },
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(profile.label, style = MaterialTheme.typography.titleMedium)
                                Text(profile.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (selected) {
                                Text("ACTIVE", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }

        // Camera Presets
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.BookmarkAdd,
                    title = stringResource(R.string.stats_presets_title),
                    subtitle = "Save lens, resolution, FPS, exposure & zoom",
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = presetName,
                        onValueChange = { presetName = it },
                        label = { Text("Preset name") },
                        placeholder = { Text("Desk Overhead") },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("preset_name_input"),
                    )
                    Button(
                        onClick = {
                            viewModel.saveCurrentPreset(presetName)
                            presetName = ""
                        },
                        modifier = Modifier
                            .height(54.dp)
                            .testTag("save_preset_button"),
                    ) {
                        Text("Save")
                    }
                }

                if (state.settings.presets.isEmpty()) {
                    Text(
                        "No saved presets yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    state.settings.presets.forEach { preset ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                .clickable { viewModel.applyPreset(preset) }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(preset.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${if (preset.isFrontCamera) "Front" else "Rear"} • ${preset.resolution.shortLabel} @ ${preset.fps.fps} • ${String.format("%.1f", preset.zoomRatio)}×",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = { viewModel.deletePreset(preset.id) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete preset")
                            }
                        }
                    }
                }
            }
        }

        // Settings & Theme
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.Tune,
                    title = stringResource(R.string.stats_settings_title),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Palette, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(stringResource(R.string.stats_theme_title), style = MaterialTheme.typography.titleMedium)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemePreference.entries.forEach { theme ->
                        FilterChip(
                            selected = state.settings.themePreference == theme,
                            onClick = { viewModel.updateTheme(theme) },
                            label = { Text(theme.label) },
                        )
                    }
                }

                SettingSwitchRow(
                    title = stringResource(R.string.stats_keep_awake),
                    checked = state.settings.keepScreenAwake,
                    onCheckedChange = { viewModel.updateKeepScreenAwake(it) },
                )
                SettingSwitchRow(
                    title = stringResource(R.string.stats_auto_reconnect),
                    checked = state.settings.autoReconnect,
                    onCheckedChange = { viewModel.updateAutoReconnect(it) },
                )
                SettingSwitchRow(
                    title = stringResource(R.string.stats_adaptive_bitrate),
                    checked = state.settings.adaptiveBitrate,
                    onCheckedChange = { viewModel.updateAdaptiveBitrate(it) },
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.BatteryChargingFull, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.stats_open_source_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun MetricTile(
    title: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f)),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            Text(sub, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun BadgePill(label: String, highlight: Boolean) {
    Surface(
        color = if (highlight) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(999.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlight) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
