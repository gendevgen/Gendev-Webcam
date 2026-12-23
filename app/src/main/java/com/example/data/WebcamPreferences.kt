package com.example.data

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.CameraPreset
import com.example.model.FpsOption
import com.example.model.OrientationMode
import com.example.model.PerformanceProfile
import com.example.model.QualityMode
import com.example.model.ResolutionOption
import com.example.model.ThemePreference
import com.example.model.TrustedPc
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.webcamDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "gendev_webcam_prefs",
)

data class StoredSettings(
    val deviceName: String = defaultDeviceName(),
    val cameraSlot: Int = 1,
    val profile: PerformanceProfile = PerformanceProfile.BALANCED,
    val resolution: ResolutionOption = ResolutionOption.HD_720P,
    val fps: FpsOption = FpsOption.FPS_30,
    val pairingPassword: String = "",
    val themePreference: ThemePreference = ThemePreference.DARK,
    val keepScreenAwake: Boolean = true,
    val remoteWakeEnabled: Boolean = true,
    val autoReconnect: Boolean = true,
    val adaptiveBitrate: Boolean = true,
    val qualityMode: QualityMode = QualityMode.AUTO,
    val orientationMode: OrientationMode = OrientationMode.AUTO,
    val manualHost: String = "",
    val manualPort: Int = 47471,
    val trustedPcs: List<TrustedPc> = emptyList(),
    val presets: List<CameraPreset> = emptyList(),
)

private fun defaultDeviceName(): String {
    val model = Build.MODEL?.trim().orEmpty()
    return if (model.isNotEmpty() && model.length <= 20) model else "HP 1"
}

class WebcamPreferences(private val context: Context) {

    private object Keys {
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val CAMERA_SLOT = intPreferencesKey("camera_slot")
        val PROFILE = stringPreferencesKey("profile")
        val RESOLUTION = stringPreferencesKey("resolution")
        val FPS = intPreferencesKey("fps")
        val PAIRING_PASSWORD = stringPreferencesKey("pairing_password")
        val THEME = stringPreferencesKey("theme")
        val KEEP_AWAKE = booleanPreferencesKey("keep_awake")
        val REMOTE_WAKE = booleanPreferencesKey("remote_wake")
        val AUTO_RECONNECT = booleanPreferencesKey("auto_reconnect")
        val ADAPTIVE_BITRATE = booleanPreferencesKey("adaptive_bitrate")
        val QUALITY_MODE = stringPreferencesKey("quality_mode")
        val ORIENTATION_MODE = stringPreferencesKey("orientation_mode")
        val MANUAL_HOST = stringPreferencesKey("manual_host")
        val MANUAL_PORT = intPreferencesKey("manual_port")
        val TRUSTED_PCS = stringPreferencesKey("trusted_pcs_json")
        val PRESETS = stringPreferencesKey("presets_json")
    }

    val settingsFlow: Flow<StoredSettings> = context.webcamDataStore.data.map { prefs ->
        StoredSettings(
            deviceName = prefs[Keys.DEVICE_NAME] ?: defaultDeviceName(),
            cameraSlot = (prefs[Keys.CAMERA_SLOT] ?: 1).coerceIn(1, 8),
            profile = prefs[Keys.PROFILE]?.let { name ->
                PerformanceProfile.entries.firstOrNull { it.name == name }
            } ?: PerformanceProfile.BALANCED,
            resolution = prefs[Keys.RESOLUTION]?.let { name ->
                ResolutionOption.entries.firstOrNull { it.name == name }
            } ?: ResolutionOption.HD_720P,
            fps = prefs[Keys.FPS]?.let { fps ->
                FpsOption.entries.firstOrNull { it.fps == fps }
            } ?: FpsOption.FPS_30,
            pairingPassword = prefs[Keys.PAIRING_PASSWORD].orEmpty(),
            themePreference = prefs[Keys.THEME]?.let { name ->
                ThemePreference.entries.firstOrNull { it.name == name }
            } ?: ThemePreference.DARK,
            keepScreenAwake = prefs[Keys.KEEP_AWAKE] ?: true,
            remoteWakeEnabled = prefs[Keys.REMOTE_WAKE] ?: true,
            autoReconnect = prefs[Keys.AUTO_RECONNECT] ?: true,
            adaptiveBitrate = prefs[Keys.ADAPTIVE_BITRATE] ?: true,
            qualityMode = prefs[Keys.QUALITY_MODE]?.let { name ->
                QualityMode.entries.firstOrNull { it.name == name }
            } ?: QualityMode.AUTO,
            orientationMode = prefs[Keys.ORIENTATION_MODE]?.let { name ->
                OrientationMode.entries.firstOrNull { it.name == name }
            } ?: OrientationMode.AUTO,
            manualHost = prefs[Keys.MANUAL_HOST].orEmpty(),
            manualPort = prefs[Keys.MANUAL_PORT] ?: 47471,
            trustedPcs = decodeTrustedPcs(prefs[Keys.TRUSTED_PCS].orEmpty()),
            presets = decodePresets(prefs[Keys.PRESETS].orEmpty()),
        )
    }

    suspend fun updateDeviceName(name: String) {
        context.webcamDataStore.edit { it[Keys.DEVICE_NAME] = name.trim().take(28).ifEmpty { "HP 1" } }
    }

    suspend fun updateCameraSlot(slot: Int) {
        context.webcamDataStore.edit { it[Keys.CAMERA_SLOT] = slot.coerceIn(1, 8) }
    }

    suspend fun updateProfile(profile: PerformanceProfile) {
        context.webcamDataStore.edit {
            it[Keys.PROFILE] = profile.name
            it[Keys.RESOLUTION] = profile.resolution.name
            it[Keys.FPS] = profile.fps.fps
        }
    }

    suspend fun updateResolution(resolution: ResolutionOption) {
        context.webcamDataStore.edit { it[Keys.RESOLUTION] = resolution.name }
    }

    suspend fun updateFps(fps: FpsOption) {
        context.webcamDataStore.edit { it[Keys.FPS] = fps.fps }
    }

    suspend fun updatePairingPassword(password: String) {
        context.webcamDataStore.edit { it[Keys.PAIRING_PASSWORD] = password.trim().take(32) }
    }

    suspend fun updateTheme(theme: ThemePreference) {
        context.webcamDataStore.edit { it[Keys.THEME] = theme.name }
    }

    suspend fun updateKeepScreenAwake(enabled: Boolean) {
        context.webcamDataStore.edit { it[Keys.KEEP_AWAKE] = enabled }
    }

    suspend fun updateRemoteWakeEnabled(enabled: Boolean) {
        context.webcamDataStore.edit { it[Keys.REMOTE_WAKE] = enabled }
    }

    suspend fun updateAutoReconnect(enabled: Boolean) {
        context.webcamDataStore.edit { it[Keys.AUTO_RECONNECT] = enabled }
    }

    suspend fun updateAdaptiveBitrate(enabled: Boolean) {
        context.webcamDataStore.edit { it[Keys.ADAPTIVE_BITRATE] = enabled }
    }

    suspend fun updateQualityMode(mode: QualityMode) {
        context.webcamDataStore.edit { it[Keys.QUALITY_MODE] = mode.name }
    }

    suspend fun updateOrientationMode(mode: OrientationMode) {
        context.webcamDataStore.edit { it[Keys.ORIENTATION_MODE] = mode.name }
    }

    suspend fun updateManualTarget(host: String, port: Int) {
        context.webcamDataStore.edit {
            it[Keys.MANUAL_HOST] = host.trim()
            it[Keys.MANUAL_PORT] = port.coerceIn(1, 65535)
        }
    }

    suspend fun upsertTrustedPc(pc: TrustedPc) {
        context.webcamDataStore.edit { prefs ->
            val list = decodeTrustedPcs(prefs[Keys.TRUSTED_PCS].orEmpty())
                .filterNot { it.host == pc.host && it.port == pc.port }
                .toMutableList()
            list.add(0, pc)
            prefs[Keys.TRUSTED_PCS] = encodeTrustedPcs(list.take(12))
        }
    }

    suspend fun removeTrustedPc(host: String, port: Int) {
        context.webcamDataStore.edit { prefs ->
            val list = decodeTrustedPcs(prefs[Keys.TRUSTED_PCS].orEmpty())
                .filterNot { it.host == host && it.port == port }
            prefs[Keys.TRUSTED_PCS] = encodeTrustedPcs(list)
        }
    }

    suspend fun savePreset(preset: CameraPreset) {
        context.webcamDataStore.edit { prefs ->
            val list = decodePresets(prefs[Keys.PRESETS].orEmpty())
                .filterNot { it.name.equals(preset.name, ignoreCase = true) }
                .toMutableList()
            list.add(0, preset)
            prefs[Keys.PRESETS] = encodePresets(list.take(10))
        }
    }

    suspend fun deletePreset(id: String) {
        context.webcamDataStore.edit { prefs ->
            val list = decodePresets(prefs[Keys.PRESETS].orEmpty()).filterNot { it.id == id }
            prefs[Keys.PRESETS] = encodePresets(list)
        }
    }

    private fun encodeTrustedPcs(list: List<TrustedPc>): String {
        val arr = JSONArray()
        list.forEach { pc ->
            arr.put(
                JSONObject()
                    .put("name", pc.name)
                    .put("host", pc.host)
                    .put("port", pc.port)
                    .put("ts", pc.lastConnectedMs),
            )
        }
        return arr.toString()
    }

    private fun decodeTrustedPcs(raw: String): List<TrustedPc> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        TrustedPc(
                            name = o.optString("name", "Windows PC"),
                            host = o.optString("host"),
                            port = o.optInt("port", 47471),
                            lastConnectedMs = o.optLong("ts", 0L),
                        ),
                    )
                }
            }.filter { it.host.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    private fun encodePresets(list: List<CameraPreset>): String {
        val arr = JSONArray()
        list.forEach { p ->
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("front", p.isFrontCamera)
                    .put("res", p.resolution.name)
                    .put("fps", p.fps.fps)
                    .put("zoom", p.zoomRatio.toDouble())
                    .put("ev", p.exposureIndex)
                    .put("rot", p.rotationDegrees)
                    .put("mirror", p.mirror)
                    .put("bright", p.brightnessBoost.toDouble()),
            )
        }
        return arr.toString()
    }

    private fun decodePresets(raw: String): List<CameraPreset> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val res = ResolutionOption.entries.firstOrNull {
                        it.name == o.optString("res")
                    } ?: ResolutionOption.HD_720P
                    val fps = FpsOption.entries.firstOrNull {
                        it.fps == o.optInt("fps", 30)
                    } ?: FpsOption.FPS_30
                    add(
                        CameraPreset(
                            id = o.optString("id"),
                            name = o.optString("name"),
                            isFrontCamera = o.optBoolean("front", false),
                            resolution = res,
                            fps = fps,
                            zoomRatio = o.optDouble("zoom", 1.0).toFloat(),
                            exposureIndex = o.optInt("ev", 0),
                            rotationDegrees = o.optInt("rot", 0),
                            mirror = o.optBoolean("mirror", false),
                            brightnessBoost = o.optDouble("bright", 0.0).toFloat(),
                        ),
                    )
                }
            }.filter { it.id.isNotBlank() && it.name.isNotBlank() }
        }.getOrDefault(emptyList())
    }
}
