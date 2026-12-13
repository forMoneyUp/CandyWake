package ltd.aibit.candywake.ssh

import ltd.aibit.candywake.util.*
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class CancellationTest {
    @Test fun cancellationIdentityAndNestedInterruptionSurviveAllClassifiers() {
        val original = CancellationException("test")
        try { rethrowCancellation(IllegalStateException(original)); fail() }
        catch (actual: CancellationException) { assertSame(original, actual) }
        for (cause in listOf(InterruptedException(), InterruptedIOException(), ClosedByInterruptException())) {
            try {
                assertThrows(CancellationException::class.java) { rethrowCancellation(IllegalStateException(cause)) }
                assertTrue(Thread.currentThread().isInterrupted)
            } finally { Thread.interrupted() }
        }
    }
    @Test fun timeoutRemainsTimeoutAndCyclesTerminate() {
        rethrowCancellation(SocketTimeoutException())
        val a = IllegalStateException(); val b = IllegalArgumentException(a); a.initCause(b)
        rethrowCancellation(a)
        assertEquals(SshIssue.Timeout(SshPhase.CONNECT),
            classifySshFailure(SocketTimeoutException(), SshPhase.CONNECT, SshAuthMethod.PASSWORD))
    }
    @Test fun preInterruptedThreadNeverReturnsOrdinaryFailure() {
        try {
            Thread.currentThread().interrupt()
            assertThrows(CancellationException::class.java) {
                classifySshFailure(IllegalArgumentException("secret"), SshPhase.PRIVATE_KEY_READ, SshAuthMethod.PRIVATE_KEY)
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }
    @Test fun actualKeyReadStageAndSafeReasonArePreserved() {
        val secret = "secret-private-path"
        val result = classifySshFailure(java.io.FileNotFoundException(secret), SshPhase.PRIVATE_KEY_READ,
            SshAuthMethod.PRIVATE_KEY) as SshIssue.PrivateKeyFailure
        assertEquals(SshPhase.PRIVATE_KEY_READ, result.phase)
        assertEquals(SshFailureReason.UNAVAILABLE, result.reason)
        assertFalse(result.toString().contains(secret))
        assertEquals(SshFailureReason.DECRYPTION_FAILED, sshFailureReason(javax.crypto.AEADBadTagException(secret)))
        assertEquals(SshFailureReason.PERMISSION_DENIED, sshFailureReason(SecurityException(secret)))
    }
}
