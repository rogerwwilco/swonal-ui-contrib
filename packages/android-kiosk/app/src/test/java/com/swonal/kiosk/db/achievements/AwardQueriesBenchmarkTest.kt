package com.swonal.kiosk.db.achievements

import com.swonal.kiosk.achievements.AwardEngine
import com.swonal.kiosk.achievements.AwardInputs
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.history.PrLog
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * A size check, not a timing assertion: 30,000 sets for 2 lifters (600 workouts each, 25 sets per
 * workout, every 10th of Alex's shared with Taylor), plus Sam with one 5-set workout. Prints the median
 * read and fold times of the award reads on this JVM; the kiosk's own numbers come from its `awards:`
 * log line. Sam's read shows the cost for a lifter with little history in a large database.
 */
class AwardQueriesBenchmarkTest {

    private val db = SwonalDatabase(":memory:")
    private val tz = TimeZone.getTimeZone("America/New_York")
    private val alex = runBlocking { db.createUser("Alex", weekStart = Calendar.MONDAY).id }
    private val taylor = runBlocking { db.createUser("Taylor", weekStart = Calendar.SUNDAY).id }
    private val sam = runBlocking { db.createUser("Sam", weekStart = Calendar.MONDAY).id }
    private val exercises = runBlocking {
        listOf("Chest", "Back", "Shoulders", "Arms", "Core", "Legs").mapIndexed { i, group -> db.createExercise("Bench Ex $i", group).id }
    }

    @AfterEach
    fun close() = db.close()

    private fun seed(): Long = runBlocking {
        val firstStart = IsoTime.parseUtcMs("2021-01-04T14:00:00.000Z")
        db.withTx { c ->
            c.prepare("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES (?1, ?2, ?3, 0)").useStmt { ws ->
                c.prepare(
                    "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                        "VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, 0, ?10)"
                ).useStmt { sl ->
                    for ((li, lifter) in listOf(alex, taylor).withIndex()) {
                        for (w in 0 until WORKOUTS_PER_LIFTER) {
                            val sessionId = "s$li-$w"
                            val startMs = firstStart + w * 2 * DAY + li * HOUR
                            ws.bindText(1, sessionId); ws.bindText(2, lifter); ws.bindText(3, IsoTime.formatUtc(startMs))
                            ws.step(); ws.reset(); ws.clearBindings()
                            for (k in 0 until SETS_PER_WORKOUT) {
                                // Every 10th of Alex's workouts, Taylor logs its last 5 sets.
                                val setLifter = if (li == 0 && w % 10 == 0 && k >= SETS_PER_WORKOUT - 5) taylor else lifter
                                val weight = 50.0 + (w % 100) + k
                                val reps = 8 + k % 5
                                sl.bindText(1, "$sessionId-$k"); sl.bindText(2, sessionId)
                                sl.bindText(3, exercises[(w + k / 5) % exercises.size]); sl.bindInt(4, k % 5 + 1)
                                sl.bindText(5, MODES[(w + k) % MODES.size]); sl.bindDouble(6, weight); sl.bindInt(7, reps)
                                sl.bindDouble(8, weight * reps); sl.bindText(9, IsoTime.formatUtc(startMs + (k + 1) * MINUTE))
                                sl.bindText(10, setLifter)
                                sl.step(); sl.reset(); sl.clearBindings()
                            }
                        }
                    }
                    val samStart = firstStart + WORKOUTS_PER_LIFTER * 2 * DAY - DAY
                    ws.bindText(1, "sam-0"); ws.bindText(2, sam); ws.bindText(3, IsoTime.formatUtc(samStart))
                    ws.step(); ws.reset(); ws.clearBindings()
                    for (k in 0 until SAM_SETS) {
                        sl.bindText(1, "sam-0-$k"); sl.bindText(2, "sam-0"); sl.bindText(3, exercises[k % exercises.size])
                        sl.bindInt(4, 1); sl.bindText(5, "standard"); sl.bindDouble(6, 40.0); sl.bindInt(7, 10)
                        sl.bindDouble(8, 400.0); sl.bindText(9, IsoTime.formatUtc(samStart + (k + 1) * MINUTE))
                        sl.bindText(10, sam)
                        sl.step(); sl.reset(); sl.clearBindings()
                    }
                }
            }
            PrLog.rebuildUnlocked(c)
        }
        firstStart + WORKOUTS_PER_LIFTER * 2 * DAY
    }

    /** Median of [RUNS] timed runs (after [WARMUPS] untimed), in ms. */
    private fun medianMs(block: () -> Unit): Long {
        repeat(WARMUPS) { block() }
        val times = (0 until RUNS).map {
            val t0 = System.nanoTime()
            block()
            (System.nanoTime() - t0) / 1_000_000L
        }
        return times.sorted()[RUNS / 2]
    }

    @Test
    fun `award reads on 30k sets for 2 lifters`() = runBlocking {
        val now = seed()
        val workouts = db.withDb { c -> awardWorkoutsUnlocked(c, alex, exercisesUnlocked(c)) }
        assertEquals(WORKOUTS_PER_LIFTER, workouts.size)
        assertEquals(WORKOUTS_PER_LIFTER * SETS_PER_WORKOUT - (WORKOUTS_PER_LIFTER / 10) * 5, workouts.sumOf { it.sets })
        val inputs = AwardInputs(workouts, Calendar.MONDAY, tz, now)
        val lastSession = "s0-${WORKOUTS_PER_LIFTER - 1}"
        val lastSet = "$lastSession-${SETS_PER_WORKOUT - 1}"

        val readMs = medianMs { runBlocking { db.withDb { c -> awardWorkoutsUnlocked(c, alex, exercisesUnlocked(c)) } } }
        val foldMs = medianMs { AwardEngine.compute(inputs) }
        val forMs = medianMs { runBlocking { db.awardsFor(alex, now, tz)!! } }
        val bySetMs = medianMs { runBlocking { db.awardsEarnedBySet(lastSet, now, tz)!! } }
        val inWorkoutMs = medianMs { runBlocking { db.awardsEarnedInWorkout("s0-0", now, tz) } }
        assertEquals(SAM_SETS, db.withDb { c -> awardWorkoutsUnlocked(c, sam, exercisesUnlocked(c)) }.single().sets)
        val samForMs = medianMs { runBlocking { db.awardsFor(sam, now, tz)!! } }
        println(
            "awards benchmark (JVM, 30,000 sets, 2 lifters, $WORKOUTS_PER_LIFTER workouts each): " +
                "read $readMs ms, fold $foldMs ms, awardsFor $forMs ms, awardsEarnedBySet $bySetMs ms, " +
                "awardsEarnedInWorkout (2 lifters) $inWorkoutMs ms, awardsFor (1 workout) $samForMs ms"
        )
        assertEquals(alex, db.awardsEarnedBySet(lastSet, now, tz)!!.userId)
        assertEquals(listOf(alex, taylor), db.awardsEarnedInWorkout("s0-0", now, tz).map { it.userId })
    }

    private companion object {
        const val WORKOUTS_PER_LIFTER = 600
        const val SETS_PER_WORKOUT = 25
        const val SAM_SETS = 5
        const val WARMUPS = 2
        const val RUNS = 5
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        val MODES = listOf("standard", "eccentric", "chains", "standard", "smart_flex", "spotter", "burnout")
    }
}
