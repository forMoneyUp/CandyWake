package ltd.aibit.candywake.schedule

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.MultiProcessDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import java.io.File

private fun newWakeScheduleDataStore(context: Context): DataStore<Preferences> =
    MultiProcessDataStoreFactory.create(
        serializer = PreferencesFileSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        produceFile = {
            File(context.applicationContext.filesDir, "datastore/wake_schedule.preferences_pb")
        }
    )

private val wakeScheduleStoreLock = Any()
private var wakeScheduleStore: DataStore<Preferences>? = null

private val Context.wakeScheduleDataStore: DataStore<Preferences>
    get() = synchronized(wakeScheduleStoreLock) {
        wakeScheduleStore ?: newWakeScheduleDataStore(applicationContext).also { wakeScheduleStore = it }
    }

/**
 * 定时计划的唯一权威存储。只有 :schedule 进程写入；主进程只读。
 * 文件与设备 DataStore 分离，避免主/子进程写同一文件。
 */
class WakeScheduleDataStore internal constructor(
    internal val store: DataStore<Preferences>
) {
    constructor(context: Context) : this(context.wakeScheduleDataStore)

    companion object {
        internal val MIGRATED_KEY = booleanPreferencesKey("schedule_store_migrated_v1")
        private const val MIGRATION_MARKER = "schedule_store_migrated_v1"
    }

    private fun marker(context: Context) = File(
        context.applicationContext.filesDir,
        "datastore/$MIGRATION_MARKER"
    )

    fun isMigrated(context: Context, snapshot: Preferences): Boolean =
        snapshot[MIGRATED_KEY] == true || marker(context).exists()

    /**
     * 一次性从旧设备 DataStore 复制计划、全局开关和指南标记。
     * 旧键保留不删除，保证升级可回退；完成标记放在独立文件，
     * 避免 schedule DataStore 损坏清空后再次导入已删除的历史计划。
     */
    suspend fun ensureMigrated(context: Context) {
        val marker = marker(context)
        if (marker.exists()) return
        val legacy = WakeConfigDataStore(context.applicationContext).store.data.first()
        store.edit { target ->
            if (target[MIGRATED_KEY] == true) return@edit
            val enabled = legacy[scheduleEnabledKey]
            if (enabled != null) target[scheduleEnabledKey] = enabled
            val guide = legacy[autostartReadKey]
            if (guide != null) target[autostartReadKey] = guide
            for (id in legacy.planIds()) {
                legacy[planKey(id)]?.let { target[planKey(id)] = it }
            }
            target[MIGRATED_KEY] = true
        }
        marker.parentFile?.mkdirs()
        // Existence is the marker. Concurrent callers can safely publish it after commit.
        marker.createNewFile()
    }
}
