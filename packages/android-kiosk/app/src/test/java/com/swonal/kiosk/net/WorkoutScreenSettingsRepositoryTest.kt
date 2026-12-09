package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.ElementAppearance
import com.swonal.kiosk.model.WeightOffGate
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayout
import com.swonal.kiosk.model.WorkoutLayoutCodec
import com.swonal.kiosk.model.editElement
import com.swonal.kiosk.ui.dialogs.CoachRowSync
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The repository side of the Workout Screen settings: when the workout screen may change under the
 * lifter ([SwonalRepository.workoutScreenMayChange]: a held layout is applied, the audio popup
 * opens), and a saved AI coach reaching the state the coach bar and its Settings row read.
 */
class WorkoutScreenSettingsRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sockets = CopyOnWriteArrayList<NanoWSD.WebSocket>()
    private lateinit var tempDir: File
    private lateinit var mockDaemon: NanoWSD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository
    private lateinit var prefs: SwonalPreferences

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoWSD("127.0.0.1", 0) {
            override fun serveHttp(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")

            override fun openWebSocket(handshake: IHTTPSession): WebSocket = object : WebSocket(handshake) {
                override fun onOpen() { sockets += this }
                override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) {
                    sockets -= this
                }
                override fun onMessage(message: WebSocketFrame?) = Unit
                override fun onPong(pong: WebSocketFrame?) = Unit
                override fun onException(exception: IOException?) = Unit
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        tempDir = Files.createTempDirectory("swonal-workout-screen-test-").toFile()
        prefs = SwonalPreferences(testContext(tempDir))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        runBlocking { repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false) }
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
        tempDir.deleteRecursively()
    }

    @Test
    fun `before any telemetry the screen may not change, though nothing reads the weight on`() {
        // A kiosk starting mid-set: the default frame reads "off" but says nothing about the motor.
        assertFalse(repo.isWeightCurrentlyEngaged())
        assertFalse(repo.workoutScreenMayChange(), "a saved layout would apply before the motor's state is known")
    }

    @Test
    fun `restoring and resetting theme elements preserves profile cards and other profiles`() {
        val dark = mapOf("upNextCard" to ElementAppearance(90, true))
        val light = mapOf("tvUpNextTitle" to ElementAppearance(75))
        val first = WorkoutLayout.DEFAULT.with(WorkoutCard.UP_NEXT, CardMode.HIDDEN)
            .withElements("dark", dark).withElements("light", light)
        val second = WorkoutLayout.DEFAULT.with(WorkoutCard.UP_NEXT, CardMode.COMPACT)
            .withElements("dark", dark)
        repo.setWorkoutLayout("first", first)
        repo.setWorkoutLayout("second", second)
        fun persisted(id: String) = WorkoutLayoutCodec.decode(prefs.workoutLayoutJsonByUser().getValue(id))

        val restored = dark.editElement("tvUpNextTitle", ElementAppearance(125), listOf("upNextCard"))
        repo.setWorkoutLayout("first", persisted("first").withElements("dark", restored))
        val saved = persisted("first")
        assertEquals(ElementAppearance(90), saved.elements("dark")["upNextCard"])
        assertEquals(ElementAppearance(125), saved.elements("dark")["tvUpNextTitle"])

        repo.setWorkoutLayout("first", saved.withElements("dark", emptyMap()))
        val reset = persisted("first")
        assertTrue(reset.elements("dark").isEmpty())
        for (layout in listOf(saved, reset)) {
            assertEquals(CardMode.HIDDEN, layout.modeOf(WorkoutCard.UP_NEXT))
            assertEquals(light, layout.elements("light"))
        }
        assertEquals(second, persisted("second"))
        assertEquals(mapOf("first" to reset, "second" to second), repo.uiStateFlow.value.workoutLayoutByUser)
    }

    @Test
    fun `live frames reading the weight off let it change, and the weight on or a dropped link stop it`() {
        localDaemon.start()
        awaitTrue("the daemon socket open") { sockets.isNotEmpty() && localDaemon.connected.value }
        assertFalse(repo.workoutScreenMayChange(), "the link is up but no frame has come yet")

        sendFrame(weightEnabled = false)
        awaitTrue("live weight-off telemetry") {
            localDaemon.hasReconciledCurrentConnection() && localDaemon.isLastTelemetryFresh(200L)
        }
        assertTrue(repo.workoutScreenMayChange())

        sendFrame(weightEnabled = true)
        awaitTrue("the weight-on frame in") { localDaemon.lastLocalTelemetry.value?.weightEnabled == true }
        assertFalse(repo.workoutScreenMayChange(), "the screen may change with the weight on")

        sendFrame(weightEnabled = false)
        awaitTrue("off again") { repo.workoutScreenMayChange() }

        // The daemon goes away: its last "off" no longer speaks for the motor.
        sockets.forEach { runCatching { it.close(NanoWSD.WebSocketFrame.CloseCode.GoingAway, "restart", false) } }
        awaitTrue("the local link down") { !localDaemon.connected.value }
        assertFalse(repo.workoutScreenMayChange(), "the screen may change with no live telemetry")
    }

    @Test
    fun `after the local link reconnects, the old connection's off frame doesn't let it change`() {
        localDaemon.start()
        awaitTrue("the daemon socket open") { sockets.isNotEmpty() && localDaemon.connected.value }
        sendFrame(weightEnabled = false)
        awaitTrue("live weight-off telemetry") { repo.workoutScreenMayChange() }

        // The daemon drops the link and the client reconnects (a daemon restart): no frame yet on
        // the new connection, so the kept "off" frame is from a socket that closed.
        val oldSockets = sockets.toList()
        oldSockets.forEach { runCatching { it.close(NanoWSD.WebSocketFrame.CloseCode.GoingAway, "restart", false) } }
        awaitTrue("the old link down") { !localDaemon.connected.value }
        awaitTrue("a new connection open") {
            localDaemon.connected.value && sockets.any { it !in oldSockets } && localDaemon.currentSocket() != null
        }
        assertEquals(false, localDaemon.lastLocalTelemetry.value?.weightEnabled, "the old off frame is still held")
        assertFalse(localDaemon.hasReconciledCurrentConnection())
        assertFalse(repo.workoutScreenMayChange(), "the old connection's off frame let the screen change")

        // A fresh off frame on the new connection confirms it again.
        sendFrame(weightEnabled = false)
        awaitTrue("a fresh off frame on the new connection") { repo.workoutScreenMayChange() }
        assertTrue(localDaemon.hasReconciledCurrentConnection())
    }

    @Test
    fun `saving AI coach settings publishes them at once`() = runBlocking {
        assertFalse(repo.uiStateFlow.value.coachConfigured)
        repo.updateCoachConfig(provider = "openai", model = "gpt-4o-mini", apiKey = "sk-test", baseUrl = "")
        assertTrue(repo.uiStateFlow.value.coachConfigured, "the coach row stays dimmed until a refresh")

        repo.updateCoachConfig(provider = "local", clearApiKey = true, baseUrl = "")
        assertFalse(repo.uiStateFlow.value.coachConfigured, "back to the built-in coach still reads as configured")
    }

    @Test
    fun `an open Settings Coach row follows a coach saved elsewhere`() = runBlocking {
        // As AppSettingsDialog wires it: drawn from the state at hand, then kept in step by the
        // dialog's uiStateFlow collector while the Profiles tab stays open.
        val shown = CopyOnWriteArrayList<Boolean>()
        val row = CoachRowSync { shown += it }
        row.sync(repo.uiStateFlow.value.coachConfigured)
        val collector = scope.launch { repo.uiStateFlow.collect { row.sync(it.coachConfigured) } }
        try {
            // The embedded API's POST /api/coach/config saves through updateCoachConfig.
            repo.updateCoachConfig(provider = "openai", model = "gpt-4o-mini", apiKey = "sk-test", baseUrl = "")
            awaitTrue("the row to undim") { shown.lastOrNull() == true }
            repo.updateCoachConfig(provider = "local", clearApiKey = true, baseUrl = "")
            awaitTrue("the row to dim again") { shown.lastOrNull() == false }
            assertEquals(listOf(false, true, false), shown.toList(), "the row redrew without a change")
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `a change held for the weight to go off applies once a server frame is reconciled`() {
        // Server telemetry only (no local link). telemetryFlow publishes a server frame before its
        // timestamp is stamped, so a check made as it arrives can't count it yet; the same frame
        // again doesn't emit, so the held change is checked again on serverFrameReconciledFlow.
        val server = FakeSwonalServer()
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val deadDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:$deadPort" }, scope = scope, uiAliveCheck = { true }
        )
        val dir = Files.createTempDirectory("swonal-workout-screen-server-test-").toFile()
        val prefs = SwonalPreferences(testContext(dir)).also {
            it.syncMode = SyncMode.SERVER_SYNC
            it.syncServerUrl = server.baseUrl
        }
        val r = SwonalRepository(
            prefs = prefs,
            scope = scope,
            apiClientOverride = SwonalApiClient(baseUrlProvider = { server.baseUrl }),
            localDaemonOverride = deadDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        try {
            runBlocking { r.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false) }
            r.start()
            awaitTrue("the server link up") { r.uiStateFlow.value.wsConnected }
            // The kiosk's state refresh on connect can write back an older daemonConnected: say it
            // again until it holds. A daemon_status also clears the server frame stamp.
            awaitTrue("the server's daemon connected") {
                server.send(FakeSwonalServer.DAEMON_CONNECTED)
                Thread.sleep(300)
                r.uiStateFlow.value.daemonConnected
            }
            assertFalse(r.workoutScreenMayChange(), "no frame since the daemon_status")

            // MainActivity's coach bar gate: a coach was set up mid-set, so the bar waits.
            val gate = WeightOffGate(false)
            gate.offer(true, weightEngaged = true)
            val seenOnFrame = CopyOnWriteArrayList<Boolean>()
            val appliedOnSignal = CopyOnWriteArrayList<Boolean>()
            fun recheck(): Boolean = synchronized(gate) {
                if (gate.pending == null || !r.workoutScreenMayChange()) return false
                gate.offer(true, weightEngaged = false)
            }
            // Unconfined: each runs on the socket's thread as the frame is handled, like the
            // Activity's collectors at their earliest.
            val frames = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                r.telemetryFlow.collect { frame ->
                    if (frame.targetWeightLb == 77.0) seenOnFrame += r.workoutScreenMayChange()
                    recheck()
                }
            }
            val signals = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                r.serverFrameReconciledFlow.collect { if (recheck()) appliedOnSignal += true }
            }
            try {
                server.send("""{"type":"telemetry","weight_enabled":false,"target_weight_lb":77}""")
                awaitTrue("the frame in") { seenOnFrame.isNotEmpty() }
                assertEquals(listOf(false), seenOnFrame.toList(), "the frame counted before it was reconciled")
                awaitTrue("the held change applied") { gate.applied }
                assertEquals(listOf(true), appliedOnSignal.toList(), "applied, but not on the reconciled signal")
                assertTrue(r.workoutScreenMayChange())
            } finally {
                frames.cancel()
                signals.cancel()
            }
        } finally {
            runCatching { r.stop() }
            deadDaemon.stop()
            server.close()
            dir.deleteRecursively()
        }
    }

    /** A Swonal server's `/ws` link that answers pings and sends what the test tells it to. Anything else gets 404. */
    private class FakeSwonalServer : AutoCloseable {
        private val sockets = CopyOnWriteArrayList<okhttp3.WebSocket>()
        private val server = okhttp3.mockwebserver.MockWebServer()

        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    if (!request.getHeader("Upgrade").equals("websocket", ignoreCase = true) ||
                        request.path?.substringBefore('?') != "/ws"
                    ) {
                        return okhttp3.mockwebserver.MockResponse().setResponseCode(404)
                    }
                    return okhttp3.mockwebserver.MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
                        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
                            sockets += webSocket
                        }
                        override fun onMessage(webSocket: okhttp3.WebSocket, text: String) {
                            if (text.contains("\"ping\"")) webSocket.send("""{"type":"pong"}""")
                        }
                        override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) { sockets -= webSocket }
                        override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) { sockets -= webSocket }
                    })
                }
            }
            server.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.port}"

        fun send(text: String) = sockets.forEach { it.send(text) }

        override fun close() {
            sockets.forEach { runCatching { it.close(1000, "done") } }
            runCatching { server.shutdown() }
        }

        companion object {
            const val DAEMON_CONNECTED = """{"type":"daemon_status","connected":true}"""
        }
    }

    private fun sendFrame(weightEnabled: Boolean) {
        sockets.forEach { runCatching { it.send("""{"type":"telemetry","weight_enabled":$weightEnabled}""") } }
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
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        val SEED = """
            {
              "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
              ]
            }
        """.trimIndent()
    }
}
