package ltd.aibit.candywake.wake
import android.content.Context
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.security.SshCredentialStore
import ltd.aibit.candywake.security.SshPrivateKeyStore
import ltd.aibit.candywake.ssh.SshIssue
import ltd.aibit.candywake.ssh.SshAuthMethod
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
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

    fun hasPassword(deviceId: String): Boolean {
        return credentialStore.hasPassword(deviceId)
    }

    fun getPassword(deviceId: String, onIssue: (SshIssue) -> Unit = {}): String? {
        return credentialStore.getPassword(deviceId, onIssue)
    }

    // Invalidate the editor hint on a write without retaining passwords or file contents.
    internal var passwordRevision by mutableIntStateOf(0)
        private set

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
        privateKeyStore.savePrivateKeyUri(deviceId, uri)
    }

    fun clearPrivateKey(deviceId: String) {
        privateKeyStore.clearPrivateKey(deviceId)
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
    internal fun releaseTemporaryPrivateKeyUri(uri: String) {
        privateKeyStore.releaseTemporaryUri(uri)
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

    data class UnknownHost(
        override val owner: AuthOwner,
        override val fingerprint: String?,
        override val continuation: AuthContinuation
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
