package com.example.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.example.model.HardwareCodecInfo
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-latency hardware H.264 encoder powered by Android MediaCodec.
 * Uses zero-copy Surface input when bound to CameraX or an OpenGL surface,
 * with automatic SPS/PPS caching, adaptive bitrate control, and instant IDR recovery.
 */
class HardwareVideoEncoder(
    private val onEncodedUnit: (data: ByteArray, timestampUs: Long, isKeyFrame: Boolean, encodeMs: Float) -> Unit,
    private val onConfigUnit: (spsPps: ByteArray) -> Unit,
) {
    companion object {
        private const val TAG = "HardwareVideoEncoder"
        private const val MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val DEQUEUE_TIMEOUT_US = 10_000L

        fun queryCapabilities(): HardwareCodecInfo {
            return runCatching {
                val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                val infos = codecList.codecInfos
                    .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME_AVC, true) } }
                val hwInfo = infos.firstOrNull { isHardwareEncoder(it) } ?: infos.firstOrNull()
                if (hwInfo == null) {
                    return HardwareCodecInfo(codecName = "Unavailable", isHardwareAccelerated = false)
                }
                val caps = hwInfo.getCapabilitiesForType(MIME_AVC).videoCapabilities
                val isHw = isHardwareEncoder(hwInfo)
                val maxW = caps?.supportedWidths?.upper ?: 1920
                val maxH = caps?.supportedHeights?.upper ?: 1080
                val maxFps = runCatching {
                    caps?.getSupportedFrameRatesFor(1920.coerceAtMost(maxW), 1080.coerceAtMost(maxH))
                        ?.upper?.toInt() ?: 30
                }.getOrDefault(30)
                val lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    hwInfo.getCapabilitiesForType(MIME_AVC)
                        .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                HardwareCodecInfo(
                    codecName = hwInfo.name,
                    isHardwareAccelerated = isHw,
                    maxWidth = maxW,
                    maxHeight = maxH,
                    maxFps = maxFps.coerceAtLeast(24),
                    supportsLowLatency = lowLatency,
                )
            }.getOrElse {
                HardwareCodecInfo(codecName = "AVC Encoder", isHardwareAccelerated = true)
            }
        }

        private fun isHardwareEncoder(info: MediaCodecInfo): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated
            } else {
                val name = info.name.lowercase()
                !name.startsWith("omx.google.") && !name.startsWith("c2.android.")
            }
        }
    }

    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val frameCounter = AtomicLong(0)
    private val lastFrameSubmitNs = AtomicLong(0)

    @Volatile
    var inputSurface: Surface? = null
        private set

    @Volatile
    var cachedSpsPps: ByteArray? = null
        private set

    @Volatile
    var currentBitrateKbps: Int = 2500
        private set

    @Volatile
    var activeCodecName: String = ""
        private set

    fun start(
        width: Int,
        height: Int,
        fps: Int,
        bitrateKbps: Int,
        useSurfaceInput: Boolean = false,
    ): Boolean {
        stop()
        currentBitrateKbps = bitrateKbps.coerceIn(300, 16_000)

        return try {
            val format = MediaFormat.createVideoFormat(MIME_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    if (useSurfaceInput) {
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                    } else {
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                    },
                )
                setInteger(MediaFormat.KEY_BIT_RATE, currentBitrateKbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                }
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline,
                )
            }

            val encoder = MediaCodec.createEncoderByType(MIME_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            activeCodecName = encoder.name
            if (useSurfaceInput) {
                inputSurface = encoder.createInputSurface()
            }
            encoder.start()
            codec = encoder
            running.set(true)
            frameCounter.set(0)

            drainThread = Thread(::drainLoop, "GendevH264Drain").apply {
                priority = Thread.MAX_PRIORITY - 1
                start()
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start H.264 encoder (${width}x${height}@$fps): ${t.message}")
            stop()
            false
        }
    }

    /**
     * Submits a tightly packed YUV I420 frame buffer when operating in byte-buffer fallback mode.
     * Drops gracefully if the encoder input queue is full so latency never accumulates.
     */
    fun queueYuv420Frame(yuvBytes: ByteArray, presentationTimeUs: Long): Boolean {
        if (!running.get()) return false
        val encoder = codec ?: return false
        if (inputSurface != null) return false
        return try {
            val idx = encoder.dequeueInputBuffer(0L)
            if (idx >= 0) {
                val inputBuf = encoder.getInputBuffer(idx) ?: return false
                inputBuf.clear()
                val copyLen = yuvBytes.size.coerceAtMost(inputBuf.remaining())
                inputBuf.put(yuvBytes, 0, copyLen)
                lastFrameSubmitNs.set(System.nanoTime())
                encoder.queueInputBuffer(idx, 0, copyLen, presentationTimeUs, 0)
                frameCounter.incrementAndGet()
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun updateBitrate(newBitrateKbps: Int) {
        val clamped = newBitrateKbps.coerceIn(300, 16_000)
        if (clamped == currentBitrateKbps) return
        val encoder = codec ?: return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped * 1000)
            }
            encoder.setParameters(params)
            currentBitrateKbps = clamped
        }
    }

    fun requestKeyFrame() {
        val encoder = codec ?: return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            encoder.setParameters(params)
        }
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            val encoder = codec ?: break
            try {
                val outIdx = encoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = encoder.outputFormat
                        val sps = fmt.getByteBuffer("csd-0")?.duplicate()
                        val pps = fmt.getByteBuffer("csd-1")?.duplicate()
                        if (sps != null && pps != null) {
                            val combined = ByteArray(sps.remaining() + pps.remaining())
                            sps.get(combined, 0, sps.remaining())
                            pps.get(combined, combined.size - pps.remaining(), pps.remaining())
                            cachedSpsPps = combined
                            onConfigUnit(combined)
                        }
                    }

                    outIdx >= 0 -> {
                        val outputBuf: ByteBuffer? = encoder.getOutputBuffer(outIdx)
                        if (outputBuf != null && info.size > 0) {
                            outputBuf.position(info.offset)
                            outputBuf.limit(info.offset + info.size)
                            val chunk = ByteArray(info.size)
                            outputBuf.get(chunk)

                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            if (isConfig) {
                                cachedSpsPps = chunk
                                onConfigUnit(chunk)
                            } else {
                                val submitNs = lastFrameSubmitNs.get()
                                val encodeMs = if (submitNs > 0L) {
                                    ((System.nanoTime() - submitNs) / 1_000_000f).coerceIn(0.2f, 200f)
                                } else {
                                    3.0f
                                }
                                onEncodedUnit(chunk, info.presentationTimeUs, isKey, encodeMs)
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                    }
                }
            } catch (_: IllegalStateException) {
                break
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    fun stop() {
        running.set(false)
        runCatching { drainThread?.join(250) }
        drainThread = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        cachedSpsPps = null
    }
}
