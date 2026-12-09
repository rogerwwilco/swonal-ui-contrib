package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.history.HistoryCalendar
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class CalendarAwardMarksTest {

    private val ny = TimeZone.getTimeZone("America/New_York")
    private val stJohns = TimeZone.getTimeZone("America/St_Johns")

    /** An explicit instant from ISO text with its own offset. */
    private fun at(iso: String): Long = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(iso)!!.time

    private fun award(id: AwardId, sessionId: String, startMs: Long, tier: Int = 1) =
        EarnedAward(id, tier, null, 10, sessionId, startMs, null)

    private fun state(vararg earned: EarnedAward) = AwardState(
        earned = earned.toList(),
        progress = emptyList(),
        score = earned.sumOf { it.points },
        streak = HistoryCalendar.Streak(0, 0),
        thisWeekHasWorkout = false,
        strongWeekDaysThisWeek = 0,
        fullBodyGroupsThisWeek = emptySet(),
        modesUsed = emptySet(),
        partnerWorkouts = 0
    )

    @Test
    fun `a 22-30 local workout is marked on its local day, not the next UTC day`() {
        val late = at("2026-03-10T22:30:00-04:00") // 2026-03-11T02:30Z
        assertEquals(20260311, HistoryCalendar.dayKey(late, TimeZone.getTimeZone("UTC")))
        assertEquals(mapOf(20260310 to 1), CalendarAwardMarks.byDay(state(award(AwardId.WORKOUTS, "s1", late)), ny))
    }

    @Test
    fun `St Johns fall-back past midnight keys each workout by its own local day`() {
        // 2010-11-07 00:01 NDT (02:31Z) the clocks went back to 23:01 on Nov 6: the later workout
        // started on the earlier local date.
        val beforeShift = at("2010-11-07T00:00:30-02:30") // 02:30:30Z, Sunday Nov 7
        val afterShift = at("2010-11-06T23:15:00-03:30") // 02:45Z, Saturday Nov 6 again
        assertTrue(afterShift > beforeShift)
        val marks = CalendarAwardMarks.byDay(
            state(
                award(AwardId.WORKOUTS, "a", beforeShift),
                award(AwardId.STRONG_WEEK, "b", afterShift),
                award(AwardId.PR_HAUL, "b", afterShift)
            ),
            stJohns
        )
        assertEquals(mapOf(20101107 to 1, 20101106 to 2), marks)
    }

    @Test
    fun `several awards on one day are counted together`() {
        val morning = at("2026-11-02T07:05:00-05:00")
        val evening = at("2026-11-02T19:40:00Z") // 14:40 local, same day
        val nextDay = at("2026-11-03T12:00:00-05:00")
        val marks = CalendarAwardMarks.byDay(
            state(
                award(AwardId.WORKOUTS, "m", morning, tier = 2),
                award(AwardId.TOTAL_WEIGHT, "m", morning),
                award(AwardId.BIG_DAY, "e", evening),
                award(AwardId.STRONG_WEEK, "n", nextDay)
            ),
            ny
        )
        assertEquals(mapOf(20261102 to 3, 20261103 to 1), marks)
    }

    @Test
    fun `no state or no awards gives no marks`() {
        assertEquals(emptyMap<Int, Int>(), CalendarAwardMarks.byDay(null, ny))
        assertEquals(emptyMap<Int, Int>(), CalendarAwardMarks.byDay(state(), ny))
        assertEquals(0, CalendarAwardMarks.medalCount(null, 20261102, 20261206))
        assertEquals(0, CalendarAwardMarks.medalCount(emptyMap(), 20261102, 20261206))
    }

    @Test
    fun `future days never show a medal, today and past days do`() {
        val marks = mapOf(20261205 to 2, 20261206 to 1, 20261207 to 4)
        assertEquals(2, CalendarAwardMarks.medalCount(marks, 20261205, todayKey = 20261206))
        assertEquals(1, CalendarAwardMarks.medalCount(marks, 20261206, todayKey = 20261206))
        assertEquals(0, CalendarAwardMarks.medalCount(marks, 20261207, todayKey = 20261206))
        assertEquals(0, CalendarAwardMarks.medalCount(marks, 20261204, todayKey = 20261206))
    }

    @Test
    fun `TalkBack suffix names the count`() {
        assertEquals("", CalendarAwardMarks.spokenSuffix(0))
        assertEquals(", award earned", CalendarAwardMarks.spokenSuffix(1))
        assertEquals(", 3 awards earned", CalendarAwardMarks.spokenSuffix(3))
    }

    @Test
    fun `the tab cache keeps one read per lifter and returns it only for the same key`() {
        val now = at("2026-12-06T10:00:00-05:00")
        val a = CalendarAwardMarks.key("u1", Calendar.MONDAY, 7L, now, ny)
        val b = CalendarAwardMarks.key("u2", Calendar.MONDAY, 7L, now, ny)
        val cache = CalendarAwardCache()
        assertNull(cache.entryFor(a, now))
        cache.store(a, now, mapOf(20261205 to 2))
        cache.store(b, now, mapOf(20261201 to 1))
        // Switching lifters back and forth reuses each lifter's read, with the time it was made for.
        assertEquals(mapOf(20261205 to 2), cache.entryFor(a, now)?.marks)
        assertEquals(now, cache.entryFor(a, now)?.readAtMs)
        assertEquals(mapOf(20261201 to 1), cache.entryFor(b, now)?.marks)
        // A set logged since (a newer version) misses; the newer read replaces the lifter's entry.
        val a2 = a.copy(setsVersion = 8L)
        assertNull(cache.entryFor(a2, now))
        cache.store(a2, now, emptyMap())
        assertEquals(emptyMap<Int, Int>(), cache.entryFor(a2, now)?.marks)
        assertNull(cache.entryFor(a, now))
    }

    @Test
    fun `a read expires after an hour or when the clock steps back before it`() {
        // A workout synced at 10:00 from a device whose clock ran ahead starts at 10:40: a read at 10:00
        // leaves it out of week awards, and nothing in the key changes when 10:40 passes.
        val readAt = at("2026-12-06T10:00:00-05:00")
        assertEquals(60L * 60L * 1000L, CalendarAwardMarks.RESULT_MAX_AGE_MS)
        assertFalse(CalendarAwardMarks.isExpired(readAt, readAt))
        assertFalse(CalendarAwardMarks.isExpired(readAt, at("2026-12-06T10:59:59-05:00")))
        assertTrue(CalendarAwardMarks.isExpired(readAt, at("2026-12-06T11:00:00-05:00")), "an hour old")
        assertTrue(CalendarAwardMarks.isExpired(readAt, at("2026-12-06T09:59:59-05:00")), "the clock stepped back")

        val key = CalendarAwardMarks.key("u1", Calendar.MONDAY, 7L, readAt, ny)
        val cache = CalendarAwardCache()
        cache.store(key, readAt, mapOf(20261204 to 1))
        val later = at("2026-12-06T10:59:59-05:00")
        // Same key all morning (a month step reuses the read) until the hour is up.
        assertEquals(key, CalendarAwardMarks.key("u1", Calendar.MONDAY, 7L, later, ny))
        assertEquals(mapOf(20261204 to 1), cache.entryFor(key, later)?.marks)
        assertNull(cache.entryFor(key, at("2026-12-06T11:00:00-05:00")))
        assertNull(cache.entryFor(key, at("2026-12-06T09:30:00-05:00")))
        // The new read replaces it.
        val reread = at("2026-12-06T11:00:00-05:00")
        cache.store(key, reread, mapOf(20261204 to 1, 20261206 to 1))
        assertEquals(mapOf(20261204 to 1, 20261206 to 1), cache.entryFor(key, at("2026-12-06T11:30:00-05:00"))?.marks)
    }

    @Test
    fun `the read key changes with every input the read depends on`() {
        val now = at("2026-12-06T10:00:00-05:00")
        val base = CalendarAwardMarks.key("u1", Calendar.MONDAY, 7L, now, ny)
        assertEquals(CalendarAwardMarks.Key("u1", "America/New_York", Calendar.MONDAY, 20261206, 7L), base)
        // A later time the same local day (a month step) reuses the read.
        assertEquals(base, CalendarAwardMarks.key("u1", Calendar.MONDAY, 7L, at("2026-12-06T23:59:00-05:00"), ny))
        assertNotEquals(base, CalendarAwardMarks.key("u2", Calendar.MONDAY, 7L, now, ny))
        assertNotEquals(base, CalendarAwardMarks.key("u1", Calendar.SUNDAY, 7L, now, ny))
        assertNotEquals(base, CalendarAwardMarks.key("u1", Calendar.MONDAY, 8L, now, ny))
        assertNotEquals(base, CalendarAwardMarks.key("u1", Calendar.MONDAY, 7L, at("2026-12-07T00:01:00-05:00"), ny))
        // Same instant and local date, another zone: read again.
        val chicago = CalendarAwardMarks.key("u1", Calendar.MONDAY, 7L, now, TimeZone.getTimeZone("America/Chicago"))
        assertEquals(base.todayKey, chicago.todayKey)
        assertNotEquals(base, chicago)
    }
}
