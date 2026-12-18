package ltd.aibit.candywake

import android.net.Uri
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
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

    private fun pem(): String {
        val pair = com.jcraft.jsch.KeyPair.genKeyPair(com.jcraft.jsch.JSch(), com.jcraft.jsch.KeyPair.RSA, 2048)
        return try { java.io.ByteArrayOutputStream().also { pair.writePrivateKey(it) }.toString("UTF-8") }
        finally { pair.dispose() }
    }

    @Test fun saveSurvivesLeavingEditorAndRemovalIsOnlyCommittedOnSave() {
        val db = WakeConfigDataStore(context)
        val updated = config.copy(sshAuthMethod = 7)
        val key = pem()
        val password = UUID.randomUUID().toString()
        val auth = WakeAuthenticator(context)
        val editor = host.editor(updated, null)
        try {
            ui.runOnIdle {
                editor.newDeviceId = config.id
                editor.privateKeyUri = Uri.fromFile(storedKey).toString()
                editor.sshPassword = password
                editor.rememberPassword = true
                editor.typeManual(key)
                editor.confirmManual()
            }
            ui.waitUntil(8000) { editor.manualDraft != null }
            ui.runOnIdle {
                editor.saveDevice(editor.draft(updated, EditorInteraction.DraftUse.SAVE))
                host.leaveEditor()
            }
            runBlocking { withTimeout(10000) {
                db.devices.first { list -> list.any { it.id == config.id && it.config.sshAuthMethod == 7 } }
            } }
            assertTrue(auth.getPassword(config.id) == password)
            assertTrue(auth.hasManualKey(config.id))
            val uri = Uri.fromFile(storedKey).toString()
            ui.runOnIdle {
                val next = host.editor(updated, updated.id)
                assertTrue(next.hasManual && next.privateKeyUri == uri)
                next.removePrivateKey()
                next.removeManual()
                host.leaveEditor()
            }
            assertTrue(auth.hasManualKey(config.id) && auth.getPrivateKeyUri(config.id) == uri)
            ui.runOnIdle {
                val next = host.editor(updated, updated.id)
                next.removePrivateKey()
                next.removeManual()
                next.saveDevice(next.draft(updated, EditorInteraction.DraftUse.SAVE))
            }
            runBlocking { withTimeout(10000) {
                db.devices.first { list -> list.any { it.id == config.id && it.config.sshAuthMethod == 1 } }
            } }
            assertTrue(!auth.hasManualKey(config.id) && auth.getPrivateKeyUri(config.id) == null)
            assertTrue(auth.getPassword(config.id) == password)
            assertTrue(storedKey.exists())
        } finally { runBlocking { host.repository.deleteDevice(config.id) } }
    }

    @Test fun pendingFailureCannotBlockOtherDevicesOrExposeMixedCredentials() = runBlocking {
        val db = WakeConfigDataStore(context)
        val auth = WakeAuthenticator(context)
        val other = config.copy(id = UUID.randomUUID().toString())
        val marker = stringPreferencesKey("pending_device_credentials_${config.id}")
        try {
            assertEquals(config.id, db.addDevice(config))
            db.store.edit { it[marker] = "{" }
            val blocked = db.devices.first().single { it.id == config.id }.config
            assertTrue(blocked.credentialsPending)
            assertEquals(config.sshAuthMethod, blocked.sshAuthMethod)
            val client = ltd.aibit.candywake.ssh.OpenWrtSshClient(context)
            assertTrue(auth.tryCredentials(blocked, client = client) { _, _ ->
                error("A pending device must not connect")
            } is SshIssue.CredentialFailure)
            val password = UUID.randomUUID().toString()
            assertTrue(host.repository.saveEditor(other.copy(sshAuthMethod = 1), false, password, null, null))
            assertTrue(auth.getPassword(other.id) == password)
            assertTrue(db.saveConfig(other.copy(name = "new", sshAuthMethod = 1)))
            assertEquals("{", db.store.data.first()[marker])
            val change = requireNotNull(auth.prepareEdit(config.id, null, null, ""))
            db.store.edit { it[marker] = change }
            val recovered = db.devices.first().single { it.id == config.id }.config
            assertTrue(!recovered.credentialsPending && recovered.sshAuthMethod == config.sshAuthMethod)
            assertTrue(auth.getPrivateKeyUri(config.id) == null)
        } finally {
            host.repository.deleteDevice(config.id)
            host.repository.deleteDevice(other.id)
        }
        Unit
    }

    @Test fun immediateCredentialWritesMergeOnlyExplicitMethodsAndPreserveSelection() = runBlocking {
        val db = WakeConfigDataStore(context)
        val auth = WakeAuthenticator(context)
        val uri = Uri.fromFile(storedKey).toString()
        val saved = config.copy(sshAuthMethod = 4)
        try {
            assertEquals(saved.id, db.addDevice(saved))
            db.setDeviceSelected(saved.id, false)
            val password = UUID.randomUUID().toString()
            assertTrue(auth.savePassword(saved.id, password))
            assertEquals(6, host.saveCredential(saved.id, uri = uri))
            assertEquals(saved.copy(sshAuthMethod = 6), db.devices.first().single { it.id == saved.id }.config)
            assertEquals(7, host.saveCredential(saved.id, password = password))
            assertTrue(auth.getPassword(saved.id) == password)
            assertEquals(saved.copy(sshAuthMethod = 7), db.devices.first().single { it.id == saved.id }.config)
            assertTrue(saved.id !in db.lastSelectedIds.first())
            assertTrue(host.repository.deleteDevice(saved.id))
            assertTrue(host.saveCredential(saved.id, password = password) == null)
            assertTrue(auth.getPassword(saved.id) == null)
        } finally { host.repository.deleteDevice(saved.id) }
    }

    @Test fun scanRememberPasswordUpdatesKeyOnlyDeviceWithoutSavingDraft() {
        val db = WakeConfigDataStore(context)
        val password = UUID.randomUUID().toString()
        val editor = host.editor(config, config.id)
        try {
            runBlocking { assertEquals(config.id, db.addDevice(config)) }
            ui.runOnIdle {
                editor.deviceName = "not saved"
                editor.pendingScan = PendingScan(ScanAuthSession(config.copy(sshPort = 1), deviceId = config.id),
                    WakeProgramScanResult.Problem(SshIssue.MissingCredential(SshAuthMethod.PASSWORD)))
                editor.handleScanAuthResolution(AuthResolution.Password(password, true))
            }
            ui.waitUntil(8000) { editor.rememberPassword && editor.sshAuthMethod == 3 }
            val saved = runBlocking { db.devices.first().single { it.id == config.id }.config }
            assertEquals(config.copy(sshAuthMethod = 3), saved)
            assertTrue(host.credentials.getPassword(config.id) == password)
        } finally {
            ui.runOnIdle { host.leaveEditor() }
            runBlocking { host.repository.deleteDevice(config.id) }
        }
    }

    @Test fun encryptedInterruptedEditIsReplayedOnlyOnce() =
        verifyInterruptedEdit("pending_device_credentials_${config.id}")

    @Test fun earlierSinglePendingEditResumesOnUpgrade() =
        verifyInterruptedEdit("pending_device_credentials")

    private fun verifyInterruptedEdit(markerName: String) = runBlocking {
        val db = WakeConfigDataStore(context)
        val auth = WakeAuthenticator(context)
        val password = UUID.randomUUID().toString()
        val key = pem()
        val marker = stringPreferencesKey(markerName)
        try {
            assertEquals(config.id, db.addDevice(config.copy(sshAuthMethod = 7)))
            val change = requireNotNull(auth.prepareEdit(config.id, password, key, null))
            assertTrue(!change.contains(password) && !change.contains(key.lines()[1]))
            db.store.edit { it[marker] = change }
            WakeConfigDataStore(context).committed.first()
            assertTrue(db.store.data.first()[marker] == null)
            assertTrue(auth.getPassword(config.id) == password)
            assertTrue(auth.hasManualKey(config.id))
            assertTrue(auth.savePassword(config.id, "updated"))
            db.committed.first()
            assertTrue(auth.getPassword(config.id) == "updated")
        } finally { host.repository.deleteDevice(config.id) }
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
