package ltd.aibit.candywake.wake

import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import ltd.aibit.candywake.R
import ltd.aibit.candywake.ssh.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SshIssueMappingTest {
    @Test fun confirmationsCannotCrossHostKeyStates() {
        val unknown = SshIssue.HostKeyUnknown("sha")
        val changed = SshIssue.HostKeyChanged("sha")
        assertSame(unknown, AuthResolution.TrustHostKey.confirmedHostKey(unknown))
        assertSame(changed, AuthResolution.ClearHostKey.confirmedHostKey(changed))
        assertNull(AuthResolution.TrustHostKey.confirmedHostKey(changed))
        assertNull(AuthResolution.ClearHostKey.confirmedHostKey(unknown))
        assertNull(AuthResolution.Dismissed.confirmedHostKey(changed))
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val continuation = AuthContinuation { }

    @Test fun bothOwnersUseSameInteractionRules() {
        for (owner in AuthOwner.entries) {
            val password = context.sshAuthRequest(SshIssue.AuthenticationFailed(SshAuthMethod.PASSWORD), owner, continuation)
            assertTrue(password is AuthRequest.Password)
            assertEquals(owner, password!!.owner)
            assertTrue(context.sshAuthRequest(SshIssue.MissingCredential(SshAuthMethod.PRIVATE_KEY), owner, continuation) is AuthRequest.PrivateKey)
            assertNull(context.sshAuthRequest(SshIssue.AuthenticationFailed(SshAuthMethod.PRIVATE_KEY), owner, continuation))
            assertNull(context.sshAuthRequest(SshIssue.ConnectionFailed(SshPhase.CONNECT, "ConnectException"), owner, continuation))
            val host = context.sshAuthRequest(SshIssue.HostKeyUnknown("SHA256:actual"), owner, continuation) as AuthRequest.UnknownHost
            assertEquals("SHA256:actual", host.fingerprint)
            assertSame(continuation, host.continuation)
            assertTrue(context.sshAuthRequest(SshIssue.HostKeyChanged("SHA256:new"), owner, continuation) is AuthRequest.HostKeyChanged)
        }
    }

    @Test fun replacingOwnerFinishesOldRequestBeforeNewResolution() {
        val controller = AuthenticationController()
        val events = mutableListOf<String>()
        controller.show(context.sshAuthRequest(SshIssue.MissingCredential(SshAuthMethod.PASSWORD), AuthOwner.HOME,
            { events += "home:$it" })!!)
        controller.show(context.sshAuthRequest(SshIssue.HostKeyUnknown("SHA256:scan"), AuthOwner.SCAN,
            { events += "scan:$it" })!!)
        assertEquals(listOf("home:Dismissed"), events)
        controller.clearOwned(AuthOwner.HOME)
        assertEquals(AuthOwner.SCAN, controller.current!!.owner)
        controller.resolve(AuthResolution.TrustHostKey, controller.current!!)
        assertEquals(listOf("home:Dismissed", "scan:TrustHostKey"), events)
        assertNull(controller.current)
    }

    @Test fun resolutionMayScheduleNextRequestWithoutBeingCleared() {
        val controller = AuthenticationController()
        val next = context.sshAuthRequest(SshIssue.HostKeyChanged("SHA256:new"), AuthOwner.SCAN, continuation)!!
        controller.show(context.sshAuthRequest(SshIssue.MissingCredential(SshAuthMethod.PASSWORD), AuthOwner.SCAN,
            { controller.show(next) })!!)
        controller.resolve(AuthResolution.Password("test", false), controller.current!!)
        assertSame(next, controller.current)
    }

    @Test fun messagesUseLocaleAndRetainOwnerSpecificTimeoutText() {
        for (locale in listOf(Locale.ENGLISH, Locale.SIMPLIFIED_CHINESE)) {
            val localized = context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(locale) })
            assertEquals(localized.getString(R.string.wake_scan_timeout), localized.sshIssueMessage(SshIssue.Timeout(SshPhase.CONNECT), AuthOwner.SCAN))
            assertEquals(localized.getString(R.string.ssh_exec_timeout), localized.sshIssueMessage(SshIssue.Timeout(SshPhase.COMMAND), AuthOwner.HOME))
            assertEquals(localized.getString(R.string.ssh_private_key_auth_failed), localized.sshIssueMessage(SshIssue.AuthenticationFailed(SshAuthMethod.PRIVATE_KEY)))
            assertEquals(localized.getString(R.string.wake_scan_output_format_error), localized.sshIssueMessage(SshIssue.InvalidProbeOutput, AuthOwner.SCAN))
        }
    }
}
