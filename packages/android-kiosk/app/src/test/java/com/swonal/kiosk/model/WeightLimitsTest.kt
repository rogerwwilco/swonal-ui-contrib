package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WeightLimitsTest {

    private val cap60 = WeightLimits(5.0, 60.0)

    @Test
    fun `reads the daemon's configured range from its health response`() {
        val health = SwonalJson.decodeFromString(DaemonHealth.serializer(),
            """{"status":"ok","mock_mode":false,"minimum_resistance_lb":5.0,"maximum_resistance_lb":60.0}"""
        )
        assertEquals(cap60, WeightLimits.fromDaemon(health))
    }

    @Test
    fun `falls back to 5-200 lb when the daemon does not report a range`() {
        // Daemons before this change, and the embedded server's offline reply
        val old = SwonalJson.decodeFromString(DaemonHealth.serializer(), """{"status":"ok","mock_mode":true}""")
        assertEquals(WeightLimits.DEFAULT, WeightLimits.fromDaemon(old))
        val offline = SwonalJson.decodeFromString(DaemonHealth.serializer(), """{"status":"offline","mock_mode":false}""")
        assertEquals(WeightLimits(5.0, 200.0), WeightLimits.fromDaemon(offline))
    }

    @Test
    fun `never widens past 5-200 lb and ignores an empty or broken range`() {
        assertEquals(WeightLimits(5.0, 200.0), WeightLimits.fromDaemon(0.0, 500.0))
        assertEquals(WeightLimits(7.0, 200.0), WeightLimits.fromDaemon(7.0, null))
        assertEquals(WeightLimits.DEFAULT, WeightLimits.fromDaemon(80.0, 60.0))
        assertEquals(WeightLimits.DEFAULT, WeightLimits.fromDaemon(Double.NaN, Double.POSITIVE_INFINITY))
    }

    @Test
    fun `labels the range in the active unit, kg ends as the dial shows them`() {
        assertEquals("5–60 LB", cap60.rangeLabel("LB"))
        assertEquals("5–200 LB", WeightLimits.DEFAULT.rangeLabel("LB"))
        assertEquals("2.5 – 90.5 KG", WeightLimits.DEFAULT.rangeLabel("KG", " – "))
        // The label's top is what the dial shows at the cap (Units.lbToKg, nearest 0.5 kg), and
        // typing that kg value on the keypad lands on the cap
        for ((capLb, kgLabel) in listOf(60.0 to "2.5–27 KG", 65.0 to "2.5–29.5 KG", 100.0 to "2.5–45.5 KG", 200.0 to "2.5–90.5 KG")) {
            val limits = WeightLimits(5.0, capLb)
            assertEquals(kgLabel, limits.rangeLabel("KG"))
            assertEquals(Units.formatDialWeightString(capLb, "KG", exact = false), Units.formatCompactWeight(limits.maxDisplay("KG"), "LB"))
            val typed = Units.parseDisplayWeightToLb(limits.maxDisplay("KG"), "KG", limits)
            assertTrue(typed <= capLb && typed >= capLb - 0.5, "cap $capLb: typed ${limits.maxDisplay("KG")} kg gave $typed lb")
        }
    }

    @Test
    fun `keeps a one-value range, which a first light-weight motor test might use`() {
        val only5 = WeightLimits.fromDaemon(5.0, 5.0)
        assertEquals(WeightLimits(5.0, 5.0), only5)
        assertEquals("5 LB", only5.rangeLabel("LB"))
        assertEquals("2.5 KG", only5.rangeLabel("KG"))
        // Steppers and keypad can't leave it
        assertEquals(5.0, Units.stepWeightLb(5.0, 5.0, "LB", only5), 0.001)
        assertEquals(5.0, Units.stepWeightLb(5.0, -1.0, "LB", only5), 0.001)
        assertEquals(5.0, Units.parseDisplayWeightToLb(45.0, "LB", only5), 0.001)
        // Keypad presets (20 and up) are all above it
        assertTrue(20.0 > only5.maxDisplay("LB"))
        // Dial: 5 of 5 is a full ring
        assertEquals(1.0, (5.0 / only5.maxLb).coerceIn(0.025, 1.0), 0.001)
        // A one-value range above 200 lb is empty once capped at 200, so it falls back
        assertEquals(WeightLimits.DEFAULT, WeightLimits.fromDaemon(250.0, 250.0))
    }

    @Test
    fun `companion set_weight outside the range is refused with the range`() {
        assertNull(cap60.remoteWeightError(60.0))
        assertNull(cap60.remoteWeightError(5.0))
        assertEquals("Invalid weight_lb: 65 (allowed 5–60 LB)", cap60.remoteWeightError(65.0))
        assertEquals("Invalid weight_lb: 2.5 (allowed 5–60 LB)", cap60.remoteWeightError(2.5))
        assertEquals("Invalid weight_lb: 250 (allowed 5–200 LB)", WeightLimits.DEFAULT.remoteWeightError(250.0))
    }

    @Test
    fun `steppers and keypad stop at the daemon's cap`() {
        assertEquals(60.0, Units.stepWeightLb(58.0, 5.0, "LB", cap60), 0.001)
        assertEquals(60.0, Units.stepWeightLb(60.0, 1.0, "LB", cap60), 0.001)
        // A target above a newly learned cap steps back inside it, not further up
        assertEquals(60.0, Units.stepWeightLb(80.0, 5.0, "LB", cap60), 0.001)
        assertEquals(60.0, Units.stepWeightLb(58.0, 2.5, "KG", cap60), 0.001)
        assertEquals(60.0, Units.parseDisplayWeightToLb(150.0, "LB", cap60), 0.001)
        assertEquals(60.0, Units.parseDisplayWeightToLb(40.0, "KG", cap60), 0.001)
        // Without a range the old 5-200 lb behaviour is unchanged
        assertEquals(85.0, Units.stepWeightLb(80.0, 5.0, "LB"), 0.001)
    }

    @Test
    fun `set_weight never sends a total load above the daemon's cap`() {
        // Standard: the base is the load
        assertEquals(60.0, Units.clampWeightForDynamicMode(80.0, "standard", 0, cap60), 0.001)
        // Eccentric +25%: 50 x 1.25 = 62.5 > 60, so the base drops to 48 (48 x 1.25 = 60)
        val base = Units.clampWeightForDynamicMode(50.0, "eccentric", 25, cap60)
        assertEquals(48.0, base, 0.001)
        assertEquals(true, base * 1.25 <= 60.0)
        // Chains +100% at the cap
        assertEquals(30.0, Units.clampWeightForDynamicMode(45.0, "chains", 100, cap60), 0.001)
        // Inside the cap nothing changes
        assertEquals(40.0, Units.clampWeightForDynamicMode(40.0, "eccentric", 25, cap60), 0.001)
    }

    @Test
    fun `dynamic-mode clamp never goes below the daemon's minimum`() {
        // 7-12 lb, eccentric +60%: 12 / 1.6 = 7.5 is the top base, still above the minimum
        val narrow = WeightLimits(7.0, 12.0)
        assertEquals(7.5, Units.clampWeightForDynamicMode(10.0, "eccentric", 60, narrow), 0.001)
        // 7-10 lb, chains +100%: no base fits (7 x 2 = 14 > 10). Without the floor it was 5.0, under
        // the minimum; now it's the minimum, which the daemon refuses with its own message
        assertEquals(7.0, Units.clampWeightForDynamicMode(10.0, "chains", 100, WeightLimits(7.0, 10.0)), 0.001)
        // One-value range with a dynamic mode: the minimum
        assertEquals(5.0, Units.clampWeightForDynamicMode(5.0, "eccentric", 25, WeightLimits(5.0, 5.0)), 0.001)
        // Minimum off the 0.5 grid that still fits: 7.2 x 1.5 = 10.8 <= 11, floor(11 / 1.5) = 7.0
        // would be under it
        assertEquals(7.2, Units.clampWeightForDynamicMode(10.0, "chains", 50, WeightLimits(7.2, 11.0)), 0.001)
    }
}
