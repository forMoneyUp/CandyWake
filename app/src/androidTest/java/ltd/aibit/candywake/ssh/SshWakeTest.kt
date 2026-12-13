package ltd.aibit.candywake.ssh

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ServerSocket
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import ltd.aibit.candywake.R
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.wake.WakeExecutor
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SshWakeTest {
    private lateinit var context: Context
    private lateinit var testFiles: File
    private val config = WakeConfig(wolMode = WakeConfig.WOL_MODE_SSH,
        macAddress = "00:11:22:33:44:55", routerHost = "127.0.0.1")

    @Before fun setup() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        testFiles = File(target.cacheDir, "ssh-phase12-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = testFiles
        }
    }

    @After fun cleanup() { testFiles.deleteRecursively() }

    @Test fun invalidConfigurationIsTypedBeforeConnecting() = runBlocking {
        val result = OpenWrtSshClient(context).wake(config.copy(sshPort = 0), "test")
        assertEquals(SshExecutionResult.Problem(SshIssue.InvalidConfig(SshConfigError.PORT)), result)
        assertFalse(File(testFiles, "known_hosts").exists())
    }

    @Test fun unsafeCommandInputsAreRejectedByBothWakeEntrypoints() = runBlocking {
        val client = OpenWrtSshClient(context)
        val invalid = listOf(
            config.copy(ethExtraArgs = "-b; test") to SshConfigError.ARGS_UNSAFE,
            config.copy(vyosExtraArgs = "a".repeat(33)) to SshConfigError.ARGS_TOO_LONG,
            config.copy(merlinInterface = "bad iface") to SshConfigError.BASE_FIELD_UNSAFE,
            config.copy(wolTargetBroadcast = "bad|target") to SshConfigError.BASE_FIELD_UNSAFE,
            config.copy(sshWakeMethod = WakeConfig.WAKE_METHOD_WOL, wolUdpPort = 0) to SshConfigError.PORT,
            config.copy(macAddress = "") to SshConfigError.MAC
        )
        for ((input, reason) in invalid) {
            val expected = SshExecutionResult.Problem(SshIssue.InvalidConfig(reason))
            assertEquals(expected, client.wake(input, "test"))
            assertEquals(expected, client.wakeWithPrivateKey(input, byteArrayOf(1)))
        }
        assertFalse(File(testFiles, "known_hosts").exists())
    }

    @Test fun missingCredentialsAreNotAuthenticationRejections() = runBlocking {
        val client = OpenWrtSshClient(context)
        assertEquals(SshExecutionResult.Problem(SshIssue.MissingCredential(SshAuthMethod.PASSWORD)), client.wake(config, ""))
        assertEquals(SshExecutionResult.Problem(SshIssue.MissingCredential(SshAuthMethod.PRIVATE_KEY)), client.wakeWithPrivateKey(config, byteArrayOf()))
    }

    @Test fun malformedPrivateKeyIsTypedWithoutLeakingKeyMaterial() = runBlocking {
        val result = OpenWrtSshClient(context).wakeWithPrivateKey(config, "invalid-private-key-secret".toByteArray())
        assertTrue((result as SshExecutionResult.Problem).issue is SshIssue.PrivateKeyFailure)
        assertFalse(result.toString().contains("invalid-private-key-secret"))
    }

    @Test fun refusedConnectionIsNotPasswordFailure() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val result = OpenWrtSshClient(context).wake(config.copy(sshPort = port), "test-only-secret")
        assertTrue((result as SshExecutionResult.Problem).issue is SshIssue.ConnectionFailed)
        assertFalse(result.toString().contains("test-only-secret"))
    }

    @Test fun stalledSshHandshakeTimesOutAndClosesSocket() = runBlocking {
        ServerSocket(0).use { server ->
            val closed = CompletableDeferred<Boolean>()
            val peer = launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 6500
                    try {
                        while (socket.getInputStream().read() != -1) { }
                        closed.complete(true)
                    } catch (_: Exception) { closed.complete(false) }
                }
            }
            val result = withContext(Dispatchers.IO) {
                OpenWrtSshClient(context).wake(config.copy(sshPort = server.localPort), "test")
            }
            assertEquals(SshExecutionResult.Problem(SshIssue.Timeout(SshPhase.CONNECT)), result)
            assertTrue(withTimeout(7500) { closed.await() })
            peer.join()
        }
    }

    @Test fun cancellationDuringHandshakePropagatesAndClosesSocket() = runBlocking {
        ServerSocket(0).use { server ->
            val accepted = CountDownLatch(1)
            val closed = CompletableDeferred<Boolean>()
            val peer = launch(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 6500
                    accepted.countDown()
                    try {
                        while (socket.getInputStream().read() != -1) { }
                        closed.complete(true)
                    } catch (_: Exception) { closed.complete(false) }
                }
            }
            var returnedNormally = false
            val clientJob = launch(Dispatchers.IO) {
                OpenWrtSshClient(context).wake(config.copy(sshPort = server.localPort), "test")
                returnedNormally = true
            }
            assertTrue(accepted.await(5, TimeUnit.SECONDS))
            clientJob.cancel()
            withTimeout(7500) { clientJob.join() }
            assertTrue(clientJob.isCancelled)
            assertFalse(returnedNormally)
            assertTrue(withTimeout(7500) { closed.await() })
            peer.join()
        }
    }

    // 验证结构化问题贯穿执行层，不再按成功文案判断。
    private fun mapResult(result: SshExecutionResult, key: ByteArray? = null): WakeExecutor.Result {
        val executor = WakeExecutor(context)
        val method = WakeExecutor::class.java.getDeclaredMethod("mapSshResult",
            SshExecutionResult::class.java, String::class.java, ByteArray::class.java)
        method.isAccessible = true
        return method.invoke(executor, result, "", key) as WakeExecutor.Result
    }

    @Test fun failingOutputContainingLocalizedSuccessTextRemainsFailure() {
        val output = context.getString(R.string.ssh_exec_success) + "\n" + context.getString(R.string.ssh_key_auth_success)
        assertTrue((mapResult(SshExecutionResult.Problem(SshIssue.CommandFailed(1, output, "failed"))) as WakeExecutor.Result.SshProblem).issue is SshIssue.CommandFailed)
    }

    @Test fun commandSuccessKeepsExistingLocalizedWolSemantics() {
        val result = mapResult(SshExecutionResult.Success("sent", "warning")) as WakeExecutor.Result.Success
        assertTrue(result.message.startsWith(context.getString(R.string.ssh_exec_success)))
        assertTrue(result.message.contains("sent"))
        assertTrue(result.message.contains("warning"))
        val keyResult = mapResult(SshExecutionResult.Success("", ""), byteArrayOf(1)) as WakeExecutor.Result.Success
        assertEquals(context.getString(R.string.ssh_key_auth_success), keyResult.message)
    }

    @Test fun authenticationAndFingerprintProblemsRemainTyped() {
        for (issue in listOf(
            SshIssue.AuthenticationFailed(SshAuthMethod.PASSWORD),
            SshIssue.AuthenticationFailed(SshAuthMethod.PRIVATE_KEY),
            SshIssue.HostKeyUnknown("SHA256:test"),
            SshIssue.HostKeyChanged("SHA256:changed")
        )) {
            assertSame(issue, (mapResult(SshExecutionResult.Problem(issue)) as WakeExecutor.Result.SshProblem).issue)
        }
    }

    @Test fun onlyHostConfirmationRetainsOperationKeyAndDiagnosticsExcludeCredentials() {
        val key = "private-key-secret".toByteArray()
        val host = mapResult(SshExecutionResult.Problem(SshIssue.HostKeyUnknown("SHA256:test")), key) as WakeExecutor.Result.SshProblem
        assertSame(key, host.privateKeyBytes)
        assertFalse(host.toString().contains("private-key-secret"))
        val failure = mapResult(SshExecutionResult.Problem(SshIssue.AuthenticationFailed(SshAuthMethod.PRIVATE_KEY)), key) as WakeExecutor.Result.SshProblem
        assertNull(failure.privateKeyBytes)
        assertEquals("", failure.password)
    }

    @Test fun confirmedHostKeyRepositoryRejectsDifferentRealKey() {
        val publicKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public as RSAPublicKey
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { data ->
            for (part in listOf("ssh-rsa".toByteArray(), publicKey.publicExponent.toByteArray(), publicKey.modulus.toByteArray())) {
                data.writeInt(part.size)
                data.write(part)
            }
        }
        val key = buffer.toByteArray()
        val jsch = JSch()
        val fingerprint = HostKey("localhost", key).getFingerPrint(jsch)
        val delegate = FileHostKeyRepository(File(testFiles, "known_hosts"))
        val constructor = Class.forName("ltd.aibit.candywake.ssh.ConfirmedHostKeyRepository")
            .getDeclaredConstructor(FileHostKeyRepository::class.java, JSch::class.java, String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val wrong = constructor.newInstance(delegate, jsch, "SHA256:different", false) as HostKeyRepository
        assertEquals(HostKeyRepository.CHANGED, wrong.check("localhost", key))
        assertFalse(File(testFiles, "known_hosts").exists())
        val correct = constructor.newInstance(delegate, jsch, fingerprint, false) as HostKeyRepository
        assertEquals(HostKeyRepository.OK, correct.check("localhost", key))
        val disk = JSch().apply { setKnownHosts(File(testFiles, "known_hosts").absolutePath) }
        assertEquals(HostKeyRepository.OK, disk.hostKeyRepository.check("localhost", key))

    }
}
