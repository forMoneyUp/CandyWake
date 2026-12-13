package ltd.aibit.candywake.debug

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri

/**
 * 仅 Debug 构建存在的独立进程定时探针。
 *
 * 不读取 DataStore、不使用 SSH 凭据、不接触正式计划状态；只验证
 * “普通精确闹钟直接启动 :schedule 进程中的 Service”是否能到点执行。
 */
internal object ScheduleProbeContract {
    const val TAG = "CandyWakeProbe"
    const val ACTION_ARM = "ltd.aibit.candywake.debug.ARM_PROBE"
    const val ACTION_CANCEL = "ltd.aibit.candywake.debug.CANCEL_PROBE"
    const val ACTION_FIRE = "ltd.aibit.candywake.debug.PROBE_FIRE"

    const val EXTRA_DELAY_SECONDS = "delay_seconds"
    const val EXTRA_HOST = "host"
    const val EXTRA_PORT = "port"
    const val EXTRA_SIZE = "size"
    const val EXTRA_ARMED_AT = "armed_at"
    const val EXTRA_ARMED_ELAPSED = "armed_elapsed"
    const val EXTRA_FIRE_AT = "fire_at"

    const val REQUEST_CODE = 7391
    private const val PROBE_URI = "candywake://debug/schedule-probe"

    fun pending(
        context: Context,
        flags: Int,
        host: String = "255.255.255.255",
        port: Int = 9,
        size: Int = 102,
        fireAt: Long = 0L,
        armedAt: Long = 0L
    ): PendingIntent? {
        val intent = Intent(context, ScheduleProbeService::class.java)
            .setAction(ACTION_FIRE)
            .setData(PROBE_URI.toUri())
            .putExtra(EXTRA_HOST, host)
            .putExtra(EXTRA_PORT, port)
            .putExtra(EXTRA_SIZE, size)
            .putExtra(EXTRA_FIRE_AT, fireAt)
            .putExtra(EXTRA_ARMED_AT, armedAt)
            .putExtra(EXTRA_ARMED_ELAPSED, SystemClock.elapsedRealtime())
        val pendingFlags = flags or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= 26) {
            PendingIntent.getForegroundService(context, REQUEST_CODE, intent, pendingFlags)
        } else {
            PendingIntent.getService(context, REQUEST_CODE, intent, pendingFlags)
        }
    }

    fun processName(): String =
        if (Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName()
        else "unknown"

    fun log(message: String) = Log.i(TAG, message)

    fun arm(context: Context, delaySeconds: Int, host: String, port: Int, size: Int) {
        val manager = context.getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT >= 31 && !manager.canScheduleExactAlarms()) {
            log("arm_denied reason=no_exact_alarm_permission")
            return
        }
        val now = System.currentTimeMillis()
        val at = now + delaySeconds * 1_000L
        val pending = pending(
            context,
            PendingIntent.FLAG_UPDATE_CURRENT,
            host,
            port,
            size,
            fireAt = at,
            armedAt = now
        )
        if (pending == null) {
            log("arm_denied reason=pending_null")
            return
        }
        try {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            log(
                "armed at=$at now=$now delay=${delaySeconds}s " +
                    "host=$host port=$port size=$size armedElapsed=${SystemClock.elapsedRealtime()}"
            )
        } catch (error: SecurityException) {
            log("arm_denied reason=security type=${error.javaClass.simpleName}")
        } catch (error: IllegalStateException) {
            log("arm_denied reason=system type=${error.javaClass.simpleName}")
        }
    }

    fun cancel(context: Context) {
        val pending = pending(context, PendingIntent.FLAG_NO_CREATE)
        if (pending == null) {
            log("cancel no_pending")
            return
        }
        context.getSystemService(AlarmManager::class.java).cancel(pending)
        pending.cancel()
        log("cancel done")
    }
}
