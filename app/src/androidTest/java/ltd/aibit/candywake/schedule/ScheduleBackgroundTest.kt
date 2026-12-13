package ltd.aibit.candywake.schedule

import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ltd.aibit.candywake.MainActivity
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Calendar
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/**
 * 专项覆盖“Activity 已停止、进程仍存活”的后台场景。
 *
 * 与前台用例的区别是：Activity 进入 CREATED 后不再有前台生命周期，
 * 但进程、WakeSchedules 单例和已注册的 PendingIntent 都保留。
 */
@RunWith(AndroidJUnit4::class)
class ScheduleBackgroundTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val db by lazy { WakeConfigDataStore(context) }
    private val api by lazy { WakeSchedules(context) }
    private val cfg = WakeConfig(
        macAddress = "02:00:00:00:00:21",
        useUnicast = true,
        unicastAddress = "127.0.0.1",
        routerHost = "127.0.0.1"
    )

    @Before
    fun setUp() {
        require(Build.HARDWARE in setOf("ranchu", "goldfish"))
    }

    @After
    fun tearDown() {
        kotlinx.coroutines.runBlocking {
            api.setEnabled(false)
            db.deleteDevice(cfg.id)
        }
    }

    private fun alarmExists(id: String) = ScheduleAlarms(context).hasFireToken(id)

    @Test
    fun stoppedActivityKeepsAlarmAndExecutesFire() = kotlinx.coroutines.runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertEquals(cfg.id, db.addDevice(cfg))
                assertTrue(db.saveConfig(cfg.copy(udpPort = udp.localPort)))
                api.setEnabled(true)

                val c = Calendar.getInstance().apply {
                    add(Calendar.MINUTE, if (get(Calendar.SECOND) >= 56) 2 else 1)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val plan = WakePlan(
                    c.get(Calendar.HOUR_OF_DAY),
                    c.get(Calendar.MINUTE),
                    RepeatRule.ONCE,
                    setOf(localDate(c.timeInMillis))
                )
                assertEquals(Registration.REGISTERED, api.save(cfg.id, plan))
                val record = requireNotNull(WakeScheduleDataStore(context).store.data.first().record(cfg.id))
                val ticket = AlarmTicket(cfg.id, record.token, requireNotNull(record.nextAt))
                assertTrue(alarmExists(cfg.id))

                scenario.moveToState(Lifecycle.State.CREATED)
                // Activity 已停止，进程仍存活；以下状态必须保持不变。
                assertTrue(context.scheduleReceiverEnabled())
                assertTrue(alarmExists(cfg.id))

                val done = withTimeout(90_000L) {
                    api.schedule(cfg.id).first { it?.last != null && it.last.status != RunStatus.RUNNING }
                }
                assertEquals(RunStatus.SENT, done?.last?.status)
                udp.soTimeout = 3_000
                val packet = DatagramPacket(ByteArray(128), 128)
                udp.receive(packet)
                assertEquals(102, packet.length)
                assertTrue(!api.admit(ticket))
            }
        }
    }
}
