package com.swonal.wear.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

val SwonalWearJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    encodeDefaults = true
}

/** Shared Wearable Data Layer paths between Pixel Watch (:wear) and Phone Companion (:mobile). */
object WearDataPaths {
    const val CONFIG_PATH = "/swonal/config"
    const val WORKOUT_COMPLETED_PATH = "/swonal/workout/completed"
    const val WORKOUT_ACK_PATH = "/swonal/workout/ack"
    const val APK_INSTALL_CHANNEL_PATH = "/swonal/apk/install"
    const val WORKOUT_ASSET_KEY = "workout_payload_gz"
    const val WORKOUT_ID_KEY = "workout_id"
    const val NSD_SERVICE_TYPE = "_swonal._tcp."
}

/** Persisted connection settings shared between Watch and Phone Companion. */
@Serializable
data class WearConnectionConfig(
    val baseUrl: String = "",
    val apiToken: String = "",
    val maxHrBpm: Int = DEFAULT_MAX_HR_BPM,
    val autoStartWithKiosk: Boolean = true,
    val sensorName: String = "Pixel Watch"
) {
    fun normalizedBaseUrl(): String = normalizeSwonalBaseUrl(baseUrl)
    fun isConfigured(): Boolean = normalizedBaseUrl().isNotEmpty()
}

/**
 * Normalizes user-entered URLs to `scheme://host[:port]` using OkHttp's [okhttp3.HttpUrl] parser.
 * Adds `http://` if missing, strips paths/queries/fragments, and returns `""` if invalid.
 */
fun normalizeSwonalBaseUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        trimmed
    } else {
        "http://$trimmed"
    }
    val parsed = withScheme.toHttpUrlOrNull() ?: return ""
    val host = parsed.host
    val formattedHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
    val defaultPort = if (parsed.scheme == "https") 443 else 80
    val portSuffix = if (parsed.port != defaultPort) ":${parsed.port}" else ""
    return "${parsed.scheme}://$formattedHost$portSuffix"
}

/** Converts an HTTP(S) Swonal base URL into its `/ws` WebSocket URL. */
fun toSwonalWebSocketUrl(baseUrl: String): String {
    val normalized = normalizeSwonalBaseUrl(baseUrl)
    if (normalized.isEmpty()) return ""
    val wsBase = when {
        normalized.startsWith("https://", ignoreCase = true) -> "wss://" + normalized.substring(8)
        normalized.startsWith("http://", ignoreCase = true) -> "ws://" + normalized.substring(7)
        else -> return ""
    }
    return "$wsBase/ws"
}

/**
 * Returns true if [url] is HTTPS/WSS or targets a local/private LAN host (RFC1918, loopback, `.local`).
 * Used to prevent transmitting Bearer tokens over cleartext HTTP to public internet hosts.
 */
fun isSafeForBearerToken(url: String): Boolean {
    val lower = url.trim().lowercase()
    if (lower.startsWith("https://") || lower.startsWith("wss://")) return true
    val httpEquivalent = when {
        lower.startsWith("ws://") -> "http://" + url.trim().substring(5)
        lower.startsWith("http://") -> url.trim()
        else -> return false
    }
    val host = httpEquivalent.toHttpUrlOrNull()?.host?.lowercase() ?: return false
    if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local")) return true
    val ipv4 = host.split('.')
    if (ipv4.size == 4 && ipv4.all { it.toIntOrNull() in 0..255 }) {
        val a = ipv4[0].toInt()
        val b = ipv4[1].toInt()
        if (a == 10) return true
        if (a == 172 && b in 16..31) return true
        if (a == 192 && b == 168) return true
        if (a == 169 && b == 254) return true
        if (a == 100 && b in 64..127) return true // CGNAT / Tailscale
    }
    // IPv6 ULA (fc00::/7) or link-local (fe80::/10) — require an IPv6 literal so hostnames
    // like fd-public.example do not match.
    val bareIpv6 = host.removePrefix("[").removeSuffix("]")
    if (bareIpv6.contains(':') && (bareIpv6.startsWith("fc") || bareIpv6.startsWith("fd") || bareIpv6.startsWith("fe80:"))) {
        return true
    }
    return false
}

/** GZIP-compresses a UTF-8 JSON payload for compact Wearable Data Layer Asset transfer. */
fun gzipCompress(bytes: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(bytes) }
    return out.toByteArray()
}

/** Decompresses a GZIP-compressed payload (with a hard 4 MB safety cap against zip bombs). */
fun gzipDecompress(bytes: ByteArray, maxBytes: Int = 4 * 1024 * 1024): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            require(total <= maxBytes) { "Decompressed payload exceeds $maxBytes bytes" }
            out.write(buf, 0, read)
        }
    }
    return out.toByteArray()
}

@Serializable
data class HeartRateIngestRequest(
    val bpm: Int,
    val source: String = "wear_os",
    val sensorName: String? = null,
    val userId: String? = null
)

@Serializable
data class SwonalHealthResponse(
    val status: String = "",
    val standalone: Boolean = false,
    val daemonConnected: Boolean = false,
    val timestamp: String = ""
)

@Serializable
data class SwonalUserSummary(
    val id: String = "",
    val name: String = "",
    val avatarColor: String = "#3B82F6",
    val weightUnit: String = "LB"
)

@Serializable
data class SwonalExerciseSummary(
    val id: String = "",
    val name: String = "",
    val muscleGroup: String = "",
    val accessory: String = "HANDLES",
    val description: String = ""
)

@Serializable
data class SwonalTemplateSummary(
    val id: String = "",
    val userId: String = "",
    val name: String = "",
    val description: String? = null,
    val blocksJson: String = "[]"
)

@Serializable
data class SwonalHeartRateLive(
    val bpm: Int = 0,
    val zone: Int = 1,
    val zoneName: String = "Warm-Up",
    val source: String = "ble",
    val sensorName: String? = null,
    val userId: String? = null,
    val updatedAt: String = ""
)

@Serializable
data class SwonalHeartRateSummary(
    val averageBpm: Int = 0,
    val peakBpm: Int = 0,
    val sampleCount: Int = 0,
    val monitoredMs: Long = 0L,
    val zoneMs: List<Long> = emptyList()
)

@Serializable
data class SwonalSetLogSummary(
    val id: String = "",
    val sessionId: String = "",
    val exerciseId: String = "",
    val setNumber: Int = 1,
    val mode: String = "standard",
    val weightLb: Double = 0.0,
    val repsCompleted: Int = 0,
    val volumeLb: Double = 0.0,
    val rpe: Double? = null
)

@Serializable
data class SwonalWorkoutSession(
    val id: String = "",
    val userId: String = "",
    val templateId: String? = null,
    val startedAt: String = "",
    val completedAt: String? = null,
    val totalVolume: Double = 0.0,
    val setLogs: List<SwonalSetLogSummary> = emptyList(),
    val heartRateSummary: SwonalHeartRateSummary? = null
)

@Serializable
data class SwonalPersonalRecord(
    val id: String = "",
    val userId: String = "",
    val exerciseId: String = "",
    val exerciseName: String? = null,
    val maxWeightLb: Double = 0.0,
    val maxReps: Int = 0,
    val estimated1Rm: Double = 0.0,
    val achievedAt: String = ""
)

@Serializable
data class SwonalSessionState(
    val activeUserId: String = "",
    val partnerModeEnabled: Boolean = false,
    val activeSessionId: String? = null,
    val activeExerciseId: String? = null,
    val restTimerEndsAt: Long? = null
)

@Serializable
data class SwonalAppState(
    val sessionState: SwonalSessionState = SwonalSessionState(),
    val daemonConnected: Boolean = false,
    val users: List<SwonalUserSummary> = emptyList(),
    val exercises: List<SwonalExerciseSummary> = emptyList(),
    val templates: List<SwonalTemplateSummary> = emptyList(),
    val heartRate: SwonalHeartRateLive? = null
)

@Serializable
data class SwonalTelemetryFrame(
    val mode: String = "CUSTOM",
    @SerialName("weight_enabled") val weightEnabled: Boolean = false,
    @SerialName("target_weight_lb") val targetWeightLb: Double = 0.0,
    @SerialName("applied_resistance_lb") val appliedResistanceLb: Double = 0.0,
    @SerialName("profile_mode") val profileMode: String = "standard",
    @SerialName("modifier_pct") val modifierPct: Int = 0,
    @SerialName("rep_count") val repCount: Int = 0,
    val accessory: String = "HANDLES",
    @SerialName("link_lost") val linkLost: Boolean = false,
    val snapshot: Boolean = false
)

enum class KioskConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    AUTH_REQUIRED,
    ERROR
}

/** Live combined Kiosk state observed by the Wear OS HUD. */
data class SwonalLiveState(
    val connectionStatus: KioskConnectionStatus = KioskConnectionStatus.DISCONNECTED,
    val statusMessage: String = "Not connected",
    val daemonConnected: Boolean = false,
    val weightEnabled: Boolean = false,
    val targetWeightLb: Double = 0.0,
    val appliedResistanceLb: Double = 0.0,
    val repCount: Int = 0,
    val profileMode: String = "standard",
    val modifierPct: Int = 0,
    val accessory: String = "HANDLES",
    val linkLost: Boolean = false,
    val activeUserId: String = "",
    val activeSessionId: String? = null,
    val activeExerciseId: String? = null,
    val activeExerciseName: String? = null,
    val restTimerEndsAt: Long? = null,
    val liveHeartRate: SwonalHeartRateLive? = null,
    val users: List<SwonalUserSummary> = emptyList(),
    val exercises: List<SwonalExerciseSummary> = emptyList(),
    val templates: List<SwonalTemplateSummary> = emptyList(),
    val lastTelemetryWasSnapshot: Boolean = false,
    val lastUpdatedEpochMs: Long = 0L
)

/**
 * Completed workout record queued on the watch and sent via Wearable Data Layer
 * to the phone companion for idempotent Google Health Connect insertion.
 */
@Serializable
data class CompletedWorkoutPayload(
    val workoutId: String,
    val kioskSessionId: String? = null,
    val title: String = "Swonal Strength Training",
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long,
    val totalCaloriesKcal: Double = 0.0,
    val averageBpm: Int? = null,
    val peakBpm: Int? = null,
    val totalReps: Int = 0,
    val totalVolumeLb: Double = 0.0,
    val zoneMs: List<Long> = listOf(0L, 0L, 0L, 0L, 0L),
    val hrSamples: List<HeartRateSample> = emptyList(),
    val notes: String = ""
) {
    /** Deterministic clientRecordId for idempotent Health Connect deduplication. */
    fun healthConnectClientRecordId(): String {
        val stableId = kioskSessionId?.takeIf { it.isNotBlank() } ?: workoutId
        return "swonal-workout-$stableId"
    }
}

/** Acknowledgement returned from Phone Companion after Health Connect write succeeds. */
@Serializable
data class WorkoutSyncAck(
    val workoutId: String,
    val syncedAtEpochMs: Long
)
