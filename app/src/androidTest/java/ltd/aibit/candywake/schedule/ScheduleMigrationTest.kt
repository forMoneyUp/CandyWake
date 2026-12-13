package ltd.aibit.candywake.schedule

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.datastore.preferences.core.edit
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Calendar
import java.util.UUID

/** 旧设备 DataStore 中的计划必须一次性迁移到独立 schedule DataStore，且重复迁移不产生新记录。 */
@RunWith(AndroidJUnit4::class)
class ScheduleMigrationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun legacyPlanMigratesOnceWithoutDuplicate() = runBlocking {
        val id = UUID.randomUUID().toString()
        val device = WakeConfigDataStore(context)
        val schedule = WakeScheduleDataStore(context)
        val at = Calendar.getInstance().apply {
            add(Calendar.HOUR_OF_DAY, 1)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val plan = WakePlan(at.get(Calendar.HOUR_OF_DAY), at.get(Calendar.MINUTE), RepeatRule.DAILY)
        val record = ScheduleRecord(plan, nextAt = at.timeInMillis)
        val marker = File(context.filesDir, "datastore/schedule_store_migrated_v1")
        try {
            marker.delete()
            schedule.store.edit { it.clear() }
            device.store.edit { p ->
                p[scheduleEnabledKey] = true
                p[planKey(id)] = record.encode()
            }

            schedule.ensureMigrated(context)
            val first = schedule.store.data.first().record(id)
            assertNotNull(first)
            assertEquals(record.token, first?.token)
            assertEquals(record.nextAt, first?.nextAt)

            schedule.ensureMigrated(context)
            val second = schedule.store.data.first().record(id)
            assertEquals(first, second)

            // A corrupted/cleared schedule store must not re-import a deleted historical plan.
            schedule.store.edit { it.clear() }
            schedule.ensureMigrated(context)
            assertNull(schedule.store.data.first().record(id))
        } finally {
            schedule.store.edit { it.clear() }
            device.store.edit { it.remove(planKey(id)) }
            marker.delete()
        }
    }
}
