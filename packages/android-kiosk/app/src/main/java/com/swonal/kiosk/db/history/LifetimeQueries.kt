package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.util.IsoTime
import java.util.Locale
import java.util.TimeZone

// Lifetime totals and year in review (design §11). Same rules as HistoryQueries: the lifter's own
// live sets, totals from the sets (never workout_sessions.total_volume), PRs from the PR log (never
// personal_records), half-open ranges on the workout's start, local years/months via HistoryCalendar.

/** The exercise the lifter has done in the most workouts. */
data class MostDoneExercise(val exerciseId: String, val name: String?, val workouts: Int, val sets: Int)

/** The local month with the most workouts ([startMs] is its first local midnight). */
data class BestMonth(val startMs: Long, val totals: HistoryTotals)

/** The biggest in-year gain in best weight: best in the first workout of the year → best of the year. */
data class MostImproved(
    val exerciseId: String,
    val name: String?,
    val fromLb: Double,
    val toLb: Double,
    val workouts: Int
) {
    val gainLb: Double get() = toLb - fromLb
}

data class LifetimeStats(
    val totals: HistoryTotals,
    val longestStreakWeeks: Int,
    /** Start of the lifter's first workout, or null before any. */
    val firstWorkoutMs: Long?,
    val mostDone: MostDoneExercise?,
    /** Local years with at least one workout, oldest first. */
    val years: List<Int>
)

data class YearInReview(
    val year: Int,
    val totals: HistoryTotals,
    /** PR events (firsts excluded) set in the lifter's workouts of the year. */
    val prs: Int,
    val bestMonth: BestMonth?,
    val mostImproved: MostImproved?
)

/** One exercise's heaviest set in one workout (rows for [LifetimeRules.mostImproved]). */
data class ExerciseWorkoutBest(
    val exerciseId: String,
    val name: String?,
    val sessionId: String,
    val startMs: Long,
    val bestLb: Double
)

/** Pure lifetime rules, kept apart from SQL so they can be unit-tested. */
object LifetimeRules {

    /** An exercise needs this many workouts in the year to be "most improved". */
    const val MIN_WORKOUTS_FOR_IMPROVED = 3

    private const val WEIGHT_EPSILON = 1e-6

    /** Local years holding a workout, from yyyymmdd day keys, oldest first. */
    fun yearsOf(dayKeys: Collection<Int>): List<Int> = dayKeys.mapTo(sortedSetOf()) { it / 10000 }.toList()

    /**
     * The earliest year the picker reaches: the first year with a workout, never after
     * [currentYear] (a workout synced from a device whose clock runs ahead can't move it forward).
     */
    fun firstPickerYear(years: List<Int>, currentYear: Int): Int = minOf(years.firstOrNull() ?: currentYear, currentYear)

    /** A kept selection (e.g. from another lifter) clamped into [firstYear]..[currentYear]. */
    fun clampYear(year: Int, firstYear: Int, currentYear: Int): Int = year.coerceIn(minOf(firstYear, currentYear), currentYear)

    /** The year's half-open local range [Jan 1, next Jan 1). */
    fun yearPeriod(year: Int, tz: TimeZone): HistoryCalendar.Period {
        val jan1 = HistoryCalendar.startOfDayKey(year * 10000 + 101, tz)
        // Week start is irrelevant for a year.
        return HistoryCalendar.periodContaining(HistoryCalendar.PeriodKind.YEAR, jan1, tz, java.util.Calendar.SUNDAY)
    }

    /**
     * The month with the most workouts; more volume breaks a tie, then the earlier month.
     * Workouts count in the month they started (local time). Null when there are none.
     */
    fun bestMonth(workouts: List<WorkoutSummary>, tz: TimeZone): BestMonth? =
        workouts.groupBy { HistoryCalendar.startOfMonth(it.startMs, tz) }
            .map { (start, ws) -> BestMonth(start, HistoryRules.totalsOf(ws)) }
            .sortedWith(
                compareByDescending<BestMonth> { it.totals.workouts }
                    .thenByDescending { it.totals.volumeLb }
                    .thenBy { it.startMs }
            )
            .firstOrNull()

    /**
     * Among exercises done in at least [MIN_WORKOUTS_FOR_IMPROVED] workouts, the biggest gain from
     * the best weight in the first of those workouts to the best weight of any of them. Only real
     * gains count (bodyweight exercises are filtered out by the query; 0 lb sets never gain).
     * A tie goes to the bigger relative gain, then the name. Null when nothing improved.
     */
    fun mostImproved(rows: List<ExerciseWorkoutBest>): MostImproved? =
        rows.groupBy { it.exerciseId }
            .mapNotNull { (id, perWorkout) ->
                val ordered = perWorkout.sortedWith(compareBy<ExerciseWorkoutBest> { it.startMs }.thenBy { it.sessionId })
                if (ordered.size < MIN_WORKOUTS_FOR_IMPROVED) return@mapNotNull null
                val from = ordered.first().bestLb
                val to = ordered.maxOf { it.bestLb }
                if (to - from <= WEIGHT_EPSILON) return@mapNotNull null
                MostImproved(id, ordered.first().name, from, to, ordered.size)
            }
            .sortedWith(
                compareByDescending<MostImproved> { it.gainLb }
                    .thenByDescending { if (it.fromLb > 0) it.gainLb / it.fromLb else Double.MAX_VALUE }
                    .thenBy { it.name?.lowercase(Locale.US) ?: "￿" }
            )
            .firstOrNull()
}

/** Joins and filters for "this lifter's live sets", as HistoryQueries' (kept private there). */
private const val LIFETIME_OWN_SETS = """
    FROM set_logs sl
    JOIN workout_sessions ws ON ws.id = sl.session_id
    LEFT JOIN exercises ex ON ex.id = sl.exercise_id
    WHERE COALESCE(sl.user_id, ws.user_id) = ?
      AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
"""

/**
 * ws.started_at normalized as HistoryQueries does (kept private there): an offset or missing
 * milliseconds (a JSON restore) still compares in time order; NULL if unparseable, so it never matches.
 */
private const val LIFETIME_STARTED_AT = "strftime('%Y-%m-%dT%H:%M:%fZ', ws.started_at)"

/** 9999-12-31T23:59:59.999Z, as in HistoryQueries (kept private there; not restructured here). */
private const val LIFETIME_MAX_ISO_MS = 253_402_300_799_999L

private fun lifetimeIsoBound(ms: Long): String = IsoTime.formatUtc(ms.coerceIn(0L, LIFETIME_MAX_ISO_MS))

/** The exercise in the most of the lifter's workouts started in [fromMs, untilMs); more sets, then name, break ties. */
suspend fun SwonalDatabase.historyMostDoneExercise(
    userId: String,
    fromMs: Long = 0L,
    untilMs: Long = Long.MAX_VALUE
): MostDoneExercise? = withDb { c -> historyMostDoneExerciseUnlocked(c, userId, fromMs, untilMs) }

private fun SwonalDatabase.historyMostDoneExerciseUnlocked(c: SQLiteConnection, userId: String, fromMs: Long, untilMs: Long): MostDoneExercise? {
    return c.prepare(
        """
        SELECT sl.exercise_id, ex.name, COUNT(DISTINCT ws.id) AS n_workouts, COUNT(*) AS n_sets
        $LIFETIME_OWN_SETS
          AND $LIFETIME_STARTED_AT >= ? AND $LIFETIME_STARTED_AT < ?
        GROUP BY sl.exercise_id
        ORDER BY n_workouts DESC, n_sets DESC, ex.name COLLATE NOCASE ASC, sl.exercise_id ASC
        LIMIT 1
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, lifetimeIsoBound(fromMs))
        s.bindText(3, lifetimeIsoBound(untilMs))
        if (s.step()) MostDoneExercise(s.getText(0), getNullableText(s, 1), s.getInt(2), s.getInt(3)) else null
    }
}

/**
 * The lifter's PR events (firsts excluded) set in their workouts started in [fromMs, untilMs).
 * Bucketed by the workout's start like every other number here, and limited to live sets.
 * Like the other PR-log readers, it first replays exercises marked stale (see [PrLog.replayMarkedUnlocked]).
 */
suspend fun SwonalDatabase.historyPrCountInRange(userId: String, fromMs: Long, untilMs: Long): Int =
    withDb { c -> historyPrCountInRangeUnlocked(c, userId, fromMs, untilMs) }

private fun historyPrCountInRangeUnlocked(c: SQLiteConnection, userId: String, fromMs: Long, untilMs: Long): Int {
    // An exercise that switched to or from bodyweight is replayed first, so its events are current.
    PrLog.replayMarkedUnlocked(c)
    return c.prepare(
        """
        SELECT COUNT(*)
        FROM pr_events pe
        JOIN set_logs sl ON sl.id = pe.set_log_id
        JOIN workout_sessions ws ON ws.id = sl.session_id
        WHERE pe.user_id = ?1 AND COALESCE(sl.user_id, ws.user_id) = ?1 AND pe.kind = '${PrLog.KIND_PR}'
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
          AND $LIFETIME_STARTED_AT >= ?2 AND $LIFETIME_STARTED_AT < ?3
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, lifetimeIsoBound(fromMs))
        s.bindText(3, lifetimeIsoBound(untilMs))
        if (s.step()) s.getInt(0) else 0
    }
}

/**
 * Each exercise's heaviest completed set (reps >= 1) per workout started in [fromMs, untilMs).
 * Bodyweight exercises (by their catalog accessory) are left out: their logged weight isn't a load.
 * Matched as the PR log does: case-insensitive, ignoring surrounding spaces, tabs and line breaks.
 */
suspend fun SwonalDatabase.historyExerciseWorkoutBests(userId: String, fromMs: Long, untilMs: Long): List<ExerciseWorkoutBest> =
    withDb { c -> historyExerciseWorkoutBestsUnlocked(c, userId, fromMs, untilMs) }

private fun SwonalDatabase.historyExerciseWorkoutBestsUnlocked(
    c: SQLiteConnection,
    userId: String,
    fromMs: Long,
    untilMs: Long
): List<ExerciseWorkoutBest> {
    return c.prepare(
        """
        SELECT sl.exercise_id, ex.name, ws.id, $LIFETIME_STARTED_AT, MAX(sl.weight_lb)
        $LIFETIME_OWN_SETS
          AND sl.reps_completed >= 1
          AND UPPER(TRIM(COALESCE(ex.accessory, ''), char(32, 9, 10, 13))) <> '${Accessories.BODYWEIGHT}'
          AND $LIFETIME_STARTED_AT >= ? AND $LIFETIME_STARTED_AT < ?
        GROUP BY sl.exercise_id, ws.id
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, lifetimeIsoBound(fromMs))
        s.bindText(3, lifetimeIsoBound(untilMs))
        val out = ArrayList<ExerciseWorkoutBest>()
        while (s.step()) {
            out += ExerciseWorkoutBest(
                exerciseId = s.getText(0),
                name = getNullableText(s, 1),
                sessionId = s.getText(2),
                startMs = IsoTime.parseUtcMs(s.getText(3)),
                bestLb = s.getDouble(4)
            )
        }
        out
    }
}

/**
 * All-time numbers for the Lifetime tab, read under one lock so a sync write can't land between
 * them (the totals, streak, most-done exercise and years all come from one state of the database).
 */
suspend fun SwonalDatabase.historyLifetime(userId: String, nowMs: Long, tz: TimeZone): LifetimeStats = withDb { c ->
    val workouts = historyWorkoutsUnlocked(c, userId, 0L, Long.MAX_VALUE)
    afterLifetimeWorkoutsForTest?.invoke()
    LifetimeStats(
        totals = HistoryRules.totalsOf(workouts),
        longestStreakWeeks = historyWeeklyStreakUnlocked(c, userId, nowMs, tz).longest,
        firstWorkoutMs = workouts.minOfOrNull { it.startMs },
        mostDone = historyMostDoneExerciseUnlocked(c, userId, 0L, Long.MAX_VALUE),
        years = LifetimeRules.yearsOf(historyWorkoutDayKeysUnlocked(c, userId, tz))
    )
}

/**
 * The lifter's year in review for local calendar [year], read under one lock so a sync write can't
 * land between the totals, the PR count and the per-workout bests.
 */
suspend fun SwonalDatabase.historyYearInReview(userId: String, year: Int, tz: TimeZone): YearInReview {
    val range = LifetimeRules.yearPeriod(year, tz)
    return withDb { c ->
        val workouts = historyWorkoutsUnlocked(c, userId, range.startMs, range.endMs)
        afterLifetimeWorkoutsForTest?.invoke()
        YearInReview(
            year = year,
            totals = HistoryRules.totalsOf(workouts),
            prs = historyPrCountInRangeUnlocked(c, userId, range.startMs, range.endMs),
            bestMonth = LifetimeRules.bestMonth(workouts, tz),
            mostImproved = LifetimeRules.mostImproved(historyExerciseWorkoutBestsUnlocked(c, userId, range.startMs, range.endMs))
        )
    }
}
