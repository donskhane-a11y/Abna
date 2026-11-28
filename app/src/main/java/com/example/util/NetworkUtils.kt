package com.example.util

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.example.model.InterfaceInfo
import com.example.model.VpnStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.Locale

object NetworkUtils {

    fun requiredWifiDirectPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
    }

    fun requiredWifiDirectPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
    }

    fun requiredStartupPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.POST_NOTIFICATIONS
            )
        } else {
            requiredWifiDirectPermissions()
        }
    }

    fun hasWifiDirectPermissions(context: Context): Boolean {
        val perm = requiredWifiDirectPermission()
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
    }

    fun isWifiEnabled(context: Context): Boolean {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return wifiManager?.isWifiEnabled ?: false
    }

    /**
     * Enables Wi-Fi directly on Android < 10 or opens Android's floating Wi-Fi Panel inside the app on Android 10+.
     */
    fun enableOrOpenWifi(context: Context): Boolean {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && wifiManager != null) {
            try {
                @Suppress("DEPRECATION")
                if (wifiManager.setWifiEnabled(true)) {
                    return true
                }
            } catch (_: Exception) {}
        }

        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Intent(Settings.Panel.ACTION_WIFI))
            }
            add(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
        for (intent in intents) {
            try {
                if (context !is Activity) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return true
            } catch (_: Exception) {}
        }
        return false
    }

    /**
     * Inspects active network capabilities and all system network interfaces to determine VPN status.
     */
    fun checkVpnStatus(context: Context): VpnStatus {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        var isVpnFromCaps = false

        if (connectivityManager != null) {
            val activeNetwork = connectivityManager.activeNetwork
            if (activeNetwork != null) {
                val caps = connectivityManager.getNetworkCapabilities(activeNetwork)
                if (caps != null) {
                    val hasVpnTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    val notVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    isVpnFromCaps = hasVpnTransport || !notVpn
                }
            }
        }

        val interfaceList = mutableListOf<InterfaceInfo>()
        var foundVpnInterface: String? = null
        var wifiDirectIp: String? = null
        var hotspotIp: String? = null
        var wifiLanIp: String? = null

        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (iface in interfaces) {
                val name = iface.name.lowercase(Locale.ROOT)
                val isUp = iface.isUp && !iface.isLoopback
                // Note: p2p* is Wi-Fi Direct group interface (192.168.49.1), NOT a VPN tunnel
                val isVpnName = name.startsWith("tun") || name.startsWith("ppp") ||
                        name.startsWith("tap") || name.startsWith("wg") ||
                        name.contains("vpn")

                val addresses = Collections.list(iface.inetAddresses)
                for (addr in addresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val hostAddress = addr.hostAddress ?: continue
                        val isVpn = isVpnName || isVpnFromCaps
                        if (isVpnName && foundVpnInterface == null && isUp) {
                            foundVpnInterface = iface.name
                        }

                        interfaceList.add(
                            InterfaceInfo(
                                name = iface.name,
                                ip = hostAddress,
                                isVpn = isVpnName,
                                isUp = isUp
                            )
                        )

                        // Wi-Fi Direct Group Owner interface (192.168.49.1)
                        if (name.startsWith("p2p") || hostAddress.startsWith("192.168.49.")) {
                            wifiDirectIp = hostAddress
                        } else if (name.contains("ap") || name.contains("wlan1") || name.contains("rndis") || hostAddress.startsWith("192.168.43.")) {
                            hotspotIp = hostAddress
                        } else if (name.startsWith("wlan") || name.startsWith("eth")) {
                            if (wifiLanIp == null) wifiLanIp = hostAddress
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Fallbacks
        }

        val primaryLocalIp = wifiDirectIp ?: hotspotIp ?: wifiLanIp ?: "192.168.49.1"
        val isVpnActive = isVpnFromCaps || foundVpnInterface != null

        return VpnStatus(
            isVpnDetected = isVpnActive,
            vpnInterfaceName = foundVpnInterface ?: if (isVpnActive) "VPN (tun0)" else null,
            localIp = primaryLocalIp,
            allInterfaces = interfaceList,
            isHotspotActive = wifiDirectIp != null || hotspotIp != null
        )
    }

    /**
     * Resolves the primary local IP address where friends can reach this device.
     * Prioritizes Wi-Fi Direct (192.168.49.1), then Hotspot (192.168.43.1).
     */
    fun getLocalIpAddress(): String {
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            var hotspotCandidate: String? = null
            var candidateIp: String? = null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase(Locale.ROOT)
                // Skip VPN tunnels for the local bind IP
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("wg")) continue

                for (addr in Collections.list(iface.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (name.startsWith("p2p") || ip == "192.168.49.1" || ip.startsWith("192.168.49.")) {
                            return ip // Standard Android Wi-Fi Direct subnet
                        }
                        if (ip.startsWith("192.168.43.")) {
                            hotspotCandidate = ip // Standard Android Hotspot subnet
                        }
                        if (candidateIp == null) {
                            candidateIp = ip
                        }
                    }
                }
            }
            if (hotspotCandidate != null) return hotspotCandidate
            if (candidateIp != null) return candidateIp
        } catch (_: Exception) {
            // Fallback
        }
        return "192.168.49.1"
    }

    /**
     * Measures TCP connection latency to a reliable DNS host.
     */
    suspend fun measurePingLatency(host: String = "1.1.1.1", port: Int = 53): Long = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 2500)
            }
            System.currentTimeMillis() - start
        } catch (_: Exception) {
            -1L
        }
    }

    /**
     * Retrieves the external public IP (via VPN tunnel).
     */
    suspend fun fetchPublicIp(): String? = withContext(Dispatchers.IO) {
        val endpoints = listOf("https://api.ipify.org", "https://icanhazip.com", "https://ifconfig.me/ip")
        for (endpoint in endpoints) {
            try {
                val url = URL(endpoint)
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", "VPNShare/1.0")
                if (conn.responseCode == 200) {
                    BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                        val ip = reader.readLine()?.trim()
                        if (!ip.isNullOrEmpty() && ip.length <= 45) {
                            return@withContext ip
                        }
                    }
                }
            } catch (_: Exception) {
                // Try next endpoint
            }
        }
        null
    }

    /**
     * Opens Android Hotspot / Tethering settings screen.
     */
    fun openHotspotSettings(context: Context) {
        val intentList = listOf(
            Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_WIFI_SETTINGS)
        )
        for (intent in intentList) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (_: Exception) {
                // Try next intent
            }
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        return when {
            bytesPerSec >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / (1024.0 * 1024.0))
            bytesPerSec >= 1024 -> String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
            else -> "$bytesPerSec B/s"
        }
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }

    fun formatDuration(durationMillis: Long): String {
        val seconds = (durationMillis / 1000) % 60
        val minutes = (durationMillis / (1000 * 60)) % 60
        val hours = durationMillis / (1000 * 60 * 60)
        return if (hours > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
