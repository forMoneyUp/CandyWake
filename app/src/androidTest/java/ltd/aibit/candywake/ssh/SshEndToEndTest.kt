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
    @Test fun inspectOnlyAndSkipUntrustedWithoutSendingTwice() = runBlocking {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val client = OpenWrtSshClient(isolated)
        val alias = config.copy(routerHost = "localhost")
        val issue = withContext(Dispatchers.IO) { client.inspectHostKey(alias, 3000) }
        assertTrue(issue is SshIssue.HostKeyUnknown)
        assertEquals(InstrumentationRegistry.getArguments().getString("sshTestFingerprint"),
            (issue as SshIssue.HostKeyUnknown).fingerprint)
        val failed = withContext(Dispatchers.IO) { client.inspectHostKey(alias, 3000, "SHA256:bad") }
        assertTrue(failed is SshIssue.HostKeyStorageFailed)
        assertEquals(listOf(alias.routerHost), client.untrusted(alias))
        val executor = WakeExecutor(isolated)
        val multi = alias.copy(alternateHosts = listOf(config.routerHost))
        assertTrue(executor.authenticator.savePassword(config.id, password))
        var sends = 0
        val result = executor.execute(multi, null) { sends++ }
        assertTrue(result is WakeExecutor.Result.Success)
        assertEquals(1, sends)
        assertEquals(listOf(alias.routerHost), client.untrusted(alias))
        val visited = mutableListOf<String>()
        assertNull(executor.authenticator.tryHosts(multi, remember = true) {
            visited += it.routerHost
            if (visited.size == 1) SshIssue.LocalNetworkPermissionDenied else null
        })
        assertEquals(2, visited.distinct().size)
        visited.clear()
        val changed = SshIssue.HostKeyChanged("SHA256:changed")
        assertSame(changed, executor.authenticator.tryHosts(multi, true) {
            visited += it.routerHost
            changed
        })
        assertEquals(1, visited.size)
        visited.clear()
        val rejection = SshIssue.AuthenticationFailed(SshAuthMethod.PASSWORD)
        assertSame(rejection, executor.authenticator.tryHosts(multi, true) {
            visited += it.routerHost
            rejection
        })
        assertEquals(1, visited.size)
        val routes = SshRoutes(isolated)
        routes.markReviewed(multi, "WIFI")
        assertFalse(routes.reviewed(multi, "CELLULAR"))
        assertTrue(routes.reviewed(multi))
        assertFalse(routes.reviewed(multi.copy(sshPort = 23)))
        assertFalse(routes.reviewed(multi.copy(alternateHosts = listOf("new.example"))))
        assertFalse(routes.reviewed(multi.copy(sshPort = 23), "WIFI"))
        assertTrue(routes.reviewed(multi, "WIFI"))
    }

    @Test fun reviewIsScopedAndBatchReadNeverGrantsTrustToAnotherPort() {
        val app = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val client = OpenWrtSshClient(app)
        val aliases = mutableListOf("localhost", "example.invalid")
        val multi = config.copy(alternateHosts = aliases)
        val routes = SshRoutes(app)
        routes.markReviewed(multi, "WIFI")
        assertTrue(routes.alreadyReviewed(multi))
        assertFalse(routes.alreadyReviewed(multi.copy(sshUsername = "new-user")))
        assertFalse(routes.alreadyReviewed(multi.copy(id = "other")))
        assertTrue(SshRoutes(app).reviewed(multi))
        assertEquals(aliases, client.untrusted(multi))
        val otherPort = multi.copy(sshPort = multi.sshPort - 1)
        assertFalse(routes.alreadyReviewed(otherPort))
        assertEquals(listOf(config.routerHost) + aliases, client.untrusted(otherPort))
        aliases[0] = "changed.invalid"
        assertFalse(routes.alreadyReviewed(multi))
        routes.forget(multi.id)
        assertFalse(SshRoutes(app).reviewed(multi.copy(alternateHosts = listOf("localhost", "example.invalid"))))
        assertTrue(client.untrusted(config).isEmpty())
    }

    @Test fun unchangedOrStaleHintCannotRewriteTheCredentialFile() {
        val app = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val store = ltd.aibit.candywake.security.SshCredentialStore(app)
        assertTrue(store.savePassword(config.id, password))
        val revision = store.snapshot().getProperty("revision." + config.id)
        val key = store.preferenceKey(config)
        store.recordMethod(config.id, key, revision, WakeConfig.SSH_AUTH_PASSWORD)
        val file = File(dir, "wol4_ssh_credentials.properties")
        val inode = android.system.Os.stat(file.path).st_ino
        store.recordMethod(config.id, key, revision, WakeConfig.SSH_AUTH_PASSWORD)
        store.recordMethod(config.id, key, "expired", WakeConfig.SSH_AUTH_KEY)
        store.pruneMethods(config.id, config)
        assertEquals(inode, android.system.Os.stat(file.path).st_ino)
        assertEquals(password, store.getPassword(config.id))
        assertEquals("1", store.snapshot().getProperty(key))
        store.pruneMethods(config.id, config.copy(sshPort = config.sshPort - 1))
        assertFalse(store.snapshot().containsKey(key))
        assertEquals(password, store.getPassword(config.id))
    }

    @Test fun bothPasswordlessKeysAreDeferredInHistoryOrderAcrossEndpoints() = runBlocking {
        val app = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val auth = WakeAuthenticator(app)
        val store = ltd.aibit.candywake.security.SshCredentialStore(app)
        val c = config.copy(sshAuthMethod = 6)
        val other = c.copy(routerHost = "localhost")
        store.recordMethod(c.id, store.preferenceKey(other), null, WakeConfig.SSH_AUTH_KEY)
        val client = OpenWrtSshClient(app)
        val round = WakeAuthenticator.RoundSecrets()
        try {
            for (endpoint in listOf(c, other)) {
                val failed = auth.tryCredentials(endpoint, client = client, round = round, useHistory = true) { pass, bytes ->
                    assertNull(pass)
                    assertNull(bytes)
                    assertEquals(if (endpoint == c) listOf(4, 2) else listOf(2, 4), client.extraKeys.map { it.source })
                    assertTrue(client.extraKeys.none { it.used })
                    SshIssue.ConnectionFailed(SshPhase.CONNECT, "ConnectException")
                }
                assertTrue(failed is SshIssue.ConnectionFailed)
                assertTrue(client.extraKeys.isEmpty())
            }
        } finally { round.close() }
    }

    @Test fun fallbackAndTerminalOutcomes() = runBlocking {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val auth = WakeAuthenticator(isolated)
        val executor = WakeExecutor(isolated)
        // adb reverse may accept all IPv4 loopback aliases. Use a nonexistent link-local zone.
        val multi = config.copy(routerHost = "fe80::1%cwMissing", alternateHosts = listOf(config.routerHost))
        assertTrue(auth.savePassword(config.id, password))
        var sends = 0
        val first = executor.execute(multi, null) { sends++ }
        assertTrue(first.toString(), first is WakeExecutor.Result.Success)
        assertEquals(config.routerHost, (first as WakeExecutor.Result.Success).sshHost)
        assertEquals(WakeConfig.SSH_AUTH_PASSWORD, first.authenticatedWith)
        assertEquals(1, sends)
        val order = mutableListOf<String>()
        auth.tryHosts(multi, false) { order += it.routerHost; null }
        assertEquals(listOf(config.routerHost), order)
        val unknown = executor.execute(multi.copy(sshUsername = "unknown"), null) { sends++ }
        assertTrue((unknown as WakeExecutor.Result.SshProblem).issue is SshIssue.CommandResultUnknown)
        assertEquals(2, sends)
        val steps = ltd.aibit.candywake.diagnoseDevice(isolated, multi.copy(sshUsername = "scan_ok")).toList()
        val probes = steps.single { it.probes.isNotEmpty() }.probes
        assertEquals(listOf(multi.routerHost, config.routerHost), probes.map { it.host })
        assertNotNull(probes.first().issue)
        assertNull(probes.last().issue)
        assertTrue(File(dir, "known_hosts").delete())
        val question = executor.execute(multi) as WakeExecutor.Result.SshProblem
        assertTrue(question.issue is SshIssue.HostKeyUnknown)
        assertEquals(config.routerHost, question.endpoint?.routerHost)
        assertTrue(question.endpoint!!.alternateHosts.isEmpty())
    }

    @Test fun methodHintsFollowTheEndpointAndCredentialRevision() = runBlocking {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val store = ltd.aibit.candywake.security.SshCredentialStore(isolated)
        val auth = WakeAuthenticator(isolated)
        val all = config.copy(sshAuthMethod = 7)
        val key = store.preferenceKey(all)
        val revision = "revision." + all.id
        assertTrue(auth.savePassword(all.id, password))
        val original = store.snapshot().getProperty(revision)
        assertNotNull(original)
        store.recordMethod(all.id, key, original, WakeConfig.SSH_AUTH_KEY)
        val client = OpenWrtSshClient(isolated)
        suspend fun order(target: WakeConfig, preferFile: Boolean) {
            val result = auth.tryCredentials(target, client = client, useHistory = true) { _, _ ->
                assertEquals(preferFile, client.preferKeys)
                assertEquals(if (preferFile) WakeConfig.SSH_AUTH_KEY else WakeConfig.SSH_AUTH_MANUAL,
                    client.extraKeys.first().source)
                assertTrue(client.extraKeys.none { it.used })
                SshIssue.ConnectionFailed(SshPhase.CONNECT, "ConnectException")
            }
            assertTrue(result is SshIssue.ConnectionFailed)
        }
        order(all, true)
        order(all.copy(routerHost = "localhost"), false)
        order(all.copy(sshPort = all.sshPort - 1), false)
        order(all.copy(sshUsername = "changed"), false)
        assertTrue(auth.savePassword(all.id, "another-test-only"))
        store.recordMethod(all.id, key, original, WakeConfig.SSH_AUTH_KEY)
        assertFalse(store.snapshot().containsKey(key))
        order(all, false)
        val updated = store.snapshot().getProperty(revision)
        store.recordMethod(all.id, key, updated, WakeConfig.SSH_AUTH_KEY)
        auth.savePrivateKeyUri(all.id, android.net.Uri.fromFile(File(dir, "test-key")).toString())
        order(all, false)
        auth.clearPrivateKey(all.id)
    }

    @Test fun confirmedHostResumesStoredPolicyWithoutCarryingTheSavedPassword() = runBlocking {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val executor = WakeExecutor(isolated)
        val target = config.copy(sshAuthMethod = WakeConfig.SSH_AUTH_PASSWORD or WakeConfig.SSH_AUTH_MANUAL)
        assertTrue(executor.authenticator.savePassword(target.id, password))
        assertTrue(File(dir, "known_hosts").delete())
        val prompt = executor.execute(target) as WakeExecutor.Result.SshProblem
        assertTrue(prompt.issue is SshIssue.HostKeyUnknown)
        assertEquals("", prompt.password)
        val result = executor.acceptAndRetry(target, prompt.issue as SshIssue.HostKeyUnknown)
        assertTrue(result.toString(), result is WakeExecutor.Result.Success)
        assertEquals(WakeConfig.SSH_AUTH_PASSWORD, (result as WakeExecutor.Result.Success).authenticatedWith)
    }

    @Test fun orderedCredentialsAndLegacySelection() = runBlocking {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
        }
        val auth = WakeAuthenticator(isolated)
        val pair = com.jcraft.jsch.KeyPair.genKeyPair(com.jcraft.jsch.JSch(), com.jcraft.jsch.KeyPair.RSA, 2048)
        val pem = try {
            java.io.ByteArrayOutputStream().also { pair.writePrivateKey(it) }.toString("UTF-8")
        } finally { pair.dispose() }
        val file = File(dir, "sample")
        file.writeText("separate file")
        val uri = android.net.Uri.fromFile(file).toString()
        val all = config.copy(sshAuthMethod = 7)
        assertTrue(auth.savePassword(config.id, password))
        assertTrue(auth.saveManualKey(config.id, pem))
        assertFalse(auth.saveManualKey(config.id, "unrecognized"))
        assertFalse(File(dir, "wol4_ssh_credentials.properties").readText().contains(pem.lines()[1]))
        val client = OpenWrtSshClient(isolated)
        assertNull(auth.tryCredentials(all, fileUri = uri, client = client) { pass, bytes ->
            assertEquals(password, pass)
            assertNull(bytes)
            val (manual, imported) = client.extraKeys
            assertFalse(manual.used)
            assertFalse(imported.used)
            assertNotNull(manual.publicKeyBlob)
            assertFalse(imported.used)
            // File contents are deliberately invalid. The second identity is read only on demand.
            assertNull(imported.publicKeyBlob)
            assertTrue(imported.issue is SshIssue.PrivateKeyFailure)
            null
        })
        assertTrue(client.extraKeys.isEmpty())
        file.writeText(pem)
        assertNull(auth.tryCredentials(all, fileUri = uri, client = client) { _, _ ->
            val (manual, imported) = client.extraKeys
            assertNotNull(manual.publicKeyBlob)
            assertNull(imported.publicKeyBlob)
            assertNull(imported.issue)
            null
        })
        // An unreachable address must not require another decrypt or file read.
        val round = WakeAuthenticator.RoundSecrets()
        val first = config.copy(sshAuthMethod = WakeConfig.SSH_AUTH_MANUAL)
        var borrowed: ByteArray? = null
        try {
            assertTrue(auth.tryCredentials(first, client = client, round = round) { _, bytes ->
                borrowed = requireNotNull(bytes)
                SshIssue.ConnectionFailed(SshPhase.CONNECT, "ConnectException")
            } is SshIssue.ConnectionFailed)
            assertNull(auth.tryCredentials(first, client = client, round = round) { _, bytes ->
                assertSame(borrowed, bytes)
                assertTrue(bytes!!.any { it != 0.toByte() })
                null
            })
        } finally {
            round.close()
        }
        assertTrue(borrowed!!.all { it == 0.toByte() })
        file.writeText("separate file")
        assertNull(auth.tryCredentials(config.copy(sshAuthMethod = 2), fileUri = uri, client = client) { pass, bytes ->
            assertNull(pass)
            assertEquals("separate file", bytes?.decodeToString())
            assertTrue(client.extraKeys.isEmpty())
            null
        })
        auth.clearManualKey(config.id)
        assertFalse(auth.hasManualKey(config.id))
        assertEquals(password, auth.getPassword(config.id))
        assertTrue(file.exists())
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
