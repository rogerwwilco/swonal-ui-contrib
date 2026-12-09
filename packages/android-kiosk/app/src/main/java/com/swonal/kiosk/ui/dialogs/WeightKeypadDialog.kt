package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits

/**
 * Exact target weight keypad dialog matching `KioskView.tsx`:
 * - Supports decimal `.` entry in KG mode (`0.5 kg` increments) and a range hint: the daemon's
 *   configured weight range ([WeightLimits]; `5–200 LB` / `2.5–90.5 KG` until it reports one)
 * - 6 unit-aware quick presets; those above the top of that range stay in the grid but can't be picked
 */
class WeightKeypadDialog : NumericKeypadDialog() {

    private var activeUnit: String = "LB"
    private var isKg: Boolean = false
    private var limits: WeightLimits = WeightLimits.DEFAULT

    override val headerTitle: String
        get() = "Set Target Weight (${activeUnit.uppercase()})"
    override val unitLabel: String
        get() = activeUnit.uppercase()
    override val rangeHint: String
        get() = "Valid range: " + limits.rangeLabel(activeUnit, " – ") + if (isKg) " (0.5 KG steps)" else ""
    override val submitLabel: String = "Set Weight"
    override val presets: List<Preset>
        get() = KeypadPresets.weights(activeUnit).map { Preset("$it", it.toDouble()) }
    override val allowDecimal: Boolean
        get() = isKg

    override fun prepare() {
        val ui = repo.uiStateFlow.value
        activeUnit = ui.activeUnit
        isKg = Units.isKg(activeUnit)
        limits = ui.weightLimits
    }

    override fun initialDraft(): String =
        Units.formatDialWeightString(repo.telemetryFlow.value.targetWeightLb, activeUnit, exact = false)

    /** Presets above the daemon's cap stay in the grid but can't be picked. */
    override fun isPresetEnabled(preset: Preset): Boolean = preset.value <= limits.maxDisplay(activeUnit) + 1e-9

    override fun onValueChosen(value: Double): Boolean {
        if (value <= 0.0) return false
        repo.setWeight(Units.parseDisplayWeightToLb(value, activeUnit, repo.uiStateFlow.value.weightLimits))
        return true
    }
}
