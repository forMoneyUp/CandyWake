package ltd.aibit.candywake.schedule

import android.content.Context
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.milliseconds

// Counts delivered broadcasts and busy service instances, never future alarms.
// Service ownership starts before the receiver handoff is acknowledged.
internal object ScheduleExitGate {
    private val owners = MutableStateFlow(0)

    private var generation = 0L

    @Synchronized fun begin() { generation++; owners.value++ }
    @Synchronized fun end() { check(owners.value > 0); owners.value-- }

    // Only bind-to-connected needs a cross-process lock. Once connected the
    // bound service itself owns the gate until Android delivers onDestroy.
    private val binding = Mutex()
    private fun fence(app: Context) = RandomAccessFile(File(app.noBackupFilesDir, "schedule-bind.lock"), "rw")

    suspend fun <T> duringBind(app: Context, connect: suspend () -> T): T = binding.withLock {
        withContext(Dispatchers.IO) {
            fence(app).use { file ->
                file.channel.lock().use {
                    // The kernel drops the lock before ActivityManager necessarily forgets
                    // the dying PID. Binding to that PID triggers service crash backoff.
                    if (file.length() == 4L) {
                        val retiring = file.readInt()
                        file.setLength(0)
                        val processes = app.getSystemService(android.app.ActivityManager::class.java)
                        if (processes.runningAppProcesses?.any {
                                it.pid == retiring && it.processName == app.packageName + ":schedule"
                            } == true) {
                            ScheduleTrace.event("bind_during_exit") { "retiring=$retiring" }
                            delay(32.milliseconds) // One bounded backoff only for an observed stale binding target.
                        }
                    }
                    connect()
                }
            }
        }
    }

    @Synchronized fun endChild(context: Context) {
        end()
        if (owners.value != 0) return
        val app = context.applicationContext
        val stamp = generation
        val since = SystemClock.elapsedRealtime()
        CoroutineScope(Dispatchers.Main).launch {
            // Let ActivityThread acknowledge service destruction and drain queued starts.
            Looper.myQueue().addIdleHandler {
                if (idle(stamp)) CoroutineScope(Dispatchers.IO).launch { retire(app, stamp, since) }
                false
            }
        }
    }

    @Synchronized private fun idle(stamp: Long) = generation == stamp && owners.value == 0

    private suspend fun retire(app: Context, stamp: Long, since: Long) {
        if (currentProcessName() != app.packageName + ":schedule") return
        try {
            val plans = WakeScheduleDataStore(app).store.data.first()
            if (!idle(stamp)) return
            val upcoming = if (plans.schedulesEnabled) plans.planIds().mapNotNull {
                plans.safeRecord(it)?.nextAt
            } else emptyList()
            fence(app).use { file ->
                val lock = try { file.channel.tryLock() }
                catch (_: java.nio.channels.OverlappingFileLockException) { null }
                lock?.use {
                    file.writeInt(Process.myPid())
                    withContext(Dispatchers.Main) {
                        synchronized(this@ScheduleExitGate) {
                            if (!idle(stamp)) return@synchronized
                            val now = System.currentTimeMillis()
                            // A due sibling alarm may still be in the system delivery queue.
                            if (upcoming.any { it - now in -DELIVERY_GRACE_MS..DELIVERY_GRACE_MS }) return@synchronized
                            ScheduleTrace.event("idle_exit") { "idleMs=${SystemClock.elapsedRealtime() - since}" }
                            Process.killProcess(Process.myPid())
                        }
                    }
                    file.setLength(0)
                }
            }
        } catch (_: IOException) {
            // Cannot establish a safe snapshot. Leave reclamation to the system.
        }
    }

    @Synchronized fun tryIdle(exit: () -> Unit): Boolean {
        if (owners.value != 0) return false
        exit()
        return true
    }

    suspend fun whenIdle(exit: () -> Unit) {
        while (true) {
            owners.first { it == 0 }
            if (tryIdle(exit)) return
        }
    }
}
