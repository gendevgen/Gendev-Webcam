package com.example.engine

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import com.example.model.AudioInputChoice
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Low-latency PCM audio capture engine with real-time RMS metering,
 * external wired/Bluetooth mic routing, gain scaling, and optional headphone monitoring.
 */
class AudioCaptureEngine(
    private val context: Context,
    private val onLevelUpdate: (normalized: Float, dbfs: Float) -> Unit,
    private val onPcmFrame: (pcmBytes: ByteArray, timestampUs: Long) -> Unit,
) {
    companion object {
        const val SAMPLE_RATE = 48_000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val FRAME_SAMPLES = 960 // 20 ms at 48 kHz
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioRecord: AudioRecord? = null
    private var monitorTrack: AudioTrack? = null
    private var captureThread: Thread? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var muted: Boolean = false

    @Volatile
    var gain: Float = 1f

    @Volatile
    var monitorEnabled: Boolean = false

    @Volatile
    var syncOffsetMs: Int = 0

    @Volatile
    var activeSource: AudioInputChoice = AudioInputChoice.PHONE_MIC

    fun queryAvailableSources(): List<AudioInputChoice> {
        val sources = mutableListOf(AudioInputChoice.PHONE_MIC)
        runCatching {
            val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val hasWiredOrUsb = inputs.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE
            }
            val hasBt = inputs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (hasWiredOrUsb) sources.add(AudioInputChoice.EXTERNAL_WIRED)
            if (hasBt) sources.add(AudioInputChoice.BLUETOOTH)
        }
        return sources
    }

    @SuppressLint("MissingPermission")
    fun start(source: AudioInputChoice = activeSource): Boolean {
        if (running.get()) {
            if (activeSource == source) return true
            stop()
        }
        activeSource = source
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBuffer <= 0) return false
        val bufferBytes = maxOf(minBuffer, FRAME_SAMPLES * 2 * 4)

        return try {
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferBytes,
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return false
            }

            applyPreferredInput(record, source)
            record.startRecording()
            audioRecord = record

            val outMinBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AUDIO_FORMAT,
            ).coerceAtLeast(FRAME_SAMPLES * 2 * 2)

            monitorTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AUDIO_FORMAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(outMinBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .also { it.play() }

            running.set(true)
            captureThread = Thread(::captureLoop, "GendevAudioCapture").apply {
                priority = Thread.MAX_PRIORITY - 2
                start()
            }
            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    private fun applyPreferredInput(record: AudioRecord, source: AudioInputChoice) {
        runCatching {
            val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val target = when (source) {
                AudioInputChoice.PHONE_MIC ->
                    inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
                AudioInputChoice.EXTERNAL_WIRED ->
                    inputs.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_DEVICE
                    }
                AudioInputChoice.BLUETOOTH ->
                    inputs.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                    }
            }
            if (target != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                record.preferredDevice = target
            }
        }
    }

    private fun captureLoop() {
        val shorts = ShortArray(FRAME_SAMPLES)
        val outBytes = ByteArray(FRAME_SAMPLES * 2)
        var lastMeterMs = 0L

        while (running.get()) {
            val record = audioRecord ?: break
            val read = try {
                record.read(shorts, 0, FRAME_SAMPLES)
            } catch (_: Throwable) {
                break
            }
            if (read <= 0) continue

            val g = if (muted) 0f else gain.coerceIn(0f, 3f)
            var sumSq = 0.0
            for (i in 0 until read) {
                val scaled = (shorts[i] * g).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val s = scaled.toShort()
                shorts[i] = s
                outBytes[i * 2] = (s.toInt() and 0xFF).toByte()
                outBytes[i * 2 + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
                sumSq += (s.toDouble() * s.toDouble())
            }

            val nowMs = System.currentTimeMillis()
            if (nowMs - lastMeterMs >= 45L) {
                lastMeterMs = nowMs
                val rms = sqrt(sumSq / read) / 32768.0
                val dbfs = if (rms > 1e-6) (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f) else -60f
                val normalized = ((dbfs + 60f) / 60f).coerceIn(0f, 1f)
                onLevelUpdate(normalized, dbfs)
            }

            if (monitorEnabled && !muted) {
                runCatching { monitorTrack?.write(shorts, 0, read, AudioTrack.WRITE_NON_BLOCKING) }
            }

            if (!muted) {
                val ptsUs = (System.nanoTime() / 1000L) + (syncOffsetMs * 1000L)
                val packet = if (read == FRAME_SAMPLES) outBytes.copyOf() else outBytes.copyOf(read * 2)
                onPcmFrame(packet, ptsUs)
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { captureThread?.join(200) }
        captureThread = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
        runCatching {
            monitorTrack?.stop()
            monitorTrack?.release()
        }
        monitorTrack = null
        onLevelUpdate(0f, -60f)
    }
}
