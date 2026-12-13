package ltd.aibit.candywake.debug

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import ltd.aibit.candywake.R
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * 仅 Debug 构建：运行在 :schedule 独立进程。
 * 不访问 DataStore、SSH 凭据或正式定时任务；到点发一个测试 UDP 包后立刻停止。
 */
class ScheduleProbeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = intent?.getStringExtra(ScheduleProbeContract.EXTRA_HOST)
            ?.takeIf { it.isNotBlank() } ?: "255.255.255.255"
        val port = intent?.getIntExtra(ScheduleProbeContract.EXTRA_PORT, 9) ?: 9
        val size = (intent?.getIntExtra(ScheduleProbeContract.EXTRA_SIZE, 102) ?: 102)
            .coerceIn(6, 1024)
        val fireAt = intent?.getLongExtra(ScheduleProbeContract.EXTRA_FIRE_AT, 0L) ?: 0L
        val armedAt = intent?.getLongExtra(ScheduleProbeContract.EXTRA_ARMED_AT, 0L) ?: 0L
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        ScheduleProbeContract.log(
            "service_start now=$now elapsed=$elapsed " +
                "latencyMs=${if (fireAt > 0) now - fireAt else -1} " +
                "totalMs=${if (armedAt > 0) now - armedAt else -1} " +
                "pid=${Process.myPid()} process=${ScheduleProbeContract.processName()} " +
                "host=$host port=$port size=$size startId=$startId"
        )

        var foreground = false
        try {
            val channel = "schedule_probe"
            if (Build.VERSION.SDK_INT >= 26) {
                getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(channel, "Schedule probe", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val notification = NotificationCompat.Builder(this, channel)
                .setSmallIcon(R.drawable.tilepanda)
                .setContentTitle("Schedule probe")
                .setOngoing(true)
                .setSilent(true)
                .build()
            ServiceCompat.startForeground(
                this,
                4930,
                notification,
                if (Build.VERSION.SDK_INT >= 34) {
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                } else 0
            )
            foreground = true
        } catch (error: Exception) {
            ScheduleProbeContract.log(
                "foreground_failed type=${error.javaClass.simpleName} message=${error.message}"
            )
        }
        ScheduleProbeContract.log("foreground=$foreground")

        val wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CandyWake:probe")
            .apply { setReferenceCounted(false); acquire(10_000L) }

        scope.launch {
            try {
                val target = InetAddress.getByName(host)
                val payload = ByteArray(size)
                for (i in 0 until 6) payload[i] = 0xFF.toByte()
                val mac = byteArrayOf(
                    0x02.toByte(), 0x00, 0x00, 0x00, 0x00, 0x99.toByte()
                )
                for (round in 0 until 16) {
                    for (index in 0 until 6) {
                        val offset = 6 + round * 6 + index
                        if (offset < payload.size) payload[offset] = mac[index]
                    }
                }
                val sentAt = System.currentTimeMillis()
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.send(DatagramPacket(payload, payload.size, target, port))
                }
                ScheduleProbeContract.log(
                    "udp_sent at=$sentAt latencyMs=${if (fireAt > 0) sentAt - fireAt else -1} " +
                        "bytes=${payload.size} host=$host port=$port process=${ScheduleProbeContract.processName()}"
                )
            } catch (error: Exception) {
                ScheduleProbeContract.log(
                    "udp_failed type=${error.javaClass.simpleName} message=${error.message}"
                )
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                try {
                    ServiceCompat.stopForeground(
                        this@ScheduleProbeService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                } catch (_: Exception) {
                }
                ScheduleProbeContract.log("service_stop pid=${Process.myPid()}")
                stopSelfResult(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
