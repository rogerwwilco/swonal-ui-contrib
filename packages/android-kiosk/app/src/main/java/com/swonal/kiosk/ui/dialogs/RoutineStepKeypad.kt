package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/** The value of a routine-builder step that [RoutineStepKeypadDialog] edits. */
enum class RoutineStepField { WEIGHT, SETS, REPS }

/**
 * Rules and text for the routine builder's step keypad ([RoutineStepKeypadDialog]): what a typed or
 * picked number becomes, which quick choices can be picked, and the title and range hint.
 */
object RoutineStepKeypad {
    /** Fewest sets a step can have. */
    const val MIN_SETS = 1

    /** Most sets a step can have: the server's `WorkoutItemSchema.sets` maximum and the builder's save clamp. */
    const val MAX_SETS = 20

    /** Fewest target reps a step can have. */
    const val MIN_REPS = 1

    /**
     * Most target reps the keypad gives: the server's `WorkoutItemSchema.targetReps` maximum (its
     * routine API and MCP tools accept no more). The kiosk's own save still allows up to 200, so a
     * routine made elsewhere with more keeps them until its reps are typed here.
     */
    const val MAX_REPS = 100

    /** Quick choices for sets. */
    val SETS_PRESETS: List<Int> = listOf(1, 2, 3, 4, 5, 6, 8, 10)

    /** Quick choices for target reps. */
    val REPS_PRESETS: List<Int> = listOf(5, 6, 8, 10, 12, 15, 20, 25)

    /** The line under the AUTO choice. It is only offered while the lifter's Auto-Adjust Weights is on. */
    const val AUTO_EXPLANATION = "Adjusts after each set from your reps"

    /** The line on an AUTO step's weight keypad while the lifter's Auto-Adjust Weights is off (no AUTO choice). */
    const val AUTO_OFF_NOTE = "This step is AUTO. Type a weight to make it a fixed weight."

    /** Toast when AUTO is tapped on a fixed step after the lifter's Auto-Adjust Weights was turned off. */
    const val AUTO_UNAVAILABLE_MESSAGE = "Auto-Adjust is off for this lifter, so AUTO isn't available"

    /** Tolerance for comparing display weights. */
    private const val WEIGHT_EPSILON = 1e-9

    /** Weights go in 0.5 steps (0.5 kg, or 0.5 lb like the main keypad): two per kg or lb. */
    private const val WEIGHT_STEPS_PER_UNIT = 2.0

    /**
     * The count to save for [value] typed or picked on the [field] keypad: null (the keypad stays
     * open) when it isn't finite or is below the field's minimum; the maximum when above it.
     * [field] must be [RoutineStepField.SETS] or [RoutineStepField.REPS].
     */
    fun chooseCount(field: RoutineStepField, value: Double): Int? {
        val range = countRange(field)
        if (!value.isFinite() || value < range.first) return null
        if (value > range.last) return range.last
        return value.toInt()
    }

    /**
     * The weight to save, in [unit], for [value] typed or picked on the weight keypad: null (the
     * keypad stays open) when it isn't finite or is 0 or less. It goes to the nearest 0.5 kg or 0.5 lb
     * (as the main keypad does in lb), so a weight already on that grid, like 99.5 lb, is kept as is.
     * Then it is kept inside [limits] as the dial shows them in [unit]; in kg those ends are the
     * dial's 0.5 kg values, which the motor command clamps to the daemon's lb range when sent.
     */
    fun chooseWeightDisplay(value: Double, unit: String, limits: WeightLimits): Double? {
        if (!value.isFinite() || value <= 0.0) return null
        val onGrid = round(value * WEIGHT_STEPS_PER_UNIT) / WEIGHT_STEPS_PER_UNIT
        return onGrid.coerceIn(limits.minDisplay(unit), limits.maxDisplay(unit))
    }

    /** Whether the quick weight [presetDisplay] (in [unit]) is inside both ends of [limits]. */
    fun isWeightPresetEnabled(presetDisplay: Double, unit: String, limits: WeightLimits): Boolean =
        presetDisplay >= limits.minDisplay(unit) - WEIGHT_EPSILON &&
            presetDisplay <= limits.maxDisplay(unit) + WEIGHT_EPSILON

    /**
     * Whether tapping AUTO may make the step AUTO: always for a step that already is ([stepIsAuto]),
     * otherwise only while the active lifter's Auto-Adjust Weights is on now ([autoAdjustOn]).
     */
    fun mayChooseAuto(stepIsAuto: Boolean, autoAdjustOn: Boolean): Boolean = stepIsAuto || autoAdjustOn

    /**
     * Whether a keypad opened for drafts [keypadToken] belongs to the builder now showing drafts
     * [builderToken]. A recreated builder rebuilds its drafts under a new token, so a keypad restored
     * with it no longer matches.
     */
    fun isSameDraft(keypadToken: String?, builderToken: String?): Boolean =
        keypadToken != null && keypadToken == builderToken

    /** Whether the quick weight [presetDisplay] is the step's current weight (never while the step is AUTO). */
    fun isWeightPresetActive(presetDisplay: Double, currentDisplay: Double, auto: Boolean): Boolean =
        !auto && abs(presetDisplay - currentDisplay) < WEIGHT_EPSILON

    /** Keypad title naming the exercise, e.g. "Bench Press: Target Weight (LB)". */
    fun title(field: RoutineStepField, exerciseName: String, unit: String): String = when (field) {
        RoutineStepField.WEIGHT -> "$exerciseName: Target Weight (${unit.uppercase(Locale.US)})"
        RoutineStepField.SETS -> "$exerciseName: Sets"
        RoutineStepField.REPS -> "$exerciseName: Target Reps"
    }

    /** Added to the weight hint: a weight outside the range is saved at its nearest end. */
    private const val WEIGHT_CLAMP_NOTE = "  •  other values use the nearest end"

    /**
     * The line under the number, which says what happens to a number outside the range (the keypad
     * shows no error for it). Weight: the main screen keypad's hint, then that note. Sets and reps:
     * the range, and what a larger number saves.
     */
    fun rangeHint(field: RoutineStepField, unit: String, limits: WeightLimits): String = when (field) {
        RoutineStepField.WEIGHT -> "Valid range: " + limits.rangeLabel(unit, " – ") +
            (if (Units.isKg(unit)) " (0.5 KG steps)" else "") + WEIGHT_CLAMP_NOTE
        RoutineStepField.SETS -> "$MIN_SETS – $MAX_SETS sets  •  more is saved as $MAX_SETS"
        RoutineStepField.REPS -> "$MIN_REPS – $MAX_REPS reps  •  more is saved as $MAX_REPS"
    }

    /** Toast when a step button is tapped while weight is engaged (the keypad doesn't open then). */
    fun weightOnMessage(field: RoutineStepField): String = when (field) {
        RoutineStepField.WEIGHT -> "Turn weight off to change the weight"
        RoutineStepField.SETS -> "Turn weight off to change the sets"
        RoutineStepField.REPS -> "Turn weight off to change the reps"
    }

    /** A display weight as the builder's weight button and the keypad show it: "137", "42.5". */
    fun formatDisplay(v: Double): String = String.format(Locale.US, "%.1f", v).removeSuffix(".0")

    private fun countRange(field: RoutineStepField): IntRange = when (field) {
        RoutineStepField.SETS -> MIN_SETS..MAX_SETS
        RoutineStepField.REPS -> MIN_REPS..MAX_REPS
        RoutineStepField.WEIGHT -> throw IllegalArgumentException("Weight is not a count")
    }
}
