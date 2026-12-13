package ltd.aibit.candywake.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug 专用 ARM/CANCEL 入口，通过 adb 显式广播触发。
 * 只安排闹钟，不读取任何业务状态。
 */
class ScheduleProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ScheduleProbeContract.ACTION_ARM -> {
                val delay = intent.getIntExtra(ScheduleProbeContract.EXTRA_DELAY_SECONDS, 60)
                    .coerceIn(5, 600)
                val host = intent.getStringExtra(ScheduleProbeContract.EXTRA_HOST)
                    ?.takeIf { it.isNotBlank() } ?: "255.255.255.255"
                val port = intent.getIntExtra(ScheduleProbeContract.EXTRA_PORT, 9)
                val size = intent.getIntExtra(ScheduleProbeContract.EXTRA_SIZE, 102)
                ScheduleProbeContract.log(
                    "receiver process=${ScheduleProbeContract.processName()} action=ARM"
                )
                ScheduleProbeContract.arm(context, delay, host, port, size)
            }

            ScheduleProbeContract.ACTION_CANCEL -> {
                ScheduleProbeContract.log(
                    "receiver process=${ScheduleProbeContract.processName()} action=CANCEL"
                )
                ScheduleProbeContract.cancel(context)
            }
        }
    }
}
