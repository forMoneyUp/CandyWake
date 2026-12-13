package ltd.aibit.candywake.wake

import android.net.Uri
import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ssh.*
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import android.content.res.Configuration
import ltd.aibit.candywake.R

@RunWith(AndroidJUnit4::class)
class SshBatch2Test {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun credentialDataToStringAndCopiesDoNotExposeSecrets() {
        val secret = "unique-password-credential"
        val uri = "content://private/secret-key.pem"
        val bytes = secret.toByteArray()
        val ready = WakeAuthenticator.Result.Ready(WakeConfig(), secret, uri)
        val session = ScanAuthSession(WakeConfig(), secret, bytes)
        val password = AuthResolution.Password(secret, true)
        val picked = AuthResolution.PrivateKeyPicked(Uri.parse(uri))
        for (item in listOf(ready, ready.copy(), session, session.copy(), password, password.copy(),
            picked, picked.copy(), WakeExecutor.Result.SshProblem(SshIssue.HostKeyUnknown("SHA256:key"), secret, bytes))) {
            val text = item.toString()
            assertFalse(text, text.contains(secret))
            assertFalse(text, text.contains(uri))
            assertFalse(text, text.contains(bytes.contentToString()))
        }
    }

    @Test fun changedKeyMappingRetainsActualTargetAndFingerprintForBothOwners() {
        for (owner in AuthOwner.entries) {
            val request = context.sshAuthRequest(SshIssue.HostKeyChanged("SHA256:new-key"), owner,
                {}, "router.example", 2222) as AuthRequest.HostKeyChanged
            assertEquals("router.example", request.host)
            assertEquals(2222, request.port)
            assertEquals("SHA256:new-key", request.fingerprint)
        }
    }

    @Test fun limitsAndChangedKeyDetailsUseChineseAndEnglishResources() {
        for (tag in listOf("zh-CN", "en")) {
            val localized = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })
            val key = localized.sshIssueMessage(SshIssue.ReadLimitExceeded(SshReadSource.PRIVATE_KEY, PRIVATE_KEY_LIMIT))
            val output = localized.sshIssueMessage(SshIssue.ReadLimitExceeded(SshReadSource.STDOUT, WAKE_OUTPUT_LIMIT))
            assertTrue(key, key.contains("256"))
            assertTrue(output, output.contains("64"))
            val details = localized.getString(R.string.ssh_changed_key_details, "warning", "router.example", 2222, "SHA256:new")
            for (value in listOf("warning", "router.example", "2222", "SHA256:new")) assertTrue(details, details.contains(value))
        }
    }

    @Test fun sharedKeyReaderMovesDiskReadsOffMainAndClosesAtLimit() = runBlocking {
        val file = File(context.cacheDir, "ssh-key-${UUID.randomUUID()}").apply { writeBytes(ByteArray(PRIVATE_KEY_LIMIT) { 65 }) }
        val violations = AtomicInteger()
        try {
            withContext(Dispatchers.Main) {
                val previous = StrictMode.getThreadPolicy()
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectDiskReads()
                    .penaltyListener({ it.run() }) { violations.incrementAndGet() }.build())
                try {
                    val key = context.readSshPrivateKey(Uri.fromFile(file).toString())!!
                    assertEquals(PRIVATE_KEY_LIMIT, key.size)
                } finally { StrictMode.setThreadPolicy(previous) }
            }
            assertEquals("Private-key reader performed disk IO on main", 0, violations.get())
            file.appendBytes(byteArrayOf(65))
            try {
                context.readSshPrivateKey(Uri.fromFile(file).toString())
                fail("Oversized key must fail")
            } catch (e: SshReadLimitException) {
                assertEquals(PRIVATE_KEY_LIMIT, e.limit)
            }
            assertTrue(file.delete())
        } finally { file.delete() }
    }

    @Test fun scanWithoutFinalMarkerCannotBecomeCompleteSuccess() {
        val method = OpenWrtSshClient::class.java.getDeclaredMethod("parseWakeProgramProbeOutput", String::class.java).apply { isAccessible = true }
        val result = method.invoke(OpenWrtSshClient(context),
            "__WOL4_SCAN_BEGIN__\n__WOL4_ETHERWAKE__\n/usr/sbin/etherwake\n") as WakeProgramScanResult
        assertEquals(WakeProgramScanResult.Problem(SshIssue.InvalidProbeOutput), result)
    }
}
