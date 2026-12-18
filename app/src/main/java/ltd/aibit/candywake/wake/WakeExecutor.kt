package ltd.aibit.candywake.wake
import android.os.VibratorManager
import ltd.aibit.candywake.util.ensureOperationActive
import ltd.aibit.candywake.util.rethrowCancellation
import ltd.aibit.candywake.ssh.readSshPrivateKey
import android.content.Context
import ltd.aibit.candywake.R
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ssh.OpenWrtSshClient
import ltd.aibit.candywake.ssh.canTryNextHost
import ltd.aibit.candywake.ssh.SshIssue
import ltd.aibit.candywake.ssh.SshExecutionResult
import ltd.aibit.candywake.ssh.SshAuthMethod
import ltd.aibit.candywake.ssh.SshPhase
import ltd.aibit.candywake.ssh.SshConfigError
import ltd.aibit.candywake.ssh.classifySshFailure
import ltd.aibit.candywake.util.SecurityUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import android.net.Network
import ltd.aibit.candywake.schedule.findLanNetwork
import ltd.aibit.candywake.schedule.isLocalSshAddress
import ltd.aibit.candywake.schedule.resolveWakeRoute
import ltd.aibit.candywake.schedule.lanOverride
import ltd.aibit.candywake.schedule.localHostname
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds


/**
 * 所有入口共用的单设备唤醒执行层。
 *
 * Home / 配置面板 / Shortcut / Tile
 * 均通过这里执行，避免重复实现 WOL / SSH。
 */
class WakeExecutor(
    context: Context,
    private val wakeConfigDataStore: WakeConfigDataStore = WakeConfigDataStore(context),
    internal val authenticator: WakeAuthenticator = WakeAuthenticator(context)
) {

    sealed interface Result {

        data class Success(
            val message: String,
            val sshHost: String? = null,
            val authenticatedWith: Int? = null
        ) : Result

        data class Failed(
            val message: String,
            /** Only explicit transport failures are safe to retry before dispatch. */
            val retryable: Boolean = false
        ) : Result
        /** 仅在尚未发送命令时恢复原操作；续体及临时凭据只驻留本次内存上下文。 */
        class NeedLocalNetworkPermission(val retry: suspend () -> Result) : Result
        /** 仅主机密钥确认需要保留本次操作凭据；问题模型本身始终不持有凭据。 */
        data class SshProblem(
            val issue: SshIssue,
            val password: String = "",
            val privateKeyBytes: ByteArray? = null,
            val endpoint: WakeConfig? = null,
            val failures: Map<String, SshIssue> = emptyMap()
        ) : Result {
            override fun toString(): String = "SshProblem(issue=$issue)"
        }

    }

    private val appContext =
        context.applicationContext


    /**
     * 判断当前活动网络是否为蜂窝网络。
     *
     * 只负责检测，不决定是否弹窗、跳过或继续唤醒。
     */
    fun isCellularNetwork(): Boolean {
        val connectivityManager =
            appContext.getSystemService(
                Context.CONNECTIVITY_SERVICE
            ) as? android.net.ConnectivityManager
                ?: return false

        val capabilities =
            connectivityManager.activeNetwork?.let {
                connectivityManager.getNetworkCapabilities(it)
            }

        return capabilities?.hasTransport(
            android.net.NetworkCapabilities.TRANSPORT_CELLULAR
        ) == true && findLanNetwork(connectivityManager) == null
    }
    /**
     * 检查当前应用是否具有 Android 17 本地网络权限。
     *
     * 供唤醒、网段扫描、路由扫描等局域网功能统一调用。
     */
    fun hasLocalNetworkPermission(): Boolean {
        return Build.VERSION.SDK_INT < 37 ||
                androidx.core.content.ContextCompat.checkSelfPermission(
                    appContext,
                    android.Manifest.permission.ACCESS_LOCAL_NETWORK
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
    /**
     * 判断 SSH 目标是否需要 Android 17 本地网络权限。
     *
     * 公网 IP 不需要权限。
     * 局域网 IP、链路本地 IP 需要权限。
     * 域名根据实际解析出的 IP 判断。
     */
    private fun needsLocalNetworkPermission(
        host: String
    ): Boolean {

        if (Build.VERSION.SDK_INT < 37) {
            return false
        }

        val addresses = try {
            val lan = if (localHostname(host)) appContext.lanOverride() else null
            lan?.getAllByName(host) ?: InetAddress.getAllByName(host)
        } catch (e: Exception) {
            rethrowCancellation(e)
            // DNS 解析失败时不在这里改变原有 SSH 错误处理。
            return false
        }

        return addresses.any { address ->
            address.isLocalSshAddress()
        }
    }

    /**
     * 检查 SSH 目标是否需要请求本地网络权限。
     */
    fun sshNeedsLocalNetworkPermission(
        host: String
    ): Boolean {
        // 权限已授予时无需解析域名；避免每次唤醒多一次 DNS（首次冷唤醒明显）。
        return !hasLocalNetworkPermission() &&
                needsLocalNetworkPermission(host)
    }
    suspend fun vibrateOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        if (!wakeConfigDataStore.vibrationEnabled.first()) {
            return
        }

        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            appContext.getSystemService(Vibrator::class.java)
        } ?: return
        vibrator.vibrate(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            } else {
                VibrationEffect.createOneShot(
                    50L,
                    VibrationEffect.DEFAULT_AMPLITUDE
                )
            }
        )
    }
    /**
     * 唯一的正常唤醒入口。
     *
     * 所有调用方最终都应该通过这里执行单设备唤醒。
     */
    suspend fun execute(config: WakeConfig): Result = execute(config, null, null)

    internal suspend fun execute(
        config: WakeConfig,
        network: Network?,
        beforeSend: (suspend () -> Unit)? = null
    ): Result = withContext(Dispatchers.IO) {
        ensureOperationActive()

        /*
         * 最终执行层安全校验。
         *
         * UI 层可以提前校验，
         * 但这里必须再次校验，确保 Shortcut / Tile /
         * 其他入口不能绕过安全边界。
         */
        val cleanMac = SecurityUtils.cleanMacAddress(config.macAddress)
        if (invalidConfigMessage(config, cleanMac) != null) {
            return@withContext Result.Failed(
                appContext.getString(
                    R.string.security_alert
                )
            )
        }

        if (
            config.wolMode ==
            WakeConfig.WOL_MODE_SSH
        ) {
            executeSsh(config, network, beforeSend)
        } else {
            if (!hasLocalNetworkPermission()) {
                return@withContext Result.NeedLocalNetworkPermission { execute(config, network, beforeSend) }
            }
            val route = network ?: resolveWakeRoute(appContext, config).network
            sendTraditionalWol(config, cleanMac, route, beforeSend)
        }
    }

    /**
     * SSH 唤醒执行。
     */
    internal suspend fun executeVerified(config: WakeConfig, allowed: Set<String>, password: String?): Result =
        withContext(Dispatchers.IO) {
            if (allowed.isEmpty() || invalidConfigMessage(config) != null)
                Result.Failed(appContext.getString(R.string.security_alert))
            else executeSsh(config, null, null, password, allowed)
        }

    private suspend fun executeSsh(
        config: WakeConfig,
        network: Network?,
        beforeSend: (suspend () -> Unit)?,
        passwordOverride: String? = null,
        allowed: Set<String>? = null
    ): Result {
        var current = config
        var outcome: Result? = null
        val failures = if (config.alternateHosts.isEmpty()) null else linkedMapOf<String, SshIssue>()
        var untrusted: Result.SshProblem? = null
        val round = if (failures != null) WakeAuthenticator.RoundSecrets() else null
        val problem = try {
            authenticator.tryHosts(config, remember = true, allowed = allowed) { endpoint ->
                current = endpoint
                if (sshNeedsLocalNetworkPermission(endpoint.routerHost.trim())) {
                    failures?.put(endpoint.routerHost, SshIssue.LocalNetworkPermissionDenied)
                    return@tryHosts SshIssue.LocalNetworkPermissionDenied
                }
                val client = OpenWrtSshClient(appContext, network).apply { hasAlternatives = failures != null }
                val failure = authenticator.tryCredentials(endpoint, password = passwordOverride, client = client,
                    round = round, useHistory = true) { password, key ->
                    val result = if (key == null) client.wake(endpoint, password.orEmpty(), beforeSend)
                        else client.wakeWithPrivateKey(endpoint, key, beforeSend)
                    val issue = (result as? SshExecutionResult.Problem)?.issue
                    // A persisted password must not become a temporary override
                    // after trust confirmation. Resume with the same endpoint's full policy.
                    val retained = if (issue is SshIssue.HostKey && endpoint.sshAuthMethod.countOneBits() > 1)
                        passwordOverride.orEmpty() else password.orEmpty()
                    if (failures != null && issue is SshIssue.HostKeyUnknown) {
                        if (untrusted == null) untrusted = Result.SshProblem(issue, retained, endpoint = endpoint)
                    } else if (round == null || !issue.canTryNextHost()) {
                        outcome = mapSshResult(result, retained,
                            if (issue is SshIssue.HostKey) key?.copyOf() else key)
                    }
                    issue
                }
                if (failure != null) failures?.put(endpoint.routerHost, failure)
                failure
            }
        } finally {
            round?.close()
        }
        return when (problem) {
            null -> checkNotNull(outcome)
            SshIssue.LocalNetworkPermissionDenied -> Result.NeedLocalNetworkPermission {
                // Resume only endpoints not yet attempted. Earlier failures must not be replayed.
                val pending = failures?.filterValues { it === SshIssue.LocalNetworkPermissionDenied }?.keys
                withContext(Dispatchers.IO) { executeSsh(config, network, beforeSend, passwordOverride, pending) }
            }
            // Missing credentials are detected before connecting. Resume the whole route.
            is SshIssue.MissingCredential -> Result.SshProblem(problem, endpoint = config)
            else -> {
                val actual = untrusted?.takeIf { it.issue === problem }
                    ?: (outcome as? Result.SshProblem)?.takeIf { it.issue === problem }?.copy(endpoint = current)
                    ?: Result.SshProblem(problem, endpoint = current)
                if (failures == null) actual else actual.copy(failures = failures)
            }
        }
    }

    /**
     * 使用用户刚刚输入的密码执行 SSH。
     *
     * 不要求先写入 CredentialStore，
     * 因此适用于密码输入弹窗的立即重试。
     */
    suspend fun executeWithPassword(
        config: WakeConfig,
        password: String
    ): Result = withContext(Dispatchers.IO) {
        if (
            sshNeedsLocalNetworkPermission(config.routerHost.trim())
        ) {
            return@withContext Result.NeedLocalNetworkPermission { executeWithPassword(config, password) }
        }

        if (config.alternateHosts.isNotEmpty() || config.sshAuthMethod.countOneBits() > 1)
            return@withContext executeSsh(config, null, null, password)
        mapSshResult(OpenWrtSshClient(appContext).wake(config, password), password = password)
    }

    /** 信任恢复只消费底层已经分类的问题，不根据配置猜测异常阶段。 */
    suspend fun acceptAndRetry(
        config: WakeConfig,
        issue: SshIssue.HostKey,
        password: String = "",
        privateKeyBytes: ByteArray? = null
    ): Result = withContext(Dispatchers.IO) {
        ensureOperationActive()
        val multiple = config.sshAuthMethod.countOneBits() > 1
        OpenWrtSshClient(appContext).confirmHostKey(config, issue,
            if (multiple) null else password, if (multiple) null else privateKeyBytes)?.let {
            return@withContext Result.SshProblem(it)
        }
        if (multiple || (password.isEmpty() && privateKeyBytes == null)) {
            privateKeyBytes?.fill(0)
            return@withContext executeSsh(config, null, null, password.takeIf { it.isNotEmpty() })
        }
        executeAfterHostKeyAccepted(config, password, privateKeyBytes)
    }

    /**
     * Host Key 处理完成后的唯一重新执行出口。
     *
     * 明确声明为 suspend，使整个重试链保持在
     * 协程执行模型中。
     *
     * 当前调用方已经处于 Dispatchers.IO，
     * 因此这里不再额外嵌套 withContext(IO)。
     */
    private suspend fun executeAfterHostKeyAccepted(
        config: WakeConfig,
        password: String,
        privateKeyBytes: ByteArray?
    ): Result {
        if (
            sshNeedsLocalNetworkPermission(config.routerHost.trim())
        ) {
            return Result.NeedLocalNetworkPermission {
                withContext(Dispatchers.IO) { executeAfterHostKeyAccepted(config, password, privateKeyBytes) }
            }
        }
        ensureOperationActive()
        val client = OpenWrtSshClient(appContext)
        val result = if (privateKeyBytes != null) client.wakeWithPrivateKey(config, privateKeyBytes)
            else client.wake(config, password)
        return mapSshResult(result, password, privateKeyBytes)
    }

    /** 业务成功结果独立，SSH 问题原样传递到共用映射入口。 */
    private fun mapSshResult(
        result: SshExecutionResult,
        password: String = "",
        privateKeyBytes: ByteArray? = null
    ): Result {
        val mapped = when (result) {
            is SshExecutionResult.Success -> Result.Success(appContext.sshCommandMessage(
                appContext.getString(if (privateKeyBytes != null) R.string.ssh_key_auth_success else R.string.ssh_exec_success),
                result.output, result.errorOutput
            ), result.host, if (result.multiFactor) ltd.aibit.candywake.ssh.MULTI_FACTOR else result.authenticatedWith)
            is SshExecutionResult.Problem -> when (result.issue) {
                is SshIssue.HostKey -> Result.SshProblem(result.issue, password, privateKeyBytes)
                else -> Result.SshProblem(result.issue)
            }
        }
        if (privateKeyBytes != null && !(mapped is Result.SshProblem && mapped.issue is SshIssue.HostKey)) {
            privateKeyBytes.fill(0)
        }
        return mapped
    }

    /**
     * 原有传统 WOL 魔术包发送逻辑。
     *
     * 保持原有 102 字节 Magic Packet：
     * 6 字节 FF + 16 次 MAC。
     */
    private suspend fun sendTraditionalWol(
        config: WakeConfig,
        mac: String,
        network: Network?,
        beforeSend: (suspend () -> Unit)?
    ): Result {

        ensureOperationActive()
        return try {

            // The validated MAC is canonical (AA:BB:CC:DD:EE:FF). Decode directly into
            // the first copy to avoid six substrings and a separate MAC buffer.
            val magicPacket = ByteArray(6 + 16 * 6)
            magicPacket.fill(0xff.toByte(), 0, 6)
            for (index in 0 until 6) {
                val offset = index * 3
                val high = mac[offset].digitToInt(16)
                val low = mac[offset + 1].digitToInt(16)
                magicPacket[6 + index] = ((high shl 4) or low).toByte()
            }
            for (copy in 2..16) magicPacket.copyInto(magicPacket, copy * 6, 6, 12)

            /*
             * 明确区分单播和广播。
             *
             * 单播模式下地址为空时绝不能悄悄回退到广播，
             * 否则用户选择的执行模式与实际行为不一致。
             */
            val targetAddress =
                if (config.useUnicast) {

                    config.unicastAddress
                        .takeIf {
                            it.isNotBlank()
                        }
                        ?: return Result.Failed(appContext.getString(R.string.unicast_unconfigured))

                } else {

                    config.broadcastAddress
                        .takeIf {
                            it.isNotBlank()
                        }
                        ?: return Result.Failed(appContext.getString(R.string.broadcast_unconfigured))
                }

            var socket = DatagramSocket()

            try {
                network?.bindSocket(socket)

                // 显式允许发送广播数据报
                socket.broadcast = true

                val packet =
                    DatagramPacket(
                        magicPacket,
                        magicPacket.size,
                        network?.getByName(targetAddress.trim()) ?: InetAddress.getByName(targetAddress.trim()),
                        config.udpPort
                    )

                // 第一次发送
                try {

                    ensureOperationActive()
                    beforeSend?.invoke()
                    socket.send(packet)

                } catch (e: java.io.IOException) {
                    rethrowCancellation(e)
                    ensureOperationActive()

                    val isPermissionError =
                        e.message?.contains("EPERM", ignoreCase = true) == true ||
                                e.message?.contains(
                                    "Operation not permitted",
                                    ignoreCase = true
                                ) == true

                    // 只有明确的 EPERM 才重试
                    if (!isPermissionError) {
                        throw e
                    }

                    // 关闭第一次创建的 Socket
                    socket.close()

                    // 重新创建 Socket
                    socket = DatagramSocket()
                    network?.bindSocket(socket)

                    // 重新允许广播
                    socket.broadcast = true

                    // 使用相同的数据包和目标地址重试一次
                    beforeSend?.invoke()
                    socket.send(packet)
                }

                // 保留原有的唤醒优化逻辑
                if (wakeConfigDataStore.wakeOptimizationEnabled.first()) {
                    delay(80.milliseconds)
                    beforeSend?.invoke()
                    socket.send(packet)
                }

            } finally {

                // 无论成功还是失败，都确保关闭 Socket
                socket.close()
            }


            ensureOperationActive()
            Result.Success(appContext.getString(R.string.wake_command_sent))

        } catch (e: Exception) {
            rethrowCancellation(e)
            ensureOperationActive()

            val errorType =
                e.javaClass.simpleName

            val errorMessage =
                e.message
                    ?: appContext.getString(
                        R.string.unknown_error
                    )

            Result.Failed(
                "${appContext.getString(R.string.wake_failed)}：[$errorType] $errorMessage",
                retryable = e is java.net.SocketException || e is java.net.UnknownHostException
            )
        }
        }

    /**
     * 执行层最终安全校验。
     *
     * 这里不是 UI 输入校验，而是最后一道执行边界。
     */
    internal fun invalidConfigMessage(config: WakeConfig): Int? =
        invalidConfigMessage(config, SecurityUtils.cleanMacAddress(config.macAddress))

    private fun invalidConfigMessage(config: WakeConfig, cleanMac: String): Int? {
        if (!SecurityUtils.isValidMac(cleanMac)) {
            return R.string.mac_invalid
        }

        /*
         * UDP 端口属于传统 WOL 配置。
         */
        if (
            config.udpPort !in 1..65535
        ) {
            return R.string.udp_port_invalid
        }

        /*
         * SSH 端口只有 SSH 模式才是当前执行路径
         * 的有效连接参数。
         */
        if (
            config.wolMode ==
            WakeConfig.WOL_MODE_SSH &&
            config.sshPort !in 1..65535
        ) {
            return R.string.security_port_invalid
        }

        /*
         * 所有会进入命令 / 网络参数处理链的文本字段
         * 继续统一经过安全检查。
         */
        return if (SecurityUtils.hasSafeShellFields(config)) null else R.string.security_base_field_unsafe
    }
}