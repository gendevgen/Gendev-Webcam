package com.example.ui

import android.app.Application
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Range
import androidx.camera.core.Camera
import androidx.camera.core.ImageProxy
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.StoredSettings
import com.example.data.WebcamPreferences
import com.example.engine.AudioCaptureEngine
import com.example.engine.HardwareVideoEncoder
import com.example.engine.LanDiscoveryManager
import com.example.engine.LanStreamServer
import com.example.engine.QrCodeHelper
import com.example.engine.SystemTelemetryCollector
import com.example.engine.WebcamForegroundService
import com.example.engine.YuvFrameConverter
import com.example.model.AppTab
import com.example.model.AudioControlState
import com.example.model.AudioInputChoice
import com.example.model.CameraControlState
import com.example.model.CameraPreset
import com.example.model.ConnectionMode
import com.example.model.DiscoveredPc
import com.example.model.FpsOption
import com.example.model.HardwareCodecInfo
import com.example.model.OrientationMode
import com.example.model.PerformanceProfile
import com.example.model.QualityMode
import com.example.model.ResolutionOption
import com.example.model.StreamConnectionState
import com.example.model.StreamTelemetry
import com.example.model.ThemePreference
import com.example.model.TrustedPc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class MainUiState(
    val activeTab: AppTab = AppTab.CAMERA,
    val settings: StoredSettings = StoredSettings(),
    val connectionMode: ConnectionMode = ConnectionMode.WIFI_AUTO,
    val connectionState: StreamConnectionState = StreamConnectionState.IDLE,
    val statusMessage: String = "Ready to stream on local Wi-Fi or USB",
    val isLive: Boolean = false,
    val isFullscreen: Boolean = false,
    val connectedPcLabel: String? = null,
    val activeTargetHost: String? = null,
    val activeTargetPort: Int = LanStreamServer.H264_TCP_PORT,
    val camera: CameraControlState = CameraControlState(),
    val audio: AudioControlState = AudioControlState(),
    val codecInfo: HardwareCodecInfo = HardwareCodecInfo(),
    val telemetry: StreamTelemetry = StreamTelemetry(),
    val discoveredPcs: List<DiscoveredPc> = emptyList(),
    val isScanningLan: Boolean = false,
    val showControlsSheet: Boolean = false,
    val showQrShowDialog: Boolean = false,
    val showQrScanDialog: Boolean = false,
    val qrPayload: String = "",
    val hasCameraPermission: Boolean = false,
    val hasAudioPermission: Boolean = false,
    val wakePulseTimestamp: Long = 0L,
    val toastMessage: String? = null,
)

class WebcamViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = WebcamPreferences(application)
    private val telemetryCollector = SystemTelemetryCollector(application)
    private val yuvConverter = YuvFrameConverter()

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    @Volatile
    private var boundCamera: Camera? = null

    private val framesThisSecond = AtomicLong(0)
    private val totalFramesCounter = AtomicLong(0)
    private val droppedFramesCounter = AtomicLong(0)
    private val latestEncodeMs = AtomicLong(0)
    private var streamStartTimeMs = 0L
    private var lastMjpegSentNs = 0L
    private var adaptiveJpegQuality = 78
    private var reconnectJob: Job? = null
    private var telemetryJob: Job? = null
    private var qrScanLocked = false

    private val videoEncoder = HardwareVideoEncoder(
        onEncodedUnit = { data, ptsUs, isKey, encodeMs ->
            latestEncodeMs.set((encodeMs * 100f).toLong())
            streamServer.broadcastVideo(data, ptsUs, isKey)
        },
        onConfigUnit = { spsPps ->
            streamServer.broadcastConfig(spsPps)
        },
    )

    private val streamServer: LanStreamServer = LanStreamServer(
        statusJsonProvider = { buildStatusJson().toString() },
        onRemoteCommand = ::handleRemoteCommand,
        onClientCountChanged = { count ->
            discoveryManager.isConnectedToPc = count > 0
            _uiState.update { state ->
                val newConnState = when {
                    !state.isLive -> StreamConnectionState.IDLE
                    count > 0 -> StreamConnectionState.STREAMING
                    else -> StreamConnectionState.LISTENING
                }
                state.copy(
                    connectionState = newConnState,
                    telemetry = state.telemetry.copy(connectedClients = count),
                    statusMessage = when {
                        count > 0 -> "$count receiver${if (count > 1) "s" else ""} connected"
                        state.isLive -> "Waiting for PC receiver on port ${LanStreamServer.H264_TCP_PORT}"
                        else -> "Standby"
                    },
                )
            }
        },
        onRttUpdated = { rtt ->
            _uiState.update { it.copy(telemetry = it.telemetry.copy(rttMs = rtt)) }
        },
        onCongestionDetected = { _ ->
            if (_uiState.value.settings.adaptiveBitrate && _uiState.value.isLive) {
                val lowered = (videoEncoder.currentBitrateKbps * 0.85f).toInt().coerceAtLeast(600)
                videoEncoder.updateBitrate(lowered)
                _uiState.update {
                    it.copy(telemetry = it.telemetry.copy(targetBitrateKbps = lowered))
                }
            }
        },
        getCachedConfig = { videoEncoder.cachedSpsPps },
        requestKeyFrame = { videoEncoder.requestKeyFrame() },
    )

    private val autoConnectAttemptedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val discoveryManager = LanDiscoveryManager(
        context = application,
        onPcsUpdated = { pcs ->
            _uiState.update { it.copy(discoveredPcs = pcs) }
        },
        onPcDiscovered = { pc ->
            val state = _uiState.value
            if (!state.settings.autoReconnect) return@LanDiscoveryManager
            if (state.connectionState == StreamConnectionState.CONNECTING) return@LanDiscoveryManager
            if (streamServer.isOutboundConnectedTo(pc.host, pc.port)) return@LanDiscoveryManager
            val now = System.currentTimeMillis()
            val last = autoConnectAttemptedAt[pc.id] ?: 0L
            if (now - last < 1500L) return@LanDiscoveryManager
            autoConnectAttemptedAt[pc.id] = now
            viewModelScope.launch(Dispatchers.Main) {
                connectToPc(pc.host, pc.port, pc.name)
            }
        },
        onWakeRequested = { host, port, name ->
            if (_uiState.value.settings.remoteWakeEnabled) {
                viewModelScope.launch(Dispatchers.Main) {
                    handleWakeRequest(host, port, name)
                }
            }
        },
    )

    private val audioEngine = AudioCaptureEngine(
        context = application,
        onLevelUpdate = { norm, dbfs ->
            _uiState.update {
                it.copy(audio = it.audio.copy(levelNormalized = norm, levelDbfs = dbfs))
            }
        },
        onPcmFrame = { pcm, ptsUs ->
            if (_uiState.value.isLive && _uiState.value.audio.enabled && !_uiState.value.audio.muted) {
                streamServer.broadcastAudio(pcm, ptsUs)
            }
        },
    )

    init {
        WebcamForegroundService.onStopRequested = { stopStreaming() }
        val codecInfo = HardwareVideoEncoder.queryCapabilities()
        val supports60 = detect60FpsSupport(application)
        val audioSources = audioEngine.queryAvailableSources()
        _uiState.update {
            it.copy(
                codecInfo = codecInfo,
                camera = it.camera.copy(supports60Fps = supports60),
                audio = it.audio.copy(availableSources = audioSources),
            )
        }

        viewModelScope.launch {
            prefs.settingsFlow.collect { stored ->
                _uiState.update { state ->
                    val updatedQr = buildPairingQrPayload(
                        ip = state.telemetry.localIp,
                        name = stored.deviceName,
                        slot = stored.cameraSlot,
                        requiresPassword = stored.pairingPassword.isNotBlank(),
                    )
                    state.copy(
                        settings = stored,
                        camera = if (!state.isLive) {
                            state.camera.copy(
                                resolution = stored.resolution,
                                fps = stored.fps,
                                profile = stored.profile,
                                qualityMode = stored.qualityMode,
                                orientationMode = stored.orientationMode,
                            )
                        } else {
                            state.camera.copy(
                                qualityMode = stored.qualityMode,
                                orientationMode = stored.orientationMode,
                            )
                        },
                        qrPayload = updatedQr,
                    )
                }
            }
        }

        streamServer.start()
        startDiscovery()
        startTelemetryLoop()
    }

    fun selectTab(tab: AppTab) {
        _uiState.update { it.copy(activeTab = tab, isFullscreen = false) }
    }

    fun setPermissions(cameraGranted: Boolean, audioGranted: Boolean) {
        _uiState.update {
            it.copy(hasCameraPermission = cameraGranted, hasAudioPermission = audioGranted)
        }
        if (audioGranted && _uiState.value.audio.enabled && !_uiState.value.audio.isCapturing) {
            startAudioInternal()
        }
    }

    fun toggleFullscreen() {
        _uiState.update { it.copy(isFullscreen = !it.isFullscreen) }
    }

    fun setControlsSheetVisible(visible: Boolean) {
        _uiState.update { it.copy(showControlsSheet = visible) }
    }

    fun setShowQrDialog(visible: Boolean) {
        val state = _uiState.value
        val payload = buildPairingQrPayload(
            ip = state.telemetry.localIp,
            name = state.settings.deviceName,
            slot = state.settings.cameraSlot,
            requiresPassword = state.settings.pairingPassword.isNotBlank(),
        )
        _uiState.update { it.copy(showQrShowDialog = visible, qrPayload = payload) }
    }

    fun setScanQrDialog(visible: Boolean) {
        qrScanLocked = false
        _uiState.update { it.copy(showQrScanDialog = visible) }
    }

    fun clearToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    fun showToast(message: String) {
        _uiState.update { it.copy(toastMessage = message) }
    }

    fun setConnectionMode(mode: ConnectionMode) {
        _uiState.update { it.copy(connectionMode = mode) }
        if (mode == ConnectionMode.USB_ADB) {
            viewModelScope.launch {
                prefs.updateManualTarget("127.0.0.1", LanStreamServer.H264_TCP_PORT)
            }
        }
    }

    fun attachCamera(camera: Camera) {
        boundCamera = camera
        val info = camera.cameraInfo
        val zoomState = info.zoomState.value
        val expState = info.exposureState
        _uiState.update { state ->
            state.copy(
                camera = state.camera.copy(
                    hasFlash = info.hasFlashUnit(),
                    minZoomRatio = zoomState?.minZoomRatio ?: 1f,
                    maxZoomRatio = (zoomState?.maxZoomRatio ?: 8f).coerceAtMost(10f),
                    zoomRatio = zoomState?.zoomRatio ?: 1f,
                    minExposureIndex = expState.exposureCompensationRange.lower,
                    maxExposureIndex = expState.exposureCompensationRange.upper,
                    exposureIndex = expState.exposureCompensationIndex,
                ),
            )
        }
    }

    fun toggleStreaming() {
        if (_uiState.value.isLive) {
            stopStreaming()
        } else {
            startStreaming()
        }
    }

    fun startStreaming() {
        val state = _uiState.value
        if (!state.hasCameraPermission) {
            showToast("Enable camera permission first")
            return
        }
        val res = state.camera.resolution
        val fps = state.camera.fps.fps
        val targetBitrate = state.camera.profile.bitrateKbps.coerceAtLeast(res.recommendedBitrateKbps / 2)

        val encoderStarted = videoEncoder.start(
            width = res.width,
            height = res.height,
            fps = fps,
            bitrateKbps = targetBitrate,
            useSurfaceInput = false,
        )

        framesThisSecond.set(0)
        totalFramesCounter.set(0)
        droppedFramesCounter.set(0)
        streamStartTimeMs = System.currentTimeMillis()

        if (state.audio.enabled && state.hasAudioPermission) {
            startAudioInternal()
        }

        WebcamForegroundService.startOrUpdate(
            context = getApplication(),
            title = "Gendev Webcam ${state.settings.cameraSlot} • LIVE",
            text = "${res.shortLabel} @ ${fps}fps • ${state.telemetry.localIp}:${LanStreamServer.H264_TCP_PORT}",
        )

        _uiState.update {
            it.copy(
                isLive = true,
                connectionState = if (it.telemetry.connectedClients > 0) {
                    StreamConnectionState.STREAMING
                } else {
                    StreamConnectionState.LISTENING
                },
                statusMessage = if (encoderStarted) {
                    "Streaming H.264 on :${LanStreamServer.H264_TCP_PORT} • HTTP :${LanStreamServer.HTTP_MJPEG_PORT}"
                } else {
                    "HTTP MJPEG active on :${LanStreamServer.HTTP_MJPEG_PORT} (H.264 encoder fallback)"
                },
                telemetry = it.telemetry.copy(targetBitrateKbps = targetBitrate),
            )
        }

        discoveryManager.sendBeacon(state.settings.deviceName, state.settings.cameraSlot)
        val targetHost = state.activeTargetHost
        if (!targetHost.isNullOrBlank() && !streamServer.isOutboundConnectedTo(targetHost, state.activeTargetPort)) {
            connectToPc(targetHost, state.activeTargetPort, state.connectedPcLabel ?: "Windows PC")
        }
    }

    fun stopStreaming() {
        reconnectJob?.cancel()
        reconnectJob = null
        videoEncoder.stop()
        streamServer.disconnectOutbound()
        if (!_uiState.value.audio.monitorEnabled) {
            audioEngine.stop()
        }
        WebcamForegroundService.stop(getApplication())
        streamStartTimeMs = 0L
        _uiState.update {
            it.copy(
                isLive = false,
                connectionState = StreamConnectionState.IDLE,
                statusMessage = "Standby",
                audio = it.audio.copy(isCapturing = it.audio.monitorEnabled),
                telemetry = it.telemetry.copy(
                    actualFps = 0f,
                    actualBitrateKbps = 0,
                    sessionDurationSec = 0,
                ),
            )
        }
    }

    fun onCameraFrame(image: ImageProxy) {
        try {
            val state = _uiState.value

            // QR pairing scanner branch
            if (state.showQrScanDialog && !qrScanLocked) {
                val decoded = QrCodeHelper.decodeFromImageProxy(image)
                if (!decoded.isNullOrBlank()) {
                    qrScanLocked = true
                    handleScannedQr(decoded)
                }
                return
            }

            if (!state.isLive || state.camera.privacyShutter) return

            val ptsUs = image.imageInfo.timestamp / 1000L
            val highRes = image.width >= 1920
            val runH264 = !highRes && state.camera.qualityMode != QualityMode.LOW_LATENCY && streamServer.hasH264Clients

            if (runH264) {
                val i420 = yuvConverter.toI420(image)
                videoEncoder.queueYuv420Frame(i420, ptsUs)
            }

            // Conflated zero-drift HD JPEG path (consumed directly by Tauri PC DirectShow & /video MJPEG)
            val nowNs = System.nanoTime()
            val targetFps = state.camera.fps.fps.coerceIn(15, 60)
            val minIntervalNs = 1_000_000_000L / targetFps
            if (nowNs - lastMjpegSentNs >= minIntervalNs) {
                lastMjpegSentNs = nowNs
                totalFramesCounter.incrementAndGet()
                val quality = adaptiveJpegQuality
                if (streamServer.hasH264Clients || streamServer.hasMjpegClients) {
                    val jpeg = yuvConverter.toJpeg(image, quality = quality)
                    if (jpeg != null) {
                        streamServer.broadcastJpegFrame(jpeg, ptsUs)
                        framesThisSecond.incrementAndGet()
                    } else {
                        droppedFramesCounter.incrementAndGet()
                    }
                } else {
                    framesThisSecond.incrementAndGet()
                }
            }
        } catch (_: Throwable) {
            droppedFramesCounter.incrementAndGet()
        } finally {
            image.close()
        }
    }

    private fun handleScannedQr(raw: String) {
        runCatching {
            val json = JSONObject(raw)
            val host = json.optString("host").ifBlank { json.optString("ip") }
            val port = json.optInt("port", LanStreamServer.H264_TCP_PORT)
            val name = json.optString("name", "Windows PC")
            if (host.isNotBlank()) {
                _uiState.update { it.copy(showQrScanDialog = false) }
                connectToPc(host, port, name)
            } else {
                qrScanLocked = false
                showToast("QR code missing PC host address")
            }
        }.onFailure {
            // Also accept plain "ip:port" or "ip"
            val parts = raw.trim().split(":")
            val host = parts.getOrNull(0).orEmpty()
            val port = parts.getOrNull(1)?.toIntOrNull() ?: LanStreamServer.H264_TCP_PORT
            if (host.contains(".") && host.length in 7..15) {
                _uiState.update { it.copy(showQrScanDialog = false) }
                connectToPc(host, port, "Paired PC")
            } else {
                qrScanLocked = false
                showToast("Unrecognized pairing QR format")
            }
        }
    }

    fun startDiscovery() {
        val state = _uiState.value
        _uiState.update { it.copy(isScanningLan = true) }
        discoveryManager.start(state.settings.deviceName, state.settings.cameraSlot)
        discoveryManager.sendBeacon(state.settings.deviceName, state.settings.cameraSlot)
        viewModelScope.launch {
            delay(2500)
            _uiState.update { it.copy(isScanningLan = false) }
        }
    }

    fun connectToPc(host: String, port: Int, pcName: String) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) {
            showToast("Enter a valid PC IP address")
            return
        }
        _uiState.update {
            it.copy(
                connectionState = StreamConnectionState.CONNECTING,
                activeTargetHost = cleanHost,
                activeTargetPort = port,
                connectedPcLabel = pcName,
                statusMessage = "Connecting to $pcName ($cleanHost:$port)…",
            )
        }
        viewModelScope.launch {
            prefs.updateManualTarget(cleanHost, port)
        }
        streamServer.connectToPc(
            host = cleanHost,
            port = port,
            helloJson = buildStatusJson(),
        ) { ok, message ->
            if (ok) {
                viewModelScope.launch {
                    prefs.upsertTrustedPc(TrustedPc(name = pcName, host = cleanHost, port = port))
                }
                _uiState.update {
                    it.copy(
                        connectionState = if (it.isLive) StreamConnectionState.STREAMING else StreamConnectionState.LISTENING,
                        statusMessage = message,
                        toastMessage = "Paired with $pcName",
                    )
                }
                if (!_uiState.value.isLive && _uiState.value.hasCameraPermission) {
                    viewModelScope.launch(Dispatchers.Main) { startStreaming() }
                }
            } else {
                _uiState.update {
                    it.copy(
                        connectionState = StreamConnectionState.ERROR,
                        statusMessage = message,
                        toastMessage = message,
                    )
                }
                if (_uiState.value.settings.autoReconnect && _uiState.value.isLive) {
                    scheduleReconnect(cleanHost, port, pcName)
                }
            }
        }
    }

    fun disconnectFromPc() {
        reconnectJob?.cancel()
        streamServer.disconnectOutbound()
        _uiState.update {
            it.copy(
                activeTargetHost = null,
                connectedPcLabel = null,
                statusMessage = if (it.isLive) "Listening on LAN" else "Standby",
            )
        }
    }

    private fun scheduleReconnect(host: String, port: Int, pcName: String) {
        reconnectJob?.cancel()
        reconnectJob = viewModelScope.launch {
            delay(600)
            if (!isActive || !_uiState.value.isLive) return@launch
            if (streamServer.isOutboundConnectedTo(host, port)) return@launch
            _uiState.update { it.copy(connectionState = StreamConnectionState.RECONNECTING) }
            connectToPc(host, port, pcName)
        }
    }

    // Camera Controls
    fun switchLens() {
        _uiState.update {
            it.copy(
                camera = it.camera.copy(
                    isFrontCamera = !it.camera.isFrontCamera,
                    torchEnabled = false,
                ),
            )
        }
    }

    fun toggleTorch() {
        val cam = boundCamera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) return
        val next = !_uiState.value.camera.torchEnabled
        cam.cameraControl.enableTorch(next)
        _uiState.update { it.copy(camera = it.camera.copy(torchEnabled = next)) }
    }

    fun setZoom(ratio: Float) {
        val cam = _uiState.value.camera
        val clamped = ratio.coerceIn(cam.minZoomRatio, cam.maxZoomRatio)
        boundCamera?.cameraControl?.setZoomRatio(clamped)
        _uiState.update { it.copy(camera = it.camera.copy(zoomRatio = clamped)) }
    }

    fun setExposureIndex(ev: Int) {
        val cam = _uiState.value.camera
        val clamped = ev.coerceIn(cam.minExposureIndex, cam.maxExposureIndex)
        boundCamera?.cameraControl?.setExposureCompensationIndex(clamped)
        _uiState.update { it.copy(camera = it.camera.copy(exposureIndex = clamped)) }
    }

    fun toggleAutoFocus() {
        _uiState.update { it.copy(camera = it.camera.copy(autoFocus = !it.camera.autoFocus)) }
    }

    fun setManualFocus(distance: Float) {
        _uiState.update { it.copy(camera = it.camera.copy(manualFocusDistance = distance.coerceIn(0f, 1f))) }
    }

    fun rotateNext() {
        _uiState.update {
            val next = (it.camera.rotationDegrees + 90) % 360
            it.copy(camera = it.camera.copy(rotationDegrees = next))
        }
    }

    fun toggleMirror() {
        _uiState.update { it.copy(camera = it.camera.copy(mirror = !it.camera.mirror)) }
    }

    fun setBrightnessBoost(boost: Float) {
        _uiState.update { it.copy(camera = it.camera.copy(brightnessBoost = boost.coerceIn(-0.4f, 0.4f))) }
    }

    fun togglePrivacyShutter() {
        _uiState.update { it.copy(camera = it.camera.copy(privacyShutter = !it.camera.privacyShutter)) }
    }

    fun setResolution(option: ResolutionOption) {
        viewModelScope.launch { prefs.updateResolution(option) }
        _uiState.update { it.copy(camera = it.camera.copy(resolution = option)) }
        if (_uiState.value.isLive) restartEncoder()
    }

    fun setFps(option: FpsOption) {
        viewModelScope.launch { prefs.updateFps(option) }
        _uiState.update { it.copy(camera = it.camera.copy(fps = option)) }
        if (_uiState.value.isLive) restartEncoder()
    }

    fun setQualityMode(mode: QualityMode) {
        adaptiveJpegQuality = mode.baseJpegQuality
        viewModelScope.launch { prefs.updateQualityMode(mode) }
        _uiState.update {
            it.copy(
                camera = it.camera.copy(qualityMode = mode),
                telemetry = it.telemetry.copy(adaptiveQuality = adaptiveJpegQuality),
            )
        }
    }

    fun setOrientationMode(mode: OrientationMode) {
        viewModelScope.launch { prefs.updateOrientationMode(mode) }
        _uiState.update { it.copy(camera = it.camera.copy(orientationMode = mode)) }
        showToast("Orientation: ${mode.label}")
    }

    fun cycleOrientationMode() {
        val entries = OrientationMode.entries
        val nextIdx = (entries.indexOf(_uiState.value.camera.orientationMode) + 1) % entries.size
        setOrientationMode(entries[nextIdx])
    }

    fun updateRemoteWakeEnabled(enabled: Boolean) {
        viewModelScope.launch { prefs.updateRemoteWakeEnabled(enabled) }
    }

    private fun handleWakeRequest(host: String, port: Int, pcName: String) {
        _uiState.update { it.copy(wakePulseTimestamp = System.currentTimeMillis()) }
        if (!_uiState.value.isLive && _uiState.value.hasCameraPermission) {
            startStreaming()
        }
        if (host.isNotBlank() && !streamServer.isOutboundConnectedTo(host, port)) {
            connectToPc(host, port, pcName)
        }
        showToast("Wake-Up signal received from $pcName")
    }

    fun setPerformanceProfile(profile: PerformanceProfile) {
        viewModelScope.launch { prefs.updateProfile(profile) }
        val targetFps = if (profile == PerformanceProfile.HIGH_QUALITY && !_uiState.value.camera.supports60Fps) {
            FpsOption.FPS_30
        } else {
            profile.fps
        }
        _uiState.update {
            it.copy(
                camera = it.camera.copy(
                    profile = profile,
                    resolution = profile.resolution,
                    fps = targetFps,
                ),
                telemetry = it.telemetry.copy(targetBitrateKbps = profile.bitrateKbps),
            )
        }
        if (_uiState.value.isLive) restartEncoder()
    }

    private fun restartEncoder() {
        val state = _uiState.value
        val res = state.camera.resolution
        val fps = state.camera.fps.fps
        val bitrate = state.camera.profile.bitrateKbps
        videoEncoder.start(res.width, res.height, fps, bitrate, useSurfaceInput = false)
    }

    // Audio Controls
    fun toggleAudioStreaming(enabled: Boolean) {
        _uiState.update { it.copy(audio = it.audio.copy(enabled = enabled)) }
        if (enabled && _uiState.value.hasAudioPermission) {
            startAudioInternal()
        } else if (!_uiState.value.audio.monitorEnabled) {
            audioEngine.stop()
            _uiState.update { it.copy(audio = it.audio.copy(isCapturing = false)) }
        }
    }

    fun toggleMute() {
        val next = !_uiState.value.audio.muted
        audioEngine.muted = next
        _uiState.update { it.copy(audio = it.audio.copy(muted = next)) }
    }

    fun setAudioSource(source: AudioInputChoice) {
        _uiState.update { it.copy(audio = it.audio.copy(source = source)) }
        if (_uiState.value.audio.isCapturing) {
            audioEngine.start(source)
        }
    }

    fun setAudioGain(gain: Float) {
        val clamped = gain.coerceIn(0f, 2.5f)
        audioEngine.gain = clamped
        _uiState.update { it.copy(audio = it.audio.copy(gain = clamped)) }
    }

    fun setAudioSyncOffset(offsetMs: Int) {
        val clamped = offsetMs.coerceIn(-150, 150)
        audioEngine.syncOffsetMs = clamped
        _uiState.update { it.copy(audio = it.audio.copy(syncOffsetMs = clamped)) }
    }

    fun toggleAudioMonitor(enabled: Boolean) {
        audioEngine.monitorEnabled = enabled
        _uiState.update { it.copy(audio = it.audio.copy(monitorEnabled = enabled)) }
        if (enabled && _uiState.value.hasAudioPermission) {
            startAudioInternal()
        } else if (!_uiState.value.audio.enabled && !_uiState.value.isLive) {
            audioEngine.stop()
            _uiState.update { it.copy(audio = it.audio.copy(isCapturing = false)) }
        }
    }

    private fun startAudioInternal() {
        val ok = audioEngine.start(_uiState.value.audio.source)
        _uiState.update { it.copy(audio = it.audio.copy(isCapturing = ok)) }
    }

    // Settings, Identity, Presets
    fun updateDeviceName(name: String) {
        discoveryManager.updateBeaconIdentity(name, _uiState.value.settings.cameraSlot)
        viewModelScope.launch { prefs.updateDeviceName(name) }
    }

    fun updateCameraSlot(slot: Int) {
        discoveryManager.updateBeaconIdentity(_uiState.value.settings.deviceName, slot)
        viewModelScope.launch { prefs.updateCameraSlot(slot) }
    }

    fun updatePairingPassword(password: String) {
        viewModelScope.launch { prefs.updatePairingPassword(password) }
    }

    fun updateTheme(theme: ThemePreference) {
        viewModelScope.launch { prefs.updateTheme(theme) }
    }

    fun updateKeepScreenAwake(enabled: Boolean) {
        viewModelScope.launch { prefs.updateKeepScreenAwake(enabled) }
    }

    fun updateAutoReconnect(enabled: Boolean) {
        viewModelScope.launch { prefs.updateAutoReconnect(enabled) }
    }

    fun updateAdaptiveBitrate(enabled: Boolean) {
        viewModelScope.launch { prefs.updateAdaptiveBitrate(enabled) }
    }

    fun forgetTrustedPc(pc: TrustedPc) {
        viewModelScope.launch { prefs.removeTrustedPc(pc.host, pc.port) }
    }

    fun saveCurrentPreset(name: String) {
        val clean = name.trim().ifEmpty { "Preset ${_uiState.value.settings.presets.size + 1}" }
        val cam = _uiState.value.camera
        val preset = CameraPreset(
            id = UUID.randomUUID().toString(),
            name = clean,
            isFrontCamera = cam.isFrontCamera,
            resolution = cam.resolution,
            fps = cam.fps,
            zoomRatio = cam.zoomRatio,
            exposureIndex = cam.exposureIndex,
            rotationDegrees = cam.rotationDegrees,
            mirror = cam.mirror,
            brightnessBoost = cam.brightnessBoost,
        )
        viewModelScope.launch { prefs.savePreset(preset) }
        showToast("Saved preset \"$clean\"")
    }

    fun applyPreset(preset: CameraPreset) {
        _uiState.update { state ->
            state.copy(
                camera = state.camera.copy(
                    isFrontCamera = preset.isFrontCamera,
                    resolution = preset.resolution,
                    fps = preset.fps,
                    zoomRatio = preset.zoomRatio,
                    exposureIndex = preset.exposureIndex,
                    rotationDegrees = preset.rotationDegrees,
                    mirror = preset.mirror,
                    brightnessBoost = preset.brightnessBoost,
                ),
            )
        }
        setZoom(preset.zoomRatio)
        setExposureIndex(preset.exposureIndex)
        if (_uiState.value.isLive) restartEncoder()
        showToast("Applied \"${preset.name}\"")
    }

    fun deletePreset(id: String) {
        viewModelScope.launch { prefs.deletePreset(id) }
    }

    private fun handleRemoteCommand(json: JSONObject) {
        viewModelScope.launch(Dispatchers.Main) {
            when (json.optString("cmd")) {
                "switch_camera" -> switchLens()
                "toggle_torch" -> toggleTorch()
                "request_keyframe" -> videoEncoder.requestKeyFrame()
                "set_zoom" -> setZoom(json.optDouble("value", 1.0).toFloat())
                "set_exposure" -> setExposureIndex(json.optInt("value", 0))
                "set_mirror" -> _uiState.update {
                    it.copy(camera = it.camera.copy(mirror = json.optBoolean("value", false)))
                }
                "set_resolution" -> {
                    val w = json.optInt("width", 1280)
                    val opt = ResolutionOption.entries.minByOrNull { kotlin.math.abs(it.width - w) }
                    if (opt != null) {
                        setResolution(opt)
                        showToast("PC switched resolution → ${opt.shortLabel}")
                    }
                }
                "set_fps" -> {
                    val f = json.optInt("fps", 30)
                    val opt = FpsOption.entries.minByOrNull { kotlin.math.abs(it.fps - f) }
                    if (opt != null) setFps(opt)
                }
                "set_quality" -> {
                    when (json.optString("mode").lowercase()) {
                        "ultra", "ultra_hd" -> setQualityMode(QualityMode.ULTRA_HD)
                        "smooth", "low_latency" -> setQualityMode(QualityMode.LOW_LATENCY)
                        else -> setQualityMode(QualityMode.AUTO)
                    }
                }
                "set_orientation" -> {
                    when (json.optString("mode").lowercase()) {
                        "landscape" -> setOrientationMode(OrientationMode.LANDSCAPE)
                        "portrait" -> setOrientationMode(OrientationMode.PORTRAIT)
                        else -> setOrientationMode(OrientationMode.AUTO)
                    }
                }
                "wake" -> {
                    _uiState.update { it.copy(wakePulseTimestamp = System.currentTimeMillis()) }
                    if (!_uiState.value.isLive && _uiState.value.hasCameraPermission) {
                        startStreaming()
                    }
                }
                "disconnect" -> disconnectFromPc()
            }
        }
    }

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(1000)
                val snap = telemetryCollector.sample()
                val fps = if (_uiState.value.isLive) framesThisSecond.getAndSet(0).toFloat() else 0f
                val bytes = streamServer.consumeBytesSent()
                val kbps = if (_uiState.value.isLive) ((bytes * 8L) / 1000L).toInt() else 0
                val dropped = droppedFramesCounter.get() + streamServer.consumeDroppedPackets()
                droppedFramesCounter.set(dropped)
                val total = totalFramesCounter.get()
                val encMs = latestEncodeMs.get() / 100f
                val durationSec = if (_uiState.value.isLive && streamStartTimeMs > 0L) {
                    (System.currentTimeMillis() - streamStartTimeMs) / 1000L
                } else {
                    0L
                }

                // Smart ABR JPEG quality tuning from real TCP send latency (zero freeze + sharp HD)
                val sendMs = streamServer.lastSendLatencyMs.toInt()
                val qMode = _uiState.value.camera.qualityMode
                if (_uiState.value.isLive) {
                    val (minQ, maxQ) = when (qMode) {
                        QualityMode.ULTRA_HD -> 78 to 94
                        QualityMode.LOW_LATENCY -> 50 to 72
                        QualityMode.AUTO -> 58 to 90
                    }
                    adaptiveJpegQuality = when {
                        sendMs > 30 -> (adaptiveJpegQuality - 5).coerceIn(minQ, maxQ)
                        sendMs in 1..14 && snap.wifiRssiDbm >= -68 -> (adaptiveJpegQuality + 3).coerceIn(minQ, maxQ)
                        else -> adaptiveJpegQuality.coerceIn(minQ, maxQ)
                    }
                }

                // Gently recover H.264 bitrate when adaptive bitrate is enabled and stream is healthy
                if (_uiState.value.isLive && _uiState.value.settings.adaptiveBitrate) {
                    val profileTarget = _uiState.value.camera.profile.bitrateKbps
                    val currentTarget = videoEncoder.currentBitrateKbps
                    if (currentTarget < profileTarget && snap.wifiRssiDbm >= -68) {
                        val raised = (currentTarget + 180).coerceAtMost(profileTarget)
                        videoEncoder.updateBitrate(raised)
                    }
                }

                _uiState.update { state ->
                    val prev = state.telemetry
                    val nextFpsHist = (prev.fpsHistory + fps).takeLast(24)
                    val nextBrHist = (prev.bitrateHistory + kbps.toFloat()).takeLast(24)
                    val nextRttHist = (prev.rttHistory + prev.rttMs.toFloat()).takeLast(24)
                    state.copy(
                        telemetry = prev.copy(
                            actualFps = fps,
                            actualBitrateKbps = kbps,
                            targetBitrateKbps = videoEncoder.currentBitrateKbps,
                            encodeTimeMs = encMs,
                            syncDriftMs = sendMs,
                            adaptiveQuality = adaptiveJpegQuality,
                            wakeLockActive = WebcamForegroundService.isWakeLockHeld,
                            droppedFrames = dropped,
                            totalFrames = total,
                            sessionDurationSec = durationSec,
                            ramUsedMb = snap.ramUsedMb,
                            ramTotalMb = snap.ramTotalMb,
                            cpuLoadPercent = snap.cpuLoadPercent,
                            batteryPercent = snap.batteryPercent,
                            batteryTempC = snap.batteryTempC,
                            isCharging = snap.isCharging,
                            localIp = snap.localIp,
                            wifiRssiDbm = snap.wifiRssiDbm,
                            linkSpeedMbps = snap.linkSpeedMbps,
                            connectedClients = streamServer.activeClientCount,
                            fpsHistory = nextFpsHist,
                            bitrateHistory = nextBrHist,
                            rttHistory = nextRttHist,
                        ),
                    )
                }
            }
        }
    }

    private fun buildStatusJson(): JSONObject {
        val s = _uiState.value
        return JSONObject()
            .put("app", "gendev-webcam")
            .put("version", com.example.BuildConfig.VERSION_NAME)
            .put("deviceName", s.settings.deviceName)
            .put("slot", s.settings.cameraSlot)
            .put("virtualCameraName", "Gendev Webcam ${s.settings.cameraSlot}")
            .put("isLive", s.isLive)
            .put("width", s.camera.resolution.width)
            .put("height", s.camera.resolution.height)
            .put("fps", s.camera.fps.fps)
            .put("actualFps", s.telemetry.actualFps.toDouble())
            .put("bitrateKbps", s.telemetry.actualBitrateKbps)
            .put("batteryPercent", s.telemetry.batteryPercent)
            .put("isFrontCamera", s.camera.isFrontCamera)
            .put("audioEnabled", s.audio.enabled && !s.audio.muted)
            .put("tcpPort", LanStreamServer.H264_TCP_PORT)
            .put("httpPort", LanStreamServer.HTTP_MJPEG_PORT)
            .put("codec", s.codecInfo.codecName)
            .put("qualityMode", s.camera.qualityMode.name)
            .put("jpegQuality", s.telemetry.adaptiveQuality)
            .put("orientation", s.camera.orientationMode.name)
            .put("wakeActive", WebcamForegroundService.isWakeLockHeld)
            .put("frameSeq", streamServer.currentFrameSequence)
            .put("requiresPassword", s.settings.pairingPassword.isNotBlank())
    }

    private fun buildPairingQrPayload(
        ip: String,
        name: String,
        slot: Int,
        requiresPassword: Boolean,
    ): String = JSONObject()
        .put("app", "gendev-webcam")
        .put("role", "phone")
        .put("ip", ip)
        .put("tcpPort", LanStreamServer.H264_TCP_PORT)
        .put("httpPort", LanStreamServer.HTTP_MJPEG_PORT)
        .put("name", name)
        .put("slot", slot)
        .put("requiresPassword", requiresPassword)
        .toString()

    private fun detect60FpsSupport(app: Application): Boolean {
        return runCatching {
            val mgr = app.getSystemService(CameraManager::class.java) ?: return false
            mgr.cameraIdList.any { id ->
                val chars = mgr.getCameraCharacteristics(id)
                val ranges: Array<Range<Int>>? =
                    chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ranges?.any { it.upper >= 60 } == true
            }
        }.getOrDefault(false)
    }

    override fun onCleared() {
        super.onCleared()
        telemetryJob?.cancel()
        reconnectJob?.cancel()
        discoveryManager.stop()
        videoEncoder.stop()
        audioEngine.stop()
        streamServer.stop()
        WebcamForegroundService.stop(getApplication())
    }
}
