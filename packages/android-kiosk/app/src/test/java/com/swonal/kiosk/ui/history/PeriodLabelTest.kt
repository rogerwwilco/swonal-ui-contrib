package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class PeriodLabelTest {

    private val ny = TimeZone.getTimeZone("America/New_York")

    private fun at(local: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = ny }.parse(local)!!.time

    private fun period(kind: PeriodKind, local: String) =
        HistoryCalendar.periodContaining(kind, at(local), ny, Calendar.MONDAY)

    /** A "now" after every period the old tests label, so they read as past periods. */
    private val later get() = at("2027-06-01 12:00")

    @Test
    fun `labels past weeks months and years with their whole range`() {
        assertEquals("Nov 30 – Dec 6, 2026", formatPeriodLabel(period(PeriodKind.WEEK, "2026-12-04 10:00"), ny, Locale.US, later))
        assertEquals("Dec 28, 2026 – Jan 3, 2027", formatPeriodLabel(period(PeriodKind.WEEK, "2026-12-30 10:00"), ny, Locale.US, later))
        assertEquals("December 2026", formatPeriodLabel(period(PeriodKind.MONTH, "2026-12-04 10:00"), ny, Locale.US, later))
        assertEquals("2026", formatPeriodLabel(period(PeriodKind.YEAR, "2026-12-04 10:00"), ny, Locale.US, later))
    }

    @Test
    fun `a Buddhist-calendar locale still labels the Gregorian year`() {
        val thai = Locale("th", "TH")
        assertEquals("2026", formatPeriodLabel(period(PeriodKind.YEAR, "2026-12-04 10:00"), ny, thai, later))
        assertTrue(formatPeriodLabel(period(PeriodKind.MONTH, "2026-12-04 10:00"), ny, thai, later).endsWith("2026"))
    }

    @Test
    fun `the current week and month run to today's date, marked so far`() {
        // Sun Dec 6 with a Sunday week start: the week began today.
        val sunday = at("2026-12-06 15:00")
        val sundayWeek = HistoryCalendar.periodContaining(PeriodKind.WEEK, sunday, ny, Calendar.SUNDAY)
        assertEquals("This week so far · Dec 6", formatPeriodLabel(sundayWeek, ny, Locale.US, sunday))
        assertEquals("This week so far · Dec 6 – 9", formatPeriodLabel(sundayWeek, ny, Locale.US, at("2026-12-09 08:00")))
        // A week across a month end: Mon Nov 30 – Sun Dec 6, on Fri Dec 4.
        assertEquals("This week so far · Nov 30 – Dec 4", formatPeriodLabel(period(PeriodKind.WEEK, "2026-12-04 10:00"), ny, Locale.US, at("2026-12-04 10:00")))
        // Across a year end the label names both years, as the full-range labels do.
        assertEquals(
            "This week so far · Dec 28, 2026 – Jan 1, 2027",
            formatPeriodLabel(period(PeriodKind.WEEK, "2027-01-01 10:00"), ny, Locale.US, at("2027-01-01 10:00"))
        )
        assertEquals("This month so far · Dec 1 – 6", formatPeriodLabel(period(PeriodKind.MONTH, "2026-12-04 10:00"), ny, Locale.US, sunday))
        assertEquals("This month so far · Dec 1", formatPeriodLabel(period(PeriodKind.MONTH, "2026-12-01 10:00"), ny, Locale.US, at("2026-12-01 10:00")))
        // A past week and month keep their whole range even while now is just past them.
        assertEquals("Nov 23 – Nov 29, 2026", formatPeriodLabel(period(PeriodKind.WEEK, "2026-11-25 10:00"), ny, Locale.US, at("2026-11-30 00:00")))
        assertEquals("November 2026", formatPeriodLabel(period(PeriodKind.MONTH, "2026-11-25 10:00"), ny, Locale.US, at("2026-12-01 00:00")))
        assertEquals("2026", formatPeriodLabel(period(PeriodKind.YEAR, "2026-12-04 10:00"), ny, Locale.US, at("2026-12-04 10:00")))
    }

    @Test
    fun `rolling windows read last N days now and a plain range before`() {
        val now = at("2026-12-06 15:00")
        assertEquals("Last 7 days · Nov 30 – Dec 6", formatPeriodLabel(period(PeriodKind.LAST_7_DAYS, "2026-12-06 15:00"), ny, Locale.US, now))
        assertEquals("Last 30 days · Nov 7 – Dec 6", formatPeriodLabel(period(PeriodKind.LAST_30_DAYS, "2026-12-06 15:00"), ny, Locale.US, now))
        assertEquals("Last 7 days · Dec 7 – 13", formatPeriodLabel(period(PeriodKind.LAST_7_DAYS, "2026-12-13 09:00"), ny, Locale.US, at("2026-12-13 09:00")))
        assertEquals("Nov 23 – Nov 29, 2026", formatPeriodLabel(period(PeriodKind.LAST_7_DAYS, "2026-11-29 15:00"), ny, Locale.US, now))
        assertEquals(
            "Dec 30, 2026 – Jan 5, 2027",
            formatPeriodLabel(period(PeriodKind.LAST_7_DAYS, "2027-01-05 15:00"), ny, Locale.US, later)
        )
        assertEquals(
            "Last 7 days · Dec 28, 2026 – Jan 3, 2027",
            formatPeriodLabel(period(PeriodKind.LAST_7_DAYS, "2027-01-03 09:00"), ny, Locale.US, at("2027-01-03 09:00"))
        )
    }
}
