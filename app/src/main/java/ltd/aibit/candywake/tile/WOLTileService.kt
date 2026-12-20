package ltd.aibit.candywake.tile
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import ltd.aibit.candywake.schedule.ScheduleExitGate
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

    // A click can outlive the binding. Only hold the Tile during its listening window.
    override fun onStartListening() {
        super.onStartListening()
        TileWake.listening = qsTile
        TileWake.render(applicationContext)
    }

    override fun onStopListening() {
        TileWake.listening = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (TileWake.running) return
        val lock = getSystemService(KeyguardManager::class.java) ?: return
        if (lock.isKeyguardLocked || lock.isDeviceLocked) return
        TileWake.start(applicationContext)
    }
}

private object TileWake {
    private val TILE_TIMEOUT = 90.seconds
    private const val DEVICE_DELAY_MS = 300L
    private const val RESULT_DISPLAY_MS = 2_000L
    private data class TileResult(val message: String, val label: String = message.substringBefore('\n'))

    // Main-thread state only. No Service, Activity, credential or scope is cached.
    var running = false
        private set
    private var label: String? = null
    var listening: Tile? = null

    fun render(app: Context) {
        val tile = listening ?: return
        tile.state = if (running && label == null) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = label ?: app.getString(if (running) R.string.waking else R.string.app_name)
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = null
        tile.updateTile()
    }

    private fun refresh(app: Context) {
        // SystemUI can keep the initial window open for the entire click.
        // Requesting another one in that state does not trigger a new callback.
        if (listening != null) return render(app)
        try {
            TileService.requestListeningState(app, ComponentName(app, WOLTileService::class.java))
        } catch (_: SecurityException) {
            // SystemUI may revoke access while the click is in flight.
        } catch (_: IllegalArgumentException) {
            // The tile may have been removed.
        }
    }

    fun start(app: Context) {
        running = true
        Wol4Shortcuts.markWakeStarted()
        ScheduleExitGate.begin()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                refresh(app)
                val result = try {
                    withTimeoutOrNull(TILE_TIMEOUT) {
                        withContext(Dispatchers.IO) { app.executeWake() }
                    } ?: TileResult(app.getString(R.string.tile_wake_timeout))
                } catch (e: Exception) {
                    ltd.aibit.candywake.util.rethrowCancellation(e)
                    TileResult(app.getString(R.string.wake_failed))
                }
                label = result.label
                refresh(app)
                val receiver = foregroundTileReceiver
                if (receiver != null) receiver(result.message)
                else if (listening == null) {
                    Toast.makeText(app, result.message.replace('\n', ' '), Toast.LENGTH_LONG).show()
                }
                delay(RESULT_DISPLAY_MS.milliseconds)
            } finally {
                label = null
                running = false
                refresh(app)
            }
        }.invokeOnCompletion { ScheduleExitGate.end() }
    }

    private suspend fun Context.executeWake(): TileResult {
        val dataStore = WakeConfigDataStore(this)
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
}
