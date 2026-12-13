package ltd.aibit.candywake.ssh

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import ltd.aibit.candywake.model.WakeConfig
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.milliseconds

@RunWith(AndroidJUnit4::class)
class SshScanTest {
    private lateinit var context: Context
    private lateinit var files: File
    private val config = WakeConfig(wolMode = WakeConfig.WOL_MODE_SSH, routerHost = "127.0.0.1")

    @Before fun setup() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        files = File(target.cacheDir, "ssh-scan-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(target) { override fun getFilesDir(): File = files }
    }
    @After fun cleanup() { files.deleteRecursively() }

    @Test fun missingCredentialsUseSharedIssues() = runBlocking {
        val client = OpenWrtSshClient(context)
        assertEquals(WakeProgramScanResult.Problem(SshIssue.MissingCredential(SshAuthMethod.PASSWORD)), client.scanWakePrograms(config))
        assertEquals(WakeProgramScanResult.Problem(SshIssue.MissingCredential(SshAuthMethod.PRIVATE_KEY)),
            client.scanWakePrograms(config.copy(sshAuthMethod = WakeConfig.SSH_AUTH_KEY)))
    }

    @Test fun scanValidatesConnectionFieldsButDoesNotRequireWakeMac() = runBlocking {
        val client = OpenWrtSshClient(context)
        assertEquals(WakeProgramScanResult.Problem(SshIssue.InvalidConfig(SshConfigError.PORT)), client.scanWakePrograms(config.copy(sshPort = 0), "test"))
        val port = ServerSocket(0).use { it.localPort }
        val failure = client.scanWakePrograms(config.copy(sshPort = port), "secret") as WakeProgramScanResult.Problem
        assertTrue(failure.issue is SshIssue.ConnectionFailed)
        assertFalse(failure.toString().contains("secret"))
    }

    @Test fun scanClassifiesMalformedKeyBeforeAuthentication() = runBlocking {
        val result = OpenWrtSshClient(context).scanWakePrograms(config.copy(sshAuthMethod = WakeConfig.SSH_AUTH_KEY),
            privateKeyBytes = "private-key-secret".toByteArray()) as WakeProgramScanResult.Problem
        assertTrue(result.issue is SshIssue.PrivateKeyFailure)
        assertFalse(result.toString().contains("private-key-secret"))
    }

    private fun stalledHandshake(cancel: Boolean) = runBlocking {
        ServerSocket(0).use { server ->
            val accepted = CountDownLatch(1)
            val closed = CompletableDeferred<Boolean>()
            val peer = launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 6500
                    accepted.countDown()
                    try {
                        while (socket.getInputStream().read() != -1) {
                            // 持续读取，直到对端关闭连接。
                        }
                        closed.complete(true)
                    } catch (_: Exception) { closed.complete(false) }
                }
            }
            var result: WakeProgramScanResult? = null
            val job = launch(Dispatchers.IO) {
                result = OpenWrtSshClient(context).scanWakePrograms(config.copy(sshPort = server.localPort), "test")
            }
            assertTrue(accepted.await(5, TimeUnit.SECONDS))
            if (cancel) job.cancel()
            withTimeout(7500.milliseconds) { job.join() }
            if (cancel) {
                assertTrue(job.isCancelled)
                assertNull(result)
            } else {
                assertTrue((result as WakeProgramScanResult.Problem).issue is SshIssue.Timeout)
            }
            assertTrue(withTimeout(7500.milliseconds) { closed.await() })
            peer.join()
        }
    }
    @Test fun scanTimeoutClosesConnection() { stalledHandshake(false) }
    @Test fun scanCancellationClosesConnection() { stalledHandshake(true) }

    private fun parse(output: String): WakeProgramScanResult {
        val parser = OpenWrtSshClient::class.java.getDeclaredMethod("parseWakeProgramProbeOutput", String::class.java)
        parser.isAccessible = true
        return parser.invoke(OpenWrtSshClient(context), output) as WakeProgramScanResult
    }

    @Test fun probeParsingPreservesAllFiveProgramsAndLanFields() {
        val output = """
            __WOL4_SCAN_BEGIN__
            __WOL4_ETHERWAKE__
            /usr/bin/etherwake
            __WOL4_ETHER_WAKE__
            /usr/bin/ether-wake
            __WOL4_WOL__
            /usr/bin/wol
            __WOL4_WAKEONLAN__
            /usr/bin/wakeonlan
            __WOL4_VYOS__
            VYOS_WRAPPER_FOUND
            __WOL4_ROUTE__
            default via 192.168.1.1 dev pppoe-wan
            __WOL4_ADDR__
            2: br-lan inet 192.168.1.1/24 brd 192.168.1.255 scope global br-lan
            __WOL4_SCAN_END__
        """.trimIndent()
        val result = parse(output) as WakeProgramScanResult.Success
        assertEquals(WakeProgram.entries.toSet(), result.candidates.map { it.program }.toSet())
        result.candidates.forEach {
            assertEquals("br-lan", it.interfaceName)
            assertEquals("192.168.1.255", it.targetBroadcast)
            assertEquals(9, it.udpPort)
        }
    }

    @Test fun emptyCandidatesRemainSuccessAndMalformedOutputIsTyped() {
        assertTrue((parse("__WOL4_SCAN_BEGIN__\n__WOL4_SCAN_END__") as WakeProgramScanResult.Success).candidates.isEmpty())
        assertEquals(WakeProgramScanResult.Problem(SshIssue.InvalidProbeOutput), parse("bad output"))
    }

    @Test fun scanTrustWithoutConfirmedFingerprintCannotExecuteCommands() = runBlocking {
        val result = OpenWrtSshClient(context).acceptAndRetryScan(config, SshIssue.HostKeyUnknown(null), "test")
        assertEquals(WakeProgramScanResult.Problem(SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE, SshPhase.HOST_KEY_VERIFY, reason = SshFailureReason.FINGERPRINT_MISMATCH)), result)
        assertFalse(File(files, "known_hosts").exists())
    }
}
