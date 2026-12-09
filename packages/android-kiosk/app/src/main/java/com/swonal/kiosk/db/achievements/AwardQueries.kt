package com.swonal.kiosk.db.achievements

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardEngine
import com.swonal.kiosk.achievements.AwardInputs
import com.swonal.kiosk.achievements.AwardSetRow
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.achievements.AwardWorkout
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.achievements.awardWorkoutOf
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.history.PrLog
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.TimeZone

// The reads behind achievements: per-workout aggregates of one lifter's live sets, fed to AwardEngine.
// Same rules as History (docs/history-design.md):
//  - a set belongs to COALESCE(sl.user_id, ws.user_id); deleted sets and deleted workouts never count;
//  - totals come from the sets (never workout_sessions.total_volume or personal_records);
//  - PRs are `pr` events in the PR log, matched on the lifter twice (the event's and the set's);
//  - bodyweight comes from the exercise's catalog accessory;
//  - a workout whose start can't be normalized (or is before 1970) is left out everywhere.
// Each public read takes the database lock once, reads everything it needs, and folds after the lock
// on Dispatchers.Default.
// The rows read grow with workouts × exercises, not with sets: sets are grouped in SQL, and the
// per-set joins (exercise, PR event) are replaced by one read of each.

/** [column] (a stored ISO timestamp) normalized to UTC `yyyy-MM-ddTHH:mm:ss.SSSZ`, as History's queries do; NULL if unparseable. */
private fun awardUtcIso(column: String) = "strftime('%Y-%m-%dT%H:%M:%fZ', $column)"

private val AWARD_STARTED_AT = awardUtcIso("ws.started_at")

/** The earliest start a workout can have and still count (also drops starts SQLite can't read, which are NULL). */
private const val EARLIEST_START_ISO = "1970-01-01T00:00:00.000Z"

/** SQL that is 1 when [accessory] names the bodyweight accessory (case-insensitive, trimmed), as the PR log decides it; else 0. */
private fun bodyweightSql(accessory: String) =
    "UPPER(TRIM(COALESCE($accessory, ''), char(32, 9, 10, 13))) = '${Accessories.BODYWEIGHT}'"

/**
 * SQL that is true when [column] holds a finite number. SQLite keeps ±Infinity as a REAL (NaN can only
 * arrive as NULL, which fails this too); [awardWorkoutOf] ignores a non-finite weight or volume, so
 * the aggregates here do as well.
 */
private fun finiteSql(column: String) = "ABS($column) <= ${Double.MAX_VALUE}"

/**
 * CTE `live_ws`: the live workouts with a readable start (id, user_id, started) that can hold a row for
 * the lifter bound as ?1, which are the workouts they own (a set with no lifter is the owner's) and the
 * workouts where they logged a live set (shared and work-in sets). Rows are still attributed by
 * `COALESCE(sl.user_id, ws.user_id) = ?1`; the scope only keeps the read, and the lock it holds, from
 * growing with other lifters' history. Both halves are index lookups (`idx_sessions_user_started` and
 * one of the `set_logs(user_id, …)` indexes). Materialized, so each start is normalized once per query
 * rather than once per set.
 */
private val LIVE_WORKOUTS = """
    WITH live_ws AS MATERIALIZED (
        SELECT ws.id, ws.user_id, $AWARD_STARTED_AT AS started
        FROM workout_sessions ws
        WHERE ws.id IN (
                SELECT id FROM workout_sessions WHERE user_id = ?1
                UNION
                SELECT session_id FROM set_logs WHERE user_id = ?1 AND deleted_at_ms IS NULL
              )
          AND ws.deleted_at_ms IS NULL AND $AWARD_STARTED_AT >= '$EARLIEST_START_ISO'
    )
"""

/**
 * "This lifter's live sets in their readable workouts" (aliases sl, ws, ex, pe), with the set's `pr`
 * event for this lifter, if any (`pr_events.set_log_id` is unique, so the join never repeats a set).
 * For one workout's rows; bind the lifter as ?1.
 */
private val AWARD_OWN_SETS = """
    FROM set_logs sl
    JOIN workout_sessions ws ON ws.id = sl.session_id
    LEFT JOIN exercises ex ON ex.id = sl.exercise_id
    LEFT JOIN pr_events pe ON pe.set_log_id = sl.id AND pe.kind = '${PrLog.KIND_PR}' AND pe.user_id = ?1
    WHERE COALESCE(sl.user_id, ws.user_id) = ?1
      AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
      AND $AWARD_STARTED_AT >= '$EARLIEST_START_ISO'
"""

private const val TAG = "SwonalAwards"

private const val NANOS_PER_MS = 1_000_000L

/** One lifter's awards from one workout, with their score and streak as of that workout. */
data class LifterAwards(
    val userId: String,
    /** Awards earned in this workout, in [AwardEngine] order. */
    val earned: List<EarnedAward>,
    /** Σ [earned] points. */
    val pointsGained: Int,
    /** The lifter's score through this workout (later workouts left out). */
    val scoreAfter: Int,
    /** History's streak as it stood when this workout started. */
    val streak: HistoryCalendar.Streak
)

/** The awards one logged set earned. */
data class SetAwards(
    val userId: String,
    val sessionId: String,
    /** Awards earned by this set, in [AwardEngine] order; empty when it earned none. */
    val earned: List<EarnedAward>,
    /**
     * [scoreAfter] minus the points of [earned]. Not always the score with the workout cut just before
     * this set: see [awardsEarnedBySet] for a tier a future-dated workout already reached.
     */
    val scoreBefore: Int,
    /** The lifter's score through this set's workout, this set included. */
    val scoreAfter: Int
)

/**
 * [userId]'s awards as of [nowMs] ([tz] buckets days and weeks with their own week start), or null
 * when the read failed or [userId] is empty (an empty lifter is no one): callers hide awards rather
 * than show zeros. Like every award read here, it folds off the caller's thread and rethrows
 * cancellation, which is also how a closed database ends it.
 */
suspend fun SwonalDatabase.awardsFor(userId: String, nowMs: Long, tz: TimeZone): AwardState? = awardRead(null) {
    if (userId.isEmpty()) return@awardRead null
    val read = withDb { c ->
        val started = System.nanoTime()
        PrLog.replayMarkedUnlocked(c)
        val exercises = exercisesUnlocked(c)
        beforeAwardLifterReadForTest?.invoke()
        val lifter = readLifterUnlocked(c, userId, exercises)
        afterAwardReadsForTest?.invoke()
        Timed(lifter, System.nanoTime() - started)
    }
    withContext(Dispatchers.Default) {
        val foldStarted = System.nanoTime()
        val state = AwardEngine.compute(read.value.inputs(nowMs, tz))
        logTiming(read.value.workouts.size, read.nanos, System.nanoTime() - foldStarted)
        state
    }
}

/**
 * The awards each lifter of workout [sessionId] earned in it, as of that workout (score through it,
 * streak when it started). Every lifter with a live set in it is listed, the workout's owner first, then by
 * their first set. Empty when the workout is missing, deleted or has an unreadable start, when
 * nobody has a live set in it, or when the read failed.
 */
suspend fun SwonalDatabase.awardsEarnedInWorkout(sessionId: String, nowMs: Long, tz: TimeZone): List<LifterAwards> =
    awardRead(emptyList()) {
        val read = withDb { c ->
            val started = System.nanoTime()
            PrLog.replayMarkedUnlocked(c)
            val lifterIds = workoutLiftersUnlocked(c, sessionId)
            val exercises = if (lifterIds.isEmpty()) emptyMap() else exercisesUnlocked(c)
            val lifters = lifterIds.map { readLifterUnlocked(c, it, exercises) }
            afterAwardReadsForTest?.invoke()
            Timed(lifters, System.nanoTime() - started)
        }
        withContext(Dispatchers.Default) {
            val foldStarted = System.nanoTime()
            val out = read.value.map { lifter ->
                val inputs = lifter.inputs(nowMs, tz)
                val state = AwardEngine.compute(inputs)
                val earned = state.earned.filter { it.sessionId == sessionId }
                LifterAwards(
                    userId = lifter.userId,
                    earned = earned,
                    pointsGained = earned.sumOf { it.points },
                    scoreAfter = AwardEngine.scoreThrough(state, sessionId, inputs),
                    streak = AwardEngine.streakThrough(inputs, sessionId)
                )
            }
            logTiming(read.value.sumOf { it.workouts.size }, read.nanos, System.nanoTime() - foldStarted)
            out
        }
    }

/**
 * The awards set [setId] earned: the lifter's awards with the set's workout cut to the sets logged up
 * to and including it, minus those with the workout cut just before it, keeping only awards earned in
 * that workout. The lifter and workout come from the set row. Null when the set is missing or deleted,
 * has an empty lifter, its workout is deleted or has an unreadable start, or the read failed.
 *
 * An award whose identity ([AwardEngine.key]) is already earned without this set is not earned by it.
 * So if a future-dated workout already crossed a ladder tier (ladders count future-dated workouts), a
 * set logged now in an earlier workout earns nothing for that tier, even though the tier's date moves
 * to this workout.
 *
 * The workout counts as shared (Work-in) in both cuts once any other lifter has a set in it, so a
 * Work-in completed by a partner's set is never reported for this lifter's later sets (a limitation the
 * design accepts).
 */
suspend fun SwonalDatabase.awardsEarnedBySet(setId: String, nowMs: Long, tz: TimeZone): SetAwards? = awardRead(null) {
    val read = withDb { c ->
        val started = System.nanoTime()
        PrLog.replayMarkedUnlocked(c)
        val snapshot = setOwnerUnlocked(c, setId)?.let { owner ->
            SetSnapshot(
                owner.sessionId,
                owner.startMs,
                readLifterUnlocked(c, owner.userId, exercisesUnlocked(c)),
                workoutSetRowsUnlocked(c, owner.userId, owner.sessionId)
            )
        }
        afterAwardReadsForTest?.invoke()
        Timed(snapshot, System.nanoTime() - started)
    }
    val snapshot = read.value ?: return@awardRead null
    withContext(Dispatchers.Default) {
        val foldStarted = System.nanoTime()
        val result = snapshot.awardsOf(setId, nowMs, tz)
        logTiming(snapshot.lifter.workouts.size, read.nanos, System.nanoTime() - foldStarted)
        result
    }
}

/** One lifter's fold inputs, read under the lock. */
private class LifterRead(val userId: String, val weekStart: Int, val workouts: List<AwardWorkout>) {
    /** The engine's inputs: [workoutsToFold] (by default the lifter's workouts as read) with their week start. */
    fun inputs(nowMs: Long, tz: TimeZone, workoutsToFold: List<AwardWorkout> = workouts) =
        AwardInputs(workoutsToFold, weekStart, tz, nowMs)
}

/** A logged set's lifter, workout and that workout's start, from the set row. */
private class SetOwner(val userId: String, val sessionId: String, val startMs: Long)

/** What [awardsEarnedBySet] reads: the lifter's workouts and the set's workout's own rows, in logged order. */
private class SetSnapshot(val sessionId: String, val startMs: Long, val lifter: LifterRead, val rows: List<AwardSetRow>) {

    /** See [awardsEarnedBySet]; null when [setId] isn't one of the lifter's rows in the workout. */
    fun awardsOf(setId: String, nowMs: Long, tz: TimeZone): SetAwards? {
        val index = rows.indexOfFirst { it.setId == setId }
        if (index < 0) return null
        val partnerJoinMs = lifter.workouts.firstOrNull { it.sessionId == sessionId }?.partnerJoinMs
        val others = lifter.workouts.filter { it.sessionId != sessionId }
        fun cutAt(count: Int): List<AwardWorkout> {
            val cut = awardWorkoutOf(sessionId, startMs, rows.subList(0, count), partnerJoinMs) ?: return others
            return others + cut
        }
        val before = AwardEngine.compute(lifter.inputs(nowMs, tz, cutAt(index)))
        val afterInputs = lifter.inputs(nowMs, tz, cutAt(index + 1))
        val after = AwardEngine.compute(afterInputs)
        val beforeKeys = before.earned.mapTo(HashSet()) { AwardEngine.key(it) }
        val earned = after.earned.filter { it.sessionId == sessionId && AwardEngine.key(it) !in beforeKeys }
        val scoreAfter = AwardEngine.scoreThrough(after, sessionId, afterInputs)
        return SetAwards(lifter.userId, sessionId, earned, scoreAfter - earned.sumOf { it.points }, scoreAfter)
    }
}

/** A value read under the lock and how long the read took. */
private class Timed<T>(val value: T, val nanos: Long)

/** What the aggregates need from an exercise's catalog row. */
internal class ExerciseInfo(val muscleGroup: String?, val bodyweight: Boolean)

/**
 * Runs [block]; any exception but cancellation (in the reads or the fold) is logged, class name only, and
 * becomes [fallback].
 * Cancellation propagates, including a closed database ([com.swonal.kiosk.db.DatabaseClosedException]).
 */
private inline fun <T> awardRead(fallback: T, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    runCatching { android.util.Log.w(TAG, "awards: failed (${e.javaClass.simpleName})") }
    fallback
}

/** Counts and milliseconds only: no ids or names. */
private fun logTiming(workouts: Int, readNanos: Long, foldNanos: Long) {
    runCatching {
        android.util.Log.i(TAG, "awards: $workouts workouts, read ${readNanos / NANOS_PER_MS} ms, fold ${foldNanos / NANOS_PER_MS} ms")
    }
}

/** [userId]'s week start and workouts, on a connection the caller holds (under dbMutex). */
private fun readLifterUnlocked(c: SQLiteConnection, userId: String, exercises: Map<String, ExerciseInfo>): LifterRead =
    LifterRead(userId, HistoryCalendar.resolveWeekStart(weekStartUnlocked(c, userId)), awardWorkoutsUnlocked(c, userId, exercises))

/** The lifter's stored week start (a [java.util.Calendar] day), or null when unset or the profile is deleted. */
private fun weekStartUnlocked(c: SQLiteConnection, userId: String): Int? =
    c.prepare("SELECT week_start FROM users WHERE id = ?1 AND deleted_at_ms IS NULL").useStmt { s ->
        s.bindText(1, userId)
        if (s.step() && !s.isNull(0)) s.getInt(0) else null
    }

/**
 * Every catalog exercise's muscle group and whether it is bodyweight (deleted ones too: their sets
 * still count). A set whose exercise has no row has no group and isn't bodyweight, as a LEFT JOIN reads it.
 */
internal fun exercisesUnlocked(c: SQLiteConnection): Map<String, ExerciseInfo> =
    c.prepare("SELECT id, muscle_group, ${bodyweightSql("accessory")} FROM exercises").useStmt { s ->
        val out = HashMap<String, ExerciseInfo>()
        while (s.step()) out[s.getText(0)] = ExerciseInfo(if (s.isNull(1)) null else s.getText(1), s.getLong(2) != 0L)
        out
    }

/** [awardWorkoutsUnlocked]'s query, one row per (workout, exercise, mode); bind the lifter as ?1. */
internal val AWARD_WORKOUTS_SQL = """
    $LIVE_WORKOUTS
    SELECT sl.session_id, ws.started, sl.exercise_id, sl.mode,
           COUNT(*), COALESCE(SUM(sl.reps_completed), 0),
           COALESCE(SUM(CASE WHEN ${finiteSql("sl.volume_lb")} THEN sl.volume_lb END), 0.0),
           MAX(CASE WHEN sl.reps_completed >= 1 AND ${finiteSql("sl.weight_lb")} THEN sl.weight_lb END)
    FROM live_ws ws
    JOIN set_logs sl ON sl.session_id = ws.id
    WHERE COALESCE(sl.user_id, ws.user_id) = ?1 AND sl.deleted_at_ms IS NULL
    GROUP BY sl.session_id, sl.exercise_id, sl.mode
""".trimIndent()

/**
 * [userId]'s workouts (live sessions with at least one of their live sets and a readable start), each
 * aggregated exactly as [awardWorkoutOf] would aggregate its rows. Sets are grouped per (workout,
 * exercise, mode) in SQL, so the rows read grow with workouts × exercises, not with sets: the
 * heaviest set per group skips bodyweight exercises here ([exercises]), and modes are normalized here,
 * as [awardWorkoutOf] does both per row.
 */
internal fun awardWorkoutsUnlocked(c: SQLiteConnection, userId: String, exercises: Map<String, ExerciseInfo>): List<AwardWorkout> {
    val builders = LinkedHashMap<String, WorkoutBuilder>()
    c.prepare(AWARD_WORKOUTS_SQL).useStmt { s ->
        s.bindText(1, userId)
        while (s.step()) {
            val sessionId = s.getText(0)
            val w = builders.getOrPut(sessionId) { WorkoutBuilder(sessionId, IsoTime.parseUtcMs(s.getText(1))) }
            val exerciseId = s.getText(2)
            val exercise = exercises[exerciseId]
            w.sets += s.getInt(4)
            w.reps += s.getLong(5)
            w.volumeLb += s.getDouble(6)
            if (!s.isNull(7) && exercise?.bodyweight != true) {
                val heaviest = s.getDouble(7)
                if (w.heaviestLb.let { it == null || heaviest > it }) w.heaviestLb = heaviest
            }
            w.exerciseIds += exerciseId
            w.catalogGroups += exercise?.muscleGroup
            explorerModeOf(if (s.isNull(3)) null else s.getText(3))?.let { w.modes += it }
        }
    }
    if (builders.isEmpty()) return emptyList()
    for ((sessionId, prs) in prsPerWorkoutUnlocked(c, userId)) builders[sessionId]?.prs = prs
    val partners = partnerJoinsUnlocked(c, userId, builders.mapValues { it.value.startMs })
    return builders.values.map { it.build(partners[it.sessionId]) }
}

/**
 * Per workout: [userId]'s live sets with a `pr` event for [userId] (the event's lifter and the set's
 * must both match). Driven by the lifter's events, which are few next to their sets.
 */
private fun prsPerWorkoutUnlocked(c: SQLiteConnection, userId: String): Map<String, Int> =
    c.prepare(
        """
        SELECT sl.session_id, COUNT(*)
        FROM pr_events pe
        JOIN set_logs sl ON sl.id = pe.set_log_id
        JOIN workout_sessions ws ON ws.id = sl.session_id
        WHERE pe.user_id = ?1 AND pe.kind = '${PrLog.KIND_PR}' AND COALESCE(sl.user_id, ws.user_id) = ?1
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
        GROUP BY sl.session_id
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        val out = HashMap<String, Int>()
        while (s.step()) out[s.getText(0)] = s.getInt(1)
        out
    }

/**
 * Per workout in [startsMs] (session id to its start) that has a live set by anyone but [userId]
 * (another profile, deleted or not): when the first of those sets was logged, normalized to UTC, or the
 * workout's start when none of their times can be read (the partner was there all the same). One
 * indexed lookup per workout. Workouts without such a set are left out; a set with an empty lifter
 * belongs to no one.
 */
private fun partnerJoinsUnlocked(c: SQLiteConnection, userId: String, startsMs: Map<String, Long>): Map<String, Long> =
    c.prepare(
        """
        SELECT COUNT(*), MIN(${awardUtcIso("o.timestamp")})
        FROM set_logs o
        JOIN workout_sessions os ON os.id = o.session_id
        WHERE o.session_id = ?1
          AND o.deleted_at_ms IS NULL AND os.deleted_at_ms IS NULL
          AND COALESCE(o.user_id, os.user_id) NOT IN (?2, '')
        """.trimIndent()
    ).useStmt { s ->
        val out = HashMap<String, Long>()
        for ((sessionId, startMs) in startsMs) {
            s.bindText(1, sessionId)
            s.bindText(2, userId)
            if (s.step() && s.getLong(0) > 0L) out[sessionId] = if (s.isNull(1)) startMs else IsoTime.parseUtcMs(s.getText(1))
            s.reset()
            s.clearBindings()
        }
        out
    }

/**
 * The lifters with a live set in workout [sessionId] (live, readable start): the workout's owner
 * first, then by their first set's time (unreadable times last), then by lifter id. An empty lifter
 * belongs to no one and is left out.
 */
private fun workoutLiftersUnlocked(c: SQLiteConnection, sessionId: String): List<String> =
    c.prepare(
        """
        SELECT COALESCE(sl.user_id, ws.user_id)
        FROM set_logs sl
        JOIN workout_sessions ws ON ws.id = sl.session_id
        WHERE sl.session_id = ?1
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
          AND $AWARD_STARTED_AT >= '$EARLIEST_START_ISO'
          AND COALESCE(sl.user_id, ws.user_id) <> ''
        GROUP BY COALESCE(sl.user_id, ws.user_id)
        ORDER BY MAX(COALESCE(sl.user_id, ws.user_id) = ws.user_id) DESC,
                 MIN(${awardUtcIso("sl.timestamp")}) IS NULL, MIN(${awardUtcIso("sl.timestamp")}),
                 COALESCE(sl.user_id, ws.user_id)
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, sessionId)
        val out = ArrayList<String>()
        while (s.step()) out += s.getText(0)
        out
    }

/**
 * The live set [setId]'s lifter, workout and workout start; null if it, or its workout, is deleted,
 * the start is unreadable, or the set has an empty lifter (it belongs to no one).
 */
private fun setOwnerUnlocked(c: SQLiteConnection, setId: String): SetOwner? =
    c.prepare(
        """
        SELECT COALESCE(sl.user_id, ws.user_id), sl.session_id, $AWARD_STARTED_AT
        FROM set_logs sl
        JOIN workout_sessions ws ON ws.id = sl.session_id
        WHERE sl.id = ?1
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
          AND $AWARD_STARTED_AT >= '$EARLIEST_START_ISO'
          AND COALESCE(sl.user_id, ws.user_id) <> ''
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, setId)
        if (s.step()) SetOwner(s.getText(0), s.getText(1), IsoTime.parseUtcMs(s.getText(2))) else null
    }

/** [userId]'s live sets in workout [sessionId], in logged order (normalized time, then rowid). */
internal fun workoutSetRowsUnlocked(c: SQLiteConnection, userId: String, sessionId: String): List<AwardSetRow> =
    c.prepare(
        """
        SELECT sl.id, sl.exercise_id, sl.weight_lb, sl.reps_completed, COALESCE(sl.volume_lb, 0.0), sl.mode,
               ex.muscle_group, ${bodyweightSql("ex.accessory")}, pe.id IS NOT NULL
        $AWARD_OWN_SETS
          AND sl.session_id = ?2
        ORDER BY ${awardUtcIso("sl.timestamp")} ASC, sl.rowid ASC
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, sessionId)
        val out = ArrayList<AwardSetRow>()
        while (s.step()) {
            out += AwardSetRow(
                setId = s.getText(0),
                exerciseId = s.getText(1),
                weightLb = s.getDouble(2),
                reps = s.getInt(3),
                volumeLb = s.getDouble(4),
                mode = if (s.isNull(5)) null else s.getText(5),
                catalogGroup = if (s.isNull(6)) null else s.getText(6),
                bodyweight = s.getLong(7) != 0L,
                isPr = s.getLong(8) != 0L
            )
        }
        out
    }

/** [raw] normalized as [awardWorkoutOf] normalizes a mode (trim + lowercase), if it is one of [AwardCatalog.EXPLORER_MODES]. */
private fun explorerModeOf(raw: String?): String? =
    raw?.trim()?.lowercase(Locale.US)?.takeIf { it in AwardCatalog.EXPLORER_MODES }

/** Running aggregates of one workout's grouped rows. */
private class WorkoutBuilder(val sessionId: String, val startMs: Long) {
    var sets = 0
    var reps = 0L
    var volumeLb = 0.0
    var prs = 0
    var heaviestLb: Double? = null
    val exerciseIds = HashSet<String>()
    val catalogGroups = HashSet<String?>()
    val modes = HashSet<String>()

    fun build(partnerJoinMs: Long?) =
        AwardWorkout(sessionId, startMs, sets, reps, volumeLb, prs, heaviestLb, exerciseIds, catalogGroups, modes, partnerJoinMs)
}
