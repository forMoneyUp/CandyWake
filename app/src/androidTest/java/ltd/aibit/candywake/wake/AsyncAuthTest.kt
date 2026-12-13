package ltd.aibit.candywake.wake

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import ltd.aibit.candywake.R
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ssh.SshIssue
import org.junit.Assert.*
import org.junit.Assume.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AsyncAuthTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun stalePermissionCannotResumeReplacementEvenWithSameOwnerAndContinuation() {
        val controller = AuthenticationController()
        var calls = 0
        val continuation = AuthContinuation { calls++ }
        val old = AuthRequest.LocalNetworkPermission(AuthOwner.HOME, continuation)
        val replacement = AuthRequest.LocalNetworkPermission(AuthOwner.HOME, continuation)
        assertEquals(old, replacement) // 相同内容仍是不同请求。
        controller.show(old)
        controller.show(replacement)
        assertEquals(1, calls) // 旧请求被明确取消。
        assertFalse(controller.resolve(AuthResolution.Permission(true), old))
        assertSame(replacement, controller.current)
        assertEquals(1, calls)
        assertTrue(controller.resolve(AuthResolution.Permission(true), replacement))
        assertEquals(2, calls)
    }

    @Test fun stalePasswordResultCannotClearNewRequest() {
        val controller = AuthenticationController()
        var currentCalls = 0
        val old = AuthRequest.Password(AuthOwner.HOME) {}
        val current = AuthRequest.Password(AuthOwner.HOME) { currentCalls++ }
        controller.show(old)
        controller.show(current)
        assertFalse(controller.resolve(AuthResolution.Password("old-secret", true), old))
        assertSame(current, controller.current)
        assertEquals(0, currentCalls)
    }

    @Test fun ownerDisposalAndDuplicateCallbackCannotResumeOperation() {
        val controller = AuthenticationController()
        var calls = 0
        val request = AuthRequest.LocalNetworkPermission(AuthOwner.SCAN) { calls++ }
        controller.show(request)
        controller.clearOwned(AuthOwner.SCAN)
        assertFalse(controller.resolve(AuthResolution.Permission(true), request))
        assertEquals(1, calls)
        val next = AuthRequest.PrivateKey(AuthOwner.HOME) { calls++ }
        controller.show(next)
        assertTrue(controller.resolve(AuthResolution.ChoosePrivateKey, next))
        assertFalse(controller.resolve(AuthResolution.ChoosePrivateKey, next))
        assertEquals(2, calls)
    }

    @Test fun callbackMayInstallNextRequestAndOldResultCannotConsumeIt() {
        val controller = AuthenticationController()
        val next = AuthRequest.Password(AuthOwner.SCAN) {}
        val first = AuthRequest.LocalNetworkPermission(AuthOwner.HOME) { controller.show(next) }
        controller.show(first)
        assertTrue(controller.resolve(AuthResolution.Permission(true), first))
        assertFalse(controller.resolve(AuthResolution.Permission(true), first))
        assertSame(next, controller.current)
    }

    @Test fun passwordSaveFailureIsObservableWithoutPersistingCredentials() {
        val id = "batch1-" + UUID.randomUUID()
        val directory = File(context.cacheDir, id).apply { mkdirs() }
        val failing = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = directory
        }
        try {
            val auth = WakeAuthenticator(failing)
            // Let the key lock succeed, then deny temporary file creation for the commit.
            File(directory, "wol4_ssh_keystore.lock.lock").createNewFile()
            assertTrue(directory.setWritable(false, false))
            assertFalse(auth.savePassword(id, "test-only-secret"))
            assertNull(auth.getPassword(id))
        } finally {
            directory.setWritable(true, true)
            directory.deleteRecursively()
        }
        assertNull(WakeAuthenticator(context).getPassword(id))
        assertFalse(context.getString(R.string.ssh_password_save_failed).contains("test-only-secret"))
    }

    @Test fun permissionRetryKeepsUnsavedPasswordAndReachesSshWithoutLoadingStoredPassword() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 37)
        val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
        assumeTrue(ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED)
        val port = InstrumentationRegistry.getArguments().getString("batch1HostPort")?.toIntOrNull()
        assumeNotNull(port)
        val id = "batch1-" + UUID.randomUUID()
        val config = WakeConfig(id = id, wolMode = WakeConfig.WOL_MODE_SSH,
            routerHost = "10.0.2.2", sshPort = port!!, macAddress = "00:11:22:33:44:55")
        assertNull(WakeAuthenticator(context).getPassword(id))
        val first = WakeExecutor(context).executeWithPassword(config, "temporary-not-saved")
        assertTrue(first is WakeExecutor.Result.NeedLocalNetworkPermission)
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, permission)
        val resumed = withTimeout(8000) { (first as WakeExecutor.Result.NeedLocalNetworkPermission).retry() }
        assertTrue(resumed is WakeExecutor.Result.SshProblem)
        val issue = (resumed as WakeExecutor.Result.SshProblem).issue
        // 宿主机端口只接受建连而不提供 SSH 握手；未联网模拟器也可返回连接错误。
        assertTrue(issue is SshIssue.ConnectionFailed || issue is SshIssue.Timeout)
        assertNull(WakeAuthenticator(context).getPassword(id))
    }
}
