package com.swonal.kiosk.net

import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.achievements.SetAwards
import com.swonal.kiosk.db.achievements.awardsEarnedBySet
import com.swonal.kiosk.model.User
import com.swonal.kiosk.ui.history.PrCelebration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.TimeZone

/**
 * Celebrates the awards a set earned, right after it is logged on the kiosk or from the companion.
 *
 * Logging never waits for the check: the kiosk starts it ([afterSetLogged]) once `logSetMutex` is
 * released, and it reads ([awardsEarnedBySet]) on [Dispatchers.IO]. The set's own PR or first-time
 * celebration is not waited for either: it is emitted at once, keyed by the set's id ([emitForSet];
 * [emitForSavedSet] for another client's set, skipped if a newer set's celebration went out first).
 * The award then arrives with the same key: an award line on the PR card still playing, or the award
 * card ([PrCelebration.withAwards], [PrCelebration.updateAction]).
 *
 * [AWARD_CHECK_BUDGET_MS] bounds how long the celebration waits for the read. Past it the read is
 * cancelled, but SQL already running finishes under the database lock (only its fold is skipped), as
 * any read's would: a set logged at that moment waits for that SQL, not for the budget. One check reads
 * at a time ([readLock]): a fold already running finishes even when its check is cancelled, and the next
 * set's read waits for it, within that set's own budget.
 *
 * Nothing is shown for the award (the workout's summary still lists it) when:
 *  - the read takes longer than the budget, fails, or reports another lifter or workout;
 *  - a newer set was logged since (marked where each set is saved: [emitForSet] on the kiosk,
 *    [noteSetSaved] for another client's); a newer set's check also cancels this one, while an older
 *    set's never cancels a newer one's;
 *  - the set's workout is no longer the active one, or the kiosk is locked ([canShow]). Checked
 *    before the read too: a routine's last set finishes its workout before the check starts, and
 *    then nothing is read.
 * No sound is added: the set's own cue has played already (design D7).
 */
internal class AwardCelebrations(
    private val scope: CoroutineScope,
    private val readAwards: suspend (setId: String, nowMs: Long, tz: TimeZone) -> SetAwards?,
    /** Whether a celebration for a set of workout `sessionId` may still show now. Must not block. */
    private val canShow: (sessionId: String) -> Boolean,
    /** Shows a celebration. Must not block or suspend: it runs under [lock]. */
    private val emit: (PrCelebration.Event) -> Unit,
    private val awardTitle: (award: EarnedAward, unit: String) -> String = AwardText::title
) {

    /** A logged set whose awards are to be checked, as captured when it was logged. */
    data class SetToCheck(
        val setId: String,
        val sessionId: String,
        val lifterId: String,
        /** The lifter's weight unit: award titles show in it. */
        val unit: String,
        /** Set only in partner mode, as on the PR card ([celebratedLifterName]). */
        val lifterName: String?,
        val accentHex: String?,
        /** What was shown for the set when it was logged (keyed by [setId]), or null for nothing. */
        val prEvent: PrCelebration.Event?
    ) {
        companion object {
            fun of(ui: KioskUiState, lifter: User, sessionId: String, setId: String, prEvent: PrCelebration.Event?) =
                SetToCheck(setId, sessionId, lifter.id, lifter.weightUnit, celebratedLifterName(ui, lifter), lifter.accentColor, prEvent)
        }
    }

    /** How a check ended (for tests: nothing reads it otherwise). */
    enum class Outcome {
        /**
         * The set earned nothing, or the read found no such set, failed (it logs that itself) or
         * reported another lifter or workout.
         */
        NONE,
        /** The award line or card was emitted. */
        SHOWN,
        /**
         * Not shown: a newer set was logged (before the check started or before its result), the
         * workout changed or the kiosk locked.
         */
        DROPPED,
        /** The read took longer than the budget and was cancelled. */
        OVER_BUDGET,
        /** The read or the mapping threw: logged, nothing shown. */
        FAILED
    }

    /**
     * Orders a set's celebration against an older set's award: [emitForSet] marks and emits under it,
     * and an award's last staleness check and its emit run under it too. Held only for those
     * non-blocking steps and to swap [job].
     */
    private val lock = Any()

    /** The running check, if any. Guarded by [lock]. */
    private var job: Job? = null

    /**
     * The set saved last ([emitForSet], [noteSetSaved]): a check for any other set shows nothing.
     * Guarded by [lock].
     */
    private var newestSetId: String? = null

    /** The save order: each save ([emitForSet], [noteSetSaved]) takes the next number. Guarded by [lock]. */
    private var saveSeq = 0L

    /**
     * The save numbers of the last [RECENT_SAVES] sets saved, oldest first: an older set's late card
     * ([emitForSavedSet]) is placed in save order by them. Guarded by [lock].
     */
    private val recentSaves = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > RECENT_SAVES
    }

    /**
     * The highest save number of a set whose celebration has been emitted, its own card ([emitForSet],
     * [emitForSavedSet], which uses the place it gives a set it no longer remembers) or its award
     * ([show]); 0 for none. An older set's late card stays off the overlay once a set saved after it has
     * shown ([emitForSavedSet]). Guarded by [lock].
     */
    private var newestShownSeq = 0L

    /**
     * Held for a check's whole read, fold included, so checks never read or fold at once: cancelling a
     * check can't stop a fold that is already running (it doesn't suspend). A newer check waits for it
     * within its own budget, and stops waiting when it is cancelled or past that budget.
     */
    private val readLock = Mutex()

    /** Unit tests only: the read's time budget instead of [AWARD_CHECK_BUDGET_MS]. */
    @Volatile
    internal var awardCheckBudgetMsForTest: Long? = null

    /** Unit tests only: runs when a check ends (not when a newer one cancels it), with how it ended. */
    @Volatile
    internal var afterAwardCheckForTest: ((Outcome) -> Unit)? = null

    /**
     * Unit tests only: no award check starts ([afterSetLogged] returns at once), for tests of the PR
     * and first-time celebrations alone. [emitForSet] still keys and emits them.
     */
    @Volatile
    internal var skipChecksForTest = false

    /** Unit tests only: the check started last (still running or not). */
    internal val jobForTest: Job? get() = synchronized(lock) { job }

    /**
     * Marks [setId] as the newest logged set and emits [event] (its PR or first-time celebration, if
     * any) keyed by it; returns the keyed event. Called where a kiosk set's celebration is decided,
     * under `logSetMutex` right after its save.
     * Both happen under the lock an award's final check takes, so an older set's award is either out
     * before this card or dropped: it can never replace this set's card. No I/O and nothing that
     * waits: an award's emit holds the lock only for a non-blocking check and emit.
     */
    fun emitForSet(event: PrCelebration.Event?, setId: String): PrCelebration.Event? {
        val keyed = event?.withKey(setId)
        synchronized(lock) {
            val seq = recordSaveLocked(setId)
            if (keyed != null) {
                newestShownSeq = seq
                emit(keyed)
            }
        }
        return keyed
    }

    /**
     * Marks [setId], a set another client logged, as the newest logged set. Called where it is saved
     * (under `logSetMutex`, as the kiosk's [emitForSet] is), not where its celebration is decided later:
     * a kiosk set saved in between is newer, and the late celebration must not take the award check
     * back from it ([emitForSavedSet]).
     */
    fun noteSetSaved(setId: String) {
        synchronized(lock) { recordSaveLocked(setId) }
    }

    /** Records [setId] as the newest set saved and returns its save number. Call under [lock]. */
    private fun recordSaveLocked(setId: String): Long {
        val seq = ++saveSeq
        newestSetId = setId
        recentSaves.remove(setId)
        recentSaves[setId] = seq
        return seq
    }

    /**
     * Emits [event] (the PR or first-time celebration of a set [noteSetSaved] marked) keyed by [setId],
     * and returns the keyed event, or null when nothing was emitted. Unlike [emitForSet] it never marks
     * [setId] as the newest set. If a newer set was saved since, [afterSetLogged] checks no awards for
     * [setId], and this card shows only while no set saved after [setId] has shown anything: it would
     * replace that set's card or award card, and after its card the overlay would also drop that set's
     * award as an earlier set's. A set not remembered ([recentSaves]: saved more than [RECENT_SAVES]
     * saves ago, or never noted) is placed just before the oldest remembered save, or first when none
     * is remembered yet.
     */
    fun emitForSavedSet(event: PrCelebration.Event?, setId: String): PrCelebration.Event? {
        val keyed = event?.withKey(setId) ?: return null
        synchronized(lock) {
            val seq = recentSaves[setId] ?: recentSaves.values.firstOrNull()?.minus(1) ?: 0L
            if (newestShownSeq > seq) return null
            newestShownSeq = seq
            emit(keyed)
        }
        return keyed
    }

    /**
     * Starts the award check for [set], once its celebration went out ([emitForSet], [emitForSavedSet]), and
     * cancels the check of an earlier set. If a newer set was logged meanwhile, [set]'s check is not
     * started and the newer one's is left running. When [set] can no longer show ([canShow]: its
     * workout ended or the kiosk locked), nothing is read and only any running check is cancelled.
     * Returns at once: the check runs on [scope].
     */
    fun afterSetLogged(set: SetToCheck) {
        if (skipChecksForTest) return
        val skipped = synchronized(lock) {
            when {
                newestSetId != set.setId -> Outcome.DROPPED
                !canShow(set.sessionId) -> {
                    job?.cancel()
                    job = null
                    Outcome.DROPPED
                }
                else -> {
                    job?.cancel()
                    job = scope.launch(Dispatchers.IO) { check(set) }
                    null
                }
            }
        }
        skipped?.let { afterAwardCheckForTest?.invoke(it) }
    }

    private suspend fun check(set: SetToCheck) {
        val budgetMs = awardCheckBudgetMsForTest ?: AWARD_CHECK_BUDGET_MS
        val outcome = try {
            val nowMs = System.currentTimeMillis()
            val tz = TimeZone.getDefault()
            // Not a child of this check: the budget below can end the wait while the read is still
            // blocked under the database lock, and the read is cancelled rather than waited for.
            // Waiting for readLock is within the budget too.
            val read = scope.async(Dispatchers.IO) { readLock.withLock { readAwards(set.setId, nowMs, tz) } }
            val result = try {
                withTimeoutOrNull(budgetMs) { ReadResult(read.await()) }
            } finally {
                // Past the budget, or this check was cancelled by a newer set's: the read's result is
                // no longer wanted. A read that already finished ignores it.
                read.cancel()
            }
            if (result == null) Outcome.OVER_BUDGET else show(set, result.awards)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { android.util.Log.w(TAG, "awards: celebration failed (${e.javaClass.simpleName})") }
            Outcome.FAILED
        }
        if (outcome == Outcome.OVER_BUDGET) {
            runCatching { android.util.Log.i(TAG, "awards: celebration check over $budgetMs ms, skipped") }
        }
        afterAwardCheckForTest?.invoke(outcome)
    }

    /** Emits the celebration for what [set] earned ([awards]) while it may still show. */
    private fun show(set: SetToCheck, awards: SetAwards?): Outcome {
        if (awards == null || awards.userId != set.lifterId || awards.sessionId != set.sessionId) return Outcome.NONE
        if (awards.earned.isEmpty()) return Outcome.NONE
        val lines = awards.earned.map { PrCelebration.AwardLine(awardTitle(it, set.unit), it.points) }
        // Non-null: withAwards returns null only for no awards and no PR event.
        val event = checkNotNull(
            PrCelebration.withAwards(set.prEvent, lines, awards.scoreBefore, awards.scoreAfter, set.lifterName, set.accentHex, set.setId)
        )
        synchronized(lock) {
            if (newestSetId != set.setId || !canShow(set.sessionId)) return Outcome.DROPPED
            // The newest set: its save number is the last one taken.
            newestShownSeq = saveSeq
            emit(event)
        }
        return Outcome.SHOWN
    }

    /** A finished read, told apart from the budget running out (a read can return null itself). */
    private class ReadResult(val awards: SetAwards?)

    companion object {
        /** How long a celebration waits for the award read; past it the award only shows in the summary. */
        const val AWARD_CHECK_BUDGET_MS = 1_500L

        /**
         * How many recent saves [emitForSavedSet] can place in save order: far more than the sets that
         * can be saved between a companion set's save and its card (one refresh and lifter switch).
         */
        private const val RECENT_SAVES = 16

        /** The award reads' log tag (db/achievements logs under the same one). */
        private const val TAG = "SwonalAwards"

        /** The repository's checks: [db]'s award read, shown on the kiosk's effects through [emit]. */
        fun of(
            db: SwonalDatabase,
            scope: CoroutineScope,
            uiState: StateFlow<KioskUiState>,
            emit: (PrCelebration.Event) -> Unit
        ) = AwardCelebrations(
            scope = scope,
            readAwards = { setId, nowMs, tz -> db.awardsEarnedBySet(setId, nowMs, tz) },
            canShow = { sessionId ->
                val ui = uiState.value
                ui.sessionState.activeSessionId == sessionId && !ui.authRequired
            },
            emit = emit
        )
    }
}

/** Partner mode (Work-In) celebrates by name once it has at least this many lifters. */
private const val PARTNER_MODE_MIN_LIFTERS = 2

/** The name a celebration gives [lifter]: only in partner mode (Work-In with two or more lifters). */
internal fun celebratedLifterName(ui: KioskUiState, lifter: User): String? =
    lifter.name.takeIf { ui.sessionState.partnerModeEnabled && ui.sessionState.partnerUserIds.size >= PARTNER_MODE_MIN_LIFTERS }
