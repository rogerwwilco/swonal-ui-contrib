package com.swonal.kiosk.engine

import com.swonal.kiosk.db.BuiltInExerciseCatalog
import com.swonal.kiosk.db.CatalogReconcileReport
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.AppStateResponse
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.AuthStatus
import com.swonal.kiosk.model.AutoCompleteSetTimer
import com.swonal.kiosk.model.RestTimerPrefs
import com.swonal.kiosk.model.RestTimerSettings
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.OverloadSuggestion
import com.swonal.kiosk.model.PartnerRotation
import com.swonal.kiosk.model.PersonalRecord
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.SetLogResponse
import com.swonal.kiosk.model.SetPlan
import com.swonal.kiosk.model.SharedSessionState
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.UnknownExerciseException
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.heartrate.HeartRateSummary
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.ArchivedFilter
import com.swonal.kiosk.model.RoutineSort
import com.swonal.kiosk.util.CryptoCompat
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.round

/**
 * Primary offline-first domain engine backed directly by [SwonalDatabase].
 * All workout sessions, sets, PRs, overload calculations, partner rotations,
 * rest timers, exports, and passcode locks run locally in <2ms without an external server.
 */
class LocalWorkoutEngine(
    val db: SwonalDatabase,
    private val daemonSetWeight: (weightLb: Double, profile: String, modifierPct: Int) -> Unit = { _, _, _ -> },
    private val daemonResetReps: () -> Unit = {},
    private val onSessionEvent: (eventType: String, payload: JsonObject) -> Unit = { _, _ -> },
    /** Called after a session is completed; [wasActive] says whether it was the active workout. */
    private val onSessionCompletedHook: (session: WorkoutSession, wasActive: Boolean) -> Unit = { _, _ -> },
    /**
     * Called when completing a missing or deleted session drops it as the active workout. That is no
     * completion (no event or hook), but the workout's current set ends with it.
     */
    private val onActiveSessionDropped: (sessionId: String) -> Unit = {},
    /**
     * A Work-In partner's weight inside a log, for the lifter it rotated to ([userId]), passed in
     * rather than read back: another switch can land while their weight is looked up. When set,
     * it is called instead of [daemonSetWeight] for that weight. [stillValid] is the log's own
     * check that the logged set is still the one shown ([logSet]'s `partnerWeightStillValid`),
     * for the callee to check together with its send.
     */
    private val daemonSetLifterWeight: ((userId: String, weightLb: Double, profile: String, modifierPct: Int, stillValid: () -> Boolean) -> Unit)? = null,
    /** The clock [queueTemplate] stamps queuedAt from; tests fix it. */
    private val queuedAtClockMs: () -> Long = { System.currentTimeMillis() },
    /** Optional supplier returning (userId, HeartRateSummary) for a completing session. */
    private val heartRateForSession: (String) -> Pair<String, HeartRateSummary>? = { null }
) {
    private val stateLock = Any()
    /**
     * Counts every [setRestTimer] (start, skip, run out). A skip of a timer [takeActiveSessionIf]
     * already cleared writes null over null, so only this tells [restoreActiveSession] the lifter
     * touched the timer meanwhile. Guarded by [stateLock].
     */
    private var restTimerEdits = 0L

    /**
     * Orders the saves of the active lifter: see [persistCurrentActiveUser]. A workout start that
     * switches the lifter saves it under this too (activateSessionIfLive). Taken before the DB lock.
     */
    private val activeUserPersistMutex = Mutex()

    /** Runs [block] ordered with every save of the active lifter ([persistCurrentActiveUser]). */
    internal suspend fun <T> withActiveUserSaveOrder(block: suspend () -> T): T =
        activeUserPersistMutex.withLock { block() }

    /** Serializes active-workout changes with History edits (engine/HistoryEditing.kt). */
    internal val activeWorkoutGuard = ActiveWorkoutGuard()

    @Volatile
    private var sessionState = SharedSessionState()
    // Stopping and re-enabling even the same roster revokes the old pair's pending loads.
    private var pairRevision = 0L
    internal fun workInRevision(): Long? = synchronized(stateLock) {
        pairRevision.takeIf { sessionState.partnerModeEnabled }
    }

    // Under stateLock, the removed lifter whose replacement was selected without a handoff.
    private var fallbackFromUserId: String? = null

    private val _sessionStateFlow = MutableStateFlow(SharedSessionState())
    val sessionStateFlow: StateFlow<SharedSessionState> = _sessionStateFlow.asStateFlow()

    private data class LoginAttemptState(var failures: Int = 0, var lockedUntilMs: Long = 0L)
    private val loginAttempts = ConcurrentHashMap<String, LoginAttemptState>()

    /**
     * Runs at every start: reconciles the built-in exercises with [catalog] (packages/catalog), then
     * seeds demo data from [seedJson] into an empty install. Returns the reconcile report.
     */
    suspend fun initialize(
        seedJson: String,
        includeDemoUsersAndRoutines: Boolean = true,
        catalog: BuiltInExerciseCatalog? = null,
        /** Server sync configured: catalog writes are queued for the push. */
        catalogInsertsDirty: Boolean = false
    ): CatalogReconcileReport? {
        val report = db.seedIfEmpty(seedJson, includeDemoUsersAndRoutines, catalog, catalogInsertsDirty)
        val users = db.listUsers()
        val firstUserId = users.firstOrNull()?.id.orEmpty()
        val partnerIds = users.take(2).map { it.id }
        val savedActiveUser = db.getSetting(SETTING_ACTIVE_USER_ID)
            ?.takeIf { uid -> users.any { it.id == uid } }
            ?: firstUserId
        updateSessionState {
            copy(
                activeUserId = savedActiveUser,
                partnerUserIds = if (partnerUserIds.isNotEmpty()) partnerUserIds else listOfNotNull(savedActiveUser.takeIf { it.isNotBlank() })
            )
        }
        return report
    }

    fun getSessionState(): SharedSessionState = synchronized(stateLock) { sessionState }

    /** Tests only: runs after [createSession] inserts its workout, before it activates it. */
    @Volatile
    internal var afterSessionCreatedForTest: (suspend (sessionId: String) -> Unit)? = null

    /**
     * Runs [block] with the session state while holding the lock every change to it takes (session
     * activation included), so whatever [block] does with that state lands before any later change.
     * [block] must not suspend, block or take another lock (but this one again, or the holds' lock
     * of [ActiveWorkoutGuard.hold], which comes after it); a caller may hold the repository's
     * telemetryLock (order: telemetryLock, then this lock).
     */
    fun <T> withSessionStateLocked(block: (SharedSessionState) -> T): T = synchronized(stateLock) { block(sessionState) }

    /** Tests only: runs between a session-state change and its publication. */
    @Volatile
    internal var beforeSessionStatePublishForTest: (() -> Unit)? = null

    /** Tests only: runs in a local log after the set is saved, before the Work-In rotation is decided. */
    @Volatile
    internal var beforeWorkInRotationForTest: (suspend () -> Unit)? = null

    /** Tests only: runs in a local Work-In log after the rotation, before the partner's weight is looked up. */
    @Volatile
    internal var beforeWorkInPartnerWeightForTest: (suspend () -> Unit)? = null

    /** Tests only: runs in [prepareSession] before the session is saved (e.g. to make it fail). */
    @Volatile
    internal var beforePrepareSessionForTest: (suspend () -> Unit)? = null

    /** Tests only: runs in [persistCurrentActiveUser] before the write (e.g. to make it fail). */
    @Volatile
    internal var beforePersistActiveUserForTest: (suspend () -> Unit)? = null

    private fun updateSessionState(transform: SharedSessionState.() -> SharedSessionState): SharedSessionState =
        // Published under the same lock as the change, so updates reach the flow in the order they
        // were made: a slow update can't publish its older state over a newer one (e.g. an old
        // session's completion over a new routine's session). Setting a StateFlow never blocks.
        synchronized(stateLock) {
            val next = sessionState.transform()
            if (next.partnerModeEnabled != sessionState.partnerModeEnabled || next.partnerUserIds != sessionState.partnerUserIds) {
                pairRevision++
            }
            sessionState = next
            beforeSessionStatePublishForTest?.invoke()
            _sessionStateFlow.value = sessionState
            sessionState
        }

    suspend fun getAppState(daemonConnected: Boolean): AppStateResponse {
        val beforeRead = getSessionState()
        val users = db.listUsers()
        val liveIds = users.mapTo(mutableSetOf()) { it.id }
        val missingPartners = beforeRead.partnerUserIds.filterNot(liveIds::contains)
        val state = if (missingPartners.isEmpty() && beforeRead.activeUserId in liveIds) {
            getSessionState()
        } else {
            updateSessionState {
                // A sync pull can remove profiles without calling deleteUser. Reconcile the roster
                // before selecting a fallback, even if the active lifter survived the pull.
                val roster = if (partnerUserIds.any { it in missingPartners }) {
                    copy(partnerModeEnabled = false, partnerUserIds = emptyList(), activePartnerIndex = 0)
                } else this
                if (activeUserId == beforeRead.activeUserId && activeUserId !in liveIds) {
                    roster.withActiveUser(users.firstOrNull()?.id.orEmpty(), fallback = true)
                } else roster
            }
        }
        val exercises = db.listExercises()
        val templates = db.listTemplates()
        return AppStateResponse(
            sessionState = state,
            daemonConnected = daemonConnected,
            users = users,
            exercises = exercises,
            templates = templates
        )
    }

    // --- Session Coordination ---

    suspend fun setActiveUser(userId: String): SharedSessionState {
        val user = findUser(userId) ?: return getSessionState()
        val state = activateUser(user)
        persistCurrentActiveUser()
        return state
    }

    /** The lifter [userId], or null if there is none: looked up before [activateUser]. */
    suspend fun findUser(userId: String): User? = db.getUserById(userId)

    /**
     * Makes [user] the active lifter, as [setActiveUser] does, without saving it for the next
     * launch: call [persistCurrentActiveUser] after it, outside the caller's lock. Doesn't
     * suspend, so it can run under a caller's lock.
     */
    fun activateUser(user: User): SharedSessionState =
        updateSessionState {
            withActiveUser(user.id)
        }

    /**
     * Saves the engine's current active lifter (not one a caller captured) for the next launch.
     * Every change of the active lifter is followed by this; the read and the write happen together
     * under [activeUserPersistMutex], so the last save to finish follows the last change and the
     * saved lifter ends up matching the engine whatever order concurrent saves finish in (a remote
     * start racing another one, or a lifter switch). Takes stateLock only for the read: never call
     * it under telemetryLock. Never throws for a failed write (only cancellation): every caller runs
     * it after the lifter change is already published, and only the lifter restored at the next
     * launch is lost, so the rest of that change (a switch's handover, a Work-In log's partner
     * weight and rep reset) must still run. The next lifter change saves again.
     */
    suspend fun persistCurrentActiveUser() = activeUserPersistMutex.withLock {
        try {
            beforePersistActiveUserForTest?.invoke()
            val id = getSessionState().activeUserId
            if (id.isNotBlank()) db.setSetting(SETTING_ACTIVE_USER_ID, id)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            runCatching { android.util.Log.w("LocalWorkoutEngine", "Active lifter not saved: ${t.message}", t) }
        }
    }

    private fun SharedSessionState.withActiveUser(userId: String, fallback: Boolean = false): SharedSessionState {
        fallbackFromUserId = if (fallback) activeUserId else null
        val index = partnerUserIds.indexOf(userId)
        return copy(
            activeUserId = userId,
            activePartnerIndex = index.coerceAtLeast(0),
            partnerModeEnabled = partnerModeEnabled && index >= 0
        )
    }

    /**
     * Makes [sessionId] the active workout and, if given, [userId] the active lifter, in one state
     * change under the guard: no one sees the lifter switched without the workout. The caller has
     * already saved [userId] as the active lifter (see activateSessionIfLive).
     */
    internal fun activateWorkout(sessionId: String?, exerciseId: String?, userId: String?): SharedSessionState =
        activeWorkoutGuard.activating {
            updateSessionState {
                val s = if (userId != null) withActiveUser(userId) else this
                s.copy(activeSessionId = sessionId, activeExerciseId = exerciseId ?: s.activeExerciseId)
            }
        }

    fun setPartnerMode(
        enabled: Boolean,
        partnerUserIds: List<String>? = null,
        displayedLifterId: String? = null,
        expectedState: SharedSessionState? = null
    ): SharedSessionState {
        return updateSessionState {
            if (expectedState != null && this !== expectedState) return@updateSessionState this
            val ids = if (!partnerUserIds.isNullOrEmpty()) partnerUserIds else this.partnerUserIds
            val lifterId = displayedLifterId ?: activeUserId
            if (enabled || lifterId != activeUserId) fallbackFromUserId = null
            copy(
                activeUserId = lifterId,
                partnerModeEnabled = enabled && ids.size >= 2,
                partnerUserIds = ids,
                activePartnerIndex = ids.indexOf(lifterId).coerceAtLeast(0)
            )
        }
    }

    /** Mirror the confirmed participants while keeping the local workout, exercise and timer. */
    fun applyServerWorkIn(state: SharedSessionState): SharedSessionState = updateSessionState {
        if (state.partnerModeEnabled || state.activeUserId != activeUserId) fallbackFromUserId = null
        copy(
            activeUserId = state.activeUserId.ifBlank { activeUserId },
            partnerModeEnabled = state.partnerModeEnabled,
            partnerUserIds = state.partnerUserIds,
            activePartnerIndex = state.activePartnerIndex
        )
    }

    fun setRestTimer(endsAtMs: Long?): SharedSessionState {
        return updateSessionState {
            restTimerEdits++
            copy(restTimerEndsAt = endsAtMs)
        }
    }

    fun startRestTimerSeconds(seconds: Int): SharedSessionState {
        val clamped = seconds.coerceIn(0, 3600)
        return setRestTimer(if (clamped > 0) System.currentTimeMillis() + clamped * 1000L else null)
    }

    fun setActiveSession(sessionId: String?, exerciseId: String? = null): SharedSessionState {
        // Never between a History edit's in-progress check and its write.
        return activeWorkoutGuard.activating {
            updateSessionState {
                copy(
                    activeSessionId = sessionId,
                    activeExerciseId = exerciseId ?: this.activeExerciseId
                )
            }
        }
    }

    fun queueWorkout(payload: QueuedWorkoutPayload): SharedSessionState {
        return updateSessionState { copy(queuedWorkout = payload) }
    }

    fun clearQueuedWorkout(): SharedSessionState {
        return updateSessionState { copy(queuedWorkout = null) }
    }

    /**
     * Clears the queued workout only if it is [started] (or none is queued), in one step under the
     * state lock: a workout queued since [started] was read is newer, and stays. True unless another
     * workout is queued.
     */
    fun clearQueuedWorkoutIf(started: QueuedWorkoutPayload): Boolean {
        var kept = false
        updateSessionState {
            val q = queuedWorkout
            if (q == null || q == started) copy(queuedWorkout = null) else { kept = true; this }
        }
        return !kept
    }

    // --- Users CRUD ---

    suspend fun listUsers(): List<User> = db.listUsers()

    suspend fun createUser(
        name: String,
        avatarColor: String = "#3B82F6",
        accentColor: String = "#00F0FF",
        themeMode: String = "dark",
        weightUnit: String = "LB",
        preferredMusicProvider: String = "spotify",
        /** A java.util.Calendar day; null = none stored (each device shows its region's), as on the server. */
        weekStart: Int? = null
    ): User {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 40) { "Name must be 1..40 characters" }
        val user = db.createUser(trimmed, avatarColor, accentColor, themeMode, weightUnit, preferredMusicProvider, weekStart)
        val users = db.listUsers()
        if (users.size >= 2) {
            updateSessionState {
                if (partnerUserIds.size < 2) copy(partnerUserIds = users.take(2).map { it.id }) else this
            }
        }
        return user
    }

    suspend fun updateUser(
        userId: String,
        name: String? = null,
        avatarColor: String? = null,
        accentColor: String? = null,
        themeMode: String? = null,
        weightUnit: String? = null,
        preferredMusicProvider: String? = null,
        weekStart: Int? = null
    ): User? {
        require(weekStart == null || weekStart in java.util.Calendar.SUNDAY..java.util.Calendar.SATURDAY) { "Invalid week start" }
        return db.updateUser(userId, name?.trim()?.takeIf { it.isNotEmpty() }, avatarColor, accentColor, themeMode, weightUnit, preferredMusicProvider, weekStart)
    }

    suspend fun deleteUser(userId: String): Boolean {
        val deleted = db.deleteUser(userId)
        if (!deleted) return false
        updateSessionState {
            if (userId in partnerUserIds) {
                copy(partnerModeEnabled = false, partnerUserIds = partnerUserIds - userId, activePartnerIndex = 0)
            } else this
        }
        if (getSessionState().activeUserId == userId) {
            val next = db.listUsers().firstOrNull()
            if (next != null) {
                updateSessionState { if (activeUserId == userId) withActiveUser(next.id, fallback = true) else this }
                persistCurrentActiveUser()
            }
        }
        return deleted
    }

    suspend fun getDemoPip(userId: String): Boolean = db.getDemoPip(userId)
    suspend fun setDemoPip(userId: String, enabled: Boolean): Boolean = db.setDemoPip(userId, enabled)

    /** Per-profile "Auto-Complete Set" timer in seconds (0 = Off, the default). Device-local setting. */
    suspend fun getAutoCompleteTimerSec(userId: String): Int {
        val raw = db.getSetting(SETTING_AUTO_COMPLETE_TIMER_PREFIX + userId)
        return AutoCompleteSetTimer.normalizeSeconds(raw?.trim()?.toIntOrNull() ?: 0)
    }

    suspend fun setAutoCompleteTimerSec(userId: String, seconds: Int): Int {
        val normalized = AutoCompleteSetTimer.normalizeSeconds(seconds)
        db.setSetting(SETTING_AUTO_COMPLETE_TIMER_PREFIX + userId, normalized.toString())
        return normalized
    }

    /** Per-profile rest-timer preferences (On with a 60 s default when never set). Device-local setting. */
    suspend fun getRestTimerPrefs(userId: String): RestTimerPrefs = RestTimerPrefs(
        enabled = RestTimerSettings.parseEnabled(db.getSetting(SETTING_REST_TIMER_ENABLED_PREFIX + userId)),
        defaultSec = RestTimerSettings.parseDefaultSec(db.getSetting(SETTING_DEFAULT_REST_SEC_PREFIX + userId))
    )

    /**
     * Saves [userId]'s Rest Timer On / Off only: their Default Rest is left as stored. Each setting
     * is saved on its own, so changing one never writes the other from a value shown before it
     * was read (or after a read failed).
     */
    suspend fun setRestTimerEnabled(userId: String, enabled: Boolean): Boolean {
        db.setSetting(SETTING_REST_TIMER_ENABLED_PREFIX + userId, if (enabled) "1" else "0")
        return enabled
    }

    /** Saves [userId]'s Default Rest only (clamped to 0–600 s) and returns what was stored. */
    suspend fun setDefaultRestSec(userId: String, seconds: Int): Int {
        val normalized = RestTimerSettings.normalizeSeconds(seconds)
        db.setSetting(SETTING_DEFAULT_REST_SEC_PREFIX + userId, normalized.toString())
        return normalized
    }

    /** The lifter's default attachment (HANDLES / BAR / ROPE), or null to use each exercise's own. */
    suspend fun getPreferredAccessory(userId: String): String? =
        Accessories.normalize(db.getSetting(preferredAccessoryKey(userId)))

    /** Saves the lifter's default attachment; null or an unknown value clears it. */
    suspend fun setPreferredAccessory(userId: String, accessory: String?): String? {
        val clean = Accessories.normalize(accessory)
        if (clean == null) db.deleteSetting(preferredAccessoryKey(userId))
        else db.setSetting(preferredAccessoryKey(userId), clean)
        return clean
    }

    private fun preferredAccessoryKey(userId: String) = "$SETTING_PREFERRED_ACCESSORY_PREFIX$userId"

    // --- Exercises CRUD ---

    suspend fun listExercises(
        muscleGroup: String? = null,
        accessory: String? = null,
        unilateral: Boolean? = null,
        searchQuery: String? = null
    ): List<Exercise> = db.listExercises(muscleGroup, accessory, unilateral, searchQuery)

    suspend fun createExercise(
        name: String,
        muscleGroup: String,
        accessory: String = "HANDLES",
        recommendedHeight: Int = 4,
        recommendedRotation: Int = 2,
        recommendedAngle: Int = 1,
        unilateral: Boolean = false,
        notes: String? = null,
        mediaUrl: String? = null,
        allowedHeights: List<Int> = emptyList(),
        allowedRotations: List<Int> = emptyList(),
        allowedAngles: List<Int> = emptyList(),
        muscleGroups: List<String>? = null,
        place: String? = null,
        sides: String? = null,
        tracking: String? = null
    ): Exercise {
        val cleanMedia = sanitizeMediaUrl(mediaUrl)
        return db.createExercise(
            name = name.trim(),
            muscleGroup = muscleGroup.trim(),
            accessory = accessory.uppercase(Locale.US),
            recommendedHeight = recommendedHeight.coerceIn(ArmPositionSets.HEIGHT_RANGE),
            recommendedRotation = recommendedRotation.coerceIn(ArmPositionSets.ROTATION_RANGE),
            recommendedAngle = recommendedAngle.coerceIn(ArmPositionSets.ANGLE_RANGE),
            unilateral = unilateral,
            notes = sanitizeNotes(notes),
            mediaUrl = cleanMedia,
            allowedHeights = allowedHeights,
            allowedRotations = allowedRotations,
            allowedAngles = allowedAngles,
            muscleGroups = muscleGroups,
            place = place,
            sides = sides,
            tracking = tracking
        )
    }

    suspend fun updateExercise(
        exerciseId: String,
        name: String? = null,
        muscleGroup: String? = null,
        accessory: String? = null,
        recommendedHeight: Int? = null,
        recommendedRotation: Int? = null,
        recommendedAngle: Int? = null,
        unilateral: Boolean? = null,
        notes: String? = null,
        /** True when the caller sent notes: then null or blank clears them (otherwise null keeps them). */
        updateNotes: Boolean = false,
        mediaUrl: String? = null,
        updateMediaUrl: Boolean = false,
        allowedHeights: List<Int>? = null,
        allowedRotations: List<Int>? = null,
        allowedAngles: List<Int>? = null,
        muscleGroups: List<String>? = null,
        place: String? = null,
        sides: String? = null,
        tracking: String? = null
    ): Exercise? {
        val cleanMedia = if (updateMediaUrl) sanitizeMediaUrl(mediaUrl) else mediaUrl?.let { sanitizeMediaUrl(it) }
        return db.updateExercise(
            exerciseId = exerciseId,
            updateNotes = updateNotes,
            name = name?.trim(),
            muscleGroup = muscleGroup?.trim(),
            accessory = accessory?.uppercase(Locale.US),
            recommendedHeight = recommendedHeight?.coerceIn(ArmPositionSets.HEIGHT_RANGE),
            recommendedRotation = recommendedRotation?.coerceIn(ArmPositionSets.ROTATION_RANGE),
            recommendedAngle = recommendedAngle?.coerceIn(ArmPositionSets.ANGLE_RANGE),
            unilateral = unilateral,
            notes = sanitizeNotes(notes),
            mediaUrl = cleanMedia,
            updateMediaUrl = updateMediaUrl,
            allowedHeights = allowedHeights,
            allowedRotations = allowedRotations,
            allowedAngles = allowedAngles,
            muscleGroups = muscleGroups,
            place = place,
            sides = sides,
            tracking = tracking
        )
    }

    suspend fun deleteExercise(exerciseId: String): Result<Unit> =
        db.deleteExerciseIfUnused(exerciseId, queuedWorkout = { getSessionState().queuedWorkout })

    // --- Templates CRUD & Queue ---

    suspend fun listTemplates(
        userId: String? = null,
        archived: ArchivedFilter = ArchivedFilter.INCLUDE,
        sort: RoutineSort = RoutineSort.NEWEST
    ): List<WorkoutTemplate> = db.listTemplates(userId, archived, sort)

    /** Archive (hide from the main list, keep history) or restore a routine. Null = not found. */
    suspend fun setTemplateArchived(templateId: String, archived: Boolean): WorkoutTemplate? =
        db.setTemplateArchived(templateId, archived)

    /**
     * Copies a routine to a lifter, or duplicates it for its own lifter ([SwonalDatabase.copyTemplate]).
     * Steps are stored as they are: not through [createTemplate], whose unit normalization would rescale
     * a kg lifter's copy. Null = the routine or the lifter doesn't exist or was deleted; throws as
     * [SwonalDatabase.copyTemplate] does for a routine without steps or with missing exercises.
     */
    suspend fun copyTemplate(templateId: String, targetUserId: String): WorkoutTemplate? =
        db.copyTemplate(templateId, targetUserId)

    suspend fun createTemplate(
        userId: String,
        name: String,
        description: String?,
        blocks: List<WorkoutBlock>,
        unit: String? = null,
        scheduleDays: List<Int> = emptyList()
    ): WorkoutTemplate {
        require(blocks.isNotEmpty()) { "Workout routine must have at least one block" }
        val user = db.getUserById(userId) ?: throw IllegalArgumentException("User not found: $userId")
        val effectiveUnit = unit ?: user.weightUnit
        val normalizedBlocks = normalizeBlocksToCanonicalLb(blocks, effectiveUnit)
        // Rejects missing/deleted exercises (IllegalArgumentException -> HTTP 400 in the embedded
        // API). Without this the kiosk later ran another exercise and logged sets/PRs against it.
        return db.createTemplate(
            userId, name.trim(), description?.trim(), normalizedBlocks, scheduleDays,
            requireKnownExercises = true
        )
    }

    suspend fun updateTemplate(
        templateId: String,
        name: String? = null,
        description: String? = null,
        blocks: List<WorkoutBlock>? = null,
        unit: String? = null,
        scheduleDays: List<Int>? = null
    ): WorkoutTemplate? {
        val existing = db.getTemplateById(templateId) ?: return null
        val owner = db.getUserById(existing.userId)
        val effectiveUnit = unit ?: owner?.weightUnit ?: "LB"
        val normalizedBlocks = blocks?.let {
            require(it.isNotEmpty()) { "Workout routine must have at least one block" }
            normalizeBlocksToCanonicalLb(it, effectiveUnit)
        }
        return db.updateTemplate(
            templateId, name?.trim(), description?.trim(), normalizedBlocks, scheduleDays,
            requireKnownExercises = true
        )
    }

    suspend fun deleteTemplate(templateId: String): Boolean = db.deleteTemplate(templateId)

    private val queuedAtLock = Any()
    /** The last queuedAt [nextQueuedAt] issued, in ms. Guarded by [queuedAtLock]. */
    private var lastQueuedAtMs = 0L

    /**
     * queuedAt is a queued workout's identity: [clearQueuedWorkoutIf] and the server's clear compare
     * it. Two of the same routine queued in the same millisecond would be equal payloads, so each
     * one issued is at least a millisecond after the last. Takes no other lock and does no I/O.
     */
    private fun nextQueuedAt(): String {
        val ms = synchronized(queuedAtLock) {
            val now = queuedAtClockMs()
            lastQueuedAtMs = if (now > lastQueuedAtMs) now else lastQueuedAtMs + 1
            lastQueuedAtMs
        }
        return IsoTime.formatUtc(ms)
    }

    suspend fun queueTemplate(templateId: String, userIdOverride: String? = null): QueuedWorkoutPayload? {
        val template = db.getTemplateById(templateId) ?: return null
        // The routine may predate validation, or one of its exercises was deleted since it was saved.
        // Refuse (UnknownExerciseException -> HTTP 400) before it reaches the Tonal, like the server.
        db.requireKnownExercises(template.blocks, UnknownExerciseException.QUEUE_PREFIX)
        val uid = userIdOverride?.takeIf { it.isNotBlank() } ?: template.userId
        val payload = QueuedWorkoutPayload(
            userId = uid,
            templateId = template.id,
            templateName = template.name,
            description = template.description,
            blocks = template.blocks,
            queuedAt = nextQueuedAt()
        )
        queueWorkout(payload)
        onSessionEvent(
            "workout_queued",
            buildJsonObject {
                put("userId", uid)
                put("templateId", template.id)
                put("templateName", template.name)
            }
        )
        return payload
    }

    // --- Sessions, Sets, PRs & Progressive Overload ---

    suspend fun listSessions(userId: String? = null, limit: Int = 25): List<WorkoutSession> =
        db.listSessions(userId, limit)

    suspend fun createSession(userId: String, templateId: String? = null): WorkoutSession {
        val sess = db.createSession(userId, templateId)
        afterSessionCreatedForTest?.invoke(sess.id)
        // Only if History hasn't deleted it meanwhile: a deleted workout is never made active. The
        // lifter switches in the same step, so a refused start leaves the lifter as it was too.
        if (!activateSessionIfLive(sess.id, userId = userId)) throw WorkoutDeletedException(sess.id)
        return sess
    }

    /** A session saved by [prepareSession], with its lifter (null if not found), not yet active. */
    class PreparedSession(val session: WorkoutSession, internal val user: User?)

    /**
     * [createSession] for a start checked once its session exists (another client's, or the
     * kiosk's own workout start): saves the session and loads its lifter, but makes neither
     * active, so a start refused at that check is never shown or broadcast. The session is saved
     * prepared (the `prepared` column) and not needing sync, so a sync push that runs before the
     * check never exports it, and it is left out of [listSessions] (History, GET /api/sessions,
     * the JSON and CSV exports) and the restore bundle. It stays prepared until marked, its first
     * set or finish, or dropped; one left by a run that stopped in between is resolved by the
     * startup sweep on the next app launch. [activatePreparedSession] makes them active;
     * [persistActiveUser] then marks the session for sync and saves the active lifter as the one
     * restored on the next launch. A refused start drops it with [discardPreparedSession].
     */
    suspend fun prepareSession(userId: String, templateId: String? = null): PreparedSession {
        beforePrepareSessionForTest?.invoke()
        return PreparedSession(db.createSession(userId, templateId, dirty = false), db.getUserById(userId))
    }

    /**
     * Makes [prepared]'s session and lifter active in one publish, as [createSession] does with
     * [setActiveUser] and [setActiveSession]. Doesn't save the lifter for the next launch: call
     * [persistActiveUser] after it, outside the caller's lock. Doesn't suspend, so it can run under
     * a caller's lock. Never between a History edit's in-progress check and its write.
     */
    fun activatePreparedSession(prepared: PreparedSession): SharedSessionState =
        activeWorkoutGuard.activating {
            updateSessionState {
                val user = prepared.user ?: return@updateSessionState copy(activeSessionId = prepared.session.id)
                withActiveUser(user.id).copy(activeSessionId = prepared.session.id)
            }
        }

    /**
     * After [prepared] was activated: marks its session for sync and clears its prepared state
     * ([prepareSession] saved it prepared and not needing sync), then saves the active lifter for the next launch, as [setActiveUser] does.
     * Writes the engine's current lifter ([persistCurrentActiveUser]), not [prepared]'s: a newer
     * start or switch may already have replaced it, and its save must not be undone by this one
     * finishing later. No lifter is saved for a start with no lifter. The lifter is saved even if
     * marking the session fails; either failure is then thrown (the session stays active either way).
     * A session whose mark failed stays prepared (hidden, not exported) until its first set or
     * finish admits it, or the startup sweep on the next app launch drops it if it is still empty
     * (or admits it if a set reached it). Later workout starts in the same run leave it alone.
     */
    suspend fun persistActiveUser(prepared: PreparedSession) {
        try {
            db.markSessionDirty(prepared.session.id)
        } finally {
            if (prepared.user != null) persistCurrentActiveUser()
        }
    }

    /**
     * Drops a session [prepareSession] saved whose start was refused (never activated): it was
     * never marked for sync, so no push exported it. No event.
     */
    suspend fun discardPreparedSession(sessionId: String) = db.discardPreparedSession(sessionId)

    /** Drops a session a workout start made but never used (no sets, not synced). No event. */
    suspend fun discardUnusedSession(sessionId: String) = db.discardUnusedSession(sessionId)

    /**
     * The lifter of a set logged to [sessionId] without one: the active lifter, only for the active
     * session and only while a live profile (Work In can rotate to a partner deleted since). Null
     * otherwise: the set then belongs to the session's owner (see [logSet]).
     */
    suspend fun omittedSetLifter(sessionId: String, state: SharedSessionState = getSessionState()): String? =
        state.activeUserId
            .takeIf { state.activeSessionId == sessionId && it.isNotBlank() }
            ?.takeIf { db.getUserById(it) != null }

    /**
     * [omittedSetLifter], or else the session's owner while a live profile: the lifter a set logged to
     * [sessionId] without one is saved for, resolved once so a caller can check and save that same
     * lifter. Null only if the session is missing or its owner's profile is deleted (the save then
     * applies its own rule).
     */
    suspend fun setLifterForOmitted(sessionId: String): String? =
        omittedSetLifter(sessionId)
            ?: db.getSessionOwnerId(sessionId)?.takeIf { db.getUserById(it) != null }

    /**
     * Saves a set. In partner "Work In" mode the lifter rotates to the next partner, with their
     * weight sent and the reps reset, all in here: the kiosk's own log follows that up. It rotates
     * only if the lifter who logged is still the active one, on the logged session (checked with
     * the rotation in one step under the state lock): a lifter picked while the set saved keeps
     * their turn, and then no weight is sent, no reps are reset and no rotation is returned.
     *
     * @param resetReps ends the held set (the rep count, the board's counter) for a local log that
     *   rotated or isn't Work-In; the caller can skip it if a newer set began meanwhile.
     * @param remote true for a set logged by another client (the embedded API): nothing changes
     *   here but the saved set and the rest timer. No lifter rotation, weight or rep reset: the
     *   repository decides what applies to the kiosk ([com.swonal.kiosk.net.SwonalRepository.logRemoteSet]).
     *   The rotation that is due is still returned, and only if the set was the active lifter's.
     * @param partnerWeightStillValid whether the set being logged is still the one shown (its
     *   exercise or routine step, session and load), passed to [daemonSetLifterWeight] to be checked
     *   with the Work-In partner's send: the lookup of that weight suspends, and an exercise or step
     *   change can apply meanwhile and send its own weight. Not used by [daemonSetWeight].
     * @param rememberedPartnerWeightLb set by the kiosk for a Free Lift set only: the next Work-In
     *   partner's remembered Free Lift weight on [exerciseId] (null: none), used for their weight
     *   before the PR-based target ([partnerTargetLb]). Null (the default) keeps the PR-based target,
     *   so Free Lift memory never reaches a routine step's partner.
     */
    suspend fun logSet(
        sessionId: String,
        userId: String? = null,
        exerciseId: String,
        setNumber: Int,
        mode: String = "standard",
        modifierPct: Int = 0,
        weightLb: Double,
        repsCompleted: Int,
        rpe: Double? = null,
        /**
         * The routine step's rest, or null for none (Free Lift, or a remote client that sent none):
         * then the lifter's Default Rest applies. Nothing starts while the lifter's rest timer is
         * Off ([RestTimerSettings.restAfterSet]).
         */
        restSeconds: Int? = null,
        remote: Boolean = false,
        resetReps: () -> Unit = daemonResetReps,
        partnerWeightStillValid: () -> Boolean = { true },
        rememberedPartnerWeightLb: (suspend (userId: String, exerciseId: String) -> Double?)? = null,
        /** The routine's plan for this set; [SetPlan.NONE] for a free lift. Bad values are stored as null. */
        plan: SetPlan = SetPlan.NONE
    ): SetLogResponse {
        val safeWeight = Units.clampWeightForDynamicMode(weightLb, mode, modifierPct)
        val safeReps = repsCompleted.coerceIn(0, 500)
        val volumeLb = round(safeWeight * safeReps * 10.0) / 10.0
        val oneRepMaxEst = Units.estimateEpley1Rm(safeWeight, safeReps)
        val (state, revision) = withSessionStateLocked { it to workInRevision() }
        // An explicit lifter must be a live profile (the session owner included), as on the server.
        // Without one, the active lifter applies only to the active session, and only while it is
        // a live profile (Work In can rotate to a partner deleted since); otherwise the set belongs
        // to the session's owner.
        val explicitUserId = userId?.takeIf { it.isNotBlank() }
        if (explicitUserId != null && db.getUserById(explicitUserId) == null) {
            throw IllegalArgumentException("Unknown userId for this set")
        }
        val lifterUserId = explicitUserId ?: omittedSetLifter(sessionId, state)
        // The set's lifter's rest-timer setting, read now and not after the insert: between the
        // insert and a local log's Work-In rotation and rep reset below nothing suspends (but a test
        // hook), so no other change can land in between. The insert saves the set for this same
        // lifter (the one named or active, else the session's owner). Unreadable: On with the 60 s
        // default, so the step's rest or today's 60 s Free Lift rest.
        val restPrefs = try {
            (lifterUserId ?: db.getSessionOwnerId(sessionId))?.let { getRestTimerPrefs(it) } ?: RestTimerPrefs()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            RestTimerPrefs()
        }

        val outcome = db.insertSetAndEvaluatePr(
            sessionId = sessionId,
            lifterUserId = lifterUserId,
            exerciseId = exerciseId,
            setNumber = setNumber.coerceAtLeast(1),
            mode = mode.lowercase(Locale.US),
            modifierPct = Units.effectiveModifierPct(mode, modifierPct),
            weightLb = safeWeight,
            repsCompleted = safeReps,
            volumeLb = volumeLb,
            rpe = rpe?.coerceIn(1.0, 10.0),
            oneRepMaxEst = oneRepMaxEst,
            plan = plan.sanitized()
        ) ?: throw IllegalArgumentException("Workout session not found: $sessionId")
        val effectiveUserId = outcome.setLog.userId

        // The logged lifter's rest-timer setting (read before the insert) decides: Off = none, Free
        // Lift = their default. Only the on-screen countdown; nothing here reaches the motor.
        val rest = RestTimerSettings.restAfterSet(restPrefs, restSeconds)
        if (rest > 0) {
            startRestTimerSeconds(rest)
        }

        // Partner "Work In" rotation matching server-app/apiRoutes.ts:514-553
        var rotation: PartnerRotation? = null
        val curState = getSessionState()
        if (remote) {
            // Due only after the active lifter's own set; another lifter's set rotates no one.
            if (curState.partnerModeEnabled && curState.partnerUserIds.size >= 2 && effectiveUserId == curState.activeUserId) {
                val nextUserId = curState.partnerUserIds[(curState.activePartnerIndex + 1) % curState.partnerUserIds.size]
                rotation = PartnerRotation(nextUserId, partnerTargetLb(nextUserId, exerciseId, safeWeight, mode, modifierPct, rememberedPartnerWeightLb))
            }
        } else {
            beforeWorkInRotationForTest?.invoke()
            // Read and rotated in one step under stateLock (nothing here suspends): only from the
            // lifter who logged, on the logged session. A lifter picked while the set saved (or
            // another session made active) stays, as on server-app.
            var keepCurrentReps = false
            var rotatedTo: String? = null
            updateSessionState {
                val workIn = partnerModeEnabled && partnerUserIds.size >= 2
                keepCurrentReps = workIn || (state.partnerModeEnabled && activeUserId != effectiveUserId &&
                    fallbackFromUserId != effectiveUserId)
                if (workIn && revision == pairRevision && activeUserId == effectiveUserId && activeSessionId == sessionId) {
                    val nextIdx = (activePartnerIndex + 1) % partnerUserIds.size
                    fallbackFromUserId = null
                    rotatedTo = partnerUserIds[nextIdx]
                    copy(activePartnerIndex = nextIdx, activeUserId = partnerUserIds[nextIdx])
                } else this
            }
            val nextUserId = rotatedTo
            if (nextUserId == null) {
                // Not Work-In: the set ends here. Work-In with another lifter picked meanwhile:
                // nothing changes, their set and weight are theirs.
                if (!keepCurrentReps) resetReps()
            } else {
                // Ends the logged set right after the rotation, before anything suspends.
                resetReps()
                persistCurrentActiveUser()

                beforeWorkInPartnerWeightForTest?.invoke()
                val partnerTargetLb = partnerTargetLb(nextUserId, exerciseId, safeWeight, mode, modifierPct, rememberedPartnerWeightLb)
                val setLifterWeight = daemonSetLifterWeight
                val stillValid = { workInRevision() == revision && partnerWeightStillValid() }
                if (setLifterWeight != null) setLifterWeight(nextUserId, partnerTargetLb, mode, modifierPct, stillValid)
                else if (stillValid()) daemonSetWeight(partnerTargetLb, mode, modifierPct)
                rotation = PartnerRotation(nextUserId, partnerTargetLb)
            }
        }

        onSessionEvent(
            "set_logged",
            buildJsonObject {
                put("userId", effectiveUserId)
                put("sessionId", sessionId)
                put("exerciseId", exerciseId)
                put("weightLb", safeWeight)
                put("repsCompleted", safeReps)
                put("volumeLb", volumeLb)
                put("newPr", outcome.newPr)
            }
        )

        return SetLogResponse(
            setLog = outcome.setLog,
            newPr = outcome.newPr,
            totalVolume = outcome.totalVolume,
            partnerRotation = rotation,
            firstTime = outcome.firstTime,
            previousBestWeightLb = outcome.previousBest?.weightLb,
            previousBestReps = outcome.previousBest?.reps
        )
    }

    /** Workouts being finished, no longer active, and their hold counts (see [holdSession]). Guarded by [stateLock]. */
    private val heldSessionIds = HashMap<String, Int>()

    /**
     * Held workouts whose completion has committed ([completeSession]): no longer in progress, though
     * a finish may still hold them. Each leaves with its last hold. Guarded by [stateLock].
     */
    private val completedHeldIds = HashSet<String>()

    /**
     * Marks [sessionId] as being finished, before it stops being active, until [releaseSession] or
     * until its completion commits, whichever is first: a pull treats it as in progress meanwhile, so
     * it never edits or deletes its sets (history sync). Holds count, so overlapping finishes of one
     * workout each release their own; the first completion to commit ends every hold's effect at once.
     */
    fun holdSession(sessionId: String) = synchronized(stateLock) {
        heldSessionIds[sessionId] = (heldSessionIds[sessionId] ?: 0) + 1
    }

    fun releaseSession(sessionId: String) = synchronized(stateLock) {
        val n = heldSessionIds[sessionId] ?: return@synchronized
        if (n > 1) {
            heldSessionIds[sessionId] = n - 1
        } else {
            heldSessionIds.remove(sessionId)
            completedHeldIds.remove(sessionId)
        }
    }

    /**
     * The active workout and every workout being finished and not yet completed: a pull never edits
     * or deletes them.
     */
    fun inProgressSessionIds(): Set<String> = synchronized(stateLock) {
        (heldSessionIds.keys - completedHeldIds).toMutableSet().apply { sessionState.activeSessionId?.let { add(it) } }
    }

    /**
     * A Work-In partner's weight: their remembered Free Lift weight on [exerciseId] when [remembered] is given
     * and has one (a Free Lift set; weight only, the set's mode and modifier stay), else 85% of their PR on it
     * (to 5 lb), else the set's own [setWeightLb].
     */
    private suspend fun partnerTargetLb(
        userId: String,
        exerciseId: String,
        setWeightLb: Double,
        mode: String,
        modifierPct: Int,
        remembered: (suspend (userId: String, exerciseId: String) -> Double?)? = null
    ): Double {
        val rememberedLb = remembered?.invoke(userId, exerciseId)
        val partnerPr = if (rememberedLb == null) db.getPrForExercise(userId, exerciseId) else null
        val rawTarget = if (rememberedLb != null) {
            rememberedLb
        } else if (partnerPr != null && partnerPr.maxWeightLb > 0.0) {
            round((partnerPr.maxWeightLb * 0.85) / 5.0) * 5.0
        } else {
            setWeightLb
        }
        return Units.clampWeightForDynamicMode(rawTarget, mode, modifierPct)
    }

    /**
     * Stops [sessionId] being the active session, if it still is; a newer session started since
     * stays active. Synchronous, so a caller can leave a session in the same step as its own state.
     */
    fun clearActiveSessionIf(sessionId: String): SharedSessionState = updateSessionState {
        if (activeSessionId == sessionId) copy(activeSessionId = null, activeExerciseId = null, restTimerEndsAt = null) else this
    }

    /**
     * [clearActiveSessionIf] that also returns the state it cleared, or null when [sessionId] was not
     * the active session. The check and the clear are one locked step, so a caller that may have to
     * undo the clear ([restoreActiveSession]) gets back exactly what was there.
     */
    fun takeActiveSessionIf(sessionId: String): TakenSession? {
        var taken: TakenSession? = null
        updateSessionState {
            if (activeSessionId != sessionId) return@updateSessionState this
            taken = TakenSession(this, restTimerEdits)
            // Cleared here, not through [setRestTimer]: taking the session is not a timer edit.
            copy(activeSessionId = null, activeExerciseId = null, restTimerEndsAt = null)
        }
        return taken
    }

    /**
     * Undoes [takeActiveSessionIf] when the session it took could not be finished after all: the
     * session comes back with its exercise and rest timer, not just its id, so the kiosk and clients
     * show the workout as it was and its countdown keeps running. Only while no session is active,
     * checked in the same locked step, so a session started in the meantime is never overwritten. The
     * old rest timer comes back only if nothing set the timer since the take (a Skip Rest, a new
     * countdown, or the old one running out) and it has not run out by now.
     */
    fun restoreActiveSession(taken: TakenSession): SharedSessionState = updateSessionState {
        if (activeSessionId != null) return@updateSessionState this
        val prior = taken.state
        val timer = prior.restTimerEndsAt?.takeIf { restTimerEdits == taken.timerEdits && it > System.currentTimeMillis() }
        copy(
            activeSessionId = prior.activeSessionId,
            activeExerciseId = activeExerciseId ?: prior.activeExerciseId,
            restTimerEndsAt = restTimerEndsAt ?: timer
        )
    }

    /** What [takeActiveSessionIf] took: the session state, and the rest-timer edit count at that moment. */
    class TakenSession internal constructor(val state: SharedSessionState, internal val timerEdits: Long)

    /**
     * Marks [sessionId] completed. [keepLive]: see [SwonalDatabase.markSessionCompleted] (finishing the
     * workout in progress). [onSaved] runs once the completion is saved, before the events and hooks
     * that follow it: a caller that left the session first can tell a failed write (put the session
     * back) from a later step failing (the workout is finished, leave it so). Once completed, it is
     * no longer in progress for a pull, whichever finishes still hold it ([holdSession]): marked so
     * under the database lock as the completion commits, so a pull's transaction runs wholly before
     * (held) or after (complete), and none keeps this kiosk's copy over a newer edit from another
     * device and pushes it back.
     */
    suspend fun completeSession(sessionId: String, keepLive: Boolean = false, onSaved: () -> Unit = {}): WorkoutSession? {
        val completed = db.markSessionCompleted(
            sessionId = sessionId,
            keepLive = keepLive,
            heartRate = heartRateForSession(sessionId),
            onCommitted = {
                synchronized(stateLock) { if (sessionId in heldSessionIds) completedHeldIds += sessionId }
            }
        ) ?: run {
            // Missing or deleted: nothing to finish and no completion event or hook, but a stale
            // reference to it as the active workout is still dropped, and its current set with it.
            // Whether it was active is read in the same locked step as the clear, as below.
            val wasActive = synchronized(stateLock) {
                val active = sessionState.activeSessionId == sessionId
                clearActiveSessionIf(sessionId)
                active
            }
            if (wasActive) onActiveSessionDropped(sessionId)
            return null
        }
        onSaved()
        // Only if it is still the active one: completing an old session never clears a newer one.
        // [wasActive] is read in the same locked step as the clear: the hook can't tell afterwards, and
        // the repository's copy of the session state may already show no active session when it runs.
        val wasActive = synchronized(stateLock) {
            val active = sessionState.activeSessionId == completed.id
            clearActiveSessionIf(sessionId)
            active
        }
        onSessionEvent(
            "workout_completed",
            buildJsonObject {
                put("userId", completed.userId)
                put("sessionId", completed.id)
                put("routineName", completed.template?.name ?: "Free Lift")
                put("totalVolumeLb", completed.totalVolume)
                put("setsCount", completed.setLogs.size)
            }
        )
        onSessionCompletedHook(completed, wasActive)
        return completed
    }

    suspend fun getPrs(userId: String): List<PersonalRecord> = db.listPrs(userId)

    /** Remembered settings for one scope: Free Lift (default) or a routine rep goal ([ExercisePref.routineScope]). */
    suspend fun getExercisePref(
        userId: String,
        exerciseId: String,
        scope: String = ExercisePref.SCOPE_FREE_LIFT
    ): ExercisePref? = db.getExercisePref(userId, exerciseId, scope)

    /**
     * The lifter's most recent remembered settings for an exercise (e.g. its last attachment), in any scope
     * or, with [routineOnly], in a routine scope only.
     */
    suspend fun getMostRecentExercisePref(userId: String, exerciseId: String, routineOnly: Boolean = false): ExercisePref? =
        db.getMostRecentExercisePref(userId, exerciseId, routineOnly)

    suspend fun getLatestExercisePref(userId: String): ExercisePref? =
        db.getLatestExercisePref(userId)

    /** Every remembered row, oldest save first. */
    suspend fun listExercisePrefs(): List<ExercisePref> = db.listExercisePrefs()

    suspend fun saveExercisePref(pref: ExercisePref): ExercisePref =
        db.upsertExercisePref(
            pref.copy(
                weightLb = pref.weightLb.coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB),
                mode = pref.mode.lowercase(Locale.US),
                modifierPct = Units.effectiveModifierPct(pref.mode, pref.modifierPct),
                accessory = AccessoryCatalog.normalizeOrNull(pref.accessory) ?: pref.accessory.uppercase(Locale.US),
                lastReps = pref.lastReps?.coerceIn(0, 500),
                lastTargetReps = pref.lastTargetReps?.coerceIn(1, 500)
            )
        )

    /** Per-lifter "Auto-Adjust Weights" preference (default OFF). */
    suspend fun getAutoAdjustWeights(userId: String): Boolean =
        db.getSetting(autoAdjustSettingKey(userId)) == "true"

    suspend fun setAutoAdjustWeights(userId: String, enabled: Boolean) {
        db.setSetting(autoAdjustSettingKey(userId), if (enabled) "true" else "false")
    }

    private fun autoAdjustSettingKey(userId: String) = "$SETTING_AUTO_ADJUST_WEIGHTS_PREFIX$userId"

    /**
     * Progressive overload hint for the pill. [limits] is the daemon's weight range: at its top
     * there is nothing to add, so the hint isn't "ready", and below it the bump stops at the top.
     */
    suspend fun getOverloadSuggestion(
        userId: String,
        exerciseId: String,
        limits: WeightLimits = WeightLimits.DEFAULT
    ): OverloadSuggestion {
        val recentSets = db.getRecentSetLogsForExercise(userId, exerciseId, limit = 4)
        val pr = db.getPrForExercise(userId, exerciseId)
        val latest = recentSets.firstOrNull()
        val twoStrongSets = recentSets.size >= 2 &&
            recentSets[0].repsCompleted >= 8 &&
            recentSets[1].repsCompleted >= 8 &&
            recentSets[0].weightLb >= recentSets[1].weightLb
        val highRepLatest = latest != null && latest.repsCompleted >= 10
        val strong = latest != null && (twoStrongSets || highRepLatest)
        val atTop = latest != null && latest.weightLb >= limits.maxLb
        val ready = strong && !atTop
        val recommendedWeightLb = when {
            latest != null -> minOf(limits.maxLb, latest.weightLb + if (ready) 5.0 else 0.0)
            pr != null -> limits.clamp(round((pr.maxWeightLb * 0.85) / 5.0) * 5.0)
            else -> limits.clamp(45.0)
        }
        val bumpLb = if (ready && latest != null) recommendedWeightLb - latest.weightLb else 0.0
        return OverloadSuggestion(
            ready = ready,
            recommendedBumpLb = bumpLb,
            recommendedWeightLb = recommendedWeightLb,
            lastWeightLb = latest?.weightLb,
            lastReps = latest?.repsCompleted,
            reason = when {
                ready -> "Strong rep consistency detected — ready for +${Units.formatCompactWeight(bumpLb, "LB")} lb progressive overload"
                strong -> "At the top of the weight range (${Units.formatCompactWeight(limits.maxLb, "LB")} lb)"
                else -> "Log 8+ reps across 2 sets (or 10+ reps) to unlock +5 lb overload suggestion"
            }
        )
    }

    // --- Exports & Backups ---

    suspend fun exportSessionsCsv(userId: String?): String {
        val uid = userId?.takeIf { it.isNotBlank() } ?: getSessionState().activeUserId
        val user = db.getUserById(uid)
        val unit = if (Units.isKg(user?.weightUnit ?: "LB")) "KG" else "LB"
        val sessions = db.listSessions(uid, limit = 500)

        fun escapeCsv(value: Any?): String {
            val str = value?.toString().orEmpty()
            val safe = if (str.isNotEmpty() && str[0] in charArrayOf('=', '+', '-', '@', '\t', '\r')) {
                "'$str"
            } else {
                str
            }
            return "\"${safe.replace("\"", "\"\"")}\""
        }

        val sb = StringBuilder()
        sb.append("SessionId,Routine,StartedAt,Exercise,MuscleGroup,Set,Mode,Weight($unit),Reps,Volume($unit),Timestamp\n")
        for (s in sessions) {
            val routine = s.template?.name ?: "Free Lift"
            for (log in s.setLogs) {
                sb.append(
                    listOf(
                        escapeCsv(s.id),
                        escapeCsv(routine),
                        escapeCsv(s.startedAt),
                        escapeCsv(log.exercise?.name ?: log.exerciseId),
                        escapeCsv(log.exercise?.muscleGroup ?: ""),
                        log.setNumber.toString(),
                        escapeCsv(log.mode),
                        Units.formatCompactWeight(log.weightLb, unit),
                        log.repsCompleted.toString(),
                        Units.formatCompactWeight(log.volumeLb ?: (log.weightLb * log.repsCompleted), unit, exact = true),
                        escapeCsv(log.timestamp)
                    ).joinToString(",")
                ).append('\n')
            }
        }
        return sb.toString()
    }

    suspend fun exportSessionsJson(userId: String?): String {
        val uid = userId?.takeIf { it.isNotBlank() } ?: getSessionState().activeUserId
        val user = db.getUserById(uid)
        val unit = if (Units.isKg(user?.weightUnit ?: "LB")) "KG" else "LB"
        val sessions = db.listSessions(uid, limit = 500)

        val json = buildJsonObject {
            put("exportedAt", IsoTime.nowIso())
            put("source", "swonal-ui")
            put("activityType", "TraditionalStrengthTraining")
            put("athlete", user?.name ?: "Athlete")
            put("unit", unit)
            put("sessions", buildJsonArray {
                for (s in sessions) {
                    add(buildJsonObject {
                        put("id", s.id)
                        put("routine", s.template?.name ?: "Free Lift")
                        put("startedAt", s.startedAt)
                        s.completedAt?.let { put("completedAt", it) }
                        put("totalVolume", Units.formatDisplayWeight(s.totalVolume, unit, exact = true))
                        put("unit", unit)
                        put("sets", buildJsonArray {
                            for (l in s.setLogs) {
                                add(buildJsonObject {
                                    put("exercise", l.exercise?.name ?: l.exerciseId)
                                    put("muscleGroup", l.exercise?.muscleGroup ?: "")
                                    put("accessory", l.exercise?.accessory ?: "HANDLES")
                                    put("setNumber", l.setNumber)
                                    put("mode", l.mode)
                                    put("weight", Units.formatDisplayWeight(l.weightLb, unit))
                                    put("reps", l.repsCompleted)
                                    put("volume", Units.formatDisplayWeight(l.volumeLb ?: (l.weightLb * l.repsCompleted), unit, exact = true))
                                    put("timestamp", l.timestamp)
                                })
                            }
                        })
                    })
                }
            })
        }
        return SwonalJson.encodeToString(json)
    }

    suspend fun exportSqliteBackup(destFile: File): File = db.exportBackupToFile(destFile)

    // --- Offline-Safe Local Passcode & API Token Auth ---

    suspend fun getAuthStatus(
        isLoopbackClient: Boolean = true,
        isSessionAuthenticated: Boolean = false
    ): AuthStatus {
        val hash = db.getSetting(SETTING_AUTH_HASH)
        val enabled = !hash.isNullOrBlank()
        val trustLocal = (db.getSetting(SETTING_AUTH_TRUST_LOCALHOST) ?: "true") != "false"
        val loopbackBypass = enabled && trustLocal && isLoopbackClient
        return AuthStatus(
            enabled = enabled,
            authenticated = !enabled || isSessionAuthenticated || loopbackBypass,
            trustLocalhost = trustLocal,
            isLocalhostBypass = loopbackBypass,
            envLocked = false
        )
    }

    suspend fun configureAuth(
        enabled: Boolean? = null,
        passcode: String? = null,
        trustLocalhost: Boolean? = null
    ): AuthStatus {
        if (trustLocalhost != null) {
            db.setSetting(SETTING_AUTH_TRUST_LOCALHOST, if (trustLocalhost) "true" else "false")
        }
        if (enabled == false) {
            db.deleteSetting(SETTING_AUTH_HASH)
        } else if (!passcode.isNullOrBlank()) {
            val clean = passcode.trim()
            require(clean.length in 4..200) { "Passcode must be 4..200 characters" }
            db.setSetting(SETTING_AUTH_HASH, CryptoCompat.hashPasscode(clean))
        } else if (enabled == true && db.getSetting(SETTING_AUTH_HASH).isNullOrBlank()) {
            throw IllegalArgumentException("Provide a 4+ character passcode to enable lock")
        }
        if (db.getSetting(SETTING_LOCAL_API_TOKEN).isNullOrBlank()) {
            db.setSetting(SETTING_LOCAL_API_TOKEN, CryptoCompat.randomHex(24))
        }
        return getAuthStatus(isLoopbackClient = true, isSessionAuthenticated = true)
    }

    suspend fun verifyPasscode(passcode: String, clientKey: String = "local"): Result<Boolean> {
        val hash = db.getSetting(SETTING_AUTH_HASH)
        if (hash.isNullOrBlank()) return Result.success(true)

        val now = System.currentTimeMillis()
        var state = loginAttempts[clientKey]
        if (state == null) {
            val fresh = LoginAttemptState()
            state = loginAttempts.putIfAbsent(clientKey, fresh) ?: fresh
        }
        synchronized(state) {
            if (state.lockedUntilMs > now) {
                val waitSec = ((state.lockedUntilMs - now) / 1000L + 1L).coerceAtLeast(1L)
                return Result.failure(IllegalStateException("Too many failed passcode attempts. Try again in ${waitSec}s."))
            }
        }
        val ok = CryptoCompat.verifyPasscode(passcode, hash)
        synchronized(state) {
            if (ok) {
                state.failures = 0
                state.lockedUntilMs = 0L
            } else {
                state.failures += 1
                if (state.failures >= 5) {
                    state.failures = 0
                    state.lockedUntilMs = now + 60_000L
                }
            }
        }
        return Result.success(ok)
    }

    suspend fun getOrCreateLocalApiToken(): String {
        val existing = db.getSetting(SETTING_LOCAL_API_TOKEN)
        if (!existing.isNullOrBlank()) return existing
        val created = CryptoCompat.randomHex(24)
        db.setSetting(SETTING_LOCAL_API_TOKEN, created)
        return created
    }

    suspend fun getOrCreateSessionSecret(): String {
        val existing = db.getSetting(SETTING_SESSION_SECRET)
        if (!existing.isNullOrBlank()) return existing
        val created = CryptoCompat.randomHex(32)
        db.setSetting(SETTING_SESSION_SECRET, created)
        return created
    }

    suspend fun verifyApiToken(candidate: String?): Boolean {
        if (candidate.isNullOrBlank()) return false
        val stored = db.getSetting(SETTING_LOCAL_API_TOKEN) ?: return false
        return CryptoCompat.constantTimeEquals(candidate.trim(), stored)
    }

    // --- Helpers ---

    private fun normalizeBlocksToCanonicalLb(blocks: List<WorkoutBlock>, unit: String): List<WorkoutBlock> {
        if (!Units.isKg(unit)) return blocks
        return blocks.map { b ->
            b.copy(
                items = b.items.map { item ->
                    item.copy(
                        targetWeightLb = (round((item.targetWeightLb * Units.KG_TO_LB) * 2.0) / 2.0)
                            .coerceIn(Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB)
                    )
                }
            )
        }
    }

    private fun sanitizeMediaUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        require(
            trimmed.startsWith("/media/") ||
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
        ) {
            "mediaUrl must be a /media/ path or http(s) URL"
        }
        return trimmed.take(500)
    }

    /** Trimmed exercise notes; blank becomes null. Same 500-character limit as server-app. */
    private fun sanitizeNotes(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        require(trimmed.length <= MAX_EXERCISE_NOTES_LENGTH) {
            "notes must be at most $MAX_EXERCISE_NOTES_LENGTH characters"
        }
        return trimmed
    }

    companion object {
        const val SETTING_ACTIVE_USER_ID = "active_user_id"
        const val SETTING_AUTO_ADJUST_WEIGHTS_PREFIX = "auto_adjust_weights:"
        const val SETTING_AUTH_HASH = "auth_passcode_hash"
        const val SETTING_AUTH_TRUST_LOCALHOST = "auth_trust_localhost"
        const val SETTING_LOCAL_API_TOKEN = "local_api_token"
        const val SETTING_SESSION_SECRET = "local_session_secret"
        const val SETTING_SYNC_CURSOR_MS = "last_sync_cursor_ms"
        const val SETTING_INITIAL_SERVER_IMPORT_DONE = "initial_server_import_done"
        const val SETTING_AUTO_COMPLETE_TIMER_PREFIX = "auto_complete_set_timer_sec:"
        const val SETTING_REST_TIMER_ENABLED_PREFIX = "rest_timer_enabled:"
        const val SETTING_DEFAULT_REST_SEC_PREFIX = "default_rest_sec:"
        const val MAX_EXERCISE_NOTES_LENGTH = 500
        const val SETTING_PREFERRED_ACCESSORY_PREFIX = "preferred_accessory:"
    }
}
