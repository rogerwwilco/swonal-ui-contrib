package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.ExerciseCatalog
import com.swonal.kiosk.db.history.editHistorySet
import com.swonal.kiosk.db.history.prEventsForSession
import com.swonal.kiosk.model.PrHit
import com.swonal.kiosk.model.SetLogResponse
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.ui.history.PrCelebration
import androidx.sqlite.execSQL
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** PR 13: a set the companion logs (embedded API) celebrates like one logged on the kiosk. */
class CompanionPrCelebrationTest {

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

    private val seedJson = File("src/main/assets/seed/seed_catalog.json").readText()

    /** Built-in exercises from packages/catalog (the APK gets a copy at build time). */
    private fun loadCatalog() = ExerciseCatalog.load(
        File("../../catalog/exercises.json").readText(),
        File("../../catalog/legacy-seed.json").readText()
    )

    /**
     * Sets saved in one millisecond replay in set-id order (random): dates [setLogId] (and its PR
     * event) to a fixed past [second], so a set saved later always replays after it. No sleeps.
     */
    private suspend fun pinToSecond(repo: SwonalRepository, setLogId: String, second: Int) {
        val iso = String.format(java.util.Locale.US, "2026-01-01T00:00:%02d.000Z", second)
        repo.localDb.withDb { c ->
            c.execSQL("UPDATE set_logs SET timestamp = '$iso' WHERE id = '$setLogId'")
            c.execSQL("UPDATE pr_events SET achieved_at = '$iso', achieved_at_ms = ${IsoTime.parseUtcMs(iso)} WHERE set_log_id = '$setLogId'")
        }
    }

    /** The PRs (not first sets) the PR log holds for workout [sessionId]: what its summary lists. */
    private suspend fun workoutPrs(repo: SwonalRepository, sessionId: String) =
        repo.localDb.prEventsForSession(sessionId).filterNot { it.isFirst }

    @Test
    fun `companion sets get the first-time note, then a PR celebration that joins the summary`() {
        val tempDir = Files.createTempDirectory("swonal-companion-pr-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        // PR and first-time celebrations alone: these sets' awards are AwardCelebrationTest's.
        repo.awardCelebrations.skipChecksForTest = true
        val effects = Collections.synchronizedList(mutableListOf<KioskEffect>())
        val collector = scope.launch(Dispatchers.Unconfined) { repo.effectsFlow.collect { effects += it } }
        try {
            runBlocking {
                val engine = repo.localEngine
                engine.initialize(seedJson, includeDemoUsersAndRoutines = true, catalog = loadCatalog())
                val users = engine.listUsers()
                val alex = users.first { it.name == "Alex" }.id
                val taylor = users.first { it.name == "Taylor" }.id
                val bench = engine.getAppState(daemonConnected = false).exercises.first { it.name == "Bench Press" }.id
                val session = engine.createSession(alex, null)
                engine.setPartnerMode(true, listOf(alex, taylor))
                repo.refreshAppState()
                var second = 0
                fun log(user: String, w: Double, reps: Int, locked: Boolean = false) = runBlocking {
                    val res = engine.logSet(sessionId = session.id, userId = user, exerciseId = bench,
                        setNumber = 1, mode = "standard", weightLb = w, repsCompleted = reps, restSeconds = 0)
                    pinToSecond(repo, res.setLog.id, ++second)
                    repo.refreshAppState()
                    repo.noteSetLoggedElsewhere(res, kioskLocked = locked)
                    res
                }
                fun celebrations() = effects.filterIsInstance<KioskEffect.CelebratePr>().map { it.event }

                val first = log(alex, 100.0, 8)
                assertEquals(listOf<PrCelebration.Event>(PrCelebration.FirstTime("First time for Alex! Bench Press", "#FF007A", key = first.setLog.id)), celebrations())

                log(alex, 90.0, 5) // ordinary set: nothing
                assertEquals(1, celebrations().size)

                log(alex, 110.0, 8)
                val pr = celebrations().last() as PrCelebration.Celebrate
                assertEquals("New PR for Alex!", pr.headline)
                assertEquals("Bench Press · 110 lb × 8 · +10 lb", pr.detail)

                assertEquals(listOf(bench to alex), workoutPrs(repo, session.id).map { it.exerciseId to it.userId })
                assertTrue(effects.none { it is KioskEffect.ShowMessage })

                // Locked kiosk: nothing shown or announced, but the PR still joins the workout's summary.
                val shown = celebrations().size
                log(alex, 120.0, 8, locked = true)
                assertEquals(shown, celebrations().size)
                assertEquals(2, workoutPrs(repo, session.id).size)

                // The router's path: unlocked throughout, the PR celebrates ...
                var lockedNow = false
                fun logViaRouter(w: Double, lockDuringWrite: Boolean) = runBlocking {
                    repo.logSetFromCompanion({ lockedNow }) {
                        val res = engine.logSet(sessionId = session.id, userId = alex, exerciseId = bench,
                            setNumber = 1, mode = "standard", weightLb = w, repsCompleted = 8, restSeconds = 0)
                        pinToSecond(repo, res.setLog.id, ++second)
                        if (lockDuringWrite) lockedNow = true
                        // As logRemoteSet does after the save: the refresh clears the lock flag.
                        repo.refreshAppState()
                        res
                    }
                }
                val beforeRouter = celebrations().size
                logViaRouter(125.0, lockDuringWrite = false)
                assertEquals(beforeRouter + 1, celebrations().size)
                // ... but a lock that engages while the set is written: nothing shown or announced,
                // though the PR still joins the summary.
                logViaRouter(130.0, lockDuringWrite = true)
                assertEquals(beforeRouter + 1, celebrations().size)
                assertEquals(4, workoutPrs(repo, session.id).size)
                lockedNow = false

                // A heavier set added to an older, non-active workout: no overlay, not in this summary.
                val before = celebrations().size
                val old = engine.createSession(taylor, null) // becomes the active one ...
                engine.createSession(alex, null)              // ... and is replaced: "old" is not active
                repo.refreshAppState()
                val backDated = engine.logSet(sessionId = old.id, userId = alex, exerciseId = bench,
                    setNumber = 1, mode = "standard", weightLb = 150.0, repsCompleted = 8, restSeconds = 0)
                assertTrue(backDated.newPr)
                repo.refreshAppState()
                repo.noteSetLoggedElsewhere(backDated, kioskLocked = false)
                assertEquals(before, celebrations().size)
                assertEquals(4, workoutPrs(repo, session.id).size)
            }
        } finally {
            collector.cancel()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `a companion PR saved just before Finish is in that workout's summary`() {
        val tempDir = Files.createTempDirectory("swonal-companion-pr-finish-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        val effects = Collections.synchronizedList(mutableListOf<KioskEffect>())
        val collector = scope.launch(Dispatchers.Unconfined) { repo.effectsFlow.collect { effects += it } }
        try {
            runBlocking {
                val engine = repo.localEngine
                engine.initialize(seedJson, includeDemoUsersAndRoutines = true, catalog = loadCatalog())
                val alex = engine.listUsers().first { it.name == "Alex" }.id
                val bench = engine.getAppState(daemonConnected = false).exercises.first { it.name == "Bench Press" }.id
                val session = engine.createSession(alex, null)
                repo.refreshAppState()
                fun save(w: Double) = runBlocking {
                    engine.logSet(sessionId = session.id, userId = alex, exerciseId = bench,
                        setNumber = 1, mode = "standard", weightLb = w, repsCompleted = 8, restSeconds = 0)
                }
                val first = save(100.0) // the lifter's first set
                pinToSecond(repo, first.setLog.id, 1) // so the 110 lb set replays after it
                repo.noteSetLoggedElsewhere(first, kioskLocked = false)
                val finished = CompletableDeferred<Unit>()
                repo.afterFinishWorkoutForTest = { finished.complete(Unit) }
                repo.logSetFromCompanion({ false }) {
                    val res = save(110.0)
                    assertTrue(res.newPr)
                    // The lifter taps Finish while logRemoteSet refreshes app state after the save.
                    repo.finishWorkout()
                    withTimeout(10_000) { finished.await() }
                    res
                }
                val summary = effects.filterIsInstance<KioskEffect.ShowWorkoutSummary>().single()
                assertEquals(session.id, summary.session.id)
                assertEquals(listOf("Bench Press"), summary.prHits.map { it.exerciseName })
                // No overlay for a workout already finished.
                assertTrue(effects.none { it is KioskEffect.CelebratePr && it.event is PrCelebration.Celebrate })
            }
        } finally {
            repo.afterFinishWorkoutForTest = null
            collector.cancel()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `a companion PR saved while a client's Finish fails stays in the workout's summary`() {
        val tempDir = Files.createTempDirectory("swonal-companion-pr-remote-finish-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        val effects = Collections.synchronizedList(mutableListOf<KioskEffect>())
        val collector = scope.launch(Dispatchers.Unconfined) { repo.effectsFlow.collect { effects += it } }
        try {
            runBlocking {
                val engine = repo.localEngine
                engine.initialize(seedJson, includeDemoUsersAndRoutines = true, catalog = loadCatalog())
                val alex = engine.listUsers().first { it.name == "Alex" }.id
                val bench = engine.getAppState(daemonConnected = false).exercises.first { it.name == "Bench Press" }.id
                val session = engine.createSession(alex, null)
                repo.refreshAppState()
                suspend fun save(w: Double) =
                    engine.logSet(sessionId = session.id, userId = alex, exerciseId = bench,
                        setNumber = 1, mode = "standard", weightLb = w, repsCompleted = 8, restSeconds = 0)
                val first = save(100.0) // the lifter's first set
                pinToSecond(repo, first.setLog.id, 1) // so the 110 lb set replays after it
                repo.noteSetLoggedElsewhere(first, kioskLocked = false)

                // A client's Finish has left the workout but not completed it: the companion saves a
                // PR right then, and the completion write then fails (a SQLite error).
                repo.afterRemoteFinishCommitForTest = {
                    repo.logSetFromCompanion({ false }) {
                        val res = save(110.0)
                        assertTrue(res.newPr)
                        repo.refreshAppState()
                        res
                    }
                    repo.localDb.withDb {
                        it.execSQL(
                            "CREATE TRIGGER fail_complete BEFORE UPDATE ON workout_sessions " +
                                "BEGIN SELECT RAISE(ABORT, 'disk I/O error'); END"
                        )
                    }
                }
                val thrown = runCatching { repo.completeSessionUnlessLoaded(session.id) }.exceptionOrNull()
                assertTrue(thrown != null, "the completion write did not fail")
                repo.afterRemoteFinishCommitForTest = null
                assertEquals(session.id, repo.uiStateFlow.value.sessionState.activeSessionId, "the workout was not put back")
                repo.localDb.withDb { it.execSQL("DROP TRIGGER fail_complete") }

                // The kiosk's Finish of the workout that was put back lists the PR.
                val finished = CompletableDeferred<Unit>()
                repo.afterFinishWorkoutForTest = { finished.complete(Unit) }
                repo.finishWorkout()
                withTimeout(10_000) { finished.await() }
                val summary = effects.filterIsInstance<KioskEffect.ShowWorkoutSummary>().single()
                assertEquals(session.id, summary.session.id)
                assertEquals(listOf("Bench Press"), summary.prHits.map { it.exerciseName })
            }
        } finally {
            repo.afterRemoteFinishCommitForTest = null
            repo.afterFinishWorkoutForTest = null
            collector.cancel()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    /**
     * One lifter's open workout, its first set saved (no PR yet). [run] gets the repo, the effects
     * emitted, the workout's id and [Ctx] helpers. Test hooks are cleared afterwards.
     */
    private class Ctx(
        val repo: SwonalRepository,
        val effects: MutableList<KioskEffect>,
        val sessionId: String,
        val alex: String,
        val bench: String
    ) {
        /** The companion saves a [w] lb × 8 set to [session] (a PR above 100 lb), as the router does. */
        suspend fun companionSet(w: Double, session: String = sessionId) =
            repo.logSetFromCompanion({ false }) {
                val res = repo.localEngine.logSet(sessionId = session, userId = alex, exerciseId = bench,
                    setNumber = 1, mode = "standard", weightLb = w, repsCompleted = 8, restSeconds = 0)
                repo.refreshAppState()
                res
            }

        /** The workout's completion writes fail until [allowWrites]. */
        suspend fun failWrites() = repo.localDb.withDb {
            it.execSQL("CREATE TRIGGER fail_complete BEFORE UPDATE ON workout_sessions BEGIN SELECT RAISE(ABORT, 'disk I/O error'); END")
        }

        suspend fun allowWrites() = repo.localDb.withDb { it.execSQL("DROP TRIGGER IF EXISTS fail_complete") }

        /** The kiosk's Finish of the workout it shows; returns its summary. */
        suspend fun kioskFinish(): KioskEffect.ShowWorkoutSummary {
            val finished = CompletableDeferred<Unit>()
            repo.afterFinishWorkoutForTest = { finished.complete(Unit) }
            repo.finishWorkout()
            withTimeout(10_000) { finished.await() }
            return effects.filterIsInstance<KioskEffect.ShowWorkoutSummary>().last()
        }

        /** What a server session_state (or the session mirror) shows: [sessionId] active, or none. */
        fun showSession(id: String?) = repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeSessionId = id))
        )
    }

    private fun withWorkout(name: String, run: suspend Ctx.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-companion-pr-$name-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val repo = SwonalRepository(
            prefs = SwonalPreferences(testContext(tempDir)),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:9" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        val effects = Collections.synchronizedList(mutableListOf<KioskEffect>())
        val collector = scope.launch(Dispatchers.Unconfined) { repo.effectsFlow.collect { effects += it } }
        try {
            runBlocking {
                val engine = repo.localEngine
                engine.initialize(seedJson, includeDemoUsersAndRoutines = true, catalog = loadCatalog())
                val alex = engine.listUsers().first { it.name == "Alex" }.id
                val bench = engine.getAppState(daemonConnected = false).exercises.first { it.name == "Bench Press" }.id
                val session = engine.createSession(alex, null)
                repo.refreshAppState()
                val first = engine.logSet(sessionId = session.id, userId = alex, exerciseId = bench,
                    setNumber = 1, mode = "standard", weightLb = 100.0, repsCompleted = 8, restSeconds = 0)
                pinToSecond(repo, first.setLog.id, 1) // so a heavier set replays after it
                repo.noteSetLoggedElsewhere(first, kioskLocked = false)
                Ctx(repo, effects, session.id, alex, bench).run()
            }
        } finally {
            repo.afterRemoteFinishCommitForTest = null
            repo.beforePutBackUiForTest = null
            repo.afterFinishWorkoutForTest = null
            repo.completedPrHitsForTest = null
            repo.workoutPrLabelsForTest = null
            repo.beforeWorkoutPrReadForTest = null
            repo.beforeSummaryPrReadForTest = null
            collector.cancel()
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `a companion PR stays in the summary when a second client's Finish of the shown workout also fails`() =
        withWorkout("second-finish") {
            // A client's Finish has taken the workout: the companion saves a PR, a server
            // session_state shows the workout again, and a second Finish of it takes it from there.
            // Both completion writes fail.
            repo.afterRemoteFinishCommitForTest = {
                repo.afterRemoteFinishCommitForTest = null
                assertTrue(companionSet(110.0).newPr)
                showSession(sessionId)
                failWrites()
                assertTrue(runCatching { repo.completeSessionUnlessLoaded(sessionId) }.isFailure, "the second write did not fail")
            }
            assertTrue(runCatching { repo.completeSessionUnlessLoaded(sessionId) }.isFailure, "the first write did not fail")
            allowWrites()
            assertEquals(sessionId, repo.uiStateFlow.value.sessionState.activeSessionId, "the workout was not put back")

            val summary = kioskFinish()
            assertEquals(sessionId, summary.session.id)
            assertEquals(listOf("Bench Press"), summary.prHits.map { it.exerciseName })
        }

    @Test
    fun `a companion PR stays in the summary when the mirror shows the workout before a failed Finish puts it back`() =
        withWorkout("mirror-first") {
            repo.afterRemoteFinishCommitForTest = {
                assertTrue(companionSet(110.0).newPr)
                failWrites()
            }
            // The engine has the workout back; the session mirror shows it before the put-back does.
            repo.beforePutBackUiForTest = {
                repo.handleServerMessageForTest(WsInboundMessage.SessionStateUpdate(repo.localEngine.getSessionState()))
            }
            assertTrue(runCatching { repo.completeSessionUnlessLoaded(sessionId) }.isFailure, "the write did not fail")
            repo.afterRemoteFinishCommitForTest = null
            repo.beforePutBackUiForTest = null
            allowWrites()
            assertEquals(sessionId, repo.uiStateFlow.value.sessionState.activeSessionId, "the workout was not put back")

            val summary = kioskFinish()
            assertEquals(sessionId, summary.session.id)
            assertEquals(listOf("Bench Press"), summary.prHits.map { it.exerciseName })
        }

    @Test
    fun `a companion PR of a workout a client finished is not in the next workout's summary`() =
        withWorkout("next-workout") {
            assertTrue(companionSet(110.0).newPr)
            val done = repo.completeSessionUnlessLoaded(sessionId)
            assertTrue(done is SwonalRepository.RemoteFinish.Completed, "the client's Finish: $done")

            // A client starts the next Free Lift session; the lifter logs a set in it and taps Finish.
            val next = repo.createSessionUnlessLoaded(alex, null)
            assertTrue(next is SwonalRepository.RemoteStart.Created, "the client's start: $next")
            val nextId = (next as SwonalRepository.RemoteStart.Created).session.id
            repo.refreshAppState()
            assertEquals(nextId, repo.uiStateFlow.value.sessionState.activeSessionId)
            assertTrue(!companionSet(50.0, session = nextId).newPr)

            val summary = kioskFinish()
            assertEquals(nextId, summary.session.id)
            assertEquals(emptyList<String>(), summary.prHits.map { it.exerciseName })
        }

    @Test
    fun `a companion PR stays with a workout the kiosk didn't show yet when a client's Finish of it fails`() =
        withWorkout("engine-only") {
            // The engine has the workout active; the kiosk's copy doesn't show it yet.
            showSession(null)
            repo.afterRemoteFinishCommitForTest = {
                assertTrue(companionSet(110.0).newPr)
                failWrites()
            }
            assertTrue(runCatching { repo.completeSessionUnlessLoaded(sessionId) }.isFailure, "the write did not fail")
            repo.afterRemoteFinishCommitForTest = null
            allowWrites()
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the engine did not get the workout back")
            repo.refreshAppState() // the session mirror brings it to the kiosk's copy
            assertEquals(sessionId, repo.uiStateFlow.value.sessionState.activeSessionId)

            val summary = kioskFinish()
            assertEquals(sessionId, summary.session.id)
            assertEquals(listOf("Bench Press"), summary.prHits.map { it.exerciseName })
        }

    @Test
    fun `a companion PR saved just before the kiosk's Finish takes its summary is in it`() =
        withWorkout("finish-before-callback") {
            // The set and its PR are committed; the kiosk's Finish runs before the router's callback.
            var summary: KioskEffect.ShowWorkoutSummary? = null
            repo.logSetFromCompanion({ false }) {
                val res = repo.localEngine.logSet(sessionId = sessionId, userId = alex, exerciseId = bench,
                    setNumber = 1, mode = "standard", weightLb = 110.0, repsCompleted = 8, restSeconds = 0)
                assertTrue(res.newPr)
                summary = kioskFinish()
                repo.refreshAppState()
                res
            }
            assertEquals(sessionId, summary!!.session.id)
            assertEquals(listOf("Bench Press"), summary!!.prHits.map { it.exerciseName })
        }

    @Test
    fun `a companion PR saved just before a client's Finish completes the workout is published with it`() =
        withWorkout("remote-finish-before-callback") {
            val published = CompletableDeferred<List<PrHit>>()
            repo.completedPrHitsForTest = { id, hits -> if (id == sessionId) published.complete(hits) }
            // The set and its PR are committed; a client's Finish completes the workout before the router's callback.
            repo.logSetFromCompanion({ false }) {
                val res = repo.localEngine.logSet(sessionId = sessionId, userId = alex, exerciseId = bench,
                    setNumber = 1, mode = "standard", weightLb = 110.0, repsCompleted = 8, restSeconds = 0)
                assertTrue(res.newPr)
                val done = repo.completeSessionUnlessLoaded(sessionId)
                assertTrue(done is SwonalRepository.RemoteFinish.Completed, "the client's Finish: $done")
                repo.refreshAppState()
                res
            }
            assertEquals(listOf("Bench Press" to alex), withTimeout(10_000) { published.await() }.map { it.exerciseName to it.userId })
        }

    @Test
    fun `the kiosk's Finish publishes the workout's PRs`() =
        withWorkout("kiosk-finish-publish") {
            val published = CompletableDeferred<List<PrHit>>()
            repo.completedPrHitsForTest = { id, hits -> if (id == sessionId) published.complete(hits) }
            val nostrLabels = CompletableDeferred<List<String>>()
            repo.workoutPrLabelsForTest = { id, labels -> if (id == sessionId) nostrLabels.complete(labels) }
            assertTrue(companionSet(110.0).newPr)
            // A partner's PR in the same workout (partner mode): Taylor's first set, then a heavier one.
            val taylor = repo.localEngine.listUsers().first { it.name == "Taylor" }.id
            val taylorFirst = repo.localEngine.logSet(sessionId = sessionId, userId = taylor, exerciseId = bench,
                setNumber = 1, mode = "standard", weightLb = 60.0, repsCompleted = 8, restSeconds = 0)
            pinToSecond(repo, taylorFirst.setLog.id, 1)
            assertTrue(repo.localEngine.logSet(sessionId = sessionId, userId = taylor, exerciseId = bench,
                setNumber = 2, mode = "standard", weightLb = 70.0, repsCompleted = 8, restSeconds = 0).newPr)
            // The summary lists the workout owner's PR only; the publish reads both.
            assertEquals(listOf("Bench Press" to alex), kioskFinish().prHits.map { it.exerciseName to it.userId })
            assertEquals(setOf(alex, taylor), withTimeout(10_000) { published.await() }.map { it.userId }.toSet())
            // Nostr: only the completing lifter's own PRs, as labels.
            assertEquals(listOf("Bench Press: 139 lb 1RM"), withTimeout(10_000) { nostrLabels.await() })
            // Home Assistant: the count of every PR in the workout.
            val haEvent = withTimeout(10_000) {
                var found: JsonObject? = null
                while (found == null) {
                    found = repo.localHaClient.getStatus().recentEvents.firstOrNull {
                        it["event"]?.jsonPrimitive?.content == "workout_completed" &&
                            it["payload"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.content == sessionId &&
                            it["payload"]?.jsonObject?.containsKey("prCount") == true
                    }
                    if (found == null) delay(20)
                }
                found!!
            }
            assertEquals(2, haEvent["payload"]!!.jsonObject["prCount"]!!.jsonPrimitive.int)
        }

    @Test
    fun `a companion PR saved to a workout after it completed is in neither its summary nor its publish`() =
        withWorkout("after-completion") {
            val published = CompletableDeferred<List<PrHit>>()
            repo.completedPrHitsForTest = { id, hits -> if (id == sessionId) published.complete(hits) }
            // A PR committed before the completion counts.
            val before = companionSet(110.0)
            assertTrue(before.newPr)
            pinToSecond(repo, before.setLog.id, 2) // so the later set replays after it
            // The companion saves a heavier set to the finished workout once its completion is
            // saved, before either read of its PRs (the summary's and the publish's) runs.
            val lateLogged = Mutex()
            var late: SetLogResponse? = null
            repo.beforeWorkoutPrReadForTest = { id ->
                lateLogged.withLock {
                    if (id == sessionId && late == null) {
                        late = repo.localEngine.logSet(sessionId = sessionId, userId = alex, exerciseId = bench,
                            setNumber = 1, mode = "standard", weightLb = 120.0, repsCompleted = 8, restSeconds = 0)
                    }
                }
            }
            val summary = kioskFinish()
            val hits = withTimeout(10_000) { published.await() }
            repo.beforeWorkoutPrReadForTest = null
            assertTrue(late!!.newPr, "the late set was not a PR")
            assertTrue(workoutPrs(repo, sessionId).any { it.setLogId == late!!.setLog.id }, "the late PR is not in the PR log")
            // The summary and the publish list the same PRs: the completed workout's, not the late one.
            assertEquals(listOf(110.0), summary.prHits.map { it.weightLb })
            assertEquals(listOf(110.0), hits.map { it.weightLb })
        }

    @Test
    fun `the kiosk's summary and the publish list the same PRs when History edits a set between them`() =
        withWorkout("one-read") {
            val published = CompletableDeferred<List<PrHit>>()
            repo.completedPrHitsForTest = { id, hits -> if (id == sessionId) published.complete(hits) }
            val pr = companionSet(110.0)
            assertTrue(pr.newPr)
            // History takes the PR set down to 90 lb (no longer a PR) once one of the workout's PR
            // reads ran, before any other: one read of them serves both the summary and the publish.
            val reads = AtomicInteger()
            repo.beforeWorkoutPrReadForTest = { id ->
                if (id == sessionId && reads.incrementAndGet() == 2) {
                    repo.localDb.editHistorySet(pr.setLog.id, 90.0, null, activeSessionId = null)
                }
            }
            val summary = kioskFinish()
            val hits = withTimeout(10_000) { published.await() }
            repo.beforeWorkoutPrReadForTest = null
            assertEquals(summary.prHits, hits)
            assertEquals(listOf(110.0), summary.prHits.map { it.weightLb })
            assertEquals(1, reads.get(), "the workout's PRs were read more than once")
        }

    @Test
    fun `a second completion of the workout with a late PR leaves it out of the kiosk's summary`() =
        withWorkout("second-completion") {
            val before = companionSet(110.0)
            assertTrue(before.newPr)
            pinToSecond(repo, before.setLog.id, 2) // so the later set replays after it
            // Once the kiosk's Finish completed the workout, the companion saves a heavier set to it
            // and a client's retry completes it again: that completion includes the late set.
            var late: SetLogResponse? = null
            repo.beforeSummaryPrReadForTest = { completed ->
                if (completed.id == sessionId && late == null) {
                    late = repo.localEngine.logSet(sessionId = sessionId, userId = alex, exerciseId = bench,
                        setNumber = 1, mode = "standard", weightLb = 120.0, repsCompleted = 8, restSeconds = 0)
                    val again = repo.localEngine.completeSession(sessionId)
                    assertTrue(again!!.setLogs.any { it.id == late!!.setLog.id }, "the second completion left out the late set")
                }
            }
            val summary = kioskFinish()
            repo.beforeSummaryPrReadForTest = null
            assertTrue(late!!.newPr, "the late set was not a PR")
            // The summary lists the PRs of the sets its own completion saved, as its totals count them.
            assertTrue(summary.session.setLogs.none { it.id == late!!.setLog.id }, "the summary's workout has the late set")
            assertEquals(listOf(110.0), summary.prHits.map { it.weightLb })
        }

    @Test
    fun `another completion and a History edit before the kiosk's summary leave it listing what the publish did`() =
        withWorkout("overlapping-completion") {
            val published = CompletableDeferred<List<PrHit>>()
            repo.completedPrHitsForTest = { id, hits -> if (id == sessionId) published.complete(hits) }
            val pr = companionSet(110.0)
            assertTrue(pr.newPr)
            // Once the kiosk's Finish completed the workout and its publish read its PRs, a client
            // completes another workout, then History takes the PR set down to 90 lb (no longer a PR).
            var edited = false
            repo.beforeSummaryPrReadForTest = { completed ->
                if (completed.id == sessionId && !edited) {
                    edited = true
                    withTimeout(10_000) { published.await() }
                    val other = repo.localEngine.createSession(alex, null)
                    assertTrue(repo.localEngine.completeSession(other.id) != null, "the other workout did not complete")
                    repo.localDb.editHistorySet(pr.setLog.id, 90.0, null, activeSessionId = null)
                }
            }
            val summary = kioskFinish()
            repo.beforeSummaryPrReadForTest = null
            assertTrue(edited, "the summary's hook did not run")
            assertEquals(withTimeout(10_000) { published.await() }, summary.prHits)
            assertEquals(listOf(110.0), summary.prHits.map { it.weightLb })
        }

    @Test
    fun `many client completions and a History edit before the kiosk's summary leave it listing what the publish did`() =
        withWorkout("many-completions") {
            val published = CompletableDeferred<List<PrHit>>()
            repo.completedPrHitsForTest = { id, hits -> if (id == sessionId) published.complete(hits) }
            val pr = companionSet(110.0)
            assertTrue(pr.newPr)
            // Once the kiosk's Finish completed the workout and its publish read its PRs, clients
            // complete nine other workouts, then History takes the PR set down to 90 lb.
            var edited = false
            repo.beforeSummaryPrReadForTest = { completed ->
                if (completed.id == sessionId && !edited) {
                    edited = true
                    withTimeout(10_000) { published.await() }
                    repeat(9) {
                        val other = repo.localEngine.createSession(alex, null)
                        assertTrue(repo.localEngine.completeSession(other.id) != null, "another workout did not complete")
                    }
                    repo.localDb.editHistorySet(pr.setLog.id, 90.0, null, activeSessionId = null)
                }
            }
            val summary = kioskFinish()
            repo.beforeSummaryPrReadForTest = null
            assertTrue(edited, "the summary's hook did not run")
            assertEquals(withTimeout(10_000) { published.await() }, summary.prHits)
            assertEquals(listOf(110.0), summary.prHits.map { it.weightLb })
        }

    @Test
    fun `a second kiosk Finish of the workout before the first one's summary leaves that summary listing what its publish did`() =
        withWorkout("repeated-finish") {
            val published = CompletableDeferred<List<PrHit>>()
            repo.completedPrHitsForTest = { id, hits -> if (id == sessionId) published.complete(hits) }
            val pr = companionSet(110.0)
            assertTrue(pr.newPr)
            val finishes = AtomicInteger()
            val secondDone = CompletableDeferred<Unit>()
            val bothDone = CompletableDeferred<Unit>()
            repo.afterFinishWorkoutForTest = {
                when (finishes.incrementAndGet()) {
                    1 -> secondDone.complete(Unit)
                    2 -> bothDone.complete(Unit)
                }
            }
            // Once the first Finish completed the workout and its publish read its PRs, a stale
            // session_state shows the workout again and a second Finish completes it and shows its
            // summary. Then History takes the PR set down to 90 lb, before the first summary reads.
            var first = true
            repo.beforeSummaryPrReadForTest = { completed ->
                if (completed.id == sessionId && first) {
                    first = false
                    withTimeout(10_000) { published.await() }
                    showSession(sessionId)
                    repo.finishWorkout()
                    withTimeout(10_000) { secondDone.await() }
                    repo.localDb.editHistorySet(pr.setLog.id, 90.0, null, activeSessionId = null)
                }
            }
            repo.finishWorkout()
            withTimeout(10_000) { bothDone.await() }
            repo.beforeSummaryPrReadForTest = null
            val summaries = effects.filterIsInstance<KioskEffect.ShowWorkoutSummary>()
            assertEquals(2, summaries.size, "both Finishes did not show a summary")
            // The first Finish's summary is the second shown: it lists what its own completion's publish did.
            assertEquals(withTimeout(10_000) { published.await() }, summaries[1].prHits)
            assertEquals(listOf(110.0), summaries[1].prHits.map { it.weightLb })
        }

    @Test
    fun `a summary's saved PRs don't repeat its workout's id and older saved ones still load`() =
        withWorkout("saved-summary") {
            assertTrue(companionSet(110.0).newPr)
            val summary = kioskFinish()
            val saved = SwonalJson.encodeToString(summary.prHits)
            assertTrue(!saved.contains(sessionId), "the saved PRs repeat the workout's id: $saved")
            // A summary saved by a build that wrote it into every PR still loads.
            val older = """[{"exerciseName":"Bench Press","oneRepMaxEst":139.3,"weightLb":110.0,"reps":8,"userId":"$alex","sessionId":"$sessionId"}]"""
            assertEquals(listOf("Bench Press"), SwonalJson.decodeFromString<List<PrHit>>(older).map { it.exerciseName })
        }
}
