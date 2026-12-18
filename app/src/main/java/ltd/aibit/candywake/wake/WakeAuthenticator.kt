package ltd.aibit.candywake.wake

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ltd.aibit.candywake.R
import ltd.aibit.candywake.model.*
import ltd.aibit.candywake.security.SshCredentialStore
import ltd.aibit.candywake.security.SshPrivateKeyStore
import ltd.aibit.candywake.ssh.*
import ltd.aibit.candywake.util.ensureOperationActive

/**
 * 统一认证入口
 *
 * 只负责判断唤醒所需的认证状态：
 * - 密码
 * - 私钥
 * - Host Key / 指纹
 *
 * 不负责：
 * - UI
 * - Dialog / Snackbar
 * - Compose 状态
 * - 实际唤醒
 * - 长期持有 SSH 连接
 *
 * SSH 底层仍复用 OpenWrtSshClient。
 */
class WakeAuthenticator(
    context: Context
) {
    private val appContext = context.applicationContext

    private val routes by lazy { SshRoutes(appContext) }
    internal fun forgetEndpoint(id: String, keep: WakeConfig? = null) {
        routes.forget(id, keep)
        try { credentialStore.pruneMethods(id, keep) }
        catch (_: java.io.IOException) { /* Optional hint, keyed by the complete connection identity. */ }
    }
    internal fun alreadyReviewed(config: WakeConfig) = routes.alreadyReviewed(config)
    internal fun reviewed(config: WakeConfig, env: String? = null) = routes.reviewed(config, env)
    internal fun markReviewed(config: WakeConfig, env: String) = routes.markReviewed(config, env)

    internal suspend fun rememberEndpoint(config: WakeConfig, address: String) {
        val hosts = config.hosts()
        val env = appContext.sshRoute(hosts).historyKey(hosts)
        if (routes.last(config, env, hosts) != address) routes.remember(config, env, address)
    }

    internal suspend fun tryHosts(
        config: WakeConfig,
        remember: Boolean,
        allowed: Set<String>? = null,
        attempt: suspend (WakeConfig) -> SshIssue?
    ): SshIssue? {
        if (config.alternateHosts.isEmpty()) return attempt(config)
        val hosts = config.hosts()
        if (config.alternateHosts.size >= MAX_SSH_HOSTS || hosts.isEmpty() || !hosts.all(::validSshHost) ||
            !validSshHost(config.routerHost) || !config.alternateHosts.all(::validSshHost))
            return SshIssue.InvalidConfig(SshConfigError.HOST)
        val env = appContext.sshRoute(hosts)
        val history = env.historyKey(hosts)
        val last = routes.last(config, history, hosts)
        val ordered = env.ordered(hosts, last)
        // One session per address, including multi-factor auth. Do not start another
        // connection after the shared budget or interrupt an in-flight command.
        val deadline = System.nanoTime() + MAX_SSH_HOSTS * OpenWrtSshClient.CONNECT_TIMEOUT_MS * 1_000_000L
        var lastIssue: SshIssue? = null
        var untrusted: SshIssue.HostKeyUnknown? = null
        var needsPermission = false
        for (address in ordered) {
            if (allowed != null && address !in allowed) continue
            ensureOperationActive()
            if (System.nanoTime() - deadline >= 0) return untrusted ?: SshIssue.Timeout(SshPhase.CONNECT)
            val endpoint = config.copy(routerHost = address, alternateHosts = emptyList())
            val issue = attempt(endpoint)
            if (remember && issue == null && address != last) routes.remember(config, history, address)
            when {
                remember && issue === SshIssue.LocalNetworkPermissionDenied -> needsPermission = true
                remember && issue is SshIssue.HostKeyUnknown -> if (untrusted == null) untrusted = issue
                issue.canTryNextHost() -> lastIssue = issue
                else -> return issue
            }
        }
        if (needsPermission) return SshIssue.LocalNetworkPermissionDenied
        return untrusted ?: lastIssue ?: if (allowed?.isEmpty() == true) SshIssue.InvalidConfig(SshConfigError.HOST)
            else SshIssue.ConnectionFailed(SshPhase.CONNECT, "NoRouteToHostException")
    }

    private val credentialStore by lazy { SshCredentialStore(appContext) }
    private val privateKeyStore by lazy { SshPrivateKeyStore(appContext) }

    sealed interface Result {

        /**
         * 不需要额外认证，可以继续执行。
         */

        data class Ready(
            val config: WakeConfig,
            val password: String? = null,
            val privateKeyUri: String? = null
        ) : Result {
            override fun toString(): String = "Ready(credentials=[REDACTED])"
        }

        data class Problem(val issue: SshIssue) : Result

    }


    /**
     * 检查当前配置是否具备继续 SSH 唤醒所需的认证材料。
     *
     * 注意：
     * 这里不建立 SSH 长连接。
     * Host Key 的实际状态仍由 OpenWrtSshClient 在真正 SSH 连接时判断。
     */

    fun authenticate(config: WakeConfig): Result {
        if (config.wolMode != WakeConfig.WOL_MODE_SSH) {
            return Result.Ready(config)
        }

        return if (config.sshAuthMethod == WakeConfig.SSH_AUTH_KEY) {
            val uri = try { privateKeyStore.getPrivateKeyUri(config.id) } catch (error: Exception) {
                return Result.Problem(ltd.aibit.candywake.ssh.classifySshFailure(error,
                    ltd.aibit.candywake.ssh.SshPhase.CREDENTIAL_READ, SshAuthMethod.PRIVATE_KEY))
            }
            if (uri.isNullOrBlank()) {
                Result.Problem(SshIssue.MissingCredential(SshAuthMethod.PRIVATE_KEY))
            } else {
                Result.Ready(
                    config = config,
                    privateKeyUri = uri
                )
            }
        } else {
            var issue: SshIssue? = null
            val password = credentialStore.getPassword(config.id) { issue = it }
            issue?.let { return Result.Problem(it) }

            if (password.isNullOrBlank()) {
                Result.Problem(SshIssue.MissingCredential(SshAuthMethod.PASSWORD))
            } else {
                Result.Ready(
                    config = config,
                    password = password
                )
            }
        }
    }
    /**
     * 检查当前操作提供的认证材料。
     *
     * 用于尚未保存的设备或设置页面中的临时认证材料。
     * 不保存密码、不保存私钥，也不建立 SSH 连接。
     */
    fun authenticate(
        config: WakeConfig,
        password: String?,
        privateKeyBytes: ByteArray?
    ): Result {
        if (config.wolMode != WakeConfig.WOL_MODE_SSH) {
            return Result.Ready(config)
        }

        return if (config.sshAuthMethod == WakeConfig.SSH_AUTH_KEY) {
            if (privateKeyBytes != null && privateKeyBytes.isNotEmpty()) {
                Result.Ready(config)
            } else {
                Result.Problem(SshIssue.MissingCredential(SshAuthMethod.PRIVATE_KEY))
            }
        } else {
            if (!password.isNullOrBlank()) {
                Result.Ready(config)
            } else {
                Result.Problem(SshIssue.MissingCredential(SshAuthMethod.PASSWORD))
            }
        }
    }

    internal fun saveManualKey(id: String, text: String) = credentialStore.saveManualKey(id, text)
    internal fun manualKey(id: String, onIssue: (SshIssue) -> Unit) = credentialStore.manualKey(id, onIssue)
    internal fun hasManualKey(id: String) = credentialStore.hasManualKey(id)
    internal fun clearManualKey(id: String) = credentialStore.clearManualKey(id)

    // Owned only by one serial wake. Never retained while a dialog is open.
    internal class RoundSecrets : java.io.Closeable {
        var method = 0
        var password: String? = null
        var key: ByteArray? = null
        var snapshot: java.util.Properties? = null

        override fun close() {
            password = null
            snapshot = null
            key?.fill(0)
            key = null
        }
    }

    // Null overrides use stored values. Each source is opened only when reached.
    internal suspend fun tryCredentials(
        config: WakeConfig,
        password: String? = null,
        fileUri: String? = null,
        manual: String? = null,
        client: OpenWrtSshClient,
        round: RoundSecrets? = null,
        useHistory: Boolean = false,
        attempt: suspend (String?, ByteArray?) -> SshIssue?
    ): SshIssue? {
        if (config.credentialsPending) return SshIssue.CredentialFailure(
            SshPhase.CREDENTIAL_WRITE, "CredentialCommitException", SshFailureReason.UNAVAILABLE)
        if (!WakeConfig.validAuthMask(config.sshAuthMethod)) return SshIssue.InvalidConfig(SshConfigError.BASE_FIELD_UNSAFE)
        // Only saved, multi-credential wakes participate. Scans, diagnosis,
        // unsaved overrides and the single-credential path keep their original behavior.
        val snapshot = if (useHistory && password == null && config.sshAuthMethod.countOneBits() > 1) {
            round?.snapshot ?: try {
                routes.awaitWrite()
                credentialStore.snapshot().also { round?.snapshot = it }
            } catch (error: Exception) {
                return classifySshFailure(error, SshPhase.CREDENTIAL_READ, SshAuthMethod.PASSWORD)
            }
        } else null
        val reader = credentialStore.Reader(snapshot)
        val hint = if (snapshot != null) credentialStore.preferenceKey(config) else null
        val previous = hint?.let { snapshot?.getProperty(it)?.toIntOrNull() }
        val keyFirst = previous == WakeConfig.SSH_AUTH_MANUAL || previous == WakeConfig.SSH_AUTH_KEY
        val order = if (previous == WakeConfig.SSH_AUTH_KEY) fileFirst else methods
        // With two stored keys and no password, defer both to this endpoint's
        // identity list. A failed route must not pin the next host to the first key.
        val keysOnly = snapshot != null && config.sshAuthMethod and WakeConfig.SSH_AUTH_PASSWORD == 0
        for ((index, method) in order.withIndex()) {
            if (!keysOnly && config.sshAuthMethod and method == 0) continue
            if (round != null && round.method != 0 && round.method != method) continue
            ensureOperationActive()
            var error: SshIssue? = null
            var secret: String? = null
            val bytes = try {
                if (keysOnly) null else if (round?.method == method) {
                    secret = round.password
                    round.key
                } else when (method) {
                    WakeConfig.SSH_AUTH_PASSWORD -> {
                        secret = password ?: reader.password(config.id) { error = it }
                        null
                    }
                    WakeConfig.SSH_AUTH_MANUAL -> manual?.encodeToByteArray() ?: reader.manualKey(config.id) { error = it }
                    else -> {
                        val uri = fileUri ?: getPrivateKeyUri(config.id)
                        if (uri.isNullOrBlank()) null else appContext.readSshPrivateKey(uri)
                            ?: return SshIssue.PrivateKeyFailure("Unavailable", SshPhase.PRIVATE_KEY_READ,
                                SshFailureReason.UNAVAILABLE)
                    }
                }
            } catch (e: Exception) {
                return classifySshFailure(e, SshPhase.PRIVATE_KEY_READ, SshAuthMethod.PRIVATE_KEY)
            }
            error?.let { return it }
            if (!keysOnly && secret.isNullOrBlank() && bytes == null) continue
            val deferred = if (config.sshAuthMethod.countOneBits() > 1) {
                val parent = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                val offered = mutableListOf<ByteArray>()
                val keys = ArrayList<SessionKey>(2)
                for (i in index + 1 until order.size) {
                    val next = order[i]
                    if (config.sshAuthMethod and next == 0) continue
                    keys += SessionKey(offered, next) {
                        if (next == WakeConfig.SSH_AUTH_MANUAL) {
                            manual?.encodeToByteArray() ?: reader.manualKey(config.id) { error = it }
                        } else {
                            val uri = fileUri ?: getPrivateKeyUri(config.id)
                            // Bridge the synchronous JSch callback to the cancellable SAF reader.
                            if (uri.isNullOrBlank()) null else kotlinx.coroutines.runBlocking(parent!!) {
                                appContext.readSshPrivateKey(uri)
                            }
                        }
                    }
                }
                keys
            } else emptyList()
            val issue = try {
                ensureOperationActive()
                client.primaryKeySource = method.takeIf { bytes != null }
                client.extraKeys = deferred
                client.preferKeys = keyFirst
                val failure = attempt(secret, bytes)
                if (failure == null && snapshot != null && hint != null) {
                    val actual = client.successfulAuth?.takeIf { it in methods }
                    if (actual != previous) {
                        val revision = snapshot.getProperty("revision.${config.id}")
                        routes.enqueue { credentialStore.recordMethod(config.id, hint, revision, actual) }
                    }
                }
                if (round != null && (failure.canTryNextHost() || failure is SshIssue.HostKeyUnknown)) {
                    round.method = method
                    round.password = secret
                    round.key = bytes
                }
                if (failure is SshIssue.AuthenticationFailed && deferred.isNotEmpty()) {
                    error ?: deferred.firstNotNullOfOrNull { it.issue }
                        ?: if (deferred.any { it.used }) SshIssue.AuthenticationFailed(SshAuthMethod.PRIVATE_KEY)
                        else failure
                } else failure
            } finally {
                if (round?.key !== bytes) bytes?.fill(0)
                deferred.forEach { it.clear() }
                client.extraKeys = emptyList()
                client.primaryKeySource = null
                client.preferKeys = false
            }
            return issue
        }
        return SshIssue.MissingCredential(
            if (config.sshAuthMethod and WakeConfig.SSH_AUTH_PASSWORD != 0) SshAuthMethod.PASSWORD
            else SshAuthMethod.PRIVATE_KEY
        )
    }

    private companion object {
        val fileFirst = intArrayOf(WakeConfig.SSH_AUTH_PASSWORD, WakeConfig.SSH_AUTH_KEY, WakeConfig.SSH_AUTH_MANUAL)
        val methods = intArrayOf(WakeConfig.SSH_AUTH_PASSWORD, WakeConfig.SSH_AUTH_MANUAL, WakeConfig.SSH_AUTH_KEY)
    }

    fun hasPassword(deviceId: String): Boolean {
        return credentialStore.hasPassword(deviceId)
    }

    fun getPassword(deviceId: String, onIssue: (SshIssue) -> Unit = {}): String? {
        return credentialStore.getPassword(deviceId, onIssue)
    }

    // Invalidate the editor hint on a write without retaining passwords or file contents.
    internal var passwordRevision by mutableIntStateOf(0)
        private set

    internal fun prepareEdit(id: String, password: String?, manual: String?, uri: String?) =
        if (password == null && manual == null && uri == null) null
        else credentialStore.prepareEdit(id, password, manual, uri)

    internal fun credentialsChanged() { passwordRevision++ }

    fun savePassword(deviceId: String, password: String): Boolean {
        return credentialStore.savePassword(deviceId, password).also { if (it) passwordRevision++ }
    }
    fun clearPassword(deviceId: String) {
        credentialStore.clearPassword(deviceId)
        passwordRevision++
    }
    fun getPrivateKeyUri(deviceId: String): String? {
        return privateKeyStore.getPrivateKeyUri(deviceId)
    }

    fun savePrivateKeyUri(deviceId: String, uri: String) {
        if (privateKeyStore.savePrivateKeyUri(deviceId, uri)) credentialStore.invalidateMethods(deviceId)
    }

    fun clearPrivateKey(deviceId: String) {
        if (privateKeyStore.clearPrivateKey(deviceId)) credentialStore.invalidateMethods(deviceId)
    }

    /**
     * 临时编辑引用私钥 URI 时登记；URI 尚未落库前不能被其他设备的更换/删除释放。
     */
    internal fun retainTemporaryPrivateKeyUri(uri: String) {
        privateKeyStore.retainTemporaryUri(uri)
    }

    /**
     * 临时编辑结束引用私钥 URI；最后一个引用消失且没有设备记录时才释放授权。
     */
    internal fun releaseTemporaryPrivateKeyUri(uri: String, pendingCommit: Boolean = false) {
        privateKeyStore.releaseTemporaryUri(uri, pendingCommit)
    }
}
/**
 * 唤醒来源。
 *
 * 认证弹窗会把"这次唤醒是从哪来的"弄丢，
 * 认证恢复后需要靠它决定成功时记录什么：
 * - SHORTCUT：更新桌面快捷方式的最近使用顺序
 * - 其他：更新主页已选设备快照
 */
enum class WakeOrigin {
    HOME,
    SHORTCUT,
    BATCH,
    DEVICE_LIST,
}

/**
 * 认证请求属于哪个入口。
 *
 * 用于两件事：
 * 1. 页面销毁时只清理自己的请求，不误清另一个入口；
 * 2. 新请求到达时，明确处理旧请求，而不是静默覆盖。
 */
enum class AuthOwner {
    HOME,
    SCAN
}

/**
 * 认证交互结束后，回到业务侧的续体。
 *
 * 唤醒和扫描各自提供自己的续体，
 * 因此扫描的续体里绝不会出现 WakeExecutor。
 */
fun interface AuthContinuation {
    fun resume(resolution: AuthResolution)
}

/**
 * 扫描任务的认证上下文。
 *
 * 认证弹窗期间必须原样保留：
 * - 本次扫描使用的 WakeConfig
 * - 密码覆盖值
 * - 私钥字节
 * - 记住密码要存给哪个设备
 */
data class ScanAuthSession(
    val config: WakeConfig,
    val passwordOverride: String? = null,
    val privateKeyBytes: ByteArray? = null,
    val deviceId: String? = null
) {
    override fun toString(): String = "ScanAuthSession(credentials=[REDACTED])"
}

/**
 * 唯一的认证请求模型。
 *
 * 只描述"需要用户做什么"，不包含任何业务执行逻辑。
 */
sealed interface AuthRequest {

    val owner: AuthOwner

    val fingerprint: String?

    val continuation: AuthContinuation

    data class Password(
        override val owner: AuthOwner,
        override val continuation: AuthContinuation
    ) : AuthRequest {
        // Per-request, memory-only input. The data class representation excludes both fields.
        internal var input by mutableStateOf("")
        internal var saveInput by mutableStateOf(false)
        override val fingerprint: String? = null
    }

    data class PrivateKey(
        override val owner: AuthOwner,
        override val continuation: AuthContinuation
    ) : AuthRequest {
        override val fingerprint: String? = null
    }

    class TrustAddresses(
        val hostKeys: Map<String, String>,
        val port: Int,
        override val continuation: AuthContinuation
    ) : AuthRequest {
        override val owner = AuthOwner.HOME
        override val fingerprint: String? = null
        var selected by mutableStateOf(hostKeys.keys.toSet())
    }

    data class UnknownHost(
        override val owner: AuthOwner,
        override val fingerprint: String?,
        override val continuation: AuthContinuation,
        val host: String = "",
        val port: Int = 22
    ) : AuthRequest

    data class HostKeyChanged(
        override val owner: AuthOwner,
        override val fingerprint: String?,
        override val continuation: AuthContinuation,
        val host: String = "",
        val port: Int = 22
    ) : AuthRequest

    /**
     * 本地网络权限：没有弹窗，
     * 由 WOLApp 把系统授权结果交回来。
     */
    data class LocalNetworkPermission(
        override val owner: AuthOwner,
        override val continuation: AuthContinuation
    ) : AuthRequest {
        internal val identity = Any()
        override val fingerprint: String? = null
    }
}

/**
 * 用户在认证弹窗里做出的决定。
 */
sealed interface AuthResolution {

    data class Password(
        val password: String,
        val remember: Boolean
    ) : AuthResolution {
        override fun toString(): String = "Password(password=[REDACTED], remember=$remember)"
    }

    data object ChoosePrivateKey : AuthResolution

    data class PrivateKeyPicked(
        val uri: Uri?
    ) : AuthResolution {
        override fun toString(): String = "PrivateKeyPicked(uri=[REDACTED])"
    }

    data object TrustHostKey : AuthResolution

    data object ClearHostKey : AuthResolution

    data object Dismissed : AuthResolution

    data class Permission(
        val granted: Boolean
    ) : AuthResolution
}

// 新主机的确认不能授权替换已保存的密钥，反之亦然。
internal fun AuthResolution.confirmedHostKey(issue: SshIssue): SshIssue.HostKey? = when (this) {
    AuthResolution.TrustHostKey -> issue as? SshIssue.HostKeyUnknown
    AuthResolution.ClearHostKey -> issue as? SshIssue.HostKeyChanged
    else -> null
}

/**
 * 全 App 唯一的认证交互状态。
 *
 * 只保存"当前待处理的认证请求"，
 * 不保存密码、不建立连接、不做任何认证判断。
 */
class AuthenticationController {

    var current: AuthRequest? by mutableStateOf(null)
        private set

    /**
     * 显示一个新的认证请求。
     *
     * 不允许静默覆盖：
     * - 旧请求存在时，先按"被取代"收尾，让旧业务把 sending /
     *   批量状态 / pendingScan 清理掉；
     * - 然后再挂上新请求，保证同一时刻只有一个待处理请求。
     */
    private fun releaseDraft(request: AuthRequest) {
        if (request is AuthRequest.Password) {
            request.input = ""
            request.saveInput = false
        }
    }

    fun show(request: AuthRequest) {
        val existing = current

        if (existing != null) {
            current = null
            releaseDraft(existing)
            existing.continuation.resume(AuthResolution.Dismissed)
        }

        current = request
    }

    /**
     * 页面销毁时只清理自己的请求。
     *
     * 不能误清另一个入口的请求。
     */
    fun clearOwned(owner: AuthOwner) {
        val existing = current ?: return

        if (existing.owner != owner) {
            return
        }

        current = null
        releaseDraft(existing)
        existing.continuation.resume(AuthResolution.Dismissed)
    }

    /**
     * 交回用户决定。
     *
     * 先清空当前请求，再执行续体，
     * 防止续体内部再次弹窗时被旧请求覆盖。
     */
    fun resolve(resolution: AuthResolution, expectedRequest: AuthRequest): Boolean {
        val request = current ?: return false
        // 身份比较，内容相同的旧请求也不能消费新请求。
        if (request !== expectedRequest) return false
        current = null
        releaseDraft(request)
        request.continuation.resume(resolution)
        return true
    }
}

/** 统一问题到现有交互的映射，不持有或恢复任何业务操作。 */
internal fun Context.sshAuthRequest(issue: SshIssue, owner: AuthOwner, continuation: AuthContinuation, host: String = "", port: Int = 22): AuthRequest? = when (issue) {
    is SshIssue.MissingCredential -> when (issue.method) {
        SshAuthMethod.PASSWORD -> AuthRequest.Password(owner, continuation)
        SshAuthMethod.PRIVATE_KEY -> AuthRequest.PrivateKey(owner, continuation)
    }
    is SshIssue.CredentialFailure -> if (issue.method == SshAuthMethod.PRIVATE_KEY) AuthRequest.PrivateKey(owner, continuation) else AuthRequest.Password(owner, continuation)
    is SshIssue.AuthenticationFailed -> if (issue.method == SshAuthMethod.PASSWORD) {
        AuthRequest.Password(owner, continuation)
    } else null // 保留私钥被拒绝时的信息提示，不自动改成选择私钥。
    is SshIssue.HostKeyUnknown -> AuthRequest.UnknownHost(owner,
        issue.fingerprint ?: if (owner == AuthOwner.HOME) getString(R.string.unknown_fingerprint) else null, continuation, host, port)
    is SshIssue.HostKeyChanged -> AuthRequest.HostKeyChanged(owner, issue.fingerprint, continuation, host, port)
    else -> null
}

internal val SshIssue.isPrivateKeyRejection: Boolean
    get() = this is SshIssue.AuthenticationFailed && method == SshAuthMethod.PRIVATE_KEY

internal fun Context.sshCommandMessage(message: String, output: String, errorOutput: String): String = buildString {
    append(message)
    if (output.isNotBlank()) append("\n").append(getString(R.string.output)).append("：").append(output)
    if (errorOutput.isNotBlank()) append("\n").append(getString(R.string.error)).append("：").append(errorOutput)
}

/** 业务结果保持结构化；只有展示时才读取既有本地化资源。 */
internal fun Context.sshIssueMessage(problem: WakeExecutor.Result.SshProblem): String =
    if (problem.failures.size < 2) sshIssueMessage(problem.issue)
    else problem.failures.entries.joinToString("\n") { (address, issue) -> "$address · " + sshIssueMessage(issue) }

internal fun Context.sshIssueMessage(issue: SshIssue, owner: AuthOwner = AuthOwner.HOME): String = when (issue) {
    is SshIssue.InvalidConfig -> getString(when (issue.reason) {
        SshConfigError.HOST -> R.string.security_host_invalid
        SshConfigError.HOST_MISSING -> if (owner == AuthOwner.SCAN) R.string.scan_router_required else R.string.ssh_host_unconfigured
        SshConfigError.USERNAME -> R.string.security_username_invalid
        SshConfigError.USERNAME_MISSING -> R.string.ssh_username_unconfigured
        SshConfigError.PORT -> R.string.security_port_invalid
        SshConfigError.MAC -> R.string.security_mac_tampered
        SshConfigError.ARGS_TOO_LONG -> R.string.security_args_too_long
        SshConfigError.ARGS_UNSAFE -> R.string.security_args_unsafe
        SshConfigError.BASE_FIELD_UNSAFE -> R.string.security_base_field_unsafe
    })
    is SshIssue.CredentialFailure -> getString(if (issue.method == SshAuthMethod.PRIVATE_KEY) R.string.ssh_key_read_failed else R.string.ssh_credential_read_failed)
    is SshIssue.CommandResultUnknown -> sshCommandMessage(getString(R.string.ssh_command_result_unknown), issue.output, issue.errorOutput)
    is SshIssue.CommandFailed -> sshCommandMessage(
        getString(R.string.ssh_exec_failed) + "\n" + getString(R.string.exit_code) + "：" + issue.exitCode,
        issue.output, issue.errorOutput
    )
    is SshIssue.Timeout -> getString(if (owner == AuthOwner.SCAN) R.string.wake_scan_timeout else R.string.ssh_exec_timeout)
    is SshIssue.ReadLimitExceeded -> getString(
        if (issue.source == ltd.aibit.candywake.ssh.SshReadSource.PRIVATE_KEY) R.string.ssh_private_key_too_large else R.string.ssh_output_too_large,
        issue.limitBytes / 1024
    )
    is SshIssue.PrivateKeyFailure -> getString(R.string.ssh_key_read_failed)
    is SshIssue.ConnectionFailed -> getString(R.string.ssh_connect_failed) + "：" + issue.exceptionType
    is SshIssue.Unexpected -> getString(if (owner == AuthOwner.SCAN) R.string.ssh_scan_failed else R.string.unknown_error) + "：" + issue.exceptionType
    is SshIssue.HostKeyStorageFailed -> getString(
        if (issue.operation == SshHostKeyOperation.SAVE) {
            if (owner == AuthOwner.HOME) R.string.save_host_key_failed else R.string.ssh_host_key_save_failed
        } else {
            if (owner == AuthOwner.HOME) R.string.clear_old_keys_failed else R.string.ssh_host_key_clear_failed
        }
    )
    is SshIssue.MissingCredential -> getString(if (issue.method == SshAuthMethod.PASSWORD) R.string.ssh_password_empty else R.string.ssh_key_empty)
    is SshIssue.AuthenticationFailed -> getString(if (issue.method == SshAuthMethod.PASSWORD) R.string.ssh_password_auth_failed else R.string.ssh_private_key_auth_failed)
    is SshIssue.HostKeyUnknown -> getString(R.string.ssh_host_key_unverified)
    is SshIssue.HostKeyChanged -> getString(R.string.ssh_host_key_changed)
    SshIssue.InvalidProbeOutput -> getString(R.string.wake_scan_output_format_error)
    SshIssue.LocalNetworkPermissionDenied -> getString(R.string.ssh_local_network_permission_denied)
}
