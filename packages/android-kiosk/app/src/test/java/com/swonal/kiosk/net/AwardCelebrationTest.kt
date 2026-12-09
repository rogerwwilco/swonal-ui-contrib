package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.execSQL
import com.swonal.kiosk.achievements.AwardId
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.achievements.EarnedAward
import com.swonal.kiosk.db.achievements.SetAwards
import com.swonal.kiosk.model.SetLogResponse
import com.swonal.kiosk.ui.history.PrCelebration
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Achievements: a logged set's awards are celebrated after the set is logged ([AwardCelebrations]),
 * never in its way. The first half drives the check with a fake read (timing, staleness, failures);
 * the second logs real sets through the repository on an in-memory database.
 *
 * No sleeps: every wait is on a check's outcome ([AwardCelebrations.afterAwardCheckForTest]) or on a
 * [CompletableDeferred] a fake read or hook holds, and every held one is released in a `finally`.
 * The class timeout only stops a broken run from hanging the build.
 */
@Timeout(60)
class AwardCelebrationTest {

    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> uncaught += e })

    private val tempDirs = CopyOnWriteArrayList<File>()

    @AfterEach
    fun tearDown() {
        scope.cancel()
        tempDirs.forEach { it.deleteRecursively() }
        // Nothing a check (or the repository) did may reach the scope's exception handler.
        assertTrue(uncaught.isEmpty(), "uncaught: $uncaught")
    }

    // --- The check, with a fake read -------------------------------------------------------------

    /** An [AwardCelebrations] on a fake [read]; [log] logs a set the way the repository does. */
    private inner class Checks(
        title: (EarnedAward, String) -> String = AwardText::title,
        private val read: suspend (setId: String) -> SetAwards?
    ) {
        @Volatile var showable = true
        val emitted = CopyOnWriteArrayList<PrCelebration.Event>()
        val reads = AtomicInteger()
        val outcomes = Channel<AwardCelebrations.Outcome>(Channel.UNLIMITED)
        val awards = AwardCelebrations(
            scope = scope,
            readAwards = { setId, _, _ -> reads.incrementAndGet(); read(setId) },
            canShow = { showable },
            emit = { emitted += it },
            awardTitle = title
        ).also { it.afterAwardCheckForTest = { outcome -> outcomes.trySend(outcome) } }

        fun nextOutcome(): AwardCelebrations.Outcome = runBlocking { outcomes.receive() }

        /** Emits [setId]'s PR event ([pr], keyed), then starts its check. */
        fun log(setId: String, pr: PrCelebration.Event? = null, lifter: String = ALEX, sessionId: String = WORKOUT) {
            val event = awards.emitForSet(pr, setId)
            awards.afterSetLogged(toCheck(setId, event, lifter, sessionId))
        }

        fun toCheck(setId: String, event: PrCelebration.Event? = null, lifter: String = ALEX, sessionId: String = WORKOUT) =
            AwardCelebrations.SetToCheck(setId, sessionId, lifter, "LB", null, ACCENT, event)
    }

    /**
     * Waits until every check and read started on [scope] has ended (fake-read tests only: a [Kiosk]'s
     * effects collector never ends).
     */
    private fun joinChecksAndReads() = runBlocking {
        scope.coroutineContext[Job]!!.children.toList().forEach { it.join() }
    }

    private fun workouts10(sessionId: String = WORKOUT) =
        EarnedAward(AwardId.WORKOUTS, tier = 2, threshold = 10, points = 25, sessionId = sessionId, sessionStartMs = 0L, weekKey = null)

    private fun strongWeek() =
        EarnedAward(AwardId.STRONG_WEEK, tier = 1, threshold = null, points = 10, sessionId = WORKOUT, sessionStartMs = 0L, weekKey = 20_000L)

    private fun earned(vararg awards: EarnedAward, lifter: String = ALEX, sessionId: String = WORKOUT) =
        SetAwards(lifter, sessionId, awards.toList(), scoreBefore = 10, scoreAfter = 10 + awards.sumOf { it.points })

    private val pr = PrCelebration.Celebrate("New PR!", "Bench Press · 110 lb × 8 · +10 lb", ACCENT)

    /**
     * What the overlay does with [events] in order, each arriving while the last one still plays
     * (as `PrCelebrationOverlay.show` decides it).
     */
    private fun overlayActions(events: List<PrCelebration.Event>): List<PrCelebration.UpdateAction> {
        val earlierKeys = ArrayDeque<String>()
        var lastKey: String? = null
        var lastStyle: PrCelebration.Style? = null
        return events.map { event ->
            PrCelebration.updateAction(lastKey, true, lastStyle, event, earlierKeys).also {
                if (it == PrCelebration.UpdateAction.SHOW) {
                    lastKey = PrCelebration.rememberKey(earlierKeys, lastKey, event.key, OVERLAY_EARLIER_KEYS)
                    lastStyle = PrCelebration.styleOf(event)
                }
            }
        }
    }

    @Test
    fun `an award-only set gets the award card, keyed by the set`() {
        val checks = Checks { earned(workouts10(), strongWeek()) }
        checks.log("set-1")
        assertEquals(AwardCelebrations.Outcome.SHOWN, checks.nextOutcome())
        assertEquals(
            listOf<PrCelebration.Event>(
                PrCelebration.Award(
                    title = "10 workouts done", points = 25, moreCount = 1, scoreFrom = 10, scoreTo = 45,
                    big = true, lifterName = null, accentHex = ACCENT, key = "set-1"
                )
            ),
            checks.emitted
        )
    }

    @Test
    fun `a PR set shows its PR at once, then the same card gains the award line`() {
        val checks = Checks { earned(workouts10()) }
        checks.log("set-1", pr)
        assertEquals(AwardCelebrations.Outcome.SHOWN, checks.nextOutcome())
        assertEquals(
            listOf<PrCelebration.Event>(
                pr.copy(key = "set-1"),
                pr.copy(award = PrCelebration.AwardSummary("10 workouts done", 25, 0), key = "set-1")
            ),
            checks.emitted
        )
    }

    @Test
    fun `a read past the budget leaves the PR alone and is cancelled`() {
        val cancelled = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val checks = Checks {
            try {
                never.await()
            } catch (e: CancellationException) {
                cancelled.complete(Unit)
                throw e
            }
            earned(workouts10())
        }
        checks.awards.awardCheckBudgetMsForTest = 50L
        try {
            checks.log("set-1", pr)
            assertEquals(AwardCelebrations.Outcome.OVER_BUDGET, checks.nextOutcome())
            // The read ends while `never` is still held, so it was cancelled: having started, it saw
            // that (a busy worker may not start it within the budget at all).
            joinChecksAndReads()
            assertTrue(checks.reads.get() == 0 || cancelled.isCompleted)
            assertEquals(listOf<PrCelebration.Event>(pr.copy(key = "set-1")), checks.emitted)
        } finally {
            never.complete(Unit)
        }
    }

    @Test
    fun `a failure while mapping the awards is logged, not thrown, and the PR stays`() {
        val checks = Checks(title = { _, _ -> throw IllegalStateException("no title") }) { earned(workouts10()) }
        checks.log("set-1", pr)
        assertEquals(AwardCelebrations.Outcome.FAILED, checks.nextOutcome())
        runBlocking { checks.awards.jobForTest!!.join() }
        assertEquals(listOf<PrCelebration.Event>(pr.copy(key = "set-1")), checks.emitted)
    }

    @Test
    fun `a result for another lifter or another workout shows nothing`() {
        // Partner mode: the set row's lifter is not the one the kiosk logged it for.
        val other = Checks { earned(workouts10(), lifter = TAYLOR) }
        other.log("set-1", pr)
        assertEquals(AwardCelebrations.Outcome.NONE, other.nextOutcome())
        assertEquals(listOf<PrCelebration.Event>(pr.copy(key = "set-1")), other.emitted)

        val elsewhere = Checks { earned(workouts10("w-older"), sessionId = "w-older") }
        elsewhere.log("set-2")
        assertEquals(AwardCelebrations.Outcome.NONE, elsewhere.nextOutcome())
        assertTrue(elsewhere.emitted.isEmpty())
    }

    @Test
    fun `a set logged before the result arrives drops it`() {
        val release = CompletableDeferred<Unit>()
        val checks = Checks { setId -> if (setId == "set-1") release.await(); earned(workouts10()) }
        try {
            checks.log("set-1")
            // The next set's celebration is decided (and shown) before its own check starts.
            checks.awards.emitForSet(null, "set-2")
        } finally {
            release.complete(Unit)
        }
        assertEquals(AwardCelebrations.Outcome.DROPPED, checks.nextOutcome())
        assertTrue(checks.emitted.isEmpty())
    }

    @Test
    fun `a newer set's check cancels the running one and its read`() {
        val reading = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val checks = Checks { setId ->
            if (setId == "set-1") {
                reading.complete(Unit)
                try {
                    never.await()
                } catch (e: CancellationException) {
                    cancelled.complete(Unit)
                    throw e
                }
            }
            earned(workouts10())
        }
        try {
            checks.log("set-1")
            val first = checks.awards.jobForTest!!
            runBlocking { reading.await() }
            checks.log("set-2")
            runBlocking {
                cancelled.await()
                first.join()
            }
            assertTrue(first.isCancelled)
            assertEquals(AwardCelebrations.Outcome.SHOWN, checks.nextOutcome())
            assertEquals(listOf("set-2"), checks.emitted.map { it.key })
            // The cancelled check reported nothing: set-2's outcome was the only one.
            runBlocking { checks.awards.jobForTest!!.join() }
            assertTrue(checks.outcomes.tryReceive().isFailure)
        } finally {
            never.complete(Unit)
        }
    }

    @Test
    fun `a cancelled check's fold still running holds off the next set's read`() {
        val folding = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val checks = Checks { setId ->
            if (setId == "set-1") {
                folding.complete(Unit)
                // Like a fold: it doesn't suspend, so cancelling its check can't stop it.
                release.await()
            }
            earned(workouts10())
        }
        checks.awards.awardCheckBudgetMsForTest = 60_000L
        try {
            checks.log("set-1")
            runBlocking { folding.await() }
            checks.awards.awardCheckBudgetMsForTest = 200L
            checks.log("set-2")
            // Set 2's read waits for set 1's fold until its budget runs out, and never starts.
            assertEquals(AwardCelebrations.Outcome.OVER_BUDGET, checks.nextOutcome())
            assertEquals(1, checks.reads.get())
        } finally {
            release.countDown()
        }
        joinChecksAndReads()
        assertEquals(1, checks.reads.get())
        assertTrue(checks.emitted.isEmpty())
        // Set 1's check was cancelled by set 2's: it reported nothing.
        assertTrue(checks.outcomes.tryReceive().isFailure)
    }

    @Test
    fun `another client's set celebrated after a newer kiosk set leaves that set's check alone`() {
        val release = CompletableDeferred<Unit>()
        val checks = Checks { release.await(); earned(workouts10()) }
        try {
            // The companion's set is saved first ...
            checks.awards.noteSetSaved("set-c")
            // ... then a kiosk set is saved and celebrated, and starts its check ...
            checks.log("set-k")
            val kioskCheck = checks.awards.jobForTest!!
            // ... and only then is the companion's set celebrated: its PR still shows, but it reads
            // nothing and cancels nothing.
            val event = checks.awards.emitForSavedSet(pr, "set-c")
            checks.awards.afterSetLogged(checks.toCheck("set-c", event))
            assertEquals(AwardCelebrations.Outcome.DROPPED, checks.nextOutcome())
            assertTrue(kioskCheck === checks.awards.jobForTest && kioskCheck.isActive)
        } finally {
            release.complete(Unit)
        }
        assertEquals(AwardCelebrations.Outcome.SHOWN, checks.nextOutcome())
        assertEquals(pr.copy(key = "set-c"), checks.emitted.first())
        assertEquals(listOf("set-c", "set-k"), checks.emitted.map { it.key })
        assertEquals(1, checks.reads.get())
    }

    @Test
    fun `another client's card celebrated after a newer kiosk set's card stays off, so that set's award still shows`() {
        val release = CompletableDeferred<Unit>()
        val checks = Checks { release.await(); earned(workouts10()) }
        try {
            // The companion's set is saved first, then a kiosk PR set is saved, shown and checked ...
            checks.awards.noteSetSaved("set-c")
            checks.log("set-k", pr)
            // ... and only then is the companion's set celebrated. Its card would replace set-k's, and
            // the overlay would then drop set-k's award as an earlier set's: it stays off.
            assertNull(checks.awards.emitForSavedSet(pr, "set-c"))
            checks.awards.afterSetLogged(checks.toCheck("set-c"))
            assertEquals(AwardCelebrations.Outcome.DROPPED, checks.nextOutcome())
        } finally {
            release.complete(Unit)
        }
        assertEquals(AwardCelebrations.Outcome.SHOWN, checks.nextOutcome())
        assertEquals(listOf("set-k", "set-k"), checks.emitted.map { it.key })
        assertEquals(
            listOf(PrCelebration.UpdateAction.SHOW, PrCelebration.UpdateAction.UPDATE_IN_PLACE),
            overlayActions(checks.emitted)
        )
        assertEquals(1, checks.reads.get())
    }

    @Test
    fun `another client's card celebrated after a newer set's award card stays off`() {
        val checks = Checks { earned(workouts10()) }
        // The companion's set is saved first, then a kiosk set with no PR is saved and its award shows ...
        checks.awards.noteSetSaved("set-c")
        checks.log("set-k")
        assertEquals(AwardCelebrations.Outcome.SHOWN, checks.nextOutcome())
        // ... and the companion's late card would replace that award card: it stays off.
        assertNull(checks.awards.emitForSavedSet(pr, "set-c"))
        assertEquals(listOf("set-k"), checks.emitted.map { it.key })
        assertEquals(1, checks.reads.get())
    }

    @Test
    fun `another client's card stays off a newer set's award card after a later set is saved with no card`() {
        val checks = Checks { earned(workouts10()) }
        // The companion's set is saved, then a kiosk set with no PR is saved and its award shows ...
        checks.awards.noteSetSaved("set-c")
        checks.log("set-k2")
        assertEquals(AwardCelebrations.Outcome.SHOWN, checks.nextOutcome())
        // ... then another kiosk set is saved with no card (its award check not started yet) ...
        assertNull(checks.awards.emitForSet(null, "set-k3"))
        // ... and the companion's late card would still replace set-k2's award card: it stays off.
        assertNull(checks.awards.emitForSavedSet(pr, "set-c"))
        assertEquals(listOf("set-k2"), checks.emitted.map { it.key })
        assertEquals(1, checks.reads.get())
    }

    @Test
    fun `another client's card still shows when only sets saved before it have shown`() {
        val checks = Checks { earned(workouts10()) }
        // A kiosk PR set shows first; only then is the companion's set saved, then a kiosk set with no card.
        assertEquals(pr.copy(key = "set-k1"), checks.awards.emitForSet(pr, "set-k1"))
        checks.awards.noteSetSaved("set-c")
        assertNull(checks.awards.emitForSet(null, "set-k2"))
        // Nothing saved after the companion's set has shown: its late card shows.
        assertEquals(pr.copy(key = "set-c"), checks.awards.emitForSavedSet(pr, "set-c"))
        assertEquals(listOf("set-k1", "set-c"), checks.emitted.map { it.key })
        assertEquals(0, checks.reads.get())
    }

    @Test
    fun `an older set whose check starts late never cancels a newer set's check`() {
        val release = CompletableDeferred<Unit>()
        val checks = Checks { release.await(); earned(workouts10()) }
        try {
            // Set 1 is decided, then set 2 (another client) is decided and starts its check first ...
            checks.awards.emitForSet(null, "set-1")
            checks.awards.emitForSet(null, "set-2")
            checks.awards.afterSetLogged(checks.toCheck("set-2"))
            val second = checks.awards.jobForTest!!
            // ... and set 1's log only now reaches its check: it starts nothing and leaves set 2's alone.
            checks.awards.afterSetLogged(checks.toCheck("set-1"))
            assertEquals(AwardCelebrations.Outcome.DROPPED, checks.nextOutcome())
            assertTrue(second === checks.awards.jobForTest && second.isActive)
        } finally {
            release.complete(Unit)
        }
        assertEquals(AwardCelebrations.Outcome.SHOWN, checks.nextOutcome())
        assertEquals(listOf("set-2"), checks.emitted.map { it.key })
        assertEquals(1, checks.reads.get())
    }

    @Test
    fun `a result after the workout changed or the kiosk locked shows nothing`() {
        val release = CompletableDeferred<Unit>()
        val checks = Checks { release.await(); earned(workouts10()) }
        try {
            checks.log("set-1", pr)
            checks.showable = false
        } finally {
            release.complete(Unit)
        }
        assertEquals(AwardCelebrations.Outcome.DROPPED, checks.nextOutcome())
        assertEquals(listOf<PrCelebration.Event>(pr.copy(key = "set-1")), checks.emitted)
    }

    @Test
    fun `a set whose workout ended, or the kiosk locked, before its check starts reads nothing`() {
        val checks = Checks { earned(workouts10()) }
        checks.showable = false
        checks.log("set-1", pr)
        assertEquals(AwardCelebrations.Outcome.DROPPED, checks.nextOutcome())
        assertEquals(0, checks.reads.get())
        assertNull(checks.awards.jobForTest)
        assertEquals(listOf<PrCelebration.Event>(pr.copy(key = "set-1")), checks.emitted)
    }

    // --- Real sets, through the repository -------------------------------------------------------

    /** A repository on an in-memory database: Alex and Taylor (Monday weeks) and Bench Press. */
    private inner class Kiosk {
        private val dir: File = Files.createTempDirectory("swonal-award-celebration-test-").toFile().also { tempDirs += it }
        val prefs = SwonalPreferences(testContext(dir))
        val repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        val effects = CopyOnWriteArrayList<KioskEffect>()
        val outcomes = Channel<AwardCelebrations.Outcome>(Channel.UNLIMITED)
        val awardReads = AtomicInteger()

        init {
            scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                repo.effectsFlow.collect { effects += it }
            }
            repo.awardCelebrations.afterAwardCheckForTest = { outcomes.trySend(it) }
            // A slow test machine must not turn a real read into OVER_BUDGET; the budget test sets its own.
            repo.awardCelebrations.awardCheckBudgetMsForTest = 60_000L
            runBlocking {
                repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
                exec("UPDATE users SET week_start = ${Calendar.MONDAY} WHERE id IN ('$ALEX', '$TAYLOR')")
                repo.refreshAppState()
            }
        }

        fun exec(sql: String) = runBlocking { repo.localDb.withDb { it.execSQL(sql) } }

        /**
         * Nine earlier workouts of Alex (bench, [weightLb] × 5), all on Tuesday 4 March 2025 at explicit
         * times (some stored with an offset), then a new empty workout, active now. Its first set makes
         * it Alex's 10th workout (Workouts: 10, 25 points), after more than four empty weeks (Comeback,
         * 25 points). The score before that set is 10 (Workouts: 1).
         */
        fun nineEarlierWorkouts(weightLb: Double): String = runBlocking {
            val engine = repo.localEngine
            for (i in 1..9) {
                val session = engine.createSession(ALEX, null)
                val set = engine.logSet(
                    sessionId = session.id, userId = ALEX, exerciseId = BENCH, setNumber = 1,
                    mode = "standard", weightLb = weightLb, repsCompleted = 5, restSeconds = 0
                )
                val started = if (i % 2 == 0) {
                    String.format(Locale.US, "2025-03-04T10:%02d:00.000-05:00", i)
                } else {
                    String.format(Locale.US, "2025-03-04T15:%02d:00.000Z", i)
                }
                val logged = String.format(Locale.US, "2025-03-04T15:%02d:30.000Z", i)
                exec("UPDATE workout_sessions SET started_at = '$started' WHERE id = '${session.id}'")
                exec("UPDATE set_logs SET timestamp = '$logged' WHERE id = '${set.setLog.id}'")
                exec(
                    "UPDATE pr_events SET achieved_at = '$logged', achieved_at_ms = ${IsoTime.parseUtcMs(logged)} " +
                        "WHERE set_log_id = '${set.setLog.id}'"
                )
            }
            val today = engine.createSession(ALEX, null)
            repo.refreshAppState()
            assertEquals(today.id, repo.uiStateFlow.value.sessionState.activeSessionId)
            today.id
        }

        fun nextOutcome(): AwardCelebrations.Outcome = runBlocking { outcomes.receive() }

        fun celebrations() = effects.filterIsInstance<KioskEffect.CelebratePr>().map { it.event }

        fun alexAccent() = repo.uiStateFlow.value.users.first { it.id == ALEX }.accentColor

        /**
         * Alex's set as the companion logs it through the embedded API's set route: saved by
         * [SwonalRepository.logRemoteSet] (under logSetMutex), then [SwonalRepository.noteSetLoggedElsewhere].
         */
        fun companionSet(sessionId: String, weightLb: Double, locked: Boolean = false, setNumber: Int = 1): SetLogResponse {
            val res = savedByCompanion(sessionId, weightLb, setNumber)
            repo.noteSetLoggedElsewhere(res, locked)
            return res
        }

        /** Alex's set saved as the companion's is ([SwonalRepository.logRemoteSet]), not yet celebrated. */
        fun savedByCompanion(sessionId: String, weightLb: Double, setNumber: Int = 1): SetLogResponse = runBlocking {
            repo.logRemoteSet(sessionId, BENCH, ALEX, setNumber = setNumber) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = BENCH, setNumber = setNumber,
                    mode = "standard", weightLb = weightLb, repsCompleted = 5, restSeconds = 0, remote = true
                )
            }.getOrThrow()
        }

        /** Work-In with Alex and Taylor. */
        fun partnerMode() = runBlocking {
            repo.localEngine.setPartnerMode(true, listOf(ALEX, TAYLOR))
            repo.refreshAppState()
        }

        /** Every award read the database runs (still under its lock): [AwardCelebrations] reads nothing else. */
        fun countReads() {
            repo.localDb.afterAwardReadsForTest = { awardReads.incrementAndGet() }
        }

        /** The kiosk's set id: the newest set of [sessionId]. */
        fun loggedSetId(sessionId: String): String =
            runBlocking { repo.localEngine.listSessions(null).first { it.id == sessionId }.setLogs.single().id }
    }

    private fun awardCard(setId: String, accent: String, lifterName: String? = null) = PrCelebration.Award(
        title = "10 workouts done", points = 25, moreCount = 1, scoreFrom = 10, scoreTo = 60,
        big = true, lifterName = lifterName, accentHex = accent, key = setId
    )

    @Test
    fun `a kiosk set that makes the 10th workout celebrates the award`() {
        val kiosk = Kiosk()
        val today = kiosk.nineEarlierWorkouts(weightLb = 50.0)
        kiosk.repo.logCompletedSet(5) // 25 lb: no PR, not a first time
        assertEquals(AwardCelebrations.Outcome.SHOWN, kiosk.nextOutcome())
        val setId = kiosk.loggedSetId(today)
        assertEquals(listOf<PrCelebration.Event>(awardCard(setId, kiosk.alexAccent())), kiosk.celebrations())
    }

    @Test
    fun `a kiosk PR set celebrates the PR at once, then gains the award line in place`() {
        val kiosk = Kiosk()
        val today = kiosk.nineEarlierWorkouts(weightLb = 20.0)
        kiosk.repo.logCompletedSet(5) // 25 lb beats 20 lb
        assertEquals(AwardCelebrations.Outcome.SHOWN, kiosk.nextOutcome())
        val setId = kiosk.loggedSetId(today)
        val shown = kiosk.celebrations()
        assertEquals(2, shown.size, "shown: $shown")
        val prCard = shown[0] as PrCelebration.Celebrate
        assertEquals("New PR!", prCard.headline)
        assertEquals(setId, prCard.key)
        assertNull(prCard.award)
        assertEquals(prCard.copy(award = PrCelebration.AwardSummary("10 workouts done", 25, 1)), shown[1])
    }

    @Test
    fun `a kiosk award read held past the budget leaves only the PR`() {
        val kiosk = Kiosk()
        kiosk.nineEarlierWorkouts(weightLb = 20.0)
        // Holds the read under the database lock until released (the budget may also end it earlier,
        // while it still waits for the lock: either way it is past the budget).
        val release = CompletableDeferred<Unit>()
        kiosk.repo.localDb.afterAwardReadsForTest = { runBlocking { release.await() } }
        kiosk.repo.awardCelebrations.awardCheckBudgetMsForTest = 200L
        try {
            kiosk.repo.logCompletedSet(5)
            assertEquals(AwardCelebrations.Outcome.OVER_BUDGET, kiosk.nextOutcome())
            val shown = kiosk.celebrations()
            assertEquals(1, shown.size, "shown: $shown")
            assertNull((shown.single() as PrCelebration.Celebrate).award)
        } finally {
            release.complete(Unit)
        }
        runBlocking {
            kiosk.repo.awardCelebrations.jobForTest!!.join()
            // The held read's SQL is done once the database lock is free again: still only the PR.
            kiosk.repo.localDb.withDb { }
        }
        assertEquals(1, kiosk.celebrations().size)
    }

    @Test
    fun `an ordinary companion set that earns an award celebrates it`() {
        val kiosk = Kiosk()
        val today = kiosk.nineEarlierWorkouts(weightLb = 50.0)
        val res = kiosk.companionSet(today, weightLb = 25.0)
        assertFalse(res.newPr)
        assertFalse(res.firstTime)
        assertEquals(AwardCelebrations.Outcome.SHOWN, kiosk.nextOutcome())
        assertEquals(listOf<PrCelebration.Event>(awardCard(res.setLog.id, kiosk.alexAccent())), kiosk.celebrations())
    }

    @Test
    fun `a companion PR set that earns an award gains the award line in place`() {
        val kiosk = Kiosk()
        val today = kiosk.nineEarlierWorkouts(weightLb = 20.0)
        val res = kiosk.companionSet(today, weightLb = 25.0)
        assertTrue(res.newPr)
        assertEquals(AwardCelebrations.Outcome.SHOWN, kiosk.nextOutcome())
        val shown = kiosk.celebrations()
        assertEquals(2, shown.size, "shown: $shown")
        val prCard = shown[0] as PrCelebration.Celebrate
        assertEquals(res.setLog.id, prCard.key)
        assertNull(prCard.award)
        assertEquals(prCard.copy(award = PrCelebration.AwardSummary("10 workouts done", 25, 1)), shown[1])
    }

    @Test
    fun `in partner mode the award card names the lifter`() {
        val kiosk = Kiosk()
        val today = kiosk.nineEarlierWorkouts(weightLb = 50.0)
        kiosk.partnerMode()
        val res = kiosk.companionSet(today, weightLb = 25.0)
        assertEquals(ALEX, res.setLog.userId)
        assertEquals(AwardCelebrations.Outcome.SHOWN, kiosk.nextOutcome())
        assertEquals(
            listOf<PrCelebration.Event>(awardCard(res.setLog.id, kiosk.alexAccent(), lifterName = "Alex")),
            kiosk.celebrations()
        )
    }

    @Test
    fun `a companion set added to another workout, or logged while locked, checks nothing`() {
        val kiosk = Kiosk()
        val today = kiosk.nineEarlierWorkouts(weightLb = 50.0)
        kiosk.countReads()
        val older = runBlocking { kiosk.repo.localEngine.listSessions(null).first { it.id != today }.id }
        val backDated = kiosk.companionSet(older, weightLb = 25.0)
        assertEquals(older, backDated.setLog.sessionId)
        assertNull(kiosk.repo.awardCelebrations.jobForTest)

        kiosk.companionSet(today, weightLb = 25.0, locked = true)
        assertNull(kiosk.repo.awardCelebrations.jobForTest)
        assertEquals(0, kiosk.awardReads.get())
        assertTrue(kiosk.celebrations().isEmpty())
    }

    @Test
    fun `a companion set celebrated only after a newer kiosk set reads nothing for itself`() {
        val kiosk = Kiosk()
        val today = kiosk.nineEarlierWorkouts(weightLb = 50.0)
        // Saved first (it makes the 10th workout), but celebrated only after the kiosk's next set.
        val companion = kiosk.savedByCompanion(today, weightLb = 25.0)
        kiosk.repo.logCompletedSet(5)
        // The kiosk set's own check: the workout's awards came with the companion's set.
        assertEquals(AwardCelebrations.Outcome.NONE, kiosk.nextOutcome())
        kiosk.countReads()
        kiosk.repo.noteSetLoggedElsewhere(companion, kioskLocked = false)
        assertEquals(AwardCelebrations.Outcome.DROPPED, kiosk.nextOutcome())
        assertEquals(0, kiosk.awardReads.get())
        assertTrue(kiosk.celebrations().isEmpty())
    }

    @Test
    fun `an ordinary set that earns nothing new reads its awards and shows nothing`() {
        val kiosk = Kiosk()
        val today = kiosk.nineEarlierWorkouts(weightLb = 50.0)
        kiosk.companionSet(today, weightLb = 25.0)
        assertEquals(AwardCelebrations.Outcome.SHOWN, kiosk.nextOutcome())
        kiosk.countReads()
        // The workout's 10th-workout and Comeback awards came with its first set.
        val second = kiosk.companionSet(today, weightLb = 25.0, setNumber = 2)
        assertFalse(second.newPr)
        assertFalse(second.firstTime)
        assertEquals(AwardCelebrations.Outcome.NONE, kiosk.nextOutcome())
        assertEquals(1, kiosk.awardReads.get())
        assertEquals(1, kiosk.celebrations().size)
    }

    private class MemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { data.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: File): Context {
        val prefs = MemoryPrefs()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        const val ALEX = "u-alex"
        const val TAYLOR = "u-taylor"
        const val BENCH = "ex-bench"
        const val WORKOUT = "w-today"
        const val ACCENT = "#FF007A"
        /** As `PrCelebrationOverlay`'s: how many replaced keys it remembers. */
        const val OVERLAY_EARLIER_KEYS = 8

        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
                { "id": "u-taylor", "name": "Taylor", "avatarColor": "#22C55E", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()
    }
}
