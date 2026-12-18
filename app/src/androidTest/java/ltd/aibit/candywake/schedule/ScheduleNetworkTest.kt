package ltd.aibit.candywake.schedule

import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ltd.aibit.candywake.model.WakeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/** 验证定时唤醒不会把局域网目标误判到蜂窝默认网络。 */
@RunWith(AndroidJUnit4::class)
class ScheduleNetworkTest {
    @Test fun ulaAndLocalNamesDoNotTurnInternetNamesIntoLanOnlyEndpoints() {
        for (literal in listOf("fd00::1", "fc00::1", "fe80::a", "192.168.0.1")) {
            assertTrue(java.net.InetAddress.getByName(literal).isLocalSshAddress())
        }
        assertFalse(java.net.InetAddress.getByName("2001:db8::1").isLocalSshAddress())
        assertFalse(java.net.InetAddress.getByName("::1").isLocalSshAddress())
        assertTrue(localHostname("nas.LOCAL."))
        assertTrue(localHostname("router.lan"))
        assertFalse(localHostname("test.example.org"))
        assertFalse(localHostname("2001:db8::3"))
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager get() = context.getSystemService(ConnectivityManager::class.java)

    @Test fun loopbackTargetsDoNotRequireLanTransport() {
        val wol = WakeConfig(
            macAddress = "02:00:00:00:00:01",
            useUnicast = true,
            unicastAddress = "127.0.0.1"
        )
        assertEquals(WakeNetworkRequirement.UNBOUND, resolveWakeRoute(context, wol).requirement)

        val ssh = WakeConfig(
            wolMode = WakeConfig.WOL_MODE_SSH,
            routerHost = "127.0.0.1"
        )
        assertEquals(WakeNetworkRequirement.UNBOUND, resolveWakeRoute(context, ssh).requirement)
    }

    @Test fun lanTargetsRequireLanTransportAndFindAUsableNetwork() {
        val wol = WakeConfig(
            macAddress = "02:00:00:00:00:01",
            broadcastAddress = "192.168.1.255"
        )
        assertEquals(WakeNetworkRequirement.LAN, resolveWakeRoute(context, wol).requirement)

        val ssh = WakeConfig(
            wolMode = WakeConfig.WOL_MODE_SSH,
            routerHost = "192.168.1.1"
        )
        assertEquals(WakeNetworkRequirement.LAN, resolveWakeRoute(context, ssh).requirement)

        val lan = findLanNetwork(manager)
        assumeNotNull(lan)
        val network = requireNotNull(lan)
        val capabilities = manager.getNetworkCapabilities(network)
        assertNotNull(capabilities)
        assertTrue(
            capabilities!!.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)
        )
    }

    @Test fun publicSshUsesTheInternetRequirement() {
        val ssh = WakeConfig(
            wolMode = WakeConfig.WOL_MODE_SSH,
            routerHost = "8.8.8.8"
        )
        assertEquals(WakeNetworkRequirement.INTERNET, resolveWakeRoute(context, ssh).requirement)
    }

    @Test fun hostnameSshPrefersAnAvailableLanNetwork() {
        val lan = findLanNetwork(manager)
        assumeNotNull(lan)
        val ssh = WakeConfig(
            wolMode = WakeConfig.WOL_MODE_SSH,
            routerHost = "router.local"
        )
        assertEquals(WakeNetworkRequirement.LAN, resolveWakeRoute(context, ssh).requirement)
    }

    @Test fun udpSocketBoundToLanCanSendToTheLanAddress() {
        val lan = findLanNetwork(manager) ?: return
        assumeNotNull(lan)
        val link = manager.getLinkProperties(lan) ?: return
        val local = link.linkAddresses
            .firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            ?.address ?: return
        val localIp = local.hostAddress ?: return

        DatagramSocket(0, InetAddress.getByName(localIp)).use { receiver ->
            receiver.soTimeout = 3_000
            val sender = DatagramSocket()
            try {
                lan.bindSocket(sender)
                sender.send(
                    DatagramPacket(
                        byteArrayOf(0x4d),
                        1,
                        InetAddress.getByName(localIp),
                        receiver.localPort
                    )
                )
                val packet = DatagramPacket(ByteArray(8), 8)
                receiver.receive(packet)
                assertEquals(1, packet.length)
            } finally {
                sender.close()
            }
        }
    }
}
