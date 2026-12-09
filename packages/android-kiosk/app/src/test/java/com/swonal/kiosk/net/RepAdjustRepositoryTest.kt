package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The +1 / −1 buttons on COMPLETED REPS ([SwonalRepository.adjustSetReps]) as the repository runs
 * them: the corrected count is shown and logged, the weight-off auto-log uses it but a tap never
 * logs by itself, the correction ends with the set (a log here or from a phone, a reset, a lifter
 * switch, a Work-In rotation), the Auto-Complete countdown follows the board's count except that a
 * set counted only by hand starts it at weight off, and a tap sends nothing to the motor.
 */
class RepAdjustRepositoryTest {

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

    private val seedJson = """
        {
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
            { "id": "u-sam", "name": "Sam", "avatarColor": "#10B981", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-calf", "name": "Resisted Calf Raise", "muscleGroup": "Legs", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        /** Every command the (fake) daemon received over its WebSocket, in order. */
        private val wsCommands: MutableList<JsonObject>,
        /** Every HTTP path the (fake) daemon was asked for, in order. */
        private val daemonPaths: MutableList<String>,
        /** The (fake) daemon's end of the kiosk's local socket. */
        private val daemonSocket: AtomicReference<WebSocket?>
    ) {
        /** A message from the daemon over the local socket, as the real daemon sends its frames. */
        fun daemonSends(json: String) {
            assertTrue(daemonSocket.get()?.send(json) == true, "no daemon socket to send on")
        }

        /** What went to the motor since [clearCommands]: WebSocket commands (not the keepalive) and motor HTTP calls. */
        fun motorTraffic(): List<String> {
            val ws = synchronized(wsCommands) {
                wsCommands.mapNotNull { it["type"]?.jsonPrimitive?.content }.filter { it != "ping" }
            }
            val http = synchronized(daemonPaths) { daemonPaths.filter { it.startsWith("/api/") } }
            return ws + http
        }

        fun clearCommands() {
            synchronized(wsCommands) { wsCommands.clear() }
            synchronized(daemonPaths) { daemonPaths.clear() }
        }
    }

    private fun withRepo(body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-rep-adjust-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefsStore = MemoryPrefs()
        val context = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tempDir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefsStore
            override fun getApplicationContext(): Context = this
        }
        val daemon = MockWebServer()
        val paths = mutableListOf<String>()
        val wsCommands = mutableListOf<JsonObject>()
        val openSockets = AtomicInteger(0)
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val socketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openSockets.incrementAndGet()
                daemonSocket.set(webSocket)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                openSockets.decrementAndGet()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                openSockets.decrementAndGet()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                synchronized(wsCommands) { wsCommands += obj }
                // Answer the kiosk's keepalive so it doesn't drop the socket as stalled.
                if (obj["type"]?.jsonPrimitive?.content == "ping") webSocket.send("""{"type":"pong"}""")
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
                synchronized(paths) { paths += path }
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }
        daemon.start()
        val repo = SwonalRepository(
            prefs = SwonalPreferences(context),
            scope = scope,
            localDaemonOverride = LocalDaemonFailSafeClient(
                daemonBaseUrlProvider = { "http://127.0.0.1:${daemon.port}" },
                scope = scope,
                uiAliveCheck = { true }
            ),
            localDbPath = ":memory:",
            seedCatalogJson = seedJson,
            secretCipherOverride = PlaintextTestCipher
        )
        try {
            runBlocking {
                repo.localEngine.initialize(seedJson, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                repo.localDaemon.start()
                withTimeout(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
                repo.start()
                withTimeout(5_000) { while (!repo.uiStateFlow.value.hardwareConnected) delay(20) }
                delay(300) // the start's own state refresh is done
                Harness(repo, wsCommands, paths, daemonSocket).body()
            }
        } finally {
            // Close the daemon socket first, or the mock server can't shut down.
            repo.localDaemon.stop()
            runBlocking { withTimeout(5_000) { while (openSockets.get() > 0) delay(20) } }
            scope.cancel()
            daemon.shutdown()
            tempDir.deleteRecursively()
        }
    }

    /** Starts a calf raise routine of two sets of [targetReps], weight off, and clears the start's motor commands. */
    private suspend fun Harness.startRoutine(targetReps: Int) {
        val ui = repo.uiStateFlow.value
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = ui.users.first { it.name == "Alex" }.id,
                name = "Calves",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(
                            WorkoutBlockItem(
                                exerciseId = ui.exercises.first { it.name == "Resisted Calf Raise" }.id,
                                sets = 2,
                                targetReps = targetReps,
                                targetWeightLb = 20.0
                            )
                        )
                    )
                )
            )
        )
        // The start's set reset runs in the same locked step that shows the routine; its reset_reps
        // to the board goes out right after.
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.activeSessionId == null ||
                repo.uiStateFlow.value.routineSteps.size != 2 ||
                "reset_reps" !in motorTraffic()
            ) delay(20)
        }
        clearCommands()
    }

    private suspend fun Harness.loggedReps(): List<Int> =
        repo.localEngine.listSessions("u-alex").flatMap { s -> s.setLogs.map { it.repsCompleted } }

    private val Harness.calfId: String
        get() = repo.uiStateFlow.value.exercises.first { it.name == "Resisted Calf Raise" }.id

    private suspend fun Harness.awaitLifter(id: String) =
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != id) delay(20) }

    private fun Harness.assertNoCorrection(reps: Int = 0) {
        assertEquals(reps, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)
    }

    /** Weight on, then one frame per board rep count in [counts] (weight still on). */
    private fun Harness.lift(counts: List<Int>) {
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 0))
        counts.forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
    }

    /** The V1 board zeroes its counter in the frame that turns the weight off. */
    private fun Harness.weightOff() = repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0))

    @Test
    fun `taps that reach the target let the weight-off auto-log run with the corrected count`() = withRepo {
        startRoutine(targetReps = 5)
        lift(listOf(1, 2, 3)) // the board missed two reps
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        assertEquals(5, repo.setRepCountFlow.value)
        assertEquals(2, repo.setRepAdjustmentFlow.value)
        // Reaching the target by tapping mid-set logs nothing: the lifter is still lifting.
        delay(400)
        assertEquals(emptyList<Int>(), loggedReps())

        weightOff()
        withTimeout(5_000) { while (loggedReps().isEmpty()) delay(20) }
        assertEquals(listOf(5), loggedReps())
        // Logged: the next set starts at 0 with no correction.
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 0) delay(20) }
        assertEquals(0, repo.setRepAdjustmentFlow.value)
        // The release log is done: −1 / +1 are no longer held off by it.
        withTimeout(5_000) { while (repo.setRepReleaseLogPendingFlow.value) delay(20) }
    }

    @Test
    fun `a tap while the weight-off auto-log waits for another log is refused, and taps work again after it`() = withRepo {
        startRoutine(targetReps = 5)
        lift(listOf(1, 2, 3, 4, 5))
        // Another log (a partner's phone log, say) holds the set-log lock as the weight goes off:
        // the release's auto-log takes the held 5 and waits for it.
        val logSetMutex = SwonalRepository::class.java.getDeclaredField("logSetMutex")
            .apply { isAccessible = true }.get(repo) as kotlinx.coroutines.sync.Mutex
        val busy = AtomicInteger(0)
        val retried = AtomicBoolean(false)
        repo.onLogSetBusyForTest = { busy.incrementAndGet() }
        repo.afterLogSetBusyRetryForTest = { retried.set(true) }
        try {
            assertTrue(logSetMutex.tryLock())
            try {
                weightOff()
                withTimeout(5_000) { while (busy.get() < 1) delay(10) }
                assertTrue(repo.setRepReleaseLogPendingFlow.value, "the buttons show disabled")
                // Refused, and nothing changes: the log will store the released 5.
                assertFalse(repo.adjustSetReps(+1), "+1 accepted while the release log waits")
                assertFalse(repo.adjustSetReps(-1), "-1 accepted while the release log waits")
                assertNoCorrection(reps = 5)
                delay(200)
                assertEquals(emptyList<Int>(), loggedReps())
            } finally {
                logSetMutex.unlock()
            }
            withTimeout(5_000) { while (!retried.get()) delay(10) }
        } finally {
            repo.onLogSetBusyForTest = null
            repo.afterLogSetBusyRetryForTest = null
        }
        assertEquals(listOf(5), loggedReps())
        assertFalse(repo.setRepReleaseLogPendingFlow.value)

        // The next set: taps work as before.
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        lift(listOf(1, 2))
        assertTrue(repo.adjustSetReps(+1))
        assertEquals(3, repo.setRepCountFlow.value)
        assertEquals(1, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `a tap with the weight off never logs by itself, and Complete and Log Set logs the corrected count`() = withRepo {
        startRoutine(targetReps = 5)
        lift(listOf(1, 2, 3))
        weightOff() // 3 of 5: no auto-log
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps())
        assertEquals(3, repo.setRepCountFlow.value)

        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        assertEquals(5, repo.setRepCountFlow.value)
        // Frames keep coming with the weight off: still no log (the auto-log acts only at the weight-off edge).
        repeat(5) { weightOff() }
        delay(400)
        assertEquals(emptyList<Int>(), loggedReps())

        repo.logCompletedSet()
        withTimeout(5_000) { while (loggedReps().isEmpty()) delay(20) }
        assertEquals(listOf(5), loggedReps())
        withTimeout(5_000) { while (repo.setRepAdjustmentFlow.value != 0) delay(20) }
        assertEquals(0, repo.setRepCountFlow.value)
    }

    @Test
    fun `minus one never goes below 0, and a set taken to 0 asks instead of logging`() = withRepo {
        startRoutine(targetReps = 5)
        repo.adjustSetReps(-1)
        assertEquals(0, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)

        lift(listOf(1))
        repo.adjustSetReps(-1)
        repo.adjustSetReps(-1)
        assertEquals(0, repo.setRepCountFlow.value)
        assertEquals(-1, repo.setRepAdjustmentFlow.value)
        weightOff()
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps(), "0 reps never auto-logs")
        // Complete & Log Set with 0 held takes the "No reps counted" path (SetRepsPolicy), which
        // logs nothing until the lifter enters a count.
        repo.logCompletedSet()
        delay(500)
        assertEquals(emptyList<Int>(), loggedReps(), "0 reps is never logged as is")
    }

    @Test
    fun `Reset Reps and a re-grip that counts again clear the correction`() = withRepo {
        startRoutine(targetReps = 10)
        lift(listOf(1, 2, 3, 4))
        repo.adjustSetReps(+1)
        assertEquals(5, repo.setRepCountFlow.value)
        repo.resetReps()
        assertEquals(0, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)

        weightOff()
        lift(listOf(1, 2, 3))
        weightOff()
        repo.adjustSetReps(+1)
        assertEquals(4, repo.setRepCountFlow.value)
        // Weight on again without logging: the new engagement's first rep replaces the held count and its +1.
        lift(listOf(1))
        assertEquals(1, repo.setRepCountFlow.value)
        assertEquals(0, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `a tap sends nothing to the motor`() = withRepo {
        startRoutine(targetReps = 12)
        lift(listOf(2, 3, 4))
        delay(300)
        clearCommands()
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        repo.adjustSetReps(-1)
        delay(500)
        assertEquals(emptyList<String>(), motorTraffic(), "taps with the weight on")
        weightOff()
        clearCommands() // the weight-off frame's own traffic is not the taps'
        repo.adjustSetReps(+1)
        repo.adjustSetReps(-1)
        repo.adjustSetReps(+1)
        delay(500)
        assertEquals(emptyList<String>(), motorTraffic(), "taps on the held count")
        assertNull(repo.owedWeightForTest())
        assertEquals(6, repo.setRepCountFlow.value)
    }

    @Test
    fun `the Auto-Complete countdown follows the board - a tap restarts a running one but never starts one`() = withRepo {
        repo.setAutoCompleteTimerSec(10)
        assertEquals(10, repo.uiStateFlow.value.autoCompleteTimerSec)
        startRoutine(targetReps = 12)

        // Nothing counted by the board: a +1 with the weight off starts no countdown.
        repo.adjustSetReps(+1)
        repeat(3) { weightOff(); delay(50) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        repo.adjustSetReps(-1)

        // The board counts 3 (of 12, no auto-log): the weight-off countdown starts.
        lift(listOf(1, 2, 3))
        weightOff()
        val first = repo.uiStateFlow.value.autoCompleteCountdown
        assertNotNull(first)
        delay(200)
        // A tap restarts it in full, from the next frame.
        repo.adjustSetReps(+1)
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        weightOff()
        val restarted = repo.uiStateFlow.value.autoCompleteCountdown
        assertNotNull(restarted)
        assertTrue(restarted!!.startedAtMs > first!!.startedAtMs, "restarted: $first -> $restarted")
        assertEquals(4, repo.setRepCountFlow.value)

        // A ✕ still holds it off: a tap doesn't re-arm it.
        repo.cancelAutoComplete()
        repo.adjustSetReps(+1)
        repeat(3) { weightOff(); delay(50) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        assertEquals(emptyList<Int>(), loggedReps())
    }

    @Test
    fun `a lifter switch drops the correction, and switching back doesn't bring it back`() = withRepo {
        startRoutine(targetReps = 10)
        lift(listOf(1, 2, 3))
        repo.adjustSetReps(+1)
        weightOff()
        assertEquals(4, repo.setRepCountFlow.value)
        assertEquals(1, repo.setRepAdjustmentFlow.value)

        repo.switchUser("u-sam")
        awaitLifter("u-sam")
        weightOff()
        assertNoCorrection()
        repo.switchUser("u-alex")
        awaitLifter("u-alex")
        weightOff()
        assertNoCorrection()
        assertEquals(emptyList<Int>(), loggedReps())
    }

    @Test
    fun `a phone log of the set shown ends it, correction and all`() = withRepo {
        startRoutine(targetReps = 10)
        lift(listOf(1, 2, 3))
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        weightOff()
        assertEquals(5, repo.setRepCountFlow.value)

        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        repo.logRemoteSet(sessionId, calfId, "u-alex", setNumber = 1) { lifterId ->
            repo.localEngine.logSet(
                sessionId = sessionId, userId = lifterId, exerciseId = calfId, setNumber = 1,
                weightLb = 20.0, repsCompleted = 3, remote = true
            )
        }.getOrThrow()
        // The phone's own count is what it logged; the kiosk's corrected count went with the set.
        assertEquals(listOf(3), loggedReps())
        assertNoCorrection()
        weightOff()
        assertNoCorrection()
    }

    @Test
    fun `a Work-In rotation starts the next lifter with no correction, from the kiosk or the server`() = withRepo {
        repo.setPartnerMode(true)
        assertTrue(repo.uiStateFlow.value.sessionState.partnerModeEnabled)
        startRoutine(targetReps = 5)
        awaitLifter("u-alex")

        // Alex's set, corrected to the target: the weight-off auto-log logs it and rotates to Sam.
        lift(listOf(1, 2, 3))
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        weightOff()
        withTimeout(5_000) { while (loggedReps().isEmpty()) delay(20) }
        assertEquals(listOf(5), loggedReps())
        awaitLifter("u-sam")
        weightOff()
        assertNoCorrection()

        // Sam's set, corrected but not logged, when the server rotates back to Alex (a phone's log):
        // a tap before any frame is for Alex's set, without Sam's correction.
        lift(listOf(1, 2))
        repo.adjustSetReps(+1)
        weightOff()
        assertEquals(3, repo.setRepCountFlow.value)
        repo.localEngine.setActiveUser("u-alex")
        repo.handleServerMessageForTest(WsInboundMessage.PartnerRotated("u-alex", 20.0, calfId))
        awaitLifter("u-alex")
        repo.adjustSetReps(+1)
        assertEquals(1, repo.setRepCountFlow.value)
        assertEquals(1, repo.setRepAdjustmentFlow.value)
        weightOff()
        assertEquals(1, repo.setRepCountFlow.value)
    }

    @Test
    fun `with Auto-Complete on, a set counted only by hand starts the countdown at weight off and logs itself`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        // Frames stream before the workout starts, as on the Tonal: the timer sees the start's reset
        // (the set before it ends, and with it the start's own cancel of any countdown).
        weightOff()
        startRoutine(targetReps = 12)

        // Weight on, the board counts nothing (a short move), the lifter taps +1 four times.
        lift(emptyList())
        repeat(4) { repo.adjustSetReps(+1) }
        repeat(5) { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 0)); delay(20) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown, "never under load")
        assertEquals(4, repo.setRepCountFlow.value)

        // Weight off: the countdown starts as for a counted set, and logs the hand count when it runs out.
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        assertEquals(emptyList<Int>(), loggedReps())
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(4), loggedReps())
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 0) delay(20) }
        assertEquals(0, repo.setRepAdjustmentFlow.value)
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // The next set, again counted only by hand: the last fire doesn't hold it off.
        lift(emptyList())
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        // A ✕ holds it off: nothing more is logged.
        repo.cancelAutoComplete()
        repeat(20) { weightOff(); delay(200) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        assertEquals(listOf(4), loggedReps())
    }

    @Test
    fun `with Auto-Complete on, a routine started before any frame still starts the countdown for a hand count`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        // No frame yet: the start's cancel of the countdown lands before the timer has seen a set.
        startRoutine(targetReps = 12)

        lift(emptyList())
        repeat(3) { repo.adjustSetReps(+1) }
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(3), loggedReps())
    }

    @Test
    fun `Reset Reps after a countdown ran out drops its log, so a +1 on the next set isn't logged by it`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // Between the fire and its log, before any frame tells the timer: Reset Reps, then a +1.
        val hookRan = AtomicBoolean(false)
        repo.beforeAutoCompleteLogForTest = {
            repo.beforeAutoCompleteLogForTest = null
            repo.resetReps()
            repo.adjustSetReps(+1)
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        delay(500)
        assertEquals(emptyList<Int>(), loggedReps())
        assertEquals(1, repo.setRepCountFlow.value, "the +1 stays on the set shown")
        assertEquals(1, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `Reset Reps after a countdown's log took its fire, before it read the count, logs nothing, not the +1 on the next set`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // The log owns the set-log lock and its guard took the fire; before it reads the count, the
        // phone's Reset Reps and a +1 on the kiosk land (neither takes the set-log lock).
        val hookRan = AtomicBoolean(false)
        repo.afterAutoCompleteGuardForTest = {
            repo.afterAutoCompleteGuardForTest = null
            repo.resetReps()
            repo.adjustSetReps(+1)
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        delay(500)
        assertEquals(emptyList<Int>(), loggedReps())
        assertEquals(1, repo.setRepCountFlow.value, "the +1 stays on the set shown")
        assertEquals(1, repo.setRepAdjustmentFlow.value)
    }

    @Test
    fun `a set taken to 0 just as its countdown ran out logs nothing, and a +1 back gets a countdown that logs it`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // −3 lands after the log took the fire, before it read the count: nothing to log.
        val hookRan = AtomicBoolean(false)
        repo.afterAutoCompleteGuardForTest = {
            repo.afterAutoCompleteGuardForTest = null
            repeat(3) { repo.adjustSetReps(-1) }
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        repeat(5) { weightOff(); delay(50) }
        assertEquals(emptyList<Int>(), loggedReps())
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown, "nothing to log: no countdown at 0")

        // +1 back: the set has a rep again and gets a fresh countdown, which logs it.
        repo.adjustSetReps(+1)
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(1), loggedReps())
    }

    @Test
    fun `a cancel after a countdown's log took its fire wins over that log's re-arm when it finds nothing to log`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // After the log cancelled the countdown, before it read the count: −3 to 0, then a ✕ (a tap
        // in flight as the countdown ran out).
        val hookRan = AtomicBoolean(false)
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            repeat(3) { repo.adjustSetReps(-1) }
            repo.cancelAutoComplete()
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        delay(300)

        // The ✕ holds: a +1 back gets no countdown, and nothing is logged.
        repo.adjustSetReps(+1)
        repeat(20) { weightOff(); delay(200) }
        assertNull(repo.uiStateFlow.value.autoCompleteCountdown)
        assertEquals(emptyList<Int>(), loggedReps())
        assertEquals(1, repo.setRepCountFlow.value)
    }

    @Test
    fun `a countdown's log that lost its set doesn't hold off the next set counted only by hand`() = withRepo {
        repo.setAutoCompleteTimerSec(3)
        weightOff()
        startRoutine(targetReps = 12)
        lift(listOf(1, 2, 3))
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)

        // After the log took its fire, before it reads the count: Reset Reps, and a frame that tells
        // the timer the set ended (which lets the next set's countdown run).
        val hookRan = AtomicBoolean(false)
        repo.afterLogSnapshotForTest = {
            repo.afterLogSnapshotForTest = null
            repo.resetReps()
            weightOff()
            hookRan.set(true)
        }
        withTimeout(8_000) {
            while (!hookRan.get()) {
                weightOff()
                delay(50)
            }
        }
        delay(300)
        assertEquals(emptyList<Int>(), loggedReps())

        // The next set, counted only by hand: turning the weight off starts its countdown, which logs it.
        lift(emptyList())
        repo.adjustSetReps(+1)
        repo.adjustSetReps(+1)
        weightOff()
        assertNotNull(repo.uiStateFlow.value.autoCompleteCountdown)
        withTimeout(8_000) {
            while (loggedReps().isEmpty()) {
                weightOff()
                delay(50)
            }
        }
        assertEquals(listOf(2), loggedReps())
    }

    @Test
    fun `a Companion's step load reads the board's count - a tap neither holds it back nor lets it go`() = withRepo {
        startRoutine(targetReps = 12)
        val answers = CopyOnWriteArrayList<StepLoadStatus>()
        /** The board's weight-off frame, from the daemon itself, so the kiosk knows the weight is off now. */
        suspend fun daemonWeightOff() {
            daemonSends("""{"type":"telemetry","weight_enabled":false,"rep_count":0,"accessory":"HANDLES"}""")
            withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(10) }
        }

        // Counted only by hand: the board counted nothing, so the step's weight goes out now.
        lift(emptyList())
        repeat(2) { repo.adjustSetReps(+1) }
        daemonWeightOff()
        clearCommands()
        repo.applyRemoteStepLoad("s1", null, 30.0, null, null, null) { answers += it }
        assertEquals(StepLoadStatus.SENT, answers.last().state, "${answers.map { it.state + "/" + it.reason }}")
        withTimeout(5_000) { while ("set_weight" !in motorTraffic()) delay(20) }
        assertEquals(2, repo.setRepCountFlow.value, "the hand count stays on the set shown")

        // Board reps taken back to 0 by hand: that set was still lifted at the motor's load, so the next step's
        // weight is owed while it is unlogged, as with no correction.
        repo.resetReps()
        lift(listOf(1, 2, 3))
        repeat(3) { repo.adjustSetReps(-1) }
        daemonWeightOff()
        assertEquals(0, repo.setRepCountFlow.value)
        clearCommands()
        repo.applyRemoteStepLoad("s2", null, 40.0, null, null, null) { answers += it }
        assertEquals(StepLoadStatus.OWED, answers.last().state, "${answers.map { it.state + "/" + it.reason }}")
        assertEquals(StepLoadStatus.REASON_SET_UNLOGGED, answers.last().reason)
        daemonWeightOff()
        delay(300)
        assertTrue("set_weight" !in motorTraffic(), "${motorTraffic()}")
        assertEquals(40.0, repo.owedWeightForTest())
    }
}
