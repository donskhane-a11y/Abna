package com.example

import com.example.model.ProxyConfig
import com.example.model.ServerState
import com.example.model.VpnStatus
import com.example.model.WifiDirectState
import com.example.proxy.VpnProxyServer
import com.example.util.NetworkUtils
import com.example.util.QrGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket

class ExampleUnitTest {
    @Test
    fun addition_isCorrect() {
        assertEquals(4, 2 + 2)
    }

    @Test
    fun test_qr_matrix_generation() {
        val matrix = QrGenerator.generateQrMatrix("http://192.168.49.1:8282")
        assertNotNull(matrix)
        assertTrue(matrix.isNotEmpty())
        assertTrue(matrix[0].isNotEmpty())
    }

    @Test
    fun test_network_formatters() {
        assertEquals("500 B/s", NetworkUtils.formatSpeed(500))
        assertEquals("100 KB/s", NetworkUtils.formatSpeed(100 * 1024))
        assertEquals("2.0 MB/s", NetworkUtils.formatSpeed(2 * 1024 * 1024))

        assertEquals("500 B", NetworkUtils.formatBytes(500))
        assertEquals("100 KB", NetworkUtils.formatBytes(100 * 1024))
        assertEquals("1.0 MB", NetworkUtils.formatBytes(1024 * 1024))
    }

    @Test
    fun test_proxy_config_defaults() {
        val config = ProxyConfig()
        assertEquals(8282, config.port)
        assertEquals("VPN-Share-Hotspot", config.hotspotSsid)
        assertEquals(false, config.requireAuth)
        assertEquals("192.168.49.1", ServerState().hostIp)
        assertEquals("192.168.49.1", VpnStatus().localIp)
        assertEquals("192.168.49.1", WifiDirectState().groupOwnerIp)
    }

    @Test
    fun test_proxy_server_accepts_connections_and_serves_status() {
        val testPort = 18282
        val server = VpnProxyServer(
            config = ProxyConfig(port = testPort),
            onStatsUpdate = { _, _, _, _, _ -> },
            onClientUpdate = { },
            onServerError = { err -> throw AssertionError("Unexpected proxy error: $err") }
        )

        server.start(bindHost = "127.0.0.1", port = testPort)
        try {
            // Wait briefly for ServerSocket bind
            var connected = false
            var responseStatus = ""
            for (attempt in 1..20) {
                try {
                    Socket("127.0.0.1", testPort).use { client ->
                        val out = client.getOutputStream()
                        out.write("GET /status HTTP/1.1\r\nHost: 127.0.0.1:$testPort\r\n\r\n".toByteArray())
                        out.flush()
                        val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                        responseStatus = reader.readLine() ?: ""
                        connected = true
                    }
                    if (connected) break
                } catch (_: Exception) {
                    Thread.sleep(50)
                }
            }
            assertTrue("Proxy server should accept connections", connected)
            assertTrue("Expected HTTP 200 OK, got: $responseStatus", responseStatus.contains("200 OK"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun test_wifi_direct_ssid_normalization() {
        assertEquals(
            "DIRECT-KH-KhaledNet",
            com.example.util.WifiDirectManager.normalizeWifiDirectSsid("KhaledNet")
        )
        assertEquals(
            "DIRECT-99-Custom",
            com.example.util.WifiDirectManager.normalizeWifiDirectSsid("DIRECT-99-Custom")
        )
        assertEquals(
            "DIRECT-KH-KHALED",
            com.example.util.WifiDirectManager.normalizeWifiDirectSsid("   ")
        )
        assertEquals(
            "KhaledNet",
            com.example.util.WifiDirectManager.formatDisplaySsid("DIRECT-KH-KhaledNet")
        )
        assertEquals(
            "VPN-Share-Hotspot",
            com.example.util.WifiDirectManager.formatDisplaySsid("VPN-Share-Hotspot")
        )
    }

    @Test
    fun test_shizuku_models_defaults() {
        val state = com.example.model.ShizukuState()
        assertEquals(false, state.isConnecting)
        assertEquals(false, state.isServiceRunning)
        assertEquals(false, state.hasPermission)
        assertEquals(false, state.isDirectRoutingActive)
        assertEquals(false, state.isVpnBound)
        assertEquals(0, state.activeClientsCount)
        assertEquals(0L, state.uploadSpeedBytes)
        assertEquals(0L, state.downloadSpeedBytes)
        assertEquals(com.example.model.DirectTransport.WIFI_HOTSPOT, state.selectedTransport)
        assertEquals(0, com.example.model.DirectTransport.WIFI_HOTSPOT.tetheringType)
        assertEquals(1, com.example.model.DirectTransport.USB_CABLE.tetheringType)
        assertEquals(2, com.example.model.DirectTransport.BLUETOOTH.tetheringType)
        assertEquals(com.example.model.SharingMode.PROXY, com.example.model.SharingMode.valueOf("PROXY"))
        assertEquals(com.example.model.SharingMode.DIRECT_SHIZUKU, com.example.model.SharingMode.valueOf("DIRECT_SHIZUKU"))
    }

    @Test
    fun test_tun_packet_forwarder_udp_and_tcp_builders() {
        val srcIp = byteArrayOf(1, 1, 1, 1)
        val dstIp = byteArrayOf(10, 250.toByte(), 0, 2)
        val udpPayload = "dns-reply".toByteArray()

        val udpPkt = com.example.proxy.TunPacketForwarder.buildIpv4UdpPacket(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = 53,
            dstPort = 54321,
            payload = udpPayload
        )
        val parsedUdp = com.example.proxy.TunPacketForwarder.parseIpv4Header(udpPkt, udpPkt.size)
        assertNotNull(parsedUdp)
        assertEquals(com.example.proxy.TunPacketForwarder.PROTO_UDP, parsedUdp!!.protocol)
        assertEquals(udpPkt.size, parsedUdp.totalLength)
        assertEquals(53, com.example.proxy.TunPacketForwarder.readUInt16(udpPkt, 20))
        assertEquals(54321, com.example.proxy.TunPacketForwarder.readUInt16(udpPkt, 22))
        assertEquals(0, com.example.proxy.TunPacketForwarder.ipv4HeaderChecksum(udpPkt, 0, 20).let {
            var sum = 0L
            for (i in 0 until 20 step 2) {
                sum += ((udpPkt[i].toInt() and 0xFF) shl 8) or (udpPkt[i + 1].toInt() and 0xFF)
            }
            while (sum ushr 16 != 0L) sum = (sum and 0xFFFFL) + (sum ushr 16)
            sum.inv().toInt() and 0xFFFF
        })

        val tcpPkt = com.example.proxy.TunPacketForwarder.buildIpv4TcpPacket(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = 443,
            dstPort = 51000,
            seq = 1000L,
            ack = 2000L,
            flags = com.example.proxy.TunPacketForwarder.TCP_FLAG_SYN or com.example.proxy.TunPacketForwarder.TCP_FLAG_ACK,
            payload = ByteArray(0)
        )
        val parsedTcp = com.example.proxy.TunPacketForwarder.parseIpv4Header(tcpPkt, tcpPkt.size)
        assertNotNull(parsedTcp)
        assertEquals(com.example.proxy.TunPacketForwarder.PROTO_TCP, parsedTcp!!.protocol)
        assertEquals(1000L, com.example.proxy.TunPacketForwarder.readUInt32(tcpPkt, 24))
        assertEquals(2000L, com.example.proxy.TunPacketForwarder.readUInt32(tcpPkt, 28))
    }

    @Test
    fun test_tun_packet_forwarder_dns_and_seq_helpers() {
        assertTrue(com.example.proxy.TunPacketForwarder.isPrivateOrLocalIpv4(byteArrayOf(10, 250.toByte(), 0, 1)))
        assertTrue(com.example.proxy.TunPacketForwarder.isPrivateOrLocalIpv4(byteArrayOf(192.toByte(), 168.toByte(), 43, 1)))
        assertTrue(!com.example.proxy.TunPacketForwarder.isPrivateOrLocalIpv4(byteArrayOf(1, 1, 1, 1)))

        assertTrue(com.example.proxy.TunPacketForwarder.isNonRoutableDestination(byteArrayOf(224.toByte(), 0, 0, 251.toByte())))
        assertTrue(com.example.proxy.TunPacketForwarder.isNonRoutableDestination(byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte())))
        assertTrue(com.example.proxy.TunPacketForwarder.isNonRoutableDestination(byteArrayOf(10, 250.toByte(), 0, 255.toByte())))
        assertTrue(!com.example.proxy.TunPacketForwarder.isNonRoutableDestination(byteArrayOf(8, 8, 8, 8)))

        assertEquals(10, com.example.proxy.TunPacketForwarder.seqDiff(5L, 0xFFFFFFFBL))
        assertEquals(-5, com.example.proxy.TunPacketForwarder.seqDiff(0xFFFFFFFBL, 0L))

        val framed = com.example.proxy.TunPacketForwarder.wrapTcpDnsPayload(byteArrayOf(1, 2, 3, 4))
        assertEquals(6, framed.size)
        assertEquals(0, framed[0].toInt() and 0xFF)
        assertEquals(4, framed[1].toInt() and 0xFF)
    }

    @Test
    fun test_proxy_server_start_and_bind_and_connect_tunnel() {
        val echoServer = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val echoThread = Thread {
            try {
                echoServer.accept().use { upstream ->
                    val inStream = upstream.getInputStream()
                    val outStream = upstream.getOutputStream()
                    val buf = ByteArray(128)
                    val read = inStream.read(buf)
                    if (read > 0) {
                        outStream.write(buf, 0, read)
                        outStream.flush()
                    }
                }
            } catch (_: Exception) {}
        }
        echoThread.isDaemon = true
        echoThread.start()

        val probePort = java.net.ServerSocket(0).use { it.localPort }
        val server = VpnProxyServer(
            config = ProxyConfig(port = probePort),
            onStatsUpdate = { _, _, _, _, _ -> },
            onClientUpdate = { },
            onServerError = { err -> throw AssertionError("Unexpected proxy error: $err") }
        )

        val bindResult = server.startAndBind(bindHost = "127.0.0.1", port = probePort)
        assertTrue("startAndBind should succeed synchronously", bindResult.isSuccess)
        try {
            Socket("127.0.0.1", probePort).use { client ->
                client.soTimeout = 3000
                val out = client.getOutputStream()
                val connectReq = "CONNECT 127.0.0.1:${echoServer.localPort} HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${echoServer.localPort}\r\n\r\nPING-TUNNEL"
                out.write(connectReq.toByteArray())
                out.flush()

                val input = client.getInputStream()
                val buf = ByteArray(1024)
                val sb = StringBuilder()
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline && !sb.contains("PING-TUNNEL")) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    sb.append(String(buf, 0, n))
                }
                val fullResponse = sb.toString()
                assertTrue("Expected 200 Connection Established: $fullResponse", fullResponse.contains("200 Connection Established"))
                assertTrue("Expected pipelined payload echoed through tunnel: $fullResponse", fullResponse.contains("PING-TUNNEL"))
            }
        } finally {
            server.stop()
            try { echoServer.close() } catch (_: Exception) {}
        }
    }

    @Test
    fun test_tun_packet_forwarder_total_length_boundary() {
        val rawUdp = com.example.proxy.TunPacketForwarder.buildIpv4UdpPacket(
            srcIp = byteArrayOf(10, 250.toByte(), 0, 2),
            dstIp = byteArrayOf(1, 1, 1, 1),
            srcPort = 50000,
            dstPort = 53,
            payload = byteArrayOf(1, 2, 3, 4)
        )
        // Simulate trailing buffer bytes beyond IPv4 totalLength
        val padded = rawUdp + byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte())
        val parsed = com.example.proxy.TunPacketForwarder.parseIpv4Header(padded, padded.size)
        assertNotNull(parsed)
        assertEquals(rawUdp.size, parsed!!.totalLength)
    }
}


