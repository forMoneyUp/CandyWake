package ltd.aibit.candywake

import androidx.compose.runtime.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ssh.*
import ltd.aibit.candywake.wake.WakeAuthenticator
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

class DeviceDiagnosticsAndroidTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val config = WakeConfig(macAddress = "02:00:00:00:00:01", useUnicast = true,
        unicastAddress = "127.0.0.1", routerHost = "127.0.0.1")

    @Test fun localChecksResolveWithoutSendingUdp() = runBlocking {
        DatagramSocket(0, InetAddress.getLoopbackAddress()).use { receiver ->
            val findings = diagnoseDevice(context, config.copy(udpPort = receiver.localPort)).toList()
            assertEquals(R.string.diag_resolved, findings.last().detail)
            receiver.soTimeout = 200
            try {
                receiver.receive(DatagramPacket(ByteArray(256), 256))
                fail("Diagnostics sent a UDP packet")
            } catch (_: SocketTimeoutException) { }
        }
        assertEquals(R.string.unicast_unconfigured,
            diagnoseDevice(context, config.copy(unicastAddress = "")).toList().last().detail)
    }

    @Test fun missingCredentialStopsBeforeProbeAndInvalidConfigStopsBeforeNetwork() = runBlocking {
        val ssh = config.copy(wolMode = WakeConfig.WOL_MODE_SSH)
        for ((mode, method) in listOf(WakeConfig.SSH_AUTH_PASSWORD to SshAuthMethod.PASSWORD,
            WakeConfig.SSH_AUTH_KEY to SshAuthMethod.PRIVATE_KEY)) {
            assertEquals(SshIssue.MissingCredential(method),
                diagnoseDevice(context, ssh.copy(sshAuthMethod = mode)).toList().last().issue)
        }
        assertEquals(listOf(Finding(CheckState.Failed, R.string.mac_invalid)),
            diagnoseDevice(context, ssh.copy(macAddress = "invalid")).toList())
    }

    @Test fun closingDialogDisconnectsStalledSession() {
        val auth = WakeAuthenticator(context)
        assertTrue(auth.savePassword(config.id, "loopback-test"))
        try {
            ServerSocket(0, 1, InetAddress.getByName(config.routerHost)).use { server ->
                server.soTimeout = 5000
                val ssh = config.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshPort = server.localPort)
                compose.setContent {
                    var open by remember { mutableStateOf(true) }
                    if (open) {
                        val scope = rememberCoroutineScope()
                        val run = remember { DiagnosticRun(context, ssh, scope) }
                        androidx.compose.runtime.DisposableEffect(run) {
                            run.start()
                            onDispose { run.close() }
                        }
                        DeviceDiagnosticDialog(run, onClose = { open = false }, onEdit = {})
                    }
                }
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val title = context.getString(R.string.device_diagnostics)
                    compose.onNodeWithText(title).assertExists()
                    compose.onNodeWithText(context.getString(R.string.close)).performClick()
                    compose.onNodeWithText(title).assertDoesNotExist()
                    while (socket.getInputStream().read() != -1) { }
                }
            }
        } finally {
            auth.clearPassword(config.id)
        }
    }
}
