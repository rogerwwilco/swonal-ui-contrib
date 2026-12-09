package com.swonal.wear.shared

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

/** Maximum gap between consecutive readings before a live value is treated as stale. */
const val HEART_RATE_STALE_MS = 8_000L

/** Default Max HR used to compute 5 training zones when not customized. */
const val DEFAULT_MAX_HR_BPM = 190

/** Valid physiological BPM range accepted by Swonal Kiosk and Server-App. */
val VALID_BPM_RANGE = 25..250

/** Lower bounds of Zones 2–5. Values below the first boundary are Zone 1. */
@Serializable
data class HeartRateZones(val lowerBounds: List<Int>) {
    init {
        require(
            lowerBounds.size == 4 &&
                lowerBounds.all { it in 40..240 } &&
                lowerBounds.zipWithNext().all { (lower, upper) -> lower < upper }
        ) { "HeartRateZones requires 4 strictly ascending bounds in 40..240" }
    }

    /** Returns the 1-indexed training zone (1..5) for [bpm]. */
    fun zone(bpm: Int): Int = 1 + lowerBounds.count { bpm >= it }

    companion object {
        /** Standard 5-zone model (60 / 70 / 80 / 90% of Max HR), matching Swonal Kiosk. */
        fun fromMaxHr(maxHr: Int = DEFAULT_MAX_HR_BPM): HeartRateZones {
            val clamped = maxHr.coerceIn(110, 230)
            val z2 = (clamped * 0.60).roundToInt().coerceIn(40, 237)
            val z3 = maxOf(z2 + 1, (clamped * 0.70).roundToInt().coerceIn(41, 238))
            val z4 = maxOf(z3 + 1, (clamped * 0.80).roundToInt().coerceIn(42, 239))
            val z5 = maxOf(z4 + 1, (clamped * 0.90).roundToInt().coerceIn(43, 240))
            return HeartRateZones(listOf(z2, z3, z4, z5))
        }

        fun zoneName(zone: Int): String = when (zone) {
            1 -> "Warm-Up"
            2 -> "Fat Burn"
            3 -> "Aerobic"
            4 -> "Threshold"
            5 -> "Peak"
            else -> "Zone $zone"
        }

        fun zoneColorArgb(zone: Int): Long = when (zone) {
            1 -> 0xFF64748BL // Slate
            2 -> 0xFF3B82F6L // Blue
            3 -> 0xFF10B981L // Emerald
            4 -> 0xFFF59E0BL // Amber
            5 -> 0xFFEF4444L // Red
            else -> 0xFF64748BL
        }
    }
}

/** A single timestamped heart-rate sample captured during a workout. */
@Serializable
data class HeartRateSample(
    val epochMs: Long,
    val bpm: Int
)

/** Aggregated heart-rate statistics for a completed workout session. */
@Serializable
data class HeartRateSessionSummary(
    val averageBpm: Int,
    val peakBpm: Int,
    val sampleCount: Int,
    val monitoredMs: Long,
    val zoneMs: List<Long>,
    val zones: HeartRateZones
)

/**
 * Accumulates live heart-rate samples during a Wear OS workout session,
 * computing average/peak BPM, 5-zone duration breakdown (excluding stale >8s gaps),
 * and retaining a bounded time-series for Health Connect HeartRateRecord export.
 */
class HeartRateSessionAccumulator(
    private val zones: HeartRateZones = HeartRateZones.fromMaxHr(),
    private val maxStoredSamples: Int = 7200
) {
    private var sumBpm = 0L
    private var count = 0
    private var peakBpm = 0
    private var monitoredMs = 0L
    private val zoneMs = LongArray(5)
    private var previousSample: Pair<Long, Int>? = null
    private val samples = ArrayList<HeartRateSample>()

    @Synchronized
    fun record(bpm: Int, epochMs: Long) {
        if (bpm !in VALID_BPM_RANGE) return
        val prev = previousSample
        if (prev != null && epochMs <= prev.first) return
        if (prev != null) {
            val gap = epochMs - prev.first
            if (gap <= HEART_RATE_STALE_MS) {
                monitoredMs += gap
                zoneMs[zones.zone(prev.second) - 1] += gap
            }
        }
        previousSample = epochMs to bpm
        sumBpm += bpm
        count++
        peakBpm = maxOf(peakBpm, bpm)
        if (samples.size < maxStoredSamples) {
            samples.add(HeartRateSample(epochMs = epochMs, bpm = bpm))
        }
    }

    @Synchronized
    fun pause() {
        previousSample = null
    }

    @Synchronized
    fun samplesSnapshot(): List<HeartRateSample> = samples.toList()

    @Synchronized
    fun summary(): HeartRateSessionSummary? {
        if (count == 0) return null
        return HeartRateSessionSummary(
            averageBpm = (sumBpm.toDouble() / count).roundToInt(),
            peakBpm = peakBpm,
            sampleCount = count,
            monitoredMs = monitoredMs,
            zoneMs = zoneMs.toList(),
            zones = zones
        )
    }

    @Synchronized
    fun reset() {
        sumBpm = 0L
        count = 0
        peakBpm = 0
        monitoredMs = 0L
        zoneMs.fill(0L)
        previousSample = null
        samples.clear()
    }
}
