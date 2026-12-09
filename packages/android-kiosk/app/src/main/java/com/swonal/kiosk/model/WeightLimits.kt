package com.swonal.kiosk.model

import java.util.Locale

/**
 * The resistance range the kiosk lets you dial: the daemon's configured
 * `safety.minimum_resistance_lb` / `safety.maximum_resistance_lb` (reported on its `/health`),
 * so the dial, steppers, keypad and routine builder match what the daemon accepts on
 * `set_weight`. Without a reported range (an older daemon, or no daemon reachable) it is the
 * kiosk's own 5–200 lb.
 *
 * The daemon still enforces its range on its own; this only keeps the kiosk from offering
 * weights it would refuse.
 */
data class WeightLimits(
    val minLb: Double = Units.MIN_WEIGHT_LB,
    val maxLb: Double = Units.MAX_WEIGHT_LB
) {
    fun clamp(weightLb: Double): Double = weightLb.coerceIn(minLb, maxLb)

    fun contains(weightLb: Double): Boolean = weightLb in minLb..maxLb

    /**
     * The error for a remote `set_weight` outside this range, or null when it's inside. Same
     * shape as server-app's `Invalid weight_lb: <value>` reply.
     */
    fun remoteWeightError(weightLb: Double): String? =
        if (contains(weightLb)) null
        else "Invalid weight_lb: ${format(weightLb)} (allowed ${buildRangeLabel("LB", "–")})"

    /**
     * "5–60 LB" or "2.5–27 KG", or "5 LB" for a one-value range. The kg ends are rounded like the
     * dial shows kg ([Units.lbToKg], nearest 0.5 kg), so the label and the dial agree at the ends.
     */
    fun rangeLabel(unit: String, separator: String = "–"): String {
        if (separator == "–") return if (Units.isKg(unit)) kgLabel else lbLabel
        return buildRangeLabel(unit, separator)
    }

    // The dial shows the label on its 30 Hz telemetry path; format it once per range.
    private val lbLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { buildRangeLabel("LB", "–") }
    private val kgLabel: String by lazy(LazyThreadSafetyMode.PUBLICATION) { buildRangeLabel("KG", "–") }

    private fun buildRangeLabel(unit: String, separator: String): String {
        val suffix = if (Units.isKg(unit)) "KG" else "LB"
        val lo = minDisplay(unit)
        val hi = maxDisplay(unit)
        return if (lo == hi) "${format(lo)} $suffix" else "${format(lo)}$separator${format(hi)} $suffix"
    }

    /** Lowest weight as the dial shows it in [unit] (kg: [Units.lbToKg]). */
    fun minDisplay(unit: String): Double = Units.formatDisplayWeight(minLb, unit)

    /** Highest weight as the dial shows it in [unit] (kg: [Units.lbToKg]). */
    fun maxDisplay(unit: String): Double = Units.formatDisplayWeight(maxLb, unit)

    private fun format(value: Double): String =
        String.format(Locale.US, "%.1f", value).removeSuffix(".0")

    companion object {
        val DEFAULT = WeightLimits()

        /**
         * Range from the daemon's `/health` fields. A missing or unusable end keeps the kiosk
         * default for that end; the result never goes outside 5–200 lb. A one-value range
         * (min == max, e.g. a first light-weight motor test) is kept; an empty one (min above
         * max) falls back to the default entirely.
         */
        fun fromDaemon(minimumLb: Double?, maximumLb: Double?): WeightLimits {
            val lo = minimumLb?.takeIf { it.isFinite() && it > 0.0 }
                ?.coerceAtLeast(Units.MIN_WEIGHT_LB) ?: Units.MIN_WEIGHT_LB
            val hi = maximumLb?.takeIf { it.isFinite() && it > 0.0 }
                ?.coerceAtMost(Units.MAX_WEIGHT_LB) ?: Units.MAX_WEIGHT_LB
            return if (lo <= hi) WeightLimits(lo, hi) else DEFAULT
        }

        fun fromDaemon(health: DaemonHealth): WeightLimits =
            fromDaemon(health.minimumResistanceLb, health.maximumResistanceLb)
    }
}
