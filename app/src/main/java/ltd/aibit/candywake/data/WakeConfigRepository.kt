package ltd.aibit.candywake.data

import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.util.SecurityUtils
import ltd.aibit.candywake.wake.WakeAuthenticator

class WakeConfigRepository(
    private val dataStore: WakeConfigDataStore,
    private val credentials: WakeAuthenticator
) {

    internal suspend fun saveEditor(
        config: WakeConfig, existing: Boolean, password: String?, manual: String?, uri: String?
    ): Boolean {
        if (config.id.isBlank() || !SecurityUtils.isStorable(config)) return false
        val change = credentials.prepareEdit(config.id, password, manual, uri)
        if (!dataStore.saveEditor(config, existing, change)) return false
        if (existing) credentials.forgetEndpoint(config.id, config)
        return true
    }

    suspend fun saveConfig(
        config: WakeConfig
    ): Boolean {
        if (!SecurityUtils.isStorable(config) || !dataStore.saveConfig(config)) return false
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            credentials.forgetEndpoint(config.id, config)
        }
        return true
    }
    // =============================================================
    // 新增设备
    // =============================================================

    suspend fun addDevice(
        config: WakeConfig
    ): String? {

        if (!SecurityUtils.isStorable(config)) {
            return null
        }

        return dataStore.addDevice(config)
    }

    // =============================================================
    // 最近选择快照
    // =============================================================

    suspend fun setDeviceSelected(deviceId: String, checked: Boolean): Boolean =
        dataStore.setDeviceSelected(deviceId, checked)

    // =============================================================
    // 删除设备
    // =============================================================
    suspend fun deleteDevice(deviceId: String): Boolean {
        if (deviceId.isBlank()) return false

        return kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
            if (!dataStore.deleteDevice(deviceId)) return@withContext false
            try {
                try { credentials.clearPassword(deviceId) } finally { credentials.clearManualKey(deviceId) }
            } finally {
                credentials.clearPrivateKey(deviceId)
            }
            credentials.forgetEndpoint(deviceId)
            true
        }

    }
}

