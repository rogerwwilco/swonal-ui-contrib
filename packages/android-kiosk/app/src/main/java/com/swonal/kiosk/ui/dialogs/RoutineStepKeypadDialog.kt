package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Keypad for one routine-builder step's target weight, sets or target reps ([RoutineStepField]),
 * shown in [RoutineBuilderDialog]'s child fragment manager. Everything it edits comes in its
 * arguments ([newInstance]); the chosen value goes back to the builder as a fragment result
 * ([REQUEST_KEY], read with [readResult]), which the builder applies only if it was opened for the
 * builder's current drafts and the step still matches. Restored after recreation for drafts the
 * builder no longer has, it closes itself (and the builder and Library too if weight is engaged).
 * Closing it (X, or a tap outside) sends nothing.
 *
 * It opens showing the step's value, and the first digit typed starts a new number. Weight is in the
 * builder's unit, goes to the nearest 0.5 kg or 0.5 lb, and is kept inside the daemon's range. When
 * the lifter's Auto-Adjust Weights is on, an AUTO choice sits above the quick weights.
 *
 * Safety: it covers WEIGHT OFF together with the builder and the Workout Library, so as soon as
 * either telemetry stream reports weight engaged it closes itself, the builder and the Library.
 */
class RoutineStepKeypadDialog : NumericKeypadDialog() {

    private var limits: WeightLimits = WeightLimits.DEFAULT

    /** Set by the first weight close: both streams can report the engage before the dismiss runs. */
    private var closingForWeight = false

    private val stepField: RoutineStepField
        get() = RoutineStepField.valueOf(requireArguments().getString(KEY_FIELD).orEmpty())
    private val unit: String
        get() = requireArguments().getString(KEY_UNIT) ?: DEFAULT_UNIT
    private val currentValue: Double
        get() = requireArguments().getDouble(KEY_VALUE)
    private val currentAuto: Boolean
        get() = requireArguments().getBoolean(KEY_AUTO)
    private val offerAuto: Boolean
        get() = requireArguments().getBoolean(KEY_OFFER_AUTO)

    override val headerTitle: String
        get() = RoutineStepKeypad.title(stepField, requireArguments().getString(KEY_EXERCISE_NAME).orEmpty(), unit)
    override val unitLabel: String
        get() = when (stepField) {
            RoutineStepField.WEIGHT -> unit.uppercase(Locale.US)
            RoutineStepField.SETS -> "SETS"
            RoutineStepField.REPS -> "REPS"
        }
    override val rangeHint: String
        get() = RoutineStepKeypad.rangeHint(stepField, unit, limits)
    override val submitLabel: String
        get() = when (stepField) {
            RoutineStepField.WEIGHT -> "Set Weight"
            RoutineStepField.SETS -> "Set Number of Sets"
            RoutineStepField.REPS -> "Set Reps"
        }
    override val presets: List<Preset>
        get() = when (stepField) {
            RoutineStepField.WEIGHT -> KeypadPresets.weights(unit)
            RoutineStepField.SETS -> RoutineStepKeypad.SETS_PRESETS
            RoutineStepField.REPS -> RoutineStepKeypad.REPS_PRESETS
        }.map { Preset("$it", it.toDouble()) }
    override val presetColumns: Int
        get() = if (stepField == RoutineStepField.WEIGHT) WEIGHT_PRESET_COLUMNS else COUNT_PRESET_COLUMNS
    override val allowDecimal: Boolean
        get() = stepField == RoutineStepField.WEIGHT && Units.isKg(unit)
    override val maxDigits: Int
        get() = if (stepField == RoutineStepField.WEIGHT) super.maxDigits else COUNT_MAX_DIGITS
    override val presetHeightDp: Int = TOUCH_TARGET_DP
    override val clearHeightDp: Int = TOUCH_TARGET_DP

    /** It opens on the step's value; typing starts a new number ("3 sets", then 5, is 5 sets). */
    override val replaceDraftOnFirstKey: Boolean = true

    override fun prepare() {
        limits = repo.uiStateFlow.value.weightLimits
    }

    /**
     * An AUTO step opens with nothing typed (AUTO highlighted when it is offered); any other step
     * opens on its value.
     */
    override fun initialDraft(): String = when (stepField) {
        RoutineStepField.WEIGHT -> if (currentAuto) "" else RoutineStepKeypad.formatDisplay(currentValue)
        RoutineStepField.SETS, RoutineStepField.REPS -> currentValue.toInt().toString()
    }

    override fun isPresetActive(preset: Preset): Boolean = when (stepField) {
        RoutineStepField.WEIGHT -> RoutineStepKeypad.isWeightPresetActive(preset.value, currentValue, currentAuto)
        RoutineStepField.SETS, RoutineStepField.REPS -> preset.value.toInt() == currentValue.toInt()
    }

    /** Quick weights outside the daemon's range (either end) stay in the grid but can't be picked. */
    override fun isPresetEnabled(preset: Preset): Boolean =
        stepField != RoutineStepField.WEIGHT || RoutineStepKeypad.isWeightPresetEnabled(preset.value, unit, limits)

    /**
     * Weight keypad only. With [offerAuto]: the AUTO choice and its one-line explanation. Without it,
     * on an AUTO step: a line saying the step is AUTO (nothing is typed or highlighted then).
     */
    override fun addAbovePresets(root: LinearLayout) {
        if (stepField != RoutineStepField.WEIGHT) return
        if (!offerAuto) {
            if (currentAuto) root.addView(makeAutoNote(RoutineStepKeypad.AUTO_OFF_NOTE))
            return
        }
        root.addView(makePillButton("AUTO", active = currentAuto, mono = true) { chooseAuto() }.apply {
            contentDescription = if (currentAuto) "AUTO weight, selected" else "AUTO weight"
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(TOUCH_TARGET_DP))
                .apply { bottomMargin = dp(4) }
        })
        root.addView(makeAutoNote(RoutineStepKeypad.AUTO_EXPLANATION))
    }

    /** One centered, muted line above the quick weights. */
    private fun makeAutoNote(line: String): TextView = TextView(requireContext()).apply {
        text = line
        textSize = AUTO_EXPLANATION_TEXT_SP
        typeface = SwonalFonts.interSemiBold(requireContext())
        gravity = Gravity.CENTER
        setTextColor(palette.textMuted)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(10) }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Restored after recreation for drafts the rebuilt builder no longer has: nothing typed here
        // could be applied, so close instead of taking input. The weight watch below never starts
        // then, so if weight is already engaged, close the builder and Library too.
        val builder = parentFragment as? RoutineBuilderDialog
        if (!RoutineStepKeypad.isSameDraft(requireArguments().getString(KEY_DRAFT_TOKEN), builder?.draftToken)) {
            if (repo.isWeightCurrentlyEngaged()) closeForWeight() else dismissAllowingStateLoss()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.telemetryFlow.collect { if (it.weightEnabled || repo.isWeightCurrentlyEngaged()) closeForWeight() } }
                launch { repo.localDaemon.localTelemetry.collect { if (it.weightEnabled || repo.isWeightCurrentlyEngaged()) closeForWeight() } }
                if (repo.isWeightCurrentlyEngaged()) closeForWeight()
            }
        }
    }

    override fun onValueChosen(value: Double): Boolean {
        if (repo.isWeightCurrentlyEngaged()) {
            closeForWeight()
            return false
        }
        val chosen = when (stepField) {
            RoutineStepField.WEIGHT ->
                RoutineStepKeypad.chooseWeightDisplay(value, unit, repo.uiStateFlow.value.weightLimits) ?: return false
            RoutineStepField.SETS, RoutineStepField.REPS ->
                RoutineStepKeypad.chooseCount(stepField, value)?.toDouble() ?: return false
        }
        sendResult(auto = false, value = chosen)
        return true
    }

    /**
     * AUTO tapped. Not while weight is engaged; and a step that isn't AUTO yet becomes AUTO only if the
     * active lifter's Auto-Adjust Weights is still on (it may have been turned off since the keypad opened).
     */
    private fun chooseAuto() {
        if (!isAdded || isRemoving) return
        if (repo.isWeightCurrentlyEngaged()) {
            closeForWeight()
            return
        }
        if (!RoutineStepKeypad.mayChooseAuto(currentAuto, repo.uiStateFlow.value.autoAdjustWeights)) {
            Toast.makeText(requireContext(), RoutineStepKeypad.AUTO_UNAVAILABLE_MESSAGE, Toast.LENGTH_SHORT).show()
            return
        }
        sendResult(auto = true, value = currentValue)
        dismissAllowingStateLoss()
    }

    /**
     * Only while the builder is the parent: its listener is registered for as long as its view lives,
     * so the result is applied there rather than kept for a later listener.
     */
    private fun sendResult(auto: Boolean, value: Double) {
        if (parentFragment !is RoutineBuilderDialog) return
        val args = requireArguments()
        parentFragmentManager.setFragmentResult(REQUEST_KEY, Bundle().apply {
            putString(KEY_DRAFT_TOKEN, args.getString(KEY_DRAFT_TOKEN))
            putString(KEY_FIELD, stepField.name)
            putInt(KEY_BLOCK_INDEX, args.getInt(KEY_BLOCK_INDEX))
            putInt(KEY_ITEM_INDEX, args.getInt(KEY_ITEM_INDEX))
            putString(KEY_EXERCISE_ID, args.getString(KEY_EXERCISE_ID))
            putString(KEY_UNIT, unit)
            putBoolean(KEY_AUTO, auto)
            putDouble(KEY_VALUE, value)
        })
    }

    /** Closes this keypad, then the builder and the Library under it, so WEIGHT OFF is exposed. */
    private fun closeForWeight() {
        if (closingForWeight || !isAdded || isRemoving) return
        closingForWeight = true
        val builder = parentFragment as? RoutineBuilderDialog
        dismissAllowingStateLoss()
        builder?.closeWithLibraryForWeight()
    }

    /** A value chosen on the keypad, for the step it was opened for. */
    internal data class Result(
        /** The builder drafts it was opened for ([RoutineBuilderDialog.draftToken]). */
        val draftToken: String,
        val field: RoutineStepField,
        val blockIndex: Int,
        val itemIndex: Int,
        val exerciseId: String,
        val unit: String,
        /** WEIGHT only: AUTO was chosen ([value] is then the step's unchanged weight). */
        val auto: Boolean,
        /** Weight in [unit], or the count. */
        val value: Double
    )

    companion object {
        const val TAG = "routine_step_keypad"
        const val REQUEST_KEY = "routine_step_keypad_result"

        // Keys of the arguments and of the result (which repeats the step's identity).
        private const val KEY_DRAFT_TOKEN = "draft_token"
        private const val KEY_FIELD = "field"
        private const val KEY_BLOCK_INDEX = "block_index"
        private const val KEY_ITEM_INDEX = "item_index"
        private const val KEY_EXERCISE_ID = "exercise_id"
        private const val KEY_EXERCISE_NAME = "exercise_name"
        private const val KEY_UNIT = "unit"
        private const val KEY_VALUE = "value"
        private const val KEY_AUTO = "auto"
        private const val KEY_OFFER_AUTO = "offer_auto"

        private const val DEFAULT_UNIT = "LB"
        private const val WEIGHT_PRESET_COLUMNS = 3
        private const val COUNT_PRESET_COLUMNS = 4
        private const val COUNT_MAX_DIGITS = 3
        /** Height of the quick choices, the AUTO choice and the kg Clear button: the kiosk's touch-target minimum. */
        private const val TOUCH_TARGET_DP = 48
        private const val AUTO_EXPLANATION_TEXT_SP = 11.5f

        /**
         * A keypad for [field] of the step at [blockIndex] / [itemIndex] (exercise [exerciseId], shown
         * as [exerciseName]) in the builder drafts [draftToken]. [value] is the step's weight in [unit] or its count; [auto] whether the
         * step is AUTO weight; [offerAuto] whether to show the AUTO choice (the lifter's Auto-Adjust
         * Weights is on).
         */
        fun newInstance(
            draftToken: String,
            field: RoutineStepField,
            blockIndex: Int,
            itemIndex: Int,
            exerciseId: String,
            exerciseName: String,
            unit: String,
            value: Double,
            auto: Boolean,
            offerAuto: Boolean
        ): RoutineStepKeypadDialog = RoutineStepKeypadDialog().apply {
            arguments = Bundle().apply {
                putString(KEY_DRAFT_TOKEN, draftToken)
                putString(KEY_FIELD, field.name)
                putInt(KEY_BLOCK_INDEX, blockIndex)
                putInt(KEY_ITEM_INDEX, itemIndex)
                putString(KEY_EXERCISE_ID, exerciseId)
                putString(KEY_EXERCISE_NAME, exerciseName)
                putString(KEY_UNIT, unit)
                putDouble(KEY_VALUE, value)
                putBoolean(KEY_AUTO, auto)
                putBoolean(KEY_OFFER_AUTO, offerAuto)
            }
        }

        /** The value in a [REQUEST_KEY] result, or null if the bundle isn't one. */
        internal fun readResult(result: Bundle): Result? {
            val field = result.getString(KEY_FIELD)
                ?.let { name -> RoutineStepField.entries.firstOrNull { it.name == name } } ?: return null
            return Result(
                draftToken = result.getString(KEY_DRAFT_TOKEN) ?: return null,
                field = field,
                blockIndex = result.getInt(KEY_BLOCK_INDEX, -1),
                itemIndex = result.getInt(KEY_ITEM_INDEX, -1),
                exerciseId = result.getString(KEY_EXERCISE_ID) ?: return null,
                unit = result.getString(KEY_UNIT) ?: return null,
                auto = result.getBoolean(KEY_AUTO),
                value = result.getDouble(KEY_VALUE)
            )
        }
    }
}
