package ltd.aibit.candywake.schedule

import java.time.Instant
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class WakePlanTest {
    private fun at(value: String) = Instant.parse(value).toEpochMilli()
    private val utc = TimeZone.getTimeZone("UTC")

    @Test fun editorOnlyRefreshesExpiredOneShotWithoutEnablingOrTouchingHistory() {
        val old = WakePlan(8, 1, RepeatRule.ONCE, setOf(20261230), enabled = false)
        assertEquals(listOf(20261231), old.editorDates(at("2026-12-31T08:00:59Z"), utc))
        assertEquals(listOf(20270101), old.editorDates(at("2026-12-31T08:01:00Z"), utc))
        assertEquals(setOf(20261230), old.dates)
        assertFalse(old.enabled)
        assertEquals(listOf(20261230), old.editorDates(at("2026-12-01T11:00:00Z"), utc))
        assertEquals(listOf(20261230), old.copy(repeat = RepeatRule.DATES)
            .editorDates(at("2026-12-31T08:01:00Z"), utc))
        assertEquals(listOf(20260309), old.copy(hour = 2, dates = setOf(20260307))
            .editorDates(at("2026-03-08T06:00:00Z"), TimeZone.getTimeZone("America/New_York")))
    }

    @Test fun strictlyFutureAtMinuteBoundaryAndMonthEnd() {
        val plan = WakePlan(0, 0, RepeatRule.DAILY)
        val midnight = at("2028-03-01T00:00:00Z")
        assertEquals(midnight, plan.nextAfter(midnight - 1, utc))
        assertEquals(at("2028-03-02T00:00:00Z"), plan.nextAfter(midnight, utc))
        assertNull(plan.copy(enabled = false).nextAfter(midnight, utc))
    }

    @Test fun weekdaysAndCustomWrapAcrossWeekAndYear() {
        val friday = at("2027-12-31T12:00:00Z")
        assertEquals(at("2028-01-03T09:30:00Z"), WakePlan(9, 30, RepeatRule.WEEKDAYS).nextAfter(friday, utc))
        assertEquals(at("2028-01-02T05:00:00Z"), WakePlan(5, 0, RepeatRule.CUSTOM, weekdays = setOf(7, 2)).nextAfter(friday, utc))
    }

    @Test fun onceRequiresARealDateAndNeverReplays() {
        val plan = WakePlan(8, 30, RepeatRule.ONCE, dates = setOf(20280229))
        val due = at("2028-02-29T08:30:00Z")
        assertEquals(due, plan.nextAfter(due - 1, utc))
        assertNull(plan.nextAfter(due, utc))
        assertNull(plan.nextAfter(due - 1, utc, consumedDate = 20280229))
        for (bad in listOf(20270229, 20280100, 20281301)) assertThrows(IllegalArgumentException::class.java) { plan.copy(dates = setOf(bad)) }
        assertThrows(IllegalArgumentException::class.java) { WakePlan(0, 0, RepeatRule.CUSTOM) }
    }

    @Test fun todaysDateIsEligibleUntilTheChosenMinuteForBothDateRules() {
        val due = at("2028-02-29T17:45:00Z")
        for (rule in listOf(RepeatRule.ONCE, RepeatRule.DATES)) {
            val plan = WakePlan(17, 45, rule, setOf(20280229))
            assertEquals(due, plan.nextAfter(due - 1, utc))
            assertNull(plan.nextAfter(due + 1, utc))
        }
    }

    @Test fun scatteredDatesSkipPastConsumedAndMissingLocalMinutes() {
        val plan = WakePlan(2, 30, RepeatRule.DATES, setOf(20280109, 20271230, 20280101, 20271231))
        val first = at("2027-12-30T02:30:00Z")
        val second = at("2027-12-31T02:30:00Z")
        val third = at("2028-01-01T02:30:00Z")
        val last = at("2028-01-09T02:30:00Z")
        assertEquals(first, plan.nextAfter(first - 1, utc))
        assertEquals(second, plan.nextAfter(first, utc))
        assertEquals(third, plan.nextAfter(second, utc))
        assertEquals(last, plan.nextAfter(first - 1, utc, consumedDate = 20280101))
        assertNull(plan.nextAfter(last, utc))
        assertEquals(20271230, plan.lastElapsedDate(second - 1, utc))
        assertEquals(20271231, plan.lastElapsedDate(second, utc))
        val gap = plan.copy(dates = setOf(20260308, 20260315))
        assertEquals(at("2026-03-15T06:30:00Z"), gap.nextAfter(at("2026-03-07T00:00:00Z"), TimeZone.getTimeZone("America/New_York")))
        assertThrows(IllegalArgumentException::class.java) { plan.copy(dates = emptySet()) }
        assertNull(plan.copy(enabled = false, dates = emptySet()).nextAfter(first, utc))
    }

    @Test fun gapsOverlapsAndTimeZoneChange() {
        val ny = TimeZone.getTimeZone("America/New_York")
        val gap = at("2026-03-07T10:00:00Z")
        assertEquals(at("2026-03-09T06:30:00Z"), WakePlan(2, 30, RepeatRule.DAILY).nextAfter(gap, ny))
        assertNull(WakePlan(2, 30, RepeatRule.ONCE, dates = setOf(20260308)).nextAfter(gap, ny))
        val overlap = at("2026-11-01T06:30:00Z")
        val plan = WakePlan(1, 30, RepeatRule.DAILY)
        assertEquals(overlap, plan.nextAfter(at("2026-11-01T05:00:00Z"), ny))
        assertEquals(at("2026-11-02T06:30:00Z"), plan.nextAfter(overlap, ny))
        assertEquals(at("2026-11-02T01:30:00Z"), plan.nextAfter(overlap, utc))
        assertEquals(at("2026-11-02T06:30:00Z"), plan.nextAfter(overlap - 7200000, ny, consumedDate = 20261101))
    }
}
