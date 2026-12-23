package com.example.engine

import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Dual-protocol LAN transport server for Gendev Webcam:
 *  - TCP Port 47471: Ultra-low-latency framed binary stream (H.264 Annex-B, SPS/PPS, PCM16 audio, JSON control).
 *    Also supports USB mode via `adb forward tcp:47471 tcp:47471`.
 *  - HTTP Port 47472: Zero-install MJPEG live stream (`/video`), single snapshot (`/snapshot`),
 *    and JSON telemetry (`/status`) compatible with browsers, OBS, and VLC on the local network.
 *
 * Frame header (13 bytes, big-endian):
 *   [type: 1B] [timestampUs: 8B] [payloadLength: 4B] [payload: N bytes]
 * Packet types:
 *   0x01 = H.264 SPS/PPS codec config
 *   0x02 = H.264 IDR keyframe
 *   0x03 = H.264 P/B inter-frame
 *   0x04 = PCM16 mono 48kHz audio frame
 *   0x05 = JSON handshake / telemetry / ping
 */
class LanStreamServer(
    private val statusJsonProvider: () -> String,
    private val onRemoteCommand: (JSONObject) -> Unit,
    private val onClientCountChanged: (Int) -> Unit,
    private val onRttUpdated: (Int) -> Unit,
    private val onCongestionDetected: (Boolean) -> Unit,
    private val getCachedConfig: () -> ByteArray?,
    private val requestKeyFrame: () -> Unit,
) {
    companion object {
        private const val TAG = "LanStreamServer"
        const val H264_TCP_PORT = 47471
        const val HTTP_MJPEG_PORT = 47472

        const val PACKET_CONFIG: Byte = 0x01
        const val PACKET_KEYFRAME: Byte = 0x02
        const val PACKET_FRAME: Byte = 0x03
        const val PACKET_AUDIO: Byte = 0x04
        const val PACKET_JSON: Byte = 0x05
        const val PACKET_JPEG: Byte = 0x06
    }

    private val running = AtomicBoolean(false)
    private var tcpServerSocket: ServerSocket? = null
    private var httpServerSocket: ServerSocket? = null
    private var tcpAcceptThread: Thread? = null
    private var httpAcceptThread: Thread? = null

    private val h264Clients = CopyOnWriteArrayList<FramedClient>()
    private val mjpegClients = CopyOnWriteArrayList<MjpegClient>()
    private var outboundClient: FramedClient? = null
    private val bytesSentWindow = AtomicLong(0)
    private val droppedPackets = AtomicLong(0)
    private val totalClients = AtomicInteger(0)
    private val frameSequence = AtomicLong(0)
    private val latestSendLatencyMs = AtomicLong(0)

    private class PendingJpeg(val data: ByteArray, val timestampUs: Long, val seq: Long)

    private val pendingJpeg = AtomicReference<PendingJpeg?>(null)
    @Volatile
    private var syncSenderThread: Thread? = null

    val lastSendLatencyMs: Long
        get() = latestSendLatencyMs.get()

    val currentFrameSequence: Long
        get() = frameSequence.get()

    val hasMjpegClients: Boolean
        get() = mjpegClients.isNotEmpty()

    val hasH264Clients: Boolean
        get() = h264Clients.isNotEmpty() || outboundClient != null

    fun isOutboundConnectedTo(host: String, port: Int): Boolean {
        val c = outboundClient ?: return false
        if (c.isDead || c.socket.isClosed) return false
        val remote = c.socket.inetAddress?.hostAddress ?: return false
        return remote == host && c.socket.port == port
    }

    val activeClientCount: Int
        get() = h264Clients.size + mjpegClients.size + if (outboundClient != null) 1 else 0

    fun start() {
        if (running.getAndSet(true)) return
        tcpAcceptThread = Thread(::runTcpServer, "GendevTcpServer").apply { start() }
        httpAcceptThread = Thread(::runHttpServer, "GendevHttpServer").apply { start() }
        syncSenderThread = Thread(::runSyncSenderLoop, "GendevSyncSender").apply { start() }
    }

    fun stop() {
        running.set(false)
        pendingJpeg.set(null)
        syncSenderThread?.let { LockSupport.unpark(it) }
        syncSenderThread = null
        disconnectOutbound()
        h264Clients.forEach { it.close() }
        h264Clients.clear()
        mjpegClients.forEach { it.close() }
        mjpegClients.clear()
        runCatching { tcpServerSocket?.close() }
        runCatching { httpServerSocket?.close() }
        tcpServerSocket = null
        httpServerSocket = null
        notifyClientCount()
    }

    fun connectToPc(
        host: String,
        port: Int,
        helloJson: JSONObject,
        onResult: (Boolean, String) -> Unit,
    ) {
        Thread({
            try {
                disconnectOutbound()
                val startNs = System.nanoTime()
                val socket = Socket()
                socket.tcpNoDelay = true
                socket.sendBufferSize = 512 * 1024
                socket.connect(InetSocketAddress(host, port), 2000)
                val rtt = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
                onRttUpdated(rtt)

                val client = FramedClient(socket, isOutbound = true)
                outboundClient = client
                client.sendPacket(PACKET_JSON, System.nanoTime() / 1000L, helloJson.toString().toByteArray())
                getCachedConfig()?.let { cfg ->
                    client.sendPacket(PACKET_CONFIG, System.nanoTime() / 1000L, cfg)
                }
                requestKeyFrame()
                notifyClientCount()
                Thread({ readClientControl(client) }, "GendevOutboundCtrl").start()
                onResult(true, "Connected to $host:$port (${rtt}ms)")
            } catch (t: Throwable) {
                onResult(false, "Cannot reach $host:$port — open GendevWebcam on PC and allow firewall (${t.message})")
            }
        }, "GendevOutboundConnect").start()
    }

    fun disconnectOutbound() {
        outboundClient?.let {
            it.close()
            outboundClient = null
            notifyClientCount()
        }
    }

    fun broadcastConfig(spsPps: ByteArray) {
        val ts = System.nanoTime() / 1000L
        broadcastFramed(PACKET_CONFIG, ts, spsPps)
    }

    fun broadcastVideo(data: ByteArray, timestampUs: Long, isKeyFrame: Boolean) {
        val type = if (isKeyFrame) PACKET_KEYFRAME else PACKET_FRAME
        broadcastFramed(type, timestampUs, data)
    }

    fun broadcastAudio(pcmData: ByteArray, timestampUs: Long) {
        if (!hasH264Clients) return
        broadcastFramed(PACKET_AUDIO, timestampUs, pcmData)
    }

    /**
     * Conflated latest-frame-wins JPEG enqueue.
     * Never blocks the CameraX analyzer thread; stale unsent frames are dropped
     * immediately so live video never drifts behind reality.
     */
    fun broadcastJpegFrame(jpegData: ByteArray, timestampUs: Long) {
        if (!hasH264Clients && !hasMjpegClients) return
        val seq = frameSequence.incrementAndGet()
        val replaced = pendingJpeg.getAndSet(PendingJpeg(jpegData, timestampUs, seq))
        if (replaced != null) {
            droppedPackets.incrementAndGet()
        }
        syncSenderThread?.let { LockSupport.unpark(it) }
    }

    private fun runSyncSenderLoop() {
        while (running.get()) {
            val frame = pendingJpeg.getAndSet(null)
            if (frame == null) {
                LockSupport.parkNanos(50_000_000L) // 50ms idle park; woken immediately by unpark()
                continue
            }
            val startNs = System.nanoTime()
            if (hasH264Clients) {
                broadcastFramed(PACKET_JPEG, frame.timestampUs, frame.data)
            }
            if (hasMjpegClients) {
                broadcastMjpegFrame(frame.data)
            }
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            latestSendLatencyMs.set(elapsedMs)
            if (elapsedMs > 40L) {
                onCongestionDetected(true)
            }
        }
    }

    fun broadcastHello(helloJson: JSONObject) {
        if (!hasH264Clients) return
        broadcastFramed(PACKET_JSON, System.nanoTime() / 1000L, helloJson.toString().toByteArray())
    }

    fun broadcastMjpegFrame(jpegBytes: ByteArray) {
        if (mjpegClients.isEmpty()) return
        val dead = mutableListOf<MjpegClient>()
        val header = (
            "--gendevframe\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${jpegBytes.size}\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        val tail = "\r\n".toByteArray(Charsets.US_ASCII)

        for (client in mjpegClients) {
            if (!client.writeFrame(header, jpegBytes, tail)) {
                dead.add(client)
            } else {
                bytesSentWindow.addAndGet(jpegBytes.size.toLong())
            }
        }
        if (dead.isNotEmpty()) {
            dead.forEach {
                it.close()
                mjpegClients.remove(it)
            }
            notifyClientCount()
        }
    }

    fun consumeBytesSent(): Long = bytesSentWindow.getAndSet(0L)
    fun consumeDroppedPackets(): Long = droppedPackets.getAndSet(0L)

    private fun broadcastFramed(type: Byte, timestampUs: Long, payload: ByteArray) {
        val outbound = outboundClient
        var congested = false
        if (outbound != null) {
            val ok = outbound.sendPacket(type, timestampUs, payload)
            if (!ok) {
                if (outbound.isDead) {
                    outbound.close()
                    outboundClient = null
                    notifyClientCount()
                } else {
                    droppedPackets.incrementAndGet()
                    congested = true
                }
            } else {
                bytesSentWindow.addAndGet((13 + payload.size).toLong())
            }
        }

        if (h264Clients.isNotEmpty()) {
            val dead = mutableListOf<FramedClient>()
            for (client in h264Clients) {
                val ok = client.sendPacket(type, timestampUs, payload)
                if (!ok) {
                    if (client.isDead) {
                        dead.add(client)
                    } else {
                        droppedPackets.incrementAndGet()
                        congested = true
                    }
                } else {
                    bytesSentWindow.addAndGet((13 + payload.size).toLong())
                }
            }
            if (dead.isNotEmpty()) {
                dead.forEach {
                    it.close()
                    h264Clients.remove(it)
                }
                notifyClientCount()
            }
        }

        if (congested) {
            onCongestionDetected(true)
        }
    }

    private fun runTcpServer() {
        var attempt = 0
        while (running.get() && tcpServerSocket == null && attempt < 3) {
            try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(H264_TCP_PORT))
                }
                tcpServerSocket = server
            } catch (t: Throwable) {
                attempt++
                Log.w(TAG, "TCP bind attempt $attempt failed: ${t.message}")
                if (attempt < 3) runCatching { Thread.sleep(300L) }
            }
        }
        val server = tcpServerSocket ?: return
        try {
            while (running.get()) {
                val socket = server.accept()
                socket.tcpNoDelay = true
                socket.sendBufferSize = 512 * 1024
                val client = FramedClient(socket, isOutbound = false)
                h264Clients.add(client)
                getCachedConfig()?.let { cfg ->
                    client.sendPacket(PACKET_CONFIG, System.nanoTime() / 1000L, cfg)
                }
                requestKeyFrame()
                notifyClientCount()
                Thread({ readClientControl(client) }, "GendevClientCtrl").start()
            }
        } catch (t: Throwable) {
            if (running.get()) Log.w(TAG, "TCP server error: ${t.message}")
        }
    }

    private fun readClientControl(client: FramedClient) {
        try {
            val reader = BufferedReader(InputStreamReader(client.socket.getInputStream()))
            while (running.get() && !client.isDead) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                runCatching {
                    val json = JSONObject(line)
                    val type = json.optString("type")
                    val cmd = json.optString("cmd")
                    when {
                        type == "ping" || cmd == "ping" -> {
                            val t0 = json.optLong("ts", json.optLong("t", 0L))
                            val pong = JSONObject()
                                .put("type", "pong")
                                .put("ts", t0)
                                .put("seq", frameSequence.get())
                                .put("sendMs", latestSendLatencyMs.get())
                                .toString()
                            client.sendPacket(PACKET_JSON, System.nanoTime() / 1000L, pong.toByteArray())
                        }
                        type == "pong" -> {
                            val t0 = json.optLong("ts", 0L)
                            if (t0 > 0L) {
                                val rtt = (System.currentTimeMillis() - t0).toInt().coerceIn(1, 5000)
                                onRttUpdated(rtt)
                            }
                        }
                        else -> onRemoteCommand(json)
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            client.close()
            h264Clients.remove(client)
            if (outboundClient === client) outboundClient = null
            notifyClientCount()
        }
    }

    private fun runHttpServer() {
        try {
            val server = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(HTTP_MJPEG_PORT))
            }
            httpServerSocket = server
            while (running.get()) {
                val socket = server.accept()
                Thread({ handleHttpClient(socket) }, "GendevHttpWorker").start()
            }
        } catch (t: Throwable) {
            if (running.get()) Log.w(TAG, "HTTP MJPEG server error: ${t.message}")
        }
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = reader.readLine() ?: run {
                socket.close()
                return
            }
            // Drain remaining request headers
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
            }

            val path = requestLine.split(" ").getOrNull(1) ?: "/"
            val out = BufferedOutputStream(socket.getOutputStream())

            when {
                path.startsWith("/status") -> {
                    val body = statusJsonProvider().toByteArray(Charsets.UTF_8)
                    val header = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Content-Length: ${body.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                    out.write(header)
                    out.write(body)
                    out.flush()
                    socket.close()
                }

                path.startsWith("/video") || path.startsWith("/mjpeg") -> {
                    val header = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                            "Pragma: no-cache\r\n" +
                            "Connection: close\r\n" +
                            "Content-Type: multipart/x-mixed-replace; boundary=gendevframe\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                    out.write(header)
                    out.flush()
                    val client = MjpegClient(socket, out)
                    mjpegClients.add(client)
                    notifyClientCount()
                }

                else -> {
                    val html = (
                        "<!doctype html><html><head><meta charset='utf-8'>" +
                            "<title>Gendev Webcam</title>" +
                            "<style>body{margin:0;background:#090C10;color:#F1F5F9;font-family:sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;min-height:100vh}" +
                            "img{max-width:94vw;max-height:78vh;border-radius:14px;border:1px solid #283446;background:#000}" +
                            "p{color:#94A3B8;font-size:13px}</style></head><body>" +
                            "<h2>Gendev Webcam • Live LAN Feed</h2>" +
                            "<img src='/video' alt='Live Stream'/>" +
                            "<p>Direct MJPEG endpoint: /video • Telemetry JSON: /status • H.264 TCP port: 47471</p>" +
                            "</body></html>"
                        ).toByteArray(Charsets.UTF_8)
                    val header = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${html.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                    out.write(header)
                    out.write(html)
                    out.flush()
                    socket.close()
                }
            }
        } catch (_: Throwable) {
            runCatching { socket.close() }
        }
    }

    private fun notifyClientCount() {
        val count = activeClientCount
        if (totalClients.getAndSet(count) != count) {
            onClientCountChanged(count)
        }
    }

    private class FramedClient(val socket: Socket, val isOutbound: Boolean) {
        private val lock = Any()
        private val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 65_536))

        @Volatile
        var isDead: Boolean = false
            private set

        fun sendPacket(type: Byte, timestampUs: Long, payload: ByteArray): Boolean {
            if (isDead || socket.isClosed) {
                isDead = true
                return false
            }
            return synchronized(lock) {
                try {
                    val startNs = System.nanoTime()
                    out.writeByte(type.toInt())
                    out.writeLong(timestampUs)
                    out.writeInt(payload.size)
                    out.write(payload)
                    out.flush()
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    elapsedMs < 180L
                } catch (_: Throwable) {
                    isDead = true
                    false
                }
            }
        }

        fun close() {
            isDead = true
            runCatching { socket.close() }
        }
    }

    private class MjpegClient(val socket: Socket, val out: OutputStream) {
        private val lock = Any()

        @Volatile
        var isDead: Boolean = false
            private set

        fun writeFrame(header: ByteArray, jpeg: ByteArray, tail: ByteArray): Boolean {
            if (isDead || socket.isClosed) {
                isDead = true
                return false
            }
            return synchronized(lock) {
                try {
                    out.write(header)
                    out.write(jpeg)
                    out.write(tail)
                    out.flush()
                    true
                } catch (_: Throwable) {
                    isDead = true
                    false
                }
            }
        }

        fun close() {
            isDead = true
            runCatching { socket.close() }
        }
    }
}
