package ltd.aibit.candywake
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ltd.aibit.candywake.schedule.ScheduleTrace
import ltd.aibit.candywake.schedule.ScheduleSettingRow
import ltd.aibit.candywake.schedule.ScheduleDialog
import ltd.aibit.candywake.schedule.WakeSchedules
import ltd.aibit.candywake.schedule.exactPermissionState
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.viewModels
import androidx.lifecycle.viewModelScope
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.EditorInteraction.DraftUse
import ltd.aibit.candywake.datastore.Appearance
import ltd.aibit.candywake.ui.theme.LocalAppearance
import ltd.aibit.candywake.ui.theme.Wol4Theme
import ltd.aibit.candywake.util.SecurityUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import ltd.aibit.candywake.ui.PixelPandaHeadCanvas
import ltd.aibit.candywake.ui.PixelCatPawIcon
import androidx.compose.ui.text.style.TextAlign
import ltd.aibit.candywake.ssh.WakeProgramScanResult
import ltd.aibit.candywake.wake.sshIssueMessage
import ltd.aibit.candywake.wake.isPrivateKeyRejection
import ltd.aibit.candywake.ssh.WakeProgramScanCandidate
import ltd.aibit.candywake.ssh.WakeProgram
import ltd.aibit.candywake.wake.AuthRequest
import ltd.aibit.candywake.wake.AuthResolution
import ltd.aibit.candywake.wake.AuthOwner
import ltd.aibit.candywake.wake.WakeOrigin
import ltd.aibit.candywake.ui.AuthenticationGate
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.ui.PreviewOverlay
import androidx.compose.foundation.border
import androidx.core.content.edit
import ltd.aibit.candywake.shortcut.Wol4Shortcuts
import androidx.core.content.ContextCompat
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.LaunchedEffect
import ltd.aibit.candywake.ssh.buildWakeCommand
import ltd.aibit.candywake.ui.WolDropdownDivider
import ltd.aibit.candywake.ui.WolSwitchRow
import ltd.aibit.candywake.ui.WolDropdownRow
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import ltd.aibit.candywake.ui.WolDialogCenteredText
import ltd.aibit.candywake.ui.WolDialogTwoButtons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.outlined.Alarm
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.filled.MoreVert
import androidx.activity.result.ActivityResultLauncher
import android.Manifest
import android.os.Build
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import ltd.aibit.candywake.ui.WakeFieldLabel
import ltd.aibit.candywake.ui.WakeField
import ltd.aibit.candywake.ui.restoreEditingFocus
import ltd.aibit.candywake.ui.WakeModeCard
import ltd.aibit.candywake.ui.WakeDivider
import ltd.aibit.candywake.ui.WolDropdownArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.shape.RoundedCornerShape
import ltd.aibit.candywake.ui.WakeCard
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import ltd.aibit.candywake.ui.WolMenuItem
import ltd.aibit.candywake.ui.WolDropdownMenu
import ltd.aibit.candywake.ui.theme.MenuText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import kotlin.time.Duration.Companion.milliseconds
import androidx.compose.ui.platform.LocalResources
import android.view.HapticFeedbackConstants
import androidx.compose.ui.platform.LocalView

private fun isValidIpv4Input(value: String): Boolean {
    // 允许用户清空输入
    if (value.isEmpty()) return true

    // 只允许数字和小数点
    if (value.any { !it.isDigit() && it != '.' }) return false

    // IPv4 最多 4 段
    if (value.count { it == '.' } > 3) return false

    // 不允许连续两个小数点
    if (".." in value) return false

    // IPv4 字符串最长 15 位
    if (value.length > 15) return false

    val parts = value.split(".")

    // 每一段最多 3 位
    if (parts.any { it.length > 3 }) return false

    // 允许正在输入中的状态，例如：
    // 192.
    // 192.168.
    // 192.168.1.
    // 但已经完整输入的数字段不能超过 255
    if (parts.any { part ->
            part.isNotEmpty() && (part.toIntOrNull() ?: 256) > 255
        }) {
        return false
    }

    return true
}

internal var foregroundTileReceiver: ((String) -> Unit)? = null
internal val wakePlatformLabels = mapOf(
    WakeConfig.WAKE_METHOD_ETHERWAKE to R.string.platform_etherwake,
    WakeConfig.WAKE_METHOD_MERLIN to R.string.platform_merlin,
    WakeConfig.WAKE_METHOD_VYOS to R.string.platform_vyos,
    WakeConfig.WAKE_METHOD_WOL to R.string.platform_wol,
    WakeConfig.WAKE_METHOD_UBUNTU to R.string.platform_ubuntu
)

class MainActivity : ComponentActivity() {
    internal val interactions by viewModels<ActivityInteractions>()
    private val tileReceiver: (String) -> Unit = {
        interactions.message(it)
    }
    // 自动退出计时任务
    private var autoExitJob: kotlinx.coroutines.Job? = null
    private var autoExitEnabled = false
    private var restoringTimer = false
    private var leaving = false
    private var homeTransition = false
    private var externalLaunch = false
    private var leaveJob: kotlinx.coroutines.Job? = null

    private companion object {
        // A second activity may resume before the previous instance is destroyed.
        var foregroundGeneration = 0L
    }
    private lateinit var localNetworkPermissionLauncher:
            ActivityResultLauncher<String>
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // 仅“前台旋转恢复”沿用剩余时间；进入后台已在 onStop 清空 deadline。
        restoringTimer = savedInstanceState != null && interactions.exitDeadline > 0L
        interactions.initialize()
        lifecycleScope.launch {
            snapshotFlow { interactions.settings?.autoExitEnabled }.filterNotNull().collect { enabled ->
                autoExitEnabled = enabled

                if (!enabled) {
                    interactions.exitDeadline = 0L
                    stopAutoExitTimer()
                } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    // 创建/重建阶段一律不武装计时；这里是“已恢复前台”的补武装：
                    // 已有 deadline（前台旋转恢复）沿用剩余时间，否则重新计满五分钟。
                    startAutoExitTimer(reset = interactions.exitDeadline <= 0L)
                }
            }
        }
        if (savedInstanceState == null) {
            interactions.openSettingsOnLaunch.value = intent?.action == Wol4Shortcuts.ACTION_ADD
            interactions.suppressAutoRunOnLaunch.value =
                intent?.action == Wol4Shortcuts.ACTION_WAKE ||
                    intent?.action == Wol4Shortcuts.ACTION_ADD
            interactions.allowAutoRunOnLaunch.value = intent?.action == Intent.ACTION_MAIN &&
                intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true
            if (interactions.allowAutoRunOnLaunch.value && Wol4Shortcuts.consumeWakeAutoRunSuppression())
                interactions.suppressAutoRunOnLaunch.value = true
            handleShortcutIntent(intent)
        }
        val privateKeyLauncher = registerForActivityResult(object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }, interactions::deliverKey)
        localNetworkPermissionLauncher =
            registerForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->

                val identity = interactions.permissionInFlight
                val request = interactions.auth.current as? AuthRequest.LocalNetworkPermission
                interactions.permissionInFlight = null
                val accepted = request != null && request.identity === identity && interactions.auth.resolve(AuthResolution.Permission(granted), request)
                if (!accepted) {
                    return@registerForActivityResult
                }

                if (granted) {
                    interactions.explainPermission = false
                } else {
                    // 用户拒绝后，统一引导前往系统设置
                    interactions.explainPermission = true
                }
            }
        setContent {
            Wol4Theme(interactions.settings?.appearance ?: return@setContent) {
                val permission = interactions.auth.current as? AuthRequest.LocalNetworkPermission
                LaunchedEffect(permission, interactions.permissionInFlight) {
                    if (permission != null && interactions.permissionInFlight == null && Build.VERSION.SDK_INT >= 37) {
                        interactions.permissionInFlight = permission.identity
                        localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                    }
                }
                LaunchedEffect(interactions.launchKey) {
                    if (interactions.launchKey) {
                        interactions.keyLaunched()
                        try { privateKeyLauncher.launch(arrayOf("text/plain", "application/octet-stream")) }
                        catch (_: android.content.ActivityNotFoundException) { interactions.deliverKey(null) }
                    }
                }
                if (interactions.exitOnLeave) {
                    androidx.lifecycle.compose.LifecycleStartEffect(Unit) {
                        // Gesture navigation starts the launcher animation as "recentapps".
                        // An overlay can cause a leave hint too, so require both signals.
                        val receiver = object : android.content.BroadcastReceiver() {
                            override fun onReceive(context: Context, intent: Intent) {
                                val reason = intent.getStringExtra("reason")
                                homeTransition = reason == "homekey" || reason == "recentapps"
                                if (reason == "homekey" && canLeave()) leaving = true
                            }
                        }
                        @Suppress("DEPRECATION")
                        val filter = android.content.IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
                        ContextCompat.registerReceiver(this@MainActivity, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
                        onStopOrDispose { unregisterReceiver(receiver) }
                    }
                }
                BackHandler(enabled = interactions.exitOnLeave && isTaskRoot && !isInMultiWindowMode) {
                    homeTransition = true
                    leaving = true
                    if (!moveTaskToBack(true)) leaving = false
                }
                WOLApp(
                    host = interactions,
                    onDismissLocalNetworkPermissionDialog = {
                        interactions.explainPermission = false
                    },

                    onOpenLocalNetworkSettings = {
                        interactions.returningFromSettings = true
                        startActivity(
                            Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                            ).apply {
                                data = android.net.Uri.fromParts(
                                    "package",
                                    packageName,
                                    null
                                )
                            }
                        )
                    },
                )
            }
        }

    }
    /**
     * 启动无操作计时（前台五分钟）。
     */
    private fun startAutoExitTimer(reset: Boolean = true) {
        stopAutoExitTimer()

        if (reset || interactions.exitDeadline <= 0L) {
            interactions.exitDeadline =
                android.os.SystemClock.elapsedRealtime() + 300_000L
        }

        val deadline = interactions.exitDeadline

        autoExitJob = lifecycleScope.launch {
            delay(
                (deadline - android.os.SystemClock.elapsedRealtime())
                    .coerceAtLeast(0L).milliseconds
            )

            exitWhenIdle {
                autoExitEnabled && deadline == interactions.exitDeadline &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }
        }
    }

    private suspend fun exitWhenIdle(eligible: () -> Boolean) {
        val gate = ltd.aibit.candywake.schedule.ScheduleExitGate
        val exit = exit@{
            if (eligible() && !interactions.exitBlocked && !isChangingConfigurations && !isFinishing && !isDestroyed) {
                if (isTaskRoot) {
                    finishAndRemoveTask()
                } else {
                    // A shortcut can stack multiple instances. Finishing only the top
                    // activity would let Android restart the previous one after exit.
                    val currentId = taskId
                    @Suppress("DEPRECATION") // RecentTaskInfo.taskId requires API 29.
                    val task = getSystemService(android.app.ActivityManager::class.java)
                        .appTasks.firstOrNull { it.taskInfo?.id == currentId }
                    try {
                        task?.finishAndRemoveTask() ?: finishAffinity()
                    } catch (_: IllegalArgumentException) {
                        return@exit // Already removed by the system.
                    }
                }
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
        if (!interactions.exitBlocked && gate.tryIdle(exit)) return
        snapshotFlow { interactions.exitBlocked }.collectLatest { blocked ->
            if (!blocked) gate.whenIdle(exit)
        }
    }

    private fun canLeave() = interactions.exitOnLeave && !externalLaunch &&
        !isInMultiWindowMode && !isInPictureInPictureMode &&
        getSystemService(android.os.PowerManager::class.java).isInteractive &&
        !getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        leaving = canLeave()
        // Gesture launchers can take focus before dispatching the leave hint
        // without sending CLOSE_SYSTEM_DIALOGS. Still require the full stop below.
        if (leaving && !hasWindowFocus()) homeTransition = true
    }

    // Includes launches from the ActivityResult registry and external settings intents.
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        externalLaunch = true
        leaving = false
        try {
            super.startActivityForResult(intent, requestCode, options)
        } catch (e: RuntimeException) {
            externalLaunch = false
            throw e
        }
    }

    override fun onStart() {
        leaveJob?.cancel()
        leaving = false
        foregroundGeneration++
        super.onStart()
    }

    /**
     * 停止自动退出计时。
     */
    private fun stopAutoExitTimer() {
        autoExitJob?.cancel()
        autoExitJob = null
    }
    override fun onResume() {
        super.onResume()
        leaving = false
        homeTransition = false
        externalLaunch = false
        ScheduleTrace.event("activity_resume")
        foregroundTileReceiver = tileReceiver
        // 前台恢复：旋转恢复沿用剩余时间，其余场景重新计满 五分钟。
        if (autoExitEnabled) startAutoExitTimer(reset = !restoringTimer)
        restoringTimer = false
        if (!interactions.returningFromSettings) {
            return
        }

        interactions.returningFromSettings = false

        if (Build.VERSION.SDK_INT >= 37) {

            val granted =
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_LOCAL_NETWORK
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED

            interactions.explainPermission = !granted
        }
    }

    override fun onStop() {
        ScheduleTrace.event("activity_stop") { "changingConfig=$isChangingConfigurations" }
        if (!isChangingConfigurations) {
            // 进入后台：立即取消前台退出任务，旧请求不得在恢复时执行。
            interactions.exitDeadline = 0L
            stopAutoExitTimer()
        }
        if (foregroundTileReceiver === tileReceiver) {
            foregroundTileReceiver = null
        }
        super.onStop()
        if (leaving && homeTransition && canLeave() && !isChangingConfigurations && !isFinishing) {
            val generation = foregroundGeneration
            leaveJob = lifecycleScope.launch {
                kotlinx.coroutines.yield()
                exitWhenIdle {
                    generation == foregroundGeneration && lifecycle.currentState == Lifecycle.State.CREATED &&
                        canLeave()
                }
            }
        }
        leaving = false
        homeTransition = false
    }
    override fun onNewIntent(intent: Intent) {
        leaveJob?.cancel()
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcutIntent(intent)
    }
    override fun onUserInteraction() {
        super.onUserInteraction()

        if (autoExitEnabled) {
            startAutoExitTimer()
        }
    }
    private fun handleShortcutIntent(intent: Intent?) {
        if (intent == null) return

        if (intent.action == Wol4Shortcuts.ACTION_ADD) {
            interactions.openSettingsOnLaunch.value = true
            // 暖启动的“新增设备”也必须阻断冷启动自动唤醒，避免长按新增时补发一次唤醒。
            interactions.allowAutoRunOnLaunch.value = false
            interactions.suppressAutoRunOnLaunch.value = true
            interactions.shortcutAddRequest.intValue++
            return
        }
        if (!Wol4Shortcuts.isWakeEntry(intent)) return
        if (intent.action == Wol4Shortcuts.ACTION_WAKE_SELECTED) {
            interactions.shortcutWakeRequest.intValue++

            // 抑制下一次从桌面图标冷启动时的自动唤醒
            Wol4Shortcuts.markWakeStarted()
            // 记录批量快捷方式使用时间，并更新排序。
            val appContext = applicationContext

            interactions.viewModelScope.launch(Dispatchers.IO) {
                val (_, devices, selectedIds) = interactions.dataStore.home.first()

                Wol4Shortcuts.onWakeSelectedUsed(
                    appContext,
                    devices,
                    selectedIds
                )
            }
            return
        }

        if (intent.action != Wol4Shortcuts.ACTION_WAKE) return

        val deviceId =
            intent.getStringExtra(
                Wol4Shortcuts.EXTRA_DEVICE_ID
            ) ?: return
// 抑制快捷方式启动后再次触发自动唤醒
        Wol4Shortcuts.markWakeStarted()
        interactions.pendingSingleShortcutDeviceId.value = deviceId
    }
}
@Composable
private fun WOLApp(
    host: ActivityInteractions,
    onDismissLocalNetworkPermissionDialog: () -> Unit,
    onOpenLocalNetworkSettings: () -> Unit,

) {
    var coldStartChecked by rememberSaveable { mutableStateOf(false) }

    val state by host.home.collectAsStateWithLifecycle()
    val (config, devicesList, lastSelectedIds, autoRunEnabled) = state ?: return
    val context = LocalContext.current
    val shortcutAddRequest = host.shortcutAddRequest.intValue
    val shortcutWakeRequest = host.shortcutWakeRequest.intValue
    var showSettings by rememberSaveable { mutableStateOf(host.openSettingsOnLaunch.value) }
    var deviceManagerExpanded by rememberSaveable { mutableStateOf<Boolean?>(null) }
    fun navigate(settings: Boolean) {
        if (settings == showSettings) return
        host.closeSchedule()
        host.leaveWake()
        if (!settings) host.leaveEditor()
        showSettings = settings
    }
    LaunchedEffect(shortcutAddRequest) {
        if (shortcutAddRequest > host.handledAdd) {
            navigate(true)
            deviceManagerExpanded = true
        }
    }
    LaunchedEffect(shortcutWakeRequest) {
        if (shortcutWakeRequest > host.handledWake) {
            navigate(false)
        }
    }
    /*
     * 全 App 共用的普通通知 Snackbar。
     *
     * Home 和 Settings 都通过这里发送普通提示，
     * 保证保存成功、唤醒成功、失败等消息进入
     * 同一个 Snackbar 队列，不会因为页面切换而重叠。
     */
    LaunchedEffect(devicesList, lastSelectedIds) { host.updateShortcuts(devicesList, lastSelectedIds) }
    BackHandler(enabled = showSettings) {
        navigate(false)
    }
    Box(
        modifier = Modifier.fillMaxSize()
    ) {

        @Composable
        fun DeviceSettings(onWake: (WakeConfig) -> Unit, wakeBusy: Boolean) {
            val deviceManagerPrefs = remember(context) {
                context.getSharedPreferences("wol_ui_state", Context.MODE_PRIVATE)
            }
            val expanded = deviceManagerExpanded ?: remember(deviceManagerPrefs) {
                deviceManagerPrefs.getBoolean("device_manager_expanded", true)
            }
            val editor = remember(host) { host.editor(config, config.id.takeIf { id -> devicesList.any { it.id == id } }) }
            editor.SettingsScreen(
                selectionWrites = host.selectionWrites.keys,
                onSelectionChange = host::changeSelection,
                onWake = onWake,
                wakeBusy = wakeBusy,
                autoRunEnabled = autoRunEnabled,
                config = config,
                devicesList = devicesList,
                lastSelectedIds = lastSelectedIds,
                host = host,
                deviceManagerExpanded = expanded,
                shortcutAddRequest =
                    if (shortcutAddRequest > host.handledAdd) {
                        shortcutAddRequest
                    } else {
                        0
                    },
                onShortcutAddRequestHandled = {
                    host.handledAdd = shortcutAddRequest
                },
                onDeviceManagerExpandedChange = {
                    deviceManagerExpanded = it

                    deviceManagerPrefs.edit {
                        putBoolean(
                            "device_manager_expanded",
                            it
                        )
                    }
                },
                onBack = {
                    navigate(false)
                },
                onMessage = host::message
            )

        }

        // Keep pending requests and coroutine scopes local to the visible page.
        key(showSettings) {
            val wake = remember(host) { host.wake() }
            wake.WakeScreen(
                host = host,
                selectionWrites = host.selectionWrites.keys,
                onSelectionChange = host::changeSelection,
                settingsContent = if (showSettings) {
                    { onWake, busy -> DeviceSettings(onWake, busy) }
                } else null,
                coldStartChecked = coldStartChecked,              // 👈 移到这里
                onColdStartChecked = { coldStartChecked = true }, // 👈 移到这里
                devicesList = devicesList,
                lastSelectedIds = lastSelectedIds,
                pendingSingleShortcutDeviceId =
                    host.pendingSingleShortcutDeviceId.value,
                onSingleShortcutHandled = { host.pendingSingleShortcutDeviceId.value = null },
                shortcutWakeRequest =
                    if (
                        shortcutWakeRequest > host.handledWake
                    ) {
                        shortcutWakeRequest
                    } else {
                        0
                    },
                onShortcutWakeRequestHandled = {
                    host.handledWake = shortcutWakeRequest
                },
                onSettings = { expandManager ->
                    if (expandManager) deviceManagerExpanded = true
                    coldStartChecked = true
                    navigate(true)
                },

                suppressAutoRunOnLaunch =
                    host.suppressAutoRunOnLaunch.value,
                allowAutoRunOnLaunch = host.allowAutoRunOnLaunch.value,
                autoRunEnabled = autoRunEnabled,
                onMessage = host::message
            )
        }

        // 首页快捷入口与设备管理共用同一个定时编辑宿主。
        host.scheduleEditor?.let { draft ->
            val api = host.schedules
            val schedulesEnabled by api.enabled.collectAsStateWithLifecycle(initialValue = null)
            val record = devicesList.firstOrNull { it.id == draft.deviceId }
            if (schedulesEnabled == false || record == null) {
                SideEffect { if (host.scheduleEditor === draft) host.closeSchedule() }
            } else if (schedulesEnabled == true) {
                val exactAllowed = exactPermissionState(api)
                key(draft.deviceId) {
                    ScheduleDialog(record.config, api, draft, exactAllowed, host::closeSchedule, host::message)
                }
            }
        }

        /*
         * 唯一的认证弹窗宿主。
         *
         * Home 唤醒与设置页的路由程序扫描
         * 都通过这里显示认证交互。
         */
        AuthenticationGate(host.auth)

        /*
         * 唯一的普通通知 Snackbar。
         *
         * 保持原 HomeScreen 的位置：
         * start = 80dp
         * end = 80dp
         * bottom = 118dp
         */
        val snackbar = remember { SnackbarHostState() }
        val notice = host.notice
        LaunchedEffect(notice) {
            if (notice != null) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (notice.expiresAt == 0L) notice.expiresAt = now + 2000L
                withTimeoutOrNull((notice.expiresAt - now).milliseconds) {
                    snackbar.showSnackbar(notice.text, duration = SnackbarDuration.Indefinite)
                }
                host.acknowledge(notice)
            }
        }
        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .padding(
                    start = 80.dp,
                    end = 80.dp,
                    bottom = 80.dp
                ),
            snackbar = { data ->
                Snackbar {
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = data.visuals.message,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        )
        if (host.explainPermission) {
            AlertDialog(
                onDismissRequest = onDismissLocalNetworkPermissionDialog,
                title = {
                    WolDialogCenteredText(
                        text = stringResource(R.string.local_permission_title),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                },
                text = {
                    Text(
                        stringResource(R.string.local_permission_detail)
                    )
                },
                confirmButton = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        TextButton(
                            onClick = onDismissLocalNetworkPermissionDialog
                        ) {
                            Text(stringResource(R.string.action_cancel))
                        }

                        TextButton(
                            onClick = {
                                onDismissLocalNetworkPermissionDialog()
                                onOpenLocalNetworkSettings()
                            }
                        ) {
                            Text(stringResource(R.string.open_system_settings))
                        }
                    }
                },
                dismissButton = {}
            )
        }
    }
}

@Composable
private fun WakeInteraction.WakeScreen(
    host: ActivityInteractions,
    selectionWrites: Set<String>,
    onSelectionChange: (String, Boolean) -> Unit,
    settingsContent: (@Composable (onWake: (WakeConfig) -> Unit, wakeBusy: Boolean) -> Unit)?,
    devicesList: List<WakeConfigDataStore.DeviceRecord>,
    lastSelectedIds: Set<String>,
    pendingSingleShortcutDeviceId: String?,
    onSingleShortcutHandled: () -> Unit,
    shortcutWakeRequest: Int,
    onShortcutWakeRequestHandled: () -> Unit,
    onSettings: (Boolean) -> Unit,
    suppressAutoRunOnLaunch: Boolean,
    allowAutoRunOnLaunch: Boolean,
    autoRunEnabled: Boolean,
    coldStartChecked: Boolean,              // 👈 新增
    onColdStartChecked: () -> Unit, // 👈 新增
    onMessage: (String) -> Unit
) {
    val deviceMissingMessage = stringResource(R.string.tile_devices_missing)
    val selected = remember(devicesList, lastSelectedIds) { devicesList.filter { it.id in lastSelectedIds } }
    if (settingsContent == null) LaunchedEffect(pendingSingleShortcutDeviceId, devicesList) {
        val deviceId = pendingSingleShortcutDeviceId
            ?: return@LaunchedEffect

        // 先保存目标 ID，再清空 MainActivity 的请求。
        onSingleShortcutHandled()

        // 从设备列表中查找 Shortcut 指定的设备。
        val target = devicesList
            .firstOrNull { it.id == deviceId }
            ?.config

        if (target == null) {
            onMessage(deviceMissingMessage)
            return@LaunchedEffect
        }

        wakeDevice(
            target = target,
            userInitiated = true,
            origin = WakeOrigin.SHORTCUT
        )
    }
    if (settingsContent == null) LaunchedEffect(shortcutWakeRequest) {
        if (shortcutWakeRequest > 0) {
            // 先消费请求，避免返回主界面时重复执行
            onShortcutWakeRequestHandled()

            wakeNow(selected)
        }
    }

    if (settingsContent == null) LaunchedEffect(
        devicesList,
        lastSelectedIds,
        // 关键：autoRunEnabled 参与 key，否则它晚到时这次判断就永久作废
        autoRunEnabled,
        suppressAutoRunOnLaunch,
        allowAutoRunOnLaunch,
    ) {

        if (suppressAutoRunOnLaunch) return@LaunchedEffect
        if (!allowAutoRunOnLaunch) return@LaunchedEffect
        if (devicesList.isEmpty()) return@LaunchedEffect
        if (coldStartChecked || !autoRunEnabled || selected.isEmpty()) return@LaunchedEffect
        onColdStartChecked()
        autoWake(selected)
    }
    val view = LocalView.current
    val vibrationEnabled = host.settings?.vibrationEnabled == true
    var aboutOpen by rememberSaveable { mutableStateOf(false) }
    var controlOpen by rememberSaveable { mutableStateOf(false) }
    val wakeBusy = busy
    val wakeSingle: (WakeConfig) -> Unit = {
        if (!wakeBusy) {
            if (vibrationEnabled) {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            wakeDevice(
                it,
                userInitiated = false,
                origin = WakeOrigin.DEVICE_LIST
            )
        }
    }
    if (settingsContent != null) {
        settingsContent(
            wakeSingle, wakeBusy
        )
    } else Scaffold(
        modifier = Modifier.fillMaxSize().then(
            if (controlOpen) Modifier.clearAndSetSemantics { }
            else Modifier
        ),
        containerColor = if (ltd.aibit.candywake.ui.theme.LocalNight.current)
            Color(0xFF484848)
        else
            MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground
    ) { padding ->
        BoxWithConstraints(Modifier
            .fillMaxSize()
            .padding(padding)) {
            val wakeLabel = stringResource(R.string.click_wake)
            val compact = maxHeight < 480.dp
            val pandaSize = if (compact) (maxHeight * 0.38f).coerceIn(52.dp, 180.dp) else 240.dp
            Column(Modifier
                .fillMaxSize()
                .then(if (compact) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = if (compact && maxWidth > 420.dp) 86.dp else 24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(if (compact) 4.dp else 48.dp))
                Box(Modifier
                    .size(pandaSize)
                    .semantics { contentDescription = wakeLabel }
                    .clickable(enabled = !wakeBusy) {
                        if (vibrationEnabled && selected.isNotEmpty()) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }
                        wakeNow(selected, userInitiated = false)
                    }, contentAlignment = Alignment.Center) { PixelPandaHeadCanvas(sending) }
                Spacer(Modifier.height(if (compact) 4.dp else 24.dp))
                Text(if (sending) "🐼 ${stringResource(R.string.waking)}..." else stringResource(R.string.click_wake),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(if (compact) 0.dp else 20.dp))
                Row(Modifier.height(with(androidx.compose.ui.platform.LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.toDp() }).wrapContentHeight(unbounded = true).heightIn(min = 48.dp).clickable { controlOpen = !controlOpen }, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (devicesList.isEmpty()) stringResource(R.string.home_no_device)
                        else stringResource(R.string.home_selected_count, selected.size, devicesList.size),
                        fontSize = 17.sp, fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        if (controlOpen) Icons.Default.KeyboardArrowDown
                        else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            val aboutLabel = stringResource(R.string.about_title)
            Box(Modifier
                .align(Alignment.BottomStart)
                .padding(24.dp)
                .size(54.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer)
                .semantics { contentDescription = aboutLabel }
                .clickable { aboutOpen = true }, contentAlignment = Alignment.Center) { PixelCatPawIcon(MaterialTheme.colorScheme.primary) }
            Box(Modifier
                .align(Alignment.BottomEnd)
                .padding(24.dp)
                .size(54.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer)
                .clickable { onSettings(false) }, contentAlignment = Alignment.Center) { PixelCatPawIcon(MaterialTheme.colorScheme.primary) }
        }
    }

    if (controlOpen) {
        val scheduledIds = if (devicesList.isNotEmpty()) scheduleIndicatorIds(host.schedules) else null
        fun closeControl() {
            host.closeSchedule()
            controlOpen = false
        }
        BackHandler { closeControl() }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = 0.36f))
                .clickable(interactionSource = null, indication = null) { closeControl() })
            Surface(
                modifier = Modifier
                    .padding(24.dp)
                    .widthIn(max = 440.dp)
                    .heightIn(max = 360.dp)
                    .fillMaxWidth(),
                color = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.extraLarge
            ) {
                Column(Modifier.padding(20.dp)) {
                    WolDialogCenteredText(stringResource(R.string.device_control),
                        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    WolDialogCenteredText(stringResource(R.string.control_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        if (devicesList.isEmpty()) {
                            Column(Modifier.padding(vertical = 20.dp)) {
                                Text(stringResource(R.string.control_empty))
                                Text(stringResource(R.string.control_empty_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        devicesList.forEachIndexed { index, record ->
                            if (index > 0) WakeDivider()
                            DeviceRow(record, lastSelectedIds, selectionWrites, onSelectionChange, !wakeBusy, wakeSingle,
                                onSchedule = if (scheduledIds != null) ({ host.openSchedule(record.id) }) else null,
                                scheduleActive = scheduledIds?.contains(record.id) == true)
                        }
                    }
                    WakeDivider()
                    Row(Modifier.fillMaxWidth().clickable(enabled = !wakeBusy) {
                        controlOpen = false
                        onSettings(true)
                    }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.device_manager))
                            Text(stringResource(R.string.control_manage_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                    }
                }
            }
        }
    }

    if (aboutOpen) AboutScreen { aboutOpen = false }
    if (pendingConfig != null) AlertDialog(
            onDismissRequest = ::cancelMobileWarning,
            title = { WolDialogCenteredText(stringResource(R.string.mobile_data_warning_title)) },
            text = { WolDialogCenteredText(stringResource(R.string.mobile_data_warning_desc)) },
            confirmButton = {
                WolDialogTwoButtons(
                    onCancel = ::cancelMobileWarning,
                    onConfirm = ::confirmMobileWarning,
                    cancelText = stringResource(R.string.cancel),
                    confirmText = stringResource(R.string.force_send)
                )
            }


        )

}

@Composable
private fun DeviceRow(
    record: WakeConfigDataStore.DeviceRecord,
    selected: Set<String>,
    writes: Set<String>,
    onChange: (String, Boolean) -> Unit,
    wakeEnabled: Boolean,
    onWake: (WakeConfig) -> Unit,
    onSchedule: (() -> Unit)? = null,
    scheduleActive: Boolean = false,
    managementMenu: (@Composable () -> Unit)? = null
) {
    val dev = record.config
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        DeviceCheckbox(record.id, selected, writes, onChange)
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            if (managementMenu == null) {
                Text(
                    text = dev.name.ifBlank {
                        stringResource(R.string.unnamed_device)
                    },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(dev.macAddress, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(dev.macAddress, fontWeight = FontWeight.Bold)
                if (dev.name.isNotBlank()) {
                    Text(dev.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (onSchedule != null) {
            IconButton(
                onClick = onSchedule,
                enabled = wakeEnabled,
                colors = IconButtonDefaults.iconButtonColors(
                    contentColor = if (scheduleActive) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.primary
                )
            ) {
                Icon(Icons.Outlined.Alarm,
                    contentDescription = stringResource(R.string.schedule_title) + " · " + dev.name.ifBlank { dev.macAddress },
                    modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(10.dp))
        }
        DeviceWakeButton(dev, wakeEnabled, onWake)
        managementMenu?.invoke()
    }
}

@Composable
private fun scheduleIndicatorIds(api: WakeSchedules): Set<String>? {
    val ids by api.scheduledDeviceIds.collectAsStateWithLifecycle(initialValue = null)
    val snapshot = ids ?: return null
    return if (snapshot.isEmpty() || exactPermissionState(api)) snapshot else emptySet()
}

@Composable
private fun DeviceCheckbox(id: String, selected: Set<String>, writes: Set<String>, onChange: (String, Boolean) -> Unit) {
    Checkbox(checked = id in selected, enabled = id !in writes, onCheckedChange = { onChange(id, it) })
}

@Composable
private fun DeviceWakeButton(
    device: WakeConfig,
    enabled: Boolean,
    onWake: (WakeConfig) -> Unit
) {
    IconButton(
        onClick = { onWake(device) },
        enabled = enabled,
        colors = IconButtonDefaults.iconButtonColors(
            contentColor = MaterialTheme.colorScheme.primary
        )
    ) {
        Icon(
            Icons.Default.PowerSettingsNew,
            stringResource(
                R.string.shortcut_wake_label,
                device.name.ifBlank { device.macAddress }
            )
        )
    }
}

@Composable
private fun EditorInteraction.SettingsScreen(
    host: ActivityInteractions,
    selectionWrites: Set<String>,
    onSelectionChange: (String, Boolean) -> Unit,
    onWake: (WakeConfig) -> Unit,
    wakeBusy: Boolean,
    autoRunEnabled: Boolean,
    config: WakeConfig,
    devicesList: List<WakeConfigDataStore.DeviceRecord>,
    lastSelectedIds: Set<String>,
    deviceManagerExpanded: Boolean,
    onDeviceManagerExpandedChange: (Boolean) -> Unit,
    onBack: () -> Unit,
    shortcutAddRequest: Int,
    onShortcutAddRequestHandled: () -> Unit,
    onMessage: (String) -> Unit

) {
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val resources = LocalResources.current
    val view = LocalView.current
    val dataStore = host.dataStore
    var autoBehaviorExpanded by rememberSaveable { mutableStateOf(false) }
    val settings = host.settings ?: return
    val vibrationEnabled = settings.vibrationEnabled
    val wakeOptimizationEnabled = settings.wakeOptimizationEnabled
    val schedulesEnabled by schedules.enabled.collectAsStateWithLifecycle(initialValue = null)
    val exactAllowed = schedulesEnabled != true ||
            !autoBehaviorExpanded ||
            exactPermissionState(schedules)
    val diagnosticsEnabled = settings.diagnosticsEnabled
    val previewEnabled = settings.previewEnabled
    val autoExitEnabled = settings.autoExitEnabled
    var showAllDevices by rememberSaveable {
        mutableStateOf(false)
    }

    var showIncompleteMacWarning by rememberSaveable {
        mutableStateOf(false)
    }
    var showSshIncompleteWarning by rememberSaveable {
        mutableStateOf(false)
    }

    var sshIncompleteItems by rememberSaveable {
        mutableStateOf<List<String>>(emptyList())
    }

    val strSecurityAlert = stringResource(id = R.string.security_alert)

    /*
     * 原有 WOL / SSH 配置
     */
    val hasStoredPassword = remember(editingDeviceId, wakeAuthenticator.passwordRevision) {
        editingDeviceId?.let(wakeAuthenticator::hasPassword) == true
    }
    var sshAuthDropdownExpanded by rememberSaveable {
        mutableStateOf(false)
    }
    var showSshPassword by remember(editingDeviceId) { mutableStateOf(false) }
    var revealedStoredPassword by remember(editingDeviceId) {
        mutableStateOf<String?>(null)
    }
    var addressModeDropdownExpanded by rememberSaveable { mutableStateOf(false) }
    var keyManagementExpanded by rememberSaveable { mutableStateOf(false) }
    var dropdownExpanded by rememberSaveable { mutableStateOf(false) }
    var wakeModeDropdownExpanded by rememberSaveable { mutableStateOf(false) }
    val macAddressFocusRequester = remember {
        FocusRequester()
    }
    var focusedNewId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(showDeviceEditor, privateKeyDeviceId) {
        if (showDeviceEditor && editingDeviceId == null && focusedNewId != privateKeyDeviceId) {
            focusedNewId = privateKeyDeviceId
            macAddressFocusRequester.requestFocus()
        }
    }

    fun openEditor(c: WakeConfig, isNew: Boolean) {
        if (isNew) newDeviceId = c.id
        target(if (isNew) null else c.id)
        showDeviceEditor = true
        // 兼容旧数据：历史占位名称在编辑时清空
        deviceName = if (
            c.name == "未命名设备" ||
            c.name == "默认设备" ||
            c.name == resources.getString(R.string.device_unnamed) ||
            c.name == resources.getString(R.string.device_default)
        ) {
            ""
        } else {
            c.name
        }
        macAddress = c.macAddress

        wolMode = c.wolMode
        broadcastAddress = c.broadcastAddress
        unicastAddress = c.unicastAddress
        useUnicast = c.useUnicast
        udpPort = c.udpPort.toString()

        routerHost = c.routerHost
        sshPort = c.sshPort.toString()
        sshUsername = c.sshUsername
        sshAuthMethod = c.sshAuthMethod

        sshWakeMethod = c.sshWakeMethod
        ethInterface = c.ethInterface
        ethExtraArgs = c.ethExtraArgs
        merlinInterface = c.merlinInterface
        merlinExtraArgs = c.merlinExtraArgs
        vyosInterface = c.vyosInterface
        vyosExtraArgs = c.vyosExtraArgs
        wolTargetBroadcast = c.wolTargetBroadcast
        wolUdpPort = c.wolUdpPort.toString()
        wolExtraArgs = c.wolExtraArgs
        ubuntuTargetBroadcast = c.ubuntuTargetBroadcast
        ubuntuUdpPort = c.ubuntuUdpPort.toString()
        ubuntuExtraArgs = c.ubuntuExtraArgs
        onDeviceManagerExpandedChange(true)
    }

    fun prepareNewDevice() = openEditor(WakeConfig(name = ""), isNew = true)
    fun editDevice(record: WakeConfigDataStore.DeviceRecord) = openEditor(record.config, isNew = false)

    LaunchedEffect(shortcutAddRequest) {
        if (shortcutAddRequest > 0) {
            prepareNewDevice()
            onShortcutAddRequestHandled()
        }
    }
    /*唤醒程序扫描交互
     * =====================================================
     * 统一保存当前设备
     *
     * 新增设备和编辑设备都必须经过这里。
     * 这里统一把当前页面所有 WOL / SSH 参数写入 WakeConfig，
     * 避免不同保存入口遗漏配置字段。
     * =====================================================
     */
    fun saveCurrentDevice() {
        val cleanedMac =
            SecurityUtils.cleanMacAddress(macAddress)

        // MAC 为空：不保存、不提示，继续留在当前页面
        if (cleanedMac.isBlank()) {
            return
        }

        // MAC 已填写但格式不完整：提示用户处理
        if (!SecurityUtils.isValidMac(cleanedMac)) {
            showIncompleteMacWarning = true
            return
        }

        if (wolMode == WakeConfig.WOL_MODE_LOCAL) {

            if (useUnicast) {
                val target = unicastAddress.trim()

                if (
                    target.isBlank() ||
                    !SecurityUtils.isValidWakeTarget(target)
                ) {
                    onMessage(resources.getString(R.string.save_unicast_required))
                    return
                }
            } else {
                if (!SecurityUtils.isValidCompleteIpv4(broadcastAddress)) {
                    onMessage(resources.getString(R.string.save_broadcast_required))
                    return
                }
            }
        }

        /*
         * SSH 保存前完整性检查。
         *
         * 传统 WOL 完全跳过这里。
         *
         * 密码认证：
         * 路由地址 + SSH 用户名 + SSH 密码
         *
         * 私钥认证：
         * 路由地址 + SSH 用户名 + SSH 私钥
         *
         * 如果已经存在安全存储中的密码，
         * 则视为密码已经配置。
         */
        if (wolMode == WakeConfig.WOL_MODE_SSH) {

            val missingItems = mutableListOf<String>()

            if (routerHost.isBlank()) {
                missingItems.add(resources.getString(R.string.ssh_incomplete_router))
            }

            if (sshUsername.isBlank()) {
                missingItems.add(resources.getString(R.string.ssh_incomplete_username))
            }

            if (sshAuthMethod == WakeConfig.SSH_AUTH_PASSWORD) {

                if (
                    sshPassword.isBlank() &&
                    editingDeviceId?.let(wakeAuthenticator::hasPassword) != true
                ) {
                    missingItems.add(resources.getString(R.string.ssh_incomplete_password))
                }

            } else if (
                sshAuthMethod == WakeConfig.SSH_AUTH_KEY
            ) {

                if (privateKeyUri.isBlank()) {
                    missingItems.add(resources.getString(R.string.ssh_incomplete_key))
                }
            }

            if (missingItems.isNotEmpty()) {
                sshIncompleteItems = missingItems
                showSshIncompleteWarning = true
                return
            }
        }

        if (!SecurityUtils.isValidPortInput(sshPort)) {
            onMessage(resources.getString(R.string.security_port_invalid))
            return
        }
        if (listOf(udpPort, wolUdpPort, ubuntuUdpPort).any { !SecurityUtils.isValidPortInput(it) }) {
            onMessage(resources.getString(R.string.udp_port_invalid))
            return
        }
        val draft = draft(config, DraftUse.SAVE, cleanedMac)
        if (SecurityUtils.isStorable(draft)) saveDevice(draft)
        else Toast.makeText(context, strSecurityAlert, Toast.LENGTH_LONG).show()
    }

    if (!diagnosticsEnabled && diagnostic != null) SideEffect { closeDiagnostic() }
    diagnostic?.let { run ->
        DeviceDiagnosticDialog(run, onClose = ::closeDiagnostic, onEdit = {
            closeDiagnostic()
            devicesList.firstOrNull { it.id == run.config.id }?.let(::editDevice)
        })
    }
// 整体改用 Column 布局，彻底解决留白与断层问题
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        val scrollPreview = maxHeight < 460.dp
        val showNavigationHint = maxHeight >= 240.dp
        Column(Modifier.fillMaxSize()) {
        // 固定顶部操作栏
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 18.dp)
        ) {
            // 左侧返回
            IconButton(
                onClick = onBack,
                modifier = Modifier.align(Alignment.CenterStart)
            ) {
                // 折线箭头图标
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.ab_back),
                    modifier = Modifier.size(26.dp)

                )
            }

            // 真正居中
            Column(
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 60.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.settings_center),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )

                if (showNavigationHint) Text(
                    text = stringResource(R.string.settings_navigation_hint),
                    textAlign = TextAlign.Center,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // 右侧保存
            // 右侧勾选保存
            IconButton(
                onClick = {
                    if (vibrationEnabled) {
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    saveCurrentDevice()
                },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = stringResource(R.string.schedule_save),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(26.dp),
                )
            }
        }



        // 1. 上方置顶预览区域（去除了硬编码的 166.dp 高度）
        // 1. 上方置顶预览区域
        if (previewEnabled && !scrollPreview) RealtimePreviewSection(config)
        // 2. 下方独立滚动区域（自动紧贴预览区，不再需要判断 padding(top = 166.dp)）
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f) // 占满屏幕剩余的所有空间
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(
                        start = 18.dp,
                        end = 18.dp,
                        bottom = 24.dp,
                        top = 16.dp // 给设置中心顶部留一点舒适的间距
                    )
            ) {
                if (previewEnabled && scrollPreview) RealtimePreviewSection(config)
                /*
        * =====================================================
        * 设备管理
        * =====================================================
        */

                WakeCard {
                    // 设备管理标题：标题栏与展开内容共用同一个外框
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clickable {
                                onDeviceManagerExpandedChange(!deviceManagerExpanded)
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.device_manager),
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )

                                Text(
                                    text = stringResource(R.string.device_manager_expand_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(end = 4.dp)
                            ) {
                                if (devicesList.isNotEmpty()) {
                                    Text(
                                        text = stringResource(
                                            R.string.device_count,
                                            devicesList.size
                                        ),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                }

                                WolDropdownArrow(
                                    expanded = deviceManagerExpanded
                                )
                            }
                        }
                    }

                    if (deviceManagerExpanded) {
                        WakeDivider()

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp)
                        ) {

                            // 新增与编辑共用原有输入框
                            if (showDeviceEditor) {

                                // MAC 地址标题与帮助按钮
                                WakeField(
                                    value = macAddress,
                                    onValueChange = { input ->
                                        val filtered = input.filter {
                                            it in "0123456789abcdefABCDEF:-"
                                        }

                                        if (filtered.length <= 17) {
                                            macAddress = filtered
                                        }
                                    },
                                    title = stringResource(R.string.device_mac_label),
                                    help = stringResource(R.string.mac_field_help),
                                    placeholder = stringResource(R.string.example, "AA:BB:CC:11:22:33"),
                                    modifier = Modifier
                                        .focusRequester(macAddressFocusRequester),
                                    trailing = {
                                        TextButton(
                                            onClick = {
                                                lanScanResult = null
                                                lanScanError = null
                                                openLan()
                                            },
                                            enabled = !lanScanning
                                        ) {
                                            Text(stringResource(R.string.device_scan_add))
                                        }
                                    },
                                    showDivider = false
                                )

                                Spacer(modifier = Modifier.height(3.dp))


                                Spacer(modifier = Modifier.height(6.dp))

                                // 设备备注标题与帮助按钮
                                WakeField(
                                    value = deviceName,
                                    onValueChange = { deviceName = it },
                                    title = stringResource(R.string.device_name_label),
                                    help = stringResource(R.string.device_name_help),
                                    placeholder = stringResource(R.string.device_name_example),
                                    showDivider = false
                                )
                            }

                            // 已保存设备标题行
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.device_list_title),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f)
                                )

                                TextButton(
                                    onClick = {
                                        prepareNewDevice()
                                    }
                                ) {
                                    Text(stringResource(R.string.device_add))
                                }
                            }

// 标题与设备列表之间的分割线
                            WakeDivider()

                            Spacer(modifier = Modifier.height(8.dp))

                            if (devicesList.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 14.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Text(
                                        text = stringResource(R.string.device_empty),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            } else {
                                val visibleDevices = if (showAllDevices) {
                                    devicesList
                                } else {
                                    devicesList.take(3)
                                }


                                visibleDevices.forEachIndexed { index, record ->

                                    if (index > 0) {
                                        WakeDivider()
                                    }

                                    DeviceRow(record, lastSelectedIds, selectionWrites, onSelectionChange,
                                        !wakeBusy && !wakeProgramScanning && pendingScan == null, onWake) {
                                        var showDeviceMenu by rememberSaveable(record.id) {
                                            mutableStateOf(false)
                                        }

                                        Box {
                                            IconButton(
                                                onClick = {
                                                    showDeviceMenu = true
                                                }
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.MoreVert,
                                                    contentDescription = stringResource(R.string.device_actions)
                                                )
                                            }

                                            WolDropdownMenu(
                                                expanded = showDeviceMenu,
                                                onDismissRequest = { showDeviceMenu = false }
                                            ) {
                                                WolMenuItem(
                                                    text = stringResource(R.string.device_edit),
                                                    onClick = {
                                                        showDeviceMenu = false
                                                        editDevice(record)
                                                    }
                                                )

                                                WolDropdownDivider()

                                                if (diagnosticsEnabled) {
                                                    WolMenuItem(
                                                        text = stringResource(R.string.device_diagnostics),
                                                        onClick = {
                                                            showDeviceMenu = false
                                                            diagnose(record.config)
                                                        }
                                                    )

                                                    WolDropdownDivider()
                                                }

                                                if (schedulesEnabled == true) {
                                                    WolMenuItem(
                                                        text = stringResource(R.string.schedule_title),
                                                        onClick = {
                                                            showDeviceMenu = false
                                                            openSchedule(record.id)
                                                        }
                                                    )

                                                    WolDropdownDivider()
                                                }

                                                WolMenuItem(
                                                    text = stringResource(R.string.device_remove),
                                                    destructive = true,
                                                    onClick = {
                                                        showDeviceMenu = false
                                                        deleteTargetId = record.id
                                                    }
                                                )
                                            }
                                        }

                                    }
                                }


                                if (devicesList.size > 3) {
                                    Spacer(modifier = Modifier.height(4.dp))

                                    TextButton(
                                        onClick = {
                                            showAllDevices = !showAllDevices
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            if (showAllDevices) {
                                                stringResource(R.string.device_collapse_list)
                                            } else {
                                                stringResource(
                                                    R.string.device_show_all,
                                                    devicesList.size
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                              /*
                 * =====================================================
                 * 唤醒工作模式（设备管理同款卡片）
                 * =====================================================
                 */
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.device_config),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                // 卡片①：模式选择
                // 模式切换行，供传统 WOL 和 SSH 卡片共用
                val wakeModeHeader: @Composable () -> Unit = {
                    WolDropdownRow(
                        value = if (wolMode == WakeConfig.WOL_MODE_LOCAL) {
                            stringResource(id = R.string.traditional_wol)
                        } else {
                            stringResource(id = R.string.ssh_device)
                        },
                        expanded = wakeModeDropdownExpanded,
                        onExpandedChange = { expanded ->
                            wakeModeDropdownExpanded = expanded
                        }
                    ) {
                        WolMenuItem(
                            text = stringResource(R.string.traditional_wol),
                            onClick = {
                                wolMode = WakeConfig.WOL_MODE_LOCAL
                                wakeModeDropdownExpanded = false
                            }
                        )

                        WolDropdownDivider()

                        WolMenuItem(
                            text = stringResource(R.string.ssh_device),
                            onClick = {
                                wolMode = WakeConfig.WOL_MODE_SSH
                                wakeModeDropdownExpanded = false
                            }
                        )
                    }
                }
                if (wolMode == WakeConfig.WOL_MODE_LOCAL) {
                    WakeModeCard(
                        header = {
                            wakeModeHeader()
                        }
                    ) {
                    // 当前模式的参数（传统 / SSH 互斥显示）

                        // 传统 WOL 配置
                        WakeFieldLabel(
                            title = stringResource(R.string.wake_address_type),
                            help = stringResource(R.string.wake_address_help)
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        WolDropdownRow(
                            value = if (useUnicast) {
                                stringResource(R.string.unicast_wake)
                            } else {
                                stringResource(R.string.broadcast_wake)
                            },
                            expanded = addressModeDropdownExpanded,
                            onExpandedChange = { expanded ->
                                addressModeDropdownExpanded = expanded
                            }
                        ) {
                            WolMenuItem(
                                text = stringResource(R.string.broadcast_address),
                                onClick = {
                                    useUnicast = false
                                    addressModeDropdownExpanded = false
                                }
                            )

                            WolDropdownDivider()

                            WolMenuItem(
                                text = stringResource(R.string.unicast_address),
                                onClick = {
                                    useUnicast = true
                                    addressModeDropdownExpanded = false
                                }
                            )
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        WakeDivider()

                        Spacer(modifier = Modifier.height(6.dp))

                        if (useUnicast) {
                            WakeField(
                                value = unicastAddress,
                                onValueChange = { input ->
                                    if (
                                        input.isBlank() ||
                                        SecurityUtils.isValidWakeTarget(input)
                                    ) {
                                        unicastAddress = input
                                    }
                                },
                                title = stringResource(R.string.unicast_ip_title),
                                help = stringResource(R.string.unicast_ip_help),
                                placeholder = stringResource(R.string.example, "192.168.1.100")
                            )
                        } else {
                            WakeField(
                                value = broadcastAddress,
                                onValueChange = { input ->
                                    if (isValidIpv4Input(input)) {
                                        broadcastAddress = input
                                    }
                                },
                                title = stringResource(R.string.broadcast_ip_title),
                                help = stringResource(R.string.broadcast_ip_help),
                                placeholder = stringResource(R.string.example, "192.168.1.255")
                            )
                        }

                        WakeField(
                            value = udpPort,
                            onValueChange = { input ->
                                // 仅保留数字，端口最大5位(0~65535)
                                val filtered = input.filter { it.isDigit() }
                                if (filtered.length <= 5) {
                                    udpPort = filtered
                                }
                            },
                            title = stringResource(R.string.wol_forward_port),
                            help = stringResource(R.string.wol_forward_help),
                            placeholder = stringResource(R.string.default_value, "9"),
                            showDivider = false
                        )
                    }
                } else if (wolMode == WakeConfig.WOL_MODE_SSH) {
                    WakeCard {
                        // 模式切换行
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 3.dp)
                        ) {
                            wakeModeHeader()
                        }

                        WakeDivider()

                        // 连接信息
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp)
                        ) {
                            WakeField(
                                value = routerHost,
                                onValueChange = { input ->
                                    val filtered = input.filter {
                                        it.isLetterOrDigit() ||
                                                it == '.' ||
                                                it == ':' ||
                                                it == '-' ||
                                                it == '[' ||
                                                it == ']' ||
                                                it == '%'
                                    }

                                    if (filtered.length <= 255) {
                                        routerHost = filtered
                                    }
                                },
                                title = stringResource(R.string.ssh_host_title),
                                help = stringResource(R.string.ssh_host_help),
                                placeholder = stringResource(R.string.example, "192.168.1.1")
                            )

                            WakeField(
                                value = sshPort,
                                onValueChange = { input ->
                                    val filtered = input.filter { it.isDigit() }
                                    if (filtered.length <= 5) {
                                        sshPort = filtered
                                    }
                                },
                                title = stringResource(R.string.ssh_port_title),
                                help = stringResource(R.string.ssh_port_help),
                                placeholder = stringResource(R.string.default_value, "22")
                            )

                            WakeField(
                                value = sshUsername,
                                onValueChange = { sshUsername = it },
                                title = stringResource(R.string.ssh_login_user),
                                help = stringResource(R.string.ssh_login_help),
                                placeholder = stringResource(R.string.example, "root"),
                                showDivider = false
                            )
                        }
                        Spacer(modifier = Modifier.height(9.dp))
                    }

                        Spacer(modifier = Modifier.height(30.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                                .clip(RoundedCornerShape(14.dp))
                                .border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.background,
                                    RoundedCornerShape(14.dp)
                                )
                                .padding(horizontal = 12.dp, vertical = 12.dp)
                        ) {
                            WakeFieldLabel(
                                title = stringResource(id = R.string.ssh_auth_method),
                                help = stringResource(R.string.ssh_auth_help)
                            )

                            Spacer(modifier = Modifier.height(6.dp))

                            WolDropdownRow(
                                value = if (
                                    sshAuthMethod == WakeConfig.SSH_AUTH_PASSWORD
                                ) {
                                    stringResource(id = R.string.account_password)
                                } else {
                                    stringResource(id = R.string.ssh_key)
                                },
                                expanded = sshAuthDropdownExpanded,
                                onExpandedChange = { expanded ->
                                    sshAuthDropdownExpanded = expanded
                                }
                            ) {
                                WolMenuItem(
                                    text = stringResource(R.string.account_password),
                                    onClick = {
                                        sshAuthMethod = WakeConfig.SSH_AUTH_PASSWORD
                                        sshAuthDropdownExpanded = false
                                    }
                                )

                                WolDropdownDivider()

                                WolMenuItem(
                                    text = stringResource(R.string.ssh_key),
                                    onClick = {
                                        sshAuthMethod = WakeConfig.SSH_AUTH_KEY
                                        sshAuthDropdownExpanded = false
                                    }
                                )
                            }

                            Spacer(modifier = Modifier.height(6.dp))

                            WakeDivider()
                            Spacer(modifier = Modifier.height(6.dp))

                            if (sshAuthMethod == WakeConfig.SSH_AUTH_KEY) {

                                WakeFieldLabel(
                                    title = stringResource(R.string.ssh_incomplete_key),
                                    help = stringResource(R.string.ssh_key_help)
                                )

                                Spacer(modifier = Modifier.height(6.dp))

                                WolDropdownRow(
                                    value = stringResource(id = R.string.key_management),
                                    expanded = keyManagementExpanded,
                                    onExpandedChange = { expanded ->
                                        keyManagementExpanded = expanded
                                    }
                                ) {
                                    WolMenuItem(
                                        text = stringResource(R.string.import_ssh_key),
                                        onClick = {
                                            keyManagementExpanded = false
                                            chooseKey()
                                        }
                                    )

                                    if (privateKeyUri.isNotBlank()) {
                                        WolDropdownDivider()

                                        WolMenuItem(
                                            text = stringResource(R.string.remove_ssh_key),
                                            destructive = true,
                                            onClick = {
                                                removePrivateKey()
                                                keyManagementExpanded = false
                                            }
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(8.dp))

                                Text(
                                    text = if (privateKeyUri.isBlank()) {
                                        stringResource(id = R.string.no_ssh_key)
                                    } else {
                                        stringResource(id = R.string.has_ssh_key)
                                    },
                                    style = MaterialTheme.typography.bodyMedium
                                )

                                Spacer(modifier = Modifier.height(6.dp))

                                WakeDivider()

                                Spacer(modifier = Modifier.height(6.dp))
                            }

                            if (sshAuthMethod == WakeConfig.SSH_AUTH_PASSWORD) {
                                val inputFocus = Modifier.restoreEditingFocus(sshPassword.length)
                                CompositionLocalProvider(androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides null) {
                                WakeField(
                                    inputFocus = inputFocus,
                                    trailingOutsideBackground = true,
                                    showDivider = false,
                                    value = if (showSshPassword && sshPassword.isEmpty()) {
                                        revealedStoredPassword ?: ""
                                    } else {
                                        sshPassword
                                    },
                                    onValueChange = { sshPassword = it },
                                    title = if (hasStoredPassword && sshPassword.isEmpty()) {
                                        stringResource(R.string.ssh_password_saved_editable)
                                    } else {
                                        stringResource(id = R.string.ssh_password)
                                    },
                                    help = stringResource(R.string.ssh_password_help),
                                    placeholder = stringResource(R.string.ssh_password_prompt),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        autoCorrectEnabled = false
                                    ),
                                    visualTransformation = if (showSshPassword) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    trailing = {

                                        Row(
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            if (sshPassword.isNotEmpty() || hasStoredPassword) {
                                                Icon(
                                                    imageVector = Icons.Filled.Visibility,
                                                    contentDescription = if (showSshPassword) {
                                                        stringResource(R.string.password_hide)
                                                    } else {
                                                        stringResource(R.string.password_show)
                                                    },
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.pointerInput(
                                                        editingDeviceId,
                                                        sshPassword,
                                                        hasStoredPassword
                                                    ) {
                                                        detectTapGestures(
                                                            onPress = {
                                                                if (sshPassword.isEmpty() && hasStoredPassword) {
                                                                    revealedStoredPassword =
                                                                        editingDeviceId?.let {
                                                                            wakeAuthenticator.getPassword(it) { issue ->
                                                                                onMessage(context.sshIssueMessage(issue))
                                                                            }
                                                                        }
                                                                }

                                                                showSshPassword = true

                                                                try {
                                                                    awaitRelease()
                                                                } finally {
                                                                    showSshPassword = false
                                                                    revealedStoredPassword = null
                                                                }
                                                            }
                                                        )
                                                    }
                                                )

                                                Spacer(modifier = Modifier.width(6.dp))
                                            }

                                            Text(
                                                text = stringResource(id = R.string.remember_password)
                                            )
                                            Checkbox(
                                                checked = rememberPassword,
                                                onCheckedChange = {
                                                    rememberPassword = it
                                                },
                                                modifier = Modifier,
                                                colors = CheckboxDefaults.colors(
                                                    checkedColor = MaterialTheme.colorScheme.primary,
                                                    uncheckedColor = MaterialTheme.colorScheme.outline,
                                                    checkmarkColor = MaterialTheme.colorScheme.onPrimary
                                                )
                                            )
                                        }
                                    }
                                )
                                }
                            }
                            Spacer(modifier = Modifier.height(9.dp))
                        }
                        Spacer(modifier = Modifier.height(30.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(14.dp))
                                .clip(RoundedCornerShape(14.dp))
                                .border(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.background,
                                    RoundedCornerShape(14.dp)
                                )
                                .padding(horizontal = 12.dp, vertical = 12.dp)
                        ) {
                            WakeFieldLabel(
                                title = stringResource(id = R.string.select_wake_platform),
                                help = stringResource(R.string.wake_program_help)
                            )

                            Spacer(modifier = Modifier.height(6.dp))

                            val selectedMethodName = stringResource(
                                wakePlatformLabels[sshWakeMethod] ?: R.string.platform_unknown
                            )

                            WolDropdownRow(
                                value = selectedMethodName,
                                expanded = dropdownExpanded,
                                onExpandedChange = { expanded ->
                                    dropdownExpanded = expanded
                                }
                            ) {
                                DropdownMenuItem(
                                    text = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            if (wakeProgramScanning) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp)
                                                )

                                                Spacer(
                                                    modifier = Modifier.width(10.dp)
                                                )

                                                Text(
                                                    text = stringResource(R.string.scan_scanning_short),
                                                    color = MenuText
                                                )
                                            } else {
                                                Text(
                                                    text = stringResource(R.string.scan_select),
                                                    color = MenuText
                                                )
                                            }
                                        }
                                    },
                                    enabled = !wakeProgramScanning && !wakeBusy,
                                    onClick = {
                                        dropdownExpanded = false
                                        if (SecurityUtils.isValidPortInput(sshPort)) startWakeProgramScan(draft(config, DraftUse.SCAN))
                                        else onMessage(resources.getString(R.string.security_port_invalid))
                                    }
                                )
                                wakePlatformLabels.forEach { (method, label) ->
                                    WolDropdownDivider()
                                    WolMenuItem(
                                        text = stringResource(label),
                                        onClick = {
                                            sshWakeMethod = method
                                            dropdownExpanded = false
                                        }
                                    )
                                }
                            }

                            /*
                         * =========================================================
                         * 唤醒程序扫描交互（原逻辑，未改动）
                         * =========================================================
                         */
                            if (wakeProgramScanning) {
                                AlertDialog(
                                    onDismissRequest = {
                                        // 扫描进行中不允许通过点击外部取消
                                    },
                                    title = {
                                        WolDialogCenteredText(
                                            text = stringResource(R.string.wake_program_scanning)
                                        )
                                    },
                                    text = {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(22.dp)
                                            )

                                            Spacer(
                                                modifier = Modifier.width(12.dp)
                                            )

                                            Text(stringResource(R.string.wake_program_scanning_router))
                                        }
                                    },
                                    confirmButton = {}
                                )
                            }

                            wakeProgramScanResult?.let { result ->

                                fun programName(program: WakeProgram): String =
                                    when (program) {
                                        WakeProgram.ETHERWAKE -> "etherwake"
                                        WakeProgram.MERLIN -> "ether-wake"
                                        WakeProgram.VYOS -> "VyOS"
                                        WakeProgram.WOL -> "wol"
                                        WakeProgram.UBUNTU -> "wakeonlan"
                                    }

                                fun applyCandidate(
                                    candidate: WakeProgramScanCandidate
                                ) {
                                    sshWakeMethod = candidate.program.method
                                    when (candidate.program) {

                                        WakeProgram.ETHERWAKE -> {
                                            ethInterface = candidate.interfaceName
                                            ethExtraArgs = candidate.extraArgs
                                        }

                                        WakeProgram.MERLIN -> {
                                            merlinInterface = candidate.interfaceName
                                            merlinExtraArgs = candidate.extraArgs
                                        }

                                        WakeProgram.VYOS -> {
                                            vyosInterface = candidate.interfaceName
                                            vyosExtraArgs = candidate.extraArgs
                                        }

                                        WakeProgram.WOL -> {
                                            wolTargetBroadcast = candidate.targetBroadcast
                                            wolUdpPort = candidate.udpPort.toString()
                                            wolExtraArgs = candidate.extraArgs
                                        }

                                        WakeProgram.UBUNTU -> {
                                            ubuntuTargetBroadcast = candidate.targetBroadcast
                                            ubuntuUdpPort = candidate.udpPort.toString()
                                            ubuntuExtraArgs = candidate.extraArgs
                                        }
                                    }

                                    wakeProgramScanResult = null
                                }

                                when (result) {

                                    is WakeProgramScanResult.Problem -> {
                                        AlertDialog(
                                            onDismissRequest = { wakeProgramScanResult = null },
                                            title = {
                                                WolDialogCenteredText(text = stringResource(
                                                    if (result.issue.isPrivateKeyRejection) R.string.ssh_private_key_auth_failed
                                                    else R.string.wake_program_scan_failed
                                                ))
                                            },
                                            text = { WolDialogCenteredText(text = context.sshIssueMessage(result.issue, AuthOwner.SCAN)) },
                                            confirmButton = {
                                                TextButton(onClick = { wakeProgramScanResult = null }) {
                                                    Text(stringResource(R.string.action_confirm))
                                                }
                                            },
                                            dismissButton = {}
                                        )
                                    }

                                    is WakeProgramScanResult.Success -> {

                                        if (result.candidates.isEmpty()) {

                                            AlertDialog(
                                                onDismissRequest = {
                                                    wakeProgramScanResult = null
                                                },
                                                title = {
                                                    WolDialogCenteredText(
                                                        text = stringResource(R.string.wake_program_not_found)
                                                    )
                                                },
                                                text = {
                                                    WolDialogCenteredText(
                                                        text = stringResource(R.string.wake_program_not_found_detail)
                                                    )
                                                },
                                                confirmButton = {
                                                    TextButton(
                                                        onClick = {
                                                            wakeProgramScanResult = null
                                                        }
                                                    ) {
                                                        Text(stringResource(R.string.action_confirm))
                                                    }
                                                }
                                            )

                                        } else {

                                            AlertDialog(
                                                onDismissRequest = {
                                                    wakeProgramScanResult = null
                                                },
                                                title = {
                                                    WolDialogCenteredText(
                                                        text = stringResource(R.string.wake_program_select_title)
                                                    )
                                                },
                                                text = {
                                                    Column {

                                                        WolDialogCenteredText(
                                                            text = stringResource(R.string.wake_program_found)
                                                        )

                                                        Spacer(
                                                            modifier = Modifier.height(12.dp)
                                                        )

                                                        result.candidates.forEach { candidate ->

                                                            Row(
                                                                modifier = Modifier
                                                                    .fillMaxWidth()
                                                                    .clickable {
                                                                        applyCandidate(candidate)
                                                                    }
                                                                    .padding(vertical = 8.dp),
                                                                verticalAlignment =
                                                                    Alignment.CenterVertically
                                                            ) {

                                                                Text(
                                                                    text = programName(candidate.program),
                                                                    modifier = Modifier.weight(1f)
                                                                )

                                                                TextButton(
                                                                    onClick = {
                                                                        applyCandidate(candidate)
                                                                    }
                                                                ) {
                                                                    Text(
                                                                        stringResource(R.string.wake_program_select_action)
                                                                    )
                                                                }
                                                            }
                                                        }
                                                    }
                                                },
                                                confirmButton = {
                                                    TextButton(
                                                        onClick = {
                                                            wakeProgramScanResult = null
                                                        }
                                                    ) {
                                                        Text(stringResource(R.string.action_cancel))
                                                    }
                                                }
                                            )
                                        }
                                    }

                                }
                            }

                            Spacer(modifier = Modifier.height(6.dp))

                            WakeDivider()

                            Spacer(modifier = Modifier.height(6.dp))

                            ProgramFields()

                        }
                    }
                /*
         * =====================================================
         * 其他设置
         * =====================================================
         */
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp)
                ) {
                    Text(
                        text = stringResource(id = R.string.other_settings),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))

                WakeCard {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                    ) {

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    autoBehaviorExpanded = !autoBehaviorExpanded
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = stringResource(R.string.auto_wake_behavior),
                                    fontSize = 17.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )

                                Spacer(modifier = Modifier.height(4.dp))

                                Text(
                                    text = stringResource(R.string.global_settings_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Spacer(modifier = Modifier.width(8.dp))

                            WolDropdownArrow(
                                expanded = autoBehaviorExpanded
                            )
                        }

                        if (autoBehaviorExpanded) {

                            WakeDivider()
                            WolSwitchRow(
                                title = stringResource(id = R.string.auto_run_app),
                                description = stringResource(R.string.auto_run_app_description),
                                checked = autoRunEnabled,
                                onCheckedChange = {
                                    InteractionTask(tasks).launch {
                                        dataStore.setAutoRunEnabled(it)
                                    }
                                }
                            )

                            WakeDivider()

                            ScheduleSettingRow(schedules, schedulesEnabled, exactAllowed, scheduleToggle, host::message)
                            WakeDivider()

                            WolSwitchRow(
                                title = stringResource(R.string.vibration_feedback),
                                description = stringResource(R.string.vibration_feedback_description),
                                checked = vibrationEnabled,
                                onCheckedChange = { enabled ->
                                    InteractionTask(tasks).launch {
                                        dataStore.setVibrationEnabled(enabled)
                                    }
                                }
                            )

                            WakeDivider()

                            WolSwitchRow(
                                title = stringResource(R.string.realtime_preview),
                                description = stringResource(R.string.realtime_preview_description),
                                checked = previewEnabled,
                                onCheckedChange = { enabled ->
                                    InteractionTask(tasks).launch {
                                        dataStore.setPreviewEnabled(enabled)
                                    }

                                }
                            )
                            WakeDivider()

                            WolSwitchRow(
                                title = stringResource(R.string.device_diagnostics),
                                description = stringResource(R.string.diag_setting_hint),
                                checked = diagnosticsEnabled,
                                onCheckedChange = { enabled -> InteractionTask(tasks).launch { dataStore.setDiagnosticsEnabled(enabled) } }
                            )
                            WakeDivider()

                            WolSwitchRow(
                                title = stringResource(R.string.wake_optimization),
                                description = stringResource(R.string.wake_optimization_description),
                                checked = wakeOptimizationEnabled,
                                onCheckedChange = { enabled ->
                                    InteractionTask(tasks).launch {
                                        dataStore.setWakeOptimizationEnabled(enabled)
                                    }
                                }
                            )
                            WakeDivider()

                            WolSwitchRow(
                                title = stringResource(R.string.auto_exit_title),
                                description = stringResource(R.string.auto_exit_description),
                                checked = autoExitEnabled,
                                onCheckedChange = { enabled ->
                                    InteractionTask(tasks).launch {
                                        dataStore.setAutoExitEnabled(enabled)
                                    }
                                }
                            )
                            WakeDivider()
                            WolSwitchRow(
                                title = stringResource(R.string.exit_on_leave_title),
                                description = stringResource(R.string.exit_on_leave_description),
                                checked = host.exitOnLeave,
                                onCheckedChange = { enabled ->
                                    InteractionTask(host.viewModelScope).launch {
                                        dataStore.setExitOnLeave(enabled)
                                    }
                                }
                            )
                            WakeDivider()
                            var appearanceMenu by remember { mutableStateOf(false) }
                            val currentMode = LocalAppearance.current
                            val saveError = stringResource(R.string.appearance_save_failed)
                            fun modeLabel(mode: Appearance) = when (mode) {
                                Appearance.SYSTEM -> R.string.appearance_system
                                Appearance.LIGHT -> R.string.appearance_light
                                Appearance.DARK -> R.string.appearance_dark
                            }
                            WolDropdownRow(
                                value = stringResource(modeLabel(currentMode)),
                                expanded = appearanceMenu,
                                onExpandedChange = { appearanceMenu = it },
                                modifier = Modifier.padding(
                                    start = 16.dp,
                                    end = 16.dp,
                                    top = 4.dp,
                                    bottom = 6.dp
                                ),
                                title = stringResource(R.string.appearance_mode)
                            ) {
                                Appearance.entries.forEachIndexed { index, mode ->
                                    if (index > 0) WolDropdownDivider()
                                    WolMenuItem(
                                        text = stringResource(modeLabel(mode)),
                                        onClick = {
                                            appearanceMenu = false
                                            InteractionTask(host.viewModelScope).launch {
                                                try {
                                                    dataStore.setAppearance(mode)
                                                } catch (_: java.io.IOException) {
                                                    host.message(saveError)
                                                }
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(100.dp))
                    /*
     * =========================================================
     * 删除确认
     * =========================================================
     */
                    devicesList.firstOrNull { it.id == deleteTargetId }?.let { target ->
                        AlertDialog(
                            onDismissRequest = {
                                deleteTargetId = null
                            },
                            title = {
                                WolDialogCenteredText(
                                    text = stringResource(R.string.device_remove_title)
                                )
                            },
                            text = {
                                WolDialogCenteredText(
                                    text = stringResource(
                                        R.string.device_remove_confirmation,
                                        target.config.name.ifBlank {
                                            target.config.macAddress
                                        }
                                    )
                                )
                            },
                            confirmButton = {
                                WolDialogTwoButtons(
                                    cancelText = stringResource(R.string.cancel),
                                    confirmText = stringResource(R.string.device_remove),
                                    destructive = true,
                                    onCancel = {
                                        deleteTargetId = null
                                    },
                                    onConfirm = {
                                        val id = target.id

                                        deleteDevice(id)
                                    }
                                )
                            }
                        )
                    }
                    if (showSshIncompleteWarning) {
                        AlertDialog(
                            onDismissRequest = {
                                showSshIncompleteWarning = false
                            },
                            title = {
                                WolDialogCenteredText(
                                    text = stringResource(R.string.ssh_config_incomplete)
                                )
                            },
                            text = {
                                Column {
                                    Text(
                                        text = stringResource(R.string.complete_the_following_items)
                                    )

                                    Spacer(
                                        modifier = Modifier.height(8.dp)
                                    )

                                    sshIncompleteItems.forEach { item ->
                                        Text("• $item")
                                    }
                                }
                            },
                            confirmButton = {
                                WolDialogTwoButtons(
                                    cancelText = stringResource(R.string.cancel),
                                    confirmText = stringResource(R.string.continue_editing),
                                    onCancel = {
                                        showSshIncompleteWarning = false
                                    },
                                    onConfirm = {
                                        showSshIncompleteWarning = false
                                    }
                                )
                            },
                            dismissButton = {}
                        )
                    }
                    if (showIncompleteMacWarning) {
                        AlertDialog(
                            onDismissRequest = {
                                showIncompleteMacWarning = false
                            },
                            title = {
                                WolDialogCenteredText(
                                    text = stringResource(R.string.mac_address_incomplete)
                                )
                            },
                            text = {
                                WolDialogCenteredText(
                                    text = stringResource(R.string.mac_address_incomplete_detail)
                                )
                            },
                            confirmButton = {
                                WolDialogTwoButtons(
                                    cancelText = stringResource(R.string.do_not_save),
                                    confirmText = stringResource(R.string.continue_editing),
                                    onCancel = {
                                        showIncompleteMacWarning = false
                                    },
                                    onConfirm = {
                                        showIncompleteMacWarning = false
                                    }
                                )
                            },
                            dismissButton = {}
                        )
                    }
                    /*
 * =========================================================
 * 局域网扫描添加 Dialog
 *
 * 只在用户点击“扫描添加”后存在。
 * 任务归属当前编辑会话，可跨配置变化保留。
 * =========================================================
 */
                    if (showLanScanner) {

                        AlertDialog(
                            onDismissRequest = {
                                if (!lanScanning) {
                                    closeLan()
                                }
                            },

                            title = {
                                Text(stringResource(R.string.lan_scan_add_title))
                            },

                            text = {

                                Column(
                                    modifier = Modifier.fillMaxWidth()
                                ) {

                                    when {

                                        /*
                         * -------------------------------------------------
                         * 正在扫描
                         * -------------------------------------------------
                         */
                                        lanScanning -> {

                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 12.dp),
                                                horizontalAlignment =
                                                    Alignment.CenterHorizontally
                                            ) {

                                                CircularProgressIndicator()

                                                Spacer(
                                                    modifier =
                                                        Modifier.height(12.dp)
                                                )

                                                Text(stringResource(R.string.lan_scan_devices_progress))

                                                Spacer(
                                                    modifier =
                                                        Modifier.height(6.dp)
                                                )

                                                Text(
                                                    stringResource(R.string.please_wait),
                                                    style =
                                                        MaterialTheme.typography.bodySmall,
                                                    color =
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }

                                        /*
                         * -------------------------------------------------
                         * 扫描失败 / 没有局域网
                         * -------------------------------------------------
                         */
                                        lanScanError != null -> {

                                            Text(
                                                text = lanScanError
                                                    ?: stringResource(R.string.lan_scan_failed),
                                                color =
                                                    MaterialTheme.colorScheme.error
                                            )

                                            Spacer(
                                                modifier =
                                                    Modifier.height(12.dp)
                                            )

                                            Text(
                                                text =
                                                    stringResource(R.string.lan_scan_manual_entry_hint),
                                                style =
                                                    MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }

                                        /*
                         * -------------------------------------------------
                         * 网段过大
                         * -------------------------------------------------
                         */
                                        lanScanResult?.message != null -> {

                                            Text(
                                                text =
                                                    lanScanResult!!.message
                                                        ?: stringResource(R.string.lan_scan_unsupported)
                                            )

                                            Spacer(
                                                modifier =
                                                    Modifier.height(8.dp)
                                            )

                                            Text(
                                                text = stringResource(
                                                    R.string.lan_scan_current_broadcast,
                                                    lanScanResult!!.networkInfo.broadcastAddress
                                                ),
                                                style =
                                                    MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )

                                            Spacer(
                                                modifier =
                                                    Modifier.height(8.dp)
                                            )

                                            Text(
                                                text =
                                                    stringResource(R.string.lan_scan_manual_entry_hint),
                                                style =
                                                    MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }

                                        /*
                         * -------------------------------------------------
                         * 扫描完成但没有设备
                         * -------------------------------------------------
                         */
                                        lanScanResult != null &&
                                                lanScanResult!!.devices.isEmpty() -> {

                                            Text(
                                                stringResource(R.string.lan_scan_no_devices)
                                            )

                                            Spacer(
                                                modifier =
                                                    Modifier.height(8.dp)
                                            )

                                            Text(
                                                text = stringResource(
                                                    R.string.lan_scan_current_broadcast,
                                                    lanScanResult!!.networkInfo.broadcastAddress
                                                ),
                                                style =
                                                    MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )

                                            Spacer(
                                                modifier =
                                                    Modifier.height(8.dp)
                                            )

                                            Text(
                                                stringResource(R.string.lan_scan_manual_entry_hint),
                                                style =
                                                    MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }

                                        /*
                         * -------------------------------------------------
                         * 扫描结果
                         * -------------------------------------------------
                         */
                                        lanScanResult != null -> {

                                            val result =
                                                lanScanResult!!

                                            Text(
                                                text =
                                                    stringResource(
                                                        R.string.lan_scan_devices_found,
                                                        result.devices.size
                                                    ),
                                                style =
                                                    MaterialTheme.typography.titleSmall,
                                                fontWeight =
                                                    FontWeight.Bold
                                            )

                                            Spacer(
                                                modifier =
                                                    Modifier.height(4.dp)
                                            )

                                            Text(
                                                text =
                                                    stringResource(
                                                        R.string.lan_scan_broadcast,
                                                        result.networkInfo.broadcastAddress
                                                    ),
                                                style =
                                                    MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )

                                            Spacer(
                                                modifier =
                                                    Modifier.height(10.dp)
                                            )

                                            LazyColumn(
                                                modifier =
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .heightIn(
                                                            max = 420.dp
                                                        )
                                            ) {

                                                items(
                                                    items = result.devices,
                                                    key = {
                                                        it.ipAddress
                                                    }
                                                ) { device ->

                                                    Row(
                                                        modifier =
                                                            Modifier
                                                                .fillMaxWidth()
                                                                .clickable {

                                                                    /*
                                                     * 扫描到的 MAC
                                                     * 自动填写。
                                                     */
                                                                    macAddress =
                                                                        device.macAddress

                                                                    /*
                                                     * 单播地址：
                                                     * 使用设备真实 IP。
                                                     */
                                                                    unicastAddress =
                                                                        device.ipAddress

                                                                    /*
                                                     * 广播地址：
                                                     * 使用当前真实子网广播地址。
                                                     */
                                                                    broadcastAddress =
                                                                        result
                                                                            .networkInfo
                                                                            .broadcastAddress

                                                                    /*
                                                     * 选中设备后关闭扫描窗口。
                                                     */
                                                                    closeLan()
                                                                }
                                                                .padding(
                                                                    vertical = 10.dp,
                                                                    horizontal = 4.dp
                                                                ),
                                                        verticalAlignment =
                                                            Alignment.CenterVertically
                                                    ) {

                                                        Column(
                                                            modifier =
                                                                Modifier.weight(1f)
                                                        ) {

                                                            Text(
                                                                text =
                                                                    device.ipAddress,
                                                                fontWeight =
                                                                    FontWeight.Bold
                                                            )

                                                            Spacer(
                                                                modifier =
                                                                    Modifier.height(2.dp)
                                                            )

                                                            Text(
                                                                text =
                                                                    device.macAddress,
                                                                style =
                                                                    MaterialTheme.typography.bodySmall,
                                                                color =
                                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                            )
                                                        }

                                                        Text(
                                                            text = stringResource(R.string.lan_scan_select_device),
                                                            style =
                                                                MaterialTheme.typography.labelLarge,
                                                            color =
                                                                MaterialTheme.colorScheme.primary
                                                        )
                                                    }

                                                    HorizontalDivider()
                                                }
                                            }
                                        }

                                        /*
                         * -------------------------------------------------
                         * 理论上的初始状态
                         * -------------------------------------------------
                         */
                                        else -> {

                                            Text(
                                                stringResource(R.string.lan_scan_ready)
                                            )
                                        }
                                    }
                                }
                            },

                            confirmButton = {

                                if (!lanScanning) {

                                    TextButton(
                                        onClick = {
                                            closeLan()
                                        }
                                    ) {
                                        Text(stringResource(R.string.close))
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

}

@Composable
private fun EditorInteraction.ProgramFields() {
    when (sshWakeMethod) {
        WakeConfig.WAKE_METHOD_ETHERWAKE -> {
            InterfaceField(ethInterface, R.string.wake_interface, R.string.etherwake_interface_help,
                "br-lan", hint = R.string.eth_interface_auto_i) { ethInterface = it }
            ProgramArgsField(ethExtraArgs, R.string.wake_extra_options, R.string.etherwake_extra_help,
                secureOn = true, hint = R.string.eth_extra_args_secureon_hint) { ethExtraArgs = it }
        }
        WakeConfig.WAKE_METHOD_MERLIN -> {
            InterfaceField(merlinInterface, R.string.merlin_interface_title, R.string.merlin_interface_help,
                "br0") { merlinInterface = it }
            ProgramArgsField(merlinExtraArgs, R.string.merlin_args_title, R.string.merlin_args_help,
                secureOn = true) { merlinExtraArgs = it }
        }
        WakeConfig.WAKE_METHOD_VYOS -> {
            InterfaceField(vyosInterface, R.string.vyos_interface_title, R.string.vyos_interface_help,
                "eth0", limit = 32) { vyosInterface = it }
            ProgramArgsField(vyosExtraArgs, R.string.vyos_args_title, R.string.vyos_args_help) { vyosExtraArgs = it }
        }
        WakeConfig.WAKE_METHOD_WOL -> BroadcastFields(
            wolTargetBroadcast, { wolTargetBroadcast = it }, wolUdpPort, { wolUdpPort = it },
            wolExtraArgs, { wolExtraArgs = it }, R.string.wol_program_port, R.string.wol_program_args
        )
        WakeConfig.WAKE_METHOD_UBUNTU -> BroadcastFields(
            ubuntuTargetBroadcast, { ubuntuTargetBroadcast = it }, ubuntuUdpPort, { ubuntuUdpPort = it },
            ubuntuExtraArgs, { ubuntuExtraArgs = it }, R.string.wakeonlan_program_port, R.string.wakeonlan_program_args
        )
    }
}

@Composable
private fun ProgramHint(text: Int) {
    Text(
        text = stringResource(text),
        modifier = Modifier.padding(end = 8.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
        maxLines = 1
    )
}

@Composable
private fun InterfaceField(
    value: String, title: Int, help: Int, example: String,
    limit: Int = 15, hint: Int? = null, onChange: (String) -> Unit
) {
    WakeField(
        value = value,
        onValueChange = { input ->
            val filtered = input.filter { it.isLetterOrDigit() || it in "-_.:" }
            if (filtered.length <= limit) onChange(filtered)
        },
        title = stringResource(title),
        help = stringResource(help),
        placeholder = stringResource(R.string.example, example),
        trailingOutsideBackground = hint != null,
        trailing = if (hint == null) null else { { ProgramHint(hint) } }
    )
}

@Composable
private fun ProgramArgsField(
    value: String, title: Int, help: Int,
    secureOn: Boolean = false, hint: Int? = null,
    placeholder: String = stringResource(R.string.example, "-b"), onChange: (String) -> Unit
) {
    WakeField(
        value = value,
        onValueChange = { input ->
            val filtered = input.filter { it.isLetterOrDigit() || it in "- " || (secureOn && it in ":.") }
            if (filtered.length <= (if (secureOn) 32 else 15)) onChange(filtered)
        },
        title = stringResource(title),
        help = stringResource(help),
        placeholder = placeholder,
        trailingOutsideBackground = hint != null,
        trailing = if (hint == null) null else { { ProgramHint(hint) } },
        showDivider = false
    )
}

@Composable
private fun BroadcastFields(
    address: String, onAddress: (String) -> Unit,
    port: String, onPort: (String) -> Unit,
    args: String, onArgs: (String) -> Unit,
    portTitle: Int, argsTitle: Int
) {
    WakeField(
        value = address,
        onValueChange = { if (isValidIpv4Input(it)) onAddress(it) },
        title = stringResource(R.string.subnet_broadcast),
        help = stringResource(R.string.subnet_broadcast_help),
        placeholder = stringResource(R.string.example, "192.168.1.255")
    )
    WakeField(
        value = port,
        onValueChange = { input ->
            val digits = input.filter { it.isDigit() }
            if (digits.length <= 5) onPort(digits)
        },
        title = stringResource(portTitle),
        help = stringResource(R.string.program_port_help),
        placeholder = stringResource(R.string.default_value, "9")
    )
    ProgramArgsField(args, argsTitle, R.string.optional_args_help,
        placeholder = stringResource(R.string.optional_value), onChange = onArgs)
}

@Composable
private fun EditorInteraction.RealtimePreviewSection(config: WakeConfig) {
    val resources = LocalResources.current
    val previewConfig = draft(config, DraftUse.PREVIEW)
    val previewConfiguration = LocalConfiguration.current

    val previewText = remember(
        previewConfig,
        previewConfiguration,
        resources
    ) {
        val deviceRemark = previewConfig.name.trim()

        if (previewConfig.wolMode == WakeConfig.WOL_MODE_LOCAL) {
            val mac = SecurityUtils.cleanMacAddress(
                previewConfig.macAddress
            )

            when {
                !SecurityUtils.isValidMac(mac) ->
                    resources.getString(R.string.preview_config_mac_invalid)

                !SecurityUtils.isValidPort(previewConfig.udpPort) ->
                    resources.getString(R.string.preview_config_udp_invalid)

                else -> buildString {
                    if (deviceRemark.isNotBlank()) {
                        append(resources.getString(R.string.preview_remark_label))
                        append(deviceRemark)
                        append("\n")
                    }
                    append(resources.getString(R.string.preview_traditional_wol))
                    append(
                        if (previewConfig.useUnicast) {
                            previewConfig.unicastAddress.trim().ifBlank {
                                resources.getString(
                                    R.string.preview_unicast_unconfigured
                                )
                            }
                        } else {
                            previewConfig.broadcastAddress.trim().ifBlank {
                                resources.getString(
                                    R.string.preview_broadcast_unconfigured
                                )
                            }
                        }
                    )
                    append("\n")
                    append(resources.getString(R.string.preview_port_label))
                    append(previewConfig.udpPort)
                    append("\n")
                    append(resources.getString(R.string.preview_mac_label))
                    append(mac)
                }
            }
        } else {
            val mac = SecurityUtils.cleanMacAddress(
                previewConfig.macAddress
            )

            when {
                !SecurityUtils.isValidMac(mac) ->
                    resources.getString(R.string.preview_config_mac_invalid)

                !SecurityUtils.isValidHost(previewConfig.routerHost) ->
                    resources.getString(R.string.preview_ssh_address_invalid)

                previewConfig.sshUsername.isBlank() ->
                    resources.getString(R.string.preview_ssh_username_missing)

                !SecurityUtils.isShellSafe(previewConfig.sshUsername) ->
                    resources.getString(R.string.preview_ssh_username_invalid)

                !SecurityUtils.isValidPort(previewConfig.sshPort) ->
                    resources.getString(R.string.preview_ssh_port_invalid)

                else -> buildString {
                    if (deviceRemark.isNotBlank()) {
                        append(resources.getString(R.string.preview_remark_label))
                        append(deviceRemark)
                        append("\n")
                    }
                    append(resources.getString(R.string.preview_ssh_prefix))
                    append(previewConfig.routerHost.trim())
                    append("\n")
                    append(buildWakeCommand(previewConfig) ?: resources.getString(R.string.unknown_wake_platform))
                }
            }
        }
    }

    PreviewOverlay(
        previewText = previewText,
        modifier = Modifier.fillMaxWidth()
    )
}