package ltd.aibit.candywake.ssh

import com.jcraft.jsch.JSchException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SshFailureTest {
    @Test fun emptyOutputAndOverlappingSecrets() {
        val key = "value-key\nvalue-key".toByteArray()
        assertEquals("", redactSshOutput("", "value", key))
        assertEquals("[REDACTED] [REDACTED]", redactSshOutput("value-key value", "value", key))
        assertEquals("[REDACTED]", redactSshOutput("value", "value", null))
    }

    @Test fun authenticationUsesOneRuleForBothMethodsAndWrappedCauses() {
        for (message in listOf("Auth fail", "Auth cancel for methods 'publickey,password'", "AUTHENTICATION FAILED")) {
            for (method in SshAuthMethod.entries) {
                assertEquals(SshIssue.AuthenticationFailed(method), classifySshFailure(
                    JSchException("connect failed", JSchException(message)), SshPhase.CONNECT, method
                ))
            }
        }
    }

    @Test fun networkFailuresDoNotBecomePasswordFailures() {
        val result = classifySshFailure(JSchException("connect failed", ConnectException("refused")),
            SshPhase.CONNECT, SshAuthMethod.PASSWORD)
        assertTrue(result is SshIssue.ConnectionFailed)
        assertEquals("ConnectException", (result as SshIssue.ConnectionFailed).exceptionType)
    }

    @Test fun authTextOutsideAuthenticationDoesNotBecomeCredentialFailure() {
        assertTrue(classifySshFailure(JSchException("Auth fail"), SshPhase.CHANNEL,
            SshAuthMethod.PASSWORD) is SshIssue.ConnectionFailed)
        assertFalse(isSshAuthenticationFailure(IOException("authentication failed")))
    }

    @Test fun socketTimeoutSurvivesJschWrapping() {
        assertEquals(SshIssue.Timeout(SshPhase.CONNECT), classifySshFailure(
            JSchException("connect failed", SocketTimeoutException("secret")),
            SshPhase.CONNECT, SshAuthMethod.PASSWORD))
    }

    @Test fun malformedPrivateKeyIsNotServerAuthenticationFailure() {
        assertTrue(classifySshFailure(JSchException("invalid privatekey secret"), SshPhase.PRIVATE_KEY,
            SshAuthMethod.PRIVATE_KEY) is SshIssue.PrivateKeyFailure)
    }

    @Test fun diagnosticDataDoesNotRetainExceptionMessages() {
        val secret = "must-never-appear"
        val issue = classifySshFailure(IllegalStateException(secret), SshPhase.COMMAND, SshAuthMethod.PASSWORD)
        assertTrue(issue is SshIssue.Unexpected)
        assertFalse(issue.toString().contains(secret))
    }

    @Test fun wrappedCancellationIsRethrownByIdentity() {
        val cancellation = CancellationException("cancel")
        try {
            classifySshFailure(JSchException("wrapped", cancellation), SshPhase.CONNECT, SshAuthMethod.PASSWORD)
            fail("Cancellation was swallowed")
        } catch (actual: CancellationException) {
            assertSame(cancellation, actual)
        }
    }

    @Test fun wrappedInterruptionPreservesThreadFlag() {
        try {
            classifySshFailure(JSchException("wrapped", InterruptedException()), SshPhase.CONNECT, SshAuthMethod.PASSWORD)
            fail("Interruption was swallowed")
        } catch (_: CancellationException) {
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun outputRedactsPasswordPemLinesAndEncodedKey() {
        val key = "-----BEGIN PRIVATE KEY-----\nkey-body-secret\n-----END PRIVATE KEY-----".toByteArray()
        val encoded = java.util.Base64.getEncoder().encodeToString(key)
        val actual = redactSshOutput("password-secret\n${String(key)}\n$encoded", "password-secret", key)
        assertFalse(actual.contains("password-secret"))
        assertFalse(actual.contains("key-body-secret"))
        assertFalse(actual.contains(encoded))
        assertTrue(actual.contains("[REDACTED]"))
    }

    @Test fun ordinaryOutputRemainsUnchanged() {
        assertEquals("Wake command sent", redactSshOutput("Wake command sent", "credential", null))
    }
}
