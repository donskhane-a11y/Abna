package com.example.model

data class ServerState(
    val isRunning: Boolean = false,
    val hostIp: String = "192.168.49.1",
    val port: Int = 8282,
    val connectedClientsCount: Int = 0,
    val activeConnectionsCount: Int = 0,
    val uploadSpeedBytes: Long = 0L,
    val downloadSpeedBytes: Long = 0L,
    val totalUploadedBytes: Long = 0L,
    val totalDownloadedBytes: Long = 0L,
    val startedAtMillis: Long? = null,
    val errorMessage: String? = null
)

data class WifiDirectState(
    val isGroupActive: Boolean = false,
    val ssid: String = "",
    val passphrase: String = "",
    val groupOwnerIp: String = "192.168.49.1",
    val connectedClientsCount: Int = 0,
    val isWifiEnabled: Boolean = true,
    val errorMessage: String? = null
)

data class ProxyConfig(
    val port: Int = 8282,
    val requireAuth: Boolean = false,
    val authPin: String = "8899",
    val allowOnlyLocalSubnet: Boolean = true,
    val maxConcurrentClients: Int = 10,
    val servePacFile: Boolean = true,
    val hotspotSsid: String = "VPN-Share-Hotspot",
    val hotspotPassword: String = "12345678"
)

data class ConnectedClient(
    val id: String,
    val ipAddress: String,
    val hostname: String = "Guest Device",
    val firstSeenMillis: Long = System.currentTimeMillis(),
    val lastActivityMillis: Long = System.currentTimeMillis(),
    val bytesUploaded: Long = 0L,
    val bytesDownloaded: Long = 0L,
    val isBlocked: Boolean = false
)

data class VpnStatus(
    val isVpnDetected: Boolean = false,
    val vpnInterfaceName: String? = null,
    val localIp: String = "192.168.49.1",
    val allInterfaces: List<InterfaceInfo> = emptyList(),
    val publicIp: String? = null,
    val isHotspotActive: Boolean = false,
    val latencyMs: Long? = null
)

data class InterfaceInfo(
    val name: String,
    val ip: String,
    val isVpn: Boolean,
    val isUp: Boolean
)

data class DiagnosticResult(
    val testName: String,
    val isSuccess: Boolean,
    val latencyMs: Long,
    val message: String
)

enum class PlatformGuide(val id: String, val titleEn: String, val titleAr: String, val iconName: String) {
    ANDROID("android", "Android Phone / Tablet", "هاتف أو تابلت أندرويد", "android"),
    IOS("ios", "iPhone / iPad (iOS)", "آيفون أو آيباد (iOS)", "apple"),
    WINDOWS("windows", "Windows 10 / 11", "كمبيوتر ويندوز 10 / 11", "laptop"),
    MACOS("macos", "Apple Mac (macOS)", "ماك بوك (macOS)", "desktop"),
    LINUX("linux", "Linux OS", "نظام لينكس", "terminal"),
    CONSOLE("console", "Smart TV / PlayStation", "شاشة ذكية / بلايستيشن", "tv")
}

enum class SharingMode {
    PROXY,
    DIRECT_SHIZUKU
}

enum class DirectTransport(
    val tetheringType: Int,
    val label: String,
    val softApLabel: String
) {
    WIFI_HOTSPOT(0, "Wi-Fi Hotspot", "HOTSPOT SOFTAP"),
    USB_CABLE(1, "USB Cable", "USB TETHERING"),
    BLUETOOTH(2, "Bluetooth", "BLUETOOTH PAN")
}

data class ShizukuState(
    val isInstalled: Boolean = false,
    val isServiceRunning: Boolean = false,
    val hasPermission: Boolean = false,
    val shizukuUid: Int = -1,
    val shizukuVersion: Int = -1,
    val selectedTransport: DirectTransport = DirectTransport.WIFI_HOTSPOT,
    val isConnecting: Boolean = false,
    val isDirectRoutingActive: Boolean = false,
    val tunInterfaceName: String? = null,
    val tetheringActive: Boolean = false,
    val isVpnBound: Boolean = false,
    val activeClientsCount: Int = 0,
    val startedAtMillis: Long? = null,
    val uploadSpeedBytes: Long = 0L,
    val downloadSpeedBytes: Long = 0L,
    val bytesUploaded: Long = 0L,
    val bytesDownloaded: Long = 0L,
    val errorMessage: String? = null
)

data class AutoDisconnectState(
    val selectedHours: Int? = null,
    val disconnectAtMillis: Long? = null
)
