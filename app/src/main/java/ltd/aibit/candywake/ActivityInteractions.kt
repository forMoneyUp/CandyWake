package ltd.aibit.candywake

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ltd.aibit.candywake.data.WakeConfigRepository
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.schedule.ScheduleControlClient
import ltd.aibit.candywake.schedule.ScheduleDraftWrite
import ltd.aibit.candywake.schedule.WakeSchedules
import ltd.aibit.candywake.shortcut.Wol4Shortcuts
import ltd.aibit.candywake.wake.*

internal class ActivityInteractions(application: Application) : AndroidViewModel(application) {
    val context: Application get() = getApplication()
    val dataStore = WakeConfigDataStore(context)
    val credentials = WakeAuthenticator(context)
    val repository = WakeConfigRepository(dataStore, credentials)

    // Picker, wake and scan callbacks can persist one new factor without saving a form.
    internal suspend fun saveCredential(id: String, password: String? = null, uri: String? = null): Int? {
        require((password != null) != (uri != null))
        if (id.isBlank() || (password ?: uri).isNullOrBlank()) return null
        val method = if (uri != null) WakeConfig.SSH_AUTH_KEY else WakeConfig.SSH_AUTH_PASSWORD
        if (uri != null) credentials.retainTemporaryPrivateKeyUri(uri)
        var pending = false
        return try {
            withContext(NonCancellable + Dispatchers.IO) {
                val change = requireNotNull(credentials.prepareEdit(id, password, null, uri))
                dataStore.saveCredential(id, method, change)
            }?.also { if (password != null) credentials.credentialsChanged() }
        } catch (error: Exception) {
            ltd.aibit.candywake.util.rethrowCancellation(error)
            pending = error is WakeConfigDataStore.CredentialCommitException
            null
        } finally {
            if (uri != null) credentials.releaseTemporaryPrivateKeyUri(uri, pending)
        }
    }

    val executor by lazy { WakeExecutor(context, dataStore, credentials) }
    val auth = AuthenticationController()
    val schedules by lazy { WakeSchedules(context) }
    var scheduleEditor by mutableStateOf<ScheduleDraftWrite?>(null)
        private set

    fun openSchedule(id: String, scope: CoroutineScope = viewModelScope) {
        if (scheduleEditor == null) scheduleEditor = ScheduleDraftWrite(id, schedules, scope)
    }

    fun closeSchedule() { scheduleEditor = null }
    class Notice(val text: String) { var expiresAt = 0L }
    var notice by mutableStateOf<Notice?>(null)
        private set
    val selectionWrites = mutableStateMapOf<String, Unit>()
    var permissionInFlight by mutableStateOf<Any?>(null)
    var explainPermission by mutableStateOf(false)
    var returningFromSettings = false
    var settings by mutableStateOf<WakeConfigDataStore.Settings?>(null)
        private set
    val exitOnLeave get() = settings?.exitOnLeave == true
    var exitDeadline = 0L
    val openSettingsOnLaunch = mutableStateOf(false)
    val shortcutAddRequest = mutableIntStateOf(0)
    val shortcutWakeRequest = mutableIntStateOf(0)
    val suppressAutoRunOnLaunch = mutableStateOf(false)
    val allowAutoRunOnLaunch = mutableStateOf(false)
    val pendingSingleShortcutDeviceId = mutableStateOf<String?>(null)
    var handledAdd by mutableIntStateOf(0)
    var handledWake by mutableIntStateOf(0)

    // One DataStore subscription for the Activity. Decode devices only while the UI observes them.
    private val snapshots = dataStore.activityPreferences
        .onEach { settings = dataStore.settingsOf(it) }
        .shareIn(viewModelScope, SharingStarted.Lazily, replay = 1)
    val home = snapshots.map(dataStore::homeOf)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)
    private var initialized = false
    fun initialize() {
        if (initialized) return
        initialized = true
        viewModelScope.launch {
            snapshots.first()
            try {
                if (withContext(Dispatchers.IO) { schedules.startupRecoveryNeeded() }) {
                    ScheduleControlClient.recover(context)
                }
            } catch (_: java.io.IOException) {
                // A later application or system entry can reopen storage.
            }
        }
    }

    private var shortcutSnapshot: Pair<List<WakeConfigDataStore.DeviceRecord>, Set<String>>? = null
    private val shortcutPublish = Mutex()
    private val shortcutTask = InteractionTask(viewModelScope)

    fun updateShortcuts(devices: List<WakeConfigDataStore.DeviceRecord>, selected: Set<String>) {
        val snapshot = devices to selected
        if (!shortcutTask.running && snapshot == shortcutSnapshot) return
        shortcutTask.launch {
            // Queue updates on Main in arrival order, but keep launcher IPC and preference reads off Main.
            shortcutPublish.withLock {
                if (snapshot != shortcutSnapshot) {
                    val published = withContext(Dispatchers.IO) { Wol4Shortcuts.update(context, devices, selected) }
                    shortcutSnapshot = if (published) snapshot else null
                }
            }
        }
    }

    fun changeSelection(id: String, checked: Boolean) {
        if (selectionWrites.put(id, Unit) != null) return
        viewModelScope.launch {
            try {
                if (!repository.setDeviceSelected(id, checked)) message(context.getString(R.string.tile_devices_missing))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message(context.getString(R.string.selection_save_failed))
            } finally {
                selectionWrites.remove(id)
            }
        }
    }
    fun message(text: String) {
        notice = Notice(text)
    }
    fun acknowledge(shown: Notice) {
        if (notice === shown) notice = null
    }

    // Store the target continuation in memory. Only the attached Activity owns the launcher.
    private var keyOwner: AuthOwner? = null
    private var keyResult by mutableStateOf<((Uri?) -> Unit)?>(null)
    var launchKey by mutableStateOf(false)
        private set
    private var keyInFlight = false
    fun pickKey(owner: AuthOwner, result: (Uri?) -> Unit): Boolean {
        if (keyInFlight || launchKey) return false
        keyResult = result
        keyOwner = owner
        launchKey = true
        return true
    }
    fun keyLaunched() {
        launchKey = false
        keyInFlight = true
    }
    fun deliverKey(uri: Uri?) {
        val receive = keyResult
        keyResult = null
        keyOwner = null
        keyInFlight = false
        receive?.invoke(uri)
    }
    fun releaseKey(owner: AuthOwner) {
        if (owner == keyOwner) {
            keyResult = null
            keyOwner = null
            launchKey = false
        }
    }

    private fun sessionScope() = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))
    private var wakeSession: WakeInteraction? = null
    private var editorSession: EditorInteraction? = null
    fun wake() = wakeSession ?: WakeInteraction(this, sessionScope()).also { wakeSession = it }
    val wakeBusy get() = wakeSession?.busy == true
    val exitBlocked get() = wakeBusy || auth.current != null ||
        editorSession?.pendingScan != null || keyResult != null || permissionInFlight != null || selectionWrites.isNotEmpty()
    fun editor(config: WakeConfig, id: String?) = editorSession ?: EditorInteraction(this, sessionScope(), config, id).also { editorSession = it }
    override fun onCleared() {
        closeSchedule()
        leaveWake()
        leaveEditor()
    }
    fun leaveEditor() {
        editorSession?.close()
        editorSession = null
        releaseKey(AuthOwner.SCAN)
    }
    fun leaveWake() {
        wakeSession?.close()
        wakeSession = null
        releaseKey(AuthOwner.HOME)
    }
}
/**
 * 取得所选私钥文件的持久读授权。
 *
 * 返回 false 时调用方必须保留原有私钥，不能把不可长期访问的 URI 落库。
 */
internal fun Context.persistReadAccess(uri: Uri): Boolean {
    return try {
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (_: SecurityException) {
        false
    }
}


// The actual coroutine owns the busy state. A continuation may start the next step
// before its predecessor returns, so only the current job clears the slot.
internal class InteractionTask(private val scope: CoroutineScope) {
    private var job by mutableStateOf<Job?>(null)
    val running get() = job != null

    fun launch(block: suspend CoroutineScope.() -> Unit) {
        val next = scope.launch(start = CoroutineStart.LAZY) {
            try { block() }
            finally { if (job === coroutineContext[Job]) job = null }
        }
        ltd.aibit.candywake.schedule.ScheduleExitGate.begin()
        next.invokeOnCompletion { ltd.aibit.candywake.schedule.ScheduleExitGate.end() }
        job = next
        next.start()
    }
    fun cancel() {
        job?.cancel()
        job = null
    }
}
