package ltd.aibit.candywake.schedule

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

enum class RepeatRule { ONCE, DATES, DAILY, WEEKDAYS, CUSTOM;
    val usesDates get() = this == ONCE || this == DATES
}

/** Dates are YYYYMMDD in the device's local calendar. Custom weekdays use ISO Monday=1. */
data class WakePlan(
    val hour: Int,
    val minute: Int,
    val repeat: RepeatRule,
    val dates: Set<Int> = emptySet(),
    val weekdays: Set<Int> = emptySet(),
    val enabled: Boolean = true
) {
    init {
        require(hour in 0..23 && minute in 0..59)
        require(weekdays.all { it in 1..7 })
        if (repeat == RepeatRule.CUSTOM) require(weekdays.isNotEmpty())
        if (repeat.usesDates) {
            require(repeat != RepeatRule.ONCE || dates.size <= 1)
            require(!enabled || dates.isNotEmpty())
            require(dates.all { it in 10000101..99991231 && instant(it, 0, 0, utc) != null })
        }
    }

    /** Recovery consumes only selected dates already elapsed in the current time zone. */
    internal fun lastElapsedDate(now: Long, zone: TimeZone = TimeZone.getDefault()): Int? {
        val today = localDate(now, zone)
        return dates.filter { day -> day < today || (day == today && instant(day, hour, minute, zone)?.let { it <= now } == true) }.maxOrNull()
    }

    /** A missing wall-clock minute is skipped. In an overlap GregorianCalendar selects
     * the later occurrence. Only one occurrence is consumed per local date. */
    fun nextAfter(now: Long, zone: TimeZone = TimeZone.getDefault(), consumedDate: Int = 0): Long? {
        if (!enabled) return null
        if (repeat.usesDates) {
            val first = maxOf(localDate(now, zone), consumedDate + 1)
            return dates.asSequence().filter { it >= first }.sorted()
                .mapNotNull { instant(it, hour, minute, zone) }.firstOrNull { it > now }
        }
        val firstDay = maxOf(localDate(now, zone), consumedDate)
        // Iterate civil dates in UTC so a timezone transition cannot change the iterator.
        val day = GregorianCalendar(utc).apply { timeInMillis = requireNotNull(instant(firstDay, 0, 0, utc)) }
        repeat(16) { // Includes a whole extra week if a selected minute falls in a DST gap.
            val dayNumber = day.dateNumber()
            val weekday = (day.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1
            val selected = when (repeat) {
                RepeatRule.DAILY -> true
                RepeatRule.WEEKDAYS -> weekday <= 5
                RepeatRule.CUSTOM -> weekday in weekdays
                RepeatRule.ONCE, RepeatRule.DATES -> error("handled above")
            }
            if (selected && dayNumber > consumedDate) {
                instant(dayNumber, hour, minute, zone)?.takeIf { it > now }?.let { return it }
            }
            day.add(Calendar.DAY_OF_MONTH, 1)
        }
        return null
    }
}

// Only the editor calls this initializer. A finished plan stays disabled and
// the real schedule, including its last result, is untouched until Save.
internal fun WakePlan?.editorDates(now: Long, zone: TimeZone = TimeZone.getDefault()): List<Int> {
    if (this == null || !repeat.usesDates) return listOf(localDate(now, zone))
    if (repeat == RepeatRule.DATES) return dates.sorted()
    if (dates.isNotEmpty() && copy(enabled = true).nextAfter(now, zone) != null) return dates.toList()
    val nearest = WakePlan(hour, minute, RepeatRule.DAILY).nextAfter(now, zone)
    return listOf(localDate(nearest ?: now, zone))
}

private val utc = TimeZone.getTimeZone("UTC")
private fun Calendar.dateNumber() = get(Calendar.YEAR) * 10000 + (get(Calendar.MONTH) + 1) * 100 + get(Calendar.DAY_OF_MONTH)
internal fun localDate(instant: Long, zone: TimeZone = TimeZone.getDefault()) =
    GregorianCalendar(zone).apply { timeInMillis = instant }.dateNumber()

private fun instant(day: Int, hour: Int, minute: Int, zone: TimeZone): Long? {
    val calendar = GregorianCalendar(zone)
    calendar.clear()
    calendar.isLenient = false
    calendar.set(day / 10000, day / 100 % 100 - 1, day % 100, hour, minute)
    return try { calendar.timeInMillis } catch (_: IllegalArgumentException) { null }
}

internal const val DELIVERY_GRACE_MS = 5_000L

/** Stable reason codes shared by the executor and the result display. */
internal object ScheduleReason {
    const val TIMEOUT = "TIMEOUT"
    const val NO_NETWORK = "NO_NETWORK"
    const val NO_LOCAL_NETWORK = "NO_LOCAL_NETWORK"
    const val CELLULAR = "CELLULAR"
    const val LOCAL_NETWORK_PERMISSION = "LOCAL_NETWORK_PERMISSION"
    const val RECOVERY_MISSED = "RECOVERY_MISSED"
    const val LATE_DELIVERY = "LATE_DELIVERY"
    const val INVALID_DELIVERY = "INVALID_DELIVERY"
    const val INTERRUPTED = "INTERRUPTED"
    const val SERVICE_START = "SERVICE_START"
    const val SERVICE_PERMISSION = "SERVICE_PERMISSION"
    const val FOREGROUND_DENIED = "FOREGROUND_DENIED"
    const val DEVICE_MISSING = "DEVICE_MISSING"
    const val SERVICE_HANDOFF_TIMEOUT = "SERVICE_HANDOFF_TIMEOUT"
}

enum class RunStatus { RUNNING, SENT, FAILED, UNKNOWN, CANCELLED, TIMED_OUT, MISSED }
data class ScheduleResult(val occurrence: Long, val finishedAt: Long, val status: RunStatus, val reason: String = "")
data class DeviceSchedule(val plan: WakePlan, val nextAt: Long?, val last: ScheduleResult?)
enum class Registration { REGISTERED, INACTIVE, NEEDS_EXACT_PERMISSION, EXPIRED, DEVICE_MISSING, SYSTEM_REJECTED }
