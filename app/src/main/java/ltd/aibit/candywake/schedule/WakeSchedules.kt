package ltd.aibit.candywake.schedule

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ltd.aibit.candywake.datastore.WakeConfigDataStore
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ssh.SshIssue
import ltd.aibit.candywake.ssh.SshPhase
import ltd.aibit.candywake.wake.WakeExecutor
import ltd.aibit.candywake.wake.sshIssueMessage
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

internal fun currentProcessName(): String = try {
    if (android.os.Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName()
    else java.io.File("/proc/self/cmdline").readText().trim('\u0000', '\n')
} catch (_: IOException) {
    ""
}

internal fun isScheduleProcess(): Boolean = currentProcessName().endsWith(":schedule")

/** Operations share the same process lock across UI, broadcasts and service instances.
 * Only the duration of an actual execution retains a job. No flow is collected internally. */
class WakeSchedules(context: Context, private val localWrites: Boolean = false) {
    private val app = context.applicationContext
    private val deviceDb = WakeConfigDataStore(app)
    private val scheduleDb = WakeScheduleDataStore(app)
    private val alarms by lazy { ScheduleAlarms(app) }
    private fun canWrite() = localWrites || isScheduleProcess()
    // A cold projection, only collected while the corresponding UI is active.
    private val snapshots by lazy {
        combine(scheduleDb.store.data, deviceDb.store.data) { schedule, legacy ->
            if (scheduleDb.isMigrated(app, schedule)) schedule else legacy
        }
    }
    val enabled by lazy { snapshots.map { it.schedulesEnabled }.distinctUntilChanged() }
    fun exactPermissionGranted() = alarms.allowed()

    /** Read-only UI snapshot: null hides shortcuts; an empty set shows blue icons. */
    internal val scheduledDeviceIds: Flow<Set<String>?> by lazy {
        snapshots.map { source ->
            if (!source.schedulesEnabled) null else {
                val now = System.currentTimeMillis()
                source.planIds().filterTo(linkedSetOf()) { id ->
                    val record = source.safeRecord(id)
                    record != null && record.plan.enabled && (record.nextAt ?: 0L) > now
                }
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO).catch { error ->
            if (error is IOException || error is org.json.JSONException || error is IllegalArgumentException) emit(null)
            else throw error
        }
    }

    /** True only when a migration or a durable occurrence actually needs the schedule process. */
    suspend fun startupRecoveryNeeded(): Boolean {
        val schedule = scheduleDb.store.data.first()
        if (!scheduleDb.isMigrated(app, schedule)) {
            return deviceDb.store.data.first().planIds().isNotEmpty()
        }
        if (!schedule.schedulesEnabled) return false
        if (schedule[modeUpdatePendingKey] == true) return true
        val now = System.currentTimeMillis()
        val ids = schedule.planIds()
        if (ids.isEmpty()) return false
        val recoveryEnabled = app.scheduleReceiverEnabled()
        return ids.any { id ->
            val record = schedule.safeRecord(id) ?: return@any false
            record.plan.enabled &&
                (!recoveryEnabled || record.nextAt == null || record.nextAt <= now || record.last?.status == RunStatus.RUNNING)
        }
    }

    private fun Preferences.deviceSchedule(id: String) = safeRecord(id)?.let {
        DeviceSchedule(it.plan, it.nextAt?.takeIf { schedulesEnabled && exactPermissionGranted() }, it.last)
    }

    fun schedule(id: String): Flow<DeviceSchedule?> = snapshots.map { it.deviceSchedule(id) }.distinctUntilChanged()

    // The editor needs one consistent snapshot, even when alarm mode and plans change together.
    internal fun editorSnapshot(id: String) = snapshots.map {
        Triple(it.deviceSchedule(id), it[systemAlarmModeKey] == true, it[systemAlarmPromptReadKey] == true)
    }.distinctUntilChanged()

    suspend fun setEnabled(value: Boolean): Map<String, Registration> {
        if (!canWrite()) return ScheduleControlClient.setEnabled(app, value)
        scheduleDb.ensureMigrated(app)
        return update {
            val registrations = mutableMapOf<String, Registration>()
            scheduleDb.store.edit { p ->
                if (!value && !p.schedulesEnabled) return@edit
                p[scheduleEnabledKey] = value
                alarms.cancelRetry()
                for (id in p.planIds()) {
                    val record = p.safeRecord(id)
                    if (record == null) {
                        alarms.cancel(id)
                        continue
                    }
                    if (!value) {
                        val stopped = stop(id, record)
                        alarms.cancel(id)
                        p[planKey(id)] = stopped.copy(token = java.util.UUID.randomUUID().toString(), nextAt = null).encode()
                    } else registrations[id] = reconcile(p, id, record)
                }
            }
            registrations
        }
    }

    val systemAlarmMode by lazy { snapshots.map { it[systemAlarmModeKey] == true }.distinctUntilChanged() }
    val systemAlarmPromptRead by lazy { snapshots.map { it[systemAlarmPromptReadKey] == true }.distinctUntilChanged() }

    suspend fun setSystemAlarmMode(enabled: Boolean, promptRead: Boolean): Boolean {
        if (!canWrite()) {
            return ScheduleControlClient.setSystemAlarmMode(app, enabled, promptRead)
        }
        scheduleDb.ensureMigrated(app)
        return update {
            var oldMode = false
            var changed = false
            scheduleDb.store.edit { p ->
                oldMode = p[systemAlarmModeKey] == true
                if (oldMode != enabled) {
                    changed = true
                    p[modeUpdatePendingKey] = true
                    p[systemAlarmModeKey] = enabled
                }
                if (promptRead && p[systemAlarmPromptReadKey] != true) {
                    p[systemAlarmPromptReadKey] = true
                }
            }
            if (!changed) return@update true
            var failed = false
            val ids = scheduleDb.store.data.first().planIds()
            for (id in ids) {
                alarms.cancel(id)
                scheduleDb.store.edit { p ->
                    val record = p.safeRecord(id)
                    if (record == null) return@edit
                    val result = arm(p, id, record)
                    if (result == Registration.NEEDS_EXACT_PERMISSION || result == Registration.SYSTEM_REJECTED) {
                        failed = true
                    }
                }
            }
            if (failed) {
                scheduleDb.store.edit { p -> p[systemAlarmModeKey] = oldMode }
                for (id in ids) {
                    alarms.cancel(id)
                    scheduleDb.store.edit { p ->
                        val record = p.safeRecord(id)
                        if (record != null) arm(p, id, record)
                    }
                }
            }
            scheduleDb.store.edit { it.remove(modeUpdatePendingKey) }
            !failed
        }
    }

    internal suspend fun autostartGuideRead(): Boolean {
        val schedule = scheduleDb.store.data.first()
        val source = if (scheduleDb.isMigrated(app, schedule)) schedule
        else deviceDb.store.data.first()
        return source[autostartReadKey] == true
    }

    suspend fun save(id: String, plan: WakePlan, confirmedAutostart: Boolean = false): Registration {
        if (!canWrite()) return ScheduleControlClient.save(app, id, plan, confirmedAutostart)
        scheduleDb.ensureMigrated(app)
        return change(id, confirmedAutostart) { plan }
    }
    suspend fun setPlanEnabled(id: String, enabled: Boolean): Registration {
        if (!canWrite()) return ScheduleControlClient.setPlanEnabled(app, id, enabled)
        scheduleDb.ensureMigrated(app)
        return change(id) { it?.copy(enabled = enabled) }
    }

    private suspend fun change(id: String, confirmedAutostart: Boolean = false, transform: (WakePlan?) -> WakePlan?): Registration = update(id) {
        var result = Registration.INACTIVE
        val devices = deviceDb.store.data.first()
        scheduleDb.store.edit { p ->
            if (deviceDb.deviceConfig(devices, id) == null) { result = Registration.DEVICE_MISSING; return@edit }
            val old = p.safeRecord(id)
            val plan = transform(old?.plan) ?: return@edit
            if (plan == old?.plan) {
                result = reconcile(p, id, old)
            } else {
                val stopped = old?.let { stop(id, it) }
                val preserveDate = old?.plan?.copy(enabled = plan.enabled) == plan ||
                    (old?.plan?.repeat?.usesDates == true && plan.repeat.usesDates &&
                        old.plan.hour == plan.hour && old.plan.minute == plan.minute)
                result = arm(p, id, ScheduleRecord(plan, last = stopped?.last,
                    consumedDate = if (preserveDate) old.consumedDate else 0))
            }
            if (confirmedAutostart && result == Registration.REGISTERED) p[autostartReadKey] = true
        }
        result
    }

    suspend fun delete(id: String) {
        if (!canWrite()) return ScheduleControlClient.delete(app, id)
        scheduleDb.ensureMigrated(app)
        update(id) {
            scheduleDb.store.edit { p ->
                p.safeRecord(id)?.let { stop(id, it) }
                p.remove(planKey(id))
                alarms.cancel(id)
            }
            Unit
        }
    }

    suspend fun clearResult(id: String) {
        if (!canWrite()) return ScheduleControlClient.clearResult(app, id)
        scheduleDb.ensureMigrated(app)
        lock.withLock {
            val current = scheduleDb.store.data.first().safeRecord(id) ?: return@withLock
            if (active[id] != null || starting[id] != null || current.last?.status == RunStatus.RUNNING) {
                return@withLock
            }
            scheduleDb.store.edit { p ->
                val record = p.safeRecord(id) ?: return@edit
                if (record.last?.status != RunStatus.RUNNING) {
                    p[planKey(id)] = record.copy(last = null).encode()
                }
            }
        }
    }

    // A saved edit outlives its UI. AlarmManager and DataStore cannot share a disk
    // transaction: repair OS registrations from durable state if the preference write fails.
    private suspend fun <T> update(id: String? = null, action: suspend () -> T): T = lock.withLock {
        withContext(NonCancellable) {
            try {
                val result = action()
                syncReceiver(scheduleDb.store.data.first())
                result
            } catch (failure: IOException) {
                try {
                    val durable = scheduleDb.store.data.first()
                    if (id != null && durable[planKey(id)] == null) alarms.cancel(id)
                    if (needsReceiver(durable)) {
                        alarms.enableReceiver(true)
                        alarms.retry(1)
                    } else {
                        durable.planIds().forEach { alarms.cancel(it) }
                        alarms.cancelRetry()
                        alarms.enableReceiver(false)
                    }
                } catch (_: IOException) {
                    if (app.scheduleReceiverEnabled()) alarms.retry(1)
                }
                throw failure
            }
        }
    }

    private fun needsReceiver(p: Preferences) =
        p.schedulesEnabled && p.planIds().any { p.safeRecord(it)?.plan?.enabled == true }

    private suspend fun syncReceiver(p: Preferences) {
        val needed = needsReceiver(p)
        if (!needed) alarms.cancelRetry()
        alarms.enableReceiver(needed)
    }

    internal suspend fun deviceDeleted(id: String) {
        if (!canWrite()) {
            ScheduleControlClient.deviceDeleted(app, id)
            return
        }
        scheduleDb.ensureMigrated(app)
        lock.withLock {
            val devices = deviceDb.store.data.first()
            val p = scheduleDb.store.data.first()
            val current = p.safeRecord(id)
            if (current != null && deviceDb.deviceConfig(devices, id) == null) {
                stop(id, current)
                scheduleDb.store.edit { target ->
                    target.safeRecord(id)?.let { stop(id, it) }
                    target.remove(planKey(id))
                }
                alarms.cancel(id)
            } else if (current == null && deviceDb.deviceConfig(devices, id) == null) {
                scheduleDb.store.edit { it.remove(planKey(id)) }
                alarms.cancel(id)
            }
            if (starting[id]?.token != current?.token) starting.remove(id)
            active[id]?.takeIf { it.ticket.token != current?.token }?.job?.cancel()
            syncReceiver(scheduleDb.store.data.first())
        }
    }

    private suspend fun arm(p: MutablePreferences, id: String, record: ScheduleRecord, now: Long = System.currentTimeMillis()): Registration {
        val on = p.schedulesEnabled && record.plan.enabled
        val next = if (on) record.plan.nextAfter(now, consumedDate = record.consumedDate) else null
        val result = when {
            !on -> Registration.INACTIVE
            next == null -> Registration.EXPIRED
            else -> {
                alarms.enableReceiver(true)
                alarms.register(AlarmTicket(id, record.token, next), p[systemAlarmModeKey] == true)
            }
        }
        if (result != Registration.REGISTERED) alarms.cancel(id)
        val expiredOnce = result == Registration.EXPIRED && record.plan.repeat.usesDates && record.last?.status != RunStatus.RUNNING
        p[planKey(id)] = record.copy(nextAt = next.takeIf { result == Registration.REGISTERED },
            plan = if (expiredOnce) record.plan.copy(enabled = false) else record.plan).encode()
        return result
    }

    private fun stop(id: String, record: ScheduleRecord): ScheduleRecord {
        val waiting = starting.remove(id)
        val running = active.remove(id)
        running?.job?.cancel()
        if (record.last?.status != RunStatus.RUNNING) return record
        val uncertain = running?.dispatchStarted ?: (waiting == null)
        return record.copy(last = record.last.copy(finishedAt = System.currentTimeMillis(),
            status = if (uncertain) RunStatus.UNKNOWN else RunStatus.CANCELLED))
    }

    private suspend fun reconcile(p: MutablePreferences, id: String, record: ScheduleRecord,
        now: Long = System.currentTimeMillis(), missedReason: String = ScheduleReason.RECOVERY_MISSED): Registration {
        var updated = record
        if (record.last?.status == RunStatus.RUNNING && active[id]?.ticket?.token != record.token && starting[id]?.token != record.token) {
            // Process death: the persisted claim prevents replay even if dispatch completed.
            updated = record.copy(last = record.last.copy(status = RunStatus.UNKNOWN, reason = ScheduleReason.INTERRUPTED,
                finishedAt = System.currentTimeMillis()))
        }
        val due = record.nextAt
        if (due != null && due <= now) {
            val consumed = if (record.plan.repeat.usesDates)
                maxOf(record.consumedDate, record.plan.lastElapsedDate(now) ?: 0) else record.consumedDate
            // A stale nextAt must not downgrade the *same* claimed occurrence to a miss.
            // A later, independent occurrence still replaces the previous result.
            val last = updated.last
            val result = if (last?.status == RunStatus.UNKNOWN && last.occurrence == due) last
                else ScheduleResult(due, now, RunStatus.MISSED, missedReason)
            updated = updated.copy(last = result, consumedDate = consumed)
        }
        return arm(p, id, updated, now)
    }

    internal suspend fun clearDisabledReceiver() = lock.withLock {
        if (!scheduleDb.store.data.first().schedulesEnabled) {
            alarms.cancelRetry()
            alarms.enableReceiver(false)
        }
    }

    internal suspend fun retryUnreadableSwitch(attempt: Int, applicationStart: Boolean = false, observedThrough: Long = 0L) = lock.withLock {
        // The component is explicitly enabled only for an opted-in installation.
        if (attempt < MAX_RECOVERY_RETRIES && app.scheduleReceiverEnabled()) alarms.retry(attempt + 1, applicationStart, observedThrough)
    }

    private fun ScheduleRecord.matchesOccurrence(at: Long, now: Long) =
        plan.nextAfter(at - 1, consumedDate = consumedDate) == at && plan.nextAfter(at)?.let { it <= now } != true

    internal suspend fun recover(attempt: Int, applicationStart: Boolean, observedThrough: Long) {
        scheduleDb.ensureMigrated(app)
        lock.withLock {
            var retryRegistration = false
            var verifyDue = false
            val now = System.currentTimeMillis()
            val devices = deviceDb.store.data.first()
            try {
                scheduleDb.store.edit { p ->
                    if (!p.schedulesEnabled) return@edit
                    for (id in p.planIds()) {
                        val record = p.safeRecord(id)
                        if (record == null) {
                            if (deviceDb.deviceConfig(devices, id) == null) p.remove(planKey(id))
                            alarms.cancel(id)
                            continue
                        }
                        if (deviceDb.deviceConfig(devices, id) == null) {
                            stop(id, record)
                            p.remove(planKey(id))
                            alarms.cancel(id)
                            continue
                        }
                        val due = record.nextAt
                        if (applicationStart && record.plan.enabled && due != null && due <= now && alarms.allowed() &&
                            record.matchesOccurrence(due, now)) {
                            // A startup read cannot distinguish late delivery from a lost alarm.
                            // Only a later check of this occurrence may retire an orphaned registration.
                            if (due > observedThrough) {
                                verifyDue = true
                                continue
                            }
                            if (ScheduleReceiver.isReceiving(AlarmTicket(id, record.token, due))) continue
                            // PendingIntent 存在不能证明闹钟还在；把判断推迟到有界重试的最后一次。
                            if (alarms.hasFireToken(id) && attempt < MAX_RECOVERY_RETRIES) {
                                verifyDue = true
                                continue
                            }
                        }
                        if (reconcile(p, id, record, now) == Registration.SYSTEM_REJECTED) {
                            retryRegistration = true
                        }
                    }
                    if (!verifyDue && !retryRegistration) p.remove(modeUpdatePendingKey)
                }
                syncReceiver(scheduleDb.store.data.first())
                if ((retryRegistration || verifyDue) && attempt < MAX_RECOVERY_RETRIES) {
                    alarms.retry(attempt + 1, applicationStart, now)
                } else if (!applicationStart) {
                    alarms.cancelRetry()
                }
            } catch (_: IOException) {
                if (attempt < MAX_RECOVERY_RETRIES && app.scheduleReceiverEnabled()) alarms.retry(attempt + 1, applicationStart, observedThrough)
            }
        }
    }

    /** Consume and pre-arm the next occurrence before handing off to a service. A process
     * death in the handoff cannot replay this occurrence or strand a repeating plan. */
    internal suspend fun admit(ticket: AlarmTicket, receivedAt: Long = System.currentTimeMillis()): Boolean {
        scheduleDb.ensureMigrated(app)
        val devices = deviceDb.store.data.first()
        ScheduleTrace.event("admit_wait") {
            "id=${ScheduleTrace.ticket(ticket.id)} at=${ticket.at} receivedAt=$receivedAt " +
                "ageMs=${receivedAt - ticket.at}"
        }
        return lock.withLock {
            ScheduleTrace.event("admit_lock") { "id=${ScheduleTrace.ticket(ticket.id)}" }
            var admitted = false
            var decision = "unknown"
            scheduleDb.store.edit { p ->
                if (!p.schedulesEnabled || ticket.id in active || ticket.id in starting) {
                    decision = "switch_or_active"
                    return@edit
                }
                val record = p.safeRecord(ticket.id)
                if (record == null) {
                    decision = "corrupt_record"
                    return@edit
                }
                val now = System.currentTimeMillis()
                ScheduleTrace.event("admit_record") {
                    "id=${ScheduleTrace.ticket(ticket.id)} nextAt=${record.nextAt ?: "-"} ticketAt=${ticket.at} " +
                        "now=$now planEnabled=${record.plan.enabled} tokenMatch=${record.token == ticket.token} " +
                        "hasDevice=${deviceDb.deviceConfig(devices, ticket.id) != null} " +
                        "active=${active.size} starting=${starting.size}"
                }
                if (!record.plan.enabled || record.token != ticket.token || ticket.at > now ||
                    deviceDb.deviceConfig(devices, ticket.id) == null) {
                    decision = "invalid_state"
                    return@edit
                }
                if (record.nextAt != ticket.at) {
                    // Process death can leave the next OS alarm ahead of the last durable claim.
                    // Repair the chain on its delivery without executing an unclaimed occurrence.
                    val durableAt = record.nextAt
                    if (durableAt != null && durableAt < ticket.at) {
                        reconcile(p, ticket.id, record)
                        syncReceiver(p)
                    }
                    decision = "next_mismatch"
                    return@edit
                }
                // 所有重复规则统一使用同一个迟到宽限：过期的系统广播不得在打开 App 后补发。
                val late = receivedAt - ticket.at >= DELIVERY_GRACE_MS
                if (!alarms.allowed() || late || !record.matchesOccurrence(ticket.at, now)) {
                    val reason = if (late) ScheduleReason.LATE_DELIVERY else ScheduleReason.INVALID_DELIVERY
                    decision = if (late) "late" else "invalid_delivery"
                    reconcile(p, ticket.id, record, now, reason)
                    syncReceiver(p)
                    return@edit
                }
                consume(p, ticket, ScheduleResult(ticket.at, 0, RunStatus.RUNNING))
                admitted = true
                decision = "admitted"
            }
            if (admitted) starting[ticket.id] = ticket
            ScheduleTrace.event("admit_result") {
                "id=${ScheduleTrace.ticket(ticket.id)} admitted=$admitted decision=$decision " +
                    "starting=${starting.size} active=${active.size}"
            }
            admitted
        }
    }

    internal suspend fun reject(ticket: AlarmTicket, reason: String) = lock.withLock {
        if (starting[ticket.id] != ticket) return@withLock
        starting.remove(ticket.id)
        scheduleDb.store.edit { p ->
            val record = p.safeRecord(ticket.id)
            if (record?.token == ticket.token && record.last?.occurrence == ticket.at)
                consume(p, ticket, ScheduleResult(ticket.at, System.currentTimeMillis(), RunStatus.FAILED, reason))
        }
    }

    private suspend fun consume(p: MutablePreferences, ticket: AlarmTicket, result: ScheduleResult) {
        val record = p.safeRecord(ticket.id) ?: return
        val consumed = if (result.status == RunStatus.RUNNING) localDate(ticket.at) else record.consumedDate
        arm(p, ticket.id, record.copy(last = result, consumedDate = consumed))
        if (record.plan.repeat.usesDates && result.status != RunStatus.RUNNING) syncReceiver(p)
    }

    internal suspend fun execute(ticket: AlarmTicket) {
        ScheduleTrace.event("execute_start") { "id=${ScheduleTrace.ticket(ticket.id)} at=${ticket.at}" }
        scheduleDb.ensureMigrated(app)
        val devices = deviceDb.committed.first()
        val run = Running(ticket, currentCoroutineContext().job)
        var config: WakeConfig? = null
        var status = RunStatus.CANCELLED
        var reason = ""
        try {
            lock.withLock {
                if (starting[ticket.id] != ticket) return
                starting.remove(ticket.id)
                val p = scheduleDb.store.data.first()
                val record = p.safeRecord(ticket.id)
                if (!p.schedulesEnabled || record?.plan?.enabled != true ||
                    record.token != ticket.token || record.last?.occurrence != ticket.at) return
                config = deviceDb.deviceConfig(devices, ticket.id)
                if (config != null) {
                    active[ticket.id] = run
                } else {
                    scheduleDb.store.edit { p ->
                        val record = p.safeRecord(ticket.id) ?: return@edit
                        if (record.token == ticket.token && record.last?.occurrence == ticket.at) {
                            p[planKey(ticket.id)] = record.copy(
                                plan = record.plan.copy(enabled = false),
                                nextAt = null,
                                last = ScheduleResult(ticket.at, System.currentTimeMillis(),
                                    RunStatus.FAILED, ScheduleReason.DEVICE_MISSING)
                            ).encode()
                        }
                    }
                    alarms.cancel(ticket.id)
                    syncReceiver(scheduleDb.store.data.first())
                    return
                }
            }
            val target = config ?: return
            val result = withTimeout(EXECUTION_LIMIT.milliseconds) {
                val executor = WakeExecutor(app, deviceDb)
                val beforeDispatch: suspend () -> Unit = {
                    lock.withLock {
                        val p = scheduleDb.store.data.first()
                        val current = p.safeRecord(ticket.id)
                        val currentDevices = deviceDb.store.data.first()
                        if (active[ticket.id] !== run || !p.schedulesEnabled ||
                            current?.plan?.enabled != true || current.token != ticket.token ||
                            deviceDb.deviceConfig(currentDevices, ticket.id) != target || !alarms.allowed()) {
                            throw CancellationException("Schedule changed before dispatch")
                        }
                        currentCoroutineContext().ensureActive()
                        run.dispatchStarted = true
                    }
                }
                var outcome: WakeExecutor.Result? = null
                var routeFailure: Pair<RunStatus, String>? = null
                for (attempt in 1..MAX_EXECUTION_ATTEMPTS) {
                    // Wi-Fi can come up late after unlock/Doze; resolve on every attempt,
                    // never reuse a stale Network object.
                    val route = resolveWakeRoute(app, target)
                    ScheduleTrace.event("execute_route") {
                        "id=${ScheduleTrace.ticket(ticket.id)} attempt=$attempt " +
                            "requirement=${route.requirement} hasNetwork=${route.network != null}"
                    }
                    val missingNetwork = if (route.network == null) {
                        when (route.requirement) {
                            WakeNetworkRequirement.LAN ->
                                RunStatus.FAILED to ScheduleReason.NO_LOCAL_NETWORK
                            WakeNetworkRequirement.INTERNET ->
                                RunStatus.FAILED to ScheduleReason.NO_NETWORK
                            else -> null
                        }
                    } else null
                    val handlesFallback = target.wolMode == WakeConfig.WOL_MODE_SSH && target.alternateHosts.isNotEmpty()
                    if (missingNetwork != null && !handlesFallback && attempt < MAX_EXECUTION_ATTEMPTS) {
                        ScheduleTrace.event("execute_retry") {
                            "id=${ScheduleTrace.ticket(ticket.id)} attempt=$attempt reason=network"
                        }
                        delay(RETRY_DELAY_MS.milliseconds)
                        continue
                    }
                    if (missingNetwork != null) {
                        routeFailure = missingNetwork
                        break
                    }
                    val current = executor.execute(target, route.network, beforeDispatch)
                    if (!handlesFallback && attempt < MAX_EXECUTION_ATTEMPTS && retryable(current, run.dispatchStarted)) {
                        ScheduleTrace.event("execute_retry") {
                            "id=${ScheduleTrace.ticket(ticket.id)} attempt=$attempt " +
                                "reason=${retryReason(current)}"
                        }
                        delay(RETRY_DELAY_MS.milliseconds)
                    } else {
                        outcome = current
                        break
                    }
                }
                val final = outcome
                if (final == null) {
                    routeFailure ?: (RunStatus.FAILED to ScheduleReason.NO_NETWORK)
                } else when (final) {
                    is WakeExecutor.Result.Success -> RunStatus.SENT to ""
                    is WakeExecutor.Result.NeedLocalNetworkPermission -> RunStatus.FAILED to ScheduleReason.LOCAL_NETWORK_PERMISSION
                    is WakeExecutor.Result.Failed -> RunStatus.FAILED to final.message
                    is WakeExecutor.Result.SshProblem -> when (val issue = final.issue) {
                        is SshIssue.CommandResultUnknown -> RunStatus.UNKNOWN to issue.reason.name
                        is SshIssue.ReadLimitExceeded -> (if (run.dispatchStarted) RunStatus.UNKNOWN else RunStatus.FAILED) to app.sshIssueMessage(issue)
                        is SshIssue.CommandFailed -> RunStatus.FAILED to app.sshIssueMessage(issue.copy(output = "", errorOutput = ""))
                        else -> RunStatus.FAILED to app.sshIssueMessage(final)
                    }
                }
            }
            status = result.first
            reason = result.second
            ScheduleTrace.event("execute_result") {
                "id=${ScheduleTrace.ticket(ticket.id)} status=$status reason=$reason " +
                    "dispatchStarted=${run.dispatchStarted}"
            }
        } catch (_: TimeoutCancellationException) {
            status = if (run.dispatchStarted) RunStatus.UNKNOWN else RunStatus.TIMED_OUT
            reason = ScheduleReason.TIMEOUT
            ScheduleTrace.event("execute_result") {
                "id=${ScheduleTrace.ticket(ticket.id)} status=$status reason=$reason"
            }
        } catch (e: CancellationException) {
            status = if (run.dispatchStarted) RunStatus.UNKNOWN else RunStatus.CANCELLED
            throw e
        } catch (e: Exception) {
            status = if (run.dispatchStarted) RunStatus.UNKNOWN else RunStatus.FAILED
            reason = e.javaClass.simpleName
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    if (active[ticket.id] === run) {
                        active.remove(ticket.id)
                        scheduleDb.store.edit { p ->
                            val record = p.safeRecord(ticket.id) ?: return@edit
                            if (record.token == ticket.token && record.last?.occurrence == ticket.at)
                                consume(p, ticket, ScheduleResult(ticket.at, System.currentTimeMillis(), status, reason))
                        }
                    }
                }
            }
        }
    }

    private fun retryable(result: WakeExecutor.Result, dispatchStarted: Boolean): Boolean {
        return !dispatchStarted && when (result) {
            is WakeExecutor.Result.Failed -> result.retryable
            is WakeExecutor.Result.SshProblem -> when (val issue = result.issue) {
                is SshIssue.ConnectionFailed -> issue.phase == SshPhase.CONNECT
                is SshIssue.Timeout -> issue.phase == SshPhase.CONNECT
                else -> false
            }
            else -> false
        }
    }

    private fun retryReason(result: WakeExecutor.Result): String = when (result) {
        is WakeExecutor.Result.Failed -> "transport"
        is WakeExecutor.Result.SshProblem -> result.issue.javaClass.simpleName
        else -> result.javaClass.simpleName
    }

    private class Running(val ticket: AlarmTicket, val job: Job, var dispatchStarted: Boolean = false)
    private companion object {
        val lock = Mutex()
        val starting = mutableMapOf<String, AlarmTicket>()
        val active = mutableMapOf<String, Running>()
        const val EXECUTION_LIMIT = 30_000L
        const val MAX_EXECUTION_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 100L
    }
}
