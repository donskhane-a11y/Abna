package com.example.proxy

import android.annotation.SuppressLint
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Base64
import com.example.model.ConnectedClient
import com.example.model.ProxyConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class VpnProxyServer(
    private val config: ProxyConfig,
    private val connectivityManager: ConnectivityManager? = null,
    private val onStatsUpdate: (activeConnections: Int, uploadSpeed: Long, downloadSpeed: Long, totalUp: Long, totalDown: Long) -> Unit,
    private val onClientUpdate: (List<ConnectedClient>) -> Unit,
    private val onServerError: (String) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var speedMeterJob: Job? = null

    private val executor = Executors.newCachedThreadPool()
    private val proxyDispatcher = executor.asCoroutineDispatcher()
    private val serverScope = CoroutineScope(SupervisorJob() + proxyDispatcher)

    private val activeConnectionsCounter = AtomicInteger(0)
    private val totalUploadedBytes = AtomicLong(0)
    private val totalDownloadedBytes = AtomicLong(0)
    private val windowUploadedBytes = AtomicLong(0)
    private val windowDownloadedBytes = AtomicLong(0)

    private val connectedClients = ConcurrentHashMap<String, ConnectedClient>()
    private val blockedIps = ConcurrentHashMap.newKeySet<String>()
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var isRunning = false

    private data class ParsedHead(
        val headerText: String,
        val leftover: ByteArray
    )

    /**
     * Binds the listening socket synchronously (with short BindException retries) and starts the accept loop.
     * Returns Result.success(Unit) only after the port is actively bound and listening.
     */
    fun startAndBind(bindHost: String = "0.0.0.0", port: Int = config.port): Result<Unit> {
        if (isRunning && serverSocket?.isClosed == false) {
            return Result.success(Unit)
        }

        var boundSocket: ServerSocket? = null
        var lastBindError: Exception? = null

        for (attempt in 0 until 4) {
            try {
                val candidate = ServerSocket()
                candidate.reuseAddress = true
                candidate.receiveBufferSize = 65536
                candidate.bind(InetSocketAddress(bindHost, port), 256)
                boundSocket = candidate
                break
            } catch (e: BindException) {
                lastBindError = e
                try {
                    Thread.sleep(180)
                } catch (_: InterruptedException) {
                    break
                }
            } catch (e: Exception) {
                lastBindError = e
                break
            }
        }

        val socket = boundSocket ?: run {
            val msg = lastBindError?.localizedMessage ?: "Failed to bind proxy port $port"
            onServerError(msg)
            return Result.failure(lastBindError ?: IOException(msg))
        }

        serverSocket = socket
        isRunning = true
        startSpeedMeter()

        serverJob = serverScope.launch {
            try {
                while (isActive && isRunning && !socket.isClosed) {
                    try {
                        val clientSocket = socket.accept()
                        handleIncomingConnection(clientSocket)
                    } catch (_: Throwable) {
                        if (!isRunning || socket.isClosed) break
                        delay(40)
                    }
                }
            } catch (t: Throwable) {
                if (isRunning) {
                    onServerError(t.localizedMessage ?: "Proxy accept loop interrupted")
                    stop()
                }
            }
        }

        return Result.success(Unit)
    }

    fun start(bindHost: String = "0.0.0.0", port: Int = config.port) {
        serverScope.launch {
            startAndBind(bindHost, port)
        }
    }

    fun stop() {
        isRunning = false
        speedMeterJob?.cancel()
        serverJob?.cancel()

        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        for (s in activeSockets) {
            try {
                s.close()
            } catch (_: Exception) {}
        }
        activeSockets.clear()

        try {
            serverScope.cancel()
        } catch (_: Exception) {}
        try {
            executor.shutdownNow()
        } catch (_: Exception) {}

        activeConnectionsCounter.set(0)
        onStatsUpdate(0, 0, 0, totalUploadedBytes.get(), totalDownloadedBytes.get())
    }

    fun setBlocked(ip: String, blocked: Boolean) {
        if (blocked) {
            blockedIps.add(ip)
        } else {
            blockedIps.remove(ip)
        }
        val existing = connectedClients[ip]
        if (existing != null) {
            connectedClients[ip] = existing.copy(isBlocked = blocked)
            onClientUpdate(connectedClients.values.toList())
        }
    }

    private fun handleIncomingConnection(clientSocket: Socket) {
        activeSockets.add(clientSocket)
        serverScope.launch {
            val clientIp = clientSocket.inetAddress?.hostAddress ?: "Unknown"

            if (blockedIps.contains(clientIp)) {
                closeQuietly(clientSocket)
                return@launch
            }

            val client = connectedClients.getOrPut(clientIp) {
                ConnectedClient(
                    id = clientIp,
                    ipAddress = clientIp,
                    hostname = resolveHostName(clientSocket.inetAddress)
                )
            }
            connectedClients[clientIp] = client.copy(lastActivityMillis = System.currentTimeMillis())
            onClientUpdate(connectedClients.values.toList())

            activeConnectionsCounter.incrementAndGet()

            try {
                clientSocket.soTimeout = 15000
                clientSocket.tcpNoDelay = true
                clientSocket.keepAlive = true
                clientSocket.receiveBufferSize = 65536
                clientSocket.sendBufferSize = 65536

                val clientIn = clientSocket.getInputStream()
                val clientOut = clientSocket.getOutputStream()

                val parsedHead = readHttpHead(clientIn)
                val requestHeader = parsedHead.headerText
                if (requestHeader.isEmpty()) {
                    closeQuietly(clientSocket)
                    return@launch
                }

                val lines = requestHeader.split("\r\n", "\n")
                val requestLine = lines.firstOrNull()?.trim().orEmpty()

                // Verify Proxy Authentication if enabled
                if (config.requireAuth) {
                    val authHeader = lines.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                    val isAuthValid = verifyAuth(authHeader, config.authPin)
                    if (!isAuthValid) {
                        val authRequiredResponse = "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                            "Proxy-Authenticate: Basic realm=\"VPNShare\"\r\n" +
                            "Content-Length: 32\r\n" +
                            "Connection: close\r\n\r\n" +
                            "Proxy Authentication Required\r\n"
                        clientOut.write(authRequiredResponse.toByteArray())
                        clientOut.flush()
                        closeQuietly(clientSocket)
                        return@launch
                    }
                }

                // Handle PAC Auto-Configuration Script
                if (config.servePacFile && requestLine.startsWith("GET /proxy.pac", ignoreCase = true)) {
                    val hostPort = "${clientSocket.localAddress.hostAddress}:${config.port}"
                    val pacScript = """
                        function FindProxyForURL(url, host) {
                            return "PROXY $hostPort; DIRECT";
                        }
                    """.trimIndent()
                    val response = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/x-ns-proxy-autoconfig\r\n" +
                        "Content-Length: ${pacScript.toByteArray().size}\r\n" +
                        "Connection: close\r\n\r\n" +
                        pacScript
                    clientOut.write(response.toByteArray())
                    clientOut.flush()
                    closeQuietly(clientSocket)
                    return@launch
                }

                // Handle Status / Welcome Page when browsing directly to http://192.168.49.1:8282
                if (requestLine.startsWith("GET / ", ignoreCase = true) ||
                    requestLine.startsWith("GET /status", ignoreCase = true)
                ) {
                    val html = """
                        <!DOCTYPE html>
                        <html>
                        <head><title>KHA-PRO Gateway</title><meta charset='utf-8'></head>
                        <body style='font-family:sans-serif;background:#0F172A;color:#00E5FF;text-align:center;padding:40px;'>
                            <h1>KHA-PRO Gateway Active</h1>
                            <p style='color:#A7F3D0;'>Your device is connected securely via the shared Wi-Fi proxy!</p>
                            <p style='color:#94A3B8;'>Proxy Host: ${clientSocket.localAddress.hostAddress} | Port: ${config.port}</p>
                        </body>
                        </html>
                    """.trimIndent()
                    val response = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${html.toByteArray().size}\r\n" +
                        "Connection: close\r\n\r\n" +
                        html
                    clientOut.write(response.toByteArray())
                    clientOut.flush()
                    closeQuietly(clientSocket)
                    return@launch
                }

                // Handle HTTPS CONNECT tunnel
                if (requestLine.startsWith("CONNECT ", ignoreCase = true)) {
                    val parts = requestLine.split(Regex("\\s+"))
                    if (parts.size >= 2) {
                        val (targetHost, targetPort) = parseHostPort(parts[1], 443)
                        if (targetHost.isBlank()) {
                            sendErrorResponse(clientOut, "400 Bad Request")
                            closeQuietly(clientSocket)
                            return@launch
                        }

                        val remoteSocket = try {
                            connectToTarget(targetHost, targetPort)
                        } catch (_: Exception) {
                            sendErrorResponse(clientOut, "502 Bad Gateway")
                            closeQuietly(clientSocket)
                            return@launch
                        }
                        activeSockets.add(remoteSocket)

                        // Disable idle read timeout while active tunnel is alive
                        clientSocket.soTimeout = 0
                        remoteSocket.soTimeout = 0

                        val okResponse = "HTTP/1.1 200 Connection Established\r\n" +
                            "Proxy-Agent: KHA-PRO/1.0\r\n\r\n"
                        clientOut.write(okResponse.toByteArray())
                        clientOut.flush()

                        if (parsedHead.leftover.isNotEmpty()) {
                            remoteSocket.getOutputStream().write(parsedHead.leftover)
                            remoteSocket.getOutputStream().flush()
                        }

                        pipeBiDirectional(
                            clientSocket = clientSocket,
                            remoteSocket = remoteSocket,
                            clientIp = clientIp,
                            closeClientOnRemoteEof = false
                        )
                    } else {
                        sendErrorResponse(clientOut, "400 Bad Request")
                        closeQuietly(clientSocket)
                    }
                } else {
                    // Regular HTTP request (GET, POST, PUT, HEAD, etc.)
                    handleRegularHttpRequest(requestLine, lines, parsedHead.leftover, clientSocket, clientIp)
                }
            } catch (_: Throwable) {
                closeQuietly(clientSocket)
            } finally {
                activeSockets.remove(clientSocket)
                activeConnectionsCounter.decrementAndGet()
            }
        }
    }

    private suspend fun handleRegularHttpRequest(
        requestLine: String,
        headers: List<String>,
        leftoverBody: ByteArray,
        clientSocket: Socket,
        clientIp: String
    ) {
        val clientOut = clientSocket.getOutputStream()
        val parts = requestLine.split(Regex("\\s+"))
        if (parts.size < 2) {
            sendErrorResponse(clientOut, "400 Bad Request")
            closeQuietly(clientSocket)
            return
        }

        val urlStr = parts[1]
        val targetHost: String
        val targetPort: Int
        val path: String

        if (urlStr.startsWith("http://", ignoreCase = true)) {
            val withoutProto = urlStr.substring(7)
            val slashIdx = withoutProto.indexOf('/')
            val hostPortStr = if (slashIdx != -1) withoutProto.substring(0, slashIdx) else withoutProto
            path = if (slashIdx != -1) withoutProto.substring(slashIdx) else "/"

            val parsed = parseHostPort(hostPortStr, 80)
            targetHost = parsed.first
            targetPort = parsed.second
        } else {
            val hostHeader = headers.firstOrNull { it.startsWith("Host:", ignoreCase = true) }
            val hostPortStr = hostHeader?.substring(5)?.trim().orEmpty()
            val parsed = parseHostPort(hostPortStr, 80)
            targetHost = parsed.first
            targetPort = parsed.second
            path = urlStr
        }

        if (targetHost.isBlank()) {
            sendErrorResponse(clientOut, "400 Bad Request")
            closeQuietly(clientSocket)
            return
        }

        val remoteSocket = try {
            connectToTarget(targetHost, targetPort)
        } catch (_: Exception) {
            sendErrorResponse(clientOut, "502 Bad Gateway")
            closeQuietly(clientSocket)
            return
        }
        activeSockets.add(remoteSocket)

        clientSocket.soTimeout = 0
        remoteSocket.soTimeout = 0

        val remoteOut = remoteSocket.getOutputStream()
        val httpVersion = if (parts.size > 2) parts[2] else "HTTP/1.1"
        val newRequestLine = "${parts[0]} $path $httpVersion\r\n"
        remoteOut.write(newRequestLine.toByteArray())

        for (h in headers.drop(1)) {
            if (h.isBlank()) continue
            if (!h.startsWith("Proxy-", ignoreCase = true) &&
                !h.startsWith("Connection:", ignoreCase = true)
            ) {
                remoteOut.write("$h\r\n".toByteArray())
            }
        }
        remoteOut.write("Connection: close\r\n\r\n".toByteArray())
        if (leftoverBody.isNotEmpty()) {
            remoteOut.write(leftoverBody)
        }
        remoteOut.flush()

        pipeBiDirectional(
            clientSocket = clientSocket,
            remoteSocket = remoteSocket,
            clientIp = clientIp,
            closeClientOnRemoteEof = true
        )
    }

    /**
     * Resolves targetHost via the active VPN/Internet network when available and connects preferring IPv4
     * so dead IPv6 routes do not stall clients behind mobile VPNs.
     * Uses an unbound Socket first when activeNetwork is not TRANSPORT_TEST so connections inherit
     * the host VPN tunnel cleanly without triggering EPERM on protected third-party VPN networks.
     */
    private fun connectToTarget(targetHost: String, targetPort: Int): Socket {
        val (activeIsTest, networks) = discoverNonTestNetworks()
        val rawAddresses = try {
            if (!activeIsTest) {
                runCatching { InetAddress.getAllByName(targetHost) }.getOrNull()
                    ?: networks.firstNotNullOfOrNull { net ->
                        runCatching { net.getAllByName(targetHost) }.getOrNull()
                    }
                    ?: InetAddress.getAllByName(targetHost)
            } else {
                networks.firstNotNullOfOrNull { net ->
                    runCatching { net.getAllByName(targetHost) }.getOrNull()
                } ?: InetAddress.getAllByName(targetHost)
            }
        } catch (_: Exception) {
            InetAddress.getAllByName(targetHost)
        }

        val addresses = rawAddresses
            .sortedBy { if (it is Inet4Address) 0 else 1 }
            .take(4)

        var lastError: IOException? = null
        for (addr in addresses) {
            val timeoutMs = if (addr is Inet4Address) 8000 else 3500

            if (!activeIsTest) {
                val unboundSocket = Socket()
                try {
                    configureRelaySocket(unboundSocket)
                    unboundSocket.connect(InetSocketAddress(addr, targetPort), timeoutMs)
                    return unboundSocket
                } catch (e: IOException) {
                    lastError = e
                    closeQuietly(unboundSocket)
                } catch (_: Throwable) {
                    closeQuietly(unboundSocket)
                }
            }

            for (net in networks) {
                val boundSocket = Socket()
                try {
                    configureRelaySocket(boundSocket)
                    net.bindSocket(boundSocket)
                    boundSocket.connect(InetSocketAddress(addr, targetPort), timeoutMs)
                    return boundSocket
                } catch (_: SecurityException) {
                    closeQuietly(boundSocket)
                } catch (e: IOException) {
                    lastError = e
                    closeQuietly(boundSocket)
                } catch (_: Throwable) {
                    closeQuietly(boundSocket)
                }
            }

            if (activeIsTest) {
                val fallbackSocket = Socket()
                try {
                    configureRelaySocket(fallbackSocket)
                    fallbackSocket.connect(InetSocketAddress(addr, targetPort), timeoutMs)
                    return fallbackSocket
                } catch (e: IOException) {
                    lastError = e
                    closeQuietly(fallbackSocket)
                }
            }
        }
        throw lastError ?: IOException("Unable to connect to $targetHost:$targetPort")
    }

    private fun configureRelaySocket(socket: Socket) {
        socket.tcpNoDelay = true
        socket.keepAlive = true
        runCatching {
            socket.receiveBufferSize = 65536
            socket.sendBufferSize = 65536
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WrongConstant")
    private fun discoverNonTestNetworks(): Pair<Boolean, List<Network>> {
        val cm = connectivityManager ?: return false to emptyList()
        val transportTest = 7 // NetworkCapabilities.TRANSPORT_TEST
        return try {
            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            val activeIsTest = activeCaps?.hasTransport(transportTest) == true

            val ordered = LinkedHashSet<Network>()
            if (active != null && !activeIsTest && activeCaps != null) {
                if (activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ) {
                    ordered.add(active)
                }
            }

            val all = cm.allNetworks
            for (net in all) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(transportTest) && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    ordered.add(net)
                }
            }
            for (net in all) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(transportTest) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    ordered.add(net)
                }
            }
            activeIsTest to ordered.toList()
        } catch (_: Throwable) {
            false to emptyList()
        }
    }

    private fun parseHostPort(hostPort: String, defaultPort: Int): Pair<String, Int> {
        val trimmed = hostPort.trim()
        if (trimmed.isEmpty()) return "" to defaultPort

        if (trimmed.startsWith("[")) {
            val closeBracket = trimmed.indexOf(']')
            if (closeBracket != -1) {
                val host = trimmed.substring(1, closeBracket)
                val port = if (closeBracket + 1 < trimmed.length && trimmed[closeBracket + 1] == ':') {
                    trimmed.substring(closeBracket + 2).toIntOrNull() ?: defaultPort
                } else {
                    defaultPort
                }
                return host to port
            }
        }

        val lastColon = trimmed.lastIndexOf(':')
        return if (lastColon > 0) {
            val host = trimmed.substring(0, lastColon)
            val port = trimmed.substring(lastColon + 1).toIntOrNull() ?: defaultPort
            host to port
        } else {
            trimmed to defaultPort
        }
    }

    private fun sendErrorResponse(out: java.io.OutputStream, status: String) {
        try {
            val resp = "HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(resp.toByteArray())
            out.flush()
        } catch (_: Exception) {}
    }

    private suspend fun pipeBiDirectional(
        clientSocket: Socket,
        remoteSocket: Socket,
        clientIp: String,
        closeClientOnRemoteEof: Boolean
    ) {
        val clientIn = clientSocket.getInputStream()
        val clientOut = clientSocket.getOutputStream()
        val remoteIn = remoteSocket.getInputStream()
        val remoteOut = remoteSocket.getOutputStream()

        // Relay 1: Client -> Remote (Upload)
        val uploadJob = serverScope.launch {
            val buffer = ByteArray(65536)
            try {
                while (isRunning) {
                    val bytesRead = clientIn.read(buffer)
                    if (bytesRead == -1) break
                    remoteOut.write(buffer, 0, bytesRead)
                    if (clientIn.available() == 0) {
                        remoteOut.flush()
                    }
                    val delta = bytesRead.toLong()
                    totalUploadedBytes.addAndGet(delta)
                    windowUploadedBytes.addAndGet(delta)
                    updateClientBytes(clientIp, uploadDelta = delta, downloadDelta = 0)
                }
            } catch (_: Exception) {
            } finally {
                try { remoteSocket.shutdownOutput() } catch (_: Exception) {}
                // Once client stops sending, don't let remote socket linger forever if server forgot FIN
                runCatching { remoteSocket.soTimeout = 10000 }
            }
        }

        // Relay 2: Remote -> Client (Download)
        val downloadJob = serverScope.launch {
            val buffer = ByteArray(65536)
            try {
                while (isRunning) {
                    val bytesRead = remoteIn.read(buffer)
                    if (bytesRead == -1) break
                    clientOut.write(buffer, 0, bytesRead)
                    if (remoteIn.available() == 0) {
                        clientOut.flush()
                    }
                    val delta = bytesRead.toLong()
                    totalDownloadedBytes.addAndGet(delta)
                    windowDownloadedBytes.addAndGet(delta)
                    updateClientBytes(clientIp, uploadDelta = 0, downloadDelta = delta)
                }
            } catch (_: Exception) {
            } finally {
                try { clientSocket.shutdownOutput() } catch (_: Exception) {}
                if (closeClientOnRemoteEof) {
                    // Prevent leaked keep-alive HTTP sockets from blocking uploadJob indefinitely
                    runCatching { clientSocket.soTimeout = 1500 }
                } else {
                    runCatching { clientSocket.soTimeout = 10000 }
                }
            }
        }

        uploadJob.join()
        downloadJob.join()

        closeQuietly(clientSocket)
        closeQuietly(remoteSocket)
    }

    private fun closeQuietly(socket: Socket) {
        activeSockets.remove(socket)
        try {
            socket.close()
        } catch (_: Exception) {}
    }

    private fun updateClientBytes(clientIp: String, uploadDelta: Long, downloadDelta: Long) {
        val existing = connectedClients[clientIp] ?: return
        connectedClients[clientIp] = existing.copy(
            bytesUploaded = existing.bytesUploaded + uploadDelta,
            bytesDownloaded = existing.bytesDownloaded + downloadDelta,
            lastActivityMillis = System.currentTimeMillis()
        )
    }

    private fun startSpeedMeter() {
        speedMeterJob?.cancel()
        speedMeterJob = serverScope.launch {
            while (isActive && isRunning) {
                delay(1000)
                val upSpeed = windowUploadedBytes.getAndSet(0)
                val downSpeed = windowDownloadedBytes.getAndSet(0)
                val active = activeConnectionsCounter.get()
                val totalUp = totalUploadedBytes.get()
                val totalDown = totalDownloadedBytes.get()

                onStatsUpdate(active, upSpeed, downSpeed, totalUp, totalDown)
                onClientUpdate(connectedClients.values.toList())
            }
        }
    }

    /**
     * Reads HTTP request headers efficiently using chunked buffered reads and preserves any extra bytes
     * already received after the header terminator (e.g. POST body or TLS ClientHello).
     */
    private fun readHttpHead(inputStream: InputStream): ParsedHead {
        val headerOut = ByteArrayOutputStream(1024)
        val chunk = ByteArray(4096)
        var tail = 0
        var headerEndOffset = -1

        while (headerOut.size() < 16384) {
            val read = inputStream.read(chunk)
            if (read <= 0) break

            val prevLen = headerOut.size()
            headerOut.write(chunk, 0, read)
            val all = headerOut.toByteArray()

            // Scan newly added range (plus overlap of 3 bytes for \r\n\r\n or \n\n)
            val startScan = (prevLen - 3).coerceAtLeast(0)
            for (i in startScan until all.size) {
                val b = all[i]
                tail = when {
                    b == '\n'.code.toByte() -> {
                        if (i >= 3 &&
                            all[i - 3] == '\r'.code.toByte() &&
                            all[i - 2] == '\n'.code.toByte() &&
                            all[i - 1] == '\r'.code.toByte()
                        ) {
                            headerEndOffset = i + 1
                            break
                        }
                        if (i >= 1 && all[i - 1] == '\n'.code.toByte()) {
                            headerEndOffset = i + 1
                            break
                        }
                        tail + 1
                    }
                    else -> 0
                }
            }

            if (headerEndOffset != -1) {
                val headerText = String(all, 0, headerEndOffset, Charsets.ISO_8859_1).trimEnd()
                val leftoverLen = all.size - headerEndOffset
                val leftover = if (leftoverLen > 0) all.copyOfRange(headerEndOffset, all.size) else ByteArray(0)
                return ParsedHead(headerText, leftover)
            }
        }

        val all = headerOut.toByteArray()
        return ParsedHead(String(all, Charsets.ISO_8859_1).trimEnd(), ByteArray(0))
    }

    private fun verifyAuth(header: String?, pin: String): Boolean {
        if (header.isNullOrBlank()) return false
        val parts = header.trim().split(Regex("\\s+"))
        if (parts.size >= 2 && parts[0].equals("Basic", ignoreCase = true)) {
            try {
                val decoded = String(Base64.decode(parts[1], Base64.DEFAULT)).trim()
                val split = decoded.split(":")
                val providedPass = if (split.size > 1) split[1] else split[0]
                return providedPass == pin
            } catch (_: Exception) {}
        }
        return false
    }

    private fun resolveHostName(address: InetAddress?): String {
        return try {
            val canonical = address?.canonicalHostName
            if (!canonical.isNullOrBlank() && canonical != address.hostAddress) canonical else "Client-${address?.hostAddress?.takeLast(4)}"
        } catch (_: Exception) {
            "Guest Device"
        }
    }
}
