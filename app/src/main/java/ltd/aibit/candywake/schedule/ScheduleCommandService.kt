package ltd.aibit.candywake.schedule

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 运行在 :schedule 进程的控制服务。
 * 主进程只通过它提交定时新增/修改/删除请求；计划文件只在这里写。
 */
class ScheduleCommandService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val schedules by lazy { WakeSchedules(applicationContext) }

    private val handler = Handler(Looper.getMainLooper()) { message ->
        // Handler recycles Message when this callback returns.
        val command = message.what
        val data = message.data
        val reply = message.replyTo
        ScheduleExitGate.begin()
        scope.launch {
            val response = try {
                when (command) {
                    1 -> Bundle().apply {
                        putString("result", schedules.save(
                            data.getString("id").orEmpty(),
                            data.getBundle("plan")!!.toPlan(),
                            data.getBoolean("confirmed")
                        ).name)
                    }
                    2 -> {
                        val results = schedules.setEnabled(data.getBoolean("value"))
                        Bundle().apply {
                            putStringArrayList("ids", ArrayList(results.keys))
                            putIntArray("results", results.values.map { it.ordinal }.toIntArray())
                        }
                    }
                    3 -> Bundle().apply {
                        putString("result", schedules.setPlanEnabled(
                            data.getString("id").orEmpty(),
                            data.getBoolean("value")
                        ).name)
                    }
                    4 -> {
                        schedules.delete(data.getString("id").orEmpty())
                        Bundle()
                    }
                    5 -> {
                        schedules.deviceDeleted(data.getString("id").orEmpty())
                        Bundle()
                    }
                    6 -> {
                        recoverSchedules(applicationContext, applicationStart = true)
                        Bundle()
                    }
                    7 -> {
                        val applied = schedules.setSystemAlarmMode(
                            data.getBoolean("value"),
                            data.getBoolean("confirmed")
                        )
                        Bundle().apply { putBoolean("result", applied) }
                    }
                    8 -> {
                        schedules.clearResult(data.getString("id").orEmpty())
                        Bundle()
                    }
                    else -> throw IllegalArgumentException("Unknown schedule command")
                }
            } catch (error: Exception) {
                Bundle().apply { putString("error", error.javaClass.simpleName.ifBlank { "ScheduleWriteFailed" }) }
            }
            if (reply != null) {
                runCatching { reply.send(Message.obtain(null, 0).apply { this.data = response }) }
            }
        }.invokeOnCompletion { ScheduleExitGate.endChild(this) }
        true
    }

    override fun onCreate() {
        super.onCreate()
        ScheduleExitGate.begin()
    }

    override fun onBind(intent: Intent?): IBinder = Messenger(handler).binder

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
        ScheduleExitGate.endChild(this)
    }
}

private fun Bundle.toPlan(): WakePlan = WakePlan(
    hour = getInt("hour"),
    minute = getInt("minute"),
    repeat = RepeatRule.valueOf(getString("repeat") ?: RepeatRule.DAILY.name),
    dates = getIntArray("dates")?.toSet().orEmpty(),
    weekdays = getIntArray("weekdays")?.toSet().orEmpty(),
    enabled = getBoolean("enabled", true)
)
