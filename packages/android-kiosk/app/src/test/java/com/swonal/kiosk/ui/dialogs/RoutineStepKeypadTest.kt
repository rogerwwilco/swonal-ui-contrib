package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.WeightLimits
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutineStepKeypadTest {

    private val default = WeightLimits.DEFAULT
    private val cap60 = WeightLimits(5.0, 60.0)
    private val from10 = WeightLimits(10.0, 60.0)
    private val from25 = WeightLimits(25.0, 200.0)
    private val only5 = WeightLimits(5.0, 5.0)

    private fun sets(value: Double) = RoutineStepKeypad.chooseCount(RoutineStepField.SETS, value)
    private fun reps(value: Double) = RoutineStepKeypad.chooseCount(RoutineStepField.REPS, value)
    private fun weight(value: Double, unit: String, limits: WeightLimits = default) =
        RoutineStepKeypad.chooseWeightDisplay(value, unit, limits)

    @Test
    fun `sets below 1 or not finite keep the keypad open, more than 20 saves 20`() {
        assertEquals(
            listOf(null, null, null, 1, 7, 20, 20, 20),
            listOf(0.0, -1.0, Double.NaN, 1.0, 7.0, 20.0, 21.0, 999.0).map { sets(it) }
        )
    }

    @Test
    fun `reps below 1 or not finite keep the keypad open, more than 100 saves 100`() {
        assertEquals(
            listOf(null, null, 1, 9, 100, 100),
            listOf(0.0, Double.POSITIVE_INFINITY, 1.0, 9.0, 100.0, 150.0).map { reps(it) }
        )
    }

    @Test
    fun `weight is not a count`() {
        assertThrows(IllegalArgumentException::class.java) {
            RoutineStepKeypad.chooseCount(RoutineStepField.WEIGHT, 5.0)
        }
    }

    @Test
    fun `lb weight 0 or less or not finite keeps the keypad open, else nearest half lb inside 5-200`() {
        assertEquals(
            listOf(null, null, null, null, 137.0, 5.0, 200.0, 99.5),
            listOf(0.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY, 137.0, 3.0, 250.0, 99.5).map { weight(it, "LB") }
        )
        // A draft opened on 99.5 can be edited to one decimal (backspace, then a digit): it snaps to
        // the 0.5 lb grid like the main keypad
        assertEquals(listOf(99.5, 99.0, 44.0), listOf(99.3, 99.2, 44.1).map { weight(it, "LB") })
    }

    @Test
    fun `kg weight goes to the nearest half kg, inside the range the dial shows`() {
        assertEquals(
            listOf(20.5, 20.0, 2.5, 90.5, 42.5, null),
            listOf(20.3, 20.2, 1.0, 95.0, 42.3, 0.0).map { weight(it, "KG") }
        )
        // Lowercase unit is kg too
        assertEquals(20.5, weight(20.3, "kg"))
    }

    @Test
    fun `weight is kept inside the daemon's range at both ends`() {
        assertEquals(60.0, weight(80.0, "LB", cap60))
        assertEquals(27.0, weight(30.0, "KG", cap60)) // 60 lb shows as 27 kg
        assertEquals(10.0, weight(5.0, "LB", from10))
        assertEquals(4.5, weight(3.0, "KG", from10)) // 10 lb shows as 4.5 kg
        // A one-value range keeps every weight on it
        assertEquals(5.0, weight(45.0, "LB", only5))
        assertEquals(2.5, weight(45.0, "KG", only5))
    }

    private fun enabled(unit: String, limits: WeightLimits) =
        KeypadPresets.weights(unit).map { it to RoutineStepKeypad.isWeightPresetEnabled(it.toDouble(), unit, limits) }

    @Test
    fun `quick weights can be picked only inside both ends of the range`() {
        assertEquals(
            listOf(20 to true, 45 to true, 65 to true, 95 to true, 135 to true, 185 to true),
            enabled("LB", default)
        )
        assertEquals(
            listOf(20 to true, 45 to true, 65 to false, 95 to false, 135 to false, 185 to false),
            enabled("LB", cap60)
        )
        assertEquals(
            listOf(20 to false, 45 to true, 65 to true, 95 to true, 135 to true, 185 to true),
            enabled("LB", from25)
        )
        assertEquals(
            listOf(10 to true, 20 to true, 30 to true, 45 to true, 60 to true, 80 to true),
            enabled("KG", default)
        )
        assertEquals(
            listOf(10 to true, 20 to true, 30 to false, 45 to false, 60 to false, 80 to false),
            enabled("KG", cap60)
        )
        // A one-value range below every quick weight disables them all
        assertEquals(List(6) { false }, enabled("LB", only5).map { it.second })
        assertEquals(List(6) { false }, enabled("KG", only5).map { it.second })
        // The ends themselves can be picked
        assertTrue(RoutineStepKeypad.isWeightPresetEnabled(60.0, "LB", cap60))
        assertTrue(RoutineStepKeypad.isWeightPresetEnabled(25.0, "LB", from25))
    }

    @Test
    fun `a quick weight is highlighted when it is the step's weight, never on an AUTO step`() {
        assertTrue(RoutineStepKeypad.isWeightPresetActive(45.0, 45.0, auto = false))
        assertFalse(RoutineStepKeypad.isWeightPresetActive(45.0, 45.0, auto = true))
        assertFalse(RoutineStepKeypad.isWeightPresetActive(45.0, 45.5, auto = false))
        assertTrue(RoutineStepKeypad.isWeightPresetActive(20.0, 20.0, auto = false))
        assertFalse(RoutineStepKeypad.isWeightPresetActive(20.0, 20.5, auto = false))
    }

    @Test
    fun `AUTO makes a fixed step AUTO only while Auto-Adjust is still on`() {
        // (step is AUTO, Auto-Adjust on now) -> may choose AUTO
        assertEquals(
            listOf(true, true, true, false),
            listOf(true to true, true to false, false to true, false to false).map { (stepIsAuto, on) ->
                RoutineStepKeypad.mayChooseAuto(stepIsAuto, on)
            }
        )
        assertEquals("Auto-Adjust is off for this lifter, so AUTO isn't available", RoutineStepKeypad.AUTO_UNAVAILABLE_MESSAGE)
    }

    @Test
    fun `a keypad matches only the builder drafts it was opened for`() {
        assertEquals(
            listOf(true, false, false, false, false),
            listOf("a" to "a", "a" to "b", null to "a", "a" to null, null to null).map { (keypad, builder) ->
                RoutineStepKeypad.isSameDraft(keypad, builder)
            }
        )
    }

    @Test
    fun `titles name the exercise and the value`() {
        assertEquals("Bench Press: Target Weight (LB)", RoutineStepKeypad.title(RoutineStepField.WEIGHT, "Bench Press", "lb"))
        assertEquals("Bench Press: Target Weight (KG)", RoutineStepKeypad.title(RoutineStepField.WEIGHT, "Bench Press", "KG"))
        assertEquals("Bench Press: Sets", RoutineStepKeypad.title(RoutineStepField.SETS, "Bench Press", "LB"))
        assertEquals("Bench Press: Target Reps", RoutineStepKeypad.title(RoutineStepField.REPS, "Bench Press", "LB"))
    }

    @Test
    fun `range hints say what happens outside the range`() {
        // Weight: the main keypad's hint, then where other values go
        assertEquals(
            "Valid range: 5 – 200 LB  •  other values use the nearest end",
            RoutineStepKeypad.rangeHint(RoutineStepField.WEIGHT, "LB", default)
        )
        assertEquals(
            "Valid range: 5 – 60 LB  •  other values use the nearest end",
            RoutineStepKeypad.rangeHint(RoutineStepField.WEIGHT, "LB", cap60)
        )
        assertEquals(
            "Valid range: 2.5 – 90.5 KG (0.5 KG steps)  •  other values use the nearest end",
            RoutineStepKeypad.rangeHint(RoutineStepField.WEIGHT, "KG", default)
        )
        assertEquals("1 – 20 sets  •  more is saved as 20", RoutineStepKeypad.rangeHint(RoutineStepField.SETS, "LB", default))
        assertEquals("1 – 100 reps  •  more is saved as 100", RoutineStepKeypad.rangeHint(RoutineStepField.REPS, "KG", default))
    }

    @Test
    fun `weight-on messages name what can't be changed`() {
        assertEquals(
            listOf(
                "Turn weight off to change the weight",
                "Turn weight off to change the sets",
                "Turn weight off to change the reps"
            ),
            listOf(RoutineStepField.WEIGHT, RoutineStepField.SETS, RoutineStepField.REPS).map {
                RoutineStepKeypad.weightOnMessage(it)
            }
        )
    }

    @Test
    fun `display weights drop a trailing point zero`() {
        assertEquals(
            listOf("137", "42.5", "5", "99.5", "0"),
            listOf(137.0, 42.5, 5.0, 99.5, 0.0).map { RoutineStepKeypad.formatDisplay(it) }
        )
    }

    @Test
    fun `quick choices are the main keypad's weights and fixed counts`() {
        assertEquals(listOf(20, 45, 65, 95, 135, 185), KeypadPresets.weights("LB"))
        assertEquals(listOf(20, 45, 65, 95, 135, 185), KeypadPresets.weights("lb"))
        assertEquals(listOf(10, 20, 30, 45, 60, 80), KeypadPresets.weights("KG"))
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 8, 10), RoutineStepKeypad.SETS_PRESETS)
        assertEquals(listOf(5, 6, 8, 10, 12, 15, 20, 25), RoutineStepKeypad.REPS_PRESETS)
        // Every count choice is one the keypad saves as is
        RoutineStepKeypad.SETS_PRESETS.forEach { assertEquals(it, sets(it.toDouble())) }
        RoutineStepKeypad.REPS_PRESETS.forEach { assertEquals(it, reps(it.toDouble())) }
    }

    @Test
    fun `the AUTO lines are the agreed wording`() {
        assertEquals("Adjusts after each set from your reps", RoutineStepKeypad.AUTO_EXPLANATION)
        assertEquals("This step is AUTO. Type a weight to make it a fixed weight.", RoutineStepKeypad.AUTO_OFF_NOTE)
    }
}
