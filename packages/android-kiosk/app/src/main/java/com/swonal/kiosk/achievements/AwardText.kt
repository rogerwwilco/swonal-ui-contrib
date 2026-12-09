package com.swonal.kiosk.achievements

import com.swonal.kiosk.db.history.ExerciseHistoryRules
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Award names and labels. Thresholds are stored in lb; a kg lifter ([Units.isKg] on their weight
 * unit) sees kg, and a kg label never shows a value the lifter can reach without earning the award:
 *  - from [KG_WHOLE_FROM_LB] lb up: whole kg, rounded up ("4,536 kg");
 *  - below it (Heavy hitter): the smallest dial value, in 0.5 kg steps, that logs at least the
 *    threshold once the dial converts it to lb (45.5 / 68 kg for 100 / 150 lb);
 *  - when that dial value is above the machine's maximum ([Units.MAX_WEIGHT_LB] in kg), so the dial
 *    never shows it: the exact threshold rounded down to 0.1 kg (200 lb: "90.7 kg"; 90.5 kg on the
 *    dial logs 199.5 lb, and only the top of the range reaches 200 lb).
 */
object AwardText {

    /** Weight thresholds at or above this many lb are labeled in whole kg, rounded up. */
    private const val KG_WHOLE_FROM_LB = 1_000L

    /** The kg dial's step: a kg lifter can only log multiples of this. */
    private const val KG_DIAL_STEP = 0.5

    /** The dial's kg → lb conversion without its own weight limits, so any threshold can be labeled. */
    private val UNCLAMPED = WeightLimits(minLb = 0.0, maxLb = Double.MAX_VALUE)

    /** The machine's maximum load in kg, exactly converted. */
    private val MACHINE_MAX_KG = Units.MAX_WEIGHT_LB * Units.LB_TO_KG

    /** Exact kg labels are in tenths. */
    private const val KG_EXACT_PER_UNIT = 10.0

    private const val DAYS_PER_WEEK = 7L

    /** Comeback's gap is between week starts, so the empty weeks between are one fewer than the gap in weeks. */
    private const val COMEBACK_EMPTY_WEEKS = AwardCatalog.COMEBACK_GAP_DAYS / DAYS_PER_WEEK - 1

    /** The award's name, e.g. "Total weight" or "PR haul". */
    fun name(id: AwardId): String = when (id) {
        AwardId.TOTAL_WEIGHT -> "Total weight"
        AwardId.WORKOUTS -> "Workouts"
        AwardId.WEEKLY_STREAK -> "Weekly streak"
        AwardId.PRS_SET -> "PRs set"
        AwardId.EXERCISES_TRIED -> "Exercises tried"
        AwardId.REPS -> "Reps"
        AwardId.HEAVY_HITTER -> "Heavy hitter"
        AwardId.PR_HAUL -> "PR haul"
        AwardId.BIG_DAY -> "Big day"
        AwardId.WORK_IN -> "Work-in"
        AwardId.FULL_BODY_WEEK -> "Full-body week"
        AwardId.COMEBACK -> "Comeback"
        AwardId.STRONG_WEEK -> "Strong week"
        AwardId.MODE_EXPLORER -> "Mode explorer"
    }

    /**
     * A short label for one earned award. Ladders: the tier's threshold in [unit] ("100,000 lb",
     * "10 workouts", "4 weeks", "10 PRs", "5 exercises", "1,000 reps", "68 kg"). Badges: "" for the
     * first instance, "×N" for the N-th.
     */
    fun tierLabel(award: EarnedAward, unit: String): String {
        val t = award.threshold ?: return instanceLabel(award)
        return when (award.id) {
            AwardId.TOTAL_WEIGHT, AwardId.HEAVY_HITTER -> weightLabel(t, unit)
            AwardId.WORKOUTS -> count(t, "workout", "workouts")
            AwardId.WEEKLY_STREAK -> count(t, "week", "weeks")
            AwardId.PRS_SET -> count(t, "PR", "PRs")
            AwardId.EXERCISES_TRIED -> count(t, "exercise", "exercises")
            AwardId.REPS -> count(t, "rep", "reps")
            AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.WORK_IN, AwardId.FULL_BODY_WEEK,
            AwardId.COMEBACK, AwardId.STRONG_WEEK, AwardId.MODE_EXPLORER -> instanceLabel(award)
        }
    }

    /**
     * The award as one line, e.g. "100,000 lb lifted", "10 workouts done", "4-week streak",
     * "10 PRs set", "5 exercises tried", "1,000 reps", "Heavy hitter: 150 lb", "Strong week",
     * "Strong week ×3".
     */
    fun title(award: EarnedAward, unit: String): String {
        val t = award.threshold ?: return badgeTitle(award)
        return when (award.id) {
            AwardId.TOTAL_WEIGHT -> "${weightLabel(t, unit)} lifted"
            AwardId.WORKOUTS -> "${count(t, "workout", "workouts")} done"
            AwardId.WEEKLY_STREAK -> "${grouped(t)}-week streak"
            AwardId.PRS_SET -> "${count(t, "PR", "PRs")} set"
            AwardId.EXERCISES_TRIED -> "${count(t, "exercise", "exercises")} tried"
            AwardId.REPS -> count(t, "rep", "reps")
            AwardId.HEAVY_HITTER -> "${name(award.id)}: ${weightLabel(t, unit)}"
            AwardId.PR_HAUL, AwardId.BIG_DAY, AwardId.WORK_IN, AwardId.FULL_BODY_WEEK,
            AwardId.COMEBACK, AwardId.STRONG_WEEK, AwardId.MODE_EXPLORER -> badgeTitle(award)
        }
    }

    /** What earns [id], e.g. "Set 3 PRs in one workout"; weights in [unit]. */
    fun rule(id: AwardId, unit: String): String = when (id) {
        AwardId.TOTAL_WEIGHT -> "Total weight lifted in all your workouts"
        AwardId.WORKOUTS -> "Workouts with at least one set of yours"
        AwardId.WEEKLY_STREAK -> "Your longest run of weeks in a row with a workout"
        AwardId.PRS_SET -> "Personal records you've set"
        AwardId.EXERCISES_TRIED -> "Different exercises you've done"
        AwardId.REPS -> "Reps in all your sets"
        AwardId.HEAVY_HITTER -> "Your heaviest set with at least 1 rep (bodyweight exercises don't count)"
        AwardId.PR_HAUL -> "Set ${AwardCatalog.PR_HAUL_PRS} PRs in one workout"
        AwardId.BIG_DAY -> "Lift ${weightLabel(AwardCatalog.BIG_DAY_LB.toLong(), unit)} in one workout"
        AwardId.WORK_IN -> "Share ${AwardCatalog.WORK_IN_WORKOUTS} workouts with another lifter"
        AwardId.FULL_BODY_WEEK -> "Train every muscle group in one week: ${listed(AwardCatalog.FULL_BODY_GROUPS)}"
        AwardId.COMEBACK -> "Work out again after $COMEBACK_EMPTY_WEEKS or more weeks in a row without a workout"
        AwardId.STRONG_WEEK -> "Work out on ${AwardCatalog.STRONG_WEEK_DAYS} different days in one week"
        AwardId.MODE_EXPLORER ->
            "Do a set in each mode: ${listed(AwardCatalog.EXPLORER_MODES.map { ExerciseHistoryRules.modeLabel(it) })}"
    }

    /** "+N pts", grouped ("+1,250 pts"). */
    fun pointsText(points: Int): String = "+${grouped(points.toLong())} pts"

    /** [lb] as a threshold label in [unit] (see the class comment for kg). */
    internal fun weightLabel(lb: Long, unit: String): String {
        if (!Units.isKg(unit)) return "${grouped(lb)} lb"
        if (lb >= KG_WHOLE_FROM_LB) return "${grouped(ceil(lb * Units.LB_TO_KG - AwardCatalog.EPS).toLong())} kg"
        // Start at or below the answer (the exact conversion, rounded down to a dial step) and step up.
        var steps = floor(lb * Units.LB_TO_KG / KG_DIAL_STEP).toLong()
        while (Units.parseDisplayWeightToLb(steps * KG_DIAL_STEP, unit, UNCLAMPED) + AwardCatalog.EPS < lb) steps++
        val dialKg = steps * KG_DIAL_STEP
        if (dialKg > MACHINE_MAX_KG + AwardCatalog.EPS) {
            // Past the top of the dial: the exact threshold, rounded down to 0.1 kg.
            val exactKg = floor(lb * Units.LB_TO_KG * KG_EXACT_PER_UNIT + AwardCatalog.EPS) / KG_EXACT_PER_UNIT
            return String.format(Locale.US, "%.1f", exactKg).removeSuffix(".0") + " kg"
        }
        return String.format(Locale.US, "%.1f", dialKg).removeSuffix(".0") + " kg"
    }

    /** A badge's instance: "" for the first, "×N" for the N-th. */
    private fun instanceLabel(award: EarnedAward): String = if (award.tier > 1) "×${award.tier}" else ""

    /** A badge's name, with "×N" from its second instance on. */
    private fun badgeTitle(award: EarnedAward): String {
        val instance = instanceLabel(award)
        return if (instance.isEmpty()) name(award.id) else "${name(award.id)} $instance"
    }

    /** "a, b and c" (one item: just it). */
    private fun listed(items: Collection<String>): String =
        if (items.size <= 1) items.joinToString() else "${items.toList().dropLast(1).joinToString(", ")} and ${items.last()}"

    private fun count(n: Long, one: String, many: String): String = "${grouped(n)} ${if (n == 1L) one else many}"

    private fun grouped(n: Long): String = String.format(Locale.US, "%,d", n)
}
