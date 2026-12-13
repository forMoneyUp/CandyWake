package ltd.aibit.candywake.ssh

import ltd.aibit.candywake.util.rethrowCancellation
import com.jcraft.jsch.JSchException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.IdentityHashMap

private fun Throwable.causeChain(): List<Throwable> {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    return generateSequence(this) { it.cause }.takeWhile { seen.add(it) }.toList()
}

/** JSch 的认证文本规则仅在这里维护；扫描继续复用同一规则。 */
internal fun isSshAuthenticationFailure(error: Throwable): Boolean =
    error.causeChain().any {
        val message = it.message.orEmpty().lowercase(java.util.Locale.ROOT)
        it is JSchException && (
            message.contains("auth cancel") || message.contains("auth fail") ||
                message.contains("authentication failed")
            )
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
    val causes = error.causeChain()
    rethrowCancellation(error)
    val type = causes.last().javaClass.simpleName
    return when {
        causes.filterIsInstance<SshReadLimitException>().isNotEmpty() -> causes.filterIsInstance<SshReadLimitException>().first().let { SshIssue.ReadLimitExceeded(it.source, it.limit) }
        causes.any { it is SocketTimeoutException } -> SshIssue.Timeout(phase)
        phase in setOf(SshPhase.CREDENTIAL_READ, SshPhase.CREDENTIAL_DECRYPT, SshPhase.CREDENTIAL_WRITE) -> SshIssue.CredentialFailure(phase, type, sshFailureReason(error), method)
        phase == SshPhase.PRIVATE_KEY || phase == SshPhase.PRIVATE_KEY_READ -> SshIssue.PrivateKeyFailure(type, phase, sshFailureReason(error))
        phase == SshPhase.CONNECT && isSshAuthenticationFailure(error) ->
            SshIssue.AuthenticationFailed(method).also { issue ->
                // Cancellation, partial authentication and server limits are terminal.
                if (error is JSchException && error.message.orEmpty().startsWith("Auth fail for methods") &&
                    causes.none { it.javaClass.simpleName.contains("PartialAuth") }) issue.allowFallback()
            }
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
    val causes = error.causeChain()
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
