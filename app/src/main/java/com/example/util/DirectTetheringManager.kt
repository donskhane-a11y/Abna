package com.example.util

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.PowerManager
import com.example.model.DirectTransport
import com.example.proxy.TunPacketForwarder
import dalvik.system.PathClassLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orchestrates rootless Direct VPN Routing via Shizuku system IPC:
 * 1. Obtains ITestNetworkManager via IConnectivityManager.startOrGetTestNetworkService() (Android 11+)
 *    or SystemServiceHelper("test_network") fallback, wrapping the binder in ShizukuBinderWrapper.
 *    Resolves hidden Mainline APEX classes from Connectivity/Tethering ClassLoaders and APEX JARs
 *    with a direct Binder transaction fallback if $Stub classes are stripped or jarjar-relocated.
 * 2. Creates a TestNetwork TUN interface (10.250.0.1/24) and registers it with populated LinkProperties.
 * 3. Sets preferTestNetworks(true) on ITetheringConnector and triggers system Tethering.
 * 4. Forwards client IPv4 TCP/UDP packets through the host's active VPN tunnel using TunPacketForwarder.
 */
class DirectTetheringManager(
    private val context: Context,
    private val shizukuManager: ShizukuManager
) {

    private sealed class TestNetworkHandle {
        data class Reflected(
            val service: Any,
            val binder: IBinder,
            val descriptor: String,
            val managerWrapper: Any? = null
        ) : TestNetworkHandle()

        data class DirectBinder(
            val binder: IBinder,
            val descriptor: String
        ) : TestNetworkHandle()
    }

    private sealed class TetheringHandle {
        data class Reflected(
            val service: Any,
            val binder: IBinder,
            val descriptor: String
        ) : TetheringHandle()

        data class DirectBinder(
            val binder: IBinder,
            val descriptor: String
        ) : TetheringHandle()
    }

    internal data class TunSetupResult(
        val ifaceName: String,
        val fd: ParcelFileDescriptor
    )

    private val controlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "KHA-DirectControl").apply { isDaemon = true }
    }
    private val controlDispatcher = controlExecutor.asCoroutineDispatcher()
    private val controlScope = CoroutineScope(SupervisorJob() + controlDispatcher)

    private val opMutex = Mutex()
    private val sessionActive = AtomicBoolean(false)
    private val sessionToken = AtomicInteger(0)
    @Volatile
    private var watchdogJob: Job? = null
    @Volatile
    private var activeTunName: String? = null
    @Volatile
    private var activeTunFd: ParcelFileDescriptor? = null
    @Volatile
    private var testNetworkHandle: TestNetworkHandle? = null
    @Volatile
    private var testNetworkBinder: IBinder? = null
    @Volatile
    private var activeTestNetId: Int? = null
    @Volatile
    private var tetheringHandle: TetheringHandle? = null
    @Volatile
    private var tetheringEventCallbackProxy: Any? = null
    @Volatile
    private var pinnedTestNetCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var pinnedConnectivityManager: ConnectivityManager? = null
    @Volatile
    private var forwarder: TunPacketForwarder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var activeTransport: DirectTransport? = null
    @Volatile
    private var requestedTransport: DirectTransport? = null

    private val observedClientsCount = AtomicInteger(0)
    private val observedUpstreamNetId = AtomicInteger(-1)
    @Volatile
    private var upstreamEventReceived: Boolean = false
    @Volatile
    private var observedTetheredIfaces: List<String> = emptyList()

    private val candidateClassLoaders: List<ClassLoader> by lazy {
        val loaders = LinkedHashSet<ClassLoader>()
        DirectTetheringManager::class.java.classLoader?.let { loaders.add(it) }
        ConnectivityManager::class.java.classLoader?.let { loaders.add(it) }
        runCatching {
            context.getSystemService(Context.CONNECTIVITY_SERVICE)?.javaClass?.classLoader
        }.getOrNull()?.let { loaders.add(it) }
        runCatching {
            context.getSystemService("tethering")?.javaClass?.classLoader
        }.getOrNull()?.let { loaders.add(it) }
        runCatching {
            Class.forName("android.net.TestNetworkManager")?.classLoader
        }.getOrNull()?.let { loaders.add(it) }
        ClassLoader.getSystemClassLoader()?.let { loaders.add(it) }

        val parentLoader = ConnectivityManager::class.java.classLoader
            ?: ClassLoader.getSystemClassLoader()
            ?: DirectTetheringManager::class.java.classLoader

        val jarCandidates = LinkedHashSet<String>()
        val priorityJars = listOf(
            "/apex/com.android.tethering/javalib/framework-connectivity-t.jar",
            "/apex/com.android.tethering/javalib/framework-connectivity.jar",
            "/apex/com.android.tethering/javalib/framework-tethering.jar",
            "/apex/com.android.tethering/javalib/service-connectivity.jar",
            "/apex/com.google.android.tethering/javalib/framework-connectivity-t.jar",
            "/apex/com.google.android.tethering/javalib/framework-connectivity.jar",
            "/apex/com.google.android.tethering/javalib/framework-tethering.jar",
            "/apex/com.google.android.tethering/javalib/service-connectivity.jar"
        )
        priorityJars.forEach { path ->
            val file = File(path)
            if (file.isFile && file.canRead()) jarCandidates.add(file.absolutePath)
        }

        val apexDirs = listOf(
            "/apex/com.android.tethering/javalib",
            "/apex/com.google.android.tethering/javalib",
            "/system/framework"
        )
        for (dirPath in apexDirs) {
            val dir = File(dirPath)
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && file.name.endsWith(".jar") && file.canRead()) {
                        jarCandidates.add(file.absolutePath)
                    }
                }
            }
        }

        // Load each readable jar independently so one restricted jar cannot break others
        for (jarPath in jarCandidates) {
            runCatching {
                PathClassLoader(jarPath, parentLoader)
            }.getOrNull()?.let { loaders.add(it) }
        }

        loaders.toList()
    }

    fun cancelAndStopImmediate() {
        sessionToken.incrementAndGet()
        sessionActive.set(false)
        watchdogJob?.cancel()
        watchdogJob = null

        runCatching { forwarder?.stop() }
        forwarder = null

        runCatching { activeTunFd?.close() }
        activeTunFd = null
        activeTunName = null

        shizukuManager.updateRoutingStats(
            isDirectRoutingActive = false,
            isConnecting = false,
            tunInterfaceName = null,
            tetheringActive = false,
            activeClientsCount = 0,
            startedAtMillis = null,
            uploadSpeedBytes = 0L,
            downloadSpeedBytes = 0L,
            bytesUploaded = 0L,
            bytesDownloaded = 0L,
            errorMessage = null
        )
    }

    suspend fun startDirectSharing(transport: DirectTransport): Result<String> = withContext(controlDispatcher) {
        val myToken = sessionToken.incrementAndGet()
        opMutex.withLock {
            if (sessionToken.get() != myToken) {
                return@withLock Result.failure(CancellationException("Direct routing cancelled"))
            }

            shizukuManager.refreshState()
            val state = shizukuManager.state.value

            if (!state.isServiceRunning) {
                val msg = "Shizuku service is not running. Start it via Wireless Debugging first."
                shizukuManager.updateRoutingStats(
                    isDirectRoutingActive = false,
                    isConnecting = false,
                    errorMessage = msg
                )
                return@withLock Result.failure(IllegalStateException(msg))
            }
            if (!state.hasPermission) {
                val msg = "Shizuku permission is required before starting Direct Routing."
                shizukuManager.updateRoutingStats(
                    isDirectRoutingActive = false,
                    isConnecting = false,
                    errorMessage = msg
                )
                return@withLock Result.failure(SecurityException(msg))
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                val msg = "Direct Shizuku routing requires Android 11 or newer."
                shizukuManager.updateRoutingStats(
                    isDirectRoutingActive = false,
                    isConnecting = false,
                    errorMessage = msg
                )
                return@withLock Result.failure(UnsupportedOperationException(msg))
            }

            requestedTransport = transport
            shizukuManager.updateRoutingStats(
                isDirectRoutingActive = false,
                isConnecting = true,
                errorMessage = null
            )

            // Tear down any previous run cleanly and allow netd/ConnectivityService time to settle
            val hadExistingSession = activeTunFd != null || testNetworkHandle != null || activeTestNetId != null
            stopDirectSharingInternal(keepConnectingFlag = true)
            if (hadExistingSession) {
                delay(220L)
            }
            if (sessionToken.get() != myToken) {
                stopDirectSharingInternal(keepConnectingFlag = false)
                return@withLock Result.failure(CancellationException("Direct routing cancelled"))
            }

            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val callerPkg = resolveCallerPackage()

                // 1. Obtain ITetheringConnector (with DirectBinder fallback) and register live event monitoring
                val tetherHandle = obtainTetheringConnectorWithRetry()
                if (sessionToken.get() != myToken) {
                    stopDirectSharingInternal(keepConnectingFlag = false)
                    return@withLock Result.failure(CancellationException("Direct routing cancelled"))
                }
                tetheringHandle = tetherHandle
                observedClientsCount.set(0)
                observedUpstreamNetId.set(-1)
                upstreamEventReceived = false
                observedTetheredIfaces = emptyList()

                if (tetherHandle != null) {
                    tetheringEventCallbackProxy = registerTetheringEventMonitor(tetherHandle, callerPkg)
                }

                // 2. Enable preferTestNetworks BEFORE registering TestNetworkAgent so UpstreamNetworkMonitor
                //    immediately binds its TRANSPORT_TEST callback when testtun comes online.
                var preferResult: Int? = null
                if (tetherHandle != null) {
                    preferResult = setPreferTestNetworks(tetherHandle, true, callerPkg)
                }
                if (sessionToken.get() != myToken) {
                    stopDirectSharingInternal(keepConnectingFlag = false)
                    return@withLock Result.failure(CancellationException("Direct routing cancelled"))
                }

                // 3. Pin TRANSPORT_TEST with Shizuku-privileged ConnectivityManager (holds MANAGE_TEST_NETWORKS)
                //    so ConnectivityService never marks testtun unwanted or tears it down after 5-15s.
                pinTestNetwork(cm, callerPkg)

                // 4. Obtain TestNetworkManager, create testtun interface, and register TestNetworkAgent
                val testNetHandle = obtainTestNetworkManager()
                    ?: return@withLock failStart("TestNetworkManager unavailable (IConnectivityManager.startOrGetTestNetworkService returned null)")
                testNetworkHandle = testNetHandle

                val tunResult = createTunInterface(testNetHandle)
                val ifaceName = tunResult.ifaceName
                val fd = tunResult.fd

                activeTunName = ifaceName
                activeTunFd = fd

                val cbBinder = Binder()
                testNetworkBinder = cbBinder
                setupTestNetwork(testNetHandle, ifaceName, cbBinder)

                var resolvedTestNetId = awaitActiveTestNetId(cm, timeoutMs = 2000L)
                activeTestNetId = resolvedTestNetId

                if (sessionToken.get() != myToken) {
                    stopDirectSharingInternal(keepConnectingFlag = false)
                    return@withLock Result.failure(CancellationException("Direct routing cancelled"))
                }

                val setupComplete = AtomicBoolean(false)

                // 5. Attach user-space UDP/TCP forwarder so packets on testtun relay through the host's active VPN
                val tunForwarder = TunPacketForwarder(
                    tunFd = fd,
                    connectivityManager = cm,
                    onStatsUpdate = { up, down, upSpeed, downSpeed, isVpnBound, hasTraffic ->
                        if (sessionActive.get() && sessionToken.get() == myToken && setupComplete.get()) {
                            val transportNow = activeTransport
                            val clientsNow = countActiveTetheredClients(transportNow, hasTraffic)
                            shizukuManager.updateRoutingStats(
                                isDirectRoutingActive = true,
                                isConnecting = false,
                                tunInterfaceName = ifaceName,
                                tetheringActive = transportNow != null,
                                isVpnBound = isVpnBound,
                                activeClientsCount = clientsNow,
                                uploadSpeedBytes = upSpeed,
                                downloadSpeedBytes = downSpeed,
                                bytesUploaded = up,
                                bytesDownloaded = down
                            )
                        }
                    },
                    onError = { err ->
                        if (sessionActive.get() && sessionToken.get() == myToken) {
                            sessionActive.set(false)
                            watchdogJob?.cancel()
                            watchdogJob = null
                            shizukuManager.updateRoutingStats(
                                isDirectRoutingActive = false,
                                isConnecting = false,
                                tetheringActive = false,
                                activeClientsCount = 0,
                                uploadSpeedBytes = 0L,
                                downloadSpeedBytes = 0L,
                                errorMessage = err
                            )
                        }
                    }
                )
                forwarder = tunForwarder
                tunForwarder.start()

                // 6. Start tethering and ensure UpstreamNetworkMonitor actually locks onto activeTestNetId
                var tetheringStarted = false
                var tetheringNotice: String? = null
                val wasAlreadyTethering = hasActiveTetheredInterface(transport) || observedTetheredIfaces.isNotEmpty()

                if (tetherHandle != null) {
                    // Re-apply preferTestNetworks if initial call timed out before Tethering woke up
                    if (preferResult == null) {
                        preferResult = setPreferTestNetworks(tetherHandle, true, callerPkg)
                    }

                    val tetherResult = startTetheringWithRetry(tetherHandle, transport.tetheringType, callerPkg)
                    if (sessionToken.get() != myToken) {
                        stopDirectSharingInternal(keepConnectingFlag = false)
                        return@withLock Result.failure(CancellationException("Direct routing cancelled"))
                    }
                    delay(450L)
                    if (sessionToken.get() != myToken) {
                        stopDirectSharingInternal(keepConnectingFlag = false)
                        return@withLock Result.failure(CancellationException("Direct routing cancelled"))
                    }

                    // Re-issue preferTestNetworks once tethering's UpstreamNetworkMonitor is actively observing
                    if (preferResult == 0) {
                        setPreferTestNetworks(tetherHandle, true, callerPkg)
                    }

                    val upstreamBound = awaitUpstreamMatchesTestNet(resolvedTestNetId, timeoutMs = 1200L)
                    if (!upstreamBound && resolvedTestNetId != null && wasAlreadyTethering && tetherResult == 0) {
                        // Hotspot was already active on cellular/Wi-Fi before Start was tapped; cycle once to rebind upstream
                        runCatching { stopTethering(tetherHandle, transport.tetheringType, callerPkg) }
                        delay(500L)
                        if (sessionToken.get() != myToken) {
                            stopDirectSharingInternal(keepConnectingFlag = false)
                            return@withLock Result.failure(CancellationException("Direct routing cancelled"))
                        }
                        setPreferTestNetworks(tetherHandle, true, callerPkg)
                        startTetheringWithRetry(tetherHandle, transport.tetheringType, callerPkg)
                        awaitUpstreamMatchesTestNet(resolvedTestNetId, timeoutMs = 1500L)
                    }

                    val softApStarted = tetherResult == 0 ||
                        hasActiveTetheredInterface(transport) ||
                        observedTetheredIfaces.isNotEmpty() ||
                        (transport == DirectTransport.WIFI_HOTSPOT && tryStartWifiHotspotViaWifiManager(callerPkg).also {
                            if (it) {
                                delay(500L)
                                setPreferTestNetworks(tetherHandle, true, callerPkg)
                            }
                        })

                    if (softApStarted) {
                        activeTransport = transport
                        tetheringStarted = true
                    }

                    // Re-verify TestNetwork is still active & pinned after tethering negotiation
                    if (resolveActiveTestNetId(cm) == null) {
                        runCatching { setupTestNetwork(testNetHandle, ifaceName, cbBinder) }
                        resolvedTestNetId = awaitActiveTestNetId(cm, timeoutMs = 1500L)
                        activeTestNetId = resolvedTestNetId
                    }
                    if (pinnedTestNetCallback == null) {
                        pinTestNetwork(cm, callerPkg)
                    }

                    val finalUpstream = observedUpstreamNetId.get()
                    tetheringNotice = when {
                        preferResult != null && preferResult != 0 ->
                            "Upstream routing blocked (preferTestNetworks code $preferResult). Re-enable Shizuku privileges or USB/ADB mode."
                        preferResult == null && (!upstreamEventReceived || (resolvedTestNetId != null && finalUpstream != resolvedTestNetId)) ->
                            "Upstream switch confirmation timed out for $ifaceName. Turn Hotspot off and tap Start again."
                        upstreamEventReceived && resolvedTestNetId != null && finalUpstream != resolvedTestNetId ->
                            "Hotspot active, but system upstream (${if (finalUpstream > 0) "netId=$finalUpstream" else "none"}) did not switch to $ifaceName (netId=$resolvedTestNetId)."
                        !softApStarted ->
                            "TUN upstream ready ($ifaceName). Turn on ${transport.label} in device Settings."
                        else -> null
                    }
                } else {
                    tetheringNotice = "System Tethering connector unavailable via Shizuku. Grant Shizuku ADB/Root privileges and retry."
                }

                if (sessionToken.get() != myToken) {
                    stopDirectSharingInternal(keepConnectingFlag = false)
                    return@withLock Result.failure(CancellationException("Direct routing cancelled"))
                }

                acquireWakeLock()
                sessionActive.set(true)
                setupComplete.set(true)

                // 7. Watchdog keeps TestNetwork pinned & upstream locked onto testtun across 5-15s system checks
                watchdogJob?.cancel()
                watchdogJob = controlScope.launch {
                    while (isActive && sessionActive.get() && sessionToken.get() == myToken) {
                        delay(2500L)
                        if (!isActive || !sessionActive.get() || sessionToken.get() != myToken) break
                        try {
                            val currentTestNetId = resolveActiveTestNetId(cm)
                            val tHandle = testNetworkHandle
                            val tBinder = testNetworkBinder
                            val tunName = activeTunName
                            if (currentTestNetId == null && tHandle != null && tBinder != null && tunName != null) {
                                runCatching { setupTestNetwork(tHandle, tunName, tBinder) }
                                val restoredNetId = awaitActiveTestNetId(cm, timeoutMs = 1500L)
                                if (restoredNetId != null) {
                                    activeTestNetId = restoredNetId
                                }
                                pinTestNetwork(cm, callerPkg)
                                tetherHandle?.let { runCatching { setPreferTestNetworks(it, true, callerPkg) } }
                            } else if (currentTestNetId != null) {
                                activeTestNetId = currentTestNetId
                                if (pinnedTestNetCallback == null) {
                                    pinTestNetwork(cm, callerPkg)
                                }
                                val upstreamId = observedUpstreamNetId.get()
                                if (tetherHandle != null && upstreamEventReceived && upstreamId != currentTestNetId) {
                                    runCatching { setPreferTestNetworks(tetherHandle, true, callerPkg) }
                                }
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }

                val initialVpnBound = tunForwarder.isVpnNetworkPresent()
                val initialClients = countActiveTetheredClients(activeTransport, false)
                shizukuManager.updateRoutingStats(
                    isDirectRoutingActive = true,
                    isConnecting = false,
                    tunInterfaceName = ifaceName,
                    tetheringActive = tetheringStarted,
                    isVpnBound = initialVpnBound,
                    activeClientsCount = initialClients,
                    startedAtMillis = System.currentTimeMillis(),
                    uploadSpeedBytes = 0L,
                    downloadSpeedBytes = 0L,
                    bytesUploaded = 0L,
                    bytesDownloaded = 0L,
                    errorMessage = tetheringNotice
                )

                Result.success(ifaceName)
            } catch (t: Throwable) {
                stopDirectSharingInternal(keepConnectingFlag = false)
                if (t is CancellationException || sessionToken.get() != myToken) {
                    return@withLock Result.failure(t)
                }
                val detail = unwrapInvocationException(t)
                val errMsg = "Shizuku Direct Routing failed: $detail"
                shizukuManager.updateRoutingStats(
                    isDirectRoutingActive = false,
                    isConnecting = false,
                    tunInterfaceName = null,
                    tetheringActive = false,
                    activeClientsCount = 0,
                    startedAtMillis = null,
                    uploadSpeedBytes = 0L,
                    downloadSpeedBytes = 0L,
                    errorMessage = errMsg
                )
                Result.failure(Exception(errMsg, t))
            }
        }
    }

    suspend fun stopDirectSharingLocked() {
        cancelAndStopImmediate()
        withContext(controlDispatcher) {
            opMutex.withLock {
                stopDirectSharingInternal(keepConnectingFlag = false)
            }
        }
    }

    fun stopDirectSharing() {
        cancelAndStopImmediate()
        stopDirectSharingInternal(keepConnectingFlag = false)
    }

    private fun stopDirectSharingInternal(keepConnectingFlag: Boolean) {
        if (!keepConnectingFlag) {
            sessionActive.set(false)
            watchdogJob?.cancel()
            watchdogJob = null
        }

        // Stop packet forwarder and close TUN fd first so stale stats or packets cannot leak
        try {
            forwarder?.stop()
        } catch (_: Throwable) {
        }
        forwarder = null

        try {
            activeTunFd?.close()
        } catch (_: Throwable) {
        }
        activeTunFd = null
        activeTunName = null

        val handleTether = tetheringHandle
        val transportToStop = activeTransport ?: requestedTransport
        val callbackProxy = tetheringEventCallbackProxy
        val callerPkg = resolveCallerPackage()
        if (handleTether != null) {
            if (transportToStop != null) {
                try {
                    stopTethering(handleTether, transportToStop.tetheringType, callerPkg)
                } catch (_: Throwable) {
                }
            }
            if (transportToStop == DirectTransport.WIFI_HOTSPOT || hasActiveTetheredInterface(DirectTransport.WIFI_HOTSPOT)) {
                tryStopWifiHotspotViaWifiManager(callerPkg)
            }
            try {
                resetPreferTestNetworksSync(handleTether, callerPkg)
            } catch (_: Throwable) {
            }
            if (callbackProxy != null) {
                try {
                    unregisterTetheringEventMonitor(handleTether, callbackProxy, callerPkg)
                } catch (_: Throwable) {
                }
            }
        } else if (transportToStop == DirectTransport.WIFI_HOTSPOT || hasActiveTetheredInterface(DirectTransport.WIFI_HOTSPOT)) {
            tryStopWifiHotspotViaWifiManager(callerPkg)
        }
        tetheringEventCallbackProxy = null
        activeTransport = null
        if (!keepConnectingFlag) {
            requestedTransport = null
        }
        tetheringHandle = null
        observedClientsCount.set(0)
        observedUpstreamNetId.set(-1)
        upstreamEventReceived = false
        observedTetheredIfaces = emptyList()

        unpinTestNetwork()

        val handle = testNetworkHandle
        val binder = testNetworkBinder
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val netId = activeTestNetId ?: resolveActiveTestNetId(cm)
        if (handle != null) {
            teardownTestNetwork(handle, netId, binder)
        }
        activeTestNetId = null
        testNetworkBinder = null
        testNetworkHandle = null

        releaseWakeLock()

        shizukuManager.updateRoutingStats(
            isDirectRoutingActive = false,
            isConnecting = keepConnectingFlag,
            tunInterfaceName = null,
            tetheringActive = false,
            activeClientsCount = 0,
            startedAtMillis = null,
            uploadSpeedBytes = 0L,
            downloadSpeedBytes = 0L,
            bytesUploaded = 0L,
            bytesDownloaded = 0L,
            errorMessage = if (keepConnectingFlag) shizukuManager.state.value.errorMessage else null
        )
    }

    private fun failStart(reason: String): Result<String> {
        stopDirectSharingInternal(keepConnectingFlag = false)
        shizukuManager.updateRoutingStats(
            isDirectRoutingActive = false,
            isConnecting = false,
            tunInterfaceName = null,
            tetheringActive = false,
            startedAtMillis = null,
            errorMessage = reason
        )
        return Result.failure(IllegalStateException(reason))
    }

    private fun resolveCallerPackage(): String {
        val uid = try {
            Shizuku.getUid()
        } catch (_: Throwable) {
            2000
        }
        return if (uid == 0) context.packageName else "com.android.shell"
    }

    /**
     * Resolves a class across standard, framework, Connectivity/Tethering module, and APEX JAR ClassLoaders.
     */
    private fun resolveClassOrNull(
        classNames: List<String>,
        extraLoaders: List<ClassLoader> = emptyList()
    ): Class<*>? {
        val loadersToSearch = LinkedHashSet<ClassLoader>()
        loadersToSearch.addAll(extraLoaders)
        loadersToSearch.addAll(candidateClassLoaders)

        for (name in classNames) {
            for (loader in loadersToSearch) {
                try {
                    return Class.forName(name, false, loader)
                } catch (_: Throwable) {
                }
            }
        }
        return null
    }

    private fun buildClassNameCandidates(
        simpleName: String,
        preferredFullName: String? = null
    ): List<String> {
        val names = LinkedHashSet<String>()
        if (!preferredFullName.isNullOrBlank()) {
            names.add(preferredFullName)
            val pkg = preferredFullName.substringBeforeLast('.', "")
            if (pkg.isNotEmpty()) {
                names.add("$pkg.$simpleName")
            }
        }
        names.add("android.net.$simpleName")
        names.add("android.net.connectivity.$simpleName")
        names.add("android.net.tethering.$simpleName")
        names.add("com.android.connectivity.$simpleName")
        names.add("com.android.tethering.$simpleName")
        names.add("com.android.net.module.util.$simpleName")
        return names.toList()
    }

    private fun buildStubCandidates(
        simpleInterfaceName: String,
        binderDescriptor: String?
    ): List<String> {
        val names = LinkedHashSet<String>()
        if (!binderDescriptor.isNullOrBlank()) {
            names.add("$binderDescriptor\$Stub")
            val pkg = binderDescriptor.substringBeforeLast('.', "")
            if (pkg.isNotEmpty()) {
                names.add("$pkg.$simpleInterfaceName\$Stub")
            }
        }
        for (base in buildClassNameCandidates(simpleInterfaceName)) {
            names.add("$base\$Stub")
        }
        return names.toList()
    }

    private fun wrapBinderAsInterface(
        rawBinder: IBinder,
        simpleInterfaceName: String
    ): Pair<IBinder, Any?> {
        val wrappedBinder = ShizukuBinderWrapper(rawBinder)
        val descriptor = runCatching {
            rawBinder.interfaceDescriptor ?: wrappedBinder.interfaceDescriptor
        }.getOrNull()

        val stubCandidates = buildStubCandidates(simpleInterfaceName, descriptor)
        val stubClass = resolveClassOrNull(stubCandidates)
        if (stubClass != null) {
            val iface = runCatching {
                val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
                asInterface.invoke(null, wrappedBinder)
            }.getOrNull()
            if (iface != null) {
                return wrappedBinder to iface
            }
        }
        return wrappedBinder to null
    }

    /**
     * On Android 11+ (AOSP / HyperOS / OneUI), TestNetworkManager is NOT registered directly under
     * ServiceManager("test_network"). It must be requested from ConnectivityService via
     * IConnectivityManager.startOrGetTestNetworkService() and wrapped with ShizukuBinderWrapper.
     */
    private fun obtainTestNetworkManager(): TestNetworkHandle? {
        var cmFailure: Throwable? = null
        var obtainedRawBinder: IBinder? = null

        // Primary Android 11–16 path: IConnectivityManager.startOrGetTestNetworkService()
        try {
            val cmProxy = getPrivilegedService("connectivity", "IConnectivityManager")
            if (cmProxy != null) {
                val method = cmProxy.javaClass.methods.firstOrNull {
                    it.name == "startOrGetTestNetworkService" && it.parameterTypes.isEmpty()
                } ?: throw NoSuchMethodException("IConnectivityManager.startOrGetTestNetworkService missing")
                obtainedRawBinder = method.invoke(cmProxy) as? IBinder
            } else {
                cmFailure = IllegalStateException("connectivity service returned null")
            }
        } catch (t: Throwable) {
            cmFailure = t
        }

        // Secondary fallback: direct service lookup (Android 10 / legacy custom ROMs)
        if (obtainedRawBinder == null) {
            obtainedRawBinder = SystemServiceHelper.getSystemService("test_network")
        }

        if (obtainedRawBinder != null) {
            val (wrappedBinder, iface) = wrapBinderAsInterface(obtainedRawBinder, "ITestNetworkManager")
            val descriptor = runCatching {
                obtainedRawBinder.interfaceDescriptor ?: wrappedBinder.interfaceDescriptor
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "android.net.ITestNetworkManager"

            if (iface != null) {
                val wrapper = instantiateTestNetworkManager(iface)
                return TestNetworkHandle.Reflected(iface, wrappedBinder, descriptor, wrapper)
            }

            // Try discovering the exact ITestNetworkManager interface via TestNetworkManager class if present
            val managerClass = resolveClassOrNull(buildClassNameCandidates("TestNetworkManager"))
            val discoveredIfaceClass = managerClass?.declaredFields
                ?.firstOrNull { IInterface::class.java.isAssignableFrom(it.type) || it.name.contains("Service", ignoreCase = true) }
                ?.type
            if (discoveredIfaceClass != null) {
                val stubClass = resolveClassOrNull(
                    listOf("${discoveredIfaceClass.name}\$Stub"),
                    listOfNotNull(discoveredIfaceClass.classLoader, managerClass.classLoader)
                )
                val reflected = stubClass?.let {
                    runCatching {
                        it.getMethod("asInterface", IBinder::class.java).invoke(null, wrappedBinder)
                    }.getOrNull()
                }
                if (reflected != null) {
                    val wrapper = instantiateTestNetworkManager(reflected)
                    return TestNetworkHandle.Reflected(reflected, wrappedBinder, descriptor, wrapper)
                }
            }

            // Bulletproof fallback: use the Shizuku-wrapped IBinder directly via AIDL transactions
            return TestNetworkHandle.DirectBinder(wrappedBinder, descriptor)
        }

        if (cmFailure != null) {
            throw cmFailure
        }
        return null
    }

    private fun instantiateTestNetworkManager(serviceProxy: Any): Any? {
        val serviceLoader = serviceProxy.javaClass.classLoader
        val pkgPrefix = serviceProxy.javaClass.name.substringBefore('$').substringBeforeLast('.', "")
        val candidateNames = buildClassNameCandidates(
            "TestNetworkManager",
            if (pkgPrefix.isNotEmpty()) "$pkgPrefix.TestNetworkManager" else null
        )
        val managerClass = resolveClassOrNull(candidateNames, listOfNotNull(serviceLoader)) ?: return null

        val ctors = (managerClass.declaredConstructors.toList() + managerClass.constructors.toList()).distinct()
        for (ctor in ctors) {
            val params = ctor.parameterTypes
            val args = arrayOfNulls<Any>(params.size)
            var matched = true
            var assignedService = false
            for (i in params.indices) {
                val p = params[i]
                when {
                    Context::class.java.isAssignableFrom(p) -> args[i] = context
                    p.isInstance(serviceProxy) -> {
                        args[i] = serviceProxy
                        assignedService = true
                    }
                    else -> {
                        matched = false
                        break
                    }
                }
            }
            if (matched && assignedService) {
                val instance = runCatching {
                    ctor.isAccessible = true
                    ctor.newInstance(*args)
                }.getOrNull()
                if (instance != null) return instance
            }
        }
        return null
    }

    private suspend fun obtainTetheringConnectorWithRetry(): TetheringHandle? {
        // Wake up lazy TetheringManager service registration if needed
        runCatching { context.getSystemService("tethering") }
        repeat(3) { attempt ->
            obtainTetheringConnector()?.let { return it }
            if (attempt < 2) delay(150L)
        }
        return null
    }

    /**
     * Resolves ITetheringConnector from ServiceManager("tethering") wrapped by ShizukuBinderWrapper,
     * falling back to direct AIDL transactions if $Stub classes are hidden or relocated.
     */
    private fun obtainTetheringConnector(): TetheringHandle? {
        val directBinder = SystemServiceHelper.getSystemService("tethering")
        if (directBinder != null) {
            val (wrappedBinder, iface) = wrapBinderAsInterface(directBinder, "ITetheringConnector")
            val descriptor = runCatching {
                directBinder.interfaceDescriptor ?: wrappedBinder.interfaceDescriptor
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "android.net.ITetheringConnector"
            if (iface != null) {
                return TetheringHandle.Reflected(iface, wrappedBinder, descriptor)
            }
            return TetheringHandle.DirectBinder(wrappedBinder, descriptor)
        }

        // Fallback: ask local TetheringManager (Android 11+ system service) for connector binder
        try {
            val tm = context.getSystemService("tethering") ?: return null
            val extraLoaders = listOfNotNull(tm.javaClass.classLoader)

            val field = tm.javaClass.declaredFields.firstOrNull { it.name.contains("Connector", ignoreCase = true) }
            field?.isAccessible = true
            val existing = field?.get(tm)
            if (existing is IInterface) {
                val rawBinder = existing.asBinder()
                val wrapped = ShizukuBinderWrapper(rawBinder)
                val descriptor = runCatching { rawBinder.interfaceDescriptor }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "android.net.ITetheringConnector"
                val stub = resolveClassOrNull(
                    buildStubCandidates("ITetheringConnector", descriptor),
                    extraLoaders
                )
                val iface = stub?.getMethod("asInterface", IBinder::class.java)?.invoke(null, wrapped)
                return if (iface != null) {
                    TetheringHandle.Reflected(iface, wrapped, descriptor)
                } else {
                    TetheringHandle.DirectBinder(wrapped, descriptor)
                }
            }
        } catch (_: Throwable) {
        }

        return null
    }

    private fun getPrivilegedService(serviceName: String, simpleInterfaceName: String): Any? {
        val rawBinder = SystemServiceHelper.getSystemService(serviceName) ?: return null
        val (_, iface) = wrapBinderAsInterface(rawBinder, simpleInterfaceName)
        if (iface == null) {
            throw ClassNotFoundException(
                "Could not resolve $simpleInterfaceName\$Stub (descriptor=${runCatching { rawBinder.interfaceDescriptor }.getOrNull()})"
            )
        }
        return iface
    }

    internal fun createLinkAddress(ip: String, prefixLen: Int): LinkAddress {
        val linkAddrClass = LinkAddress::class.java
        val ctor = linkAddrClass.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
        return ctor.newInstance(InetAddress.getByName(ip), prefixLen)
    }

    @SuppressLint("NewApi")
    internal fun buildTestLinkProperties(ifaceName: String): LinkProperties {
        val lp = LinkProperties()
        lp.interfaceName = ifaceName
        val linkAddr = createLinkAddress("10.250.0.1", 24)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            lp.setLinkAddresses(listOf(linkAddr))
        }
        lp.mtu = 1500
        lp.setDnsServers(
            listOf(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("8.8.8.8")
            )
        )
        // Use null next-hop gateway (on-link direct route) for both local subnet and 0.0.0.0/0
        // so netd RouteController routes tethered traffic cleanly into testtun without self-gateway loops.
        buildOnLinkRouteInfo("10.250.0.0", 24, ifaceName)?.let { lp.addRoute(it) }
        buildOnLinkRouteInfo("0.0.0.0", 0, ifaceName)?.let { lp.addRoute(it) }
        return lp
    }

    private fun buildOnLinkRouteInfo(ip: String, prefixLen: Int, ifaceName: String): RouteInfo? {
        val inet = InetAddress.getByName(ip)
        val ipPrefixClass = runCatching { Class.forName("android.net.IpPrefix") }.getOrNull()
        val ipPrefix = ipPrefixClass?.let { cls ->
            runCatching {
                cls.getConstructor(InetAddress::class.java, Int::class.javaPrimitiveType)
                    .newInstance(inet, prefixLen)
            }.getOrNull()
        }

        val ctors = (RouteInfo::class.java.constructors.toList() + RouteInfo::class.java.declaredConstructors.toList()).distinct()
        if (ipPrefix != null) {
            for (ctor in ctors) {
                val p = ctor.parameterTypes
                val res = runCatching {
                    ctor.isAccessible = true
                    when {
                        p.size == 4 && p[0] == ipPrefixClass && p[1] == InetAddress::class.java &&
                            p[2] == String::class.java && p[3] == Int::class.javaPrimitiveType ->
                            ctor.newInstance(ipPrefix, null, ifaceName, 1) as RouteInfo
                        p.size == 3 && p[0] == ipPrefixClass && p[1] == InetAddress::class.java &&
                            p[2] == String::class.java ->
                            ctor.newInstance(ipPrefix, null, ifaceName) as RouteInfo
                        else -> null
                    }
                }.getOrNull()
                if (res != null) return res
            }
        }

        val linkAddr = createLinkAddress(ip, prefixLen)
        for (ctor in ctors) {
            val p = ctor.parameterTypes
            val res = runCatching {
                ctor.isAccessible = true
                when {
                    p.size == 4 && p[0] == LinkAddress::class.java && p[1] == InetAddress::class.java &&
                        p[2] == String::class.java && p[3] == Int::class.javaPrimitiveType ->
                        ctor.newInstance(linkAddr, null, ifaceName, 1) as RouteInfo
                    p.size == 3 && p[0] == LinkAddress::class.java && p[1] == InetAddress::class.java &&
                        p[2] == String::class.java ->
                        ctor.newInstance(linkAddr, null, ifaceName) as RouteInfo
                    else -> null
                }
            }.getOrNull()
            if (res != null) return res
        }
        return null
    }

    private fun createTunInterface(handle: TestNetworkHandle): TunSetupResult {
        val addr = createLinkAddress("10.250.0.1", 24)
        when (handle) {
            is TestNetworkHandle.Reflected -> {
                // 1. Prefer Android's own TestNetworkManager wrapper (translates LinkAddress collection/array to the device's exact AIDL)
                handle.managerWrapper?.let { wrapper ->
                    tryCreateTunOnTarget(wrapper, addr, allowCreateInterface = false)?.let { return it }
                }

                // 2. Direct ITestNetworkManager reflection: createTunInterface (any arity) -> createInterface (Android 12-16 Mainline)
                tryCreateTunOnTarget(handle.service, addr, allowCreateInterface = true)?.let { return it }

                // 3. Fallback to raw Shizuku Binder transaction
                runCatching {
                    transactCreateTunDirect(handle.binder, handle.descriptor, addr)
                }.getOrNull()?.let { return it }

                val available = (handle.service.javaClass.methods.toList() + handle.service.javaClass.declaredMethods.toList())
                    .distinctBy { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})" }
                    .filter { it.declaringClass != Any::class.java }
                    .joinToString("; ") { m ->
                        "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})"
                    }
                throw NoSuchMethodException(
                    "No compatible createTunInterface signature found on ${handle.service.javaClass.name} [$available]"
                )
            }

            is TestNetworkHandle.DirectBinder -> {
                return transactCreateTunDirect(handle.binder, handle.descriptor, addr)
            }
        }
    }

    internal fun tryCreateTunOnTarget(
        target: Any,
        addr: LinkAddress,
        allowCreateInterface: Boolean
    ): TunSetupResult? {
        val typedArray = java.lang.reflect.Array.newInstance(LinkAddress::class.java, 1)
        java.lang.reflect.Array.set(typedArray, 0, addr)

        val allMethods = (target.javaClass.methods.toList() + target.javaClass.declaredMethods.toList())
            .distinctBy { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.name }})" }

        // Pass A: createTunInterface (1-arg Collection/List/Array first, then multi-arg overloads)
        val tunMethods = allMethods
            .filter { it.name == "createTunInterface" }
            .sortedBy { it.parameterTypes.size }

        for (m in tunMethods) {
            val result = invokeCreateInterfaceMethod(target, m, addr, typedArray, tunTypeCandidate = null)
            if (result != null) return result
        }

        if (!allowCreateInterface) return null

        // Pass B: createInterface(ifaceType/isTun, hasCarrier, bringUp, [disableIpv6], linkAddrs, ifaceName)
        val discoveredTunType = resolveTunTypeConstant(target)
        val typeCandidates = buildList {
            if (discoveredTunType != null) add(discoveredTunType)
            if (!contains(0)) add(0)
            if (!contains(1)) add(1)
        }
        val genericMethods = allMethods
            .filter { it.name == "createInterface" }
            .sortedBy { it.parameterTypes.size }

        var lastArgError: Throwable? = null
        for (m in genericMethods) {
            for (tunType in typeCandidates) {
                try {
                    val result = invokeCreateInterfaceMethod(target, m, addr, typedArray, tunTypeCandidate = tunType)
                    if (result != null) {
                        // Guard against matching TAP instead of TUN when probing integer type
                        if (result.ifaceName.contains("tap", ignoreCase = true) && typeCandidates.size > 1) {
                            runCatching { result.fd.close() }
                            continue
                        }
                        return result
                    }
                } catch (e: IllegalArgumentException) {
                    lastArgError = e
                }
            }
        }
        if (lastArgError != null) throw lastArgError
        return null
    }

    private fun invokeCreateInterfaceMethod(
        target: Any,
        method: java.lang.reflect.Method,
        addr: LinkAddress,
        typedArray: Any,
        tunTypeCandidate: Int?
    ): TunSetupResult? {
        val params = method.parameterTypes
        val boolArgsList = buildList {
            // Prefer disableIpv6=true (hasCarrier=true, bringUp=true, disableIpv6=true) so tethered clients
            // stay cleanly on IPv4 without unrouted IPv6 stalls, falling back to disableIpv6=false if needed.
            add(booleanArrayOf(true, true, true, true))
            add(booleanArrayOf(true, true, false, true))
        }
        val stringFallbacks = listOf<String?>(null, "testtun0")
        var lastArgError: IllegalArgumentException? = null

        for (boolDefaults in boolArgsList) {
            for (stringVal in stringFallbacks) {
                val args = arrayOfNulls<Any>(params.size)
                var matched = true
                var boolIdx = 0
                var hasStringParam = false

                for (i in params.indices) {
                    val p = params[i]
                    when {
                        Collection::class.java.isAssignableFrom(p) -> args[i] = listOf(addr)
                        p.isArray && p.componentType?.let { LinkAddress::class.java.isAssignableFrom(it) } == true ->
                            args[i] = typedArray
                        p == Boolean::class.javaPrimitiveType || p == Boolean::class.javaObjectType -> {
                            args[i] = boolDefaults.getOrElse(boolIdx) { true }
                            boolIdx++
                        }
                        p == Int::class.javaPrimitiveType || p == Int::class.javaObjectType ->
                            args[i] = tunTypeCandidate ?: 0
                        p == String::class.java -> {
                            hasStringParam = true
                            args[i] = stringVal
                        }
                        else -> {
                            matched = false
                            break
                        }
                    }
                }
                if (!matched) return null

                try {
                    method.isAccessible = true
                    val tunParcel = method.invoke(target, *args)
                        ?: throw IllegalStateException("${method.name} returned null")
                    val ifaceName = readInterfaceName(tunParcel)
                    val fd = readFileDescriptor(tunParcel)
                        ?: throw IllegalStateException("TestNetwork TUN returned a null file descriptor")
                    return TunSetupResult(ifaceName, fd)
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    val cause = e.cause
                    // If the target specifically rejected a null interface name, retry with "testtun0"
                    if (hasStringParam && stringVal == null &&
                        (cause is NullPointerException || cause is IllegalArgumentException)
                    ) {
                        if (cause is IllegalArgumentException) lastArgError = cause
                        continue
                    }
                    // Propagate real OS/security/IPC failures cleanly instead of masking them
                    if (cause is SecurityException || cause is IllegalStateException) {
                        throw cause
                    }
                    if (cause is IllegalArgumentException) {
                        lastArgError = cause
                        continue
                    }
                    if (cause != null) throw cause
                    throw e
                } catch (e: IllegalArgumentException) {
                    lastArgError = e
                }

                if (!hasStringParam) break
            }
            if (params.none { it == Boolean::class.javaPrimitiveType || it == Boolean::class.javaObjectType }) break
        }
        if (lastArgError != null) throw lastArgError
        return null
    }

    private fun resolveTunTypeConstant(service: Any): Int? {
        val sources = buildList {
            add(service.javaClass)
            resolveClassOrNull(
                buildClassNameCandidates("TestNetworkManager"),
                listOfNotNull(service.javaClass.classLoader)
            )?.let { add(it) }
            resolveClassOrNull(
                buildClassNameCandidates("TestNetworkInterface"),
                listOfNotNull(service.javaClass.classLoader)
            )?.let { add(it) }
        }
        for (cls in sources) {
            for (f in (cls.fields.toList() + cls.declaredFields.toList())) {
                if ((f.type == Int::class.javaPrimitiveType || f.type == Int::class.javaObjectType) &&
                    f.name.contains("TUN", ignoreCase = true)
                ) {
                    val value = runCatching {
                        f.isAccessible = true
                        f.getInt(null)
                    }.getOrNull()
                    if (value != null) return value
                }
            }
        }
        return null
    }

    private fun transactCreateTunDirect(
        binder: IBinder,
        descriptor: String,
        addr: LinkAddress
    ): TunSetupResult {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            data.writeTypedArray(arrayOf(addr), 0)
            binder.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0)
            reply.readException()
            if (reply.readInt() == 0) {
                throw IllegalStateException("createTunInterface returned null parcel")
            }

            val pkgPrefix = descriptor.substringBeforeLast('.', "")
            val tniClass = resolveClassOrNull(
                buildClassNameCandidates("TestNetworkInterface", "$pkgPrefix.TestNetworkInterface")
            )
            if (tniClass != null) {
                val creatorField = tniClass.getField("CREATOR")
                @Suppress("UNCHECKED_CAST")
                val creator = creatorField.get(null) as? Parcelable.Creator<*>
                val tunParcel = creator?.createFromParcel(reply)
                if (tunParcel != null) {
                    val ifaceName = readInterfaceName(tunParcel)
                    val fd = readFileDescriptor(tunParcel)
                        ?: throw IllegalStateException("TestNetwork TUN returned a null file descriptor")
                    return TunSetupResult(ifaceName, fd)
                }
            }

            @Suppress("DEPRECATION")
            val pfd = reply.readParcelable<ParcelFileDescriptor>(ParcelFileDescriptor::class.java.classLoader)
                ?: throw IllegalStateException("TestNetwork TUN parcel missing file descriptor")
            val ifaceName = reply.readString()?.takeIf { it.isNotBlank() } ?: "testtun0"
            return TunSetupResult(ifaceName, pfd)
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun setupTestNetwork(handle: TestNetworkHandle, ifaceName: String, binder: IBinder) {
        val linkProperties = buildTestLinkProperties(ifaceName)
        when (handle) {
            is TestNetworkHandle.Reflected -> {
                if (tryInvokeSetupTestNetwork(handle.service, ifaceName, linkProperties, binder)) return
                if (handle.managerWrapper != null &&
                    tryInvokeSetupTestNetwork(handle.managerWrapper, ifaceName, linkProperties, binder)
                ) return

                val directAttempt = runCatching {
                    transactSetupTestNetworkDirect(handle.binder, handle.descriptor, ifaceName, linkProperties, binder)
                }
                if (directAttempt.isSuccess) return

                throw NoSuchMethodException("No compatible setupTestNetwork signature found on ${handle.service.javaClass.name}")
            }

            is TestNetworkHandle.DirectBinder -> {
                transactSetupTestNetworkDirect(handle.binder, handle.descriptor, ifaceName, linkProperties, binder)
            }
        }
    }

    @SuppressLint("NewApi")
    private fun tryInvokeSetupTestNetwork(
        target: Any,
        ifaceName: String,
        linkProperties: LinkProperties,
        binder: IBinder
    ): Boolean {
        val methods = (target.javaClass.methods.toList() + target.javaClass.declaredMethods.toList())
            .filter { it.name == "setupTestNetwork" }
            .distinctBy { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.name }})" }
            .sortedByDescending { it.parameterTypes.size }

        for (m in methods) {
            val params = m.parameterTypes
            val args = arrayOfNulls<Any>(params.size)
            var matched = true
            var stringCount = 0

            for (i in params.indices) {
                val p = params[i]
                when {
                    p == String::class.java -> {
                        args[i] = if (stringCount == 0) ifaceName else resolveCallerPackage()
                        stringCount++
                    }
                    LinkProperties::class.java.isAssignableFrom(p) -> args[i] = linkProperties
                    p == Boolean::class.javaPrimitiveType || p == Boolean::class.javaObjectType -> args[i] = false
                    p == IntArray::class.java -> args[i] = IntArray(0)
                    p == Int::class.javaPrimitiveType || p == Int::class.javaObjectType -> args[i] = 0
                    IBinder::class.java.isAssignableFrom(p) -> args[i] = binder
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        p.name == "android.content.AttributionSource" -> {
                        args[i] = runCatching { context.attributionSource }.getOrNull()
                    }
                    else -> {
                        matched = false
                        break
                    }
                }
            }

            if (matched) {
                try {
                    m.isAccessible = true
                    m.invoke(target, *args)
                    return true
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.cause ?: e
                } catch (_: IllegalArgumentException) {
                }
            }
        }
        return false
    }

    private fun transactSetupTestNetworkDirect(
        targetBinder: IBinder,
        descriptor: String,
        ifaceName: String,
        linkProperties: LinkProperties,
        cbBinder: IBinder
    ) {
        // Transaction 3 = setupTestNetwork in AOSP ITestNetworkManager.aidl (createTun, createTap, setupTestNetwork)
        val txCode = IBinder.FIRST_CALL_TRANSACTION + 2
        val modernAttempt = runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(descriptor)
                data.writeString(ifaceName)
                data.writeTypedObject(linkProperties, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    data.writeBoolean(false)
                } else {
                    data.writeInt(0)
                }
                data.writeIntArray(IntArray(0))
                data.writeStrongBinder(cbBinder)
                targetBinder.transact(txCode, data, reply, 0)
                reply.readException()
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
        if (modernAttempt.isSuccess) return

        val legacyData = Parcel.obtain()
        val legacyReply = Parcel.obtain()
        try {
            legacyData.writeInterfaceToken(descriptor)
            legacyData.writeString(ifaceName)
            legacyData.writeStrongBinder(cbBinder)
            targetBinder.transact(txCode, legacyData, legacyReply, 0)
            legacyReply.readException()
        } finally {
            legacyReply.recycle()
            legacyData.recycle()
        }
    }

    private fun teardownTestNetwork(handle: TestNetworkHandle, netId: Int?, binder: IBinder?) {
        try {
            when (handle) {
                is TestNetworkHandle.Reflected -> {
                    val teardownMethods = (handle.service.javaClass.methods.toList() + handle.service.javaClass.declaredMethods.toList())
                        .filter { it.name == "teardownTestNetwork" }
                    for (teardownMethod in teardownMethods) {
                        val params = teardownMethod.parameterTypes
                        if (params.size == 1) {
                            when {
                                params[0] == Int::class.javaPrimitiveType || params[0] == Int::class.javaObjectType -> {
                                    if (netId != null) {
                                        teardownMethod.isAccessible = true
                                        teardownMethod.invoke(handle.service, netId)
                                        return
                                    }
                                }
                                IBinder::class.java.isAssignableFrom(params[0]) -> {
                                    if (binder != null) {
                                        teardownMethod.isAccessible = true
                                        teardownMethod.invoke(handle.service, binder)
                                        return
                                    }
                                }
                            }
                        }
                    }
                    if (netId != null) {
                        val data = Parcel.obtain()
                        val reply = Parcel.obtain()
                        try {
                            data.writeInterfaceToken(handle.descriptor)
                            data.writeInt(netId)
                            handle.binder.transact(IBinder.FIRST_CALL_TRANSACTION + 3, data, reply, 0)
                            reply.readException()
                        } finally {
                            reply.recycle()
                            data.recycle()
                        }
                    }
                }

                is TestNetworkHandle.DirectBinder -> {
                    if (netId != null) {
                        val data = Parcel.obtain()
                        val reply = Parcel.obtain()
                        try {
                            data.writeInterfaceToken(handle.descriptor)
                            data.writeInt(netId)
                            handle.binder.transact(IBinder.FIRST_CALL_TRANSACTION + 3, data, reply, 0)
                            reply.readException()
                        } finally {
                            reply.recycle()
                            data.recycle()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("WrongConstant")
    private fun resolveActiveTestNetId(cm: ConnectivityManager?): Int? {
        if (cm == null) return null
        return try {
            @Suppress("DEPRECATION")
            val networks: Array<Network> = cm.allNetworks
            val testNet = networks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null && caps.hasTransport(7) // TRANSPORT_TEST = 7
            } ?: return null

            val getNetIdMethod = testNet.javaClass.methods.firstOrNull {
                it.name == "getNetId" && it.parameterTypes.isEmpty()
            }
            if (getNetIdMethod != null) {
                getNetIdMethod.invoke(testNet) as? Int
            } else {
                val netIdField = testNet.javaClass.declaredFields.firstOrNull { it.name == "netId" }
                netIdField?.isAccessible = true
                netIdField?.get(testNet) as? Int
            }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun awaitActiveTestNetId(
        cm: ConnectivityManager?,
        timeoutMs: Long = 1500L
    ): Int? {
        if (cm == null) return null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            resolveActiveTestNetId(cm)?.let { return it }
            delay(50L)
        }
        return resolveActiveTestNetId(cm)
    }

    private fun createPrivilegedConnectivityManager(callerPkg: String): ConnectivityManager? {
        return runCatching {
            val cmProxy = getPrivilegedService("connectivity", "IConnectivityManager") ?: return null
            val privContext = object : ContextWrapper(context) {
                override fun getPackageName(): String = callerPkg
                override fun getOpPackageName(): String = callerPkg
                override fun getAttributionTag(): String? = null
                override fun getApplicationContext(): Context = this
            }
            val ctors = (ConnectivityManager::class.java.constructors.toList() +
                ConnectivityManager::class.java.declaredConstructors.toList()).distinct()
            for (ctor in ctors) {
                val params = ctor.parameterTypes
                if (params.size == 2 &&
                    Context::class.java.isAssignableFrom(params[0]) &&
                    params[1].isInstance(cmProxy)
                ) {
                    ctor.isAccessible = true
                    return@runCatching ctor.newInstance(privContext, cmProxy) as? ConnectivityManager
                }
            }
            null
        }.getOrNull()
    }

    @SuppressLint("WrongConstant", "MissingPermission")
    private fun pinTestNetwork(cm: ConnectivityManager?, callerPkg: String) {
        unpinTestNetwork()

        val privCm = createPrivilegedConnectivityManager(callerPkg)
        val managers = listOfNotNull(privCm, cm).distinct()
        if (managers.isEmpty()) return

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                if (extractNetId(network) == activeTestNetId) {
                    activeTestNetId = null
                }
            }
        }
        val requests = listOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    NetworkRequest.Builder()
                        .clearCapabilities()
                        .addTransportType(7) // TRANSPORT_TEST
                        .build()
                }.getOrNull()
            } else null,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    NetworkRequest.Builder()
                        .clearCapabilities()
                        .addTransportType(7) // TRANSPORT_TEST
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                        .build()
                }.getOrNull()
            } else null,
            runCatching {
                NetworkRequest.Builder()
                    .addTransportType(7) // TRANSPORT_TEST
                    .build()
            }.getOrNull()
        )

        for (targetCm in managers) {
            for (req in requests) {
                val registered = runCatching {
                    targetCm.requestNetwork(req, callback)
                    true
                }.getOrDefault(false)
                if (registered) {
                    pinnedConnectivityManager = targetCm
                    pinnedTestNetCallback = callback
                    return
                }
            }
        }
    }

    private fun unpinTestNetwork() {
        val cb = pinnedTestNetCallback ?: return
        val targetCm = pinnedConnectivityManager
            ?: (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
        pinnedTestNetCallback = null
        pinnedConnectivityManager = null
        runCatching { targetCm?.unregisterNetworkCallback(cb) }
    }

    private suspend fun awaitUpstreamMatchesTestNet(
        testNetId: Int?,
        timeoutMs: Long = 1500L
    ): Boolean {
        if (testNetId == null) return upstreamEventReceived && observedUpstreamNetId.get() > 0
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (observedUpstreamNetId.get() == testNetId) return true
            delay(60L)
        }
        return observedUpstreamNetId.get() == testNetId
    }

    private fun extractNetId(network: Network?): Int? {
        if (network == null) return null
        return runCatching {
            val getNetId = network.javaClass.methods.firstOrNull {
                it.name == "getNetId" && it.parameterTypes.isEmpty()
            }
            if (getNetId != null) {
                getNetId.invoke(network) as? Int
            } else {
                val field = network.javaClass.declaredFields.firstOrNull { it.name == "netId" }
                field?.isAccessible = true
                field?.get(network) as? Int
            }
        }.getOrNull()
    }

    private fun handleCallbackStartedParcel(parcelObj: Any?) {
        if (parcelObj == null) return
        runCatching {
            val upstreamField = parcelObj.javaClass.fields.firstOrNull { it.name == "upstreamNetwork" }
                ?: parcelObj.javaClass.declaredFields.firstOrNull { it.name == "upstreamNetwork" }
            upstreamField?.isAccessible = true
            val net = upstreamField?.get(parcelObj) as? Network
            upstreamEventReceived = true
            observedUpstreamNetId.set(extractNetId(net) ?: 0)
        }
        runCatching {
            val clientsField = parcelObj.javaClass.fields.firstOrNull { it.name == "tetheredClients" }
                ?: parcelObj.javaClass.declaredFields.firstOrNull { it.name == "tetheredClients" }
            clientsField?.isAccessible = true
            val clients = clientsField?.get(parcelObj) as? Collection<*>
            if (clients != null) {
                observedClientsCount.set(clients.size)
            }
        }
        runCatching {
            val statesField = parcelObj.javaClass.fields.firstOrNull { it.name == "states" }
                ?: parcelObj.javaClass.declaredFields.firstOrNull { it.name == "states" }
            statesField?.isAccessible = true
            handleTetherStatesParcel(statesField?.get(parcelObj))
        }
    }

    private fun handleTetherStatesParcel(statesObj: Any?) {
        if (statesObj == null) return
        runCatching {
            val field = statesObj.javaClass.fields.firstOrNull { it.name == "tetheredIfaceList" }
                ?: statesObj.javaClass.declaredFields.firstOrNull { it.name == "tetheredIfaceList" }
            field?.isAccessible = true
            when (val value = field?.get(statesObj)) {
                is Array<*> -> observedTetheredIfaces = value.filterIsInstance<String>()
                is Collection<*> -> observedTetheredIfaces = value.filterIsInstance<String>()
            }
        }
    }

    private fun registerTetheringEventMonitor(
        handle: TetheringHandle,
        callerPkg: String
    ): Any? {
        return try {
            when (handle) {
                is TetheringHandle.Reflected -> {
                    val regMethod = handle.service.javaClass.methods.firstOrNull {
                        it.name == "registerTetheringEventCallback" && it.parameterTypes.isNotEmpty()
                    }
                    val cbClass = regMethod?.parameterTypes?.firstOrNull { it.isInterface }
                        ?: resolveClassOrNull(
                            buildClassNameCandidates(
                                "ITetheringEventCallback",
                                "${handle.descriptor.substringBeforeLast('.', "android.net")}.ITetheringEventCallback"
                            ),
                            listOfNotNull(handle.service.javaClass.classLoader)
                        )

                    if (regMethod != null && cbClass != null) {
                        val stubClass = runCatching {
                            Class.forName("${cbClass.name}\$Stub", false, cbClass.classLoader)
                        }.getOrNull()
                        val descriptor = stubClass?.let { cls ->
                            runCatching {
                                val f = cls.declaredFields.firstOrNull { f -> f.name == "DESCRIPTOR" }
                                f?.isAccessible = true
                                f?.get(null) as? String
                            }.getOrNull()
                        }?.takeIf { it.isNotBlank() } ?: cbClass.name

                        val txStarted = resolveStubTransactionCode(stubClass, "TRANSACTION_onCallbackStarted", IBinder.FIRST_CALL_TRANSACTION)
                        val txStopped = resolveStubTransactionCode(stubClass, "TRANSACTION_onCallbackStopped", IBinder.FIRST_CALL_TRANSACTION + 1)
                        val txUpstream = resolveStubTransactionCode(stubClass, "TRANSACTION_onUpstreamChanged", IBinder.FIRST_CALL_TRANSACTION + 2)

                        val startedParcelClass = resolveClassOrNull(
                            buildClassNameCandidates(
                                "TetheringCallbackStartedParcel",
                                "${descriptor.substringBeforeLast('.', "android.net")}.TetheringCallbackStartedParcel"
                            ),
                            listOfNotNull(cbClass.classLoader)
                        )
                        val statesParcelClass = resolveClassOrNull(
                            buildClassNameCandidates(
                                "TetherStatesParcel",
                                "${descriptor.substringBeforeLast('.', "android.net")}.TetherStatesParcel"
                            ),
                            listOfNotNull(cbClass.classLoader)
                        )
                        val txStates = resolveStubTransactionCode(stubClass, "TRANSACTION_onTetherStatesChanged", IBinder.FIRST_CALL_TRANSACTION + 4)
                        val txClients = resolveStubTransactionCode(stubClass, "TRANSACTION_onClientsChanged", IBinder.FIRST_CALL_TRANSACTION + 5)

                        val cbBinder = object : Binder() {
                            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                                if (code == INTERFACE_TRANSACTION) {
                                    reply?.writeString(descriptor)
                                    return true
                                }
                                when (code) {
                                    txStarted -> {
                                        data.enforceInterface(descriptor)
                                        if (startedParcelClass != null && data.readInt() != 0) {
                                            val creator = runCatching {
                                                @Suppress("UNCHECKED_CAST")
                                                startedParcelClass.getField("CREATOR").get(null) as? Parcelable.Creator<*>
                                            }.getOrNull()
                                            handleCallbackStartedParcel(runCatching { creator?.createFromParcel(data) }.getOrNull())
                                        }
                                        return true
                                    }
                                    txStopped -> {
                                        data.enforceInterface(descriptor)
                                        return true
                                    }
                                    txUpstream -> {
                                        data.enforceInterface(descriptor)
                                        val net = if (data.readInt() != 0) Network.CREATOR.createFromParcel(data) else null
                                        upstreamEventReceived = true
                                        observedUpstreamNetId.set(extractNetId(net) ?: 0)
                                        return true
                                    }
                                    txStates -> {
                                        data.enforceInterface(descriptor)
                                        if (statesParcelClass != null && data.readInt() != 0) {
                                            val creator = runCatching {
                                                @Suppress("UNCHECKED_CAST")
                                                statesParcelClass.getField("CREATOR").get(null) as? Parcelable.Creator<*>
                                            }.getOrNull()
                                            handleTetherStatesParcel(runCatching { creator?.createFromParcel(data) }.getOrNull())
                                        }
                                        return true
                                    }
                                    txClients -> {
                                        data.enforceInterface(descriptor)
                                        val count = runCatching { data.readInt() }.getOrDefault(-1)
                                        if (count >= 0) {
                                            observedClientsCount.set(count)
                                        }
                                        return true
                                    }
                                }
                                return super.onTransact(code, data, reply, flags)
                            }
                        }

                        lateinit var proxy: Any
                        proxy = Proxy.newProxyInstance(
                            cbClass.classLoader,
                            arrayOf(cbClass, IInterface::class.java)
                        ) { _, method, args ->
                            when (method.name) {
                                "asBinder" -> cbBinder
                                "onCallbackStarted" -> {
                                    handleCallbackStartedParcel(args?.firstOrNull())
                                    defaultPrimitiveReturnValue(method.returnType)
                                }
                                "onUpstreamChanged" -> {
                                    val net = args?.firstOrNull() as? Network
                                    upstreamEventReceived = true
                                    observedUpstreamNetId.set(extractNetId(net) ?: 0)
                                    defaultPrimitiveReturnValue(method.returnType)
                                }
                                "onTetherStatesChanged" -> {
                                    handleTetherStatesParcel(args?.firstOrNull())
                                    defaultPrimitiveReturnValue(method.returnType)
                                }
                                "onClientsChanged" -> {
                                    val clients = args?.firstOrNull() as? Collection<*>
                                    if (clients != null) observedClientsCount.set(clients.size)
                                    defaultPrimitiveReturnValue(method.returnType)
                                }
                                "equals" -> proxy === args?.firstOrNull()
                                "hashCode" -> System.identityHashCode(proxy)
                                "toString" -> "BinderProxy($descriptor)"
                                else -> defaultPrimitiveReturnValue(method.returnType)
                            }
                        }
                        cbBinder.attachInterface(proxy as IInterface, descriptor)
                        when (regMethod.parameterTypes.size) {
                            2 -> regMethod.invoke(handle.service, proxy, callerPkg)
                            3 -> regMethod.invoke(handle.service, proxy, callerPkg, null)
                        }
                        return proxy
                    }

                    // Fallback to direct binder registration if method reflection didn't match
                    registerTetheringEventMonitorDirectBinder(handle.binder, handle.descriptor, callerPkg)
                }

                is TetheringHandle.DirectBinder -> {
                    registerTetheringEventMonitorDirectBinder(handle.binder, handle.descriptor, callerPkg)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun registerTetheringEventMonitorDirectBinder(
        tetherBinder: IBinder,
        connectorDescriptor: String,
        callerPkg: String
    ): Binder {
        val pkgPrefix = connectorDescriptor.substringBeforeLast('.', "android.net")
        val cbDescriptor = "$pkgPrefix.ITetheringEventCallback"
        val cbBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(cbDescriptor)
                    return true
                }
                when (code) {
                    FIRST_CALL_TRANSACTION + 2 -> { // onUpstreamChanged
                        data.enforceInterface(cbDescriptor)
                        val net = if (data.readInt() != 0) Network.CREATOR.createFromParcel(data) else null
                        upstreamEventReceived = true
                        observedUpstreamNetId.set(extractNetId(net) ?: 0)
                        return true
                    }
                    FIRST_CALL_TRANSACTION + 5 -> { // onClientsChanged
                        data.enforceInterface(cbDescriptor)
                        val count = runCatching { data.readInt() }.getOrDefault(-1)
                        if (count >= 0) {
                            observedClientsCount.set(count)
                        }
                        return true
                    }
                    FIRST_CALL_TRANSACTION,
                    FIRST_CALL_TRANSACTION + 1,
                    FIRST_CALL_TRANSACTION + 3,
                    FIRST_CALL_TRANSACTION + 4,
                    FIRST_CALL_TRANSACTION + 6,
                    FIRST_CALL_TRANSACTION + 7 -> {
                        data.enforceInterface(cbDescriptor)
                        return true
                    }
                }
                return super.onTransact(code, data, reply, flags)
            }
        }

        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(connectorDescriptor)
            data.writeStrongBinder(cbBinder)
            data.writeString(callerPkg)
            tetherBinder.transact(IBinder.FIRST_CALL_TRANSACTION + 6, data, null, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
        return cbBinder
    }

    private fun unregisterTetheringEventMonitor(
        handle: TetheringHandle,
        callbackObj: Any,
        callerPkg: String
    ) {
        try {
            if (handle is TetheringHandle.Reflected && callbackObj !is IBinder) {
                val unregMethod = handle.service.javaClass.methods.firstOrNull {
                    it.name == "unregisterTetheringEventCallback" && it.parameterTypes.isNotEmpty()
                }
                if (unregMethod != null) {
                    when (unregMethod.parameterTypes.size) {
                        2 -> unregMethod.invoke(handle.service, callbackObj, callerPkg)
                        3 -> unregMethod.invoke(handle.service, callbackObj, callerPkg, null)
                    }
                    return
                }
            }

            val cbBinder = when (callbackObj) {
                is IBinder -> callbackObj
                is IInterface -> callbackObj.asBinder()
                else -> return
            }
            val (binder, descriptor) = when (handle) {
                is TetheringHandle.Reflected -> handle.binder to handle.descriptor
                is TetheringHandle.DirectBinder -> handle.binder to handle.descriptor
            }
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(descriptor)
                data.writeStrongBinder(cbBinder)
                data.writeString(callerPkg)
                binder.transact(IBinder.FIRST_CALL_TRANSACTION + 7, data, null, IBinder.FLAG_ONEWAY)
            } finally {
                data.recycle()
            }
        } catch (_: Throwable) {
        }
    }

    private fun resolveStubTransactionCode(
        stubClass: Class<*>?,
        fieldName: String,
        fallback: Int
    ): Int {
        if (stubClass == null) return fallback
        return runCatching {
            val f = stubClass.declaredFields.firstOrNull { it.name == fieldName }
            f?.isAccessible = true
            (f?.get(null) as? Int) ?: fallback
        }.getOrDefault(fallback)
    }

    private fun defaultPrimitiveReturnValue(returnType: Class<*>): Any? {
        return when (returnType) {
            Boolean::class.javaPrimitiveType -> false
            Byte::class.javaPrimitiveType -> 0.toByte()
            Short::class.javaPrimitiveType -> 0.toShort()
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            Char::class.javaPrimitiveType -> '\u0000'
            else -> null
        }
    }

    private fun hasActiveTetheredInterface(transport: DirectTransport): Boolean {
        return try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val matchesTransport = when (transport) {
                    DirectTransport.WIFI_HOTSPOT ->
                        name.contains("ap") || name.contains("wlan1") || name.contains("swlan") || name.contains("softap")
                    DirectTransport.USB_CABLE ->
                        name.contains("rndis") || name.contains("ncm") || name.contains("usb")
                    DirectTransport.BLUETOOTH ->
                        name.contains("bt-pan") || name.contains("bnep")
                }
                if (matchesTransport) return true
                for (addr in Collections.list(iface.inetAddresses)) {
                    val ip = addr.hostAddress ?: continue
                    if (transport == DirectTransport.WIFI_HOTSPOT && ip.startsWith("192.168.43.")) {
                        return true
                    }
                    if (transport == DirectTransport.BLUETOOTH && ip.startsWith("192.168.44.")) {
                        return true
                    }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryStartWifiHotspotViaWifiManager(callerPkg: String): Boolean {
        return try {
            val rawWifiBinder = SystemServiceHelper.getSystemService("wifi") ?: return false
            val (_, wifiService) = wrapBinderAsInterface(rawWifiBinder, "IWifiManager")
            if (wifiService == null) return false
            val methods = wifiService.javaClass.methods.filter { it.name == "startTetheredHotspot" }
            for (m in methods) {
                val params = m.parameterTypes
                val res = when (params.size) {
                    1 -> runCatching { m.invoke(wifiService, null) as? Boolean }.getOrNull()
                    2 -> runCatching { m.invoke(wifiService, null, callerPkg) as? Boolean }.getOrNull()
                    else -> null
                }
                if (res == true) return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun tryStopWifiHotspotViaWifiManager(callerPkg: String): Boolean {
        return try {
            val rawWifiBinder = SystemServiceHelper.getSystemService("wifi") ?: return false
            val (_, wifiService) = wrapBinderAsInterface(rawWifiBinder, "IWifiManager")
            if (wifiService == null) return false
            val methods = wifiService.javaClass.methods.filter {
                it.name == "stopSoftAp" || it.name == "stopTetheredHotspot"
            }
            for (m in methods) {
                val params = m.parameterTypes
                val res = when {
                    params.isEmpty() -> runCatching { m.invoke(wifiService) as? Boolean ?: true }.getOrNull()
                    params.size == 1 && params[0] == String::class.java ->
                        runCatching { m.invoke(wifiService, callerPkg) as? Boolean ?: true }.getOrNull()
                    else -> null
                }
                if (res == true) return true
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun countActiveTetheredClients(transport: DirectTransport?, hasRecentTraffic: Boolean): Int {
        var arpCount = 0
        try {
            val arpFile = File("/proc/net/arp")
            if (arpFile.isFile && arpFile.canRead()) {
                val lines = arpFile.readLines()
                for (line in lines.drop(1)) {
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 6) {
                        val ip = cols[0]
                        val flags = cols[2]
                        val mac = cols[3]
                        val dev = cols[5].lowercase()
                        val validMac = mac != "00:00:00:00:00:00" && mac.length == 17
                        val reachable = flags != "0x0"
                        val isTetherDev = dev.contains("ap") || dev.contains("wlan1") ||
                            dev.contains("swlan") || dev.contains("softap") ||
                            dev.contains("rndis") || dev.contains("ncm") ||
                            dev.contains("bt-pan") || dev.contains("bnep") ||
                            ip.startsWith("192.168.43.") || ip.startsWith("192.168.44.")
                        if (validMac && reachable && isTetherDev) {
                            arpCount++
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        val callbackClients = observedClientsCount.get().coerceAtLeast(0)
        val ifaceUp = transport != null && (hasActiveTetheredInterface(transport) || observedTetheredIfaces.isNotEmpty())
        val trafficCount = if (hasRecentTraffic && (ifaceUp || transport != null)) 1 else 0
        return maxOf(callbackClients, arpCount, trafficCount)
    }

    private suspend fun startTetheringWithRetry(
        tetherHandle: TetheringHandle,
        type: Int,
        callerPkg: String
    ): Int? {
        val first = startTethering(tetherHandle, type, callerPkg, exemptEntitlement = true)
        if (first == 0) return 0
        // On some ROMs (HyperOS / Android 14+), setExemptFromEntitlementCheck(true) triggers TETHER_ERROR_NO_CHANGE_TETHERING_PERMISSION (14)
        // when called from shell UID; retry once without entitlement exemption.
        val second = startTethering(tetherHandle, type, callerPkg, exemptEntitlement = false)
        return second ?: first
    }

    private suspend fun setPreferTestNetworks(
        tetherHandle: TetheringHandle,
        prefer: Boolean,
        callerPkg: String
    ): Int? {
        val deferred = CompletableDeferred<Int>()
        invokePreferTestNetworks(tetherHandle, prefer, callerPkg) { code ->
            if (!deferred.isCompleted) deferred.complete(code)
        }
        return withTimeoutOrNull(1800L) { deferred.await() }
    }

    private fun resetPreferTestNetworksSync(tetherHandle: TetheringHandle, callerPkg: String) {
        invokePreferTestNetworks(tetherHandle, false, callerPkg) {}
    }

    private fun invokePreferTestNetworks(
        tetherHandle: TetheringHandle,
        prefer: Boolean,
        callerPkg: String,
        onResult: (Int) -> Unit
    ) {
        when (tetherHandle) {
            is TetheringHandle.Reflected -> {
                val m = tetherHandle.service.javaClass.methods.firstOrNull { it.name == "setPreferTestNetworks" }
                if (m != null) {
                    val listener = createIntResultListener(tetherHandle.service, onResult)
                    when (m.parameterTypes.size) {
                        2 -> {
                            m.invoke(tetherHandle.service, prefer, listener)
                            return
                        }
                        3 -> {
                            m.invoke(tetherHandle.service, prefer, callerPkg, listener)
                            return
                        }
                    }
                }
                transactPreferTestNetworksDirect(tetherHandle.binder, tetherHandle.descriptor, prefer, onResult)
            }

            is TetheringHandle.DirectBinder -> {
                transactPreferTestNetworksDirect(tetherHandle.binder, tetherHandle.descriptor, prefer, onResult)
            }
        }
    }

    private fun transactPreferTestNetworksDirect(
        binder: IBinder,
        connectorDescriptor: String,
        prefer: Boolean,
        onResult: (Int) -> Unit
    ) {
        val listenerBinder = createIntResultListenerBinder(connectorDescriptor, onResult)
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(connectorDescriptor)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                data.writeBoolean(prefer)
            } else {
                data.writeInt(if (prefer) 1 else 0)
            }
            data.writeStrongBinder(listenerBinder)
            binder.transact(IBinder.FIRST_CALL_TRANSACTION + 10, data, null, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }

    private suspend fun startTethering(
        tetherHandle: TetheringHandle,
        type: Int,
        callerPkg: String,
        exemptEntitlement: Boolean = true
    ): Int? {
        val deferred = CompletableDeferred<Int>()
        val onResult: (Int) -> Unit = { code ->
            if (!deferred.isCompleted) deferred.complete(code)
        }

        when (tetherHandle) {
            is TetheringHandle.Reflected -> {
                val methods = tetherHandle.service.javaClass.methods.filter { it.name == "startTethering" }
                var invoked = false
                if (methods.isNotEmpty()) {
                    val requestParcel = buildTetheringRequestParcel(tetherHandle.service, type, exemptEntitlement)
                    val listener = createIntResultListener(tetherHandle.service, onResult)
                    for (m in methods) {
                        val params = m.parameterTypes
                        when (params.size) {
                            3 -> {
                                m.invoke(tetherHandle.service, requestParcel, callerPkg, listener)
                                invoked = true
                                break
                            }
                            4 -> {
                                m.invoke(tetherHandle.service, requestParcel, callerPkg, null, listener)
                                invoked = true
                                break
                            }
                        }
                    }
                }
                if (!invoked) {
                    transactStartTetheringDirect(
                        tetherHandle.binder,
                        tetherHandle.descriptor,
                        type,
                        exemptEntitlement,
                        callerPkg,
                        onResult
                    )
                }
            }

            is TetheringHandle.DirectBinder -> {
                transactStartTetheringDirect(
                    tetherHandle.binder,
                    tetherHandle.descriptor,
                    type,
                    exemptEntitlement,
                    callerPkg,
                    onResult
                )
            }
        }
        return withTimeoutOrNull(2500L) { deferred.await() }
    }

    private fun transactStartTetheringDirect(
        binder: IBinder,
        connectorDescriptor: String,
        type: Int,
        exemptEntitlement: Boolean,
        callerPkg: String,
        onResult: (Int) -> Unit
    ) {
        val listenerBinder = createIntResultListenerBinder(connectorDescriptor, onResult)
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(connectorDescriptor)
            // writeTypedObject(TetheringRequestParcel, 0)
            data.writeInt(1)
            val startPos = data.dataPosition()
            data.writeInt(0) // placeholder parcelable size
            data.writeInt(type)
            data.writeInt(0) // localIPv4Address = null
            data.writeInt(0) // staticClientAddress = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                data.writeBoolean(exemptEntitlement)
                data.writeBoolean(false) // showProvisioningUi
            } else {
                data.writeInt(if (exemptEntitlement) 1 else 0)
                data.writeInt(0)
            }
            data.writeInt(1) // connectivityScope = CONNECTIVITY_SCOPE_GLOBAL
            val endPos = data.dataPosition()
            data.setDataPosition(startPos)
            data.writeInt(endPos - startPos)
            data.setDataPosition(endPos)

            data.writeString(callerPkg)
            data.writeString(null) // callingAttributionTag
            data.writeStrongBinder(listenerBinder)
            binder.transact(IBinder.FIRST_CALL_TRANSACTION + 3, data, null, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }

    private fun stopTethering(tetherHandle: TetheringHandle, type: Int, callerPkg: String) {
        when (tetherHandle) {
            is TetheringHandle.Reflected -> {
                val methods = tetherHandle.service.javaClass.methods.filter { it.name == "stopTethering" }
                if (methods.isNotEmpty()) {
                    val listener = createIntResultListener(tetherHandle.service)
                    for (m in methods) {
                        val params = m.parameterTypes
                        when (params.size) {
                            3 -> {
                                m.invoke(tetherHandle.service, type, callerPkg, listener)
                                return
                            }
                            4 -> {
                                m.invoke(tetherHandle.service, type, callerPkg, null, listener)
                                return
                            }
                        }
                    }
                }
                transactStopTetheringDirect(tetherHandle.binder, tetherHandle.descriptor, type, callerPkg)
            }

            is TetheringHandle.DirectBinder -> {
                transactStopTetheringDirect(tetherHandle.binder, tetherHandle.descriptor, type, callerPkg)
            }
        }
    }

    private fun transactStopTetheringDirect(
        binder: IBinder,
        connectorDescriptor: String,
        type: Int,
        callerPkg: String
    ) {
        val listenerBinder = createIntResultListenerBinder(connectorDescriptor) {}
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(connectorDescriptor)
            data.writeInt(type)
            data.writeString(callerPkg)
            data.writeString(null) // callingAttributionTag
            data.writeStrongBinder(listenerBinder)
            binder.transact(IBinder.FIRST_CALL_TRANSACTION + 4, data, null, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }

    private fun buildTetheringRequestParcel(
        tetherService: Any,
        type: Int,
        exemptEntitlement: Boolean
    ): Any {
        val serviceLoaders = listOfNotNull(tetherService.javaClass.classLoader)

        // Prefer official hidden TetheringManager$TetheringRequest$Builder when present (Android 12+)
        try {
            val builderClass = resolveClassOrNull(
                buildClassNameCandidates("TetheringManager\$TetheringRequest\$Builder"),
                serviceLoaders
            )
            if (builderClass != null) {
                val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(type)
                runCatching {
                    builderClass.getMethod("setShouldShowEntitlementUi", Boolean::class.javaPrimitiveType)
                        .invoke(builder, false)
                }
                if (exemptEntitlement) {
                    runCatching {
                        builderClass.getMethod("setExemptFromEntitlementCheck", Boolean::class.javaPrimitiveType)
                            .invoke(builder, true)
                    }
                }
                runCatching {
                    builderClass.getMethod("setConnectivityScope", Int::class.javaPrimitiveType)
                        .invoke(builder, 1)
                }
                val requestObj = builderClass.getMethod("build").invoke(builder)
                val getParcelMethod = requestObj.javaClass.methods.firstOrNull {
                    it.name == "getParcel" && it.parameterTypes.isEmpty()
                }
                val parcel = getParcelMethod?.invoke(requestObj)
                if (parcel != null) return parcel
            }
        } catch (_: Throwable) {
        }

        val methodParamClass = tetherService.javaClass.methods
            .firstOrNull { it.name == "startTethering" && it.parameterTypes.isNotEmpty() }
            ?.parameterTypes
            ?.firstOrNull()
        val parcelClass = methodParamClass ?: resolveClassOrNull(
            buildClassNameCandidates("TetheringRequestParcel"),
            serviceLoaders
        ) ?: throw ClassNotFoundException("TetheringRequestParcel class not found")

        val instance = parcelClass.getDeclaredConstructor().newInstance()
        parcelClass.fields.firstOrNull { it.name == "tetheringType" }?.setInt(instance, type)
        parcelClass.fields.firstOrNull { it.name == "exemptFromEntitlementCheck" }?.setBoolean(instance, exemptEntitlement)
        parcelClass.fields.firstOrNull { it.name == "showProvisioningUi" }?.setBoolean(instance, false)
        parcelClass.fields.firstOrNull { it.name == "connectivityScope" }?.setInt(instance, 1)
        return instance
    }

    private fun createIntResultListenerBinder(
        connectorDescriptor: String,
        onResult: (Int) -> Unit
    ): Binder {
        val pkgPrefix = connectorDescriptor.substringBeforeLast('.', "android.net")
        val listenerDescriptor = "$pkgPrefix.IIntResultListener"
        return object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(listenerDescriptor)
                    return true
                }
                if (code == FIRST_CALL_TRANSACTION) {
                    data.enforceInterface(listenerDescriptor)
                    onResult(data.readInt())
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
    }

    private fun createIntResultListener(
        tetherService: Any,
        onResult: (Int) -> Unit = {}
    ): Any {
        // Discover the exact IIntResultListener Class<?> directly from ITetheringConnector's loaded method signature
        val methodListenerClass = tetherService.javaClass.methods
            .firstOrNull {
                (it.name == "startTethering" || it.name == "setPreferTestNetworks") &&
                    it.parameterTypes.isNotEmpty()
            }
            ?.parameterTypes
            ?.lastOrNull()
            ?.takeIf { it.isInterface }

        val ifaceClass = methodListenerClass ?: resolveClassOrNull(
            buildClassNameCandidates("IIntResultListener"),
            listOfNotNull(tetherService.javaClass.classLoader)
        ) ?: throw ClassNotFoundException("IIntResultListener class not found")

        val stubDescriptor = runCatching {
            val stubCls = Class.forName("${ifaceClass.name}\$Stub", false, ifaceClass.classLoader)
            val descField = stubCls.declaredFields.firstOrNull { it.name == "DESCRIPTOR" }
            descField?.isAccessible = true
            descField?.get(null) as? String
        }.getOrNull()?.takeIf { it.isNotBlank() }

        val descriptor = stubDescriptor ?: ifaceClass.name
        val binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(descriptor)
                    return true
                }
                if (code == FIRST_CALL_TRANSACTION) {
                    data.enforceInterface(descriptor)
                    onResult(data.readInt())
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        lateinit var proxy: Any
        proxy = Proxy.newProxyInstance(
            ifaceClass.classLoader,
            arrayOf(ifaceClass, IInterface::class.java)
        ) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "BinderProxy($descriptor)"
                else -> defaultPrimitiveReturnValue(method.returnType)
            }
        }
        binder.attachInterface(proxy as IInterface, descriptor)
        return proxy
    }

    private fun readInterfaceName(tunParcel: Any): String {
        val ifaceMethod = tunParcel.javaClass.methods.firstOrNull { it.name == "getInterfaceName" }
        val viaMethod = ifaceMethod?.invoke(tunParcel) as? String
        if (!viaMethod.isNullOrBlank()) return viaMethod
        val field = tunParcel.javaClass.fields.firstOrNull { it.name == "interfaceName" }
        return (field?.get(tunParcel) as? String) ?: "testtun0"
    }

    private fun readFileDescriptor(tunParcel: Any): ParcelFileDescriptor? {
        val fdMethod = tunParcel.javaClass.methods.firstOrNull { it.name == "getFileDescriptor" }
        val viaMethod = fdMethod?.invoke(tunParcel) as? ParcelFileDescriptor
        if (viaMethod != null) return viaMethod
        val field = tunParcel.javaClass.fields.firstOrNull { it.name == "fileDescriptor" }
        return field?.get(tunParcel) as? ParcelFileDescriptor
    }

    private fun acquireWakeLock() {
        try {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (wakeLock == null) {
                wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KHPROXY::DirectLock")
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(10 * 60 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
    }

    private fun unwrapInvocationException(t: Throwable): String {
        var cur: Throwable? = t
        while (cur?.cause != null) {
            cur = cur.cause
        }
        return cur?.message ?: cur?.javaClass?.simpleName ?: "Unknown error"
    }
}
