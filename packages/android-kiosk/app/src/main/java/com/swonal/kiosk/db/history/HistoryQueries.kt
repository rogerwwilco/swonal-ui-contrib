package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.util.IsoTime
import java.util.TimeZone

// Shared History queries. Rules every query here follows:
//  - a set belongs to its own lifter, COALESCE(sl.user_id, ws.user_id), not to whoever started the workout;
//  - rows with deleted_at_ms set (sets or workouts) never count;
//  - totals come from the sets, never workout_sessions.total_volume or personal_records (both only go up);
//  - ranges are half-open [fromMs, untilMs) on the workout's start, so a workout that crosses
//    midnight counts on the day it started. Local-day grouping happens in Kotlin, never SQLite localtime.

/** Joins and filters for "this lifter's live sets" (aliases sl, ws, ex, wt): bind the lifter as the first parameter. */
private const val OWN_SETS = """
    FROM set_logs sl
    JOIN workout_sessions ws ON ws.id = sl.session_id
    LEFT JOIN exercises ex ON ex.id = sl.exercise_id
    LEFT JOIN workout_templates wt ON wt.id = ws.template_id
    WHERE COALESCE(sl.user_id, ws.user_id) = ?
      AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
"""

/** 9999-12-31T23:59:59.999Z: the latest instant an ISO timestamp can hold, so "until forever" still compares. */
private const val MAX_ISO_MS = 253_402_300_799_999L

private fun isoBound(ms: Long): String = IsoTime.formatUtc(ms.coerceIn(0L, MAX_ISO_MS))

/**
 * [column] (a stored ISO timestamp) rewritten in [isoBound]'s exact format, so text comparison,
 * MIN/MAX and ORDER BY follow time order even for one stored without milliseconds or with an offset
 * (a JSON restore), and IsoTime can parse it. NULL if unparseable, so it never matches a range.
 */
private fun utcIso(column: String) = "strftime('%Y-%m-%dT%H:%M:%fZ', $column)"

private val STARTED_AT = utcIso("ws.started_at")

/**
 * The lifter's workouts started in [fromMs, untilMs), newest first. A workout appears only if the
 * lifter has at least one live set in it; the counts are that lifter's sets only. The duration
 * uses every live set in the workout (partners share its clock), per [HistoryRules.workoutTimes].
 */
suspend fun SwonalDatabase.historyWorkouts(userId: String, fromMs: Long, untilMs: Long): List<WorkoutSummary> =
    withDb { c -> historyWorkoutsUnlocked(c, userId, fromMs, untilMs) }

/** [historyWorkouts] on a connection the caller already holds (under dbMutex). */
internal fun SwonalDatabase.historyWorkoutsUnlocked(c: SQLiteConnection, userId: String, fromMs: Long, untilMs: Long): List<WorkoutSummary> {
    return c.prepare(
        """
        SELECT ws.id, wt.name, $STARTED_AT, ${utcIso("ws.completed_at")},
               COUNT(*), COALESCE(SUM(sl.reps_completed), 0), COALESCE(SUM(sl.volume_lb), 0.0),
               COUNT(DISTINCT sl.exercise_id),
               (SELECT MAX(${utcIso("a.timestamp")}) FROM set_logs a WHERE a.session_id = ws.id AND a.deleted_at_ms IS NULL)
        $OWN_SETS
          AND $STARTED_AT >= ? AND $STARTED_AT < ?
        GROUP BY ws.id
        ORDER BY $STARTED_AT DESC
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, isoBound(fromMs))
        s.bindText(3, isoBound(untilMs))
        val out = mutableListOf<WorkoutSummary>()
        while (s.step()) {
            val startMs = IsoTime.parseUtcMs(s.getText(2))
            val finishMs = getNullableText(s, 3)?.let { IsoTime.parseUtcMs(it, Long.MIN_VALUE) }?.takeIf { it != Long.MIN_VALUE }
            val lastSetMs = IsoTime.parseUtcMs(getNullableText(s, 8), startMs)
            val times = HistoryRules.workoutTimes(startMs, finishMs, lastSetMs)
            out += WorkoutSummary(
                sessionId = s.getText(0),
                routineName = getNullableText(s, 1),
                startMs = startMs,
                endMs = times.endMs,
                durationMs = times.durationMs,
                approximate = times.approximate,
                sets = s.getInt(4),
                reps = s.getInt(5),
                volumeLb = s.getDouble(6),
                exerciseCount = s.getInt(7)
            )
        }
        out
    }
}

/** The lifter's live sets in one workout, in the order they were logged. */
suspend fun SwonalDatabase.historyWorkoutSets(sessionId: String, userId: String): List<HistorySet> =
    withDb { c -> historyWorkoutSetsUnlocked(c, sessionId, userId) }

/** [historyWorkoutSets] on a connection the caller already holds (under dbMutex). */
internal fun SwonalDatabase.historyWorkoutSetsUnlocked(c: SQLiteConnection, sessionId: String, userId: String): List<HistorySet> {
    return c.prepare(
        """
        SELECT sl.id, sl.session_id, sl.exercise_id, ex.name, ex.muscle_group, ex.accessory,
               sl.set_number, sl.mode, sl.weight_lb, sl.reps_completed, sl.volume_lb, ${utcIso("sl.timestamp")}
        $OWN_SETS
          AND sl.session_id = ?
        ORDER BY ${utcIso("sl.timestamp")} ASC, sl.rowid ASC
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, sessionId)
        val out = mutableListOf<HistorySet>()
        while (s.step()) {
            out += HistorySet(
                id = s.getText(0),
                sessionId = s.getText(1),
                exerciseId = s.getText(2),
                exerciseName = getNullableText(s, 3),
                muscleGroup = getNullableText(s, 4),
                accessory = getNullableText(s, 5),
                setNumber = s.getInt(6),
                mode = s.getText(7),
                weightLb = s.getDouble(8),
                reps = s.getInt(9),
                volumeLb = s.getDouble(10),
                timestampMs = IsoTime.parseUtcMs(getNullableText(s, 11))
            )
        }
        out
    }
}

/** Workouts, sets, reps, volume and time for the lifter's workouts started in [fromMs, untilMs). */
suspend fun SwonalDatabase.historyTotals(userId: String, fromMs: Long, untilMs: Long): HistoryTotals =
    HistoryRules.totalsOf(historyWorkouts(userId, fromMs, untilMs))

/** The same totals per local day in [tz], oldest first; days without a workout are left out. */
suspend fun SwonalDatabase.historyDailyTotals(userId: String, fromMs: Long, untilMs: Long, tz: TimeZone): List<DayTotals> =
    HistoryRules.totalsByDay(historyWorkouts(userId, fromMs, untilMs), tz)

/** The lifter's set count per display muscle group (see [HistoryRules.displayMuscleGroup]), empty groups left out. */
suspend fun SwonalDatabase.historySetsPerMuscleGroup(userId: String, fromMs: Long, untilMs: Long): Map<String, Int> =
    withDb { c -> historySetsPerMuscleGroupUnlocked(c, userId, fromMs, untilMs) }

/** [historySetsPerMuscleGroup] on a connection the caller already holds (under dbMutex). */
internal fun SwonalDatabase.historySetsPerMuscleGroupUnlocked(c: SQLiteConnection, userId: String, fromMs: Long, untilMs: Long): Map<String, Int> {
    return c.prepare(
        """
        SELECT ex.muscle_group, COUNT(*)
        $OWN_SETS
          AND $STARTED_AT >= ? AND $STARTED_AT < ?
        GROUP BY ex.muscle_group
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, isoBound(fromMs))
        s.bindText(3, isoBound(untilMs))
        val counts = HashMap<String?, Int>()
        while (s.step()) counts[getNullableText(s, 0)] = s.getInt(1)
        HistoryRules.setsPerDisplayGroup(counts)
    }
}

/**
 * Every local day (yyyymmdd key in [tz]) on which the lifter started a workout with a live set of
 * theirs, sorted. Workouts starting after [untilMs] are left out (pass now, so a workout synced from
 * a device whose clock runs ahead doesn't count early); one starting exactly at [untilMs] counts.
 */
suspend fun SwonalDatabase.historyWorkoutDayKeys(userId: String, tz: TimeZone, untilMs: Long = Long.MAX_VALUE): List<Int> =
    withDb { c -> historyWorkoutDayKeysUnlocked(c, userId, tz, untilMs) }

/** [historyWorkoutDayKeys] on a connection the caller already holds (under dbMutex). */
internal fun SwonalDatabase.historyWorkoutDayKeysUnlocked(c: SQLiteConnection, userId: String, tz: TimeZone, untilMs: Long = Long.MAX_VALUE): List<Int> {
    return c.prepare("SELECT DISTINCT $STARTED_AT $OWN_SETS AND $STARTED_AT <= ?").useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, isoBound(untilMs))
        val days = sortedSetOf<Int>()
        while (s.step()) HistoryCalendar.dayKeyOfIso(s.getText(0), tz)?.let { days += it }
        days.toList()
    }
}

/** The lifter's current and longest weekly streak as of [nowMs], using their own week start; later workouts don't count. */
suspend fun SwonalDatabase.historyWeeklyStreak(userId: String, nowMs: Long, tz: TimeZone): HistoryCalendar.Streak =
    withDb { c -> historyWeeklyStreakUnlocked(c, userId, nowMs, tz) }

/** [historyWeeklyStreak] on a connection the caller already holds (under dbMutex): week start and days from one state. */
internal fun SwonalDatabase.historyWeeklyStreakUnlocked(c: SQLiteConnection, userId: String, nowMs: Long, tz: TimeZone): HistoryCalendar.Streak {
    // The live profile's week start, as getUserById reads it (a missing or deleted profile gets the default).
    val stored = c.prepare("SELECT week_start FROM users WHERE id = ? AND deleted_at_ms IS NULL").useStmt { s ->
        s.bindText(1, userId)
        if (s.step()) getNullableLong(s, 0)?.toInt() else null
    }
    val weekStart = HistoryCalendar.resolveWeekStart(stored)
    return HistoryCalendar.weeklyStreak(historyWorkoutDayKeysUnlocked(c, userId, tz, nowMs), HistoryCalendar.dayKey(nowMs, tz), weekStart)
}
