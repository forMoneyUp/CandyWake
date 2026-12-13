package ltd.aibit.candywake

import ltd.aibit.candywake.model.*
import org.junit.Assert.*
import org.junit.Test

class SshHostsTest {
    @Test fun preserveOrderAndIdentity() {
        assertEquals(listOf("NAS.local","[::1]","10.0.0.1"), sshHosts(listOf(
            " NAS.local ", "", "nas.LOCAL", "[::1]", "0:0:0:0:0:0:0:1", "10.0.0.1")))
    }

    @Test fun validateWithoutDns() {
        listOf("host.example","[fd00::1]", "fe80::1%wlan0", "10.1.2.3").forEach { assertTrue(it, validSshHost(it)) }
        listOf("a:22","[x]","bad host",":::", "10.0.0.999","x;id").forEach { assertFalse(it, validSshHost(it)) }
    }
}
