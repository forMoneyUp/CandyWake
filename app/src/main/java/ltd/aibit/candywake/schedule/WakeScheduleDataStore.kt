package ltd.aibit.candywake.schedule

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.MultiProcessDataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import org.json.JSONArray
import org.json.JSONObject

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

internal val scheduleEnabledKey = booleanPreferencesKey("scheduled_wake_enabled")
internal val autostartReadKey = booleanPreferencesKey("schedule_autostart_guide_read")
internal val modeUpdatePendingKey = booleanPreferencesKey("alarm_mode_update_pending_v1")
internal val systemAlarmModeKey = booleanPreferencesKey("system_alarm_mode_v1")
internal val systemAlarmPromptReadKey = booleanPreferencesKey("system_alarm_prompt_read_v1")
internal val Preferences.schedulesEnabled: Boolean get() = this[scheduleEnabledKey] ?: true
private const val PREFIX = "wake_plan_v1/"
internal fun planKey(id: String) = stringPreferencesKey(PREFIX + id)
// Snapshot the keys before callers edit the same preferences.
internal fun Preferences.planIds() = asMap().keys.mapNotNull { key ->
    key.name.takeIf { it.startsWith(PREFIX) }?.substring(PREFIX.length)
}

private const val FIELD_HOUR = "hour"
private const val FIELD_MINUTE = "minute"
private const val FIELD_REPEAT = "repeat"
private const val FIELD_DATE = "date" // Earlier single-date records
private const val FIELD_DATES = "dates"
private const val FIELD_DAYS = "days"
private const val FIELD_ENABLED = "enabled"
private const val FIELD_TOKEN = "token"
private const val FIELD_NEXT = "next"
private const val FIELD_CONSUMED = "consumed"
private const val FIELD_LAST = "last"
private const val FIELD_OCCURRENCE = "occurrence"
private const val FIELD_FINISHED = "finished"
private const val FIELD_STATUS = "status"
private const val FIELD_REASON = "reason"

internal data class ScheduleRecord(
    val plan: WakePlan,
    val token: String = UUID.randomUUID().toString(),
    val nextAt: Long? = null,
    val consumedDate: Int = 0,
    val last: ScheduleResult? = null
) {
    fun encode(): String = JSONObject().apply {
        put(FIELD_HOUR, plan.hour)
        put(FIELD_MINUTE, plan.minute)
        put(FIELD_REPEAT, plan.repeat.name)
        if (plan.repeat == RepeatRule.ONCE) put(FIELD_DATE, plan.dates.singleOrNull())
        if (plan.repeat == RepeatRule.DATES) put(FIELD_DATES, JSONArray(plan.dates.sorted()))
        put(FIELD_DAYS, JSONArray(plan.weekdays.sorted()))
        put(FIELD_ENABLED, plan.enabled)
        put(FIELD_TOKEN, token)
        put(FIELD_NEXT, nextAt)
        put(FIELD_CONSUMED, consumedDate)
        last?.let {
            put(FIELD_LAST, JSONObject().put(FIELD_OCCURRENCE, it.occurrence).put(FIELD_FINISHED, it.finishedAt)
                .put(FIELD_STATUS, it.status.name).put(FIELD_REASON, it.reason))
        }
    }.toString()
}

internal fun Preferences.record(id: String): ScheduleRecord? = this[planKey(id)]?.let { encoded ->
    // A non-object is not a readable plan. Leave the original bytes for recovery.
    val obj = try { JSONObject(encoded) } catch (_: org.json.JSONException) { return@let null }
    fun JSONArray.intSet() = buildSet { for (i in 0 until length()) add(getInt(i)) }
    val dates = obj.optJSONArray(FIELD_DATES)?.intSet()
        ?: setOfNotNull(obj.optInt(FIELD_DATE).takeIf { it != 0 })
    val storedRule = RepeatRule.valueOf(obj.getString(FIELD_REPEAT))
    // The previous multi-select editor stored ONCE alongside a dates array.
    val rule = if (storedRule == RepeatRule.ONCE && obj.has(FIELD_DATES)) RepeatRule.DATES else storedRule
    ScheduleRecord(
        plan = WakePlan(obj.getInt(FIELD_HOUR), obj.getInt(FIELD_MINUTE), rule,
            dates, obj.getJSONArray(FIELD_DAYS).intSet(), obj.getBoolean(FIELD_ENABLED)),
        token = obj.getString(FIELD_TOKEN),
        nextAt = obj.optLong(FIELD_NEXT).takeIf { it > 0L },
        consumedDate = obj.getInt(FIELD_CONSUMED),
        last = obj.optJSONObject(FIELD_LAST)?.let {
            ScheduleResult(it.getLong(FIELD_OCCURRENCE), it.getLong(FIELD_FINISHED), RunStatus.valueOf(it.getString(FIELD_STATUS)), it.getString(FIELD_REASON))
        }
    )
}

/** Corrupt records are isolated to their own device key; one bad plan cannot abort a scheduler pass. */
internal fun Preferences.safeRecord(id: String): ScheduleRecord? =
    try {
        record(id)
    } catch (_: Exception) {
        null
    }
