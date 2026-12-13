package ltd.aibit.candywake.schedule

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.ResultReceiver
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.*
import ltd.aibit.candywake.R
import java.io.IOException

internal fun Context.scheduleWakeLock(tag: String, limit: Long): PowerManager.WakeLock =
    getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CandyWake:$tag").apply {
        setReferenceCounted(false)
        acquire(limit)
    }

class ScheduledWakeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var tasks = 0
    private var latestStart = 0
    private val wakeLocks = mutableListOf<PowerManager.WakeLock>()
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ScheduleExitGate.begin()
        ScheduleTrace.event("service_create") { "pid=${android.os.Process.myPid()}" }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val receivedAt = System.currentTimeMillis()
        latestStart = startId
        val channel = "scheduled_wake"
        val title = getString(R.string.scheduled_wake_notification)
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, title, NotificationManager.IMPORTANCE_LOW))
        }
        val notification = NotificationCompat.Builder(this, channel).setSmallIcon(R.drawable.tilepanda)
            .setContentTitle(title).setOngoing(true).setSilent(true).setOnlyAlertOnce(true).build()
        val ticket = intent?.let { AlarmTicket.from(it) }
        val alreadyAdmitted = intent?.getBooleanExtra(EXTRA_ADMITTED, false) == true
        ScheduleTrace.event("service_command") {
            "action=${intent?.action ?: "-"} ticket=${ticket?.let { ScheduleTrace.ticket(it.id) } ?: "-"} " +
                "startId=$startId alreadyAdmitted=$alreadyAdmitted"
        }
        var foreground = true
        try {
            ServiceCompat.startForeground(this, 4921, notification,
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE else 0)
            foregroundStarted = true
        } catch (error: IllegalStateException) {
            foreground = false
            ScheduleTrace.event("service_foreground_error") { "type=${error.javaClass.simpleName}" }
        } catch (error: SecurityException) {
            foreground = false
            ScheduleTrace.event("service_foreground_error") { "type=${error.javaClass.simpleName}" }
        }
        ScheduleTrace.event("service_foreground") { "foreground=$foreground startId=$startId" }
        val taskLock = scheduleWakeLock("execution", 60_000L)
        wakeLocks += taskLock
        tasks++
        ScheduleExitGate.begin()
        intent?.let { IntentCompat.getParcelableExtra(it, EXTRA_HANDOFF, ResultReceiver::class.java)?.send(0, null) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (ticket != null) withContext(Dispatchers.IO) {
                    val schedules = WakeSchedules(applicationContext)
                    if (!foreground) {
                        // The direct-start path has not claimed the occurrence yet;
                        // claim once so the failure is recorded and the next chain is armed.
                        if (!alreadyAdmitted) schedules.admit(ticket, receivedAt)
                        schedules.reject(ticket, ScheduleReason.FOREGROUND_DENIED)
                        return@withContext
                    }
                    val admitted = alreadyAdmitted || schedules.admit(ticket, receivedAt)
                    ScheduleTrace.event("service_admit") {
                        "ticket=${ScheduleTrace.ticket(ticket.id)} alreadyAdmitted=$alreadyAdmitted " +
                            "admitted=$admitted"
                    }
                    if (admitted) schedules.execute(ticket)
                }
            } catch (_: IOException) {
                // A durable, unfinished claim is reconciled as unknown on the next system entry.
            } finally {
                if (taskLock.isHeld) taskLock.release()
                wakeLocks.remove(taskLock)
                tasks--
                if (tasks == 0) {
                    ServiceCompat.stopForeground(this@ScheduledWakeService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    foregroundStarted = false
                    ScheduleTrace.event("service_stop") { "startId=$latestStart" }
                    stopSelfResult(latestStart)
                }
            }
        }.invokeOnCompletion { ScheduleExitGate.endChild(this) }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) = stopTimedOut()
    override fun onTimeout(startId: Int, fgsType: Int) = stopTimedOut()

    private fun stopTimedOut() {
        ScheduleTrace.event("service_timeout") { "pid=${android.os.Process.myPid()}" }
        scope.cancel()
        releaseResources()
        stopSelf()
    }

    private fun releaseResources() {
        for (lock in wakeLocks.toList()) {
            if (lock.isHeld) lock.release()
        }
        wakeLocks.clear()
        if (foregroundStarted) {
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            foregroundStarted = false
        }
    }

    override fun onDestroy() {
        ScheduleTrace.event("service_destroy") { "pid=${android.os.Process.myPid()}" }
        scope.cancel()
        releaseResources()
        super.onDestroy()
        ScheduleExitGate.endChild(this)
    }
}
