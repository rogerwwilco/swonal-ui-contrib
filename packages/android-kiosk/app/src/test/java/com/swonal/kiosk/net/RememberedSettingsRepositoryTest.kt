package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.RoutineStep
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.SharedSessionState
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Each lifter's remembered settings per exercise as SwonalRepository keeps and loads them: a released or
 * logged lift is remembered, an exercise pick, a lifter switch, a Work-In partner and the launch restore load
 * it, and a routine step never gets Free Lift memory.
 */
class RememberedSettingsRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loggedReps = CopyOnWriteArrayList<Int>()
    private val rotationWeights = CopyOnWriteArrayList<Double>()
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository
    private lateinit var tempDir: java.io.File
    /** When set, the daemon's HTTP motor disable waits on it (a pick's wait for the weight to go off is held there). */
    @Volatile
    private var holdDisable: CountDownLatch? = null

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/api/motor/disable") holdDisable?.await(5, TimeUnit.SECONDS)
                return newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        tempDir = Files.createTempDirectory("swonal-remembered-test-").toFile()
        val prefs = SwonalPreferences(testContext(tempDir))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        repo = newRepository(prefs)
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.wsBroadcastFlow.collect { text ->
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                when (obj["type"]?.jsonPrimitive?.content) {
                    "set_logged" -> loggedReps += obj["setLog"]!!.jsonObject["repsCompleted"]!!.jsonPrimitive.int
                    "partner_rotated" -> rotationWeights += obj["targetWeightLb"]!!.jsonPrimitive.double
                }
            }
        }
        val ui = repo.uiStateFlow.value
        assertEquals("u-alex", ui.activeUser?.id)
        assertEquals(BENCH, ui.activeExercise?.id)
    }

    private fun newRepository(prefs: SwonalPreferences, api: SwonalApiClient? = null) =
        SwonalRepository(
            prefs = prefs,
            apiClientOverride = api,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )

    @AfterEach
    fun tearDown() {
        try {
            holdDisable?.countDown()
            localDaemon.stop()
            // Closes its database connection
            runCatching { repo.stop() }
            scope.cancel()
            mockDaemon.stop()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /** Every remembered-settings save queued so far has run: one that could still land has landed. */
    private fun drainSaves() = runBlocking { withTimeout(5_000) { repo.awaitRememberedSavesForTest() } }

    private fun frame(
        on: Boolean, reps: Int = 0, lb: Double = 50.0, mode: String = "standard", pct: Int = 0, linkLost: Boolean = false
    ) =
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(
                weightEnabled = on, repCount = reps, targetWeightLb = lb, profileMode = mode, modifierPct = pct,
                linkLost = linkLost
            )
        )

    private fun savedPref(userId: String, exerciseId: String, scope: String = ExercisePref.SCOPE_FREE_LIFT): ExercisePref? =
        runBlocking { repo.localEngine.getExercisePref(userId, exerciseId, scope) }

    private fun remember(pref: ExercisePref) = runBlocking {
        repo.localEngine.saveExercisePref(pref)
        repo.refreshAppState()
    }

    private fun exercise(id: String) = repo.uiStateFlow.value.exercises.first { it.id == id }

    private fun telemetry() = repo.latestTelemetryFrame()

    // --- Remembering ---

    @Test
    fun `a Free Lift release remembers what was lifted, and picking the exercise again loads it`() {
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0, mode = "chains", pct = 20)
        frame(on = true, reps = 4, lb = 60.0, mode = "chains", pct = 20)
        frame(on = false, lb = 60.0, mode = "chains", pct = 20)
        awaitTrue("release saved") { savedPref("u-alex", BENCH)?.lastReps == 4 }
        assertEquals(60.0, savedPref("u-alex", BENCH)?.weightLb)
        assertEquals("chains", savedPref("u-alex", BENCH)?.mode)

        // Something else in between, then back: the remembered settings load
        repo.selectFreeExercise(exercise(ROW))
        awaitTrue("row shown") { repo.uiStateFlow.value.activeExerciseId == ROW }
        frame(on = false, lb = 30.0)
        repo.selectFreeExercise(exercise(BENCH))
        awaitTrue("bench shown") { repo.uiStateFlow.value.activeExerciseId == BENCH }
        assertEquals(60.0, telemetry().targetWeightLb)
        assertEquals("chains", telemetry().profileMode)
        assertEquals(20, telemetry().modifierPct)
        // Nothing was logged by the release itself
        assertTrue(loggedReps.isEmpty())
    }

    @Test
    fun `a release with nothing counted remembers nothing`() {
        frame(on = false)
        frame(on = true, lb = 60.0)
        frame(on = false, lb = 60.0)
        drainSaves()
        assertNull(savedPref("u-alex", BENCH))
        assertNull(savedPref("u-alex", BENCH, ExercisePref.SCOPE_ATTACHMENT))
    }

    @Test
    fun `a release counted only by hand with the weight on is remembered, a count entered with the weight off is not`() {
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        // The board counts nothing; the lifter adds three reps by hand while lifting
        repeat(3) { repo.adjustSetReps(+1) }
        frame(on = true, lb = 60.0)
        frame(on = false, lb = 60.0)
        awaitTrue("hand-counted release remembered") { savedPref("u-alex", BENCH)?.lastReps == 3 }
        assertEquals(60.0, savedPref("u-alex", BENCH)?.weightLb)

        // Logged afterwards: remembered as released, with the logged reps
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        assertEquals(listOf(3), loggedReps)
        drainSaves()
        assertEquals(60.0, savedPref("u-alex", BENCH)?.weightLb)

        // A release with nothing counted, then reps added with the weight off: not a lift, as before
        frame(on = true, lb = 80.0)
        frame(on = false, lb = 80.0)
        repeat(2) { repo.adjustSetReps(+1) }
        frame(on = false, lb = 80.0)
        drainSaves()
        assertEquals(60.0, savedPref("u-alex", BENCH)?.weightLb)
    }

    @Test
    fun `a tap on a count held from an earlier lift doesn't make a re-grip that counted nothing a lift`() {
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 4, lb = 60.0)
        frame(on = false, lb = 60.0)
        awaitTrue("release remembered") { savedPref("u-alex", BENCH)?.lastReps == 4 }
        // Not logged: the lifter takes the weight again at 80 lb and the board counts nothing; a +1
        // there edits the held count (now 5), which is the 60 lb lift's
        frame(on = true, lb = 80.0)
        repo.adjustSetReps(+1)
        assertEquals(5, repo.setRepCountFlow.value)
        frame(on = false, lb = 80.0)
        drainSaves()
        assertEquals(60.0, savedPref("u-alex", BENCH)?.weightLb)
        assertEquals(4, savedPref("u-alex", BENCH)?.lastReps)
    }

    @Test
    fun `the attachment used for a released set is the lifter's for that exercise next time`() {
        val bench = exercise(BENCH)
        frame(on = false)
        // The lifter picks the rope by hand, then lifts with it
        repo.setAccessory("ROPE")
        listOf(0 to true, 3 to true, 0 to false).forEach { (reps, on) -> frame(on = on, reps = reps) }
        // Resolves with it at once (before its save lands), in Free Lift and for a "Default" routine item
        val ui = repo.uiStateFlow.value
        assertEquals("ROPE", ui.accessoryFor(bench))
        val defaultItem = RoutineStep(
            blockIndex = 0, blockType = "STRAIGHT", itemIndex = 0, exerciseId = BENCH, setNumber = 1,
            totalSetsInItem = 1, targetReps = 10, targetWeightLb = 50.0, mode = "standard", modifierPct = 0,
            restSeconds = 60
        )
        assertEquals("ROPE", ui.accessoryFor(bench, defaultItem))
        // ... the routine item's own pick still wins, and another lifter is not affected
        assertEquals("BAR", ui.accessoryFor(bench, defaultItem.copy(accessory = "BAR")))
        assertEquals("HANDLES", ui.accessoryFor(bench, null, "u-sam"))
        // ... and it is saved
        awaitTrue("attachment memory saved") { savedPref("u-alex", BENCH, ExercisePref.SCOPE_ATTACHMENT)?.accessory == "ROPE" }
    }

    @Test
    fun `a phone set without a lifter for a session that isn't active is its owner's, and a named lifter is kept`() {
        val (alexSession, samSession) = runBlocking {
            val a = repo.localEngine.createSession("u-alex", null)
            // Sam's workout becomes the active one, with Sam as the active lifter
            val b = repo.localEngine.createSession("u-sam", null)
            repo.refreshAppState()
            a.id to b.id
        }
        assertEquals(samSession, repo.localEngine.getSessionState().activeSessionId)
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        fun log(userId: String?, setNumber: Int) = runBlocking {
            repo.logRemoteSet(alexSession, BENCH, userId, setNumber) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = alexSession, userId = lifterId, exerciseId = BENCH, setNumber = setNumber,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }.getOrThrow()
        }
        // No lifter named: Alex's workout isn't the active one, so Sam (active elsewhere) isn't its lifter
        assertEquals("u-alex", log(null, 1).setLog.userId)
        // A partner named explicitly stays theirs
        assertEquals("u-sam", log("u-sam", 2).setLog.userId)
    }

    @Test
    fun `a phone set without a lifter is its owner's when the active lifter's profile is gone, and stays theirs if the session changes while it saves`() {
        val alexSession = runBlocking {
            val a = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            a.id
        }
        // Sam takes over Alex's workout, then Sam's profile is deleted (a sync pull, say): the engine still has Sam active
        runBlocking {
            repo.localEngine.setActiveUser("u-sam")
            repo.localDb.deleteUser("u-sam")
        }
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        val first = runBlocking {
            repo.logRemoteSet(alexSession, BENCH, null, setNumber = 1) { lifterId ->
                assertEquals("u-alex", lifterId, "the owner is resolved before the save")
                repo.localEngine.logSet(
                    sessionId = alexSession, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }.getOrThrow()
        }
        assertEquals("u-alex", first.setLog.userId)

        // A set posted to Alex's workout while another is active; Alex's becomes active again, with a
        // live lifter, while it saves: the set stays the owner's, the lifter checked at the log
        val other = runBlocking {
            repo.localEngine.createUser("Jo").also { repo.localEngine.createSession(it.id, null) }
        }
        val second = runBlocking {
            repo.logRemoteSet(alexSession, BENCH, null, setNumber = 2) { lifterId ->
                repo.localEngine.setActiveSession(alexSession)
                assertEquals(other.id, repo.localEngine.getSessionState().activeUserId)
                repo.localEngine.logSet(
                    sessionId = alexSession, userId = lifterId, exerciseId = BENCH, setNumber = 2,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }.getOrThrow()
        }
        assertEquals("u-alex", second.setLog.userId)
    }

    @Test
    fun `a phone set without a lifter is refused when no live lifter resolves`() {
        val samSession = runBlocking {
            val a = repo.localEngine.createSession("u-sam", null)
            repo.refreshAppState()
            a.id
        }
        // Sam owns and is active on the workout; Sam's profile is deleted (a sync pull, say)
        runBlocking { repo.localDb.deleteUser("u-sam") }
        val result = runBlocking {
            repo.logRemoteSet(samSession, BENCH, null, setNumber = 1) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = samSession, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }
        }
        assertEquals(REMOTE_SET_NO_LIFTER, result.exceptionOrNull()?.message)
        assertTrue(runBlocking { repo.localEngine.listSessions(null) }.first { it.id == samSession }.setLogs.isEmpty())
    }

    @Test
    fun `a set logged from the phone mid-lift is remembered with the weight in hand`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 4, lb = 60.0)
        // Logged from the phone while the weight is still engaged (as EmbeddedApiRouter.logSetFromBody does)
        val result = runBlocking {
            repo.logRemoteSet(sessionId, BENCH, "u-alex", setNumber = 1) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }
        }
        assertTrue(result.isSuccess)
        // Released right after: the reps were used up by the log, so the release remembers nothing over it
        frame(on = false, lb = 60.0)
        drainSaves()
        val pref = savedPref("u-alex", BENCH)
        assertEquals(9, pref?.lastReps)
        // As lifted on the kiosk, not the client's body
        assertEquals(60.0, pref?.weightLb)
    }

    @Test
    fun `a phone log that fails after its set is saved still bumps the set counter`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        val before = repo.setsLoggedFlow.value
        val failed = runCatching {
            runBlocking {
                repo.logRemoteSet(sessionId, ROW, "u-alex", setNumber = 1) { lifterId ->
                    repo.localEngine.logSet(
                        sessionId = sessionId, userId = lifterId, exerciseId = ROW, setNumber = 1,
                        weightLb = 55.0, repsCompleted = 9, remote = true
                    )
                    // Saved; the work after it fails
                    throw IllegalStateException("after the save")
                }
            }
        }
        assertEquals("after the save", failed.exceptionOrNull()?.message)
        assertTrue(repo.setsLoggedFlow.value > before, "the saved set's readers look again")
    }

    @Test
    fun `every saved set bumps the set counter, phone logs for a set not shown included`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        val before = repo.setsLoggedFlow.value
        // Bench is shown; the phone logs a Row set (the "Last time" line still has to look again)
        val result = runBlocking {
            repo.logRemoteSet(sessionId, ROW, "u-alex", setNumber = 1) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = ROW, setNumber = 1,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }
        }
        assertTrue(result.isSuccess)
        // Only ever grows; other refreshes may bump it too, so compare, don't count.
        val afterLog = repo.setsLoggedFlow.value
        assertTrue(afterLog > before, "phone log bumped the counter: $before -> $afterLog")
        // A refresh (which follows every sync pull, restore and import) bumps it too
        runBlocking { repo.refreshAppState() }
        assertTrue(repo.setsLoggedFlow.value > afterLog, "refresh bumped the counter")
    }

    @Test
    fun `a phone log for another exercise never remembers the lift in hand on the kiosk`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        // Bench in hand on the kiosk
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0, mode = "chains", pct = 20)
        frame(on = true, reps = 4, lb = 60.0, mode = "chains", pct = 20)
        val row = exercise(ROW)
        // The phone logs a Row set while Bench is engaged
        val result = runBlocking {
            repo.logRemoteSet(sessionId, ROW, "u-alex", setNumber = 1) { lifterId ->
                // While it saves, the lifter lets go and the kiosk switches to Row: the set is now shown
                frame(on = false, lb = 60.0, mode = "chains", pct = 20)
                repo.selectFreeExercise(row)
                awaitTrue("row shown") { repo.uiStateFlow.value.activeExerciseId == ROW }
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = ROW, setNumber = 1,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }
        }
        assertTrue(result.isSuccess)
        // Bench's release is remembered for Bench; Row gets nothing of Bench's frame
        awaitTrue("bench release remembered") { savedPref("u-alex", BENCH)?.lastReps == 4 }
        drainSaves()
        assertNull(savedPref("u-alex", ROW))
    }

    @Test
    fun `a phone log with no lift seen on the kiosk remembers nothing`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 60.0)
        val result = runBlocking {
            repo.logRemoteSet(sessionId, BENCH, "u-alex", setNumber = 1) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }
        }
        // The log itself went ahead: only the memory is skipped
        assertEquals(9, result.getOrThrow().setLog.repsCompleted)
        drainSaves()
        assertNull(savedPref("u-alex", BENCH))
    }

    @Test
    fun `reps done after a mid-lift log count as a newer lift`() {
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 3, lb = 60.0)
        // Complete Set mid-lift: remembered with the weight in hand
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        awaitTrue("mid-lift log remembered") { savedPref("u-alex", BENCH)?.lastReps == 3 }
        // Still holding it, the lifter adds weight and does 2 more, then lets go
        frame(on = true, reps = 3, lb = 70.0)
        frame(on = true, reps = 5, lb = 70.0)
        frame(on = false, lb = 70.0)
        // The release is a newer lift than the logged one, so its settings replace it
        awaitTrue("later release remembered") { savedPref("u-alex", BENCH)?.lastReps == 2 }
        assertEquals(70.0, savedPref("u-alex", BENCH)?.weightLb)
        assertEquals(listOf(3), loggedReps)
    }

    @Test
    fun `a released set logged afterwards is remembered as released, with the logged reps`() {
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 4, lb = 60.0)
        frame(on = false, lb = 60.0)
        // The lifter dials the next set's weight before tapping Complete Set
        frame(on = false, lb = 80.0)
        repo.logCompletedSet(6)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        awaitTrue("logged reps remembered") { savedPref("u-alex", BENCH)?.lastReps == 6 }
        assertEquals(60.0, savedPref("u-alex", BENCH)?.weightLb)
    }

    // --- Loading ---

    @Test
    fun `picking an exercise loads the lifter's remembered weight, mode and modifier`() {
        remember(ExercisePref("u-alex", ROW, 70.0, mode = "eccentric", modifierPct = 15, accessory = "ROPE"))
        frame(on = false, lb = 50.0)
        repo.selectFreeExercise(exercise(ROW))
        awaitTrue("row shown") { repo.uiStateFlow.value.activeExerciseId == ROW }
        assertEquals(70.0, telemetry().targetWeightLb)
        assertEquals("eccentric", telemetry().profileMode)
        assertEquals(15, telemetry().modifierPct)
        // Its attachment too (the Free Lift row's, saved before the attachment row existed)
        assertEquals("ROPE", repo.uiStateFlow.value.activeAccessory)
    }

    @Test
    fun `picking an exercise with nothing remembered resets a load-adding mode at the weight shown`() {
        frame(on = false, lb = 50.0, mode = "chains", pct = 20)
        repo.selectFreeExercise(exercise(ROW))
        awaitTrue("row shown") { repo.uiStateFlow.value.activeExerciseId == ROW }
        assertEquals("standard", telemetry().profileMode)
        assertEquals(0, telemetry().modifierPct)
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    @Test
    fun `switching to a lifter in Free Lift loads their remembered settings`() {
        remember(ExercisePref("u-sam", BENCH, 90.0, mode = "chains", modifierPct = 10))
        frame(on = false, lb = 50.0)
        repo.switchUser("u-sam")
        awaitTrue("Sam's settings loaded") { telemetry().targetWeightLb == 90.0 }
        assertEquals("chains", telemetry().profileMode)
    }

    @Test
    fun `Work-In keeps the lifter shown by the server and rejects a stale picker`() {
        repo.handleServerMessageForTest(WsInboundMessage.SessionStateUpdate(SharedSessionState(activeUserId = "u-sam")))
        repo.setPartnerMode(true, "u-sam", "u-alex")
        assertFalse(repo.uiStateFlow.value.sessionState.partnerModeEnabled)

        repo.setPartnerMode(true, "u-alex", "u-sam")
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        assertEquals("u-alex", repo.uiStateFlow.value.nextLifterId)
    }

    @Test
    fun `an offline Work In stop survives enabled snapshots until the server confirms it`() {
        val server = "http://127.0.0.1:9810"
        repo.prefs.syncMode = SyncMode.SERVER_SYNC
        repo.prefs.syncServerUrl = server
        val prefs = repo.prefs
        repo.stop()
        repo = newRepository(prefs, SwonalApiClient(baseUrlProvider = { server }))
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
        val enabled = SharedSessionState(activeUserId = "u-alex", partnerModeEnabled = true, partnerUserIds = listOf("u-alex", "u-sam"))
        fun snapshot(state: SharedSessionState) = repo.handleServerMessageForTest(WsInboundMessage.SessionStateUpdate(state))
        snapshot(enabled)
        repo.setPartnerMode(false)
        snapshot(enabled)
        assertTrue(repo.prefs.hasPendingWorkInStop(server))
        assertFalse(repo.localEngine.getSessionState().partnerModeEnabled)
        assertFalse(repo.uiStateFlow.value.sessionState.partnerModeEnabled)
        snapshot(enabled.copy(partnerModeEnabled = false))
        assertFalse(repo.prefs.hasPendingWorkInStop(server))
        snapshot(enabled)
        assertTrue(repo.localEngine.getSessionState().partnerModeEnabled)
    }

    @Test
    fun `sync without a control socket can restart Work In after a stop`() {
        val server = "http://127.0.0.1:9810"
        repo.prefs.syncMode = SyncMode.SERVER_SYNC
        repo.prefs.syncServerUrl = server
        repo.setPartnerMode(true, "u-sam", "u-alex")
        repo.setPartnerMode(false)
        assertFalse(repo.prefs.hasPendingWorkInStop(server))
        // A previous version may have persisted a stop that this configuration cannot deliver.
        repo.prefs.setPendingWorkInStop(server, true)
        repo.setPartnerMode(true, "u-sam", "u-alex")
        assertTrue(repo.localEngine.getSessionState().partnerModeEnabled)
        assertFalse(repo.prefs.hasPendingWorkInStop(server))
    }

    @Test
    fun `disable wins over a legacy enable before the screen observes it`() {
        repo.localEngine.setPartnerMode(true, listOf("u-alex", "u-sam"))
        assertFalse(repo.uiStateFlow.value.sessionState.partnerModeEnabled)
        repeat(2) { repo.setPartnerMode(false) }
        assertFalse(repo.localEngine.getSessionState().partnerModeEnabled)
    }

    @Test
    fun `a partner request cannot undo a prepared session before its lifter reaches the screen`() = runBlocking {
        val prepared = repo.localEngine.prepareSession("u-sam")
        repo.localEngine.activatePreparedSession(prepared)
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
        repo.setPartnerMode(true, "u-sam", "u-alex")
        val state = repo.localEngine.getSessionState()
        assertEquals(prepared.session.id, state.activeSessionId)
        assertEquals("u-sam", state.activeUserId)
        assertFalse(state.partnerModeEnabled)
    }

    @Test
    fun `confirmed server pair and subsequent disable reach local rotation without replacing the workout`() = runBlocking {
        val session = repo.localEngine.createSession("u-alex", null)
        val pair = SharedSessionState(activeUserId = "u-sam", partnerModeEnabled = true,
            partnerUserIds = listOf("u-sam", "u-alex"))
        repo.handleServerMessageForTest(WsInboundMessage.SessionStateUpdate(pair))
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        assertTrue(repo.localEngine.getSessionState().partnerModeEnabled)
        repo.handleServerMessageForTest(WsInboundMessage.SessionStateUpdate(pair.copy(partnerModeEnabled = false)))
        assertFalse(repo.localEngine.getSessionState().partnerModeEnabled)
        assertEquals(session.id, repo.localEngine.getSessionState().activeSessionId)
    }

    @Test
    fun `Work-In ends when an outsider switches in or a selected partner is removed`() = runBlocking {
        val third = repo.localEngine.createUser("Taylor")
        repo.refreshAppState()
        repo.setPartnerMode(true, "u-sam")

        repo.localEngine.setActiveUser(third.id)
        assertFalse(repo.localEngine.getSessionState().partnerModeEnabled)
        repo.refreshAppState()
        repo.setPartnerMode(true, "u-sam")
        assertTrue(repo.localEngine.getSessionState().partnerModeEnabled)

        assertTrue(repo.localEngine.deleteUser("u-sam"))
        val state = repo.localEngine.getSessionState()
        assertFalse(state.partnerModeEnabled)
        assertEquals(listOf(third.id), state.partnerUserIds)
    }

    @Test
    fun `three profiles require a partner choice and rotate from the active lifter to that partner`() {
        val third = runBlocking {
            repo.localDb.createUser("Taylor").also { repo.refreshAppState() }
        }
        frame(on = false, lb = 50.0)
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        repo.setPartnerMode(true)
        assertFalse(repo.uiStateFlow.value.sessionState.partnerModeEnabled)
        repo.setPartnerMode(true, third.id)
        assertEquals(listOf("u-sam", third.id), repo.uiStateFlow.value.sessionState.partnerUserIds)
        assertEquals(third.id, repo.uiStateFlow.value.nextLifterId)
        repo.logCompletedSet(5)
        awaitTrue("chosen partner active") { repo.localEngine.getSessionState().activeUserId == third.id }
        runBlocking { repo.refreshAppState() }
        repo.setPartnerMode(false)
        repo.setPartnerMode(true, "u-alex")
        assertEquals("u-alex", repo.uiStateFlow.value.nextLifterId)
    }

    @Test
    fun `a Work-In partner in Free Lift gets their remembered weight`() {
        remember(ExercisePref("u-sam", BENCH, 80.0))
        repo.setPartnerMode(true)
        frame(on = false, lb = 50.0)
        repo.logCompletedSet(5)
        awaitTrue("rotated") { rotationWeights.isNotEmpty() }
        assertEquals(listOf(80.0), rotationWeights)
        awaitTrue("partner weight loaded") { telemetry().targetWeightLb == 80.0 }
    }

    @Test
    fun `a Work-In partner on a routine step never gets Free Lift memory`() {
        remember(ExercisePref("u-sam", BENCH, 80.0))
        repo.setPartnerMode(true)
        frame(on = false, lb = 50.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 2, targetReps = 5, targetWeightLb = 40.0))))
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        repo.logCompletedSet(5)
        awaitTrue("rotated") { rotationWeights.isNotEmpty() }
        assertEquals(listOf(40.0), rotationWeights)
    }

    @Test
    fun `a routine step's release remembers its attachment, never its weight`() {
        frame(on = false, lb = 50.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 2, targetReps = 10, targetWeightLb = 40.0))))
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        repo.setAccessory("ROPE")
        frame(on = false, lb = 40.0)
        frame(on = true, lb = 40.0)
        frame(on = true, reps = 4, lb = 40.0)
        frame(on = false, lb = 40.0)
        // The attachment is the lifter's for the exercise from now on, Free Lift included
        awaitTrue("attachment remembered") { savedPref("u-alex", BENCH, ExercisePref.SCOPE_ATTACHMENT)?.accessory == "ROPE" }
        assertEquals("ROPE", repo.uiStateFlow.value.accessoryFor(exercise(BENCH)))
        // ... but a fixed routine step's weight is its own: no Free Lift or routine weight is remembered
        drainSaves()
        assertNull(savedPref("u-alex", BENCH))
        assertNull(savedPref("u-alex", BENCH, ExercisePref.routineScope(10)))
    }

    @Test
    fun `switching lifters on a routine step keeps the step's weight, with the incoming lifter's attachment`() {
        // Sam's Free Lift memory on bench: 90 lb chains with the rope
        remember(ExercisePref("u-sam", BENCH, 90.0, mode = "chains", modifierPct = 10, accessory = "ROPE"))
        frame(on = false, lb = 50.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 2, targetReps = 5, targetWeightLb = 40.0))))
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        awaitTrue("step weight loaded") { telemetry().targetWeightLb == 40.0 }
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        // The remembered attachment reaches the step (a "Default" item), the remembered weight never does
        awaitTrue("Sam's attachment") { repo.uiStateFlow.value.activeAccessory == "ROPE" }
        Thread.sleep(300)
        assertTrue(repo.uiStateFlow.value.routineSteps.isNotEmpty())
        assertEquals(40.0, telemetry().targetWeightLb)
        assertEquals("standard", telemetry().profileMode)
    }

    @Test
    fun `a server Work-In rotation loads the partner's remembered Free Lift weight`() {
        frame(on = false, lb = 50.0)
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        Thread.sleep(300) // the switch's own (PR-based, here none) load is done
        remember(ExercisePref("u-sam", BENCH, 85.0))
        repo.handleServerMessageForTest(WsInboundMessage.PartnerRotated("u-sam", 45.0, BENCH))
        awaitTrue("partner weight loaded") { telemetry().targetWeightLb == 85.0 }
    }

    // --- Launch restore ---

    @Test
    fun `launch restore reopens the lifter's last Free Lift exercise with its settings`() {
        remember(ExercisePref("u-alex", ROW, 70.0, mode = "chains", modifierPct = 10, accessory = "ROPE"))
        frame(on = false, lb = 50.0)
        repo.markLaunchRestoreReadyForTest()
        awaitTrue("row reopened") { repo.uiStateFlow.value.activeExerciseId == ROW }
        awaitTrue("its weight loaded") { telemetry().targetWeightLb == 70.0 }
        assertEquals("chains", telemetry().profileMode)
        assertEquals(10, telemetry().modifierPct)
        assertEquals("ROPE", repo.uiStateFlow.value.activeAccessory)
    }

    @Test
    fun `launch restore on a later launch reopens the saved lifter's exercise, not cancelled by the startup lifter load`() {
        // The same device across two launches: one database file and one prefs store
        val dir = Files.createTempDirectory("swonal-relaunch-test-").toFile()
        val context = testContext(dir)
        val dbPath = java.io.File(dir, "swonal.db").absolutePath
        fun launch(): Pair<SwonalRepository, LocalDaemonFailSafeClient> {
            val daemon = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
                scope = scope,
                uiAliveCheck = { true }
            )
            val prefs = SwonalPreferences(context)
            prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
            return SwonalRepository(
                prefs = prefs,
                scope = scope,
                localDaemonOverride = daemon,
                localDbPath = dbPath,
                seedCatalogJson = SEED,
                secretCipherOverride = PlaintextTestCipher
            ) to daemon
        }
        try {
            // First launch: Sam is the active lifter and last did Row at 70 lb; the app shuts down cleanly
            val (first, firstDaemon) = launch()
            try {
                runBlocking {
                    first.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
                    first.refreshAppState()
                    first.localEngine.setActiveUser("u-sam")
                    first.refreshAppState()
                    first.localEngine.saveExercisePref(ExercisePref("u-sam", ROW, 70.0))
                }
                assertEquals("u-sam", first.uiStateFlow.value.activeUser?.id)
            } finally {
                first.stop()
                firstDaemon.stop()
            }

            // Second launch, the real startup path: the UI starts on the cached lifters (Alex first) with
            // no active lifter, then the engine loads the saved one (Sam). That is no lifter switch.
            val (second, secondDaemon) = launch()
            try {
                assertEquals("u-alex", second.uiStateFlow.value.activeUser?.id)
                second.start()
                awaitTrue("startup done with Sam") {
                    val ui = second.uiStateFlow.value
                    ui.exercisesLoaded && !ui.authChecking && ui.activeUser?.id == "u-sam"
                }
                second.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0, targetWeightLb = 50.0))
                awaitTrue("row reopened for Sam") { second.uiStateFlow.value.activeExerciseId == ROW }
                awaitTrue("its weight loaded") { second.latestTelemetryFrame().targetWeightLb == 70.0 }
                assertEquals("u-sam", second.uiStateFlow.value.activeUser?.id)
            } finally {
                second.stop()
                secondDaemon.stop()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `launch restore waits while the weight is on, and a lift in progress at launch doesn't cancel it`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        // The app starts mid-lift
        frame(on = true, lb = 50.0)
        repo.markLaunchRestoreReadyForTest()
        Thread.sleep(300)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        // Released with nothing counted: the restore runs then
        frame(on = false, lb = 50.0)
        awaitTrue("row reopened") { repo.uiStateFlow.value.activeExerciseId == ROW }
        awaitTrue("its weight loaded") { telemetry().targetWeightLb == 70.0 }
    }

    @Test
    fun `launch restore is skipped once the lifter picked something`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        val other = repo.uiStateFlow.value.exercises.first { it.id == PRESS }
        repo.selectFreeExercise(other)
        awaitTrue("press shown") { repo.uiStateFlow.value.activeExerciseId == PRESS }
        repo.markLaunchRestoreReadyForTest()
        frame(on = false, lb = 50.0)
        Thread.sleep(300)
        assertEquals(PRESS, repo.uiStateFlow.value.activeExerciseId)
    }

    @Test
    fun `launch restore is skipped with a routine on screen, also once it ends`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(PRESS, sets = 1, targetReps = 5, targetWeightLb = 40.0))))
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        repo.markLaunchRestoreReadyForTest()
        frame(on = false, lb = 40.0)
        Thread.sleep(300)
        assertEquals(PRESS, repo.uiStateFlow.value.activeExerciseId)
        assertEquals(40.0, telemetry().targetWeightLb)

        // ... and once the routine ends, Free Lift is not reopened on Row either
        repo.finishWorkout()
        awaitTrue("routine finished") { repo.uiStateFlow.value.routineSteps.isEmpty() }
        val seqAfterFinish = repo.exerciseChangeSeqForTest()
        frame(on = false, lb = 40.0)
        Thread.sleep(300)
        frame(on = false, lb = 40.0)
        Thread.sleep(300)
        assertEquals(seqAfterFinish, repo.exerciseChangeSeqForTest())
        assertNotEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        assertNotEquals(70.0, telemetry().targetWeightLb)
    }

    @Test
    fun `launch restore is skipped once a lift started after the weight was seen off`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 50.0)
        repo.markLaunchRestoreReadyForTest()
        frame(on = false, lb = 50.0)
        Thread.sleep(300)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
    }

    @Test
    fun `launch restore is skipped once the lifters switched`() {
        remember(ExercisePref("u-sam", ROW, 70.0))
        frame(on = false, lb = 50.0)
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        repo.markLaunchRestoreReadyForTest()
        frame(on = false, lb = 50.0)
        Thread.sleep(300)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
    }

    @Test
    fun `launch restore is skipped once a phone started a session for another lifter`() {
        remember(ExercisePref("u-sam", ROW, 70.0))
        frame(on = false, lb = 50.0)
        // As EmbeddedApiRouter's POST /api/sessions does: the engine makes Sam active, the refresh publishes it
        runBlocking {
            repo.localEngine.createSession("u-sam", null)
            repo.refreshAppState()
        }
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        repo.markLaunchRestoreReadyForTest()
        frame(on = false, lb = 50.0)
        Thread.sleep(300)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    @Test
    fun `launch restore is skipped once a Work-In log rotated to the partner`() {
        remember(ExercisePref("u-sam", ROW, 70.0))
        repo.setPartnerMode(true)
        frame(on = false, lb = 50.0)
        repo.logCompletedSet(5)
        awaitTrue("rotated") { rotationWeights.isNotEmpty() }
        repo.markLaunchRestoreReadyForTest()
        frame(on = false, lb = 50.0)
        Thread.sleep(300)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
    }

    @Test
    fun `a Free Lift log before the launch restore doesn't cancel it, and it reopens that set`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        // A lift in progress when the app started, logged mid-lift from the kiosk
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 3, lb = 60.0)
        repo.markLaunchRestoreReadyForTest()
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        // Released at another weight, so only the restore can put the logged set's 60 lb back
        frame(on = false, lb = 50.0)
        awaitTrue("logged set's weight restored") { telemetry().targetWeightLb == 60.0 }
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
    }

    @Test
    fun `a hand weight change just after the launch restore claimed its change still wins`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        // The lifter taps +5 after the restore claimed its change, before it checks and sends
        val tapped = AtomicBoolean(false)
        repo.afterLaunchRestoreClaimForTest = {
            repo.afterLaunchRestoreClaimForTest = null
            repo.stepWeight(5.0)
            tapped.set(true)
        }
        repo.markLaunchRestoreReadyForTest()
        awaitTrue("hand change made") { tapped.get() }
        awaitTrue("restore attempt finished") { repo.launchRestoreIdleForTest() }
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        assertEquals(55.0, telemetry().targetWeightLb)
    }

    @Test
    fun `a hand weight change while the launch restore sends goes out after it`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        // The lifter taps +5 on another thread while the restore holds its check-and-send
        val hand = AtomicReference<Thread>()
        repo.beforeSetWeightForTest = {
            repo.beforeSetWeightForTest = null
            hand.set(Thread { repo.stepWeight(5.0) }.also { it.start() })
            // Long enough for the tap to land in the middle of the restore's send, were it not held back
            Thread.sleep(200)
        }
        repo.markLaunchRestoreReadyForTest()
        awaitTrue("hand change started") { hand.get() != null }
        hand.get().join(5_000)
        awaitTrue("restore attempt finished") { repo.launchRestoreIdleForTest() }
        // The restore applied first, and the lifter's weight went out after it
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        assertEquals(55.0, telemetry().targetWeightLb)
    }

    @Test
    fun `launch restore keeps a Free Lift set whose save failed rather than reopen the database's older exercise`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        // A lift in progress when the app started, logged mid-lift from the kiosk; its saves fail
        val failedSaves = AtomicInteger(0)
        repo.beforeRememberedSaveForTest = { pref ->
            if (pref.exerciseId == BENCH) {
                failedSaves.incrementAndGet()
                throw IllegalStateException("database is locked")
            }
        }
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 3, lb = 60.0)
        repo.logCompletedSet()
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        drainSaves()
        assertTrue(failedSaves.get() > 0)
        // The database still says Row is the latest
        assertNull(savedPref("u-alex", BENCH))
        assertEquals(70.0, savedPref("u-alex", ROW)?.weightLb)
        repo.markLaunchRestoreReadyForTest()
        // Released at another weight, so only the restore can put the logged set's 60 lb back
        frame(on = false, lb = 50.0)
        awaitTrue("logged set's weight restored") { telemetry().targetWeightLb == 60.0 }
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
    }

    // --- Ordering ---

    @Test
    fun `a phone log whose lift is released during its save is remembered as it was lifted`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 4, lb = 60.0)
        runBlocking {
            repo.logRemoteSet(sessionId, BENCH, "u-alex", setNumber = 1) { lifterId ->
                // While the phone's set saves: the lifter lets go, then dials the next set's weight
                frame(on = false, lb = 60.0)
                frame(on = false, lb = 120.0)
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    weightLb = 55.0, repsCompleted = 9, remote = true
                )
            }
        }
        drainSaves()
        val pref = savedPref("u-alex", BENCH)
        assertEquals(9, pref?.lastReps)
        assertEquals(60.0, pref?.weightLb)
    }

    @Test
    fun `a release landing just after a phone's mid-lift log never replaces the logged count`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 8, lb = 60.0)
        // The lifter lets go right after the log is remembered and its set count cleared
        repo.afterRemoteLogResetForTest = {
            repo.afterRemoteLogResetForTest = null
            frame(on = false, lb = 60.0)
        }
        runBlocking {
            repo.logRemoteSet(sessionId, BENCH, "u-alex", setNumber = 1) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    weightLb = 60.0, repsCompleted = 10, remote = true
                )
            }
        }
        drainSaves()
        assertEquals(10, savedPref("u-alex", BENCH)?.lastReps)
    }

    @Test
    fun `a rep counted after a phone's mid-lift log, then released, counts only itself`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 8, lb = 60.0)
        // Right after the log is remembered and its set count cleared, one more rep, then let go
        repo.afterRemoteLogResetForTest = {
            repo.afterRemoteLogResetForTest = null
            frame(on = true, reps = 9, lb = 60.0)
            frame(on = false, lb = 60.0)
        }
        runBlocking {
            repo.logRemoteSet(sessionId, BENCH, "u-alex", setNumber = 1) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    weightLb = 60.0, repsCompleted = 10, remote = true
                )
            }
        }
        drainSaves()
        // The newer lift is the one rep after the log, never the logged reps counted again
        assertEquals(1, savedPref("u-alex", BENCH)?.lastReps)
    }

    @Test
    fun `reps done after a phone's mid-lift log that a Reset Reps overtook count as a newer lift`() {
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 4, lb = 60.0)
        runBlocking {
            repo.logRemoteSet(sessionId, BENCH, "u-alex", setNumber = 1) { lifterId ->
                // A new set starts while the phone's log saves (the weight stays engaged): the log
                // no longer uses up the set shown, but it still logged the lift in hand.
                repo.resetReps()
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId, exerciseId = BENCH, setNumber = 1,
                    weightLb = 60.0, repsCompleted = 4, remote = true
                )
            }
        }
        drainSaves()
        assertEquals(4, savedPref("u-alex", BENCH)?.lastReps)
        // Still holding it, the lifter adds weight and does 2 more, then lets go
        frame(on = true, reps = 0, lb = 70.0)
        frame(on = true, reps = 2, lb = 70.0)
        frame(on = false, lb = 70.0)
        // That set is a newer lift than the logged one, so its settings replace it
        awaitTrue("later release remembered") { savedPref("u-alex", BENCH)?.weightLb == 70.0 }
        assertEquals(2, savedPref("u-alex", BENCH)?.lastReps)
    }

    @Test
    fun `a release first seen on the other link is still remembered for the set's log`() {
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 60.0)
        frame(on = true, reps = 4, lb = 60.0)
        // The local link drops: the server's first frame shows the weight off
        repo.handleServerMessageForTest(
            WsInboundMessage.Telemetry(TelemetryFrame(weightEnabled = false, repCount = 0, targetWeightLb = 60.0))
        )
        // That frame released the lift: remembered as released
        drainSaves()
        assertEquals(4, savedPref("u-alex", BENCH)?.lastReps)
        // A count only the log has, so the row shows the log's own save of that lift
        repo.logCompletedSet(repsOverride = 5)
        awaitTrue("set logged") { loggedReps.isNotEmpty() }
        drainSaves()
        val pref = savedPref("u-alex", BENCH)
        assertEquals(5, pref?.lastReps)
        assertEquals(60.0, pref?.weightLb)
    }

    @Test
    fun `launch restore is skipped once the lifter changed the weight by hand`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        repo.stepWeight(5.0)
        repo.markLaunchRestoreReadyForTest()
        frame(on = false, lb = 55.0)
        Thread.sleep(300)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        assertEquals(55.0, telemetry().targetWeightLb)
    }

    @Test
    fun `launch restore is skipped once the lifter picked an attachment by hand`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        repo.setAccessory("ROPE")
        repo.markLaunchRestoreReadyForTest()
        frame(on = false, lb = 50.0)
        Thread.sleep(300)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    @Test
    fun `a server Work-In rotation never takes over a pick still waiting for the weight to go off`() {
        frame(on = false, lb = 50.0)
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        Thread.sleep(300)
        remember(ExercisePref("u-sam", BENCH, 85.0))
        // Sam taps Row mid-lift: the pick waits for the weight to go off
        frame(on = true, lb = 50.0)
        repo.selectFreeExercise(exercise(ROW))
        Thread.sleep(100)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        // The rotation's refresh finishes as the weight goes off, before the pick's next check
        repo.beforeRotatedPartnerLoadForTest = { frame(on = false, lb = 50.0) }
        repo.handleServerMessageForTest(WsInboundMessage.PartnerRotated("u-sam", 45.0, BENCH))
        awaitTrue("the pick applied") { repo.uiStateFlow.value.activeExerciseId == ROW }
        assertTrue(telemetry().targetWeightLb != 85.0)
    }

    @Test
    fun `a re-engage at a new weight that counts nothing doesn't replace the last lift`() {
        frame(on = false, lb = 50.0)
        frame(on = true, lb = 50.0)
        frame(on = true, reps = 6, lb = 50.0)
        frame(on = false, lb = 50.0)
        awaitTrue("first lift remembered") { savedPref("u-alex", BENCH)?.lastReps == 6 }
        // The lifter dials 65, engages and lets go without a rep: the held count still shows 6
        frame(on = false, lb = 65.0)
        frame(on = true, lb = 65.0)
        frame(on = false, lb = 65.0)
        drainSaves()
        assertEquals(50.0, savedPref("u-alex", BENCH)?.weightLb)
        assertEquals(6, savedPref("u-alex", BENCH)?.lastReps)
        // Nor in memory: picking Bench again loads 50
        repo.selectFreeExercise(exercise(ROW))
        awaitTrue("row shown") { repo.uiStateFlow.value.activeExerciseId == ROW }
        repo.selectFreeExercise(exercise(BENCH))
        awaitTrue("bench shown") { repo.uiStateFlow.value.activeExerciseId == BENCH }
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    @Test
    fun `launch restore that no link carried tries again on a later weight-off frame`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        repo.motorLinkGraceMs = 300L
        repo.launchRestoreRetryMs = 500L
        // The link drops as the restore sends: no link carries it while a motor is expected (NO_LINK)
        val dropped = AtomicBoolean(false)
        val drop = { if (dropped.compareAndSet(false, true)) repo.noteMotorLinkSeenForTest() }
        repo.beforeSetAccessoryForTest = drop
        repo.beforeSetWeightForTest = drop
        repo.markLaunchRestoreReadyForTest()
        awaitTrue("restore attempted") { dropped.get() }
        Thread.sleep(100)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        // Once the link grace is over, a weight-off frame runs it again, and this time it goes out
        awaitTrue("row reopened on retry") {
            // One weight-off frame at a time, each given time to run the restore (a frame after it would
            // put the daemon's 50 lb back on screen)
            frame(on = false, lb = 50.0)
            Thread.sleep(200)
            repo.uiStateFlow.value.activeExerciseId == ROW
        }
        awaitTrue("its weight loaded") { telemetry().targetWeightLb == 70.0 }
    }

    @Test
    fun `launch restore makes no attempt while the motor board link is lost`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        // A live frame has been seen; then the daemon loses its board link with the weight off
        frame(on = false, lb = 50.0)
        frame(on = false, lb = 50.0, linkLost = true)
        repo.markLaunchRestoreReadyForTest()
        // Weight-off frames keep coming while the daemon reconnects to the board: nothing is claimed or sent
        repeat(4) {
            frame(on = false, lb = 50.0, linkLost = true)
            Thread.sleep(100)
        }
        assertEquals(0L, repo.exerciseChangeSeqForTest())
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        // The link is back: the next weight-off frame restores
        awaitTrue("row reopened once the link is back") {
            frame(on = false, lb = 50.0)
            Thread.sleep(200)
            repo.uiStateFlow.value.activeExerciseId == ROW
        }
        awaitTrue("its weight loaded") { telemetry().targetWeightLb == 70.0 }
    }

    @Test
    fun `launch restore that gave its claim back waits out the backoff before it tries again`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        repo.motorLinkGraceMs = 200L
        repo.launchRestoreRetryMs = 1_500L
        // The first attempt's send finds no link while a motor is expected (NO_LINK), and gives its claim back
        val dropped = AtomicBoolean(false)
        val drop = { if (dropped.compareAndSet(false, true)) repo.noteMotorLinkSeenForTest() }
        repo.beforeSetAccessoryForTest = drop
        repo.beforeSetWeightForTest = drop
        repo.markLaunchRestoreReadyForTest()
        awaitTrue("restore attempted") { dropped.get() }
        val startedAt = System.currentTimeMillis()
        awaitTrue("claim given back") { repo.exerciseChangeSeqForTest() == 1L }
        // The link grace is over well before the backoff: without it these frames would retry, and go out
        while (System.currentTimeMillis() - startedAt < 1_000L) {
            frame(on = false, lb = 50.0)
            Thread.sleep(100)
        }
        assertEquals(1L, repo.exerciseChangeSeqForTest())
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        // Once it has passed, the next weight-off frame retries, and this time it goes out
        awaitTrue("row reopened after the backoff") {
            frame(on = false, lb = 50.0)
            Thread.sleep(200)
            repo.uiStateFlow.value.activeExerciseId == ROW
        }
        assertTrue(System.currentTimeMillis() - startedAt >= 1_400L)
        awaitTrue("its weight loaded") { telemetry().targetWeightLb == 70.0 }
    }

    @Test
    fun `launch restore whose read of the latest exercise failed stays pending`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        repo.launchRestoreRetryMs = 300L
        val failed = AtomicBoolean(false)
        repo.beforeLatestExercisePrefReadForTest = {
            if (failed.compareAndSet(false, true)) throw IllegalStateException("database is locked")
        }
        repo.markLaunchRestoreReadyForTest()
        awaitTrue("read failed") { failed.get() }
        Thread.sleep(100)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        awaitTrue("row reopened on retry") {
            // One weight-off frame at a time, each given time to run the restore (a frame after it would
            // put the daemon's 50 lb back on screen)
            frame(on = false, lb = 50.0)
            Thread.sleep(200)
            repo.uiStateFlow.value.activeExerciseId == ROW
        }
        awaitTrue("its weight loaded") { telemetry().targetWeightLb == 70.0 }
    }

    @Test
    fun `launch restore whose read keeps failing waits out the backoff, not retried on every weight-off frame`() {
        remember(ExercisePref("u-alex", ROW, 70.0))
        frame(on = false, lb = 50.0)
        repo.launchRestoreRetryMs = 1_500L
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        val failing = AtomicBoolean(true)
        repo.beforeLatestExercisePrefReadForTest = {
            reads.incrementAndGet()
            if (failing.get()) throw IllegalStateException("database is locked")
        }
        repo.markLaunchRestoreReadyForTest()
        awaitTrue("first read failed") { reads.get() >= 1 }
        val startedAt = System.currentTimeMillis()
        // Weight-off frames keep coming well inside the backoff: none of them reads again
        while (System.currentTimeMillis() - startedAt < 1_000L) {
            frame(on = false, lb = 50.0)
            Thread.sleep(100)
        }
        assertEquals(1, reads.get())
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        // Once it has passed, a weight-off frame reads again; with the read working now, it restores
        failing.set(false)
        awaitTrue("row reopened after the backoff") {
            frame(on = false, lb = 50.0)
            Thread.sleep(200)
            repo.uiStateFlow.value.activeExerciseId == ROW
        }
        assertTrue(reads.get() >= 2)
        assertTrue(System.currentTimeMillis() - startedAt >= 1_400L)
        awaitTrue("its weight loaded") { telemetry().targetWeightLb == 70.0 }
    }

    @Test
    fun `a server Work-In rotation never supersedes a pick that saw the weight off but hasn't applied yet`() {
        frame(on = false, lb = 50.0)
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        Thread.sleep(300)
        remember(ExercisePref("u-sam", BENCH, 85.0))
        // Sam taps Row mid-lift: the pick waits for the weight to go off, held in the daemon's disable
        val hold = CountDownLatch(1)
        holdDisable = hold
        frame(on = true, lb = 50.0)
        repo.selectFreeExercise(exercise(ROW))
        Thread.sleep(100)
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        // The weight reads off before the rotation arrives, but the pick hasn't run its next check yet
        frame(on = false, lb = 50.0)
        Thread { Thread.sleep(400); hold.countDown() }.start()
        repo.handleServerMessageForTest(WsInboundMessage.PartnerRotated("u-sam", 45.0, BENCH))
        awaitTrue("the pick applied") { repo.uiStateFlow.value.activeExerciseId == ROW }
        Thread.sleep(300)
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        assertNotEquals(85.0, telemetry().targetWeightLb)
    }

    @Test
    fun `a server Work-In rotation with no change pending still loads the remembered weight`() {
        frame(on = false, lb = 50.0)
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        // A pick that applied: the change numbers moved on, but nothing is pending
        repo.selectFreeExercise(exercise(ROW))
        awaitTrue("row shown") { repo.uiStateFlow.value.activeExerciseId == ROW }
        Thread.sleep(300)
        val seqBefore = repo.exerciseChangeSeqForTest()
        assertTrue(seqBefore > 0L)
        remember(ExercisePref("u-sam", ROW, 85.0))
        repo.handleServerMessageForTest(WsInboundMessage.PartnerRotated("u-sam", 45.0, ROW))
        awaitTrue("partner weight loaded") { telemetry().targetWeightLb == 85.0 }
        assertEquals(seqBefore + 1, repo.exerciseChangeSeqForTest())
    }

    /** A phone logs a set through the kiosk's embedded API (as the Companion does): its response body. */
    private fun postSet(sessionId: String, userId: String, exerciseId: String, weightLb: Double): kotlinx.serialization.json.JsonObject {
        val mediaDir = Files.createTempDirectory("swonal-remembered-media-").toFile()
        val server = com.swonal.kiosk.server.EmbeddedSwonalServer(
            repo = repo, port = 0, mediaDir = mediaDir, webAssetOpener = { null }, mediaAssetOpener = { null }
        )
        server.startServer()
        try {
            val body = """{"userId":"$userId","exerciseId":"$exerciseId","setNumber":1,"weightLb":$weightLb,"repsCompleted":8}"""
            val conn = java.net.URL("http://127.0.0.1:${server.listeningPort}/api/sessions/$sessionId/sets").openConnection()
                as java.net.HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray()) }
                assertEquals(201, conn.responseCode)
                return SwonalJson.parseToJsonElement(conn.inputStream.bufferedReader().readText()).jsonObject
            } finally {
                conn.disconnect()
            }
        } finally {
            server.stopServer()
            mediaDir.deleteRecursively()
        }
    }

    private fun rotationWeightIn(response: kotlinx.serialization.json.JsonObject): Double? =
        (response["partnerRotation"] as? kotlinx.serialization.json.JsonObject)?.get("targetWeightLb")?.jsonPrimitive?.double

    @Test
    fun `a phone's Free Lift log rotates the Work-In partner to their remembered weight`() {
        remember(ExercisePref("u-sam", BENCH, 70.0))
        repo.setPartnerMode(true)
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 50.0)
        val response = postSet(sessionId, "u-alex", BENCH, weightLb = 50.0)
        assertEquals(70.0, rotationWeightIn(response))
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        awaitTrue("partner weight loaded") { telemetry().targetWeightLb == 70.0 }
    }

    @Test
    fun `a phone's log on a routine step never rotates the partner to Free Lift memory`() {
        remember(ExercisePref("u-sam", BENCH, 70.0))
        repo.setPartnerMode(true)
        frame(on = false, lb = 50.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-test", userId = "u-alex", name = "Test",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 2, targetReps = 5, targetWeightLb = 40.0))))
            )
        )
        awaitTrue("routine started") {
            val ui = repo.uiStateFlow.value
            ui.routineSteps.isNotEmpty() && ui.sessionState.activeSessionId != null
        }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val response = postSet(sessionId, "u-alex", BENCH, weightLb = 40.0)
        // Sam has no best on it: the logged weight, as before
        assertEquals(40.0, rotationWeightIn(response))
    }

    /**
     * Alex's Free Lift set on Bench, logged in Work-In first from the phone (EmbeddedApiRouter.logSetFromBody,
     * remote) and then, back on Alex, the same set from the kiosk (logCompletedSet): the weight each gives
     * Sam, the partner rotated to, as (phone, kiosk).
     */
    private fun workInFreeLiftRotationFromPhoneThenKiosk(): Pair<Double?, Double> {
        repo.setPartnerMode(true)
        val sessionId = runBlocking {
            val session = repo.localEngine.createSession("u-alex", null)
            repo.refreshAppState()
            session.id
        }
        frame(on = false, lb = 50.0)
        val fromPhone = rotationWeightIn(postSet(sessionId, "u-alex", BENCH, weightLb = 50.0))
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        Thread.sleep(300)
        repo.switchUser("u-alex")
        awaitTrue("Alex active again") { repo.uiStateFlow.value.activeUser?.id == "u-alex" }
        Thread.sleep(300)
        frame(on = false, lb = 50.0)
        rotationWeights.clear()
        repo.logCompletedSet(8)
        awaitTrue("kiosk log rotated") { rotationWeights.isNotEmpty() }
        // The engine's lifter (this harness runs no session-state collector to mirror it onto the screen)
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        return fromPhone to rotationWeights.single()
    }

    @Test
    fun `a Free Lift set logged from the phone or the kiosk gives the Work-In partner the same remembered weight`() {
        remember(ExercisePref("u-sam", BENCH, 70.0))
        val (fromPhone, fromKiosk) = workInFreeLiftRotationFromPhoneThenKiosk()
        assertEquals(70.0, fromPhone)
        assertEquals(70.0, fromKiosk)
    }

    @Test
    fun `with nothing remembered, a Free Lift set from the phone or the kiosk gives the partner the PR-based target`() {
        // Sam's best on Bench is 100 lb (and nothing remembered for it): 85% of it, to 5 lb
        runBlocking {
            val samSession = repo.localDb.createSession("u-sam", null)
            repo.localDb.insertSetAndEvaluatePr(
                sessionId = samSession.id, lifterUserId = "u-sam", exerciseId = BENCH, setNumber = 1,
                mode = "standard", modifierPct = 0, weightLb = 100.0, repsCompleted = 5, volumeLb = 500.0,
                rpe = null, oneRepMaxEst = 116.7
            )
            assertEquals(100.0, repo.localEngine.getPrs("u-sam").first { it.exerciseId == BENCH }.maxWeightLb)
        }
        val (fromPhone, fromKiosk) = workInFreeLiftRotationFromPhoneThenKiosk()
        assertEquals(85.0, fromPhone)
        assertEquals(85.0, fromKiosk)
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    private class InMemorySharedPreferences : SharedPreferences {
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
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: java.io.File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): java.io.File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        const val BENCH = "ex-bench"
        const val ROW = "ex-row"
        const val PRESS = "ex-press"

        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
                { "id": "u-sam", "name": "Sam", "avatarColor": "#F97316", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Arms", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" },
                { "id": "ex-press", "name": "Overhead Press", "muscleGroup": "Shoulders", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ]
            }
        """.trimIndent()
    }
}
