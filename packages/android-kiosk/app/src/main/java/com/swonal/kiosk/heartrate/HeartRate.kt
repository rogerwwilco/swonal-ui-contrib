package com.swonal.kiosk.heartrate

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

/** Maximum gap between consecutive readings before a live value is treated as stale. */
const val HEART_RATE_STALE_MS = 8_000L

/** Default Max HR used to compute 5 training zones when a lifter has not customized zones. */
const val DEFAULT_MAX_HR_BPM = 190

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
        /** Standard 5-zone model (60 / 70 / 80 / 90% of Max HR). */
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

        /** Hex accent color for Zone 1..5 pills (works cleanly in both light & dark themes). */
        fun zoneColorHex(zone: Int): String = when (zone) {
            1 -> "#64748B" // Slate
            2 -> "#3B82F6" // Blue
            3 -> "#10B981" // Emerald
            4 -> "#F59E0B" // Amber
            5 -> "#EF4444" // Red
            else -> "#64748B"
        }

        fun parseCsvOrNull(raw: String?): HeartRateZones? {
            if (raw.isNullOrBlank()) return null
            val nums = raw.split(",").mapNotNull { it.trim().toIntOrNull() }
            return runCatching { HeartRateZones(nums) }.getOrNull()
        }

        fun toCsv(zones: HeartRateZones): String = zones.lowerBounds.joinToString(",")
    }
}

/** Live heart-rate reading shared across Kiosk HUD, Embedded API, WebSocket, and Companion UI. */
@Serializable
data class HeartRateLiveSnapshot(
    val bpm: Int,
    val zone: Int,
    val zoneName: String,
    val source: String = "ble", // "ble" | "api"
    val sensorName: String? = null,
    val userId: String? = null,
    val updatedAt: String,
    val expiresInMs: Long? = null,
    val zones: HeartRateZones? = null
)

/** Persisted per-workout heart-rate summary stored on WorkoutSession and synced to server-app. */
@Serializable
data class HeartRateSummary(
    val averageBpm: Int,
    val peakBpm: Int,
    val sampleCount: Int,
    val monitoredMs: Long,
    val zoneMs: List<Long>,
    val zones: HeartRateZones? = null
)

/**
 * Decodes a Bluetooth SIG Heart Rate Measurement characteristic (`0x2A37`) payload.
 * Supports 8-bit and 16-bit BPM formats and honors sensor contact status bits.
 */
fun decodeHeartRateMeasurement(bytes: ByteArray): Int? {
    if (bytes.size < 2) return null
    val flags = bytes[0].toInt() and 0xff
    // Bits 1..2: Sensor Contact Status. 0b10 (0x04) = contact supported, NOT detected.
    if (flags and 0x06 == 0x04) return null
    val low = bytes[1].toInt() and 0xff
    val bpm = if (flags and 0x01 == 0) {
        low
    } else {
        if (bytes.size < 3) return null
        low + ((bytes[2].toInt() and 0xff) shl 8)
    }
    return bpm.takeIf { it in 25..250 }
}

/** Holds in-progress workout heart-rate summaries until the owning session completes. */
class HeartRateRecorder(
    saved: Map<String, HeartRateCheckpoint> = emptyMap(),
    private val persist: (Map<String, HeartRateCheckpoint>) -> Unit = {}
) {
    private val sessions = linkedMapOf<String, HeartRateAccumulator>()

    init {
        saved.entries.toList().takeLast(4).forEach { (id, checkpoint) ->
            sessions[id] = HeartRateAccumulator(checkpoint.userId, checkpoint.zones, checkpoint)
        }
    }

    private var currentSessionId: String? = null

    @Synchronized
    fun record(sessionId: String, userId: String, zones: HeartRateZones?, bpm: Int, elapsedMs: Long) {
        if (bpm !in 25..250) return
        if (currentSessionId != sessionId) {
            pause()
            currentSessionId = sessionId
        }
        val session = sessions.getOrPut(sessionId) {
            if (sessions.size >= 4) sessions.remove(sessions.keys.first())
            HeartRateAccumulator(userId, zones)
        }
        if (session.userId == userId) {
            session.record(bpm, elapsedMs)
            persist(sessions.mapValues { it.value.checkpoint() })
        } else {
            session.pause()
        }
    }

    @Synchronized
    fun pause() {
        sessions[currentSessionId]?.pause()
        currentSessionId = null
    }

    @Synchronized
    fun snapshot(sessionId: String): Pair<String, HeartRateSummary>? {
        val session = sessions[sessionId] ?: return null
        return session.summary()?.let { session.userId to it }
    }

    @Synchronized
    fun clearSession(sessionId: String) {
        if (currentSessionId == sessionId) currentSessionId = null
        if (sessions.remove(sessionId) != null) {
            persist(sessions.mapValues { it.value.checkpoint() })
        }
    }
}

@Serializable
data class HeartRateCheckpoint(
    val userId: String,
    val zones: HeartRateZones?,
    val sum: Long,
    val count: Int,
    val peak: Int,
    val duration: Long,
    val zoneMs: List<Long>
) {
    init {
        require(zoneMs.size == 5 && zoneMs.all { it >= 0 } && count >= 0 && duration >= 0)
    }
}

internal class HeartRateAccumulator(
    val userId: String,
    val zones: HeartRateZones?,
    saved: HeartRateCheckpoint? = null
) {
    private var sumBpm = saved?.sum ?: 0L
    private var count = saved?.count ?: 0
    private var peak = saved?.peak ?: 0
    private var monitoredMs = saved?.duration ?: 0L
    private val zoneMs = saved?.zoneMs?.toLongArray() ?: LongArray(5)

    fun checkpoint() = HeartRateCheckpoint(userId, zones, sumBpm, count, peak, monitoredMs, zoneMs.toList())

    private var previous: Pair<Long, Int>? = null

    fun record(bpm: Int, elapsedMs: Long) {
        val last = previous
        if (last != null && elapsedMs <= last.first) return
        if (last != null) {
            val gap = elapsedMs - last.first
            if (gap <= HEART_RATE_STALE_MS) {
                monitoredMs += gap
                val effectiveZones = zones ?: HeartRateZones.fromMaxHr()
                zoneMs[effectiveZones.zone(last.second) - 1] += gap
            }
        }
        previous = elapsedMs to bpm
        sumBpm += bpm
        count++
        peak = maxOf(peak, bpm)
    }

    fun pause() {
        previous = null
    }

    fun summary(): HeartRateSummary? = if (count == 0) {
        null
    } else {
        HeartRateSummary(
            averageBpm = (sumBpm.toDouble() / count).roundToInt(),
            peakBpm = peak,
            sampleCount = count,
            monitoredMs = monitoredMs,
            zoneMs = zoneMs.toList(),
            zones = zones ?: HeartRateZones.fromMaxHr()
        )
    }
}
