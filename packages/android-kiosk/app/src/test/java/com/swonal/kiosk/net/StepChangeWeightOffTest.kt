package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.markPushedClean
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.CoachSuggestedAction
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.LOAD_REFUSED_ENGAGED
import com.swonal.kiosk.model.LOAD_REFUSED_LINK_LOST
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.REQUIRE_DISENGAGED
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Whether the kiosk sent this command with require_disengaged. */
private fun JsonObject.requiresDisengaged(): Boolean = this[REQUIRE_DISENGAGED]?.jsonPrimitive?.booleanOrNull == true

/**
 * The step or exercise shown never changes until the weight is confirmed off: a logged set's
 * advance, Next/Prev, an exercise pick and a workout start turn the weight off first, and when it
 * still reads on they change nothing on screen and send nothing to the motor.
 */
class StepChangeWeightOffTest {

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
            { "id": "u-bea", "name": "Bea", "avatarColor": "#10B981", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-squat", "name": "Front Squat", "muscleGroup": "Legs", "accessory": "BAR", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-pushdown", "name": "Rope Pushdown", "muscleGroup": "Arms", "accessory": "ROPE", "defaultWeight": 30, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private class Harness(
        val repo: SwonalRepository,
        val messages: MutableList<String>,
        /** Every command the (fake) daemon received over its WebSocket, in order. */
        private val wsCommands: MutableList<JsonObject>,
        private val daemonPaths: List<String>,
        /** While set, the daemon reports the weight off as soon as it is asked to disengage. */
        val confirmOff: AtomicBoolean,
        /** The daemon's side of the kiosk's latest WebSocket, to push messages to the kiosk. */
        private val daemonSocket: AtomicReference<WebSocket?>,
        /** While set, the daemon answers expect_accessory with an error (e.g. an attachment it doesn't know). */
        val rejectExpectAccessory: AtomicBoolean,
        /** What the daemon answers on /health (e.g. its configured weight range). */
        val healthJson: AtomicReference<String>,
        /**
         * While set (ENGAGED or LINK_LOST), the daemon refuses every set_accessory and set_weight
         * sent with require_disengaged, as tonal-daemon does with the weight on or its board link
         * down: an error reply naming the command, and nothing else (no reply on success).
         */
        val refuseLoads: AtomicReference<String?>,
        /** Runs on the daemon's side as each emergency disengage reaches its HTTP fallback. */
        val onDisable: AtomicReference<(() -> Unit)?>
    ) {
        fun commands(type: String): List<JsonObject> = synchronized(wsCommands) {
            wsCommands.filter { it["type"]?.jsonPrimitive?.content == type }
        }

        fun commandTypes(): List<String> = synchronized(wsCommands) {
            wsCommands.mapNotNull { it["type"]?.jsonPrimitive?.content }.filter { it != "ping" }
        }

        fun clearCommands() = synchronized(wsCommands) { wsCommands.clear() }

        /** How many `reset_reps` the daemon has received since the commands were last cleared. */
        fun resetsSent(): Int = commandTypes().count { it == "reset_reps" }

        /** The attachment and weight commands the daemon received: what must not go out under load. */
        fun motorChanges(): List<JsonObject> = commands("set_accessory") + commands("set_weight")

        /**
         * The motor commands, in order: "set_accessory:X", "set_weight:LB", "enable_weight", each
         * with "!" appended when sent with require_disengaged.
         */
        fun motorLog(): List<String> = synchronized(wsCommands) {
            wsCommands.mapNotNull {
                val flag = if (it.requiresDisengaged()) "!" else ""
                when (it["type"]?.jsonPrimitive?.content) {
                    "set_accessory" -> "set_accessory:${it["accessory"]!!.jsonPrimitive.content}$flag"
                    "set_weight" -> "set_weight:${it["weight_lb"]!!.jsonPrimitive.double}$flag"
                    "enable_weight" -> "enable_weight$flag"
                    else -> null
                }
            }
        }

        fun accessoriesSent(): List<String> = commands("set_accessory").map { it["accessory"]!!.jsonPrimitive.content }

        /** The attachments declared with expect_accessory, in order (null: cleared). */
        fun declarations(): List<String?> = commands("expect_accessory").map {
            val acc = it["accessory"]
            if (acc == null || acc is JsonNull) null else acc.jsonPrimitive.content
        }

        /** The attachment commands, in order: "expect:X" for expect_accessory, "set:X" for set_accessory. */
        fun attachmentCommands(): List<String> = synchronized(wsCommands) {
            wsCommands.mapNotNull {
                val acc = it["accessory"]?.let { a -> if (a is JsonNull) null else a.jsonPrimitive.content }
                when (it["type"]?.jsonPrimitive?.content) {
                    "expect_accessory" -> "expect:$acc"
                    "set_accessory" -> "set:$acc"
                    else -> null
                }
            }
        }

        /** The daemon pushes [json] to the kiosk over its WebSocket. */
        fun daemonSends(json: String) {
            assertTrue(daemonSocket.get()?.send(json) == true, "no daemon socket to send on")
        }

        /** How many emergency disengages reached the daemon's HTTP fallback so far. */
        fun disableRequests(): Int = synchronized(daemonPaths) { daemonPaths.count { it == "/api/motor/disable" } }
    }

    private fun withRepo(seed: String = seedJson, body: suspend Harness.() -> Unit) {
        val tempDir = Files.createTempDirectory("swonal-step-weight-off-test-").toFile()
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
        val confirmOff = AtomicBoolean(false)
        val rejectExpect = AtomicBoolean(false)
        val healthJson = AtomicReference("{}")
        val refuseLoads = AtomicReference<String?>(null)
        val onDisable = AtomicReference<(() -> Unit)?>(null)
        val daemonSocket = AtomicReference<WebSocket?>(null)
        val repoRef = AtomicReference<SwonalRepository?>(null)
        val openSockets = AtomicInteger(0)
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
                if (obj["type"]?.jsonPrimitive?.content == "expect_accessory" && rejectExpect.get()) {
                    webSocket.send("""{"type":"error","command":"expect_accessory","message":"Unsupported accessory"}""")
                }
                val type = obj["type"]?.jsonPrimitive?.content
                val refusal = refuseLoads.get()
                if (refusal != null && obj.requiresDisengaged() && (type == "set_accessory" || type == "set_weight")) {
                    webSocket.send("""{"type":"error","code":"$refusal","command":"$type","message":"Refused: weight is engaged"}""")
                }
            }
        }
        daemon.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path == "/ws") return MockResponse().withWebSocketUpgrade(socketListener)
                synchronized(paths) { paths += path }
                if (path == "/health") return MockResponse().setResponseCode(200).setBody(healthJson.get())
                if (path == "/api/motor/disable") onDisable.get()?.invoke()
                if (path == "/api/motor/disable" && confirmOff.get()) {
                    repoRef.get()?.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false))
                }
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
            seedCatalogJson = seed,
            secretCipherOverride = PlaintextTestCipher
        )
        repoRef.set(repo)
        val messages = Collections.synchronizedList(mutableListOf<String>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        try {
            runBlocking {
                repo.localEngine.initialize(seed, includeDemoUsersAndRoutines = false)
                repo.refreshAppState()
                // Motor commands go to the daemon over its WebSocket.
                repo.localDaemon.start()
                // Generous: a loaded CI runner has taken over 5 s to open the mock daemon's socket.
                withTimeout(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
                Harness(repo, messages, wsCommands, paths, confirmOff, daemonSocket, rejectExpect, healthJson, refuseLoads, onDisable).body()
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

    /**
     * Starts Bench (handles) -> Front Squat (bar) -> Rope Pushdown (rope), one set each, weight off.
     * [viaMotor]: wait for the daemon to receive the first step's attachment and weight, and the
     * start's `reset_reps` after them, before the commands are cleared (false when no daemon link is
     * up): a start's late reset can't then pass for a later step change's or set log's reset.
     * [exercises]: the steps' exercises instead (the first must be Bench).
     */
    private suspend fun Harness.startRoutine(
        viaMotor: Boolean = true,
        exercises: List<String> = listOf("Bench Press", "Front Squat", "Rope Pushdown")
    ) {
        val ui = repo.uiStateFlow.value
        val alexId = ui.users.first { it.name == "Alex" }.id
        val items = exercises.map { name ->
            WorkoutBlockItem(exerciseId = ui.exercises.first { it.name == name }.id, sets = 1, targetReps = 10, targetWeightLb = 30.0)
        }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = alexId,
                name = "Mixed",
                blocks = items.map { WorkoutBlock(blockType = "STRAIGHT_SET", restSeconds = 60, items = listOf(it)) }
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.activeSessionId == null ||
                repo.uiStateFlow.value.routineSteps.size != exercises.size ||
                (viaMotor && (accessoriesSent() != listOf("HANDLES") || commands("set_weight").isEmpty() ||
                    "reset_reps" !in commandTypes()))
            ) delay(20)
        }
        clearCommands()
    }

    private fun Harness.daemonReports(weightOn: Boolean, accessory: String = "HANDLES", linkLost: Boolean = false) =
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = weightOn, accessory = accessory, linkLost = linkLost))

    private suspend fun Harness.setsLogged(): Int {
        val ui = repo.uiStateFlow.value
        val sessionId = ui.sessionState.activeSessionId
        return repo.localEngine.listSessions(ui.users.first { it.name == "Alex" }.id)
            .firstOrNull { it.id == sessionId }?.setLogs?.size ?: 0
    }

    /** Runs [action] and returns the kiosk messages it shows (they arrive on another thread). */
    private suspend fun Harness.messagesFrom(expected: Int, action: () -> Unit): List<String> {
        messages.clear()
        action()
        withTimeout(5_000) { while (messages.size < expected) delay(10) }
        delay(150) // room for a further (unexpected) message or motor command to show up
        return messages.toList()
    }

    /** [messagesFrom] for a suspending [action] (a phone's set log). */
    private suspend fun Harness.messagesFromSuspend(expected: Int, action: suspend () -> Unit): List<String> {
        messages.clear()
        action()
        withTimeout(5_000) { while (messages.size < expected) delay(10) }
        delay(150) // room for a further (unexpected) message or motor command to show up
        return messages.toList()
    }

    /**
     * The weight a refusal leaves owed. A step change's attachment and weight are refused in two
     * replies: the message comes with the first, the weight is owed once the second is handled.
     */
    private suspend fun Harness.awaitOwedWeight(lb: Double) {
        withTimeoutOrNull(5_000) { while (repo.owedWeightForTest() != lb) delay(10) }
        assertEquals(lb, repo.owedWeightForTest())
    }

    private fun Harness.userId(name: String): String = repo.uiStateFlow.value.users.first { it.name == name }.id

    private suspend fun Harness.switchTo(name: String) {
        val id = userId(name)
        repo.switchUser(id)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != id) delay(20) }
    }

    /** A one-step Rope Pushdown (rope) workout. */
    private fun Harness.armsBlocks(): List<WorkoutBlock> {
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }
        return listOf(
            WorkoutBlock(
                blockType = "STRAIGHT_SET",
                restSeconds = 60,
                items = listOf(WorkoutBlockItem(exerciseId = pushdown.id, sets = 1, targetReps = 10, targetWeightLb = 30.0))
            )
        )
    }

    private fun Harness.assertOnStep(idx: Int, exerciseName: String) {
        val ui = repo.uiStateFlow.value
        assertEquals(idx, ui.currentStepIdx)
        assertEquals(exerciseName, ui.activeExercise?.name)
    }

    @Test
    fun `a set logged under load stays on its step until the weight is off`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true)
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())
        assertTrue(disableRequests() > 0, "the weight must be turned off first")
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // This step's set is logged: another tap logs nothing and says what to do instead.
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        // Nor does turning the weight off with the reps still on the counter (the release
        // auto-log, with the Auto-Complete timer Off).
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 10))
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 10))
        delay(300)
        assertEquals(1, setsLogged())
        assertOnStep(0, "Bench Press")

        // Once the weight is off, Next shows the squat step and sends its attachment.
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }

        // And its set logs as usual.
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 2) delay(20) }
        assertEquals(2, setsLogged())
    }

    @Test
    fun `a step waiting to advance stays logged until the routine is started again`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true)
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })

        // Re-picking the same lifter is no switch: still nothing to log.
        val alexId = repo.uiStateFlow.value.users.first { it.name == "Alex" }.id
        repo.switchUser(alexId)
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())

        // A new run of the routine starts its first step afresh.
        daemonReports(weightOn = false)
        startRoutine()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        assertEquals(1, setsLogged())
    }

    @Test
    fun `switching lifters away and back keeps the step held for the lifter who logged it`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true)
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })

        switchTo("Bea")
        switchTo("Alex")
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())

        // Another lifter's set on that step is theirs to log.
        switchTo("Bea")
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.committedSetCountForTest() != 2L) delay(20) }
        assertOnStep(0, "Bench Press")
    }

    @Test
    fun `a confirmed disengage sends the workout's attachment and starts it`() = withRepo {
        startRoutine()
        confirmOff.set(true)
        daemonReports(weightOn = true)
        repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Arms" || accessoriesSent() != listOf("ROPE")) delay(20)
        }
        assertOnStep(0, "Rope Pushdown")
        val types = commandTypes()
        assertTrue(types.indexOf("disable_weight") in 0 until types.indexOf("set_accessory"), "disable before the attachment: $types")
    }

    @Test
    fun `a queued workout started under load stays queued and keeps the current session`() = withRepo {
        startRoutine()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        repo.localEngine.queueWorkout(
            QueuedWorkoutPayload(userId = userId("Alex"), templateName = "Arms", blocks = armsBlocks())
        )
        repo.refreshAppState() // the kiosk shows the engine's queued workout
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)

        daemonReports(weightOn = true)
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.startQueuedWorkout() })
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
        assertEquals("Arms", repo.localEngine.getSessionState().queuedWorkout?.templateName)
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // Once the weight is off it starts, and only then leaves the queue: just after it shows (the
        // start clears the queue once it has applied), so wait for that rather than race it.
        daemonReports(weightOn = false)
        repo.startQueuedWorkout()
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Arms" || accessoriesSent() != listOf("ROPE")) delay(20)
        }
        withTimeout(5_000) { while (repo.localEngine.getSessionState().queuedWorkout != null) delay(20) }
    }

    @Test
    fun `a confirmed disengage sends the next step's attachment and advances`() = withRepo {
        startRoutine()
        confirmOff.set(true)
        daemonReports(weightOn = true)
        messages.clear()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1 || accessoriesSent() != listOf("BAR")) delay(20) }
        assertOnStep(1, "Front Squat")
        val types = commandTypes()
        assertTrue(types.indexOf("disable_weight") in 0 until types.indexOf("set_accessory"), "disable before the attachment: $types")
        assertTrue(messages.none { it == SET_LOGGED_WEIGHT_ON }, "nothing to tell: $messages")
    }

    /**
     * The weight reads on once, right as the next step's attachment is about to be sent (after the
     * advance found it off): what a Smart Handle press landing in between looks like.
     */
    private fun Harness.weightOnAtNextAttachmentSend(): AtomicBoolean {
        val flipped = AtomicBoolean(false)
        repo.beforeSetAccessoryForTest = {
            if (flipped.compareAndSet(false, true)) daemonReports(weightOn = true)
        }
        return flipped
    }

    @Test
    fun `a weight that reads on as the next attachment is sent holds the logged step`() = withRepo {
        startRoutine()
        val flipped = weightOnAtNextAttachmentSend()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertTrue(flipped.get())
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // Held: another tap logs nothing.
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())

        // Once the weight is off, Next shows the squat step and sends its attachment.
        repo.beforeSetAccessoryForTest = null
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
    }

    @Test
    fun `Next whose attachment send finds the weight on changes nothing`() = withRepo {
        startRoutine()
        val flipped = weightOnAtNextAttachmentSend()
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertTrue(flipped.get())
        assertOnStep(0, "Bench Press")
        assertEquals(emptyList<JsonObject>(), motorChanges())

        repo.beforeSetAccessoryForTest = null
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
    }

    /**
     * The weight reads on once, right after the next attachment was sent and before its weight is:
     * what a Smart Handle press landing in between looks like.
     */
    private fun Harness.weightOnAfterAttachmentSend(): AtomicBoolean {
        val attachmentSent = AtomicBoolean(false)
        val flipped = AtomicBoolean(false)
        repo.beforeSetAccessoryForTest = { attachmentSent.set(true) }
        repo.beforeSetWeightForTest = {
            if (attachmentSent.get() && flipped.compareAndSet(false, true)) daemonReports(weightOn = true)
        }
        return flipped
    }

    @Test
    fun `a weight that reads on just after the next attachment is sent is turned off`() = withRepo {
        // A logged set's advance.
        startRoutine()
        val flipped = weightOnAfterAttachmentSend()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertTrue(flipped.get())
        assertOnStep(0, "Bench Press")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
        // The squat's attachment isn't left under load while the bench step is shown.
        withTimeout(5_000) { while (disableRequests() < 1) delay(20) }

        // A workout start.
        repo.beforeSetAccessoryForTest = null
        repo.beforeSetWeightForTest = null
        daemonReports(weightOn = false)
        clearCommands()
        val disablesBefore = disableRequests()
        val flippedAtStart = weightOnAfterAttachmentSend()
        assertEquals(
            listOf(WEIGHT_ON_NOT_CHANGED),
            messagesFrom(1) {
                repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
            }
        )
        assertTrue(flippedAtStart.get())
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        withTimeout(5_000) { while (accessoriesSent() != listOf("ROPE")) delay(20) }
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
        withTimeout(5_000) { while (disableRequests() <= disablesBefore) delay(20) }
    }

    @Test
    fun `an attachment sent for a step that isn't shown is put back once the weight is off`() = withRepo {
        startRepo()
        startRoutine()
        weightOnAfterAttachmentSend()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        // The squat's bar reached the motor: the bench's handles are declared and owed again.
        assertEquals(listOf("BAR"), accessoriesSent())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        assertEquals("HANDLES", repo.pendingAttachmentResendForTest())
        repo.beforeSetAccessoryForTest = null
        repo.beforeSetWeightForTest = null
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().size >= 2 }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("BAR", "HANDLES"), accessoriesSent())
        assertEquals(null, repo.pendingAttachmentResendForTest())
        assertOnStep(0, "Bench Press")
    }

    @Test
    fun `a set of the same exercise and load still advances if the weight comes on during the send`() = withRepo {
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Bench",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(WorkoutBlockItem(exerciseId = bench.id, sets = 2, targetReps = 10, targetWeightLb = 30.0))
                    )
                )
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Bench" || commands("set_weight").isEmpty()) delay(20)
        }
        // The daemon has the step's load: the next set changes nothing.
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, targetWeightLb = 30.0))
        val flipped = AtomicBoolean(false)
        repo.beforeSetAccessoryForTest = {
            if (flipped.compareAndSet(false, true)) {
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, targetWeightLb = 30.0))
            }
        }
        messages.clear()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.committedSetCountForTest() != 1L) delay(20) }
        assertTrue(flipped.get())
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        assertTrue(messages.none { it == SET_LOGGED_WEIGHT_ON }, "nothing to tell: $messages")
        assertEquals(0, disableRequests())
    }

    @Test
    fun `the next step's attachment is sent before the step is shown`() = withRepo {
        startRoutine()
        // The step shown as each attachment is sent.
        val shownAtSend = Collections.synchronizedList(mutableListOf<Int>())
        repo.beforeSetAccessoryForTest = { shownAtSend += repo.uiStateFlow.value.currentStepIdx }

        // A logged set's advance.
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1 || accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(listOf(0), shownAtSend.toList())

        // Next.
        repo.stepRoutine(1)
        assertOnStep(2, "Rope Pushdown")
        assertEquals(listOf(0, 1), shownAtSend.toList())
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR", "ROPE")) delay(20) }

        // A workout start.
        val templates = Collections.synchronizedList(mutableListOf<String?>())
        repo.beforeSetAccessoryForTest = { templates += repo.uiStateFlow.value.activeTemplateName }
        repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeTemplateName != "Arms") delay(20) }
        assertEquals(listOf<String?>("Mixed"), templates.toList())
    }

    @Test
    fun `Next under load that can't confirm the weight off changes nothing`() = withRepo {
        startRoutine()
        daemonReports(weightOn = true)
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        assertTrue(disableRequests() > 0, "the weight must be turned off first")
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    @Test
    fun `an exercise pick or a workout start under load changes nothing`() = withRepo {
        startRoutine()
        val steps = repo.uiStateFlow.value.routineSteps
        daemonReports(weightOn = true)
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.selectFreeExercise(squat) })
        assertOnStep(0, "Bench Press")
        assertSame(steps, repo.uiStateFlow.value.routineSteps)

        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }
        val template = WorkoutTemplate(
            id = "",
            userId = repo.uiStateFlow.value.users.first().id,
            name = "Arms",
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(WorkoutBlockItem(exerciseId = pushdown.id, sets = 1, targetReps = 10, targetWeightLb = 30.0))
                )
            )
        )
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.startWorkoutTemplate(template) })
        assertOnStep(0, "Bench Press")
        assertSame(steps, repo.uiStateFlow.value.routineSteps)
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    /**
     * Runs the repository's own connection watchers too (the harness only starts the daemon link),
     * so it sees the hardware connected, as the app does.
     */
    private suspend fun Harness.startRepo() {
        repo.start()
        withTimeout(5_000) { while (!repo.uiStateFlow.value.hardwareConnected) delay(20) }
        delay(300) // the start's own state refresh is done
    }

    /** The daemon link drops: no link is left to carry a motor command. */
    private suspend fun Harness.dropLink() {
        repo.localDaemon.stop()
        withTimeout(5_000) {
            while (repo.localDaemon.connected.value || repo.uiStateFlow.value.hardwareConnected) delay(20)
        }
    }

    private suspend fun Harness.restoreLink() {
        repo.localDaemon.start()
        withTimeout(5_000) {
            while (!repo.localDaemon.connected.value || !repo.uiStateFlow.value.hardwareConnected) delay(20)
        }
    }

    @Test
    fun `a step change no link carried while the hardware was connected is held`() = withRepo {
        startRepo()
        startRoutine()
        dropLink()
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())

        // Held: another tap logs nothing and says why.
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        // Next can't reach the motor either.
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // The link is back: a tap no longer says the motor can't be reached.
        restoreLink()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        // The weight reads off: Next shows the squat step and sends its attachment.
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent().lastOrNull() != "BAR") delay(20) }
    }

    @Test
    fun `a workout start that can't reach the motor leaves no empty session behind`() = withRepo {
        startRepo()
        startRoutine()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val sessionsBefore = repo.localEngine.listSessions(userId("Alex")).map { it.id }
        val rowsBefore = sessionRowIds(userId("Alex"))
        dropLink()
        assertEquals(
            listOf(MOTOR_UNREACHABLE_NOT_CHANGED),
            messagesFrom(1) {
                repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
            }
        )
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
        // The start made a session before its send failed; it's gone, not left open in History.
        assertEquals(sessionsBefore, repo.localEngine.listSessions(userId("Alex")).map { it.id })
        // Not just hidden: the row itself is dropped.
        assertEquals(rowsBefore.sorted(), sessionRowIds(userId("Alex")).sorted())
    }

    @Test
    fun `a workout start superseded while its session is created never shows its session or lifter`() = withRepo {
        startRepo()
        startRoutine()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val alexSessions = repo.localEngine.listSessions(userId("Alex")).map { it.id }
        val created = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repo.afterWorkoutSessionCreatedForTest = {
            created.complete(Unit)
            release.await()
        }
        daemonReports(weightOn = false)
        repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Bea"), name = "Arms", blocks = armsBlocks()))
        withTimeout(5_000) { created.await() }
        // The start saved its session, but neither it nor Bea is active yet.
        val preparedId = sessionRowIds(userId("Bea")).single()
        assertTrue(preparedId != sessionBefore)
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(sessionBefore, repo.uiStateFlow.value.sessionState.activeSessionId)
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        assertEquals(userId("Alex"), repo.uiStateFlow.value.sessionState.activeUserId)

        // Next on the kiosk while the start's session is being created: it supersedes the start.
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        repo.afterWorkoutSessionCreatedForTest = null
        release.complete(Unit)
        withTimeout(5_000) { while (sessionRowIds(userId("Bea")).isNotEmpty()) delay(20) }
        delay(200) // room for the start to show anything

        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        assertOnStep(1, "Front Squat")
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        assertEquals(sessionBefore, repo.uiStateFlow.value.sessionState.activeSessionId)
        // The unused session is gone, not left open in History.
        assertEquals(emptyList<String>(), repo.localEngine.listSessions(userId("Bea")).map { it.id })
        assertEquals(emptyList<String>(), sessionRowIds(userId("Bea")))
        assertEquals(alexSessions, repo.localEngine.listSessions(userId("Alex")).map { it.id })
    }

    @Test
    fun `a workout start paused once its session is prepared shows nothing and a set logged then goes to the workout shown`() = withRepo {
        startRepo()
        startRoutine()
        val alex = userId("Alex")
        val bea = userId("Bea")
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val savedBefore = savedLifter()
        val committed0 = repo.committedSetCountForTest()
        // Every state the engine publishes (what the kiosk mirrors and broadcasts to other clients).
        val published = java.util.concurrent.CopyOnWriteArrayList<Pair<String?, String>>()
        repo.localEngine.beforeSessionStatePublishForTest = {
            val st = repo.localEngine.getSessionState()
            published += st.activeSessionId to st.activeUserId
        }
        val created = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repo.afterWorkoutSessionCreatedForTest = {
            repo.afterWorkoutSessionCreatedForTest = null
            created.complete(Unit)
            release.await()
        }
        try {
            daemonReports(weightOn = false)
            repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = bea, name = "Arms", blocks = armsBlocks()))
            withTimeout(5_000) { created.await() }

            // Prepared, not active: nothing of it is shown, published or saved as the lifter.
            assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
            assertEquals(sessionBefore, repo.uiStateFlow.value.sessionState.activeSessionId)
            assertEquals(alex, repo.localEngine.getSessionState().activeUserId)
            assertEquals(alex, repo.uiStateFlow.value.sessionState.activeUserId)
            assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
            assertTrue(published.none { (sid, uid) -> uid == bea || sid != sessionBefore }, "published: $published")
            assertEquals(savedBefore, savedLifter())
            val preparedId = sessionRowIds(bea).single()
            assertTrue(repo.localEngine.listSessions(bea).isEmpty(), "the prepared session is listed")

            // A set logged now goes to Alex's session, the workout shown.
            repo.logCompletedSet(10)
            withTimeout(5_000) { while (repo.committedSetCountForTest() != committed0 + 1) delay(20) }
            assertEquals(1, repo.localEngine.listSessions(alex).first { it.id == sessionBefore }.setLogs.size)
            assertTrue(allSetLogs().none { it.userId == bea || it.sessionId == preparedId }, "a set went to the prepared session")
            assertEquals(0, setRowCount(preparedId), "a set went to the prepared session")

            // The start is refused (the weight came on; the log's advance may also have superseded it).
            daemonReports(weightOn = true)
            release.complete(Unit)
            withTimeout(5_000) { while (sessionRowIds(bea).isNotEmpty()) delay(20) }
            delay(300) // room for the start to show anything

            assertEquals(emptyList<String>(), sessionRowIds(bea), "the prepared row stayed")
            assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
            assertEquals(sessionBefore, repo.uiStateFlow.value.sessionState.activeSessionId)
            assertEquals(alex, repo.localEngine.getSessionState().activeUserId)
            assertEquals(alex, repo.uiStateFlow.value.sessionState.activeUserId)
            assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
            assertEquals(savedBefore, savedLifter())
            assertTrue(published.none { (sid, uid) -> uid == bea || sid == preparedId }, "published: $published")
        } finally {
            release.complete(Unit)
            repo.localEngine.beforeSessionStatePublishForTest = null
            repo.afterWorkoutSessionCreatedForTest = null
        }
    }

    @Test
    fun `a workout start paused once its session is prepared activates it only when it applies`() = withRepo {
        startRepo()
        startRoutine()
        val alex = userId("Alex")
        val bea = userId("Bea")
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val published = java.util.concurrent.CopyOnWriteArrayList<Pair<String?, String>>()
        repo.localEngine.beforeSessionStatePublishForTest = {
            val st = repo.localEngine.getSessionState()
            published += st.activeSessionId to st.activeUserId
        }
        val created = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repo.afterWorkoutSessionCreatedForTest = {
            repo.afterWorkoutSessionCreatedForTest = null
            created.complete(Unit)
            release.await()
        }
        try {
            daemonReports(weightOn = false)
            repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = bea, name = "Arms", blocks = armsBlocks()))
            withTimeout(5_000) { created.await() }
            val preparedId = sessionRowIds(bea).single()
            assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
            assertEquals(alex, repo.localEngine.getSessionState().activeUserId)
            assertTrue(published.none { (sid, uid) -> uid == bea || sid == preparedId }, "published: $published")

            release.complete(Unit)
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeTemplateName != "Arms") delay(20) }

            assertEquals(preparedId, repo.localEngine.getSessionState().activeSessionId)
            assertEquals(preparedId, repo.uiStateFlow.value.sessionState.activeSessionId)
            assertEquals(bea, repo.localEngine.getSessionState().activeUserId)
            assertEquals(bea, repo.uiStateFlow.value.sessionState.activeUserId)
            withTimeout(5_000) { while (savedLifter() != bea) delay(20) }
            // Marked once active: listed in History and queued for sync.
            assertEquals(listOf(preparedId), repo.localEngine.listSessions(bea).map { it.id })
            assertTrue(
                repo.localEngine.db.collectSyncPushRequest().sessions.any { it.id == preparedId },
                "the started session isn't queued for sync"
            )
            // Session and lifter became active in one publish.
            val first = published.first { (sid, _) -> sid == preparedId }
            assertEquals(bea, first.second, "published: $published")
        } finally {
            release.complete(Unit)
            repo.localEngine.beforeSessionStatePublishForTest = null
            repo.afterWorkoutSessionCreatedForTest = null
        }
    }

    @Test
    fun `a held step keeps its own target weight when its weight reached no link`() = withRepo {
        startRepo()
        startRoutine()
        repo.stepWeight(5.0)
        assertEquals(35.0, repo.telemetryFlow.value.targetWeightLb)
        // The next step's attachment goes out, then the link drops before its weight.
        val dropped = AtomicBoolean(false)
        repo.beforeSetWeightForTest = { if (dropped.compareAndSet(false, true)) repo.localDaemon.stop() }
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(35.0, repo.telemetryFlow.value.targetWeightLb)
    }

    /**
     * Telemetry from the daemon, as it streams it, until [done] or the time runs out. [linkLost]:
     * the daemon's frames while its motor board link is down.
     */
    private suspend fun Harness.streamFrames(
        weightOn: Boolean,
        forMs: Long,
        linkLost: Boolean = false,
        done: () -> Boolean = { false }
    ) {
        val until = System.currentTimeMillis() + forMs
        while (!done() && System.currentTimeMillis() < until) {
            daemonReports(weightOn, linkLost = linkLost)
            delay(50)
        }
    }

    @Test
    fun `a link that comes back with the weight off gets the attachment shown once`() = withRepo {
        startRepo()
        startRoutine()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }

        dropLink()
        restoreLink()
        clearCommands()
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 500)
        assertEquals(listOf("BAR"), accessoriesSent())
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
    }

    @Test
    fun `a local frame from before the link came back never shows a Companion's step attachment already fitted`() = withRepo {
        startRepo()
        startRoutine()
        // The daemon's last frame on this socket shows the handles.
        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES"}""")
        withTimeout(5_000) {
            while (!repo.localDaemon.hasReconciledCurrentConnection() || repo.localDaemon.lastLocalTelemetry.value?.accessory != "HANDLES") delay(20)
        }
        // The link drops and comes back; no frame has come on the new socket yet (the motor may be on another
        // attachment by now).
        dropLink()
        restoreLink()
        clearCommands()
        val answers = java.util.concurrent.CopyOnWriteArrayList<StepLoadStatus>()
        repo.applyRemoteStepLoad("s1", "HANDLES", null, null, null, null) { answers += it }
        assertEquals(StepLoadStatus.OWED, answers.last().state, "the closed socket's frame counted as the motor's attachment")
        // The new socket's frames find the bar on, weight off: the handles go out, flagged, and the Companion is
        // told sent. The reconnect's own resend also sends the handles, so the answer is what shows s1 settled.
        whileDaemonStreams(weightOn = false, accessory = "BAR") {
            withTimeout(5_000) { while (answers.last().state != StepLoadStatus.SENT) delay(20) }
            withTimeout(5_000) { while ("set_accessory:HANDLES!" !in motorLog()) delay(20) }
        }
        assertTrue(motorLog().none { it == "set_accessory:HANDLES" }, "${motorLog()}")
    }

    @Test
    fun `a link that comes back with the weight on gets no attachment`() = withRepo {
        startRepo()
        startRoutine()
        dropLink()
        restoreLink()
        clearCommands()
        streamFrames(weightOn = true, forMs = 1_000)
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    @Test
    fun `a step shown during a long outage gets its attachment once the weight is off after the link is back`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Bench Press", "Front Squat"))
        dropLink()
        delay(700) // longer than the grace: no motor is expected any more
        // Next to a step with the same attachment goes through with no link to carry it.
        repo.stepRoutine(1)
        assertOnStep(1, "Bench Press")
        assertEquals("HANDLES", repo.pendingAttachmentResendForTest())

        restoreLink()
        // Under load: the attachment waits.
        streamFrames(weightOn = true, forMs = 1_000)
        assertEquals(emptyList<JsonObject>(), motorChanges())
        // The weight reads off: the attachment shown goes out, once.
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 500)
        streamFrames(weightOn = true, forMs = 200)
        streamFrames(weightOn = false, forMs = 500)
        assertEquals(listOf("HANDLES"), accessoriesSent())
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
        assertEquals(null, repo.pendingAttachmentResendForTest())
    }

    @Test
    fun `a step change that sends its own attachment leaves nothing to resend`() = withRepo {
        startRepo()
        startRoutine()
        dropLink()
        restoreLink()
        clearCommands()
        // The link is back with no frame yet: the attachment shown is owed.
        withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "HANDLES") delay(20) }

        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        assertEquals(null, repo.pendingAttachmentResendForTest())
        streamFrames(weightOn = false, forMs = 500)
        assertEquals(listOf("BAR"), accessoriesSent())
    }

    @Test
    fun `a link that comes back mid-set keeps the attachment the lifter picked`() = withRepo {
        startRepo()
        startRoutine()
        // Bench defaults to HANDLES; the lifter picks the rope.
        repo.setAccessory("ROPE")
        dropLink()
        restoreLink()
        clearCommands()
        withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "ROPE") delay(20) }

        streamFrames(weightOn = true, forMs = 500)
        assertEquals(emptyList<JsonObject>(), motorChanges())
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 500)
        assertEquals(listOf("ROPE"), accessoriesSent())

        // A step change with its own attachment replaces the pick.
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        dropLink()
        restoreLink()
        withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "BAR") delay(20) }
    }

    @Test
    fun `with no motor at all a routine still steps through`() = withRepo {
        // No daemon link has carried anything or been seen by the repository this run.
        repo.localDaemon.stop()
        withTimeout(5_000) { while (repo.localDaemon.connected.value) delay(20) }
        startRoutine(viaMotor = false)
        messages.clear()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 2) delay(20) }
        assertOnStep(2, "Rope Pushdown")
        assertEquals(1, setsLogged())
        delay(150)
        assertEquals(emptyList<String>(), messages.toList())
    }

    @Test
    fun `with the weight off Next applies at once`() = withRepo {
        startRoutine()
        repo.stepRoutine(1)
        // Synchronously, as before: nothing to wait for.
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(0, disableRequests())
        assertTrue("disable_weight" !in commandTypes())
    }

    @Test
    fun `a later pick supersedes one still waiting for the weight`() = withRepo {
        startRoutine()
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }

        // Neither can confirm the weight off: only the later one says so.
        daemonReports(weightOn = true)
        messagesFrom(1) {
            repo.selectFreeExercise(squat)
            repo.selectFreeExercise(pushdown)
        }
        delay(400) // the earlier pick's wait has ended too
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messages.toList())
        assertOnStep(0, "Bench Press")

        // Both wait for the weight to go off; only the later one applies. The weight goes off
        // only once both are waiting, so the earlier pick can't finish before the later one is
        // made (on a slow runner it otherwise could, and then sending both would be correct).
        repo.selectFreeExercise(squat)
        repo.selectFreeExercise(pushdown)
        daemonReports(weightOn = false)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeExercise?.name != "Rope Pushdown") delay(20) }
        delay(400)
        assertEquals("Rope Pushdown", repo.uiStateFlow.value.activeExercise?.name)
        assertEquals(listOf("ROPE"), accessoriesSent())
    }

    @Test
    fun `the Auto-Complete timer counts down after a V1 weight off and logs the counted reps`() = withRepo {
        startRepo()
        repo.setAutoCompleteTimerSec(3)
        assertEquals(3, repo.uiStateFlow.value.autoCompleteTimerSec)
        // As recorded on a V1: the board zeroes its rep counter in the weight-off frame.
        listOf(0 to true, 2 to true, 3 to true, 4 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        assertEquals(4, repo.setRepCountFlow.value)
        assertTrue(repo.uiStateFlow.value.autoCompleteCountdown != null, "the weight-off countdown must start")

        // Frames keep coming while it runs out; it then logs the held count, not 0 or a prompt.
        withTimeout(8_000) {
            while (setsLogged() == 0) {
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 0))
                delay(100)
            }
        }
        val ui = repo.uiStateFlow.value
        val logs = repo.localEngine.listSessions(userId("Alex"))
            .first { it.id == ui.sessionState.activeSessionId }.setLogs
        assertEquals(listOf(4), logs.map { it.repsCompleted })
    }

    @Test
    fun `a step change declares the next attachment before it sends it`() = withRepo {
        startRoutine()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
    }

    @Test
    fun `a held step change declares nothing new`() = withRepo {
        startRoutine()
        // Next under load that can't confirm the weight off: not shown, nothing sent or declared.
        daemonReports(weightOn = true)
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        // A set logged under load is held on its step too.
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(emptyList<String>(), attachmentCommands())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
    }

    @Test
    fun `a step change no link carried puts the shown step's declaration back`() = withRepo {
        startRepo()
        startRoutine()
        dropLink()
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
    }

    @Test
    fun `a reconnect declares the step shown first, then resends its attachment once the weight is off`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Bench Press", "Front Squat"))
        dropLink()
        delay(700) // longer than the grace: the step changes with no link to carry its attachment
        repo.stepRoutine(1)
        assertOnStep(1, "Bench Press")
        clearCommands()

        restoreLink()
        // The new socket's first command is the declaration, before any frame.
        withTimeout(5_000) { while (commandTypes().isEmpty()) delay(20) }
        assertEquals("expect_accessory", commandTypes().first())
        assertEquals(listOf("HANDLES"), declarations())
        // Under load nothing more; once the weight reads off, the owed attachment follows.
        streamFrames(weightOn = true, forMs = 500)
        assertEquals(listOf("expect:HANDLES"), attachmentCommands())
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("expect:HANDLES", "set:HANDLES"), attachmentCommands())
    }

    @Test
    fun `after a long outage a step with another attachment is held until the motor can be told`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Bench Press", "Front Squat"))
        dropLink()
        delay(700) // longer than the grace: no motor is expected any more
        // The daemon may still expect and have the handles: the bar step isn't shown, and the
        // lifter is told it needs the motor back (not just to try again).
        assertEquals(listOf(ATTACHMENT_CHANGE_NEEDS_MOTOR), messagesFrom(1) { repo.stepRoutine(2) })
        assertOnStep(0, "Bench Press")
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        // Nor after a set logged on the step before it: logged once, held, and told why.
        repo.stepRoutine(1)
        assertOnStep(1, "Bench Press")
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(1, "Bench Press")
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // The link is back and the weight reads off: Next declares the bar, then sends it.
        restoreLink()
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        clearCommands()
        repo.stepRoutine(1)
        assertOnStep(2, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
    }

    @Test
    fun `a handle press as the link comes back after a held attachment change keeps the step the daemon has`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine()
        dropLink()
        delay(700) // longer than the grace: no motor is expected any more
        // Next to the bar step is held: the daemon still expects and has the handles.
        assertEquals(listOf(ATTACHMENT_CHANGE_NEEDS_MOTOR), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        clearCommands()

        // A Smart Handle press: the daemon streams weight-on frames on the handles from the moment
        // the link is back, before the kiosk's declaration or any attachment can reach it.
        val engaged = AtomicBoolean(true)
        coroutineScope {
            val press = launch {
                while (!repo.localDaemon.connected.value) delay(5)
                streamFrames(weightOn = true, forMs = 10_000) { !engaged.get() }
            }
            restoreLink()
            delay(300)
            // Still the handles step, as the daemon has it, and Next under load changes nothing.
            assertOnStep(0, "Bench Press")
            assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
            assertOnStep(0, "Bench Press")
            assertEquals(emptyList<JsonObject>(), motorChanges())
            // The reconnect declared the step shown, nothing else.
            withTimeout(5_000) { while (attachmentCommands().isEmpty()) delay(20) }
            assertEquals(listOf("expect:HANDLES"), attachmentCommands())
            assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
            assertEquals(0, setsLogged())
            engaged.set(false)
            press.join()
        }

        // The weight reads off: the owed handles go out, then Next declares the bar and sends it.
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("expect:HANDLES", "set:HANDLES"), attachmentCommands())
        clearCommands()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
        assertEquals(0, setsLogged())
    }

    @Test
    fun `with no Tonal ever seen a step with another attachment still applies after the grace`() = withRepo {
        repo.motorLinkGraceMs = 300L
        repo.localDaemon.stop()
        withTimeout(5_000) { while (repo.localDaemon.connected.value) delay(20) }
        startRoutine(viaMotor = false)
        delay(700)
        messages.clear()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        delay(150)
        assertEquals(emptyList<String>(), messages.toList())
    }

    @Test
    fun `the first connect declares the exercise shown, then sends its attachment once the weight is off`() = withRepo {
        // Free Lift on the library's first exercise: a declaration the daemon kept from before a
        // restart is replaced by what the kiosk shows.
        val shown = repo.uiStateFlow.value.activeExercise!!.accessory
        startRepo()
        withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
        assertEquals(listOf<String?>(shown), declarations())
        assertEquals(shown, repo.pendingAttachmentResendForTest())
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("expect:$shown", "set:$shown"), attachmentCommands())
        assertEquals(null, repo.pendingAttachmentResendForTest())
    }

    /**
     * The daemon streams telemetry over its socket while [body] runs, as the real one does, so it
     * goes through the kiosk's own telemetry path: the accessory gate lets a lifter's pick out only
     * once a fresh frame, from a connection whose first frame has been reconciled, shows the weight
     * off. [body] starts once a few such frames are in. [accessory]: the attachment the frames report.
     */
    private suspend fun Harness.whileDaemonStreams(
        weightOn: Boolean,
        accessory: String = "HANDLES",
        linkLost: Boolean = false,
        body: suspend () -> Unit,
    ) {
        coroutineScope {
            val stream = launch {
                while (true) {
                    daemonSends("""{"type":"telemetry","weight_enabled":$weightOn,"accessory":"$accessory","link_lost":$linkLost}""")
                    delay(30)
                }
            }
            try {
                withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
                delay(200)
                body()
            } finally {
                stream.cancel()
            }
        }
    }

    @Test
    fun `the lifter's attachment pick is declared`() = withRepo {
        startRepo()
        startRoutine()
        whileDaemonStreams(weightOn = false) {
            clearCommands()
            repo.setAccessory("ROPE")
            withTimeout(5_000) { while (accessoriesSent() != listOf("ROPE")) delay(20) }
            assertEquals(listOf("expect:ROPE", "set:ROPE"), attachmentCommands())
        }
    }

    /** The lifter saved for the next launch. */
    private suspend fun Harness.savedLifter(): String? =
        repo.localEngine.db.getSetting(com.swonal.kiosk.engine.LocalWorkoutEngine.SETTING_ACTIVE_USER_ID)

    @Test
    fun `a lifter switch whose saved-lifter write fails still declares the new lifter's attachment`() = withRepo {
        startRepo()
        startRoutine()
        // Bea defaults to the rope; the bench step shows the handles for Alex.
        repo.localEngine.setPreferredAccessory(userId("Bea"), "ROPE")
        val savedBefore = savedLifter()
        whileDaemonStreams(weightOn = false) {
            clearCommands()
            repo.localEngine.beforePersistActiveUserForTest = { throw java.io.IOException("disk full") }
            try {
                switchTo("Bea")
                // The handover still finishes: the switch's attachment commit declares and sends hers.
                withTimeout(5_000) { while (attachmentCommands().toSet() != setOf("expect:ROPE", "set:ROPE")) delay(20) }
            } finally {
                repo.localEngine.beforePersistActiveUserForTest = null
            }
            assertEquals(savedBefore, savedLifter(), "the failing write saved a lifter")

            // The repository still works, and the next switch saves its lifter.
            switchTo("Alex")
            withTimeout(5_000) { while (savedLifter() != userId("Alex")) delay(20) }
            switchTo("Bea")
            withTimeout(5_000) { while (savedLifter() != userId("Bea")) delay(20) }
        }
    }

    @Test
    fun `a lifter switch declares the new lifter's attachment before it waits on their save`() = withRepo {
        startRepo()
        startRoutine()
        // Bea defaults to the rope; the bench step shows the handles for Alex.
        repo.localEngine.setPreferredAccessory(userId("Bea"), "ROPE")
        whileDaemonStreams(weightOn = false) {
            clearCommands()
            val saveRan = CompletableDeferred<Unit>()
            val shownDuringSave = AtomicReference<String?>(null)
            val declaredDuringSave = AtomicBoolean(false)
            // The save waits (a slow or contended DB write): the screen already shows Bea's rope,
            // and the daemon must already have it declared, or an engage meanwhile would load it
            // under the handles' declaration.
            repo.localEngine.beforePersistActiveUserForTest = {
                repo.localEngine.beforePersistActiveUserForTest = null
                shownDuringSave.set(repo.uiStateFlow.value.activeAccessory)
                declaredDuringSave.set(
                    withTimeoutOrNull(2_000) { while ("expect:ROPE" !in attachmentCommands()) delay(20) } != null
                )
                saveRan.complete(Unit)
            }
            try {
                repo.switchUser(userId("Bea"))
                withTimeout(10_000) { saveRan.await() }
            } finally {
                repo.localEngine.beforePersistActiveUserForTest = null
            }
            assertEquals("ROPE", shownDuringSave.get())
            assertTrue(declaredDuringSave.get(), "the rope wasn't declared while the save waited: ${attachmentCommands()}")
            withTimeout(5_000) { while (savedLifter() != userId("Bea")) delay(20) }
        }
    }

    @Test
    fun `a phone's session start whose saved-lifter write fails is still created and shown`() = withRepo {
        startRepo()
        startRoutine()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val savedBefore = savedLifter()
        freshOffFrame()
        repo.localEngine.beforePersistActiveUserForTest = { throw java.io.IOException("disk full") }
        val start = try {
            repo.createSessionUnlessLoaded(userId("Bea"), null)
        } finally {
            repo.localEngine.beforePersistActiveUserForTest = null
        }
        assertTrue(start is SwonalRepository.RemoteStart.Created, "the start failed: $start")
        val session = (start as SwonalRepository.RemoteStart.Created).session
        assertTrue(session.id != sessionBefore)
        assertEquals(session.id, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(userId("Bea"), repo.localEngine.getSessionState().activeUserId)
        assertEquals(savedBefore, savedLifter(), "the failing write saved a lifter")
        // Marked for sync before the failed save, so a push exports it.
        assertTrue(session.id in repo.localEngine.db.collectSyncPushRequest().sessions.map { it.id }, "the session isn't marked for sync")
    }

    @Test
    fun `a phone's session start whose admission write fails is still created and its first set admits it`() = withRepo {
        startRepo()
        startRoutine()
        val bench = shownExerciseId()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        freshOffFrame()
        repo.localEngine.db.beforeMarkSessionDirtyForTest = { throw java.io.IOException("disk full") }
        val start = try {
            repo.createSessionUnlessLoaded(userId("Bea"), null)
        } finally {
            repo.localEngine.db.beforeMarkSessionDirtyForTest = null
        }
        assertTrue(start is SwonalRepository.RemoteStart.Created, "the start failed: $start")
        val session = (start as SwonalRepository.RemoteStart.Created).session
        assertTrue(session.id != sessionBefore)
        assertEquals(session.id, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(userId("Bea"), repo.localEngine.getSessionState().activeUserId)
        assertEquals(userId("Bea"), savedLifter(), "the lifter wasn't saved after the failed mark")
        // Still prepared: neither listed nor pushed.
        assertTrue(session.id !in repo.localEngine.listSessions(userId("Bea")).map { it.id })
        assertTrue(session.id !in repo.localEngine.db.collectSyncPushRequest().sessions.map { it.id })

        daemonReports(weightOn = false)
        val result = repo.logRemoteSet(session.id, bench, userId("Bea"), setNumber = 1) { lifterId ->
            repo.localEngine.logSet(session.id, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        assertTrue(session.id in repo.localEngine.listSessions(userId("Bea")).map { it.id }, "its first set didn't list it")
        assertTrue(session.id in repo.localEngine.db.collectSyncPushRequest().sessions.map { it.id }, "its first set didn't mark it for sync")
    }

    @Test
    fun `finishing the workout clears the declaration`() = withRepo {
        startRoutine()
        repo.finishWorkout()
        withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
        assertEquals(listOf<String?>(null), declarations())
        assertEquals(true to null, repo.localDaemon.accessoryDeclaration())
    }

    /** A one-set block of [exerciseId] at [weightLb], with the routine item's [accessory] pick (null: none). */
    private fun itemBlock(exerciseId: String, accessory: String? = null, weightLb: Double = 30.0, sets: Int = 1) = WorkoutBlock(
        blockType = "STRAIGHT_SET",
        restSeconds = 60,
        items = listOf(
            WorkoutBlockItem(exerciseId = exerciseId, sets = sets, targetReps = 10, targetWeightLb = weightLb, accessory = accessory)
        )
    )

    @Test
    fun `step changes send and declare the attachment each step uses`() = withRepo {
        // Alex defaults to the rope; the first and last routine items pick their own attachment.
        repo.localEngine.setPreferredAccessory(userId("Alex"), "ROPE")
        repo.refreshAppState()
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Picks",
                blocks = listOf(itemBlock(bench.id, "BAR"), itemBlock(bench.id), itemBlock(squat.id, "HANDLES"))
            )
        )
        // The first item's pick, not the bench's handles or Alex's rope.
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Picks" || accessoriesSent() != listOf("BAR")) delay(20)
        }
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())

        // The same exercise next, on Alex's default: another attachment, so the logged set's advance
        // declares and sends it before the step shows.
        clearCommands()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        withTimeout(5_000) { while (accessoriesSent() != listOf("ROPE")) delay(20) }
        assertEquals(listOf("expect:ROPE", "set:ROPE"), attachmentCommands())

        // Next: the squat item's pick.
        clearCommands()
        repo.stepRoutine(1)
        assertOnStep(2, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("HANDLES")) delay(20) }
        assertEquals(listOf("expect:HANDLES", "set:HANDLES"), attachmentCommands())
    }

    @Test
    fun `the next set's load is compared within the daemon's weight range`() = withRepo {
        // The daemon caps resistance at 60 lb; the routine asks for 70 on both sets.
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":60}""")
        startRepo()
        withTimeout(5_000) { while (repo.uiStateFlow.value.weightLimits.maxLb != 60.0) delay(20) }
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(id = "", userId = userId("Alex"), name = "Capped", blocks = listOf(itemBlock(bench.id, weightLb = 70.0, sets = 2)))
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Capped" || commands("set_weight").isEmpty()) delay(20)
        }
        assertEquals(60.0, commands("set_weight").last()["weight_lb"]!!.jsonPrimitive.double)

        // Lifted at the capped load and logged with the weight still on: the next set's load is the
        // same once capped, so it advances without turning the weight off.
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, targetWeightLb = 60.0))
        messages.clear()
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        delay(150)
        assertTrue(messages.none { it == SET_LOGGED_WEIGHT_ON }, "nothing to tell: $messages")
        assertEquals(0, disableRequests())
    }

    @Test
    fun `finishing a routine on another attachment declares the free lift's until it goes out`() = withRepo {
        startRepo()
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(id = "", userId = userId("Alex"), name = "Bar bench", blocks = listOf(itemBlock(bench.id, "BAR")))
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Bar bench" || accessoriesSent() != listOf("BAR")) delay(20)
        }
        clearCommands()

        // Back to a free lift of the bench, on its own handles: declared, and held until telemetry
        // confirms the weight off.
        repo.finishWorkout()
        withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
        assertEquals(listOf<String?>("HANDLES"), declarations())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        delay(300)
        assertEquals(emptyList<String>(), accessoriesSent())
        whileDaemonStreams(weightOn = false) {
            withTimeout(5_000) { while (accessoriesSent() != listOf("HANDLES")) delay(20) }
        }
        assertEquals(listOf("expect:HANDLES", "set:HANDLES"), attachmentCommands())
    }

    @Test
    fun `a button engage held for a syncing attachment says so and is no cutout`() = withRepo {
        startRepo()
        startRoutine()
        val held = messagesFrom(1) {
            daemonSends(
                """{"type":"safety_event","reason":"ACCESSORY_PENDING","source":"button",""" +
                    """"expected_accessory":"BAR","active_accessory":"HANDLES","message":"Refused","timestamp":1.0}"""
            )
        }
        assertEquals(listOf(ACCESSORY_PENDING_MESSAGE), held)
        assertNull(repo.uiStateFlow.value.safetyEvent)
        // The workout carries on: its next step still applies.
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")

        // A real cutout is handled as before.
        daemonSends("""{"type":"safety_event","reason":"BAR_TILT","delta":30.0,"timestamp":2.0}""")
        withTimeout(5_000) { while (repo.uiStateFlow.value.safetyEvent == null) delay(20) }
        assertEquals("BAR_TILT", repo.uiStateFlow.value.safetyEvent?.reason)
    }

    @Test
    fun `an error reply to a declaration is harmless`() = withRepo {
        startRepo()
        rejectExpectAccessory.set(true)
        startRoutine()
        messages.clear()
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        delay(300) // room for the error reply to arrive
        assertEquals(emptyList<String>(), messages.toList())
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
    }

    // --- require_disengaged: the daemon refuses a load the kiosk makes while the weight is engaged ---

    private val refusedMessages = setOf(LOAD_REFUSED_WEIGHT_ON, LOAD_REFUSED_MOTOR_LINK)

    @Test
    fun `loads the kiosk makes go out with require_disengaged, the lifter's own adjustments without it`() = withRepo {
        startRepo()
        startRoutine()
        // Next, a logged set's advance, a free-lift pick and a workout start: each one's attachment
        // and weight ask the daemon to refuse them if the weight is engaged by the time they run.
        repo.stepRoutine(1)
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 2 || accessoriesSent().size < 2) delay(20) }
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" })
        withTimeout(5_000) { while (accessoriesSent().size < 3) delay(20) }
        repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Arms" || accessoriesSent().size < 4) delay(20)
        }
        assertEquals(listOf("BAR", "ROPE", "BAR", "ROPE"), accessoriesSent())
        assertTrue(commands("set_weight").size >= 3, "each step's weight: ${motorLog()}")
        assertTrue(motorChanges().all { it.requiresDisengaged() }, "all flagged: ${motorLog()}")
        // A daemon from before require_disengaged ignores it and never answers; nor does a newer
        // one when it takes a load: nothing is owed and nothing said.
        delay(300)
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
        assertTrue(messages.none { it in refusedMessages }, "$messages")

        // The lifter's own +/-, mode and modifier buttons and attachment pick adjust the lift in
        // hand: never flagged.
        clearCommands()
        repo.stepWeight(5.0)
        repo.setDynamicMode("eccentric")
        repo.stepModifierPct(5)
        withTimeout(5_000) { while (commands("set_weight").size < 3) delay(20) }
        whileDaemonStreams(weightOn = false, accessory = "ROPE") {
            repo.setAccessory("HANDLES")
            withTimeout(5_000) { while (accessoriesSent() != listOf("HANDLES")) delay(20) }
        }
        assertEquals(4, motorChanges().size, motorLog().toString())
        assertTrue(motorChanges().none { it.requiresDisengaged() }, "none flagged: ${motorLog()}")
    }

    @Test
    fun `a step change the daemon refuses under load stays shown and loads once the weight is off`() = withRepo {
        startRepo()
        startRoutine()
        // A handle press engaged the weight just before the squat step's bar and weight ran: the
        // daemon refuses both. The step was shown as they went out and stays; its bar stays declared
        // (the daemon holds a button press until it lands) and is owed with its weight. One message.
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(1, "Front Squat")
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
        assertEquals(listOf("expect:BAR", "set:BAR"), attachmentCommands())
        assertEquals("BAR", repo.pendingAttachmentResendForTest())
        awaitOwedWeight(30.0)
        assertEquals(listOf("set_accessory:BAR!", "set_weight:30.0!"), motorLog())

        // Nothing more while the weight is on.
        refuseLoads.set(null)
        streamFrames(weightOn = true, forMs = 1_500)
        assertEquals(listOf("set_accessory:BAR!", "set_weight:30.0!"), motorLog())

        // The weight is off: the bar and the step's weight go out again, once each, still flagged.
        streamFrames(weightOn = false, forMs = 5_000) { motorLog().size >= 4 }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(
            listOf("set_accessory:BAR!", "set_weight:30.0!", "set_accessory:BAR!", "set_weight:30.0!"),
            motorLog()
        )
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
        assertOnStep(1, "Front Squat")
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messages.toList())
    }

    @Test
    fun `a step change refused while the motor board link is down loads once the link is back`() = withRepo {
        startRepo()
        startRoutine()
        // The board link dropped just before the squat step's bar and weight ran.
        refuseLoads.set(LOAD_REFUSED_LINK_LOST)
        assertEquals(listOf(LOAD_REFUSED_MOTOR_LINK), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(1, "Front Squat")
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
        assertEquals("BAR", repo.pendingAttachmentResendForTest())
        awaitOwedWeight(30.0)

        // While the daemon reports the link down (and the weight off) nothing is sent again, past
        // any backoff, and Next can't load another step either.
        refuseLoads.set(null)
        streamFrames(weightOn = false, forMs = 2_000, linkLost = true)
        assertEquals(listOf("set_accessory:BAR!", "set_weight:30.0!"), motorLog())
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(1, "Front Squat")
        assertEquals("BAR", repo.pendingAttachmentResendForTest())
        assertEquals(30.0, repo.owedWeightForTest())

        // The link is back with the weight off: the squat step's bar and weight go out.
        streamFrames(weightOn = false, forMs = 5_000) { motorLog().size >= 4 }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(
            listOf("set_accessory:BAR!", "set_weight:30.0!", "set_accessory:BAR!", "set_weight:30.0!"),
            motorLog()
        )
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `while the daemon reports its motor board link down a step change and a logged set's advance wait`() = withRepo {
        startRepo()
        startRoutine()
        daemonReports(weightOn = false, linkLost = true)
        // It would refuse the step's load (LINK_LOST): nothing is sent, declared or shown.
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())
        // Held for the motor, and still told so: the daemon's link is up, the board's isn't.
        assertEquals(listOf(SET_LOGGED_MOTOR_UNREACHABLE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        assertEquals(emptyList<JsonObject>(), motorChanges())
        assertEquals(emptyList<String>(), attachmentCommands())
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())

        // The board link is back: Next shows the squat step and sends its bar.
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        assertOnStep(1, "Front Squat")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
    }

    private val lateRefusals = listOf(
        """{"type":"error","code":"ENGAGED","command":"set_accessory","message":"Refused: weight is engaged"}""",
        """{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}"""
    )

    @Test
    fun `a refusal that comes in after a newer change leaves that change alone`() = withRepo {
        startRepo()
        startRoutine()
        repo.stepRoutine(1)
        repo.stepRoutine(1)
        assertOnStep(2, "Rope Pushdown")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR", "ROPE")) delay(20) }
        // The daemon's telemetry shows the rope step's attachment and load when a refusal comes in
        // (a reply names no request: it can only be an earlier load's).
        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"ROPE","target_weight_lb":30.0,"profile_mode":"standard","modifier_pct":0}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.accessory != "ROPE") delay(20) }
        messages.clear()
        clearCommands()
        lateRefusals.forEach { daemonSends(it) }
        delay(300)
        // Nothing rolls back or is owed, nobody is told, and the squat's bar doesn't go out again.
        assertOnStep(2, "Rope Pushdown")
        assertEquals(true to "ROPE", repo.localDaemon.accessoryDeclaration())
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
        assertTrue(messages.none { it in refusedMessages }, "$messages")
        streamFrames(weightOn = false, forMs = 1_500)
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // The lifter's own weight since replaces the last flagged one: a refusal owes nothing.
        repo.stepWeight(5.0)
        withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
        daemonSends(lateRefusals[1])
        delay(300)
        assertNull(repo.owedWeightForTest())
        assertTrue(messages.none { it in refusedMessages }, "$messages")
    }

    @Test
    fun `a refusal that comes in while a newer change is on its way owes that change's own attachment`() = withRepo {
        startRepo()
        startRoutine()
        repo.stepRoutine(1)
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR")) delay(20) }
        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"BAR","target_weight_lb":30.0,"profile_mode":"standard","modifier_pct":0}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.accessory != "BAR") delay(20) }
        repo.stepRoutine(1)
        assertOnStep(2, "Rope Pushdown")
        withTimeout(5_000) { while (accessoriesSent() != listOf("BAR", "ROPE")) delay(20) }
        clearCommands()
        // The daemon still reports the bar: this refusal may be the rope's. The rope step stays,
        // its own attachment is owed; the squat's bar is never put back.
        daemonSends(lateRefusals[0])
        withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() == null) delay(20) }
        assertEquals("ROPE", repo.pendingAttachmentResendForTest())
        assertEquals(true to "ROPE", repo.localDaemon.accessoryDeclaration())
        assertOnStep(2, "Rope Pushdown")
        streamFrames(weightOn = false, forMs = 5_000) { accessoriesSent().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("ROPE"), accessoriesSent())
        assertTrue(commands("set_accessory").all { it.requiresDisengaged() })
    }

    @Test
    fun `after a refusal the kiosk's engage sends the owed attachment and weight ahead of the enable`() = withRepo {
        startRepo()
        startRoutine()
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messagesFrom(1) { repo.stepRoutine(1) })
        refuseLoads.set(null)
        // The motor still has the bench's handles and weight. WEIGHT ON from the kiosk: the set
        // must start on the squat step's bar and weight, never on what the motor kept.
        whileDaemonStreams(weightOn = false) {
            clearCommands()
            repo.toggleWeight()
            withTimeout(5_000) { while ("enable_weight" !in motorLog()) delay(20) }
        }
        val log = motorLog()
        val enableAt = log.indexOf("enable_weight")
        assertTrue(log.indexOfFirst { it.startsWith("set_accessory:BAR") } in 0 until enableAt, "$log")
        assertTrue(log.indexOfFirst { it.startsWith("set_weight:30.0") } in 0 until enableAt, "$log")
        assertTrue(log.none { it.startsWith("set_accessory:") && !it.startsWith("set_accessory:BAR") }, "$log")
    }

    @Test
    fun `an attachment the accessory gate sends by itself that the daemon refuses is owed again`() = withRepo {
        startRepo()
        val bench = repo.uiStateFlow.value.exercises.first { it.name == "Bench Press" }
        repo.startWorkoutTemplate(
            WorkoutTemplate(id = "", userId = userId("Alex"), name = "Bar bench", blocks = listOf(itemBlock(bench.id, "BAR")))
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Bar bench" || accessoriesSent() != listOf("BAR")) delay(20)
        }
        clearCommands()
        // Back to a free lift of the bench, on its own handles: held until the weight reads off.
        repo.finishWorkout()
        withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        messages.clear()
        // The motor still has the bar. The gate sends the handles on a fresh weight-off frame; a
        // handle press got there first and the daemon refuses them: still owed and declared.
        whileDaemonStreams(weightOn = false, accessory = "BAR") {
            withTimeout(5_000) { while (LOAD_REFUSED_WEIGHT_ON !in messages) delay(20) }
            assertEquals("HANDLES", repo.pendingAttachmentResendForTest())
            assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
            assertEquals(listOf("HANDLES"), accessoriesSent())
            // After the backoff they go out again, and are taken.
            refuseLoads.set(null)
            withTimeout(5_000) { while (accessoriesSent().size < 2) delay(20) }
            delay(300)
        }
        assertEquals(listOf("HANDLES", "HANDLES"), accessoriesSent())
        assertTrue(motorChanges().all { it.requiresDisengaged() }, motorLog().toString())
        assertNull(repo.pendingAttachmentResendForTest())
    }

    @Test
    fun `a refusal back before the thread that sent the weight is past the send is still owed`() = withRepo {
        startRepo()
        startRoutine()
        // The daemon refuses a flagged load before it even queues it, so on loopback the reply can
        // be in while the thread that sent the weight is still at the send. Here that thread stalls
        // there until the reply is in: a weight the kiosk suggests (the overload pill, the
        // companion), sent off any lock.
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        repo.afterWeightSentForTest = { Thread.sleep(300) }
        assertEquals(
            listOf(LOAD_REFUSED_WEIGHT_ON),
            messagesFrom(1) { assertEquals(MotorSend.SENT, repo.setWeight(50.0, allowWhileEngaged = false)) }
        )
        assertEquals(50.0, repo.owedWeightForTest())

        // The owed weight the kiosk's engage carries ahead of its enable (under the accessory gate's
        // lock), refused again just as fast: still owed, not lost.
        repeat(3) {
            daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES"}""")
            delay(30)
        }
        withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
        delay(100)
        clearCommands()
        repo.toggleWeight()
        withTimeout(5_000) { while ("enable_weight" !in motorLog()) delay(20) }
        val log = motorLog()
        assertEquals("set_weight:50.0!", log[log.indexOf("enable_weight") - 1], "$log")
        delay(300) // room for the refusal to be handled
        assertEquals(50.0, repo.owedWeightForTest())
    }

    @Test
    fun `a refusal behind an earlier change the last frame predates owes what is shown`() = withRepo {
        startRepo()
        val ex = repo.uiStateFlow.value.exercises
        val squat = ex.first { it.name == "Front Squat" }.id
        val bench = ex.first { it.name == "Bench Press" }.id
        // The bar at 30, the handles at 40, the bar at 30 again.
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Swap",
                blocks = listOf(itemBlock(squat), itemBlock(bench, weightLb = 40.0), itemBlock(squat))
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Swap" || commands("set_weight").isEmpty()) delay(20)
        }
        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"BAR","target_weight_lb":30.0,"profile_mode":"standard","modifier_pct":0}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.accessory != "BAR") delay(20) }
        delay(100)
        clearCommands()
        // Next twice within one frame: the daemon takes the handles step's attachment and load, a
        // handle press engages the weight, and it refuses the second bar step's. Its last frame
        // still shows the bar at 30, from before the handles went on.
        repo.stepRoutine(1)
        withTimeout(5_000) { while (motorLog().size < 2) delay(20) }
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(2, "Front Squat")
        assertEquals(listOf("set_accessory:HANDLES!", "set_weight:40.0!", "set_accessory:BAR!", "set_weight:30.0!"), motorLog())
        // The motor has the handles at 40, whatever that frame says: the bar and 30 are owed, and
        // the bar stays declared, so a button press is held until it lands.
        assertEquals("BAR", repo.pendingAttachmentResendForTest())
        awaitOwedWeight(30.0)
        assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())

        // The next frame shows the handles the daemon took, with the weight on: the kiosk's own
        // change arriving, not another client's. The gate still holds the bar for the kiosk's engage.
        daemonSends("""{"type":"telemetry","weight_enabled":true,"accessory":"HANDLES","target_weight_lb":40.0,"profile_mode":"standard","modifier_pct":0}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.accessory != "HANDLES") delay(20) }
        delay(100)
        assertEquals("BAR", repo.heldAttachmentForTest())

        // The weight is off: the bar and 30 go out again, flagged.
        refuseLoads.set(null)
        clearCommands()
        whileDaemonStreams(weightOn = false, accessory = "HANDLES") {
            withTimeout(5_000) { while (motorLog().size < 2) delay(20) }
            delay(300)
        }
        assertEquals(listOf("set_accessory:BAR!", "set_weight:30.0!"), motorLog())
        assertNull(repo.pendingAttachmentResendForTest())
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a weight the kiosk suggests while the daemon reports its motor board link down is owed and said`() = withRepo {
        startRepo()
        startRoutine()
        daemonReports(weightOn = false, linkLost = true)
        // The overload pill (or the companion): not sent, since the daemon would refuse it, but owed
        // and said, as if the daemon had refused it with LINK_LOST.
        assertEquals(
            listOf(LOAD_REFUSED_MOTOR_LINK),
            messagesFrom(1) { assertEquals(MotorSend.NO_LINK, repo.setWeight(50.0, allowWhileEngaged = false)) }
        )
        assertEquals(50.0, repo.owedWeightForTest())
        // A coach action just after replaces it (from the 25 lb the daemon's frame shows); the lifter
        // was just told.
        assertEquals(
            emptyList<String>(),
            messagesFrom(0) { repo.executeCoachAction(CoachSuggestedAction(type = "set_weight_delta", deltaLb = 10.0)) }
        )
        assertEquals(35.0, repo.owedWeightForTest())
        streamFrames(weightOn = false, forMs = 1_500, linkLost = true)
        assertEquals(emptyList<JsonObject>(), motorChanges())

        // The link is back with the weight off: the newest goes out, once, flagged.
        streamFrames(weightOn = false, forMs = 5_000) { motorChanges().isNotEmpty() }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("set_weight:35.0!"), motorLog())
        assertNull(repo.owedWeightForTest())
        assertOnStep(0, "Bench Press")
    }

    @Test
    fun `a weight no link carried leaves the weight owed for the step shown owed`() = withRepo {
        startRepo()
        val ex = repo.uiStateFlow.value.exercises
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Mixed",
                blocks = listOf(
                    itemBlock(ex.first { it.name == "Bench Press" }.id),
                    itemBlock(ex.first { it.name == "Front Squat" }.id, weightLb = 40.0),
                    itemBlock(ex.first { it.name == "Rope Pushdown" }.id, weightLb = 50.0)
                )
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeTemplateName != "Mixed" || commands("set_weight").isEmpty()) delay(20)
        }
        // The squat step's bar and 40 are refused under load: both owed.
        refuseLoads.set(LOAD_REFUSED_ENGAGED)
        assertEquals(listOf(LOAD_REFUSED_WEIGHT_ON), messagesFrom(1) { repo.stepRoutine(1) })
        refuseLoads.set(null)
        assertEquals(40.0, repo.owedWeightForTest())

        // Next: the rope step's attachment goes out, then the link drops before its weight. The
        // squat step stays shown, and its 40 is still the weight owed.
        val dropped = AtomicBoolean(false)
        repo.beforeSetWeightForTest = { if (dropped.compareAndSet(false, true)) repo.localDaemon.stop() }
        assertEquals(listOf(MOTOR_UNREACHABLE_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertTrue(dropped.get())
        assertOnStep(1, "Front Squat")
        assertEquals(40.0, repo.owedWeightForTest())
        // Nor does a weight that no link carries replace it (the overload pill, say).
        assertEquals(MotorSend.NO_LINK, repo.setWeight(45.0, allowWhileEngaged = false))
        assertEquals(40.0, repo.owedWeightForTest())

        // The link is back with the weight off: the squat step's bar and 40 go out.
        restoreLink()
        clearCommands()
        streamFrames(weightOn = false, forMs = 5_000) { motorChanges().size >= 2 }
        streamFrames(weightOn = false, forMs = 300)
        assertEquals(listOf("set_accessory:BAR!", "set_weight:40.0!"), motorLog())
        assertNull(repo.owedWeightForTest())
        assertOnStep(1, "Front Squat")
    }

    /**
     * WEIGHT ON from the kiosk while the daemon streams weight-off frames: an enable no frame has
     * shown yet (the fake daemon never engages). Run inside [whileDaemonStreams]; the commands so
     * far are cleared.
     */
    private suspend fun Harness.pendingEnable() {
        clearCommands()
        repo.toggleWeight()
        withTimeout(5_000) { while ("enable_weight" !in motorLog()) delay(20) }
        assertTrue(repo.loadBlockedNow(), "an enable no frame has resolved yet holds loads")
        clearCommands()
    }

    private val handlePress = """{"type":"handle_event","action":"toggle_weight","source":"ble"}"""

    /** Whether the first disable_weight reached the daemon before the first set_accessory. */
    private fun Harness.disabledBeforeAttachment(): Boolean {
        val types = commandTypes()
        return types.indexOf("disable_weight") in 0 until types.indexOf("set_accessory")
    }

    @Test
    fun `Next right after Weight On turns the weight off first, then advances`() = withRepo {
        startRepo()
        startRoutine()
        whileDaemonStreams(weightOn = false) {
            pendingEnable()
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1 || "BAR" !in accessoriesSent()) delay(20) }
        }
        assertOnStep(1, "Front Squat")
        // The enable may still have been landing: the bar never goes out before the disable.
        assertTrue(disabledBeforeAttachment(), "disable before the attachment: ${commandTypes()}")
    }

    /**
     * Like [whileDaemonStreams], with the weight the frames report read from [weightOn] each time,
     * so the daemon can engage (a Smart Handle press) while [body] runs.
     */
    private suspend fun Harness.whileDaemonStreamsLive(weightOn: AtomicBoolean, body: suspend () -> Unit) {
        coroutineScope {
            val stream = launch {
                while (true) {
                    daemonSends("""{"type":"telemetry","weight_enabled":${weightOn.get()},"accessory":"HANDLES"}""")
                    delay(30)
                }
            }
            try {
                withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
                delay(200)
                body()
            } finally {
                stream.cancel()
            }
        }
    }

    @Test
    fun `a handle press that engages during the disable keeps the step with weight on not changed`() = withRepo {
        startRepo()
        startRoutine()
        val weightOn = AtomicBoolean(false)
        whileDaemonStreamsLive(weightOn) {
            pendingEnable()
            // A Smart Handle press lands just after the kiosk's disable, and the daemon engages on
            // it: waiting out the Weight On tap's window must not let the step change go ahead.
            onDisable.set {
                onDisable.set(null)
                daemonSends(handlePress)
                weightOn.set(true)
            }
            assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
            assertOnStep(0, "Bench Press")
            assertEquals(emptyList<JsonObject>(), motorChanges())
        }
    }

    /**
     * WEIGHT ON from the kiosk, then the daemon goes quiet with its link still up: no frame can
     * show what the enable did. The commands so far are cleared.
     */
    private suspend fun Harness.quietEnable() {
        whileDaemonStreams(weightOn = false) { clearCommands() }
        delay(100) // the last frame is in before the tap
        repo.toggleWeight()
        withTimeout(5_000) { while ("enable_weight" !in motorLog()) delay(20) }
        clearCommands()
    }

    @Test
    fun `Next right after Weight On with no frame since keeps the step and says so`() = withRepo {
        startRepo()
        startRoutine()
        quietEnable()
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
        assertOnStep(0, "Bench Press")
        // Held before any send: not even the squat step's attachment is declared.
        assertEquals(emptyList<String>(), attachmentCommands())
        assertEquals(emptyList<JsonObject>(), motorChanges())
        assertTrue(disableRequests() > 0, "the weight was turned off")
    }

    @Test
    fun `a set logged right after Weight On with no frame since is logged and holds the step`() = withRepo {
        startRepo()
        startRoutine()
        quietEnable()
        assertEquals(listOf(SET_LOGGED_WEIGHT_ON), messagesFrom(1) { repo.logCompletedSet(10) })
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())
        // Held before any send: not even the next step's attachment is declared.
        assertEquals(emptyList<String>(), attachmentCommands())
        assertEquals(emptyList<JsonObject>(), motorChanges())
        assertTrue(disableRequests() > 0, "the weight was turned off")
    }

    @Test
    fun `a workout started right after Weight On with no frame since doesn't start`() = withRepo {
        startRepo()
        startRoutine()
        quietEnable()
        val sessionsBefore = repo.localEngine.listSessions(userId("Alex")).size
        val arms = WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks())
        assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.startWorkoutTemplate(arms) })
        assertOnStep(0, "Bench Press")
        assertEquals(emptyList<JsonObject>(), motorChanges())
        // Refused before the session is created: no session for a workout that didn't start.
        assertEquals(sessionsBefore, repo.localEngine.listSessions(userId("Alex")).size)
    }

    @Test
    fun `a set logged right after Weight On turns the weight off before the next step's attachment`() = withRepo {
        startRepo()
        startRoutine()
        whileDaemonStreams(weightOn = false) {
            pendingEnable()
            messages.clear()
            repo.logCompletedSet(10)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1 || "BAR" !in accessoriesSent()) delay(20) }
        }
        assertOnStep(1, "Front Squat")
        assertTrue(disabledBeforeAttachment(), "disable before the attachment: ${commandTypes()}")
        assertTrue(messages.none { it == SET_LOGGED_WEIGHT_ON }, "nothing to tell: $messages")
    }

    @Test
    fun `a workout started right after Weight On turns the weight off first`() = withRepo {
        startRepo()
        startRoutine()
        whileDaemonStreams(weightOn = false) {
            pendingEnable()
            repo.startWorkoutTemplate(WorkoutTemplate(id = "", userId = userId("Alex"), name = "Arms", blocks = armsBlocks()))
            withTimeout(5_000) {
                while (repo.uiStateFlow.value.activeTemplateName != "Arms" || "ROPE" !in accessoriesSent()) delay(20)
            }
        }
        assertOnStep(0, "Rope Pushdown")
        assertTrue(disabledBeforeAttachment(), "disable before the attachment: ${commandTypes()}")
    }

    @Test
    fun `a flagged attachment waits out a Smart Handle press no frame has shown yet`() = withRepo {
        startRepo()
        startRoutine()
        whileDaemonStreams(weightOn = false) {
            clearCommands()
            daemonSends(handlePress)
            withTimeout(5_000) { while (!repo.loadBlockedNow()) delay(5) }
            assertEquals(MotorSend.REFUSED, repo.setAccessory("BAR", allowWhileEngaged = false))
            assertEquals(emptyList<String>(), accessoriesSent())
            // Frames since the press, past the settle window, show the weight off: it goes out.
            withTimeout(5_000) { while (repo.loadBlockedNow()) delay(20) }
            assertEquals(MotorSend.SENT, repo.setAccessory("BAR", allowWhileEngaged = false))
            withTimeout(5_000) { while (accessoriesSent().isEmpty()) delay(20) }
            assertEquals("BAR", accessoriesSent().first())
        }
    }

    @Test
    fun `an owed weight waits out a Smart Handle press no frame has shown yet`() = withRepo {
        startRepo()
        // Frames come over the daemon's socket: only those stamp the local link fresh.
        fun frame(linkLost: Boolean, tag: Double) =
            """{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES","link_lost":$linkLost,"applied_resistance_lb":$tag}"""
        // A weight the kiosk makes while the daemon reports its board link down: owed.
        daemonSends(frame(linkLost = true, tag = 1.0))
        withTimeout(5_000) { while (!repo.telemetryFlow.value.linkLost) delay(10) }
        repo.setWeight(40.0, allowWhileEngaged = false)
        awaitOwedWeight(40.0)
        clearCommands()
        daemonSends(handlePress)
        withTimeout(5_000) { while (!repo.loadBlockedNow()) delay(5) }
        // The link is back with the weight off, in frames inside the press's settle window: the
        // daemon may be engaging on the press, so the owed weight still waits. The second frame is
        // handled only once the first is done.
        daemonSends(frame(linkLost = false, tag = 2.0))
        daemonSends(frame(linkLost = false, tag = 3.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.appliedResistanceLb != 3.0) delay(5) }
        assertTrue(repo.loadBlockedNow(), "the press resolved already: this tests nothing")
        // A later command on the same socket: once the daemon has it, every earlier one is in.
        assertTrue(repo.localDaemon.resetRepsDirect())
        withTimeout(5_000) { while ("reset_reps" !in commandTypes()) delay(10) }
        assertEquals(emptyList<String>(), motorLog().filter { it.startsWith("set_weight") }, "sent behind the press")
        assertEquals(40.0, repo.owedWeightForTest())
        // Frames past the settle window show the weight off: it goes out, flagged.
        whileDaemonStreams(weightOn = false) {
            withTimeoutOrNull(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
        }
        assertEquals(listOf("set_weight:40.0!"), motorLog().filter { it.startsWith("set_weight") })
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a refusal after a frame showed the kiosk's flagged weight went in owes nothing`() = withRepo {
        startRepo()
        fun frame(on: Boolean, lb: Double) =
            """{"type":"telemetry","weight_enabled":$on,"accessory":"HANDLES","target_weight_lb":$lb}"""
        daemonSends(frame(on = false, lb = 25.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 25.0 || !repo.weightOffConfirmedForTest()) delay(10) }
        clearCommands()
        // A weight the kiosk makes itself: it goes out flagged, and the daemon takes it.
        assertEquals(MotorSend.SENT, repo.setWeight(50.0, allowWhileEngaged = false))
        withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(10) }
        assertEquals(listOf("set_weight:50.0!"), motorLog().filter { it.startsWith("set_weight") })
        // Frames show it in, then another client's pick (55), then the lifter engages. The first
        // comes past the time a frame built before the send can still be on its way.
        delay(1_100)
        daemonSends(frame(on = false, lb = 50.0))
        daemonSends(frame(on = false, lb = 55.0))
        daemonSends(frame(on = true, lb = 55.0))
        withTimeout(5_000) { while (!repo.telemetryFlow.value.weightEnabled) delay(10) }
        assertTrue(!repo.loadRefusalBackoffForTest(), "a backoff ran before the refusal")
        // A refusal no request names comes in unmarked: not the kiosk's 50, which went in.
        daemonSends("""{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}""")
        withTimeout(5_000) { while (!repo.loadRefusalBackoffForTest()) delay(5) }
        assertNull(repo.owedWeightForTest(), "the kiosk owes a weight that went in, over another client's newer pick")
    }

    @Test
    fun `a stale frame showing the kiosk's last weight doesn't vouch for it after a send for another load`() = withRepo {
        startRepo()
        fun frame(on: Boolean, lb: Double) =
            """{"type":"telemetry","weight_enabled":$on,"accessory":"HANDLES","target_weight_lb":$lb}"""
        daemonSends(frame(on = false, lb = 50.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 50.0 || !repo.weightOffConfirmedForTest()) delay(10) }
        clearCommands()
        // Next (60), then Prev (50) within one frame: both go out flagged.
        assertEquals(MotorSend.SENT, repo.setWeight(60.0, allowWhileEngaged = false))
        assertEquals(MotorSend.SENT, repo.setWeight(50.0, allowWhileEngaged = false))
        withTimeout(5_000) { while (commands("set_weight").size < 2) delay(10) }
        assertEquals(listOf("set_weight:60.0!", "set_weight:50.0!"), motorLog().filter { it.startsWith("set_weight") })
        // A frame built before the daemon ran either still shows 50; then the daemon applies 60 and
        // a Smart Handle press engages.
        daemonSends(frame(on = false, lb = 50.0))
        daemonSends(frame(on = true, lb = 60.0))
        withTimeout(5_000) { while (!repo.telemetryFlow.value.weightEnabled) delay(10) }
        // The queued 50 is refused: the motor stays at 60 while 50 is shown, so it is owed.
        daemonSends("""{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}""")
        awaitOwedWeight(50.0)
    }

    @Test
    fun `a frame showing the kiosk's weight after its previous one showed in still retires it`() = withRepo {
        startRepo()
        fun frame(on: Boolean, lb: Double) =
            """{"type":"telemetry","weight_enabled":$on,"accessory":"HANDLES","target_weight_lb":$lb}"""
        daemonSends(frame(on = false, lb = 25.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 25.0 || !repo.weightOffConfirmedForTest()) delay(10) }
        clearCommands()
        assertEquals(MotorSend.SENT, repo.setWeight(50.0, allowWhileEngaged = false))
        withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(10) }
        // Past the time a frame built before the send can still be on its way.
        delay(1_100)
        daemonSends(frame(on = false, lb = 50.0))
        // A frame showing 50 has gone through before the next send (the one after it is handled
        // after it, in order).
        daemonSends(frame(on = true, lb = 50.0))
        withTimeout(5_000) { while (!repo.telemetryFlow.value.weightEnabled) delay(10) }
        daemonSends(frame(on = false, lb = 50.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.weightEnabled || !repo.weightOffConfirmedForTest()) delay(10) }
        // The next weight (another load): a frame showing it, built after the one that showed 50, has
        // it in. Then another client's pick (55) and an engage.
        assertEquals(MotorSend.SENT, repo.setWeight(60.0, allowWhileEngaged = false))
        withTimeout(5_000) { while (commands("set_weight").size < 2) delay(10) }
        delay(1_100)
        daemonSends(frame(on = false, lb = 60.0))
        daemonSends(frame(on = false, lb = 55.0))
        daemonSends(frame(on = true, lb = 55.0))
        withTimeout(5_000) { while (!repo.telemetryFlow.value.weightEnabled) delay(10) }
        assertTrue(!repo.loadRefusalBackoffForTest(), "a backoff ran before the refusal")
        // Another client's refusal, unmarked: not the kiosk's 60, which went in.
        daemonSends("""{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}""")
        withTimeout(5_000) { while (!repo.loadRefusalBackoffForTest()) delay(5) }
        assertNull(repo.owedWeightForTest(), "the kiosk owes a weight that went in, over another client's newer pick")
    }

    @Test
    fun `a frame on its way as the kiosk's flagged weight went out doesn't retire it`() = withRepo {
        startRepo()
        fun frame(on: Boolean, lb: Double) =
            """{"type":"telemetry","weight_enabled":$on,"accessory":"HANDLES","target_weight_lb":$lb}"""
        daemonSends(frame(on = false, lb = 25.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 25.0 || !repo.weightOffConfirmedForTest()) delay(10) }
        clearCommands()
        assertEquals(MotorSend.SENT, repo.setWeight(20.0, allowWhileEngaged = false))
        withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(10) }
        // Past the time a frame built before the send can still be on its way: 20 went in.
        delay(1_100)
        daemonSends(frame(on = false, lb = 20.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 20.0) delay(10) }
        // Another client picks 30, then 40, and the lifter engages. The kiosk's own 30 goes out
        // while a frame showing the other client's 30 is still on its way.
        assertEquals(MotorSend.SENT, repo.setWeight(30.0, allowWhileEngaged = false))
        withTimeout(5_000) { while (commands("set_weight").size < 2) delay(10) }
        daemonSends(frame(on = false, lb = 30.0))
        daemonSends(frame(on = true, lb = 40.0))
        withTimeout(5_000) { while (!repo.telemetryFlow.value.weightEnabled) delay(10) }
        // The daemon refuses the kiosk's 30: the motor stays at 40 while 30 is shown, so it is owed.
        daemonSends("""{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}""")
        awaitOwedWeight(30.0)
    }

    @Test
    fun `a frame that came in before the kiosk's flagged weight went out doesn't retire it`() = withRepo {
        startRepo()
        fun frame(on: Boolean, lb: Double) =
            """{"type":"telemetry","weight_enabled":$on,"accessory":"HANDLES","target_weight_lb":$lb}"""
        daemonSends(frame(on = false, lb = 25.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 25.0 || !repo.weightOffConfirmedForTest()) delay(10) }
        clearCommands()
        assertEquals(MotorSend.SENT, repo.setWeight(20.0, allowWhileEngaged = false))
        withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(10) }
        // Past the time a frame built before the send can still be on its way: 20 went in.
        delay(1_100)
        // A frame showing another client's 30 comes in (its arrival stamped), then waits for the
        // locks while the kiosk's own 30 goes out: it arrived before the send, so it predates it.
        // Only that frame is held: holding the 20 one (still on its way, as the optimistic 20 is
        // shown already) would let the 30 one come in after the send and pass for the wrong reason.
        val twentyIn = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val once = java.util.concurrent.atomic.AtomicBoolean(false)
        repo.afterFrameArrivedForTest = { f ->
            if (f.targetWeightLb == 20.0) twentyIn.countDown()
            if (f.targetWeightLb == 30.0 && once.compareAndSet(false, true)) {
                arrived.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        daemonSends(frame(on = false, lb = 20.0))
        withContext(Dispatchers.IO) { assertTrue(twentyIn.await(5, java.util.concurrent.TimeUnit.SECONDS), "the 20 frame came in") }
        // The daemon link's frames are handled one at a time, in order: once the 30 one is held,
        // the 20 one has been through the retirement check, and 20 went in.
        daemonSends(frame(on = false, lb = 30.0))
        withContext(Dispatchers.IO) { assertTrue(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS), "the frame came in") }
        delay(5) // The send's stamp is later than the frame's, not the same millisecond.
        try {
            assertEquals(MotorSend.SENT, repo.setWeight(30.0, allowWhileEngaged = false))
            withTimeout(5_000) { while (commands("set_weight").size < 2) delay(10) }
        } finally {
            release.countDown()
        }
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 30.0) delay(10) }
        repo.afterFrameArrivedForTest = null
        // Then the other client's 40, and the lifter engages.
        daemonSends(frame(on = true, lb = 40.0))
        withTimeout(5_000) { while (!repo.telemetryFlow.value.weightEnabled) delay(10) }
        // The daemon refuses the kiosk's 30: the motor stays at 40 while 30 is shown, so it is owed.
        daemonSends("""{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}""")
        awaitOwedWeight(30.0)
    }

    @Test
    fun `a refusal of the kiosk's flagged weight no frame has shown yet still owes it`() = withRepo {
        startRepo()
        fun frame(on: Boolean, lb: Double) =
            """{"type":"telemetry","weight_enabled":$on,"accessory":"HANDLES","target_weight_lb":$lb}"""
        daemonSends(frame(on = false, lb = 25.0))
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 25.0 || !repo.weightOffConfirmedForTest()) delay(10) }
        clearCommands()
        assertEquals(MotorSend.SENT, repo.setWeight(50.0, allowWhileEngaged = false))
        withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(10) }
        // The weight came on just before it ran: frames still show the old load.
        daemonSends(frame(on = true, lb = 25.0))
        withTimeout(5_000) { while (!repo.telemetryFlow.value.weightEnabled) delay(10) }
        daemonSends("""{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}""")
        awaitOwedWeight(50.0)
    }

    @Test
    fun `Weight On right after a Smart Handle press no frame has shown turns the weight off instead`() = withRepo {
        startRepo()
        startRoutine()
        whileDaemonStreams(weightOn = false) {
            clearCommands()
            daemonSends(handlePress)
            withTimeout(5_000) { while (!repo.loadBlockedNow()) delay(5) }
            // The daemon may be engaging on the press: the motor's state is unknown, so the tap
            // turns the weight off rather than send an enable behind it.
            assertEquals(
                listOf("Waiting for the motor's status, so weight stays off. Try again in a moment."),
                messagesFrom(1) { repo.toggleWeight() }
            )
            assertTrue("enable_weight" !in motorLog(), "no enable: ${commandTypes()}")
        }
    }

    @Test
    fun `a Smart Handle press followed by a dropped link doesn't hold loads forever`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        startRoutine()
        whileDaemonStreams(weightOn = false) {
            daemonSends(handlePress)
            withTimeout(5_000) { while (!repo.loadBlockedNow()) delay(5) }
        }
        // No frame can resolve the press now. Once no motor is expected, nothing is held for it.
        dropLink()
        delay(700) // longer than the grace
        assertFalse(repo.loadBlockedNow())
    }

    @Test
    fun `a workout a phone queues right after Weight On stays queued and the weight isn't cut`() = withRepo {
        startRepo()
        val tpl = repo.localEngine.createTemplate(userId("Alex"), "Arms", null, armsBlocks())
        repo.refreshAppState()
        // The server notes Companion activity for the screen sleep timeout; SystemClock is stubbed on the JVM.
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
        val mediaDir = Files.createTempDirectory("swonal-queue-media-").toFile()
        val server = EmbeddedSwonalServer(
            repo = repo,
            port = 0,
            mediaDir = mediaDir,
            webAssetOpener = { null },
            mediaAssetOpener = { null }
        )
        server.startServer()
        try {
            whileDaemonStreams(weightOn = false) {
                pendingEnable()
                val disablesBefore = disableRequests()
                // No frame shows the weight on yet, so the router's own check lets the start through.
                withContext(Dispatchers.IO) {
                    OkHttpClient().newCall(
                        Request.Builder()
                            .url("http://127.0.0.1:${server.listeningPort}/api/templates/${tpl.id}/queue")
                            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
                            .build()
                    ).execute().use { assertEquals(200, it.code, it.body?.string()) }
                }
                delay(300) // room for a start, or a disable, to go out
                assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
                assertEquals(disablesBefore, disableRequests())
                assertEquals(emptyList<JsonObject>(), motorChanges())
                assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
                assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty(), "nothing started")
            }
        } finally {
            server.stopServer()
            mediaDir.deleteRecursively()
        }
    }

    // --- Sets logged by another client (the embedded API) ---

    /** Runs [body] with the kiosk's embedded server up, given its port. */
    /** The server [withEmbeddedServer] is running, if any. */
    @Volatile
    private var embeddedServer: EmbeddedSwonalServer? = null

    private suspend fun Harness.withEmbeddedServer(body: suspend (Int) -> Unit) {
        // The server notes Companion activity for the screen sleep timeout; SystemClock is stubbed on the JVM.
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
        val mediaDir = Files.createTempDirectory("swonal-remote-set-media-").toFile()
        val server = EmbeddedSwonalServer(repo = repo, port = 0, mediaDir = mediaDir, webAssetOpener = { null }, mediaAssetOpener = { null })
        server.startServer()
        embeddedServer = server
        try {
            body(server.listeningPort)
        } finally {
            embeddedServer = null
            server.stopServer()
            mediaDir.deleteRecursively()
        }
    }

    /** A phone logs a set through the embedded API: the response's status and body. */
    private suspend fun postSet(
        port: Int,
        sessionId: String,
        userId: String,
        exerciseId: String,
        weightLb: Double = 50.0,
        setNumber: Int = 1
    ): Pair<Int, JsonObject> =
        withContext(Dispatchers.IO) {
            val body = """{"userId":"$userId","exerciseId":"$exerciseId","setNumber":$setNumber,"weightLb":$weightLb,"repsCompleted":8}"""
            OkHttpClient().newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/api/sessions/$sessionId/sets")
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            ).execute().use { it.code to SwonalJson.parseToJsonElement(it.body?.string().orEmpty()).jsonObject }
        }

    /** Free Lift in Work-In mode (Alex, then Bea), Alex lifting, with a session: its id. */
    private suspend fun Harness.workInFreeLift(): String {
        repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        val session = repo.localEngine.createSession(userId("Alex"), null)
        repo.refreshAppState()
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        assertEquals(session.id, repo.uiStateFlow.value.sessionState.activeSessionId)
        return session.id
    }

    private fun Harness.shownExerciseId(): String = repo.uiStateFlow.value.activeExercise!!.id

    /** Every set logged so far, for anyone. */
    private suspend fun Harness.allSetLogs() =
        listOf("Alex", "Bea").flatMap { name -> repo.localEngine.listSessions(userId(name)).flatMap { it.setLogs } }.distinctBy { it.id }

    @Test
    fun `a partner's set logged from a phone mid-lift leaves the lifter, the reps and the weight alone`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        listOf(0, 1, 2, 3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        assertEquals(3, repo.setRepCountFlow.value)
        clearCommands()
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Bea"), shownExerciseId())
            assertEquals(201, code, "$body")
            assertTrue(body["partnerRotation"].let { it == null || it is JsonNull }, "no rotation: $body")
        }
        delay(300) // room for a switch, a reset or a weight to go out
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        assertEquals(3, repo.setRepCountFlow.value, "Alex's reps are still his")
        assertTrue("reset_reps" !in commandTypes(), "${commandTypes()}")
        assertEquals(emptyList<JsonObject>(), motorChanges())
        assertEquals(1, allSetLogs().size)
        assertTrue(repo.localEngine.getPrs(userId("Bea")).any { it.exerciseId == shownExerciseId() }, "logged as Bea's")
    }

    @Test
    fun `a set logged from a phone for another exercise leaves the shown set alone`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false))
        val other = repo.uiStateFlow.value.exercises.first { it.id != shownExerciseId() }
        delay(300) // the shown exercise's own attachment, owed to the motor since start, has gone out
        clearCommands()
        withEmbeddedServer { port ->
            assertEquals(201, postSet(port, sessionId, userId("Alex"), other.id).first)
        }
        delay(300)
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        assertTrue("reset_reps" !in commandTypes(), "${commandTypes()}")
        assertEquals(emptyList<JsonObject>(), motorChanges(), "no load for a set not shown")
    }

    @Test
    fun `the last routine set logged from a phone is held, not finished, and not logged again`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        daemonReports(weightOn = false)
        withEmbeddedServer { port ->
            assertEquals(201, postSet(port, sessionId, userId("Alex"), shownExerciseId()).first)
            delay(300)
            assertOnStep(0, "Bench Press")
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the workout isn't finished")
            assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
            assertEquals(1, setsLogged())

            // Neither the kiosk's button nor a phone logs the held step again (the last step: Finish, not Next).
            assertEquals(listOf(SET_LOGGED_REMOTE_LAST_STEP), messagesFrom(1) { repo.logCompletedSet(10) })
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId())
            assertEquals(409, code, "$body")
            assertEquals(1, setsLogged())
        }
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    @Test
    fun `a phone's set numbered 0 or below is the held routine step's set 1 and isn't logged again`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        daemonReports(weightOn = false)
        withEmbeddedServer { port ->
            assertEquals(201, postSet(port, sessionId, userId("Alex"), shownExerciseId(), setNumber = 1).first)
            delay(300)
            assertOnStep(0, "Bench Press")
            for (n in listOf(0, -3)) {
                val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), setNumber = n)
                assertEquals(409, code, "set $n: $body")
            }
            assertEquals(1, setsLogged())
        }
    }

    @Test
    fun `a phone's set numbered other than the routine step shown is saved but leaves that step to log`() = withRepo {
        startRepo()
        val ui = repo.uiStateFlow.value
        val bench = ui.exercises.first { it.name == "Bench Press" }.id
        val squat = ui.exercises.first { it.name == "Front Squat" }.id
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "",
                userId = userId("Alex"),
                name = "Bench twice",
                blocks = listOf(
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(WorkoutBlockItem(exerciseId = bench, sets = 2, targetReps = 10, targetWeightLb = 30.0))
                    ),
                    WorkoutBlock(
                        blockType = "STRAIGHT_SET",
                        restSeconds = 60,
                        items = listOf(WorkoutBlockItem(exerciseId = squat, sets = 1, targetReps = 10, targetWeightLb = 30.0))
                    )
                )
            )
        )
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.sessionState.activeSessionId == null || repo.uiStateFlow.value.routineSteps.size != 3) delay(20)
        }
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        daemonReports(weightOn = false)
        // The kiosk logs set 1 and moves on to set 2 of the same exercise.
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        assertEquals(2, repo.uiStateFlow.value.currentStep?.setNumber)
        withEmbeddedServer { port ->
            // A phone still on set 1 logs it: saved, as the phone's, but set 2 isn't held as logged.
            assertEquals(201, postSet(port, sessionId, userId("Alex"), bench, setNumber = 1).first)
            delay(300)
            assertEquals(2, setsLogged())
            assertOnStep(1, "Bench Press")
            // So the kiosk still logs set 2, and moves on.
            repo.logCompletedSet(10)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 2) delay(20) }
            assertEquals(3, setsLogged())
        }
    }

    @Test
    fun `a Work-In rotation from a phone under load switches the lifter and owes the partner's weight until it is off`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        clearCommands()
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code, "$body")
            assertEquals(userId("Bea"), body["partnerRotation"]!!.jsonObject["rotatedToUserId"]!!.jsonPrimitive.content)
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        awaitOwedWeight(50.0)
        assertEquals(emptyList<JsonObject>(), commands("set_weight"), "nothing goes out under load")

        streamFrames(weightOn = false, forMs = 5_000) { commands("set_weight").isNotEmpty() }
        assertEquals(listOf("set_weight:50.0!"), motorLog().filter { it.startsWith("set_weight") })
    }

    @Test
    fun `a lifter switch that fails on its way doesn't hold a phone's later Work-In rotation`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        // A tap on Bea whose switch fails before it publishes her (a DB error, say): Alex stays.
        val failed = AtomicBoolean(false)
        repo.afterSwitchAccessoriesLoadedForTest = {
            repo.afterSwitchAccessoriesLoadedForTest = null
            failed.set(true)
            throw java.io.IOException("database closed")
        }
        try {
            repo.switchUser(userId("Bea"))
            withTimeout(5_000) { while (!failed.get()) delay(10) }
        } finally {
            repo.afterSwitchAccessoriesLoadedForTest = null
        }
        delay(200) // room for the failed switch's coroutine to end
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        withEmbeddedServer { port ->
            // Alex's phone logs his set: no switch is on its way any more, so it rotates to Bea.
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code, "$body")
            assertEquals(false, body["partnerTurnHeld"]?.jsonPrimitive?.booleanOrNull, "$body")
            assertEquals(userId("Bea"), (body["partnerRotation"] as? JsonObject)?.get("rotatedToUserId")?.jsonPrimitive?.content, "$body")
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
    }

    @Test
    fun `a phone's Work-In set that rotates no one tells the web client the partner's turn is held`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        val exerciseId = shownExerciseId()
        withEmbeddedServer { port ->
            // Two clients auto-log Alex's set: the first rotates to Bea.
            val (code, body) = postSet(port, sessionId, userId("Alex"), exerciseId, weightLb = 50.0)
            assertEquals(201, code, "$body")
            assertEquals(userId("Bea"), body["partnerRotation"]!!.jsonObject["rotatedToUserId"]!!.jsonPrimitive.content)
            assertEquals(false, body["partnerTurnHeld"]?.jsonPrimitive?.booleanOrNull, "$body")
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
            // The second is for Alex, no longer active: no rotation, and Bea's turn is held.
            val (code2, body2) = postSet(port, sessionId, userId("Alex"), exerciseId, weightLb = 50.0, setNumber = 2)
            assertEquals(201, code2, "$body2")
            assertTrue(body2["partnerRotation"].let { it == null || it is JsonNull }, "no rotation: $body2")
            assertEquals(true, body2["partnerTurnHeld"]?.jsonPrimitive?.booleanOrNull, "$body2")
            // Without Work-In, nothing is held.
            repo.localEngine.setPartnerMode(false)
            val (code3, body3) = postSet(port, sessionId, userId("Alex"), exerciseId, weightLb = 50.0, setNumber = 3)
            assertEquals(201, code3, "$body3")
            assertEquals(false, body3["partnerTurnHeld"]?.jsonPrimitive?.booleanOrNull, "$body3")
        }
    }

    @Test
    fun `a Work-In rotation from a phone while the board link is down owes the partner's weight and tells the lifter`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        daemonReports(weightOn = false, linkLost = true)
        clearCommands()
        messages.clear()
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code, "$body")
            assertEquals(userId("Bea"), body["partnerRotation"]!!.jsonObject["rotatedToUserId"]!!.jsonPrimitive.content)
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        awaitOwedWeight(50.0)
        withTimeout(5_000) { while (LOAD_REFUSED_MOTOR_LINK !in messages) delay(20) }
        assertEquals(emptyList<JsonObject>(), commands("set_weight"), "nothing goes out while the link is down")
        val told = messages.size

        // Delivered quietly once the link is back with the weight off.
        streamFrames(weightOn = false, forMs = 5_000) { commands("set_weight").isNotEmpty() }
        assertEquals(listOf("set_weight:50.0!"), motorLog().filter { it.startsWith("set_weight") })
        assertEquals(told, messages.size, "$messages")
    }

    @Test
    fun `a lifter picked after a phone's Work-In rotation never gets the partner's weight`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        withEmbeddedServer { port ->
            assertEquals(201, postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0).first)
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        awaitOwedWeight(50.0)

        switchTo("Alex")
        withTimeout(5_000) { while (repo.owedWeightForTest() != null) delay(20) }
        clearCommands()
        streamFrames(weightOn = false, forMs = 600)
        assertTrue(motorLog().none { it.startsWith("set_weight:50.0") }, "${motorLog()}")
    }

    @Test
    fun `an unknown lifter picked from a phone keeps the partner's owed Work-In weight`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        withEmbeddedServer { port ->
            assertEquals(201, postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0).first)
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        awaitOwedWeight(50.0)

        // Past the commit section, where the weight intent is decided.
        val published = CompletableDeferred<Unit>()
        repo.afterSwitchPublishedForTest = {
            repo.afterSwitchPublishedForTest = null
            published.complete(Unit)
        }
        repo.switchUser("no-such-user")
        withTimeout(5_000) { published.await() }
        assertEquals(userId("Bea"), repo.uiStateFlow.value.activeUser?.id)
        assertEquals(50.0, repo.owedWeightForTest())

        clearCommands()
        streamFrames(weightOn = false, forMs = 5_000) { commands("set_weight").isNotEmpty() }
        assertEquals(listOf("set_weight:50.0!"), motorLog().filter { it.startsWith("set_weight") })
    }

    @Test
    fun `a Companion weight for the surviving lifter replaces an ended pair's owed weight`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            assertEquals(201, postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0).first)
            awaitOwedWeight(50.0)
            repo.setPartnerMode(false)
            clearCommands()
            ws.send(stepLoad("replacement", "HANDLES", 45.0, userId("Bea")))
            received.awaitStepLoad("replacement", "owed")
            assertTrue(commands("set_weight").isEmpty())
            whileDaemonStreams(weightOn = false) {
                received.awaitStepLoad("replacement", "sent")
                withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
            }
            assertEquals(listOf("set_weight:45.0!"), motorLog().filter { it.startsWith("set_weight") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a partner's owed Work-In weight doesn't go out once the next lifter is shown`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        withEmbeddedServer { port ->
            assertEquals(201, postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0).first)
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        awaitOwedWeight(50.0)

        clearCommands()
        // Frames reading the weight off land just as Alex is shown, before the switch is done.
        repo.afterSwitchPublishedForTest = {
            repo.afterSwitchPublishedForTest = null
            repeat(3) {
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false))
                Thread.sleep(50)
            }
        }
        switchTo("Alex")
        withTimeout(5_000) { while (repo.owedWeightForTest() != null) delay(20) }
        streamFrames(weightOn = false, forMs = 600)
        assertTrue(motorLog().none { it.startsWith("set_weight:50.0") }, "${motorLog()}")
    }

    @Test
    fun `a Work-In rotation to a load the motor already has drops the previous lifter's owed weight`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        // Alex's 100 goes out flagged and the daemon refuses it (the weight came on): it is owed,
        // and the motor stays at 80.
        daemonReports(weightOn = false)
        refuseLoads.set("ENGAGED")
        repo.setWeight(100.0, allowWhileEngaged = false)
        awaitOwedWeight(100.0)
        refuseLoads.set(null)
        // The daemon's own frame, over its socket: the kiosk takes a load as the motor's only from such a frame.
        daemonSends("""{"type":"telemetry","weight_enabled":true,"accessory":"HANDLES","target_weight_lb":80.0,"link_lost":false}""")
        withTimeout(5_000) { while (repo.localDaemon.lastLocalTelemetry.value?.targetWeightLb != 80.0) delay(20) }
        withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 80.0) delay(20) }
        // A phone logs Alex's set at 80: Bea's partner weight is 80, the load the motor already has.
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 80.0)
            assertEquals(201, code, "$body")
            assertEquals(userId("Bea"), body["partnerRotation"]!!.jsonObject["rotatedToUserId"]!!.jsonPrimitive.content)
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        withTimeoutOrNull(5_000) { while (repo.owedWeightForTest() != null) delay(20) }
        assertNull(repo.owedWeightForTest(), "Alex's owed weight is still owed with Bea shown")
        // Past the refusal's backoff, with the weight off: nothing of Alex's goes out for Bea.
        clearCommands()
        streamFrames(weightOn = false, forMs = 1_500)
        assertTrue(motorLog().none { it.startsWith("set_weight:100.0") }, "Alex's weight went out for Bea: ${motorLog()}")
    }

    /**
     * Owes 100 lb through a daemon refusal (the weight came on), still inside the refusal's backoff,
     * with a fresh frame reading the weight off; then runs [change] (another client's start or
     * finish). Past the backoff, with the weight off, the owed weight must not go out.
     */
    private suspend fun Harness.owedWeightDoesNotOutlive(change: suspend () -> Unit) {
        refuseLoads.set("ENGAGED")
        repo.setWeight(100.0, allowWhileEngaged = false)
        awaitOwedWeight(100.0)
        refuseLoads.set(null)
        freshOffFrame()
        assertTrue(repo.loadRefusalBackoffForTest(), "the backoff is over: the weight went out before the change")
        change()
        clearCommands()
        streamFrames(weightOn = false, forMs = 1_500)
        assertTrue(motorLog().none { it.startsWith("set_weight:100.0") }, "the owed weight went out after the change: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a weight owed for the workout a phone finishes doesn't go out after it`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        owedWeightDoesNotOutlive {
            val finish = repo.completeSessionUnlessLoaded(sessionId)
            assertTrue(finish is SwonalRepository.RemoteFinish.Completed, "not completed: $finish")
        }
    }

    @Test
    fun `a weight owed for the lifter shown doesn't go out after a phone starts another lifter's session`() = withRepo {
        startRepo()
        startRoutine()
        owedWeightDoesNotOutlive {
            val start = repo.createSessionUnlessLoaded(userId("Bea"), null)
            assertTrue(start is SwonalRepository.RemoteStart.Created, "not created: $start")
        }
    }

    @Test
    fun `a weight owed for a lifter switched to while a phone starts the lifter shown doesn't go out after it`() = withRepo {
        startRepo()
        startRoutine()
        // The phone asks for a Free Lift session for Alex, the lifter shown. While it is made, the
        // kiosk switches to Bea and a weight is owed for her: the start then switches back to Alex.
        repo.afterWorkoutSessionCreatedForTest = {
            repo.afterWorkoutSessionCreatedForTest = null
            switchTo("Bea")
            refuseLoads.set("ENGAGED")
            repo.setWeight(100.0, allowWhileEngaged = false)
            awaitOwedWeight(100.0)
            refuseLoads.set(null)
            freshOffFrame()
            assertTrue(repo.loadRefusalBackoffForTest(), "the backoff is over: the weight went out before the start")
        }
        try {
            val start = repo.createSessionUnlessLoaded(userId("Alex"), null)
            assertTrue(start is SwonalRepository.RemoteStart.Created, "not created: $start")
        } finally {
            repo.afterWorkoutSessionCreatedForTest = null
        }
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        clearCommands()
        streamFrames(weightOn = false, forMs = 1_500)
        assertTrue(motorLog().none { it.startsWith("set_weight:100.0") }, "Bea's owed weight went out for Alex: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a weight suggested for a lifter while the board link is down doesn't go out for the next lifter`() = withRepo {
        startRepo()
        // Bea has a best of 100 lb on the exercise shown, so picking her suggests a weight; Cal has none.
        val exerciseId = shownExerciseId()
        val bea = userId("Bea")
        val beaSession = repo.localEngine.createSession(bea, null)
        repo.localEngine.logSet(beaSession.id, bea, exerciseId, setNumber = 1, weightLb = 100.0, repsCompleted = 5)
        repo.localEngine.completeSession(beaSession.id)
        repo.localEngine.createUser("Cal")
        repo.refreshAppState()
        switchTo("Alex")
        daemonReports(weightOn = false, linkLost = true)
        switchTo("Bea")
        withTimeoutOrNull(5_000) { while (repo.owedWeightForTest() == null) delay(20) }
        val suggested = repo.owedWeightForTest()
        assertTrue(suggested != null, "no weight was suggested for Bea")
        switchTo("Cal")
        clearCommands()
        // The link is back with the weight off: Bea's suggestion doesn't go out for Cal.
        streamFrames(weightOn = false, forMs = 1_500)
        assertTrue(motorLog().none { it.startsWith("set_weight:$suggested") }, "Bea's weight went out for Cal: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a partner's owed Work-In weight doesn't go out once a local Work-In log rotates past them`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        withEmbeddedServer { port ->
            assertEquals(201, postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0).first)
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        awaitOwedWeight(50.0)

        // Bea logs her set on the kiosk, still under load: the engine's rotation moves on to Alex
        // (its own weight for him is refused under load), not through a lifter switch.
        repo.logCompletedSet(8)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Alex")) delay(20) }
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        clearCommands()
        streamFrames(weightOn = false, forMs = 600)
        assertTrue(motorLog().none { it.startsWith("set_weight:50.0") }, "Bea's weight went out for Alex: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a lifter picked while the kiosk's own Work-In set saves keeps their turn, reps and weight`() = withRepo {
        startRepo()
        workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false))
        clearCommands()
        var picked = false
        // After Alex's set is saved, before the engine decides the rotation: Bea is picked and
        // counts 3 reps of her own.
        repo.localEngine.beforeWorkInRotationForTest = {
            repo.localEngine.beforeWorkInRotationForTest = null
            repo.switchUser(userId("Bea"))
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
            listOf(0, 1, 2, 3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            assertEquals(3, repo.setRepCountFlow.value)
            picked = true
        }
        val finished = CompletableDeferred<Unit>()
        repo.beforeLogSetFinishForTest = { finished.complete(Unit) }
        repo.logCompletedSet(8)
        withTimeout(5_000) { finished.await() }
        assertTrue(picked, "the pick ran inside the log")
        assertEquals(1, allSetLogs().size)
        delay(300) // room for a rotation, a reset or a weight to go out
        assertEquals(userId("Bea"), repo.uiStateFlow.value.activeUser?.id, "the pick stands")
        assertEquals(userId("Bea"), repo.localEngine.getSessionState().activeUserId)
        assertEquals(3, repo.setRepCountFlow.value, "Bea's reps are still hers")
        assertTrue("reset_reps" !in commandTypes(), "${commandTypes()}")
        assertEquals(emptyList<JsonObject>(), commands("set_weight"))
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a cancelled Work In rotation holds the logged routine step`() = withRepo {
        startRoutine()
        val pair = listOf(userId("Alex"), userId("Bea"))
        repo.localEngine.setPartnerMode(true, pair)
        repo.localEngine.beforeWorkInRotationForTest = {
            repo.localEngine.beforeWorkInRotationForTest = null
            repo.localEngine.setPartnerMode(false)
        }
        val finished = CompletableDeferred<Unit>()
        repo.beforeLogSetFinishForTest = { finished.complete(Unit) }
        repo.logCompletedSet(8)
        withTimeout(5_000) { finished.await() }
        assertEquals(1, setsLogged())
        assertOnStep(0, "Bench Press")
        assertTrue(commands("set_weight").isEmpty())
    }

    @Test
    fun `stopping and restarting the same pair cancels a pending phone rotation`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.beforeRemoteRotationForTest = {
            repo.setPartnerMode(false)
            repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        }
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code)
            assertTrue(body["partnerRotation"].let { it == null || it is JsonNull })
            assertEquals(true, body["partnerTurnHeld"]?.jsonPrimitive?.booleanOrNull)
        }
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a lifter tapped while a phone's set is refreshing keeps the kiosk over the Work-In rotation`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        // Both taps' switches, once each has committed or been overtaken.
        val settled = java.util.concurrent.CopyOnWriteArrayList<String>()
        // After the save, before the rotation's switch: the lifter taps Bea, then back to Alex.
        val hookRan = CompletableDeferred<Unit>()
        repo.beforeRemoteRotationForTest = {
            repo.beforeRemoteRotationForTest = null
            hookRan.complete(Unit)
            repo.afterSwitchCommitSettledForTest = { settled += it }
            repo.switchUser(userId("Bea"))
            repo.switchUser(userId("Alex"))
        }
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code, "$body")
            assertTrue(body["partnerRotation"].let { it == null || it is JsonNull }, "no rotation started: $body")
            // Work-In is still on: the logging web client loads no next step.
            assertEquals(true, body["partnerTurnHeld"]?.jsonPrimitive?.booleanOrNull, "$body")
        }
        // The hook runs before the response is sent, so it has run by now if it ever will.
        assertTrue(hookRan.isCompleted, "the phone's log never reached its Work-In rotation")
        withTimeout(5_000) { while (settled.size < 2) delay(10) }
        repo.afterSwitchCommitSettledForTest = null
        assertEquals(setOf(userId("Bea"), userId("Alex")), settled.toSet(), "both taps' switches settled")
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id, "the lifter's last tap stands")
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        assertNull(repo.owedWeightForTest(), "no partner weight owed")
    }

    @Test
    fun `a lifter tap still on its way when a phone's set is logged isn't overtaken by the Work-In rotation`() = withRepo {
        startRepo()
        val cam = repo.localEngine.createUser("Cam").id
        val sessionId = workInFreeLift()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        val camLoaded = CompletableDeferred<Unit>()
        val releaseCam = CompletableDeferred<Unit>()
        val first = AtomicBoolean(true)
        // Cam's tap is registered but held before it is shown; later switches pass straight through.
        repo.afterSwitchAccessoriesLoadedForTest = {
            if (first.getAndSet(false)) {
                camLoaded.complete(Unit)
                releaseCam.await()
            }
        }
        repo.switchUser(cam)
        withTimeout(5_000) { camLoaded.await() }
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id, "Cam isn't shown yet")
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code, "$body")
            assertTrue(body["partnerRotation"].let { it == null || it is JsonNull }, "no rotation started: $body")
        }
        releaseCam.complete(Unit)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id == userId("Alex")) delay(20) }
        delay(300) // room for a later switch to commit
        assertEquals(cam, repo.uiStateFlow.value.activeUser?.id, "the lifter's tap stands")
        assertEquals(cam, repo.localEngine.getSessionState().activeUserId)
        assertNull(repo.owedWeightForTest(), "no partner weight owed")
    }

    @Test
    fun `no Work-In rotation from a phone once the kiosk shows another lifter than the one who logged`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        val outsider = repo.localEngine.createUser("Outside").id
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true))
        // The lifter changes by a path other than a tap here (seq unchanged): the shown lifter is checked too.
        val hookRan = CompletableDeferred<Unit>()
        repo.beforeRemoteRotationForTest = {
            repo.beforeRemoteRotationForTest = null
            hookRan.complete(Unit)
            repo.localEngine.setActiveUser(outsider)
            repo.refreshAppState()
            assertEquals(outsider, repo.uiStateFlow.value.activeUser?.id)
        }
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code, "$body")
            assertEquals(true, body["partnerTurnHeld"]?.jsonPrimitive?.booleanOrNull, "$body")
            assertTrue(body["partnerRotation"].let { it == null || it is JsonNull }, "no rotation started: $body")
        }
        assertTrue(hookRan.isCompleted, "the phone's log never reached its Work-In rotation")
        delay(500)
        assertNull(repo.owedWeightForTest(), "no partner weight owed")
    }

    @Test
    fun `a held routine step logged by both Work-In partners from phones refuses the first lifter's second log`() = withRepo {
        startRepo()
        repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        repo.refreshAppState()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        daemonReports(weightOn = true)
        withEmbeddedServer { port ->
            // Alex's phone logs the step: held for Alex, and the rotation moves to Bea.
            val (alexCode, alexBody) = postSet(port, sessionId, userId("Alex"), shownExerciseId())
            assertEquals(201, alexCode, "$alexBody")
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
            // Bea's first set on the step is hers to log, and rotates back to Alex.
            val (beaCode, beaBody) = postSet(port, sessionId, userId("Bea"), shownExerciseId())
            assertEquals(201, beaCode, "$beaBody")
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Alex")) delay(20) }
            assertOnStep(0, "Bench Press")
            assertEquals(2, allSetLogs().size)

            // Alex is back on the step he logged: neither his phone nor the kiosk logs it again.
            val (againCode, againBody) = postSet(port, sessionId, userId("Alex"), shownExerciseId())
            assertEquals(409, againCode, "$againBody")
            assertEquals(listOf(SET_LOGGED_REMOTE), messagesFrom(1) { repo.logCompletedSet(10) })
            assertEquals(2, allSetLogs().size)
            assertTrue(repo.localEngine.getPrs(userId("Bea")).any { it.exerciseId == shownExerciseId() }, "one logged as Bea's")
        }
    }

    @Test
    fun `a phone's second log of a held step after its Work-In rotation moved on is refused`() = withRepo {
        startRepo()
        repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        repo.refreshAppState()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        daemonReports(weightOn = true)
        withEmbeddedServer { port ->
            // Alex's phone logs the step: held for Alex, and the rotation moves to Bea.
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId())
            assertEquals(201, code, "$body")
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
            // Alex's phone posts the same set again while Bea is shown.
            val (againCode, againBody) = postSet(port, sessionId, userId("Alex"), shownExerciseId())
            assertEquals(409, againCode, "$againBody")
            assertEquals(1, allSetLogs().size)
            assertOnStep(0, "Bench Press")
        }
    }

    @Test
    fun `a routine set released while a phone's set saves is auto-logged once that save is done`() = withRepo {
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }.id
        val saving = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        coroutineScope {
            // A phone logs a set the kiosk doesn't show; its save holds the set-log lock meanwhile.
            val remote = async {
                repo.logRemoteSet(sessionId, pushdown, userId("Alex"), setNumber = 1) { lifterId ->
                    saving.complete(Unit)
                    gate.await()
                    repo.localEngine.logSet(sessionId, lifterId, pushdown, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
                }
            }
            // Fails, rather than hangs, if the phone's log returns without saving.
            withTimeout(5_000) {
                while (!saving.isCompleted) {
                    if (remote.isCompleted) fail<Unit>("logRemoteSet returned before saving: ${remote.await()}")
                    delay(10)
                }
            }
            (0..10).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 10))
            delay(300) // the release's auto-log finds the lock held
            assertEquals(0, setsLogged())
            gate.complete(Unit)
            assertTrue(remote.await().isSuccess)
        }
        withTimeout(5_000) { while (setsLogged() < 2) delay(20) }
        delay(300)
        val logs = repo.localEngine.listSessions(userId("Alex")).first { it.id == sessionId }.setLogs
        assertEquals(listOf(10), logs.filter { it.exerciseId != pushdown }.map { it.repsCompleted }, "the released set, once")
        assertEquals(1, logs.count { it.exerciseId == pushdown })
    }

    @Test
    fun `a routine set released while the kiosk logs that same set ends its auto-log quietly`() = withRepo {
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        (0..10).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        // The kiosk's own log of this set holds the lock as the weight is released, while its set
        // saves (the reps still held): the release's auto-log waits for it. That log then advances
        // the step (the weight is off).
        val released = AtomicBoolean(false)
        val busy = AtomicInteger(0)
        repo.onLogSetBusyForTest = { busy.incrementAndGet() }
        val retried = CompletableDeferred<Unit>()
        repo.afterLogSetBusyRetryForTest = { retried.complete(Unit) }
        repo.beforeSetSaveForTest = {
            repo.beforeSetSaveForTest = null
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 10))
            released.set(true)
            // The release's auto-log found the lock held and queued its retry.
            withTimeout(5_000) { while (busy.get() < 1) delay(10) }
        }
        // Recorded on the emitting thread: a message the retry shows is in by the time the retry
        // has finished.
        val shown = java.util.concurrent.CopyOnWriteArrayList<String>()
        val collector = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) shown += it.message }
        }
        try {
            repo.logCompletedSet(10)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
            assertTrue(released.get(), "the release came before the log advanced")
            // The retry may not have reached the set-log lock yet: wait for it to finish.
            withTimeout(5_000) { retried.await() }
        } finally {
            repo.beforeSetSaveForTest = null
            repo.onLogSetBusyForTest = null
            repo.afterLogSetBusyRetryForTest = null
            collector.cancel()
        }
        assertEquals(1, busy.get(), "the release's auto-log never waited for the kiosk's log")
        assertTrue(shown.none { "before it was auto-logged" in it }, "told the set changed after it was logged: $shown")
        assertEquals(1, setsLogged())
    }

    @Test
    fun `a routine set released while the kiosk logs that same set is not logged twice`() = withRepo {
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        (0..10).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        // The kiosk's own log of this set holds the lock, its set not saved yet (the reps still
        // held), as the weight is released: the release's auto-log finds the lock busy and waits.
        val inSave = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        repo.beforeSetSaveForTest = {
            repo.beforeSetSaveForTest = null
            inSave.complete(Unit)
            gate.await()
        }
        val busy = AtomicInteger(0)
        repo.onLogSetBusyForTest = { busy.incrementAndGet() }
        val retried = CompletableDeferred<Unit>()
        repo.afterLogSetBusyRetryForTest = { retried.complete(Unit) }
        try {
            repo.logCompletedSet(10)
            withTimeout(5_000) { inSave.await() }
            assertEquals(10, repo.setRepCountFlow.value, "the release has no reps to auto-log")
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = false, repCount = 10))
            // The release's auto-log found the lock held and queued its retry.
            withTimeout(5_000) { while (busy.get() < 1) delay(10) }
            gate.complete(Unit)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
            // The retry may not have reached the set-log lock yet: wait for it to finish.
            withTimeout(5_000) { retried.await() }
        } finally {
            repo.beforeSetSaveForTest = null
            gate.complete(Unit)
            repo.onLogSetBusyForTest = null
            repo.afterLogSetBusyRetryForTest = null
        }
        assertEquals(1, busy.get())
        assertEquals(1, setsLogged())
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
    }

    // --- Workouts a phone queues (the embedded API starts them only with the weight off) ---

    /** A phone queues template [templateId] through the embedded API: the response's status. */
    private suspend fun postQueue(port: Int, templateId: String): Int = withContext(Dispatchers.IO) {
        OkHttpClient().newCall(
            Request.Builder()
                .url("http://127.0.0.1:$port/api/templates/$templateId/queue")
                .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        ).execute().use { it.code }
    }

    /** A one-step Rope Pushdown workout (see [armsBlocks]) saved for Alex: its id. */
    private suspend fun Harness.armsTemplate(): String {
        val tpl = repo.localEngine.createTemplate(userId("Alex"), "Arms", null, armsBlocks())
        repo.refreshAppState()
        return tpl.id
    }

    @Test
    fun `a workout a phone queues while the weight is on stays queued and the weight isn't cut`() = withRepo {
        startRepo()
        val tplId = armsTemplate()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        withEmbeddedServer { port ->
            daemonReports(weightOn = true)
            clearCommands()
            val disablesBefore = disableRequests()
            assertEquals(200, postQueue(port, tplId))
            delay(300) // room for a start, or a disable, to go out
            assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
            assertEquals(disablesBefore, disableRequests())
            assertEquals(emptyList<JsonObject>(), motorChanges())
            assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
            assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty(), "nothing started")
            assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
            // Nor did the kiosk say anything: the phone was refused, not the lifter.
            assertTrue(messages.none { it == WEIGHT_ON_NOT_CHANGED }, "$messages")
        }
    }

    @Test
    fun `a workout a phone queues with the weight off starts at once`() = withRepo {
        startRepo()
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            whileDaemonStreams(weightOn = false) {
                clearCommands()
                assertEquals(200, postQueue(port, tplId))
                withTimeout(5_000) {
                    while (repo.uiStateFlow.value.activeTemplateName != "Arms" || "ROPE" !in accessoriesSent()) delay(20)
                }
                withTimeout(5_000) { while (repo.localEngine.getSessionState().queuedWorkout != null) delay(20) }
            }
        }
        assertOnStep(0, "Rope Pushdown")
        assertTrue("disable_weight" !in commandTypes(), "${commandTypes()}")
    }

    @Test
    fun `a workout a phone queues on a stalled stream's last 'off' stays queued and nothing is sent`() = withRepo {
        startRepo()
        val tplId = armsTemplate()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val sessionsBefore = repo.localEngine.listSessions(userId("Alex")).map { it.id }
        withEmbeddedServer { port ->
            // Frames stream reading the weight off, then stop with the socket open (no engage
            // request pending): the last "off" is stale, and the weight may be on since.
            whileDaemonStreams(weightOn = false) {}
            delay(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
            assertTrue(repo.localDaemon.connected.value, "the link dropped")
            assertFalse(repo.loadBlockedNow(), "the weight reads on or an engage is unresolved: this tests nothing")
            clearCommands()
            val disablesBefore = disableRequests()
            assertEquals(200, postQueue(port, tplId))
            delay(300) // room for a start, or a disable, to go out
            assertEquals(emptyList<JsonObject>(), motorChanges())
            assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
            assertEquals(disablesBefore, disableRequests())
        }
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty(), "the phone's workout started")
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
        assertEquals(sessionsBefore, repo.localEngine.listSessions(userId("Alex")).map { it.id }, "a session was created")
    }

    @Test
    fun `a workout a phone queues whose frames go stale while its session is made is rolled back and stays queued`() = withRepo {
        startRepo()
        val tplId = armsTemplate()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val sessionsBefore = repo.localEngine.listSessions(userId("Alex")).map { it.id }
        val rowsBefore = sessionRowIds(userId("Alex"))
        withEmbeddedServer { port ->
            // Frames stream reading the weight off; they stall (the socket stays open) while the
            // session is created, so the "off" the first checks passed on is stale where it applies.
            val streaming = AtomicBoolean(true)
            val sessionMade = AtomicBoolean(false)
            coroutineScope {
                val stream = launch {
                    while (streaming.get()) {
                        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES"}""")
                        delay(30)
                    }
                }
                try {
                    withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(20) }
                    delay(200)
                    assertFalse(repo.loadBlockedNow())
                    repo.afterWorkoutSessionCreatedForTest = {
                        repo.afterWorkoutSessionCreatedForTest = null
                        streaming.set(false)
                        delay(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
                        sessionMade.set(true)
                    }
                    clearCommands()
                    messages.clear()
                    val disablesBefore = disableRequests()
                    assertEquals(200, postQueue(port, tplId))
                    withTimeout(5_000) { while (!sessionMade.get()) delay(20) }
                    delay(300) // room for the start to apply, or a disable or a message, to go out
                    assertTrue(repo.localDaemon.connected.value, "the link dropped")
                    assertFalse(repo.loadBlockedNow(), "the weight reads on or an engage is unresolved")
                    assertEquals(emptyList<JsonObject>(), motorChanges())
                    assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
                    assertEquals(disablesBefore, disableRequests())
                    // Nor did the kiosk say anything: the phone was refused, not the lifter.
                    assertTrue(messages.none { it == WEIGHT_ON_NOT_CHANGED }, "$messages")
                } finally {
                    repo.afterWorkoutSessionCreatedForTest = null
                    streaming.set(false)
                    stream.cancel()
                }
            }
        }
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty(), "the phone's workout started")
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId, "the session switched")
        assertEquals(sessionsBefore, repo.localEngine.listSessions(userId("Alex")).map { it.id }, "the empty session stayed")
        // listSessions hides prepared rows, so check the table itself for the dropped session.
        withTimeout(5_000) { while (sessionRowIds(userId("Alex")).sorted() != rowsBefore.sorted()) delay(20) }
    }

    @Test
    fun `a workout a phone queues whose board link drops while its session is made stays queued and the kiosk says nothing`() = withRepo {
        startRepo()
        val tplId = armsTemplate()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val sessionsBefore = repo.localEngine.listSessions(userId("Alex")).map { it.id }
        val rowsBefore = sessionRowIds(userId("Alex"))
        withEmbeddedServer { port ->
            val linkLost = AtomicBoolean(false)
            val sessionMade = AtomicBoolean(false)
            coroutineScope {
                // Frames stream reading the weight off; the daemon reports its board link down while
                // the session is made, so the start is refused where it applies.
                val stream = launch {
                    while (true) {
                        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES","link_lost":${linkLost.get()}}""")
                        delay(30)
                    }
                }
                try {
                    withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(20) }
                    delay(200)
                    repo.afterWorkoutSessionCreatedForTest = {
                        repo.afterWorkoutSessionCreatedForTest = null
                        linkLost.set(true)
                        withTimeout(5_000) { while (!repo.telemetryFlow.value.linkLost) delay(10) }
                        sessionMade.set(true)
                    }
                    clearCommands()
                    messages.clear()
                    assertEquals(200, postQueue(port, tplId))
                    withTimeout(5_000) { while (!sessionMade.get()) delay(20) }
                    delay(300) // room for the start to apply, or a message, to go out
                    assertEquals(emptyList<JsonObject>(), motorChanges())
                    assertTrue(messages.none { it == WEIGHT_ON_NOT_CHANGED }, "$messages")
                    assertTrue(messages.none { it == LOAD_REFUSED_MOTOR_LINK }, "$messages")
                } finally {
                    repo.afterWorkoutSessionCreatedForTest = null
                    stream.cancel()
                }
            }
        }
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty(), "the phone's workout started")
        assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId, "the session switched")
        assertEquals(sessionsBefore, repo.localEngine.listSessions(userId("Alex")).map { it.id }, "the empty session stayed")
        withTimeout(5_000) { while (sessionRowIds(userId("Alex")).sorted() != rowsBefore.sorted()) delay(20) }
    }

    @Test
    fun `a phone's workout start whose weight is refused after its attachment went out doesn't cut the weight`() = withRepo {
        startRepo()
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            // Fresh frames read the weight off, then stop (still fresh when the start runs). No
            // frame thread runs while the start holds telemetryLock below.
            whileDaemonStreams(weightOn = false) {}
            clearCommands()
            val disablesBefore = disableRequests()
            // The weight comes on (a Smart Handle press) between the attachment and the weight.
            repo.beforeSetWeightForTest = {
                repo.beforeSetWeightForTest = null
                daemonReports(weightOn = true)
            }
            assertEquals(200, postQueue(port, tplId))
            withTimeout(5_000) { while ("ROPE" !in accessoriesSent()) delay(20) }
            delay(300) // room for a disable to go out
            repo.beforeSetWeightForTest = null
            assertTrue("disable_weight" !in commandTypes(), "the phone's start cut the weight: ${commandTypes()}")
            assertEquals(disablesBefore, disableRequests())
            assertTrue(commands("set_weight").isEmpty(), "the weight went out under load: ${commandTypes()}")
        }
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty(), "the phone's workout started")
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
    }

    @Test
    fun `a phone's workout refused while a pick waits out Weight On doesn't cancel the pick`() = withRepo {
        startRepo()
        val tplId = armsTemplate()
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }
        withEmbeddedServer { port ->
            // The first request is slow (connection setup): not inside the window below.
            withContext(Dispatchers.IO) {
                OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:$port/api/templates").build()).execute().close()
            }
            whileDaemonStreams(weightOn = false) {
                pendingEnable()
                // The pick turns the weight off and waits for a frame past the Weight On tap's window.
                repo.selectFreeExercise(pushdown)
                withTimeout(5_000) { while ("disable_weight" !in commandTypes()) delay(10) }
                assertEquals(200, postQueue(port, tplId))
                // Still inside the window as the phone's request was handled: it was refused there.
                assertTrue(repo.loadBlockedNow(), "the phone's request came too late to test anything")
                withTimeout(5_000) {
                    while (repo.uiStateFlow.value.activeExercise?.name != "Rope Pushdown" || "ROPE" !in accessoriesSent()) delay(20)
                }
            }
        }
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty(), "the phone's workout didn't start")
        assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
    }

    /** A phone finishes session [sessionId] through the embedded API: the response's status and body. */
    private suspend fun postComplete(port: Int, sessionId: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        OkHttpClient().newCall(
            Request.Builder()
                .url("http://127.0.0.1:$port/api/sessions/$sessionId/complete")
                .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        ).execute().use { it.code to it.body?.string().orEmpty() }
    }

    @Test
    fun `a phone can't finish the workout shown while the weight is on, and can once it is off`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        withEmbeddedServer { port ->
            daemonReports(weightOn = true)
            clearCommands()
            val (code, body) = postComplete(port, sessionId)
            assertEquals(409, code, body)
            assertTrue(REMOTE_FINISH_WEIGHT_ON in body, body)
            delay(300) // room for a disable or a change to go out
            assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the workout isn't finished")
            assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
            assertTrue(repo.localEngine.listSessions(userId("Alex")).first { it.id == sessionId }.completedAt == null)

            freshOffFrame()
            assertEquals(200, postComplete(port, sessionId).first)
            assertTrue(repo.localEngine.listSessions(userId("Alex")).first { it.id == sessionId }.completedAt != null)
        }
    }

    /** A phone creates a session through the embedded API ([body]: its JSON): the response's status and body. */
    private suspend fun postSession(port: Int, body: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        OkHttpClient().newCall(
            Request.Builder()
                .url("http://127.0.0.1:$port/api/sessions")
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        ).execute().use { it.code to it.body?.string().orEmpty() }
    }

    @Test
    fun `a phone can't start a workout or switch the lifter while the weight is on, and can once it is off`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            daemonReports(weightOn = true)
            for (body in listOf(
                """{"userId":"${userId("Alex")}","templateId":"$tplId"}""",
                """{"userId":"${userId("Bea")}"}""",
            )) {
                val (code, text) = postSession(port, body)
                assertEquals(409, code, text)
                assertTrue(REMOTE_START_WEIGHT_ON in text, text)
            }
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the session switched")
            assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId, "the lifter switched")
            assertEquals("Alex", repo.uiStateFlow.value.activeUser?.name)
            assertEquals(1, repo.localEngine.listSessions(userId("Alex")).size, "a session was created")
            assertTrue(repo.localEngine.listSessions(userId("Bea")).isEmpty(), "a session was created")

            freshOffFrame()
            assertEquals(201, postSession(port, """{"userId":"${userId("Alex")}","templateId":"$tplId"}""").first)
            assertTrue(repo.localEngine.getSessionState().activeSessionId != sessionId)
        }
    }

    @Test
    fun `a phone's workout start that the weight comes on under while its session is made is rolled back`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            // A fresh frame reads the weight off, so the first check passes (with no frame yet it
            // would refuse there, before the session is made).
            freshOffFrame()
            assertFalse(repo.loadBlockedNow())
            // The first check passed; the weight comes on while the session is created.
            var hookRan = false
            repo.afterWorkoutSessionCreatedForTest = {
                repo.afterWorkoutSessionCreatedForTest = null
                hookRan = true
                daemonReports(weightOn = true)
            }
            clearCommands()
            val (code, text) = postSession(port, """{"userId":"${userId("Alex")}","templateId":"$tplId"}""")
            assertEquals(409, code, text)
            assertTrue(hookRan, "refused before the session was made")
            assertTrue(REMOTE_START_WEIGHT_ON in text, text)
            delay(300) // room for a disable or a change to go out
            assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the session switched")
            assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
            assertEquals(listOf(sessionId), repo.localEngine.listSessions(userId("Alex")).map { it.id }, "the empty session stayed")
            // listSessions hides prepared rows, so check the table itself for the dropped session.
            assertEquals(listOf(sessionId), sessionRowIds(userId("Alex")), "the refused session's row stayed")
            assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        }
    }

    @Test
    fun `a phone's workout start refused once its session is made never shows that session or lifter`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            freshOffFrame()
            assertFalse(repo.loadBlockedNow())
            // Every state the engine publishes while the request runs (what the kiosk mirrors and
            // broadcasts to other clients).
            val published = java.util.concurrent.CopyOnWriteArrayList<Pair<String?, String>>()
            repo.localEngine.beforeSessionStatePublishForTest = {
                val st = repo.localEngine.getSessionState()
                published += st.activeSessionId to st.activeUserId
            }
            var hookRan = false
            repo.afterWorkoutSessionCreatedForTest = {
                repo.afterWorkoutSessionCreatedForTest = null
                hookRan = true
                daemonReports(weightOn = true)
            }
            try {
                val (code, text) = postSession(port, """{"userId":"${userId("Bea")}","templateId":"$tplId"}""")
                assertEquals(409, code, text)
                assertTrue(hookRan, "refused before the session was made")
            } finally {
                repo.localEngine.beforeSessionStatePublishForTest = null
                repo.afterWorkoutSessionCreatedForTest = null
            }
            assertTrue(
                published.all { (sid, uid) -> sid == sessionId && uid == userId("Alex") },
                "the refused session or lifter was published: $published"
            )
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the session switched")
            assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId, "the lifter switched")
            assertTrue(repo.localEngine.listSessions(userId("Bea")).isEmpty(), "the empty session stayed")
            // listSessions hides prepared rows, so check the table itself for the dropped session.
            assertEquals(emptyList<String>(), sessionRowIds(userId("Bea")), "the refused session's row stayed")
        }
    }

    @Test
    fun `a sync push while a refused phone start's session is checked never exports it or keeps it`() = withRepo {
        startRepo()
        startRoutine()
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            freshOffFrame()
            assertFalse(repo.loadBlockedNow())
            // A full sync cycle (push collected, then marked clean) lands after the session is
            // saved and before the second check, which the weight coming on then refuses.
            var pushedIds: List<String>? = null
            repo.afterWorkoutSessionCreatedForTest = {
                repo.afterWorkoutSessionCreatedForTest = null
                val push = repo.localEngine.db.collectSyncPushRequest()
                pushedIds = push.sessions.filter { it.userId == userId("Bea") }.map { it.id }
                repo.localEngine.db.markPushedClean(push)
                daemonReports(weightOn = true)
            }
            try {
                val (code, text) = postSession(port, """{"userId":"${userId("Bea")}","templateId":"$tplId"}""")
                assertEquals(409, code, text)
                assertTrue(REMOTE_START_WEIGHT_ON in text, text)
            } finally {
                repo.afterWorkoutSessionCreatedForTest = null
            }
            assertEquals(emptyList<String>(), pushedIds, "the prepared session was exported")
            assertTrue(repo.localEngine.listSessions(userId("Bea")).isEmpty(), "the empty session stayed")
            // listSessions hides prepared rows, so check the table itself for the dropped session.
            assertEquals(emptyList<String>(), sessionRowIds(userId("Bea")), "the refused session's row stayed")
        }
    }

    @Test
    fun `a phone start accepted after a sync push in its check window is still queued for sync`() = withRepo {
        startRepo()
        startRoutine()
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            freshOffFrame()
            assertFalse(repo.loadBlockedNow())
            var pushedIds: List<String>? = null
            repo.afterWorkoutSessionCreatedForTest = {
                repo.afterWorkoutSessionCreatedForTest = null
                val push = repo.localEngine.db.collectSyncPushRequest()
                pushedIds = push.sessions.filter { it.userId == userId("Bea") }.map { it.id }
                repo.localEngine.db.markPushedClean(push)
            }
            try {
                val (code, text) = postSession(port, """{"userId":"${userId("Bea")}","templateId":"$tplId"}""")
                assertEquals(201, code, text)
            } finally {
                repo.afterWorkoutSessionCreatedForTest = null
            }
            assertEquals(emptyList<String>(), pushedIds, "exported before it applied")
            val created = repo.localEngine.getSessionState().activeSessionId
            assertEquals(listOf(created), repo.localEngine.listSessions(userId("Bea")).map { it.id })
            assertTrue(
                repo.localEngine.db.collectSyncPushRequest().sessions.any { it.id == created },
                "the started session isn't queued for sync"
            )
        }
    }

    /** Ids of [userId]'s session rows, read straight from the table (no listSessions filter). */
    private suspend fun Harness.sessionRowIds(userId: String): List<String> = repo.localEngine.db.withDb { c ->
        c.prepare("SELECT id FROM workout_sessions WHERE user_id = ?").useStmt { s ->
            s.bindText(1, userId)
            buildList { while (s.step()) add(s.getText(0)) }
        }
    }

    /** How many set rows session [sessionId] holds, read straight from the table. */
    private suspend fun Harness.setRowCount(sessionId: String): Int = repo.localEngine.db.withDb { c ->
        c.prepare("SELECT COUNT(*) FROM set_logs WHERE session_id = ?").useStmt { s ->
            s.bindText(1, sessionId)
            s.step()
            s.getInt(0)
        }
    }

    /** The session ids in a JSON export of [userId]'s sessions. */
    private suspend fun Harness.exportedSessionIds(userId: String): List<String> =
        SwonalJson.parseToJsonElement(repo.localEngine.exportSessionsJson(userId)).jsonObject["sessions"]!!
            .let { it as kotlinx.serialization.json.JsonArray }
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }

    @Test
    fun `a phone start refused at its second check never shows its session in a JSON export`() = withRepo {
        startRepo()
        startRoutine()
        val tplId = armsTemplate()
        freshOffFrame()
        assertFalse(repo.loadBlockedNow())
        val bea = userId("Bea")
        val exportedBefore = exportedSessionIds(bea)
        var rowsInWindow: List<String>? = null
        var exportedInWindow: List<String>? = null
        var listedInWindow: List<String>? = null
        repo.afterWorkoutSessionCreatedForTest = {
            repo.afterWorkoutSessionCreatedForTest = null
            rowsInWindow = sessionRowIds(bea)
            exportedInWindow = exportedSessionIds(bea)
            listedInWindow = repo.localEngine.listSessions(bea).map { it.id }
            daemonReports(weightOn = true)
        }
        val start = try {
            repo.createSessionUnlessLoaded(bea, tplId)
        } finally {
            repo.afterWorkoutSessionCreatedForTest = null
        }
        assertTrue(start is SwonalRepository.RemoteStart.Refused, "the start wasn't refused: $start")
        assertEquals(1, rowsInWindow?.size, "no prepared session in the window: $rowsInWindow")
        assertEquals(exportedBefore, exportedInWindow, "the prepared session was exported")
        assertEquals(emptyList<String>(), listedInWindow, "the prepared session was listed")
        assertEquals(exportedBefore, exportedSessionIds(bea))
        assertEquals(emptyList<String>(), sessionRowIds(bea), "the refused session stayed")
    }

    @Test
    fun `a phone start admitted at its second check shows its session in a JSON export only once marked`() = withRepo {
        startRepo()
        startRoutine()
        val tplId = armsTemplate()
        freshOffFrame()
        assertFalse(repo.loadBlockedNow())
        val bea = userId("Bea")
        var rowsInWindow: List<String>? = null
        var exportedInWindow: List<String>? = null
        repo.afterWorkoutSessionCreatedForTest = {
            repo.afterWorkoutSessionCreatedForTest = null
            rowsInWindow = sessionRowIds(bea)
            exportedInWindow = exportedSessionIds(bea)
        }
        val start = try {
            repo.createSessionUnlessLoaded(bea, tplId)
        } finally {
            repo.afterWorkoutSessionCreatedForTest = null
        }
        assertTrue(start is SwonalRepository.RemoteStart.Created, "the start failed: $start")
        val created = (start as SwonalRepository.RemoteStart.Created).session.id
        assertEquals(listOf(created), rowsInWindow)
        assertEquals(emptyList<String>(), exportedInWindow, "exported before the start was admitted")
        assertEquals(listOf(created), exportedSessionIds(bea), "the admitted session isn't exported")
        assertEquals(listOf(created), repo.localEngine.listSessions(bea).map { it.id })
    }

    @Test
    fun `a phone's session for another lifter that a Weight On lands under while it is made is rolled back`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        withEmbeddedServer { port ->
            whileDaemonStreams(weightOn = false) {
                assertFalse(repo.loadBlockedNow())
                // A Weight On tap lands after the first check, while the session is created.
                repo.afterWorkoutSessionCreatedForTest = {
                    repo.afterWorkoutSessionCreatedForTest = null
                    // The tap must be an engage, not a "weight off" for unknown telemetry: wait for
                    // a fresh off frame first, as a slow runner can see a gap in the stream.
                    withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(10) }
                    repo.toggleWeight()
                }
                clearCommands()
                val (code, text) = postSession(port, """{"userId":"${userId("Bea")}"}""")
                assertEquals(409, code, text)
                assertTrue(REMOTE_START_WEIGHT_UNKNOWN in text, text)
                // The enable goes to the daemon over its socket and can land after the 409.
                withTimeout(5_000) { while ("enable_weight" !in commandTypes()) delay(20) }
                delay(300) // room for a disable or a change to go out
                assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
            }
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the session switched")
            assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId, "the lifter switched")
            assertEquals("Alex", repo.uiStateFlow.value.activeUser?.name)
            assertTrue(repo.localEngine.listSessions(userId("Bea")).isEmpty(), "the empty session stayed")
            // listSessions hides prepared rows, so check the table itself for the dropped session.
            assertEquals(emptyList<String>(), sessionRowIds(userId("Bea")), "the refused session's row stayed")
        }
    }

    /**
     * A phone's workout start, session for another lifter, and finish of the workout shown are all
     * refused (409), with nothing changed and no motor command sent: the weight state the kiosk has
     * can't be taken as off. No frame reads it on, so the 409 says the state is unknown rather than
     * telling the lifter to turn off a weight that reads off.
     */
    private suspend fun Harness.assertRemoteStartAndFinishRefused(port: Int, sessionId: String, tplId: String) {
        assertFalse(repo.loadBlockedNow(), "the weight reads on or an engage is unresolved: nothing to test")
        clearCommands()
        for (body in listOf(
            """{"userId":"${userId("Alex")}","templateId":"$tplId"}""",
            """{"userId":"${userId("Bea")}"}""",
        )) {
            val (code, text) = postSession(port, body)
            assertEquals(409, code, "$body: $text")
            assertTrue(REMOTE_START_WEIGHT_UNKNOWN in text, text)
        }
        val (code, text) = postComplete(port, sessionId)
        assertEquals(409, code, text)
        assertTrue(REMOTE_FINISH_WEIGHT_UNKNOWN in text, text)
        // The kiosk already reads the weight off, so the 409 names what to check instead of
        // "once it reads off", and never points at the WEIGHT OFF toggle (it would engage). Frames
        // may still be streaming (an engage settling, link_lost frames), so no message may claim
        // telemetry is missing; each says to wait a moment, since a settling engage resolves itself.
        for (msg in listOf(REMOTE_START_WEIGHT_UNKNOWN, REMOTE_FINISH_WEIGHT_UNKNOWN, WEIGHT_STATE_UNKNOWN_NO_PROMPT)) {
            assertTrue("motor connection" in msg && "fresh" in msg, msg)
            assertFalse("WEIGHT OFF" in msg || "turn it off" in msg.lowercase(), msg)
            assertFalse("no fresh" in msg.lowercase(), msg)
            assertTrue("wait a moment" in msg.lowercase(), msg)
        }
        delay(300) // room for a disable or a change to go out
        assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
        assertEquals(emptyList<JsonObject>(), motorChanges())
        assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the session switched")
        assertEquals(sessionId, repo.uiStateFlow.value.sessionState.activeSessionId)
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId, "the lifter switched")
        assertEquals("Alex", repo.uiStateFlow.value.activeUser?.name)
        assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        assertEquals(listOf(sessionId), repo.localEngine.listSessions(userId("Alex")).map { it.id }, "a session was created")
        assertTrue(repo.localEngine.listSessions(userId("Bea")).isEmpty(), "a session was created")
        assertTrue(repo.localEngine.listSessions(userId("Alex")).first { it.id == sessionId }.completedAt == null, "finished")
    }

    @Test
    fun `a phone can't start or finish a workout on a stalled stream's last 'off'`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            // Frames stream reading the weight off, then stop with the socket open (no engage
            // request pending): the last "off" is stale, and the weight may be on since.
            whileDaemonStreams(weightOn = false) {}
            delay(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
            assertTrue(repo.localDaemon.connected.value, "the link dropped")
            assertRemoteStartAndFinishRefused(port, sessionId, tplId)
        }
    }

    @Test
    fun `a phone can't start or finish a workout while the daemon reports its motor board link down`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            // Fresh frames read the weight off, but carry link_lost: they can't vouch for the motor.
            whileDaemonStreams(weightOn = false, linkLost = true) {
                withTimeout(5_000) { while (!repo.telemetryFlow.value.linkLost) delay(20) }
                assertRemoteStartAndFinishRefused(port, sessionId, tplId)
            }
            // The board link comes back: live "off" frames are taken as off again.
            whileDaemonStreams(weightOn = false) {
                withTimeout(5_000) { while (repo.telemetryFlow.value.linkLost) delay(20) }
                val (code, text) = postComplete(port, sessionId)
                assertEquals(200, code, text)
            }
        }
    }

    @Test
    fun `a stale link_lost frame doesn't refuse a phone's start once the daemon goes away`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        val tplId = armsTemplate()
        val bea = userId("Bea")
        // While fresh link_lost frames stream, the start is refused for the link alone.
        whileDaemonStreams(weightOn = false, linkLost = true) {
            withTimeout(5_000) { while (!repo.telemetryFlow.value.linkLost) delay(20) }
            assertFalse(repo.loadBlockedNow())
            assertEquals(
                SwonalRepository.RemoteStart.Refused(SwonalRepository.RemoteRefusal.WEIGHT_STATE_UNKNOWN),
                repo.createSessionUnlessLoaded(bea, tplId),
            )
        }
        assertTrue(repo.localEngine.listSessions(bea).isEmpty(), "the refused start left a session")
        // The daemon goes away on its last link_lost frame, which the kiosk still shows.
        dropLink()
        delay(700) // longer than the grace
        assertTrue(repo.telemetryFlow.value.linkLost, "the last frame no longer reads link_lost: nothing to test")
        val start = repo.createSessionUnlessLoaded(bea, tplId)
        assertTrue(start is SwonalRepository.RemoteStart.Created, "refused past the no-motor grace: $start")
    }

    @Test
    fun `a phone can't start or finish a workout before the first frame while a motor is expected`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            // The daemon is connected but has sent no frame: the weight shown is the startup default.
            assertTrue(repo.localDaemon.connected.value, "no motor is expected")
            assertFalse(repo.weightOffConfirmedForTest(), "a frame came in")
            assertRemoteStartAndFinishRefused(port, sessionId, tplId)
        }
    }

    @Test
    fun `a phone's workout start whose frames go stale while its session is made is rolled back`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val tplId = armsTemplate()
        withEmbeddedServer { port ->
            // Frames stream reading the weight off; they stall (the socket stays open) while the
            // session is created, so the "off" the first check passed on is stale where it commits.
            val streaming = AtomicBoolean(true)
            coroutineScope {
                val stream = launch {
                    while (streaming.get()) {
                        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES"}""")
                        delay(30)
                    }
                }
                try {
                    withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(20) }
                    delay(200)
                    assertFalse(repo.loadBlockedNow())
                    repo.afterWorkoutSessionCreatedForTest = {
                        repo.afterWorkoutSessionCreatedForTest = null
                        streaming.set(false)
                        delay(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
                    }
                    clearCommands()
                    val (code, text) = postSession(port, """{"userId":"${userId("Alex")}","templateId":"$tplId"}""")
                    assertEquals(409, code, text)
                    assertTrue(REMOTE_START_WEIGHT_UNKNOWN in text, text)
                    assertTrue(repo.localDaemon.connected.value, "the link dropped")
                    assertFalse(repo.loadBlockedNow(), "the weight reads on or an engage is unresolved")
                } finally {
                    streaming.set(false)
                    stream.cancel()
                }
            }
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the session switched")
            assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
            assertEquals(listOf(sessionId), repo.localEngine.listSessions(userId("Alex")).map { it.id }, "the empty session stayed")
            // listSessions hides prepared rows, so check the table itself for the dropped session.
            assertEquals(listOf(sessionId), sessionRowIds(userId("Alex")), "the refused session's row stayed")
            assertEquals("Mixed", repo.uiStateFlow.value.activeTemplateName)
        }
    }

    @Test
    fun `a phone's finish of the workout shown commits with its weight check, before the save`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        withEmbeddedServer { port ->
            whileDaemonStreams(weightOn = false) {
                // An unresolved Weight On: refused, and nothing changes. Fresh "off" frames are
                // streaming here, so the message must not claim telemetry is missing.
                pendingEnable()
                val (refusedCode, refusedBody) = postComplete(port, sessionId)
                assertEquals(409, refusedCode, refusedBody)
                assertTrue(REMOTE_FINISH_WEIGHT_UNKNOWN in refusedBody, refusedBody)
                assertFalse("no fresh" in refusedBody.lowercase(), refusedBody)
                assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId)
                assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
                withTimeout(5_000) { while (repo.loadBlockedNow()) delay(20) }
            }
            // Once its check passes, the session stops being the one shown before it is saved: a
            // Weight On landing during the save finds it already finished.
            var shownAtSave: Boolean? = null
            repo.localEngine.beforeSessionStatePublishForTest = {
                if (shownAtSave == null) shownAtSave = repo.isShownSession(sessionId)
            }
            try {
                val (code, body) = postComplete(port, sessionId)
                assertEquals(200, code, body)
            } finally {
                repo.localEngine.beforeSessionStatePublishForTest = null
            }
            assertEquals(false, shownAtSave, "the session was still shown when the engine first changed")
            assertTrue(repo.localEngine.listSessions(userId("Alex")).first { it.id == sessionId }.completedAt != null)
            assertTrue(repo.localEngine.getSessionState().activeSessionId != sessionId)
            assertTrue(repo.uiStateFlow.value.sessionState.activeSessionId != sessionId)
        }
    }

    @Test
    fun `a phone's finish of an unknown session changes nothing`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        withEmbeddedServer { port ->
            assertEquals(404, postComplete(port, "no-such-session").first)
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId)
            assertEquals(sessionId, repo.uiStateFlow.value.sessionState.activeSessionId)
        }
    }

    @Test
    fun `a phone's first free-lift set gets its session while the weight is on`() = withRepo {
        startRepo()
        withEmbeddedServer { port ->
            daemonReports(weightOn = true)
            val (code, text) = postSession(port, """{"userId":"${userId("Alex")}"}""")
            assertEquals(201, code, text)
            assertTrue(repo.localEngine.getSessionState().activeSessionId != null)
        }
    }

    @Test
    fun `a phone's free-lift session for the engine's lifter the kiosk doesn't show is refused while the weight is on`() = withRepo {
        startRepo()
        startRoutine()
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        // A server session_state names Bea: the kiosk shows her, its engine still has Alex.
        repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(
                repo.uiStateFlow.value.sessionState.copy(activeUserId = userId("Bea"))
            )
        )
        assertEquals("Bea", repo.uiStateFlow.value.activeUser?.name)
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        withEmbeddedServer { port ->
            daemonReports(weightOn = true)
            val (code, text) = postSession(port, """{"userId":"${userId("Alex")}"}""")
            assertEquals(409, code, text)
            assertTrue(REMOTE_START_WEIGHT_ON in text, text)
            assertEquals(sessionId, repo.localEngine.getSessionState().activeSessionId, "the session switched")
            assertEquals(listOf(sessionId), repo.localEngine.listSessions(userId("Alex")).map { it.id }, "a session was created")
            assertEquals("Bea", repo.uiStateFlow.value.activeUser?.name, "the lifter shown switched")

            // The lifter shown still gets her first Free Lift session under load.
            assertEquals(201, postSession(port, """{"userId":"${userId("Bea")}"}""").first)
            assertEquals("Bea", repo.uiStateFlow.value.activeUser?.name)
        }
    }

    // --- Exercise changes another client makes through the Swonal server (session_state) ---

    /** The server broadcasts its session state: the kiosk's own, naming exercise [exerciseName] and lifter [lifter]. */
    private fun Harness.serverStateSays(exerciseName: String, lifter: String = "Alex") {
        val ui = repo.uiStateFlow.value
        val state = ui.sessionState.copy(
            activeUserId = userId(lifter),
            activeExerciseId = ui.exercises.first { it.name == exerciseName }.id
        )
        repo.handleServerMessageForTest(WsInboundMessage.SessionStateUpdate(state))
    }

    /** Free Lift on [exerciseName], picked on the kiosk with the weight off; the commands so far are cleared. */
    private suspend fun Harness.showFreeLift(exerciseName: String) {
        daemonReports(weightOn = false)
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == exerciseName })
        assertEquals(exerciseName, repo.uiStateFlow.value.activeExercise?.name)
        delay(300) // the attachment owed to the motor since start has gone out too
        clearCommands()
    }

    /** A live frame reading the weight off through the daemon's socket: the kiosk has a fresh frame. */
    private suspend fun Harness.freshOffFrame() {
        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES"}""")
        withTimeout(5_000) { while (!repo.weightOffConfirmedForTest()) delay(10) }
    }

    /** Live frames reading the weight off come through the daemon's socket until [exerciseName] is shown. */
    private suspend fun Harness.liveFrameShows(exerciseName: String) {
        withTimeout(5_000) {
            while (repo.uiStateFlow.value.activeExercise?.name != exerciseName) {
                daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES"}""")
                delay(50)
            }
        }
    }

    @Test
    fun `an exercise another client picks while frames are stale is shown only on the next live off frame`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        // Frames stream reading the weight off, then stop with the socket open (a stalled stream,
        // no engage request pending): the last "off" is stale, and the weight may be on since.
        whileDaemonStreams(weightOn = false) {}
        delay(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
        assertTrue(repo.localDaemon.connected.value, "the link dropped")
        assertFalse(repo.loadBlockedNow(), "the weight reads on or an engage is unresolved")
        serverStateSays("Front Squat")
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "switched on a stale 'off'")
        assertEquals(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }.id, repo.heldServerExerciseForTest())

        liveFrameShows("Front Squat")
        assertNull(repo.heldServerExerciseForTest())
    }

    @Test
    fun `an exercise another client picks under load is shown only once the weight is off`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        daemonReports(weightOn = true)
        serverStateSays("Front Squat")
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "switched under load")
        assertEquals(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }.id, repo.heldServerExerciseForTest())
        // A rebroadcast of the same state changes nothing, and still nothing switches under load.
        serverStateSays("Front Squat")
        daemonReports(weightOn = true)
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name)
        assertEquals(emptyList<JsonObject>(), motorChanges())

        liveFrameShows("Front Squat")
        assertNull(repo.heldServerExerciseForTest())
    }

    // --- A server state naming another session ends the set shown ---

    /** The server broadcasts the kiosk's lifter, session [sessionId] and exercise [exerciseName]. */
    private fun Harness.serverSessionSays(sessionId: String?, exerciseName: String) {
        val ui = repo.uiStateFlow.value
        repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(
                ui.sessionState.copy(
                    activeSessionId = sessionId,
                    activeUserId = userId("Alex"),
                    activeExerciseId = ui.exercises.first { it.name == exerciseName }.id
                )
            )
        )
    }

    /** Free Lift on Bench Press in session S1 (as the server says), with 4 reps counted under load. */
    private suspend fun Harness.liftingInS1() {
        startRepo()
        showFreeLift("Bench Press")
        serverSessionSays("S1", "Bench Press")
        assertEquals("S1", repo.uiStateFlow.value.sessionState.activeSessionId)
        listOf(0, 1, 2, 3, 4).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        assertEquals(4, repo.setRepCountFlow.value)
    }

    @Test
    fun `another session the server makes active under load ends the set shown while its exercise is held`() = withRepo {
        liftingInS1()
        serverSessionSays("S2", "Front Squat")
        // The exercise is held under load; the session is taken at once.
        assertEquals(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }.id, repo.heldServerExerciseForTest())
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name)
        assertEquals("S2", repo.uiStateFlow.value.sessionState.activeSessionId)
        assertEquals(0, repo.setRepCountFlow.value, "S1's reps are still held for a log into S2")
    }

    @Test
    fun `a server state naming the session shown or none keeps the set shown`() = withRepo {
        liftingInS1()
        serverSessionSays("S1", "Front Squat") // held under load, same session
        assertEquals("S1", repo.uiStateFlow.value.sessionState.activeSessionId)
        assertEquals(4, repo.setRepCountFlow.value, "an echo of the session shown ended the set")
        serverSessionSays(null, "Front Squat") // a state that lags behind names no session
        assertEquals(4, repo.setRepCountFlow.value, "a state naming no session ended the set")
    }

    @Test
    fun `a server repeating its session after the kiosk's copy took the engine's keeps the set shown`() = withRepo {
        liftingInS1()
        // A refresh (as the session mirror does on any engine change) writes the local engine's
        // session, none here, over the server's S1 in the kiosk's copy.
        repo.refreshAppState()
        assertNull(repo.uiStateFlow.value.sessionState.activeSessionId)
        assertEquals(4, repo.setRepCountFlow.value)
        // The server sends S1 again (a reconnect, or another change on the server): nothing changed there.
        serverSessionSays("S1", "Bench Press")
        assertEquals(4, repo.setRepCountFlow.value, "an unchanged server session ended the set")
        // Another session the server makes active still ends it.
        serverSessionSays("S2", "Bench Press")
        assertEquals(0, repo.setRepCountFlow.value, "S1's reps are still held for a log into S2")
    }

    @Test
    fun `the first session the server names keeps the set shown`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        assertNull(repo.uiStateFlow.value.sessionState.activeSessionId)
        listOf(0, 1, 2, 3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        assertEquals(3, repo.setRepCountFlow.value)
        // A Free Lift session appearing on the server (a phone's first set) doesn't end the set.
        serverSessionSays("S1", "Bench Press")
        assertEquals(3, repo.setRepCountFlow.value, "the server's first session ended the set")
    }

    // --- A state refresh never writes its earlier reads over a newer session or selection ---

    @Test
    fun `a state refresh keeps an exercise picked while it read the app state`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        val ran = AtomicBoolean(false)
        repo.afterRefreshSnapshotForTest = {
            repo.afterRefreshSnapshotForTest = null
            repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" })
            assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
            ran.set(true)
        }
        repo.refreshAppState()
        assertTrue(ran.get(), "the pick did not land inside the refresh")
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name, "the refresh put the old pick back")
    }

    @Test
    fun `a state refresh keeps another client's exercise shown while it read the app state`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        val ran = AtomicBoolean(false)
        repo.afterRefreshSnapshotForTest = {
            repo.afterRefreshSnapshotForTest = null
            freshOffFrame()
            serverStateSays("Front Squat")
            assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
            ran.set(true)
        }
        repo.refreshAppState()
        assertTrue(ran.get(), "the server's change did not land inside the refresh")
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name, "the refresh put the old exercise back")
        // The server's next echo of the same state still agrees with the screen.
        serverStateSays("Front Squat")
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
    }

    @Test
    fun `a state refresh keeps a session made active while it read the app state`() = withRepo {
        startRepo()
        assertNull(repo.uiStateFlow.value.sessionState.activeSessionId)
        val ran = AtomicBoolean(false)
        repo.afterRefreshSnapshotForTest = {
            repo.afterRefreshSnapshotForTest = null
            // A Free Lift first set makes its session active in the engine; the mirror shows it.
            repo.localEngine.setActiveSession("S2", repo.uiStateFlow.value.activeExerciseId!!)
            withTimeout(5_000) { while (repo.uiStateFlow.value.sessionState.activeSessionId != "S2") delay(10) }
            ran.set(true)
        }
        repo.refreshAppState()
        assertTrue(ran.get(), "the session was not made active inside the refresh")
        assertEquals("S2", repo.uiStateFlow.value.sessionState.activeSessionId, "the refresh put back no active session")
    }

    @Test
    fun `an exercise another client picks while the board link is down is shown only once it is back`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        daemonReports(weightOn = false, linkLost = true)
        serverStateSays("Front Squat")
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "switched with the weight unknown")
        assertEquals(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }.id, repo.heldServerExerciseForTest())
        daemonReports(weightOn = false, linkLost = true)
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "applied on a link_lost frame")

        liveFrameShows("Front Squat")
        assertNull(repo.heldServerExerciseForTest())
    }

    @Test
    fun `a workout a phone queues while the board link is down stays queued and leaves a held pick alone`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        val tplId = armsTemplate()
        val sessionBefore = repo.localEngine.getSessionState().activeSessionId
        val sessionsBefore = repo.localEngine.listSessions(userId("Alex")).map { it.id }
        val squatId = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }.id
        withEmbeddedServer { port ->
            // Fresh frames read the weight off, but carry link_lost: they can't vouch for the motor.
            whileDaemonStreams(weightOn = false, linkLost = true) {
                withTimeout(5_000) { while (!repo.telemetryFlow.value.linkLost) delay(20) }
                assertFalse(repo.loadBlockedNow(), "the weight reads on or an engage is unresolved: this tests nothing")
                // Another client's pick waits for the board link.
                serverStateSays("Front Squat")
                assertEquals(squatId, repo.heldServerExerciseForTest())
                clearCommands()
                val disablesBefore = disableRequests()
                assertEquals(200, postQueue(port, tplId))
                delay(300) // room for a start, or a disable, to go out
                assertEquals(emptyList<JsonObject>(), motorChanges())
                assertTrue("disable_weight" !in commandTypes(), "the phone cut the weight: ${commandTypes()}")
                assertEquals(disablesBefore, disableRequests())
                // The refused start didn't supersede the held pick.
                assertEquals(squatId, repo.heldServerExerciseForTest(), "the phone's start dropped the held pick")
            }
            assertEquals("Arms", repo.uiStateFlow.value.sessionState.queuedWorkout?.templateName)
            assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty(), "the phone's workout started")
            assertEquals(sessionBefore, repo.localEngine.getSessionState().activeSessionId)
            assertEquals(sessionsBefore, repo.localEngine.listSessions(userId("Alex")).map { it.id }, "a session was created")
            // Nor did the kiosk say anything: the phone was refused, not the lifter.
            assertTrue(messages.isEmpty(), "$messages")
            // The board link comes back: the held pick is shown.
            liveFrameShows("Front Squat")
            assertNull(repo.heldServerExerciseForTest())
        }
    }

    @Test
    fun `an exercise held for a lost board link isn't held forever once the daemon goes away`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        showFreeLift("Bench Press")
        daemonReports(weightOn = false, linkLost = true)
        serverStateSays("Front Squat")
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "switched with the weight unknown")
        // The daemon goes away on its last link_lost frame: no live frame comes to show it.
        dropLink()
        delay(700) // longer than the grace
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name, "held past the no-motor grace")
        assertNull(repo.heldServerExerciseForTest())
        // With no motor expected, the stale link_lost frame holds no newer change either.
        serverStateSays("Rope Pushdown")
        assertEquals("Rope Pushdown", repo.uiStateFlow.value.activeExercise?.name)
        assertNull(repo.heldServerExerciseForTest())
    }

    @Test
    fun `an exercise held under load isn't held forever once the daemon goes away`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        showFreeLift("Bench Press")
        daemonReports(weightOn = true)
        serverStateSays("Front Squat")
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "switched under load")
        // The daemon goes away on its last "on" frame: that frame stays shown, and no live frame comes.
        dropLink()
        delay(700) // longer than the grace
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name, "held past the no-motor grace")
        assertNull(repo.heldServerExerciseForTest())
        // The last frame still reads the weight on for the kiosk's own changes and engaging.
        assertTrue(repo.isWeightCurrentlyEngaged())
        // With no motor expected, the stale "on" frame holds no newer change either.
        serverStateSays("Rope Pushdown")
        assertEquals("Rope Pushdown", repo.uiStateFlow.value.activeExercise?.name)
        assertNull(repo.heldServerExerciseForTest())
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    @Test
    fun `an exercise held under load is released once a grace renewed after the drop ends`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        showFreeLift("Bench Press")
        daemonReports(weightOn = true)
        serverStateSays("Front Squat")
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "switched under load")
        dropLink()
        // A link carried a command just after the drop, renewing the grace past the release's first
        // look (stamped every 100 ms here, for 600 ms): that look still finds a motor expected.
        repeat(6) {
            repo.noteMotorLinkSeenForTest()
            delay(100)
        }
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "shown inside the renewed grace")
        // Once the renewed grace has passed with no link back, it is shown: it looks again.
        withTimeoutOrNull(3_000) { while (repo.heldServerExerciseForTest() != null) delay(20) }
        assertNull(repo.heldServerExerciseForTest(), "held past the renewed no-motor grace")
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
        assertEquals(emptyList<JsonObject>(), motorChanges())
    }

    @Test
    fun `a flagged attachment pick the gate refuses declares nothing`() = withRepo {
        startRoutine()
        assertEquals("HANDLES", repo.localDaemon.accessoryDeclaration().second)
        // The board link is down (the weight reads off): the gate can't send a flagged pick now.
        daemonReports(weightOn = false, linkLost = true)
        assertFalse(repo.loadBlockedNow(), "the weight reads on or an engage is unresolved")
        clearCommands()
        assertEquals(MotorSend.REFUSED, repo.setAccessoryUnlessLoaded("ROPE"))
        // A later command on the same socket: once the daemon has it, every earlier one is in.
        assertTrue(repo.localDaemon.resetRepsDirect())
        withTimeout(5_000) { while ("reset_reps" !in commandTypes()) delay(10) }
        assertEquals(emptyList<String>(), attachmentCommands(), "a refused pick was declared and undeclared")
        assertEquals("HANDLES", repo.localDaemon.accessoryDeclaration().second)
    }

    @Test
    fun `a pick on the kiosk before the no-motor grace ends drops another client's held exercise`() = withRepo {
        repo.motorLinkGraceMs = 300L
        startRepo()
        showFreeLift("Bench Press")
        daemonReports(weightOn = true)
        serverStateSays("Front Squat")
        dropLink()
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }
        messagesFrom(1) { repo.selectFreeExercise(pushdown) } // the weight reads on: not changed
        delay(700) // longer than the grace
        assertNull(repo.heldServerExerciseForTest())
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "the older remote pick applied")
    }

    @Test
    fun `a pick on the kiosk after another client's held exercise wins`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        daemonReports(weightOn = true)
        serverStateSays("Front Squat")
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }
        messagesFrom(1) { repo.selectFreeExercise(pushdown) } // can't confirm the weight off: not changed
        daemonReports(weightOn = false)
        assertNull(repo.heldServerExerciseForTest())
        assertEquals("Bench Press", repo.uiStateFlow.value.activeExercise?.name, "the older remote pick applied")
    }

    @Test
    fun `a server rebroadcast of its own exercise doesn't undo the kiosk's pick`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        freshOffFrame()
        serverStateSays("Front Squat")
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name, "a real change applies with the weight off")
        val pushdown = repo.uiStateFlow.value.exercises.first { it.name == "Rope Pushdown" }
        repo.selectFreeExercise(pushdown)
        assertEquals("Rope Pushdown", repo.uiStateFlow.value.activeExercise?.name)

        // The kiosk's own lifter switch comes back from the server with the server's exercise unchanged.
        switchTo("Bea")
        serverStateSays("Front Squat", lifter = "Bea")
        assertEquals("Rope Pushdown", repo.uiStateFlow.value.activeExercise?.name, "an echo switched the exercise")
        // Another client's lifter change is a real change: its exercise applies with the weight off.
        freshOffFrame()
        serverStateSays("Front Squat", lifter = "Alex")
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
    }

    @Test
    fun `a server session_state while a logged set waits to advance doesn't hold the step`() = withRepo {
        startRoutine()
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            serverStateSays("Rope Pushdown")
        }
        repo.logCompletedSet(10)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        assertOnStep(1, "Front Squat")
    }

    // --- The embedded server's /ws (a Companion) ---

    /**
     * A Companion connected to the embedded server's /ws: its socket and every frame it received
     * (once the connect replay is in). The kiosk UI counts as alive, so closing it disables nothing.
     */
    private suspend fun Harness.companion(port: Int): Pair<WebSocket, MutableList<JsonObject>> {
        repo.markUiHeartbeat(true)
        val received = Collections.synchronizedList(mutableListOf<JsonObject>())
        val ws = OkHttpClient().newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port/ws").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    received += SwonalJson.parseToJsonElement(text).jsonObject
                }
            }
        )
        withTimeout(5_000) { while (received.ofType("telemetry").isEmpty()) delay(20) }
        return ws to received
    }

    private fun List<JsonObject>.ofType(type: String): List<JsonObject> =
        synchronized(this) { filter { it["type"]?.jsonPrimitive?.content == type } }

    /** The first error frame a Companion got (waits for it). */
    private suspend fun MutableList<JsonObject>.awaitError(): JsonObject =
        withTimeout(5_000) {
            while (ofType("error").isEmpty()) delay(20)
            ofType("error").first()
        }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

    /** Locks the kiosk (passcode required), as the startup lock check does. */
    private fun Harness.setLocked(locked: Boolean) {
        val field = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(repo) as MutableStateFlow<KioskUiState>).update { it.copy(authRequired = locked) }
    }

    @Test
    fun `a Companion weight refused under load gets an error naming the command, and nothing goes out`() = withRepo {
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            val disablesBefore = disableRequests()
            ws.send("""{"type":"set_weight","weight_lb":60}""")
            val err = received.awaitError()
            assertEquals("set_weight", err.str("command"))
            assertEquals(LOAD_REFUSED_ENGAGED, err.str("code"))
            delay(200)
            assertEquals(emptyList<JsonObject>(), motorChanges())
            assertTrue("disable_weight" !in commandTypes(), "a Companion cut the weight: ${commandTypes()}")
            assertEquals(disablesBefore, disableRequests())

            // Locked: refused too, and the code says why.
            received.clear()
            daemonReports(weightOn = false)
            setLocked(true)
            ws.send("""{"type":"set_weight","weight_lb":60}""")
            val locked = received.awaitError()
            assertEquals("set_weight", locked.str("command"))
            assertEquals(EmbeddedSwonalServer.REFUSED_LOCKED, locked.str("code"))
            setLocked(false)

            // Off and unlocked: it goes out flagged, with no error.
            received.clear()
            ws.send("""{"type":"set_weight","weight_lb":60}""")
            withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
            assertTrue(commands("set_weight").single().requiresDisengaged())
            delay(150)
            assertTrue(received.ofType("error").isEmpty(), "${received.ofType("error")}")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion attachment pick with require_disengaged is refused under load and never cuts the weight`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            val disablesBefore = disableRequests()
            ws.send("""{"type":"set_accessory","accessory":"ROPE","require_disengaged":true}""")
            val err = received.awaitError()
            assertEquals("set_accessory", err.str("command"))
            assertEquals(LOAD_REFUSED_ENGAGED, err.str("code"))
            delay(200)
            assertEquals(emptyList<String>(), attachmentCommands())
            assertTrue("disable_weight" !in commandTypes(), "a Companion cut the weight: ${commandTypes()}")
            assertEquals(disablesBefore, disableRequests())
            assertEquals("HANDLES", repo.localDaemon.accessoryDeclaration().second, "the refused pick was declared")

            // Weight off: the lifter's pick, as from the kiosk (declared, then sent), with no error.
            received.clear()
            daemonReports(weightOn = false)
            whileDaemonStreams(weightOn = false) {
                ws.send("""{"type":"set_accessory","accessory":"ROPE","require_disengaged":true}""")
                withTimeout(5_000) { while ("set:ROPE" !in attachmentCommands()) delay(20) }
            }
            assertEquals(listOf("expect:ROPE", "set:ROPE"), attachmentCommands())
            assertTrue("disable_weight" !in commandTypes(), "${commandTypes()}")
            delay(150)
            assertTrue(received.ofType("error").isEmpty(), "${received.ofType("error")}")

            // Locked, with the weight off: refused too, and the code says why. The refusal is decided
            // before the reply, so nothing for it can still be on its way.
            setLocked(true)
            ws.send("""{"type":"set_accessory","accessory":"BAR","require_disengaged":true}""")
            val locked = received.awaitError()
            assertEquals("set_accessory", locked.str("command"))
            assertEquals(EmbeddedSwonalServer.REFUSED_LOCKED, locked.str("code"))
            assertTrue(attachmentCommands().none { it.endsWith(":BAR") }, "${attachmentCommands()}")
            assertTrue(repo.localDaemon.accessoryDeclaration().second != "BAR", "the refused pick was declared")
            setLocked(false)
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion attachment pick with require_disengaged that can't go out now is refused, never held to go out unflagged`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = false)
            // No frame since: telemetry no longer confirms the weight off (as with stale frames or a
            // just-reopened link), though nothing reads it on.
            delay(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300)
            clearCommands()
            val disablesBefore = disableRequests()
            ws.send("""{"type":"set_accessory","accessory":"ROPE","require_disengaged":true}""")
            val err = received.awaitError()
            assertEquals("set_accessory", err.str("command"))
            assertEquals(LOAD_REFUSED_ENGAGED, err.str("code"))
            // Weight-off frames now: nothing goes out on its behalf (a held pick would, unflagged), and
            // what was declared before is declared again.
            whileDaemonStreams(weightOn = false) { delay(400) }
            assertTrue("set:ROPE" !in attachmentCommands(), "${attachmentCommands()}")
            assertTrue(attachmentCommands().lastOrNull { it.startsWith("expect:") } != "expect:ROPE", "${attachmentCommands()}")
            assertTrue("disable_weight" !in commandTypes(), "${commandTypes()}")
            assertEquals(disablesBefore, disableRequests())

            // Sent again while telemetry confirms the weight off: it goes out at once, flagged.
            received.clear()
            clearCommands()
            whileDaemonStreams(weightOn = false) {
                ws.send("""{"type":"set_accessory","accessory":"ROPE","require_disengaged":true}""")
                withTimeout(5_000) { while ("set:ROPE" !in attachmentCommands()) delay(20) }
            }
            assertTrue(commands("set_accessory").single().requiresDisengaged(), "${commands("set_accessory")}")
            assertTrue(received.ofType("error").isEmpty(), "${received.ofType("error")}")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a refused Companion attachment pick stays held from Weight On across a motor reconnect during the backoff`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, _) = companion(port)
            // The daemon refuses the pick and each flagged retry, so the backoff grows past a reconnect's length.
            refuseLoads.set(LOAD_REFUSED_ENGAGED)
            whileDaemonStreams(weightOn = false) {
                ws.send("""{"type":"set_accessory","accessory":"ROPE","require_disengaged":true}""")
                // Retries go out only once the last backoff is over, so a backoff running after the third
                // send means the kiosk has had that send's refusal. It is held in the same step it is found
                // running, so a slow reconnect can't outlast it on the real clock; if it ended first, the next
                // retry is refused too (refuseLoads is still set) and starts another to hold.
                withTimeout(10_000) {
                    while (motorLog().count { it == "set_accessory:ROPE!" } < 3 || !repo.holdLoadRefusalBackoffForTest()) {
                        delay(20)
                    }
                }
            }
            refuseLoads.set(null)
            // The motor drops and comes back while the backoff runs: the reconnect owes the same rope again.
            dropLink()
            restoreLink()
            clearCommands()
            messages.clear()
            whileDaemonStreams(weightOn = false) {
                assertTrue(repo.loadRefusalBackoffForTest(), "the backoff ended before the Weight On")
                repo.toggleWeight()
                delay(150)
                assertTrue("enable_weight" !in commandTypes(), "${commandTypes()}")
                assertTrue(motorLog().none { it == "set_accessory:ROPE" }, "sent unflagged: ${motorLog()}")
                assertTrue(messages.any { "rope for this step first" in it }, "$messages")
            }
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion weight while the board link is down gets no error and is owed until the link is back`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = false, linkLost = true)
            clearCommands()
            ws.send("""{"type":"set_weight","weight_lb":60}""")
            // The server handles one socket's frames in order: once the ping after it is answered,
            // the set_weight has been handled.
            ws.send("""{"type":"ping"}""")
            withTimeout(5_000) { while (received.ofType("pong").isEmpty()) delay(20) }
            assertTrue(received.ofType("error").isEmpty(), "${received.ofType("error")}")
            assertEquals(emptyList<JsonObject>(), commands("set_weight"))
            assertEquals(60.0, repo.owedWeightForTest())
            // The link is back with the weight off: the owed weight goes out, once, flagged.
            streamFrames(weightOn = false, forMs = 5_000) { motorChanges().isNotEmpty() }
            assertEquals(listOf("set_weight:60.0!"), motorLog())
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion attachment pick without the flag is refused under load and never cuts the weight`() = withRepo {
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            val disablesBefore = disableRequests()
            ws.send("""{"type":"set_accessory","accessory":"ROPE"}""")
            val err = received.awaitError()
            assertEquals("set_accessory", err.str("command"))
            assertEquals(LOAD_REFUSED_ENGAGED, err.str("code"))
            delay(200)
            assertEquals(emptyList<String>(), attachmentCommands())
            assertTrue("disable_weight" !in commandTypes(), "a Companion cut the weight: ${commandTypes()}")
            assertEquals(disablesBefore, disableRequests())
            ws.close(1000, null)
        }
    }

    // --- A Companion's step loads (step_load) ---

    /** The step_load_status [id] got with [state] (waits for it). */
    private suspend fun MutableList<JsonObject>.awaitStepLoad(id: String, state: String): JsonObject =
        withTimeout(5_000) {
            while (ofType("step_load_status").none { it.str("id") == id && it.str("state") == state }) delay(20)
            ofType("step_load_status").last { it.str("id") == id && it.str("state") == state }
        }

    private fun stepLoad(id: String, accessory: String, weightLb: Double, userId: String? = null): String =
        """{"type":"step_load","id":"$id","accessory":"$accessory","weight_lb":$weightLb""" +
            (userId?.let { ""","userId":"$it"""" } ?: "") + "}"

    @Test
    fun `the embedded server says it holds step loads`() = withRepo {
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            assertEquals(true, received.ofType("daemon_status").first()["stepLoads"]?.jsonPrimitive?.booleanOrNull)
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's step load with the weight off goes out flagged, attachment first, and is answered sent`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            whileDaemonStreams(weightOn = false) {
                clearCommands()
                ws.send(stepLoad("s1", "ROPE", 45.0))
                val status = received.awaitStepLoad("s1", "sent")
                assertNull(status["reason"])
                withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
            }
            assertEquals(listOf("set_accessory:ROPE!", "set_weight:45.0!"), motorLog().take(2))
            assertTrue("disable_weight" !in commandTypes(), "${commandTypes()}")
            assertTrue(received.ofType("step_load_status").none { it.str("state") != "sent" }, "${received.ofType("step_load_status")}")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's step load under load is owed, cuts nothing, and goes out once the weight is off`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            val disablesBefore = disableRequests()
            ws.send(stepLoad("s1", "ROPE", 45.0))
            val owed = received.awaitStepLoad("s1", "owed")
            assertEquals("ENGAGED", owed.str("reason"))
            delay(200)
            assertEquals(emptyList<JsonObject>(), motorChanges())
            assertTrue("disable_weight" !in commandTypes(), "a Companion cut the weight: ${commandTypes()}")
            assertEquals(disablesBefore, disableRequests())
            assertEquals(45.0, repo.owedWeightForTest())

            // Weight off: the attachment, then the weight, flagged, once.
            whileDaemonStreams(weightOn = false) {
                withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
                received.awaitStepLoad("s1", "sent")
                delay(300)
            }
            assertEquals(listOf("set_accessory:ROPE!", "set_weight:45.0!"), motorLog().filter { "ROPE" in it || "45.0" in it })
            assertNull(repo.owedWeightForTest())
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's step load takes over a launch restore still waiting, which never loads over it once sent`() = withRepo {
        startRepo()
        // Alex last did Front Squat in Free Lift, at 70 lb: what the launch restore would reopen.
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }.id
        repo.localEngine.saveExercisePref(ExercisePref(userId("Alex"), squat, 70.0))
        repo.refreshAppState()
        val shownBefore = shownExerciseId()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // The weight is on: the restore waits, and the Companion's step load is owed.
            whileDaemonStreams(weightOn = true) {
                clearCommands()
                ws.send(stepLoad("s1", "ROPE", 45.0, userId = userId("Alex")))
                received.awaitStepLoad("s1", "owed")
            }
            // Weight off: the step load goes out and is answered sent; the restore must not follow it.
            whileDaemonStreams(weightOn = false) {
                received.awaitStepLoad("s1", "sent")
                delay(800)
            }
            assertTrue(motorLog().none { it.startsWith("set_weight:70.0") }, "the restore loaded over it: ${motorLog()}")
            assertEquals(listOf("set_accessory:ROPE!", "set_weight:45.0!"), motorLog().filter { it.startsWith("set_") })
            assertEquals(shownBefore, shownExerciseId())
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's owed step attachment is declared at once, and undeclared if it is dropped`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            val before = repo.localDaemon.accessoryDeclaration()
            clearCommands()
            ws.send(stepLoad("s1", "BAR", 45.0, userId = userId("Alex")))
            received.awaitStepLoad("s1", "owed")
            // The daemon holds a button engage until BAR lands, though nothing was sent.
            withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
            assertEquals(listOf<String?>("BAR"), declarations())
            assertEquals(emptyList<String>(), accessoriesSent())

            // The lifter switches: the step load is dropped, and so is its declaration.
            switchTo("Bea")
            daemonReports(weightOn = true)
            received.awaitStepLoad("s1", "dropped")
            withTimeout(5_000) { while (declarations().last() == "BAR") delay(20) }
            assertEquals(false, declarations().last() == "BAR", "${attachmentCommands()} (before: $before)")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load owed with no lifter never goes out for the lifter who comes next`() =
        withRepo(seed = seedJson.replace(Regex("""(?s)"users": \[.*?\],"""), "\"users\": [],")) {
        startRepo()
        // A new install: no lifter on the kiosk yet.
        assertEquals("", repo.uiStateFlow.value.sessionState.activeUserId)
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            // The Companion has no lifter to name.
            ws.send(stepLoad("s1", "BAR", 45.0))
            received.awaitStepLoad("s1", "owed")

            // A lifter is added and becomes the kiosk's lifter (no switch: the kiosk falls back to them).
            val cal = repo.localEngine.createUser("Cal").id
            repo.refreshAppState()
            withTimeout(5_000) { while (repo.uiStateFlow.value.sessionState.activeUserId != cal) delay(20) }

            whileDaemonStreams(weightOn = false) {
                assertEquals("USER_CHANGED", received.awaitStepLoad("s1", "dropped").str("reason"))
                delay(500)
            }
            assertTrue("BAR" !in accessoriesSent(), "${motorLog()}")
            assertTrue(motorLog().none { it.startsWith("set_weight:45.0") }, "${motorLog()}")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a dropped Companion step attachment leaves a declaration the kiosk has since made for it`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // Reps counted on the bench step, weight off: the Companion's squat step load is owed.
            listOf(0, 1, 2, 3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            daemonReports(weightOn = false)
            clearCommands()
            ws.send(stepLoad("s1", "BAR", 45.0, userId = userId("Alex")))
            received.awaitStepLoad("s1", "owed")
            withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
            assertEquals(listOf<String?>("BAR"), declarations())

            // The lifter moves on at the kiosk to the same squat step: it sends BAR itself, and its own
            // weight replaces the Companion's.
            repo.resetReps()
            repo.stepRoutine(1)
            assertOnStep(1, "Front Squat")
            withTimeout(5_000) { while ("BAR" !in accessoriesSent()) delay(20) }

            // The next frame drops the Companion's step load; BAR is the kiosk's own declaration now.
            daemonReports(weightOn = false, accessory = "BAR")
            delay(300)
            assertEquals("BAR", declarations().last(), "${declarations()}")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion step attachment whose delivery found no link is still undeclared when it is dropped`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            ws.send(stepLoad("s1", "BAR", 45.0, userId = userId("Alex")))
            received.awaitStepLoad("s1", "owed")
            withTimeout(5_000) { while (declarations().isEmpty()) delay(20) }
            assertEquals(listOf<String?>("BAR"), declarations())

            // Weight off, but the delivery finds no link: BAR stays owed.
            val tries = AtomicInteger()
            repo.companionPickFindsNoLinkForTest = { it == "BAR" && tries.incrementAndGet() > 0 }
            try {
                whileDaemonStreams(weightOn = false) {
                    withTimeout(5_000) { while (tries.get() == 0) delay(20) }
                }
                assertEquals(emptyList<String>(), accessoriesSent())
                // A newer step load drops it: the declaration from before it is put back.
                whileDaemonStreams(weightOn = true) {
                    ws.send("""{"type":"step_load","id":"s2","accessory":"HANDLES"}""")
                    received.awaitStepLoad("s1", "superseded")
                }
            } finally {
                repo.companionPickFindsNoLinkForTest = null
            }
            withTimeoutOrNull(5_000) { while (declarations().last() != "HANDLES") delay(20) }
            assertEquals("HANDLES", declarations().last(), "${attachmentCommands()}")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's owed step load waits while reps are counted and while the kiosk is locked`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            listOf(0, 1, 2, 3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            assertEquals(3, repo.setRepCountFlow.value)
            clearCommands()
            ws.send(stepLoad("s1", "ROPE", 45.0))
            received.awaitStepLoad("s1", "owed")

            // Off, with the set's reps still counted: that set was lifted at the weight the motor kept.
            whileDaemonStreams(weightOn = false) { delay(500) }
            assertEquals(3, repo.setRepCountFlow.value)
            assertEquals(emptyList<JsonObject>(), motorChanges())

            // The kiosk is locked, then the reps are reset: still nothing. Locked first, so a weight-off frame still
            // in flight from the stream above can't deliver it in between. (resetReps does nothing while locked.)
            setLocked(true)
            SwonalRepository::class.java.getDeclaredMethod("resetSetReps").apply { isAccessible = true }.invoke(repo)
            assertEquals(0, repo.setRepCountFlow.value)
            whileDaemonStreams(weightOn = false) { delay(500) }
            assertEquals(emptyList<JsonObject>(), motorChanges())

            setLocked(false)
            whileDaemonStreams(weightOn = false) {
                withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
            }
            assertEquals(listOf("set_accessory:ROPE!", "set_weight:45.0!"), motorLog().take(2))
            received.awaitStepLoad("s1", "sent")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's step load with the weight off waits while the set shown has reps not logged`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            listOf(0, 1, 2, 3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            whileDaemonStreams(weightOn = false) { delay(300) }
            assertEquals(3, repo.setRepCountFlow.value)
            val targetBefore = repo.telemetryFlow.value.targetWeightLb
            clearCommands()
            ws.send(stepLoad("s1", "ROPE", 45.0))
            // The set was lifted at the motor's load and is logged at the target shown: nothing changes it yet.
            assertEquals("SET_UNLOGGED", received.awaitStepLoad("s1", "owed").str("reason"))
            whileDaemonStreams(weightOn = false) { delay(300) }
            assertEquals(emptyList<JsonObject>(), motorChanges())
            assertEquals(targetBefore, repo.telemetryFlow.value.targetWeightLb)

            // Logged (reps reset): it goes out.
            repo.resetReps()
            whileDaemonStreams(weightOn = false) {
                withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
            }
            assertEquals(listOf("set_accessory:ROPE!", "set_weight:45.0!"), motorLog().take(2))
            received.awaitStepLoad("s1", "sent")
            ws.close(1000, null)
        }
    }

    @Test
    fun `an engage while a Companion's step attachment is owed is held until that attachment goes out flagged`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // Under load: the Companion's bar step is owed and declared.
            daemonReports(weightOn = true)
            clearCommands()
            ws.send(stepLoad("s1", "BAR", 45.0, userId = userId("Alex")))
            assertEquals("ENGAGED", received.awaitStepLoad("s1", "owed").str("reason"))

            // Weight off, but no frame's delivery finds a link yet. Weight On (not a button, which the declaration
            // would hold) must neither start the set on the old attachment nor send the bar without the flag.
            repo.companionPickFindsNoLinkForTest = { it == "BAR" }
            val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
            val collector = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
            }
            try {
                whileDaemonStreams(weightOn = false) {
                    delay(200)
                    repo.toggleWeight()
                    delay(500)
                }
            } finally {
                repo.companionPickFindsNoLinkForTest = null
            }
            assertTrue("enable_weight" !in motorLog(), "${motorLog()}")
            assertTrue(motorLog().none { it == "set_accessory:BAR" }, "${motorLog()}")
            assertTrue(messages.any { "bar for this step first" in it }, "$messages")

            // A weight-off frame sends the bar flagged; the next tap then starts the set on it.
            whileDaemonStreams(weightOn = false) {
                withTimeout(5_000) { while (motorLog().none { it.startsWith("set_accessory:BAR") }) delay(20) }
                delay(400)
                repo.toggleWeight()
                withTimeout(5_000) { while ("enable_weight" !in motorLog()) delay(20) }
            }
            collector.cancel()
            val log = motorLog()
            val enableAt = log.indexOf("enable_weight")
            assertTrue(log.indexOf("set_accessory:BAR!") in 0 until enableAt, "$log")
            assertTrue(log.none { it == "set_accessory:BAR" }, "$log")
            ws.close(1000, null)
        }
    }

    @Test
    fun `an engage with reps counted on the set shown continues it, leaving a Companion's step load owed`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // Reps counted on the bench's handles, weight off: the Companion's bar step is owed and declared.
            listOf(0, 1, 2, 3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            whileDaemonStreams(weightOn = false) { delay(300) }
            clearCommands()
            ws.send(stepLoad("s1", "BAR", 45.0, userId = userId("Alex")))
            assertEquals("SET_UNLOGGED", received.awaitStepLoad("s1", "owed").str("reason"))

            // Weight On continues the set lifted on the handles: neither part of the bar step goes ahead of it.
            whileDaemonStreams(weightOn = false) {
                repo.toggleWeight()
                withTimeout(5_000) { while ("enable_weight" !in motorLog()) delay(20) }
            }
            assertEquals(emptyList<JsonObject>(), motorChanges(), "${motorLog()}")
            assertEquals(45.0, repo.owedWeightForTest())
            assertTrue(received.ofType("step_load_status").none { it.str("id") == "s1" && it.str("state") == "sent" })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's step attachment the motor has still replaces one the kiosk owes for its own step`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // The kiosk's own step change to the bar is refused under load: BAR is owed, the motor stays on HANDLES.
            refuseLoads.set(LOAD_REFUSED_ENGAGED)
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "BAR") delay(20) }
            refuseLoads.set(null)
            daemonReports(weightOn = true)

            // A Companion on a HANDLES step asks for HANDLES, which the motor reports: it is newer than the owed BAR.
            clearCommands()
            ws.send(stepLoad("s1", "HANDLES", 45.0))
            received.awaitStepLoad("s1", "owed")
            whileDaemonStreams(weightOn = false) {
                withTimeout(10_000) { while (commands("set_weight").isEmpty()) delay(20) }
                delay(500)
            }
            received.awaitStepLoad("s1", "sent")
            assertTrue(accessoriesSent().none { it == "BAR" }, "the older BAR went out over the step's HANDLES: ${motorLog()}")
            assertEquals("set_weight:45.0!", motorLog().last { it.startsWith("set_weight") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a kiosk change to a Companion's owed step attachment that isn't shown keeps what that step puts back`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // Under load: the Companion's bar step is owed and declared over the handles.
            daemonReports(weightOn = true)
            ws.send(stepLoad("s1", "BAR", 45.0, userId = userId("Alex")))
            received.awaitStepLoad("s1", "owed")
            assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
            // Weight off, but no frame's delivery finds a link for the bar: it stays owed.
            repo.companionPickFindsNoLinkForTest = { it == "BAR" }
            try {
                daemonReports(weightOn = false)
                // The kiosk's Next to the bar step declares the bar again, then finds the weight on: not shown.
                weightOnAtNextAttachmentSend()
                assertEquals(listOf(WEIGHT_ON_NOT_CHANGED), messagesFrom(1) { repo.stepRoutine(1) })
                assertOnStep(0, "Bench Press")
                assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
            } finally {
                repo.companionPickFindsNoLinkForTest = null
                repo.beforeSetAccessoryForTest = null
            }

            // A newer step load with no attachment: the bar never went out, so the handles are declared again.
            ws.send("""{"type":"step_load","id":"s2","weight_lb":50}""")
            received.awaitStepLoad("s1", "superseded")
            assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's step attachment the motor already has is declared, though not sent`() = withRepo {
        startRepo()
        startRoutine()
        assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // Another client moved the motor to the bar; the kiosk's declaration still names the handles.
            delay(1_600)
            whileDaemonStreams(weightOn = false, accessory = "BAR") {
                delay(300)
                assertEquals(true to "HANDLES", repo.localDaemon.accessoryDeclaration())
                clearCommands()
                ws.send("""{"type":"step_load","id":"s1","accessory":"BAR"}""")
                received.awaitStepLoad("s1", "sent")
                delay(200)
            }
            assertEquals(emptyList<String>(), accessoriesSent(), "${motorLog()}")
            assertEquals(true to "BAR", repo.localDaemon.accessoryDeclaration())
            assertEquals(listOf<String?>("BAR"), declarations())
            ws.close(1000, null)
        }
    }

    @Test
    fun `attachment-only step loads never take over or drop a weight the kiosk owes`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // The kiosk's own step change is refused under load: its weight (30 lb) is owed.
            refuseLoads.set(LOAD_REFUSED_ENGAGED)
            repo.stepRoutine(1)
            awaitOwedWeight(30.0)
            refuseLoads.set(null)
            daemonReports(weightOn = true)

            // A Companion picks two exercises with no suggested weight: attachment-only step loads.
            ws.send("""{"type":"step_load","id":"a1","accessory":"ROPE"}""")
            received.awaitStepLoad("a1", "owed")
            ws.send("""{"type":"step_load","id":"a2","accessory":"HANDLES"}""")
            received.awaitStepLoad("a1", "superseded")
            received.awaitStepLoad("a2", "owed")
            assertEquals(30.0, repo.owedWeightForTest(), "a step load with no weight dropped the kiosk's owed weight")

            clearCommands()
            whileDaemonStreams(weightOn = false, accessory = "BAR") {
                withTimeout(10_000) { while (commands("set_weight").isEmpty()) delay(20) }
                delay(300)
            }
            assertEquals(listOf("set_weight:30.0!"), motorLog().filter { it.startsWith("set_weight") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load repeating a weight the daemon just refused stays owed, not taken as on the motor`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // A handle press engaged the weight just before the step's weight ran: the daemon refuses it. The kiosk
            // shows 60 lb (it shows a weight as it sends it) though the motor kept its load.
            // Live frames read the weight off; then none arrives until the end, so nothing replaces what is shown.
            whileDaemonStreams(weightOn = false) { delay(100) }
            refuseLoads.set(LOAD_REFUSED_ENGAGED)
            clearCommands()
            ws.send(stepLoad("s1", "HANDLES", 60.0))
            awaitOwedWeight(60.0)
            refuseLoads.set(null)
            assertEquals(60.0, repo.telemetryFlow.value.targetWeightLb)

            // The Companion asks for the same step again before the weight is reloaded.
            ws.send(stepLoad("s2", "HANDLES", 60.0))
            received.awaitStepLoad("s2", "owed")
            assertEquals(60.0, repo.owedWeightForTest(), "the refused weight was taken as the motor's and dropped")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load for the load frames still show while another send is landing goes out again`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // The daemon's frames keep reading 30 lb: built before it applies the 60 lb sent below.
            coroutineScope {
                val stream = launch {
                    while (true) {
                        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES","target_weight_lb":30.0}""")
                        delay(30)
                    }
                }
                try {
                    withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
                    delay(200)
                    clearCommands()
                    ws.send(stepLoad("s1", "HANDLES", 60.0))
                    received.awaitStepLoad("s1", "sent")
                    withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 30.0) delay(20) }
                    delay(100)
                    // The Companion's newest step asks for 30 lb: the 60 lb may still land after it, so it goes out.
                    ws.send(stepLoad("s2", "HANDLES", 30.0))
                    received.awaitStepLoad("s2", "sent")
                } finally {
                    stream.cancel()
                }
            }
            // "sent" is told once the command is queued: the daemon's socket records it on its own thread.
            withTimeout(5_000) { while (commands("set_weight").size < 2) delay(20) }
            assertEquals(listOf("set_weight:60.0!", "set_weight:30.0!"), motorLog().filter { it.startsWith("set_weight") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load for the load just sent behind another load still landing goes out again`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // The daemon's frames keep reading 30 lb: built before it applies the 60 lb, then the 30 lb, sent below.
            coroutineScope {
                val stream = launch {
                    while (true) {
                        daemonSends("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES","target_weight_lb":30.0}""")
                        delay(30)
                    }
                }
                try {
                    withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
                    delay(200)
                    clearCommands()
                    ws.send(stepLoad("s1", "HANDLES", 60.0))
                    received.awaitStepLoad("s1", "sent")
                    ws.send(stepLoad("s2", "HANDLES", 30.0))
                    received.awaitStepLoad("s2", "sent")
                    withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 30.0) delay(20) }
                    // The same 30 lb again: the 60 lb may still go in and the queued 30 lb be refused (an engage in
                    // between), so it is not taken as the motor's. It goes out again, and a refusal of it stays owed.
                    ws.send(stepLoad("s3", "HANDLES", 30.0))
                    received.awaitStepLoad("s3", "sent")
                } finally {
                    stream.cancel()
                }
            }
            withTimeout(5_000) { while (commands("set_weight").size < 3) delay(20) }
            assertEquals(
                listOf("set_weight:60.0!", "set_weight:30.0!", "set_weight:30.0!"),
                motorLog().filter { it.startsWith("set_weight") }
            )
            ws.close(1000, null)
        }
    }

    @Test
    fun `a load sent twice behind another load stays owed when the daemon takes the other and refuses both`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // The daemon's frames keep reading 30 lb, weight off: built before it applies anything sent below.
            val frame = AtomicReference("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES","target_weight_lb":30.0}""")
            val streaming = AtomicBoolean(true)
            coroutineScope {
                val stream = launch {
                    while (true) {
                        if (streaming.get()) daemonSends(frame.get())
                        delay(30)
                    }
                }
                try {
                    withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
                    delay(200)
                    clearCommands()
                    ws.send(stepLoad("s1", "HANDLES", 60.0))
                    received.awaitStepLoad("s1", "sent")
                    ws.send(stepLoad("s2", "HANDLES", 30.0))
                    received.awaitStepLoad("s2", "sent")
                    withTimeout(5_000) { while (repo.telemetryFlow.value.targetWeightLb != 30.0) delay(20) }
                    // No frame from the moment s3's set_weight goes out until the refusals are in: the next one
                    // comes from after the weight came on. A 30 lb frame a second after that send would show it
                    // landed (retiring it, so nothing is owed), however long its reply takes to come back.
                    repo.afterWeightSentForTest = {
                        repo.afterWeightSentForTest = null
                        streaming.set(false)
                    }
                    ws.send(stepLoad("s3", "HANDLES", 30.0))
                    received.awaitStepLoad("s3", "sent")
                    assertFalse(streaming.get(), "s3's set_weight did not stop the frames")
                    withTimeout(5_000) { while (commands("set_weight").size < 3) delay(20) }
                    // The daemon took the 60 lb, then the weight came on and it refused both 30 lb sends. A refusal
                    // names no send, and its last frame still reads 30 lb: that frame predates the 60 lb.
                    repeat(2) {
                        daemonSends("""{"type":"error","code":"$LOAD_REFUSED_ENGAGED","command":"set_weight","message":"Refused: weight is engaged"}""")
                    }
                    awaitOwedWeight(30.0)
                    delay(200)
                    assertEquals(30.0, repo.owedWeightForTest(), "the second refusal dropped the owed weight")
                    // The motor reports 60 lb with the weight off: the 30 lb goes out again, flagged, after the backoff.
                    frame.set("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES","target_weight_lb":60.0}""")
                    streaming.set(true)
                    withTimeout(10_000) { while (commands("set_weight").size < 4) delay(20) }
                    delay(300)
                } finally {
                    stream.cancel()
                }
            }
            assertEquals(
                listOf("set_weight:60.0!", "set_weight:30.0!", "set_weight:30.0!", "set_weight:30.0!"),
                motorLog().filter { it.startsWith("set_weight") }
            )
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load repeating a weight owed behind another load still landing keeps it owed`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // The daemon's frames keep reading 30 lb, weight off: built before it applies the 60 lb sent below.
            val frame = AtomicReference("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES","target_weight_lb":30.0}""")
            coroutineScope {
                val stream = launch {
                    while (true) {
                        daemonSends(frame.get())
                        delay(30)
                    }
                }
                try {
                    withTimeout(5_000) { while (!repo.localDaemon.hasReconciledCurrentConnection()) delay(20) }
                    delay(200)
                    clearCommands()
                    ws.send(stepLoad("s1", "HANDLES", 60.0))
                    received.awaitStepLoad("s1", "sent")
                    // The daemon took the 60 lb, then the weight came on: it refuses the 30 lb, which is owed.
                    refuseLoads.set(LOAD_REFUSED_ENGAGED)
                    ws.send(stepLoad("s2", "HANDLES", 30.0))
                    awaitOwedWeight(30.0)
                    // The same 30 lb again: stale frames and what is shown read 30 lb, but the motor may be on 60 lb.
                    ws.send(stepLoad("s3", "HANDLES", 30.0))
                    withTimeout(5_000) {
                        while (received.ofType("step_load_status").none { it.str("id") == "s3" }) delay(20)
                    }
                    delay(200)
                    assertEquals(30.0, repo.owedWeightForTest(), "the step load took the stale 30 lb as the motor's")
                    refuseLoads.set(null)
                    clearCommands()
                    // The motor reports 60 lb with the weight off: the 30 lb goes out, flagged, after the backoff.
                    frame.set("""{"type":"telemetry","weight_enabled":false,"accessory":"HANDLES","target_weight_lb":60.0}""")
                    withTimeout(10_000) { while (commands("set_weight").isEmpty()) delay(20) }
                    delay(300)
                } finally {
                    stream.cancel()
                }
            }
            assertEquals(listOf("set_weight:30.0!"), motorLog().filter { it.startsWith("set_weight") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a weight-only step load after the daemon's frames stall is owed until a live frame reads the weight off`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // The socket stays open, but no frame has come for longer than telemetry counts as fresh: its "off" is stale.
            whileDaemonStreams(weightOn = false) { delay(100) }
            delay(1_300)
            clearCommands()
            ws.send("""{"type":"step_load","id":"s1","weight_lb":60}""")
            received.awaitStepLoad("s1", "owed")
            delay(200)
            assertEquals(emptyList<JsonObject>(), motorChanges(), "sent on a stale frame: ${motorLog()}")
            assertEquals(60.0, repo.owedWeightForTest())

            // A live frame reads the weight off: it goes out, flagged, once.
            whileDaemonStreams(weightOn = false) {
                withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
                received.awaitStepLoad("s1", "sent")
                delay(200)
            }
            assertEquals(listOf("set_weight:60.0!"), motorLog())
            ws.close(1000, null)
        }
    }

    @Test
    fun `a newer step load or the lifter's own weight supersedes an owed step load`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            ws.send(stepLoad("s1", "ROPE", 45.0))
            received.awaitStepLoad("s1", "owed")
            ws.send(stepLoad("s2", "BAR", 50.0))
            received.awaitStepLoad("s1", "superseded")
            received.awaitStepLoad("s2", "owed")
            assertEquals(50.0, repo.owedWeightForTest())

            // The lifter's own +/- on the kiosk is newer than the step's load: none of it goes out.
            repo.setWeight(35.0)
            daemonReports(weightOn = true)
            received.awaitStepLoad("s2", "superseded")
            whileDaemonStreams(weightOn = false) { delay(500) }
            val stale = motorLog().filter { "ROPE" in it || "BAR" in it || "45.0" in it || "50.0" in it }
            assertEquals(emptyList<String>(), stale)
            ws.close(1000, null)
        }
    }

    @Test
    fun `a newer step load refused with no motor drops the owed one before it`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            ws.send(stepLoad("s1", "ROPE", 45.0))
            received.awaitStepLoad("s1", "owed")
            dropLink()
            ws.send(stepLoad("s2", "BAR", 50.0))
            assertEquals("NO_MOTOR", received.awaitStepLoad("s2", "refused").str("reason"))
            received.awaitStepLoad("s1", "superseded")
            assertNull(repo.owedWeightForTest())

            // The link is back with the weight off: the older step's load never goes out.
            restoreLink()
            whileDaemonStreams(weightOn = false) { delay(500) }
            val stale = motorLog().filter { "ROPE" in it || "BAR" in it || "45.0" in it || "50.0" in it }
            assertEquals(emptyList<String>(), stale)
            ws.close(1000, null)
        }
    }

    @Test
    fun `a newer step load refused as invalid drops the owed one before it`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            ws.send(stepLoad("s1", "ROPE", 45.0))
            received.awaitStepLoad("s1", "owed")
            ws.send(stepLoad("s2", "NOT_AN_ATTACHMENT", 50.0))
            assertEquals("INVALID", received.awaitStepLoad("s2", "refused").str("reason"))
            received.awaitStepLoad("s1", "superseded")
            assertNull(repo.owedWeightForTest())
            whileDaemonStreams(weightOn = false) { delay(500) }
            assertEquals(emptyList<String>(), motorLog().filter { "ROPE" in it || "45.0" in it })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a lifter switch drops an owed step load, and one for another lifter is dropped at once`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            ws.send(stepLoad("s0", "ROPE", 45.0, userId = userId("Bea")))
            assertEquals("USER_CHANGED", received.awaitStepLoad("s0", "dropped").str("reason"))

            daemonReports(weightOn = true)
            clearCommands()
            ws.send(stepLoad("s1", "ROPE", 45.0, userId = userId("Alex")))
            received.awaitStepLoad("s1", "owed")
            switchTo("Bea")
            daemonReports(weightOn = true)
            assertEquals("USER_CHANGED", received.awaitStepLoad("s1", "dropped").str("reason"))
            whileDaemonStreams(weightOn = false) { delay(500) }
            assertEquals(emptyList<String>(), motorLog().filter { "ROPE" in it || "45.0" in it })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step attachment the daemon refuses after it went out is answered owed until it is resent`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            whileDaemonStreams(weightOn = false) {
                // The weight came on before the daemon ran the flagged set_accessory: it refuses it.
                refuseLoads.set(LOAD_REFUSED_ENGAGED)
                clearCommands()
                ws.send("""{"type":"step_load","id":"s1","accessory":"ROPE"}""")
                received.awaitStepLoad("s1", "owed")
                refuseLoads.set(null)
            }
            whileDaemonStreams(weightOn = false, accessory = "ROPE") {
                withTimeout(10_000) {
                    while (received.ofType("step_load_status").last { it.str("id") == "s1" }.str("state") != "sent") delay(20)
                }
            }
            assertEquals(
                listOf("sent", "owed", "sent"),
                received.ofType("step_load_status").filter { it.str("id") == "s1" }.map { it.str("state") }
            )
            // "sent" is told once the retry is queued: the daemon's socket records it on its own thread.
            withTimeout(5_000) { while (motorLog().count { "ROPE" in it } < 2) delay(20) }
            assertEquals(listOf("set_accessory:ROPE!", "set_accessory:ROPE!"), motorLog().filter { "ROPE" in it }.take(2))
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Weight On refused for an owed step attachment leaves it owed until a weight-off frame sends it flagged`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            whileDaemonStreams(weightOn = false) {
                // A refusal starts the backoff: the next step's bar is owed.
                refuseLoads.set(LOAD_REFUSED_ENGAGED)
                ws.send("""{"type":"step_load","id":"s0","accessory":"ROPE"}""")
                received.awaitStepLoad("s0", "owed")
                refuseLoads.set(null)
                ws.send("""{"type":"step_load","id":"s1","accessory":"BAR"}""")
                received.awaitStepLoad("s1", "owed")
                clearCommands()
                // Weight On is refused while the bar is owed: nothing goes out, and the bar is still owed.
                repo.toggleWeight()
                delay(150)
                assertTrue("enable_weight" !in motorLog(), "${motorLog()}")
                assertTrue("BAR" !in accessoriesSent(), "${motorLog()}")
                assertEquals("owed", received.ofType("step_load_status").last { it.str("id") == "s1" }.str("state"))
                // Once the backoff is over, a weight-off frame sends it, flagged, while the motor still reports
                // the old attachment.
                withTimeout(5_000) { while ("set_accessory:BAR!" !in motorLog()) delay(20) }
                // The bar went out on the same daemon socket after any engage the Weight On queued, so the
                // daemon has recorded such an engage by now.
                assertTrue("enable_weight" !in motorLog(), "${motorLog()}")
            }
            whileDaemonStreams(weightOn = false, accessory = "BAR") {
                received.awaitStepLoad("s1", "sent")
            }
            assertTrue("set_accessory:BAR!" in motorLog(), "${motorLog()}")
            assertTrue(motorLog().none { it == "set_accessory:BAR" }, "${motorLog()}")
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Weight On after the daemon refused a Companion's step attachment never sends it unflagged`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, _) = companion(port)
            val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
            val collector = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
            }
            try {
                whileDaemonStreams(weightOn = false) {
                    // The step's rope went out flagged, but the weight came on before the daemon ran it: refused,
                    // and owed again. Telemetry still reads the weight off, on the old attachment.
                    refuseLoads.set(LOAD_REFUSED_ENGAGED)
                    clearCommands()
                    ws.send("""{"type":"step_load","id":"s1","accessory":"ROPE"}""")
                    withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "ROPE") delay(20) }
                    refuseLoads.set(null)
                    // Weight On during the refusal's backoff: refused, the rope not handed to the engage.
                    repo.toggleWeight()
                    delay(150)
                    assertTrue("enable_weight" !in motorLog(), "${motorLog()}")
                    assertTrue(motorLog().none { it == "set_accessory:ROPE" }, "${motorLog()}")
                    assertTrue(messages.any { "rope for this step first" in it }, "$messages")
                    // After the backoff a weight-off frame sends it again, flagged.
                    withTimeout(5_000) { while (motorLog().count { it == "set_accessory:ROPE!" } < 2) delay(20) }
                    // That retry went out on the same daemon socket after any engage the Weight On queued, so the
                    // daemon has recorded such an engage by now.
                    assertTrue("enable_weight" !in motorLog(), "${motorLog()}")
                }
            } finally {
                collector.cancel()
            }
            assertTrue(motorLog().none { it == "set_accessory:ROPE" }, "${motorLog()}")
            ws.close(1000, null)
        }
    }

    @Test
    fun `an app's Weight On racing the kiosk's after a refused Companion step attachment never sends it unflagged`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            // companion() marks the kiosk UI alive, so the server passes an app's engage on to the repository.
            val (ws, received) = companion(port)
            val (app, appReceived) = companion(port)
            val messages = java.util.concurrent.CopyOnWriteArrayList<String>()
            val collector = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
            }
            try {
                whileDaemonStreams(weightOn = false) {
                    refuseLoads.set(LOAD_REFUSED_ENGAGED)
                    clearCommands()
                    ws.send("""{"type":"step_load","id":"s1","accessory":"ROPE"}""")
                    withTimeout(5_000) { while (repo.pendingAttachmentResendForTest() != "ROPE") delay(20) }
                    refuseLoads.set(null)
                    // During the refusal's backoff: an app's engage (both commands) and the kiosk's tap at once.
                    app.send("""{"type":"enable_weight"}""")
                    ws.send("""{"type":"toggle_weight"}""")
                    repo.toggleWeight()
                    // Each socket's frames are handled in order: a pong means its engage was handled.
                    app.send("""{"type":"ping"}""")
                    ws.send("""{"type":"ping"}""")
                    withTimeout(5_000) {
                        while (received.ofType("pong").isEmpty() || appReceived.ofType("pong").isEmpty()) delay(20)
                    }
                    delay(150)
                    assertTrue("enable_weight" !in motorLog(), "${motorLog()}")
                    assertTrue(motorLog().none { it == "set_accessory:ROPE" }, "${motorLog()}")
                    assertTrue(messages.any { "rope for this step first" in it }, "$messages")
                    // After the backoff a weight-off frame sends it again, flagged.
                    withTimeout(5_000) { while (motorLog().count { it == "set_accessory:ROPE!" } < 2) delay(20) }
                    // That retry went out on the same daemon socket after any engage the Weight On queued, so the
                    // daemon has recorded such an engage by now.
                    assertTrue("enable_weight" !in motorLog(), "${motorLog()}")
                }
            } finally {
                collector.cancel()
            }
            assertTrue(motorLog().none { it.startsWith("set_accessory:") && !it.endsWith("!") }, "${motorLog()}")
            app.close(1000, null)
            ws.close(1000, null)
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(90)
    fun `a client flooding step loads without reading its replies is cut off, and other clients still get telemetry`() = withRepo {
        startRepo()
        withEmbeddedServer { port ->
            whileDaemonStreams(weightOn = false) {
                val flooder = java.net.Socket()
                // A small window, so the server's sends to it block soon.
                flooder.receiveBufferSize = 4096
                flooder.connect(java.net.InetSocketAddress("127.0.0.1", port), 5_000)
                val out = flooder.getOutputStream()
                val key = java.util.Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
                out.write(
                    ("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n\r\n").toByteArray()
                )
                out.flush()
                // A masked text frame; with no id, each is refused through the same bounded reply queue.
                val payload = """{"type":"step_load"}""".toByteArray()
                val mask = byteArrayOf(1, 2, 3, 4)
                val frame = byteArrayOf(0x81.toByte(), (0x80 or payload.size).toByte()) + mask +
                    ByteArray(payload.size) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
                // Never reads a byte back. Stops once the server has closed the connection.
                val cutOff = withContext(Dispatchers.IO) {
                    // The loop never suspends, so it checks its own deadline (the @Timeout covers a blocked write).
                    val deadline = System.nanoTime() + 30_000_000_000L
                    var failure: java.io.IOException? = null
                    while (failure == null && System.nanoTime() < deadline) {
                        try {
                            repeat(100) { out.write(frame) }
                            out.flush()
                        } catch (e: java.io.IOException) {
                            failure = e
                        }
                    }
                    failure
                }
                assertTrue(cutOff != null, "the server never ended a client that stopped reading its replies")
                // Its reply writer, blocked on the full socket, has finished too, with the flooder still open.
                withTimeout(5_000) { while (embeddedServer!!.activeReplyWritersForTest > 0) delay(20) }
                // Its blocked sends no longer hold up the server: with the flooder still open on this side (never
                // read, never closed), another client connects, is answered, and gets the daemon's live telemetry.
                val (other, received) = companion(port)
                other.send("""{"type":"ping"}""")
                withTimeout(5_000) { while (received.ofType("pong").isEmpty()) delay(20) }
                val live = received.ofType("telemetry").size
                withTimeout(5_000) { while (received.ofType("telemetry").size < live + 3) delay(20) }
                other.close(1000, null)
                runCatching { flooder.close() }
            }
        }
    }

    @Test
    fun `a step attachment owed between the Weight On check and its admission holds the engage`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            whileDaemonStreams(weightOn = false) {
                // A refused weight starts the backoff; nothing the kiosk holds would stop an engage.
                refuseLoads.set(LOAD_REFUSED_ENGAGED)
                ws.send(stepLoad("s0", "HANDLES", 30.0))
                received.awaitStepLoad("s0", "owed")
                refuseLoads.set(null)
                clearCommands()
                // Right after the tap's check, a Companion's bar step comes in: owed during the backoff.
                val answers = java.util.concurrent.CopyOnWriteArrayList<StepLoadStatus>()
                repo.afterEngageAdmissionCheckForTest = {
                    repo.afterEngageAdmissionCheckForTest = null
                    repo.applyRemoteStepLoad("s1", "BAR", null, null, null, null) { answers += it }
                }
                repo.toggleWeight()
                assertEquals(StepLoadStatus.OWED, answers.first().state, "$answers")
                delay(150)
                assertTrue("enable_weight" !in motorLog(), "the set started on the old attachment: ${motorLog()}")
                assertTrue(motorLog().none { it == "set_accessory:BAR" }, "${motorLog()}")
                withTimeout(5_000) { while ("set_accessory:BAR!" !in motorLog()) delay(20) }
                // The bar went out on the same daemon socket after any engage the Weight On queued, so the
                // daemon has recorded such an engage by now.
                assertTrue("enable_weight" !in motorLog(), "${motorLog()}")
            }
            ws.close(1000, null)
        }
    }

    @Test
    fun `a lifter switch drops an owed step attachment even with no frame before switching back`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            daemonReports(weightOn = true)
            clearCommands()
            ws.send("""{"type":"step_load","id":"s1","accessory":"ROPE","userId":"${userId("Alex")}"}""")
            received.awaitStepLoad("s1", "owed")
            // Bea's whole turn passes with no telemetry, then Alex is back.
            switchTo("Bea")
            switchTo("Alex")
            assertEquals("USER_CHANGED", received.awaitStepLoad("s1", "dropped").str("reason"))
            whileDaemonStreams(weightOn = false) { delay(500) }
            assertTrue("ROPE" !in accessoriesSent(), "${motorLog()}")
            assertTrue(received.ofType("step_load_status").none { it.str("id") == "s1" && it.str("state") == "sent" })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load with a bad id, attachment or weight is refused as invalid`() = withRepo {
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            ws.send("""{"type":"step_load","accessory":"ROPE"}""")
            ws.send("""{"type":"step_load","id":"a","accessory":"TRAPEZE"}""")
            ws.send("""{"type":"step_load","id":"b","weight_lb":9999}""")
            ws.send("""{"type":"step_load","id":"c"}""")
            withTimeout(5_000) { while (received.ofType("step_load_status").size < 4) delay(20) }
            val statuses = received.ofType("step_load_status")
            assertEquals(listOf("refused"), statuses.map { it.str("state") }.distinct())
            assertEquals(listOf("INVALID"), statuses.map { it.str("reason") }.distinct())
            assertTrue(statuses.first()["id"] is JsonNull, "${statuses.first()}")
            assertEquals(listOf("a", "b", "c"), statuses.drop(1).map { it.str("id") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load refused as invalid never echoes its oversized id or attachment`() = withRepo {
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            val big = "X".repeat(10_000)
            ws.send("""{"type":"step_load","id":"$big","accessory":"ROPE"}""")
            ws.send("""{"type":"step_load","id":"a","accessory":"$big"}""")
            ws.send("""{"type":"step_load","id":"b","accessory":["$big"]}""")
            withTimeout(5_000) { while (received.ofType("step_load_status").size < 3) delay(20) }
            val statuses = received.ofType("step_load_status")
            assertEquals(listOf("INVALID"), statuses.map { it.str("reason") }.distinct())
            assertTrue(statuses.all { it.str("message")!!.length < 256 }, "${statuses.map { it.str("message")?.length }}")
            assertTrue(statuses.first()["id"] is JsonNull, "${statuses.first()["id"].toString().take(64)}")
            assertEquals(listOf("a", "b"), statuses.drop(1).map { it.str("id") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load with a malformed lifter, profile or modifier is refused as invalid, not taken as the current one`() = withRepo {
        startRepo()
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            whileDaemonStreams(weightOn = false) {
                clearCommands()
                ws.send("""{"type":"step_load","id":"u","weight_lb":40,"userId":42}""")
                ws.send("""{"type":"step_load","id":"p","weight_lb":40,"profile":{"mode":"eccentric"}}""")
                ws.send("""{"type":"step_load","id":"m","weight_lb":40,"modifier_pct":"abc"}""")
                ws.send("""{"type":"step_load","id":"f","weight_lb":40,"modifier_pct":50.5}""")
                withTimeout(5_000) { while (received.ofType("step_load_status").size < 4) delay(20) }
                delay(200)
                val statuses = received.ofType("step_load_status")
                assertEquals(listOf("u", "p", "m", "f"), statuses.map { it.str("id") })
                assertEquals(listOf("refused"), statuses.map { it.str("state") }.distinct())
                assertEquals(listOf("INVALID"), statuses.map { it.str("reason") }.distinct())
                assertEquals(emptyList<JsonObject>(), motorChanges())

                // Left out (or null), they are the current ones, as before.
                ws.send("""{"type":"step_load","id":"ok","weight_lb":40,"userId":null,"profile":null,"modifier_pct":null}""")
                received.awaitStepLoad("ok", "sent")
            }
            // "sent" is told once the command is queued: the daemon's socket records it on its own thread.
            withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
            assertEquals(listOf("set_weight:40.0!"), motorLog().filter { it.startsWith("set_weight") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a step load past the daemon's weight range is capped to it, and its attachment still goes out`() = withRepo {
        // The daemon caps resistance at 60 lb; the Companion's step asks for 150.
        healthJson.set("""{"minimum_resistance_lb":5,"maximum_resistance_lb":60}""")
        startRepo()
        withTimeout(5_000) { while (repo.uiStateFlow.value.weightLimits.maxLb != 60.0) delay(20) }
        startRoutine()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            whileDaemonStreams(weightOn = false) {
                clearCommands()
                ws.send(stepLoad("s1", "BAR", 150.0))
                received.awaitStepLoad("s1", "sent")
                withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
            }
            assertEquals(listOf("set_accessory:BAR!", "set_weight:60.0!"), motorLog().take(2))
            ws.close(1000, null)
        }
    }

    @Test
    fun `a Companion's telemetry says when the motor board link is lost`() = withRepo {
        startRepo()
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            assertEquals(false, received.ofType("telemetry").first()["link_lost"]?.jsonPrimitive?.booleanOrNull)
            daemonSends("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":30.0,"accessory":"HANDLES","link_lost":true}""")
            withTimeout(5_000) {
                while (received.ofType("telemetry").none { it["link_lost"]?.jsonPrimitive?.booleanOrNull == true }) delay(20)
            }
            ws.close(1000, null)
            // A Companion that connects now gets it in the connect replay too.
            withTimeout(5_000) { while (!repo.telemetryFlow.value.linkLost) delay(20) }
            val (late, lateReceived) = companion(port)
            assertEquals(true, lateReceived.ofType("telemetry").first()["link_lost"]?.jsonPrimitive?.booleanOrNull)
            late.close(1000, null)
        }
    }

    @Test
    fun `the kiosk's set_logged names who lifted, not the session owner`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        daemonReports(weightOn = false)
        withEmbeddedServer { port ->
            val (ws, received) = companion(port)
            // Alex lifts and logs; Work-In rotates to Bea, who lifts in Alex's session and logs.
            repo.logCompletedSet(8)
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
            repo.logCompletedSet(6)
            withTimeout(5_000) { while (received.ofType("set_logged").size < 2) delay(20) }
            val logs = received.ofType("set_logged").map { it["setLog"]!!.jsonObject }
            assertEquals(listOf(sessionId, sessionId), logs.map { it.str("sessionId") })
            assertEquals(listOf(userId("Alex"), userId("Bea")), logs.map { it.str("userId") })
            ws.close(1000, null)
        }
    }

    @Test
    fun `a phone's set saved while the lifter steps away and back leaves the revisited step's reps alone`() = withRepo {
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        daemonReports(weightOn = false)
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            // While the phone's set saves: Next, then Prev, back to the step it logged, and a new lift there.
            // Each step change resets the reps after it shows (the kiosk's count, then the board's
            // `reset_reps`), so wait for its reset to reach the daemon: the WebSocket keeps order, so
            // nothing from the change is still on its way when the lift starts.
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
            withTimeout(5_000) { while ("reset_reps" !in commandTypes()) delay(20) }
            clearCommands()
            daemonReports(weightOn = false, accessory = "BAR")
            repo.stepRoutine(-1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 0) delay(20) }
            withTimeout(5_000) { while ("reset_reps" !in commandTypes()) delay(20) }
            (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
            clearCommands()
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        delay(300) // room for a reset to go out
        assertEquals(1, setsLogged(), "the phone's set is still saved")
        assertOnStep(0, "Bench Press")
        assertEquals(3, repo.setRepCountFlow.value, "the revisited step's reps are the lifter's new set")
        assertTrue("reset_reps" !in commandTypes(), "${commandTypes()}")
    }

    @Test
    fun `a phone's set for a session that becomes shown only while it saves leaves the live set alone`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionA = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        daemonReports(weightOn = false, accessory = "BAR")
        (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
        val committedBefore = repo.committedSetCountForTest()
        val setsBefore = setsLogged()
        clearCommands()
        // The engine-to-UI session mirror is held, so the UI keeps showing session A while another
        // session becomes the engine's active one (as a phone's ungated start does).
        val armed = AtomicBoolean(true)
        val release = CountDownLatch(1)
        repo.sessionMirrorForTest = { apply ->
            if (armed.get()) release.await(5, TimeUnit.SECONDS)
            apply()
        }
        try {
            val sessionB = repo.localEngine.createSession(userId("Alex")).id
            assertEquals(sessionA, repo.uiStateFlow.value.sessionState.activeSessionId)
            val result = repo.logRemoteSet(sessionB, bench, userId("Alex"), setNumber = 1) { lifterId ->
                // While the phone's set saves, the UI catches up to session B: the same lifter,
                // step and exercise, but the live reps were counted under session A.
                armed.set(false)
                release.countDown()
                withTimeout(5_000) { while (repo.uiStateFlow.value.sessionState.activeSessionId != sessionB) delay(20) }
                repo.localEngine.logSet(sessionB, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
            }
            assertTrue(result.isSuccess, "$result")
            assertEquals(setsBefore + 1, setsLogged(), "the phone's set is still saved")
            delay(300) // room for a reset to go out
            assertTrue("reset_reps" !in commandTypes(), "${commandTypes()}")
            assertEquals(3, repo.setRepCountFlow.value, "the live set's reps are kept")
            assertEquals(committedBefore, repo.committedSetCountForTest(), "the live set was not counted as logged")
            assertOnStep(0, "Bench Press")
            // The step is not held as logged: the live set can still be logged.
            val again = repo.logRemoteSet(sessionB, bench, userId("Alex"), setNumber = 1) { lifterId ->
                repo.localEngine.logSet(sessionB, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 3, remote = true)
            }
            assertTrue(again.isSuccess, "the step must not be held as logged: $again")
        } finally {
            repo.sessionMirrorForTest = null
        }
    }

    @Test
    fun `a phone's set saved while the lifter switches away and back leaves that lifter's new set alone`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        repo.setAutoCompleteTimerSec(60)
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        daemonReports(weightOn = false)
        val committedBefore = repo.committedSetCountForTest()
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            // While the phone's set saves: the lifter taps Bea, then back to Alex, on the same step
            // (no step or exercise change), and starts a new set there whose weight-off frame
            // starts its Auto-Complete countdown.
            repo.switchUser(userId("Bea"))
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
            repo.switchUser(userId("Alex"))
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Alex")) delay(20) }
            daemonReports(weightOn = false, accessory = "BAR")
            listOf(0 to true, 1 to true, 2 to true, 3 to true, 0 to false).forEach { (reps, on) ->
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
            }
            withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
            withTimeout(5_000) { while (repo.uiStateFlow.value.autoCompleteCountdown == null) delay(20) }
            clearCommands()
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        delay(300) // room for a reset to go out
        assertEquals(1, setsLogged(), "the phone's set is still saved")
        assertOnStep(0, "Bench Press")
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        assertEquals(3, repo.setRepCountFlow.value, "the reps are the lifter's new set")
        assertTrue(repo.uiStateFlow.value.autoCompleteCountdown != null, "the new set's countdown must keep running")
        assertTrue("reset_reps" !in commandTypes(), "${commandTypes()}")
        assertEquals(committedBefore, repo.committedSetCountForTest(), "the new set was not counted as logged")
        assertNull(result.getOrThrow().partnerRotation)
        // The step is not held as logged: the lifter's new set can still be logged.
        val again = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 3, remote = true)
        }
        assertTrue(again.isSuccess, "the step must not be held as logged: $again")
    }

    @Test
    fun `a phone's Free Lift set saved while the lifter picks that exercise leaves the new set's reps alone`() = withRepo {
        startRepo()
        val sessionId = repo.localEngine.createSession(userId("Alex"), null).id
        repo.refreshAppState()
        showFreeLift("Bench Press")
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }
        // The phone logs Front Squat while the kiosk shows Bench Press.
        val result = repo.logRemoteSet(sessionId, squat.id, userId("Alex"), setNumber = 1) { lifterId ->
            // While it saves, the lifter picks Front Squat on the kiosk (its reset reaches the
            // daemon first) and starts a set there.
            repo.selectFreeExercise(squat)
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeExercise?.name != "Front Squat") delay(20) }
            withTimeout(5_000) { while ("reset_reps" !in commandTypes()) delay(20) }
            (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
            clearCommands()
            repo.localEngine.logSet(sessionId, lifterId, squat.id, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        delay(300) // room for a reset to go out
        assertEquals(1, setsLogged(), "the phone's set is still saved")
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
        assertEquals(3, repo.setRepCountFlow.value, "the picked exercise's reps are the lifter's new set")
        assertTrue("reset_reps" !in commandTypes(), "${commandTypes()}")
    }

    @Test
    fun `a phone's Free Lift set of the exercise shown uses up its reps`() = withRepo {
        startRepo()
        val sessionId = repo.localEngine.createSession(userId("Alex"), null).id
        repo.refreshAppState()
        showFreeLift("Front Squat")
        (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
        val squat = shownExerciseId()
        val result = repo.logRemoteSet(sessionId, squat, userId("Alex"), setNumber = 1) { lifterId ->
            repo.localEngine.logSet(sessionId, lifterId, squat, setNumber = 1, weightLb = 30.0, repsCompleted = 3, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        assertEquals(1, setsLogged())
        assertEquals(0, repo.setRepCountFlow.value, "the logged set's reps are used up")
        withTimeout(5_000) { while ("reset_reps" !in commandTypes()) delay(20) }
    }

    @Test
    fun `a step change right after a phone's set is found shown keeps the next step's reps and countdown`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        repo.setAutoCompleteTimerSec(60)
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        daemonReports(weightOn = false)
        // Once the log has found its set still shown: Next (the weight is off), then a set on the
        // new step, whose weight-off frame starts its Auto-Complete countdown.
        repo.afterRemoteLogResetForTest = {
            repo.afterRemoteLogResetForTest = null
            val resetsBeforeNext = resetsSent()
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
            withTimeout(5_000) { while (resetsSent() <= resetsBeforeNext) delay(20) }
            daemonReports(weightOn = false, accessory = "BAR")
            listOf(0 to true, 1 to true, 2 to true, 3 to true, 0 to false).forEach { (reps, on) ->
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
            }
            withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
            withTimeout(5_000) { while (repo.uiStateFlow.value.autoCompleteCountdown == null) delay(20) }
        }
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        assertEquals(1, setsLogged(), "the phone's set is still saved")
        assertOnStep(1, "Front Squat")
        assertEquals(3, repo.setRepCountFlow.value, "the next step's reps are the lifter's new set")
        assertTrue(repo.uiStateFlow.value.autoCompleteCountdown != null, "the next step's countdown must keep running")
    }

    @Test
    fun `a phone's set log never resets the board once the next step's set has begun`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        daemonReports(weightOn = false)
        var resetsBefore = -1
        // Once the log has ended its set: Next (sending the new step's own reset), then reps on the
        // new step with the weight still on, mid-set.
        repo.afterRemoteLogResetForTest = {
            repo.afterRemoteLogResetForTest = null
            val resetsBeforeNext = resetsSent()
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
            // Next's own reset (the start's went out before startRoutine cleared the commands).
            withTimeout(5_000) { while (resetsSent() <= resetsBeforeNext) delay(20) }
            resetsBefore = resetsSent()
            daemonReports(weightOn = false, accessory = "BAR")
            listOf(0, 1, 2, 3).forEach { reps ->
                repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = reps))
            }
            withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
        }
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        delay(300) // Room for a stale reset to go out.
        assertEquals(
            resetsBefore, resetsSent(),
            "the phone's log must not reset the board under the next step's set"
        )
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = 4))
        assertEquals(4, repo.setRepCountFlow.value, "the next rep counts on from the held reps")
    }

    @Test
    fun `a phone's set of the step shown uses up its reps and countdown`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        repo.setAutoCompleteTimerSec(60)
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        listOf(0 to true, 1 to true, 2 to true, 3 to true, 0 to false).forEach { (reps, on) ->
            repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps))
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.autoCompleteCountdown == null) delay(20) }
        assertEquals(3, repo.setRepCountFlow.value)
        val resetsBeforeLog = resetsSent()
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 3, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        assertEquals(1, setsLogged())
        assertEquals(0, repo.setRepCountFlow.value, "the logged set's reps are used up")
        assertEquals(null, repo.uiStateFlow.value.autoCompleteCountdown, "the logged set's countdown is stopped")
        // The log's own reset reaches the board (the start's went out before startRoutine cleared the commands).
        withTimeout(5_000) { while (resetsSent() <= resetsBeforeLog) delay(20) }
    }

    @Test
    fun `a phone's set of the step shown mid-set tells the lifter at once, and again on Log Set`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        // Mid-set, weight on (as seen on a real Tonal): the phone ends the live set.
        (0..5).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 5) delay(20) }
        clearCommands()
        val told = messagesFromSuspend(1) {
            val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
                repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 5, remote = true)
            }
            assertTrue(result.isSuccess, "$result")
        }
        assertEquals(listOf(SET_LOGGED_REMOTE), told, "told once, as the reps go to 0")
        assertEquals(0, repo.setRepCountFlow.value)
        assertOnStep(0, "Bench Press")
        // A Log Set tap on the held step is still told why nothing is logged.
        assertEquals(listOf(SET_LOGGED_REMOTE), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
        assertEquals(emptyList<JsonObject>(), motorChanges(), "a message only: nothing sent to the motor")
        assertTrue("disable_weight" !in commandTypes() && "enable_weight" !in commandTypes(), "${commandTypes()}")
    }

    @Test
    fun `a phone's Free Lift set of the exercise shown tells the lifter without asking for Next`() = withRepo {
        startRepo()
        val sessionId = repo.localEngine.createSession(userId("Alex"), null).id
        repo.refreshAppState()
        showFreeLift("Front Squat")
        (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
        val squat = shownExerciseId()
        val told = messagesFromSuspend(1) {
            val result = repo.logRemoteSet(sessionId, squat, userId("Alex"), setNumber = 1) { lifterId ->
                repo.localEngine.logSet(sessionId, lifterId, squat, setNumber = 1, weightLb = 30.0, repsCompleted = 3, remote = true)
            }
            assertTrue(result.isSuccess, "$result")
        }
        assertEquals(listOf(SET_LOGGED_REMOTE_NOT_HELD), told)
        assertEquals(0, repo.setRepCountFlow.value)
    }

    @Test
    fun `a phone's set numbered other than the step shown tells the lifter nothing`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
        messages.clear()
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 2) { lifterId ->
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 2, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        delay(300) // room for a message to show up
        assertEquals(1, setsLogged(), "the phone's set is still saved")
        assertEquals(emptyList<String>(), messages.toList())
        assertEquals(3, repo.setRepCountFlow.value, "the live set's reps are kept")
    }

    @Test
    fun `a phone's set that rotates Work-In to the partner doesn't tell them to tap Next`() = withRepo {
        startRepo()
        repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        repo.refreshAppState()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        daemonReports(weightOn = false)
        var rotatedTo: String? = null
        val told = messagesFromSuspend(1) {
            val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
                repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
            }
            assertTrue(result.isSuccess, "$result")
            rotatedTo = result.getOrThrow().partnerRotation?.rotatedToUserId
        }
        assertEquals(userId("Bea"), rotatedTo)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        assertEquals(listOf(SET_LOGGED_REMOTE_NOT_HELD), told)
        // Bea's phone logs her set there too: the rotation goes back to Alex, already logged on this
        // step, who taps Next.
        val toldAgain = messagesFromSuspend(1) {
            val result = repo.logRemoteSet(sessionId, bench, userId("Bea"), setNumber = 1) { lifterId ->
                repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
            }
            assertTrue(result.isSuccess, "$result")
            rotatedTo = result.getOrThrow().partnerRotation?.rotatedToUserId
        }
        assertEquals(userId("Alex"), rotatedTo)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Alex")) delay(20) }
        assertEquals(listOf(SET_LOGGED_REMOTE), toldAgain)
        assertOnStep(0, "Bench Press")
    }

    @Test
    fun `a phone's set of a routine's last step tells the lifter to tap Finish`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
        val told = messagesFromSuspend(1) {
            val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
                repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 3, remote = true)
            }
            assertTrue(result.isSuccess, "$result")
        }
        assertEquals(listOf(SET_LOGGED_REMOTE_LAST_STEP), told)
        assertEquals(listOf(SET_LOGGED_REMOTE_LAST_STEP), messagesFrom(1) { repo.logCompletedSet(10) })
        assertEquals(1, setsLogged())
    }

    @Test
    fun `a phone's set of the step shown tells nothing while the kiosk is locked`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
        withTimeout(5_000) { while (repo.setRepCountFlow.value != 3) delay(20) }
        // Passcode on, localhost not trusted: the kiosk locks.
        repo.localEngine.configureAuth(enabled = true, passcode = "2468", trustLocalhost = false)
        repo.bootstrapAndConnect()
        assertTrue(repo.uiStateFlow.value.authRequired)
        messages.clear()
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 3, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        delay(300) // room for a message to show up
        assertEquals(emptyList<String>(), messages.toList())
        assertEquals(0, repo.setRepCountFlow.value, "the held set still ends while locked")
    }

    @Test
    fun `a phone's set whose step changes before it is told doesn't ask for Next`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        daemonReports(weightOn = false)
        // Once the log has ended its set, before the lifter is told: Next (the weight is off).
        repo.afterRemoteLogResetForTest = {
            repo.afterRemoteLogResetForTest = null
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        }
        val told = messagesFromSuspend(1) {
            val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
                repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
            }
            assertTrue(result.isSuccess, "$result")
        }
        assertOnStep(1, "Front Squat")
        assertEquals(listOf(SET_LOGGED_REMOTE_NOT_HELD), told)
    }

    @Test
    fun `a phone's set of an exercise another client picked under load that shows while it saves leaves that set alone`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        showFreeLift("Bench Press")
        // Another client picks Front Squat under load: held until the weight is off.
        daemonReports(weightOn = true)
        serverStateSays("Front Squat")
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }.id
        assertEquals(squat, repo.heldServerExerciseForTest())
        val committedBefore = repo.committedSetCountForTest()
        // A phone logs a Front Squat set while Bench Press is shown; Front Squat shows during the save.
        val result = repo.logRemoteSet(sessionId, squat, userId("Alex"), setNumber = 1) { lifterId ->
            liveFrameShows("Front Squat")
            clearCommands()
            repo.localEngine.logSet(sessionId, lifterId, squat, setNumber = 1, weightLb = 50.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        delay(300) // room for a reset or a switch
        assertEquals(committedBefore, repo.committedSetCountForTest(), "the set shown when the log began was Bench Press")
        assertTrue("reset_reps" !in commandTypes(), "${commandTypes()}")
        assertNull(result.getOrThrow().partnerRotation, "no rotation over a set that wasn't shown")
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
    }

    @Test
    fun `a phone's set of the step a Prev under load lands on while it saves leaves that step to log`() = withRepo {
        startRepo()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        daemonReports(weightOn = false)
        repo.stepRoutine(1)
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        // Prev under load waits for the weight; a phone logs Bench Press set 1 meanwhile, and the
        // weight goes off (so Prev applies) while that save runs.
        daemonReports(weightOn = true)
        repo.stepRoutine(-1)
        assertOnStep(1, "Front Squat")
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            daemonReports(weightOn = false)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 0) delay(20) }
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        assertOnStep(0, "Bench Press")
        assertEquals(1, setsLogged())
        // The lifter came back to this step by hand: theirs to log again.
        assertTrue(SET_LOGGED_REMOTE !in messagesFrom(0) { repo.logCompletedSet(10) }, "$messages")
        withTimeout(5_000) { while (setsLogged() < 2) delay(20) }
    }

    @Test
    fun `a phone's Work-In set saved while the lifter steps away and back doesn't switch the lifter`() = withRepo {
        repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        repo.refreshAppState()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        val bench = shownExerciseId()
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        daemonReports(weightOn = false)
        val result = repo.logRemoteSet(sessionId, bench, userId("Alex"), setNumber = 1) { lifterId ->
            // While the phone's set saves: Next, then Prev, back to the step it logged, and Alex's
            // new set starts there.
            val weightsBefore = commands("set_weight").size
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
            daemonReports(weightOn = false, accessory = "BAR")
            repo.stepRoutine(-1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 0) delay(20) }
            // Each step's load reaches the mock daemon over its socket a moment after the step
            // shows; wait for both (Next's can land after Prev shows), so the clear below can't
            // miss the step back's and blame the phone's set.
            withTimeout(5_000) { while (commands("set_weight").size < weightsBefore + 2) delay(20) }
            (0..3).forEach { repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, repCount = it)) }
            clearCommands()
            repo.localEngine.logSet(sessionId, lifterId, bench, setNumber = 1, weightLb = 30.0, repsCompleted = 8, remote = true)
        }
        assertTrue(result.isSuccess, "$result")
        assertNull(result.getOrThrow().partnerRotation, "a rotation started: ${result.getOrThrow()}")
        delay(500) // room for a switch to commit
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id, "the lifter switched mid-set")
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        assertEquals(1, setsLogged(), "the phone's set is still saved")
        assertOnStep(0, "Bench Press")
        assertNull(repo.owedWeightForTest(), "a partner weight is owed")
        assertTrue(motorChanges().none { it["type"]?.jsonPrimitive?.content == "set_weight" }, "${motorLog()}")
    }

    @Test
    fun `a phone's Work-In log in a routine gives the partner it rotates to their rotation weight`() = withRepo {
        startRepo()
        repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        repo.refreshAppState()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        daemonReports(weightOn = true)
        withEmbeddedServer { port ->
            // Alex's phone logs the step shown: held for Alex, and the rotation moves to Bea, whose
            // weight (the logged one: she has no best yet) is owed while the weight is on.
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code, "$body")
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        }
        awaitOwedWeight(50.0)
        assertOnStep(0, "Bench Press")
    }

    @Test
    fun `a phone's Work-In rotation doesn't move the lifter once a step change applies while it switches`() = withRepo {
        startRepo()
        repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        repo.refreshAppState()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        daemonReports(weightOn = false)
        // The rotation's switch is registered; before it publishes Bea, Alex presses Next.
        repo.afterSwitchAccessoriesLoadedForTest = {
            repo.afterSwitchAccessoriesLoadedForTest = null
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        }
        withEmbeddedServer { port ->
            val (code, body) = postSet(port, sessionId, userId("Alex"), shownExerciseId(), weightLb = 50.0)
            assertEquals(201, code, "$body")
        }
        withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(20) }
        delay(500) // room for the switch to commit
        assertOnStep(1, "Front Squat")
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id, "the rotation moved the lifter on the new step")
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        assertNull(repo.owedWeightForTest(), "no partner weight owed")
    }

    @Test
    fun `a partner weight the kiosk's own Work-In log owes after a refusal never goes out for another lifter`() = withRepo {
        startRepo()
        // A third lifter with no history, so picking him suggests no weight of his own.
        repo.localEngine.createUser("Cal")
        workInFreeLift()
        daemonReports(weightOn = false)
        repo.setWeight(40.0)
        delay(200)
        // Alex logs on the kiosk: the engine rotates to Bea and sends her weight (the logged one:
        // she has no best yet), flagged; the daemon refuses it (the weight came on), so it is owed.
        refuseLoads.set("ENGAGED")
        repo.logCompletedSet(8)
        withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
        awaitOwedWeight(40.0)
        refuseLoads.set(null)

        // Cal is picked while the weight is on (a switch goes ahead under load), then it goes off.
        daemonReports(weightOn = true)
        switchTo("Cal")
        clearCommands()
        streamFrames(weightOn = false, forMs = 600)
        assertTrue(motorLog().none { it.startsWith("set_weight:40.0") }, "Bea's weight went out for Cal: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a partner weight a refusal would owe after a lifter switch during its lookup is never sent or owed`() = withRepo {
        startRepo()
        // A third lifter with no history, so picking him suggests no weight of his own.
        repo.localEngine.createUser("Cal")
        workInFreeLift()
        daemonReports(weightOn = false)
        repo.setWeight(40.0)
        delay(200)
        val cal = userId("Cal")
        // Alex logs on the kiosk: the engine rotates to Bea, and while it looks up her weight Cal is
        // picked (a switch goes ahead). Bea is no longer the lifter, so her weight never goes out
        // (the daemon would refuse it here, leaving it owed) and nothing is owed for Cal.
        val switched = AtomicBoolean(false)
        repo.localEngine.beforeWorkInPartnerWeightForTest = {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            repo.switchUser(cal)
            withTimeout(5_000) { while (repo.localEngine.getSessionState().activeUserId != cal) delay(10) }
            clearCommands()
            switched.set(true)
        }
        refuseLoads.set("ENGAGED")
        try {
            repo.logCompletedSet(8)
            withTimeout(5_000) { while (!switched.get()) delay(10) }
            streamFrames(weightOn = false, forMs = 600)
        } finally {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            refuseLoads.set(null)
        }
        assertEquals(cal, repo.localEngine.getSessionState().activeUserId)
        assertTrue(motorLog().none { it.startsWith("set_weight:") }, "Bea's weight went out for Cal: ${motorLog()}")
        assertNull(repo.owedWeightForTest())

        daemonReports(weightOn = true)
        clearCommands()
        streamFrames(weightOn = false, forMs = 600)
        assertTrue(motorLog().none { it.startsWith("set_weight:40.0") }, "Bea's weight went out for Cal: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    /**
     * Free Lift Work-In on Bench at the frames' weight, Alex lifting, Bea with an 85 lb partner weight (85% of her
     * 100 lb best). Alex logs on the kiosk; the engine's own send of Bea's weight finds the weight on
     * (refused, nothing changes), and it reads off again before the log's follow-up, which then owes
     * Bea's weight and sends it. [beforeSend] runs just before that send.
     */
    private suspend fun Harness.freeLiftPartnerSend(beforeSend: () -> Unit) {
        val sessionId = workInFreeLift()
        repo.localEngine.logSet(
            sessionId = sessionId, userId = userId("Bea"), exerciseId = shownExerciseId(), setNumber = 1,
            weightLb = 100.0, repsCompleted = 5, remote = true
        )
        daemonReports(weightOn = false)
        repo.localEngine.beforeWorkInPartnerWeightForTest = {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            daemonReports(weightOn = true)
        }
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            daemonReports(weightOn = false)
        }
        val hookRan = AtomicBoolean(false)
        repo.beforeFreeLiftPartnerSendForTest = {
            repo.beforeFreeLiftPartnerSendForTest = null
            beforeSend()
            hookRan.set(true)
        }
        val finished = CompletableDeferred<Unit>()
        repo.beforeLogSetFinishForTest = { finished.complete(Unit) }
        clearCommands()
        repo.logCompletedSet(8)
        withTimeout(5_000) { finished.await() }
        assertTrue(hookRan.get(), "the partner's weight was due")
        assertEquals(userId("Bea"), repo.localEngine.getSessionState().activeUserId)
    }

    @Test
    fun `a free lift's partner weight still owed goes out for the logged set`() = withRepo {
        startRepo()
        freeLiftPartnerSend {}
        withTimeout(5_000) { while (commands("set_weight").isEmpty()) delay(20) }
        delay(200) // room for a further send
        assertEquals(listOf("set_weight:85.0!"), motorLog().filter { it.startsWith("set_weight") })
    }

    @Test
    fun `a free lift's partner weight isn't sent over an exercise picked just before it goes out`() = withRepo {
        startRepo()
        freeLiftPartnerSend {
            repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" })
            assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
        }
        delay(300) // room for a late send
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
        val weights = motorLog().filter { it.startsWith("set_weight") }
        assertTrue(weights.none { it.startsWith("set_weight:85.0") }, "Bench's partner weight went out over Front Squat: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `the engine's partner weight isn't sent over an exercise picked during its lookup`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        // Bea's best on Bench is 100 lb, so her Work-In weight there is 85 lb.
        repo.localEngine.logSet(
            sessionId = sessionId, userId = userId("Bea"), exerciseId = shownExerciseId(), setNumber = 1,
            weightLb = 100.0, repsCompleted = 5, restSeconds = 0, remote = true
        )
        daemonReports(weightOn = false)
        // Alex logs on the kiosk with the weight off: the engine rotates to Bea, and while it looks up
        // her weight Front Squat is picked (applied at once: the weight is off).
        val picked = AtomicBoolean(false)
        repo.localEngine.beforeWorkInPartnerWeightForTest = {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" })
            assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
            picked.set(true)
        }
        val finished = CompletableDeferred<Unit>()
        repo.beforeLogSetFinishForTest = { finished.complete(Unit) }
        clearCommands()
        try {
            repo.logCompletedSet(8)
            withTimeout(5_000) { finished.await() }
        } finally {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            repo.beforeLogSetFinishForTest = null
        }
        assertTrue(picked.get(), "the pick never ran during the lookup")
        streamFrames(weightOn = false, forMs = 400)
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
        assertEquals(userId("Bea"), repo.localEngine.getSessionState().activeUserId)
        assertTrue(motorLog().none { it.startsWith("set_weight:85.0") }, "Bench's partner weight went out over Front Squat: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `the engine's partner weight isn't sent over a routine step Next applied during its lookup`() = withRepo {
        startRepo()
        repo.localEngine.setPartnerMode(true, listOf(userId("Alex"), userId("Bea")))
        repo.refreshAppState()
        startRoutine(exercises = listOf("Bench Press", "Front Squat"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        // Bea's best on Bench is 100 lb, so her Work-In weight there is 85 lb.
        repo.localEngine.logSet(
            sessionId = sessionId, userId = userId("Bea"), exerciseId = shownExerciseId(), setNumber = 1,
            weightLb = 100.0, repsCompleted = 5, restSeconds = 0, remote = true
        )
        daemonReports(weightOn = false)
        // Alex logs the Bench step with the weight off: the engine rotates to Bea, and while it
        // looks up her weight Next applies (the weight is off) and sends Front Squat's own.
        val stepped = AtomicBoolean(false)
        repo.localEngine.beforeWorkInPartnerWeightForTest = {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            repo.stepRoutine(1)
            withTimeout(5_000) { while (repo.uiStateFlow.value.currentStepIdx != 1) delay(10) }
            stepped.set(true)
        }
        val finished = CompletableDeferred<Unit>()
        repo.beforeLogSetFinishForTest = { finished.complete(Unit) }
        clearCommands()
        try {
            repo.logCompletedSet(8)
            withTimeout(5_000) { finished.await() }
        } finally {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            repo.beforeLogSetFinishForTest = null
        }
        assertTrue(stepped.get(), "Next never ran during the lookup")
        streamFrames(weightOn = false, forMs = 400)
        assertOnStep(1, "Front Squat")
        assertTrue(motorLog().none { it.startsWith("set_weight:85.0") }, "Bench's partner weight went out over Front Squat: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a partner weight is not sent once another lifter is picked during its lookup`() = withRepo {
        startRepo()
        // A third lifter with no history, so picking him suggests no weight of his own.
        repo.localEngine.createUser("Cal")
        workInFreeLift()
        daemonReports(weightOn = false)
        repo.setWeight(40.0)
        delay(200)
        val cal = userId("Cal")
        // Alex logs on the kiosk: the engine rotates to Bea, and while it looks up her weight Cal is
        // picked. The weight is off and the board takes any load, so a send would put Bea's
        // weight on Cal: none may go out.
        val switched = AtomicBoolean(false)
        repo.localEngine.beforeWorkInPartnerWeightForTest = {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
            repo.switchUser(cal)
            withTimeout(5_000) { while (repo.localEngine.getSessionState().activeUserId != cal) delay(10) }
            clearCommands()
            switched.set(true)
        }
        try {
            repo.logCompletedSet(8)
            withTimeout(5_000) { while (!switched.get()) delay(10) }
            streamFrames(weightOn = false, forMs = 600)
        } finally {
            repo.localEngine.beforeWorkInPartnerWeightForTest = null
        }
        assertEquals(cal, repo.localEngine.getSessionState().activeUserId)
        assertTrue(motorLog().none { it.startsWith("set_weight:") }, "Bea's weight went out for Cal: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a kiosk Work-In log whose saved-lifter write fails still sends the partner's weight`() = withRepo {
        startRepo()
        val sessionId = workInFreeLift()
        // Bea's best on this exercise is 100 lb, so her Work-In weight is 85 lb (85% of it), not
        // Alex's 40. Saved as a phone's set for her: it rotates no one and sends nothing.
        repo.localEngine.logSet(
            sessionId = sessionId,
            userId = userId("Bea"),
            exerciseId = shownExerciseId(),
            setNumber = 1,
            weightLb = 100.0,
            repsCompleted = 1,
            restSeconds = 0,
            remote = true
        )
        assertEquals(userId("Alex"), repo.localEngine.getSessionState().activeUserId)
        daemonReports(weightOn = false)
        repo.setWeight(40.0)
        withTimeout(5_000) { while (motorLog().none { it.startsWith("set_weight:40.0") }) delay(10) }
        clearCommands()
        // Alex logs on the kiosk: the engine rotates to Bea, then saving her as the lifter for the
        // next launch fails. Only that save is lost: her weight still goes out, flagged as a load
        // the kiosk makes.
        val persistFailed = AtomicBoolean(false)
        repo.localEngine.beforePersistActiveUserForTest = {
            persistFailed.set(true)
            throw java.io.IOException("disk full")
        }
        try {
            repo.logCompletedSet(8)
            withTimeout(5_000) { while (motorLog().none { it.startsWith("set_weight:") }) delay(10) }
        } finally {
            repo.localEngine.beforePersistActiveUserForTest = null
        }
        assertTrue(persistFailed.get(), "the saved-lifter write never ran, so it never failed")
        assertEquals(userId("Bea"), repo.localEngine.getSessionState().activeUserId)
        assertTrue(motorLog().any { it.startsWith("set_weight:") }, "Bea's weight never went out: ${motorLog()}")
        assertTrue("set_weight:85.0!" in motorLog(), "Bea's own flagged weight never went out: ${motorLog()}")
    }

    @Test
    fun `a kiosk weight sent just after a Work-In partner's stays owed when another lifter is picked`() = withRepo {
        startRepo()
        // A third lifter with no history, so picking him suggests no weight of his own.
        repo.localEngine.createUser("Cal")
        workInFreeLift()
        daemonReports(weightOn = false)
        repo.setWeight(40.0)
        delay(200)
        // Alex logs on the kiosk: the engine rotates to Bea and sends her weight. Before the log
        // scopes it to Bea, another weight the kiosk makes by itself goes out (say a Coach delta);
        // the daemon refuses both (the weight came on), so that newer one is owed. It is nobody's
        // partner weight.
        repo.afterLifterWeightSendForTest = {
            repo.afterLifterWeightSendForTest = null
            repo.setWeight(55.0, allowWhileEngaged = false)
        }
        refuseLoads.set("ENGAGED")
        try {
            repo.logCompletedSet(8)
            withTimeout(5_000) { while (repo.uiStateFlow.value.activeUser?.id != userId("Bea")) delay(20) }
            awaitOwedWeight(55.0)
        } finally {
            repo.afterLifterWeightSendForTest = null
            refuseLoads.set(null)
        }

        // Cal is picked: the owed weight was never Bea's, so it isn't dropped as hers.
        daemonReports(weightOn = true)
        switchTo("Cal")
        delay(200)
        assertEquals(55.0, repo.owedWeightForTest(), "the kiosk's own weight was dropped as Bea's")
    }

    @Test
    fun `a remembered weight loaded for a lifter while the board link is down doesn't go out for the next lifter`() = withRepo {
        startRepo()
        // Bea has 85 lb remembered in Free Lift on the exercise shown, so picking her loads it; Cal has nothing.
        val exerciseId = shownExerciseId()
        val bea = userId("Bea")
        repo.localEngine.saveExercisePref(ExercisePref(bea, exerciseId, 85.0))
        repo.localEngine.createUser("Cal")
        repo.refreshAppState()
        switchTo("Alex")
        daemonReports(weightOn = false, linkLost = true)
        switchTo("Bea")
        awaitOwedWeight(85.0)
        switchTo("Cal")
        clearCommands()
        // The link is back with the weight off: Bea's remembered weight doesn't go out for Cal.
        streamFrames(weightOn = false, forMs = 1_500)
        assertTrue(motorLog().none { it.startsWith("set_weight:85.0") }, "Bea's weight went out for Cal: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a server rotation's remembered partner weight owed after a refusal never goes out for another lifter`() = withRepo {
        startRepo()
        // A third lifter with no history, so picking him suggests no weight of his own.
        repo.localEngine.createUser("Cal")
        workInFreeLift()
        daemonReports(weightOn = false)
        val bea = userId("Bea")
        val exerciseId = shownExerciseId()
        repo.localEngine.saveExercisePref(ExercisePref(bea, exerciseId, 85.0))
        repo.refreshAppState()
        switchTo("Bea")
        delay(300)
        // The server rotated Work-In to Bea: her remembered Free Lift weight goes out, flagged, and
        // the daemon refuses it (the weight came on), so it is owed: as Bea's.
        refuseLoads.set("ENGAGED")
        try {
            repo.handleServerMessageForTest(WsInboundMessage.PartnerRotated(bea, 45.0, exerciseId))
            awaitOwedWeight(85.0)
        } finally {
            refuseLoads.set(null)
        }

        // Cal is picked while the weight is on (a switch goes ahead under load), then it goes off.
        daemonReports(weightOn = true)
        switchTo("Cal")
        clearCommands()
        streamFrames(weightOn = false, forMs = 600)
        assertTrue(motorLog().none { it.startsWith("set_weight:85.0") }, "Bea's weight went out for Cal: ${motorLog()}")
        assertNull(repo.owedWeightForTest())
    }

    @Test
    fun `a History refresh during a lifter switch never shows one lifter's records as another's`() = withRepo {
        startRepo()
        val alex = userId("Alex")
        val bea = userId("Bea")
        // Bea has a record on the exercise shown; Alex has none.
        val beaSession = repo.localEngine.db.createSession(bea, null)
        repo.localEngine.logSet(beaSession.id, bea, shownExerciseId(), 1, weightLb = 150.0, repsCompleted = 5, restSeconds = 0)
        switchTo("Alex")
        withTimeout(5_000) { while (repo.uiStateFlow.value.prsUserId != alex) delay(20) }

        // A History edit's refresh lands once Bea is shown, before her own records are loaded.
        val seen = AtomicReference<KioskUiState?>(null)
        repo.afterSwitchPublishedForTest = {
            repo.afterSwitchPublishedForTest = null
            runBlocking { repo.refreshAfterHistoryEdit() }
            seen.set(repo.uiStateFlow.value)
        }
        switchTo("Bea")
        val ui = withTimeout(5_000) { while (seen.get() == null) delay(20); seen.get()!! }
        // The records shown are always those of the lifter prsUserId names (routineStepWeightLocked
        // relies on it to pick an AUTO weight).
        assertTrue(
            ui.prs.all { it.userId == ui.prsUserId },
            "records of ${ui.prs.map { it.userId }.distinct()} shown as ${ui.prsUserId}'s",
        )
    }

    @Test
    fun `a History refresh's late overload hint never replaces the next exercise's`() = withRepo {
        startRepo()
        showFreeLift("Bench Press")
        val alex = repo.uiStateFlow.value.activeUser!!.id
        val bench = shownExerciseId()
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }
        // Alex's last Bench set was 100 lb; Alex has no Front Squat set.
        val session = repo.localEngine.db.createSession(alex, null)
        repo.localEngine.logSet(session.id, alex, bench, 1, weightLb = 100.0, repsCompleted = 5, restSeconds = 0)
        repo.refreshAfterHistoryEdit()
        assertEquals(100.0, repo.uiStateFlow.value.overloadSuggestion?.lastWeightLb)

        // A History edit's refresh reads Bench's hint; the lifter picks Front Squat, and its own
        // hint is shown, before Bench's lands.
        repo.afterOverloadReadForTest = { exerciseId ->
            if (exerciseId == bench) {
                repo.afterOverloadReadForTest = null
                repo.selectFreeExercise(squat)
                withTimeout(5_000) {
                    while (repo.uiStateFlow.value.overloadSuggestion.let { it == null || it.lastWeightLb != null }) delay(20)
                }
            }
        }
        repo.refreshAfterHistoryEdit()
        assertEquals("Front Squat", repo.uiStateFlow.value.activeExercise?.name)
        assertNull(repo.uiStateFlow.value.overloadSuggestion?.lastWeightLb, "Bench's overload hint shown on Front Squat")
    }

    @Test
    fun `switching to a lifter loads their remembered weight through the daemon`() = withRepo {
        startRepo()
        val bea = userId("Bea")
        repo.localEngine.saveExercisePref(ExercisePref(bea, shownExerciseId(), 85.0))
        repo.refreshAppState()
        switchTo("Alex")
        daemonReports(weightOn = false)
        clearCommands()
        switchTo("Bea")
        withTimeoutOrNull(5_000) { while (motorLog().none { it.startsWith("set_weight:85.0") }) delay(20) }
        assertTrue(motorLog().any { it.startsWith("set_weight:85.0") }, "Bea's remembered weight didn't go out: ${motorLog()}")
    }

    @Test
    fun `a weight the incoming lifter sets while their switch refreshes isn't replaced by their remembered weight`() = withRepo {
        startRepo()
        // Bea has 85 lb remembered in Free Lift on the exercise shown.
        val bea = userId("Bea")
        repo.localEngine.saveExercisePref(ExercisePref(bea, shownExerciseId(), 85.0))
        repo.refreshAppState()
        switchTo("Alex")
        daemonReports(weightOn = false)
        clearCommands()
        // Bea taps 55 lb as soon as she is shown, while the switch's refresh still runs.
        repo.afterSwitchPublishedForTest = { repo.setWeight(55.0) }
        try {
            switchTo("Bea")
            withTimeout(5_000) { while (motorLog().none { it.startsWith("set_weight:55.0") }) delay(20) }
            delay(600) // the switch's refresh and its remembered load are done
        } finally {
            repo.afterSwitchPublishedForTest = null
        }
        assertTrue(motorLog().none { it.startsWith("set_weight:85.0") }, "Bea's 55 lb was replaced: ${motorLog()}")
        assertEquals(55.0, repo.latestTelemetryFrame().targetWeightLb)
    }

    @Test
    fun `a load the kiosk sends by itself while the switch refreshes doesn't stop the remembered weight`() = withRepo {
        startRepo()
        val bea = userId("Bea")
        repo.localEngine.saveExercisePref(ExercisePref(bea, shownExerciseId(), 85.0))
        repo.refreshAppState()
        switchTo("Alex")
        daemonReports(weightOn = false)
        clearCommands()
        // An automatic send (as an owed weight's delivery) while the refresh runs: not the lifter's.
        repo.afterSwitchPublishedForTest = { repo.setWeight(60.0, allowWhileEngaged = false) }
        try {
            switchTo("Bea")
            withTimeoutOrNull(5_000) { while (motorLog().none { it.startsWith("set_weight:85.0") }) delay(20) }
        } finally {
            repo.afterSwitchPublishedForTest = null
        }
        assertTrue(motorLog().any { it.startsWith("set_weight:85.0") }, "Bea's remembered weight didn't go out: ${motorLog()}")
    }

    @Test
    fun `a weight the incoming lifter sets while their switch refreshes isn't replaced by their PR-based suggestion`() = withRepo {
        startRepo()
        // Bea has nothing remembered but a 100 lb PR on the exercise shown: picking her suggests 85 lb.
        val bea = userId("Bea")
        val exerciseId = shownExerciseId()
        repo.localEngine.db.withDb { c ->
            c.prepare(
                "INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms) " +
                    "VALUES ('pr-bea', ?, ?, 120.0, 100.0, 'x', 1)"
            ).useStmt { st ->
                st.bindText(1, bea)
                st.bindText(2, exerciseId)
                st.step()
            }
        }
        repo.refreshAppState()
        switchTo("Alex")
        daemonReports(weightOn = false)
        clearCommands()
        repo.afterSwitchPublishedForTest = { repo.setWeight(55.0) }
        try {
            switchTo("Bea")
            withTimeout(5_000) { while (motorLog().none { it.startsWith("set_weight:55.0") }) delay(20) }
            delay(600) // the switch's refresh and its suggestion are done
        } finally {
            repo.afterSwitchPublishedForTest = null
        }
        assertTrue(motorLog().none { it.startsWith("set_weight:85.0") }, "Bea's 55 lb was replaced: ${motorLog()}")
        assertEquals(55.0, repo.latestTelemetryFrame().targetWeightLb)
    }

    @Test
    fun `launch restore whose weight-off frame went stale during its read waits for a fresh one`() = withRepo {
        startRepo()
        // Alex is the lifter shown (no switch: that would take the restore over).
        assertEquals(userId("Alex"), repo.uiStateFlow.value.activeUser?.id)
        // Alex last did Front Squat in Free Lift, at 70 lb.
        val squat = repo.uiStateFlow.value.exercises.first { it.name == "Front Squat" }.id
        repo.localEngine.saveExercisePref(ExercisePref(userId("Alex"), squat, 70.0))
        repo.refreshAppState()
        repo.launchRestoreRetryMs = 200L
        val shownBefore = shownExerciseId()
        clearCommands()
        // The kiosk is ready (start), so the first live weight-off frame starts the restore. No frame
        // comes while its read runs: by its end, that weight-off frame is stale.
        val readDone = AtomicBoolean(false)
        repo.beforeLatestExercisePrefReadForTest = {
            Thread.sleep(MotorAccessoryGate.TELEMETRY_FRESH_MS + 300L)
            readDone.set(true)
        }
        try {
            freshOffFrame()
            withTimeout(5_000) { while (!readDone.get()) delay(10) }
            delay(300)
        } finally {
            repo.beforeLatestExercisePrefReadForTest = null
        }
        assertEquals(shownBefore, shownExerciseId(), "restored on a stale weight-off frame")
        assertTrue(motorLog().none { it.startsWith("set_weight:70.0") }, "sent on a stale weight-off frame: ${motorLog()}")
        // Fresh weight-off frames: it goes out then.
        liveFrameShows("Front Squat")
        withTimeoutOrNull(5_000) { while (motorLog().none { it.startsWith("set_weight:70.0") }) delay(20) }
        assertTrue(motorLog().any { it.startsWith("set_weight:70.0!") }, "${motorLog()}")
    }
}
