package ltd.aibit.candywake.wake

import ltd.aibit.candywake.util.readCancellable
import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.ServerSocket
import java.net.DatagramSocket
import java.net.DatagramPacket
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CancellationException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.LanScanner
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.security.CrossProcessFileStore
import ltd.aibit.candywake.security.SshCredentialStore
import ltd.aibit.candywake.ssh.*
import org.junit.Assert.*
import org.junit.Test

class Batch3Test {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun onlyRequestedCredentialsOpenLegacyPreferencesAndOnlyOnce() {
        val name = "credential-migration-${UUID.randomUUID()}"
        val dir = File(context.cacheDir, name).apply { mkdirs() }
        val legacy = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val opened = mutableListOf<String>()
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = dir
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                opened += name
                return legacy
            }
        }
        try {
            val uri = "content://example.invalid/test-key"
            assertTrue(legacy.edit().putString("private_key_uri_device_A", uri).commit())
            val auth = WakeAuthenticator(isolated)
            assertTrue(auth.authenticate(WakeConfig()) is WakeAuthenticator.Result.Ready)
            assertTrue(opened.isEmpty())
            assertEquals(uri, auth.getPrivateKeyUri("A"))
            assertEquals(listOf("wol4_ssh_private_key"), opened)
            assertTrue(legacy.edit().clear().commit())
            assertEquals(uri, WakeAuthenticator(isolated).getPrivateKeyUri("A"))
            assertEquals(1, opened.size)
            assertFalse(auth.hasPassword("A"))
            assertEquals(listOf("wol4_ssh_private_key", "wol4_ssh_credentials"), opened)
        } finally {
            context.deleteSharedPreferences(name)
            dir.deleteRecursively()
        }
    }

    @Test fun corruptStoredCredentialRetainsDecryptStageWithoutLeakingValueAndStillPromptsPassword() {
        val id = UUID.randomUUID().toString()
        val secret = "secret-corrupt-ciphertext"
        CrossProcessFileStore(context, "wol4_ssh_credentials.properties").update {
            it["ssh_password_device_$id"] = secret
            it["ssh_password_iv_device_$id"] = "invalid"
        }
        try {
            val result = WakeAuthenticator(context).authenticate(WakeConfig(id = id, wolMode = WakeConfig.WOL_MODE_SSH)) as WakeAuthenticator.Result.Problem
            val issue = result.issue as SshIssue.CredentialFailure
            assertEquals(SshPhase.CREDENTIAL_DECRYPT, issue.phase)
            assertFalse(issue.toString().contains(secret))
            assertTrue(context.sshAuthRequest(issue, AuthOwner.HOME, {}) is AuthRequest.Password)
        } finally { SshCredentialStore(context).clearPassword(id) }
    }

    @Test fun incompleteCredentialIsReadFailureNotMissingPassword() {
        val id = UUID.randomUUID().toString()
        CrossProcessFileStore(context, "wol4_ssh_credentials.properties").update {
            it["ssh_password_device_$id"] = "test-only"
        }
        try {
            var issue: SshIssue? = null
            assertNull(SshCredentialStore(context).getPassword(id) { issue = it })
            assertEquals(SshIssue.CredentialFailure(SshPhase.CREDENTIAL_READ, "IncompleteCredential", SshFailureReason.INVALID_DATA), issue)
        } finally { SshCredentialStore(context).clearPassword(id) }
    }

    @Test fun privateKeyReaderFailureRetainsActualReadStage() = runBlocking {
        try { context.readSshPrivateKey("file:///this-test-file-does-not-exist"); fail("Missing file must fail") }
        catch (e: Exception) {
            val issue = classifySshFailure(e, SshPhase.PRIVATE_KEY_READ, SshAuthMethod.PRIVATE_KEY) as SshIssue.PrivateKeyFailure
            assertEquals(SshPhase.PRIVATE_KEY_READ, issue.phase)
            assertEquals(SshFailureReason.UNAVAILABLE, issue.reason)
            assertFalse(issue.toString().contains("this-test-file"))
        }
    }

    @Test fun preInterruptedLanAndUdpOperationsDoNotReturnBusinessFailure() {
        for (operation in listOf<suspend () -> Any?>(
            { LanScanner.scan(context) },
            { WakeExecutor(context).execute(WakeConfig(macAddress = "00:11:22:33:44:55", broadcastAddress = "127.0.0.1")) }
        )) {
            val failure = AtomicReference<Throwable?>()
            val thread = Thread {
                try { Thread.currentThread().interrupt(); runBlocking { operation() }; failure.set(AssertionError("Cancellation swallowed")) }
                catch (e: Throwable) { if (e !is CancellationException && e !is InterruptedException) failure.set(e) }
                finally { Thread.interrupted() }
            }
            thread.start(); thread.join(6000)
            assertFalse(thread.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }

    @Test fun udpCancellationDuringOptimizationReleasesSocketAndSkipsSecondPacket() = runBlocking {
        val store = WakeConfigDataStore(context)
        val previous = store.wakeOptimizationEnabled.first()
        val socket = DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1")).apply { soTimeout = 700 }
        try {
            store.setWakeOptimizationEnabled(true)
            val job = async(Dispatchers.IO) { WakeExecutor(context).execute(WakeConfig(
                macAddress = "00:11:22:33:44:55", useUnicast = true, unicastAddress = "127.0.0.1", udpPort = socket.localPort)) }
            val bytes = ByteArray(200); val first = DatagramPacket(bytes, bytes.size)
            withContext(Dispatchers.IO) { socket.receive(first) }
            assertEquals(102, first.length)
            job.cancel()
            try { job.await(); fail("Cancelled UDP must not return ordinary result") } catch (_: CancellationException) { }
            try { withContext(Dispatchers.IO) { socket.receive(DatagramPacket(bytes, bytes.size)) }; fail("Second packet sent after cancel") }
            catch (_: java.net.SocketTimeoutException) { }
        } finally { socket.close(); store.setWakeOptimizationEnabled(previous) }
    }

    @Test fun trustCancellationClosesHandshakeAndDoesNotBecomeSavedFalse() = runBlocking {
        val dir = File(context.cacheDir, "trust-cancel-${UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(context) { override fun getFilesDir() = dir }
        val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        try {
            val accepted = CompletableDeferred<Unit>()
            val closed = async(Dispatchers.IO) { server.accept().use { socket ->
                socket.soTimeout = 7000
                accepted.complete(Unit)
                while (socket.getInputStream().read() != -1) { }
                true
            } }
            val job = async(Dispatchers.IO) { OpenWrtSshClient(isolated).acceptAndSaveHostKey(
                WakeConfig(routerHost = "127.0.0.1", sshPort = server.localPort), "test", expectedFingerprint = "SHA256:test") }
            withTimeout(5000) { accepted.await() }; job.cancel()
            try { job.await(); fail("Trust swallowed cancellation") } catch (_: CancellationException) { }
            assertTrue(withTimeout(8000) { closed.await() })
            assertFalse(File(dir, "known_hosts").exists())
        } finally { server.close(); dir.deleteRecursively() }
    }

    @Test fun neighbourProcessCancellationDestroysBlockedReaderAndPropagatesCancel() = runBlocking {
        val process = ProcessBuilder("/system/bin/sh", "-c", "exec sleep 30").start()
        try {
            val reading = CompletableDeferred<Unit>()
            val job = async(Dispatchers.IO) {
                process.readCancellable {
                    reading.complete(Unit)
                    process.inputStream.read()
                    process.waitFor()
                }
            }
            withTimeout(3000) { reading.await() }
            job.cancel()
            try { withTimeout(3000) { job.await() }; fail("Process read swallowed cancellation") }
            catch (_: CancellationException) { }
            withTimeout(3000) { withContext(Dispatchers.IO) { process.waitFor() } }; Unit
        } finally { process.destroy(); process.inputStream.close(); process.errorStream.close(); process.outputStream.close() }
    }
}
