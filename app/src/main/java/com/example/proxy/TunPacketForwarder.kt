package com.example.proxy

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.asCoroutineDispatcher

/**
 * Pure-Kotlin user-space IPv4 TUN forwarder for TestNetworkManager interfaces.
 * Reads raw IPv4 packets from the test TUN fd without blocking on downstream sockets,
 * routes outbound UDP/TCP sockets safely through the host's active VPN/Internet network
 * (falling back from bindSocket when VPN restricts explicit binding), handles local/gateway DNS
 * + DNS-over-TCP fallback, and supports full TCP half-close so HTTP/HTTPS responses never truncate.
 */
class TunPacketForwarder(
    private val tunFd: ParcelFileDescriptor,
    private val connectivityManager: ConnectivityManager? = null,
    private val onStatsUpdate: (uploadedBytes: Long, downloadedBytes: Long, uploadSpeed: Long, downloadSpeed: Long, isVpnBound: Boolean, hasActiveTraffic: Boolean) -> Unit = { _, _, _, _, _, _ -> },
    private val onError: (String) -> Unit = {}
) {

    private val running = AtomicBoolean(false)
    private val workerExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "KHA-TUN-Worker").apply { isDaemon = true }
    }
    private val dispatcher = workerExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var readerJob: Job? = null
    private var statsJob: Job? = null

    private val uploadedBytes = AtomicLong(0L)
    private val downloadedBytes = AtomicLong(0L)
    private val lastActivityMs = AtomicLong(0L)

    private val udpSessions = ConcurrentHashMap<SessionKey, UdpRelaySession>()
    private val tcpSessions = ConcurrentHashMap<SessionKey, TcpRelaySession>()

    private val outputLock = Any()
    private val tunOut = FileOutputStream(tunFd.fileDescriptor)

    fun start() {
        if (!running.compareAndSet(false, true)) return

        statsJob = scope.launch {
            var prevUp = 0L
            var prevDown = 0L
            while (isActive && running.get()) {
                delay(1000L)
                if (!running.get()) break
                val curUp = uploadedBytes.get()
                val curDown = downloadedBytes.get()
                val upSpeed = (curUp - prevUp).coerceAtLeast(0L)
                val downSpeed = (curDown - prevDown).coerceAtLeast(0L)
                prevUp = curUp
                prevDown = curDown
                val now = System.currentTimeMillis()
                val hasActiveTraffic = (tcpSessions.isNotEmpty() || udpSessions.isNotEmpty()) ||
                    (lastActivityMs.get() > 0L && now - lastActivityMs.get() < 15_000L)
                if (running.get()) {
                    onStatsUpdate(curUp, curDown, upSpeed, downSpeed, isVpnNetworkPresent(), hasActiveTraffic)
                }
                cleanupIdleSessions()
            }
        }

        readerJob = scope.launch {
            val buffer = ByteArray(MTU)
            try {
                FileInputStream(tunFd.fileDescriptor).use { input ->
                    while (isActive && running.get()) {
                        val length = input.read(buffer)
                        if (length <= 0) {
                            if (length < 0) break
                            continue
                        }
                        if (running.get()) {
                            handlePacket(buffer, length)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    onError(t.message ?: "TUN reader terminated")
                }
            } finally {
                stop()
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        statsJob?.cancel()
        readerJob?.cancel()
        udpSessions.values.forEach { it.close() }
        udpSessions.clear()
        tcpSessions.values.forEach { it.close() }
        tcpSessions.clear()
        try {
            tunFd.close()
        } catch (_: Throwable) {
        }
        scope.cancel()
        runCatching { workerExecutor.shutdownNow() }
    }

    private data class NetworkDiscovery(
        val activeIsTest: Boolean,
        val activeHasVpn: Boolean,
        val orderedNetworks: List<Network>,
        val hasAnyVpn: Boolean
    )

    @Suppress("DEPRECATION")
    @SuppressLint("WrongConstant")
    private fun discoverNonTestNetworks(): NetworkDiscovery {
        val cm = connectivityManager ?: return NetworkDiscovery(false, false, emptyList(), false)
        val transportTest = 7 // NetworkCapabilities.TRANSPORT_TEST
        return try {
            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            val activeIsTest = activeCaps?.hasTransport(transportTest) == true
            val activeHasVpn = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            var hasAnyVpn = activeHasVpn

            val ordered = LinkedHashSet<Network>()
            if (active != null && !activeIsTest && activeCaps != null) {
                if (activeHasVpn || activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    ordered.add(active)
                }
            }

            val all = cm.allNetworks
            // Prefer VPN tunnels first, then regular validated internet networks
            for (net in all) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(transportTest) && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    hasAnyVpn = true
                    ordered.add(net)
                }
            }
            for (net in all) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(transportTest) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ) {
                    ordered.add(net)
                }
            }
            NetworkDiscovery(activeIsTest, activeHasVpn, ordered.toList(), hasAnyVpn)
        } catch (_: Throwable) {
            NetworkDiscovery(false, false, emptyList(), false)
        }
    }

    fun isVpnNetworkPresent(): Boolean {
        if (discoverNonTestNetworks().hasAnyVpn) return true
        return try {
            java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces()).any { iface ->
                val n = iface.name.lowercase()
                iface.isUp && !iface.isLoopback && !n.startsWith("testtun") &&
                    (n.startsWith("tun") || n.startsWith("wg") || n.startsWith("ppp") || n.contains("vpn"))
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Resolves the upstream IPv4 DNS server from the active non-test network LinkProperties,
     * defaulting to Cloudflare/Google DNS if unavailable or local.
     */
    @SuppressLint("WrongConstant")
    private fun resolveUpstreamDnsAddresses(): List<InetAddress> {
        val candidates = ArrayList<InetAddress>(4)
        try {
            val cm = connectivityManager
            val nets = discoverNonTestNetworks().orderedNetworks
            for (net in nets) {
                val lp = cm?.getLinkProperties(net) ?: continue
                for (dns in lp.dnsServers) {
                    if (dns is Inet4Address && !dns.isLoopbackAddress && !isPrivateOrLocalIpv4(dns.address)) {
                        if (!candidates.contains(dns)) candidates.add(dns)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        runCatching { InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)) }.getOrNull()?.let {
            if (!candidates.contains(it)) candidates.add(it)
        }
        runCatching { InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)) }.getOrNull()?.let {
            if (!candidates.contains(it)) candidates.add(it)
        }
        return candidates
    }

    /**
     * Connects a DatagramSocket safely with explicit VPN Bound routing:
     * - If activeNetwork is already VPN, tries unbound socket first (inherits active VPN without EPERM)
     * - If activeNetwork is NOT VPN while a VPN exists, tries binding to VPN network first
     * - Always falls back cleanly across non-test networks and unbound socket.
     */
    private fun openConnectedUdpSocket(targetAddr: InetAddress, targetPort: Int): DatagramSocket {
        val discovery = discoverNonTestNetworks()
        val tryUnboundFirst = !discovery.activeIsTest && (discovery.activeHasVpn || !discovery.hasAnyVpn)
        var lastErr: Throwable? = null

        if (tryUnboundFirst) {
            try {
                val ds = DatagramSocket()
                ds.soTimeout = 25_000
                ds.connect(targetAddr, targetPort)
                return ds
            } catch (t: Throwable) {
                lastErr = t
            }
        }

        for (net in discovery.orderedNetworks) {
            val ds = DatagramSocket()
            try {
                ds.soTimeout = 25_000
                net.bindSocket(ds)
                ds.connect(targetAddr, targetPort)
                return ds
            } catch (t: Throwable) {
                lastErr = t
                runCatching { ds.close() }
            }
        }

        val fallback = DatagramSocket()
        return try {
            fallback.soTimeout = 25_000
            fallback.connect(targetAddr, targetPort)
            fallback
        } catch (t: Throwable) {
            runCatching { fallback.close() }
            throw lastErr ?: t
        }
    }

    /**
     * Connects a TCP Socket safely with explicit VPN Bound routing.
     */
    private fun openConnectedTcpSocket(targetAddr: InetAddress, targetPort: Int): Socket {
        val discovery = discoverNonTestNetworks()
        val tryUnboundFirst = !discovery.activeIsTest && (discovery.activeHasVpn || !discovery.hasAnyVpn)
        var lastErr: Throwable? = null
        val endpoint = InetSocketAddress(targetAddr, targetPort)

        if (tryUnboundFirst) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.soTimeout = 90_000
                s.connect(endpoint, 12_000)
                return s
            } catch (t: Throwable) {
                lastErr = t
                runCatching { s.close() }
            }
        }

        for (net in discovery.orderedNetworks) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.soTimeout = 90_000
                net.bindSocket(s)
                s.connect(endpoint, 12_000)
                return s
            } catch (t: Throwable) {
                lastErr = t
                runCatching { s.close() }
            }
        }

        val fallback = Socket()
        return try {
            fallback.tcpNoDelay = true
            fallback.soTimeout = 120_000
            fallback.connect(endpoint, 12_000)
            fallback
        } catch (t: Throwable) {
            runCatching { fallback.close() }
            throw (lastErr ?: t)
        }
    }

    private fun handlePacket(packet: ByteArray, length: Int) {
        val header = parseIpv4Header(packet, length) ?: return
        if (isNonRoutableDestination(header.dstIpBytes)) return

        when (header.protocol) {
            PROTO_UDP -> {
                if (handleUdp(packet, length, header)) {
                    uploadedBytes.addAndGet(length.toLong())
                    lastActivityMs.set(System.currentTimeMillis())
                }
            }
            PROTO_TCP -> {
                if (handleTcp(packet, length, header)) {
                    uploadedBytes.addAndGet(length.toLong())
                    lastActivityMs.set(System.currentTimeMillis())
                }
            }
        }
    }

    private fun handleUdp(packet: ByteArray, length: Int, ip: Ipv4Header): Boolean {
        val effectiveLen = minOf(length, ip.totalLength)
        val udpOffset = ip.ihl
        if (effectiveLen < udpOffset + 8) return false
        val srcPort = readUInt16(packet, udpOffset)
        val dstPort = readUInt16(packet, udpOffset + 2)
        val udpLen = readUInt16(packet, udpOffset + 4)
        val payloadOffset = udpOffset + 8
        val payloadLen = minOf(effectiveLen - payloadOffset, maxOf(0, udpLen - 8))
        if (payloadLen <= 0) return false

        val payload = packet.copyOfRange(payloadOffset, payloadOffset + payloadLen)
        val key = SessionKey(ip.srcIpInt, srcPort, ip.dstIpInt, dstPort, PROTO_UDP)
        if (!udpSessions.containsKey(key) && udpSessions.size >= MAX_UDP_SESSIONS) {
            evictOldestUdpSession()
        }
        val session = udpSessions.computeIfAbsent(key) {
            UdpRelaySession(key, ip.srcIpBytes, ip.dstIpBytes, srcPort, dstPort).also { it.start() }
        }
        session.enqueue(payload)
        return true
    }

    private fun handleTcp(packet: ByteArray, length: Int, ip: Ipv4Header): Boolean {
        val effectiveLen = minOf(length, ip.totalLength)
        val tcpOffset = ip.ihl
        if (effectiveLen < tcpOffset + 20) return false
        val srcPort = readUInt16(packet, tcpOffset)
        val dstPort = readUInt16(packet, tcpOffset + 2)
        val seq = readUInt32(packet, tcpOffset + 4)
        val dataOffsetBytes = ((packet[tcpOffset + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOffsetBytes < 20 || tcpOffset + dataOffsetBytes > effectiveLen) return false

        val flags = packet[tcpOffset + 13].toInt() and 0xFF
        val payloadOffset = tcpOffset + dataOffsetBytes
        val payloadLen = effectiveLen - payloadOffset

        val key = SessionKey(ip.srcIpInt, srcPort, ip.dstIpInt, dstPort, PROTO_TCP)
        val syn = (flags and TCP_FLAG_SYN) != 0
        val rst = (flags and TCP_FLAG_RST) != 0
        val fin = (flags and TCP_FLAG_FIN) != 0
        val ackFlag = (flags and TCP_FLAG_ACK) != 0

        if (rst) {
            tcpSessions.remove(key)?.close()
            return true
        }

        if (syn && !ackFlag) {
            val existing = tcpSessions[key]
            if (existing != null && !existing.isClosed()) {
                if (existing.matchesInitialClientSeq(seq) && !existing.isClientFinReceived()) {
                    existing.resendSynAckIfReady()
                    return true
                }
                tcpSessions.remove(key)?.close()
            }
            if (tcpSessions.size >= MAX_TCP_SESSIONS) {
                evictOldestTcpSession()
            }
            val session = TcpRelaySession(
                key = key,
                clientIp = ip.srcIpBytes,
                remoteIp = ip.dstIpBytes,
                clientPort = srcPort,
                remotePort = dstPort,
                initialClientSeq = seq
            )
            tcpSessions[key] = session
            session.connectAndStart()
            return true
        }

        val session = tcpSessions[key] ?: return false
        session.lastActiveMs = System.currentTimeMillis()
        if (payloadLen > 0 && ackFlag) {
            val payload = packet.copyOfRange(payloadOffset, payloadOffset + payloadLen)
            session.enqueueSegment(seq, payload, isFin = fin)
        } else if (fin) {
            session.enqueueSegment(seq, EMPTY_BYTES, isFin = true)
        }
        return true
    }

    private fun writeTunPacket(packet: ByteArray) {
        if (!running.get()) return
        try {
            synchronized(outputLock) {
                tunOut.write(packet)
            }
            downloadedBytes.addAndGet(packet.size.toLong())
        } catch (_: Throwable) {
        }
    }

    private fun cleanupIdleSessions() {
        val now = System.currentTimeMillis()
        udpSessions.entries.removeIf { entry ->
            val session = entry.value
            val idleLimit = if (session.isDnsSession()) 8_000L else 25_000L
            if (now - session.lastActiveMs > idleLimit || session.isClosed()) {
                session.close()
                true
            } else {
                false
            }
        }
        tcpSessions.entries.removeIf { entry ->
            if (now - entry.value.lastActiveMs > 90_000L || entry.value.isClosed()) {
                entry.value.close()
                true
            } else {
                false
            }
        }
    }

    private fun evictOldestUdpSession() {
        val oldest = udpSessions.entries.minByOrNull { it.value.lastActiveMs } ?: return
        udpSessions.remove(oldest.key)?.close()
    }

    private fun evictOldestTcpSession() {
        val oldest = tcpSessions.entries.minByOrNull { it.value.lastActiveMs } ?: return
        tcpSessions.remove(oldest.key)?.close()
    }

    private inner class UdpRelaySession(
        private val key: SessionKey,
        private val clientIp: ByteArray,
        private val remoteIp: ByteArray,
        private val clientPort: Int,
        private val remotePort: Int
    ) {
        @Volatile
        var lastActiveMs: Long = System.currentTimeMillis()
        private val closed = AtomicBoolean(false)
        private val replyCount = AtomicInteger(0)
        private val outQueue = Channel<ByteArray>(capacity = 256)
        private var socket: DatagramSocket? = null
        private var readJob: Job? = null
        private var writeJob: Job? = null

        fun isClosed(): Boolean = closed.get()
        fun isDnsSession(): Boolean = remotePort == 53

        fun start() {
            writeJob = scope.launch {
                try {
                    val actualTargetIp = if (remotePort == 53 && isPrivateOrLocalIpv4(remoteIp)) {
                        resolveUpstreamDnsAddresses().firstOrNull()
                            ?: InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
                    } else {
                        InetAddress.getByAddress(remoteIp)
                    }

                    val ds = runCatching { openConnectedUdpSocket(actualTargetIp, remotePort) }.getOrNull()
                    if (ds != null) {
                        socket = ds
                        readJob = scope.launch {
                            val rxBuf = ByteArray(MTU)
                            val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
                            try {
                                while (isActive && running.get() && !closed.get()) {
                                    rxPacket.length = rxBuf.size
                                    ds.receive(rxPacket)
                                    val n = rxPacket.length
                                    if (n > 0) {
                                        replyCount.incrementAndGet()
                                        lastActiveMs = System.currentTimeMillis()
                                        val payload = rxBuf.copyOf(n)
                                        val responsePacket = buildIpv4UdpPacket(
                                            srcIp = remoteIp,
                                            dstIp = clientIp,
                                            srcPort = remotePort,
                                            dstPort = clientPort,
                                            payload = payload
                                        )
                                        writeTunPacket(responsePacket)
                                    }
                                }
                            } catch (_: Throwable) {
                            } finally {
                                udpSessions.remove(key)
                                close()
                            }
                        }
                    }

                    for (payload in outQueue) {
                        if (closed.get() || !running.get()) break
                        lastActiveMs = System.currentTimeMillis()
                        if (ds != null) {
                            val genBeforeSend = replyCount.get()
                            try {
                                ds.send(DatagramPacket(payload, payload.size))
                            } catch (_: Throwable) {
                                if (remotePort == 53) {
                                    fallbackDnsOverTcp(payload)
                                    continue
                                }
                            }
                            if (remotePort == 53) {
                                scope.launch {
                                    delay(900L)
                                    if (!closed.get() && replyCount.get() == genBeforeSend && running.get()) {
                                        fallbackDnsOverTcp(payload)
                                    }
                                }
                            }
                        } else if (remotePort == 53) {
                            fallbackDnsOverTcp(payload)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    udpSessions.remove(key)
                    close()
                }
            }
        }

        private fun fallbackDnsOverTcp(dnsQuery: ByteArray) {
            if (dnsQuery.size < 12 || closed.get() || !running.get()) return
            val dnsServers = buildList {
                if (!isPrivateOrLocalIpv4(remoteIp)) {
                    runCatching { InetAddress.getByAddress(remoteIp) }.getOrNull()?.let { add(it) }
                }
                addAll(resolveUpstreamDnsAddresses())
            }.distinctBy { it.hostAddress }

            val tcpFramed = wrapTcpDnsPayload(dnsQuery)
            for (server in dnsServers) {
                var tcpSocket: Socket? = null
                try {
                    tcpSocket = openConnectedTcpSocket(server, 53)
                    tcpSocket.soTimeout = 4000
                    val out = tcpSocket.getOutputStream()
                    out.write(tcpFramed)
                    out.flush()

                    val input = DataInputStream(tcpSocket.getInputStream())
                    val respLen = input.readUnsignedShort()
                    if (respLen in 12..4096) {
                        val respPayload = ByteArray(respLen)
                        input.readFully(respPayload)
                        replyCount.incrementAndGet()
                        lastActiveMs = System.currentTimeMillis()
                        val responsePacket = buildIpv4UdpPacket(
                            srcIp = remoteIp,
                            dstIp = clientIp,
                            srcPort = 53,
                            dstPort = clientPort,
                            payload = respPayload
                        )
                        writeTunPacket(responsePacket)
                        return
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { tcpSocket?.close() }
                }
            }
        }

        fun enqueue(payload: ByteArray) {
            if (closed.get()) return
            lastActiveMs = System.currentTimeMillis()
            outQueue.trySend(payload)
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            outQueue.close()
            readJob?.cancel()
            writeJob?.cancel()
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
            socket = null
        }
    }

    private data class TcpSegment(
        val seq: Long,
        val payload: ByteArray,
        val isFin: Boolean
    )

    private inner class TcpRelaySession(
        private val key: SessionKey,
        private val clientIp: ByteArray,
        private val remoteIp: ByteArray,
        private val clientPort: Int,
        private val remotePort: Int,
        initialClientSeq: Long
    ) {
        @Volatile
        var lastActiveMs: Long = System.currentTimeMillis()
        private val closed = AtomicBoolean(false)
        private val synAckSent = AtomicBoolean(false)
        private val uploadQueue = Channel<TcpSegment>(capacity = 2048)
        private val outOfOrderSegments = TreeMap<Int, TcpSegment>()
        private var socket: Socket? = null
        private var readJob: Job? = null
        private var writeJob: Job? = null

        private val initialClientSeqStart: Long = initialClientSeq
        private val initialServerSeq: Long = (System.nanoTime() and 0x7FFFFFFFL)
        private var serverSeq: Long = initialServerSeq
        private val initialExpectedClientSeq: Long = (initialClientSeq + 1L) and 0xFFFFFFFFL
        private var clientExpectedSeq: Long = initialExpectedClientSeq
        @Volatile
        private var clientFinHandled = false

        fun isClosed(): Boolean = closed.get()
        fun matchesInitialClientSeq(seq: Long): Boolean = seq == initialClientSeqStart
        fun isClientFinReceived(): Boolean = clientFinHandled

        fun resendSynAckIfReady() {
            if (closed.get() || !synAckSent.get()) return
            synchronized(this) {
                val synAck = buildIpv4TcpPacket(
                    srcIp = remoteIp,
                    dstIp = clientIp,
                    srcPort = remotePort,
                    dstPort = clientPort,
                    seq = initialServerSeq,
                    ack = initialExpectedClientSeq,
                    flags = TCP_FLAG_SYN or TCP_FLAG_ACK,
                    payload = EMPTY_BYTES,
                    includeMss = true
                )
                writeTunPacket(synAck)
            }
        }

        fun connectAndStart() {
            readJob = scope.launch {
                try {
                    val targetInet = if (remotePort == 53 && isPrivateOrLocalIpv4(remoteIp)) {
                        resolveUpstreamDnsAddresses().firstOrNull()
                            ?: InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
                    } else {
                        InetAddress.getByAddress(remoteIp)
                    }
                    val s = openConnectedTcpSocket(targetInet, remotePort)
                    socket = s

                    // Reply SYN+ACK with MSS=1460 to client
                    synchronized(this@TcpRelaySession) {
                        val synAck = buildIpv4TcpPacket(
                            srcIp = remoteIp,
                            dstIp = clientIp,
                            srcPort = remotePort,
                            dstPort = clientPort,
                            seq = serverSeq,
                            ack = clientExpectedSeq,
                            flags = TCP_FLAG_SYN or TCP_FLAG_ACK,
                            payload = EMPTY_BYTES,
                            includeMss = true
                        )
                        serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL
                        synAckSent.set(true)
                        writeTunPacket(synAck)
                    }

                    writeJob = scope.launch {
                        val outStream = s.getOutputStream()
                        try {
                            for (segment in uploadQueue) {
                                if (closed.get() || !running.get()) break
                                lastActiveMs = System.currentTimeMillis()
                                processUploadSegment(segment, outStream, s)
                            }
                        } catch (_: Throwable) {
                            sendRst()
                            tcpSessions.remove(key)
                            close()
                        }
                    }

                    val inStream = s.getInputStream()
                    val readBuf = ByteArray(1360)
                    while (isActive && running.get() && !closed.get()) {
                        val read = try {
                            inStream.read(readBuf)
                        } catch (_: IOException) {
                            -1
                        }
                        if (read < 0) {
                            sendFin()
                            break
                        }
                        if (read > 0) {
                            lastActiveMs = System.currentTimeMillis()
                            val chunk = readBuf.copyOf(read)
                            synchronized(this@TcpRelaySession) {
                                val dataPkt = buildIpv4TcpPacket(
                                    srcIp = remoteIp,
                                    dstIp = clientIp,
                                    srcPort = remotePort,
                                    dstPort = clientPort,
                                    seq = serverSeq,
                                    ack = clientExpectedSeq,
                                    flags = TCP_FLAG_PSH or TCP_FLAG_ACK,
                                    payload = chunk
                                )
                                serverSeq = (serverSeq + chunk.size.toLong()) and 0xFFFFFFFFL
                                writeTunPacket(dataPkt)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    sendRst()
                } finally {
                    tcpSessions.remove(key)
                    close()
                }
            }
        }

        fun enqueueSegment(seq: Long, payload: ByteArray, isFin: Boolean) {
            if (closed.get()) return
            lastActiveMs = System.currentTimeMillis()
            uploadQueue.trySend(TcpSegment(seq, payload, isFin))
        }

        private fun processUploadSegment(
            initial: TcpSegment,
            outStream: java.io.OutputStream,
            s: Socket
        ) {
            var current: TcpSegment? = initial
            var ackNeeded = false

            while (current != null && !closed.get() && running.get()) {
                val seg = current
                current = null
                val len = seg.payload.size
                val expected = synchronized(this) { clientExpectedSeq }
                val delta = seqDiff(seg.seq, expected)

                if (delta > 0) {
                    // Out-of-order future segment: buffer up to 64 segments until missing gap arrives
                    if (outOfOrderSegments.size < 64) {
                        val relKey = seqDiff(seg.seq, initialExpectedClientSeq)
                        outOfOrderSegments[relKey] = seg
                    }
                    ackNeeded = true
                    break
                }

                if (len > 0) {
                    if (delta == 0) {
                        outStream.write(seg.payload)
                        synchronized(this) {
                            clientExpectedSeq = (clientExpectedSeq + len.toLong()) and 0xFFFFFFFFL
                        }
                        ackNeeded = true
                    } else if (delta < 0 && -delta < len) {
                        val overlap = -delta
                        outStream.write(seg.payload, overlap, len - overlap)
                        synchronized(this) {
                            clientExpectedSeq = (clientExpectedSeq + (len - overlap).toLong()) and 0xFFFFFFFFL
                        }
                        ackNeeded = true
                    } else {
                        ackNeeded = true
                    }
                }

                if (seg.isFin) {
                    val finEndSeq = (seg.seq + len.toLong()) and 0xFFFFFFFFL
                    synchronized(this) {
                        if (!clientFinHandled && seqDiff(finEndSeq, clientExpectedSeq) >= 0) {
                            clientFinHandled = true
                            clientExpectedSeq = (finEndSeq + 1L) and 0xFFFFFFFFL
                            ackNeeded = true
                        }
                    }
                    runCatching { outStream.flush() }
                    runCatching { s.shutdownOutput() }
                }

                // Drain buffered out-of-order segments that are now contiguous or overlapping
                if (outOfOrderSegments.isNotEmpty()) {
                    val nextRelExpected = synchronized(this) { seqDiff(clientExpectedSeq, initialExpectedClientSeq) }
                    val iter = outOfOrderSegments.entries.iterator()
                    while (iter.hasNext()) {
                        val entry = iter.next()
                        val entryDelta = seqDiff(entry.value.seq, synchronized(this) { clientExpectedSeq })
                        if (entryDelta <= 0) {
                            current = entry.value
                            iter.remove()
                            break
                        } else if (entry.key <= nextRelExpected) {
                            current = entry.value
                            iter.remove()
                            break
                        } else {
                            break
                        }
                    }
                }
            }

            if (ackNeeded) {
                runCatching { outStream.flush() }
                synchronized(this) { sendAckLocked() }
            }
        }

        private fun sendAckLocked() {
            val ackPkt = buildIpv4TcpPacket(
                srcIp = remoteIp,
                dstIp = clientIp,
                srcPort = remotePort,
                dstPort = clientPort,
                seq = serverSeq,
                ack = clientExpectedSeq,
                flags = TCP_FLAG_ACK,
                payload = EMPTY_BYTES
            )
            writeTunPacket(ackPkt)
        }

        private fun sendFin() {
            if (closed.get()) return
            synchronized(this) {
                val finPkt = buildIpv4TcpPacket(
                    srcIp = remoteIp,
                    dstIp = clientIp,
                    srcPort = remotePort,
                    dstPort = clientPort,
                    seq = serverSeq,
                    ack = clientExpectedSeq,
                    flags = TCP_FLAG_FIN or TCP_FLAG_ACK,
                    payload = EMPTY_BYTES
                )
                serverSeq = (serverSeq + 1L) and 0xFFFFFFFFL
                writeTunPacket(finPkt)
            }
        }

        private fun sendRst() {
            if (closed.get()) return
            synchronized(this) {
                val rstPkt = buildIpv4TcpPacket(
                    srcIp = remoteIp,
                    dstIp = clientIp,
                    srcPort = remotePort,
                    dstPort = clientPort,
                    seq = serverSeq,
                    ack = clientExpectedSeq,
                    flags = TCP_FLAG_RST or TCP_FLAG_ACK,
                    payload = EMPTY_BYTES
                )
                writeTunPacket(rstPkt)
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            uploadQueue.close()
            writeJob?.cancel()
            readJob?.cancel()
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
            socket = null
        }
    }

    data class SessionKey(
        val srcIp: Int,
        val srcPort: Int,
        val dstIp: Int,
        val dstPort: Int,
        val protocol: Int
    )

    data class Ipv4Header(
        val ihl: Int,
        val totalLength: Int,
        val protocol: Int,
        val srcIpInt: Int,
        val dstIpInt: Int,
        val srcIpBytes: ByteArray,
        val dstIpBytes: ByteArray
    )

    companion object {
        const val MTU = 1500
        const val MAX_UDP_SESSIONS = 160
        const val MAX_TCP_SESSIONS = 224
        const val PROTO_TCP = 6
        const val PROTO_UDP = 17
        const val TCP_FLAG_FIN = 0x01
        const val TCP_FLAG_SYN = 0x02
        const val TCP_FLAG_RST = 0x04
        const val TCP_FLAG_PSH = 0x08
        const val TCP_FLAG_ACK = 0x10
        private val EMPTY_BYTES = ByteArray(0)

        fun seqDiff(a: Long, b: Long): Int = ((a - b) and 0xFFFFFFFFL).toInt()

        fun isPrivateOrLocalIpv4(ip: ByteArray): Boolean {
            if (ip.size != 4) return false
            val b0 = ip[0].toInt() and 0xFF
            val b1 = ip[1].toInt() and 0xFF
            return when {
                b0 == 10 -> true // 10.0.0.0/8 (includes 10.250.0.1)
                b0 == 127 -> true // 127.0.0.0/8 loopback
                b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12
                b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 (includes 192.168.43.1, 192.168.49.1)
                b0 == 169 && b1 == 254 -> true // link-local
                else -> false
            }
        }

        fun isNonRoutableDestination(ip: ByteArray): Boolean {
            if (ip.size != 4) return true
            val b0 = ip[0].toInt() and 0xFF
            val b3 = ip[3].toInt() and 0xFF
            return when {
                b0 == 0 -> true
                b0 == 127 -> true
                b0 >= 224 -> true // Multicast (224..239) & broadcast/reserved (240..255)
                b0 == 10 && (ip[1].toInt() and 0xFF) == 250 && b3 == 255 -> true // TUN subnet broadcast
                else -> false
            }
        }

        fun wrapTcpDnsPayload(dnsQuery: ByteArray): ByteArray {
            val out = ByteArray(dnsQuery.size + 2)
            out[0] = ((dnsQuery.size ushr 8) and 0xFF).toByte()
            out[1] = (dnsQuery.size and 0xFF).toByte()
            System.arraycopy(dnsQuery, 0, out, 2, dnsQuery.size)
            return out
        }

        fun parseIpv4Header(packet: ByteArray, length: Int): Ipv4Header? {
            if (length < 20) return null
            val version = (packet[0].toInt() ushr 4) and 0x0F
            if (version != 4) return null
            val ihl = (packet[0].toInt() and 0x0F) * 4
            if (ihl < 20 || ihl > length) return null
            val totalLen = readUInt16(packet, 2)
            if (totalLen < ihl || totalLen > length) return null
            val protocol = packet[9].toInt() and 0xFF
            val srcBytes = packet.copyOfRange(12, 16)
            val dstBytes = packet.copyOfRange(16, 20)
            val srcInt = ((srcBytes[0].toInt() and 0xFF) shl 24) or
                ((srcBytes[1].toInt() and 0xFF) shl 16) or
                ((srcBytes[2].toInt() and 0xFF) shl 8) or
                (srcBytes[3].toInt() and 0xFF)
            val dstInt = ((dstBytes[0].toInt() and 0xFF) shl 24) or
                ((dstBytes[1].toInt() and 0xFF) shl 16) or
                ((dstBytes[2].toInt() and 0xFF) shl 8) or
                (dstBytes[3].toInt() and 0xFF)
            return Ipv4Header(ihl, totalLen, protocol, srcInt, dstInt, srcBytes, dstBytes)
        }

        fun buildIpv4UdpPacket(
            srcIp: ByteArray,
            dstIp: ByteArray,
            srcPort: Int,
            dstPort: Int,
            payload: ByteArray
        ): ByteArray {
            val udpLen = 8 + payload.size
            val totalLen = 20 + udpLen
            val pkt = ByteArray(totalLen)

            // IPv4 Header
            pkt[0] = 0x45.toByte()
            pkt[1] = 0
            writeUInt16(pkt, 2, totalLen)
            writeUInt16(pkt, 4, 0)
            writeUInt16(pkt, 6, 0x4000)
            pkt[8] = 64.toByte()
            pkt[9] = PROTO_UDP.toByte()
            System.arraycopy(srcIp, 0, pkt, 12, 4)
            System.arraycopy(dstIp, 0, pkt, 16, 4)
            writeUInt16(pkt, 10, ipv4HeaderChecksum(pkt, 0, 20))

            // UDP Header
            writeUInt16(pkt, 20, srcPort)
            writeUInt16(pkt, 22, dstPort)
            writeUInt16(pkt, 24, udpLen)
            System.arraycopy(payload, 0, pkt, 28, payload.size)
            val udpSum = transportChecksum(srcIp, dstIp, PROTO_UDP, pkt, 20, udpLen)
            writeUInt16(pkt, 26, if (udpSum == 0) 0xFFFF else udpSum)
            return pkt
        }

        fun buildIpv4TcpPacket(
            srcIp: ByteArray,
            dstIp: ByteArray,
            srcPort: Int,
            dstPort: Int,
            seq: Long,
            ack: Long,
            flags: Int,
            payload: ByteArray,
            includeMss: Boolean = false
        ): ByteArray {
            val headerBytes = if (includeMss) 24 else 20
            val tcpLen = headerBytes + payload.size
            val totalLen = 20 + tcpLen
            val pkt = ByteArray(totalLen)

            // IPv4 Header
            pkt[0] = 0x45.toByte()
            writeUInt16(pkt, 2, totalLen)
            writeUInt16(pkt, 6, 0x4000)
            pkt[8] = 64.toByte()
            pkt[9] = PROTO_TCP.toByte()
            System.arraycopy(srcIp, 0, pkt, 12, 4)
            System.arraycopy(dstIp, 0, pkt, 16, 4)
            writeUInt16(pkt, 10, ipv4HeaderChecksum(pkt, 0, 20))

            // TCP Header
            writeUInt16(pkt, 20, srcPort)
            writeUInt16(pkt, 22, dstPort)
            writeUInt32(pkt, 24, seq)
            writeUInt32(pkt, 28, ack)
            pkt[32] = (((headerBytes / 4) shl 4) and 0xF0).toByte()
            pkt[33] = (flags and 0xFF).toByte()
            writeUInt16(pkt, 34, 65535)
            if (includeMss) {
                // Option: MSS = 1360 (0x02, 0x04, 0x05, 0x50) for safe VPN/Hotspot headroom
                pkt[40] = 0x02.toByte()
                pkt[41] = 0x04.toByte()
                writeUInt16(pkt, 42, 1360)
            }
            if (payload.isNotEmpty()) {
                System.arraycopy(payload, 0, pkt, 20 + headerBytes, payload.size)
            }
            val tcpSum = transportChecksum(srcIp, dstIp, PROTO_TCP, pkt, 20, tcpLen)
            writeUInt16(pkt, 36, tcpSum)
            return pkt
        }

        fun ipv4HeaderChecksum(buf: ByteArray, offset: Int, len: Int): Int {
            var sum = 0L
            var i = offset
            val end = offset + len
            while (i + 1 < end) {
                if (i != offset + 10) {
                    sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
                }
                i += 2
            }
            while (sum ushr 16 != 0L) {
                sum = (sum and 0xFFFFL) + (sum ushr 16)
            }
            return sum.inv().toInt() and 0xFFFF
        }

        fun transportChecksum(
            srcIp: ByteArray,
            dstIp: ByteArray,
            protocol: Int,
            buf: ByteArray,
            segmentOffset: Int,
            segmentLen: Int
        ): Int {
            var sum = 0L
            sum += ((srcIp[0].toInt() and 0xFF) shl 8) or (srcIp[1].toInt() and 0xFF)
            sum += ((srcIp[2].toInt() and 0xFF) shl 8) or (srcIp[3].toInt() and 0xFF)
            sum += ((dstIp[0].toInt() and 0xFF) shl 8) or (dstIp[1].toInt() and 0xFF)
            sum += ((dstIp[2].toInt() and 0xFF) shl 8) or (dstIp[3].toInt() and 0xFF)
            sum += (protocol and 0xFF).toLong()
            sum += segmentLen.toLong()

            var i = segmentOffset
            val end = segmentOffset + segmentLen
            while (i + 1 < end) {
                sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
                i += 2
            }
            if (i < end) {
                sum += ((buf[i].toInt() and 0xFF) shl 8)
            }
            while (sum ushr 16 != 0L) {
                sum = (sum and 0xFFFFL) + (sum ushr 16)
            }
            return sum.inv().toInt() and 0xFFFF
        }

        fun readUInt16(buf: ByteArray, offset: Int): Int {
            return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
        }

        fun readUInt32(buf: ByteArray, offset: Int): Long {
            return ((buf[offset].toLong() and 0xFFL) shl 24) or
                ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
                ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
                (buf[offset + 3].toLong() and 0xFFL)
        }

        private fun writeUInt16(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 1] = (value and 0xFF).toByte()
        }

        private fun writeUInt32(buf: ByteArray, offset: Int, value: Long) {
            buf[offset] = ((value ushr 24) and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
            buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 3] = (value and 0xFF).toByte()
        }
    }
}
