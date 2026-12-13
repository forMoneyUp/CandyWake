package ltd.aibit.candywake.ssh

import android.content.Context
import android.content.ContextWrapper
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.wake.*
import org.junit.*
import org.junit.Assert.*

/** Uses a real encrypted SSH-2 loopback server over adb reverse; missing fixture is a failure. */
class SshEndToEndTest {
    private lateinit var context: Context
    private lateinit var dir: File
    private lateinit var config: WakeConfig
    private val password = "batch3-test-only"

    @Before fun setup() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val port = requireNotNull(args.getString("sshTestPort")) { "SSH fixture required" }.toInt()
        val fingerprint = requireNotNull(args.getString("sshTestFingerprint"))
        dir = File(instrumentation.targetContext.cacheDir, "ssh-e2e-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(instrumentation.targetContext) { override fun getFilesDir() = dir }
        config = WakeConfig(wolMode = WakeConfig.WOL_MODE_SSH, macAddress = "00:11:22:33:44:55",
            routerHost = "127.0.0.1", sshPort = port, sshUsername = "normal")
        val issue = OpenWrtSshClient(context).acceptAndSaveHostKey(config, password, expectedFingerprint = fingerprint)
        assertNull("Real fingerprint trust failed: $issue", issue)
        assertTrue(File(dir, "known_hosts").length() > 0)
    }
    @After fun cleanup() { dir.deleteRecursively() }
    private suspend fun wake(mode: String) = withContext(Dispatchers.IO) {
        OpenWrtSshClient(context).wake(config.copy(sshUsername = mode), password)
    }
    private suspend fun scan(mode: String) = withContext(Dispatchers.IO) {
        OpenWrtSshClient(context).scanWakePrograms(config.copy(sshUsername = mode), password)
    }
    // Time the real executor, including stored-password authentication, on loopback only.
    // Normal regression runs use one sample. Use -e wakeSamples 31 for a distribution.
    @Test fun loopbackExecutorDeliversUdpAndAuthenticatedSsh() = runBlocking {
        val samples = InstrumentationRegistry.getArguments().getString("wakeSamples")?.toInt() ?: 1
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val store = WakeConfigDataStore(app)
        val previous = store.wakeOptimizationEnabled.first()
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val auth = WakeAuthenticator(isolated)
        suspend fun measure(mode: String, executor: WakeExecutor, target: WakeConfig, check: () -> Unit) {
            repeat(if (samples > 1) samples + 4 else 1) { i ->
                var pss = 0L
                var sends = 0
                val start = SystemClock.elapsedRealtimeNanos()
                val result = executor.execute(target, null) {
                    sends++
                    if (i == 3) pss = Debug.getPss() // Separate sample, excluded from timings.
                }
                val micros = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                assertTrue("$mode: $result", result is WakeExecutor.Result.Success)
                assertEquals(1, sends)
                check()
                if (i >= 3) Log.i("CandyWakePerf", "$mode sample=${i - 3} us=$micros pssKiB=$pss")
            }
        }
        try {
            if (previous) store.setWakeOptimizationEnabled(false)
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { socket ->
                socket.soTimeout = 1500
                val local = WakeConfig(macAddress = config.macAddress, useUnicast = true,
                    unicastAddress = "127.0.0.1", udpPort = socket.localPort)
                val magic = ByteArray(102) { if (it < 6) -1 else ((it % 6) * 0x11).toByte() }
                measure("udp", WakeExecutor(app), local) {
                    val packet = DatagramPacket(ByteArray(103), 103)
                    socket.receive(packet)
                    assertArrayEquals(magic, packet.data.copyOf(packet.length))
                }
            }
            assertTrue(auth.savePassword(config.id, password))
            measure("ssh", WakeExecutor(isolated), config) {}
        } finally {
            if (previous) store.setWakeOptimizationEnabled(true)
            auth.clearPassword(config.id)
        }
    }

    @Test fun diagnosticsReportTrustAuthenticationAndIncompleteProbeWithoutSavingTrust() = runBlocking {
        val auth = WakeAuthenticator(context)
        val hosts = File(dir, "known_hosts")
        val trusted = hosts.readBytes()
        suspend fun diagnose() = ltd.aibit.candywake.diagnoseDevice(context,
            config.copy(sshUsername = "scan_ok")).toList().last()
        try {
            assertTrue(auth.savePassword(config.id, password))
            assertEquals(ltd.aibit.candywake.CheckState.Unknown, diagnose().state)
            assertTrue(auth.savePassword(config.id, "incorrect-test-password"))
            assertTrue(diagnose().issue is SshIssue.AuthenticationFailed)
            assertArrayEquals(trusted, hosts.readBytes())
            val alternate = com.jcraft.jsch.KeyPair.genKeyPair(com.jcraft.jsch.JSch(), com.jcraft.jsch.KeyPair.RSA, 2048)
            try {
                val host = hosts.readText().trim().substringBefore(" ")
                val key = android.util.Base64.encodeToString(alternate.publicKeyBlob, android.util.Base64.NO_WRAP)
                val changed = "$host ssh-rsa $key\n"
                hosts.writeText(changed)
                assertTrue(diagnose().issue is SshIssue.HostKeyChanged)
                assertEquals(changed, hosts.readText())
            } finally {
                alternate.dispose()
            }
            assertTrue(hosts.delete())
            assertTrue(diagnose().issue is SshIssue.HostKeyUnknown)
            assertFalse(hosts.exists())
        } finally {
            auth.clearPassword(config.id)
        }
    }

    @Test fun stdoutFourMiBDrainsWithoutChannelBlocking() = runBlocking {
        assertEquals(SshExecutionResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDOUT, WAKE_OUTPUT_LIMIT)), wake("stdout"))
    }
    @Test fun stderrFourMiBDrainsWithoutChannelBlocking() = runBlocking {
        assertEquals(SshExecutionResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDERR, WAKE_OUTPUT_LIMIT)), wake("stderr"))
    }
    @Test fun simultaneousStdoutAndStderrDrainWithoutChannelBlocking() = runBlocking {
        assertEquals(SshExecutionResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDOUT, WAKE_OUTPUT_LIMIT)), wake("both"))
    }
    @Test fun scanStdoutFourMiBCannotBecomeCompleteSuccess() = runBlocking {
        assertEquals(WakeProgramScanResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDOUT, SCAN_OUTPUT_LIMIT)), scan("scan_stdout"))
    }
    @Test fun scanStderrFourMiBCannotBecomeCompleteSuccess() = runBlocking {
        assertEquals(WakeProgramScanResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDERR, WAKE_OUTPUT_LIMIT)), scan("scan_stderr"))
    }
    @Test fun missingExitStatusIsUnknownAndNotAuthenticationRetry() = runBlocking {
        val result = wake("unknown") as SshExecutionResult.Problem
        assertTrue(result.issue is SshIssue.CommandResultUnknown)
        assertEquals(SshFailureReason.NO_EXIT_STATUS, (result.issue as SshIssue.CommandResultUnknown).reason)
        assertNull(context.sshAuthRequest(result.issue, AuthOwner.HOME, {}))
    }
    @Test fun positiveExitCodeIsExplicitCommandFailureAndZeroRemainsSuccess() = runBlocking {
        val failure = (wake("failed") as SshExecutionResult.Problem).issue as SshIssue.CommandFailed
        assertEquals(7, failure.exitCode)
        assertTrue(wake("normal") is SshExecutionResult.Success)
        assertTrue(scan("scan_ok") is WakeProgramScanResult.Success)
    }
    @Test fun commandTimeoutIsUnknownAndDoesNotRetry() = runBlocking {
        val result = wake("hold") as SshExecutionResult.Problem
        assertTrue(result.issue is SshIssue.CommandResultUnknown)
        assertEquals(SshFailureReason.TIMEOUT, (result.issue as SshIssue.CommandResultUnknown).reason)
        assertNull(context.sshAuthRequest(result.issue, AuthOwner.HOME, {}))
    }
}
