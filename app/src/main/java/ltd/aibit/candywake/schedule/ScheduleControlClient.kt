package ltd.aibit.candywake.schedule

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

/** 主进程 → :schedule 的写请求客户端。读取直接走多进程 DataStore。 */
internal object ScheduleControlClient {
    private const val MSG_SAVE = 1
    private const val MSG_SET_ENABLED = 2
    private const val MSG_SET_PLAN_ENABLED = 3
    private const val MSG_DELETE = 4
    private const val MSG_DEVICE_DELETED = 5
    private const val MSG_RECOVER = 6
    private const val MSG_SET_SYSTEM_ALARM_MODE = 7
    private const val MSG_CLEAR_RESULT = 8

    private const val KEY_PLAN = "plan"
    private const val KEY_ID = "id"
    private const val KEY_VALUE = "value"
    private const val KEY_CONFIRMED = "confirmed"
    private const val KEY_RESULT = "result"
    private const val KEY_IDS = "ids"
    private const val KEY_RESULTS = "results"
    private const val KEY_ERROR = "error"

    /** The command could not be submitted, or the service explicitly reported a failure. */
    internal class ScheduleCommandFailure(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** The command may have been applied, but no reply was received. Never retry blindly. */
    internal class ScheduleCommandUnknown(message: String) : IOException(message)

    suspend fun save(context: Context, id: String, plan: WakePlan, confirmed: Boolean): Registration {
        val data = Bundle().apply {
            putString(KEY_ID, id)
            putBundle(KEY_PLAN, plan.toBundle())
            putBoolean(KEY_CONFIRMED, confirmed)
        }
        val response = request(context, MSG_SAVE, data)
        return response.getString(KEY_RESULT)
            ?.let { runCatching { Registration.valueOf(it) }.getOrNull() }
            ?: throw ScheduleCommandUnknown("save result missing")
    }

    suspend fun setPlanEnabled(context: Context, id: String, enabled: Boolean): Registration {
        val data = Bundle().apply {
            putString(KEY_ID, id)
            putBoolean(KEY_VALUE, enabled)
        }
        val response = request(context, MSG_SET_PLAN_ENABLED, data)
        return response.getString(KEY_RESULT)
            ?.let { runCatching { Registration.valueOf(it) }.getOrNull() }
            ?: throw ScheduleCommandUnknown("setPlanEnabled result missing")
    }

    suspend fun setEnabled(context: Context, enabled: Boolean): Map<String, Registration> {
        val data = Bundle().apply { putBoolean(KEY_VALUE, enabled) }
        val response = request(context, MSG_SET_ENABLED, data)
        val ids = response.getStringArrayList(KEY_IDS) ?: throw ScheduleCommandUnknown("missing ids")
        val results = response.getIntArray(KEY_RESULTS) ?: throw ScheduleCommandUnknown("missing results")
        if (ids.size != results.size || ids.distinct().size != ids.size) throw ScheduleCommandUnknown("invalid results")
        val map = mutableMapOf<String, Registration>()
        ids.forEachIndexed { index, id ->
            map[id] = Registration.entries.getOrNull(results[index]) ?: throw ScheduleCommandUnknown("invalid registration")
        }
        return map
    }

    suspend fun delete(context: Context, id: String) {
        request(context, MSG_DELETE, Bundle().apply { putString(KEY_ID, id) })
    }

    suspend fun clearResult(context: Context, id: String) {
        request(context, MSG_CLEAR_RESULT, Bundle().apply { putString(KEY_ID, id) })
    }

    suspend fun deviceDeleted(context: Context, id: String) {
        request(context, MSG_DEVICE_DELETED, Bundle().apply { putString(KEY_ID, id) })
    }

    suspend fun recover(context: Context) {
        request(context, MSG_RECOVER, Bundle())
    }

    suspend fun setSystemAlarmMode(context: Context, enabled: Boolean, promptRead: Boolean): Boolean {
        val response = request(context, MSG_SET_SYSTEM_ALARM_MODE, Bundle().apply {
            putBoolean(KEY_VALUE, enabled)
            putBoolean(KEY_CONFIRMED, promptRead)
        })
        if (!response.containsKey(KEY_RESULT)) throw ScheduleCommandUnknown("mode result missing")
        return response.getBoolean(KEY_RESULT)
    }

    private suspend fun request(context: Context, what: Int, data: Bundle): Bundle {
        ScheduleExitGate.begin()
        try {
            return exchange(context.applicationContext, what, data)
        } finally {
            ScheduleExitGate.end()
        }
    }

    private suspend fun exchange(app: Context, what: Int, data: Bundle): Bundle {
        var sent = false
        val response = withTimeoutOrNull(8000.milliseconds) {
            val service = CompletableDeferred<Messenger?>()
            val reply = CompletableDeferred<Bundle?>()
            val replyMessenger = Messenger(Handler(Looper.getMainLooper()) { message ->
                if (!reply.isCompleted) reply.complete(message.data)
                true
            })
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (!service.isCompleted) service.complete(binder?.let(::Messenger))
                }

                override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName?) = onServiceDisconnected(name)

                override fun onServiceDisconnected(name: ComponentName?) {
                    if (!service.isCompleted) service.complete(null)
                    if (!reply.isCompleted) reply.complete(null)
                }
            }
            var bound = false
            try {
                val messenger = ScheduleExitGate.duringBind(app) {
                    bound = app.bindService(
                        Intent(app, ScheduleCommandService::class.java), connection, Context.BIND_AUTO_CREATE
                    )
                    if (!bound) throw ScheduleCommandFailure("schedule bind failed")
                    withTimeoutOrNull(5000.milliseconds) { service.await() }
                        ?: throw ScheduleCommandFailure("schedule service unavailable")
                }
                val message = Message.obtain(null, what).apply {
                    this.data = data
                    replyTo = replyMessenger
                }
                sent = true
                messenger.send(message)
                withTimeoutOrNull(5000.milliseconds) { reply.await() }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: IOException) {
                throw error
            } catch (error: Exception) {
                if (sent) throw ScheduleCommandUnknown("schedule command delivery unknown")
                throw ScheduleCommandFailure("schedule command failed", error)
            } finally {
                if (bound) runCatching { app.unbindService(connection) }
            }
        }
        if (response == null) {
            if (sent) throw ScheduleCommandUnknown("schedule command reply timed out")
            throw ScheduleCommandFailure("schedule command timed out")
        }
        return response.errorOrThrow()
    }
    private fun Bundle.errorOrThrow(): Bundle {
        val error = getString(KEY_ERROR)
        if (error != null) throw ScheduleCommandFailure(error)
        return this
    }

    private fun WakePlan.toBundle(): Bundle = Bundle().apply {
        putInt("hour", hour)
        putInt("minute", minute)
        putString("repeat", repeat.name)
        putIntArray("dates", dates.toIntArray())
        putIntArray("weekdays", weekdays.toIntArray())
        putBoolean("enabled", enabled)
    }
}
