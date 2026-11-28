package com.example.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.example.model.DirectTransport
import com.example.model.ShizukuState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import java.net.NetworkInterface
import java.util.Collections

/**
 * Manages Shizuku binder lifecycle, installation detection, and runtime permission requests.
 * Never fabricates service or permission states; reports the true Shizuku IPC status.
 */
class ShizukuManager(private val context: Context) {

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val REQUEST_CODE_SHIZUKU = 2026
    }

    private val _state = MutableStateFlow(ShizukuState())
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private var listenersRegistered = false

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        _state.value = _state.value.copy(
            isServiceRunning = false,
            hasPermission = false,
            isConnecting = false,
            shizukuUid = -1,
            shizukuVersion = -1
        )
        refreshState()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            _state.value = _state.value.copy(
                hasPermission = granted,
                errorMessage = if (granted) null else "Shizuku permission denied by user"
            )
            refreshState()
        }
    }

    fun initialize() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("L")
            } catch (_: Throwable) {
                try {
                    HiddenApiBypass.addHiddenApiExemptions(
                        "Landroid/",
                        "Lcom/android/"
                    )
                } catch (_: Throwable) {
                    // Best effort on OEM builds
                }
            }
        }

        if (!listenersRegistered) {
            listenersRegistered = true
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            } catch (_: Throwable) {
            }
        }
        refreshState()
    }

    fun release() {
        if (!listenersRegistered) return
        listenersRegistered = false
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        } catch (_: Throwable) {
        }
    }

    fun refreshState() {
        val installed = isShizukuInstalled(context)
        val binderAlive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        var hasPerm = false
        var uid = -1
        var version = -1

        if (binderAlive) {
            try {
                version = Shizuku.getVersion()
            } catch (_: Throwable) {
            }
            try {
                uid = Shizuku.getUid()
            } catch (_: Throwable) {
            }
            hasPerm = try {
                if (Shizuku.isPreV11()) {
                    false
                } else {
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                }
            } catch (_: Throwable) {
                false
            }
        }

        val vpnBound = isHostVpnActive()

        _state.value = _state.value.copy(
            isInstalled = installed,
            isServiceRunning = binderAlive,
            hasPermission = hasPerm,
            shizukuUid = uid,
            shizukuVersion = version,
            isVpnBound = vpnBound
        )
    }

    @Suppress("DEPRECATION")
    private fun isHostVpnActive(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
                if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net)
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
                }
            }
            Collections.list(NetworkInterface.getNetworkInterfaces()).any { iface ->
                val name = iface.name.lowercase()
                iface.isUp && !iface.isLoopback && !name.startsWith("testtun") &&
                    (name.startsWith("tun") || name.startsWith("wg") || name.startsWith("ppp") || name.contains("vpn"))
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun selectTransport(transport: DirectTransport) {
        _state.value = _state.value.copy(selectedTransport = transport)
    }

    fun updateRoutingStats(
        isDirectRoutingActive: Boolean,
        isConnecting: Boolean = _state.value.isConnecting,
        tunInterfaceName: String? = _state.value.tunInterfaceName,
        tetheringActive: Boolean = _state.value.tetheringActive,
        isVpnBound: Boolean = _state.value.isVpnBound,
        activeClientsCount: Int = _state.value.activeClientsCount,
        startedAtMillis: Long? = _state.value.startedAtMillis,
        uploadSpeedBytes: Long = _state.value.uploadSpeedBytes,
        downloadSpeedBytes: Long = _state.value.downloadSpeedBytes,
        bytesUploaded: Long = _state.value.bytesUploaded,
        bytesDownloaded: Long = _state.value.bytesDownloaded,
        errorMessage: String? = _state.value.errorMessage
    ) {
        _state.value = _state.value.copy(
            isConnecting = isConnecting,
            isDirectRoutingActive = isDirectRoutingActive,
            tunInterfaceName = tunInterfaceName,
            tetheringActive = tetheringActive,
            isVpnBound = isVpnBound,
            activeClientsCount = activeClientsCount,
            startedAtMillis = startedAtMillis,
            uploadSpeedBytes = uploadSpeedBytes,
            downloadSpeedBytes = downloadSpeedBytes,
            bytesUploaded = bytesUploaded,
            bytesDownloaded = bytesDownloaded,
            errorMessage = errorMessage
        )
    }

    fun clearError() {
        _state.value = _state.value.copy(errorMessage = null)
    }

    fun requestPermission(): Boolean {
        refreshState()
        val current = _state.value
        if (!current.isServiceRunning) {
            _state.value = current.copy(
                errorMessage = "Start service first via Wireless Debugging"
            )
            return false
        }
        if (current.hasPermission) {
            return true
        }
        return try {
            if (Shizuku.isPreV11()) {
                _state.value = current.copy(errorMessage = "Update service app to v11+ to grant permission")
                false
            } else {
                Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
                true
            }
        } catch (t: Throwable) {
            _state.value = current.copy(errorMessage = t.message ?: "Failed to request permission")
            false
        }
    }

    fun openShizukuApp(ctx: Context): Boolean {
        val pm = ctx.packageManager
        val launchIntent = pm.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        if (launchIntent != null) {
            try {
                if (ctx !is Activity) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(launchIntent)
                return true
            } catch (_: Throwable) {
            }
        }

        // Fallback to Play Store / web page for Shizuku if not installed
        val fallbackUris = listOf(
            "market://details?id=$SHIZUKU_PACKAGE",
            "https://shizuku.rikka.app/download/"
        )
        for (uri in fallbackUris) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri))
                if (ctx !is Activity) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun isShizukuInstalled(ctx: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.getPackageInfo(
                    SHIZUKU_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}
