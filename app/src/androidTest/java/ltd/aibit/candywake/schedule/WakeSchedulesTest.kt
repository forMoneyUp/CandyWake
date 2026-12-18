package ltd.aibit.candywake.schedule

import android.app.PendingIntent
import android.os.Build
import androidx.datastore.preferences.core.edit
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import ltd.aibit.candywake.R
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ssh.OpenWrtSshClient
import ltd.aibit.candywake.wake.WakeAuthenticator
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.net.*
import java.util.Calendar

/** Runs on an isolated emulator, with UDP and SSH restricted to loopback. */
class WakeSchedulesTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val db by lazy { WakeConfigDataStore(context) }
    private val scheduleDb by lazy { WakeScheduleDataStore(context) }
    private val api by lazy { WakeSchedules(context, localWrites = true) }
    private val cfg = WakeConfig(macAddress = "02:00:00:00:00:01", useUnicast = true, unicastAddress = "127.0.0.1", routerHost = "127.0.0.1")
    private val other = cfg.copy(id = cfg.id + "-2")
    private val tomorrow = WakePlan(23, 59, RepeatRule.DAILY)
    private fun alarmExists(id: String) = ScheduleAlarms(context).hasFireToken(id)

    @Before fun setup() { runBlocking {
        require(Build.MODEL.contains("sdk", true) || Build.HARDWARE in setOf("ranchu", "goldfish"))
        api.setEnabled(false)
        require(!api.enabled.first() && !context.scheduleReceiverEnabled())
        assertEquals(cfg.id, db.addDevice(cfg))
    } }
    @After fun clean() { runBlocking {
        api.setEnabled(false)
        db.deleteDevice(cfg.id)
        db.deleteDevice(other.id)
    } }

    /** Seed only the fire timestamp, aligned to the current local minute. All following
     * claim, registration, authentication, execution and result code is production code. */
    private suspend fun due(): AlarmTicket {
        val c = Calendar.getInstance().apply { set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val plan = WakePlan(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), RepeatRule.DAILY)
        api.save(cfg.id, plan)
        var token = ""
        scheduleDb.store.edit { p ->
            val r = ScheduleRecord(plan, nextAt = c.timeInMillis)
            token = r.token
            p[planKey(cfg.id)] = r.encode()
        }
        return AlarmTicket(cfg.id, token, c.timeInMillis)
    }

    @Test fun staleComponentOverrideWithDisabledSwitchIsCleared() = runBlocking {
        ScheduleAlarms(context).enableReceiver(true)
        recoverSchedules(context)
        assertFalse(context.scheduleReceiverEnabled())
        assertFalse(api.enabled.first())
        assertFalse(alarmExists(cfg.id))
    }

    @Test fun crudTwoDevicesAndInvalidatedTickets() = runBlocking {
        assertNull(api.schedule(cfg.id).first())
        api.setEnabled(true)
        assertFalse(context.scheduleReceiverEnabled())
        api.setEnabled(false)
        assertEquals(Registration.INACTIVE, api.save(cfg.id, tomorrow))
        assertFalse(alarmExists(cfg.id))
        assertTrue(api.setEnabled(true)[cfg.id] == Registration.REGISTERED)
        db.addDevice(other)
        assertEquals(Registration.REGISTERED, api.save(other.id, tomorrow))
        assertTrue("cfg=${cfg.id} other=${other.id} cfgAlarm=${alarmExists(cfg.id)} otherAlarm=${alarmExists(other.id)}", alarmExists(cfg.id) && alarmExists(other.id))
        val stale = due()
        assertEquals(Registration.REGISTERED, api.save(cfg.id, tomorrow.copy(hour = 5)))
        assertFalse(api.admit(stale))
        val queued = due()
        assertTrue(api.admit(queued, receivedAt = queued.at))
        assertFalse(api.admit(queued, receivedAt = queued.at))
        api.setPlanEnabled(cfg.id, false)
        api.execute(queued)
        assertEquals(RunStatus.CANCELLED, api.schedule(cfg.id).first()?.last?.status)
        assertFalse(alarmExists(cfg.id))
        assertTrue(alarmExists(other.id))
        api.setEnabled(false)
        assertFalse(alarmExists(other.id))
        assertFalse(api.admit(stale))
        assertNotNull(api.schedule(other.id).first()?.plan)
        api.setEnabled(true)
        db.deleteDevice(other.id)
        assertFalse(alarmExists(other.id))
        assertNull(api.schedule(other.id).first())
        assertEquals(Registration.DEVICE_MISSING, api.save(other.id, tomorrow))
        api.delete(cfg.id)
        assertNull(api.schedule(cfg.id).first())
        assertFalse(context.scheduleReceiverEnabled())
    }

    @Test fun invalidationRacingAdmissionCannotDispatchTheOldTicket() = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { receiver ->
            db.saveConfig(cfg.copy(udpPort = receiver.localPort))
            val changes: List<suspend () -> Unit> = listOf(
                { api.setEnabled(false) },
                { api.setPlanEnabled(cfg.id, false) },
                { api.save(cfg.id, WakePlan(5, 47, RepeatRule.WEEKDAYS)) },
                { db.deleteDevice(cfg.id) }
            )
            for (invalidate in changes) {
                api.setEnabled(true)
                val ticket = due()
                coroutineScope {
                    val start = CompletableDeferred<Unit>()
                    launch(Dispatchers.IO) { start.await(); api.admit(ticket, receivedAt = ticket.at) }
                    launch(Dispatchers.IO) { start.await(); invalidate() }
                    start.complete(Unit)
                }
                api.execute(ticket)
                assertFalse(api.admit(ticket, receivedAt = ticket.at))
            }
            receiver.soTimeout = 200
            try {
                receiver.receive(DatagramPacket(ByteArray(128), 128))
                fail("Invalidated occurrence dispatched")
            } catch (_: SocketTimeoutException) { }
        }
    }

    @Test fun legacyDateAndConfirmedGuideSurviveRecoveryAcrossDevices() = runBlocking {
        scheduleDb.store.edit { p ->
            p.remove(autostartReadKey)
            p[planKey(cfg.id)] = """{"hour":6,"minute":15,"repeat":"ONCE","date":20990108,"days":[],"enabled":true,"token":"legacy","consumed":0}"""
        }
        val legacy = WakePlan(6, 15, RepeatRule.ONCE, setOf(20990108))
        try {
            assertEquals(legacy, api.schedule(cfg.id).first()?.plan)
            api.setEnabled(true)
            recoverSchedules(context)
            assertEquals(legacy.nextAfter(System.currentTimeMillis()), api.schedule(cfg.id).first()?.nextAt)
            assertEquals(Registration.DEVICE_MISSING, api.save(other.id, legacy, confirmedAutostart = true))
            assertFalse(api.autostartGuideRead())
            assertEquals(Registration.INACTIVE, api.save(cfg.id, legacy.copy(enabled = false), confirmedAutostart = true))
            assertFalse(api.autostartGuideRead())
            db.addDevice(other)
            assertEquals(Registration.REGISTERED, api.save(other.id, legacy, confirmedAutostart = true))
            assertTrue(WakeSchedules(context).autostartGuideRead())
            db.deleteDevice(other.id)
            assertTrue(api.autostartGuideRead())
        } finally { scheduleDb.store.edit { it.remove(autostartReadKey) } }
    }

    @Test fun previousArrayRecordsKeepMultiSelectEvenWithOneDate() = runBlocking {
        scheduleDb.store.edit { it[planKey(cfg.id)] = """{"hour":8,"minute":0,"repeat":"ONCE","dates":[20990108],"days":[],"enabled":true,"token":"old","consumed":0}""" }
        assertEquals(WakePlan(8, 0, RepeatRule.DATES, setOf(20990108)), api.schedule(cfg.id).first()?.plan)
    }

    @Test fun selectedDatesConsumeOneOccurrenceAndRecoverOnlyTheNext() = runBlocking {
        api.setEnabled(true)
        val minute = Calendar.getInstance().apply { set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val now = minute.timeInMillis
        val today = localDate(now)
        val future = localDate((minute.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, 12) }.timeInMillis)
        val dates = WakePlan(minute.get(Calendar.HOUR_OF_DAY), minute.get(Calendar.MINUTE), RepeatRule.DATES, setOf(today, future))
        suspend fun seed(plan: WakePlan): AlarmTicket {
            val record = ScheduleRecord(plan, nextAt = now)
            scheduleDb.store.edit { it[planKey(cfg.id)] = record.encode() }
            return AlarmTicket(cfg.id, record.token, now)
        }
        val delayed = (minute.clone() as Calendar).apply { add(Calendar.MINUTE, -2) }
        val stalePlan = dates.copy(hour = delayed.get(Calendar.HOUR_OF_DAY), minute = delayed.get(Calendar.MINUTE),
            dates = setOf(localDate(delayed.timeInMillis), future))
        val stale = ScheduleRecord(stalePlan, nextAt = delayed.timeInMillis)
        scheduleDb.store.edit { it[planKey(cfg.id)] = stale.encode() }
        assertFalse(api.admit(AlarmTicket(cfg.id, stale.token, delayed.timeInMillis)))
        assertEquals(RunStatus.MISSED, api.schedule(cfg.id).first()?.last?.status)
        assertEquals(stalePlan.nextAfter(now), api.schedule(cfg.id).first()?.nextAt)
        val first = seed(dates)
        assertTrue(api.admit(first, receivedAt = first.at))
        assertFalse(api.admit(first, receivedAt = first.at))
        api.reject(first, ScheduleReason.SERVICE_START)
        val next = requireNotNull(dates.nextAfter(now))
        assertEquals(next, api.schedule(cfg.id).first()?.nextAt)
        recoverSchedules(context)
        assertTrue(alarmExists(cfg.id))
        assertEquals(next, api.schedule(cfg.id).first()?.nextAt)
        val missed = seed(dates)
        recoverSchedules(context)
        val restored = requireNotNull(api.schedule(cfg.id).first())
        assertEquals(next, restored.nextAt)
        assertEquals(RunStatus.MISSED, restored.last?.status)
        assertFalse(api.admit(missed))
        val last = seed(dates.copy(dates = setOf(today)))
        assertTrue(api.admit(last, receivedAt = last.at))
        api.reject(last, ScheduleReason.SERVICE_START)
        val done = requireNotNull(api.schedule(cfg.id).first())
        assertFalse(done.plan.enabled)
        assertNull(done.nextAt)
        assertFalse(alarmExists(cfg.id))
        recoverSchedules(context)
        assertFalse(api.admit(last, receivedAt = last.at))
    }

    private suspend fun seedDate(rule: RepeatRule, at: Calendar, more: Set<Int> = emptySet()): AlarmTicket {
        val instant = at.timeInMillis
        val plan = WakePlan(at.get(Calendar.HOUR_OF_DAY), at.get(Calendar.MINUTE), rule, more + localDate(instant))
        val record = ScheduleRecord(plan, nextAt = instant)
        scheduleDb.store.edit { it[planKey(cfg.id)] = record.encode() }
        return AlarmTicket(cfg.id, record.token, instant)
    }

    @Test fun overdueOnceIsPreservedByStartupButRejectedAsLate() = runBlocking {
        api.setEnabled(true)
        val yesterday = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_MONTH, -1)
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 58)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        for (startupFirst in listOf(true, false)) {
            val ticket = seedDate(RepeatRule.ONCE, yesterday)
            if (startupFirst) {
                recoverSchedules(context, applicationStart = true)
                assertEquals(ticket.at, api.schedule(cfg.id).first()?.nextAt)
            }
            // A startup-preserved occurrence is still subject to the 60s late-delivery guard.
            assertFalse(api.admit(ticket))
            assertEquals(RunStatus.MISSED, api.schedule(cfg.id).first()?.last?.status)
            assertFalse(api.admit(ticket))
            assertFalse(requireNotNull(api.schedule(cfg.id).first()).plan.enabled)
        }
    }

    @Test fun startupCheckRetiresOnlyObservedOrphansAndSystemRestoreSkipsMissedWork() = runBlocking {
        api.setEnabled(true)
        val minute = Calendar.getInstance().apply { add(Calendar.MINUTE, -2); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val ticket = seedDate(RepeatRule.ONCE, minute)
        recoverSchedules(context, applicationStart = true)
        recoverSchedules(context, attempt = 1, applicationStart = true, observedThrough = ticket.at - 1)
        assertNull(api.schedule(cfg.id).first()?.last)
        val check = android.content.Intent(context, ScheduleReceiver::class.java)
            .setAction("ltd.aibit.candywake.schedule.STARTUP_CHECK")
        val operation = requireNotNull(PendingIntent.getBroadcast(context, 0, check,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE))
        operation.send()
        val expired = withTimeout(8000L) { api.schedule(cfg.id).first { it?.last?.status == RunStatus.MISSED } }!!
        assertEquals(ScheduleReason.RECOVERY_MISSED, expired.last?.reason)
        assertFalse(expired.plan.enabled)
        assertFalse(api.admit(ticket))

        val previous = seedDate(RepeatRule.ONCE, minute)
        recoverSchedules(context, applicationStart = true)
        recoverSchedules(context)
        assertEquals(RunStatus.MISSED, api.schedule(cfg.id).first()?.last?.status)
        assertFalse(api.admit(previous))
    }

    @android.annotation.SuppressLint("ScheduleExactAlarm") // This fixture requires the emulator's exact-alarm grant.
    @Test fun lateSystemDeliveryAfterStartupCheckIsRejected() = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
            api.setEnabled(true)
            assertTrue(db.saveConfig(cfg.copy(udpPort = udp.localPort)))
            val minute = Calendar.getInstance().apply { add(Calendar.MINUTE, -2); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
            val ticket = seedDate(RepeatRule.ONCE, minute)
            ScheduleAlarms(context).enableReceiver(true)
            val delivery = PendingIntent.getBroadcast(context, 0, ticket.intent(context),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // Separate the simulated system delivery time from the occurrence in its payload.
            val manager = context.getSystemService(android.app.AlarmManager::class.java)
            manager.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 4_000L, delivery)
            recoverSchedules(context, applicationStart = true)
            recoverSchedules(context, attempt = 1, applicationStart = true, observedThrough = ticket.at)
            val done = withTimeout(25_000L) {
                api.schedule(cfg.id).first { it?.last?.status == RunStatus.MISSED }
            }!!
            assertEquals(ScheduleReason.LATE_DELIVERY, done.last?.reason)
            assertFalse(done.plan.enabled)
            assertFalse(api.admit(ticket))
            val packet = DatagramPacket(ByteArray(128), 128)
            udp.soTimeout = 300
            assertThrows(SocketTimeoutException::class.java) { udp.receive(packet) }
        }
        Unit
    }
    @android.annotation.SuppressLint("ScheduleExactAlarm")
    @Test fun orphanFireTokenDoesNotBlockRecovery() = runBlocking {
        api.setEnabled(true)

        val minute = Calendar.getInstance().apply {
            add(Calendar.MINUTE, -2)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        val ticket = seedDate(RepeatRule.ONCE, minute)
        ScheduleAlarms(context).enableReceiver(true)

        val delivery = PendingIntent.getBroadcast(
            context, 0, ticket.intent(context),
            PendingIntent.FLAG_IMMUTABLE or
                    PendingIntent.FLAG_UPDATE_CURRENT
        )

        val manager = context.getSystemService(
            android.app.AlarmManager::class.java
        )

        try {
            manager.setExactAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 600_000L,
                delivery
            )

            // 仅取消闹钟，保留 PendingIntent
            manager.cancel(delivery)

            assertTrue(alarmExists(cfg.id))

            // 模拟冷启动及后续恢复检查
            recoverSchedules(context, applicationStart = true)

            // 有界重试：token 只保留到最后一次检查；仍存在则按孤儿登记回收。
            for (attempt in 1..MAX_RECOVERY_RETRIES) {
                recoverSchedules(context, attempt = attempt, applicationStart = true, observedThrough = ticket.at)
            }

            val result = requireNotNull(
                api.schedule(cfg.id).first()
            )

            assertEquals(RunStatus.MISSED, result.last?.status)
            assertFalse(result.plan.enabled)
            assertNull(result.nextAt)
        } finally {
            manager.cancel(delivery)
            delivery.cancel()
        }
    }
    @Test fun selectedDatesUseCallbackArrivalTimeAndKeepNextRegistration() = runBlocking {
        api.setEnabled(true)
        val minute = Calendar.getInstance().apply { add(Calendar.MINUTE, -3); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val future = (minute.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, 2) }
        for (arrivalDelay in listOf(4_999L, 5_000L)) {
            val ticket = seedDate(RepeatRule.DATES, minute, setOf(localDate(future.timeInMillis)))
            recoverSchedules(context, applicationStart = true)
            assertEquals(arrivalDelay < 5_000L, api.admit(ticket, receivedAt = ticket.at + arrivalDelay))
            val schedule = requireNotNull(api.schedule(cfg.id).first())
            assertEquals(future.timeInMillis, schedule.nextAt)
            assertTrue(alarmExists(cfg.id))
            if (arrivalDelay < 5_000L) {
                assertEquals(RunStatus.RUNNING, schedule.last?.status)
                api.reject(ticket, ScheduleReason.SERVICE_START)
            } else {
                assertEquals(ScheduleReason.LATE_DELIVERY, schedule.last?.reason)
            }
            assertFalse(api.admit(ticket))
        }
    }

    @Test fun recoverySkipsMissedWorkAndNeverReplaysAnInterruptedClaim() = runBlocking {
        api.setEnabled(true)
        val ahead = due()
        scheduleDb.store.edit { p ->
            val r = requireNotNull(p.record(cfg.id))
            p[planKey(cfg.id)] = r.copy(nextAt = ahead.at - 86_400_000L).encode()
        }
        assertFalse(api.admit(ahead))
        assertTrue(requireNotNull(api.schedule(cfg.id).first()?.nextAt) > ahead.at)
        val missed = due()
        recoverSchedules(context)
        val resumed = requireNotNull(api.schedule(cfg.id).first())
        assertEquals(RunStatus.MISSED, resumed.last?.status)
        assertTrue(requireNotNull(resumed.nextAt) > System.currentTimeMillis())
        assertFalse(api.admit(missed))
        val ticket = due()
        scheduleDb.store.edit { p ->
            val r = requireNotNull(p.record(cfg.id))
            p[planKey(cfg.id)] = r.copy(consumedDate = localDate(ticket.at), nextAt = null,
                last = ScheduleResult(ticket.at, 0, RunStatus.RUNNING)).encode()
        }
        recoverSchedules(context)
        assertEquals(RunStatus.UNKNOWN, api.schedule(cfg.id).first()?.last?.status)
        assertFalse(api.admit(ticket))
    }

    @Test fun recoveryPreservesUncertainClaimButReportsIndependentMiss() = runBlocking {
        api.setEnabled(true)
        val ticket = due()
        val earlier = ticket.at - 86_400_000L
        for (at in listOf(ticket.at, earlier)) {
            scheduleDb.store.edit { p ->
                val r = requireNotNull(p.record(cfg.id))
                p[planKey(cfg.id)] = r.copy(consumedDate = localDate(at), nextAt = ticket.at,
                    last = ScheduleResult(at, 0, RunStatus.RUNNING)).encode()
            }
            recoverSchedules(context)
            val last = requireNotNull(api.schedule(cfg.id).first()?.last)
            assertEquals(if (at == ticket.at) RunStatus.UNKNOWN else RunStatus.MISSED, last.status)
            assertEquals(ticket.at, last.occurrence)
            assertFalse(api.admit(ticket))
        }
    }

    @Test fun exactAlarmReachesServiceAndUsesLatestUnselectedDevice() = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
            api.setEnabled(true)
            val remote = WakeSchedules(context)
            val c = Calendar.getInstance().apply { add(Calendar.MINUTE, if (get(Calendar.SECOND) >= 48) 2 else 1) }
            val once = WakePlan(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), RepeatRule.ONCE, setOf(localDate(c.timeInMillis)))
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val (child, ticket) = withBoundScheduleProcess(context) {
                assertEquals(Registration.REGISTERED, remote.save(cfg.id, once))
                db.addDevice(other.copy(udpPort = udp.localPort, macAddress = "02:00:00:00:00:cd"))
                assertEquals(Registration.REGISTERED, remote.save(other.id, once))
                assertEquals(api.schedule(cfg.id).first()?.nextAt, api.schedule(other.id).first()?.nextAt)
                val rec = requireNotNull(scheduleDb.store.data.first().record(cfg.id))
                val ticket = AlarmTicket(cfg.id, rec.token, requireNotNull(rec.nextAt))
                assertTrue(db.saveConfig(cfg.copy(udpPort = udp.localPort, macAddress = "02:00:00:00:00:ab")))
                db.setDeviceSelected(cfg.id, false)
                val child = am.runningAppProcesses.single { it.processName == context.packageName + ":schedule" }
                assertTrue(child.pid != android.os.Process.myPid())
                child to ticket
            }
            // The app must now exit on its own after the last client unbinds.
            withTimeout(4_000L) {
                while (am.runningAppProcesses.any { it.pid == child.pid }) delay(20L)
            }
            val done = withTimeout(85_000L) { api.schedule(cfg.id).first { it?.last != null && it.last.status != RunStatus.RUNNING } }!!
            assertEquals(done.last?.reason, RunStatus.SENT, done.last?.status)
            udp.soTimeout = 3000
            val bytes = ByteArray(128)
            val packet = DatagramPacket(bytes, bytes.size)
            val received = mutableSetOf<Int>()
            repeat(2) {
                udp.receive(packet)
                assertEquals(102, packet.length)
                received.add(bytes[11].toInt() and 0xff)
            }
            assertEquals(setOf(0xab, 0xcd), received)
            val otherDone = withTimeout(8000L) { api.schedule(other.id).first { it?.last?.status == RunStatus.SENT } }!!
            assertFalse(otherDone.plan.enabled)
            assertNull(otherDone.nextAt)
            assertFalse(alarmExists(other.id))
            assertFalse(done.plan.enabled)
            assertNull(done.nextAt)
            assertFalse(alarmExists(cfg.id))
            assertFalse(api.admit(ticket))
            assertFalse(cfg.id in db.lastSelectedIds.first())
            withTimeout(4000L) {
                while (am.runningAppProcesses.any { it.processName == context.packageName + ":schedule" }) delay(20L)
            }
        }
    }

    @Test fun registeredDateSendsOnePacketAndKeepsTheNextDateArmed() = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { udp ->
            api.setEnabled(true)
            db.saveConfig(cfg.copy(udpPort = udp.localPort))
            val first = Calendar.getInstance().apply {
                add(Calendar.MINUTE, if (get(Calendar.SECOND) >= 56) 2 else 1)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val later = (first.clone() as Calendar).apply { add(Calendar.MONTH, 1) }
            val plan = WakePlan(first.get(Calendar.HOUR_OF_DAY), first.get(Calendar.MINUTE), RepeatRule.DATES,
                setOf(localDate(first.timeInMillis), localDate(later.timeInMillis)))
            assertEquals(Registration.REGISTERED, api.save(cfg.id, plan))
            assertEquals(first.timeInMillis, api.schedule(cfg.id).first()?.nextAt)
            val done = withTimeout(85_000L) { api.schedule(cfg.id).first { it?.last?.status == RunStatus.SENT } }!!
            assertEquals(plan, done.plan)
            assertEquals(later.timeInMillis, done.nextAt)
            udp.soTimeout = 3000
            val packet = DatagramPacket(ByteArray(128), 128)
            udp.receive(packet)
            assertEquals(102, packet.length)
            recoverSchedules(context)
            assertEquals(done, api.schedule(cfg.id).first())
            assertTrue(alarmExists(cfg.id))
        }
    }

    @Test fun exactAlarmStartsUnattendedSshService() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val ssh = cfg.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshUsername = "unknown",
            sshPort = requireNotNull(args.getString("sshTestPort")).toInt())
        val auth = WakeAuthenticator(context)
        val hosts = File(context.filesDir, "known_hosts")
        val previous = if (hosts.exists()) hosts.readBytes() else null
        try {
            assertTrue(auth.savePassword(cfg.id, "batch3-test-only"))
            assertNull(OpenWrtSshClient(context).acceptAndSaveHostKey(ssh, "batch3-test-only",
                expectedFingerprint = requireNotNull(args.getString("sshTestFingerprint"))))
            db.saveConfig(ssh)
            api.setEnabled(true)
            val c = Calendar.getInstance().apply { add(Calendar.MINUTE, if (get(Calendar.SECOND) >= 56) 2 else 1) }
            assertEquals(Registration.REGISTERED, api.save(cfg.id, WakePlan(c.get(Calendar.HOUR_OF_DAY),
                c.get(Calendar.MINUTE), RepeatRule.ONCE, setOf(localDate(c.timeInMillis)))))
            val done = withTimeout(85_000L) { api.schedule(cfg.id).first { it?.last != null && it.last.status != RunStatus.RUNNING } }!!
            assertEquals("NO_EXIT_STATUS", done.last?.reason)
            assertEquals(RunStatus.UNKNOWN, done.last?.status)
            assertFalse(done.plan.enabled)
            assertFalse(alarmExists(cfg.id))
        } finally {
            auth.clearPassword(cfg.id)
            if (previous == null) hosts.delete() else hosts.writeBytes(previous)
        }
    }

    @Test fun sshUnattendedUsesSavedTrustAndDistinguishesUnknown() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val port = requireNotNull(args.getString("sshTestPort")).toInt()
        val fingerprint = requireNotNull(args.getString("sshTestFingerprint"))
        val ssh = cfg.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshPort = port, sshUsername = "normal")
        val auth = WakeAuthenticator(context)
        val hosts = File(context.filesDir, "known_hosts")
        val previous = if (hosts.exists()) hosts.readBytes() else null
        suspend fun check(target: WakeConfig): ScheduleResult {
            assertTrue(db.saveConfig(target))
            val ticket = due()
            assertTrue(api.admit(ticket, receivedAt = ticket.at))
            api.execute(ticket)
            assertFalse(api.admit(ticket, receivedAt = ticket.at))
            return requireNotNull(api.schedule(cfg.id).first()?.last)
        }
        try {
            api.setEnabled(true)
            assertEquals(context.getString(R.string.ssh_password_empty), check(ssh).reason)
            assertEquals(context.getString(R.string.ssh_key_empty), check(ssh.copy(sshAuthMethod = WakeConfig.SSH_AUTH_KEY)).reason)
            assertTrue(auth.savePassword(cfg.id, "batch3-test-only"))
            assertEquals(context.getString(R.string.ssh_host_key_unverified), check(ssh).reason)
            assertNull(OpenWrtSshClient(context).acceptAndSaveHostKey(ssh, "batch3-test-only", expectedFingerprint = fingerprint))
            assertEquals(RunStatus.SENT, check(ssh).status)
            val multi = ssh.copy(routerHost = "fe80::1%cwMissing", alternateHosts = listOf(ssh.routerHost))
            assertEquals(RunStatus.SENT, check(multi).status)
            assertEquals(RunStatus.UNKNOWN, check(multi.copy(sshUsername = "unknown")).status)
            auth.forgetEndpoint(ssh.id)
            val unknown = check(ssh.copy(sshUsername = "unknown"))
            assertEquals(RunStatus.UNKNOWN, unknown.status)
            assertEquals("NO_EXIT_STATUS", unknown.reason)
            assertEquals("TIMEOUT", check(ssh.copy(sshUsername = "hold")).reason)
            assertTrue(auth.savePassword(cfg.id, "wrong-test-password"))
            assertEquals(context.getString(R.string.ssh_password_auth_failed), check(ssh).reason)
        } finally {
            auth.clearPassword(cfg.id)
            if (previous == null) hosts.delete() else hosts.writeBytes(previous)
        }
    }

    @Test fun cancellationAfterFirstPacketKeepsUnknownAndStopsFurtherDispatch() = runBlocking {
        val original = db.wakeOptimizationEnabled.first()
        try {
            db.setWakeOptimizationEnabled(true)
            api.setEnabled(true)
            DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { receiver ->
                receiver.soTimeout = 3000
                db.saveConfig(cfg.copy(udpPort = receiver.localPort))
                val ticket = due()
                assertTrue(api.admit(ticket, receivedAt = ticket.at))
                val task = launch(Dispatchers.IO) { api.execute(ticket) }
                receiver.receive(DatagramPacket(ByteArray(128), 128))
                api.setPlanEnabled(cfg.id, false)
                task.join()
                assertEquals(RunStatus.UNKNOWN, api.schedule(cfg.id).first()?.last?.status)
                assertFalse(api.admit(ticket, receivedAt = ticket.at))
                receiver.soTimeout = 250
                try {
                    receiver.receive(DatagramPacket(ByteArray(128), 128))
                    fail("Cancelled optimization sent another packet")
                } catch (_: SocketTimeoutException) { }
            }
        } finally { db.setWakeOptimizationEnabled(original) }
    }

    @Test fun permissionStateAndBoundedRetryReflectSystemRegistration() = runBlocking {
        api.setEnabled(true)
        val registration = api.save(cfg.id, tomorrow)
        if (api.exactPermissionGranted()) {
            assertEquals(Registration.REGISTERED, registration)
            assertTrue(alarmExists(cfg.id))
        } else {
            assertEquals(Registration.NEEDS_EXACT_PERMISSION, registration)
            assertNull(api.schedule(cfg.id).first()?.nextAt)
            assertFalse(alarmExists(cfg.id))
            assertNotNull(exactAlarmSettings(context))
        }
        if (api.exactPermissionGranted() && !ltd.aibit.candywake.wake.WakeExecutor(context).hasLocalNetworkPermission()) {
            val ticket = due()
            assertTrue(api.admit(ticket, receivedAt = ticket.at))
            api.execute(ticket)
            val last = requireNotNull(api.schedule(cfg.id).first()?.last)
            assertEquals(RunStatus.FAILED, last.status)
            assertEquals("LOCAL_NETWORK_PERMISSION", last.reason)
        }
        fun retryExists() = PendingIntent.getBroadcast(context, 0,
            android.content.Intent(context, ScheduleReceiver::class.java).setAction("ltd.aibit.candywake.schedule.RESTORE"),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) != null
        for (attempt in 0..2) {
            api.retryUnreadableSwitch(attempt)
            assertTrue(retryExists())
            ScheduleAlarms(context).cancelRetry()
        }
        api.retryUnreadableSwitch(3)
        assertFalse(retryExists())
        api.retryUnreadableSwitch(0)
        api.setEnabled(false)
        assertFalse(retryExists())
        api.retryUnreadableSwitch(0)
        assertFalse(retryExists())
    }

    @Test fun executionDeadlineClosesBlockedPrivateKeyRead() = runBlocking {
        val keys = ltd.aibit.candywake.security.SshPrivateKeyStore(context)
        val pipe = android.os.ParcelFileDescriptor.createPipe()
        try {
            val key = android.net.Uri.fromFile(File("/proc/self/fd/" + pipe[0].fd))
            keys.savePrivateKeyUri(cfg.id, key.toString())
            api.setEnabled(true)
            db.saveConfig(cfg.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshAuthMethod = WakeConfig.SSH_AUTH_KEY))
            val ticket = due()
            assertTrue(api.admit(ticket, receivedAt = ticket.at))
            // Keep the writer open and silent until after the real engine deadline.
            withTimeout(38_000L) { api.execute(ticket) }
            val last = requireNotNull(api.schedule(cfg.id).first()?.last)
            assertEquals(RunStatus.TIMED_OUT, last.status)
            assertEquals("TIMEOUT", last.reason)
            assertFalse(api.admit(ticket, receivedAt = ticket.at))
        } finally {
            pipe.forEach { it.close() }
            keys.clearPrivateKey(cfg.id)
        }
    }

    @Test fun exitWaitsForDeliveredSshAlarmThroughCleanup() = runBlocking {
        api.setEnabled(true)
        val auth = WakeAuthenticator(context)
        assertTrue(auth.savePassword(cfg.id, "test-only"))
        val idle = CompletableDeferred<Boolean>()
        val idleReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                idle.complete(true)
            }
        }
        androidx.core.content.ContextCompat.registerReceiver(
            context,
            idleReceiver,
            android.content.IntentFilter(ltd.aibit.candywake.debug.ScheduleExitProbeReceiver.ACTION_IDLE),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 85000
                db.saveConfig(cfg.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshPort = server.localPort))
                val next = Calendar.getInstance().apply { add(Calendar.MINUTE, if (get(Calendar.SECOND) >= 56) 2 else 1) }
                val plan = WakePlan(next.get(Calendar.HOUR_OF_DAY), next.get(Calendar.MINUTE), RepeatRule.DAILY)
                assertEquals(Registration.REGISTERED, api.save(cfg.id, plan))
                server.accept().use {
                    context.sendBroadcast(
                        android.content.Intent(context, ltd.aibit.candywake.debug.ScheduleExitProbeReceiver::class.java)
                            .setAction(ltd.aibit.candywake.debug.ScheduleExitProbeReceiver.ACTION_START)
                    )
                    assertFalse(idle.isCompleted)
                }
                assertTrue(withTimeout(35_000) { idle.await() })
                val finished = requireNotNull(withTimeout(35_000) { api.schedule(cfg.id).first { it?.last != null } })
                assertEquals(RunStatus.FAILED, finished.last?.status)
                assertNotNull(finished.nextAt)
                assertTrue(alarmExists(cfg.id))
            }
        } finally {
            context.unregisterReceiver(idleReceiver)
            auth.clearPassword(cfg.id)
        }
    }

    @Test fun connectionFailuresRetrySingleButVisitEachAlternateJustOnce() = runBlocking {
        api.setEnabled(true)
        val auth = WakeAuthenticator(context)
        assertTrue(auth.savePassword(cfg.id, "test-only"))
        suspend fun checkRound(multiple: Boolean) = coroutineScope {
            val first = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            val servers = mutableListOf(first)
            val counts = mutableListOf<Deferred<Int>>()
            try {
                if (multiple) servers += ServerSocket(first.localPort, 8, InetAddress.getByName("127.0.0.2"))
                for (server in servers) counts += async(Dispatchers.IO) {
                    var accepted = 0
                    try {
                        while (isActive) server.accept().use { accepted++ } // EOF before any SSH authentication.
                    } catch (closed: SocketException) {
                        if (!server.isClosed) throw closed
                    }
                    accepted
                }
                assertTrue(db.saveConfig(cfg.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshPort = first.localPort,
                    alternateHosts = if (multiple) listOf("127.0.0.2") else emptyList())))
                val ticket = due()
                assertTrue(api.admit(ticket, receivedAt = ticket.at))
                api.execute(ticket)
                assertEquals(RunStatus.FAILED, api.schedule(cfg.id).first()?.last?.status)
                assertFalse(api.admit(ticket, receivedAt = ticket.at))
            } finally {
                servers.forEach { it.close() }
            }
            assertEquals(if (multiple) listOf(1, 1) else listOf(3), counts.awaitAll())
        }
        try {
            checkRound(false)
            checkRound(true)
        } finally { auth.clearPassword(cfg.id) }
    }

    @Test fun disablingInHandshakeCancelsConnectionBeforeCommand() = runBlocking {
        api.setEnabled(true)
        val auth = WakeAuthenticator(context)
        assertTrue(auth.savePassword(cfg.id, "test-only"))
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 5000
                db.saveConfig(cfg.copy(wolMode = WakeConfig.WOL_MODE_SSH, sshPort = server.localPort))
                val ticket = due()
                assertTrue(api.admit(ticket, receivedAt = ticket.at))
                val task = launch(Dispatchers.IO) { api.execute(ticket) }
                server.accept().use { peer ->
                    api.setEnabled(false)
                    withTimeout(6000L) { task.join() }
                    peer.soTimeout = 4000
                    while (peer.getInputStream().read() != -1) { }
                }
                assertEquals(RunStatus.CANCELLED, api.schedule(cfg.id).first()?.last?.status)
                assertFalse(alarmExists(cfg.id))
            }
        } finally { auth.clearPassword(cfg.id) }
    }
}
