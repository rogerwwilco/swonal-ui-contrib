package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardEngine
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardInputs
import com.swonal.kiosk.achievements.AwardProgress
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.AwardWorkout
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.Units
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

class AwardsTabModelTest {

    private val ny: TimeZone = TimeZone.getTimeZone("America/New_York")

    /** Epoch ms of a wall time "yyyy-MM-dd HH:mm:ss" in [tz]. */
    private fun at(local: String, tz: TimeZone = ny): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = tz }.parse(local)!!.time

    private fun state(
        score: Int = 0,
        current: Int = 0,
        longest: Int = 0,
        thisWeek: Boolean = false,
        progress: List<AwardProgress> = emptyList()
    ) = AwardState(
        earned = emptyList(),
        progress = progress,
        score = score,
        streak = HistoryCalendar.Streak(current, longest),
        thisWeekHasWorkout = thisWeek,
        strongWeekDaysThisWeek = 0,
        fullBodyGroupsThisWeek = emptySet(),
        modesUsed = emptySet(),
        partnerWorkouts = 0
    )

    // --- Header ---

    @Test
    fun `the header shows the score grouped and both streaks in weeks`() {
        val h = AwardsTabModel.header(state(score = 12_345, current = 1, longest = 14, thisWeek = true), Calendar.MONDAY)
        assertEquals("12,345", h.score)
        assertEquals("1 week", h.currentStreak)
        assertEquals("14 weeks", h.longestStreak)
        assertEquals("This week: done", h.thisWeek)
        assertTrue(h.thisWeekDone)
    }

    @Test
    fun `a new lifter's header is true zeros and asks for a first week`() {
        val h = AwardsTabModel.header(state(), Calendar.SUNDAY)
        assertEquals("0", h.score)
        assertEquals("0 weeks", h.currentStreak)
        assertEquals("0 weeks", h.longestStreak)
        assertEquals("Lift this week to start a streak", h.thisWeek)
        assertFalse(h.thisWeekDone)
    }

    @Test
    fun `an open week names the week's last day and the streak at stake`() {
        assertEquals(
            "Not yet: lift by Sunday to keep your 3-week streak",
            AwardsTabModel.thisWeekLine(thisWeekHasWorkout = false, currentStreak = 3, weekStart = Calendar.MONDAY)
        )
        assertEquals(
            "Not yet: lift by Saturday to keep your 1-week streak",
            AwardsTabModel.thisWeekLine(thisWeekHasWorkout = false, currentStreak = 1, weekStart = Calendar.SUNDAY)
        )
        assertEquals("This week: done", AwardsTabModel.thisWeekLine(true, 0, Calendar.SUNDAY))
        assertEquals(
            "Not yet: lift by Friday to keep your 1,040-week streak",
            AwardsTabModel.thisWeekLine(thisWeekHasWorkout = false, currentStreak = 1_040, weekStart = Calendar.SATURDAY)
        )
    }

    @Test
    fun `the last day of the week is the day before the week start`() {
        val expected = mapOf(
            Calendar.SUNDAY to Calendar.SATURDAY,
            Calendar.MONDAY to Calendar.SUNDAY,
            Calendar.TUESDAY to Calendar.MONDAY,
            Calendar.WEDNESDAY to Calendar.TUESDAY,
            Calendar.THURSDAY to Calendar.WEDNESDAY,
            Calendar.FRIDAY to Calendar.THURSDAY,
            Calendar.SATURDAY to Calendar.FRIDAY
        )
        for ((start, last) in expected) assertEquals(last, AwardsTabModel.lastDayOfWeek(start), "week start $start")
        assertEquals("Saturday", AwardsTabModel.dayName(Calendar.SATURDAY))
        assertEquals("Sunday", AwardsTabModel.dayName(Calendar.SUNDAY))
    }

    // --- Next up ---

    @Test
    fun `next up keeps the three closest to done, ties in award order`() {
        val progress = listOf(
            AwardProgress(AwardId.TOTAL_WEIGHT, 20_000.0, 100_000.0), // 0.2
            AwardProgress(AwardId.WORKOUTS, 7.0, 10.0), // 0.7
            AwardProgress(AwardId.WEEKLY_STREAK, 3.0, 4.0), // 0.75
            AwardProgress(AwardId.PRS_SET, 5.0, 10.0), // 0.5
            AwardProgress(AwardId.EXERCISES_TRIED, 10.0, 15.0), // 0.667
            AwardProgress(AwardId.WORK_IN, 5.0, 10.0) // 0.5, after PRs set
        )
        assertEquals(
            listOf(AwardId.WEEKLY_STREAK, AwardId.WORKOUTS, AwardId.EXERCISES_TRIED),
            AwardsTabModel.nextUp(progress, "LB").map { it.id }
        )
        assertEquals(
            listOf(AwardId.WEEKLY_STREAK, AwardId.WORKOUTS, AwardId.EXERCISES_TRIED, AwardId.PRS_SET, AwardId.WORK_IN),
            AwardsTabModel.nextUp(progress, "LB", count = 5).map { it.id }
        )
    }

    @Test
    fun `next up leaves out entries without a usable target`() {
        val progress = listOf(
            AwardProgress(AwardId.WORKOUTS, 3.0, 0.0),
            AwardProgress(AwardId.REPS, Double.NaN, 1_000.0),
            AwardProgress(AwardId.PRS_SET, 2.0, Double.POSITIVE_INFINITY),
            AwardProgress(AwardId.STRONG_WEEK, 1.0, 2.0)
        )
        assertEquals(listOf(AwardId.STRONG_WEEK), AwardsTabModel.nextUp(progress, "LB").map { it.id })
        assertEquals(emptyList<AwardsTabModel.NextUp>(), AwardsTabModel.nextUp(emptyList(), "LB"))
    }

    @Test
    fun `a next up row carries the name, numbers, points, bar share and a spoken sentence`() {
        val row = AwardsTabModel.nextUp(listOf(AwardProgress(AwardId.WORKOUTS, 7.0, 10.0)), "LB").single()
        assertEquals("Workouts", row.name)
        assertEquals("7 / 10", row.progressText)
        assertEquals("+25 pts", row.pointsText)
        assertEquals(0.7f, row.fraction, 1e-6f)
        assertEquals("Workouts: 7 of 10, next award 25 points", row.description)
    }

    @Test
    fun `the bar share is clamped to 0 to 1`() {
        assertEquals(0f, AwardsTabModel.fraction(AwardProgress(AwardId.REPS, -5.0, 1_000.0)))
        assertEquals(1f, AwardsTabModel.fraction(AwardProgress(AwardId.REPS, 2_000.0, 1_000.0)))
        assertEquals(0.25f, AwardsTabModel.fraction(AwardProgress(AwardId.REPS, 250.0, 1_000.0)), 1e-6f)
    }

    @Test
    fun `points are the next tier's, the endless repeat's or the badge's`() {
        assertEquals(25, AwardsTabModel.nextPoints(AwardProgress(AwardId.WORKOUTS, 7.0, 10.0)))
        assertEquals(75, AwardsTabModel.nextPoints(AwardProgress(AwardId.WEEKLY_STREAK, 5.0, 12.0)))
        assertEquals(AwardCatalog.ENDLESS_POINTS, AwardsTabModel.nextPoints(AwardProgress(AwardId.TOTAL_WEIGHT, 5_500_000.0, 6_000_000.0)))
        assertEquals(AwardCatalog.HEAVY_HITTER.pointsOf(3), AwardsTabModel.nextPoints(AwardProgress(AwardId.HEAVY_HITTER, 190.0, 200.0)))
        assertEquals(AwardCatalog.WORK_IN_POINTS, AwardsTabModel.nextPoints(AwardProgress(AwardId.WORK_IN, 3.0, 10.0)))
        assertEquals(AwardCatalog.MODE_EXPLORER_POINTS, AwardsTabModel.nextPoints(AwardProgress(AwardId.MODE_EXPLORER, 2.0, 5.0)))
        // A target that isn't one of the ladder's thresholds has no points (no row text invented for it).
        assertNull(AwardsTabModel.nextPoints(AwardProgress(AwardId.WORKOUTS, 7.0, 11.0)))
        val row = AwardsTabModel.nextUp(listOf(AwardProgress(AwardId.WORKOUTS, 7.0, 11.0)), "LB").single()
        assertEquals("", row.pointsText)
        assertEquals("Workouts: 7 of 11", row.description)
    }

    @Test
    fun `weights show in the lifter's unit with the award's own target label`() {
        val lbTotal = AwardProgress(AwardId.TOTAL_WEIGHT, 45_000.4, 100_000.0)
        assertEquals("45,000 / 100,000 lb", AwardsTabModel.progressText(lbTotal, "LB"))
        val kgTarget = AwardText.weightLabel(100_000, "KG")
        assertEquals("20,411 / $kgTarget", AwardsTabModel.progressText(lbTotal, "KG"))

        val heavy = AwardProgress(AwardId.HEAVY_HITTER, 95.5, 100.0)
        assertEquals("95.5 / 100 lb", AwardsTabModel.progressText(heavy, "LB"))
        // 95.5 lb = 43.3 kg, shown in the app's 0.5 kg steps.
        assertEquals("43.5 / ${AwardText.weightLabel(100, "KG")}", AwardsTabModel.progressText(heavy, "kg"))
    }

    @Test
    fun `a value just under the target never shows as reached`() {
        // Rounding to the nearest would show "100,000 / 100,000 lb" and "200 / 200 lb".
        assertEquals("99,999 / 100,000 lb", AwardsTabModel.progressText(AwardProgress(AwardId.TOTAL_WEIGHT, 99_999.9, 100_000.0), "LB"))
        assertEquals("199.9 / 200 lb", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, 199.99, 200.0), "LB"))
        // 199.9 lb = 90.67 kg against the top tier's "90.7 kg" label: the dial's 90.5 kg.
        val kgTop = AwardText.weightLabel(200, "KG")
        assertEquals("90.5 / $kgTop", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, 199.9, 200.0), "KG"))
        // 149.5 lb = 67.81 kg rounds to 68 kg, which logs 150 lb on the dial: rounded down instead.
        assertEquals("68 kg", AwardText.weightLabel(150, "KG"))
        assertEquals("67.8 / 68 kg", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, 149.5, 150.0), "KG"))
        // Off the dial (e.g. from sync): 149.95 lb = 68.02 kg and exactly 68 kg (149.91 lb) are both
        // under 150 lb, and round down to the label's own "68": kept under it instead.
        assertEquals("67.9 / 68 kg", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, 149.95, 150.0), "KG"))
        assertEquals("67.9 / 68 kg", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, 68.0 / Units.LB_TO_KG, 150.0), "KG"))
        assertEquals("149.9 / 150 lb", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, 149.95, 150.0), "LB"))
        // A label above the exact threshold (45.5 kg for 100 lb = 45.36 kg) needs no cap: rounded down as before.
        assertEquals("45.3 / 45.5 kg", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, 99.95, 100.0), "KG"))
        assertEquals("9 / 10", AwardsTabModel.progressText(AwardProgress(AwardId.PRS_SET, 9.0, 10.0), "LB"))
    }

    @Test
    fun `a kg lifter's heaviest set reads as they dialled it`() {
        // 45 kg on the dial logs 99.0 lb (0.5 lb steps); the rest of the app shows it as 45 kg.
        val logged = Units.parseDisplayWeightToLb(45.0, "KG")
        assertEquals(99.0, logged)
        assertEquals("45 / 45.5 kg", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, logged, 100.0), "KG"))
        val dialled = Units.parseDisplayWeightToLb(42.5, "KG")
        assertEquals("42.5 / 45.5 kg", AwardsTabModel.progressText(AwardProgress(AwardId.HEAVY_HITTER, dialled, 100.0), "KG"))
    }

    @Test
    fun `counts are grouped`() {
        assertEquals("9,876 / 10,000", AwardsTabModel.progressText(AwardProgress(AwardId.REPS, 9_876.0, 10_000.0), "LB"))
    }

    @Test
    fun `next up from a real engine state`() {
        // 7 workouts of one exercise, a week apart: Workouts 7/10 (0.7), the 12-week streak tier 7/12
        // (0.58), then Heavy hitter 50/100 (0.5), ahead of Strong week 1/2 (0.5) in award order.
        val tz = ny
        val first = at("2026-10-05 18:00:00")
        val workouts = (0 until 7).map { i ->
            AwardWorkout(
                sessionId = "s$i", startMs = first + i * 7L * 24 * 60 * 60 * 1000, sets = 3, reps = 30, volumeLb = 1_500.0,
                prs = 0, heaviestLb = 50.0, exerciseIds = setOf("e1"), catalogGroups = setOf("Chest"), modes = emptySet(),
                partnerJoinMs = null
            )
        }
        val now = at("2026-11-20 12:00:00")
        val s = AwardEngine.compute(AwardInputs(workouts, Calendar.MONDAY, tz, now))
        val rows = AwardsTabModel.nextUp(s.progress, "LB")
        assertEquals(listOf(AwardId.WORKOUTS, AwardId.WEEKLY_STREAK, AwardId.HEAVY_HITTER), rows.map { it.id })
        assertEquals(listOf("7 / 10", "7 / 12", "50 / 100 lb"), rows.map { it.progressText })
    }

    // --- Reload key and day boundary ---

    @Test
    fun `the load key changes with the day and the time zone, not within a day`() {
        val noon = at("2026-12-04 12:00:00")
        val k = AwardsTabModel.loadKey("u1", Calendar.MONDAY, "LB", noon, ny)
        assertEquals(k, AwardsTabModel.loadKey("u1", Calendar.MONDAY, "LB", at("2026-12-04 23:59:59"), ny))
        assertNotEquals(k, AwardsTabModel.loadKey("u1", Calendar.MONDAY, "LB", at("2026-12-05 00:00:00"), ny))
        // Same instant and date, another zone: still a different key (the read buckets by zone).
        val chicago = TimeZone.getTimeZone("America/Chicago")
        assertEquals(HistoryCalendar.dayKey(noon, ny), HistoryCalendar.dayKey(noon, chicago))
        assertNotEquals(k, AwardsTabModel.loadKey("u1", Calendar.MONDAY, "LB", noon, chicago))
        assertNotEquals(k, AwardsTabModel.loadKey("u1", Calendar.SUNDAY, "LB", noon, ny))
        assertNotEquals(k, AwardsTabModel.loadKey("u1", Calendar.MONDAY, "KG", noon, ny))
        assertNotEquals(k, AwardsTabModel.loadKey("u2", Calendar.MONDAY, "LB", noon, ny))
        assertEquals(Calendar.MONDAY, k.weekStart)
    }

    @Test
    fun `the next day starts at local midnight, also across DST`() {
        assertEquals(at("2026-12-05 00:00:00"), AwardsTabModel.nextDayStartMs(at("2026-12-04 15:30:00"), ny))
        // Spring forward (23-hour day) and fall back (25-hour day).
        assertEquals(at("2026-03-09 00:00:00"), AwardsTabModel.nextDayStartMs(at("2026-03-08 12:00:00"), ny))
        assertEquals(at("2026-11-02 00:00:00"), AwardsTabModel.nextDayStartMs(at("2026-11-01 12:00:00"), ny))
        assertEquals(25L * 60 * 60 * 1000, at("2026-11-02 00:00:00") - at("2026-11-01 00:00:00"))
    }

    @Test
    fun `the day check waits until just after midnight, at most an hour`() {
        // Each read just now, so the result's expiry is an hour off.
        fun waitAt(now: Long) = AwardsTabModel.reloadWaitMs(now, ny, loadedAtMs = now)
        assertEquals(AwardsTabModel.MAX_RELOAD_WAIT_MS + AwardsTabModel.BOUNDARY_SLACK_MS, waitAt(at("2026-12-04 12:00:00")))
        assertEquals(30L * 60 * 1000 + AwardsTabModel.BOUNDARY_SLACK_MS, waitAt(at("2026-12-04 23:30:00")))
        assertEquals(AwardsTabModel.MIN_RELOAD_WAIT_MS + AwardsTabModel.BOUNDARY_SLACK_MS, waitAt(at("2026-12-04 23:59:59") + 900))
    }

    @Test
    fun `a result expires an hour after its read, or when the clock steps back before it`() {
        val k = AwardsTabModel.loadKey("u1", Calendar.MONDAY, "LB", at("2026-12-04 12:00:00"), ny)
        val read = at("2026-12-04 12:00:00")
        val hour = AwardsTabModel.RESULT_MAX_AGE_MS
        assertEquals(60L * 60 * 1000, hour)
        assertFalse(AwardsTabModel.isStale(k, read, k, read))
        assertFalse(AwardsTabModel.isStale(k, read, k, read + hour - 1))
        // A workout stamped ahead (a skewed clock) starts counting mid-day with the key unchanged: the age catches it.
        assertTrue(AwardsTabModel.isStale(k, read, k, read + hour))
        assertTrue(AwardsTabModel.isStale(k, read, k, read - 1))
        // Any key change, or no read yet, is stale at once.
        val kg = AwardsTabModel.loadKey("u1", Calendar.MONDAY, "KG", read, ny)
        assertTrue(AwardsTabModel.isStale(k, read, kg, read))
        assertTrue(AwardsTabModel.isStale(null, read, k, read))
    }

    @Test
    fun `the check waits for the result's expiry when that comes before midnight`() {
        val slack = AwardsTabModel.BOUNDARY_SLACK_MS
        // Read at 12:00, checked at 12:40: 20 minutes to expiry, not a full hour more.
        assertEquals(20L * 60 * 1000 + slack, AwardsTabModel.reloadWaitMs(at("2026-12-04 12:40:00"), ny, at("2026-12-04 12:00:00")))
        // Midnight first: read at 23:20, checked at 23:30.
        assertEquals(30L * 60 * 1000 + slack, AwardsTabModel.reloadWaitMs(at("2026-12-04 23:30:00"), ny, at("2026-12-04 23:20:00")))
        // Already expired: the floor, never a spin.
        assertEquals(
            AwardsTabModel.MIN_RELOAD_WAIT_MS + slack,
            AwardsTabModel.reloadWaitMs(at("2026-12-04 13:30:00"), ny, at("2026-12-04 12:00:00"))
        )
        // The clock stepped back before the read: the day check's hour bounds it (the check itself reloads at once).
        assertEquals(
            AwardsTabModel.MAX_RELOAD_WAIT_MS + slack,
            AwardsTabModel.reloadWaitMs(at("2026-12-04 11:00:00"), ny, at("2026-12-04 12:00:00"))
        )
    }

    @Test
    fun `a fall-back past midnight doesn't make the day check spin`() {
        // America/St_Johns, 2010-11-07: 00:01 NDT went back to 23:01 NST on Nov 6, so Nov 7 00:00 first
        // happened just before the change. Ten minutes after it, the local date is Nov 6 again.
        val stJohns = TimeZone.getTimeZone("America/St_Johns")
        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse("2010-11-07T02:41:00Z")!!.time
        assertEquals(20101106, HistoryCalendar.dayKey(now, stJohns))
        assertTrue(AwardsTabModel.nextDayStartMs(now, stJohns) <= now, "precondition: the first Nov 7 midnight is past")
        assertEquals(AwardsTabModel.PAST_MIDNIGHT_WAIT_MS, AwardsTabModel.reloadWaitMs(now, stJohns, loadedAtMs = now))
        // An expiry due sooner than that still wins.
        assertEquals(
            10_000L + AwardsTabModel.BOUNDARY_SLACK_MS,
            AwardsTabModel.reloadWaitMs(now, stJohns, loadedAtMs = now - AwardsTabModel.RESULT_MAX_AGE_MS + 10_000L)
        )
    }

    @Test
    fun `weeks are singular for one`() {
        assertEquals("1 week", AwardsTabModel.weeks(1))
        assertEquals("2 weeks", AwardsTabModel.weeks(2))
        assertEquals("1,040 weeks", AwardsTabModel.weeks(1_040))
    }
}
