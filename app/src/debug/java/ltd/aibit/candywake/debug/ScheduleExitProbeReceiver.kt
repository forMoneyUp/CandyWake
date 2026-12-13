package ltd.aibit.candywake.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ltd.aibit.candywake.schedule.ScheduleExitGate

/** Debug-only bridge so a test can observe the real :schedule exit gate. */
class ScheduleExitProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_START) return
        val app = context.applicationContext
        CoroutineScope(Dispatchers.Default).launch {
            ScheduleExitGate.whenIdle {
                app.sendBroadcast(Intent(ACTION_IDLE).setPackage(app.packageName))
            }
        }
    }

    companion object {
        const val ACTION_START = "ltd.aibit.candywake.debug.EXIT_PROBE_START"
        const val ACTION_IDLE = "ltd.aibit.candywake.debug.EXIT_PROBE_IDLE"
    }
}
