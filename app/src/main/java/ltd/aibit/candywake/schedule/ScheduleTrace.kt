package ltd.aibit.candywake.schedule

import android.os.Process
import android.util.Log

/**
 * 定时唤醒的临时脱敏诊断日志。
 *
 * 默认不输出；真机复现时执行：
 *   adb shell setprop log.tag.CandyWakeSchedule DEBUG
 * 然后抓：
 *   adb logcat -s CandyWakeSchedule
 *
 * 只记录设备 ID 哈希、时间戳、进程号和布尔状态，不记录 URI、密码、私钥或 MAC。
 */
internal object ScheduleTrace {
    private const val TAG = "CandyWakeSchedule"

    fun ticket(id: String): String = Integer.toHexString(id.hashCode())

    inline fun event(stage: String, fields: () -> String = { "" }) {
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "pid=${Process.myPid()} stage=$stage ${fields()}")
        }
    }
}
