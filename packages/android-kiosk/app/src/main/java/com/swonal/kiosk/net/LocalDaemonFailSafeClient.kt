package com.swonal.kiosk.net

import com.swonal.kiosk.model.CalibrationStatus
import com.swonal.kiosk.model.DaemonHealth
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.HandleEvent
import com.swonal.kiosk.model.REQUIRE_DISENGAGED
import com.swonal.kiosk.model.SafetyEvent
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.model.WsMessageParser
import com.swonal.kiosk.util.TelemetryFrameCounter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 3 — Local Fail-Safe Fast Path (`tonal-daemon` Direct Control on http://127.0.0.1:8765).
 *
 * Hardened for physical motor safety:
 * - Loopback-only target URL enforcement
 * - 2s WebSocket ping + 2.5s dead-socket liveness watchdog
 * - Pings gated by Main-thread UI liveness so daemon's 5s safety watchdog still fires on UI freeze
 * - Emergency disengage fires BOTH verified-open WS `disable_weight` and fast HTTP fallback in parallel
 */
class LocalDaemonFailSafeClient(
    private val daemonBaseUrlProvider: () -> String,
    private val scope: CoroutineScope,
    private val uiAliveCheck: () -> Boolean = { true },
    client: OkHttpClient? = null
) {
    private val wsClient: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(2000, TimeUnit.MILLISECONDS)
        .writeTimeout(500, TimeUnit.MILLISECONDS)
        .pingInterval(2, TimeUnit.SECONDS)
        .build()

    private val emergencyHttpClient: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(250, TimeUnit.MILLISECONDS)
        .readTimeout(500, TimeUnit.MILLISECONDS)
        .writeTimeout(250, TimeUnit.MILLISECONDS)
        .build()

    // The daemon releases the hardware and launches Android before acknowledging Stock mode.
    private val stockHandoffHttpClient = emergencyHttpClient.newBuilder()
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _lastLocalTelemetry = MutableStateFlow<TelemetryFrame?>(null)
    val lastLocalTelemetry: StateFlow<TelemetryFrame?> = _lastLocalTelemetry.asStateFlow()

    private val frameCounter = TelemetryFrameCounter()

    /**
     * Frames received so far and the current run of frames reporting weight off, read together.
     * [lastLocalTelemetry] keeps its last frame after the socket closes, so callers that need a
     * fresh reading compare snapshots taken before and after a request.
     */
    fun telemetrySnapshot(): TelemetryFrameCounter.Snapshot = frameCounter.snapshot()

    private val _localTelemetry = MutableSharedFlow<TelemetryFrame>(extraBufferCapacity = 32)
    val localTelemetry: SharedFlow<TelemetryFrame> = _localTelemetry.asSharedFlow()

    private val _localSafety = MutableSharedFlow<SafetyEvent>(extraBufferCapacity = 8)
    val localSafety: SharedFlow<SafetyEvent> = _localSafety.asSharedFlow()

    private val _localHandleEvents = MutableSharedFlow<HandleEvent>(extraBufferCapacity = 16)
    val localHandleEvents: SharedFlow<HandleEvent> = _localHandleEvents.asSharedFlow()

    private val _localErrors = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val localErrors: SharedFlow<String> = _localErrors.asSharedFlow()

    @Volatile
    private var webSocket: WebSocket? = null

    // Guards opening a socket together with recording it in [webSocket]; see openSocket().
    private val socketLock = Any()
    @Volatile
    private var lastFrameAtMs: Long = 0L
    @Volatile
    private var lastTelemetryMonotonicMs: Long = Long.MIN_VALUE

    /** Unit tests only: runs on the reader thread with each frame, after it is published and before it is stamped. */
    @Volatile
    internal var betweenTelemetryWritesForTest: ((TelemetryFrame) -> Unit)? = null

    /**
     * Whether a telemetry frame arrived within [windowMs]. Each frame is published
     * ([lastLocalTelemetry]) before it is stamped, so a fresh stamp always comes with that frame (or
     * a newer one) already visible.
     */
    fun isLastTelemetryFresh(windowMs: Long): Boolean {
        val last = lastTelemetryMonotonicMs
        if (last == Long.MIN_VALUE) return false
        return ((System.nanoTime() / 1_000_000L) - last) in 0L..windowMs
    }

    /**
     * Called with every telemetry frame, on the socket's reader thread in frame order, so it can't
     * race the frames around it. firstOfConnection marks the first frame of each new connection, and
     * previousAccessory is the attachment the daemon reported in the last frame before it (null if
     * none yet). Used to put the attachment back after a daemon restart; keep it non-blocking.
     */
    @Volatile
    var onTelemetryAccessory: ((frame: TelemetryFrame, firstOfConnection: Boolean, previousAccessory: String?) -> Unit)? = null

    /**
     * Called with each refusal of a load sent with `require_disengaged`
     * ([WsInboundMessage.ServerError.isLoadRefusal]: [command] set_weight or set_accessory, [code]
     * ENGAGED or LINK_LOST), on the socket's reader thread, with the socket [ws] it came on (the
     * daemon answers a connection's commands in order, and only on that connection). While set,
     * such a refusal isn't also emitted on [localErrors]: whoever sent the load says what it means.
     * Keep it non-blocking.
     */
    @Volatile
    var onLoadRefused: ((ws: WebSocket, command: String, code: String) -> Unit)? = null

    private val frameLock = Any()
    private var lastSeenAccessory: String? = null
    /** The socket whose first frame has been through [onTelemetryAccessory] (see [hasReconciledCurrentConnection]). */
    @Volatile
    private var reconciledSocket: WebSocket? = null

    /**
     * True once the current connection's first frame has been through [onTelemetryAccessory] (so a
     * daemon restart on HANDLES has been seen and its restore queued). Until then, nothing this link
     * reported before, including a frame from a previous connection, shows the motor's state now.
     */
    fun hasReconciledCurrentConnection(): Boolean {
        val ws = currentSocket() ?: return false
        return ws === reconciledSocket
    }

    /**
     * True while a connection is open but its first frame hasn't been through [onTelemetryAccessory]
     * yet: the daemon may just have restarted on HANDLES, and nothing else (not even a fresh frame
     * relayed by the server, which may predate the restart) shows that yet.
     */
    /**
     * Whether [ws] is a connection whose first frame has been through [onTelemetryAccessory]. Checked
     * on the socket an engage actually picked, so a connection that opened after the admission check
     * can't carry the enable before its restore. The flag is set only after the callback returns,
     * and the restore it queues needs the gate's lock, so while an engage holds that lock a socket
     * can't become reconciled without its restore already being in the handoff.
     */
    fun isReconciled(ws: WebSocket): Boolean = ws === reconciledSocket

    fun isConnectionAwaitingFirstFrame(): Boolean {
        val ws = currentSocket() ?: return false
        return ws !== reconciledSocket
    }
    @Volatile
    private var reconnectJob: Job? = null
    @Volatile
    private var pingJob: Job? = null

    private val started = AtomicBoolean(false)

    /**
     * The attachment last declared with [expectAccessoryDirect] (null: cleared), and whether one was
     * declared at all. Replayed as the first command on every new socket ([openSocket]); guarded by
     * [expectationLock], which also covers marking a new socket connected, so a declaration made
     * while it opens is either replayed on it or sent over it, never lost.
     */
    private val expectationLock = Any()
    private var declaredAccessory: String? = null
    private var accessoryDeclared = false

    private fun safeLoopbackBaseUrl(): String =
        SwonalPreferences.normalizeLoopbackDaemonUrl(daemonBaseUrlProvider())

    fun start() {
        if (!started.compareAndSet(false, true)) return
        connectLoop()
    }

    fun stop() {
        started.set(false)
        reconnectJob?.cancel()
        pingJob?.cancel()
        reconnectJob = null
        pingJob = null
        webSocket?.close(1000, "Stopped")
        webSocket = null
        _connected.value = false
    }

    fun reconnectNow() {
        if (!started.get()) {
            start()
            return
        }
        webSocket?.cancel()
        webSocket = null
        _connected.value = false
    }

    private fun connectLoop() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            var backoffMs = 500L
            while (isActive && started.get()) {
                if (!_connected.value && webSocket == null) {
                    openSocket()
                    backoffMs = (backoffMs * 2).coerceAtMost(4000L)
                } else {
                    backoffMs = 500L
                }
                delay(backoffMs)
            }
        }
    }

    private fun openSocket() {
        val wsUrl = SwonalPreferences.toWebSocketUrl(safeLoopbackBaseUrl())
        val req = Request.Builder().url(wsUrl).build()
        // OkHttp runs the handshake on its own thread, so onFailure can arrive before
        // newWebSocket() returns (a refused loopback connect while the daemon restarts takes well
        // under a millisecond). Without the lock, onFailure then saw webSocket still null, ignored
        // itself, and the assignment below stored a socket that had already failed: connectLoop()
        // waits for webSocket == null and never opened another one. The lock makes the callbacks
        // wait until webSocket points at their socket.
        synchronized(socketLock) {
            webSocket = wsClient.newWebSocket(req, socketListener())
        }
    }

    private fun socketListener() = object : WebSocketListener() {
        private var awaitingFirstFrame = true

        override fun onOpen(ws: WebSocket, response: Response) {
            lastFrameAtMs = System.currentTimeMillis()
            synchronized(expectationLock) {
                // Before anything else can go out on this socket (sendIfOpen waits for
                // _connected): the daemon may have restarted, or the kiosk changed the step
                // while the link was down. The owed set_accessory follows later, on weight off.
                if (accessoryDeclared) ws.send(SwonalJson.encodeToString(expectAccessoryPayload(declaredAccessory)))
                _connected.value = true
            }
            startPingLoop()
        }

        override fun onMessage(ws: WebSocket, text: String) {
            lastFrameAtMs = System.currentTimeMillis()
            when (val msg = WsMessageParser.parse(text)) {
                is WsInboundMessage.Telemetry -> {
                    // The frame first, then its stamp: a fresh stamp must never vouch for the frame
                    // before it (isLastTelemetryFresh).
                    _lastLocalTelemetry.value = msg.frame
                    betweenTelemetryWritesForTest?.invoke(msg.frame)
                    lastTelemetryMonotonicMs = System.nanoTime() / 1_000_000L
                    noteAccessory(ws, msg.frame)
                    frameCounter.record(msg.frame.weightEnabled)
                    _localTelemetry.tryEmit(msg.frame)
                }
                is WsInboundMessage.Safety -> _localSafety.tryEmit(msg.event)
                is WsInboundMessage.Handle -> _localHandleEvents.tryEmit(msg.event)
                is WsInboundMessage.ServerError -> {
                    val refused = onLoadRefused
                    when {
                        // A refused declaration changes nothing on the motor: not worth a message.
                        msg.command == "expect_accessory" -> Unit
                        msg.isLoadRefusal && refused != null ->
                            runCatching { refused(ws, msg.command.orEmpty(), msg.code.orEmpty()) }
                        else -> _localErrors.tryEmit(msg.message)
                    }
                }
                WsInboundMessage.Pong -> Unit
                else -> Unit
            }
        }

        private fun noteAccessory(ws: WebSocket, frame: TelemetryFrame) {
            synchronized(frameLock) {
                val first = awaitingFirstFrame
                awaitingFirstFrame = false
                runCatching { onTelemetryAccessory?.invoke(frame, first, lastSeenAccessory) }
                lastSeenAccessory = frame.accessory
                // Only after the callback: an engage that checks before then still sees false.
                if (first) reconciledSocket = ws
            }
        }

        override fun onClosing(ws: WebSocket, code: Int, reason: String) {
            ws.close(1000, null)
        }

        override fun onClosed(ws: WebSocket, code: Int, reason: String) {
            dropIfCurrent(ws)
        }

        override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
            dropIfCurrent(ws)
        }
    }

    private fun dropIfCurrent(ws: WebSocket) {
        synchronized(socketLock) {
            if (webSocket !== ws) return
            webSocket = null
            _connected.value = false
            pingJob?.cancel()
        }
    }

    private fun startPingLoop() {
        pingJob?.cancel()
        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive && _connected.value) {
                val now = System.currentTimeMillis()
                // Detect half-open / stalled local socket within 2.5s
                if (lastFrameAtMs > 0L && now - lastFrameAtMs > 2500L) {
                    webSocket?.cancel()
                    webSocket = null
                    _connected.value = false
                    break
                }
                // Only feed daemon's 5s hardware safety watchdog when Main UI thread is alive
                if (uiAliveCheck()) {
                    sendIfOpen(buildJsonObject { put("type", "ping") })
                }
                delay(1500L)
            }
        }
    }

    private fun sendIfOpen(payload: JsonObject): Boolean {
        if (!_connected.value) return false
        val ws = webSocket ?: return false
        return ws.send(SwonalJson.encodeToString(payload))
    }

    /** The socket to the daemon while it is open, or null. Identifies one connection. */
    fun currentSocket(): WebSocket? = if (_connected.value) webSocket else null

    /**
     * Queues [payload] on [ws] only if it is still the open connection, so messages meant to follow
     * each other never end up on two different connections.
     */
    private fun sendOn(ws: WebSocket, payload: JsonObject): Boolean =
        _connected.value && webSocket === ws && ws.send(SwonalJson.encodeToString(payload))

    /** [requireDisengaged]: see [REQUIRE_DISENGAGED]; a refusal comes back to [onLoadRefused]. */
    fun setAccessoryOn(ws: WebSocket, accessory: String, requireDisengaged: Boolean = false): Boolean =
        sendOn(ws, buildJsonObject {
            put("type", "set_accessory")
            put("accessory", accessory)
            if (requireDisengaged) put(REQUIRE_DISENGAGED, true)
        })

    /** Like [setWeightDirect], on [ws] only; [requireDisengaged] as for [setAccessoryOn]. */
    fun setWeightOn(ws: WebSocket, weightLb: Double, profile: String, modifierPct: Int, requireDisengaged: Boolean = false): Boolean =
        sendOn(ws, buildJsonObject {
            put("type", "set_weight")
            put("weight_lb", weightLb)
            put("profile", profile)
            put("modifier_pct", modifierPct)
            if (requireDisengaged) put(REQUIRE_DISENGAGED, true)
        })

    fun enableWeightOn(ws: WebSocket): Boolean = sendOn(ws, buildJsonObject { put("type", "enable_weight") })

    /**
     * Safety-first emergency disengage:
     * Fires verified-open WS `disable_weight` AND fast loopback HTTP fallback in parallel,
     * retrying up to 3 times if neither confirms delivery.
     */
    suspend fun emergencyDisableWeight(): Boolean = coroutineScope {
        val wsSent = sendIfOpen(buildJsonObject { put("type", "disable_weight") })
        val httpJob = async(Dispatchers.IO) {
            postEmergencyDisableHttp()
        }
        val httpOk = httpJob.await()
        if (wsSent || httpOk) return@coroutineScope true

        repeat(2) {
            delay(80L)
            if (sendIfOpen(buildJsonObject { put("type", "disable_weight") })) return@coroutineScope true
            if (postEmergencyDisableHttp()) return@coroutineScope true
        }
        false
    }

    /**
     * Disengages and returns true only once the daemon has acknowledged it: its HTTP disable
     * endpoint responds after the motor has been disabled. A WS send is also made, best effort,
     * but only proves the request was queued, so it never counts.
     */
    suspend fun disableWeightAcknowledged(): Boolean {
        sendIfOpen(buildJsonObject { put("type", "disable_weight") })
        repeat(3) { attempt ->
            if (postEmergencyDisableHttp()) return true
            if (attempt < 2) delay(80L)
        }
        return false
    }

    fun enableWeightDirect(): Boolean =
        sendIfOpen(buildJsonObject { put("type", "enable_weight") })

    /**
     * Queues `disable_weight` on the open socket right away, on the caller's thread, so anything the
     * caller sends next on this socket reaches the daemon after it. [emergencyDisableWeight] is still
     * the fail-safe (HTTP fallback, retries); sending disable twice is harmless.
     */
    fun disableWeightDirect(): Boolean =
        sendIfOpen(buildJsonObject { put("type", "disable_weight") })

    fun setWeightDirect(weightLb: Double, profile: String, modifierPct: Int): Boolean {
        return sendIfOpen(
            buildJsonObject {
                put("type", "set_weight")
                put("weight_lb", weightLb)
                put("profile", profile)
                put("modifier_pct", modifierPct)
            }
        )
    }

    fun setAccessoryDirect(accessory: String): Boolean {
        return sendIfOpen(
            buildJsonObject {
                put("type", "set_accessory")
                put("accessory", accessory)
            }
        )
    }

    /**
     * Declares to the daemon the attachment of the step the kiosk shows (null clears it): while it
     * differs from the daemon's active attachment, a Smart Handle / Bar button press can't engage
     * (the daemon broadcasts a `safety_event` ACCESSORY_PENDING instead). Remembered and sent again
     * first on every new socket, so it holds across a reconnect or a daemon restart. Fire and
     * forget: nothing waits for the reply, and a daemon without the command ignores it.
     * @return whether it went out now (false: it goes out when the socket opens).
     */
    fun expectAccessoryDirect(accessory: String?): Boolean = synchronized(expectationLock) {
        declaredAccessory = accessory
        accessoryDeclared = true
        sendIfOpen(expectAccessoryPayload(accessory))
    }

    /** Whether [expectAccessoryDirect] was called yet, and what it declared. */
    fun accessoryDeclaration(): Pair<Boolean, String?> = synchronized(expectationLock) { accessoryDeclared to declaredAccessory }

    private fun expectAccessoryPayload(accessory: String?): JsonObject = buildJsonObject {
        put("type", "expect_accessory")
        put("accessory", if (accessory == null) JsonNull else JsonPrimitive(accessory))
    }

    fun resetRepsDirect(): Boolean =
        sendIfOpen(buildJsonObject { put("type", "reset_reps") })

    suspend fun fetchDirectHealth(): DaemonHealth? = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/health"
        runCatching {
            val req = Request.Builder().url(url).get().build()
            emergencyHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                SwonalJson.decodeFromString<DaemonHealth>(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    suspend fun switchToStockModeDirect(): Boolean = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mode/stock"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            stockHandoffHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun switchToCustomModeDirect(): Boolean = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mode/custom"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun getCalibrationDirect(): CalibrationStatus? = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/calibration"
        runCatching {
            val req = Request.Builder().url(url).get().build()
            emergencyHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                SwonalJson.decodeFromString<CalibrationStatus>(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    suspend fun zeroCalibrationDirect(): CalibrationStatus? = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/calibration/zero"
        runCatching {
            val req = Request.Builder()
                .url(url)
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            emergencyHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                SwonalJson.decodeFromString<CalibrationStatus>(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    suspend fun triggerMockBleDirect(action: String): Boolean = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mock/ble-event"
        runCatching {
            val body = SwonalJson.encodeToString(buildJsonObject { put("action", action) })
                .toRequestBody(jsonMediaType)
            val req = Request.Builder().url(url).post(body).build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun triggerMockBarTiltDirect(
        delta: Double = 48.0,
        durationSec: Double = 0.7,
        autoEnable: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mock/bar-tilt"
        runCatching {
            val body = SwonalJson.encodeToString(
                buildJsonObject {
                    put("delta", delta)
                    put("duration_sec", durationSec)
                    put("auto_enable", autoEnable)
                }
            ).toRequestBody(jsonMediaType)
            val req = Request.Builder().url(url).post(body).build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun setMockArmPositionsDirect(exercise: Exercise): Boolean = withContext(Dispatchers.IO) {
        val url = "${safeLoopbackBaseUrl()}/api/mock/arm-positions"
        runCatching {
            val body = SwonalJson.encodeToString(
                buildJsonObject {
                    put("accessory", exercise.accessory)
                    put("height_left", exercise.recommendedHeight)
                    put("height_right", exercise.recommendedHeight)
                    put("rot_left", exercise.recommendedRotation)
                    put("rot_right", exercise.recommendedRotation)
                    put("angle_left", exercise.recommendedAngle)
                    put("angle_right", exercise.recommendedAngle)
                }
            ).toRequestBody(jsonMediaType)
            val req = Request.Builder().url(url).post(body).build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    suspend fun postDirectJson(path: String, jsonBody: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val url = "${safeLoopbackBaseUrl()}$cleanPath"
        val req = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(jsonMediaType))
            .build()
        emergencyHttpClient.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    suspend fun getDirectJson(path: String): Pair<Int, String> = withContext(Dispatchers.IO) {
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val url = "${safeLoopbackBaseUrl()}$cleanPath"
        val req = Request.Builder().url(url).get().build()
        emergencyHttpClient.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    enum class ExperimentalModesSyncResult {
        SYNCED,
        UNSUPPORTED_DAEMON,
        FAILED
    }

    suspend fun setExperimentalModesDirectWithResult(enabled: Boolean): ExperimentalModesSyncResult =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = SwonalJson.encodeToString(buildJsonObject { put("enabled", enabled) })
                val (code, _) = postDirectJson("/api/motor/experimental-modes", body)
                when {
                    code in 200..299 -> ExperimentalModesSyncResult.SYNCED
                    code == 404 || code == 405 -> ExperimentalModesSyncResult.UNSUPPORTED_DAEMON
                    else -> ExperimentalModesSyncResult.FAILED
                }
            }.getOrDefault(ExperimentalModesSyncResult.FAILED)
        }

    suspend fun setExperimentalModesDirect(enabled: Boolean): Boolean =
        setExperimentalModesDirectWithResult(enabled) == ExperimentalModesSyncResult.SYNCED

    /**
     * Tries a dedicated `/api/motor/disable` endpoint first (if supported by daemon),
     * then falls back to `/api/mock/ble-event` `emergency_stop`.
     */
    private suspend fun postEmergencyDisableHttp(): Boolean = withContext(Dispatchers.IO) {
        val base = safeLoopbackBaseUrl()
        val dedicatedOk = runCatching {
            val req = Request.Builder()
                .url("$base/api/motor/disable")
                .post("{}".toRequestBody(jsonMediaType))
                .build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (dedicatedOk) return@withContext true

        runCatching {
            val body = SwonalJson.encodeToString(buildJsonObject { put("action", "emergency_stop") })
                .toRequestBody(jsonMediaType)
            val req = Request.Builder().url("$base/api/mock/ble-event").post(body).build()
            emergencyHttpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }
}
