package ltd.aibit.candywake

import androidx.compose.runtime.*
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.*
import ltd.aibit.candywake.shortcut.Wol4Shortcuts
import ltd.aibit.candywake.ssh.*
import ltd.aibit.candywake.util.rethrowCancellation
import ltd.aibit.candywake.wake.*

private data class PendingWake(
    val config: WakeConfig,
    val origin: WakeOrigin,
    val result: WakeExecutor.Result.SshProblem
) {
    val endpoint get() = result.endpoint ?: config
}

internal class WakeInteraction(private val host: ActivityInteractions, private val scope: CoroutineScope) {
    private val context get() = host.context
    private val wakeResources get() = context.resources
    private val authController get() = host.auth
    private val wakeAuthenticator get() = host.credentials
    private val executor get() = host.executor
    private fun onMessage(text: String) = host.message(text)
    private val work = InteractionTask(scope)
    val sending get() = work.running
    var pendingConfig by mutableStateOf<WakeConfig?>(null)
        private set
    private var pendingOrigin = WakeOrigin.HOME
    private var pendingWake by mutableStateOf<PendingWake?>(null)
    private var batchDevices by mutableStateOf(emptyList<WakeConfigDataStore.DeviceRecord>())
    private val batchActive get() = batchDevices.isNotEmpty()
    private var manualBatch = false
    private var permissionDenied = false
    private var batchIndex = 0
    private var batchSuccessCount = 0
    private var batchFailedCount = 0
    private var mobileDataWarningShown = false
    private var batchErrors = emptyList<String>()
    val busy get() = sending || batchActive || pendingWake != null || authController.current != null || pendingConfig != null
    fun close() {
        work.cancel()
        scope.cancel()
        authController.clearOwned(AuthOwner.HOME)
        pendingWake = null
        pendingConfig = null
        resetBatchState()
    }

    private fun recordWakeSuccess(
        config: WakeConfig,
        origin: WakeOrigin
    ) {
        if (origin == WakeOrigin.SHORTCUT) {
            Wol4Shortcuts.recordRecent(context, config.id)
            Wol4Shortcuts.update(
                context,
                host.home.value?.devices.orEmpty(),
                host.home.value?.selected.orEmpty()
            )
        }
    }

    /**
     * 唯一的认证异常入口（Home 侧）。
     *
     * 只负责把 WakeExecutor 的认证结果
     * 变成一个统一的认证请求；
     * 具体怎么恢复唤醒由 handleAuthResolution 决定。
     */
    private fun showAuthenticationState(
        config: WakeConfig,
        result: WakeExecutor.Result.SshProblem,
        origin: WakeOrigin
    ): Boolean {
        val endpoint = result.endpoint ?: config
        val pending = PendingWake(config, origin, result)
        val continuation = AuthContinuation { resolution ->
            if (pendingWake === pending) handleAuthResolution(resolution)
        }

        val request = context.sshAuthRequest(result.issue, AuthOwner.HOME, continuation, endpoint.routerHost, endpoint.sshPort) ?: return false

        /*
         * 先把旧请求按"被取代"收尾，再挂新请求。
         *
         * pendingWake 必须在 show 之后再写：
         * show 内部会用旧的 pendingWake 走一遍取消逻辑，
         * 写早了会把新上下文误清掉。
         */
        authController.show(request)

        pendingWake = pending

        return true
    }

    private fun resetBatchState() {
        batchDevices = emptyList()
        permissionDenied = false

        batchIndex = 0
        batchSuccessCount = 0
        batchFailedCount = 0
        batchErrors = emptyList()

    }

    /**
     * 本地网络权限也走同一个认证入口，
     * 只是不渲染弹窗，等系统授权结果。
     */
    private fun requestPermission(
        onGranted: () -> Unit
    ) {

        val request = AuthRequest.LocalNetworkPermission(
            owner = AuthOwner.HOME,
            continuation = { resolution ->
                if (resolution is AuthResolution.Permission && resolution.granted) {
                    onGranted()
                } else if (batchActive && resolution is AuthResolution.Permission) {
                    permissionDenied = true
                    recordBatchResult(batchDevices[batchIndex].config,
                        WakeExecutor.Result.Failed(context.getString(R.string.local_permission_title)))
                    continueBatch()
                } else if (batchActive) {
                    resetBatchState()
                }
            }
        )
        authController.show(request)
    }

    private fun processResult(
        config: WakeConfig,
        result: WakeExecutor.Result,
        origin: WakeOrigin
    ) {
        val deviceName = config.name.ifBlank {
            wakeResources.getString(R.string.unnamed_device)
        }

        val deviceTitle = wakeResources.getString(
            R.string.wake_result_device,
            deviceName
        )
        when (result) {
            is WakeExecutor.Result.NeedLocalNetworkPermission -> {
                requestPermission {

                    work.launch {
                        val retry =
                            result.retry()

                        processResult(config, retry, origin)
                    }
                }
            }
            is WakeExecutor.Result.Success -> {
                recordWakeSuccess(config, origin)
                if (result.sshHost == null) onMessage("$deviceTitle\n${result.message}")
                else {
                    val method = when (result.authenticatedWith) {
                        WakeConfig.SSH_AUTH_PASSWORD -> R.string.ssh_used_password
                        WakeConfig.SSH_AUTH_MANUAL -> R.string.ssh_used_manual
                        WakeConfig.SSH_AUTH_KEY -> R.string.ssh_used_file
                        MULTI_FACTOR -> R.string.ssh_used_multi
                        else -> R.string.ssh_used_other
                    }
                    onMessage(wakeResources.getString(R.string.ssh_wake_sent, deviceName,
                        result.sshHost, wakeResources.getString(method)))
                }
            }

            is WakeExecutor.Result.Failed -> {
                onMessage("$deviceTitle\n${result.message}")
            }

            is WakeExecutor.Result.SshProblem -> {
                if (!showAuthenticationState(config, result, origin)) {
                    onMessage("$deviceTitle\n${context.sshIssueMessage(result)}")
                }
            }
        }
    }

    fun wakeDevice(
        target: WakeConfig,
        userInitiated: Boolean = true,
        origin: WakeOrigin = WakeOrigin.HOME,
        manual: Boolean = true
    ) {
        if (busy) return

        // 移动网络下的传统局域网 WOL，需要先让用户确认。
        if (
            target.wolMode == WakeConfig.WOL_MODE_LOCAL &&
            executor.isCellularNetwork()
        ) {
            pendingConfig = target
            pendingOrigin = origin
            return
        }

        work.launch {

            if (userInitiated) {
                executor.vibrateOnce()
            }

            val result = if (manual) host.interactiveWake(target) ?: return@launch else executor.execute(target)

            processResult(target, result, origin)
        }
    }
    private fun recordBatchResult(
        config: WakeConfig,
        result: WakeExecutor.Result
    ) {
        when (result) {
            is WakeExecutor.Result.Success -> batchSuccessCount++
            is WakeExecutor.Result.NeedLocalNetworkPermission -> return
            is WakeExecutor.Result.Failed -> recordFailure(config) { result.message }
            is WakeExecutor.Result.SshProblem -> recordFailure(config) { context.sshIssueMessage(result) }
        }
        batchIndex++
    }

    private inline fun recordFailure(config: WakeConfig, message: () -> String) {
        batchFailedCount++
        if (batchErrors.size < 3) {
            val name = config.name.ifBlank { wakeResources.getString(R.string.unnamed_device) }
            batchErrors = batchErrors + "$name：${message()}"
        }
    }

    private fun continueBatch() {
        if (!batchActive) return

        work.launch {
            while (batchActive && batchIndex < batchDevices.size) {
                val record = batchDevices[batchIndex]
                val config = record.config

                if (
                    !mobileDataWarningShown &&
                    config.wolMode == WakeConfig.WOL_MODE_LOCAL
                ) {
                    if (executor.isCellularNetwork()) {
                        mobileDataWarningShown = true
                        pendingConfig = config
                        pendingOrigin = WakeOrigin.BATCH
                        return@launch
                    }
                }

                val result = if (manualBatch) host.interactiveWake(config, permissionDenied) {
                    permissionDenied = true
                } else executor.execute(config)
                when (result) {
                    null -> { resetBatchState(); return@launch }

                    is WakeExecutor.Result.NeedLocalNetworkPermission -> {
                        if (permissionDenied) {
                            recordBatchResult(config, WakeExecutor.Result.Failed(context.getString(R.string.local_permission_title)))
                            continue
                        }
                        if (config.wolMode == WakeConfig.WOL_MODE_SSH && config.alternateHosts.isNotEmpty()) {
                            handleWakeResultAfterAuth(config, WakeOrigin.BATCH, result)
                        } else requestPermission { continueBatch() }
                        return@launch
                    }

                    else -> {
                        if (result is WakeExecutor.Result.SshProblem &&
                            showAuthenticationState(config, result, WakeOrigin.BATCH)) {
                            return@launch
                        }
                        recordBatchResult(config, result)
                        if (batchIndex < batchDevices.size) {
                            delay(100.milliseconds)
                        }
                    }
                }
            }

            if (batchActive) {

                val successCount = batchSuccessCount
                val failedCount = batchFailedCount

                val summary = context.resources.getString(
                    R.string.batch_result,
                    successCount,
                    failedCount
                )
                val message = buildString {
                    append(summary)

                    batchErrors.forEach { error ->
                        append("\n")
                        append(error)
                    }

                    val remaining = failedCount - batchErrors.size

                    if (remaining > 0) {
                        append("\n")
                        append(
                            wakeResources.getString(
                                R.string.batch_remaining_failed,
                                remaining
                            )
                        )
                    }
                }

                resetBatchState()

                onMessage(message)
            }
        }
    }
    fun wakeNow(
        selected: List<WakeConfigDataStore.DeviceRecord>, userInitiated: Boolean = true, manual: Boolean = true
    ) {
        if (busy) return
        if (selected.isEmpty()) {
            onMessage(
                context.resources.getString(
                    R.string.tile_no_selected_devices
                )
            )
            return
        }

        if (userInitiated) {
            scope.launch {
                executor.vibrateOnce()
            }
        }

        if (selected.size == 1) {
            wakeDevice(
                target = selected[0].config,
                userInitiated = false,
                manual = manual
            )
            return
        }

        manualBatch = manual
        permissionDenied = false
        batchDevices = selected

        batchIndex = 0
        batchSuccessCount = 0
        batchFailedCount = 0
        batchErrors = emptyList()
        mobileDataWarningShown = false

        continueBatch()
    }

    private suspend fun PendingWake.complete(outcome: WakeExecutor.Result) {
        if (config.alternateHosts.isNotEmpty() && endpoint.alternateHosts.isEmpty() && outcome is WakeExecutor.Result.Success) {
            withContext(Dispatchers.IO) { wakeAuthenticator.rememberEndpoint(config, endpoint.routerHost) }
        }
        // A second prompt (e.g. password after trust) stays on the original endpoint.
        val pinned = if (outcome is WakeExecutor.Result.SshProblem && outcome.endpoint == null)
            outcome.copy(endpoint = endpoint) else outcome
        handleWakeResultAfterAuth(config, origin, pinned)
    }

    private fun handleWakeResultAfterAuth(
        config: WakeConfig,
        origin: WakeOrigin,
        result: WakeExecutor.Result
    ) {
        if (batchActive) {
            when (result) {
                is WakeExecutor.Result.NeedLocalNetworkPermission -> {
                    requestPermission {

                        work.launch {
                            handleWakeResultAfterAuth(
                                config,
                                origin,
                                result.retry()
                            )
                        }
                    }
                }

                else -> {
                    if (
                        result is WakeExecutor.Result.SshProblem &&
                        showAuthenticationState(
                            config,
                            result,
                            WakeOrigin.BATCH
                        )
                    ) {
                        return
                    }

                    recordBatchResult(config, result)
                    continueBatch()
                }
            }

            return
        }

        processResult(config, result, origin)
    }

    /**
     * 认证弹窗决定的唯一处理函数（Home 侧）。
     *
     * 所有重试仍然调用 WakeExecutor，
     * 这里没有任何扫描逻辑。
     */

    private fun handleAuthResolution(resolution: AuthResolution) {
        val pending = pendingWake
            ?: return

        if (pending.config.alternateHosts.isNotEmpty() && resolution !is AuthResolution.Dismissed) {
            val snapshot = pending.config
            val current = host.home.value?.devices?.firstOrNull { it.id == snapshot.id }?.config
            if (current?.copy(lastUsedTime = snapshot.lastUsedTime) != snapshot) {
                pending.result.privateKeyBytes?.fill(0)
                pendingWake = null
                if (batchActive) resetBatchState()
                onMessage(wakeResources.getString(R.string.security_alert))
                return
            }
        }
        when (resolution) {

            is AuthResolution.Dismissed -> {
                pending.result.privateKeyBytes?.fill(0)
                pendingWake = null
                if (batchActive) {
                    resetBatchState()
                }
            }

            is AuthResolution.Permission -> Unit

            is AuthResolution.Password -> {
                pendingWake = null

                work.launch {
                    if (resolution.remember && resolution.password.isNotBlank() &&
                        host.saveCredential(pending.config.id, password = resolution.password) == null) {
                        onMessage(wakeResources.getString(R.string.ssh_password_save_failed))
                    }
                    val result =
                        executor.executeWithPassword(
                            pending.endpoint,
                            resolution.password
                        )

                    pending.complete(result)
                }
            }

            is AuthResolution.ChoosePrivateKey -> {

                if (!host.pickKey(AuthOwner.HOME) { uri ->
                    if (pendingWake === pending) {
                        if (uri != null && !context.persistReadAccess(uri)) {
                            /*
                             * 持久授权失败：提示用户并明确结束本次认证，
                             * 不能让 pendingWake / 批量状态悬空。
                             */
                            onMessage(wakeResources.getString(R.string.ssh_key_permission_failed))
                            handleAuthResolution(AuthResolution.PrivateKeyPicked(null))
                        } else {
                            handleAuthResolution(AuthResolution.PrivateKeyPicked(uri))
                        }
                    }
                }) {
                    showAuthenticationState(pending.config, pending.result, pending.origin)
                    return
                }
            }

            is AuthResolution.PrivateKeyPicked -> {
                val uri = resolution.uri

                if (uri == null) {
                    pendingWake = null
                    if (batchActive) {
                        resetBatchState()
                    }
                    return
                }

                pendingWake = null

                work.launch {
                    val mask = host.saveCredential(pending.config.id, uri = uri.toString())
                    val result = if (mask == null)
                        WakeExecutor.Result.Failed(wakeResources.getString(R.string.device_credential_update_failed))
                    else executor.execute(pending.endpoint.copy(sshAuthMethod = mask))
                    pending.complete(result)
                }
            }

            AuthResolution.TrustHostKey, AuthResolution.ClearHostKey -> {
                val current = pending.result
                pendingWake = null
                val issue = resolution.confirmedHostKey(current.issue) ?: return
                work.launch {
                    val result = executor.acceptAndRetry(pending.endpoint, issue, current.password, current.privateKeyBytes)
                    pending.complete(result)
                }
            }
        }
    }

    fun cancelMobileWarning() {
        pendingConfig = null
        if (batchActive) resetBatchState()
    }
    fun confirmMobileWarning() {
        val target = pendingConfig ?: return
        val origin = pendingOrigin
        pendingConfig = null

        work.launch {
            val result = executor.execute(target)
            if (origin == WakeOrigin.SHORTCUT) executor.vibrateOnce()
            if (batchActive) handleWakeResultAfterAuth(target, WakeOrigin.BATCH, result)
            else {

                processResult(target, result, origin)
            }
        }
    }
    fun autoWake(selected: List<WakeConfigDataStore.DeviceRecord>) {
        scope.launch {
            delay(300.milliseconds)
            wakeNow(selected, userInitiated = false, manual = false)
        }
    }
}

private suspend fun AuthenticationController.ask(build: (AuthContinuation) -> AuthRequest): AuthResolution {
    val reply = CompletableDeferred<AuthResolution>()
    val request = build(AuthContinuation { reply.complete(it) })
    show(request)
    return try { reply.await() }
    finally { if (current === request) resolve(AuthResolution.Dismissed, request) }
}

internal suspend fun ActivityInteractions.matchesDevice(config: WakeConfig): Boolean {
    val records = try { dataStore.devices.first() } catch (_: java.io.IOException) { return false }
    val saved = records.firstOrNull { it.id == config.id }?.config ?: return false
    return saved.copy(lastUsedTime = config.lastUsedTime) == config
}

// Foreground, user-requested SSH only. Never acquire a connection while waiting for a reply.
internal suspend fun ActivityInteractions.interactiveWake(
    config: WakeConfig, alreadyDenied: Boolean = false, onDenied: () -> Unit = {}
): WakeExecutor.Result? {
    if (config.wolMode != WakeConfig.WOL_MODE_SSH || config.alternateHosts.isEmpty())
        return executor.execute(config)
    val client = OpenWrtSshClient(context)
    fun invalid() = WakeExecutor.Result.Failed(context.getString(R.string.security_alert))
    if (executor.invalidConfigMessage(config) != null || client.validateConfig(config) != null) return invalid()
    if (credentials.alreadyReviewed(config) && executor.hasLocalNetworkPermission()) return executor.execute(config)
    val hosts = config.hosts()
    val missing = withContext(Dispatchers.IO) {
        if (credentials.reviewed(config)) null else
            try { client.untrusted(config, hosts) } catch (error: Exception) {
                rethrowCancellation(error)
                null // The normal client still enforces host verification and reports repository failures.
            }
    }
    // Authorize before collecting any fingerprints. A refusal excludes only
    // permission-bound endpoints for this request, never a public alternative.
    var denied = false
    if (!executor.hasLocalNetworkPermission()) {
        val needsAccess = !alreadyDenied && withContext(Dispatchers.IO) {
            // Resolve names here only when an initial fingerprint check would
            // already need them. Regular wakes still resolve just the chosen host.
            hosts.any { (':' in it || it.all { c -> c.isDigit() || c == '.' }) &&
                executor.sshNeedsLocalNetworkPermission(it) } ||
                missing.orEmpty().any { executor.sshNeedsLocalNetworkPermission(it) }
        }
        if (needsAccess) {
            val answer = auth.ask { AuthRequest.LocalNetworkPermission(AuthOwner.HOME, it) }
                as? AuthResolution.Permission ?: return null
            if (!matchesDevice(config)) return invalid()
            if (!answer.granted) onDenied()
        }
        denied = alreadyDenied || (needsAccess && !executor.hasLocalNetworkPermission())
    }
    if (missing.isNullOrEmpty()) {
        if (missing != null && !denied) withContext(Dispatchers.IO) {
            credentials.markReviewed(config, context.sshRoute(emptyList()).key)
        }
        val result = executor.execute(config)
        return if (denied && result is WakeExecutor.Result.NeedLocalNetworkPermission)
            WakeExecutor.Result.Failed(context.getString(R.string.local_permission_title)) else result
    }
    val allowed = (hosts - missing.toSet()).toMutableSet()
    if (denied && allowed.isNotEmpty()) withContext(Dispatchers.IO) {
        allowed.removeAll { executor.sshNeedsLocalNetworkPermission(it) }
    }
    val found = linkedMapOf<String, String>()
    val failures = linkedMapOf<String, SshIssue>()
    suspend fun inspect(targets: List<String>, confirm: Boolean) = withContext(Dispatchers.IO) {
        val deadline = System.nanoTime() + 10_000_000_000L
        for ((index, address) in targets.withIndex()) {
            ensureActive()
            if (executor.sshNeedsLocalNetworkPermission(address)) {
                denied = true
                continue
            }
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) { failures[address] = SshIssue.Timeout(SshPhase.CONNECT); break }
            val timeout = (left / (targets.size - index)).coerceIn(1, OpenWrtSshClient.CONNECT_TIMEOUT_MS.toLong())
            val single = config.copy(routerHost = address, alternateHosts = emptyList())
            var issue: SshIssue? = null
            val finished = withTimeoutOrNull(timeout.milliseconds) {
                issue = client.inspectHostKey(
                    single, timeout.toInt(),
                    if (confirm) found.getValue(address) else null
                )
                true
            }
            val checked = if (finished == true) issue else SshIssue.Timeout(SshPhase.CONNECT)
            when {
                checked == null -> allowed += address
                !confirm && checked is SshIssue.HostKeyUnknown && checked.fingerprint?.startsWith("SHA256:") == true ->
                    found[address] = checked.fingerprint
                checked is SshIssue.HostKeyChanged && !confirm -> allowed += address // regular separate warning
                else -> failures[address] = checked
            }
        }
    }
    inspect(missing, false)
    if (denied && found.isEmpty() && allowed.isEmpty())
        return WakeExecutor.Result.Failed(context.getString(R.string.local_permission_title))

    var password: String? = null
    if (found.isNotEmpty()) {
        if (config.sshAuthMethod == WakeConfig.SSH_AUTH_PASSWORD &&
            !withContext(Dispatchers.IO) { credentials.hasPassword(config.id) }) {
            val answer = auth.ask { AuthRequest.Password(AuthOwner.HOME, it) } as? AuthResolution.Password ?: return null
            if (!matchesDevice(config)) return invalid()
            password = answer.password
            if (answer.remember && saveCredential(config.id, password = answer.password) == null)
                message(context.getString(R.string.ssh_password_save_failed))
        }
        var batch: AuthRequest.TrustAddresses? = null
        val answer = auth.ask { next ->
            if (found.size == 1 && allowed.isEmpty()) {
                val entry = found.entries.first()
                AuthRequest.UnknownHost(AuthOwner.HOME, entry.value, next, entry.key, config.sshPort)
            } else AuthRequest.TrustAddresses(found, config.sshPort, next).also { batch = it }
        }
        if (answer != AuthResolution.TrustHostKey) return null
        if (!matchesDevice(config)) return invalid()
        inspect((batch?.selected ?: found.keys).toList(), true)
    }
    if (!denied && (found.isNotEmpty() || allowed.isNotEmpty())) withContext(Dispatchers.IO) { credentials.markReviewed(config, context.sshRoute(emptyList()).key) }
    if (allowed.isEmpty()) {
        val details = failures.entries.joinToString("\n") { (address, issue) ->
            "$address · " + context.sshIssueMessage(issue)
        }
        return WakeExecutor.Result.Failed(details.ifBlank { context.getString(R.string.ssh_no_endpoint) })
    }
    if (!matchesDevice(config)) return invalid()
    return executor.executeVerified(config, allowed, password)
}
