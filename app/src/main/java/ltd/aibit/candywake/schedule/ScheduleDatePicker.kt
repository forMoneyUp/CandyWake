package ltd.aibit.candywake.schedule

import android.content.Context
import android.text.format.DateFormat
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import ltd.aibit.candywake.R
import ltd.aibit.candywake.ui.WolDialogCenteredText
import ltd.aibit.candywake.ui.WolDialogTwoButtons
import java.text.DateFormatSymbols
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

private fun civilDay(date: Int) = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
    clear()
    set(date / 10000, date / 100 % 100 - 1, date % 100)
}

internal fun formatScheduleDate(context: Context, date: Int): String {
    val day = civilDay(date)
    return DateFormat.getMediumDateFormat(context).apply { timeZone = day.timeZone }.format(day.time)
}

@Composable
internal fun ScheduleDatePicker(dates: List<Int>, multiple: Boolean, onDismiss: () -> Unit, onConfirm: (List<Int>) -> Unit) {
    val context = LocalContext.current
    val locale = LocalResources.current.configuration.locales[0]
    val view = LocalView.current
    val today = localDate(System.currentTimeMillis())
    var selected by rememberSaveable { mutableStateOf(dates) }
    var month by rememberSaveable { mutableIntStateOf((dates.filter { it >= today }.minOrNull() ?: today) / 100) }
    val first = remember(month, locale) { civilDay(month * 100 + 1) }
    val start = Calendar.getInstance(locale).firstDayOfWeek
    val offset = (first.get(Calendar.DAY_OF_WEEK) - start + 7) % 7
    val count = first.getActualMaximum(Calendar.DAY_OF_MONTH)
    val weekdayNames = remember(locale) { DateFormatSymbols.getInstance(locale).shortWeekdays }
    fun move(by: Int) {
        val target = first.clone() as Calendar
        target.add(Calendar.MONTH, by)
        month = target.get(Calendar.YEAR) * 100 + target.get(Calendar.MONTH) + 1
    }
    AlertDialog(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface,
        title = { WolDialogCenteredText(stringResource(R.string.schedule_select_dates), style = MaterialTheme.typography.headlineSmall) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { move(-1) }, enabled = month > today / 100) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.schedule_previous_month))
                    }
                    val monthName = SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "yMMMM"), locale)
                        .apply { timeZone = first.timeZone }.format(first.time)
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { Text(monthName) }
                    IconButton(onClick = { move(1) }, enabled = month < 999912) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(R.string.schedule_next_month))
                    }
                }
                Row {
                    repeat(7) { i ->
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Text(weekdayNames[(start - 1 + i) % 7 + 1], style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                repeat((offset + count + 6) / 7) { week ->
                    Row {
                        repeat(7) { col ->
                            val day = week * 7 + col - offset + 1
                            if (day !in 1..count) Spacer(Modifier.weight(1f)) else {
                                val date = month * 100 + day
                                val checked = date in selected
                                val label = formatScheduleDate(context, date)
                                Surface(modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                                    .semantics { contentDescription = label }
                                    .toggleable(checked, enabled = date >= today, role = Role.Checkbox) {
                                        if (date >= localDate(System.currentTimeMillis())) {
                                            selected = when {
                                                !multiple -> listOf(date)
                                                checked -> selected - date
                                                else -> selected + date
                                            }
                                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                        }
                                    }, shape = MaterialTheme.shapes.small,
                                    color = if (checked) MaterialTheme.colorScheme.primaryContainer else Color.Transparent) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(day.toString(), color = if (date < today) MaterialTheme.colorScheme.outline
                                            else MaterialTheme.colorScheme.onSurface)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }, confirmButton = {
            WolDialogTwoButtons(onDismiss, { onConfirm(selected.sorted()) },
                stringResource(R.string.cancel), stringResource(R.string.confirm))
        })
}
