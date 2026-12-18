package ltd.aibit.candywake.ssh

import ltd.aibit.candywake.util.ensureOperationActive
import ltd.aibit.candywake.util.ensureThreadActive
import ltd.aibit.candywake.util.rethrowCancellation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Context
import ltd.aibit.candywake.schedule.isLocalSshAddress
import ltd.aibit.candywake.schedule.lanOverride
import ltd.aibit.candywake.schedule.localHostname
import ltd.aibit.candywake.R
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.util.SecurityUtils
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSch
import com.jcraft.jsch.UserInfo
import android.net.Network
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.Properties
import com.jcraft.jsch.HostKey
import ltd.aibit.candywake.model.hosts
import com.jcraft.jsch.HostKeyRepository
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
enum class WakeProgram(val method: Int) {
    ETHERWAKE(WakeConfig.WAKE_METHOD_ETHERWAKE),
    MERLIN(WakeConfig.WAKE_METHOD_MERLIN),
    VYOS(WakeConfig.WAKE_METHOD_VYOS),
    WOL(WakeConfig.WAKE_METHOD_WOL),
    UBUNTU(WakeConfig.WAKE_METHOD_UBUNTU)
}

data class WakeProgramScanCandidate(
    val program: WakeProgram,
    val interfaceName: String = "",
    val extraArgs: String = "",
    val targetBroadcast: String = "",
    val udpPort: Int = 9
)

sealed interface WakeProgramScanResult {

    data class Success(
        val candidates: List<WakeProgramScanCandidate>,
        val sectionsComplete: Boolean = true
    ) : WakeProgramScanResult

    data class Problem(val issue: SshIssue) : WakeProgramScanResult
}
/**
 * 仅接受用户明确确认过指纹的 SSH Host Key。
 *
 * 负责：
 * 1. 在 SSH 握手期间取得服务器实际公钥。
 * 2. 计算 SHA-256 指纹并与用户确认的指纹比较。
 * 3. 一致时才保存到原有 known_hosts 仓库。
 * 4. 不一致时拒绝信任。
 */
private class ConfirmedHostKeyRepository(
    private val delegate: FileHostKeyRepository,
    private val jsch: JSch,
    private val expectedFingerprint: String,
    private val replaceChanged: Boolean
) : HostKeyRepository by delegate {
    var isConfirmedAndSaved: Boolean = false
        private set
    var issue: SshIssue? = null
        private set
    override fun check(host: String, key: ByteArray): Int {
        ensureThreadActive()
        issue = null
        isConfirmedAndSaved = false
        return try {
            val candidate = HostKey(host, key)
            val actual = candidate.getFingerPrint(jsch)
            if (!MessageDigest.isEqual(expectedFingerprint.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))) {
                issue = SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE, SshPhase.HOST_KEY_VERIFY, reason = SshFailureReason.FINGERPRINT_MISMATCH)
                HostKeyRepository.CHANGED
            } else if (delegate.confirm(candidate, key, replaceChanged)) {
                isConfirmedAndSaved = true
                HostKeyRepository.OK
            } else {
                issue = delegate.lastIssue ?: SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE, SshPhase.HOST_KEY_VERIFY, reason = SshFailureReason.VERIFICATION_FAILED)
                HostKeyRepository.CHANGED
            }
        } catch (error: Exception) {
            rethrowCancellation(error)
            issue = delegate.lastIssue ?: classifySshFailure(error, SshPhase.HOST_KEY_VERIFY, SshAuthMethod.PASSWORD)
            HostKeyRepository.CHANGED
        }
    }
}
/**
 * 多平台 SSH 设备客户端
 *
 * 负责：
 * - SSH 密码认证
 * - SSH 私钥认证
 * - known_hosts / Host Key 校验
 * - Host Key 信任与清除
 * - 远程唤醒命令构建与执行
 *
 * 实际唤醒业务入口由 wake/WakeExecutor 统一管理。
 */
class OpenWrtSshClient(
    private val context: Context,
    private val boundNetwork: Network? = null
) {

    // Only shorten the TCP wait when alternatives exist. The SSH handshake,
    // authentication and command keep their own original budgets.
    internal var hasAlternatives = false
    internal var primaryKeySource: Int? = null
    internal var preferKeys = false
    internal var successfulAuth: Int? = null
        private set
    internal var extraKeys: List<SessionKey> = emptyList()

    private fun redact(text: String, password: String?, key: ByteArray?) =
        extraKeys.fold(redactSshOutput(text, password, key)) { safe, identity -> identity.redact(safe) }

    companion object {

        private const val KNOWN_HOSTS_FILE = "known_hosts"

        internal const val CONNECT_TIMEOUT_MS = 5_000

        private const val EXECUTE_TIMEOUT_MS = 5_000
        private const val SCAN_TOTAL_TIMEOUT_MS = 8_000
        private val SCAN_COMMAND = """
    printf '%s\n' '__WOL4_SCAN_BEGIN__'
    
    printf '%s\n' '__WOL4_ETHERWAKE__'
    command -v etherwake 2>/dev/null || which etherwake 2>/dev/null || true
    
    printf '%s\n' '__WOL4_ETHER_WAKE__'
    command -v ether-wake 2>/dev/null || which ether-wake 2>/dev/null || true
    
    printf '%s\n' '__WOL4_WOL__'
    command -v wol 2>/dev/null || which wol 2>/dev/null || true
    
    printf '%s\n' '__WOL4_WAKEONLAN__'
    command -v wakeonlan 2>/dev/null || which wakeonlan 2>/dev/null || true
    
    printf '%s\n' '__WOL4_VYOS__'
    command -v vbash 2>/dev/null || true
    test -x /opt/vyatta/bin/vyatta-op-cmd-wrapper && printf '%s\n' 'VYOS_WRAPPER_FOUND' || true
    grep -E '^ID=' /etc/os-release 2>/dev/null || true
    
    printf '%s\n' '__WOL4_ROUTE__'
    ip -4 route show default 2>/dev/null || true
    
    printf '%s\n' '__WOL4_ADDR__'
    ip -4 -o addr show 2>/dev/null || true
    
    printf '%s\n' '__WOL4_SCAN_END__'
""".trimIndent()
        private const val MAX_EXTRA_ARGS_LENGTH = 32
    }

    // EOF may close stdout before exit-status. JSch closes stderr on disconnect.
    // This signal only wakes the waiter. Keep the channel flag and original deadlines authoritative.
    private suspend fun ChannelExec.awaitChannelChange(closed: CompletableDeferred<Unit>) {
        if (!closed.isCompleted) withTimeoutOrNull(20.milliseconds) { closed.await() }
        else if (!isClosed) delay(20.milliseconds)
    }

    // =========================================================
    // Host Key / known_hosts
    // =========================================================

    private fun getKnownHostsFile(): File {
        return File(
            context.filesDir,
            KNOWN_HOSTS_FILE
        )
    }

    /**
     * JSch Host Key 交互处理。
     *
     * 不允许自动接受未知或变化的 Host Key。
     * 只负责识别状态并把指纹交给上层。
     */
    private class HostKeyUserInfo(
        private val password: String? = null
    ) : UserInfo {

        var changedFingerprint: String? = null

        var hostKeyChanged: Boolean = false

        var isUnknownHost: Boolean = false

        override fun getPassword(): String? {
            return password
        }

        override fun promptPassword(
            message: String
        ): Boolean {
            return false
        }

        override fun promptPassphrase(
            message: String
        ): Boolean {
            return false
        }

        override fun getPassphrase(): String? {
            return null
        }

        override fun showMessage(
            message: String
        ) {
        }

        override fun promptYesNo(
            message: String
        ): Boolean {

            if (
                message.contains(
                    "REMOTE HOST IDENTIFICATION HAS CHANGED",
                    ignoreCase = true
                )
            ) {
                hostKeyChanged = true
                changedFingerprint =
                    extractFingerprint(message)

                return false
            }

            if (
                message.contains(
                    "can't be established",
                    ignoreCase = true
                )
            ) {
                isUnknownHost = true
                changedFingerprint =
                    extractFingerprint(message)

                return false
            }

            return false
        }

        private fun extractFingerprint(
            message: String
        ): String? {

            val regex =
                Regex(
                    "SHA256:[A-Za-z0-9+/=]+"
                )

            return regex
                .find(message)
                ?.value
        }
    }

    private fun HostKeyUserInfo.hostKeyIssue(): SshIssue? = when {
        hostKeyChanged -> SshIssue.HostKeyChanged(changedFingerprint)
        isUnknownHost -> SshIssue.HostKeyUnknown(changedFingerprint)
        else -> null
    }

    // =========================================================
    // Public SSH wake entry points
    // =========================================================

    /** 仅报告远端命令执行结果，不检测目标设备开机状态。 */
    internal suspend fun wake(
        config: WakeConfig,
        password: String,
        beforeSend: (suspend () -> Unit)? = null
    ): SshExecutionResult = withContext(Dispatchers.IO) {
        ensureOperationActive()

        validateConfig(config)?.let {
            return@withContext SshExecutionResult.Problem(it)
        }

        if (password.isBlank() && extraKeys.isEmpty()) {
            return@withContext SshExecutionResult.Problem(
                SshIssue.MissingCredential(SshAuthMethod.PASSWORD)
            )
        }

        executeSsh(config, password.takeUnless { it.isEmpty() }, null, beforeSend)
    }

    internal suspend fun wakeWithPrivateKey(
        config: WakeConfig,
        privateKeyBytes: ByteArray,
        beforeSend: (suspend () -> Unit)? = null
    ): SshExecutionResult = withContext(Dispatchers.IO) {
        ensureOperationActive()

        validateConfig(config)?.let {
            return@withContext SshExecutionResult.Problem(it)
        }

        if (privateKeyBytes.isEmpty()) {
            return@withContext SshExecutionResult.Problem(
                SshIssue.MissingCredential(SshAuthMethod.PRIVATE_KEY)
            )
        }

        executeSsh(config, null, privateKeyBytes, beforeSend)
    }

    suspend fun scanWakePrograms(
        config: WakeConfig,
        password: String? = null,
        privateKeyBytes: ByteArray? = null
    ): WakeProgramScanResult = withContext(Dispatchers.IO) {
        ensureOperationActive()

        validateConnectionConfig(config)?.let {
            return@withContext WakeProgramScanResult.Problem(it)
        }

        if (
            password.isNullOrBlank() &&
            (privateKeyBytes == null || privateKeyBytes.isEmpty())
        ) {
            return@withContext WakeProgramScanResult.Problem(
                SshIssue.MissingCredential(
                    if (config.sshAuthMethod and WakeConfig.SSH_AUTH_PASSWORD == 0) {
                        SshAuthMethod.PRIVATE_KEY
                    } else {
                        SshAuthMethod.PASSWORD
                    }
                )
            )
        }

        executeWakeProgramProbe(config, password, privateKeyBytes)
    }

    /** 认证恢复仍只执行扫描，操作凭据由扫描会话提供。 */
    suspend fun acceptAndRetryScan(
        config: WakeConfig,
        issue: SshIssue.HostKey,
        password: String? = null,
        privateKeyBytes: ByteArray? = null
    ): WakeProgramScanResult {
        ensureOperationActive()
        confirmHostKey(config, issue, password, privateKeyBytes)?.let {
            return WakeProgramScanResult.Problem(it)
        }
        return scanWakePrograms(config, password, privateKeyBytes)
    }

    /** 仅已确认的指纹变化允许替换旧密钥。真实指纹核验及写盘由同一连接完成。 */
    internal suspend fun confirmHostKey(
        config: WakeConfig,
        issue: SshIssue.HostKey,
        password: String?,
        privateKeyBytes: ByteArray?
    ): SshIssue? = acceptAndSaveHostKey(
        config, password, privateKeyBytes, issue.fingerprint,
        replaceChanged = issue is SshIssue.HostKeyChanged
    )

    /**
     * 执行一次固定的、只读的唤醒程序探测。
     *
     * 安全边界：
     * - 不接受外部 Shell 命令
     * - 不接受用户自定义参数
     * - 不执行实际 WOL
     * - 只执行内部固定的只读探测命令
     * - 一个 SSH Session 完成全部探测
     * - 整个探测过程共享 SCAN_TOTAL_TIMEOUT_MS 时间预算
     * - 无论成功、失败、超时还是异常，都会释放 SSH 资源
     */
    private suspend fun executeWakeProgramProbe(
        config: WakeConfig,
        password: String?,
        privateKeyBytes: ByteArray?
    ): WakeProgramScanResult {
        val deadline = System.nanoTime() + SCAN_TOTAL_TIMEOUT_MS.toLong() * 1_000_000L
        val repository = FileHostKeyRepository(getKnownHostsFile())
        val userInfo = HostKeyUserInfo(password)
        var session: com.jcraft.jsch.Session? = null
        var channel: ChannelExec? = null
        val method = if ((privateKeyBytes != null && privateKeyBytes.isNotEmpty())) SshAuthMethod.PRIVATE_KEY else SshAuthMethod.PASSWORD
        var phase = if (method == SshAuthMethod.PRIVATE_KEY) SshPhase.PRIVATE_KEY else SshPhase.CONNECT

        fun remainingMillis(): Int = ((deadline - System.nanoTime()).coerceAtLeast(0L) / 1_000_000L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        fun timeout() = WakeProgramScanResult.Problem(SshIssue.Timeout(phase))

        return try {
            ensureOperationActive()
            val sshSession = createSshSession(config, password, privateKeyBytes, repository, "wol4_scan_key", userInfo)
            session = sshSession
            phase = SshPhase.CONNECT
            val connectTimeout = remainingMillis().coerceAtMost(CONNECT_TIMEOUT_MS)
            if (connectTimeout <= 0) return timeout()
            sshSession.connectCancellable(connectTimeout)
            ensureOperationActive()
            userInfo.hostKeyIssue()?.let { return WakeProgramScanResult.Problem(it) }

            val channelTimeout = remainingMillis()
            if (channelTimeout <= 0) return timeout()
            phase = SshPhase.CHANNEL
            val execChannel = sshSession.openChannel("exec") as ChannelExec
            channel = execChannel
            execChannel.setCommand(SCAN_COMMAND)
            execChannel.setPty(false)
            val output = BoundedSshOutput(SCAN_OUTPUT_LIMIT)
            val closed = CompletableDeferred<Unit>()
            val errors = BoundedSshOutput(WAKE_OUTPUT_LIMIT) { closed.complete(Unit) }
            execChannel.setErrStream(errors)
            execChannel.outputStream = output
            ensureOperationActive()
            execChannel.connect(channelTimeout)
            phase = SshPhase.COMMAND
            while (!execChannel.isClosed) {
                ensureOperationActive()
                if (remainingMillis() <= 0) return timeout()
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                execChannel.awaitChannelChange(closed)
            }
            ensureOperationActive()
            userInfo.hostKeyIssue()?.let { return WakeProgramScanResult.Problem(it) }
            if (remainingMillis() <= 0) return timeout()
            // 保持原有成功语义：解析固定探测输出，不新增退出码门槛。
            when {
                output.exceeded -> WakeProgramScanResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDOUT, SCAN_OUTPUT_LIMIT))
                errors.exceeded -> WakeProgramScanResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDERR, WAKE_OUTPUT_LIMIT))
                else -> parseWakeProgramProbeOutput(output.text())
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.util.concurrent.CancellationException("Scan interrupted").apply { initCause(e) }
        } catch (e: Exception) {
            ensureOperationActive()
            val failure = classifySshFailure(e, phase, method)
            val issue = repository.lastIssue ?: userInfo.hostKeyIssue() ?: when {
                failure is SshIssue.AuthenticationFailed -> failure
                System.nanoTime() >= deadline -> SshIssue.Timeout(phase)
                else -> failure
            }
            WakeProgramScanResult.Problem(issue)
        } finally {
            try {
                channel?.disconnect()
            } catch (_: Exception) {
            }
            try {
                session?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
    private fun parseWakeProgramProbeOutput(
        rawOutput: String
    ): WakeProgramScanResult {

        val lines =
            rawOutput
                .lineSequence()
                .map { it.trim() }
                .toList()

        /*
         * 输出格式保护。
         */
        if ("__WOL4_SCAN_BEGIN__" !in lines || lines.lastOrNull { it.isNotBlank() } != "__WOL4_SCAN_END__") {
            return WakeProgramScanResult.Problem(SshIssue.InvalidProbeOutput)
        }

        var sectionsComplete = true
        fun readSection(startMarker: String, endMarker: String): List<String> {
            val start = lines.indexOf(startMarker)
            if (start < 0) {
                sectionsComplete = false
                return emptyList()
            }
            var end = start + 1
            while (end < lines.size && lines[end] != endMarker) end++
            if (end == lines.size) sectionsComplete = false
            return lines.subList(start + 1, end)
        }

        fun hasProgram(start: String, end: String): Boolean = readSection(start, end).any { line ->
            line.isNotBlank() && !line.startsWith("__") &&
                !line.startsWith("ID=") && line != "VYOS_WRAPPER_FOUND"
        }

        // -----------------------------------------------------
        // IPv4 地址 / 广播地址
        // -----------------------------------------------------

        val addressSection = readSection(
            "__WOL4_ADDR__",
            "__WOL4_SCAN_END__"
        )

        val interfaceBroadcasts = mutableMapOf<String, String>()

        val addressRegex = Regex(
            """^\d+:\s+(\S+)\s+inet\s+\d+\.\d+\.\d+\.\d+/\d+\s+brd\s+(\d+\.\d+\.\d+\.\d+)"""
        )

        for (line in addressSection) {
            val match = addressRegex.find(line) ?: continue
            val interfaceName = match.groupValues[1]
            val broadcast = match.groupValues[2]

            if (interfaceName != "lo") {
                interfaceBroadcasts[interfaceName] = broadcast
            }
        }

        // -----------------------------------------------------
// 选择可靠的 LAN 唤醒接口
// -----------------------------------------------------

        val excludedInterface = { name: String ->
            name.startsWith("ppp", ignoreCase = true) ||
                    name.startsWith("wan", ignoreCase = true) ||
                    name.startsWith("wwan", ignoreCase = true) ||
                    name.startsWith("tun", ignoreCase = true) ||
                    name.startsWith("tap", ignoreCase = true) ||
                    name.startsWith("docker", ignoreCase = true) ||
                    name.startsWith("veth", ignoreCase = true)
        }

        val explicitLanInterface = listOf("br-lan", "br0", "lan").firstOrNull(interfaceBroadcasts::containsKey)

        val selectedInterface = explicitLanInterface
            ?: interfaceBroadcasts.keys.singleOrNull { !excludedInterface(it) }.orEmpty()
        val selectedBroadcast =
            interfaceBroadcasts[selectedInterface] ?: ""

        // VyOS 能力检测

        val vyosSection = readSection(
            "__WOL4_VYOS__",
            "__WOL4_ROUTE__"
        )

        val vyosDetected = vyosSection.any { line ->
            line == "VYOS_WRAPPER_FOUND" ||
                    line.equals("ID=vyos", ignoreCase = true) ||
                    line.equals("""ID="vyos"""", ignoreCase = true)
        }

        // -----------------------------------------------------
        // 组装扫描结果
        // -----------------------------------------------------

        val candidates = mutableListOf<WakeProgramScanCandidate>()

        fun addCandidate(program: WakeProgram, extraArgs: String = "") {
            candidates += WakeProgramScanCandidate(
                program = program,
                interfaceName = selectedInterface,
                extraArgs = extraArgs,
                targetBroadcast = selectedBroadcast
            )
        }

        if (hasProgram("__WOL4_ETHERWAKE__", "__WOL4_ETHER_WAKE__")) addCandidate(WakeProgram.ETHERWAKE, "-b")
        if (hasProgram("__WOL4_ETHER_WAKE__", "__WOL4_WOL__")) addCandidate(WakeProgram.MERLIN)
        if (hasProgram("__WOL4_WOL__", "__WOL4_WAKEONLAN__")) addCandidate(WakeProgram.WOL)
        if (hasProgram("__WOL4_WAKEONLAN__", "__WOL4_VYOS__")) addCandidate(WakeProgram.UBUNTU)
        if (vyosDetected) addCandidate(WakeProgram.VYOS)

        return WakeProgramScanResult.Success(candidates, sectionsComplete)
    }
// =========================================================
    // Unified SSH execution core
    // =========================================================

    /**
     * SSH 实际执行核心。
     *
     * wake() 与 wakeWithPrivateKey()
     * 原本存在两套几乎完全重复的连接/执行代码。
     *
     * 这里仅统一内部实现，不改变两个公开接口的行为。
     */
    private fun createSshSession(
        config: WakeConfig,
        password: String?,
        privateKeyBytes: ByteArray?,
        repository: FileHostKeyRepository,
        identityName: String,
        userInfo: HostKeyUserInfo
    ): com.jcraft.jsch.Session {

        val jsch = JSch()

        jsch.hostKeyRepository = repository

        // 私钥认证：保留调用方原来的身份名称
        if (
            privateKeyBytes != null &&
            privateKeyBytes.isNotEmpty()
        ) {
            jsch.addIdentity(
                identityName,
                privateKeyBytes,
                null,
                null
            )
        }

        val sshSession = jsch.getSession(
            config.sshUsername.trim(),
            normalizeRouterHost(config.routerHost),
            config.sshPort
        )
// Socket 读取超时
        sshSession.timeout = CONNECT_TIMEOUT_MS.coerceAtLeast(1)
        // 密码认证
        if (!password.isNullOrBlank()) {
            sshSession.setPassword(password.toByteArray(Charsets.UTF_8))
        }

        // 未知或变化的 Host Key 仍然需要明确确认
        val properties = Properties()
        properties["StrictHostKeyChecking"] = "ask"
        if (extraKeys.isNotEmpty()) {
            val repository = jsch.identityRepository
            repository.identities.mapNotNullTo(extraKeys.first().offered) { it.publicKeyBlob }
            sshSession.setIdentityRepository(object : com.jcraft.jsch.IdentityRepository by repository {
                override fun getIdentities() = repository.identities.apply { addAll(extraKeys) }
            })
            properties["PreferredAuthentications"] = if (password.isNullOrBlank()) "publickey"
                else if (preferKeys) "publickey,password,keyboard-interactive"
                else "password,publickey,keyboard-interactive"
        }
        sshSession.setConfig(properties)
        sshSession.userInfo = userInfo


        return sshSession
    }
    // Interrupting a thread does not unblock a TCP read waiting for an SSH banner.
    private suspend fun com.jcraft.jsch.Session.connectCancellable(timeout: Int) =
        suspendCancellableCoroutine { result ->
            val connecting = java.util.concurrent.atomic.AtomicReference<Socket>()
            result.invokeOnCancellation { runCatching { connecting.get()?.close() } }
            val tcpTimeout = if (hasAlternatives) minOf(timeout, CONNECT_TIMEOUT_MS / 2) else timeout
            setSocketFactory(NetworkBoundSocketFactory(boundNetwork, tcpTimeout, context) { socket ->
                connecting.set(socket)
                if (!result.isActive) throw kotlinx.coroutines.CancellationException()
            })
            try {
                connect(timeout)
                result.resumeWith(Result.success(Unit))
            } catch (error: Exception) {
                result.resumeWith(Result.failure(error))
            }
        }

    private suspend fun executeSsh(
        config: WakeConfig,
        password: String?,
        privateKeyBytes: ByteArray?,
        beforeSend: (suspend () -> Unit)?
    ): SshExecutionResult {
        var session: com.jcraft.jsch.Session? = null
        var channel: ChannelExec? = null
        val repository = FileHostKeyRepository(getKnownHostsFile())
        val userInfo = HostKeyUserInfo(password)
        val method = if (privateKeyBytes != null) SshAuthMethod.PRIVATE_KEY else SshAuthMethod.PASSWORD
        var phase = if (privateKeyBytes != null) SshPhase.PRIVATE_KEY else SshPhase.CONNECT

        var commandAttempted = false
        return try {
            ensureOperationActive()
            session = createSshSession(
                config = config,
                password = password,
                privateKeyBytes = privateKeyBytes,
                repository = repository,
                identityName = "wol4_private_key",
                userInfo = userInfo
            )
            phase = SshPhase.CONNECT
            val authentication = com.jcraft.jsch.CandyWakeAuth()
            authentication.attach(session)
            session.connectCancellable(CONNECT_TIMEOUT_MS)
            ensureOperationActive()
            userInfo.hostKeyIssue()?.let { return SshExecutionResult.Problem(it) }

            val command = buildWakeCommand(config, preview = false)
                ?: throw IllegalArgumentException(context.getString(R.string.unknown_wake_platform_driver))
            val stdout = BoundedSshOutput(WAKE_OUTPUT_LIMIT)
            val closed = CompletableDeferred<Unit>()
            val stderr = BoundedSshOutput(WAKE_OUTPUT_LIMIT) { closed.complete(Unit) }
            phase = SshPhase.CHANNEL
            channel = session.openChannel("exec") as ChannelExec
            channel.setCommand(command)
            channel.outputStream = stdout
            channel.setErrStream(stderr)
            // 发送命令前检查取消，避免已取消任务继续产生远端副作用。
            ensureOperationActive()
            beforeSend?.invoke()
            commandAttempted = true
            channel.connect(CONNECT_TIMEOUT_MS)
            phase = SshPhase.COMMAND
            val startTime = android.os.SystemClock.elapsedRealtime()
            while (!channel.isClosed) {
                ensureOperationActive()
                channel.awaitChannelChange(closed)
                if (android.os.SystemClock.elapsedRealtime() - startTime > EXECUTE_TIMEOUT_MS) {
                    return SshExecutionResult.Problem(SshIssue.CommandResultUnknown(SshPhase.COMMAND, SshFailureReason.TIMEOUT))
                }
            }
            ensureOperationActive()
            if (stdout.exceeded) return SshExecutionResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDOUT, WAKE_OUTPUT_LIMIT))
            if (stderr.exceeded) return SshExecutionResult.Problem(SshIssue.ReadLimitExceeded(SshReadSource.STDERR, WAKE_OUTPUT_LIMIT))
            val output = redact(stdout.text().trim(), password, privateKeyBytes)
            val errorOutput = redact(stderr.text().trim(), password, privateKeyBytes)
            val exitStatus = channel.exitStatus
            if (exitStatus == 0) {
                val primary = primaryKeySource ?: config.sshAuthMethod.takeIf {
                    privateKeyBytes != null && (it == WakeConfig.SSH_AUTH_MANUAL || it == WakeConfig.SSH_AUTH_KEY)
                }
                val finalMethod = authentication.source(primary, extraKeys)
                successfulAuth = finalMethod.takeUnless { authentication.isMultiFactor }
                SshExecutionResult.Success(output, errorOutput, config.routerHost.trim(), finalMethod,
                    multiFactor = authentication.isMultiFactor)
            } else if (exitStatus < 0) {
                SshExecutionResult.Problem(SshIssue.CommandResultUnknown(SshPhase.COMMAND, SshFailureReason.NO_EXIT_STATUS, output = output, errorOutput = errorOutput))
            } else {
                SshExecutionResult.Problem(SshIssue.CommandFailed(exitStatus, output, errorOutput))
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.util.concurrent.CancellationException("SSH operation interrupted").apply { initCause(e) }
        } catch (e: Exception) {
            ensureOperationActive()
            // 先统一识别取消/中断；普通失败仍优先报告握手记录的主机密钥状态。
            val failure = classifySshFailure(e, phase, method)
            SshExecutionResult.Problem(repository.lastIssue ?: userInfo.hostKeyIssue() ?: if (commandAttempted) {
                SshIssue.CommandResultUnknown(phase, sshFailureReason(e), sshExceptionType(e))
            } else failure)
        } finally {
            try {
                channel?.disconnect()
            } catch (_: Exception) {
            }
            try {
                session?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
    internal fun untrusted(config: WakeConfig, hosts: List<String> = config.hosts()): List<String> {
        val repo = FileHostKeyRepository(getKnownHostsFile())
        return repo.missing(hosts) { address ->
            val host = normalizeRouterHost(address)
            if (config.sshPort == 22) host else "[$host]:" + config.sshPort
        }
    }

    // Stop at the host check, after key exchange and before user authentication.
    // Confirm over a fresh connection, never by writing cached fingerprint text.
    internal suspend fun inspectHostKey(
        config: WakeConfig, timeout: Int, expected: String? = null
    ): SshIssue? {
        ensureOperationActive()
        val repo = FileHostKeyRepository(getKnownHostsFile())
        val js = JSch()
        val saved = expected?.let { ConfirmedHostKeyRepository(repo, js, it, false) }
        var checked = false
        var result: SshIssue? = null
        js.hostKeyRepository = object : HostKeyRepository by repo {
            override fun check(host: String, key: ByteArray): Int {
                ensureThreadActive()
                val fingerprint = HostKey(host, key).getFingerPrint(js)
                result = if (saved != null) {
                    saved.check(host, key)
                    saved.issue
                } else when (repo.check(host, key)) {
                    HostKeyRepository.CHANGED -> SshIssue.HostKeyChanged(fingerprint)
                    HostKeyRepository.OK -> null
                    else -> SshIssue.HostKeyUnknown(fingerprint)
                }
                checked = true
                throw com.jcraft.jsch.JSchException("Host key inspection complete")
            }
        }
        val session = js.getSession(config.sshUsername.trim(), normalizeRouterHost(config.routerHost), config.sshPort)
        return try {
            session.setConfig("StrictHostKeyChecking", "yes")
            session.connectCancellable(timeout)
            SshIssue.Unexpected(SshPhase.HOST_KEY_VERIFY, "MissingKey")
        } catch (e: Exception) {
            rethrowCancellation(e)
            ensureOperationActive()
            if (checked) result else repo.lastIssue ?: classifySshFailure(e, SshPhase.CONNECT, SshAuthMethod.PASSWORD)
        } finally {
            session.disconnect()
        }
    }

    /** 返回 null 表示真实指纹已核验并落盘；认证失败不撤销已经完成的信任确认。 */
    suspend fun acceptAndSaveHostKey(
        config: WakeConfig,
        password: String? = null,
        privateKeyBytes: ByteArray? = null,
        expectedFingerprint: String? = null,
        replaceChanged: Boolean = false
    ): SshIssue? = withContext(Dispatchers.IO) {
        ensureOperationActive()
        val confirmedFingerprint = expectedFingerprint?.trim()?.takeIf {
            it.startsWith("SHA256:") && it.length > "SHA256:".length
        } ?: return@withContext SshIssue.HostKeyStorageFailed(SshHostKeyOperation.SAVE,
            SshPhase.HOST_KEY_VERIFY, reason = SshFailureReason.FINGERPRINT_MISMATCH)
        var session: com.jcraft.jsch.Session? = null
        var confirmed: ConfirmedHostKeyRepository? = null
        val repository = FileHostKeyRepository(getKnownHostsFile())
        var phase = if (privateKeyBytes != null) SshPhase.PRIVATE_KEY else SshPhase.CONNECT
        val method = if (privateKeyBytes != null) SshAuthMethod.PRIVATE_KEY else SshAuthMethod.PASSWORD
        try {
            val jsch = JSch()
            confirmed = ConfirmedHostKeyRepository(repository, jsch, confirmedFingerprint, replaceChanged)
            jsch.hostKeyRepository = confirmed
            if (!(privateKeyBytes == null || privateKeyBytes.isEmpty())) jsch.addIdentity("wol4_private_key", privateKeyBytes, null, null)
            phase = SshPhase.CONNECT
            val activeSession = jsch.getSession(config.sshUsername.trim(), normalizeRouterHost(config.routerHost), config.sshPort)
            session = activeSession
            if (!password.isNullOrBlank()) {
                activeSession.setPassword(password.toByteArray())
            }
            activeSession.setConfig(Properties().apply { put("StrictHostKeyChecking", "yes") })
            activeSession.connectCancellable(CONNECT_TIMEOUT_MS)
            ensureOperationActive()
            confirmed.issue
        } catch (error: Exception) {
            rethrowCancellation(error)
            ensureOperationActive()
            confirmed?.issue ?: repository.lastIssue ?: if (confirmed?.isConfirmedAndSaved == true) null
                else classifySshFailure(error, phase, method)
        } finally {
            try { session?.disconnect() } catch (_: Exception) { }
        }
    }

    // =========================================================
    // SSH configuration validation
    // =========================================================

    private fun validateConnectionConfig(config: WakeConfig): SshIssue.InvalidConfig? {
        /*
         * SSH Host 是 JSch 连接参数，
         * 不参与远程 shell 命令拼接。
         */
        if (
            !ltd.aibit.candywake.model.validSshHost(
                config.routerHost
            )
        ) {

            return SshIssue.InvalidConfig(SshConfigError.HOST)
        }

        if (
            config.sshUsername.isBlank() ||
            !SecurityUtils.isShellSafe(
                config.sshUsername
            )
        ) {

            return SshIssue.InvalidConfig(SshConfigError.USERNAME)
        }

        if (
            !SecurityUtils.isValidPort(
                config.sshPort
            )
        ) {

            return SshIssue.InvalidConfig(SshConfigError.PORT)
        }

        return null
    }

    internal fun validateConfig(
        config: WakeConfig
    ): SshIssue.InvalidConfig? {

        validateConnectionConfig(config)?.let { return it }

        if (!SecurityUtils.isValidMac(config.macAddress)) {
            return SshIssue.InvalidConfig(SshConfigError.MAC)
        }

        fun argumentIssue(arg: String) = when {
            arg.trim().length > MAX_EXTRA_ARGS_LENGTH -> SshConfigError.ARGS_TOO_LONG
            !SecurityUtils.areSafeRemoteArguments(arg) -> SshConfigError.ARGS_UNSAFE
            else -> null
        }
        val issue = argumentIssue(config.ethExtraArgs) ?: argumentIssue(config.merlinExtraArgs)
            ?: argumentIssue(config.vyosExtraArgs) ?: argumentIssue(config.wolExtraArgs)
            ?: argumentIssue(config.ubuntuExtraArgs)
        if (issue != null) return SshIssue.InvalidConfig(issue)

        if (!SecurityUtils.hasValidRemoteTargets(config)) {
            return SshIssue.InvalidConfig(SshConfigError.BASE_FIELD_UNSAFE)
        }

        val port = when (config.sshWakeMethod) {
            WakeConfig.WAKE_METHOD_WOL -> config.wolUdpPort
            WakeConfig.WAKE_METHOD_UBUNTU -> config.ubuntuUdpPort
            else -> return null
        }
        if (!SecurityUtils.isValidPort(port)) return SshIssue.InvalidConfig(SshConfigError.PORT)
        return null
    }

    // =========================================================
    // Host normalization
    // =========================================================

    private fun normalizeRouterHost(
        host: String
    ): String {

        return host
            .trim()
            .removePrefix("[")
            .removeSuffix("]")
    }
}

/**
 * 定时唤醒必须绑定到实际承载局域网的那张网卡。
 *
 * JSch 自己创建 Socket 时默认走系统默认网络；Wi-Fi 只有内网、默认网络是蜂窝时，
 * SSH 会在 5 秒连接超时。这个工厂把 Socket 绑定到解析出的 LAN Network。
 */
internal class NetworkBoundSocketFactory(
    private val network: Network?,
    private val connectTimeoutMs: Int,
    private val context: Context? = null,
    private val onSocket: (Socket) -> Unit = {}
) : com.jcraft.jsch.SocketFactory {
    override fun createSocket(host: String, port: Int): Socket {
        val resolver = network ?: if (localHostname(host)) context?.lanOverride() else null
        val addresses = resolver?.getAllByName(host) ?: InetAddress.getAllByName(host)
        if (addresses.isEmpty()) throw UnknownHostException(host)
        val deadline = System.nanoTime() + connectTimeoutMs * 1_000_000L
        for ((index, address) in addresses.withIndex()) {
            ensureThreadActive()
            val remaining = (deadline - System.nanoTime()) / 1_000_000
            if (remaining <= 0) throw java.net.SocketTimeoutException()
            val route = resolver ?: if (address.isLocalSshAddress()) context?.lanOverride(address) else null
            val socket = route?.socketFactory?.createSocket() ?: Socket()
            try {
                onSocket(socket)
                val timeout = if (addresses.size == 1) connectTimeoutMs
                    else (remaining / (addresses.size - index)).coerceAtLeast(1).toInt()
                socket.connect(InetSocketAddress(address, port), timeout)
                return socket
            } catch (error: Exception) {
                runCatching { socket.close() }
                rethrowCancellation(error)
                if (error !is java.io.IOException || index == addresses.lastIndex) throw error
            }
        }
        throw UnknownHostException(host)
    }

    override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()

    override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
}
