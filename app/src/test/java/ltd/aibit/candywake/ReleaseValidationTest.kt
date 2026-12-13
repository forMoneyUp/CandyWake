package ltd.aibit.candywake

import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.util.SecurityUtils
import org.junit.Assert.*
import org.junit.Test

class ReleaseValidationTest {
    @Test fun portInputValidatesBeforeApplyingDefaults() {
        for (s in listOf("0", "65536", "-1", "12x")) assertFalse(SecurityUtils.isValidPortInput(s))
        for (s in listOf("", " 22 ", "1", "65535")) assertTrue(SecurityUtils.isValidPortInput(s))
        assertEquals(2222, SecurityUtils.safeParsePort(" 2222 ", 22))
    }

    @Test fun storedConfigurationUsesTheSameBoundariesAsTheEditor() {
        val local = WakeConfig(macAddress = "02:00:00:00:00:01", broadcastAddress = "192.168.1.255")
        assertTrue(SecurityUtils.isStorable(local))
        assertFalse(SecurityUtils.isStorable(local.copy(udpPort = 0)))
        assertFalse(SecurityUtils.isStorable(local.copy(broadcastAddress = "999.1.1.255")))
        assertFalse(SecurityUtils.isStorable(local.copy(useUnicast = true)))
        assertFalse(SecurityUtils.isStorable(local.copy(macAddress = "01")))
        val ssh = local.copy(wolMode = WakeConfig.WOL_MODE_SSH, routerHost = "router.lan", sshUsername = "root")
        assertTrue(SecurityUtils.isStorable(ssh))
        assertFalse(SecurityUtils.isStorable(ssh.copy(routerHost = "router lan")))
        assertFalse(SecurityUtils.isStorable(ssh.copy(vyosExtraArgs = "*")))
    }

    @Test fun remoteFieldsAcceptOrdinaryArgumentsAndRejectShellSyntax() {
        assertTrue(SecurityUtils.areSafeRemoteArguments("-i eth0 -p aa:bb:cc:dd:ee:ff"))
        for (s in listOf("*", "#", "\n", "(", ">", "'")) assertFalse(SecurityUtils.areSafeRemoteArguments(s))
        assertFalse(SecurityUtils.isShellSafe("\n"))
        assertFalse(SecurityUtils.isValidWakeTarget("-option"))
        assertTrue(SecurityUtils.isValidWakeTarget("lan.example"))
    }
}
