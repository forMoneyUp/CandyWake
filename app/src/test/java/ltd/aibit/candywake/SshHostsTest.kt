package ltd.aibit.candywake

import ltd.aibit.candywake.model.*
import org.junit.Assert.*
import org.junit.Test

class SshHostsTest {
    @Test fun routePriorityIsStableAndLocalToNetwork() {
        val hosts = listOf("name", "v4", "v6", "lan", "other")
        val lan = ltd.aibit.candywake.wake.SshRoute(ltd.aibit.candywake.wake.Link.WIFI, false,
            mapOf("v6" to 1, "lan" to 0, "v4" to 2))
        assertEquals(listOf("lan", "v6", "v4", "name", "other"), lan.ordered(hosts, null))
        assertEquals("name", lan.ordered(hosts, "name").first())
        assertEquals(hosts, lan.copy(ranks = emptyMap()).ordered(hosts, "removed"))
        assertTrue(lan.key != lan.copy(vpn = true).key)
    }

    @Test fun preserveOrderAndIdentity() {
        assertEquals(listOf("NAS.local","[::1]","10.0.0.1"), sshHosts(listOf(
            " NAS.local ", "", "nas.LOCAL", "[::1]", "0:0:0:0:0:0:0:1", "10.0.0.1")))
    }

    @Test fun validateWithoutDns() {
        listOf("host.example","[fd00::1]", "fe80::1%wlan0", "10.1.2.3").forEach { assertTrue(it, validSshHost(it)) }
        listOf("a:22","[x]","bad host",":::", "10.0.0.999","x;id").forEach { assertFalse(it, validSshHost(it)) }
    }
}
