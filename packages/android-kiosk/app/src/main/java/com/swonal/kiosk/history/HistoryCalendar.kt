package com.swonal.kiosk.history

import com.swonal.kiosk.util.IsoTime
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Local-time helpers for History. Timestamps are stored in UTC; every day/week/month/year grouping
 * is computed here, when viewed, in the kiosk's time zone with the lifter's week start (a
 * [Calendar] day constant, e.g. [Calendar.SUNDAY]). Nothing here is stored, so changing the week
 * start or the time zone takes effect at once. API 23 safe: [Calendar] only, no java.time.
 *
 * A "day key" is a local calendar date packed as yyyymmdd (2026-12-04 -> 20261204).
 */
object HistoryCalendar {

    /**
     * Calendar periods (week, month, year) and rolling windows of whole local days. A rolling
     * window is [rollingDays] days ending on a given day (the current one ends today), and steps by
     * its own length: Nov 30 – Dec 6, then Nov 23 – 29.
     */
    enum class PeriodKind(val rollingDays: Int = 0) {
        WEEK, MONTH, YEAR, LAST_7_DAYS(7), LAST_30_DAYS(30);

        val isRolling: Boolean get() = rollingDays > 0
    }

    /** A local period as the half-open range [startMs, endMs). */
    data class Period(val kind: PeriodKind, val startMs: Long, val endMs: Long) {
        operator fun contains(epochMs: Long): Boolean = epochMs >= startMs && epochMs < endMs
    }

    /** Weekly streak in weeks: [current] (still alive if only the current week is empty) and [longest]. */
    data class Streak(val current: Int, val longest: Int)

    private const val HOUR_MS = 60L * 60 * 1000
    private const val DAY_MS = 24 * HOUR_MS
    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    /** The device region's first day of the week (Sunday in the US, Monday in most of Europe). */
    fun regionWeekStart(): Int = Calendar.getInstance().firstDayOfWeek

    /** A profile's stored week start, or the region default when unset or out of range. */
    fun resolveWeekStart(stored: Int?): Int =
        stored?.takeIf { it in Calendar.SUNDAY..Calendar.SATURDAY } ?: regionWeekStart()

    // Locale.US so the calendar is always Gregorian whatever the device locale (e.g. Thai Buddhist).
    private fun cal(tz: TimeZone, epochMs: Long): Calendar =
        Calendar.getInstance(tz, Locale.US).apply { timeInMillis = epochMs }

    private fun Calendar.toStartOfDay(): Calendar = apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        // Where clocks fall back onto midnight (Cuba: 01:00 -> 00:00), 00:00 happens twice and
        // Calendar picks the second one, leaving the day's first hour before its start. Use the first.
        val ms = timeInMillis
        val shift = timeZone.getOffset(ms - 6 * HOUR_MS) - timeZone.getOffset(ms)
        if (shift > 0) {
            val earlier = ms - shift
            val c = cal(timeZone, earlier)
            if (c.get(Calendar.HOUR_OF_DAY) == 0 && c.get(Calendar.MINUTE) == 0 && c.get(Calendar.SECOND) == 0 &&
                c.get(Calendar.DAY_OF_MONTH) == get(Calendar.DAY_OF_MONTH)
            ) {
                timeInMillis = earlier
            }
        }
    }

    /** Days to step back from [dayOfWeek] to reach [weekStart] (0..6). */
    private fun daysIntoWeek(dayOfWeek: Int, weekStart: Int): Int = (dayOfWeek - weekStart + 7) % 7

    fun dayKey(epochMs: Long, tz: TimeZone): Int {
        val c = cal(tz, epochMs)
        return c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH)
    }

    /** Day key of a stored UTC ISO timestamp, or null if it can't be parsed. */
    fun dayKeyOfIso(iso: String?, tz: TimeZone): Int? {
        val ms = IsoTime.parseUtcMs(iso, Long.MIN_VALUE)
        return if (ms == Long.MIN_VALUE) null else dayKey(ms, tz)
    }

    /** Local midnight at the start of [dayKey]'s date. */
    fun startOfDayKey(dayKey: Int, tz: TimeZone): Long =
        Calendar.getInstance(tz, Locale.US).apply {
            clear()
            set(dayKey / 10000, dayKey / 100 % 100 - 1, dayKey % 100)
        }.toStartOfDay().timeInMillis

    fun startOfDay(epochMs: Long, tz: TimeZone): Long = cal(tz, epochMs).toStartOfDay().timeInMillis

    /** Local midnight at the start of the day after [epochMs]'s (01:00 where DST skips that midnight). */
    fun startOfNextDay(epochMs: Long, tz: TimeZone): Long =
        startOfDay(cal(tz, startOfDay(epochMs, tz)).apply { add(Calendar.DAY_OF_MONTH, 1) }.timeInMillis, tz)

    fun startOfWeek(epochMs: Long, tz: TimeZone, weekStart: Int): Long {
        val c = cal(tz, epochMs).toStartOfDay()
        // Calendar.add keeps local wall time, so a week that crosses a DST change still starts at midnight.
        c.add(Calendar.DAY_OF_MONTH, -daysIntoWeek(c.get(Calendar.DAY_OF_WEEK), weekStart))
        return c.toStartOfDay().timeInMillis
    }

    fun startOfMonth(epochMs: Long, tz: TimeZone): Long =
        cal(tz, epochMs).apply { set(Calendar.DAY_OF_MONTH, 1) }.toStartOfDay().timeInMillis

    fun startOfYear(epochMs: Long, tz: TimeZone): Long =
        cal(tz, epochMs).apply { set(Calendar.DAY_OF_YEAR, 1) }.toStartOfDay().timeInMillis

    /**
     * The week, month or year that contains [epochMs]; for a rolling kind, the window whose last
     * day is [epochMs]'s local day (so with now: today and the days before it).
     */
    fun periodContaining(kind: PeriodKind, epochMs: Long, tz: TimeZone, weekStart: Int): Period {
        val start = when (kind) {
            PeriodKind.WEEK -> startOfWeek(epochMs, tz, weekStart)
            PeriodKind.MONTH -> startOfMonth(epochMs, tz)
            PeriodKind.YEAR -> startOfYear(epochMs, tz)
            // Calendar.add keeps local wall time, so a window across a DST change still starts at midnight.
            PeriodKind.LAST_7_DAYS, PeriodKind.LAST_30_DAYS ->
                startOfDay(cal(tz, startOfDay(epochMs, tz)).apply { add(Calendar.DAY_OF_MONTH, -(kind.rollingDays - 1)) }.timeInMillis, tz)
        }
        return Period(kind, start, startOfDay(addPeriods(kind, start, 1, tz), tz))
    }

    /**
     * The period [steps] periods away from [period] (negative = earlier). Boundaries are snapped to
     * local midnight: a period that starts at 01:00 (midnight skipped by DST) would otherwise carry
     * 01:00 onto the next boundary and overlap the following period by an hour.
     */
    fun shift(period: Period, steps: Int, tz: TimeZone): Period {
        val start = startOfDay(addPeriods(period.kind, period.startMs, steps, tz), tz)
        return Period(period.kind, start, startOfDay(addPeriods(period.kind, start, 1, tz), tz))
    }

    fun previous(period: Period, tz: TimeZone): Period = shift(period, -1, tz)

    fun next(period: Period, tz: TimeZone): Period = shift(period, 1, tz)

    /**
     * An instant [periodContaining] maps back to [period] whatever the week start: a calendar
     * period's first instant, a rolling window's last (its last day is what places it).
     */
    fun anchorOf(period: Period): Long = if (period.kind.isRolling) period.endMs - 1 else period.startMs

    /**
     * The same local point in the previous period, for comparing an unfinished period with the
     * same stretch of the one before: Tuesday 3pm this week -> Tuesday 3pm last week; Dec 4 -> Nov 4;
     * Mar 31 -> Feb 28/29 (clamped to the shorter month); Feb 29 -> Feb 28 last year; a rolling
     * window: the same time of day [PeriodKind.rollingDays] days earlier.
     */
    fun samePointInPrevious(kind: PeriodKind, epochMs: Long, tz: TimeZone): Long =
        addPeriods(kind, epochMs, -1, tz)

    private fun addPeriods(kind: PeriodKind, epochMs: Long, steps: Int, tz: TimeZone): Long {
        val c = cal(tz, epochMs)
        when (kind) {
            PeriodKind.WEEK -> c.add(Calendar.DAY_OF_MONTH, 7 * steps)
            PeriodKind.MONTH -> c.add(Calendar.MONTH, steps)
            PeriodKind.YEAR -> c.add(Calendar.YEAR, steps)
            PeriodKind.LAST_7_DAYS, PeriodKind.LAST_30_DAYS -> c.add(Calendar.DAY_OF_MONTH, kind.rollingDays * steps)
        }
        return c.timeInMillis
    }

    /** Days since 1970-01-01 of the first day of the week containing [dayKey] (time-zone free). */
    internal fun weekStartEpochDay(dayKey: Int, weekStart: Int): Long {
        val c = Calendar.getInstance(UTC, Locale.US).apply {
            clear()
            set(dayKey / 10000, dayKey / 100 % 100 - 1, dayKey % 100)
        }
        return c.timeInMillis / DAY_MS - daysIntoWeek(c.get(Calendar.DAY_OF_WEEK), weekStart)
    }

    /**
     * Weeks in a row with at least one workout, from local workout [dayKeys]. The current week
     * (the one holding [todayKey]) doesn't break the streak until it's over: if it has no workout
     * yet, the current streak is the run ending last week.
     */
    fun weeklyStreak(dayKeys: Collection<Int>, todayKey: Int, weekStart: Int): Streak {
        if (dayKeys.isEmpty()) return Streak(0, 0)
        val weeks = dayKeys.mapTo(HashSet()) { weekStartEpochDay(it, weekStart) }
        var longest = 0
        var run = 0
        var prev = Long.MIN_VALUE
        for (w in weeks.sorted()) {
            run = if (prev != Long.MIN_VALUE && w - prev == 7L) run + 1 else 1
            if (run > longest) longest = run
            prev = w
        }
        val thisWeek = weekStartEpochDay(todayKey, weekStart)
        var cursor = if (thisWeek in weeks) thisWeek else thisWeek - 7
        var current = 0
        while (cursor in weeks) {
            current++
            cursor -= 7
        }
        return Streak(current, longest)
    }
}
