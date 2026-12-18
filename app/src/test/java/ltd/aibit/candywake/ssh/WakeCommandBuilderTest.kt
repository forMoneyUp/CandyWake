package ltd.aibit.candywake.ssh

import ltd.aibit.candywake.model.WakeConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class WakeCommandBuilderTest {
    private val mac = "00:11:22:AA:BB:CC"
    private val config = WakeConfig(macAddress = mac, routerHost = "192.168.1.1")

    @Test fun defaultsMatchAcceptedCommands() {
        val expected = listOf(
            "etherwake -b -i br-lan $mac",
            "ether-wake -b -i br0 $mac",
            "execute wake-on-lan interface eth0 host $mac",
            "wol -i 192.168.1.255 -p 9 $mac",
            "wakeonlan -i 192.168.1.255 -p 9 $mac"
        )
        expected.forEachIndexed { index, command -> verify(config.copy(sshWakeMethod = index + 1), command) }
    }

    @Test fun customFieldsAndReservedOptionsMatchAcceptedCommands() {
        verify(config.copy(ethInterface = " eth2.7 ", ethExtraArgs = "-b -b -D -i bad -p 1.2.3.4"),
            "etherwake -b -D -p 1.2.3.4 -i eth2.7 $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_MERLIN, merlinInterface = " vlan2 ",
            merlinExtraArgs = "--interface bad -b -b"), "ether-wake -b -b -i vlan2 $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_VYOS, vyosInterface = " eth3 ",
            vyosExtraArgs = " test  option "), "execute wake-on-lan test  option interface eth3 host $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_WOL, wolTargetBroadcast = " 10.0.0.255 ",
            wolUdpPort = 777, wolExtraArgs = "-p 99 --ip bad -v"), "wol -v -i 10.0.0.255 -p 777 $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_UBUNTU, ubuntuTargetBroadcast = "lan.example",
            ubuntuUdpPort = 123, ubuntuExtraArgs = "--port 2 -i bad -v"), "wakeonlan -v -i lan.example -p 123 $mac")
    }

    @Test fun incompleteFieldsPreservePreviewText() {
        verify(config.copy(ethInterface = "", ethExtraArgs = ""), "etherwake $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_MERLIN, merlinInterface = "", merlinExtraArgs = ""),
            "ether-wake $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_VYOS, vyosInterface = ""),
            "execute wake-on-lan interface eth0 host $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_WOL, wolTargetBroadcast = ""),
            "wol -i 192.168.1.255 -p 9 $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_UBUNTU, ubuntuTargetBroadcast = ""),
            "wakeonlan -i 192.168.1.255 -p 9 $mac")
        verify(config.copy(ethExtraArgs = "-p aa:bb"), "etherwake -p aa:bb -i br-lan $mac")
        verify(config.copy(sshWakeMethod = -1), null)
    }

    @Test fun etherwakeDropsUnsupportedTokensAndInvalidPassword() {
        verify(config.copy(ethExtraArgs = "-i=bad -p invalid -x -D -D"), "etherwake -D -i br-lan $mac")
    }

    @Test fun optionalArgumentsKeepPlatformSpecificRules() {
        verify(config.copy(ethExtraArgs = "-p -D -p 01:02:03:04:05:06 -p aa -b -D"),
            "etherwake -D -p 01:02:03:04:05:06 -b -i br-lan $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_MERLIN, merlinExtraArgs = "--port 2 -i -b"),
            "ether-wake --port 2 -b -i br0 $mac")
        verify(config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_WOL, wolExtraArgs = "--port 2 -i --interface lan"),
            "wol --interface lan -i 192.168.1.255 -p 9 $mac")
    }

    @Test fun secureOnTypingCannotEscapeIntoExecution() {
        for (partial in listOf("-p", "-p aa:", "-p aa:bb")) {
            val typed = config.copy(ethExtraArgs = "-D $partial")
            assertEquals("etherwake -D $partial -i br-lan $mac", buildWakeCommand(typed))
            assertEquals("etherwake -D -i br-lan $mac", buildWakeCommand(typed, preview = false))
        }
        for (value in listOf("00:11:22:33:44:FE", "192.168.0.254")) {
            val target = config.copy(ethExtraArgs = "-b -B -d -D -P -p $value")
            assertEquals("etherwake -b -D -p $value -i br-lan $mac", buildWakeCommand(target))
            assertEquals(buildWakeCommand(target), buildWakeCommand(target, preview = false))
        }
    }

    private fun verify(config: WakeConfig, expected: String?) {
        assertEquals(expected, buildWakeCommand(config))
    }
}
