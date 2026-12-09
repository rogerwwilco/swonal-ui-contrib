package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch

class SummaryQueriesDbTest {

    private val db = SwonalDatabase(":memory:")
    private val ny = TimeZone.getTimeZone("America/New_York")
    private val min = 60_000L

    private val alex = runBlocking { db.createUser("Alex", weekStart = Calendar.MONDAY).id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val press = runBlocking { db.createExercise("Summary Press", "Chest").id }
    private val squat = runBlocking { db.createExercise("Summary Squat", "Legs").id }
    private val hinge = runBlocking { db.createExercise("Summary RDL", "Legs / Posterior").id }
    private val grip = runBlocking { db.createExercise("Summary Grip", "Forearms (custom)").id }

    @AfterEach
    fun close() = db.close()

    /** A New York local time "yyyy-MM-dd HH:mm" as epoch ms. */
    private fun at(local: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = ny }.parse(local)!!.time

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun session(id: String, startMs: Long) {
        exec(
            "INSERT INTO workout_sessions(id, user_id, started_at, completed_at, updated_at_ms) " +
                "VALUES ('$id', '$alex', '${IsoTime.formatUtc(startMs)}', '${IsoTime.formatUtc(startMs + 30 * min)}', 0)"
        )
    }

    private fun set(
        id: String,
        sessionId: String,
        atMs: Long,
        exercise: String = press,
        weight: Int = 100,
        reps: Int = 10,
        lifter: String = alex,
        deleted: Boolean = false
    ) {
        val del = if (deleted) "1" else "NULL"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$exercise', 1, $weight, $reps, ${weight * reps}, '${IsoTime.formatUtc(atMs)}', 0, '$lifter', $del)"
        )
    }

    private fun rebuildPrLog() = runBlocking { db.withTx { c -> PrLog.rebuildUnlocked(c) } }

    /**
     * Alex (week starts Monday). Last week (Nov 23–29): Wed 100×10 (a first), Sat 110×10 (a PR).
     * This week (Nov 30–Dec 6), "now" Fri Dec 4 10:00: Thu 120×10 PR + a custom-group set; Fri 09:00
     * 120×12 PR, a squat, a hinge, a deleted 200×10 and a partner's set.
     */
    private fun seed() {
        session("w1", at("2026-11-25 09:00")); set("a1", "w1", at("2026-11-25 09:05"), weight = 100)
        session("w2", at("2026-11-28 09:00")); set("a2", "w2", at("2026-11-28 09:05"), weight = 110)
        session("w3", at("2026-12-03 09:00"))
        set("a3", "w3", at("2026-12-03 09:05"), weight = 120)
        set("a4", "w3", at("2026-12-03 09:10"), exercise = grip, weight = 50)
        session("w4", at("2026-12-04 09:00"))
        set("a5", "w4", at("2026-12-04 09:05"), weight = 120, reps = 12)
        set("a6", "w4", at("2026-12-04 09:10"), exercise = squat)
        set("a7", "w4", at("2026-12-04 09:15"), exercise = hinge, reps = 5)
        set("a8", "w4", at("2026-12-04 09:20"), weight = 200, deleted = true)
        set("t1", "w4", at("2026-12-04 09:25"), weight = 150, lifter = taylor)
        rebuildPrLog()
    }

    private val now get() = at("2026-12-04 10:00")

    private fun week(anchor: Long) = HistoryCalendar.periodContaining(PeriodKind.WEEK, anchor, ny, Calendar.MONDAY)

    @Test
    fun `unfinished week counts so far and compares with the same point last week`() = runBlocking {
        seed()
        val s = db.historyPeriodSummary(alex, week(now), now, ny)

        assertTrue(s.window.partial)
        assertEquals(at("2026-11-23 00:00"), s.window.previousFromMs)
        assertEquals(at("2026-11-27 10:00"), s.window.previousUntilMs)

        val cur = s.current
        assertEquals(listOf(2, 5, 4640.0, 2), listOf(cur.totals.workouts, cur.totals.sets, cur.totals.volumeLb, cur.prs))
        assertTrue(cur.totals.durationMs > 0)
        assertEquals(
            linkedMapOf("Chest" to 2, "Legs (squat)" to 1, "Legs (hinge)" to 1, "Other" to 1),
            cur.setsPerGroup
        )
        assertEquals(listOf("Chest", "Legs (squat)", "Legs (hinge)", "Other"), cur.setsPerGroup.keys.toList())

        // Only Wednesday's workout is before the same point last week; Saturday's isn't compared.
        val prev = s.previous
        assertEquals(listOf(1, 1, 1000.0, 0), listOf(prev.totals.workouts, prev.totals.sets, prev.totals.volumeLb, prev.prs))

        assertEquals("+100%", SummaryRules.formatChange(SummaryRules.percentChange(cur.totals.workouts, prev.totals.workouts)))
        assertEquals("+364%", SummaryRules.formatChange(SummaryRules.percentChange(cur.totals.volumeLb, prev.totals.volumeLb)))
        // Last week had no PR by this point: nothing to compare with.
        assertEquals("—", SummaryRules.formatChange(SummaryRules.percentChange(cur.prs, prev.prs)))
    }

    @Test
    fun `unfinished period ends at now so a later-stamped workout is not counted yet`() = runBlocking {
        seed()
        // Stamped tomorrow (a restore or a skewed clock): inside this week but after now.
        session("w5", at("2026-12-05 09:00")); set("a9", "w5", at("2026-12-05 09:05"))
        val s = db.historyPeriodSummary(alex, week(now), now, ny)
        assertEquals(now, s.window.currentUntilMs)
        assertEquals(listOf(2, 5), listOf(s.current.totals.workouts, s.current.totals.sets))
    }

    @Test
    fun `a finished week is compared whole and an empty previous week shows a dash`() = runBlocking {
        seed()
        val lastWeek = week(at("2026-11-25 12:00"))
        val s = db.historyPeriodSummary(alex, lastWeek, now, ny)

        assertFalse(s.window.partial)
        assertEquals(listOf(2, 2, 2100.0, 1), listOf(s.current.totals.workouts, s.current.totals.sets, s.current.totals.volumeLb, s.current.prs))
        assertTrue(s.previous.isEmpty)
        assertNull(SummaryRules.percentChange(s.current.totals.volumeLb, s.previous.totals.volumeLb))
        assertNull(SummaryRules.percentChange(s.current.totals.durationMs, s.previous.totals.durationMs))
    }

    @Test
    fun `month summary uses the calendar month and the partner keeps their own set`() = runBlocking {
        seed()
        val dec = HistoryCalendar.periodContaining(PeriodKind.MONTH, now, ny, Calendar.MONDAY)
        val s = db.historyPeriodSummary(alex, dec, now, ny)
        assertTrue(s.window.partial)
        assertEquals(at("2026-11-04 10:00"), s.window.previousUntilMs)
        assertEquals(listOf(2, 5), listOf(s.current.totals.workouts, s.current.totals.sets))
        // Nov 1 – Nov 4 10:00 had nothing.
        assertTrue(s.previous.isEmpty)

        val partner = db.historyPeriodStats(taylor, dec.startMs, dec.endMs)
        assertEquals(listOf(1, 1, 1500.0), listOf(partner.totals.workouts, partner.totals.sets, partner.totals.volumeLb))
        assertEquals(mapOf("Chest" to 1), partner.setsPerGroup)
    }

    @Test
    fun `deleted PR sets and deleted workouts are not counted`() = runBlocking {
        seed()
        val thisWeek = week(now)
        // The deleted 200 lb set has an event in the log (it was replayed) but must not count.
        assertEquals(2, db.historyPrCount(alex, thisWeek.startMs, thisWeek.endMs))
        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = 'w4'")
        assertEquals(1, db.historyPrCount(alex, thisWeek.startMs, thisWeek.endMs))
        val stats = db.historyPeriodStats(alex, thisWeek.startMs, thisWeek.endMs)
        assertEquals(listOf(1, 2), listOf(stats.totals.workouts, stats.totals.sets))
        assertEquals(mapOf("Chest" to 1, "Other" to 1), stats.setsPerGroup)
    }

    @Test
    fun `a PR counts only while its set still belongs to the lifter`() = runBlocking {
        seed()
        val thisWeek = week(now)
        // A pull re-attributes a5 (a PR of Alex's) to Taylor before the PR log is rebuilt.
        exec("UPDATE set_logs SET user_id = '$taylor' WHERE id = 'a5'")
        assertEquals(1, db.historyPrCount(alex, thisWeek.startMs, thisWeek.endMs))
        assertEquals(4, db.historyPeriodStats(alex, thisWeek.startMs, thisWeek.endMs).totals.sets)
        // The stale event isn't credited to Taylor either until the rebuild writes Taylor's own.
        assertEquals(0, db.historyPrCount(taylor, thisWeek.startMs, thisWeek.endMs))
    }

    @Test
    fun `a set a sync writes while the summary loads is in all of its numbers or none`() = runBlocking {
        seed()
        val thisWeek = week(now)
        // A sync pull's write reaches the database right after the totals are read.
        var writer: Thread? = null
        var writerError: Throwable? = null
        var lockHeld = false
        db.afterSummaryTotalsForTest = {
            db.afterSummaryTotalsForTest = null
            // The rest of the summary is read under the lock the totals were read under, so no write
            // can land in between; checked directly, whatever the writer's timing.
            lockHeld = db.dbMutex.isLocked
            val running = CountDownLatch(1)
            writer = Thread {
                running.countDown()
                try {
                    set("a10", "w4", at("2026-12-04 09:30"), weight = 130)
                } catch (t: Throwable) {
                    writerError = t
                }
            }.apply { start() }
            // The window starts once the writer runs: unlocked, its insert lands well within it;
            // under the summary's lock it waits until the summary is read.
            running.await()
            writer!!.join(500)
        }
        val stats = try {
            db.historyPeriodStats(alex, thisWeek.startMs, thisWeek.endMs)
        } finally {
            db.afterSummaryTotalsForTest = null
        }
        assertTrue(lockHeld, "the summary let go of the lock between the totals and the rest")
        val w = writer!!
        w.join(5_000)
        assertFalse(w.isAlive, "the writer is stuck")
        writerError?.let { throw it }
        assertEquals(stats.totals.sets, stats.setsPerGroup.values.sum())
        // The write did land, and the next summary has it in every number.
        val after = db.historyPeriodStats(alex, thisWeek.startMs, thisWeek.endMs)
        assertEquals(stats.totals.sets + 1, after.totals.sets)
        assertEquals(after.totals.sets, after.setsPerGroup.values.sum())
    }

    @Test
    fun `an empty range is empty without touching the database`() = runBlocking {
        val thisWeek = week(now)
        db.close()
        // Closed, so any database access would throw; an empty range (and a period viewed at its very
        // first instant, whose current and compared windows are both empty) needs none.
        assertTrue(db.historyPeriodStats(alex, thisWeek.startMs, thisWeek.startMs).isEmpty)
        assertTrue(db.historyPeriodStats(alex, thisWeek.endMs, thisWeek.startMs).isEmpty)
        val atStart = db.historyPeriodSummary(alex, thisWeek, thisWeek.startMs, ny)
        assertTrue(atStart.window.partial)
        assertTrue(atStart.current.isEmpty)
        assertTrue(atStart.previous.isEmpty)
    }

    @Test
    fun `a PR in a workout whose start was stored with an offset lands in the same week as its totals`() = runBlocking {
        session("w0", at("2026-11-20 09:00")); set("b0", "w0", at("2026-11-20 09:05"), weight = 100)
        // A JSON restore kept Mon Nov 30 00:30 New York as "-05:00" text, which sorts before the week's UTC bound.
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('wo', '$alex', '2026-11-30T00:30:00-05:00', 0)")
        set("b1", "wo", at("2026-11-30 00:35"), weight = 110)
        rebuildPrLog()
        val thisWeek = week(now)
        assertEquals(1, db.historyPeriodStats(alex, thisWeek.startMs, thisWeek.endMs).totals.workouts)
        assertEquals(1, db.historyPrCount(alex, thisWeek.startMs, thisWeek.endMs))
    }

    @Test
    fun `streak with the summary's week start ignores a workout stamped after now`() = runBlocking {
        session("s1", at("2026-11-25 09:00")); set("s1a", "s1", at("2026-11-25 09:05"))
        // Stamped tomorrow by a clock running ahead: this week has no workout yet.
        session("s2", at("2026-12-05 09:00")); set("s2a", "s2", at("2026-12-05 09:05"))
        assertEquals(HistoryCalendar.Streak(1, 1), db.historyWeeklyStreakFor(alex, now, ny, Calendar.MONDAY))
        // Its own week start is used as given: on Sunday weeks, Nov 25 and Dec 5 are still different weeks.
        assertEquals(HistoryCalendar.Streak(1, 1), db.historyWeeklyStreakFor(alex, now, ny, Calendar.SUNDAY))
    }

    @Test
    fun `switching an exercise to bodyweight is reflected in the PR count at once`() = runBlocking {
        session("w1", at("2026-12-01 09:00"))
        set("c1", "w1", at("2026-12-01 09:05"), weight = 50, reps = 10)
        set("c2", "w1", at("2026-12-01 09:10"), weight = 60, reps = 5)
        rebuildPrLog()
        val thisWeek = week(now)
        assertEquals(1, db.historyPrCount(alex, thisWeek.startMs, thisWeek.endMs))
        // Bodyweight compares reps only: 5 reps after 10 is no PR. The trigger only marks the exercise.
        exec("UPDATE exercises SET accessory = 'BODYWEIGHT' WHERE id = '$press'")
        assertEquals(0, db.historyPrCount(alex, thisWeek.startMs, thisWeek.endMs))
    }

    private fun rolling(kind: PeriodKind, anchor: Long) = HistoryCalendar.periodContaining(kind, anchor, ny, Calendar.MONDAY)

    @Test
    fun `last 7 days counts today so far and compares with the 7 days before up to the same time`() = runBlocking {
        seed()
        // Fri Dec 4 10:00: the last 7 days are Nov 28 – Dec 4, ending at now; the 7 before are Nov 21 – 27.
        val s = db.historyPeriodSummary(alex, rolling(PeriodKind.LAST_7_DAYS, now), now, ny)
        assertTrue(s.window.partial)
        assertEquals(listOf(at("2026-11-28 00:00"), now), listOf(s.window.currentFromMs, s.window.currentUntilMs))
        assertEquals(listOf(at("2026-11-21 00:00"), at("2026-11-27 10:00")), listOf(s.window.previousFromMs, s.window.previousUntilMs))
        // Saturday's workout is in this window though it was last calendar week.
        val cur = s.current
        assertEquals(listOf(3, 6, 5740.0, 3), listOf(cur.totals.workouts, cur.totals.sets, cur.totals.volumeLb, cur.prs))
        val prev = s.previous
        assertEquals(listOf(1, 1, 1000.0, 0), listOf(prev.totals.workouts, prev.totals.sets, prev.totals.volumeLb, prev.prs))

        val month = db.historyPeriodSummary(alex, rolling(PeriodKind.LAST_30_DAYS, now), now, ny)
        assertEquals(at("2026-11-05 00:00"), month.window.currentFromMs)
        assertEquals(listOf(4, 7), listOf(month.current.totals.workouts, month.current.totals.sets))
        assertEquals(listOf(at("2026-10-06 00:00"), at("2026-11-04 10:00")), listOf(month.window.previousFromMs, month.window.previousUntilMs))
        assertTrue(month.previous.isEmpty)
    }

    @Test
    fun `a past 7-day window is compared whole with the 7 days before it`() = runBlocking {
        seed()
        val s = db.historyPeriodSummary(alex, rolling(PeriodKind.LAST_7_DAYS, at("2026-11-27 12:00")), now, ny)
        assertFalse(s.window.partial)
        assertEquals(listOf(at("2026-11-21 00:00"), at("2026-11-28 00:00")), listOf(s.window.currentFromMs, s.window.currentUntilMs))
        assertEquals(listOf(at("2026-11-14 00:00"), at("2026-11-21 00:00")), listOf(s.window.previousFromMs, s.window.previousUntilMs))
        assertEquals(listOf(1, 1), listOf(s.current.totals.workouts, s.current.totals.sets))
        assertTrue(s.previous.isEmpty)
    }

    @Test
    fun `window compares a past or future period whole`() {
        val now = at("2026-12-04 10:00")
        val past = week(at("2026-11-10 12:00"))
        val w = SummaryRules.window(past, now, ny)
        assertFalse(w.partial)
        assertEquals(past.startMs, w.currentFromMs)
        assertEquals(past.endMs, w.currentUntilMs)
        assertEquals(HistoryCalendar.previous(past, ny).startMs, w.previousFromMs)
        assertEquals(past.startMs, w.previousUntilMs)

        val future = week(at("2026-12-20 12:00"))
        assertFalse(SummaryRules.window(future, now, ny).partial)
    }

    @Test
    fun `unfinished month on the 31st compares through the end of the shorter month`() {
        val now = at("2027-03-31 18:00")
        val mar = HistoryCalendar.periodContaining(PeriodKind.MONTH, now, ny, Calendar.MONDAY)
        val w = SummaryRules.window(mar, now, ny)
        assertTrue(w.partial)
        assertEquals(at("2027-02-01 00:00"), w.previousFromMs)
        assertEquals(at("2027-02-28 18:00"), w.previousUntilMs)
    }

    @Test
    fun `percent change rounds and formats`() {
        assertNull(SummaryRules.percentChange(5, 0))
        assertNull(SummaryRules.percentChange(0.0, 0.0))
        assertEquals(12, SummaryRules.percentChange(112.0, 100.0))
        assertEquals(-100, SummaryRules.percentChange(0, 3))
        assertEquals(-33, SummaryRules.percentChange(2, 3))
        assertEquals(-50, SummaryRules.percentChange(1L, 2L))
        assertEquals(0, SummaryRules.percentChange(7, 7))
        assertEquals("+12%", SummaryRules.formatChange(12))
        assertEquals("−33%", SummaryRules.formatChange(-33))
        assertEquals("0%", SummaryRules.formatChange(0))
        assertEquals("—", SummaryRules.formatChange(null))
    }

    @Test
    fun `muscle groups map catalog names to display groups and customs to Other`() {
        assertEquals("Legs (squat)", HistoryRules.displayMuscleGroup("Legs"))
        assertEquals("Legs (hinge)", HistoryRules.displayMuscleGroup("Legs / Posterior"))
        assertEquals("Chest", HistoryRules.displayMuscleGroup(" chest "))
        assertEquals("Other", HistoryRules.displayMuscleGroup("Forearms (custom)"))
        assertEquals("Other", HistoryRules.displayMuscleGroup(null))
        assertEquals(
            listOf("Back" to 3, "Other" to 3),
            HistoryRules.setsPerDisplayGroup(mapOf("Grip" to 1, "Back" to 3, null to 2)).toList()
        )
    }

    @Test
    fun `weekly streak keeps the current week alive until it is over`() = runBlocking {
        session("s1", at("2026-11-17 09:00")); set("s1a", "s1", at("2026-11-17 09:05"))
        session("s2", at("2026-11-25 09:00")); set("s2a", "s2", at("2026-11-25 09:05"))
        // Nothing yet this week (Nov 30 – Dec 6): the streak still counts the two weeks before it.
        assertEquals(HistoryCalendar.Streak(2, 2), db.historyWeeklyStreak(alex, now, ny))
        // Once this week is over without a workout, the streak is broken.
        assertEquals(HistoryCalendar.Streak(0, 2), db.historyWeeklyStreak(alex, at("2026-12-08 10:00"), ny))
    }
}
