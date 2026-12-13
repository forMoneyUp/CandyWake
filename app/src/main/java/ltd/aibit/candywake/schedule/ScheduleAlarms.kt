package ltd.aibit.candywake.schedule

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ResultReceiver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ltd.aibit.candywake.MainActivity
import java.io.IOException
import java.util.Collections
import kotlin.time.Duration.Companion.milliseconds

internal const val FIRE = "ltd.aibit.candywake.schedule.FIRE"
internal const val ACTION_ALARM_DETAILS = "ltd.aibit.candywake.schedule.ALARM_DETAILS"
private const val RETRY = "ltd.aibit.candywake.schedule.RESTORE"
private const val STARTUP_RETRY = "ltd.aibit.candywake.schedule.STARTUP_CHECK"
internal const val MAX_RECOVERY_RETRIES = 3
internal const val EXTRA_HANDOFF = "handoff"
internal const val EXTRA_ADMITTED = "admitted"
private const val EXTRA_TOKEN = "token"
private const val EXTRA_AT = "at"
private const val EXTRA_OBSERVED_THROUGH = "observed_through"
private const val EXTRA_ATTEMPT = "attempt"

internal data class AlarmTicket(val id: String, val token: String, val at: Long) {
    private fun payload(): Intent = Intent().setAction(FIRE)
        .setData(Uri.Builder().scheme("candywake").authority("schedule").appendPath(id).build())
        .putExtra(EXTRA_TOKEN, token).putExtra(EXTRA_AT, at)

    /** 旧广播路径：兼容已注册的广播 PendingIntent 和手工模拟的系统投递。 */
    fun intent(ctx: Context): Intent = payload().setClass(ctx, ScheduleReceiver::class.java)

    /** 新路径：AlarmManager 直接启动前台服务，跳过 FIRE 广播到 Service 的交接。 */
    fun serviceIntent(ctx: Context): Intent = payload().setClass(ctx, ScheduledWakeService::class.java)

    companion object {
        fun from(intent: Intent): AlarmTicket? {
            if (intent.action != FIRE) return null
            val id = intent.data?.lastPathSegment ?: return null
            val token = intent.getStringExtra(EXTRA_TOKEN) ?: return null
            return AlarmTicket(id, token, intent.getLongExtra(EXTRA_AT, 0L))
        }
    }
}

internal class ScheduleAlarms(private val context: Context) {
    private val manager = context.getSystemService(AlarmManager::class.java)
    // A disabled manifest component also blocks boot and clock broadcasts at the OS boundary.
    suspend fun enableReceiver(enabled: Boolean) {
        val component = ComponentName(context, ScheduleReceiver::class.java)
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        val previous = context.packageManager.getComponentEnabledSetting(component)
        if (previous == state) return
        ScheduleTrace.event("receiver") { "enabled=$enabled previous=$previous" }
        withContext(Dispatchers.IO) {
            // A reboot immediately after the first save must see the enabled receiver.
            val flags = if (Build.VERSION.SDK_INT >= 30) PackageManager.DONT_KILL_APP or PackageManager.SYNCHRONOUS
                else PackageManager.DONT_KILL_APP
            context.packageManager.setComponentEnabledSetting(component, state, flags)
        }
    }

    fun allowed() = Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()

    private fun pending(intent: Intent, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(context, 0, intent, flags or PendingIntent.FLAG_IMMUTABLE or
            (if (intent.action == STARTUP_RETRY) PendingIntent.FLAG_ONE_SHOT else 0))

    /**
     * 新路径的 FIRE PendingIntent：
     * - API 26+：getForegroundService，AlarmManager 直接启动前台服务；
     * - API 24/25：getService，后台服务启动限制尚未生效。
     *
     * 与旧广播 PendingIntent 使用同一个 action/data/extras，但 target 不同，
     * 因此两者是可区分的；迁移时分别 cancel。
     */
    private fun serviceFire(ticket: AlarmTicket, flags: Int): PendingIntent? {
        val intent = ticket.serviceIntent(context)
        val pendingFlags = flags or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= 26) {
            PendingIntent.getForegroundService(context, 0, intent, pendingFlags)
        } else {
            PendingIntent.getService(context, 0, intent, pendingFlags)
        }
    }

    private fun showAlarmDetails(): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_ALARM_DETAILS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    @SuppressLint("ScheduleExactAlarm") // Permission can change between the check and IPC.
    fun register(ticket: AlarmTicket, systemAlarmMode: Boolean = false): Registration {
        if (!allowed()) {
            ScheduleTrace.event("register") {
                "id=${ScheduleTrace.ticket(ticket.id)} at=${ticket.at} " +
                    "mode=${if (systemAlarmMode) "alarm_clock" else "exact"} result=NEEDS_PERMISSION"
            }
            return Registration.NEEDS_EXACT_PERMISSION
        }
        // Always create the legacy broadcast token so a previously registered broadcast
        // (or legacy alarm-clock) alarm for this ticket can be removed explicitly.
        val legacy = pending(ticket.intent(context), PendingIntent.FLAG_UPDATE_CURRENT)
        val fire = requireNotNull(serviceFire(ticket, PendingIntent.FLAG_UPDATE_CURRENT))
        val type = if (systemAlarmMode) "alarm_clock" else "exact_to_service"
        return try {
            legacy?.let {
                manager.cancel(it)
                it.cancel()
            }
            manager.cancel(fire)
            if (systemAlarmMode) {
                manager.setAlarmClock(AlarmManager.AlarmClockInfo(ticket.at, showAlarmDetails()), fire)
            } else {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ticket.at, fire)
            }
            ScheduleTrace.event("register") {
                "id=${ScheduleTrace.ticket(ticket.id)} at=${ticket.at} " +
                    "delayMs=${ticket.at - System.currentTimeMillis()} type=$type delivery=direct_service " +
                    "exactAllowed=${allowed()} systemNextAt=${manager.nextAlarmClock?.triggerTime ?: "-"} " +
                    "result=REGISTERED"
            }
            Registration.REGISTERED
        } catch (_: SecurityException) {
            ScheduleTrace.event("register") {
                "id=${ScheduleTrace.ticket(ticket.id)} at=${ticket.at} type=$type result=SECURITY"
            }
            Registration.NEEDS_EXACT_PERMISSION
        } catch (_: IllegalStateException) {
            ScheduleTrace.event("register") {
                "id=${ScheduleTrace.ticket(ticket.id)} at=${ticket.at} type=$type result=REJECTED"
            }
            Registration.SYSTEM_REJECTED
        }
    }

    fun hasFireToken(id: String): Boolean {
        val ticket = AlarmTicket(id, "", 0)
        val legacy = pending(ticket.intent(context), PendingIntent.FLAG_NO_CREATE) != null
        val service = serviceFire(ticket, PendingIntent.FLAG_NO_CREATE) != null
        ScheduleTrace.event("has_token") { "id=${ScheduleTrace.ticket(id)} legacy=$legacy service=$service" }
        return legacy || service
    }

    fun cancel(id: String) {
        ScheduleTrace.event("cancel_alarm") { "id=${ScheduleTrace.ticket(id)}" }
        val ticket = AlarmTicket(id, "", 0)
        pending(ticket.intent(context), PendingIntent.FLAG_NO_CREATE)?.let {
            manager.cancel(it)
            it.cancel()
        }
        serviceFire(ticket, PendingIntent.FLAG_NO_CREATE)?.let {
            manager.cancel(it)
            it.cancel()
        }
    }

    private fun cancel(intent: Intent) {
        pending(intent, PendingIntent.FLAG_NO_CREATE)?.let { manager.cancel(it); it.cancel() }
    }

    // Startup checks must neither overwrite a boot retry nor be cancelled by another app launch.
    private fun retryIntent(applicationStart: Boolean) =
        Intent(context, ScheduleReceiver::class.java).setAction(if (applicationStart) STARTUP_RETRY else RETRY)

    fun cancelRetry() {
        cancel(retryIntent(false))
        cancel(retryIntent(true))
    }

    fun retry(attempt: Int, applicationStart: Boolean = false, observedThrough: Long = 0L) {
        require(attempt in 1..MAX_RECOVERY_RETRIES)
        val intent = retryIntent(applicationStart)
        if (applicationStart && attempt == 1 && pending(intent, PendingIntent.FLAG_NO_CREATE) != null) return
        intent.putExtra(EXTRA_ATTEMPT, attempt).putExtra(EXTRA_OBSERVED_THROUGH, observedThrough)
        val operation = requireNotNull(pending(intent, PendingIntent.FLAG_UPDATE_CURRENT))
        manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + attempt * 30_000L, operation)
    }
}

internal fun Context.scheduleReceiverEnabled(): Boolean {
    val state = packageManager.getComponentEnabledSetting(
        ComponentName(this, ScheduleReceiver::class.java)
    )
    return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
}

fun exactAlarmSettings(context: Context): Intent? = if (Build.VERSION.SDK_INT >= 31)
    Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", context.packageName, null)) else null

/** All system entries use credential-protected storage after unlock. No direct-boot receiver. */
internal suspend fun recoverSchedules(context: Context, attempt: Int = 0, applicationStart: Boolean = false, observedThrough: Long = 0L) {
    val app = context.applicationContext
    try {
        val schedules = WakeSchedules(app)
        schedules.recover(attempt, applicationStart, observedThrough)
        schedules.clearDisabledReceiver()
    } catch (_: IOException) {
        WakeSchedules(app).retryUnreadableSwitch(attempt, applicationStart, observedThrough)
    }
}

class ScheduleReceiver : BroadcastReceiver() {
    internal companion object {
        // The OS may release its PendingIntent reference before our DataStore read finishes.
        private val deliveries = Collections.synchronizedList(mutableListOf<AlarmTicket>())
        fun isReceiving(ticket: AlarmTicket) = deliveries.contains(ticket)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val receivedAt = System.currentTimeMillis()
        val action = intent.action ?: return
        if (action !in setOf(FIRE, RETRY, STARTUP_RETRY, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED,
                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) return
        val ticket = if (action == FIRE) AlarmTicket.from(intent) ?: return else null
        ScheduleTrace.event("receive") {
            "action=$action ticket=${ticket?.let { ScheduleTrace.ticket(it.id) } ?: "-"} " +
                "receivedAt=$receivedAt ageMs=${ticket?.let { receivedAt - it.at } ?: "-"} " +
                "receiverEnabled=${context.scheduleReceiverEnabled()}"
        }
        val applicationStart = action == STARTUP_RETRY
        val attempt = if (action == RETRY || applicationStart) intent.getIntExtra(EXTRA_ATTEMPT, MAX_RECOVERY_RETRIES) else 0
        val observedThrough = intent.getLongExtra(EXTRA_OBSERVED_THROUGH, 0L)
        val handoffLock = if (action == FIRE) context.scheduleWakeLock("alarm", 9_000L) else null
        // Boot/time/retry recovery also does asynchronous DataStore + AlarmManager work;
        // goAsync keeps the process alive but not the CPU awake.
        val recoveryLock = if (action == FIRE) null else context.scheduleWakeLock("recovery", 9_000L)
        val result = goAsync()
        ticket?.let(deliveries::add)
        ScheduleExitGate.begin()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (ticket != null) {
                    val schedules = WakeSchedules(context)
                    if (schedules.admit(ticket, receivedAt)) {
                        try {
                            val started = CompletableDeferred<Unit>()
                            val ack = object : ResultReceiver(null) {
                                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) { started.complete(Unit) }
                            }
                            ContextCompat.startForegroundService(context, Intent(intent)
                                .setClass(context, ScheduledWakeService::class.java)
                                .putExtra(EXTRA_HANDOFF, ack)
                                .putExtra(EXTRA_ADMITTED, true))
                            if (withTimeoutOrNull(4_000.milliseconds) { started.await(); true } != true)
                                schedules.reject(ticket, ScheduleReason.SERVICE_HANDOFF_TIMEOUT)
                        } catch (_: IllegalStateException) {
                            ScheduleTrace.event("service_start") {
                                "ticket=${ScheduleTrace.ticket(ticket.id)} result=ILLEGAL_STATE"
                            }
                            schedules.reject(ticket, ScheduleReason.SERVICE_START)
                        } catch (_: SecurityException) {
                            ScheduleTrace.event("service_start") {
                                "ticket=${ScheduleTrace.ticket(ticket.id)} result=SECURITY"
                            }
                            schedules.reject(ticket, ScheduleReason.SERVICE_PERMISSION)
                        }
                    }
                } else {
                    if (attempt in 0..MAX_RECOVERY_RETRIES) recoverSchedules(context, attempt, applicationStart, observedThrough)
                }
            } catch (_: IOException) {
                // The system has consumed this one-shot alarm. Restore only future
                // registrations after a storage fault; never retry the wake operation.
                WakeSchedules(context).retryUnreadableSwitch(attempt, applicationStart, observedThrough)
            } finally {
                ticket?.let(deliveries::remove)
                if (handoffLock?.isHeld == true) handoffLock.release()
                if (recoveryLock?.isHeld == true) recoveryLock.release()
                try {
                    result.finish()
                } finally {
                    ScheduleExitGate.endChild(context)
                }
            }
        }
    }
}
