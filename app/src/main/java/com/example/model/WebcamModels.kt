package com.example.model

enum class AppTab {
    CAMERA,
    CONNECT,
    AUDIO,
    STATS,
}

enum class ThemePreference(val label: String) {
    DARK("Dark"),
    LIGHT("Light"),
    SYSTEM("System"),
}

enum class ResolutionOption(
    val width: Int,
    val height: Int,
    val label: String,
    val shortLabel: String,
    val recommendedBitrateKbps: Int,
) {
    SD_480P(854, 480, "854×480 (SD)", "480p", 1200),
    HD_720P(1280, 720, "1280×720 (HD)", "720p HD", 2800),
    FHD_1080P(1920, 1080, "1920×1080 (Full HD)", "1080p FHD", 6000),
    QHD_1440P(2560, 1440, "2560×1440 (2K QHD)", "1440p 2K", 10000),
    UHD_4K(3840, 2160, "3840×2160 (4K UHD)", "4K UHD", 16000),
}

enum class QualityMode(val label: String, val description: String, val baseJpegQuality: Int) {
    AUTO("Smart Sync", "Adaptive HD quality & zero-lag", 78),
    ULTRA_HD("Ultra HD", "Maximum sharpness for Wi-Fi 5/6", 90),
    LOW_LATENCY("Zero Lag", "Fastest real-time sync", 64),
}

enum class OrientationMode(val label: String, val shortLabel: String) {
    AUTO("Auto", "Auto"),
    LANDSCAPE("Landscape", "Land"),
    PORTRAIT("Portrait", "Port"),
}

enum class FpsOption(val fps: Int, val label: String) {
    FPS_24(24, "24 FPS"),
    FPS_30(30, "30 FPS"),
    FPS_60(60, "60 FPS"),
}

enum class PerformanceProfile(
    val label: String,
    val description: String,
    val resolution: ResolutionOption,
    val fps: FpsOption,
    val bitrateKbps: Int,
) {
    LOW_RESOURCE(
        label = "Low Resource",
        description = "480p • 24 FPS • Min CPU & battery",
        resolution = ResolutionOption.SD_480P,
        fps = FpsOption.FPS_24,
        bitrateKbps = 950,
    ),
    BALANCED(
        label = "Balanced",
        description = "720p • 30 FPS • Adaptive bitrate",
        resolution = ResolutionOption.HD_720P,
        fps = FpsOption.FPS_30,
        bitrateKbps = 2500,
    ),
    HIGH_QUALITY(
        label = "High Quality",
        description = "1080p FHD • 30–60 FPS • Crisp HD",
        resolution = ResolutionOption.FHD_1080P,
        fps = FpsOption.FPS_30,
        bitrateKbps = 6000,
    ),
    ULTRA_HD(
        label = "Ultra 2K",
        description = "1440p QHD • 30 FPS • Max detail",
        resolution = ResolutionOption.QHD_1440P,
        fps = FpsOption.FPS_30,
        bitrateKbps = 10000,
    ),
}

enum class ConnectionMode(val label: String, val badge: String) {
    WIFI_AUTO("Wi-Fi Auto", "LAN"),
    DIRECT_SERVER("Direct LAN", "HTTP/TCP"),
    USB_ADB("USB Cable", "USB"),
    MANUAL_IP("Manual IP", "IP"),
}

enum class StreamConnectionState(val label: String) {
    IDLE("Standby"),
    LISTENING("Ready on LAN"),
    CONNECTING("Connecting…"),
    STREAMING("Live"),
    RECONNECTING("Reconnecting…"),
    ERROR("Error"),
}

enum class AudioInputChoice(val id: String, val label: String, val description: String) {
    PHONE_MIC("builtin", "Phone Microphone", "Built-in camera mic array"),
    EXTERNAL_WIRED("wired", "External / USB Mic", "Wired 3.5mm or USB-C audio interface"),
    BLUETOOTH("bluetooth", "Bluetooth Headset", "Wireless SCO communication mic"),
}

data class DiscoveredPc(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 47471,
    val httpPort: Int = 47472,
    val lastSeenMs: Long = System.currentTimeMillis(),
    val rttMs: Int? = null,
    val source: String = "LAN",
    val activeSlots: Int = 0,
    val maxSlots: Int = 8,
    val requiresPassword: Boolean = false,
)

data class TrustedPc(
    val name: String,
    val host: String,
    val port: Int = 47471,
    val lastConnectedMs: Long = System.currentTimeMillis(),
)

data class CameraPreset(
    val id: String,
    val name: String,
    val isFrontCamera: Boolean,
    val resolution: ResolutionOption,
    val fps: FpsOption,
    val zoomRatio: Float,
    val exposureIndex: Int,
    val rotationDegrees: Int,
    val mirror: Boolean,
    val brightnessBoost: Float,
)

data class CameraControlState(
    val isFrontCamera: Boolean = false,
    val resolution: ResolutionOption = ResolutionOption.HD_720P,
    val fps: FpsOption = FpsOption.FPS_30,
    val profile: PerformanceProfile = PerformanceProfile.BALANCED,
    val zoomRatio: Float = 1f,
    val minZoomRatio: Float = 1f,
    val maxZoomRatio: Float = 8f,
    val exposureIndex: Int = 0,
    val minExposureIndex: Int = -4,
    val maxExposureIndex: Int = 4,
    val torchEnabled: Boolean = false,
    val hasFlash: Boolean = false,
    val autoFocus: Boolean = true,
    val manualFocusDistance: Float = 0f,
    val maxFocusDistance: Float = 0f,
    val rotationDegrees: Int = 0,
    val mirror: Boolean = false,
    val brightnessBoost: Float = 0f,
    val privacyShutter: Boolean = false,
    val supports60Fps: Boolean = false,
    val qualityMode: QualityMode = QualityMode.AUTO,
    val orientationMode: OrientationMode = OrientationMode.AUTO,
)

data class AudioControlState(
    val enabled: Boolean = false,
    val muted: Boolean = false,
    val source: AudioInputChoice = AudioInputChoice.PHONE_MIC,
    val gain: Float = 1f,
    val syncOffsetMs: Int = 0,
    val monitorEnabled: Boolean = false,
    val levelNormalized: Float = 0f,
    val levelDbfs: Float = -60f,
    val isCapturing: Boolean = false,
    val sampleRateHz: Int = 48000,
    val availableSources: List<AudioInputChoice> = listOf(AudioInputChoice.PHONE_MIC),
)

data class HardwareCodecInfo(
    val codecName: String = "Checking…",
    val isHardwareAccelerated: Boolean = false,
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    val maxFps: Int = 30,
    val supportsLowLatency: Boolean = false,
)

data class StreamTelemetry(
    val actualFps: Float = 0f,
    val targetBitrateKbps: Int = 2500,
    val actualBitrateKbps: Int = 0,
    val encodeTimeMs: Float = 0f,
    val rttMs: Int = 0,
    val syncDriftMs: Int = 0,
    val adaptiveQuality: Int = 78,
    val wakeLockActive: Boolean = false,
    val droppedFrames: Long = 0,
    val totalFrames: Long = 0,
    val packetLossPercent: Float = 0f,
    val connectedClients: Int = 0,
    val queueDepth: Int = 0,
    val sessionDurationSec: Long = 0,
    val ramUsedMb: Int = 0,
    val ramTotalMb: Int = 0,
    val cpuLoadPercent: Int = 0,
    val batteryPercent: Int = 100,
    val batteryTempC: Float = 0f,
    val isCharging: Boolean = false,
    val localIp: String = "0.0.0.0",
    val wifiRssiDbm: Int = 0,
    val linkSpeedMbps: Int = 0,
    val fpsHistory: List<Float> = emptyList(),
    val bitrateHistory: List<Float> = emptyList(),
    val rttHistory: List<Float> = emptyList(),
) {
    val dropPercent: Float
        get() = if (totalFrames > 0) (droppedFrames * 100f) / totalFrames else 0f

    val networkQualityLabel: String
        get() = when {
            localIp == "0.0.0.0" || localIp.isBlank() -> "Offline"
            rttMs in 1..25 && wifiRssiDbm >= -60 -> "Excellent"
            rttMs in 1..60 && wifiRssiDbm >= -70 -> "Good"
            wifiRssiDbm < -75 || rttMs > 120 -> "Weak"
            else -> "Ready"
        }
}
