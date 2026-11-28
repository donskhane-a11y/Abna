package com.example.util

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.example.model.WifiDirectState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages Android Wi-Fi Direct (P2P Group Owner) hotspot creation.
 * Creating a Wi-Fi Direct group broadcasts a standard WPA2 Wi-Fi network
 * and assigns the fixed IP 192.168.49.1 to this host device without root.
 */
class WifiDirectManager(private val context: Context) {

    private val appContext = context.applicationContext
    private val wifiP2pManager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val wifiManager: WifiManager? =
        appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var channel: WifiP2pManager.Channel? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(WifiDirectState())
    val state = _state.asStateFlow()

    private var isReceiverRegistered = false

    @Volatile
    private var shouldMaintainGroup = false
    private var desiredSsid: String? = null
    private var desiredPassword: String? = null
    var onWifiDisabled: (() -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                    val wifiState = intent.getIntExtra(
                        WifiManager.EXTRA_WIFI_STATE,
                        WifiManager.WIFI_STATE_UNKNOWN
                    )
                    when (wifiState) {
                        WifiManager.WIFI_STATE_ENABLED -> {
                            _state.value = _state.value.copy(
                                isWifiEnabled = true,
                                errorMessage = null
                            )
                            refreshGroupInfo()
                        }
                        WifiManager.WIFI_STATE_DISABLED -> {
                            val wasMaintaining = shouldMaintainGroup
                            shouldMaintainGroup = false
                            _state.value = _state.value.copy(
                                isWifiEnabled = false,
                                isGroupActive = false,
                                errorMessage = "Wi-Fi is disconnected. Turn ON Wi-Fi to broadcast 192.168.49.1"
                            )
                            if (wasMaintaining) {
                                onWifiDisabled?.invoke()
                            }
                        }
                        // Ignore transient WIFI_STATE_ENABLING / DISABLING / UNKNOWN flickers
                    }
                }
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val p2pState = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    )
                    val enabled = p2pState == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    _state.value = _state.value.copy(
                        isWifiEnabled = enabled || (wifiManager?.isWifiEnabled == true),
                        errorMessage = if (!enabled && wifiManager?.isWifiEnabled == false) {
                            "Wi-Fi is disconnected. Turn ON Wi-Fi to broadcast 192.168.49.1"
                        } else {
                            _state.value.errorMessage
                        }
                    )
                    if (enabled) {
                        refreshGroupInfo()
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    refreshGroupInfo()
                }
            }
        }
    }

    fun initialize() {
        _state.value = _state.value.copy(isWifiEnabled = wifiManager?.isWifiEnabled ?: true)
        if (wifiP2pManager != null && channel == null) {
            channel = wifiP2pManager.initialize(appContext, Looper.getMainLooper()) {
                // Re-initialize channel on next operation if framework disconnected it
                channel = null
            }
        }
        if (!isReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    appContext.registerReceiver(receiver, filter)
                }
                isReceiverRegistered = true
            } catch (_: Exception) {}
        }
    }

    fun isWifiEnabledNow(): Boolean {
        val enabled = wifiManager?.isWifiEnabled ?: true
        _state.value = _state.value.copy(
            isWifiEnabled = enabled,
            errorMessage = if (!enabled) "Wi-Fi is disconnected. Turn ON Wi-Fi to broadcast 192.168.49.1" else null
        )
        return enabled
    }

    @SuppressLint("MissingPermission")
    fun startGroup(preferredSsid: String? = null, preferredPassword: String? = null) {
        initialize()
        mainHandler.removeCallbacksAndMessages(null)
        shouldMaintainGroup = true
        desiredSsid = preferredSsid
        desiredPassword = preferredPassword

        val manager = wifiP2pManager
        val ch = channel
        if (manager == null || ch == null) {
            _state.value = _state.value.copy(
                errorMessage = "Wi-Fi Direct hardware is not available on this device"
            )
            return
        }

        if (!NetworkUtils.hasWifiDirectPermissions(appContext)) {
            _state.value = _state.value.copy(
                errorMessage = "Nearby Wi-Fi permission required to start 192.168.49.1 Wi-Fi sharing"
            )
            return
        }

        val isWifiOn = wifiManager?.isWifiEnabled ?: true
        if (!isWifiOn) {
            _state.value = _state.value.copy(
                isWifiEnabled = false,
                errorMessage = "Turn ON Wi-Fi on this phone to broadcast Wi-Fi Direct (192.168.49.1)"
            )
            return
        }

        try {
            manager.requestGroupInfo(ch) { existingGroup ->
                if (!shouldMaintainGroup) return@requestGroupInfo
                val targetSsid = preferredSsid?.let { normalizeWifiDirectSsid(it) }
                if (existingGroup != null && existingGroup.isGroupOwner) {
                    val ssidChanged = !targetSsid.isNullOrBlank() && existingGroup.networkName != targetSsid
                    val passChanged = !preferredPassword.isNullOrBlank() &&
                        !existingGroup.passphrase.isNullOrBlank() &&
                        existingGroup.passphrase != preferredPassword
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && (ssidChanged || passChanged)) {
                        restartGroup(preferredSsid, preferredPassword)
                    } else {
                        applyGroupInfo(existingGroup)
                    }
                } else {
                    createNewGroup(manager, ch, preferredSsid, preferredPassword, retriesLeft = 2)
                }
            }
        } catch (se: SecurityException) {
            _state.value = _state.value.copy(
                errorMessage = "Permission denied for Wi-Fi Direct: ${se.localizedMessage}"
            )
        } catch (_: Exception) {
            createNewGroup(manager, ch, preferredSsid, preferredPassword, retriesLeft = 2)
        }
    }

    @SuppressLint("MissingPermission")
    fun restartGroup(preferredSsid: String? = null, preferredPassword: String? = null) {
        initialize()
        mainHandler.removeCallbacksAndMessages(null)
        shouldMaintainGroup = true
        desiredSsid = preferredSsid
        desiredPassword = preferredPassword

        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!NetworkUtils.hasWifiDirectPermissions(appContext)) return
        if (!isWifiEnabledNow()) return

        try {
            manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (!shouldMaintainGroup) return
                    mainHandler.postDelayed({
                        if (shouldMaintainGroup) {
                            createNewGroup(manager, ch, preferredSsid, preferredPassword, retriesLeft = 2)
                        }
                    }, 700)
                }

                override fun onFailure(reason: Int) {
                    if (!shouldMaintainGroup) return
                    mainHandler.postDelayed({
                        if (shouldMaintainGroup) {
                            createNewGroup(manager, ch, preferredSsid, preferredPassword, retriesLeft = 2)
                        }
                    }, 400)
                }
            })
        } catch (_: Exception) {
            createNewGroup(manager, ch, preferredSsid, preferredPassword, retriesLeft = 2)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createNewGroup(
        manager: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        preferredSsid: String?,
        preferredPassword: String?,
        retriesLeft: Int
    ) {
        if (!shouldMaintainGroup || !NetworkUtils.hasWifiDirectPermissions(appContext)) return

        val actionListener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!shouldMaintainGroup) return
                _state.value = _state.value.copy(
                    isGroupActive = true,
                    groupOwnerIp = DEFAULT_P2P_IP,
                    isWifiEnabled = true,
                    errorMessage = null
                )
                refreshGroupInfo()
                mainHandler.postDelayed({ if (shouldMaintainGroup) refreshGroupInfo() }, 700)
                mainHandler.postDelayed({ if (shouldMaintainGroup) refreshGroupInfo() }, 2000)
            }

            override fun onFailure(reason: Int) {
                if (!shouldMaintainGroup) return
                if ((reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR) && retriesLeft > 0) {
                    try {
                        manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                mainHandler.postDelayed({
                                    if (shouldMaintainGroup) {
                                        createDefaultGroup(manager, ch, retriesLeft = retriesLeft - 1)
                                    }
                                }, 700)
                            }
                            override fun onFailure(r: Int) {
                                mainHandler.postDelayed({
                                    if (shouldMaintainGroup) {
                                        createDefaultGroup(manager, ch, retriesLeft = retriesLeft - 1)
                                    }
                                }, 700)
                            }
                        })
                    } catch (_: Exception) {
                        _state.value = _state.value.copy(errorMessage = mapFailureReason(reason))
                    }
                } else {
                    _state.value = _state.value.copy(errorMessage = mapFailureReason(reason))
                }
            }
        }

        try {
            val normalizedSsid = preferredSsid?.takeIf { it.isNotBlank() }?.let { normalizeWifiDirectSsid(it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !normalizedSsid.isNullOrBlank() &&
                !preferredPassword.isNullOrBlank() &&
                preferredPassword.length in 8..63
            ) {
                val config = WifiP2pConfig.Builder()
                    .setNetworkName(normalizedSsid)
                    .setPassphrase(preferredPassword)
                    .build()
                manager.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = actionListener.onSuccess()
                    override fun onFailure(reason: Int) {
                        if (!shouldMaintainGroup) return
                        if ((reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR) && retriesLeft > 0) {
                            mainHandler.postDelayed({
                                if (shouldMaintainGroup) {
                                    createNewGroup(manager, ch, preferredSsid, preferredPassword, retriesLeft - 1)
                                }
                            }, 600)
                        } else {
                            createDefaultGroup(manager, ch, retriesLeft = retriesLeft)
                        }
                    }
                })
            } else {
                manager.createGroup(ch, actionListener)
            }
        } catch (_: SecurityException) {
            _state.value = _state.value.copy(errorMessage = "Missing Nearby Wi-Fi permission")
        } catch (_: Exception) {
            createDefaultGroup(manager, ch, retriesLeft = retriesLeft)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createDefaultGroup(
        manager: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        retriesLeft: Int = 2
    ) {
        if (!shouldMaintainGroup || !NetworkUtils.hasWifiDirectPermissions(appContext)) return
        try {
            manager.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (!shouldMaintainGroup) return
                    _state.value = _state.value.copy(
                        isGroupActive = true,
                        groupOwnerIp = DEFAULT_P2P_IP,
                        isWifiEnabled = true,
                        errorMessage = null
                    )
                    refreshGroupInfo()
                    mainHandler.postDelayed({ if (shouldMaintainGroup) refreshGroupInfo() }, 700)
                    mainHandler.postDelayed({ if (shouldMaintainGroup) refreshGroupInfo() }, 2000)
                }

                override fun onFailure(reason: Int) {
                    if (!shouldMaintainGroup) return
                    if ((reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR) && retriesLeft > 0) {
                        try {
                            manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
                                override fun onSuccess() {
                                    mainHandler.postDelayed({
                                        createDefaultGroup(manager, ch, retriesLeft - 1)
                                    }, 700)
                                }

                                override fun onFailure(r: Int) {
                                    mainHandler.postDelayed({
                                        createDefaultGroup(manager, ch, retriesLeft - 1)
                                    }, 700)
                                }
                            })
                        } catch (_: Exception) {
                            _state.value = _state.value.copy(errorMessage = mapFailureReason(reason))
                        }
                    } else {
                        _state.value = _state.value.copy(errorMessage = mapFailureReason(reason))
                    }
                }
            })
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    fun refreshGroupInfo() {
        val manager = wifiP2pManager ?: return
        val ch = channel ?: return
        if (!NetworkUtils.hasWifiDirectPermissions(appContext)) return

        try {
            manager.requestGroupInfo(ch) { group ->
                if (group != null) {
                    applyGroupInfo(group)
                } else if (!shouldMaintainGroup && _state.value.isGroupActive) {
                    _state.value = _state.value.copy(isGroupActive = false)
                }
            }
            manager.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
                if (info != null && info.groupFormed) {
                    val ownerIp = info.groupOwnerAddress?.hostAddress ?: DEFAULT_P2P_IP
                    _state.value = _state.value.copy(
                        isGroupActive = true,
                        groupOwnerIp = ownerIp,
                        errorMessage = null
                    )
                }
            }
        } catch (_: Exception) {}
    }

    private fun applyGroupInfo(group: WifiP2pGroup) {
        val ssid = group.networkName ?: ""
        val pass = group.passphrase ?: ""
        val clients = group.clientList?.size ?: 0
        _state.value = _state.value.copy(
            isGroupActive = true,
            ssid = ssid,
            passphrase = pass,
            groupOwnerIp = DEFAULT_P2P_IP,
            connectedClientsCount = clients,
            isWifiEnabled = true,
            errorMessage = null
        )
    }

    @SuppressLint("MissingPermission")
    fun stopGroup() {
        shouldMaintainGroup = false
        mainHandler.removeCallbacksAndMessages(null)
        val manager = wifiP2pManager
        val ch = channel
        if (manager != null && ch != null && NetworkUtils.hasWifiDirectPermissions(appContext)) {
            try {
                manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        _state.value = WifiDirectState(isWifiEnabled = wifiManager?.isWifiEnabled ?: true)
                    }

                    override fun onFailure(reason: Int) {
                        _state.value = WifiDirectState(isWifiEnabled = wifiManager?.isWifiEnabled ?: true)
                    }
                })
            } catch (_: Exception) {
                _state.value = WifiDirectState(isWifiEnabled = wifiManager?.isWifiEnabled ?: true)
            }
        } else {
            _state.value = WifiDirectState(isWifiEnabled = wifiManager?.isWifiEnabled ?: true)
        }
    }

    fun release() {
        shouldMaintainGroup = false
        mainHandler.removeCallbacksAndMessages(null)
        if (isReceiverRegistered) {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: Exception) {}
            isReceiverRegistered = false
        }
    }

    private fun mapFailureReason(reason: Int): String {
        return when (reason) {
            WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct is not supported on this device"
            WifiP2pManager.BUSY -> "Wi-Fi Direct is busy, please wait a second and retry"
            WifiP2pManager.ERROR -> "Failed to start Wi-Fi Direct. Make sure Wi-Fi is ON"
            else -> "Wi-Fi Direct error ($reason)"
        }
    }

    companion object {
        const val DEFAULT_P2P_IP = "192.168.49.1"

        /**
         * Android Q+ requires Wi-Fi Direct group names to begin with "DIRECT-xy"
         * where x and y are alphanumeric characters, max length 32.
         */
        fun normalizeWifiDirectSsid(rawSsid: String): String {
            val cleaned = rawSsid.trim().replace(Regex("[^\\x20-\\x7E]"), "")
            return if (cleaned.matches(Regex("^DIRECT-[0-9a-zA-Z]{2}.*"))) {
                cleaned.take(32)
            } else {
                val suffix = cleaned.ifBlank { "KHALED" }
                "DIRECT-KH-$suffix".take(32)
            }
        }

        fun formatDisplaySsid(rawSsid: String): String {
            val stripped = rawSsid.trim().replace(Regex("^DIRECT-[0-9a-zA-Z]{2}-?"), "")
            return stripped.ifBlank { rawSsid.trim() }
        }
    }
}
