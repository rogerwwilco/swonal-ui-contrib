package com.swonal.kiosk.ui.history

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.history.HistoryEditRules.formatWeight

/**
 * Changes a past set's weight and/or reps (design §13). Shows the change ("100 lb × 5 → 110 lb × 6")
 * and saves only on Save, which is the confirmation; the History screen then offers Undo. A
 * bodyweight set edits reps only. Everything it needs comes from its arguments.
 */
class SetEditDialog : HistoryModalDialog() {

    override val maxDialogWidthDp: Int = 440

    private var draftWeight = 0.0
    private var draftReps = 1
    private lateinit var weightValue: TextView
    private lateinit var repsValue: TextView
    private lateinit var preview: TextView
    private lateinit var saveButton: TextView

    private val args: Bundle get() = requireArguments()
    private val unit: String get() = args.getString(ARG_UNIT).orEmpty()
    private val bodyweight: Boolean get() = args.getBoolean(ARG_BODYWEIGHT)
    private val origWeightLb: Double get() = args.getDouble(ARG_WEIGHT_LB)
    private val origReps: Int get() = args.getInt(ARG_REPS)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        draftWeight = savedInstanceState?.getDouble(STATE_WEIGHT) ?: HistoryEditRules.toDisplay(origWeightLb, unit)
        draftReps = savedInstanceState?.getInt(STATE_REPS) ?: origReps

        val root = createCardRoot(22)
        root.addView(createDialogHeader("Edit set"))
        root.addView(bodyText(args.getString(ARG_LABEL).orEmpty()))
        if (!bodyweight) {
            val (small, large) = HistoryEditRules.weightSteps(unit)
            root.addView(makeSectionLabel("Weight (${unitLabel()})"))
            weightValue = valueText()
            root.addView(stepperRow(weightValue, listOf(-large, -small), listOf(small, large)) { delta ->
                draftWeight = HistoryEditRules.stepWeight(draftWeight, delta, unit)
                refresh()
            })
        }
        root.addView(makeSectionLabel("Reps"))
        repsValue = valueText()
        root.addView(stepperRow(repsValue, listOf(-5.0, -1.0), listOf(1.0, 5.0)) { delta ->
            draftReps = HistoryEditRules.stepReps(draftReps, delta.toInt())
            refresh()
        })
        preview = bodyText("").apply {
            typeface = SwonalFonts.monoBold(requireContext())
            gravity = Gravity.CENTER
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(14)
        }
        root.addView(preview)
        root.addView(bodyText("Totals, PRs and awards are recalculated. You can undo for a few seconds."))
        val (actions, save) = actionRow("Save", destructive = false) { save() }
        saveButton = save
        root.addView(actions)
        refresh()
        return root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putDouble(STATE_WEIGHT, draftWeight)
        outState.putInt(STATE_REPS, draftReps)
    }

    private fun save() {
        val weightDraft = if (bodyweight) HistoryEditRules.toDisplay(origWeightLb, unit) else draftWeight
        val (weightLb, reps) = HistoryEditRules.change(origWeightLb, weightDraft, origReps, draftReps, unit) ?: return
        confirm(Bundle().apply {
            putString(HistoryEditor.KEY_KIND, HistoryEditKind.EDIT_SET.name)
            putString(HistoryEditor.KEY_ID, args.getString(ARG_SET_ID))
            weightLb?.let { putDouble(HistoryEditor.KEY_WEIGHT_LB, it) }
            reps?.let { putInt(HistoryEditor.KEY_REPS, it) }
        })
    }

    private fun refresh() {
        if (!bodyweight) weightValue.text = formatWeight(draftWeight)
        repsValue.text = draftReps.toString()
        val before = describe(HistoryEditRules.toDisplay(origWeightLb, unit), origReps)
        val weightDraft = if (bodyweight) HistoryEditRules.toDisplay(origWeightLb, unit) else draftWeight
        val changed = HistoryEditRules.change(origWeightLb, weightDraft, origReps, draftReps, unit) != null
        preview.text = if (changed) "$before  →  ${describe(weightDraft, draftReps)}" else before
        saveButton.isEnabled = changed
        saveButton.alpha = if (changed) 1f else 0.4f
    }

    private fun describe(weightDisplay: Double, reps: Int): String =
        if (bodyweight) "$reps reps" else "${formatWeight(weightDisplay)} ${unitLabel()} × $reps"

    private fun unitLabel(): String = if (HistoryEditRules.isKg(unit)) "kg" else "lb"

    private fun valueText(): TextView = TextView(requireContext()).apply {
        textSize = 30f
        gravity = Gravity.CENTER
        typeface = SwonalFonts.monoExtraBold(requireContext())
        fontFeatureSettings = "tnum"
        setTextColor(palette.textPrimary)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f)
    }

    /** [down] buttons, the value, then [up] buttons; each button 56dp tall. */
    private fun stepperRow(value: TextView, down: List<Double>, up: List<Double>, onStep: (Double) -> Unit): LinearLayout =
        LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            down.forEach { addView(stepButton(it, onStep)) }
            addView(value)
            up.forEach { addView(stepButton(it, onStep)) }
        }

    private fun stepButton(delta: Double, onStep: (Double) -> Unit): TextView {
        val label = (if (delta > 0) "+" else "−") + formatWeight(kotlin.math.abs(delta))
        return makePillButton(label, mono = true) { onStep(delta) }.apply {
            textSize = 15f
            contentDescription = (if (delta > 0) "Increase by " else "Decrease by ") + formatWeight(kotlin.math.abs(delta))
            layoutParams = LinearLayout.LayoutParams(0, dp(56), 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
    }

    companion object {
        const val TAG = "history_set_edit"
        private const val ARG_SET_ID = "set_id"
        private const val ARG_WEIGHT_LB = "weight_lb"
        private const val ARG_REPS = "reps"
        private const val ARG_BODYWEIGHT = "bodyweight"
        private const val ARG_UNIT = "unit"
        private const val ARG_LABEL = "label"
        private const val STATE_WEIGHT = "draft_weight"
        private const val STATE_REPS = "draft_reps"

        fun newInstance(setId: String, weightLb: Double, reps: Int, bodyweight: Boolean, unit: String, label: String) =
            SetEditDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_SET_ID, setId)
                    putDouble(ARG_WEIGHT_LB, weightLb)
                    putInt(ARG_REPS, reps)
                    putBoolean(ARG_BODYWEIGHT, bodyweight)
                    putString(ARG_UNIT, unit)
                    putString(ARG_LABEL, label)
                }
            }
    }
}
