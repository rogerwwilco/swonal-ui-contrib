package com.swonal.kiosk.achievements

import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.history.HistoryCalendar

/**
 * The award rules: one fold over the lifter's workouts, oldest first. Every award is earned in a
 * workout (its date is that workout's start). No DB and no Android UI; the result depends only on the
 * inputs (an out-of-range week start falls back to the device region, as History does).
 *
 * Ladders and the badges that aren't week-based count every workout, future-dated ones included (as
 * Lifetime totals do). The streak and the week-based awards (streak tiers, Strong week, Full-body week,
 * Comeback) use only workouts started at or before `nowMs` (as History's streak does), bucketed by the
 * lifter's week start in the given time zone.
 */
object AwardEngine {

    /** Workout order: (startMs, sessionId). Written out so sorting doesn't box every start time. */
    private val ORDER: Comparator<AwardWorkout> = Comparator { a, b ->
        val byStart = a.startMs.compareTo(b.startMs)
        if (byStart != 0) byStart else a.sessionId.compareTo(b.sessionId)
    }

    /** Order of awards earned in the same workout: [AwardId] declaration order, then tier. */
    private val WITHIN_WORKOUT: Comparator<EarnedAward> = compareBy<EarnedAward> { it.id.ordinal }.thenBy { it.tier }

    /** Week keys are epoch days, so consecutive weeks are this far apart. */
    private const val DAYS_PER_WEEK = 7L

    /** "No week yet", as [HistoryCalendar.weeklyStreak] marks it. */
    private const val NO_WEEK = Long.MIN_VALUE

    /** One local week's distinct workout days and full-body groups so far. */
    private class WeekTally {
        val days = HashSet<Int>()
        val groups = HashSet<String>()
    }

    /** Every award earned in [inputs]' workouts, the score, progress and this week's state. See [AwardState]. */
    fun compute(inputs: AwardInputs): AwardState {
        val workouts = inputs.workouts.sortedWith(ORDER)
        val weekStart = HistoryCalendar.resolveWeekStart(inputs.weekStart)
        val todayKey = HistoryCalendar.dayKey(inputs.nowMs, inputs.tz)
        val thisWeek = HistoryCalendar.weekStartEpochDay(todayKey, weekStart)
        val weekOfDay = HashMap<Int, Long>()
        val displayGroups = HashMap<String?, String>()

        val weightTrack = LadderTrack(AwardCatalog.TOTAL_WEIGHT)
        val workoutsTrack = LadderTrack(AwardCatalog.WORKOUTS)
        val streakTrack = LadderTrack(AwardCatalog.WEEKLY_STREAK)
        val prsTrack = LadderTrack(AwardCatalog.PRS_SET)
        val exercisesTrack = LadderTrack(AwardCatalog.EXERCISES_TRIED)
        val repsTrack = LadderTrack(AwardCatalog.REPS)
        val heavyTrack = LadderTrack(AwardCatalog.HEAVY_HITTER)

        var volume = 0.0
        var reps = 0L
        var prs = 0L
        var heaviest = 0.0
        val exercises = HashSet<String>()
        val modes = HashSet<String>()
        var partnerWorkouts = 0
        val badgeCounts = IntArray(AwardId.entries.size)
        var workIn = false
        var explorer = false

        val pastDayKeys = HashSet<Int>()
        // Per week, not just the current one: workout order is time order, but a DST fall-back across
        // midnight can step the local date back into an earlier week (St. John's, 2010-11-07 00:01).
        val tallies = HashMap<Long, WeekTally>()
        var latestWeek = NO_WEEK
        var latestDay = 0 // a day key in latestWeek
        var run = 0 // weeks in a row ending at latestWeek
        var longestRun = 0
        val fullBody = AwardCatalog.FULL_BODY_GROUPS.size

        val earned = ArrayList<EarnedAward>()
        val inWorkout = ArrayList<EarnedAward>()
        for ((index, w) in workouts.withIndex()) {
            inWorkout.clear()
            fun badge(id: AwardId, weekKey: Long? = null) = recordBadge(id, w, weekKey, badgeCounts, inWorkout)

            // Ladders and the badges that aren't week-based: every workout, future-dated included.
            val workoutVolume = finite(w.volumeLb)
            volume += workoutVolume
            reps += w.reps
            prs += w.prs
            exercises += w.exerciseIds
            val workoutHeaviest = finite(w.heaviestLb ?: 0.0)
            if (workoutHeaviest > heaviest) heaviest = workoutHeaviest
            weightTrack.advance(volume, w, null, inWorkout)
            workoutsTrack.advance((index + 1).toDouble(), w, null, inWorkout)
            prsTrack.advance(prs.toDouble(), w, null, inWorkout)
            exercisesTrack.advance(exercises.size.toDouble(), w, null, inWorkout)
            repsTrack.advance(reps.toDouble(), w, null, inWorkout)
            heavyTrack.advance(heaviest, w, null, inWorkout)
            if (w.prs >= AwardCatalog.PR_HAUL_PRS) badge(AwardId.PR_HAUL)
            if (workoutVolume + AwardCatalog.EPS >= AwardCatalog.BIG_DAY_LB) badge(AwardId.BIG_DAY)
            if (w.partnerJoinMs != null) partnerWorkouts++
            if (!workIn && partnerWorkouts == AwardCatalog.WORK_IN_WORKOUTS) {
                workIn = true
                badge(AwardId.WORK_IN)
            }
            for (m in w.modes) if (m in AwardCatalog.EXPLORER_MODES) modes += m
            if (!explorer && modes.size == AwardCatalog.EXPLORER_MODES.size) {
                explorer = true
                badge(AwardId.MODE_EXPLORER)
            }

            // Week-based awards: workouts started by now only.
            if (w.startMs <= inputs.nowMs) {
                val day = HistoryCalendar.dayKey(w.startMs, inputs.tz)
                val week = weekOfDay.getOrPut(day) { HistoryCalendar.weekStartEpochDay(day, weekStart) }
                pastDayKeys += day
                var tally = tallies[week]
                if (tally == null) {
                    tally = WeekTally()
                    tallies[week] = tally
                    if (week > latestWeek) {
                        val hadWeek = latestWeek != NO_WEEK
                        run = if (hadWeek && week - latestWeek == DAYS_PER_WEEK) run + 1 else 1
                        if (run > longestRun) longestRun = run
                        // Comeback is judged when the workout happens: against the latest week so far.
                        if (hadWeek && week - latestWeek >= AwardCatalog.COMEBACK_GAP_DAYS) badge(AwardId.COMEBACK, week)
                        latestWeek = week
                        latestDay = day
                    } else {
                        // A new week behind the latest (DST stepped the date back) may join two runs:
                        // recount them exactly as History does. Never a comeback.
                        val runs = HistoryCalendar.weeklyStreak(pastDayKeys, latestDay, weekStart)
                        run = runs.current
                        if (runs.longest > longestRun) longestRun = runs.longest
                    }
                    streakTrack.advance(longestRun.toDouble(), w, week, inWorkout)
                }
                if (tally.days.add(day) && tally.days.size == AwardCatalog.STRONG_WEEK_DAYS) badge(AwardId.STRONG_WEEK, week)
                val groupsBefore = tally.groups.size
                for (g in w.catalogGroups) {
                    val display = displayGroups.getOrPut(g) { HistoryRules.displayMuscleGroup(g) }
                    if (display in AwardCatalog.FULL_BODY_GROUPS) tally.groups += display
                }
                if (groupsBefore < fullBody && tally.groups.size == fullBody) badge(AwardId.FULL_BODY_WEEK, week)
            }
            earned += if (inWorkout.size > 1) inWorkout.sortedWith(WITHIN_WORKOUT) else inWorkout
        }

        val streak = HistoryCalendar.weeklyStreak(pastDayKeys, todayKey, weekStart)
        val thisWeekTally = tallies[thisWeek]
        val thisWeekHasWorkout = thisWeekTally != null
        val daysThisWeek = thisWeekTally?.days?.size ?: 0
        val groupsThisWeek: Set<String> = thisWeekTally?.groups ?: emptySet()

        val progress = ArrayList<AwardProgress>()
        weightTrack.progress(volume, progress)
        workoutsTrack.progress(workouts.size.toDouble(), progress)
        streakTrack.progress(streak.current.toDouble(), progress)
        prsTrack.progress(prs.toDouble(), progress)
        exercisesTrack.progress(exercises.size.toDouble(), progress)
        repsTrack.progress(reps.toDouble(), progress)
        heavyTrack.progress(heaviest, progress)
        if (!workIn) progress += AwardProgress(AwardId.WORK_IN, partnerWorkouts.toDouble(), AwardCatalog.WORK_IN_WORKOUTS.toDouble())
        if (groupsThisWeek.size < fullBody) {
            progress += AwardProgress(AwardId.FULL_BODY_WEEK, groupsThisWeek.size.toDouble(), fullBody.toDouble())
        }
        if (daysThisWeek < AwardCatalog.STRONG_WEEK_DAYS) {
            progress += AwardProgress(AwardId.STRONG_WEEK, daysThisWeek.toDouble(), AwardCatalog.STRONG_WEEK_DAYS.toDouble())
        }
        if (!explorer) {
            progress += AwardProgress(AwardId.MODE_EXPLORER, modes.size.toDouble(), AwardCatalog.EXPLORER_MODES.size.toDouble())
        }

        return AwardState(
            earned = earned,
            progress = progress,
            score = earned.sumOf { it.points },
            streak = streak,
            thisWeekHasWorkout = thisWeekHasWorkout,
            strongWeekDaysThisWeek = daysThisWeek,
            fullBodyGroupsThisWeek = groupsThisWeek,
            modesUsed = modes,
            partnerWorkouts = partnerWorkouts
        )
    }

    /**
     * Identity across folds (e.g. before/after a set): ladders (id, tier); Strong/Full-body week
     * (id, weekKey); PR haul/Big day/Comeback (id, sessionId); Work-in, Mode explorer (id).
     */
    fun key(a: EarnedAward): String = when (a.id) {
        AwardId.TOTAL_WEIGHT, AwardId.WORKOUTS, AwardId.WEEKLY_STREAK, AwardId.PRS_SET,
        AwardId.EXERCISES_TRIED, AwardId.REPS, AwardId.HEAVY_HITTER -> "${a.id}:${a.tier}"
        AwardId.STRONG_WEEK, AwardId.FULL_BODY_WEEK -> "${a.id}:w${a.weekKey}"
        AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.COMEBACK -> "${a.id}:s${a.sessionId}"
        AwardId.WORK_IN, AwardId.MODE_EXPLORER -> a.id.name
    }

    /**
     * Σ points of awards earned in workouts at or before [sessionId] in workout order; 0 if it isn't
     * one of [inputs]' workouts. [state] must be `compute(inputs)` for these same [inputs].
     */
    fun scoreThrough(state: AwardState, sessionId: String, inputs: AwardInputs): Int {
        val anchor = inputs.workouts.firstOrNull { it.sessionId == sessionId } ?: return 0
        return state.earned.sumOf { a ->
            val atOrBefore = a.sessionStartMs < anchor.startMs ||
                (a.sessionStartMs == anchor.startMs && a.sessionId <= anchor.sessionId)
            if (atOrBefore) a.points else 0
        }
    }

    /**
     * History's streak as it stood when [sessionId] started: day keys of workouts started by now and at
     * or before that instant, with that workout's day as today. Zero if it isn't one of [inputs]' workouts.
     *
     * Filtered by instant, not by local day: for a workout started by now this equals [compute]'s streak
     * with `nowMs` set to its start. Workouts at the same instant share its day, so ties don't matter.
     * A DST fall-back across midnight can give a workout that started after this one an earlier local
     * date, and it must not count.
     */
    fun streakThrough(inputs: AwardInputs, sessionId: String): HistoryCalendar.Streak {
        val anchor = inputs.workouts.firstOrNull { it.sessionId == sessionId } ?: return HistoryCalendar.Streak(0, 0)
        val anchorDay = HistoryCalendar.dayKey(anchor.startMs, inputs.tz)
        val cutoffMs = minOf(inputs.nowMs, anchor.startMs)
        val days = HashSet<Int>()
        for (w in inputs.workouts) {
            if (w.startMs <= cutoffMs) days += HistoryCalendar.dayKey(w.startMs, inputs.tz)
        }
        return HistoryCalendar.weeklyStreak(days, anchorDay, HistoryCalendar.resolveWeekStart(inputs.weekStart))
    }

    /** Adds the next instance (1..N) of badge [id], earned in [w], to [out]. */
    private fun recordBadge(id: AwardId, w: AwardWorkout, weekKey: Long?, counts: IntArray, out: MutableList<EarnedAward>) {
        val instance = ++counts[id.ordinal]
        out += EarnedAward(id, instance, null, AwardCatalog.badgePoints(id), w.sessionId, w.startMs, weekKey)
    }

    /** A non-finite workout value (corrupt data) adds nothing, so it can't poison a running total. */
    private fun finite(x: Double): Double = if (x.isFinite()) x else 0.0

    /** A ladder's next unearned tier; a tier is earned once and stays earned even if the value later drops. */
    private class LadderTrack(val ladder: AwardCatalog.Ladder) {
        var next = 1

        /** Adds every tier [value] reaches, from the next unearned one up, as earned in [w]. */
        fun advance(value: Double, w: AwardWorkout, weekKey: Long?, out: MutableList<EarnedAward>) {
            while (true) {
                val threshold = ladder.thresholdOf(next) ?: return
                val points = ladder.pointsOf(next) ?: return
                if (value.isNaN() || value + AwardCatalog.EPS < threshold) return
                out += EarnedAward(ladder.id, next, threshold, points, w.sessionId, w.startMs, weekKey)
                next++
            }
        }

        /** Adds progress toward the next unearned tier, unless the ladder is finished. */
        fun progress(current: Double, out: MutableList<AwardProgress>) {
            val target = ladder.thresholdOf(next) ?: return
            out += AwardProgress(ladder.id, current, target.toDouble())
        }
    }
}
