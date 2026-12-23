package com.example.engine

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.example.model.DiscoveredPc
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic zero-cloud LAN discovery using both:
 *  - UDP Broadcast Beacons on port 47470 (works seamlessly on Windows Firewall LANs)
 *  - Android NsdManager / mDNS service `_gendevcam._tcp.`
 */
class LanDiscoveryManager(
    context: Context,
    private val onPcsUpdated: (List<DiscoveredPc>) -> Unit,
    private val onPcDiscovered: ((DiscoveredPc) -> Unit)? = null,
    private val onWakeRequested: ((String, Int, String) -> Unit)? = null,
) {
    companion object {
        private const val TAG = "LanDiscovery"
        const val UDP_DISCOVERY_PORT = 47470
        const val SERVICE_TYPE = "_gendevcam._tcp."
        private const val STALE_TIMEOUT_MS = 18_000L
    }

    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val running = AtomicBoolean(false)
    private val discoveredMap = ConcurrentHashMap<String, DiscoveredPc>()

    private var udpSocket: DatagramSocket? = null
    private var listenerThread: Thread? = null
    private var beaconThread: Thread? = null
    private var nsdListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    @Volatile
    private var beaconDeviceName: String = "Android Phone"

    @Volatile
    private var beaconSlot: Int = 1

    @Volatile
    var isConnectedToPc: Boolean = false

    fun start(deviceName: String, slot: Int) {
        beaconDeviceName = deviceName
        beaconSlot = slot
        if (running.getAndSet(true)) {
            sendBeacon(deviceName, slot)
            return
        }
        startUdpListener()
        startBeaconLoop()
        startNsdDiscovery()
        registerPhoneService(deviceName, slot)
        sendBeacon(deviceName, slot)
    }

    fun updateBeaconIdentity(deviceName: String, slot: Int) {
        beaconDeviceName = deviceName
        beaconSlot = slot
    }

    private fun startBeaconLoop() {
        beaconThread = Thread({
            while (running.get()) {
                if (!isConnectedToPc) {
                    sendBeaconNow(beaconDeviceName, beaconSlot)
                }
                try {
                    Thread.sleep(if (isConnectedToPc) 4000L else 1000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "GendevUdpBeaconLoop").apply { start() }
    }

    fun sendBeacon(deviceName: String, slot: Int) {
        beaconDeviceName = deviceName
        beaconSlot = slot
        Thread({
            sendBeaconNow(deviceName, slot)
            pruneAndEmit()
        }, "GendevUdpBeacon").start()
    }

    private fun sendBeaconNow(deviceName: String, slot: Int) {
        try {
            val payload = JSONObject()
                .put("app", "gendev-webcam")
                .put("role", "phone")
                .put("name", deviceName)
                .put("slot", slot)
                .put("tcpPort", LanStreamServer.H264_TCP_PORT)
                .put("httpPort", LanStreamServer.HTTP_MJPEG_PORT)
                .toString()
                .toByteArray(Charsets.UTF_8)

            val targets = LinkedHashSet<String>()
            targets.add("255.255.255.255")
            runCatching {
                val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val ni = interfaces.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) {
                        ia.broadcast?.hostAddress?.let { targets.add(it) }
                    }
                }
            }

            DatagramSocket().use { sock ->
                sock.broadcast = true
                for (ip in targets) {
                    runCatching {
                        val packet = DatagramPacket(
                            payload,
                            payload.size,
                            InetAddress.getByName(ip),
                            UDP_DISCOVERY_PORT,
                        )
                        sock.send(packet)
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun measureTcpRtt(host: String, port: Int, onResult: (Int?) -> Unit) {
        Thread({
            val rtt = runCatching {
                val t0 = System.nanoTime()
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 1500)
                }
                ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
            }.getOrNull()
            onResult(rtt)
        }, "GendevRttProbe").start()
    }

    private fun startUdpListener() {
        listenerThread = Thread({
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(UDP_DISCOVERY_PORT))
                }
                udpSocket = socket
                val buf = ByteArray(1024)
                while (running.get()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val host = pkt.address?.hostAddress ?: continue
                    runCatching {
                        val json = JSONObject(msg)
                        if (json.optString("app") == "gendev-webcam" &&
                            json.optString("cmd") == "wake"
                        ) {
                            val targetSlot = json.optInt("slot", beaconSlot)
                            if (targetSlot == 0 || targetSlot == beaconSlot) {
                                val pcPort = json.optInt("tcpPort", 47471)
                                val pcName = json.optString("name", "Windows PC")
                                onWakeRequested?.invoke(host, pcPort, pcName)
                                sendBeacon(beaconDeviceName, beaconSlot)
                            }
                        } else if (json.optString("app") == "gendev-webcam" &&
                            json.optString("role") == "pc"
                        ) {
                            val id = "$host:${json.optInt("tcpPort", 47471)}"
                            val pc = DiscoveredPc(
                                id = id,
                                name = json.optString("name", "Windows PC"),
                                host = host,
                                port = json.optInt("tcpPort", 47471),
                                httpPort = json.optInt("httpPort", 47472),
                                lastSeenMs = System.currentTimeMillis(),
                                source = "UDP LAN",
                                activeSlots = json.optInt("activeSlots", 0),
                                maxSlots = json.optInt("maxSlots", 8),
                                requiresPassword = json.optBoolean("requiresPassword", false),
                            )
                            discoveredMap[id] = pc
                            pruneAndEmit()
                            onPcDiscovered?.invoke(pc)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) Log.w(TAG, "UDP discovery listener stopped: ${t.message}")
            }
        }, "GendevUdpListener").apply { start() }
    }

    private fun startNsdDiscovery() {
        val mgr = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
            override fun onDiscoveryStarted(serviceType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceName.contains("Desktop", ignoreCase = true) &&
                    !serviceInfo.serviceName.contains("PC", ignoreCase = true)
                ) {
                    return
                }
                runCatching {
                    @Suppress("DEPRECATION")
                    mgr.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo?, err: Int) = Unit
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = info.host?.hostAddress ?: return
                                val id = "$host:${info.port}"
                                discoveredMap[id] = DiscoveredPc(
                                    id = id,
                                    name = info.serviceName,
                                    host = host,
                                    port = info.port.takeIf { it > 0 } ?: 47471,
                                    lastSeenMs = System.currentTimeMillis(),
                                    source = "mDNS",
                                )
                                pruneAndEmit()
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                discoveredMap.entries.removeIf { it.value.name == serviceInfo.serviceName }
                pruneAndEmit()
            }
        }
        nsdListener = listener
        runCatching { mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun registerPhoneService(deviceName: String, slot: Int) {
        val mgr = nsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = "GendevCam-$slot-$deviceName"
            serviceType = SERVICE_TYPE
            port = LanStreamServer.H264_TCP_PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun pruneAndEmit() {
        val now = System.currentTimeMillis()
        discoveredMap.entries.removeIf { now - it.value.lastSeenMs > STALE_TIMEOUT_MS }
        onPcsUpdated(discoveredMap.values.sortedBy { it.name })
    }

    fun stop() {
        running.set(false)
        beaconThread?.interrupt()
        beaconThread = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        nsdListener?.let { listener -> runCatching { nsdManager?.stopServiceDiscovery(listener) } }
        registrationListener?.let { listener -> runCatching { nsdManager?.unregisterService(listener) } }
        nsdListener = null
        registrationListener = null
    }
}
