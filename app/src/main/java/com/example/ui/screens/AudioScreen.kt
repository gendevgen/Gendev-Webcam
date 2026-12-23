package com.example.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.HeadsetMic
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.AudioInputChoice
import com.example.ui.MainUiState
import com.example.ui.WebcamViewModel
import com.example.ui.components.SegmentedAudioMeter
import com.example.ui.components.StudioCard
import com.example.ui.components.StudioSectionHeader

@Composable
fun AudioScreen(
    state: MainUiState,
    viewModel: WebcamViewModel,
    onRequestAudioPermission: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Audio Studio",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "Optional 48 kHz mono PCM audio synced to your video stream.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!state.hasAudioPermission) {
            StudioCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    StudioSectionHeader(
                        icon = Icons.Rounded.Mic,
                        title = stringResource(R.string.audio_permission_title),
                        subtitle = stringResource(R.string.audio_permission_desc),
                    )
                    Button(
                        onClick = onRequestAudioPermission,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("grant_audio_button"),
                    ) {
                        Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.action_grant_audio))
                    }
                }
            }
        }

        // Master Enable & Live Meter
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.audio_stream_toggle), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(R.string.audio_stream_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.audio.enabled,
                        onCheckedChange = { enabled ->
                            if (enabled && !state.hasAudioPermission) onRequestAudioPermission()
                            else viewModel.toggleAudioStreaming(enabled)
                        },
                        modifier = Modifier.testTag("audio_enable_switch"),
                    )
                }

                // Live Meter
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(
                                imageVector = if (state.audio.muted) Icons.Rounded.MicOff else Icons.Rounded.GraphicEq,
                                contentDescription = null,
                                tint = if (state.audio.muted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text("INPUT LEVEL", style = MaterialTheme.typography.labelMedium)
                        }
                        Text(
                            text = if (state.audio.muted) "MUTED" else "${state.audio.levelDbfs.toInt()} dBFS",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (state.audio.muted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    SegmentedAudioMeter(
                        level = state.audio.levelNormalized,
                        muted = state.audio.muted || !state.audio.isCapturing,
                    )
                }

                Button(
                    onClick = { viewModel.toggleMute() },
                    enabled = state.audio.enabled || state.audio.monitorEnabled,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("audio_mute_button"),
                ) {
                    Icon(
                        imageVector = if (state.audio.muted) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(if (state.audio.muted) "Unmute Microphone" else "Mute Microphone")
                }
            }
        }

        // Input Source Selection
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                StudioSectionHeader(
                    icon = Icons.Rounded.HeadsetMic,
                    title = stringResource(R.string.audio_source_title),
                )
                AudioInputChoice.entries.forEach { source ->
                    val available = state.audio.availableSources.contains(source)
                    val selected = state.audio.source == source
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = available) { viewModel.setAudioSource(source) },
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = when (source) {
                                    AudioInputChoice.PHONE_MIC -> Icons.Rounded.Mic
                                    AudioInputChoice.EXTERNAL_WIRED -> Icons.Rounded.HeadsetMic
                                    AudioInputChoice.BLUETOOTH -> Icons.Rounded.BluetoothAudio
                                },
                                contentDescription = null,
                                tint = if (available) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = source.label,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (available) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                                )
                                Text(
                                    text = if (available) source.description else "Not currently connected",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            RadioButton(
                                selected = selected,
                                enabled = available,
                                onClick = { viewModel.setAudioSource(source) },
                            )
                        }
                    }
                }
            }
        }

        // Gain, A/V Sync Offset & Monitoring
        StudioCard {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            Text(stringResource(R.string.audio_gain_title), style = MaterialTheme.typography.titleMedium)
                        }
                        Text("${(state.audio.gain * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = state.audio.gain,
                        onValueChange = { viewModel.setAudioGain(it) },
                        valueRange = 0f..2.5f,
                    )
                }

                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            Text(stringResource(R.string.audio_sync_title), style = MaterialTheme.typography.titleMedium)
                        }
                        Text("${state.audio.syncOffsetMs} ms", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Slider(
                        value = state.audio.syncOffsetMs.toFloat(),
                        onValueChange = { viewModel.setAudioSyncOffset(it.toInt()) },
                        valueRange = -150f..150f,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.Headphones, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                        Column {
                            Text(stringResource(R.string.audio_monitor_title), style = MaterialTheme.typography.titleMedium)
                            Text(
                                stringResource(R.string.audio_monitor_warning),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Switch(
                        checked = state.audio.monitorEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled && !state.hasAudioPermission) onRequestAudioPermission()
                            else viewModel.toggleAudioMonitor(enabled)
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}
