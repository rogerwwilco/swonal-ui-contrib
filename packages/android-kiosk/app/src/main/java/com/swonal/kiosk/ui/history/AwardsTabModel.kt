package com.swonal.kiosk.ui.history

import com.swonal.kiosk.achievements.AwardCatalog
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardProgress
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import java.text.DateFormatSymbols
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor

/**
 * Pure logic for the Awards tab ([AwardsTab]), unit-tested without Android views: the text and row
 * builders, and the reload key, result expiry and day-boundary wait. Award names and weight thresholds come from
 * [AwardText]; this file only adds the tab's own wording (header, this-week line, progress numbers).
 * Each section has its own builder, so a new section is a new function and the existing ones don't change.
 */
internal object AwardsTabModel {

    /** How many "Next up" rows the tab shows. */
    const val NEXT_UP_COUNT = 3

    /** The longest wait before checking again for a new local day (or zone) or an expired result, before [BOUNDARY_SLACK_MS]. */
    const val MAX_RELOAD_WAIT_MS = 60L * 60L * 1000L

    /** Never wait less than this between checks, so a clock oddity or an expired result can't spin the loop. */
    const val MIN_RELOAD_WAIT_MS = 1_000L

    /** Wake a little after midnight or expiry, so the new day's key is the one read and the result has expired. */
    const val BOUNDARY_SLACK_MS = 100L

    /** The day check's interval while the next midnight's first occurrence is already past (see [reloadWaitMs]). */
    const val PAST_MIDNIGHT_WAIT_MS = 60L * 1000L

    /** A result older than this is read again even when nothing in its [LoadKey] changed (see [isStale]). */
    const val RESULT_MAX_AGE_MS = 60L * 60L * 1000L

    /** Everything a load reads: when any of it differs from what is shown, the tab reloads. */
    data class LoadKey(
        val lifterId: String,
        /** The lifter's resolved week start ([HistoryCalendar.resolveWeekStart]). */
        val weekStart: Int,
        val unit: String,
        /** The local day ([HistoryCalendar.dayKey]) "now" fell on in [tzId]. */
        val dayKey: Int,
        val tzId: String
    )

    /** The header's texts. */
    data class Header(
        val score: String,
        val currentStreak: String,
        val longestStreak: String,
        val thisWeek: String,
        /** The current week already has a workout. */
        val thisWeekDone: Boolean
    )

    /** One "Next up" row: an award the lifter is working toward and how far along they are. */
    data class NextUp(
        val id: AwardId,
        /** The award's name ([AwardText.name]). */
        val name: String,
        /** "7 / 10", "45,000 / 100,000 lb", "95 / 100 lb". */
        val progressText: String,
        /** "+25 pts" for the next award of [id]; "" when its points aren't known ([nextPoints] is null). */
        val pointsText: String,
        /** Share of the bar to fill, 0..1. */
        val fraction: Float,
        /** What TalkBack reads for the whole row. */
        val description: String
    )

    fun header(state: AwardState, weekStart: Int): Header = Header(
        score = grouped(state.score.toLong()),
        currentStreak = weeks(state.streak.current),
        longestStreak = weeks(state.streak.longest),
        thisWeek = thisWeekLine(state.thisWeekHasWorkout, state.streak.current, weekStart),
        thisWeekDone = state.thisWeekHasWorkout
    )

    /**
     * "This week: done" once this week has a workout; otherwise what keeps the streak alive. History's
     * streak doesn't break until the current week is over, so a current streak is still the run that
     * ended last week.
     */
    fun thisWeekLine(thisWeekHasWorkout: Boolean, currentStreak: Int, weekStart: Int): String = when {
        thisWeekHasWorkout -> "This week: done"
        currentStreak <= 0 -> "Lift this week to start a streak"
        else -> "Not yet: lift by ${dayName(lastDayOfWeek(weekStart))} to keep your ${grouped(currentStreak.toLong())}-week streak"
    }

    /** The [Calendar] day constant of the last day of a week that starts on [weekStart]. */
    fun lastDayOfWeek(weekStart: Int): Int {
        val first = HistoryCalendar.resolveWeekStart(weekStart)
        return if (first == Calendar.SUNDAY) Calendar.SATURDAY else first - 1
    }

    /** English day name ("Saturday"), matching the rest of the tab's English text. */
    fun dayName(calendarDay: Int): String = DateFormatSymbols.getInstance(Locale.US).weekdays[calendarDay]

    /**
     * The [count] entries of [progress] closest to done (highest current / target), ties in [AwardId]
     * order. Entries without a positive, finite target and a finite current value are left out.
     */
    fun nextUp(progress: List<AwardProgress>, unit: String, count: Int = NEXT_UP_COUNT): List<NextUp> =
        progress
            .filter { it.target > 0.0 && it.target.isFinite() && it.current.isFinite() }
            .sortedWith(compareByDescending<AwardProgress> { fraction(it) }.thenBy { it.id.ordinal })
            .take(count)
            .map { row(it, unit) }

    /** current / target, clamped to 0..1. */
    fun fraction(p: AwardProgress): Float = (p.current / p.target).coerceIn(0.0, 1.0).toFloat()

    private fun row(p: AwardProgress, unit: String): NextUp {
        val name = AwardText.name(p.id)
        val progressText = progressText(p, unit)
        val points = nextPoints(p)
        val pointsText = points?.let { AwardText.pointsText(it) }.orEmpty()
        val spoken = progressText(p, unit, SPOKEN_SEPARATOR)
        val description = if (points == null) "$name: $spoken" else "$name: $spoken, next award ${grouped(points.toLong())} points"
        return NextUp(p.id, name, progressText, pointsText, fraction(p), description)
    }

    /**
     * "current / target" ([separator] between). Weights show in [unit], the target with [AwardText]'s
     * own label so it matches the award. Total weight's current value is rounded down to a whole lb/kg;
     * Heavy hitter's is shown as [heaviestText] does. Counts are whole numbers.
     */
    fun progressText(p: AwardProgress, unit: String, separator: String = SEPARATOR): String = when (p.id) {
        AwardId.TOTAL_WEIGHT -> {
            val target = AwardText.weightLabel(p.target.toLong(), unit)
            "${grouped(floor(toUnit(p.current, unit)).toLong())}$separator$target"
        }
        AwardId.HEAVY_HITTER -> {
            val target = AwardText.weightLabel(p.target.toLong(), unit)
            "${heaviestText(p.current, p.target, unit, target)}$separator$target"
        }
        AwardId.WORKOUTS, AwardId.WEEKLY_STREAK, AwardId.PRS_SET, AwardId.EXERCISES_TRIED, AwardId.REPS,
        AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.WORK_IN, AwardId.FULL_BODY_WEEK, AwardId.COMEBACK,
        AwardId.STRONG_WEEK, AwardId.MODE_EXPLORER ->
            "${grouped(floor(p.current).toLong())}$separator${grouped(p.target.toLong())}"
    }

    /**
     * Points of the award [p] leads to: the ladder tier whose threshold is the target, or the badge's
     * points; null when the target isn't one of the ladder's thresholds.
     */
    fun nextPoints(p: AwardProgress): Int? {
        val ladder = AwardCatalog.LADDERS.firstOrNull { it.id == p.id } ?: return AwardCatalog.badgePoints(p.id)
        val target = p.target.toLong()
        var tier = 1
        while (true) {
            val threshold = ladder.thresholdOf(tier) ?: return null
            if (threshold == target) return ladder.pointsOf(tier)
            if (threshold > target) return null
            tier++
        }
    }

    /** The key for a load at [nowMs]. */
    fun loadKey(lifterId: String, storedWeekStart: Int?, unit: String, nowMs: Long, tz: TimeZone): LoadKey =
        LoadKey(lifterId, HistoryCalendar.resolveWeekStart(storedWeekStart), unit, HistoryCalendar.dayKey(nowMs, tz), tz.id)

    /** The start of the local day after [nowMs]'s day, from the calendar (a DST day isn't 24 h long). */
    fun nextDayStartMs(nowMs: Long, tz: TimeZone): Long {
        val c = Calendar.getInstance(tz, Locale.US).apply {
            timeInMillis = HistoryCalendar.startOfDay(nowMs, tz)
            add(Calendar.DAY_OF_MONTH, 1)
        }
        return HistoryCalendar.startOfDay(c.timeInMillis, tz)
    }

    /**
     * Whether a result read at [loadedAtMs] with [loaded] must be read again at [nowMs]: its key
     * differs from [current], it is [RESULT_MAX_AGE_MS] old, or the clock has stepped back before the
     * read. Week-based awards count only workouts started by "now" ([com.swonal.kiosk.achievements.AwardEngine]),
     * so a workout stamped ahead by a skewed clock becomes eligible mid-day with no set, key or day
     * change; the age limit shows it within the hour.
     */
    fun isStale(loaded: LoadKey?, loadedAtMs: Long, current: LoadKey, nowMs: Long): Boolean =
        loaded != current || nowMs < loadedAtMs || nowMs - loadedAtMs >= RESULT_MAX_AGE_MS

    /**
     * How long to wait before the next check: until just after local midnight or just after the result
     * read at [loadedAtMs] expires ([isStale]), whichever is first, and at most an hour. Where a DST
     * fall-back steps the clock back past midnight (America/St_Johns, 2010-11-07 00:01 → 23:01 the day
     * before), the next midnight's first occurrence is already past: check again within
     * [PAST_MIDNIGHT_WAIT_MS] until the day really changes.
     */
    fun reloadWaitMs(nowMs: Long, tz: TimeZone, loadedAtMs: Long): Long {
        val untilMidnight = nextDayStartMs(nowMs, tz) - nowMs
        val dayWait = if (untilMidnight <= 0L) {
            PAST_MIDNIGHT_WAIT_MS
        } else {
            untilMidnight.coerceIn(MIN_RELOAD_WAIT_MS, MAX_RELOAD_WAIT_MS) + BOUNDARY_SLACK_MS
        }
        val untilExpiry = loadedAtMs + RESULT_MAX_AGE_MS - nowMs
        // No upper bound needed: dayWait is never above an hour, and the smaller one wins.
        val expiryWait = untilExpiry.coerceAtLeast(MIN_RELOAD_WAIT_MS) + BOUNDARY_SLACK_MS
        return minOf(dayWait, expiryWait)
    }

    fun weeks(n: Int): String = if (n == 1) "1 week" else "${grouped(n.toLong())} weeks"

    private fun toUnit(lb: Double, unit: String): Double = if (Units.isKg(unit)) lb * Units.LB_TO_KG else lb

    /**
     * The heaviest set as the rest of the app shows it ([Units.formatCompactWeight]: 0.5 kg steps for
     * kg), so a set dialled at 45 kg reads "45". When that rounded value would log the target on the
     * dial ([Units.parseDisplayWeightToLb]), e.g. 149.5 lb read in kg rounds to the "68 kg" label, it
     * is rounded down to 0.1 instead ("67.8"), and kept under [targetLabel]'s number: a weight
     * logged off the dial (e.g. 149.95 lb from sync, 68.02 kg) can be within 0.1 kg of a kg label
     * that is itself just under the exact threshold ("68 kg" for 150 lb = 68.04 kg), and shows as
     * "67.9". Below a tier, the shown value is always below the target's own number.
     */
    private fun heaviestText(lb: Double, targetLb: Double, unit: String, targetLabel: String): String {
        val dialLb = Units.parseDisplayWeightToLb(Units.formatDisplayWeight(lb, unit), unit, UNCLAMPED)
        if (dialLb + AwardCatalog.EPS < targetLb) return Units.formatCompactWeight(lb, unit)
        val tenths = floor(toUnit(lb, unit) * TENTHS + AwardCatalog.EPS) / TENTHS
        val labelValue = targetLabel.substringBefore(' ').replace(",", "").toDoubleOrNull()
        val shown = if (labelValue != null && tenths + AwardCatalog.EPS >= labelValue) {
            (Math.round(labelValue * TENTHS) - 1) / TENTHS
        } else {
            tenths
        }
        return String.format(Locale.US, "%.1f", shown).removeSuffix(".0")
    }

    /** The dial's display → lb conversion without the machine's limits (a threshold can be any value). */
    private val UNCLAMPED = WeightLimits(minLb = 0.0, maxLb = Double.MAX_VALUE)

    private const val TENTHS = 10.0

    /** Between the current value and the target on screen ("7 / 10")… */
    private const val SEPARATOR = " / "

    /** …and as TalkBack reads it ("7 of 10"). */
    private const val SPOKEN_SEPARATOR = " of "

    private fun grouped(n: Long): String = String.format(Locale.US, "%,d", n)
}
