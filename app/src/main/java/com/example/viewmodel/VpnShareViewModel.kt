package com.example.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.VpnShareApp
import com.example.model.DiagnosticResult
import com.example.model.DirectTransport
import com.example.model.ProxyConfig
import com.example.model.SharingMode
import com.example.util.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

class VpnShareViewModel : ViewModel() {

    private val app = VpnShareApp.instance

    val sharingMode = app.sharingMode
    val serverState = app.serverState
    val proxyConfig = app.proxyConfig
    val connectedClients = app.connectedClients
    val vpnStatus = app.vpnStatus
    val wifiDirectState = app.wifiDirectState
    val shizukuState = app.shizukuState
    val autoDisconnectState = app.autoDisconnectState

    private val _diagnosticResults = MutableStateFlow<List<DiagnosticResult>>(emptyList())
    val diagnosticResults = _diagnosticResults.asStateFlow()

    private val _isTesting = MutableStateFlow(false)
    val isTesting = _isTesting.asStateFlow()

    fun toggleServer(context: Context) {
        if (serverState.value.isRunning) {
            app.stopSharing()
        } else {
            app.startSharing(port = proxyConfig.value.port)
        }
    }

    fun startServer(context: Context) {
        if (!serverState.value.isRunning) {
            app.startSharing(port = proxyConfig.value.port)
        } else {
            app.wifiDirectManager.startGroup(
                proxyConfig.value.hotspotSsid,
                proxyConfig.value.hotspotPassword
            )
        }
    }

    fun updatePort(port: Int) {
        val validPort = port.coerceIn(1024, 65535)
        app.updateConfig(proxyConfig.value.copy(port = validPort))
    }

    fun updatePin(pin: String) {
        app.updateConfig(proxyConfig.value.copy(authPin = pin))
    }

    fun toggleRequireAuth(require: Boolean) {
        app.updateConfig(proxyConfig.value.copy(requireAuth = require))
    }

    fun updateHotspotCredentials(ssid: String, pass: String) {
        app.updateConfig(proxyConfig.value.copy(hotspotSsid = ssid.trim(), hotspotPassword = pass))
        if (serverState.value.isRunning) {
            app.restartHotspotWithConfig()
        }
    }

    fun connectWifi(context: Context): Boolean {
        return NetworkUtils.enableOrOpenWifi(context)
    }

    fun resetSettingsToDefault() {
        val defaultConfig = ProxyConfig()
        app.updateConfig(defaultConfig)
    }

    fun blockClient(ip: String, blocked: Boolean) {
        app.setClientBlocked(ip, blocked)
    }

    fun refreshNetwork() {
        app.wifiDirectManager.isWifiEnabledNow()
        app.shizukuManager.refreshState()
        app.refreshVpnAndNetworkStatus()
    }

    fun setSharingMode(mode: SharingMode) {
        app.setSharingMode(mode)
    }

    fun selectDirectTransport(transport: DirectTransport) {
        app.selectDirectTransport(transport)
    }

    fun setAutoDisconnectHours(hours: Int?) {
        app.setAutoDisconnectHours(hours)
    }

    fun toggleDirectSharing() {
        val current = shizukuState.value
        if (current.isConnecting) return
        if (current.isDirectRoutingActive) {
            app.stopDirectSharing()
        } else {
            app.startDirectSharing()
        }
    }

    fun requestShizukuPermission(): Boolean {
        return app.shizukuManager.requestPermission()
    }

    fun openShizukuApp(context: Context): Boolean {
        return app.shizukuManager.openShizukuApp(context)
    }

    fun clearShizukuError() {
        app.shizukuManager.clearError()
    }

    fun clearServerError() {
        app.clearServerError()
    }

    fun runDiagnostics() {
        if (_isTesting.value) return
        _isTesting.value = true

        viewModelScope.launch(Dispatchers.IO) {
            val results = mutableListOf<DiagnosticResult>()

            val vpn = NetworkUtils.checkVpnStatus(app)
            results.add(
                DiagnosticResult(
                    testName = "VPN Tunnel Detection",
                    isSuccess = vpn.isVpnDetected,
                    latencyMs = 0,
                    message = if (vpn.isVpnDetected) {
                        "Active VPN tunnel (${vpn.vpnInterfaceName ?: "tun0"})"
                    } else {
                        "No active VPN detected. Please turn on your VPN app first"
                    }
                )
            )

            val localIp = NetworkUtils.getLocalIpAddress()
            val hasValidIp = localIp != "127.0.0.1" && localIp.isNotBlank()
            results.add(
                DiagnosticResult(
                    testName = "Local Hotspot IP",
                    isSuccess = hasValidIp,
                    latencyMs = 0,
                    message = "Host Local IP: $localIp"
                )
            )

            val dnsPing = NetworkUtils.measurePingLatency("1.1.1.1", 53)
            results.add(
                DiagnosticResult(
                    testName = "Internet Latency (Cloudflare DNS)",
                    isSuccess = dnsPing >= 0,
                    latencyMs = if (dnsPing >= 0) dnsPing else 0,
                    message = if (dnsPing >= 0) "${dnsPing} ms" else "Connection timeout"
                )
            )

            if (serverState.value.isRunning) {
                val start = System.currentTimeMillis()
                var proxyOk = false
                try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress("127.0.0.1", proxyConfig.value.port), 1500)
                        proxyOk = true
                    }
                } catch (_: Exception) {}
                val latency = System.currentTimeMillis() - start

                results.add(
                    DiagnosticResult(
                        testName = "Local Proxy Gateway",
                        isSuccess = proxyOk,
                        latencyMs = latency,
                        message = if (proxyOk) "Listening on port ${proxyConfig.value.port}" else "Port unreachable"
                    )
                )
            }

            val pubIp = NetworkUtils.fetchPublicIp()
            results.add(
                DiagnosticResult(
                    testName = "Public Outbound IP",
                    isSuccess = pubIp != null,
                    latencyMs = 0,
                    message = pubIp ?: "Unavailable"
                )
            )

            withContext(Dispatchers.Main) {
                _diagnosticResults.value = results
                _isTesting.value = false
            }
        }
    }
}
