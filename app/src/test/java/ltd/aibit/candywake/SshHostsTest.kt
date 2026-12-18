package ltd.aibit.candywake

import ltd.aibit.candywake.model.*
import org.junit.Assert.*
import org.junit.Test
import ltd.aibit.candywake.wake.*

class SshHostsTest {
    @Test fun blankAlternatesAreRemovedFromDraftAndRejectedInStoredConfigs() {
        val base = WakeConfig(wolMode = WakeConfig.WOL_MODE_SSH, routerHost = "example.org",
            macAddress = "02:00:00:00:00:01")
        assertTrue(ltd.aibit.candywake.util.SecurityUtils.isStorable(base))
        for (blank in listOf("", " ", "\t")) {
            assertEquals(listOf(base.routerHost), sshHosts(listOf(base.routerHost, blank)))
            val invalid = base.copy(alternateHosts = listOf(blank))
            assertFalse(ltd.aibit.candywake.util.SecurityUtils.isStorable(invalid))
            assertFalse(ltd.aibit.candywake.util.SecurityUtils.hasSafeShellFields(invalid))
        }
    }

    @Test fun onlyKnownNonemptyCredentialMasksCanExecute() {
        for (bits in -1..15) assertEquals(bits in 1..7, WakeConfig.validAuthMask(bits))
        assertFalse(WakeConfig.validAuthMask(Int.MIN_VALUE))
    }

    @Test fun routePriorityIsStableAndLocalToNetwork() {
        val hosts = listOf("name", "v4", "v6", "lan", "other")
        val lan = ltd.aibit.candywake.wake.SshRoute(ltd.aibit.candywake.wake.Link.WIFI, false,
            mapOf("v6" to 1, "lan" to 0, "v4" to 2))
        assertEquals(listOf("lan", "v6", "v4", "name", "other"), lan.ordered(hosts, null))
        assertEquals("name", lan.ordered(hosts, "name").first())
        assertEquals(hosts, lan.copy(ranks = emptyMap()).ordered(hosts, "removed"))
        assertTrue(lan.key != lan.copy(vpn = true).key)
    }

    @Test fun sortedFastPathMatchesStableFilteringIncludingUnroutableLast() {
        val hosts = listOf("a", "b", "c")
        val ranks = listOf(-2, 0, 1, 2, 3, 4)
        for (a in ranks) for (b in ranks) for (c in ranks) {
            val scores = hosts.zip(listOf(a, b, c)).toMap()
            val route = SshRoute(Link.CELLULAR, false, scores)
            for (last in listOf(null, "removed") + hosts) {
                val expected = hosts.filterNot { scores[it] == -2 }.sortedBy { if (it == last) -1 else scores[it] }
                assertEquals(expected, route.ordered(hosts, last))
            }
        }
        assertSame(hosts, SshRoute(Link.OTHER, true, emptyMap()).ordered(hosts, hosts.first()))
        assertEquals(emptyList<String>(), WakeConfig(routerHost = "  ").hosts())
        assertEquals(listOf("[::1]"), WakeConfig(routerHost = " [::1] ").hosts())
    }

    @Test fun preserveOrderAndIdentity() {
        assertEquals(listOf("NAS.local","[::1]","10.0.0.1"), sshHosts(listOf(
            " NAS.local ", "", "nas.LOCAL", "[::1]", "0:0:0:0:0:0:0:1", "10.0.0.1")))
    }

    @Test fun routeHistoryTracksDirectReachabilityWithoutChangingReviewIdentity() {
        val hosts = listOf("remote.example", "192.168.1.2")
        val wlan = SshRoute(Link.WIFI, false, emptyMap())
        val direct = wlan.copy(ranks = mapOf(hosts.last() to 0))
        assertNotEquals(wlan.historyKey(hosts), direct.historyKey(hosts))
        assertNotEquals(wlan.key, wlan.historyKey(hosts))
        assertEquals(wlan.key, direct.key)
        assertNotEquals(direct.historyKey(hosts), direct.copy(vpn = true).historyKey(hosts))
        assertEquals(hosts.last(), direct.ordered(hosts, null).first())
        assertEquals(hosts.first(), direct.ordered(hosts, hosts.first()).first())
    }

    @Test fun strictLabelsEmbeddedIpv4AndScopedLiterals() {
        val longest = List(4) { "a".repeat(if (it == 3) 61 else 63) }.joinToString(".")
        listOf(longest, "$longest.", "nas", "x-y.local", "0.0.0.0", "255.255.255.255",
            "[::ffff:192.0.2.1]", "2001:db8::192.0.2.1", "[fe80::1%en0.2]", "fe80::a%7",
            "a:b:c:d:e:f:1:2", "::").forEach { assertTrue(it, validSshHost(it)) }
        listOf(longest + "x", "a".repeat(64) + ".com", ".bad", "bad..", "a..b", "-a.com",
            "a-.com", "host_x", "1.2.3", "256.0.0.1", "1.2.3.0001", "[1.2.3.4]", "a:1",
            "1::2::3", "1:2:3:4:5:6:7:8::", "::ffff:1.2.3.256", "fe80::1%eth:0", "::%a%b",
            "abc\n", "\thost", "host;id", "a".repeat(257)).forEach { assertFalse(it, validSshHost(it)) }
        assertTrue(validSshInput("[fe80:"))
        assertFalse(validSshInput("a".repeat(257)))
        assertFalse(validSshInput("host\n"))
    }

    @Test fun cellularDoesNotTryUnconfirmedPrivateBeforeName() {
        assertEquals(Link.OTHER, sshLink(true, false, true))
        assertEquals(Link.WIFI, sshLink(true, false, false))
        val hosts = listOf("private", "domain", "public", "ipv6")
        for (vpn in listOf(false, true)) {
            val ranks = hosts.filterNot { it == "domain" }.associateWith {
                sshRank(Link.CELLULAR, vpn, it == "ipv6", it == "private", true, false, false)
            }
            val route = SshRoute(Link.CELLULAR, vpn, ranks)
            assertEquals(listOf("ipv6", "public", "domain", "private"), route.ordered(hosts, null))
            assertEquals("private", route.ordered(hosts, "private").first())
        }
        assertEquals(0, sshRank(Link.CELLULAR, true, false, true, true, true, false))
        assertEquals(0, sshRank(Link.WIFI, false, false, true, true, true, true))
        assertEquals(3, sshRank(Link.OTHER, false, false, true, true, true, true))
    }

    @Test fun validateWithoutDns() {
        listOf("host.example","[fd00::1]", "fe80::1%wlan0", "10.1.2.3").forEach { assertTrue(it, validSshHost(it)) }
        listOf("a:22","[x]","bad host",":::", "10.0.0.999","x;id").forEach { assertFalse(it, validSshHost(it)) }
    }
}
