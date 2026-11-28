package com.example

import android.content.Context
import android.net.LinkAddress
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.example.model.ProxyConfig
import com.example.util.DirectTetheringManager
import com.example.util.NetworkUtils
import com.example.util.QrGenerator
import com.example.util.ShizukuManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    data class FakeTestTunParcel(
        val interfaceName: String,
        val fileDescriptor: ParcelFileDescriptor
    )

    class FakeWrapperCollectionSignature {
        @Suppress("unused")
        fun createTunInterface(linkAddrs: Collection<LinkAddress>): FakeTestTunParcel {
            assertEquals(1, linkAddrs.size)
            val pair = ParcelFileDescriptor.createPipe()
            pair[1].close()
            return FakeTestTunParcel("testtun0", pair[0])
        }
    }

    class FakeMainlineAidlCreateInterface {
        @Suppress("unused")
        fun createInterface(
            ifaceType: Int,
            hasCarrier: Boolean,
            bringUp: Boolean,
            disableIpv6: Boolean,
            linkAddrs: Array<LinkAddress>,
            ifaceName: String?
        ): FakeTestTunParcel {
            assertEquals(1, linkAddrs.size)
            assertTrue(hasCarrier)
            assertTrue(bringUp)
            assertTrue(disableIpv6)
            val pair = ParcelFileDescriptor.createPipe()
            pair[1].close()
            return FakeTestTunParcel(ifaceName ?: "testtun1", pair[0])
        }
    }

    class FakeMultiArgCreateTunInterface {
        @Suppress("unused")
        fun createTunInterface(
            linkAddrs: Array<LinkAddress>,
            bringUp: Boolean
        ): FakeTestTunParcel {
            assertEquals(1, linkAddrs.size)
            assertTrue(bringUp)
            val pair = ParcelFileDescriptor.createPipe()
            pair[1].close()
            return FakeTestTunParcel("testtun2", pair[0])
        }
    }

    @Test
    fun test_qr_code_matrix_generation() {
        val matrix = QrGenerator.generateQrMatrix("http://192.168.43.1:8282")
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
    fun test_default_proxy_config() {
        val initial = ProxyConfig()
        assertEquals(8282, initial.port)

        val updated = initial.copy(port = 9090, authPin = "5566", requireAuth = true)
        assertEquals(9090, updated.port)
        assertEquals("5566", updated.authPin)
        assertTrue(updated.requireAuth)
    }

    @Test
    fun test_direct_tethering_tun_signature_variants() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = DirectTetheringManager(context, ShizukuManager(context))
        val addr = manager.createLinkAddress("10.250.0.1", 24)

        val colRes = manager.tryCreateTunOnTarget(FakeWrapperCollectionSignature(), addr, allowCreateInterface = false)
        assertNotNull(colRes)
        assertEquals("testtun0", colRes!!.ifaceName)
        colRes.fd.close()

        val aidlRes = manager.tryCreateTunOnTarget(FakeMainlineAidlCreateInterface(), addr, allowCreateInterface = true)
        assertNotNull(aidlRes)
        assertEquals("testtun1", aidlRes!!.ifaceName)
        aidlRes.fd.close()

        val multiArgRes = manager.tryCreateTunOnTarget(FakeMultiArgCreateTunInterface(), addr, allowCreateInterface = true)
        assertNotNull(multiArgRes)
        assertEquals("testtun2", multiArgRes!!.ifaceName)
        multiArgRes.fd.close()
    }

    @Test
    fun test_direct_tethering_link_properties_has_on_link_routes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = DirectTetheringManager(context, ShizukuManager(context))
        val lp = manager.buildTestLinkProperties("testtun0")
        assertEquals("testtun0", lp.interfaceName)
        assertEquals(1500, lp.mtu)
        assertTrue(lp.dnsServers.isNotEmpty())
        assertTrue(lp.routes.isNotEmpty())
        assertTrue(
            "TUN routes must be on-link without self-gateway",
            lp.routes.all { !it.hasGateway() && (it.gateway == null || it.gateway!!.isAnyLocalAddress) }
        )
        assertTrue(lp.routes.any { it.isDefaultRoute })
    }
}

