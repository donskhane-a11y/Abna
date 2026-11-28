package com.example

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.example.ads.WortiseAdManager
import com.example.data.SettingsRepository
import com.example.model.AutoDisconnectState
import com.example.model.ConnectedClient
import com.example.model.DirectTransport
import com.example.model.ProxyConfig
import com.example.model.ServerState
import com.example.model.SharingMode
import com.example.model.ShizukuState
import com.example.model.VpnStatus
import com.example.model.WifiDirectState
import com.example.proxy.VpnProxyServer
import com.example.service.ProxyKeepAliveService
import com.example.util.DirectTetheringManager
import com.example.util.NetworkUtils
import com.example.util.ShizukuManager
import com.example.util.WifiDirectManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class VpnShareApp : Application() {

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sharingMutex = Mutex()

    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var wifiDirectManager: WifiDirectManager
        private set
    lateinit var shizukuManager: ShizukuManager
        private set
    lateinit var directTetheringManager: DirectTetheringManager
        private set

    private val _sharingMode = MutableStateFlow(SharingMode.DIRECT_SHIZUKU)
    val sharingMode: StateFlow<SharingMode> = _sharingMode.asStateFlow()

    private val _serverState = MutableStateFlow(ServerState())
    val serverState = _serverState.asStateFlow()

    private val _proxyConfig = MutableStateFlow(ProxyConfig())
    val proxyConfig = _proxyConfig.asStateFlow()

    private val _connectedClients = MutableStateFlow<List<ConnectedClient>>(emptyList())
    val connectedClients = _connectedClients.asStateFlow()

    private val _vpnStatus = MutableStateFlow(VpnStatus())
    val vpnStatus = _vpnStatus.asStateFlow()

    val wifiDirectState: StateFlow<WifiDirectState>
        get() = wifiDirectManager.state

    val shizukuState: StateFlow<ShizukuState>
        get() = shizukuManager.state

    private val _autoDisconnectState = MutableStateFlow(AutoDisconnectState())
    val autoDisconnectState: StateFlow<AutoDisconnectState> = _autoDisconnectState.asStateFlow()

    private var proxyServer: VpnProxyServer? = null
    private var autoDisconnectJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        WortiseAdManager.initialize(this)
        settingsRepository = SettingsRepository(this)
        wifiDirectManager = WifiDirectManager(this)
        wifiDirectManager.initialize()
        wifiDirectManager.onWifiDisabled = {
            if (_serverState.value.isRunning) {
                applicationScope.launch {
                    sharingMutex.withLock {
                        stopSharingInternal(errorMessage = "Wi-Fi turned off. Proxy sharing stopped.")
                    }
                }
            }
        }
        shizukuManager = ShizukuManager(this)
        shizukuManager.initialize()
        directTetheringManager = DirectTetheringManager(this, shizukuManager)

        val savedConfig = settingsRepository.loadConfig()
        _proxyConfig.value = savedConfig
        _autoDisconnectState.value = AutoDisconnectState(
            selectedHours = settingsRepository.loadAutoDisconnectHours(),
            disconnectAtMillis = null
        )

        refreshVpnAndNetworkStatus()
    }

    fun refreshVpnAndNetworkStatus() {
        wifiDirectManager.refreshGroupInfo()
        applicationScope.launch(Dispatchers.IO) {
            val status = NetworkUtils.checkVpnStatus(this@VpnShareApp)
            _vpnStatus.value = status

            val pubIp = NetworkUtils.fetchPublicIp()
            if (pubIp != null) {
                _vpnStatus.value = _vpnStatus.value.copy(publicIp = pubIp)
            }

            val latency = NetworkUtils.measurePingLatency()
            if (latency >= 0) {
                _vpnStatus.value = _vpnStatus.value.copy(latencyMs = latency)
            }
        }
    }

    fun updateConfig(newConfig: ProxyConfig) {
        _proxyConfig.value = newConfig
        settingsRepository.saveConfig(newConfig)
    }

    fun clearServerError() {
        _serverState.value = _serverState.value.copy(errorMessage = null)
    }

    fun startSharing(bindIp: String = "0.0.0.0", port: Int = _proxyConfig.value.port) {
        if (!wifiDirectManager.isWifiEnabledNow()) {
            _serverState.value = _serverState.value.copy(
                isRunning = false,
                errorMessage = "Wi-Fi is disconnected"
            )
            return
        }

        applicationScope.launch {
            sharingMutex.withLock {
                if (_serverState.value.isRunning && proxyServer != null) {
                    wifiDirectManager.startGroup(
                        _proxyConfig.value.hotspotSsid,
                        _proxyConfig.value.hotspotPassword
                    )
                    return@withLock
                }

                // Tear down any leftover server socket before binding fresh
                withContext(Dispatchers.IO) {
                    proxyServer?.stop()
                    proxyServer = null
                }

                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val server = VpnProxyServer(
                    config = _proxyConfig.value,
                    connectivityManager = cm,
                    onStatsUpdate = { activeConns, upSpeed, downSpeed, totalUp, totalDown ->
                        _serverState.value = _serverState.value.copy(
                            activeConnectionsCount = activeConns,
                            uploadSpeedBytes = upSpeed,
                            downloadSpeedBytes = downSpeed,
                            totalUploadedBytes = totalUp,
                            totalDownloadedBytes = totalDown
                        )
                    },
                    onClientUpdate = { clients ->
                        _connectedClients.value = clients
                        _serverState.value = _serverState.value.copy(connectedClientsCount = clients.size)
                    },
                    onServerError = { error ->
                        _serverState.value = _serverState.value.copy(
                            isRunning = false,
                            errorMessage = error
                        )
                        cancelActiveDisconnectCountdown()
                        releaseLocksAndService()
                    }
                )

                val savedBlockedIps = settingsRepository.loadBlockedIps()
                for (ip in savedBlockedIps) {
                    server.setBlocked(ip, true)
                }

                val bindResult = withContext(Dispatchers.IO) {
                    server.startAndBind(bindHost = bindIp, port = port)
                }

                if (bindResult.isFailure) {
                    server.stop()
                    proxyServer = null
                    _serverState.value = _serverState.value.copy(
                        isRunning = false,
                        errorMessage = bindResult.exceptionOrNull()?.localizedMessage
                            ?: "Unable to start proxy listener on port $port"
                    )
                    return@withLock
                }

                proxyServer = server

                // Start Wi-Fi Direct group (192.168.49.1) + foreground keep-alive locks
                wifiDirectManager.startGroup(
                    preferredSsid = _proxyConfig.value.hotspotSsid,
                    preferredPassword = _proxyConfig.value.hotspotPassword
                )
                acquireLocks()
                ProxyKeepAliveService.start(
                    this@VpnShareApp,
                    "Proxy active at ${WifiDirectManager.DEFAULT_P2P_IP}:$port"
                )

                _serverState.value = ServerState(
                    isRunning = true,
                    hostIp = WifiDirectManager.DEFAULT_P2P_IP,
                    port = port,
                    startedAtMillis = System.currentTimeMillis(),
                    errorMessage = null
                )
                armAutoDisconnectTimerIfConfigured()
            }
        }
    }

    fun stopSharing() {
        applicationScope.launch {
            sharingMutex.withLock {
                stopSharingInternal()
            }
        }
    }

    private suspend fun stopSharingInternal(errorMessage: String? = null) {
        cancelActiveDisconnectCountdown()
        withContext(Dispatchers.IO) {
            proxyServer?.stop()
            proxyServer = null
        }
        wifiDirectManager.stopGroup()
        releaseLocksAndService()
        _serverState.value = _serverState.value.copy(
            isRunning = false,
            uploadSpeedBytes = 0L,
            downloadSpeedBytes = 0L,
            activeConnectionsCount = 0,
            errorMessage = errorMessage
        )
    }

    fun restartHotspotWithConfig() {
        if (_serverState.value.isRunning) {
            wifiDirectManager.restartGroup(
                preferredSsid = _proxyConfig.value.hotspotSsid,
                preferredPassword = _proxyConfig.value.hotspotPassword
            )
        }
    }

    private val directSharingMutex = Mutex()

    fun setSharingMode(mode: SharingMode) {
        if (_sharingMode.value == mode) return
        if (mode == SharingMode.DIRECT_SHIZUKU && _serverState.value.isRunning) {
            stopSharing()
        } else if (mode == SharingMode.PROXY && (shizukuState.value.isDirectRoutingActive || shizukuState.value.isConnecting)) {
            stopDirectSharing()
        }
        _sharingMode.value = mode
        if (mode == SharingMode.DIRECT_SHIZUKU) {
            shizukuManager.refreshState()
        }
    }

    fun selectDirectTransport(transport: DirectTransport) {
        shizukuManager.selectTransport(transport)
    }

    fun startDirectSharing() {
        val current = shizukuState.value
        if (current.isConnecting || current.isDirectRoutingActive) return
        val currentTransport = current.selectedTransport
        shizukuManager.updateRoutingStats(
            isDirectRoutingActive = false,
            isConnecting = true,
            errorMessage = null
        )
        applicationScope.launch {
            directSharingMutex.withLock {
                if (shizukuState.value.isDirectRoutingActive) return@withLock
                ProxyKeepAliveService.start(this@VpnShareApp, "Direct Routing active")
                val res = directTetheringManager.startDirectSharing(currentTransport)
                if (res.isSuccess && shizukuState.value.isDirectRoutingActive) {
                    armAutoDisconnectTimerIfConfigured()
                } else if (res.isFailure && !_serverState.value.isRunning) {
                    ProxyKeepAliveService.stop(this@VpnShareApp)
                }
            }
        }
    }

    fun stopDirectSharing() {
        cancelActiveDisconnectCountdown()
        directTetheringManager.cancelAndStopImmediate()
        if (!_serverState.value.isRunning) {
            ProxyKeepAliveService.stop(this@VpnShareApp)
        }
        applicationScope.launch {
            directTetheringManager.stopDirectSharingLocked()
            if (!_serverState.value.isRunning && !shizukuState.value.isDirectRoutingActive) {
                ProxyKeepAliveService.stop(this@VpnShareApp)
            }
        }
    }

    fun setAutoDisconnectHours(hours: Int?) {
        val validHours = if (hours != null && hours in 1..8) hours else null
        settingsRepository.saveAutoDisconnectHours(validHours)

        if (validHours == null) {
            autoDisconnectJob?.cancel()
            autoDisconnectJob = null
            _autoDisconnectState.value = AutoDisconnectState(
                selectedHours = null,
                disconnectAtMillis = null
            )
            return
        }

        val isAnyActive = _serverState.value.isRunning || shizukuState.value.isDirectRoutingActive
        if (isAnyActive) {
            scheduleAutoDisconnect(validHours)
        } else {
            autoDisconnectJob?.cancel()
            autoDisconnectJob = null
            _autoDisconnectState.value = AutoDisconnectState(
                selectedHours = validHours,
                disconnectAtMillis = null
            )
        }
    }

    private fun armAutoDisconnectTimerIfConfigured() {
        val hours = _autoDisconnectState.value.selectedHours ?: return
        scheduleAutoDisconnect(hours)
    }

    private fun scheduleAutoDisconnect(hours: Int) {
        autoDisconnectJob?.cancel()
        val durationMs = hours * 3_600_000L
        val targetWallMs = System.currentTimeMillis() + durationMs
        val targetElapsedMs = SystemClock.elapsedRealtime() + durationMs

        _autoDisconnectState.value = AutoDisconnectState(
            selectedHours = hours,
            disconnectAtMillis = targetWallMs
        )

        autoDisconnectJob = applicationScope.launch {
            while (isActive) {
                val remainingMs = targetElapsedMs - SystemClock.elapsedRealtime()
                if (remainingMs <= 0L) {
                    break
                }
                delay(minOf(remainingMs, 10_000L))
            }
            if (!isActive) return@launch

            _autoDisconnectState.value = _autoDisconnectState.value.copy(disconnectAtMillis = null)
            if (_serverState.value.isRunning) {
                sharingMutex.withLock {
                    if (_serverState.value.isRunning) {
                        stopSharingInternal()
                    }
                }
            }
            if (shizukuState.value.isDirectRoutingActive || shizukuState.value.isConnecting) {
                stopDirectSharing()
            }
        }
    }

    private fun cancelActiveDisconnectCountdown() {
        autoDisconnectJob?.cancel()
        autoDisconnectJob = null
        if (_autoDisconnectState.value.disconnectAtMillis != null) {
            _autoDisconnectState.value = _autoDisconnectState.value.copy(disconnectAtMillis = null)
        }
    }

    fun setClientBlocked(ip: String, blocked: Boolean) {
        proxyServer?.setBlocked(ip, blocked)
        _connectedClients.value = _connectedClients.value.map { client ->
            if (client.ipAddress == ip) client.copy(isBlocked = blocked) else client
        }

        val currentBlocked = settingsRepository.loadBlockedIps().toMutableSet()
        if (blocked) {
            currentBlocked.add(ip)
        } else {
            currentBlocked.remove(ip)
        }
        settingsRepository.saveBlockedIps(currentBlocked)
    }

    private fun acquireLocks() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null) {
                wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KHALED::ProxyLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}

        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiLock == null && wm != null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "KHALED::ProxyWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocksAndService() {
        if (!shizukuState.value.isDirectRoutingActive && !shizukuState.value.isConnecting) {
            ProxyKeepAliveService.stop(this)
        }
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
    }

    companion object {
        lateinit var instance: VpnShareApp
            private set
    }
}
