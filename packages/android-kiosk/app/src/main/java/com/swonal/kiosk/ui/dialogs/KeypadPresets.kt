package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.Units

/**
 * Quick weight choices shared by the main screen's [WeightKeypadDialog] and the routine builder's
 * [RoutineStepKeypadDialog], so the two keypads offer the same numbers.
 */
object KeypadPresets {
    /** Quick weights in lb. */
    val WEIGHT_LB: List<Int> = listOf(20, 45, 65, 95, 135, 185)

    /** Quick weights in kg. */
    val WEIGHT_KG: List<Int> = listOf(10, 20, 30, 45, 60, 80)

    /** The quick weights for [unit] ("KG" in any case is kg; anything else is lb). */
    fun weights(unit: String): List<Int> = if (Units.isKg(unit)) WEIGHT_KG else WEIGHT_LB
}
