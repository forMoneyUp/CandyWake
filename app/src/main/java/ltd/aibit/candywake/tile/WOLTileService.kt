package ltd.aibit.candywake.tile
import android.app.KeyguardManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import ltd.aibit.candywake.R
import ltd.aibit.candywake.wake.WakeExecutor
import ltd.aibit.candywake.wake.sshIssueMessage
import ltd.aibit.candywake.ssh.SshIssue
import ltd.aibit.candywake.ssh.SshAuthMethod
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds
import ltd.aibit.candywake.foregroundTileReceiver
import android.widget.Toast
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.shortcut.Wol4Shortcuts
import kotlin.time.Duration.Companion.milliseconds
class WOLTileService : TileService() {

    companion object {
        private val TILE_TIMEOUT = 90.seconds
        private const val DEVICE_DELAY_MS = 300L
        private const val RESULT_DISPLAY_MS = 2_000L
    }

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 磁贴显示状态仅在主线程访问。
    private var isRunning = false
    private var isListening = false
    private var resultLabel: String? = null

    private data class TileResult(val message: String, val label: String = message.substringBefore('\n'))

    private val dataStore by lazy { WakeConfigDataStore(applicationContext) }

    override fun onStartListening() {
        super.onStartListening()
        isListening = true
        renderTile()
    }

    override fun onStopListening() {
        isListening = false
        super.onStopListening()
    }

    private fun renderTile() {
        if (!isListening) return
        qsTile?.let {
            it.state = if (isRunning && resultLabel == null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            it.label = resultLabel ?: getString(if (isRunning) R.string.waking else R.string.app_name)
            // 清除之前测试留下的副标题。
            if (Build.VERSION.SDK_INT >= 29) it.subtitle = null
            it.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (isRunning) return

        val keyguardManager = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        val locked = keyguardManager?.isKeyguardLocked == true || keyguardManager?.isDeviceLocked == true

        if (locked) {
            return
        }

        isRunning = true
        Wol4Shortcuts.markWakeStarted()
        renderTile()

        ltd.aibit.candywake.schedule.ScheduleExitGate.begin()
        tileScope.launch {
            try {
                val result = withTimeoutOrNull(TILE_TIMEOUT) {
                    executeWake()
                } ?: TileResult(getString(R.string.tile_wake_timeout))

                showResult(result)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    resultLabel = null
                    isRunning = false
                    renderTile()
                }
            }
        }.invokeOnCompletion { ltd.aibit.candywake.schedule.ScheduleExitGate.end() }
    }

    private suspend fun executeWake(): TileResult {
        dataStore.migrateLegacyIfNeeded()
        val snapshot = dataStore.selectedConfigs()
        if (snapshot.isEmpty()) {
            return TileResult(getString(R.string.tile_no_selected_devices))
        }
        val executor = WakeExecutor(applicationContext, dataStore)

        var missingCount = 0
        var successCount = 0
        var networkFailedCount = 0
        var passwordFailedCount = 0
        var privateKeyFailedCount = 0
        var hostKeyCount = 0
        var mobileDataCount = 0
        var localNetworkPermissionCount = 0
        val failureMessages = mutableListOf<String>()
        for (config in snapshot) {
            // 💡 严重问题修复：引入 try-finally 黄金防御骨架！
            // 无论被 null 拦截、移动网拦截还是正常发送，确保 DEVICE_DELAY_MS 必定被执行，彻底消灭高速空转风暴
            try {
                if (config == null) {
                    missingCount++
                    continue
                }


                if (
                    config.wolMode == WakeConfig.WOL_MODE_LOCAL &&
                    executor.isCellularNetwork()
                ) {
                    mobileDataCount++
                    continue
                }


                when (val result = executor.execute(config)) {
                    is WakeExecutor.Result.NeedLocalNetworkPermission -> {
                        localNetworkPermissionCount++
                    }
                    is WakeExecutor.Result.Success -> successCount++
                    is WakeExecutor.Result.SshProblem -> when (val issue = result.issue) {
                        is SshIssue.MissingCredential -> if (issue.method == SshAuthMethod.PASSWORD) passwordFailedCount++ else privateKeyFailedCount++
                        is SshIssue.AuthenticationFailed -> if (issue.method == SshAuthMethod.PASSWORD) passwordFailedCount++ else privateKeyFailedCount++
                        is SshIssue.HostKeyUnknown, is SshIssue.HostKeyChanged -> hostKeyCount++
                        else -> {
                            networkFailedCount++
                            failureMessages.add(sshIssueMessage(result))
                        }
                    }
                    is WakeExecutor.Result.Failed -> {
                        networkFailedCount++
                        failureMessages.add(result.message)
                    }
                }
            } finally {
                // 强制让出 CPU 时间片，保持单次循环节奏绝对一致性
                delay(DEVICE_DELAY_MS.milliseconds)
            }
        }

        val messages = mutableListOf<String>()

        // 💡 中等问题3 修复：全部擦除硬编码，转为标准本地化 getString 传参占位符模式
        if (successCount > 0) {
            messages += getString(R.string.tile_wake_success_count, successCount)
        }
        if (networkFailedCount > 0) {
            messages += getString(
                R.string.tile_wake_network_failed,
                networkFailedCount
            )

            messages += failureMessages
                .distinct()
                .take(3)
        }
        if (passwordFailedCount > 0) {
            messages += getString(R.string.tile_ssh_password_failed, passwordFailedCount)
        }
        if (privateKeyFailedCount > 0) {
            messages += getString(R.string.tile_ssh_key_failed, privateKeyFailedCount)
        }
        if (hostKeyCount > 0) {
            messages += getString(R.string.tile_host_key_needed, hostKeyCount)
        }
        if (mobileDataCount > 0) {
            messages += getString(R.string.tile_mobile_data_warning)
        }
        if (localNetworkPermissionCount > 0) {
            messages += getString(
                R.string.tile_local_network_permission_needed,
                localNetworkPermissionCount
            )
        }
        if (missingCount > 0) {
            messages += getString(R.string.tile_devices_missing)
        }

        val message = messages.joinToString("\n")
        return if (snapshot.size > 1) {
            TileResult(message, getString(R.string.tile_result_summary, successCount, snapshot.size))
        } else {
            TileResult(message)
        }
    }

    private suspend fun showResult(result: TileResult) {
        withContext(Dispatchers.Main) {
            resultLabel = result.label
            renderTile()

            val receiver = foregroundTileReceiver
            if (receiver != null) {
                receiver(result.message)
            } else if (!isListening) {
                Toast.makeText(
                    applicationContext,
                    result.message.replace('\n', ' '),
                    Toast.LENGTH_LONG
                ).show()
            }

            // 仅在磁贴可更新时展示结果，复用现有任务，不阻塞线程。
            if (isListening) delay(RESULT_DISPLAY_MS.milliseconds)
        }
    }

    override fun onDestroy() {
        isListening = false
        tileScope.cancel()
        super.onDestroy()
    }
}
