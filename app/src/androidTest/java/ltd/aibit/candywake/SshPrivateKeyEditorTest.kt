package ltd.aibit.candywake

import android.net.Uri
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ssh.SshAuthMethod
import ltd.aibit.candywake.ssh.SshIssue
import ltd.aibit.candywake.ssh.WakeProgramScanResult
import ltd.aibit.candywake.wake.AuthResolution
import ltd.aibit.candywake.wake.ScanAuthSession
import ltd.aibit.candywake.wake.WakeAuthenticator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * 编辑器私钥临时授权的失败路径：
 * - 持久授权失败不能覆盖已有私钥；
 * - 扫描选中新私钥但读取失败时，原有私钥和显示值都保持不变。
 */
class SshPrivateKeyEditorTest {
    @get:Rule
    val ui = createAndroidComposeRule<MainActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val host get() = ui.activity.interactions
    private val config = WakeConfig(
        name = "key-lifecycle",
        macAddress = "02:00:00:00:00:71",
        wolMode = WakeConfig.WOL_MODE_SSH,
        routerHost = "127.0.0.1",
        sshAuthMethod = WakeConfig.SSH_AUTH_KEY
    )
    private val storedKey = File(context.cacheDir, "stored-${UUID.randomUUID()}.key")

    @Before
    fun setUp() {
        runBlocking {
            WakeConfigDataStore(context).setAutoRunEnabled(false)
            storedKey.writeText("stored private key")
            WakeAuthenticator(context).savePrivateKeyUri(
                config.id,
                Uri.fromFile(storedKey).toString()
            )
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            host.leaveEditor()
            WakeAuthenticator(context).clearPrivateKey(config.id)
            storedKey.delete()
        }
    }

    @Test
    fun permissionFailureKeepsStoredKeyAndDisplayedKey() {
        val editor = host.editor(config, config.id)
        val rejected = Uri.parse("content://candywake.test/not-granted/${UUID.randomUUID()}")

        ui.runOnIdle {
            editor.target(config.id)
            assertTrue(editor.chooseKey())
            host.deliverKey(rejected)
        }

        val stored = requireNotNull(WakeAuthenticator(context).getPrivateKeyUri(config.id))
        assertEquals(Uri.fromFile(storedKey).toString(), stored)
        assertEquals(stored, editor.privateKeyUri)
    }

    @Test
    fun scanPrivateKeyReadFailureKeepsStoredKeyAndDisplayedKey() {
        val editor = host.editor(config, config.id)
        val missing = Uri.fromFile(File(context.cacheDir, "missing-${UUID.randomUUID()}.key"))

        ui.runOnIdle {
            editor.target(config.id)
            editor.pendingScan = PendingScan(
                session = ScanAuthSession(config = config, deviceId = config.id),
                result = WakeProgramScanResult.Problem(
                    SshIssue.MissingCredential(SshAuthMethod.PRIVATE_KEY)
                )
            )
            editor.handleScanAuthResolution(AuthResolution.PrivateKeyPicked(missing))
        }

        ui.waitUntil(6000) {
            !editor.wakeProgramScanning &&
                editor.wakeProgramScanResult is WakeProgramScanResult.Problem
        }

        val stored = requireNotNull(WakeAuthenticator(context).getPrivateKeyUri(config.id))
        assertEquals(Uri.fromFile(storedKey).toString(), stored)
        assertEquals(stored, editor.privateKeyUri)
        assertTrue(
            (editor.wakeProgramScanResult as WakeProgramScanResult.Problem).issue
                is SshIssue.PrivateKeyFailure
        )
    }
}
