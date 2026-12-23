package com.example.engine

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import java.io.ByteArrayOutputStream

/**
 * Memory-reusing frame converter for CameraX ImageProxy.
 * Converts to packed I420 only when the H.264 byte-buffer encoder needs input,
 * and compresses JPEG only when HTTP MJPEG clients are actively connected.
 */
class YuvFrameConverter {

    private var reusableI420: ByteArray = ByteArray(0)
    private var reusableNv21: ByteArray = ByteArray(0)
    private var reusableUVRow: ByteArray = ByteArray(0)
    private val jpegOut = ByteArrayOutputStream(192 * 1024)

    fun toI420(image: ImageProxy): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val uvSize = (width / 2) * (height / 2)
        val totalSize = ySize + uvSize * 2

        if (reusableI420.size != totalSize) {
            reusableI420 = ByteArray(totalSize)
        }

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        copyPlane(yPlane.buffer, yPlane.rowStride, yPlane.pixelStride, width, height, reusableI420, 0)
        copyPlane(
            uPlane.buffer,
            uPlane.rowStride,
            uPlane.pixelStride,
            width / 2,
            height / 2,
            reusableI420,
            ySize,
        )
        copyPlane(
            vPlane.buffer,
            vPlane.rowStride,
            vPlane.pixelStride,
            width / 2,
            height / 2,
            reusableI420,
            ySize + uvSize,
        )
        return reusableI420
    }

    fun toJpeg(image: ImageProxy, quality: Int = 78): ByteArray? {
        return runCatching {
            val width = image.width
            val height = image.height
            val ySize = width * height
            val nv21Size = ySize + (ySize / 2)
            if (reusableNv21.size != nv21Size) {
                reusableNv21 = ByteArray(nv21Size)
            }

            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            copyPlane(yPlane.buffer, yPlane.rowStride, yPlane.pixelStride, width, height, reusableNv21, 0)

            val vBuf = vPlane.buffer.duplicate()
            val uBuf = uPlane.buffer.duplicate()
            val uvHeight = height / 2
            val uvWidth = width / 2
            val uvRowBytes = uvWidth * 2

            // Fast bulk path when camera emits interleaved VU semi-planar NV21 (most Qualcomm/MediaTek/Exynos sensors)
            if (vPlane.pixelStride == 2 && uPlane.pixelStride == 2 && vPlane.rowStride == uPlane.rowStride) {
                if (vPlane.rowStride == uvRowBytes) {
                    vBuf.position(0)
                    val remaining = minOf(vBuf.remaining(), nv21Size - ySize)
                    if (remaining > 0) {
                        vBuf.get(reusableNv21, ySize, remaining)
                    }
                    // Ensure final U byte is populated if V plane omits the trailing byte
                    val lastPos = nv21Size - 1
                    val uLastIdx = (uvHeight - 1) * uPlane.rowStride + (uvWidth - 1) * 2
                    if (uLastIdx < uBuf.limit() && remaining < nv21Size - ySize) {
                        reusableNv21[lastPos] = uBuf.get(uLastIdx)
                    }
                } else {
                    var dst = ySize
                    val rowStride = vPlane.rowStride
                    for (row in 0 until uvHeight) {
                        val pos = row * rowStride
                        val copyLen = minOf(uvRowBytes, vBuf.limit() - pos, nv21Size - dst)
                        if (copyLen <= 0) break
                        vBuf.position(pos)
                        vBuf.get(reusableNv21, dst, copyLen)
                        if (copyLen < uvRowBytes && dst + copyLen < nv21Size) {
                            val uIdx = row * uPlane.rowStride + (uvWidth - 1) * 2
                            if (uIdx < uBuf.limit()) reusableNv21[dst + copyLen] = uBuf.get(uIdx)
                        }
                        dst += uvRowBytes
                    }
                }
            } else {
                // Bulk-row fallback for planar YUV_420_888
                if (reusableUVRow.size < uvWidth * 2) reusableUVRow = ByteArray(uvWidth * 2)
                var dst = ySize
                for (row in 0 until uvHeight) {
                    val vRowStart = row * vPlane.rowStride
                    val uRowStart = row * uPlane.rowStride
                    for (col in 0 until uvWidth) {
                        val vPos = vRowStart + col * vPlane.pixelStride
                        val uPos = uRowStart + col * uPlane.pixelStride
                        if (vPos < vBuf.limit() && uPos < uBuf.limit() && dst + 1 < nv21Size) {
                            reusableNv21[dst++] = vBuf.get(vPos)
                            reusableNv21[dst++] = uBuf.get(uPos)
                        }
                    }
                }
            }

            jpegOut.reset()
            val yuvImage = YuvImage(reusableNv21, ImageFormat.NV21, width, height, null)
            yuvImage.compressToJpeg(Rect(0, 0, width, height), quality.coerceIn(45, 95), jpegOut)
            jpegOut.toByteArray()
        }.getOrNull()
    }

    private fun copyPlane(
        buffer: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        out: ByteArray,
        offset: Int,
    ) {
        val dup = buffer.duplicate()
        var outIdx = offset
        val limit = dup.limit()
        if (pixelStride == 1 && rowStride == width) {
            dup.position(0)
            val len = minOf(width * height, dup.remaining(), out.size - offset)
            if (len > 0) dup.get(out, offset, len)
            return
        }
        for (row in 0 until height) {
            val rowStart = row * rowStride
            if (pixelStride == 1) {
                val len = minOf(width, limit - rowStart, out.size - outIdx)
                if (len <= 0) break
                dup.position(rowStart)
                dup.get(out, outIdx, len)
                outIdx += len
            } else {
                for (col in 0 until width) {
                    val pos = rowStart + col * pixelStride
                    if (pos >= limit || outIdx >= out.size) break
                    out[outIdx++] = dup.get(pos)
                }
            }
        }
    }
}
