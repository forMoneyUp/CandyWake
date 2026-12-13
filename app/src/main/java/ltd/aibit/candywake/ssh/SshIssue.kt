package ltd.aibit.candywake.ssh

/** SSH 问题只描述事实，不持有凭据、Android 对象或恢复操作。 */
sealed interface SshIssue {
    data class MissingCredential(val method: SshAuthMethod) : SshIssue
    data class AuthenticationFailed(val method: SshAuthMethod) : SshIssue {
        internal var canContinue = false
            private set
        internal fun allowFallback() = apply { canContinue = true }
    }
    sealed interface HostKey : SshIssue {
        val fingerprint: String?
    }
    data class HostKeyUnknown(override val fingerprint: String?) : HostKey
    data class HostKeyChanged(override val fingerprint: String?) : HostKey
    data class InvalidConfig(val reason: SshConfigError) : SshIssue
    data class ReadLimitExceeded(val source: SshReadSource, val limitBytes: Int) : SshIssue
    data class PrivateKeyFailure(
        val exceptionType: String,
        val phase: SshPhase = SshPhase.PRIVATE_KEY,
        val reason: SshFailureReason = SshFailureReason.UNKNOWN
    ) : SshIssue
    data class CredentialFailure(val phase: SshPhase, val exceptionType: String, val reason: SshFailureReason, val method: SshAuthMethod = SshAuthMethod.PASSWORD) : SshIssue
    data class CommandResultUnknown(
        val phase: SshPhase,
        val reason: SshFailureReason,
        val exceptionType: String? = null,
        val output: String = "",
        val errorOutput: String = ""
    ) : SshIssue
    data class Timeout(val phase: SshPhase) : SshIssue
    data class ConnectionFailed(val phase: SshPhase, val exceptionType: String) : SshIssue
    data class CommandFailed(
        val exitCode: Int,
        val output: String,
        val errorOutput: String
    ) : SshIssue
    data class HostKeyStorageFailed(
        val operation: SshHostKeyOperation,
        val phase: SshPhase = SshPhase.HOST_KEY_WRITE,
        val exceptionType: String? = null,
        val reason: SshFailureReason = SshFailureReason.UNKNOWN
    ) : SshIssue
    data object InvalidProbeOutput : SshIssue
    data object LocalNetworkPermissionDenied : SshIssue
    data class Unexpected(val phase: SshPhase, val exceptionType: String) : SshIssue
}

enum class SshAuthMethod { PASSWORD, PRIVATE_KEY }
enum class SshPhase { CREDENTIAL_READ, CREDENTIAL_DECRYPT, CREDENTIAL_WRITE, PRIVATE_KEY_READ, PRIVATE_KEY, CONNECT, CHANNEL, COMMAND, SCAN, HOST_KEY_READ, HOST_KEY_WRITE, HOST_KEY_VERIFY }
enum class SshHostKeyOperation { SAVE, CLEAR }
enum class SshConfigError {
    HOST, HOST_MISSING, USERNAME, USERNAME_MISSING, PORT, MAC, ARGS_TOO_LONG, ARGS_UNSAFE, BASE_FIELD_UNSAFE
}

/** Success 仅表示远端唤醒命令以 0 退出，不代表目标设备已经开机。 */
sealed interface SshExecutionResult {
    data class Success(val output: String, val errorOutput: String) : SshExecutionResult
    data class Problem(val issue: SshIssue) : SshExecutionResult
}


enum class SshReadSource { PRIVATE_KEY, STDOUT, STDERR }

enum class SshFailureReason { UNAVAILABLE, PERMISSION_DENIED, INVALID_DATA, DECRYPTION_FAILED, KEYSTORE_FAILURE, IO, VERIFICATION_FAILED, FINGERPRINT_MISMATCH, NO_EXIT_STATUS, TIMEOUT, UNKNOWN }
