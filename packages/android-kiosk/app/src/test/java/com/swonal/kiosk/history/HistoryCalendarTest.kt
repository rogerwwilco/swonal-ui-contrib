package com.swonal.kiosk.history

import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import com.swonal.kiosk.history.HistoryCalendar.Streak
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class HistoryCalendarTest {

    private val ny: TimeZone = TimeZone.getTimeZone("America/New_York")
    private val sun = Calendar.SUNDAY
    private val mon = Calendar.MONDAY

    private fun fmt() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = ny }

    /** Epoch ms of a New York wall time "yyyy-MM-dd HH:mm". */
    private fun at(local: String): Long = fmt().parse(local)!!.time

    private fun show(ms: Long): String = fmt().format(ms)

    @Test
    fun `day keys follow local midnight, not UTC`() {
        // 2026-12-04 00:00 EST = 05:00 UTC.
        assertEquals(20261203, HistoryCalendar.dayKey(at("2026-12-04 00:00") - 1, ny))
        assertEquals(20261204, HistoryCalendar.dayKey(at("2026-12-04 00:00"), ny))
        assertEquals(20261203, HistoryCalendar.dayKeyOfIso("2026-12-04T04:59:59.999Z", ny))
        assertEquals(20261204, HistoryCalendar.dayKeyOfIso("2026-12-04T05:00:00Z", ny))
        assertEquals(20261204, HistoryCalendar.dayKeyOfIso("2026-12-04T05:00:00Z", TimeZone.getTimeZone("UTC")))
        assertNull(HistoryCalendar.dayKeyOfIso("not a date", ny))
        assertNull(HistoryCalendar.dayKeyOfIso(null, ny))
        assertEquals(at("2026-12-04 00:00"), HistoryCalendar.startOfDayKey(20261204, ny))
        assertEquals(at("2026-12-04 00:00"), HistoryCalendar.startOfDay(at("2026-12-04 23:59"), ny))
    }

    @Test
    fun `week start depends on the chosen first day`() {
        val fri = at("2026-12-04 15:00") // a Friday
        assertEquals("2026-11-29 00:00", show(HistoryCalendar.startOfWeek(fri, ny, sun)))
        assertEquals("2026-11-30 00:00", show(HistoryCalendar.startOfWeek(fri, ny, mon)))
        // A Sunday is the first day of a Sunday week but the last day of a Monday week.
        val sunday = at("2026-11-29 08:00")
        assertEquals("2026-11-29 00:00", show(HistoryCalendar.startOfWeek(sunday, ny, sun)))
        assertEquals("2026-11-23 00:00", show(HistoryCalendar.startOfWeek(sunday, ny, mon)))
        // Weeks cross month and year boundaries (2027-01-01 is a Friday).
        val newYear = at("2027-01-01 00:00")
        assertEquals("2026-12-27 00:00", show(HistoryCalendar.startOfWeek(newYear, ny, sun)))
        assertEquals("2026-12-28 00:00", show(HistoryCalendar.startOfWeek(newYear, ny, mon)))
    }

    @Test
    fun `month and year periods, stepping back and forward`() {
        val dec = HistoryCalendar.periodContaining(PeriodKind.MONTH, at("2026-12-31 23:59"), ny, sun)
        assertEquals("2026-12-01 00:00", show(dec.startMs))
        assertEquals("2027-01-01 00:00", show(dec.endMs))
        assertTrue(at("2026-12-31 23:59") in dec)
        assertFalse(dec.endMs in dec)
        val nov = HistoryCalendar.previous(dec, ny)
        assertEquals("2026-11-01 00:00" to "2026-12-01 00:00", show(nov.startMs) to show(nov.endMs))
        assertEquals("2027-01-01 00:00", show(HistoryCalendar.next(dec, ny).startMs))
        assertEquals("2026-02-01 00:00", show(HistoryCalendar.shift(dec, -10, ny).startMs))

        val year = HistoryCalendar.periodContaining(PeriodKind.YEAR, at("2026-07-04 12:00"), ny, sun)
        assertEquals("2026-01-01 00:00" to "2027-01-01 00:00", show(year.startMs) to show(year.endMs))
        assertEquals("2025-01-01 00:00", show(HistoryCalendar.previous(year, ny).startMs))

        // Leap year: February 2028 has 29 days.
        val feb = HistoryCalendar.periodContaining(PeriodKind.MONTH, at("2028-02-29 12:00"), ny, sun)
        assertEquals("2028-03-01 00:00", show(feb.endMs))
    }

    @Test
    fun `weeks across a DST change start at local midnight`() {
        // Clocks spring forward on Sun 2026-03-08 and fall back on Sun 2026-11-01 in New York.
        val spring = HistoryCalendar.periodContaining(PeriodKind.WEEK, at("2026-03-11 12:00"), ny, sun)
        assertEquals("2026-03-08 00:00" to "2026-03-15 00:00", show(spring.startMs) to show(spring.endMs))
        assertEquals(7 * 24 - 1, ((spring.endMs - spring.startMs) / 3_600_000L).toInt())
        val before = HistoryCalendar.previous(spring, ny)
        assertEquals("2026-03-01 00:00" to "2026-03-08 00:00", show(before.startMs) to show(before.endMs))

        val fall = HistoryCalendar.periodContaining(PeriodKind.WEEK, at("2026-11-04 12:00"), ny, mon)
        assertEquals("2026-11-02 00:00", show(fall.startMs))
        assertEquals("2026-10-26 00:00", show(HistoryCalendar.previous(fall, ny).startMs))
        assertEquals(7 * 24 + 1, ((fall.startMs - HistoryCalendar.previous(fall, ny).startMs) / 3_600_000L).toInt())
        assertEquals("2026-11-01 00:00", show(HistoryCalendar.startOfDay(at("2026-11-01 23:00"), ny)))
    }

    @Test
    fun `periods stay back to back when DST skips local midnight`() {
        // Cuba springs forward at midnight: 2026-03-08 has no 00:00, so that week starts at 01:00.
        val havana = TimeZone.getTimeZone("America/Havana")
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = havana }
        val gapWeek = HistoryCalendar.periodContaining(PeriodKind.WEEK, f.parse("2026-03-10 12:00")!!.time, havana, sun)
        assertEquals("2026-03-08 01:00", f.format(gapWeek.startMs))
        val following = HistoryCalendar.periodContaining(PeriodKind.WEEK, f.parse("2026-03-16 12:00")!!.time, havana, sun)
        assertEquals("2026-03-15 00:00", f.format(gapWeek.endMs))
        assertEquals(following.startMs, gapWeek.endMs)
        assertEquals(following, HistoryCalendar.next(gapWeek, havana))
        assertEquals(gapWeek, HistoryCalendar.previous(following, havana))
        assertEquals(gapWeek.startMs, HistoryCalendar.previous(gapWeek, havana).endMs)
    }

    @Test
    fun `a day whose midnight repeats starts at the first midnight`() {
        // Cuba falls back at 01:00 to 00:00 on Sun 2025-11-02, so 00:00-00:59 happens twice:
        // first at UTC-4 (04:00Z), then at UTC-5 (05:00Z).
        val havana = TimeZone.getTimeZone("America/Havana")
        val firstMidnight = HistoryCalendar.startOfDayKey(20251102, havana)
        val utc = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val local = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = havana }
        // Both instants are local midnight in this zone's rules, so the test really has a repeated midnight.
        assertEquals("2025-11-02 00:00", local.format(utc.parse("2025-11-02 04:00")!!))
        assertEquals("2025-11-02 00:00", local.format(utc.parse("2025-11-02 05:00")!!))
        assertEquals("2025-11-02 04:00", utc.format(firstMidnight))
        assertEquals(firstMidnight, HistoryCalendar.startOfDay(utc.parse("2025-11-02 17:00")!!.time, havana))
        // The first hour of the day belongs to that day's periods, back to back with the previous ones.
        val firstHour = utc.parse("2025-11-02 04:30")!!.time
        assertEquals(20251102, HistoryCalendar.dayKey(firstHour, havana))
        // 2025-11-02 is a Sunday, so a Sunday week starts on that day.
        val week = HistoryCalendar.periodContaining(PeriodKind.WEEK, firstHour, havana, sun)
        assertEquals(firstMidnight, week.startMs)
        assertTrue(firstHour in week)
        val before = HistoryCalendar.previous(week, havana)
        assertEquals(week.startMs, before.endMs)
        assertEquals(week, HistoryCalendar.next(before, havana))
        assertEquals(firstMidnight, HistoryCalendar.periodContaining(PeriodKind.WEEK, firstMidnight - 60_000, havana, sun).endMs)
    }

    @Test
    fun `same point in the previous period keeps the local time and clamps short months`() {
        fun prev(kind: PeriodKind, local: String) = show(HistoryCalendar.samePointInPrevious(kind, at(local), ny))
        assertEquals("2026-12-01 15:00", prev(PeriodKind.WEEK, "2026-12-08 15:00"))
        assertEquals("2026-03-03 15:00", prev(PeriodKind.WEEK, "2026-03-10 15:00")) // across DST
        assertEquals("2026-11-04 09:30", prev(PeriodKind.MONTH, "2026-12-04 09:30"))
        assertEquals("2027-02-28 10:00", prev(PeriodKind.MONTH, "2027-03-31 10:00"))
        assertEquals("2028-02-29 10:00", prev(PeriodKind.MONTH, "2028-03-31 10:00"))
        assertEquals("2026-12-04 10:00", prev(PeriodKind.MONTH, "2027-01-04 10:00"))
        assertEquals("2027-02-28 10:00", prev(PeriodKind.YEAR, "2028-02-29 10:00"))
    }

    @Test
    fun `weekly streak counts weeks in a row and spares the current week until it ends`() {
        val today = 20261204 // Friday; Sunday week = Nov 29..Dec 5
        assertEquals(Streak(0, 0), HistoryCalendar.weeklyStreak(emptyList(), today, sun))
        // Weeks of Nov 15, Nov 22, Nov 29 (two workouts in one week count once).
        assertEquals(Streak(3, 3), HistoryCalendar.weeklyStreak(listOf(20261116, 20261125, 20261126, 20261202), today, sun))
        // Nothing yet this week: the streak through last week still stands.
        assertEquals(Streak(2, 2), HistoryCalendar.weeklyStreak(listOf(20261116, 20261125), today, sun))
        // Last workout two weeks ago: broken. An older 4-week run is the longest.
        val old = listOf(20260601, 20260610, 20260617, 20260624, 20261110)
        assertEquals(Streak(0, 4), HistoryCalendar.weeklyStreak(old, today, sun))
        // Sun Nov 22 + Mon Nov 30: consecutive Sunday weeks, but a gap week with Monday weeks.
        val pair = listOf(20261122, 20261130)
        assertEquals(Streak(2, 2), HistoryCalendar.weeklyStreak(pair, today, sun))
        assertEquals(Streak(1, 1), HistoryCalendar.weeklyStreak(pair, today, mon))
        // Across the new year.
        assertEquals(Streak(2, 2), HistoryCalendar.weeklyStreak(listOf(20261230, 20270104), 20270105, sun))
    }

    private fun range(p: HistoryCalendar.Period) = show(p.startMs) to show(p.endMs)

    @Test
    fun `rolling windows are today and the days before it, across months and years`() {
        // Sun 2026-12-06: the last 7 days are Nov 30 – Dec 6, the last 30 Nov 7 – Dec 6, whatever the week start.
        val now = at("2026-12-06 15:00")
        val week = HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, now, ny, sun)
        assertEquals("2026-11-30 00:00" to "2026-12-07 00:00", range(week))
        assertEquals(week, HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, now, ny, mon))
        assertTrue(now in week)
        assertEquals("2026-11-07 00:00" to "2026-12-07 00:00", range(HistoryCalendar.periodContaining(PeriodKind.LAST_30_DAYS, now, ny, sun)))
        // Any time of day, from the first instant to the last, gives the same window.
        assertEquals(week, HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, at("2026-12-06 00:00"), ny, sun))
        assertEquals(week, HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, at("2026-12-07 00:00") - 1, ny, sun))
        // Across a new year.
        assertEquals(
            "2026-12-28 00:00" to "2027-01-04 00:00",
            range(HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, at("2027-01-03 08:00"), ny, sun))
        )
        // 30 days ending Mar 1: Feb 1 in a leap year (Feb has 29 days), Jan 31 otherwise.
        assertEquals("2028-02-01 00:00", show(HistoryCalendar.periodContaining(PeriodKind.LAST_30_DAYS, at("2028-03-01 12:00"), ny, sun).startMs))
        assertEquals("2027-01-31 00:00", show(HistoryCalendar.periodContaining(PeriodKind.LAST_30_DAYS, at("2027-03-01 12:00"), ny, sun).startMs))
    }

    @Test
    fun `rolling windows step a whole window at a time and the previous window is right before`() {
        val week = HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, at("2026-12-06 15:00"), ny, sun)
        val before = HistoryCalendar.previous(week, ny)
        assertEquals("2026-11-23 00:00" to "2026-11-30 00:00", range(before))
        assertEquals(week, HistoryCalendar.next(before, ny))
        assertEquals("2026-11-16 00:00" to "2026-11-23 00:00", range(HistoryCalendar.shift(week, -2, ny)))

        val month = HistoryCalendar.periodContaining(PeriodKind.LAST_30_DAYS, at("2026-12-06 15:00"), ny, sun)
        val monthBefore = HistoryCalendar.previous(month, ny)
        assertEquals("2026-10-08 00:00" to "2026-11-07 00:00", range(monthBefore))
        assertEquals(month, HistoryCalendar.next(monthBefore, ny))
        // Back across a year end.
        assertEquals("2025-12-03 00:00" to "2026-01-02 00:00",
            range(HistoryCalendar.shift(HistoryCalendar.periodContaining(PeriodKind.LAST_30_DAYS, at("2026-01-31 09:00"), ny, sun), -1, ny)))
    }

    @Test
    fun `rolling windows across a DST change start at local midnight`() {
        // Spring forward Sun 2026-03-08: the window holding it is an hour short.
        val spring = HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, at("2026-03-10 12:00"), ny, sun)
        assertEquals("2026-03-04 00:00" to "2026-03-11 00:00", range(spring))
        assertEquals(7 * 24 - 1, ((spring.endMs - spring.startMs) / 3_600_000L).toInt())
        assertEquals("2026-02-25 00:00" to "2026-03-04 00:00", range(HistoryCalendar.previous(spring, ny)))
        // Fall back Sun 2026-11-01: an hour long.
        val fall = HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, at("2026-11-03 12:00"), ny, sun)
        assertEquals("2026-10-28 00:00" to "2026-11-04 00:00", range(fall))
        assertEquals(7 * 24 + 1, ((fall.endMs - fall.startMs) / 3_600_000L).toInt())
        assertEquals("2026-11-04 00:00" to "2026-11-11 00:00", range(HistoryCalendar.next(fall, ny)))
        val fall30 = HistoryCalendar.periodContaining(PeriodKind.LAST_30_DAYS, at("2026-11-15 12:00"), ny, sun)
        assertEquals("2026-10-17 00:00" to "2026-11-16 00:00", range(fall30))
        assertEquals(fall30.startMs, HistoryCalendar.next(HistoryCalendar.previous(fall30, ny), ny).startMs)
    }

    @Test
    fun `rolling windows stay back to back when DST skips or repeats local midnight`() {
        val havana = TimeZone.getTimeZone("America/Havana")
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = havana }
        // 2026-03-08 has no 00:00 in Havana: a window starting that day starts at 01:00.
        val gap = HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, f.parse("2026-03-14 12:00")!!.time, havana, sun)
        assertEquals("2026-03-08 01:00" to "2026-03-15 00:00", f.format(gap.startMs) to f.format(gap.endMs))
        val before = HistoryCalendar.previous(gap, havana)
        assertEquals(gap.startMs, before.endMs)
        assertEquals(gap, HistoryCalendar.next(before, havana))
        assertEquals(before, HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, f.parse("2026-03-07 23:00")!!.time, havana, sun))

        // 2025-11-02 has two midnights (04:00Z and 05:00Z): its window starts at the first one.
        val firstMidnight = HistoryCalendar.startOfDayKey(20251102, havana)
        val utc = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val firstHour = utc.parse("2025-11-02 04:30")!!.time
        val ending = HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, firstHour, havana, sun)
        assertEquals(HistoryCalendar.startOfDayKey(20251027, havana), ending.startMs)
        assertEquals(HistoryCalendar.startOfDayKey(20251103, havana), ending.endMs)
        val dayBefore = HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, firstMidnight - 60_000, havana, sun)
        assertEquals(firstMidnight, dayBefore.endMs)
        val starting = HistoryCalendar.periodContaining(PeriodKind.LAST_7_DAYS, utc.parse("2025-11-08 17:00")!!.time, havana, sun)
        assertEquals(firstMidnight, starting.startMs)
        assertEquals(dayBefore, HistoryCalendar.previous(starting, havana))
    }

    @Test
    fun `an anchor maps back to its own period for every kind`() {
        val now = at("2026-12-06 15:00")
        for (kind in PeriodKind.values()) {
            for (steps in listOf(0, -1, -5, -14)) {
                val p = HistoryCalendar.shift(HistoryCalendar.periodContaining(kind, now, ny, mon), steps, ny)
                assertEquals(p, HistoryCalendar.periodContaining(kind, HistoryCalendar.anchorOf(p), ny, mon), "$kind $steps")
            }
        }
        assertEquals(PeriodKind.values().filter { it.isRolling }, listOf(PeriodKind.LAST_7_DAYS, PeriodKind.LAST_30_DAYS))
    }

    @Test
    fun `same point in the previous rolling window is the same time that many days earlier`() {
        fun prev(kind: PeriodKind, local: String) = show(HistoryCalendar.samePointInPrevious(kind, at(local), ny))
        assertEquals("2026-11-29 15:00", prev(PeriodKind.LAST_7_DAYS, "2026-12-06 15:00"))
        assertEquals("2026-11-06 15:00", prev(PeriodKind.LAST_30_DAYS, "2026-12-06 15:00"))
        assertEquals("2026-03-03 15:00", prev(PeriodKind.LAST_7_DAYS, "2026-03-10 15:00")) // across DST
    }

    @Test
    fun `stored week start falls back to the region default`() {
        assertEquals(mon, HistoryCalendar.resolveWeekStart(mon))
        assertEquals(Calendar.getInstance().firstDayOfWeek, HistoryCalendar.resolveWeekStart(null))
        assertEquals(Calendar.getInstance().firstDayOfWeek, HistoryCalendar.resolveWeekStart(9))
    }
}
