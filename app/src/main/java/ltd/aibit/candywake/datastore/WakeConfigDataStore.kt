package ltd.aibit.candywake.datastore

import ltd.aibit.candywake.R
import android.content.Context
import ltd.aibit.candywake.security.SshCredentialStore
import ltd.aibit.candywake.security.SshPrivateKeyStore
import ltd.aibit.candywake.util.rethrowCancellation
import java.io.IOException
import org.json.JSONObject
import androidx.datastore.core.DataStore
import androidx.datastore.core.MultiProcessDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import ltd.aibit.candywake.model.WakeConfig
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import java.util.UUID
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import ltd.aibit.candywake.schedule.isScheduleProcess

private fun newWakeConfigDataStore(context: Context): DataStore<Preferences> =
    MultiProcessDataStoreFactory.create(
        serializer = PreferencesFileSerializer,
        corruptionHandler = if (isScheduleProcess()) null else ReplaceFileCorruptionHandler { emptyPreferences() },
        produceFile = {
            File(context.applicationContext.filesDir, "datastore/wake_config.preferences_pb")
        }
    )

private val wakeConfigStoreLock = Any()
private var wakeConfigStore: DataStore<Preferences>? = null

private val Context.wakeConfigDataStore: DataStore<Preferences>
    get() = synchronized(wakeConfigStoreLock) {
        wakeConfigStore ?: newWakeConfigDataStore(applicationContext).also { wakeConfigStore = it }
    }

enum class Appearance { SYSTEM, LIGHT, DARK }

class WakeConfigDataStore internal constructor(
    internal val store: DataStore<Preferences>,
    private val appContext: Context? = null
) {
    constructor(context: Context) : this(context.wakeConfigDataStore, context.applicationContext)

    companion object {
        const val MAX_DEVICE_LIMIT = 10
        private val defaults = WakeConfig(id = "")
    }

    private object Keys {
        val APPEARANCE = stringPreferencesKey("appearance_mode")

        // =============================================================
        // 原有单设备配置字段
        // =============================================================

        val VIBRATION_ENABLED =
            booleanPreferencesKey("vibration_enabled")
        val AUTO_RUN_ENABLED =
            booleanPreferencesKey("auto_run_enabled")
        val DIAGNOSTICS_ENABLED = booleanPreferencesKey("device_diagnostics_enabled")
        val PREVIEW_ENABLED =
            booleanPreferencesKey("preview_enabled")
        val WAKE_OPTIMIZATION_ENABLED =
            booleanPreferencesKey("wake_optimization_enabled")
        val HIDE_HOST_NOTICE = booleanPreferencesKey("hide_ssh_host_notice")
        val EXIT_ON_LEAVE = booleanPreferencesKey("exit_on_leave")
        val AUTO_EXIT_ENABLED =
            booleanPreferencesKey("auto_exit_enabled")
        // =============================================================
        // 多设备管理
        // =============================================================

        val DEVICE_IDS =
            stringSetPreferencesKey("device_ids")

        val CURRENT_DEVICE_ID =
            stringPreferencesKey("current_device_id")

        val DEVICE_ORDER =
            stringPreferencesKey("device_order")

        val LAST_SELECTED_IDS =
            stringSetPreferencesKey("last_selected_ids")

        val SINGLE_PENDING = stringPreferencesKey("pending_device_credentials")
        fun pending(id: String) = stringPreferencesKey("pending_device_credentials_$id")
        val LEGACY_MIGRATION_COMPLETED =
            booleanPreferencesKey("legacy_migration_completed")
}
    private val Preferences.vibration get() = this[Keys.VIBRATION_ENABLED] ?: true
    private val Preferences.optimization get() = this[Keys.WAKE_OPTIMIZATION_ENABLED] ?: false
    private val Preferences.autoExit get() = this[Keys.AUTO_EXIT_ENABLED] ?: false

    private suspend fun setBooleanSetting(
        key: Preferences.Key<Boolean>,
        enabled: Boolean
    ) {
        store.edit { preferences ->
            preferences[key] = enabled
        }
    }
    internal data class Settings(
        val appearance: Appearance,
        val vibrationEnabled: Boolean,
        val wakeOptimizationEnabled: Boolean,
        val diagnosticsEnabled: Boolean,
        val previewEnabled: Boolean,
        val autoExitEnabled: Boolean,
        val exitOnLeave: Boolean,
        val hideHostNotice: Boolean = false
    )

    internal fun settingsOf(p: Preferences) = Settings(
        appearance = Appearance.entries.firstOrNull { it.name == p[Keys.APPEARANCE] } ?: Appearance.SYSTEM,
        vibrationEnabled = p.vibration,
        wakeOptimizationEnabled = p.optimization,
        diagnosticsEnabled = p[Keys.DIAGNOSTICS_ENABLED] ?: true,
        previewEnabled = p[Keys.PREVIEW_ENABLED] ?: true,
        autoExitEnabled = p.autoExit,
        exitOnLeave = p[Keys.EXIT_ON_LEAVE] ?: false,
        hideHostNotice = p[Keys.HIDE_HOST_NOTICE] ?: false
    )

    internal val settings get() = store.data.map(::settingsOf).distinctUntilChanged()
    val appearance get() = settings.map { it.appearance }.distinctUntilChanged()
    val autoExitEnabled get() = store.data.map { it.autoExit }.distinctUntilChanged()
    val vibrationEnabled get() = store.data.map { it.vibration }.distinctUntilChanged()
    val wakeOptimizationEnabled get() = store.data.map { it.optimization }.distinctUntilChanged()

    suspend fun setDiagnosticsEnabled(enabled: Boolean) {
        setBooleanSetting(Keys.DIAGNOSTICS_ENABLED, enabled)
    }

    suspend fun setAppearance(mode: Appearance) {
        store.edit { it[Keys.APPEARANCE] = mode.name }
    }

    internal suspend fun hideHostNotice(hide: Boolean) = setBooleanSetting(Keys.HIDE_HOST_NOTICE, hide)

    suspend fun setExitOnLeave(enabled: Boolean) = setBooleanSetting(Keys.EXIT_ON_LEAVE, enabled)

    suspend fun setAutoRunEnabled(enabled: Boolean) {
        setBooleanSetting(Keys.AUTO_RUN_ENABLED, enabled)
    }

    suspend fun setVibrationEnabled(enabled: Boolean) {
        setBooleanSetting(Keys.VIBRATION_ENABLED, enabled)
    }

    suspend fun setPreviewEnabled(enabled: Boolean) {
        setBooleanSetting(Keys.PREVIEW_ENABLED, enabled)
    }

    suspend fun setWakeOptimizationEnabled(enabled: Boolean) {
        setBooleanSetting(Keys.WAKE_OPTIMIZATION_ENABLED, enabled)
    }
    suspend fun setAutoExitEnabled(enabled: Boolean) {
        setBooleanSetting(Keys.AUTO_EXIT_ENABLED, enabled)
    }
    private val emptyConfig by lazy {
        appContext?.let { WakeConfig(name = it.getString(R.string.device_default)) } ?: WakeConfig()
    }
    // Empty prefix is the original single-device schema. Use the same typed keys
    // for reading, saving and removing fields, including names with underscores.
    private class DeviceKeys(prefix: String) {
        val name = stringPreferencesKey(prefix + "name")
        val lastUsedTime = longPreferencesKey(prefix + "last_used_time")
        val wolMode = intPreferencesKey(prefix + "wol_mode")
        val macAddress = stringPreferencesKey(prefix + "mac_address")
        val broadcastAddress = stringPreferencesKey(prefix + "broadcast_address")
        val unicastAddress = stringPreferencesKey(prefix + "unicast_address")
        val useUnicast = booleanPreferencesKey(prefix + "use_unicast")
        val udpPort = intPreferencesKey(prefix + "udp_port")
        val alternateHosts = stringPreferencesKey(prefix + "alternate_hosts")
        val routerHost = stringPreferencesKey(prefix + "router_host")
        val sshPort = intPreferencesKey(prefix + "ssh_port")
        val sshUsername = stringPreferencesKey(prefix + "ssh_username")
        val sshAuthMethod = intPreferencesKey(prefix + "ssh_auth_method")
        val sshWakeMethod = intPreferencesKey(prefix + "ssh_wake_method")
        val ethInterface = stringPreferencesKey(prefix + "eth_interface")
        val ethExtraArgs = stringPreferencesKey(prefix + "eth_extra_args")
        val merlinInterface = stringPreferencesKey(prefix + "merlin_interface")
        val merlinExtraArgs = stringPreferencesKey(prefix + "merlin_extra_args")
        val vyosInterface = stringPreferencesKey(prefix + "vyos_interface")
        val vyosExtraArgs = stringPreferencesKey(prefix + "vyos_extra_args")
        val wolTargetBroadcast = stringPreferencesKey(prefix + "wol_target_broadcast")
        val wolUdpPort = intPreferencesKey(prefix + "wol_udp_port")
        val wolExtraArgs = stringPreferencesKey(prefix + "wol_extra_args")
        val ubuntuTargetBroadcast = stringPreferencesKey(prefix + "ubuntu_target_broadcast")
        val ubuntuUdpPort = intPreferencesKey(prefix + "ubuntu_udp_port")
        val ubuntuExtraArgs = stringPreferencesKey(prefix + "ubuntu_extra_args")
    }

    private val legacyKeys by lazy { DeviceKeys("") }

    internal data class Home(
        val config: WakeConfig,
        val devices: List<DeviceRecord>,
        val selected: Set<String>,
        val autoRun: Boolean
    )

    private fun Preferences.currentConfig(records: List<DeviceRecord> = emptyList()): WakeConfig {
        val id = this[Keys.CURRENT_DEVICE_ID]
        if (!id.isNullOrBlank()) return records.firstOrNull { it.id == id }?.config ?: readDevice(id, DeviceKeys("device_${id}_"))
        return if (this[Keys.LEGACY_MIGRATION_COMPLETED] != true && hasLegacyConfig(this)) readDevice("", legacyKeys)
        else emptyConfig
    }

    private fun Preferences.records() = orderedDeviceIds(this).mapNotNull { id ->
        storedDevice(id)?.let { DeviceRecord(id, it) }
    }

    // Derive all parts from the same edit. Reuse the current device already decoded in records.
    internal fun homeOf(p: Preferences): Home {
        val devices = p.records()
        return Home(p.currentConfig(devices), devices, p[Keys.LAST_SELECTED_IDS].orEmpty(), p[Keys.AUTO_RUN_ENABLED] ?: false)
    }

    internal val home get() = committed.map(::homeOf).distinctUntilChanged()

    // Tile keeps selection order and counts missing records, without decoding unselected devices.
    internal suspend fun selectedConfigs(): List<WakeConfig?> {
        val p = committed.first()
        return p[Keys.LAST_SELECTED_IDS].orEmpty().map { deviceConfig(p, it) }
    }

    val config get() = committed.map { it.currentConfig() }.distinctUntilChanged()
    val devices get() = committed.map { it.records() }.distinctUntilChanged()
    val lastSelectedIds get() = store.data.map { it[Keys.LAST_SELECTED_IDS].orEmpty() }.distinctUntilChanged()

    // =============================================================
    // Legacy → 多设备迁移
    // =============================================================

    /**
     * 将旧版单设备 WakeConfig 迁移成第一台设备。
     *
     * 特点：
     * 1. 只有不存在 DEVICE_IDS 时才迁移。
     * 2. 已迁移过不会再次生成 UUID。
     * 3. 原来的单设备字段不删除，保持兼容。
     */
    suspend fun migrateLegacyIfNeeded() {
        migrated(store.data.first())
    }

    internal val activityPreferences get() = committed.map { migrated(it) }

    // Earlier 1.1 builds had one in-flight edit. Only the recorded device may consume it.
    private fun Preferences.pendingKey(id: String): Preferences.Key<String> {
        val single = this[Keys.SINGLE_PENDING]
        if (single != null && id.isNotBlank()) {
            val owner = try { JSONObject(single).optString("id") } catch (_: org.json.JSONException) { null }
            if (owner == id) return Keys.SINGLE_PENDING
        }
        return Keys.pending(id)
    }

    private fun Preferences.hasPending(id: String) = pendingKey(id) in this

    // Only uncommitted credentials need a second write. Readers in either process
    // can finish a stopped writer. Keep failures isolated to the affected device.
    internal val committed get() = store.data.map { snapshot ->
        val pending = snapshot[Keys.DEVICE_IDS].orEmpty().filter { snapshot.hasPending(it) }
        var current = snapshot
        for (id in pending) {
            try {
                current = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { commitCredentials(id) }
            } catch (failure: CredentialCommitException) {
                // Keep this device unavailable for SSH until recovery, without hiding its configured methods.
            }
        }
        current
    }

    private fun MutablePreferences.stageCredentials(id: String, change: String?) {
        val key = pendingKey(id)
        if (key in this) throw CredentialCommitException()
        if (change != null) this[key] = change
    }

    private suspend fun commitCredentials(id: String): Preferences = try {
        store.edit { p ->
            val key = p.pendingKey(id)
            val change = JSONObject(p[key] ?: return@edit)
            require(change.getString("id") == id)
            if (id in p[Keys.DEVICE_IDS].orEmpty()) {
                val context = requireNotNull(appContext)
                SshCredentialStore(context).applyEdit(change)
                if (change.has("uri")) SshPrivateKeyStore(context).savePrivateKeyUri(id, change.getString("uri"))
            }
            p.remove(key)
        }
    } catch (error: Exception) {
        rethrowCancellation(error)
        throw CredentialCommitException()
    }

    internal suspend fun saveEditor(config: WakeConfig, existing: Boolean, change: String?): Boolean {
        if (store.data.first().hasPending(config.id)) commitCredentials(config.id)
        if (existing) {
            if (!saveConfig(config, change)) return false
        } else if (addDevice(config, change) == null) return false
        if (change != null) commitCredentials(config.id)
        return true
    }

    // A picker or authentication dialog saves only the selected credential.
    // Never write the editor draft, selection, or a stale configuration snapshot.
    internal suspend fun saveCredential(id: String, method: Int, change: String): Int? {
        if (store.data.first().hasPending(id)) commitCredentials(id)
        var mask: Int? = null
        store.edit { p ->
            val config = deviceConfig(p, id) ?: return@edit
            if (!WakeConfig.validAuthMask(config.sshAuthMethod)) return@edit
            val methods = config.sshAuthMethod or method
            p.stageCredentials(id, change)
            p[DeviceKeys("device_${id}_").sshAuthMethod] = methods
            mask = methods
        }
        if (mask != null) commitCredentials(id)
        return mask
    }

    internal class CredentialCommitException : IOException()

    // Reuse the first snapshot unless the upgrade actually needs a transaction.
    private suspend fun migrated(snapshot: Preferences): Preferences {
        if (snapshot[Keys.LEGACY_MIGRATION_COMPLETED] == true) return snapshot
        return store.edit { preferences ->

            // 已完成旧版迁移，不再重复执行。
            if (preferences[Keys.LEGACY_MIGRATION_COMPLETED] == true) {
                return@edit
            }

            if (preferences[Keys.DEVICE_IDS].isNullOrEmpty() && hasLegacyConfig(preferences)) {
                val id = UUID.randomUUID().toString()
                preferences[Keys.DEVICE_IDS] = setOf(id)
                preferences[Keys.DEVICE_ORDER] = id
                preferences[Keys.CURRENT_DEVICE_ID] = id
                preferences.writeDevice(id, preferences.readDevice("", legacyKeys))
            }

            // 与设备迁移在同一个 DataStore 事务中完成。
            preferences[Keys.LEGACY_MIGRATION_COMPLETED] = true
        }
    }

    /**
     * 更新已有设备配置，不创建新设备。
     */
    suspend fun saveConfig(config: WakeConfig) = saveConfig(config, null)

    private suspend fun saveConfig(config: WakeConfig, change: String?): Boolean {
        if (config.id.isBlank()) {
            return false
        }
        var success = false

        store.edit { preferences ->

            if (config.id !in preferences[Keys.DEVICE_IDS].orEmpty()) {
                return@edit
            }
            preferences.stageCredentials(config.id, change)
            preferences.writeDevice(config.id, config)
            preferences[Keys.CURRENT_DEVICE_ID] =
                config.id
            success = true
        }

        return success
    }

    /**
     * 创建一台全新的设备。
     *
     * 返回：
     *     UUID -> 成功
     *     null -> 已达到 10 台上限
     */
    suspend fun addDevice(config: WakeConfig) = addDevice(config, null)

    private suspend fun addDevice(config: WakeConfig, change: String?): String? {

        var result: String? = null

        store.edit { preferences ->

            val ids =
                preferences[Keys.DEVICE_IDS]
                    .orEmpty()
                    .toMutableSet()

            if (ids.size >= MAX_DEVICE_LIMIT) {
                return@edit
            }
            if (config.id.isNotBlank() && config.id in ids) {
                return@edit
            }
            val uniqueId = config.id.ifBlank {
                UUID.randomUUID().toString()
            }

            // Prepend to the existing order before publishing the new ID.
            val order = orderedDeviceIds(preferences)
            ids.add(uniqueId)
            preferences[Keys.DEVICE_IDS] = ids
            preferences[Keys.DEVICE_ORDER] = if (order.isEmpty()) uniqueId
                else uniqueId + "," + order.joinToString(",")
            preferences.stageCredentials(uniqueId, change)
            preferences.writeDevice(uniqueId, config)
            preferences[Keys.CURRENT_DEVICE_ID] =
                uniqueId

            preferences[Keys.LAST_SELECTED_IDS] = preferences[Keys.LAST_SELECTED_IDS].orEmpty() + uniqueId
            result = uniqueId
        }

        return result
    }

    // =============================================================
    // 最近选择快照
    // =============================================================

    suspend fun setDeviceSelected(deviceId: String, checked: Boolean): Boolean {
        val saved = store.edit { preferences ->
            if (deviceId !in preferences[Keys.DEVICE_IDS].orEmpty()) return@edit
            val selected = preferences[Keys.LAST_SELECTED_IDS].orEmpty()
            if (Keys.LAST_SELECTED_IDS !in preferences || (deviceId in selected) != checked) {
                preferences[Keys.LAST_SELECTED_IDS] = if (checked) selected + deviceId else selected - deviceId
            }
        }
        return deviceId in saved[Keys.DEVICE_IDS].orEmpty()
    }

    // =============================================================
    // 删除设备
    // =============================================================

    suspend fun deleteDevice(
        deviceId: String
    ): Boolean {

        if (deviceId.isBlank()) {
            return false
        }

        var success = false
        var hadLegacySchedule = false
        val hasDurableSchedule: Boolean? = if (appContext == null) false else try {
            ltd.aibit.candywake.schedule.WakeScheduleDataStore(appContext)
                .store.data.first()[ltd.aibit.candywake.schedule.planKey(deviceId)] != null
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

        store.edit { preferences ->

            val ids =
                preferences[Keys.DEVICE_IDS]
                    .orEmpty()
                    .toMutableSet()

            if (deviceId !in ids) {
                return@edit
            }

            val scheduleKey = ltd.aibit.candywake.schedule.planKey(deviceId)
            hadLegacySchedule = scheduleKey in preferences
            preferences.remove(scheduleKey)
            preferences.remove(preferences.pendingKey(deviceId))
            ids.remove(deviceId)

            preferences[Keys.DEVICE_IDS] =
                ids

            // 删除该设备全部独立配置。
            preferences.writeDevice(deviceId, null)

            // 清理设备顺序。
            val newOrder =
                orderedDeviceIds(preferences)

            preferences[Keys.DEVICE_ORDER] =
                newOrder.joinToString(",")

            // 从最近选择快照中删除。
            val currentSelected =
                preferences[Keys.LAST_SELECTED_IDS]
                    .orEmpty()
                    .toMutableSet()

            currentSelected.remove(deviceId)

            preferences[Keys.LAST_SELECTED_IDS] =
                currentSelected

            // 如果删除的是当前设备，则自动选择下一台。
            val currentId =
                preferences[Keys.CURRENT_DEVICE_ID]

            if (currentId == deviceId) {

                val nextId =
                    newOrder.firstOrNull()
                        ?: ids.firstOrNull()

                if (nextId.isNullOrBlank()) {
                    preferences.remove(
                        Keys.CURRENT_DEVICE_ID
                    )
                } else {
                    preferences[Keys.CURRENT_DEVICE_ID] =
                        nextId
                }
            }

            success = true
        }

        if (success && appContext != null && (hasDurableSchedule != false || hadLegacySchedule)) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                try {
                    ltd.aibit.candywake.schedule.WakeSchedules(appContext).deviceDeleted(deviceId)
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // The device is already deleted; recovery will retire a residual plan.
                }
            }
        }
        return success
    }

    // =============================================================
    // 设备配置写入
    // =============================================================

    // A null config removes only the fields written here, never keys sharing a prefix.
    private fun MutablePreferences.writeDevice(deviceId: String, config: WakeConfig?) {
        val keys = DeviceKeys("device_${deviceId}_")
        setOrRemove(keys.name, config?.name)
        setOrRemove(keys.lastUsedTime, config?.lastUsedTime)
        setOrRemove(keys.wolMode, config?.wolMode)
        setOrRemove(keys.macAddress, config?.macAddress)
        setOrRemove(keys.broadcastAddress, config?.broadcastAddress)
        setOrRemove(keys.unicastAddress, config?.unicastAddress)
        setOrRemove(keys.useUnicast, config?.useUnicast)
        setOrRemove(keys.udpPort, config?.udpPort)
        setOrRemove(keys.routerHost, config?.routerHost)
        setOrRemove(keys.alternateHosts, config?.alternateHosts?.takeIf { it.isNotEmpty() }?.joinToString("\n"))
        setOrRemove(keys.sshPort, config?.sshPort)
        setOrRemove(keys.sshUsername, config?.sshUsername)
        setOrRemove(keys.sshAuthMethod, config?.sshAuthMethod)
        setOrRemove(keys.sshWakeMethod, config?.sshWakeMethod)
        setOrRemove(keys.ethInterface, config?.ethInterface)
        setOrRemove(keys.ethExtraArgs, config?.ethExtraArgs)
        setOrRemove(keys.merlinInterface, config?.merlinInterface)
        setOrRemove(keys.merlinExtraArgs, config?.merlinExtraArgs)
        setOrRemove(keys.vyosInterface, config?.vyosInterface)
        setOrRemove(keys.vyosExtraArgs, config?.vyosExtraArgs)
        setOrRemove(keys.wolTargetBroadcast, config?.wolTargetBroadcast)
        setOrRemove(keys.wolUdpPort, config?.wolUdpPort)
        setOrRemove(keys.wolExtraArgs, config?.wolExtraArgs)
        setOrRemove(keys.ubuntuTargetBroadcast, config?.ubuntuTargetBroadcast)
        setOrRemove(keys.ubuntuUdpPort, config?.ubuntuUdpPort)
        setOrRemove(keys.ubuntuExtraArgs, config?.ubuntuExtraArgs)
    }

    private fun <T : Any> MutablePreferences.setOrRemove(key: Preferences.Key<T>, value: T?) {
        if (value == null) remove(key) else this[key] = value
    }

    private fun Preferences.readDevice(id: String, keys: DeviceKeys): WakeConfig {
        val legacy = id.isEmpty()
        return WakeConfig(
            id = id,
            name = if (legacy) appContext?.getString(R.string.device_default) ?: defaults.name else this[keys.name]
                ?: appContext?.getString(R.string.device_unnamed) ?: "未命名设备",
            lastUsedTime = if (legacy) defaults.lastUsedTime else this[keys.lastUsedTime] ?: defaults.lastUsedTime,
            wolMode = this[keys.wolMode] ?: defaults.wolMode,
            macAddress = this[keys.macAddress] ?: defaults.macAddress,
            broadcastAddress = this[keys.broadcastAddress] ?: (if (legacy) "255.255.255.255" else defaults.broadcastAddress),
            unicastAddress = this[keys.unicastAddress] ?: defaults.unicastAddress,
            useUnicast = this[keys.useUnicast] ?: defaults.useUnicast,
            udpPort = this[keys.udpPort] ?: defaults.udpPort,
            alternateHosts = this[keys.alternateHosts]?.split('\n').orEmpty(),
            routerHost = this[keys.routerHost] ?: defaults.routerHost,
            sshPort = this[keys.sshPort] ?: defaults.sshPort,
            sshUsername = this[keys.sshUsername] ?: defaults.sshUsername,
            sshAuthMethod = this[keys.sshAuthMethod] ?: defaults.sshAuthMethod,
            credentialsPending = hasPending(id),
            sshWakeMethod = this[keys.sshWakeMethod] ?: defaults.sshWakeMethod,
            ethInterface = this[keys.ethInterface] ?: defaults.ethInterface,
            ethExtraArgs = this[keys.ethExtraArgs] ?: defaults.ethExtraArgs,
            merlinInterface = this[keys.merlinInterface] ?: defaults.merlinInterface,
            merlinExtraArgs = this[keys.merlinExtraArgs] ?: defaults.merlinExtraArgs,
            vyosInterface = this[keys.vyosInterface] ?: defaults.vyosInterface,
            vyosExtraArgs = this[keys.vyosExtraArgs] ?: defaults.vyosExtraArgs,
            wolTargetBroadcast = this[keys.wolTargetBroadcast] ?: defaults.wolTargetBroadcast,
            wolUdpPort = this[keys.wolUdpPort] ?: defaults.wolUdpPort,
            wolExtraArgs = this[keys.wolExtraArgs] ?: defaults.wolExtraArgs,
            ubuntuTargetBroadcast = this[keys.ubuntuTargetBroadcast] ?: defaults.ubuntuTargetBroadcast,
            ubuntuUdpPort = this[keys.ubuntuUdpPort] ?: defaults.ubuntuUdpPort,
            ubuntuExtraArgs = this[keys.ubuntuExtraArgs] ?: defaults.ubuntuExtraArgs,
        )
    }

    private fun hasLegacyConfig(p: Preferences) =
        legacyKeys.macAddress in p || legacyKeys.wolMode in p || legacyKeys.routerHost in p

    private fun Preferences.storedDevice(id: String): WakeConfig? {
        if (id.isBlank()) return null
        val keys = DeviceKeys("device_${id}_")
        return if (keys.macAddress in this) readDevice(id, keys) else null
    }

    data class DeviceRecord(val id: String, val config: WakeConfig)

    internal fun deviceConfig(preferences: Preferences, id: String): WakeConfig? =
        if (id in preferences[Keys.DEVICE_IDS].orEmpty()) preferences.storedDevice(id) else null

    private fun orderedDeviceIds(preferences: Preferences): List<String> {
        val ids = preferences[Keys.DEVICE_IDS].orEmpty()
        if (ids.isEmpty()) return emptyList()
        val order = preferences[Keys.DEVICE_ORDER] ?: return ids.toList()
        // Older versions also stored the bracketed representation of the list.
        val result = ArrayList<String>(ids.size)
        for (value in order.replace("[", "").replace("]", "").split(',')) {
            val id = value.trim()
            if (id.isNotEmpty() && id in ids && id !in result) result.add(id)
        }
        for (id in ids) if (id !in result) result.add(id)
        return result
    }
}
