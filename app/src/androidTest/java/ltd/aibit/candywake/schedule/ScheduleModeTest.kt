package ltd.aibit.candywake.schedule

import android.app.AlarmManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ScheduleModeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val db by lazy { WakeConfigDataStore(context) }
    private val api by lazy { WakeSchedules(context) }
    private val id = UUID.randomUUID().toString()
    private val cfg by lazy { WakeConfig(id = id, name = "mode", macAddress = "02:00:00:00:00:02") }

    @Before fun setup() {
        runBlocking {
            db.addDevice(cfg)
            api.setEnabled(true)
        }
    }

    @After fun clean() {
        runBlocking {
            api.setEnabled(false)
            api.setSystemAlarmMode(enabled = false, promptRead = false)
            db.deleteDevice(id)
        }
    }

    @Test fun switchingModeCancelsAndRearmsWithoutExpiredReplay() = runBlocking {
        val at = Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1) }
        val plan = WakePlan(at.get(Calendar.HOUR_OF_DAY), at.get(Calendar.MINUTE), RepeatRule.DAILY)
        assertEquals(Registration.REGISTERED, api.save(id, plan))
        val next = requireNotNull(api.schedule(id).first()?.nextAt)
        val manager = context.getSystemService(AlarmManager::class.java)

        api.setSystemAlarmMode(enabled = true, promptRead = false)
        assertTrue(api.systemAlarmMode.first())
        val (saved, mode, promptRead) = api.editorSnapshot(id).first()
        assertEquals(api.schedule(id).first(), saved)
        assertTrue(mode)
        assertEquals(api.systemAlarmPromptRead.first(), promptRead)
        assertEquals(next, manager.nextAlarmClock?.triggerTime)
        assertEquals(Registration.REGISTERED, api.save(id, plan))
        assertEquals(next, api.schedule(id).first()?.nextAt)

        api.setSystemAlarmMode(enabled = false, promptRead = false)
        assertFalse(api.systemAlarmMode.first())
        assertTrue(ScheduleAlarms(context).hasFireToken(id))
        assertNull(manager.nextAlarmClock)

        api.setSystemAlarmMode(enabled = true, promptRead = true)
        assertTrue(api.systemAlarmPromptRead.first())
        assertEquals(next, manager.nextAlarmClock?.triggerTime)
        assertTrue(ScheduleAlarms(context).hasFireToken(id))

        // A disabled plan must leave neither a CandyWake alarm nor a system alarm icon.
        api.setPlanEnabled(id, false)
        assertFalse(ScheduleAlarms(context).hasFireToken(id))
        assertNull(manager.nextAlarmClock)
    }
}
