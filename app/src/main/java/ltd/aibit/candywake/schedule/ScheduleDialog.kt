package ltd.aibit.candywake.schedule

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ltd.aibit.candywake.ssh.OpenWrtSshClient
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import ltd.aibit.candywake.InteractionTask
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Help
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.launch
import ltd.aibit.candywake.R
import ltd.aibit.candywake.ssh.SshFailureReason
import ltd.aibit.candywake.model.WakeConfig
import ltd.aibit.candywake.ui.WolDialogCenteredText
import ltd.aibit.candywake.ui.WolDialogTwoButtons
import ltd.aibit.candywake.ui.WolDropdownArrow
import ltd.aibit.candywake.ui.WolSwitch
import ltd.aibit.candywake.ui.WolSwitchRow
import java.io.IOException
import java.text.DateFormatSymbols
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.TimeZone

@Composable
internal fun exactPermissionState(api: WakeSchedules): Boolean {
    val owner = LocalLifecycleOwner.current
    var granted by remember(api) { mutableStateOf(api.exactPermissionGranted()) }
    DisposableEffect(owner, api) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) granted = api.exactPermissionGranted()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return granted
}

@Composable
private fun AlarmPermissionNotice(message: Int = R.string.schedule_permission) {
    val context = LocalContext.current
    var unavailable by remember { mutableStateOf(false) }
    Text(stringResource(if (unavailable) R.string.schedule_settings_failed else message),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    TextButton(onClick = {
        val intent = exactAlarmSettings(context)
        try {
            if (intent == null) unavailable = true else context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            unavailable = true
        } catch (_: SecurityException) {
            unavailable = true
        }
    }) { Text(stringResource(R.string.schedule_grant)) }
}

@Composable
internal fun ScheduleSettingRow(api: WakeSchedules, enabled: Boolean?, exactAllowed: Boolean, write: InteractionTask, message: (String) -> Unit) {
    val resources = LocalResources.current
    WolSwitchRow(stringResource(R.string.schedule_title), stringResource(R.string.schedule_setting), enabled == true) { value ->
        if (enabled != null && !write.running) {
            write.launch {
                try {
                    val results = api.setEnabled(value)
                    if (Registration.SYSTEM_REJECTED in results.values) message(resources.getString(R.string.schedule_restore_failed))
                } catch (error: IOException) {
                    message(resources.getString(error.feedback))
                }
            }
        }
    }
    if (enabled == true && !exactAllowed) Column(Modifier.padding(horizontal = 16.dp)) { AlarmPermissionNotice() }
}

/** A click owns its transaction across recreation. A null result requests the existing pre-save guide. */
internal class ScheduleDraftWrite(val deviceId: String, private val api: WakeSchedules, private val scope: CoroutineScope) {
    var submission by mutableStateOf<Deferred<Registration?>?>(null)
        private set
    fun submit(plan: WakePlan, confirmed: Boolean) {
        if (submission != null) return
        ScheduleExitGate.begin()
        submission = scope.async {
            if (plan.enabled && !confirmed && !api.autostartGuideRead()) null
            else api.save(deviceId, plan, confirmedAutostart = confirmed)
        }.also { it.invokeOnCompletion { ScheduleExitGate.end() } }
    }
    fun consumed() { submission = null }
}

@Composable
internal fun ScheduleDialog(device: WakeConfig, api: WakeSchedules, write: ScheduleDraftWrite, exactAllowed: Boolean,
                           onClose: () -> Unit, onMessage: (String) -> Unit) {
    var snapshot by remember(api, device.id) { mutableStateOf<Triple<DeviceSchedule?, Boolean, Boolean>?>(null) }
    var loadFailed by remember(api, device.id) { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(api, device.id, owner) {
        try {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                api.editorSnapshot(device.id).collect {
                    snapshot = it
                    loadFailed = false
                }
            }
        } catch (_: IOException) {
            loadFailed = true
        }
    }
    if (loadFailed) {
        AlertDialog(onDismissRequest = onClose, containerColor = MaterialTheme.colorScheme.surface,
            title = { ScheduleTitle() },
            text = { Text(stringResource(R.string.schedule_load_failed), color = MaterialTheme.colorScheme.error) },
            confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val (stored, systemMode, systemPromptRead) = snapshot ?: return
    ScheduleEditor(device, stored, api, write, exactAllowed, onClose, onMessage, systemMode, systemPromptRead)
}

@Composable
private fun ScheduleTitle() = WolDialogCenteredText(stringResource(R.string.schedule_title),
    style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)

private val IOException.feedback get() = if (this is ScheduleControlClient.ScheduleCommandUnknown)
    R.string.schedule_write_unknown else R.string.schedule_write_failed

private enum class GuideMode { HELP, CONFIRM }
private enum class SchedulePicker { DATE, TIME }

private val RepeatRule.label: Int get() = when (this) {
    RepeatRule.ONCE -> R.string.schedule_once
    RepeatRule.DATES -> R.string.schedule_dates
    RepeatRule.DAILY -> R.string.schedule_daily
    RepeatRule.WEEKDAYS -> R.string.schedule_workdays
    RepeatRule.CUSTOM -> R.string.schedule_custom
}

@Composable
private fun ScheduleEditor(device: WakeConfig, stored: DeviceSchedule?, api: WakeSchedules, write: ScheduleDraftWrite, exactAllowed: Boolean,
                           onClose: () -> Unit, onMessage: (String) -> Unit, systemMode: Boolean, systemPromptRead: Boolean) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val initial = stored?.plan
    val fallback = remember { Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, 1) } }
    // Only the draft is saveable. A fresh Flow emission may update status without overwriting edits.
    var enabled by rememberSaveable { mutableStateOf(initial?.enabled ?: false) }
    var hour by rememberSaveable { mutableIntStateOf(initial?.hour ?: fallback.get(Calendar.HOUR_OF_DAY)) }
    var minute by rememberSaveable { mutableIntStateOf(initial?.minute ?: fallback.get(Calendar.MINUTE)) }
    var dates by rememberSaveable { mutableStateOf(initial?.takeIf { it.repeat.usesDates }?.dates?.sorted()
        ?: listOf(localDate(System.currentTimeMillis()))) }
    var rule by rememberSaveable { mutableStateOf(initial?.repeat ?: RepeatRule.ONCE) }
    var days by rememberSaveable { mutableStateOf(initial?.weekdays.orEmpty().sorted()) }
    var picker by rememberSaveable { mutableStateOf<SchedulePicker?>(null) }
    var menu by remember { mutableStateOf(false) }
    val submission = write.submission
    val saving = submission != null
    var showSystemAlarmPrompt by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var error by remember { mutableIntStateOf(0) }
    var savedWithoutPermission by rememberSaveable { mutableStateOf(false) }
    val customEmpty = rule == RepeatRule.CUSTOM && days.isEmpty()
    var guide by rememberSaveable { mutableStateOf<GuideMode?>(null) }
    var waitingForExact by rememberSaveable { mutableStateOf(false) }
    val draft = remember(enabled, hour, minute, rule, dates, days) {
        if (customEmpty || (enabled && rule.usesDates && dates.isEmpty())) null else
            WakePlan(hour, minute, rule, if (rule.usesDates) dates.toSet() else emptySet(),
                if (rule == RepeatRule.CUSTOM) days.toSet() else emptySet(), enabled)
    }
    val invalidDates = enabled && rule.usesDates && draft?.nextAfter(System.currentTimeMillis()) == null
    // Format a wall-clock choice independently of any DST gap on today's date.
    val utc = remember { TimeZone.getTimeZone("UTC") }
    val timeOfDay = GregorianCalendar(utc).apply { clear(); set(2000, 0, 1, hour, minute) }.time
    val selectedTime = DateFormat.getTimeFormat(context).apply { timeZone = utc }.format(timeOfDay)
    val clearError = { error = 0; savedWithoutPermission = false; waitingForExact = false }

    fun applySystemMode(value: Boolean, noMore: Boolean) {
        showSystemAlarmPrompt = false
        scope.launch {
            try {
                if (!api.setSystemAlarmMode(value, noMore)) {
                    onMessage(resources.getString(R.string.schedule_registration_failed))
                }
            } catch (error: IOException) {
                onMessage(resources.getString(error.feedback))
            }
        }
    }

    fun onSystemModeChanged(value: Boolean) {
        if (saving) return
        if (value && !systemPromptRead) {
            showSystemAlarmPrompt = true
        } else {
            applySystemMode(value, false)
        }
    }

    fun submit(confirmed: Boolean) {
        if (saving || draft == null) return
        guide = null
        if (enabled && rule.usesDates && draft.nextAfter(System.currentTimeMillis()) == null) {
            error = R.string.schedule_future
            return
        }
        write.submit(draft, confirmed)
    }
    LaunchedEffect(submission) {
        if (submission != null) {
            try {
                val result = submission.await()
                if (result == null) {
                    if (api.exactPermissionGranted()) guide = GuideMode.CONFIRM else waitingForExact = true
                    write.consumed()
                    return@LaunchedEffect
                }
                val feedback = when (result) {
                    Registration.REGISTERED -> R.string.schedule_registered
                    Registration.INACTIVE -> R.string.schedule_saved
                    Registration.DEVICE_MISSING -> R.string.schedule_save_failed
                    Registration.EXPIRED, Registration.NEEDS_EXACT_PERMISSION, Registration.SYSTEM_REJECTED ->
                        R.string.schedule_registration_failed
                }
                when (result) {
                    Registration.REGISTERED, Registration.INACTIVE -> onClose()
                    Registration.NEEDS_EXACT_PERMISSION -> { savedWithoutPermission = true; error = 0 }
                    Registration.EXPIRED -> error = R.string.schedule_expired
                    Registration.DEVICE_MISSING -> error = R.string.tile_devices_missing
                    Registration.SYSTEM_REJECTED -> error = R.string.schedule_rejected
                }
                onMessage(resources.getString(feedback))
            } catch (failure: IOException) {
                error = failure.feedback
                onMessage(resources.getString(if (failure is ScheduleControlClient.ScheduleCommandUnknown) error else R.string.schedule_save_failed))
            }
            write.consumed()
        }
    }

    LaunchedEffect(exactAllowed, waitingForExact) {
        if (exactAllowed && waitingForExact && api.exactPermissionGranted()) {
            waitingForExact = false
            guide = GuideMode.CONFIRM
        }
    }
    if (showSystemAlarmPrompt) {
        AlertDialog(
            onDismissRequest = { showSystemAlarmPrompt = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { WolDialogCenteredText(stringResource(R.string.schedule_system_alarm_prompt_title)) },
            text = { WolDialogCenteredText(stringResource(R.string.schedule_system_alarm_prompt_message)) },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    TextButton(onClick = { applySystemMode(value = true, noMore = false) }) {
                        Text(stringResource(R.string.schedule_system_alarm_confirm))
                    }
                    TextButton(onClick = { applySystemMode(value = true, noMore = true) }) {
                        Text(stringResource(R.string.schedule_system_alarm_confirm_no_more))
                    }
                }
            }
        )
        return
    }
    if (guide != null) {
        AutostartGuide(onDismiss = { guide = null }, onSave = if (guide == GuideMode.CONFIRM) ({ submit(true) }) else null)
        return
    }
    if (picker == SchedulePicker.DATE) {
        ScheduleDatePicker(dates, multiple = rule == RepeatRule.DATES, onDismiss = { picker = null }, onConfirm = { dates = it; clearError(); picker = null })
        return
    }
    AlertDialog(onDismissRequest = { if (!saving) onClose() }, containerColor = MaterialTheme.colorScheme.surface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant, title = { ScheduleTitle() },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(device.name.ifBlank { stringResource(R.string.device_unnamed) }, style = MaterialTheme.typography.titleMedium)
                Text(device.macAddress, style = MaterialTheme.typography.bodySmall)
                if (device.wolMode == WakeConfig.WOL_MODE_SSH) {
                    val missing by produceState(false, device) {
                        value = withContext(Dispatchers.IO) {
                            try { OpenWrtSshClient(context).untrusted(device).isNotEmpty() }
                            catch (error: Exception) {
                                ltd.aibit.candywake.util.rethrowCancellation(error)
                                true
                            }
                        }
                    }
                    if (missing) Text(stringResource(R.string.verify_before_schedule),
                        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val planLabel = stringResource(R.string.schedule_plan_enabled)
                    Text(planLabel, Modifier.weight(1f))
                    WolSwitch(planLabel, enabled, { enabled = it; clearError() }, enabled = !saving)
                }
                Row(
                    Modifier.fillMaxWidth()
                        .clickable(enabled = !saving) { onSystemModeChanged(!systemMode) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = systemMode,
                        onCheckedChange = { onSystemModeChanged(it) },
                        enabled = !saving
                    )
                    Column(Modifier.padding(start = 4.dp)) {
                        Text(stringResource(R.string.schedule_system_alarm_mode))
                        Text(
                            stringResource(R.string.schedule_system_alarm_mode_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                SettingChoice(R.string.schedule_time, selectedTime, !saving) { picker = SchedulePicker.TIME }
                Box {
                    SettingChoice(R.string.schedule_repeat, stringResource(rule.label), !saving, arrow = menu) { menu = true }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        RepeatRule.entries.forEach { option ->
                            DropdownMenuItem(text = { Text(stringResource(option.label)) }, onClick = {
                                if (option == RepeatRule.ONCE && rule != option) {
                                    val today = localDate(System.currentTimeMillis())
                                    dates = listOf(dates.firstOrNull { it >= today } ?: today)
                                }
                                rule = option
                                menu = false
                                clearError()
                            })
                        }
                    }
                }
                if (rule.usesDates) {
                    val selection = when (dates.size) {
                        0 -> stringResource(R.string.schedule_no_dates)
                        1 -> formatScheduleDate(context, dates.single())
                        else -> stringResource(R.string.schedule_date_count, dates.size)
                    }
                    SettingChoice(R.string.schedule_date, selection, !saving) { picker = SchedulePicker.DATE }
                    if (invalidDates) Text(stringResource(R.string.schedule_future), color = MaterialTheme.colorScheme.error)
                }
                if (rule == RepeatRule.CUSTOM) {
                    val labels = DateFormatSymbols.getInstance(resources.configuration.locales[0]).shortWeekdays
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (day in 1..7) {
                            FilterChip(selected = day in days, enabled = !saving,
                                onClick = { days = if (day in days) days - day else days + day; clearError() },
                                label = { Text(labels[day % 7 + 1]) })
                        }
                    }
                    if (customEmpty) Text(stringResource(R.string.schedule_select_days), color = MaterialTheme.colorScheme.error)
                }
                HorizontalDivider()
                Text(stringResource(R.string.schedule_next), style = MaterialTheme.typography.labelMedium)
                Text(stored?.nextAt?.takeIf { exactAllowed }?.let { displayInstant(context, it) }
                    ?: stringResource(R.string.schedule_none))
                Text(stringResource(R.string.schedule_last), style = MaterialTheme.typography.labelMedium)
                val last = stored?.last
                Text(last?.let { resultText(context, it) } ?: stringResource(R.string.schedule_never),
                    color = if (last?.status in setOf(RunStatus.FAILED, RunStatus.TIMED_OUT, RunStatus.UNKNOWN))
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if (!exactAllowed) AlarmPermissionNotice(if (savedWithoutPermission) R.string.schedule_saved_permission else R.string.schedule_permission)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.schedule_autostart_note), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    IconButton(onClick = { guide = GuideMode.HELP }, enabled = !saving) {
                        Icon(Icons.AutoMirrored.Outlined.Help, stringResource(R.string.schedule_autostart))
                    }
                }
                if (error != 0 && !(invalidDates && error == R.string.schedule_future)) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            WolDialogTwoButtons(onCancel = { if (!saving) onClose() }, cancelText = stringResource(R.string.cancel),
                confirmText = stringResource(R.string.schedule_save), confirmEnabled = !saving && draft != null && !invalidDates,
                onConfirm = { submit(false) })
        })

    val registry = androidx.compose.runtime.saveable.LocalSaveableStateRegistry.current
    val clockTheme = if (ltd.aibit.candywake.ui.theme.LocalNight.current) android.R.style.Theme_Material_Dialog_Alert
        else android.R.style.Theme_Material_Light_Dialog_Alert
    if (picker == SchedulePicker.TIME) DisposableEffect(context, registry) {
        val stateKey = "schedule/timePicker/" + device.id
        val dialog = TimePickerDialog(context, clockTheme, { _, h, m ->
            hour = h
            minute = m
            clearError()
        }, hour, minute, DateFormat.is24HourFormat(context))
        dialog.setOnDismissListener { picker = null }
        (registry?.consumeRestored(stateKey) as? android.os.Bundle)?.let(dialog::onRestoreInstanceState)
        dialog.show()
        val entry = registry?.registerProvider(stateKey, dialog::onSaveInstanceState)
        onDispose {
            entry?.unregister()
            dialog.setOnDismissListener(null)
            dialog.dismiss()
        }
    }
}

@Composable
private fun SettingChoice(label: Int, value: String, enabled: Boolean, arrow: Boolean? = null, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .heightIn(min = 60.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontSize = 17.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge, fontSize = 17.sp,
            color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
        if (arrow != null) WolDropdownArrow(arrow)
    }
}

private fun displayInstant(context: Context, millis: Long): String {
    val date = Date(millis)
    return context.getString(R.string.schedule_date_time,
        DateFormat.getMediumDateFormat(context).format(date), DateFormat.getTimeFormat(context).format(date))
}

private fun resultText(context: Context, result: ScheduleResult): String {
    val status = when (result.status) {
        RunStatus.RUNNING -> R.string.schedule_running
        RunStatus.SENT -> R.string.schedule_sent
        RunStatus.FAILED -> R.string.schedule_failed
        RunStatus.UNKNOWN -> R.string.schedule_unknown
        RunStatus.CANCELLED -> R.string.schedule_cancelled
        RunStatus.TIMED_OUT -> R.string.schedule_timed_out
        RunStatus.MISSED -> R.string.schedule_missed
    }
    val summary = context.getString(R.string.schedule_result_summary, displayInstant(context, result.occurrence), context.getString(status))
    val reason = when (result.reason) {
        ScheduleReason.NO_NETWORK -> R.string.schedule_no_network
        ScheduleReason.NO_LOCAL_NETWORK -> R.string.schedule_no_local_network
        ScheduleReason.CELLULAR -> R.string.schedule_cellular
        ScheduleReason.LOCAL_NETWORK_PERMISSION -> R.string.diag_grant_permission
        ScheduleReason.RECOVERY_MISSED -> R.string.schedule_missed_recovery
        ScheduleReason.LATE_DELIVERY -> R.string.schedule_missed_late
        ScheduleReason.INVALID_DELIVERY -> R.string.schedule_missed_invalid
        ScheduleReason.INTERRUPTED -> R.string.schedule_interrupted
        ScheduleReason.SERVICE_START, ScheduleReason.SERVICE_PERMISSION, ScheduleReason.FOREGROUND_DENIED -> R.string.schedule_service_denied
        ScheduleReason.SERVICE_HANDOFF_TIMEOUT -> R.string.schedule_handoff_timeout
        SshFailureReason.NO_EXIT_STATUS.name -> R.string.schedule_no_exit
        ScheduleReason.TIMEOUT -> if (result.status == RunStatus.TIMED_OUT) null else R.string.tile_wake_timeout
        SshFailureReason.UNAVAILABLE.name -> R.string.schedule_unavailable
        SshFailureReason.PERMISSION_DENIED.name -> R.string.schedule_denied
        SshFailureReason.INVALID_DATA.name -> R.string.schedule_invalid
        SshFailureReason.DECRYPTION_FAILED.name -> R.string.schedule_decrypt
        SshFailureReason.KEYSTORE_FAILURE.name -> R.string.schedule_keystore
        SshFailureReason.IO.name -> R.string.schedule_io
        SshFailureReason.VERIFICATION_FAILED.name -> R.string.schedule_verification
        SshFailureReason.FINGERPRINT_MISMATCH.name -> R.string.schedule_fingerprint
        SshFailureReason.UNKNOWN.name, "" -> null
        else -> return context.getString(R.string.schedule_result_detail, summary, result.reason)
    }
    return reason?.let { context.getString(R.string.schedule_result_detail, summary, context.getString(it)) } ?: summary
}
