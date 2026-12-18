package ltd.aibit.candywake.ssh

import com.jcraft.jsch.JSchException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.IdentityHashMap
import ltd.aibit.candywake.util.rethrowCancellation

/** SSH 问题只描述事实，不持有凭据、Android 对象或恢复操作。 */
sealed interface SshIssue {
    data class MissingCredential(val method: SshAuthMethod) : SshIssue
    data class AuthenticationFailed(val method: SshAuthMethod) : SshIssue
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
    data class Success(
        val output: String, val errorOutput: String,
        val host: String? = null, val authenticatedWith: Int? = null,
        val multiFactor: Boolean = false
    ) : SshExecutionResult
    data class Problem(val issue: SshIssue) : SshExecutionResult
}


enum class SshReadSource { PRIVATE_KEY, STDOUT, STDERR }

enum class SshFailureReason { UNAVAILABLE, PERMISSION_DENIED, INVALID_DATA, DECRYPTION_FAILED, KEYSTORE_FAILURE, IO, VERIFICATION_FAILED, FINGERPRINT_MISMATCH, NO_EXIT_STATUS, TIMEOUT, UNKNOWN }

private fun Throwable.causeChain(): List<Throwable> {
    if (cause == null) return listOf(this)
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return generateSequence(this) { it.cause }.takeWhile { seen.add(it) }.toList()
}

/** JSch 的认证文本规则仅在这里维护；扫描继续复用同一规则。 */
internal fun isSshAuthenticationFailure(error: Throwable): Boolean =
    error.causeChain().any(::isAuthError)

private fun isAuthError(error: Throwable): Boolean {
    if (error !is JSchException) return false
    val message = error.message?.lowercase(java.util.Locale.ROOT) ?: return false
    return message.contains("auth cancel") || message.contains("auth fail") ||
        message.contains("authentication failed") || message.contains("too many authentication failures")
}

internal fun SshIssue?.canTryNextHost() = when (this) {
    is SshIssue.Timeout -> phase == SshPhase.CONNECT
    is SshIssue.ConnectionFailed -> phase == SshPhase.CONNECT
    else -> false
}

/** 原始异常及其 message 不进入结果，避免包含用户名、口令或私钥内容。 */
internal fun classifySshFailure(
    error: Exception,
    phase: SshPhase,
    method: SshAuthMethod
): SshIssue {
    rethrowCancellation(error)
    val causes = error.causeChain()
    for (cause in causes) {
        if (cause is SshReadLimitException) return SshIssue.ReadLimitExceeded(cause.source, cause.limit)
    }
    val type = causes.last().javaClass.simpleName
    return when {
        causes.any { it is SocketTimeoutException } -> SshIssue.Timeout(phase)
        phase == SshPhase.CREDENTIAL_READ || phase == SshPhase.CREDENTIAL_DECRYPT || phase == SshPhase.CREDENTIAL_WRITE ->
            SshIssue.CredentialFailure(phase, type, failureReason(causes), method)
        phase == SshPhase.PRIVATE_KEY || phase == SshPhase.PRIVATE_KEY_READ -> SshIssue.PrivateKeyFailure(type, phase, failureReason(causes))
        phase == SshPhase.CONNECT && causes.any(::isAuthError) ->
            SshIssue.AuthenticationFailed(method)
        causes.any { it is IOException || it is JSchException } ->
            SshIssue.ConnectionFailed(phase, type)
        else -> SshIssue.Unexpected(phase, type)
    }
}

/** 仅保留脱敏后的远端输出，不在结果中附带凭据或原始异常。 */
internal fun redactSshOutput(text: String, password: String?, privateKey: ByteArray?): String {
    // 空输出无需解码、拆分或编码私钥。仅密码认证也无需创建待替换集合。
    if (text.isEmpty()) return text
    if (privateKey == null || privateKey.isEmpty()) {
        return if (password.isNullOrEmpty()) text else text.replace(password, "[REDACTED]")
    }
    val secrets = buildSet {
        password?.takeIf { it.isNotEmpty() }?.let { add(it) }
        val decoded = privateKey.toString(Charsets.UTF_8)
        add(decoded)
        decoded.lineSequence().filterTo(this) { it.isNotBlank() }
        add(kotlin.io.encoding.Base64.encode(privateKey))
    }.sortedByDescending { it.length }
    return secrets.fold(text) { output, secret -> output.replace(secret, "[REDACTED]") }
}

/** 原因来自类型白名单，不保存异常消息、URI、口令或完整堆栈。 */
internal fun sshFailureReason(error: Throwable): SshFailureReason {
    rethrowCancellation(error)
    return failureReason(error.causeChain())
}

private fun failureReason(causes: List<Throwable>): SshFailureReason {
    return when {
        causes.any { it is java.io.FileNotFoundException } -> SshFailureReason.UNAVAILABLE // 不根据可能含敏感路径的 message 猜测“不存在”还是“无权限”。
        causes.any {
            it is SecurityException ||
                    it is AccessDeniedException ||
                    (
                            android.os.Build.VERSION.SDK_INT >= 26 &&
                                    it is java.nio.file.AccessDeniedException
                            )
        } -> SshFailureReason.PERMISSION_DENIED
        causes.any { it is javax.crypto.BadPaddingException } -> SshFailureReason.DECRYPTION_FAILED
        causes.any { it is java.security.KeyStoreException || it is java.security.UnrecoverableKeyException } -> SshFailureReason.KEYSTORE_FAILURE
        causes.any { it is IllegalArgumentException } -> SshFailureReason.INVALID_DATA
        causes.any { it is SocketTimeoutException } -> SshFailureReason.TIMEOUT
        causes.any { it is IOException } -> SshFailureReason.IO
        else -> SshFailureReason.UNKNOWN
    }
}
internal fun sshExceptionType(error: Throwable): String = error.causeChain().last().javaClass.simpleName
