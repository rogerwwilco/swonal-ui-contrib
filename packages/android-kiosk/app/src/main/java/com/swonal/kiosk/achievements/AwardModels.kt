package com.swonal.kiosk.achievements

import com.swonal.kiosk.history.HistoryCalendar
import java.util.Locale
import java.util.TimeZone

// Award engine types. Plain data, computed on demand from History data: never stored, synced or
// serialized (no @Serializable), so changing a rule only changes what is computed next time.

/** Every award, in display order. The first seven are ladders (see [AwardCatalog.LADDERS]); the rest are badges. */
enum class AwardId {
    TOTAL_WEIGHT, WORKOUTS, WEEKLY_STREAK, PRS_SET, EXERCISES_TRIED, REPS, HEAVY_HITTER,
    PR_HAUL, BIG_DAY, WORK_IN, FULL_BODY_WEEK, COMEBACK, STRONG_WEEK, MODE_EXPLORER
}

/** One workout of the lifter: a live session with ≥1 of their live sets and a readable start. */
data class AwardWorkout(
    val sessionId: String,
    val startMs: Long,
    /** Live sets of this lifter (for display; the engine doesn't use it). */
    val sets: Int,
    val reps: Long,
    val volumeLb: Double,
    /** Own sets with a `pr` event for this lifter. */
    val prs: Int,
    /** Max weight over non-bodyweight sets with reps ≥ 1; null if none. */
    val heaviestLb: Double?,
    val exerciseIds: Set<String>,
    /** Raw `ex.muscle_group` values; the engine maps them with [com.swonal.kiosk.db.history.HistoryRules.displayMuscleGroup]. */
    val catalogGroups: Set<String?>,
    /** Allowlisted modes used ([AwardCatalog.EXPLORER_MODES]), normalized (trim + lowercase). */
    val modes: Set<String>,
    /**
     * First live set by any other lifter in the session (the workout's start when none of their set
     * times is readable); null if no other lifter has a live set. The engine only checks presence.
     */
    val partnerJoinMs: Long?
)

/** One live set of a workout, in logged order (used to cut a workout before/after a set). */
data class AwardSetRow(
    /** The set's id, so a caller can cut the workout at it (not read by [awardWorkoutOf]). */
    val setId: String,
    val exerciseId: String,
    val weightLb: Double,
    val reps: Int,
    val volumeLb: Double,
    val mode: String?,
    val catalogGroup: String?,
    val bodyweight: Boolean,
    val isPr: Boolean
)

/**
 * Builds a workout from its rows (null when [rows] is empty). Every row counts for every total, 0-rep
 * sets included; only the heaviest set needs reps ≥ 1 and a non-bodyweight exercise. A non-finite
 * weight or volume (corrupt row) is ignored; the row's other fields still count. Modes are
 * normalized (`trim().lowercase(Locale.US)`) and only [AwardCatalog.EXPLORER_MODES] are kept.
 */
fun awardWorkoutOf(sessionId: String, startMs: Long, rows: List<AwardSetRow>, partnerJoinMs: Long?): AwardWorkout? {
    if (rows.isEmpty()) return null
    var reps = 0L
    var volume = 0.0
    var prs = 0
    var heaviest: Double? = null
    val exercises = HashSet<String>()
    val groups = HashSet<String?>()
    val modes = HashSet<String>()
    for (r in rows) {
        reps += r.reps
        if (r.volumeLb.isFinite()) volume += r.volumeLb
        if (r.isPr) prs++
        if (!r.bodyweight && r.reps >= 1 && r.weightLb.isFinite() && (heaviest == null || r.weightLb > heaviest)) {
            heaviest = r.weightLb
        }
        exercises += r.exerciseId
        groups += r.catalogGroup
        val mode = r.mode?.trim()?.lowercase(Locale.US)
        if (mode != null && mode in AwardCatalog.EXPLORER_MODES) modes += mode
    }
    return AwardWorkout(sessionId, startMs, rows.size, reps, volume, prs, heaviest, exercises, groups, modes, partnerJoinMs)
}

/**
 * What the engine folds over. [weekStart] is the lifter's week start as a [java.util.Calendar] day
 * constant; an out-of-range value falls back to the region default, as [HistoryCalendar.resolveWeekStart] does.
 */
data class AwardInputs(
    /** Any order; the engine orders by (startMs, sessionId). */
    val workouts: List<AwardWorkout>,
    val weekStart: Int,
    val tz: TimeZone,
    val nowMs: Long
)

/** One award earned in one workout. */
data class EarnedAward(
    val id: AwardId,
    /** Ladders: 1-based tier ([AwardCatalog.Ladder.tierCount] `+ k` = the k-th endless repeat); badges: instance 1..N. */
    val tier: Int,
    /** Ladders: the tier's threshold (e.g. Total weight 10_000, 6_000_000 for its first endless repeat); badges: null. */
    val threshold: Long?,
    val points: Int,
    /** The workout that earned it. */
    val sessionId: String,
    val sessionStartMs: Long,
    /** Streak tiers and week-based badges (Strong week, Full-body week, Comeback): week-start epoch day. */
    val weekKey: Long?
)

/** How far the lifter is toward the next award of [id]. */
data class AwardProgress(val id: AwardId, val current: Double, val target: Double)

/**
 * One lifter's awards as of `nowMs`. The this-week fields use only workouts started by now;
 * [modesUsed] and [partnerWorkouts] count every workout. Sets are unordered: show groups in
 * [com.swonal.kiosk.db.history.HistoryRules.MUSCLE_GROUP_ORDER].
 */
data class AwardState(
    /** Workout order; within a workout, [AwardId] declaration order then tier. */
    val earned: List<EarnedAward>,
    /** In [AwardId] order: unfinished ladders, then Work-in, Full-body week, Strong week, Mode explorer when open. */
    val progress: List<AwardProgress>,
    /** Σ [earned] points. */
    val score: Int,
    /** History's streak: `HistoryCalendar.weeklyStreak(day keys ≤ now, today, weekStart)`. */
    val streak: HistoryCalendar.Streak,
    /** The week holding now has a workout started by now. */
    val thisWeekHasWorkout: Boolean,
    /** Different days with a workout this week (Strong week needs [AwardCatalog.STRONG_WEEK_DAYS]). */
    val strongWeekDaysThisWeek: Int,
    /** Full-body display groups trained this week (Other excluded). */
    val fullBodyGroupsThisWeek: Set<String>,
    /** Built-in modes ever used ([AwardCatalog.EXPLORER_MODES]). */
    val modesUsed: Set<String>,
    /** Workouts in which another lifter also logged a set. */
    val partnerWorkouts: Int
)
