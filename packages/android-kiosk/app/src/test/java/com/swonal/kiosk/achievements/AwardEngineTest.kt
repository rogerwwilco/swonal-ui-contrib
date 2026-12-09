package com.swonal.kiosk.achievements

import com.swonal.kiosk.history.HistoryCalendar
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.TimeZone

class AwardEngineTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private val ny: TimeZone = TimeZone.getTimeZone("America/New_York")
    private val stJohns: TimeZone = TimeZone.getTimeZone("America/St_Johns")
    private val sun = Calendar.SUNDAY
    private val mon = Calendar.MONDAY

    private fun ms(y: Int, m: Int, d: Int, h: Int = 12, min: Int = 0, tz: TimeZone = utc): Long =
        Calendar.getInstance(tz, Locale.US).apply {
            clear()
            set(y, m - 1, d, h, min)
        }.timeInMillis

    private val farFuture = ms(2035, 1, 1)

    /** 2026-01-04 12:00 UTC, a Sunday. */
    private val base = ms(2026, 1, 4)
    private val dayMs = 24L * 60 * 60 * 1000

    /** Noon UTC [n] days after [base] (plus [minutes]). */
    private fun day(n: Int, minutes: Int = 0): Long = base + n * dayMs + minutes * 60_000L

    private fun epochDay(y: Int, m: Int, d: Int): Long = ms(y, m, d, 0, 0, utc) / dayMs

    private fun wo(
        id: String,
        start: Long,
        reps: Long = 10,
        volume: Double = 100.0,
        prs: Int = 0,
        heaviest: Double? = null,
        exercises: Set<String> = setOf("bench"),
        groups: Set<String?> = setOf("Chest"),
        modes: Set<String> = emptySet(),
        partner: Long? = null
    ) = AwardWorkout(id, start, 1, reps, volume, prs, heaviest, exercises, groups, modes, partner)

    /** Fixture session id with ASCII digits whatever the default locale. */
    private fun fixtureId(pattern: String, n: Int): String = String.format(Locale.ROOT, pattern, n)

    private fun inputs(ws: List<AwardWorkout>, weekStart: Int = sun, tz: TimeZone = utc, now: Long = farFuture) =
        AwardInputs(ws, weekStart, tz, now)

    private fun compute(ws: List<AwardWorkout>, weekStart: Int = sun, tz: TimeZone = utc, now: Long = farFuture) =
        AwardEngine.compute(inputs(ws, weekStart, tz, now))

    private fun AwardState.of(id: AwardId): List<EarnedAward> = earned.filter { it.id == id }

    private fun AwardState.tiers(id: AwardId): List<Int> = of(id).map { it.tier }

    private fun AwardState.progressOf(id: AwardId): AwardProgress? = progress.firstOrNull { it.id == id }

    private val seven = setOf<String?>("chest", "Back", "SHOULDERS", "arms", "core", "legs", "Legs / Posterior")

    // ---- Catalog ------------------------------------------------------------------------------

    @Test
    fun `catalog holds the agreed numbers`() {
        fun check(l: AwardCatalog.Ladder, t: LongArray, p: IntArray, step: Long?) {
            assertEquals(t.size, l.tierCount, "${l.id} tier count")
            assertArrayEquals(t, LongArray(l.tierCount) { l.thresholdOf(it + 1)!! }, "${l.id} thresholds")
            assertArrayEquals(p, IntArray(l.tierCount) { l.pointsOf(it + 1)!! }, "${l.id} points")
            assertEquals(step, l.endlessStep, "${l.id} endless step")
        }
        check(
            AwardCatalog.TOTAL_WEIGHT,
            longArrayOf(10_000, 100_000, 500_000, 1_000_000, 2_500_000, 5_000_000),
            intArrayOf(10, 25, 75, 100, 150, 250),
            1_000_000
        )
        check(AwardCatalog.WORKOUTS, longArrayOf(1, 10, 50, 100, 250, 500), intArrayOf(10, 25, 75, 100, 150, 250), 100)
        check(AwardCatalog.WEEKLY_STREAK, longArrayOf(4, 12, 26, 52), intArrayOf(25, 75, 150, 250), 26)
        check(AwardCatalog.PRS_SET, longArrayOf(10, 50, 100, 250), intArrayOf(25, 75, 150, 250), 100)
        check(AwardCatalog.EXERCISES_TRIED, longArrayOf(5, 15, 30, 50), intArrayOf(10, 25, 75, 150), null)
        check(AwardCatalog.REPS, longArrayOf(1_000, 10_000, 50_000, 100_000), intArrayOf(25, 75, 150, 250), 50_000)
        check(AwardCatalog.HEAVY_HITTER, longArrayOf(100, 150, 200), intArrayOf(25, 50, 100), null)
        assertEquals(250, AwardCatalog.ENDLESS_POINTS)
        assertEquals(AwardId.entries.take(7), AwardCatalog.LADDERS.map { it.id })
        assertEquals(15, AwardCatalog.badgePoints(AwardId.PR_HAUL))
        assertEquals(5, AwardCatalog.badgePoints(AwardId.BIG_DAY))
        assertEquals(50, AwardCatalog.badgePoints(AwardId.WORK_IN))
        assertEquals(15, AwardCatalog.badgePoints(AwardId.FULL_BODY_WEEK))
        assertEquals(25, AwardCatalog.badgePoints(AwardId.COMEBACK))
        assertEquals(10, AwardCatalog.badgePoints(AwardId.STRONG_WEEK))
        assertEquals(50, AwardCatalog.badgePoints(AwardId.MODE_EXPLORER))
        assertEquals(3, AwardCatalog.PR_HAUL_PRS)
        assertEquals(10_000.0, AwardCatalog.BIG_DAY_LB)
        assertEquals(10, AwardCatalog.WORK_IN_WORKOUTS)
        assertEquals(35L, AwardCatalog.COMEBACK_GAP_DAYS)
        assertEquals(2, AwardCatalog.STRONG_WEEK_DAYS)
        assertEquals(setOf("eccentric", "chains", "smart_flex", "spotter", "burnout"), AwardCatalog.EXPLORER_MODES)
        assertEquals(setOf("Chest", "Back", "Shoulders", "Arms", "Core", "Legs (squat)", "Legs (hinge)"), AwardCatalog.FULL_BODY_GROUPS)
    }

    @Test
    fun `endless thresholds continue from the top tier`() {
        assertEquals(6_000_000L, AwardCatalog.TOTAL_WEIGHT.thresholdOf(7))
        assertEquals(7_000_000L, AwardCatalog.TOTAL_WEIGHT.thresholdOf(8))
        assertEquals(600L, AwardCatalog.WORKOUTS.thresholdOf(7))
        assertEquals(78L, AwardCatalog.WEEKLY_STREAK.thresholdOf(5))
        assertEquals(104L, AwardCatalog.WEEKLY_STREAK.thresholdOf(6))
        assertEquals(150_000L, AwardCatalog.REPS.thresholdOf(5))
        assertEquals(350L, AwardCatalog.PRS_SET.thresholdOf(5))
        assertNull(AwardCatalog.EXERCISES_TRIED.thresholdOf(5))
        assertNull(AwardCatalog.HEAVY_HITTER.thresholdOf(4))
        assertNull(AwardCatalog.WORKOUTS.thresholdOf(0))
        assertNull(AwardCatalog.WORKOUTS.thresholdOf(6 + AwardCatalog.MAX_ENDLESS_REPEATS + 1))
        assertEquals(250, AwardCatalog.TOTAL_WEIGHT.pointsOf(7))
        assertEquals(10, AwardCatalog.TOTAL_WEIGHT.pointsOf(1))
        // Points exist exactly where a threshold does.
        assertNull(AwardCatalog.EXERCISES_TRIED.pointsOf(5))
        assertNull(AwardCatalog.WORKOUTS.pointsOf(0))
        assertNull(AwardCatalog.WORKOUTS.pointsOf(6 + AwardCatalog.MAX_ENDLESS_REPEATS + 1))
        assertEquals(250, AwardCatalog.WORKOUTS.pointsOf(6 + AwardCatalog.MAX_ENDLESS_REPEATS))
    }

    @Test
    fun `a ladder keeps its own copy of the tiers`() {
        val t = longArrayOf(5, 10)
        val p = intArrayOf(1, 2)
        val ladder = AwardCatalog.Ladder(AwardId.REPS, t, p, endlessStep = 5)
        t[0] = 99
        p[0] = 99
        assertEquals(5L, ladder.thresholdOf(1))
        assertEquals(1, ladder.pointsOf(1))
        assertEquals(2, ladder.tierCount)
        assertEquals(15L, ladder.thresholdOf(3))
    }

    @Test
    fun `catalog rejects malformed ladders and ladder ids as badges`() {
        assertThrows<IllegalArgumentException> { AwardCatalog.Ladder(AwardId.REPS, longArrayOf(1, 2), intArrayOf(1), null) }
        assertThrows<IllegalArgumentException> { AwardCatalog.Ladder(AwardId.REPS, longArrayOf(), intArrayOf(), null) }
        assertThrows<IllegalArgumentException> { AwardCatalog.Ladder(AwardId.REPS, longArrayOf(5, 5), intArrayOf(1, 2), null) }
        assertThrows<IllegalArgumentException> { AwardCatalog.Ladder(AwardId.REPS, longArrayOf(5, 6), intArrayOf(1, -2), null) }
        assertThrows<IllegalArgumentException> { AwardCatalog.Ladder(AwardId.REPS, longArrayOf(5, 6), intArrayOf(1, 2), 0) }
        for (ladder in AwardCatalog.LADDERS) {
            assertThrows<IllegalArgumentException> { AwardCatalog.badgePoints(ladder.id) }
        }
    }

    // ---- Ladders ------------------------------------------------------------------------------

    /** Workouts whose ladder [id] metric equals [value]. */
    private fun build(id: AwardId, value: Double): List<AwardWorkout> = when (id) {
        AwardId.TOTAL_WEIGHT -> listOf(wo("w", day(0), volume = value))
        AwardId.WORKOUTS -> (0 until value.toInt()).map { wo(fixtureId("w%04d", it), day(it)) }
        AwardId.WEEKLY_STREAK -> (0 until value.toInt()).map { wo(fixtureId("w%04d", it), day(7 * it)) }
        AwardId.PRS_SET -> listOf(wo("w", day(0), prs = value.toInt()))
        AwardId.EXERCISES_TRIED -> listOf(wo("w", day(0), exercises = (1..value.toInt()).map { "e$it" }.toSet()))
        AwardId.REPS -> listOf(wo("w", day(0), reps = value.toLong()))
        AwardId.HEAVY_HITTER -> listOf(wo("w", day(0), heaviest = value))
        else -> error("not a ladder")
    }

    @Test
    fun `every ladder tier is earned exactly at its threshold and not just below`() {
        for (ladder in AwardCatalog.LADDERS) {
            val fractional = ladder.id == AwardId.TOTAL_WEIGHT || ladder.id == AwardId.HEAVY_HITTER
            for (tier in 1..ladder.tierCount) {
                val t = ladder.thresholdOf(tier)!!
                val at = compute(build(ladder.id, t.toDouble()))
                assertEquals((1..tier).toList(), at.tiers(ladder.id), "${ladder.id} at $t")
                assertEquals(t, at.of(ladder.id).last().threshold)
                assertEquals(ladder.pointsOf(tier), at.of(ladder.id).last().points)
                val below = compute(build(ladder.id, if (fractional) t - 0.01 else t - 1.0))
                assertEquals((1 until tier).toList(), below.tiers(ladder.id), "${ladder.id} below $t")
                if (fractional) {
                    // Summed float noise just under the threshold still counts.
                    assertEquals((1..tier).toList(), compute(build(ladder.id, t - 1e-9)).tiers(ladder.id))
                }
            }
        }
    }

    @Test
    fun `summed float noise reaches the threshold`() {
        val parts = listOf(9_999.4, 0.3, 0.3)
        assertTrue(parts.sum() < 10_000.0) // 9999.999999999998
        val ws = parts.mapIndexed { i, v -> wo("w$i", day(i), volume = v) }
        assertEquals(listOf("w2"), compute(ws).of(AwardId.TOTAL_WEIGHT).map { it.sessionId })
    }

    @Test
    fun `endless repeats follow the top tier`() {
        assertEquals((1..6).toList(), compute(build(AwardId.TOTAL_WEIGHT, 5_999_999.0)).tiers(AwardId.TOTAL_WEIGHT))
        val six = compute(build(AwardId.TOTAL_WEIGHT, 6_000_000.0)).of(AwardId.TOTAL_WEIGHT).last()
        assertEquals(7, six.tier)
        assertEquals(6_000_000L, six.threshold)
        assertEquals(250, six.points)
        val eight = compute(build(AwardId.TOTAL_WEIGHT, 8_000_000.0)).of(AwardId.TOTAL_WEIGHT)
        assertEquals(listOf(6_000_000L, 7_000_000L, 8_000_000L), eight.drop(6).map { it.threshold })

        assertEquals(6, compute(build(AwardId.WORKOUTS, 599.0)).of(AwardId.WORKOUTS).size)
        val w600 = compute(build(AwardId.WORKOUTS, 600.0)).of(AwardId.WORKOUTS).last()
        assertEquals(7 to 600L, w600.tier to w600.threshold)
        assertEquals("w0599", w600.sessionId)

        assertEquals(4, compute(build(AwardId.WEEKLY_STREAK, 77.0)).of(AwardId.WEEKLY_STREAK).size)
        val s78 = compute(build(AwardId.WEEKLY_STREAK, 78.0)).of(AwardId.WEEKLY_STREAK).last()
        assertEquals(5 to 78L, s78.tier to s78.threshold)
        assertEquals(250, s78.points)

        assertEquals(150_000L, compute(build(AwardId.REPS, 150_000.0)).of(AwardId.REPS).last().threshold)
        assertEquals(350L, compute(build(AwardId.PRS_SET, 350.0)).of(AwardId.PRS_SET).last().threshold)
        // Ladders without an endless step stop at their top tier.
        assertEquals((1..4).toList(), compute(build(AwardId.EXERCISES_TRIED, 80.0)).tiers(AwardId.EXERCISES_TRIED))
        assertEquals((1..3).toList(), compute(build(AwardId.HEAVY_HITTER, 400.0)).tiers(AwardId.HEAVY_HITTER))
    }

    @Test
    fun `corrupt totals are bounded`() {
        val huge = compute(listOf(wo("w", day(0), volume = 1e15)))
        assertEquals(6 + AwardCatalog.MAX_ENDLESS_REPEATS, huge.of(AwardId.TOTAL_WEIGHT).size)
        assertNull(huge.progressOf(AwardId.TOTAL_WEIGHT))
        val bad = compute(
            listOf(
                wo("a", day(0), volume = Double.NaN, heaviest = Double.NaN),
                wo("b", day(1), volume = Double.POSITIVE_INFINITY, heaviest = Double.POSITIVE_INFINITY),
                wo("c", day(2), volume = 10_000.0, heaviest = 120.0)
            )
        )
        assertEquals(listOf("c"), bad.of(AwardId.TOTAL_WEIGHT).map { it.sessionId })
        assertEquals(listOf("c"), bad.of(AwardId.BIG_DAY).map { it.sessionId })
        assertEquals(listOf("c"), bad.of(AwardId.HEAVY_HITTER).map { it.sessionId })
    }

    @Test
    fun `one workout can cross several tiers, ordered by id then tier`() {
        val s = compute(listOf(wo("big", day(0), volume = 150_000.0, prs = 3, reps = 1_000)))
        assertEquals(
            listOf(
                AwardId.TOTAL_WEIGHT to 1, AwardId.TOTAL_WEIGHT to 2, AwardId.WORKOUTS to 1, AwardId.REPS to 1,
                AwardId.PR_HAUL to 1, AwardId.BIG_DAY to 1
            ),
            s.earned.map { it.id to it.tier }
        )
        assertTrue(s.earned.all { it.sessionId == "big" && it.sessionStartMs == day(0) })
        assertEquals(10 + 25 + 10 + 25 + 15 + 5, s.score)
    }

    @Test
    fun `week awards sort into id order within their workout`() {
        // w3 is the first workout of the 4th week in a row, a new heaviest and the 7th group of its week.
        val ws = listOf(
            wo("w0", day(0)), wo("w1", day(7)), wo("w2", day(14)),
            wo("w3", day(21), heaviest = 120.0, groups = seven)
        )
        assertEquals(
            listOf(AwardId.WEEKLY_STREAK, AwardId.HEAVY_HITTER, AwardId.FULL_BODY_WEEK),
            compute(ws).earned.filter { it.sessionId == "w3" }.map { it.id }
        )
        // A comeback workout that also completes the week's groups: Full-body week is declared first.
        val comeback = compute(listOf(wo("old", day(0)), wo("x", day(35), groups = seven)))
        assertEquals(listOf(AwardId.FULL_BODY_WEEK, AwardId.COMEBACK), comeback.earned.filter { it.sessionId == "x" }.map { it.id })
        // Strong week is declared after Full-body week.
        val back = compute(
            listOf(wo("old", day(0)), wo("x", day(35), groups = setOf("Chest")), wo("y", day(36), groups = seven))
        )
        assertEquals(listOf(AwardId.FULL_BODY_WEEK, AwardId.STRONG_WEEK), back.earned.filter { it.sessionId == "y" }.map { it.id })
    }

    @Test
    fun `a tier is earned once even if a total later drops`() {
        val s = compute(listOf(wo("a", day(0), volume = 10_000.0), wo("b", day(1), volume = -50.0), wo("c", day(2), volume = 60.0)))
        assertEquals(listOf("a"), s.of(AwardId.TOTAL_WEIGHT).map { it.sessionId })
    }

    @Test
    fun `heavy hitter needs a heaviest set`() {
        val none = compute(listOf(wo("a", day(0), heaviest = null)))
        assertTrue(none.of(AwardId.HEAVY_HITTER).isEmpty())
        assertEquals(AwardProgress(AwardId.HEAVY_HITTER, 0.0, 100.0), none.progressOf(AwardId.HEAVY_HITTER))
        val later = compute(listOf(wo("a", day(0), heaviest = 90.0), wo("b", day(1), heaviest = 155.0), wo("c", day(2), heaviest = 120.0)))
        assertEquals(listOf("b" to 1, "b" to 2), later.of(AwardId.HEAVY_HITTER).map { it.sessionId to it.tier })
        assertEquals(AwardProgress(AwardId.HEAVY_HITTER, 155.0, 200.0), later.progressOf(AwardId.HEAVY_HITTER))
    }

    @Test
    fun `bodyweight and 0-rep sets never make a heavy hitter but still count elsewhere`() {
        val rows = listOf(
            AwardSetRow("1", "pullup", 250.0, 5, 0.0, "eccentric", "Back", bodyweight = true, isPr = false),
            AwardSetRow("2", "deadlift", 210.0, 0, 0.0, " Chains", "Legs / Posterior", bodyweight = false, isPr = false)
        )
        val s = compute(listOf(awardWorkoutOf("s", day(0), rows, null)!!), now = day(1))
        assertTrue(s.of(AwardId.HEAVY_HITTER).isEmpty())
        assertEquals(setOf("eccentric", "chains"), s.modesUsed)
        assertEquals(setOf("Back", "Legs (hinge)"), s.fullBodyGroupsThisWeek)
        assertEquals(AwardProgress(AwardId.EXERCISES_TRIED, 2.0, 5.0), s.progressOf(AwardId.EXERCISES_TRIED))
    }

    // ---- Per-workout badges -------------------------------------------------------------------

    @Test
    fun `PR haul and big day repeat once per qualifying workout`() {
        val s = compute(
            listOf(
                wo("a", day(0), prs = 2, volume = 9_999.99),
                wo("b", day(1), prs = 3, volume = 10_000.0 - 1e-9),
                wo("c", day(2), prs = 7, volume = 25_000.0)
            )
        )
        assertEquals(listOf("b" to 1, "c" to 2), s.of(AwardId.PR_HAUL).map { it.sessionId to it.tier })
        assertEquals(listOf("b" to 1, "c" to 2), s.of(AwardId.BIG_DAY).map { it.sessionId to it.tier })
        assertTrue(s.of(AwardId.PR_HAUL).all { it.threshold == null && it.weekKey == null && it.points == 15 })
    }

    @Test
    fun `work-in is earned once, at the 10th partner workout`() {
        val ws = (0 until 12).map { i -> wo(fixtureId("w%02d", i), day(i), partner = if (i == 3) null else day(i) + 1) }
        val nine = compute(ws.take(10))
        assertTrue(nine.of(AwardId.WORK_IN).isEmpty())
        assertEquals(9, nine.partnerWorkouts)
        assertEquals(AwardProgress(AwardId.WORK_IN, 9.0, 10.0), nine.progressOf(AwardId.WORK_IN))
        val all = compute(ws)
        assertEquals(listOf("w10"), all.of(AwardId.WORK_IN).map { it.sessionId })
        assertEquals(11, all.partnerWorkouts)
        assertNull(all.progressOf(AwardId.WORK_IN))
    }

    @Test
    fun `mode explorer needs all five built-in modes, once`() {
        val ws = listOf(
            wo("a", day(0), modes = setOf("eccentric", "chains")),
            wo("b", day(1), modes = setOf("spotter", "experimental_wave")),
            wo("c", day(2), modes = setOf("smart_flex", "burnout")),
            wo("d", day(3), modes = AwardCatalog.EXPLORER_MODES)
        )
        val partial = compute(ws.take(2))
        assertEquals(setOf("eccentric", "chains", "spotter"), partial.modesUsed)
        assertEquals(AwardProgress(AwardId.MODE_EXPLORER, 3.0, 5.0), partial.progressOf(AwardId.MODE_EXPLORER))
        val s = compute(ws)
        assertEquals(listOf("c"), s.of(AwardId.MODE_EXPLORER).map { it.sessionId })
        assertNull(s.progressOf(AwardId.MODE_EXPLORER))
    }

    // ---- Weeks --------------------------------------------------------------------------------

    @Test
    fun `week start decides which days share a week`() {
        // day(6) is a Saturday, day(7) the Sunday after.
        val ws = listOf(wo("sat", day(6)), wo("sunday", day(7)))
        val now = day(7, 60) // Sunday 13:00
        val sundayStart = compute(ws, weekStart = sun, now = now)
        assertTrue(sundayStart.of(AwardId.STRONG_WEEK).isEmpty())
        assertEquals(HistoryCalendar.Streak(2, 2), sundayStart.streak)
        val mondayStart = compute(ws, weekStart = mon, now = now)
        assertEquals(listOf("sunday"), mondayStart.of(AwardId.STRONG_WEEK).map { it.sessionId })
        assertEquals(epochDay(2026, 1, 5), mondayStart.of(AwardId.STRONG_WEEK).single().weekKey)
        assertEquals(HistoryCalendar.Streak(1, 1), mondayStart.streak)
        assertEquals(2, mondayStart.strongWeekDaysThisWeek)
        assertNull(mondayStart.progressOf(AwardId.STRONG_WEEK))
    }

    @Test
    fun `strong week counts different days, once per week`() {
        val s = compute(
            listOf(
                wo("a", day(0)), wo("a2", day(0, 60)), // same day twice: not strong yet
                wo("b", day(2)), wo("c", day(3)),       // second day: strong
                wo("d", day(8)), wo("e", day(10))       // next week: strong again
            )
        )
        assertEquals(listOf("b" to 1, "e" to 2), s.of(AwardId.STRONG_WEEK).map { it.sessionId to it.tier })
        assertEquals(listOf(epochDay(2026, 1, 4), epochDay(2026, 1, 11)), s.of(AwardId.STRONG_WEEK).map { it.weekKey })
    }

    @Test
    fun `weeks follow local time across DST in New York`() {
        fun nyAt(m: Int, d: Int, h: Int, min: Int) = ms(2026, m, d, h, min, ny)
        // Sunday 00:30 each week around the March 8 spring-forward: four weeks in a row.
        val march = listOf(nyAt(2, 22, 0, 30), nyAt(3, 1, 0, 30), nyAt(3, 8, 0, 30), nyAt(3, 15, 0, 30))
            .mapIndexed { i, t -> wo("m$i", t) }
        val s = compute(march, tz = ny, now = nyAt(3, 16, 12, 0))
        assertEquals(HistoryCalendar.Streak(4, 4), s.streak)
        val tier = s.of(AwardId.WEEKLY_STREAK).single()
        assertEquals("m3" to epochDay(2026, 3, 15), tier.sessionId to tier.weekKey)

        // Saturday 23:30 and Sunday 23:00 are different Sunday-start weeks in New York, but Sunday and
        // Monday of one week in UTC.
        val edge = listOf(wo("sat", nyAt(3, 7, 23, 30)), wo("sun", nyAt(3, 8, 23, 0)))
        assertTrue(compute(edge, tz = ny).of(AwardId.STRONG_WEEK).isEmpty())
        assertEquals(1, compute(edge, tz = utc).of(AwardId.STRONG_WEEK).size)

        // November 1 fall-back: 01:30 happens twice on the same day; Saturday the 7th is still that week.
        val hourMs = 60 * 60_000L
        val laterOneThirty = nyAt(11, 1, 1, 30) // Calendar resolves the repeated hour to its second pass (EST)
        val clock = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = ny }
        assertEquals("2026-11-01 01:30", clock.format(laterOneThirty - hourMs))
        assertEquals("2026-11-01 01:30", clock.format(laterOneThirty))
        val nov = listOf(
            wo("oct31", nyAt(10, 31, 23, 30)),
            wo("nov1a", laterOneThirty - hourMs), // first 01:30 (EDT)
            wo("nov1b", laterOneThirty), // second 01:30 (EST)
            wo("nov7", nyAt(11, 7, 23, 30))
        )
        val f = compute(nov, tz = ny, now = nyAt(11, 8, 12, 0))
        assertEquals(listOf("nov7"), f.of(AwardId.STRONG_WEEK).map { it.sessionId })
        assertEquals(epochDay(2026, 11, 1), f.of(AwardId.STRONG_WEEK).single().weekKey)
        assertEquals(HistoryCalendar.Streak(2, 2), f.streak)
    }

    @Test
    fun `future-dated workouts count for ladders and per-workout badges but not weeks`() {
        val now = day(15)
        val ws = listOf(
            wo("a", day(0)), wo("b", day(7)), wo("c", day(14)),
            wo("f1", day(21), prs = 3), wo("f2", day(22)), wo("f3", day(16))
        )
        val s = compute(ws, now = now)
        assertEquals(AwardProgress(AwardId.WORKOUTS, 6.0, 10.0), s.progressOf(AwardId.WORKOUTS))
        assertEquals(listOf("f1"), s.of(AwardId.PR_HAUL).map { it.sessionId })
        assertEquals(HistoryCalendar.Streak(3, 3), s.streak)
        assertTrue(s.of(AwardId.WEEKLY_STREAK).isEmpty())
        assertTrue(s.of(AwardId.STRONG_WEEK).isEmpty()) // f3 is later this week, f1/f2 next week
        assertTrue(s.thisWeekHasWorkout)
        assertEquals(1, s.strongWeekDaysThisWeek)
        // Once reached, they count.
        val later = compute(ws, now = day(23))
        assertEquals(listOf("f3", "f2"), later.of(AwardId.STRONG_WEEK).map { it.sessionId })
        assertEquals(listOf("f1"), later.of(AwardId.WEEKLY_STREAK).map { it.sessionId })
    }

    @Test
    fun `comeback after four empty weeks, not three, and not the first workout`() {
        val four = compute(listOf(wo("a", day(0)), wo("back", day(35)), wo("back2", day(36))))
        val c = four.of(AwardId.COMEBACK).single()
        assertEquals("back" to epochDay(2026, 2, 8), c.sessionId to c.weekKey)
        assertEquals(25, c.points)
        assertTrue(compute(listOf(wo("a", day(0)), wo("b", day(28)))).of(AwardId.COMEBACK).isEmpty())
        assertTrue(compute(listOf(wo("first", day(100)))).of(AwardId.COMEBACK).isEmpty())
        // Calendar weeks, not days: Saturday of week 0 to Sunday of week 5 is four empty weeks.
        assertEquals(1, compute(listOf(wo("sat", day(6)), wo("sun", day(35)))).of(AwardId.COMEBACK).size)
        // Repeats.
        val twice = compute(listOf(wo("a", day(0)), wo("b", day(35)), wo("c", day(105))))
        assertEquals(listOf("b" to 1, "c" to 2), twice.of(AwardId.COMEBACK).map { it.sessionId to it.tier })
    }

    @Test
    fun `full-body week needs all seven named groups in one week`() {
        val one = compute(listOf(wo("a", day(1), groups = seven)))
        assertEquals(listOf("a"), one.of(AwardId.FULL_BODY_WEEK).map { it.sessionId })
        // Spread over a week: earned by the workout adding the 7th group.
        val spread = compute(
            listOf(
                wo("a", day(0), groups = setOf("Chest", "Back", "Shoulders")),
                wo("b", day(2), groups = setOf("Arms", "Core", "Legs")),
                wo("c", day(4), groups = setOf("Legs / Posterior")),
                wo("d", day(5), groups = seven)
            )
        )
        assertEquals(listOf("c"), spread.of(AwardId.FULL_BODY_WEEK).map { it.sessionId })
        // Custom groups map to Other and never complete it.
        val sixAndOther = setOf("Chest", "Back", "Shoulders", "Arms", "Core", "Legs", "Glutes", null, "Cardio")
        val custom = compute(listOf(wo("a", day(1), groups = sixAndOther)))
        assertTrue(custom.of(AwardId.FULL_BODY_WEEK).isEmpty())
        val otherOnly = compute(
            (0 until 7).map { wo("o$it", day(it), groups = setOf("Glutes", null, "Cardio", "Mobility")) },
            now = day(6)
        )
        assertTrue(otherOnly.of(AwardId.FULL_BODY_WEEK).isEmpty())
        assertEquals(emptySet<String>(), otherOnly.fullBodyGroupsThisWeek)
        // Not across a week boundary (day(6) Saturday, day(7) Sunday).
        val split = compute(
            listOf(
                wo("a", day(6), groups = setOf("Chest", "Back", "Shoulders")),
                wo("b", day(7), groups = setOf("Arms", "Core", "Legs", "Legs / Posterior"))
            )
        )
        assertTrue(split.of(AwardId.FULL_BODY_WEEK).isEmpty())
        // Weekly repeat.
        val weekly = compute(listOf(wo("a", day(0), groups = seven), wo("b", day(7), groups = seven)))
        assertEquals(listOf(1, 2), weekly.tiers(AwardId.FULL_BODY_WEEK))
    }

    @Test
    fun `this-week fields describe only the week holding now`() {
        val ws = listOf(wo("a", day(7), groups = setOf("Chest", "Glutes")), wo("b", day(8), groups = setOf("Back")))
        val inWeek = compute(ws, now = day(9))
        assertTrue(inWeek.thisWeekHasWorkout)
        assertEquals(2, inWeek.strongWeekDaysThisWeek)
        assertEquals(setOf("Chest", "Back"), inWeek.fullBodyGroupsThisWeek)
        assertEquals(AwardProgress(AwardId.FULL_BODY_WEEK, 2.0, 7.0), inWeek.progressOf(AwardId.FULL_BODY_WEEK))
        assertNull(inWeek.progressOf(AwardId.STRONG_WEEK))
        val nextWeek = compute(ws, now = day(15))
        assertFalse(nextWeek.thisWeekHasWorkout)
        assertEquals(0, nextWeek.strongWeekDaysThisWeek)
        assertEquals(emptySet<String>(), nextWeek.fullBodyGroupsThisWeek)
        assertEquals(AwardProgress(AwardId.STRONG_WEEK, 0.0, 2.0), nextWeek.progressOf(AwardId.STRONG_WEEK))
        assertEquals(HistoryCalendar.Streak(1, 1), nextWeek.streak)
        assertEquals(AwardProgress(AwardId.WEEKLY_STREAK, 1.0, 4.0), nextWeek.progressOf(AwardId.WEEKLY_STREAK))
    }

    @Test
    fun `streak tiers use the longest run and the first workout of the week that made it`() {
        // Run of 4 (weeks 0..3), gap, run of 2. Week 3 has two workouts; the first earns the tier.
        val ws = listOf(
            wo("w0", day(0)), wo("w1", day(7)), wo("w2", day(14)), wo("w3a", day(22)), wo("w3b", day(23)),
            wo("w5", day(35)), wo("w6", day(42))
        )
        val s = compute(ws, now = day(43))
        val tier = s.of(AwardId.WEEKLY_STREAK).single()
        assertEquals("w3a" to day(22), tier.sessionId to tier.sessionStartMs)
        assertEquals(4L, tier.threshold)
        assertEquals(HistoryCalendar.Streak(2, 4), s.streak)
        assertEquals(AwardProgress(AwardId.WEEKLY_STREAK, 2.0, 12.0), s.progressOf(AwardId.WEEKLY_STREAK))
    }

    @Test
    fun `engine's longest weekly run matches HistoryCalendar weeklyStreak`() {
        val zones = listOf(utc, ny, TimeZone.getTimeZone("Australia/Lord_Howe"), TimeZone.getTimeZone("Pacific/Apia"))
        val rnd = Random(20261206L)
        val runLengths = intArrayOf(1, 2, 3, 4, 5, 11, 12, 13, 25, 26, 27, 51, 52, 53, 77, 78, 79)
        repeat(60) { trial ->
            val tz = zones[trial % zones.size]
            val weekStart = 1 + rnd.nextInt(7)
            val ws = ArrayList<AwardWorkout>()
            var week = 0
            repeat(1 + rnd.nextInt(3)) {
                val len = runLengths[rnd.nextInt(runLengths.size)]
                repeat(len) {
                    repeat(1 + rnd.nextInt(3)) {
                        val t = base + week * 7 * dayMs + rnd.nextInt(7 * 24 * 60) * 60_000L
                        ws += wo("t$trial-${ws.size}", t)
                    }
                    week++
                }
                week += 1 + rnd.nextInt(3)
            }
            val now = base + (rnd.nextInt(week) + 1) * 7 * dayMs + rnd.nextInt(7 * 24 * 60) * 60_000L
            val shuffled = ws.shuffled(rnd)
            val s = compute(shuffled, weekStart = weekStart, tz = tz, now = now)

            val dayKeys = ws.filter { it.startMs <= now }.map { HistoryCalendar.dayKey(it.startMs, tz) }
            val history = HistoryCalendar.weeklyStreak(dayKeys, HistoryCalendar.dayKey(now, tz), weekStart)
            assertEquals(history, s.streak, "trial $trial")
            // The fold's own longest run earns exactly the tiers at or below History's longest.
            var expectedTiers = 0
            while ((AwardCatalog.WEEKLY_STREAK.thresholdOf(expectedTiers + 1) ?: Long.MAX_VALUE) <= history.longest) expectedTiers++
            assertEquals((1..expectedTiers).toList(), s.tiers(AwardId.WEEKLY_STREAK), "trial $trial longest ${history.longest}")
            val nextTier = AwardCatalog.WEEKLY_STREAK.thresholdOf(expectedTiers + 1)!!.toDouble()
            assertEquals(nextTier, s.progressOf(AwardId.WEEKLY_STREAK)!!.target)
            // Each tier lands on the first workout (in order) of its week.
            for (a in s.of(AwardId.WEEKLY_STREAK)) {
                val firstOfWeek = ws.filter { it.startMs <= now }
                    .filter { HistoryCalendar.weekStartEpochDay(HistoryCalendar.dayKey(it.startMs, tz), weekStart) == a.weekKey }
                    .minWithOrNull(compareBy<AwardWorkout> { it.startMs }.thenBy { it.sessionId })!!
                assertEquals(firstOfWeek.sessionId, a.sessionId)
            }
        }
    }

    @Test
    fun `a workout started exactly at now counts for the week`() {
        val s = compute(listOf(wo("a", day(0)), wo("b", day(2))), now = day(2))
        assertEquals(listOf("b"), s.of(AwardId.STRONG_WEEK).map { it.sessionId })
        assertTrue(compute(listOf(wo("a", day(0)), wo("b", day(2))), now = day(2) - 1).of(AwardId.STRONG_WEEK).isEmpty())
    }

    @Test
    fun `an out-of-range week start falls back like History`() {
        val ws = listOf(wo("sat", day(6)), wo("sun", day(7)))
        val fallback = HistoryCalendar.resolveWeekStart(0)
        assertEquals(compute(ws, weekStart = fallback, now = day(8)), compute(ws, weekStart = 0, now = day(8)))
        assertEquals(compute(ws, weekStart = fallback, now = day(8)), compute(ws, weekStart = 9, now = day(8)))
    }

    // ---- Local date stepping back (DST fall-back across midnight) ------------------------------

    /**
     * A zone whose UTC offset jumps from [before] to [after] at [atMs] (a negative jump steps local time
     * back). Only millis-to-fields is modelled (`getOffset(Long)`), which is all `HistoryCalendar.dayKey` uses.
     */
    private class JumpZone(private val atMs: Long, private val before: Int, private val after: Int) : TimeZone() {
        override fun getOffset(date: Long): Int = if (date < atMs) before else after
        override fun getOffset(era: Int, year: Int, month: Int, day: Int, dayOfWeek: Int, milliseconds: Int): Int = before
        override fun setRawOffset(offsetMillis: Int) = Unit
        override fun getRawOffset(): Int = before
        override fun useDaylightTime(): Boolean = false
        override fun inDaylightTime(date: Date): Boolean = false
    }

    @Test
    fun `St John's 2010 fall-back steps back into last week without breaking this week`() {
        val wed = ms(2010, 11, 3, 15, 0) // Wednesday 12:30 NDT
        val sunday = ms(2010, 11, 7, 2, 30) + 30_000L // Sunday 00:00:30 NDT, just before the 00:01 fall-back
        val saturday = ms(2010, 11, 7, 3, 0) // 23:30 NST on Saturday the 6th, after the fall-back
        assertEquals(listOf(20101103, 20101107, 20101106), listOf(wed, sunday, saturday).map { HistoryCalendar.dayKey(it, stJohns) })
        val ws = listOf(
            wo("wed", wed, groups = setOf("Chest", "Back", "Shoulders")),
            wo("sun", sunday, groups = setOf("Arms")),
            wo("sat", saturday, groups = setOf("Arms", "Core", "Legs", "Legs / Posterior"))
        )
        val s = compute(ws, weekStart = sun, tz = stJohns, now = ms(2010, 11, 7, 3, 30))
        // The week of Oct 31 gets its second day and seventh group from the late Saturday workout, once each.
        val oct31 = epochDay(2010, 10, 31)
        assertEquals(listOf("sat" to oct31), s.of(AwardId.STRONG_WEEK).map { it.sessionId to it.weekKey })
        assertEquals(listOf("sat" to oct31), s.of(AwardId.FULL_BODY_WEEK).map { it.sessionId to it.weekKey })
        // Today is Sunday the 7th: this week holds only the 00:00:30 workout.
        assertTrue(s.thisWeekHasWorkout)
        assertEquals(1, s.strongWeekDaysThisWeek)
        assertEquals(setOf("Arms"), s.fullBodyGroupsThisWeek)
        assertEquals(HistoryCalendar.Streak(2, 2), s.streak)
        val keys = s.earned.map(AwardEngine::key)
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `a week visited again after a later week never awards twice`() {
        // Saturday (week A), Sunday (week B), then local time steps back two days into Friday (week A again).
        val zone = JumpZone(atMs = day(7, 120), before = 0, after = (-2 * dayMs).toInt())
        val ws = listOf(
            wo("a1", day(6), groups = seven),
            wo("b", day(7), groups = setOf("Chest")),
            wo("a2", day(7, 180), groups = seven)
        )
        assertEquals(listOf(20260110, 20260111, 20260109), ws.map { HistoryCalendar.dayKey(it.startMs, zone) })
        val s = compute(ws, weekStart = sun, tz = zone, now = day(7, 240))
        val weekA = epochDay(2026, 1, 4)
        assertEquals(listOf("a1" to weekA), s.of(AwardId.FULL_BODY_WEEK).map { it.sessionId to it.weekKey })
        assertEquals(listOf("a2" to weekA), s.of(AwardId.STRONG_WEEK).map { it.sessionId to it.weekKey })
        val keys = s.earned.map(AwardEngine::key)
        assertEquals(keys.size, keys.toSet().size)
        assertEquals(10 + 15 + 10, s.score) // Workouts tier 1, one Full-body week, one Strong week
        // Now is Friday of week A again (local), whose state includes both visits.
        assertTrue(s.thisWeekHasWorkout)
        assertEquals(2, s.strongWeekDaysThisWeek)
        assertEquals(AwardCatalog.FULL_BODY_GROUPS, s.fullBodyGroupsThisWeek)
        assertEquals(HistoryCalendar.Streak(1, 2), s.streak) // today is back in week A
    }

    @Test
    fun `an earlier unseen week joins two runs and the streak tier follows History`() {
        // Weeks 0, 1, 3, 4 in time order; then local time steps back 14 days into week 2, joining them into 5.
        val jumpDays = 14
        val zone = JumpZone(atMs = day(29), before = 0, after = (-jumpDays * dayMs).toInt())
        val ws = listOf(wo("w0", day(0)), wo("w1", day(7)), wo("w3", day(21)), wo("w4", day(28)), wo("x", day(30)))
        val dayKeys = ws.map { HistoryCalendar.dayKey(it.startMs, zone) }
        assertEquals(20260120, dayKeys.last()) // in week 2 (starting Jan 18), never seen before
        val now = day(31)
        val s = compute(ws, weekStart = sun, tz = zone, now = now)
        val history = HistoryCalendar.weeklyStreak(dayKeys, HistoryCalendar.dayKey(now, zone), sun)
        assertEquals(HistoryCalendar.Streak(3, 5), history)
        assertEquals(history, s.streak)
        val tier = s.of(AwardId.WEEKLY_STREAK).single()
        assertEquals("x" to epochDay(2026, 1, 18), tier.sessionId to tier.weekKey)
        assertEquals(AwardProgress(AwardId.WEEKLY_STREAK, history.current.toDouble(), 12.0), s.progressOf(AwardId.WEEKLY_STREAK))
        assertTrue(s.of(AwardId.COMEBACK).isEmpty())
        // The run ending at the latest week now counts the joined weeks: seven more weeks make it 12.
        val ws12 = ws + (1..7).map { k -> wo("n$k", day(28 + 7 * k + jumpDays, 60)) } // local Feb 1 + k weeks
        val later = day(200)
        val history12 = HistoryCalendar.weeklyStreak(
            ws12.map { HistoryCalendar.dayKey(it.startMs, zone) }, HistoryCalendar.dayKey(later, zone), sun
        )
        assertEquals(12, history12.longest)
        val s12 = compute(ws12, weekStart = sun, tz = zone, now = later)
        assertEquals(listOf("x" to 4L, "n7" to 12L), s12.of(AwardId.WEEKLY_STREAK).map { it.sessionId to it.threshold })
        assertEquals(26.0, s12.progressOf(AwardId.WEEKLY_STREAK)!!.target)
    }

    @Test
    fun `after an earlier week joins runs, the run continues from the latest week, not the longest`() {
        // Weeks 0, 1, 3, 4, 6 in time order; local time then steps back 24 days into week 2: longest 5,
        // but the run ending at week 6 is still 1. Seven more weeks make it 8, not 12.
        val jumpDays = 24 // an Int offset holds at most ~24.8 days
        val zone = JumpZone(atMs = day(42, 60), before = 0, after = (-jumpDays * dayMs).toInt())
        val before = listOf(wo("w0", day(0)), wo("w1", day(7)), wo("w3", day(21)), wo("w4", day(28)), wo("w6", day(42)))
        val x = wo("x", day(43)) // local day(19), week 2
        val after = (1..7).map { k -> wo("n$k", day(42 + 7 * k + jumpDays, 60)) } // local weeks 7..13
        val ws = before + x + after
        val now = day(200)
        val dayKeys = ws.map { HistoryCalendar.dayKey(it.startMs, zone) }
        assertEquals(20260123, dayKeys[5])
        assertEquals(8, HistoryCalendar.weeklyStreak(dayKeys, HistoryCalendar.dayKey(now, zone), sun).longest)
        val s = compute(ws, weekStart = sun, tz = zone, now = now)
        assertEquals(listOf("x" to 4L), s.of(AwardId.WEEKLY_STREAK).map { it.sessionId to it.threshold })
        assertEquals(12.0, s.progressOf(AwardId.WEEKLY_STREAK)!!.target)
    }

    @Test
    fun `an earlier unseen week that joins nothing is never a comeback and earns no tier`() {
        // Weeks 0 and 4, then local time steps back 15 days into week 2 (alone), then week 5.
        val zone = JumpZone(atMs = day(28, 60), before = 0, after = (-15 * dayMs).toInt())
        val ws = listOf(wo("w0", day(0)), wo("w4", day(28)), wo("lone", day(29)), wo("w5", day(50)))
        assertEquals(listOf(20260104, 20260201, 20260118, 20260208), ws.map { HistoryCalendar.dayKey(it.startMs, zone) })
        val s = compute(ws, weekStart = sun, tz = zone, now = day(51))
        assertTrue(s.of(AwardId.COMEBACK).isEmpty())
        assertTrue(s.of(AwardId.WEEKLY_STREAK).isEmpty())
        assertEquals(HistoryCalendar.Streak(2, 2), s.streak)
        assertEquals(AwardProgress(AwardId.WEEKLY_STREAK, 2.0, 4.0), s.progressOf(AwardId.WEEKLY_STREAK))
    }

    @Test
    fun `comeback is judged in time order when the date steps back`() {
        // St John's: last workout the week of Oct 3, then Sunday Nov 7 00:00:30 (5 weeks later: a comeback),
        // then the fall-back puts a workout on Saturday Nov 6 (week of Oct 31). The comeback stays on Sunday.
        val ws = listOf(
            wo("oct3", ms(2010, 10, 5, 15, 0)),
            wo("sun", ms(2010, 11, 7, 2, 30) + 30_000L),
            wo("sat", ms(2010, 11, 7, 3, 0))
        )
        val s = compute(ws, weekStart = sun, tz = stJohns, now = ms(2010, 11, 7, 3, 30))
        assertEquals(listOf("sun" to epochDay(2010, 11, 7)), s.of(AwardId.COMEBACK).map { it.sessionId to it.weekKey })
    }

    // ---- State shape --------------------------------------------------------------------------

    @Test
    fun `empty input is the zero state`() {
        val s = compute(emptyList(), now = day(3))
        assertEquals(emptyList<EarnedAward>(), s.earned)
        assertEquals(0, s.score)
        assertEquals(HistoryCalendar.Streak(0, 0), s.streak)
        assertFalse(s.thisWeekHasWorkout)
        assertEquals(0, s.strongWeekDaysThisWeek)
        assertEquals(emptySet<String>(), s.fullBodyGroupsThisWeek)
        assertEquals(emptySet<String>(), s.modesUsed)
        assertEquals(0, s.partnerWorkouts)
        assertEquals(
            listOf(
                AwardProgress(AwardId.TOTAL_WEIGHT, 0.0, 10_000.0),
                AwardProgress(AwardId.WORKOUTS, 0.0, 1.0),
                AwardProgress(AwardId.WEEKLY_STREAK, 0.0, 4.0),
                AwardProgress(AwardId.PRS_SET, 0.0, 10.0),
                AwardProgress(AwardId.EXERCISES_TRIED, 0.0, 5.0),
                AwardProgress(AwardId.REPS, 0.0, 1_000.0),
                AwardProgress(AwardId.HEAVY_HITTER, 0.0, 100.0),
                AwardProgress(AwardId.WORK_IN, 0.0, 10.0),
                AwardProgress(AwardId.FULL_BODY_WEEK, 0.0, 7.0),
                AwardProgress(AwardId.STRONG_WEEK, 0.0, 2.0),
                AwardProgress(AwardId.MODE_EXPLORER, 0.0, 5.0)
            ),
            s.progress
        )
    }

    @Test
    fun `finished ladders and earned once-only badges leave progress`() {
        val s = compute(
            listOf(
                wo("a", day(0), heaviest = 250.0, exercises = (1..60).map { "e$it" }.toSet(), modes = AwardCatalog.EXPLORER_MODES)
            ),
            now = day(1)
        )
        assertNull(s.progressOf(AwardId.HEAVY_HITTER))
        assertNull(s.progressOf(AwardId.EXERCISES_TRIED))
        assertNull(s.progressOf(AwardId.MODE_EXPLORER))
        assertEquals(AwardProgress(AwardId.TOTAL_WEIGHT, 100.0, 10_000.0), s.progressOf(AwardId.TOTAL_WEIGHT))
        assertEquals(AwardProgress(AwardId.WORKOUTS, 1.0, 10.0), s.progressOf(AwardId.WORKOUTS))
        assertEquals(AwardProgress(AwardId.REPS, 10.0, 1_000.0), s.progressOf(AwardId.REPS))
    }

    @Test
    fun `equal start times are ordered by session id, whatever the input order`() {
        val t = day(0)
        val a = compute(listOf(wo("b", t), wo("a", t)))
        assertEquals("a", a.of(AwardId.WORKOUTS).single().sessionId)
        val ws = (0 until 30).map { wo(fixtureId("s%02d", it), day(it / 3)) }
        assertEquals(compute(ws), compute(ws.reversed()))
        assertEquals(compute(ws), compute(ws.shuffled(Random(7))))
    }

    @Test
    fun `keys survive a back-filled earlier workout that renumbers instances`() {
        val ws = listOf(wo("a", day(7), prs = 3), wo("b", day(9)))
        val before = compute(ws)
        val haul = before.of(AwardId.PR_HAUL).single()
        val strong = before.of(AwardId.STRONG_WEEK).single()
        assertEquals(1 to 1, haul.tier to strong.tier)
        // An older workout synced in later earns its own PR haul and Strong week first.
        val after = compute(ws + wo("e1", day(0), prs = 3) + wo("e2", day(2)))
        val afterKeys = after.earned.associateBy(AwardEngine::key)
        assertEquals(2, afterKeys.getValue(AwardEngine.key(haul)).tier)
        assertEquals(2, afterKeys.getValue(AwardEngine.key(strong)).tier)
        assertEquals("a", afterKeys.getValue(AwardEngine.key(haul)).sessionId)
        assertEquals("b", afterKeys.getValue(AwardEngine.key(strong)).sessionId)
        assertEquals(listOf("e1", "a"), after.of(AwardId.PR_HAUL).map { it.sessionId })
    }

    @Test
    fun `keys identify awards across folds`() {
        val ws = listOf(
            wo("a", day(0), prs = 3, volume = 12_000.0, partner = 1L, modes = AwardCatalog.EXPLORER_MODES),
            wo("b", day(2))
        ) + (1..9).map { wo("p$it", day(40 + it), partner = 1L) }
        val s = compute(ws)
        val keys = s.earned.map(AwardEngine::key)
        assertEquals(keys.size, keys.toSet().size)
        assertTrue("TOTAL_WEIGHT:1" in keys)
        assertTrue("PR_HAUL:sa" in keys)
        assertTrue("BIG_DAY:sa" in keys)
        assertTrue("STRONG_WEEK:w${epochDay(2026, 1, 4)}" in keys)
        assertTrue("COMEBACK:sp1" in keys)
        assertTrue("WORK_IN" in keys)
        assertTrue("MODE_EXPLORER" in keys)
        // Adding a later workout doesn't change existing keys.
        val more = compute(ws + wo("z", day(200))).earned.map(AwardEngine::key)
        assertTrue(more.containsAll(keys))
    }

    @Test
    fun `score and streak through a middle workout`() {
        val ws = listOf(wo("a", day(0)), wo("b", day(7), prs = 3), wo("b2", day(7)), wo("c", day(14), volume = 10_000.0))
        val inp = inputs(ws, now = day(20))
        val s = AwardEngine.compute(inp)
        // a: Workouts 1 (10). b: PR haul (15). b2 (same start, later id): nothing. c: Total weight 1 (10) + Big day (5).
        assertEquals(10, AwardEngine.scoreThrough(s, "a", inp))
        assertEquals(25, AwardEngine.scoreThrough(s, "b", inp))
        assertEquals(25, AwardEngine.scoreThrough(s, "b2", inp))
        assertEquals(40, AwardEngine.scoreThrough(s, "c", inp))
        assertEquals(s.score, AwardEngine.scoreThrough(s, "c", inp))
        assertEquals(0, AwardEngine.scoreThrough(s, "missing", inp))
        assertEquals(HistoryCalendar.Streak(1, 1), AwardEngine.streakThrough(inp, "a"))
        assertEquals(HistoryCalendar.Streak(2, 2), AwardEngine.streakThrough(inp, "b"))
        assertEquals(HistoryCalendar.Streak(3, 3), AwardEngine.streakThrough(inp, "c"))
        assertEquals(HistoryCalendar.Streak(0, 0), AwardEngine.streakThrough(inp, "missing"))
    }

    @Test
    fun `streak through ignores later and future workouts`() {
        val ws = listOf(wo("a", day(0)), wo("b", day(7)), wo("later", day(14)), wo("future", day(21)))
        val inp = inputs(ws, now = day(15))
        assertEquals(HistoryCalendar.Streak(2, 2), AwardEngine.streakThrough(inp, "b"))
        // A future-dated workout: only workouts started by now count, and its own week is still open,
        // so the run ending the week before is current.
        assertEquals(HistoryCalendar.Streak(3, 3), AwardEngine.streakThrough(inp, "future"))
    }

    @Test
    fun `streak through goes by instant when the date steps back`() {
        // St John's: Wednesday Oct 27 (week of Oct 24), Sunday Nov 7 00:00:30 NDT (week of Nov 7), then the
        // 00:01 fall-back puts the next workout on Saturday Nov 6 23:30 NST (week of Oct 31). "sun0" starts at
        // the same instant as "sun" and orders before it.
        val sundayMs = ms(2010, 11, 7, 2, 30) + 30_000L
        val ws = listOf(
            wo("oct27", ms(2010, 10, 27, 15, 0)),
            wo("sun", sundayMs),
            wo("sun0", sundayMs),
            wo("sat", ms(2010, 11, 7, 3, 0))
        )
        assertEquals(listOf(20101027, 20101107, 20101107, 20101106), ws.map { HistoryCalendar.dayKey(it.startMs, stJohns) })
        val inp = inputs(ws, weekStart = sun, tz = stJohns, now = ms(2010, 11, 7, 3, 30))
        // As of Sunday: Saturday's workout hadn't happened yet, despite its earlier date. Weeks Oct 24 and
        // Nov 7 only, with Oct 31 empty.
        assertEquals(HistoryCalendar.Streak(1, 1), AwardEngine.streakThrough(inp, "sun"))
        // A workout at the same instant shares the day, so the tie order doesn't matter.
        assertEquals(HistoryCalendar.Streak(1, 1), AwardEngine.streakThrough(inp, "sun0"))
        // As of Saturday: Sunday's workout had already happened, despite its later date. Today is Nov 6, so
        // the run is Oct 24 + Oct 31; Nov 7 also counts toward the longest.
        assertEquals(HistoryCalendar.Streak(2, 3), AwardEngine.streakThrough(inp, "sat"))
        // Each equals History's own streak at that instant (compute with nowMs set to its start).
        for (w in ws) {
            assertEquals(AwardEngine.compute(inp.copy(nowMs = w.startMs)).streak, AwardEngine.streakThrough(inp, w.sessionId), w.sessionId)
        }
    }

    // ---- Earning set (cut a workout before/after a set) ---------------------------------------

    private fun row(id: String, group: String? = "Chest", pr: Boolean = false) =
        AwardSetRow(id, "bench", 50.0, 10, 500.0, null, group, bodyweight = false, isPr = pr)

    /** Awards earned by the set at [index] of workout [sessionId] (the fold with it minus the fold without it). */
    private fun earnedBySet(
        prior: List<AwardWorkout>,
        sessionId: String,
        start: Long,
        rows: List<AwardSetRow>,
        index: Int,
        now: Long = farFuture
    ): List<EarnedAward> {
        val before = compute(prior + listOfNotNull(awardWorkoutOf(sessionId, start, rows.subList(0, index), null)), now = now)
        val after = compute(prior + listOfNotNull(awardWorkoutOf(sessionId, start, rows.subList(0, index + 1), null)), now = now)
        val known = before.earned.map(AwardEngine::key).toSet()
        return after.earned.filter { it.sessionId == sessionId && AwardEngine.key(it) !in known }
    }

    @Test
    fun `the third PR set earns PR haul`() {
        val prior = listOf(wo("old", day(0)))
        val rows = listOf(row("1", pr = true), row("2"), row("3", pr = true), row("4", pr = true), row("5", pr = true))
        assertEquals(emptyList<AwardId>(), earnedBySet(prior, "s", day(1), rows, 2).map { it.id })
        assertEquals(listOf(AwardId.PR_HAUL), earnedBySet(prior, "s", day(1), rows, 3).map { it.id })
        assertEquals(emptyList<AwardId>(), earnedBySet(prior, "s", day(1), rows, 4).map { it.id })
    }

    @Test
    fun `the set adding the seventh group earns full-body week`() {
        val prior = listOf(wo("mon", day(1), groups = setOf("Chest", "Back", "Shoulders")))
        val rows = listOf(row("1", "arms"), row("2", "Core"), row("3", "Legs"), row("4", "Legs / Posterior"), row("5", "Chest"))
        val now = day(5)
        assertEquals(emptyList<AwardId>(), earnedBySet(prior, "s", day(3), rows, 2, now).map { it.id })
        assertEquals(listOf(AwardId.FULL_BODY_WEEK), earnedBySet(prior, "s", day(3), rows, 3, now).map { it.id })
        assertEquals(emptyList<AwardId>(), earnedBySet(prior, "s", day(3), rows, 4, now).map { it.id })
    }

    @Test
    fun `the first set of a week's first workout earns the streak tier, later sets don't`() {
        val prior = listOf(wo("w0", day(0)), wo("w1", day(7)), wo("w2", day(14)))
        val rows = listOf(row("1"), row("2"))
        val now = day(26)
        val first = earnedBySet(prior, "w3", day(21), rows, 0, now)
        assertEquals(listOf(AwardId.WEEKLY_STREAK to 1), first.map { it.id to it.tier })
        assertEquals(emptyList<EarnedAward>(), earnedBySet(prior, "w3", day(21), rows, 1, now))
        // A later workout in the same week earns nothing either.
        val withW3 = prior + awardWorkoutOf("w3", day(21), rows, null)!!
        assertEquals(emptyList<EarnedAward>(), earnedBySet(withW3, "w3b", day(24), rows, 0, now).filter { it.id == AwardId.WEEKLY_STREAK })
    }
}
