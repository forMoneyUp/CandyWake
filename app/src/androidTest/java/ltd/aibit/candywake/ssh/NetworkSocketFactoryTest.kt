package ltd.aibit.candywake.ssh

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ltd.aibit.candywake.schedule.findLanNetwork
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 验证定时 SSH 使用的 Socket 工厂确实通过选中的局域网网卡建立连接。 */
@RunWith(AndroidJUnit4::class)
class NetworkSocketFactoryTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun factoryConnectsOverTheSelectedLanNetwork() {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val network: Network = findLanNetwork(manager) ?: return
        assumeNotNull(network)
        val link = manager.getLinkProperties(network) ?: return
        val address = link.linkAddresses
            .firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            ?.address ?: return
        val localIp = address.hostAddress ?: return

        ServerSocket(0, 1, InetAddress.getByName(localIp)).use { server ->
            val accepted = CompletableFuture<Socket>()
            val acceptor = Thread {
                try {
                    accepted.complete(server.accept())
                } catch (error: Exception) {
                    accepted.completeExceptionally(error)
                }
            }.apply { start() }
            try {
                NetworkBoundSocketFactory(network, 5_000).createSocket(localIp, server.localPort).use { client ->
                    val peer = accepted.get(5, TimeUnit.SECONDS)
                    try {
                        assertTrue(client.isConnected)
                        assertTrue(peer.isConnected)
                    } finally {
                        peer.close()
                    }
                }
            } finally {
                acceptor.join(5_000)
            }
        }
    }
}
