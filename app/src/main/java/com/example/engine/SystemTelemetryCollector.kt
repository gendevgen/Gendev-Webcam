package com.example.engine

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import java.net.Inet4Address
import java.net.NetworkInterface

data class DeviceSystemSnapshot(
    val batteryPercent: Int,
    val batteryTempC: Float,
    val isCharging: Boolean,
    val ramUsedMb: Int,
    val ramTotalMb: Int,
    val cpuLoadPercent: Int,
    val localIp: String,
    val wifiRssiDbm: Int,
    val linkSpeedMbps: Int,
)

class SystemTelemetryCollector(private val context: Context) {

    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var lastProcTimeMs = 0L
    private var lastWallTimeMs = 0L

    fun sample(): DeviceSystemSnapshot {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else 100
        val tempTenths = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)
        val totalMb = (memInfo.totalMem / (1024L * 1024L)).toInt()
        val appRuntimeUsed = ((Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024L * 1024L)).toInt()

        val cpuPct = sampleAppCpuPercent()
        val ip = findLocalIpv4()
        val (rssi, linkSpeed) = readWifiSignal()

        return DeviceSystemSnapshot(
            batteryPercent = batteryPct.coerceIn(0, 100),
            batteryTempC = tempTenths / 10f,
            isCharging = charging,
            ramUsedMb = appRuntimeUsed.coerceAtLeast(1),
            ramTotalMb = totalMb.coerceAtLeast(512),
            cpuLoadPercent = cpuPct.coerceIn(0, 100),
            localIp = ip,
            wifiRssiDbm = rssi,
            linkSpeedMbps = linkSpeed,
        )
    }

    private fun sampleAppCpuPercent(): Int {
        val nowWall = System.currentTimeMillis()
        val nowProc = android.os.Process.getElapsedCpuTime()
        if (lastWallTimeMs == 0L || nowWall <= lastWallTimeMs) {
            lastWallTimeMs = nowWall
            lastProcTimeMs = nowProc
            return 0
        }
        val deltaWall = nowWall - lastWallTimeMs
        val deltaProc = (nowProc - lastProcTimeMs).coerceAtLeast(0)
        lastWallTimeMs = nowWall
        lastProcTimeMs = nowProc
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        return ((deltaProc * 100f) / (deltaWall * cores)).toInt().coerceIn(0, 100)
    }

    @Suppress("DEPRECATION")
    private fun readWifiSignal(): Pair<Int, Int> {
        return runCatching {
            val net = connectivityManager.activeNetwork
            val caps = connectivityManager.getNetworkCapabilities(net)
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            if (!isWifi) return 0 to 0
            val info = wifiManager?.connectionInfo ?: return 0 to 0
            val rssi = info.rssi.takeIf { it in -120..-1 } ?: 0
            val speed = info.linkSpeed.takeIf { it > 0 } ?: 0
            rssi to speed
        }.getOrDefault(0 to 0)
    }

    fun findLocalIpv4(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            val candidates = mutableListOf<Pair<Int, String>>()
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                for (addr in addrs) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val priority = when {
                            ni.name.startsWith("wlan") -> 1
                            ni.name.startsWith("eth") -> 2
                            ip.startsWith("192.168.") -> 3
                            ip.startsWith("10.") -> 4
                            ip.startsWith("172.") -> 5
                            else -> 6
                        }
                        candidates.add(priority to ip)
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second ?: "127.0.0.1"
        }.getOrDefault("127.0.0.1")
    }
}
