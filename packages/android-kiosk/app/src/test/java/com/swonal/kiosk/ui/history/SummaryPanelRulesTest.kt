package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class SummaryPanelRulesTest {

    private val ny = TimeZone.getTimeZone("America/New_York")
    private val mon = Calendar.MONDAY

    private fun fmt() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = ny }
    private fun at(local: String): Long = fmt().parse(local)!!.time
    private fun show(ms: Long): String = fmt().format(ms)

    private fun period(kind: PeriodKind, anchor: Long) = HistoryCalendar.periodContaining(kind, anchor, ny, mon)

    /** The period an anchor stands for; null = the current one at [now]. */
    private fun shownFor(kind: PeriodKind, anchor: Long?, now: Long) = period(kind, anchor ?: now)

    private fun range(p: HistoryCalendar.Period) = show(p.startMs) to show(p.endMs)

    @Test
    fun `the toggle reads Last 7 Days, Last 30 Days, Week, Month and the tab opens on 7 days`() {
        assertEquals(
            listOf(
                SummaryPanelRules.Toggle(PeriodKind.LAST_7_DAYS, "7 Days", "LAST"),
                SummaryPanelRules.Toggle(PeriodKind.LAST_30_DAYS, "30 Days", "LAST"),
                SummaryPanelRules.Toggle(PeriodKind.WEEK, "Week"),
                SummaryPanelRules.Toggle(PeriodKind.MONTH, "Month")
            ),
            SummaryPanelRules.TOGGLE
        )
        assertEquals(PeriodKind.LAST_7_DAYS, SummaryTab().kind)
    }

    @Test
    fun `back steps a whole window and forward stops at the window ending today`() {
        val now = at("2026-12-06 15:00")
        val current = shownFor(PeriodKind.LAST_7_DAYS, null, now)
        assertFalse(SummaryPanelRules.canGoForward(current, now))

        val back = SummaryPanelRules.anchorAfterStep(current, -1, now, ny)!!
        val past = shownFor(PeriodKind.LAST_7_DAYS, back, now)
        assertEquals("2026-11-23 00:00" to "2026-11-30 00:00", range(past))
        assertTrue(SummaryPanelRules.canGoForward(past, now))
        val back2 = shownFor(PeriodKind.LAST_7_DAYS, SummaryPanelRules.anchorAfterStep(past, -1, now, ny), now)
        assertEquals("2026-11-16 00:00" to "2026-11-23 00:00", range(back2))

        // Forward again: back to the current window, which follows the clock (null anchor).
        assertEquals(range(past), range(shownFor(PeriodKind.LAST_7_DAYS, SummaryPanelRules.anchorAfterStep(back2, 1, now, ny), now)))
        assertNull(SummaryPanelRules.anchorAfterStep(past, 1, now, ny))

        val month = shownFor(PeriodKind.LAST_30_DAYS, null, now)
        val monthBack = shownFor(PeriodKind.LAST_30_DAYS, SummaryPanelRules.anchorAfterStep(month, -1, now, ny), now)
        assertEquals("2026-10-08 00:00" to "2026-11-07 00:00", range(monthBack))
        assertNull(SummaryPanelRules.anchorAfterStep(monthBack, 1, now, ny))
    }

    @Test
    fun `past midnight the current window moves and forward from an older window lands on it`() {
        val sunday = at("2026-12-06 15:00")
        val past = period(PeriodKind.LAST_7_DAYS, SummaryPanelRules.anchorAfterStep(period(PeriodKind.LAST_7_DAYS, sunday), -1, sunday, ny)!!)
        assertEquals("2026-11-23 00:00" to "2026-11-30 00:00", range(past))

        // History stays open into Monday: the current window is now Dec 1 – 7.
        val monday = at("2026-12-07 00:30")
        assertEquals("2026-12-01 00:00" to "2026-12-08 00:00", range(shownFor(PeriodKind.LAST_7_DAYS, null, monday)))
        // The window that was current is over, so it can be stepped to, and from it forward goes to the current one.
        val next = SummaryPanelRules.anchorAfterStep(past, 1, monday, ny)!!
        val wasCurrent = period(PeriodKind.LAST_7_DAYS, next)
        assertEquals("2026-11-30 00:00" to "2026-12-07 00:00", range(wasCurrent))
        assertTrue(SummaryPanelRules.canGoForward(wasCurrent, monday))
        assertNull(SummaryPanelRules.anchorAfterStep(wasCurrent, 1, monday, ny))
    }

    @Test
    fun `calendar weeks still step by week and stop at the current one`() {
        val now = at("2026-12-04 10:00")
        val week = shownFor(PeriodKind.WEEK, null, now)
        val last = SummaryPanelRules.anchorAfterStep(week, -1, now, ny)!!
        assertEquals(at("2026-11-23 00:00"), last)
        assertNull(SummaryPanelRules.anchorAfterStep(period(PeriodKind.WEEK, last), 1, now, ny))
        assertFalse(SummaryPanelRules.canGoForward(week, now))
    }

    @Test
    fun `switching kinds keeps the current period current and a past one near the same time`() {
        val now = at("2026-12-06 15:00")
        fun switch(from: HistoryCalendar.Period, to: PeriodKind, anchored: Boolean = true) =
            SummaryPanelRules.anchorAfterKindChange(from, anchored, to, now, ny, mon)

        // The current window stays current in every kind.
        for (k in PeriodKind.values()) assertNull(switch(period(PeriodKind.LAST_7_DAYS, now), k, anchored = false))

        val lastWeek = period(PeriodKind.WEEK, at("2026-11-18 12:00")) // Nov 16 – 22 (Monday weeks)
        assertEquals("2026-11-16 00:00" to "2026-11-23 00:00", range(period(PeriodKind.LAST_7_DAYS, switch(lastWeek, PeriodKind.LAST_7_DAYS)!!)))
        assertEquals("2026-10-24 00:00" to "2026-11-23 00:00", range(period(PeriodKind.LAST_30_DAYS, switch(lastWeek, PeriodKind.LAST_30_DAYS)!!)))
        // Calendar to calendar keeps the old rule: the new period holds the old one's start.
        assertEquals("2026-11-01 00:00", show(period(PeriodKind.MONTH, switch(lastWeek, PeriodKind.MONTH)!!).startMs))

        // A past 30-day window ending in November switches to November, not the month it started in.
        val window30 = period(PeriodKind.LAST_30_DAYS, at("2026-11-06 12:00")) // Oct 8 – Nov 6
        assertEquals("2026-11-01 00:00", show(period(PeriodKind.MONTH, switch(window30, PeriodKind.MONTH)!!).startMs))
        val november = period(PeriodKind.MONTH, at("2026-11-10 12:00"))
        assertEquals("2026-11-01 00:00" to "2026-12-01 00:00", range(period(PeriodKind.LAST_30_DAYS, switch(november, PeriodKind.LAST_30_DAYS)!!)))

        // A past window whose new period holds now becomes the current one.
        val endsThursday = period(PeriodKind.LAST_7_DAYS, at("2026-12-03 12:00")) // Nov 27 – Dec 3
        assertNull(switch(endsThursday, PeriodKind.MONTH))
        assertNull(switch(endsThursday, PeriodKind.WEEK))
    }

    @Test
    fun `a current period reloads at the next local midnight so its so-far label moves on`() {
        val now = at("2026-12-06 15:00")
        val midnight = at("2026-12-07 00:00")
        // Week and month labels read "… – 6" today and must read "… – 7" tomorrow, not wait for the period's end.
        assertEquals(midnight, SummaryPanelRules.refreshAt(period(PeriodKind.MONTH, now), now, ny))
        assertEquals(midnight, SummaryPanelRules.refreshAt(HistoryCalendar.periodContaining(PeriodKind.WEEK, now, ny, Calendar.SUNDAY), now, ny))
        assertEquals(midnight, SummaryPanelRules.refreshAt(period(PeriodKind.LAST_7_DAYS, now), now, ny))
        assertEquals(midnight, SummaryPanelRules.refreshAt(period(PeriodKind.YEAR, now), now, ny))
        // On the period's last day, midnight is its end.
        val newYearsEve = at("2026-12-31 23:00")
        assertEquals(at("2027-01-01 00:00"), SummaryPanelRules.refreshAt(period(PeriodKind.MONTH, newYearsEve), newYearsEve, ny))
        // A past period never changes.
        assertNull(SummaryPanelRules.refreshAt(period(PeriodKind.MONTH, at("2026-11-10 12:00")), now, ny))
        assertNull(SummaryPanelRules.refreshAt(period(PeriodKind.LAST_7_DAYS, at("2026-11-29 12:00")), now, ny))
        // Across DST: the next local midnight, an hour sooner or later in real time.
        assertEquals(at("2026-03-08 00:00"), SummaryPanelRules.refreshAt(period(PeriodKind.MONTH, at("2026-03-07 22:00")), at("2026-03-07 22:00"), ny))
        assertEquals(at("2026-11-02 00:00"), SummaryPanelRules.refreshAt(period(PeriodKind.MONTH, at("2026-11-01 22:00")), at("2026-11-01 22:00"), ny))
        // Havana skips midnight on 2026-03-08: the day starts at 01:00.
        val havana = TimeZone.getTimeZone("America/Havana")
        val h = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = havana }
        val lateSat = h.parse("2026-03-07 23:00")!!.time
        val march = HistoryCalendar.periodContaining(PeriodKind.MONTH, lateSat, havana, mon)
        assertEquals("2026-03-08 01:00", h.format(SummaryPanelRules.refreshAt(march, lateSat, havana)!!))
    }

    @Test
    fun `a current period loaded yesterday is stale when the screen starts again`() {
        val loaded = at("2026-12-06 15:00")
        val month = period(PeriodKind.MONTH, loaded)
        val week = HistoryCalendar.periodContaining(PeriodKind.WEEK, loaded, ny, Calendar.SUNDAY)
        // Kiosk slept overnight with History open; it starts again on Dec 7, still in December and in the same week.
        assertTrue(SummaryPanelRules.isStale(month, loaded, at("2026-12-07 08:00"), ny))
        assertTrue(SummaryPanelRules.isStale(week, loaded, at("2026-12-07 08:00"), ny))
        // Same day: nothing to reload.
        assertFalse(SummaryPanelRules.isStale(month, loaded, at("2026-12-06 23:59"), ny))
        // A past period stays as it is, however much later the screen starts.
        val november = period(PeriodKind.MONTH, at("2026-11-10 12:00"))
        assertFalse(SummaryPanelRules.isStale(november, loaded, at("2026-12-09 08:00"), ny))
    }

    @Test
    fun `the midnight reload resumes after stepping back to a past period and forward again`() = runTest {
        val due = MutableStateFlow<Long?>(null) // a past period on screen: nothing to reload
        val fired = mutableListOf<Long>()
        val day = 24 * 60 * 60 * 1000L
        val watcher = launch {
            SummaryPanelRules.runAtDueTimes(due, { testScheduler.currentTime }) {
                fired += testScheduler.currentTime
                due.value = testScheduler.currentTime + day
            }
        }
        runCurrent()
        // Forward to the current period: it must reload at its midnight, and every midnight after.
        due.value = 5_000L
        advanceTimeBy(5_200L)
        assertEquals(1, fired.size)
        // Each wait ends just after its time (a 100 ms margin), so allow a second.
        advanceTimeBy(day + 1_000L)
        assertEquals(2, fired.size)

        // Back to a past period cancels the wait; forward again with an earlier time is honored.
        due.value = null
        runCurrent()
        advanceTimeBy(2 * day)
        assertEquals(2, fired.size)
        due.value = testScheduler.currentTime + 1_000L
        advanceTimeBy(1_200L)
        assertEquals(3, fired.size)
        watcher.cancel()
    }

    @Test
    fun `a reload that sets the same time after the clock stepped back still waits for it`() = runTest {
        var clockOffset = 0L
        val now = { testScheduler.currentTime + clockOffset }
        val due = MutableStateFlow<Long?>(10_000L)
        var fired = 0
        val watcher = launch {
            SummaryPanelRules.runAtDueTimes(due, now) {
                fired++
                if (fired == 1) {
                    clockOffset = -5_000L // the wall clock steps back as the reload runs
                    due.value = 10_000L // still today, so the same midnight again
                } else {
                    due.value = null
                }
            }
        }
        advanceTimeBy(10_200L)
        assertEquals(1, fired)
        advanceTimeBy(6_000L)
        assertEquals(2, fired)
        watcher.cancel()
    }

    @Test
    fun `notes and arrow names say what is compared`() {
        assertEquals("Compared with the 7 days before, up to this time of day", SummaryPanelRules.comparisonNote(PeriodKind.LAST_7_DAYS, true))
        assertEquals("Compared with the 30 days before", SummaryPanelRules.comparisonNote(PeriodKind.LAST_30_DAYS, false))
        assertEquals("So far, compared with the same point last week", SummaryPanelRules.comparisonNote(PeriodKind.WEEK, true))
        assertEquals("Compared with the previous month", SummaryPanelRules.comparisonNote(PeriodKind.MONTH, false))
        assertEquals("No workouts in these 7 days.", SummaryPanelRules.emptyNote(PeriodKind.LAST_7_DAYS))
        assertEquals("No workouts this week.", SummaryPanelRules.emptyNote(PeriodKind.WEEK))
        assertEquals("30 days", SummaryPanelRules.noun(PeriodKind.LAST_30_DAYS))
        assertEquals("year", SummaryPanelRules.noun(PeriodKind.YEAR))
    }
}
