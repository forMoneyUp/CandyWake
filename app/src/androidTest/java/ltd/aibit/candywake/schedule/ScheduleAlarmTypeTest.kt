package ltd.aibit.candywake.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar

/** 旧版本用 setAlarmClock 注册过；回退后必须清除系统闹钟显示。 */
@RunWith(AndroidJUnit4::class)
class ScheduleAlarmTypeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager get() = context.getSystemService(AlarmManager::class.java)

    private fun servicePending(ticket: AlarmTicket): PendingIntent? {
        val flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        val intent = ticket.serviceIntent(context)
        return if (Build.VERSION.SDK_INT >= 26) {
            PendingIntent.getForegroundService(context, 0, intent, flags)
        } else {
            PendingIntent.getService(context, 0, intent, flags)
        }
    }

    @Test
    fun directExactRegistrationReplacesLegacyAlarmClock() {
        val at = Calendar.getInstance().apply {
            add(Calendar.HOUR_OF_DAY, 1)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val ticket = AlarmTicket("legacy-alarm-type", "token", at)
        val fire = PendingIntent.getBroadcast(
            context,
            0,
            ticket.intent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            manager.setAlarmClock(
                AlarmManager.AlarmClockInfo(at, null),
                fire
            )
            assertEquals(at, manager.nextAlarmClock?.triggerTime)

            // register() must explicitly cancel the legacy alarm clock before setting exact.
            assertEquals(Registration.REGISTERED, ScheduleAlarms(context).register(ticket))
            assertNotEquals(at, manager.nextAlarmClock?.triggerTime)
        } finally {
            ScheduleAlarms(context).cancel(ticket.id)
            manager.cancel(fire)
            fire.cancel()
        }
    }

    @Test
    fun broadcastPendingIntentIsMigratedToDirectServiceIntent() {
        val at = Calendar.getInstance().apply {
            add(Calendar.HOUR_OF_DAY, 1)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val ticket = AlarmTicket("migrate-broadcast", "token", at)
        val legacy = PendingIntent.getBroadcast(
            context,
            0,
            ticket.intent(context),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        try {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, legacy)
            assertNotNull(PendingIntent.getBroadcast(context, 0, ticket.intent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE))
            assertTrue(ScheduleAlarms(context).hasFireToken(ticket.id))

            assertEquals(Registration.REGISTERED, ScheduleAlarms(context).register(ticket))

            assertNull(PendingIntent.getBroadcast(context, 0, ticket.intent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE))
            assertNotNull(servicePending(ticket))
        } finally {
            ScheduleAlarms(context).cancel(ticket.id)
            manager.cancel(legacy)
            legacy.cancel()
        }
    }
}
