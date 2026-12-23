package com.example

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.model.AppTab
import com.example.model.OrientationMode
import com.example.ui.WebcamViewModel
import com.example.ui.screens.AudioScreen
import com.example.ui.screens.CameraScreen
import com.example.ui.screens.ConnectScreen
import com.example.ui.screens.StatsScreen
import com.example.ui.theme.GendevWebcamTheme

class MainActivity : ComponentActivity() {

    private val viewModel: WebcamViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        syncPermissions()

        setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()

            LaunchedEffect(state.settings.keepScreenAwake) {
                if (state.settings.keepScreenAwake) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            LaunchedEffect(state.camera.orientationMode) {
                requestedOrientation = when (state.camera.orientationMode) {
                    OrientationMode.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    OrientationMode.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    OrientationMode.AUTO -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                }
            }

            LaunchedEffect(state.wakePulseTimestamp) {
                if (state.wakePulseTimestamp > 0L) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        setTurnScreenOn(true)
                        setShowWhenLocked(true)
                    } else {
                        @Suppress("DEPRECATION")
                        window.addFlags(
                            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
                        )
                    }
                }
            }

            val permissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions(),
            ) {
                syncPermissions()
            }

            val requestCamera = {
                val perms = mutableListOf(Manifest.permission.CAMERA)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                permissionLauncher.launch(perms.toTypedArray())
            }

            val requestAudio = {
                permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            }

            val snackbarHostState = remember { SnackbarHostState() }
            LaunchedEffect(state.toastMessage) {
                state.toastMessage?.let { msg ->
                    snackbarHostState.showSnackbar(msg)
                    viewModel.clearToast()
                }
            }

            BackHandler(enabled = state.activeTab != AppTab.CAMERA || state.isFullscreen) {
                if (state.isFullscreen) viewModel.toggleFullscreen()
                else viewModel.selectTab(AppTab.CAMERA)
            }

            GendevWebcamTheme(themePreference = state.settings.themePreference) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val useRail = maxWidth >= 680.dp && !state.isFullscreen

                    Scaffold(
                        modifier = Modifier.fillMaxSize(),
                        contentWindowInsets = WindowInsets.safeDrawing,
                        snackbarHost = { SnackbarHost(snackbarHostState) },
                        containerColor = MaterialTheme.colorScheme.background,
                        bottomBar = {
                            if (!useRail && !state.isFullscreen) {
                                GendevBottomBar(
                                    activeTab = state.activeTab,
                                    onSelect = { viewModel.selectTab(it) },
                                )
                            }
                        },
                    ) { innerPadding ->
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding),
                        ) {
                            if (useRail) {
                                GendevNavRail(
                                    activeTab = state.activeTab,
                                    onSelect = { viewModel.selectTab(it) },
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .windowInsetsPadding(WindowInsets.safeDrawing),
                                )
                            }

                            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                                when (state.activeTab) {
                                    AppTab.CAMERA -> CameraScreen(
                                        state = state,
                                        viewModel = viewModel,
                                        onRequestCameraPermission = requestCamera,
                                    )

                                    AppTab.CONNECT -> ConnectScreen(
                                        state = state,
                                        viewModel = viewModel,
                                        onRequestCameraPermission = requestCamera,
                                    )

                                    AppTab.AUDIO -> AudioScreen(
                                        state = state,
                                        viewModel = viewModel,
                                        onRequestAudioPermission = requestAudio,
                                    )

                                    AppTab.STATS -> StatsScreen(
                                        state = state,
                                        viewModel = viewModel,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        syncPermissions()
    }

    private fun syncPermissions() {
        val cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val aud = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        viewModel.setPermissions(cameraGranted = cam, audioGranted = aud)
    }
}

@Composable
private fun GendevBottomBar(
    activeTab: AppTab,
    onSelect: (AppTab) -> Unit,
) {
    NavigationBar(
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
    ) {
        AppTab.entries.forEach { tab ->
            val selected = activeTab == tab
            val label = stringResource(tabLabelRes(tab))
            NavigationBarItem(
                selected = selected,
                onClick = { onSelect(tab) },
                icon = {
                    Icon(
                        imageVector = tabIcon(tab, selected),
                        contentDescription = label,
                    )
                },
                label = { Text(label) },
                modifier = Modifier.testTag("nav_${tab.name.lowercase()}"),
            )
        }
    }
}

@Composable
private fun GendevNavRail(
    activeTab: AppTab,
    onSelect: (AppTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavigationRail(
        modifier = modifier,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        AppTab.entries.forEach { tab ->
            val selected = activeTab == tab
            val label = stringResource(tabLabelRes(tab))
            NavigationRailItem(
                selected = selected,
                onClick = { onSelect(tab) },
                icon = {
                    Icon(
                        imageVector = tabIcon(tab, selected),
                        contentDescription = label,
                    )
                },
                label = { Text(label) },
                modifier = Modifier.testTag("rail_${tab.name.lowercase()}"),
            )
        }
    }
}

private fun tabLabelRes(tab: AppTab): Int = when (tab) {
    AppTab.CAMERA -> R.string.nav_camera
    AppTab.CONNECT -> R.string.nav_connect
    AppTab.AUDIO -> R.string.nav_audio
    AppTab.STATS -> R.string.nav_stats
}

private fun tabIcon(tab: AppTab, selected: Boolean) = when (tab) {
    AppTab.CAMERA -> if (selected) Icons.Rounded.Videocam else Icons.Outlined.Videocam
    AppTab.CONNECT -> if (selected) Icons.Rounded.Devices else Icons.Outlined.Devices
    AppTab.AUDIO -> if (selected) Icons.Rounded.GraphicEq else Icons.Outlined.GraphicEq
    AppTab.STATS -> if (selected) Icons.Rounded.Insights else Icons.Outlined.Insights
}
