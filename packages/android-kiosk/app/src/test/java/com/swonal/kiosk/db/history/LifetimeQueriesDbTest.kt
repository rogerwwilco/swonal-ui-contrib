package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch

class LifetimeQueriesDbTest {

    private val db = SwonalDatabase(":memory:")
    private val min = 60_000L
    private val utc = TimeZone.getTimeZone("UTC")

    private val alex = runBlocking { db.createUser("Alex", weekStart = Calendar.MONDAY).id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val press = runBlocking { db.createExercise("Lifetime Press", "Chest").id }
    private val squat = runBlocking { db.createExercise("Lifetime Squat", "Legs").id }
    private val pullUp = runBlocking { db.createExercise("Lifetime Pull-up", "Back", accessory = "BODYWEIGHT").id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    /** 12:00 UTC on the given date. */
    private fun at(year: Int, month: Int, day: Int): Long =
        Calendar.getInstance(utc, Locale.US).apply {
            clear()
            set(year, month - 1, day, 12, 0, 0)
        }.timeInMillis

    private var setSeq = 0

    private fun session(id: String, owner: String, startMs: Long, finishMs: Long? = startMs + 30 * min, deleted: Boolean = false) {
        val fin = finishMs?.let { "'${IsoTime.formatUtc(it)}'" } ?: "NULL"
        val del = if (deleted) "1" else "NULL"
        exec(
            "INSERT INTO workout_sessions(id, user_id, started_at, completed_at, updated_at_ms, deleted_at_ms) " +
                "VALUES ('$id', '$owner', '${IsoTime.formatUtc(startMs)}', $fin, 0, $del)"
        )
    }

    private fun set(
        sessionId: String,
        lifter: String,
        atMs: Long,
        weight: Double = 100.0,
        reps: Int = 10,
        exercise: String = press,
        deleted: Boolean = false
    ) {
        val id = "s${++setSeq}"
        val del = if (deleted) "1" else "NULL"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$exercise', 1, $weight, $reps, ${weight * reps}, '${IsoTime.formatUtc(atMs)}', 0, '$lifter', $del)"
        )
    }

    private fun rebuildPrLog() = runBlocking { db.withDb { PrLog.rebuildUnlocked(it) } }

    /**
     * Runs [read] with [write] (a sync pull's write) started on another thread right after the read
     * has its workouts. Returns what [read] returned and whether the lock was still held at that point.
     */
    private suspend fun <T> readWithWriteAfterWorkouts(write: () -> Unit, read: suspend () -> T): Pair<T, Boolean> {
        var writer: Thread? = null
        var writerError: Throwable? = null
        var lockHeld = false
        db.afterLifetimeWorkoutsForTest = {
            db.afterLifetimeWorkoutsForTest = null
            // The rest is read under the lock the workouts were read under, so no write can land in
            // between; checked directly, whatever the writer's timing.
            lockHeld = db.dbMutex.isLocked
            val running = CountDownLatch(1)
            writer = Thread {
                running.countDown()
                try {
                    write()
                } catch (t: Throwable) {
                    writerError = t
                }
            }.apply { start() }
            // Unlocked, the write lands well within this wait; under the read's lock it waits until the read is done.
            running.await()
            writer!!.join(500)
        }
        val result = try {
            read()
        } finally {
            db.afterLifetimeWorkoutsForTest = null
        }
        val w = writer ?: error("the read never reached the hook")
        w.join(5_000)
        assertFalse(w.isAlive, "the writer is stuck")
        writerError?.let { throw it }
        return result to lockHeld
    }

    @Test
    fun `lifetime totals sum the lifter's own live sets across years`() = runBlocking {
        val first = at(2025, 3, 10)
        session("w1", alex, first)
        set("w1", alex, first + 5 * min)
        set("w1", alex, first + 10 * min, exercise = squat, weight = 200.0, reps = 5)
        set("w1", taylor, first + 12 * min, weight = 300.0) // partner: never Alex's
        set("w1", alex, first + 15 * min, deleted = true)

        val second = at(2026, 1, 5)
        session("w2", alex, second)
        set("w2", alex, second + 5 * min, reps = 8)

        val gone = at(2026, 2, 1)
        session("w3", alex, gone, deleted = true)
        set("w3", alex, gone + 5 * min)

        // A workout where Alex logged nothing but Taylor did.
        session("w4", alex, at(2026, 3, 1))
        set("w4", taylor, at(2026, 3, 1) + 5 * min)

        val stats = db.historyLifetime(alex, at(2026, 12, 4), utc)
        assertEquals(2, stats.totals.workouts)
        assertEquals(3, stats.totals.sets)
        assertEquals(23, stats.totals.reps)
        assertEquals(1000.0 + 1000.0 + 800.0, stats.totals.volumeLb, 1e-9)
        assertEquals(60 * min, stats.totals.durationMs)
        assertEquals(first, stats.firstWorkoutMs)
        assertEquals(listOf(2025, 2026), stats.years)
        assertEquals(1, stats.longestStreakWeeks)
        val most = stats.mostDone!!
        assertEquals(listOf(press, "Lifetime Press", 2, 2), listOf(most.exerciseId, most.name, most.workouts, most.sets))
    }

    @Test
    fun `lifetime is empty before the first workout`() = runBlocking {
        val stats = db.historyLifetime(alex, at(2026, 12, 4), utc)
        assertEquals(HistoryTotals(), stats.totals)
        assertNull(stats.firstWorkoutMs)
        assertNull(stats.mostDone)
        assertEquals(emptyList<Int>(), stats.years)
        assertEquals(0, stats.longestStreakWeeks)
    }

    @Test
    fun `longest streak counts weeks in a row`() = runBlocking {
        // Three consecutive Monday-start weeks, a gap, then one.
        listOf(at(2026, 6, 1), at(2026, 6, 10), at(2026, 6, 21), at(2026, 7, 15)).forEachIndexed { i, ms ->
            session("w$i", alex, ms)
            set("w$i", alex, ms + min)
        }
        assertEquals(3, db.historyLifetime(alex, at(2026, 12, 4), utc).longestStreakWeeks)
    }

    @Test
    fun `year in review totals stay inside the year and count PRs without firsts`() = runBlocking {
        val old = at(2025, 12, 31)
        session("w0", alex, old)
        set("w0", alex, old + min, weight = 100.0) // first time (2025)
        val a = at(2026, 1, 2)
        session("w1", alex, a)
        set("w1", alex, a + min, weight = 110.0) // PR
        set("w1", alex, a + 2 * min, weight = 50.0, exercise = squat) // first time: not a PR
        val b = at(2026, 2, 2)
        session("w2", alex, b)
        set("w2", alex, b + min, weight = 120.0) // PR
        set("w2", alex, b + 2 * min, weight = 60.0, exercise = squat) // PR
        set("w2", taylor, b + 3 * min, weight = 300.0) // Taylor's first, not Alex's
        val c = at(2026, 3, 2)
        session("w3", alex, c)
        set("w3", alex, c + min, weight = 130.0, deleted = true) // deleted PR set doesn't count
        rebuildPrLog()

        val y2026 = db.historyYearInReview(alex, 2026, utc)
        assertEquals(2026, y2026.year)
        assertEquals(2, y2026.totals.workouts)
        assertEquals(4, y2026.totals.sets)
        assertEquals(40, y2026.totals.reps)
        assertEquals(3, y2026.prs)

        val y2025 = db.historyYearInReview(alex, 2025, utc)
        assertEquals(1, y2025.totals.workouts)
        assertEquals(0, y2025.prs)

        val empty = db.historyYearInReview(alex, 2024, utc)
        assertEquals(0, empty.totals.workouts)
        assertNull(empty.bestMonth)
        assertNull(empty.mostImproved)
    }

    @Test
    fun `the year's PR count replays an exercise that became bodyweight`() = runBlocking {
        // Lighter each time but more reps: no PRs by weight, two PRs by reps.
        listOf(Triple(at(2026, 1, 5), 120.0, 10), Triple(at(2026, 2, 5), 110.0, 12), Triple(at(2026, 3, 5), 100.0, 14))
            .forEachIndexed { i, (ms, w, reps) ->
                session("w$i", alex, ms)
                set("w$i", alex, ms + min, weight = w, reps = reps)
            }
        rebuildPrLog()
        assertEquals(0, db.historyYearInReview(alex, 2026, utc).prs)

        db.updateExercise(press, accessory = "BODYWEIGHT")
        assertEquals(2, db.historyYearInReview(alex, 2026, utc).prs)
    }

    @Test
    fun `best month has the most workouts and volume breaks a tie`() = runBlocking {
        // March: 2 light workouts; May: 2 heavy workouts; June: 1 huge workout.
        var n = 0
        fun workout(ms: Long, weight: Double) {
            val id = "w${n++}"
            session(id, alex, ms)
            set(id, alex, ms + min, weight = weight)
        }
        workout(at(2026, 3, 3), 50.0)
        workout(at(2026, 3, 20), 50.0)
        workout(at(2026, 5, 3), 100.0)
        workout(at(2026, 5, 20), 100.0)
        workout(at(2026, 6, 3), 1000.0)

        val best = db.historyYearInReview(alex, 2026, utc).bestMonth!!
        assertEquals(at(2026, 5, 1) - 12 * 60 * min, best.startMs)
        assertEquals(2, best.totals.workouts)
        assertEquals(2000.0, best.totals.volumeLb, 1e-9)
    }

    @Test
    fun `best month uses the local month the workout started in`() = runBlocking {
        val ny = TimeZone.getTimeZone("America/New_York")
        // 2026-04-01T02:00Z is still March 31 in New York.
        val lateMarch = at(2026, 4, 1) - 10 * 60 * min
        session("w1", alex, lateMarch)
        set("w1", alex, lateMarch + min)
        val best = db.historyYearInReview(alex, 2026, ny).bestMonth!!
        val c = Calendar.getInstance(ny, Locale.US).apply { timeInMillis = best.startMs }
        assertEquals(Calendar.MARCH, c.get(Calendar.MONTH))
        assertEquals(1, c.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun `most improved needs three workouts and a real weight gain`() = runBlocking {
        var n = 0
        fun workout(ms: Long, vararg sets: Pair<String, Double>) {
            val id = "w${n++}"
            session(id, alex, ms)
            sets.forEachIndexed { i, (ex, w) -> set(id, alex, ms + (i + 1) * min, weight = w, exercise = ex) }
        }
        // Press: 100 -> 110 -> 105 across three workouts: +10.
        // Squat: 100 -> 200 in only two workouts: excluded despite the bigger gain.
        // Pull-up: a bodyweight exercise, even logged with a weight (0 -> 50), never "improves".
        workout(at(2026, 1, 5), press to 100.0, press to 95.0, squat to 100.0, pullUp to 0.0)
        workout(at(2026, 2, 5), press to 110.0, squat to 200.0, pullUp to 50.0)
        workout(at(2026, 3, 5), press to 105.0, pullUp to 20.0)
        // A heavier press the year before doesn't change this year's gain.
        workout(at(2025, 6, 5), press to 300.0, squat to 100.0, squat to 100.0)

        val imp = db.historyYearInReview(alex, 2026, utc).mostImproved!!
        assertEquals(press, imp.exerciseId)
        assertEquals("Lifetime Press", imp.name)
        assertEquals(100.0, imp.fromLb, 1e-9)
        assertEquals(110.0, imp.toLb, 1e-9)
        assertEquals(10.0, imp.gainLb, 1e-9)
        assertEquals(3, imp.workouts)
    }

    @Test
    fun `most improved treats a padded bodyweight accessory as bodyweight`() = runBlocking {
        // A REST edit can store the accessory with spaces or a line break around it.
        val dips = db.createExercise("Lifetime Dip", "Chest", accessory = " bodyweight\n").id
        listOf(at(2026, 1, 5) to 0.0, at(2026, 2, 5) to 40.0, at(2026, 3, 5) to 20.0).forEachIndexed { i, (ms, w) ->
            session("w$i", alex, ms)
            set("w$i", alex, ms + min, weight = w, exercise = dips)
        }
        assertNull(db.historyYearInReview(alex, 2026, utc).mostImproved)
    }

    @Test
    fun `most improved ignores other lifters, deleted sets and zero-rep sets`() = runBlocking {
        var n = 0
        fun workout(ms: Long) {
            val id = "w${n++}"
            session(id, alex, ms)
            set(id, alex, ms + min, weight = 100.0)
            set(id, taylor, ms + 2 * min, weight = 150.0 + n)
            set(id, alex, ms + 3 * min, weight = 200.0, deleted = true)
            set(id, alex, ms + 4 * min, weight = 250.0, reps = 0)
        }
        workout(at(2026, 1, 5))
        workout(at(2026, 2, 5))
        workout(at(2026, 3, 5))
        assertNull(db.historyYearInReview(alex, 2026, utc).mostImproved)
        assertEquals(press, db.historyYearInReview(taylor, 2026, utc).mostImproved?.exerciseId)
    }

    @Test
    fun `a restored start written with an offset counts in its UTC year`() = runBlocking {
        // 2026-01-01T01:00Z stored as a JSON restore might: 2025-12-31 20:00 in New York.
        val jan1 = at(2026, 1, 1) - 11 * 60 * min
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('r1', '$alex', '2025-12-31T20:00:00-05:00', 0)")
        set("r1", alex, jan1 + min, weight = 100.0)
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('bad', '$alex', 'not a time', 0)")
        set("bad", alex, jan1 + 2 * min, weight = 500.0, exercise = squat) // never in range
        val old = at(2025, 6, 1)
        session("w0", alex, old)
        set("w0", alex, old + min, weight = 90.0) // first time
        listOf(at(2026, 2, 1) to 110.0, at(2026, 3, 1) to 120.0).forEachIndexed { i, (ms, w) ->
            session("w${i + 1}", alex, ms)
            set("w${i + 1}", alex, ms + min, weight = w)
        }
        rebuildPrLog()

        val y = db.historyYearInReview(alex, 2026, utc)
        assertEquals(3, y.totals.workouts)
        // r1's 100 lb beats 2025's 90 lb, so 2026 has three PRs.
        assertEquals(3, y.prs)
        val imp = y.mostImproved!!
        assertEquals(listOf(100.0, 120.0, 3), listOf(imp.fromLb, imp.toLb, imp.workouts))
        assertEquals(3, db.historyMostDoneExercise(alex, at(2026, 1, 1) - 12 * 60 * min, at(2027, 1, 1))?.workouts)
    }

    @Test
    fun `most improved tie goes to the bigger relative gain`() {
        fun rows(ex: String, vararg w: Double) = w.mapIndexed { i, lb -> ExerciseWorkoutBest(ex, ex, "$ex$i", i.toLong(), lb) }
        val pick = LifetimeRules.mostImproved(rows("Heavy", 200.0, 205.0, 210.0) + rows("Light", 20.0, 25.0, 30.0))
        assertEquals("Light", pick?.exerciseId)
    }

    @Test
    fun `the year picker starts at the first workout year and clamps a kept year`() {
        assertEquals(2024, LifetimeRules.firstPickerYear(listOf(2024, 2026), 2026))
        // No workouts, or only future-dated ones: the picker starts at the current year.
        assertEquals(2026, LifetimeRules.firstPickerYear(emptyList(), 2026))
        assertEquals(2026, LifetimeRules.firstPickerYear(listOf(2027), 2026))
        // 2019 kept from another lifter, but this lifter started in 2024 -> 2024.
        assertEquals(2024, LifetimeRules.clampYear(2019, 2024, 2026))
        assertEquals(2025, LifetimeRules.clampYear(2025, 2024, 2026))
        assertEquals(2026, LifetimeRules.clampYear(2030, 2024, 2026))
    }

    @Test
    fun `years come from local day keys`() {
        assertEquals(listOf(2024, 2026), LifetimeRules.yearsOf(listOf(20261204, 20240101, 20260101)))
        val y = LifetimeRules.yearPeriod(2026, utc)
        assertEquals(at(2026, 1, 1) - 12 * 60 * min, y.startMs)
        assertEquals(at(2027, 1, 1) - 12 * 60 * min, y.endMs)
    }

    @Test
    fun `a workout a sync writes while lifetime loads is in all of its numbers or none`() = runBlocking {
        val first = at(2025, 3, 10)
        session("w1", alex, first)
        set("w1", alex, first + 5 * min)
        val now = at(2026, 12, 4)

        // An older workout, in a year of its own, with more sets of another exercise.
        val (stats, lockHeld) = readWithWriteAfterWorkouts(
            write = {
                session("w0", alex, at(2024, 6, 1))
                repeat(2) { set("w0", alex, at(2024, 6, 1) + (it + 1) * min, exercise = squat) }
            },
            read = { db.historyLifetime(alex, now, utc) }
        )
        assertTrue(lockHeld, "lifetime let go of the lock between the workouts and the rest")
        assertEquals(1, stats.totals.workouts)
        assertEquals(listOf(2025), stats.years)
        assertEquals(press, stats.mostDone?.exerciseId)

        // The write did land, and the next read has it in every number.
        val after = db.historyLifetime(alex, now, utc)
        assertEquals(2, after.totals.workouts)
        assertEquals(listOf(2024, 2025), after.years)
        assertEquals(squat, after.mostDone?.exerciseId)
    }

    @Test
    fun `a workout a sync writes while the year in review loads is in all of its numbers or none`() = runBlocking {
        session("w1", alex, at(2026, 2, 1))
        set("w1", alex, at(2026, 2, 1) + 5 * min, weight = 100.0)
        session("w2", alex, at(2026, 3, 1))
        set("w2", alex, at(2026, 3, 1) + 5 * min, weight = 120.0)

        // The third workout makes the press "most improved" (3+ workouts).
        val (year, lockHeld) = readWithWriteAfterWorkouts(
            write = {
                session("w3", alex, at(2026, 4, 1))
                set("w3", alex, at(2026, 4, 1) + 5 * min, weight = 150.0)
            },
            read = { db.historyYearInReview(alex, 2026, utc) }
        )
        assertTrue(lockHeld, "the year in review let go of the lock between the workouts and the rest")
        assertEquals(2, year.totals.workouts)
        assertNull(year.mostImproved)

        val after = db.historyYearInReview(alex, 2026, utc)
        assertEquals(3, after.totals.workouts)
        val improved = after.mostImproved!!
        assertEquals(listOf(press, 100.0, 150.0, 3), listOf(improved.exerciseId, improved.fromLb, improved.toLb, improved.workouts))
    }
}
