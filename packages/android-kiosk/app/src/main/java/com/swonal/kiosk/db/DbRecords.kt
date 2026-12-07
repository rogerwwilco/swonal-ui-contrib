package com.swonal.kiosk.db

import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.PersonalRecord
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.model.WorkoutTemplate
import kotlinx.serialization.Serializable

@Serializable
data class SeedUserDto(
    val id: String,
    val name: String,
    val avatarColor: String = "#3B82F6",
    val accentColor: String = "#00F0FF",
    val preferredMusicProvider: String = "spotify",
    val themeMode: String = "dark",
    val weightUnit: String = "LB"
)

@Serializable
data class SeedTemplateDto(
    val id: String,
    val userId: String,
    val name: String,
    val description: String? = null,
    val scheduleDays: List<Int> = emptyList(),
    val blocks: List<WorkoutBlock> = emptyList()
)

@Serializable
data class SeedPersonalRecordDto(
    val id: String,
    val userId: String,
    val exerciseId: String,
    val maxWeightLb: Double,
    val oneRepMaxEst: Double
)

@Serializable
data class SeedCatalogDto(
    /** Unused by the app: assets/seed/seed_catalog.json has none, built-ins come from ExerciseCatalog. */
    val exercises: List<Exercise> = emptyList(),
    val users: List<SeedUserDto> = emptyList(),
    val templates: List<SeedTemplateDto> = emptyList(),
    val personalRecords: List<SeedPersonalRecordDto> = emptyList()
)

@Serializable
data class StoredUserSyncRecord(
    val id: String,
    val name: String,
    val avatarColor: String,
    val preferredMusicProvider: String,
    val themeMode: String,
    val accentColor: String,
    val weightUnit: String,
    val nostrPubKeyHex: String? = null,
    val nostrNpub: String? = null,
    val nostrRelays: String? = null,
    val shareWorkouts: Boolean = true,
    val demoPipEnabled: Boolean = true,
    val createdAt: String,
    val updatedAt: String,
    val updatedAtMs: Long,
    val deletedAtMs: Long? = null,
    /** Calendar day constant; null from an older peer keeps the local value on merge. */
    val weekStart: Int? = null
) {
    fun toPublicUser(): User = User(
        id = id,
        name = name,
        avatarColor = avatarColor,
        preferredMusicProvider = preferredMusicProvider,
        themeMode = themeMode,
        accentColor = accentColor,
        weightUnit = weightUnit,
        createdAt = createdAt,
        updatedAt = updatedAt,
        weekStart = weekStart
    )
}

/** The catalog part 3 columns as stored; null = no value yet (see [com.swonal.kiosk.model.ExerciseFields]). */
data class StoredExerciseFields(
    val muscleGroups: List<String>?,
    val place: String?,
    val sides: String?,
    val tracking: String?
) {
    val allUnset: Boolean get() = muscleGroups == null && place == null && sides == null && tracking == null
    val anyUnset: Boolean get() = muscleGroups == null || place == null || sides == null || tracking == null
}

@Serializable
data class StoredExerciseSyncRecord(
    val id: String,
    val name: String,
    val muscleGroup: String,
    val accessory: String = "HANDLES",
    val recommendedHeight: Int = 4,
    val recommendedRotation: Int = 2,
    val recommendedAngle: Int = 1,
    val unilateral: Boolean = false,
    val notes: String? = null,
    val mediaUrl: String? = null,
    val updatedAtMs: Long = 0L,
    val deletedAtMs: Long? = null,
    // null = field absent in incoming JSON (older server): pull keeps local sets for existing rows.
    // Rows read from the DB always carry lists, so pushes always send all three (even []).
    val allowedHeights: List<Int>? = null,
    val allowedRotations: List<Int>? = null,
    val allowedAngles: List<Int>? = null,
    // Built-in catalog bookkeeping; null = absent (older peer) or none. Pull keeps the stored key
    // (fill-only); rev and hash travel with a winning write of the same key.
    val catalogKey: String? = null,
    val catalogRev: Int? = null,
    /** managedHash of the content the catalog last wrote to this row. */
    val catalogHash: String? = null,
    // Catalog part 3 fields, as stored: null = no value yet (absent from an older peer, or unset here).
    // Pull: null or invalid keeps the stored value; a new row stays unset.
    val muscleGroups: List<String>? = null,
    val place: String? = null,
    val sides: String? = null,
    val tracking: String? = null
) {
    fun toPublicExercise(): Exercise = Exercise(
        id = id,
        name = name,
        muscleGroup = muscleGroup,
        accessory = accessory,
        recommendedHeight = recommendedHeight,
        recommendedRotation = recommendedRotation,
        recommendedAngle = recommendedAngle,
        unilateral = unilateral,
        notes = notes,
        mediaUrl = mediaUrl,
        allowedHeights = allowedHeights.orEmpty(),
        allowedRotations = allowedRotations.orEmpty(),
        allowedAngles = allowedAngles.orEmpty(),
        catalogKey = catalogKey,
        catalogRev = catalogRev,
        muscleGroups = ExerciseFields.effectiveMuscleGroups(muscleGroups, muscleGroup),
        place = ExerciseFields.placeOrNull(place) ?: ExerciseFields.PLACE_TONAL,
        sides = ExerciseFields.effectiveSides(sides, unilateral),
        tracking = ExerciseFields.trackingOrNull(tracking) ?: ExerciseFields.TRACKING_REPS
    )
}

@Serializable
data class StoredTemplateSyncRecord(
    val id: String,
    val userId: String,
    val name: String,
    val description: String? = null,
    val blocksJson: String = "[]",
    val scheduleDays: List<Int> = emptyList(),
    val createdAt: String = "",
    val updatedAt: String = "",
    val updatedAtMs: Long = 0L,
    val deletedAtMs: Long? = null,
    /**
     * When it was archived (hidden from the main list, not deleted); null = not archived. A peer
     * that predates archiving leaves the field out: it then reads as [ARCHIVED_UNKNOWN] and the
     * local value is kept (applyPulledSync), so a round trip through such a peer never drops it.
     * Records built from this database always carry the stored value, never [ARCHIVED_UNKNOWN].
     */
    val archivedAtMs: Long? = ARCHIVED_UNKNOWN
) {
    companion object {
        /** "The sender didn't say": the server also reads a negative value as absent. */
        const val ARCHIVED_UNKNOWN = -1L
    }
}

/**
 * A session's or set's deletedAtMs that the sender left out: keep the stored mark (an explicit null
 * is an Undo). Records built from this database always carry the stored value, never this.
 */
const val DELETION_MARK_UNKNOWN = -1L

/** True for a deletedAtMs the sender left out ([DELETION_MARK_UNKNOWN]; any negative reads so). */
internal fun Long?.isOmittedMark(): Boolean = this != null && this < 0

@Serializable
data class StoredSessionSyncRecord(
    val id: String,
    val userId: String,
    val templateId: String? = null,
    val startedAt: String = "",
    val completedAt: String? = null,
    val totalVolume: Double = 0.0,
    val updatedAtMs: Long = 0L,
    /**
     * When the workout was deleted (null = live). Authoritative only when [revisionMs] is present.
     * Left out of the JSON it reads as [DELETION_MARK_UNKNOWN]: the stored mark is kept.
     */
    val deletedAtMs: Long? = DELETION_MARK_UNKNOWN,
    /**
     * The row's revision for history edits (PR 14b): the kiosk's `updated_at_ms`, or the server's
     * stored one. Present only from an edit-aware peer; null/missing = an older peer, whose row
     * never changes an existing one's deletion mark (a missing field keeps the local value).
     */
    val revisionMs: Long? = null,
    val heartRateSummaryJson: String? = null
)

@Serializable
data class StoredSetLogSyncRecord(
    val id: String,
    val sessionId: String,
    val exerciseId: String,
    val setNumber: Int = 1,
    val mode: String = "standard",
    val modifierPct: Int = 0,
    val weightLb: Double = 0.0,
    val repsCompleted: Int = 0,
    val volumeLb: Double = 0.0,
    val rpe: Double? = null,
    /** The routine's plan ([com.swonal.kiosk.model.SetPlan]); absent from older peers = null. */
    val targetReps: Int? = null,
    val targetWeightLb: Double? = null,
    val blockIndex: Int? = null,
    val stepIndex: Int? = null,
    val timestamp: String = "",
    val updatedAtMs: Long = 0L,
    /** The set's own lifter (partner mode). Null/missing = older peer: use the session owner. */
    val userId: String? = null,
    /** When the set was deleted (null = live; omitted = keep, as in [StoredSessionSyncRecord.deletedAtMs]). */
    val deletedAtMs: Long? = DELETION_MARK_UNKNOWN,
    /**
     * The row's revision for history edits (PR 14b), as in [StoredSessionSyncRecord.revisionMs]: an
     * existing set takes the weight, reps, volume and mark of a row whose revision is newer.
     */
    val revisionMs: Long? = null
)

@Serializable
data class StoredPrSyncRecord(
    val id: String,
    val userId: String,
    val exerciseId: String,
    val oneRepMaxEst: Double = 0.0,
    val maxWeightLb: Double = 0.0,
    val updatedAt: String = "",
    val updatedAtMs: Long = 0L
)

@Serializable
data class StoredFriendRecord(
    val id: String,
    val userId: String,
    val npub: String,
    val pubkeyHex: String,
    val displayName: String,
    val avatarUrl: String? = null,
    val relaysJson: String? = null,
    val lastSeenAt: String? = null,
    val createdAt: String = "",
    val updatedAt: String = "",
    val updatedAtMs: Long = 0L,
    val deletedAtMs: Long? = null
)

data class StoredNostrCredentials(
    val userId: String,
    val userName: String,
    val privKeyHex: String?,
    val pubKeyHex: String?,
    val npub: String?,
    val relays: List<String>,
    val shareWorkouts: Boolean
)

data class StoredMusicIntegration(
    val id: String,
    val userId: String,
    val provider: String,
    val accessToken: String?,
    val refreshToken: String?,
    val tokenExpiry: Int?,
    val preferredDeviceId: String?,
    val metadataJson: String?,
    val createdAt: String,
    val updatedAt: String
)

@Serializable
data class StoredFriendActivityRecord(
    val id: String,
    val friendPubkeyHex: String,
    val friendDisplayName: String? = null,
    val eventId: String,
    val kind: Int,
    val createdAt: String,
    val contentJson: String,
    val receivedAt: String
)

@Serializable
data class SyncPushRequest(
    val deviceId: String = "tonal-kiosk",
    val pushedAtMs: Long = 0L,
    val users: List<StoredUserSyncRecord> = emptyList(),
    val exercises: List<StoredExerciseSyncRecord> = emptyList(),
    val templates: List<StoredTemplateSyncRecord> = emptyList(),
    val sessions: List<StoredSessionSyncRecord> = emptyList(),
    val setLogs: List<StoredSetLogSyncRecord> = emptyList(),
    val personalRecords: List<StoredPrSyncRecord> = emptyList(),
    val friends: List<StoredFriendRecord> = emptyList(),
    /**
     * Unchanged profiles of lifters the pushed sets record. The server only creates one it doesn't
     * have (so it can store the lifter); it never merges these over an existing profile. Older
     * servers ignore the field.
     */
    val lifterProfiles: List<StoredUserSyncRecord> = emptyList()
)

@Serializable
data class SyncPushResponse(
    val ok: Boolean = true,
    val syncProtocolVersion: Int? = null,
    val serverTimeMs: Long = 0L,
    val exerciseIdRemap: Map<String, String> = emptyMap(),
    val acceptedCounts: Map<String, Int> = emptyMap(),
    /** The server stores history edits and deletion marks (PR 14b); an older server omits it. */
    val historyEditSync: Boolean = false,
    /** Null = legacy response without per-routine acknowledgement; empty = none rejected. */
    val rejectedTemplates: List<RejectedTemplate>? = null
)

@Serializable
data class RejectedTemplate(
    val id: String,
    val name: String? = null,
    /** Exercise IDs this Home Server could not resolve in the routine. */
    val unknownExerciseIds: List<String> = emptyList()
)

@Serializable
data class SyncPullResponse(
    val syncProtocolVersion: Int? = null,
    val serverTimeMs: Long = 0L,
    val users: List<StoredUserSyncRecord> = emptyList(),
    val exercises: List<StoredExerciseSyncRecord> = emptyList(),
    val templates: List<StoredTemplateSyncRecord> = emptyList(),
    val sessions: List<StoredSessionSyncRecord> = emptyList(),
    val setLogs: List<StoredSetLogSyncRecord> = emptyList(),
    val personalRecords: List<StoredPrSyncRecord> = emptyList(),
    val friends: List<StoredFriendRecord> = emptyList(),
    val pendingQueuedWorkout: QueuedWorkoutPayload? = null
)

@Serializable
data class RestoreBundleDto(
    val version: Int = 1,
    val exportedAt: String = "",
    val users: List<StoredUserSyncRecord> = emptyList(),
    val exercises: List<StoredExerciseSyncRecord> = emptyList(),
    val templates: List<StoredTemplateSyncRecord> = emptyList(),
    val sessions: List<StoredSessionSyncRecord> = emptyList(),
    val setLogs: List<StoredSetLogSyncRecord> = emptyList(),
    val personalRecords: List<StoredPrSyncRecord> = emptyList(),
    val friends: List<StoredFriendRecord> = emptyList()
)
