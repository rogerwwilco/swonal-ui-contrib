package com.swonal.kiosk.db.achievements

import androidx.sqlite.execSQL
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.achievements.awardWorkoutOf
import com.swonal.kiosk.db.DatabaseClosedException
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.history.HistoryEditStatus
import com.swonal.kiosk.db.history.PrLog
import com.swonal.kiosk.db.history.deleteHistorySet
import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.db.history.historyWeeklyStreak
import com.swonal.kiosk.db.history.undoHistoryEdit
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AwardQueriesDbTest {

    private val db = SwonalDatabase(":memory:")
    private val ny = TimeZone.getTimeZone("America/New_York")

    private val alex = runBlocking { db.createUser("Alex", weekStart = Calendar.MONDAY).id }
    private val taylor = runBlocking { db.createUser("Taylor", weekStart = Calendar.SUNDAY).id }
    private val sam = runBlocking { db.createUser("Sam", weekStart = Calendar.MONDAY).id }
    private val press = runBlocking { db.createExercise("Award Press", "Chest").id }
    private val row = runBlocking { db.createExercise("Award Row", "Back").id }
    private val grip = runBlocking { db.createExercise("Award Grip", "Forearms (custom)").id }

    /** Stored the way a REST edit can leave it: lower case with spaces around. */
    private val pullUp = runBlocking { db.createExercise("Award Pull-up", "Back", accessory = " bodyweight ").id }

    @AfterEach
    fun close() = db.close()

    /** A New York local time "yyyy-MM-dd HH:mm" as epoch ms. */
    private fun at(local: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = ny }.parse(local)!!.time

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun session(id: String, startMs: Long, owner: String = alex) = sessionAt(id, IsoTime.formatUtc(startMs), owner)

    /** A workout whose start is stored as given (a JSON restore can leave offsets or junk). */
    private fun sessionAt(id: String, startedAt: String, owner: String = alex) =
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('$id', '$owner', '$startedAt', 0)")

    /**
     * A set written straight to the table, as a sync pull writes one (no PR event until the log is
     * rebuilt). [lifter] null stores a NULL user_id; [weight] and [volume] are SQL literals.
     */
    private fun rawSet(
        id: String,
        sessionId: String,
        timestamp: String,
        exercise: String = press,
        weight: String = "50",
        reps: Int = 10,
        volume: String = "$weight * $reps",
        lifter: String? = alex,
        mode: String = "standard"
    ) {
        val user = lifter?.let { "'$it'" } ?: "NULL"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                "VALUES ('$id', '$sessionId', '$exercise', 1, '$mode', $weight, $reps, $volume, '$timestamp', 0, $user)"
        )
    }

    private fun rawSet(id: String, sessionId: String, atMs: Long, exercise: String = press, weight: Int = 50, reps: Int = 10, lifter: String? = alex) =
        rawSet(id, sessionId, IsoTime.formatUtc(atMs), exercise, weight.toString(), reps, lifter = lifter)

    /** A set logged the way the kiosk logs one (its PR event is written at insert); returns its id. */
    private fun log(sessionId: String, atMs: Long, weight: Double, reps: Int = 10, exercise: String = press): String = runBlocking {
        db.setLogClockMs = { atMs }
        db.insertSetAndEvaluatePr(
            sessionId, null, exercise, 1, "standard", 0, weight, reps, weight * reps, null, Units.estimateEpley1Rm(weight, reps)
        )!!.setLog.id
    }

    private fun rebuildPrLog() = runBlocking { db.withTx { c -> PrLog.rebuildUnlocked(c) } }

    private fun awards(user: String = alex, now: Long): AwardState = runBlocking { db.awardsFor(user, now, ny)!! }

    /** (award, tier, workout) for every award earned, in order. */
    private fun earned(state: AwardState) = state.earned.map { Triple(it.id, it.tier, it.sessionId) }

    private fun progress(state: AwardState, id: AwardId): Double = state.progress.first { it.id == id }.current

    @Test
    fun `deleted sets and workouts never count and Undo brings them back`() = runBlocking {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00"))
        rawSet("a1", "w1", at("2026-11-02 09:05"))
        rawSet("a2", "w1", at("2026-11-02 09:10"), exercise = row)
        session("w2", at("2026-11-04 09:00"))
        rawSet("b1", "w2", at("2026-11-04 09:05"))

        val all = awards(now = now)
        assertEquals(listOf(Triple(AwardId.WORKOUTS, 1, "w1"), Triple(AwardId.STRONG_WEEK, 1, "w2")), earned(all))
        assertEquals(2.0, progress(all, AwardId.EXERCISES_TRIED))

        val setDelete = db.deleteHistorySet("a2", activeSessionId = null)
        assertEquals(HistoryEditStatus.DONE, setDelete.status)
        assertEquals(1.0, progress(awards(now = now), AwardId.EXERCISES_TRIED))
        assertEquals(HistoryEditStatus.DONE, db.undoHistoryEdit(setDelete.undo!!, activeSessionId = null))
        assertEquals(2.0, progress(awards(now = now), AwardId.EXERCISES_TRIED))

        val workoutDelete = db.deleteHistoryWorkout("w1", activeSessionId = null)
        assertEquals(HistoryEditStatus.DONE, workoutDelete.status)
        val withoutW1 = awards(now = now)
        // The first workout is now w2, and one day a week is no Strong week.
        assertEquals(listOf(Triple(AwardId.WORKOUTS, 1, "w2")), earned(withoutW1))
        assertEquals(1.0, progress(withoutW1, AwardId.WORKOUTS))

        assertEquals(HistoryEditStatus.DONE, db.undoHistoryEdit(workoutDelete.undo!!, activeSessionId = null))
        assertEquals(earned(all), earned(awards(now = now)))
    }

    @Test
    fun `a set re-attributed to the partner moves out of one lifter's awards and into the other's`() = runBlocking {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00"))
        rawSet("a1", "w1", at("2026-11-02 09:05"))
        rawSet("a2", "w1", at("2026-11-02 09:10"), exercise = row)
        assertEquals(2.0, progress(awards(now = now), AwardId.EXERCISES_TRIED))
        assertTrue(awards(taylor, now).earned.isEmpty())

        // A pull hands the row set to Taylor.
        exec("UPDATE set_logs SET user_id = '$taylor' WHERE id = 'a2'")
        val a = awards(now = now)
        val t = awards(taylor, now)
        assertEquals(1.0, progress(a, AwardId.EXERCISES_TRIED))
        assertEquals(listOf(Triple(AwardId.WORKOUTS, 1, "w1")), earned(t))
        assertEquals(1.0, progress(t, AwardId.EXERCISES_TRIED))
        // Each is now the other's partner in w1.
        assertEquals(listOf(1, 1), listOf(a.partnerWorkouts, t.partnerWorkouts))
    }

    @Test
    fun `a PR event that names another lifter is not counted for anyone`() = runBlocking {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00"))
        rawSet("a1", "w1", at("2026-11-02 09:05"), weight = 100)
        rawSet("a2", "w1", at("2026-11-02 09:10"), weight = 110)
        // Taylor's own first set (not a PR), so Taylor's read reaches the PR count.
        rawSet("t1", "w1", at("2026-11-02 09:12"), weight = 60, lifter = taylor)
        rebuildPrLog()
        assertEquals(1.0, progress(awards(now = now), AwardId.PRS_SET))
        assertEquals(0.0, progress(awards(taylor, now), AwardId.PRS_SET))

        // A stale event: the set is still Alex's, but the event names Taylor.
        exec("UPDATE pr_events SET user_id = '$taylor' WHERE set_log_id = 'a2'")
        assertEquals(0.0, progress(awards(now = now), AwardId.PRS_SET))
        // Taylor is in the workout, but the set is Alex's.
        assertEquals(0.0, progress(awards(taylor, now), AwardId.PRS_SET))
    }

    @Test
    fun `a loaded bodyweight set and a set without reps never count for Heavy hitter`() = runBlocking {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00"))
        rawSet("a1", "w1", at("2026-11-02 09:05"), weight = 90)
        // Pull-ups with a 150 lb load: bodyweight by the catalog accessory, whatever the load.
        rawSet("a2", "w1", at("2026-11-02 09:10"), exercise = pullUp, weight = 150, reps = 5)
        rawSet("a3", "w1", at("2026-11-02 09:15"), weight = 120, reps = 0)

        val s = awards(now = now)
        assertFalse(s.earned.any { it.id == AwardId.HEAVY_HITTER })
        assertEquals(90.0, progress(s, AwardId.HEAVY_HITTER))
        // Every set still counts for the totals, the 0-rep set included.
        assertEquals(2.0, progress(s, AwardId.EXERCISES_TRIED))
        assertEquals(15.0, progress(s, AwardId.REPS))
        assertEquals(1650.0, progress(s, AwardId.TOTAL_WEIGHT))

        // The same sets on an exercise that isn't bodyweight count.
        exec("UPDATE exercises SET accessory = 'HANDLES' WHERE id = '$pullUp'")
        val heavy = awards(now = now).earned.filter { it.id == AwardId.HEAVY_HITTER }.map { it.tier }
        assertEquals(listOf(1, 2), heavy)
    }

    @Test
    fun `each lifter's own week start buckets the weekly awards`() = runBlocking {
        val now = at("2026-11-10 12:00")
        // Sunday Nov 8 and Monday Nov 9: one week for Taylor (Sunday weeks), two for Alex (Monday weeks).
        session("a-sun", at("2026-11-08 09:00")); rawSet("a1", "a-sun", at("2026-11-08 09:05"))
        session("a-mon", at("2026-11-09 09:00")); rawSet("a2", "a-mon", at("2026-11-09 09:05"))
        session("t-sun", at("2026-11-08 10:00"), owner = taylor); rawSet("t1", "t-sun", at("2026-11-08 10:05"), lifter = taylor)
        session("t-mon", at("2026-11-09 10:00"), owner = taylor); rawSet("t2", "t-mon", at("2026-11-09 10:05"), lifter = taylor)

        val a = awards(now = now)
        assertFalse(a.earned.any { it.id == AwardId.STRONG_WEEK })
        assertEquals(HistoryCalendar.Streak(2, 2), a.streak)
        val t = awards(taylor, now)
        assertEquals(listOf(Triple(AwardId.STRONG_WEEK, 1, "t-mon")), earned(t).filter { it.first == AwardId.STRONG_WEEK })
        assertEquals(HistoryCalendar.Streak(1, 1), t.streak)

        // Read at every load: Alex switching to Sunday weeks re-buckets at once.
        exec("UPDATE users SET week_start = ${Calendar.SUNDAY} WHERE id = '$alex'")
        val sunday = awards(now = now)
        assertEquals(listOf(Triple(AwardId.STRONG_WEEK, 1, "a-mon")), earned(sunday).filter { it.first == AwardId.STRONG_WEEK })
        assertEquals(HistoryCalendar.Streak(1, 1), sunday.streak)
    }

    @Test
    fun `a future-dated workout counts for ladders but not for this week or the streak`() = runBlocking {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00")); rawSet("a1", "w1", at("2026-11-02 09:05"))
        // Stamped tomorrow by a device whose clock runs ahead.
        session("wf", at("2026-11-11 09:00")); rawSet("f1", "wf", at("2026-11-11 09:05"), exercise = row)

        val s = awards(now = now)
        assertEquals(2.0, progress(s, AwardId.WORKOUTS))
        assertEquals(2.0, progress(s, AwardId.EXERCISES_TRIED))
        assertFalse(s.thisWeekHasWorkout)
        assertEquals(0, s.strongWeekDaysThisWeek)
        assertEquals(HistoryCalendar.Streak(1, 1), s.streak)
        assertEquals(db.historyWeeklyStreak(alex, now, ny), s.streak)
    }

    @Test
    fun `a workout whose start cannot be read is left out everywhere`() = runBlocking {
        val now = at("2026-11-10 12:00")
        sessionAt("wx", "not a date"); rawSet("x1", "wx", at("2026-11-01 09:05"))
        sessionAt("wy", "1969-12-31T12:00:00.000Z"); rawSet("y1", "wy", at("2026-11-01 09:10"))
        session("w1", at("2026-11-02 09:00")); rawSet("a1", "w1", at("2026-11-02 09:05"))

        val s = awards(now = now)
        // Read as 1970, either would make w1 a Comeback and the second workout.
        assertEquals(listOf(Triple(AwardId.WORKOUTS, 1, "w1")), earned(s))
        assertEquals(1.0, progress(s, AwardId.WORKOUTS))
        assertNull(db.awardsEarnedBySet("x1", now, ny))
        assertNull(db.awardsEarnedBySet("y1", now, ny))
        assertTrue(db.awardsEarnedInWorkout("wx", now, ny).isEmpty())
    }

    @Test
    fun `the streak matches History's on future, deleted, partner, offset and no-lifter sets`() = runBlocking {
        val now = at("2026-12-02 12:00")
        session("w1", at("2026-10-27 09:00")); rawSet("a1", "w1", at("2026-10-27 09:05"))
        // Its only set is deleted: no workout that week.
        session("w2", at("2026-11-03 09:00")); rawSet("a2", "w2", at("2026-11-03 09:05"))
        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = 'a2'")
        // A deleted workout.
        session("w3", at("2026-11-10 09:00")); rawSet("a3", "w3", at("2026-11-10 09:05"))
        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = 'w3'")
        // Monday 00:30 in New York, stored with its offset (05:30Z); a set with no lifter is the owner's.
        sessionAt("w4", "2026-11-16T00:30:00-05:00"); rawSet("a4", "w4", at("2026-11-16 00:35"), lifter = null)
        // Alex's set in Taylor's workout.
        session("w5", at("2026-11-24 09:00"), owner = taylor)
        rawSet("t5", "w5", at("2026-11-24 09:01"), lifter = taylor)
        rawSet("a5", "w5", at("2026-11-24 09:05"))
        session("w6", at("2026-12-01 09:00")); rawSet("a6", "w6", at("2026-12-01 09:05"))
        // After now.
        session("w7", at("2026-12-10 09:00")); rawSet("a7", "w7", at("2026-12-10 09:05"))
        // A no-lifter set in Taylor's workout is Taylor's, not Alex's.
        session("w8", at("2026-11-03 10:00"), owner = taylor); rawSet("t8", "w8", at("2026-11-03 10:05"), lifter = null)

        val s = awards(now = now)
        // Weeks of Oct 26, Nov 16, Nov 23 and Nov 30.
        assertEquals(HistoryCalendar.Streak(3, 3), s.streak)
        assertEquals(db.historyWeeklyStreak(alex, now, ny), s.streak)
        assertEquals(db.historyWeeklyStreak(taylor, now, ny), awards(taylor, now).streak)
    }

    @Test
    @Timeout(30)
    fun `a write started during awardsFor's reads lands only after them, and they never see it`() = runBlocking {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00")); rawSet("a1", "w1", at("2026-11-02 09:05"))
        session("w2", at("2026-11-04 09:00"))
        val lockHeld = AtomicBoolean(false)
        val writeDone = AtomicBoolean(false)
        val landedMidRead = AtomicBoolean(true)
        val writerError = AtomicReference<Throwable?>(null)
        val writer = AtomicReference<Thread?>(null)
        // Midway through awardsFor's reads (PR replay and exercises read, the lifter's workouts not yet).
        db.beforeAwardLifterReadForTest = {
            db.beforeAwardLifterReadForTest = null
            lockHeld.set(db.dbMutex.isLocked)
            val w = Thread {
                try {
                    rawSet("b1", "w2", at("2026-11-04 09:05"))
                    writeDone.set(true)
                } catch (t: Throwable) {
                    writerError.set(t)
                }
            }
            writer.set(w)
            w.start()
            // Give the write a window to land. While the reads hold the lock it can't, so with correct
            // code the window always runs out (the wait never decides a pass). If the lock isn't held
            // here, or is let go before the lifter's reads, a writer that reaches it within the window
            // lands first and the assertions below catch it.
            val deadline = System.nanoTime() + WRITE_WINDOW_NS
            while (!writeDone.get() && writerError.get() == null && System.nanoTime() < deadline) Thread.yield()
            landedMidRead.set(writeDone.get())
        }
        val s = try {
            awards(now = now)
        } finally {
            db.beforeAwardLifterReadForTest = null
        }
        writer.get()!!.join()
        writerError.get()?.let { throw it }
        assertTrue(lockHeld.get(), "the award reads didn't hold the database lock")
        assertFalse(landedMidRead.get(), "a write landed in the middle of the award reads")
        // The reads after the hook ran before the write: w2 has no set yet, so one workout.
        assertEquals(1.0, progress(s, AwardId.WORKOUTS))
        // The write landed once the reads let go of the lock, and the next read sees it.
        assertTrue(writeDone.get())
        assertEquals(2.0, progress(awards(now = now), AwardId.WORKOUTS))
    }

    @Test
    fun `every award read runs its reads once, under the lock`() = runBlocking {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00")); rawSet("a1", "w1", at("2026-11-02 09:05"))
        val calls = AtomicInteger()
        val unlocked = AtomicInteger()
        db.afterAwardReadsForTest = {
            calls.incrementAndGet()
            if (!db.dbMutex.isLocked) unlocked.incrementAndGet()
        }
        try {
            db.awardsFor(alex, now, ny)
            db.awardsEarnedInWorkout("w1", now, ny)
            db.awardsEarnedBySet("a1", now, ny)
        } finally {
            db.afterAwardReadsForTest = null
        }
        assertEquals(3, calls.get())
        assertEquals(0, unlocked.get())
    }

    @Test
    fun `the set that logs the 10th PR earns PRs set and nothing else`() = runBlocking {
        val now = at("2026-11-09 12:00")
        session("w1", at("2026-11-02 09:00"))
        // A first and then 9 PRs: 100, 104, ... 136 lb.
        for (i in 0 until 10) log("w1", at("2026-11-02 09:00") + (i + 1) * MINUTE, 100.0 + 4 * i)
        session("w2", at("2026-11-09 09:00"))
        val light = log("w2", at("2026-11-09 09:01"), 50.0)
        val tenth = log("w2", at("2026-11-09 09:02"), 140.0)

        val r = db.awardsEarnedBySet(tenth, now, ny)!!
        assertEquals(listOf(alex, "w2"), listOf(r.userId, r.sessionId))
        assertEquals(listOf(Triple(AwardId.PRS_SET, 1, "w2")), r.earned.map { Triple(it.id, it.tier, it.sessionId) })
        assertEquals(25, r.earned.single().points)
        // w1: Workouts 10 + Total weight 10 + Heavy hitter 25 + PR haul 15 + Big day 5.
        assertEquals(listOf(65, 90), listOf(r.scoreBefore, r.scoreAfter))
        assertEquals(90, awards(now = now).score)

        val none = db.awardsEarnedBySet(light, now, ny)!!
        assertTrue(none.earned.isEmpty())
        assertEquals(listOf(65, 65), listOf(none.scoreBefore, none.scoreAfter))
    }

    @Test
    fun `a set earns nothing for a tier a future-dated workout already reached`() = runBlocking {
        val now = at("2026-11-09 12:00")
        session("wf", at("2026-12-20 09:00"))
        log("wf", at("2026-12-20 09:05"), 50.0)
        session("w1", at("2026-11-09 09:00"))
        val first = log("w1", at("2026-11-09 09:05"), 50.0)

        val r = db.awardsEarnedBySet(first, now, ny)!!
        // Workouts 1 was already earned (in wf); the tier's date moves to w1, but it isn't new.
        assertTrue(r.earned.isEmpty())
        assertEquals(listOf(10, 10), listOf(r.scoreBefore, r.scoreAfter))
        assertEquals(listOf(Triple(AwardId.WORKOUTS, 1, "w1")), earned(awards(now = now)))
    }

    @Test
    fun `sets are cut in the order they were logged even when stored with offsets`() = runBlocking {
        val now = at("2026-11-09 12:00")
        session("w1", at("2026-11-09 09:00"))
        rawSet("s1", "w1", "2026-11-09T14:00:00.000Z", weight = "100")
        rawSet("s3", "w1", "2026-11-09T14:05:00Z", weight = "110")
        rawSet("s2", "w1", "2026-11-09T14:10:00.000Z", weight = "120")
        // 14:15Z, though as text it sorts before all of them.
        rawSet("s4", "w1", "2026-11-09T09:15:00-05:00", weight = "130")
        rebuildPrLog()

        suspend fun earnedBy(setId: String) = db.awardsEarnedBySet(setId, now, ny)!!.earned.map { it.id to it.tier }
        assertEquals(listOf(AwardId.WORKOUTS to 1, AwardId.HEAVY_HITTER to 1), earnedBy("s1"))
        assertEquals(emptyList<Pair<AwardId, Int>>(), earnedBy("s2"))
        // The third PR in logged order (s3, s2, s4) makes the PR haul.
        assertEquals(listOf(AwardId.PR_HAUL to 1), earnedBy("s4"))
    }

    @Test
    fun `a workout lists each lifter's awards as of that workout, owner first`() = runBlocking {
        val now = at("2026-11-20 12:00")
        session("w1", at("2026-11-02 09:00")); rawSet("a1", "w1", at("2026-11-02 09:05"))
        session("w2", at("2026-11-09 09:00"))
        // Taylor logs first, but Alex owns the workout.
        rawSet("t2", "w2", at("2026-11-09 09:01"), weight = 60, lifter = taylor)
        rawSet("a2", "w2", at("2026-11-09 09:05"), weight = 100)
        // A third lifter whose only set has a time that can't be read comes last.
        rawSet("s2", "w2", "not a time", weight = "40", lifter = sam)
        session("w3", at("2026-11-16 09:00")); rawSet("a3", "w3", at("2026-11-16 09:05"), weight = 150)

        val lifters = db.awardsEarnedInWorkout("w2", now, ny)
        assertEquals(listOf(alex, taylor, sam), lifters.map { it.userId })
        val (a, t) = lifters
        assertEquals(listOf(AwardId.HEAVY_HITTER to 1), a.earned.map { it.id to it.tier })
        // Score and streak as of w2: w3's Heavy hitter 150 and third week aren't in them.
        assertEquals(listOf(25, 35), listOf(a.pointsGained, a.scoreAfter))
        assertEquals(HistoryCalendar.Streak(2, 2), a.streak)
        assertEquals(listOf(AwardId.WORKOUTS to 1), t.earned.map { it.id to it.tier })
        assertEquals(listOf(10, 10), listOf(t.pointsGained, t.scoreAfter))
        assertEquals(HistoryCalendar.Streak(1, 1), t.streak)

        val today = awards(now = now)
        assertEquals(85, today.score)
        assertEquals(HistoryCalendar.Streak(3, 3), today.streak)
    }

    /**
     * One workout with every kind of row: decimals, a 0-rep set, modes with spaces and capitals, a
     * loaded bodyweight set, infinite weight and volume, a custom group, a no-lifter set, the
     * partner's set, an empty-lifter set and a deleted set. Plus a plain second workout.
     */
    private fun seedMixed() {
        session("w1", at("2026-11-02 09:00"))
        rawSet("c1", "w1", IsoTime.formatUtc(at("2026-11-02 09:01")), weight = "100.5")
        rawSet("c2", "w1", IsoTime.formatUtc(at("2026-11-02 09:02")), weight = "110.5", reps = 8, mode = " Eccentric ")
        rawSet("c3", "w1", IsoTime.formatUtc(at("2026-11-02 09:03")), exercise = row, weight = "120", reps = 0, mode = "CHAINS")
        rawSet("c4", "w1", IsoTime.formatUtc(at("2026-11-02 09:04")), exercise = pullUp, weight = "150", reps = 5, mode = "spotter")
        rawSet("c5", "w1", IsoTime.formatUtc(at("2026-11-02 09:05")), weight = "9e999", reps = 3, volume = "9e999", mode = "smart_flex")
        rawSet("c6", "w1", IsoTime.formatUtc(at("2026-11-02 09:06")), exercise = row, weight = "80", lifter = null, mode = "burnout")
        // Would be a PR if it had a lifter: the PR log skips sets without one.
        rawSet("c7", "w1", IsoTime.formatUtc(at("2026-11-02 09:07")), weight = "130", lifter = null)
        rawSet("c8", "w1", IsoTime.formatUtc(at("2026-11-02 09:08")), exercise = grip, weight = "40")
        rawSet("t1", "w1", IsoTime.formatUtc(at("2026-11-02 09:09")), weight = "60", lifter = taylor)
        rawSet("e1", "w1", IsoTime.formatUtc(at("2026-11-02 09:00")), weight = "70", lifter = "")
        rawSet("d1", "w1", IsoTime.formatUtc(at("2026-11-02 09:10")), weight = "200")
        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = 'd1'")
        session("w2", at("2026-11-04 09:00")); rawSet("b1", "w2", at("2026-11-04 09:05"))
        rebuildPrLog()
    }

    @Test
    fun `workout aggregates equal awardWorkoutOf over the same rows`() = runBlocking {
        seedMixed()
        db.withDb { c ->
            val workouts = awardWorkoutsUnlocked(c, alex, exercisesUnlocked(c)).sortedBy { it.startMs }
            assertEquals(listOf("w1", "w2"), workouts.map { it.sessionId })
            for (w in workouts) {
                val rows = workoutSetRowsUnlocked(c, alex, w.sessionId)
                assertEquals(awardWorkoutOf(w.sessionId, w.startMs, rows, w.partnerJoinMs), w)
            }
            val w1 = workouts.first()
            assertEquals(at("2026-11-02 09:00"), w1.startMs)
            assertEquals(8, w1.sets)
            assertEquals(56L, w1.reps)
            // c5's infinite volume and weight are ignored; c3 (0 reps) and c4 (bodyweight) aren't the heaviest.
            assertEquals(5139.0, w1.volumeLb)
            assertEquals(130.0, w1.heaviestLb)
            // c2 and c5 beat the press best; c7 has no lifter, c3 no reps.
            assertEquals(2, w1.prs)
            assertEquals(setOf(press, row, pullUp, grip), w1.exerciseIds)
            assertEquals(setOf<String?>("Chest", "Back", "Forearms (custom)"), w1.catalogGroups)
            assertEquals(setOf("eccentric", "chains", "spotter", "smart_flex", "burnout"), w1.modes)
            // Taylor's set; the empty-lifter set belongs to no one.
            assertEquals(at("2026-11-02 09:09"), w1.partnerJoinMs)
        }
    }

    @Test
    fun `a set with no lifter is the owner's without a PR and an empty lifter is no one's`() = runBlocking {
        seedMixed()
        val now = at("2026-11-10 12:00")
        val rows = db.withDb { c -> workoutSetRowsUnlocked(c, alex, "w1") }
        assertEquals(listOf("c1", "c2", "c3", "c4", "c5", "c6", "c7", "c8"), rows.map { it.setId })
        assertEquals(listOf(false, true, false, false, true, false, false, false), rows.map { it.isPr })
        assertEquals(listOf(false, false, false, true, false, false, false, false), rows.map { it.bodyweight })

        assertEquals(listOf(alex, taylor), db.awardsEarnedInWorkout("w1", now, ny).map { it.userId })
        assertNull(db.awardsEarnedBySet("e1", now, ny))
        assertNull(db.awardsFor("", now, ny))
        // Every mode used in w1: Mode explorer, earned by c6, the burnout set without a lifter.
        val byC6 = db.awardsEarnedBySet("c6", now, ny)!!
        assertEquals(alex, byC6.userId)
        assertEquals(listOf(AwardId.MODE_EXPLORER), byC6.earned.map { it.id })
    }

    @Test
    fun `a partner whose set times cannot be read still shares the workout`() = runBlocking {
        val now = at("2026-11-20 12:00")
        // Taylor's only set has a time that can't be read: Taylor was there, so it is shared from the start.
        session("w1", at("2026-11-02 09:00")); rawSet("a1", "w1", at("2026-11-02 09:05"))
        rawSet("t1", "w1", "not a time", lifter = taylor)
        // One readable and one unreadable partner set: the readable time is the join.
        session("w2", at("2026-11-04 09:00")); rawSet("a2", "w2", at("2026-11-04 09:05"))
        rawSet("t2", "w2", "not a time", lifter = taylor)
        rawSet("t3", "w2", at("2026-11-04 09:07"), lifter = taylor)
        // A deleted partner set and an empty-lifter set share nothing.
        session("w3", at("2026-11-06 09:00")); rawSet("a3", "w3", at("2026-11-06 09:05"))
        rawSet("t4", "w3", at("2026-11-06 09:06"), lifter = taylor)
        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = 't4'")
        session("w4", at("2026-11-08 09:00")); rawSet("a4", "w4", at("2026-11-08 09:05"))
        rawSet("e4", "w4", "not a time", lifter = "")

        val joins = db.withDb { c -> awardWorkoutsUnlocked(c, alex, exercisesUnlocked(c)) }
            .associate { it.sessionId to it.partnerJoinMs }
        assertEquals(
            mapOf("w1" to at("2026-11-02 09:00"), "w2" to at("2026-11-04 09:07"), "w3" to null, "w4" to null),
            joins
        )
        assertEquals(2, awards(now = now).partnerWorkouts)
        // Taylor's side: w1 counts though Taylor's own set time is unreadable (Alex's a1 is the partner).
        assertEquals(2, awards(taylor, now).partnerWorkouts)
        // The workout's lifters agree: Taylor is listed in w1.
        assertEquals(listOf(alex, taylor), db.awardsEarnedInWorkout("w1", now, ny).map { it.userId })
    }

    @Test
    fun `another lifter's history never changes a lifter's awards, and sets in someone else's workout still count`() = runBlocking {
        val now = at("2026-11-20 12:00")
        // Taylor owns no workout: their only set is in Alex's w1.
        session("w1", at("2026-11-02 09:00")); rawSet("a1", "w1", at("2026-11-02 09:05"))
        rawSet("t1", "w1", at("2026-11-02 09:10"), exercise = row, lifter = taylor)
        // A set with no lifter is the owner's.
        session("w2", at("2026-11-04 09:00")); rawSet("n1", "w2", at("2026-11-04 09:05"), lifter = null)
        rebuildPrLog()

        suspend fun read() = Triple(
            db.withDb { c -> listOf(alex, taylor).map { awardWorkoutsUnlocked(c, it, exercisesUnlocked(c)).sortedBy { w -> w.sessionId } } },
            listOf(awards(alex, now), awards(taylor, now)),
            db.awardsEarnedInWorkout("w1", now, ny)
        )
        val before = read()
        val (alexWorkouts, taylorWorkouts) = before.first
        assertEquals(listOf("w1" to 1, "w2" to 1), alexWorkouts.map { it.sessionId to it.sets })
        assertEquals(listOf("w1" to 1), taylorWorkouts.map { it.sessionId to it.sets })
        assertEquals(setOf(row), taylorWorkouts.single().exerciseIds)
        assertEquals(listOf(Triple(AwardId.WORKOUTS, 1, "w1")), earned(before.second[1]))

        // Sam: 300 workouts of 4 sets (every other set with no lifter, so Sam's as owner), one deleted.
        exec(
            """
            WITH RECURSIVE n(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM n WHERE i < 299)
            INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms)
            SELECT 'sam-' || i, '$sam', strftime('%Y-%m-%dT%H:%M:%fZ', '2026-06-01T13:00:00Z', '+' || i || ' hours'), 0 FROM n
            """.trimIndent()
        )
        exec(
            """
            WITH RECURSIVE k(j) AS (SELECT 0 UNION ALL SELECT j + 1 FROM k WHERE j < 3)
            INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id)
            SELECT ws.id || '-' || j, ws.id, CASE WHEN j % 2 = 0 THEN '$press' ELSE '$row' END, j + 1, 'standard',
                   60 + j, 10, (60 + j) * 10, ws.started_at, 0, CASE WHEN j % 2 = 0 THEN '$sam' END
            FROM workout_sessions ws, k WHERE ws.user_id = '$sam'
            """.trimIndent()
        )
        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = 'sam-0'")
        rebuildPrLog()
        assertEquals(299, db.withDb { c -> awardWorkoutsUnlocked(c, sam, exercisesUnlocked(c)) }.size)

        assertEquals(before, read())
    }

    @Test
    fun `the workouts read reaches only the lifter's workouts, through indexes`() = runBlocking {
        val plan = db.withDb { c ->
            c.prepare("EXPLAIN QUERY PLAN $AWARD_WORKOUTS_SQL").useStmt { s ->
                s.bindText(1, alex)
                val out = ArrayList<Pair<Long, String>>()
                while (s.step()) out += s.getLong(1) to s.getText(3)
                out
            }
        }
        // The one scan is of the materialized live_ws itself; workout_sessions and set_logs are only searched.
        assertEquals(listOf(0L to "SCAN ws"), plan.filter { it.second.startsWith("SCAN") }, plan.toString())
        assertTrue(plan.any { it.second.startsWith("SEARCH workout_sessions USING INDEX idx_sessions_user_started") }, plan.toString())
        assertTrue(plan.any { it.second.startsWith("SEARCH set_logs USING INDEX idx_setlogs_user_") }, plan.toString())
        assertTrue(plan.any { it.second.startsWith("SEARCH sl USING INDEX idx_setlogs_session") }, plan.toString())
    }

    @Test
    fun `a missing or deleted set earns nothing`() = runBlocking {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00"))
        rawSet("a1", "w1", at("2026-11-02 09:05"))
        rawSet("a2", "w1", at("2026-11-02 09:10"))
        assertNull(db.awardsEarnedBySet("missing", now, ny))
        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = 'a1'")
        assertNull(db.awardsEarnedBySet("a1", now, ny))
        assertEquals(listOf(AwardId.WORKOUTS), db.awardsEarnedBySet("a2", now, ny)!!.earned.map { it.id })
        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = 'w1'")
        assertNull(db.awardsEarnedBySet("a2", now, ny))
        assertTrue(db.awardsEarnedInWorkout("w1", now, ny).isEmpty())
    }

    @Test
    fun `a failed read hides awards and cancellation still propagates`() = runBlocking<Unit> {
        val now = at("2026-11-10 12:00")
        session("w1", at("2026-11-02 09:00")); rawSet("a1", "w1", at("2026-11-02 09:05"))
        db.afterAwardReadsForTest = { throw IllegalStateException("disk I/O error") }
        try {
            assertNull(db.awardsFor(alex, now, ny))
            assertTrue(db.awardsEarnedInWorkout("w1", now, ny).isEmpty())
            assertNull(db.awardsEarnedBySet("a1", now, ny))
            db.afterAwardReadsForTest = { throw CancellationException("left the screen") }
            assertThrows(CancellationException::class.java) { runBlocking { db.awardsFor(alex, now, ny) } }
        } finally {
            db.afterAwardReadsForTest = null
        }
        // A closed database ends the read as cancelled (DatabaseClosedException), like every other reader.
        db.close()
        assertThrows(DatabaseClosedException::class.java) { runBlocking { db.awardsFor(alex, now, ny) } }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val WRITE_WINDOW_NS = 500_000_000L
    }
}
