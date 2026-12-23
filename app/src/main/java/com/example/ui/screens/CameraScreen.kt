package com.example.ui.screens

import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.RotateRight
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.engine.LanStreamServer
import com.example.model.FpsOption
import com.example.model.OrientationMode
import com.example.model.PerformanceProfile
import com.example.model.QualityMode
import com.example.model.ResolutionOption
import com.example.ui.MainUiState
import com.example.ui.WebcamViewModel
import com.example.ui.components.HudMetricPill
import com.example.ui.components.LiveTallyBadge
import java.util.concurrent.Executors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraScreen(
    state: MainUiState,
    viewModel: WebcamViewModel,
    onRequestCameraPermission: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose { analysisExecutor.shutdown() }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
            ) {
                if (state.isFullscreen) viewModel.toggleFullscreen()
            },
    ) {
        if (state.hasCameraPermission) {
            val previewView = remember {
                PreviewView(context).apply {
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }
            }

            LaunchedEffect(
                state.camera.isFrontCamera,
                state.camera.resolution,
                state.camera.orientationMode,
                state.hasCameraPermission,
            ) {
                val future = ProcessCameraProvider.getInstance(context)
                future.addListener(
                    {
                        runCatching {
                            val provider = future.get()
                            val selector = if (state.camera.isFrontCamera) {
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            } else {
                                CameraSelector.DEFAULT_BACK_CAMERA
                            }

                            val res = state.camera.resolution
                            val targetSize = if (state.camera.orientationMode == OrientationMode.PORTRAIT) {
                                Size(res.height, res.width)
                            } else {
                                Size(res.width, res.height)
                            }
                            val resSelector = ResolutionSelector.Builder()
                                .setResolutionStrategy(
                                    ResolutionStrategy(
                                        targetSize,
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                                    ),
                                )
                                .build()

                            val preview = Preview.Builder()
                                .setResolutionSelector(resSelector)
                                .build()
                                .also {
                                    it.surfaceProvider = previewView.surfaceProvider
                                }

                            val analysis = ImageAnalysis.Builder()
                                .setResolutionSelector(resSelector)
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                                .build()
                                .also { ia ->
                                    ia.setAnalyzer(analysisExecutor) { proxy ->
                                        viewModel.onCameraFrame(proxy)
                                    }
                                }

                            provider.unbindAll()
                            val cam = provider.bindToLifecycle(
                                lifecycleOwner,
                                selector,
                                preview,
                                analysis,
                            )
                            viewModel.attachCamera(cam)
                        }
                    },
                    ContextCompat.getMainExecutor(context),
                )
            }

            AndroidView(
                factory = { previewView },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        rotationZ = state.camera.rotationDegrees.toFloat()
                        scaleX = if (state.camera.mirror) -1f else 1f
                    },
            )

            // Software brightness boost preview overlay (matching studio monitor exposure)
            if (state.camera.brightnessBoost != 0f) {
                val overlayColor = if (state.camera.brightnessBoost > 0f) {
                    Color.White.copy(alpha = state.camera.brightnessBoost * 0.35f)
                } else {
                    Color.Black.copy(alpha = (-state.camera.brightnessBoost) * 0.65f)
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(overlayColor),
                )
            }

            // Privacy shutter curtain
            AnimatedVisibility(
                visible = state.camera.privacyShutter,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xF0090C10)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.VisibilityOff,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(48.dp),
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.privacy_curtain_title),
                            style = MaterialTheme.typography.headlineSmall,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.privacy_curtain_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFF94A3B8),
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(18.dp))
                        Button(onClick = { viewModel.togglePrivacyShutter() }) {
                            Text("Resume Video")
                        }
                    }
                }
            }
        } else {
            // Permission-missing hero state with generated broadcast studio artwork
            Image(
                painter = painterResource(id = R.drawable.img_studio_camera_hero_1798000163801),
                contentDescription = "Broadcast camera studio background",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color(0xAA090C10),
                                Color(0xCC090C10),
                                Color(0xF2090C10),
                            ),
                        ),
                    ),
            )
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Videocam,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(30.dp),
                    )
                }
                Spacer(Modifier.height(18.dp))
                Text(
                    text = stringResource(R.string.camera_permission_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.camera_permission_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFCBD5E1),
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(22.dp))
                Button(
                    onClick = onRequestCameraPermission,
                    modifier = Modifier
                        .height(52.dp)
                        .testTag("grant_camera_button"),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Rounded.Videocam, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.action_grant_camera))
                }
            }
        }

        // Top HUD Gradient & Controls
        AnimatedVisibility(
            visible = !state.isFullscreen,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xD9090C10), Color(0x66090C10), Color.Transparent),
                        ),
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    LiveTallyBadge(
                        isLive = state.isLive,
                        slotNumber = state.settings.cameraSlot,
                        isPrivacy = state.camera.privacyShutter,
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        HudIconAction(
                            icon = if (state.camera.torchEnabled) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                            contentDescription = stringResource(R.string.action_toggle_torch),
                            active = state.camera.torchEnabled,
                            enabled = state.hasCameraPermission && state.camera.hasFlash && !state.camera.isFrontCamera,
                            testTag = "torch_button",
                            onClick = { viewModel.toggleTorch() },
                        )
                        HudIconAction(
                            icon = Icons.Rounded.Cameraswitch,
                            contentDescription = stringResource(R.string.action_switch_lens),
                            enabled = state.hasCameraPermission,
                            testTag = "switch_camera_button",
                            onClick = { viewModel.switchLens() },
                        )
                        HudIconAction(
                            icon = Icons.Rounded.ScreenRotation,
                            contentDescription = "Orientation: ${state.camera.orientationMode.label}",
                            active = state.camera.orientationMode != OrientationMode.AUTO,
                            testTag = "orientation_button",
                            onClick = { viewModel.cycleOrientationMode() },
                        )
                        HudIconAction(
                            icon = Icons.Rounded.Fullscreen,
                            contentDescription = stringResource(R.string.action_fullscreen),
                            testTag = "fullscreen_button",
                            onClick = { viewModel.toggleFullscreen() },
                        )
                    }
                }

                // Compact live broadcast telemetry strip
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HudMetricPill(
                        label = "RES",
                        value = "${state.camera.resolution.shortLabel}·${state.camera.orientationMode.shortLabel}",
                        accent = Color(0xFFF1F5F9),
                    )
                    HudMetricPill(
                        label = "FPS",
                        value = if (state.isLive) "${state.telemetry.actualFps.toInt()}" else "—",
                        accent = if (state.isLive) MaterialTheme.colorScheme.secondary else Color(0xFF94A3B8),
                    )
                    HudMetricPill(
                        label = "Q",
                        value = "${state.telemetry.adaptiveQuality}",
                        accent = MaterialTheme.colorScheme.primary,
                    )
                    if (state.telemetry.wakeLockActive) {
                        HudMetricPill(
                            label = "WAKE",
                            value = "ON",
                            accent = MaterialTheme.colorScheme.secondary,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    HudMetricPill(
                        label = "BAT",
                        value = "${state.telemetry.batteryPercent}%",
                        accent = if (state.telemetry.batteryPercent <= 15) MaterialTheme.colorScheme.error else Color(0xFFF1F5F9),
                    )
                }
            }
        }

        // Bottom Studio Deck
        AnimatedVisibility(
            visible = !state.isFullscreen,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0xAA090C10), Color(0xEC090C10)),
                        ),
                    )
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // LAN endpoint quick status line
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        color = Color(0xBB10151D),
                        shape = RoundedCornerShape(999.dp),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            Color.White.copy(alpha = 0.14f),
                        ),
                    ) {
                        Text(
                            text = if (state.telemetry.connectedClients > 0) {
                                "${state.telemetry.connectedClients} client(s) • ${state.telemetry.actualBitrateKbps} kbps • ${state.settings.deviceName}"
                            } else {
                                "LAN ${state.telemetry.localIp}:${LanStreamServer.H264_TCP_PORT} • HTTP :${LanStreamServer.HTTP_MJPEG_PORT}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFCBD5E1),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }

                // Primary action row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    // Quick Mirror & Rotate & Privacy
                    HudIconAction(
                        icon = Icons.Rounded.RotateRight,
                        contentDescription = stringResource(R.string.action_rotate),
                        testTag = "rotate_button",
                        onClick = { viewModel.rotateNext() },
                    )
                    HudIconAction(
                        icon = Icons.Rounded.Flip,
                        contentDescription = stringResource(R.string.action_mirror),
                        active = state.camera.mirror,
                        testTag = "mirror_button",
                        onClick = { viewModel.toggleMirror() },
                    )

                    // Primary START CAMERA / STOP button
                    Button(
                        onClick = {
                            if (!state.hasCameraPermission) {
                                onRequestCameraPermission()
                            } else {
                                viewModel.toggleStreaming()
                            }
                        },
                        modifier = Modifier
                            .height(54.dp)
                            .testTag("start_stop_camera_button"),
                        shape = RoundedCornerShape(999.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (state.isLive) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            contentColor = if (state.isLive) Color.White else MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Icon(
                            imageVector = if (state.isLive) Icons.Rounded.Stop else Icons.Rounded.Videocam,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (state.isLive) {
                                stringResource(R.string.action_stop_camera).uppercase()
                            } else {
                                stringResource(R.string.action_start_camera).uppercase()
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                        )
                    }

                    HudIconAction(
                        icon = if (state.audio.muted || !state.audio.enabled) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        contentDescription = if (state.audio.muted) stringResource(R.string.action_unmute) else stringResource(R.string.action_mute),
                        active = state.audio.enabled && !state.audio.muted,
                        testTag = "quick_mute_button",
                        onClick = {
                            if (!state.audio.enabled) viewModel.toggleAudioStreaming(true)
                            else viewModel.toggleMute()
                        },
                    )
                    HudIconAction(
                        icon = Icons.Rounded.Tune,
                        contentDescription = stringResource(R.string.action_controls),
                        active = state.showControlsSheet,
                        testTag = "camera_controls_button",
                        onClick = { viewModel.setControlsSheetVisible(true) },
                    )
                }
            }
        }

        // Fullscreen exit hint pill
        if (state.isFullscreen) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(14.dp)
                    .clickable { viewModel.toggleFullscreen() },
                color = Color(0x99090C10),
                shape = CircleShape,
            ) {
                Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.FullscreenExit,
                        contentDescription = stringResource(R.string.action_fullscreen),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }

    if (state.showControlsSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { viewModel.setControlsSheetVisible(false) },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            CameraControlsSheetContent(
                state = state,
                viewModel = viewModel,
                onDismiss = { viewModel.setControlsSheetVisible(false) },
            )
        }
    }
}

@Composable
private fun HudIconAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    testTag: String,
    active: Boolean = false,
    enabled: Boolean = true,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.testTag(testTag),
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(
                    when {
                        active -> MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                        else -> Color(0x990B0F14)
                    },
                )
                .border(
                    width = 1.dp,
                    color = when {
                        active -> MaterialTheme.colorScheme.primary
                        else -> Color.White.copy(alpha = 0.16f)
                    },
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = when {
                    !enabled -> Color(0xFF64748B)
                    active -> MaterialTheme.colorScheme.primary
                    else -> Color(0xFFF1F5F9)
                },
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CameraControlsSheetContent(
    state: MainUiState,
    viewModel: WebcamViewModel,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Camera & Quality", style = MaterialTheme.typography.headlineSmall)
            IconButton(onClick = onDismiss) {
                Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.action_close))
            }
        }

        // Performance Profiles
        Text("Performance Profile", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PerformanceProfile.entries.forEach { profile ->
                FilterChip(
                    selected = state.camera.profile == profile,
                    onClick = { viewModel.setPerformanceProfile(profile) },
                    label = { Text(profile.label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.primary,
                    ),
                )
            }
        }

        // Resolution & FPS
        Text("Resolution", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ResolutionOption.entries.forEach { res ->
                FilterChip(
                    selected = state.camera.resolution == res,
                    onClick = { viewModel.setResolution(res) },
                    label = { Text(res.shortLabel) },
                )
            }
        }

        Text("Orientation (Landscape / Portrait)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OrientationMode.entries.forEach { ori ->
                FilterChip(
                    selected = state.camera.orientationMode == ori,
                    onClick = { viewModel.setOrientationMode(ori) },
                    label = { Text(ori.label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.primary,
                    ),
                )
            }
        }

        Text("Live Sync Quality", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QualityMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.camera.qualityMode == mode,
                    onClick = { viewModel.setQualityMode(mode) },
                    label = { Text(mode.label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.primary,
                    ),
                )
            }
        }

        Text("Frame Rate", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FpsOption.entries.forEach { fps ->
                val enabled = fps != FpsOption.FPS_60 || state.camera.supports60Fps
                FilterChip(
                    selected = state.camera.fps == fps,
                    enabled = enabled,
                    onClick = { viewModel.setFps(fps) },
                    label = {
                        Text(
                            if (fps == FpsOption.FPS_60 && !state.camera.supports60Fps) "60 FPS (N/A)"
                            else fps.label,
                        )
                    },
                )
            }
        }

        // Zoom
        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Zoom", style = MaterialTheme.typography.labelLarge)
                Text("${String.format("%.1f", state.camera.zoomRatio)}×", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = state.camera.zoomRatio,
                onValueChange = { viewModel.setZoom(it) },
                valueRange = state.camera.minZoomRatio..state.camera.maxZoomRatio.coerceAtLeast(state.camera.minZoomRatio + 0.5f),
            )
        }

        // Exposure EV
        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Exposure Compensation", style = MaterialTheme.typography.labelLarge)
                Text("${state.camera.exposureIndex} EV", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = state.camera.exposureIndex.toFloat(),
                onValueChange = { viewModel.setExposureIndex(it.toInt()) },
                valueRange = state.camera.minExposureIndex.toFloat()..state.camera.maxExposureIndex.toFloat().coerceAtLeast(state.camera.minExposureIndex.toFloat() + 1f),
            )
        }

        // Brightness Trim
        Column {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Brightness Trim", style = MaterialTheme.typography.labelLarge)
                Text("${(state.camera.brightnessBoost * 100).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = state.camera.brightnessBoost,
                onValueChange = { viewModel.setBrightnessBoost(it) },
                valueRange = -0.4f..0.4f,
            )
        }

        // Focus mode
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.CenterFocusStrong, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Column {
                    Text("Continuous Autofocus", style = MaterialTheme.typography.titleMedium)
                    Text("Switch off for manual focus lock", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Switch(
                checked = state.camera.autoFocus,
                onCheckedChange = { viewModel.toggleAutoFocus() },
            )
        }

        if (!state.camera.autoFocus) {
            Slider(
                value = state.camera.manualFocusDistance,
                onValueChange = { viewModel.setManualFocus(it) },
                valueRange = 0f..1f,
            )
        }

        // Remote Wake-Up & Keep Awake
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Bolt, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                Column {
                    Text("Wake-Up & Keep Awake", style = MaterialTheme.typography.titleMedium)
                    Text("Prevent Wi-Fi sleep & allow PC remote wake", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Switch(
                checked = state.settings.remoteWakeEnabled,
                onCheckedChange = {
                    viewModel.updateRemoteWakeEnabled(it)
                    viewModel.updateKeepScreenAwake(it)
                },
            )
        }

        // Privacy Shutter
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.VideocamOff, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary)
                Column {
                    Text("Privacy Shutter", style = MaterialTheme.typography.titleMedium)
                    Text("Pause outbound video immediately", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Switch(
                checked = state.camera.privacyShutter,
                onCheckedChange = { viewModel.togglePrivacyShutter() },
            )
        }
    }
}
