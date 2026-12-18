package ltd.aibit.candywake

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import ltd.aibit.candywake.model.*
import ltd.aibit.candywake.util.SecurityUtils
import ltd.aibit.candywake.ssh.*
import ltd.aibit.candywake.wake.*

internal data class PendingScan(
    val session: ScanAuthSession,
    val result: WakeProgramScanResult.Problem
)

internal class EditorInteraction(private val host: ActivityInteractions, val tasks: CoroutineScope,
    config: WakeConfig, initialId: String?) {
    private val context get() = host.context
    private val res get() = context.resources
    private val authController get() = host.auth
    val wakeAuthenticator get() = host.credentials
    private fun onMessage(text: String) = host.message(text)
    private val scan = InteractionTask(tasks)

    /**
     * 尚未落库的私钥 URI 引用。
     *
     * currentTemporaryKey 对应当前显示的新设备私钥；
     * pendingPickKey 对应扫描认证刚选中的私钥（读取成功前不能覆盖显示值）；
     * savingTemporaryKey 在保存期间接管临时引用，避免切换设备时误释放。
     */
    private class TemporaryKeyUri(val uri: String, val deviceId: String) {
        @Volatile var released = false
    }

    private var currentTemporaryKey: TemporaryKeyUri? = null
    private var pendingPickKey: TemporaryKeyUri? = null
    private var savingTemporaryKey: TemporaryKeyUri? = null

    private fun retainTemporaryKey(uri: String, deviceId: String): TemporaryKeyUri {
        wakeAuthenticator.retainTemporaryPrivateKeyUri(uri)
        return TemporaryKeyUri(uri, deviceId)
    }

    private fun releaseTemporaryKey(key: TemporaryKeyUri?) {
        if (key == null || key.released) return
        key.released = true
        wakeAuthenticator.releaseTemporaryPrivateKeyUri(key.uri)
    }

    private fun replaceCurrentTemporaryKey(uri: String, deviceId: String) {
        val previous = currentTemporaryKey
        currentTemporaryKey = retainTemporaryKey(uri, deviceId)
        releaseTemporaryKey(previous)
    }

    private fun releasePendingPick(pick: TemporaryKeyUri?) {
        if (pick == null || pendingPickKey !== pick) return
        pendingPickKey = null
        releaseTemporaryKey(pick)
    }

    private fun commitPendingPick(pick: TemporaryKeyUri?) {
        if (pick == null) return
        if (pendingPickKey === pick) pendingPickKey = null
        if (pick.released) return

        if (pick.deviceId != privateKeyDeviceId) {
            releaseTemporaryKey(pick)
            return
        }

        val previous = currentTemporaryKey
        currentTemporaryKey = pick
        releaseTemporaryKey(previous)
    }

    private fun releaseTemporaryKeysForNavigation() {
        val current = currentTemporaryKey
        currentTemporaryKey = null
        releaseTemporaryKey(current)

        val pending = pendingPickKey
        pendingPickKey = null
        releaseTemporaryKey(pending)
    }

    private fun releaseAllTemporaryKeys() {
        releaseTemporaryKeysForNavigation()

        val saving = savingTemporaryKey
        savingTemporaryKey = null
        releaseTemporaryKey(saving)
    }

    var showDeviceEditor by mutableStateOf(false)
    var editingDeviceId by mutableStateOf(initialId)
        private set
    var newDeviceId by mutableStateOf(java.util.UUID.randomUUID().toString())
    val privateKeyDeviceId get() = editingDeviceId ?: newDeviceId
    var manualDraft by mutableStateOf<String?>(null)
        private set
    var keyInput by mutableStateOf<String?>(null)
    val hostNoticeHidden get() = host.settings?.hideHostNotice == true
    fun hideHostNotice(hide: Boolean) {
        InteractionTask(tasks).launch {
            try {
                host.dataStore.hideHostNotice(hide)
            } catch (_: java.io.IOException) {
                onMessage(res.getString(R.string.schedule_save_failed))
            }
        }
    }

    var keyTooLarge by mutableStateOf(false)
        private set
    fun typeManual(input: String) {
        keyTooLarge = !fitsManualKey(input)
        if (!keyTooLarge) keyInput = input
        keyError = false
    }
    var keyError by mutableStateOf(false)
    private val keyTask = InteractionTask(tasks)
    val keyBusy get() = keyTask.running
    var manualStored by mutableStateOf(config.sshAuthMethod and WakeConfig.SSH_AUTH_MANUAL != 0)
        private set
    val hasManual get() = manualDraft?.isNotEmpty() ?: manualStored
    var privateKeyUri by mutableStateOf(if (config.sshAuthMethod and WakeConfig.SSH_AUTH_KEY != 0)
        wakeAuthenticator.getPrivateKeyUri(privateKeyDeviceId).orEmpty() else "")
    var rememberPassword by mutableStateOf(config.sshAuthMethod and WakeConfig.SSH_AUTH_PASSWORD != 0 && initialId?.let(wakeAuthenticator::hasPassword) == true)
    fun editManual() {
        if (keyTask.running) return
        keyError = false
        val draft = manualDraft
        if (draft != null || !manualStored) {
            keyInput = draft.orEmpty()
            return
        }
        val id = privateKeyDeviceId
        keyTask.launch {
            val value = withContext(Dispatchers.IO) {
                wakeAuthenticator.manualKey(id) {}?.let { try { it.decodeToString() } finally { it.fill(0) } }
            }
            if (value == null) onMessage(res.getString(R.string.manual_key_error))
            else keyInput = value
        }
    }

    fun confirmManual() {
        val input = keyInput ?: return
        if (keyTask.running) return
        keyTask.launch {
            try {
                val pem = withContext(Dispatchers.Default) { normalizeManualKey(input) }
                if (keyInput == input) {
                    manualDraft = pem
                    keyInput = null
                }
            } catch (error: Exception) {
                ltd.aibit.candywake.util.rethrowCancellation(error)
                keyError = true
            }
        }
    }

    fun dismissManual() {
        keyTask.cancel()
        keyInput = null
        keyTooLarge = false
        keyError = false
    }

    fun removeManual() { manualDraft = "" }

    fun target(id: String?, method: Int = sshAuthMethod) {
        rejectedAddress = -1
        dismissManual()
        manualDraft = null
        manualStored = method and WakeConfig.SSH_AUTH_MANUAL != 0
        scan.cancel()
        host.releaseKey(AuthOwner.SCAN)
        authController.clearOwned(AuthOwner.SCAN)
        pendingScan = null
        releaseTemporaryKeysForNavigation()

        wakeProgramScanResult = null
        editingDeviceId = id
        sshPassword = ""
        rememberPassword = method and WakeConfig.SSH_AUTH_PASSWORD != 0 && id?.let(wakeAuthenticator::hasPassword) == true
        privateKeyUri = if (method and WakeConfig.SSH_AUTH_KEY != 0) wakeAuthenticator.getPrivateKeyUri(privateKeyDeviceId).orEmpty() else ""
    }
    val schedules get() = host.schedules
    val scheduleToggle by lazy { InteractionTask(tasks) }
    fun openSchedule(id: String) = host.openSchedule(id, tasks)

    var deleteTargetId by mutableStateOf<String?>(null)
    fun deleteDevice(id: String) {
        InteractionTask(tasks).launch {
            try {
                val ok = host.repository.deleteDevice(id)
                host.message(res.getString(if (ok) R.string.device_remove_success else R.string.device_remove_failed))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                host.message(res.getString(R.string.device_remove_failed))
            } finally {
                if (deleteTargetId == id) deleteTargetId = null
            }
        }
    }

    private val saveTask = InteractionTask(tasks)
    fun saveDevice(config: WakeConfig) {
        if (saveTask.running) return

        val wasEditing = editingDeviceId != null
        val remember = rememberPassword
        val password = sshPassword
        val keyUri = privateKeyUri
        val manual = manualDraft

        // 新设备的私钥尚未落库，保存期间把临时引用交给保存任务，
        // 这样切换设备不会提前释放授权。
        val savingKey = if (!wasEditing) currentTemporaryKey?.takeIf { it.uri == keyUri } else null
        if (savingKey != null) {
            currentTemporaryKey = null
            savingTemporaryKey = savingKey
        }

        saveTask.launch {
            var configSaved = false
            try {
                val id = if (wasEditing) config.id.takeIf {
                    host.repository.saveConfig(config)
                } else host.repository.addDevice(config)

                if (id == null) {
                    // 新设备没有创建成功，选中的临时私钥授权也应随之清理。
                    if (savingKey != null && savingTemporaryKey === savingKey) {
                        savingTemporaryKey = null
                        releaseTemporaryKey(savingKey)
                        if (privateKeyUri == savingKey.uri) privateKeyUri = ""
                    }
                    host.message(res.getString(if (wasEditing) R.string.schedule_save_failed else R.string.save_device_limit))
                    return@launch
                }

                configSaved = true
                if (privateKeyDeviceId == config.id) {
                    editingDeviceId = id
                }

                // 新增设备成功后，正式保存私钥 URI。
                if (!wasEditing) {
                    val uri = if (privateKeyDeviceId == id) privateKeyUri else keyUri
                    if (uri.isNotBlank()) {
                        wakeAuthenticator.savePrivateKeyUri(id, uri)

                        // 保存期间用户可能又选了新的私钥；已落库的那份临时引用要收尾。
                        val stillTemporary = currentTemporaryKey
                        if (stillTemporary != null && stillTemporary.uri == uri) {
                            currentTemporaryKey = null
                            releaseTemporaryKey(stillTemporary)
                        }
                    }
                }

                if (manual != null) {
                    val updated = withContext(Dispatchers.IO) {
                        if (manual.isEmpty()) {
                            wakeAuthenticator.clearManualKey(id)
                            true
                        } else wakeAuthenticator.saveManualKey(id, manual)
                    }
                    if (!updated) {
                        host.message(res.getString(R.string.device_credential_update_failed))
                        return@launch
                    }
                    if (privateKeyDeviceId == id && manualDraft == manual) {
                        manualStored = manual.isNotEmpty()
                        manualDraft = null
                    }
                }
                if (remember && password.isNotBlank() &&
                    !wakeAuthenticator.savePassword(id, password)
                ) {
                    host.message(res.getString(R.string.save_password_failed))
                    return@launch
                }

                if (!remember && wasEditing) {
                    wakeAuthenticator.clearPassword(id)
                }

                if (privateKeyDeviceId == config.id) {
                    sshAuthMethod = config.sshAuthMethod
                    if (sshPassword == password) sshPassword = ""
                }

                host.message(res.getString(R.string.save_success))
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error !is java.io.IOException && error !is SecurityException) throw error
                host.message(res.getString(if (configSaved) R.string.device_credential_update_failed else R.string.schedule_save_failed))
            } finally {
                if (savingKey != null && savingTemporaryKey === savingKey) {
                    savingTemporaryKey = null
                    releaseTemporaryKey(savingKey)
                }
            }
        }
    }

    /**
     * 清除当前设备的私钥，并释放不再被任何设备或临时编辑引用的旧授权。
     */
    fun removePrivateKey() {
        releaseTemporaryKeysForNavigation()
        try {
            editingDeviceId?.let { wakeAuthenticator.clearPrivateKey(it) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: java.io.IOException) {
            onMessage(res.getString(R.string.schedule_save_failed))
        } catch (_: SecurityException) {
            onMessage(res.getString(R.string.schedule_save_failed))
        }
        privateKeyUri = ""
    }

    fun close() {
        tasks.cancel()
        authController.clearOwned(AuthOwner.SCAN)
        pendingScan = null
        releaseAllTemporaryKeys()
        sshPassword = ""
        keyInput = null
        manualDraft = null
        closeDiagnostic()
    }

    var deviceName by mutableStateOf(config.name)
    var macAddress by mutableStateOf(config.macAddress)
    var wolMode by mutableIntStateOf(config.wolMode)
    var broadcastAddress by mutableStateOf(config.broadcastAddress)
    var unicastAddress by mutableStateOf(config.unicastAddress)
    var useUnicast by mutableStateOf(config.useUnicast)
    var udpPort by mutableStateOf(config.udpPort.toString())

    var alternateHosts by mutableStateOf(config.alternateHosts)
    val addresses get() = sshHosts(listOf(routerHost) + alternateHosts)

    var rejectedAddress by mutableIntStateOf(-1)
        private set

    fun updateAddress(index: Int, input: String) {
        if (!validSshInput(input)) {
            rejectedAddress = index
            return
        }
        rejectedAddress = -1
        if (index == 0) routerHost = input
        else if (index - 1 in alternateHosts.indices)
            alternateHosts = alternateHosts.toMutableList().apply { set(index - 1, input) }
    }

    fun removeAddress(index: Int) {
        rejectedAddress = -1
        alternateHosts = alternateHosts.filterIndexed { i, _ -> i != index - 1 }
    }

    var routerHost by mutableStateOf(config.routerHost)
    var sshPort by mutableStateOf(config.sshPort.toString())
    var sshUsername by mutableStateOf(config.sshUsername)

    var sshPassword by mutableStateOf("")
    var sshAuthMethod by mutableIntStateOf(config.sshAuthMethod)

    var sshWakeMethod by mutableIntStateOf(config.sshWakeMethod)
    var ethInterface by mutableStateOf(config.ethInterface)
    var ethExtraArgs by mutableStateOf(config.ethExtraArgs)
    var merlinInterface by mutableStateOf(config.merlinInterface)
    var merlinExtraArgs by mutableStateOf(config.merlinExtraArgs)
    var vyosInterface by mutableStateOf(config.vyosInterface)
    var vyosExtraArgs by mutableStateOf(config.vyosExtraArgs)
    var wolTargetBroadcast by mutableStateOf(config.wolTargetBroadcast)
    var wolUdpPort by mutableStateOf(config.wolUdpPort.toString())
    var wolExtraArgs by mutableStateOf(config.wolExtraArgs)
    var ubuntuTargetBroadcast by mutableStateOf(config.ubuntuTargetBroadcast)
    var ubuntuUdpPort by mutableStateOf(config.ubuntuUdpPort.toString())
    var ubuntuExtraArgs by mutableStateOf(config.ubuntuExtraArgs)

    enum class DraftUse { SAVE, SCAN, PREVIEW }

    // 预览保留输入原文。扫描只替换 SSH 参数，不把未保存的本地目标带入认证。
    fun draft(base: WakeConfig, use: DraftUse, cleanedMac: String? = null): WakeConfig {
        val scan = use == DraftUse.SCAN
        val preview = use == DraftUse.PREVIEW
        fun localField(value: String, saved: String) = when (use) {
            DraftUse.SAVE -> value.trim()
            DraftUse.SCAN -> saved
            DraftUse.PREVIEW -> value
        }
        val hosts = addresses
        var methods = if ((rememberPassword && sshAuthMethod and WakeConfig.SSH_AUTH_PASSWORD != 0) ||
            (sshPassword.isNotBlank() && (rememberPassword || scan))) WakeConfig.SSH_AUTH_PASSWORD else 0
        if (privateKeyUri.isNotBlank()) methods = methods or WakeConfig.SSH_AUTH_KEY
        if (hasManual) methods = methods or WakeConfig.SSH_AUTH_MANUAL
        return base.copy(
            id = if (preview) editingDeviceId.orEmpty() else privateKeyDeviceId,
            name = localField(deviceName, base.name),
            wolMode = if (scan) WakeConfig.WOL_MODE_SSH else wolMode,
            macAddress = if (scan) base.macAddress else cleanedMac ?: SecurityUtils.cleanMacAddress(macAddress),
            broadcastAddress = localField(broadcastAddress, base.broadcastAddress),
            unicastAddress = localField(unicastAddress, base.unicastAddress),
            useUnicast = !scan && useUnicast,
            udpPort = if (scan) base.udpPort else SecurityUtils.safeParsePort(udpPort, WakeConfig.DEFAULT_UDP_PORT),
            routerHost = if (preview && routerHost.isNotBlank()) routerHost else hosts.firstOrNull().orEmpty(),
            alternateHosts = hosts.drop(1),
            sshPort = SecurityUtils.safeParsePort(sshPort, WakeConfig.DEFAULT_SSH_PORT),
            sshUsername = if (preview) sshUsername else sshUsername.trim(),
            sshAuthMethod = if (methods == 0) WakeConfig.SSH_AUTH_PASSWORD else methods,
            sshWakeMethod = sshWakeMethod,
            ethInterface = ethInterface,
            ethExtraArgs = ethExtraArgs,
            merlinInterface = merlinInterface,
            merlinExtraArgs = merlinExtraArgs,
            vyosInterface = vyosInterface,
            vyosExtraArgs = vyosExtraArgs,
            wolTargetBroadcast = wolTargetBroadcast,
            wolUdpPort = SecurityUtils.safeParsePort(wolUdpPort, WakeConfig.DEFAULT_UDP_PORT),
            wolExtraArgs = wolExtraArgs,
            ubuntuTargetBroadcast = ubuntuTargetBroadcast,
            ubuntuUdpPort = SecurityUtils.safeParsePort(ubuntuUdpPort, WakeConfig.DEFAULT_UDP_PORT),
            ubuntuExtraArgs = ubuntuExtraArgs
        )
    }

    var showLanScanner by mutableStateOf(false)
        private set
    private val lan = InteractionTask(tasks)
    val lanScanning get() = lan.running
    var lanScanResult by mutableStateOf<LanScanResult?>(null)
    var lanScanError by mutableStateOf<String?>(null)
    fun openLan() {
        if (showLanScanner) return
        showLanScanner = true
        lanScanResult = null
        lanScanError = null
        lan.launch {
            try {
                lanScanResult = LanScanner.scan(context)
                if (lanScanResult == null) lanScanError = res.getString(R.string.lan_scan_no_lan)
            } catch (e: Exception) {
                ltd.aibit.candywake.util.rethrowCancellation(e)
                lanScanError = e.message?.takeIf { it.isNotBlank() } ?: res.getString(R.string.lan_scan_failed)
            }
        }
    }
    fun closeLan() {
        lan.cancel()
        showLanScanner = false
        lanScanResult = null
        lanScanError = null
    }

    var diagnostic by mutableStateOf<DiagnosticRun?>(null)
        private set
    fun diagnose(config: WakeConfig) {
        closeDiagnostic()
        diagnostic = DiagnosticRun(context, config, tasks).also { it.start() }
    }
    fun closeDiagnostic() {
        diagnostic?.close()
        diagnostic = null
    }

    val wakeProgramScanning get() = scan.running
    var wakeProgramScanResult by mutableStateOf<WakeProgramScanResult?>(null)
    var pendingScan by mutableStateOf<PendingScan?>(null)

    fun chooseKey(pending: PendingScan? = null): Boolean {
        val device = pending?.session?.deviceId ?: privateKeyDeviceId
        return host.pickKey(AuthOwner.SCAN) { uri ->
            if (device != privateKeyDeviceId || (pending != null && pendingScan !== pending)) return@pickKey

            if (uri == null) {
                if (pending != null) handleScanAuthResolution(AuthResolution.PrivateKeyPicked(null))
                return@pickKey
            }

            /*
             * 持久授权失败时提示用户并保留原有私钥，
             * 不能把一个下次启动就不可读的 URI 写进设备配置。
             */
            if (!context.persistReadAccess(uri)) {
                onMessage(res.getString(R.string.ssh_key_permission_failed))
                if (pending != null) {
                    wakeProgramScanResult = WakeProgramScanResult.Problem(
                        SshIssue.PrivateKeyFailure(
                            "SecurityException",
                            SshPhase.PRIVATE_KEY_READ,
                            SshFailureReason.PERMISSION_DENIED
                        )
                    )
                    handleScanAuthResolution(AuthResolution.PrivateKeyPicked(null))
                }
                return@pickKey
            }

            val uriString = uri.toString()

            if (pending != null) {
                /*
                 * 扫描认证先保留新授权，等私钥真正读取成功后才落库和更新显示；
                 * 读取失败时只释放这次临时授权，原有私钥保持不变。
                 */
                val picked = retainTemporaryKey(uriString, device)
                releasePendingPick(pendingPickKey)
                pendingPickKey = picked
                handleScanAuthResolution(AuthResolution.PrivateKeyPicked(uri))
            } else if (device == editingDeviceId) {
                // 已有设备仍保持即时保存行为。
                privateKeyUri = uriString
                wakeAuthenticator.savePrivateKeyUri(device, uriString)
            } else {
                // 新设备的私钥延迟到设备保存成功后再落库。
                privateKeyUri = uriString
                replaceCurrentTemporaryKey(uriString, device)
            }
        }
    }

    fun showScanAuthenticationState(
        session: ScanAuthSession,
        result: WakeProgramScanResult
    ): Boolean {
        if (result !is WakeProgramScanResult.Problem) return false
        val pending = PendingScan(session, result)
        val continuation = AuthContinuation { resolution ->
            if (pendingScan === pending) handleScanAuthResolution(resolution)
        }
        val request = context.sshAuthRequest(result.issue, AuthOwner.SCAN, continuation, session.config.routerHost, session.config.sshPort) ?: return false

        /*
         * 先让 controller 处理旧请求，再写新的扫描上下文。
         */
        authController.show(request)

        pendingScan = pending

        return true
    }

    fun requestScanPermission(
        onGranted: () -> Unit
    ) {

        val request = AuthRequest.LocalNetworkPermission(
            owner = AuthOwner.SCAN,
            continuation = { resolution ->
                if (resolution is AuthResolution.Permission && resolution.granted) {
                    onGranted()
                } else {

                    wakeProgramScanResult = WakeProgramScanResult.Problem(SshIssue.LocalNetworkPermissionDenied)
                }
            }
        )
        authController.show(request)
    }

    fun applyScanResult(
        session: ScanAuthSession,
        result: WakeProgramScanResult
    ) {


        if (showScanAuthenticationState(session, result)) {
            return
        }

        wakeProgramScanResult = result
    }

    /**
     * 只恢复扫描。
     *
     * 这条路径里没有 WakeExecutor，
     * 认证恢复绝不会触发真正的 WOL。
     */
    private fun runScan(session: ScanAuthSession, block: suspend () -> WakeProgramScanResult) {
        scan.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (host.executor.sshNeedsLocalNetworkPermission(session.config.routerHost)) null else block()
                }
                if (result == null) requestScanPermission { runScan(session, block) }
                else applyScanResult(session, result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                wakeProgramScanResult = WakeProgramScanResult.Problem(classifySshFailure(e, SshPhase.SCAN,
                    if (session.config.sshAuthMethod == WakeConfig.SSH_AUTH_KEY) SshAuthMethod.PRIVATE_KEY else SshAuthMethod.PASSWORD))
            }
        }
    }
    fun continueWakeProgramScan(session: ScanAuthSession) {
        runScan(session) {
            OpenWrtSshClient(context).scanWakePrograms(
                config = session.config,
                password = session.passwordOverride,
                privateKeyBytes = session.privateKeyBytes
            )
        }
    }
    fun handleScanAuthResolution(
        resolution: AuthResolution
    ) {
        val pending = pendingScan ?: return

        when (resolution) {

            is AuthResolution.Dismissed -> {
                pending.session.privateKeyBytes?.fill(0)
                pendingScan = null
            }

            is AuthResolution.Permission -> Unit

            is AuthResolution.Password -> {
                pendingScan = null

                val deviceId = pending.session.deviceId
                if (
                    resolution.remember &&
                    deviceId != null &&
                    resolution.password.isNotBlank()
                ) {
                    if (deviceId == editingDeviceId) {
                        if (!wakeAuthenticator.savePassword(deviceId, resolution.password)) {
                            onMessage(res.getString(R.string.ssh_password_save_failed))
                        }
                    } else if (editingDeviceId == null && deviceId == privateKeyDeviceId) {
                        sshPassword = resolution.password
                        rememberPassword = true
                    }
                }

                val retry = pending.session.copy(passwordOverride = resolution.password, privateKeyBytes = null)
                if (retry.config.alternateHosts.isNotEmpty() || retry.config.sshAuthMethod.countOneBits() > 1)
                    scanWithCredentials(retry.config, retry)
                else continueWakeProgramScan(retry)
            }

            is AuthResolution.ChoosePrivateKey -> {

                if (!chooseKey(pending)) {
                    showScanAuthenticationState(pending.session, pending.result)
                    return
                }
            }

            is AuthResolution.PrivateKeyPicked -> {
                pendingScan = null

                val uri = resolution.uri
                val picked = pendingPickKey

                if (uri == null) {
                    releasePendingPick(picked)
                    return
                }

                val uriString = uri.toString()

                scan.launch {
                    var phase = SshPhase.PRIVATE_KEY_READ
                    try {
                        val bytes = context.readSshPrivateKey(uriString)

                        /*
                         * 私钥读不出来时，本次认证流程必须明确结束，
                         * 不能拿着 null 继续扫描（那会变成"密码为空"之类的误导错误）。
                         * 只释放本次临时授权，原有已保存私钥不受影响。
                         */
                        if (bytes == null || bytes.isEmpty()) {
                            releasePendingPick(picked)
                            wakeProgramScanResult =
                                WakeProgramScanResult.Problem(SshIssue.PrivateKeyFailure("Unavailable", SshPhase.PRIVATE_KEY_READ, SshFailureReason.UNAVAILABLE))
                            return@launch
                        }

                        /*
                         * 读取期间可能已有更新的选择取代本次选择，
                         * 不能把过期结果写回当前编辑设备。
                         */
                        if (picked != null && picked.released) return@launch

                        /*
                         * 只有明确在编辑已有设备时才落库；
                         * 新设备的临时 UUID 不保存认证材料。
                         */
                        val deviceId = pending.session.deviceId

                        if (deviceId != null && deviceId == editingDeviceId) {
                            phase = SshPhase.CREDENTIAL_WRITE
                            wakeAuthenticator.savePrivateKeyUri(
                                deviceId,
                                uriString
                            )
                            if (privateKeyDeviceId == deviceId) {
                                privateKeyUri = uriString
                            }
                            releasePendingPick(picked)
                        } else {
                            if (privateKeyDeviceId == deviceId) {
                                privateKeyUri = uriString
                            }
                            commitPendingPick(picked)
                        }

                        phase = SshPhase.SCAN
                        continueWakeProgramScan(
                            pending.session.copy(
                                passwordOverride = null,
                                privateKeyBytes = bytes
                            )
                        )
                    } catch (e: java.util.concurrent.CancellationException) {
                        releasePendingPick(picked)
                        throw e
                    } catch (e: Exception) {
                        releasePendingPick(picked)
                        wakeProgramScanResult = WakeProgramScanResult.Problem(
                            classifySshFailure(e, phase, SshAuthMethod.PRIVATE_KEY)
                        )
                    }
                }
            }

            AuthResolution.TrustHostKey, AuthResolution.ClearHostKey -> {
                pendingScan = null
                val issue = resolution.confirmedHostKey(pending.result.issue) ?: return
                val session = pending.session
                if (session.config.sshAuthMethod.countOneBits() > 1) {
                    scanWithCredentials(session.config, session, issue)
                    return
                }
                runScan(session) {
                    OpenWrtSshClient(context).acceptAndRetryScan(
                        session.config, issue, session.passwordOverride, session.privateKeyBytes
                    )
                }
            }
        }
    }
    fun startWakeProgramScan(scanConfig: WakeConfig) {
        /*
         * 认证弹窗打开期间不允许再启动一次扫描。
         */
        if (wakeProgramScanning || pendingScan != null || authController.current != null) return

        if (scanConfig.hosts().any { !validSshHost(it) }) {
            onMessage(res.getString(R.string.security_host_invalid))
            return
        }
        scanWithCredentials(scanConfig)
    }

    private fun scanWithCredentials(
        scanConfig: WakeConfig,
        pending: ScanAuthSession? = null,
        trust: SshIssue.HostKey? = null
    ) {
        val uri = privateKeyUri
        val manual = manualDraft
        val typed = pending?.passwordOverride ?: sshPassword.takeIf {
            it.isNotBlank() || !rememberPassword || sshAuthMethod and WakeConfig.SSH_AUTH_PASSWORD == 0
        }
        val deviceId = pending?.deviceId ?: privateKeyDeviceId
        wakeProgramScanResult = null
        scan.launch {
            var session = ScanAuthSession(scanConfig, deviceId = deviceId)
            var response: WakeProgramScanResult? = null
            val issue = withContext(Dispatchers.IO) {
                wakeAuthenticator.tryHosts(scanConfig, remember = false) { endpoint ->
                    session = ScanAuthSession(endpoint, deviceId = deviceId)
                    if (host.executor.sshNeedsLocalNetworkPermission(endpoint.routerHost))
                        return@tryHosts SshIssue.LocalNetworkPermissionDenied
                    val client = OpenWrtSshClient(context)
                    if (trust != null && pending != null) {
                        val failure = try {
                            client.confirmHostKey(endpoint, trust, pending.passwordOverride, pending.privateKeyBytes)
                        } finally {
                            pending.privateKeyBytes?.fill(0)
                        }
                        if (failure != null) return@tryHosts failure
                    }
                    wakeAuthenticator.tryCredentials(endpoint, typed, uri, manual, client) { password, key ->
                        val result = client.scanWakePrograms(endpoint, password, key)
                        response = result
                        val failure = (result as? WakeProgramScanResult.Problem)?.issue
                        if (failure is SshIssue.HostKey)
                            session = session.copy(passwordOverride = password, privateKeyBytes = key?.copyOf())
                        failure
                    }
                }
            }
            when (issue) {
                SshIssue.LocalNetworkPermissionDenied -> requestScanPermission { scanWithCredentials(scanConfig, pending, trust) }
                is SshIssue.MissingCredential -> applyScanResult(session.copy(config = scanConfig),
                    WakeProgramScanResult.Problem(issue))
                null -> applyScanResult(session, checkNotNull(response))
                else -> applyScanResult(session, WakeProgramScanResult.Problem(issue))
            }
        }
    }
}
