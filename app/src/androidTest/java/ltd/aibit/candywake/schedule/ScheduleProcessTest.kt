package ltd.aibit.candywake.schedule

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.security.SshCredentialStore
import ltd.aibit.candywake.security.SshPrivateKeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar
import java.util.UUID

internal suspend fun <T> withBoundScheduleProcess(context: android.content.Context, block: suspend () -> T): T {
    val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
    val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
            ready.complete(Unit)
        }
        override fun onServiceDisconnected(name: android.content.ComponentName) {}
    }
    var bound = false
    try {
        ScheduleExitGate.duringBind(context) {
            bound = context.bindService(android.content.Intent(context, ScheduleCommandService::class.java),
                connection, android.content.Context.BIND_AUTO_CREATE)
            assertTrue(bound)
            withTimeout(5000L) { ready.await() }
        }
        return block()
    } finally {
        if (bound) context.unbindService(connection)
    }
}

@RunWith(AndroidJUnit4::class)
class ScheduleProcessTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun idleProcessExitsAndConcurrentRpcRestartsIt() = runBlocking {
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        fun child() = am.runningAppProcesses.singleOrNull { it.processName == context.packageName + ":schedule" }
        val pids = mutableSetOf<Int>()
        repeat(3) {
            val pid = withBoundScheduleProcess(context) {
                val before = requireNotNull(child()).pid
                assertTrue(before != android.os.Process.myPid())
                kotlinx.coroutines.coroutineScope {
                    repeat(4) { launch { WakeSchedules(context).clearResult(UUID.randomUUID().toString()) } }
                }
                assertEquals(before, child()?.pid)
                before
            }
            assertTrue(pids.add(pid))
            withTimeout(4000L) { while (child() != null) kotlinx.coroutines.delay(10L) }
        }
        assertEquals(3, pids.size)
    }

    @Test
    fun deviceDeletionRemovesPlanAndAlarmFromScheduleProcess() = runBlocking {
        val db = WakeConfigDataStore(context)
        val api = WakeSchedules(context)
        val id = UUID.randomUUID().toString()
        val cfg = WakeConfig(id = id, name = "delete", macAddress = "02:00:00:00:00:01")
        val at = Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1) }
        val plan = WakePlan(at.get(Calendar.HOUR_OF_DAY), at.get(Calendar.MINUTE), RepeatRule.DAILY)
        try {
            db.addDevice(cfg)
            api.setEnabled(true)
            assertNotNull(api.save(id, plan))
            assertNotNull(api.schedule(id).first())
            db.deleteDevice(id)
            withTimeout(10_000L) { api.schedule(id).first { it == null } }
            assertFalse(ScheduleAlarms(context).hasFireToken(id))
        } finally {
            db.deleteDevice(id)
        }
    }

    @Test
    fun concurrentDeviceAndScheduleUpdatesRemainConsistent() = runBlocking {
        val db = WakeConfigDataStore(context)
        val api = WakeSchedules(context)
        val id = UUID.randomUUID().toString()
        val cfg = WakeConfig(id = id, name = "concurrent", macAddress = "02:00:00:00:00:03")
        val at = Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1) }
        val plan = WakePlan(at.get(Calendar.HOUR_OF_DAY), at.get(Calendar.MINUTE), RepeatRule.DAILY)
        try {
            db.addDevice(cfg)
            api.setEnabled(true)
            kotlinx.coroutines.coroutineScope {
                repeat(5) { index ->
                    launch { db.saveConfig(cfg.copy(name = "name-$index")) }
                    launch { assertEquals(Registration.REGISTERED, api.save(id, plan)) }
                }
            }
            assertTrue(db.config.first().name.startsWith("name-"))
            assertNotNull(api.schedule(id).first()?.plan)
            assertNotNull(api.schedule(id).first()?.nextAt)
        } finally {
            api.setEnabled(false)
            db.deleteDevice(id)
        }
    }

    @Test
    fun corruptRecordIsIsolatedToItsOwnDevice() = runBlocking {
        val schedule = WakeScheduleDataStore(context)
        val db = WakeConfigDataStore(context)
        val goodId = UUID.randomUUID().toString()
        val badId = UUID.randomUUID().toString()
        val goodCfg = WakeConfig(id = goodId, name = "good", macAddress = "02:00:00:00:00:0a")
        val badCfg = WakeConfig(id = badId, name = "bad", macAddress = "02:00:00:00:00:0b")
        val marker = java.io.File(context.filesDir, "datastore/schedule_store_migrated_v1")
        try {
            marker.writeText("1")
            db.addDevice(goodCfg)
            db.addDevice(badCfg)
            schedule.store.edit {
                it[scheduleEnabledKey] = true
                it[planKey(goodId)] = ScheduleRecord(
                    WakePlan(8, 0, RepeatRule.DAILY),
                    nextAt = System.currentTimeMillis() + 3_600_000L
                ).encode()
                it[planKey(badId)] = "{not-json"
            }
            WakeSchedules(context, localWrites = true).recover(0, false, 0)
            assertNull(schedule.store.data.first().record(badId))
            assertEquals("{not-json", schedule.store.data.first()[planKey(badId)])
            assertNotNull(schedule.store.data.first().record(goodId))
        } finally {
            schedule.store.edit { it.clear() }
            db.deleteDevice(goodId)
            db.deleteDevice(badId)
            marker.delete()
        }
    }

    @Test
    fun startupRecoveryOnlyRequestedForMigrationOrDurableWork() = runBlocking {
        val schedule = WakeScheduleDataStore(context)
        val id = UUID.randomUUID().toString()
        val marker = java.io.File(context.filesDir, "datastore/schedule_store_migrated_v1")
        try {
            marker.writeText("1")
            schedule.store.edit {
                it.clear()
                it[WakeScheduleDataStore.MIGRATED_KEY] = true
                it[scheduleEnabledKey] = true
            }
            assertFalse(WakeSchedules(context).startupRecoveryNeeded())

            val future = ScheduleRecord(
                WakePlan(8, 0, RepeatRule.DAILY),
                nextAt = System.currentTimeMillis() + 3_600_000L
            )
            schedule.store.edit { it[planKey(id)] = future.encode() }
            ScheduleAlarms(context).enableReceiver(false)
            assertTrue(WakeSchedules(context).startupRecoveryNeeded())
            ScheduleAlarms(context).enableReceiver(true)
            assertFalse(WakeSchedules(context).startupRecoveryNeeded())
            schedule.store.edit { it[modeUpdatePendingKey] = true }
            assertTrue(WakeSchedules(context).startupRecoveryNeeded())
            ScheduleControlClient.recover(context)
            assertTrue(schedule.store.data.first()[modeUpdatePendingKey] != true)

            val due = future.copy(nextAt = System.currentTimeMillis() - 1_000L)
            schedule.store.edit { it[planKey(id)] = due.encode() }
            assertTrue(WakeSchedules(context).startupRecoveryNeeded())

            schedule.store.edit { it[planKey(id)] = future.copy(plan = future.plan.copy(enabled = false)).encode() }
            assertFalse(WakeSchedules(context).startupRecoveryNeeded())
        } finally {
            schedule.store.edit { it.clear() }
            marker.delete()
        }
    }

    @Test
    fun rpcBindFailureIsReportedAsFailureNotSuccess() {
        val wrapper = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun bindService(
                service: android.content.Intent,
                conn: android.content.ServiceConnection,
                flags: Int
            ): Boolean = false
        }
        val error = try {
            runBlocking {
                ScheduleControlClient.save(wrapper, "device", WakePlan(8, 0, RepeatRule.DAILY), false)
            }
            null
        } catch (error: Throwable) {
            error
        }
        assertTrue(error is ScheduleControlClient.ScheduleCommandFailure)
    }

    @Test
    fun disconnectAfterSendIsUnknownAndReleasesExitGate() = runBlocking {
        var unbinds = 0
        var deliveries = 0
        val wrapper = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun bindService(service: android.content.Intent, conn: android.content.ServiceConnection, flags: Int): Boolean {
                val peer = android.os.Messenger(android.os.Handler(android.os.Looper.getMainLooper()) {
                    deliveries++
                    conn.onServiceDisconnected(null)
                    true
                })
                conn.onServiceConnected(null, peer.binder)
                return true
            }
            override fun unbindService(conn: android.content.ServiceConnection) { unbinds++ }
        }
        val failure = runCatching { ScheduleControlClient.recover(wrapper) }.exceptionOrNull()
        assertTrue(failure is ScheduleControlClient.ScheduleCommandUnknown)
        assertEquals(1, deliveries)
        assertEquals(1, unbinds)
        withTimeout(2000L) { ScheduleExitGate.whenIdle {} }
    }

    @Test
    fun cancelledBindUnbindsAndReleasesExitGate() = runBlocking {
        val bound = kotlinx.coroutines.CompletableDeferred<Unit>()
        var unbound = false
        val wrapper = object : android.content.ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun bindService(service: android.content.Intent, conn: android.content.ServiceConnection, flags: Int): Boolean {
                bound.complete(Unit)
                return true
            }
            override fun unbindService(conn: android.content.ServiceConnection) { unbound = true }
        }
        var cancelled = false
        val rpc = launch {
            try { ScheduleControlClient.recover(wrapper) }
            catch (e: kotlinx.coroutines.CancellationException) { cancelled = true; throw e }
        }
        bound.await()
        var exited = false
        val exit = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            ScheduleExitGate.whenIdle { exited = true }
        }
        assertFalse(exited)
        rpc.cancel()
        rpc.join()
        withTimeout(2000L) { exit.join() }
        assertTrue(cancelled && unbound && exited)
    }

    @Test
    fun clearResultNeverClearsARunningOccurrence() = runBlocking {
        val schedule = WakeScheduleDataStore(context)
        val id = UUID.randomUUID().toString()
        val running = ScheduleRecord(
            WakePlan(8, 0, RepeatRule.DAILY),
            nextAt = System.currentTimeMillis() + 3_600_000L,
            last = ScheduleResult(System.currentTimeMillis() - 1_000L, 0, RunStatus.RUNNING)
        )
        try {
            schedule.store.edit { it[planKey(id)] = running.encode() }
            WakeSchedules(context).clearResult(id)
            assertEquals(RunStatus.RUNNING, schedule.store.data.first().record(id)?.last?.status)
        } finally {
            schedule.store.edit { it.remove(planKey(id)) }
        }
    }

    @Test
    fun clearResultIsWrittenByScheduleProcess() = runBlocking {
        val schedule = WakeScheduleDataStore(context)
        val id = UUID.randomUUID().toString()
        val record = ScheduleRecord(
            WakePlan(8, 0, RepeatRule.DAILY),
            nextAt = System.currentTimeMillis() + 3_600_000L,
            last = ScheduleResult(System.currentTimeMillis() - 60_000L, System.currentTimeMillis(), RunStatus.SENT)
        )
        try {
            schedule.store.edit { it[planKey(id)] = record.encode() }
            WakeSchedules(context).clearResult(id)
            assertNull(schedule.store.data.first().record(id)?.last)
        } finally {
            schedule.store.edit { it.remove(planKey(id)) }
        }
    }

    @Test
    fun credentialAndPrivateKeyStoresRoundTrip() {
        val id = UUID.randomUUID().toString()
        val password = SshCredentialStore(context)
        val keys = SshPrivateKeyStore(context)
        try {
            assertTrue(password.savePassword(id, "phase1-secret"))
            assertEquals("phase1-secret", password.getPassword(id))
            assertTrue(password.hasPassword(id))

            val uri = "file:///data/local/tmp/phase1-key"
            keys.savePrivateKeyUri(id, uri)
            assertEquals(uri, keys.getPrivateKeyUri(id))
        } finally {
            password.clearPassword(id)
            keys.clearPrivateKey(id)
        }
        assertFalse(password.hasPassword(id))
    }
}
