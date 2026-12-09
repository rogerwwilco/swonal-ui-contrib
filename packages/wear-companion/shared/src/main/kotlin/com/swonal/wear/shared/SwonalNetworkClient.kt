package com.swonal.wear.shared

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Thread-safe REST & WebSocket client for connecting Wear OS / Phone Companion
 * to either the standalone Swonal Kiosk (`EmbeddedSwonalServer`) or `server-app`.
 *
 * Hardware Safety Boundary:
 * - Exposes read-only telemetry/state observation, heart-rate ingest (`POST /api/heart-rate`),
 *   and emergency `WEIGHT OFF` (`sendDisableWeight()`).
 * - Intentionally omits `enable_weight`, `toggle_weight`, and `set_weight` so resistance
 *   can never be engaged or mutated from the wrist.
 */
open class SwonalNetworkClient private constructor(
    private val wsHttpClient: OkHttpClient,
    private val ownsHttpClient: Boolean,
    private val scope: CoroutineScope,
    private val ownsScope: Boolean,
    private val clockMs: () -> Long,
    private val handshakeTimeoutMs: Long
) : Closeable {

    constructor(
        httpClient: OkHttpClient? = null,
        scope: CoroutineScope? = null,
        clockMs: () -> Long = { System.currentTimeMillis() },
        handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS
    ) : this(
        wsHttpClient = httpClient ?: defaultHttpClient(),
        ownsHttpClient = httpClient == null,
        scope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ownsScope = scope == null,
        clockMs = clockMs,
        handshakeTimeoutMs = handshakeTimeoutMs.coerceAtLeast(50L)
    )

    // Bounded read timeout for synchronous REST calls so stalled LAN sockets never hang threads.
    private val restHttpClient: OkHttpClient = wsHttpClient.newBuilder()
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val _liveState = MutableStateFlow(SwonalLiveState())
    val liveState: StateFlow<SwonalLiveState> = _liveState.asStateFlow()

    private val socketLock = Any()
    private var activeSocket: WebSocket? = null
    private var activeSocketOpened = false
    private var handshakeTimeoutJob: Job? = null
    private var reconnectJob: Job? = null
    private var currentConfig: WearConnectionConfig? = null

    @Volatile
    private var exerciseNamesById: Map<String, String> = emptyMap()
    private var reconnectAttempt = 0
    private var manuallyClosed = true
    private var pendingDisableWeight = false

    /** Checks reachability of a Swonal Kiosk or Server via `GET /api/health`. */
    suspend fun checkHealth(baseUrl: String, apiToken: String = ""): Result<SwonalHealthResponse> =
        withContext(Dispatchers.IO) {
            runCatching {
                val normalized = normalizeSwonalBaseUrl(baseUrl)
                require(normalized.isNotEmpty()) { "Swonal URL is invalid or empty" }
                val req = buildRequest("$normalized/api/health", apiToken).get().build()
                restHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
                    }
                    val body = resp.body?.string().orEmpty()
                    SwonalWearJson.decodeFromString(SwonalHealthResponse.serializer(), body)
                }
            }
        }

    /** Fetches initial app state (`GET /api/state`) including exercise catalog names. */
    suspend fun fetchState(baseUrl: String, apiToken: String = ""): Result<SwonalAppState> =
        withContext(Dispatchers.IO) {
            runCatching {
                val normalized = normalizeSwonalBaseUrl(baseUrl)
                require(normalized.isNotEmpty()) { "Swonal URL is invalid or empty" }
                val req = buildRequest("$normalized/api/state", apiToken).get().build()
                restHttpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        throw UnauthorizedException("Authentication required (HTTP ${resp.code})")
                    }
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
                    }
                    val body = resp.body?.string().orEmpty()
                    val parsed = SwonalWearJson.decodeFromString(SwonalAppState.serializer(), body)
                    exerciseNamesById = parsed.exercises.associate { it.id to it.name }
                    parsed
                }
            }
        }

    /** Fetches recent workout sessions (`GET /api/sessions`). */
    suspend fun fetchSessions(
        baseUrl: String,
        apiToken: String = "",
        userId: String? = null,
        limit: Int = 30
    ): Result<List<SwonalWorkoutSession>> = withContext(Dispatchers.IO) {
        runCatching {
            val normalized = normalizeSwonalBaseUrl(baseUrl)
            require(normalized.isNotEmpty()) { "Swonal URL is invalid or empty" }
            val query = buildString {
                append("?limit=").append(limit.coerceIn(1, 100))
                if (!userId.isNullOrBlank()) append("&userId=").append(userId)
            }
            val req = buildRequest("$normalized/api/sessions$query", apiToken).get().build()
            restHttpClient.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    throw UnauthorizedException("Authentication required (HTTP ${resp.code})")
                }
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
                }
                val body = resp.body?.string().orEmpty()
                SwonalWearJson.decodeFromString(
                    kotlinx.serialization.builtins.ListSerializer(SwonalWorkoutSession.serializer()),
                    body
                )
            }
        }
    }

    /** Fetches personal records (`GET /api/prs/:userId`). */
    suspend fun fetchPrs(
        baseUrl: String,
        apiToken: String = "",
        userId: String
    ): Result<List<SwonalPersonalRecord>> = withContext(Dispatchers.IO) {
        runCatching {
            val normalized = normalizeSwonalBaseUrl(baseUrl)
            require(normalized.isNotEmpty()) { "Swonal URL is invalid or empty" }
            require(userId.isNotBlank()) { "userId is required" }
            val req = buildRequest("$normalized/api/prs/$userId", apiToken).get().build()
            restHttpClient.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    throw UnauthorizedException("Authentication required (HTTP ${resp.code})")
                }
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
                }
                val body = resp.body?.string().orEmpty()
                SwonalWearJson.decodeFromString(
                    kotlinx.serialization.builtins.ListSerializer(SwonalPersonalRecord.serializer()),
                    body
                )
            }
        }
    }

    /** Protected hook for Phone Companion subclass to send validated remote WebSocket commands. */
    protected fun sendWsJson(json: String): Boolean {
        val socket = synchronized(socketLock) { activeSocket } ?: return false
        return socket.send(json)
    }

    /** Protected hook for Phone Companion subclass to POST JSON to Kiosk/Server REST endpoints. */
    protected suspend fun postJson(
        baseUrl: String,
        apiToken: String,
        path: String,
        jsonBody: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val normalized = normalizeSwonalBaseUrl(baseUrl)
            require(normalized.isNotEmpty()) { "Swonal URL is invalid or empty" }
            val req = buildRequest("$normalized$path", apiToken)
                .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            restHttpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    throw UnauthorizedException("Authentication required (HTTP ${resp.code})")
                }
                if (!resp.isSuccessful) {
                    val serverMsg = runCatching {
                        SwonalWearJson.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull()
                    throw IllegalStateException(serverMsg ?: "HTTP ${resp.code}: ${resp.message}")
                }
                body
            }
        }
    }

    /** Streams a single live heart-rate sample to `POST /api/heart-rate`. */
    suspend fun pushHeartRate(
        baseUrl: String,
        apiToken: String,
        bpm: Int,
        sensorName: String = "Pixel Watch",
        userId: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            require(bpm in VALID_BPM_RANGE) { "BPM out of range: $bpm" }
            val normalized = normalizeSwonalBaseUrl(baseUrl)
            require(normalized.isNotEmpty()) { "Swonal URL is invalid or empty" }
            val payload = SwonalWearJson.encodeToString(
                HeartRateIngestRequest(
                    bpm = bpm,
                    source = "wear_os",
                    sensorName = sensorName,
                    userId = userId
                )
            )
            val req = buildRequest("$normalized/api/heart-rate", apiToken)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            restHttpClient.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    throw UnauthorizedException("Authentication required (HTTP ${resp.code})")
                }
                if (!resp.isSuccessful) {
                    throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
                }
            }
        }
    }

    /** Connects to the Swonal `/ws` stream and maintains live state with automatic reconnect. */
    fun connect(config: WearConnectionConfig) {
        val normalized = config.normalizedBaseUrl()
        if (normalized.isEmpty()) {
            disconnect("Enter a valid Swonal Kiosk URL")
            return
        }
        synchronized(socketLock) {
            currentConfig = config.copy(baseUrl = normalized)
            manuallyClosed = false
            reconnectAttempt = 0
            reconnectJob?.cancel()
            reconnectJob = null
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = null
            activeSocketOpened = false
            activeSocket?.close(1000, "Reconnecting")
            activeSocket = null
        }
        openWebSocketInternal(config.copy(baseUrl = normalized))
    }

    /**
     * Ensures an active WebSocket connection when returning to the foreground.
     * No-op if already CONNECTED, manually disconnected, unconfigured, or actively handshaking.
     */
    fun ensureConnected() {
        if (_liveState.value.connectionStatus == KioskConnectionStatus.CONNECTED) return

        val (cfg, staleSocket) = synchronized(socketLock) {
            if (manuallyClosed) return
            val config = currentConfig ?: return
            val currentStatus = _liveState.value.connectionStatus
            if (currentStatus == KioskConnectionStatus.CONNECTED) return
            val existing = activeSocket
            if (existing != null && currentStatus != KioskConnectionStatus.ERROR) {
                return
            }
            reconnectJob?.cancel()
            reconnectJob = null
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = null
            activeSocket = null
            activeSocketOpened = false
            reconnectAttempt = 0
            config to existing
        }
        staleSocket?.cancel()
        openWebSocketInternal(cfg)
    }

    /** Closes the WebSocket stream and cancels pending reconnect attempts. */
    fun disconnect(message: String = "Disconnected") {
        synchronized(socketLock) {
            manuallyClosed = true
            pendingDisableWeight = false
            reconnectJob?.cancel()
            reconnectJob = null
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = null
            activeSocketOpened = false
            activeSocket?.close(1000, "Client disconnect")
            activeSocket = null
        }
        _liveState.value = SwonalLiveState(
            connectionStatus = KioskConnectionStatus.DISCONNECTED,
            statusMessage = message
        )
    }

    /**
     * Emergency WEIGHT OFF command.
     * Sends `{"type":"disable_weight"}` over the active WebSocket.
     * If the socket is currently unavailable, queues the command for immediate delivery on reconnect
     * and returns `false` so the caller can alert the user immediately.
     */
    fun sendDisableWeight(): Boolean {
        val (socket, cfg) = synchronized(socketLock) { activeSocket to currentConfig }
        if (socket != null) {
            val sent = socket.send("""{"type":"disable_weight"}""")
            if (sent) {
                synchronized(socketLock) { pendingDisableWeight = false }
                return true
            }
        }
        val shouldTriggerReconnect = synchronized(socketLock) {
            pendingDisableWeight = true
            !manuallyClosed && cfg != null && activeSocket == null
        }
        if (shouldTriggerReconnect && cfg != null) {
            openWebSocketInternal(cfg)
        }
        return false
    }

    override fun close() {
        val socketToCancel = synchronized(socketLock) {
            manuallyClosed = true
            pendingDisableWeight = false
            reconnectJob?.cancel()
            reconnectJob = null
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = null
            activeSocketOpened = false
            val s = activeSocket
            activeSocket = null
            s
        }
        socketToCancel?.cancel()
        _liveState.value = SwonalLiveState(
            connectionStatus = KioskConnectionStatus.DISCONNECTED,
            statusMessage = "Closed"
        )
        if (ownsScope) {
            scope.cancel()
        }
        if (ownsHttpClient) {
            wsHttpClient.dispatcher.executorService.shutdown()
            wsHttpClient.connectionPool.evictAll()
        }
    }

    private fun openWebSocketInternal(config: WearConnectionConfig) {
        val wsUrl = toSwonalWebSocketUrl(config.baseUrl)
        if (wsUrl.isEmpty()) {
            _liveState.update {
                it.copy(
                    connectionStatus = KioskConnectionStatus.ERROR,
                    statusMessage = "Invalid Swonal Kiosk URL"
                )
            }
            return
        }

        val req = runCatching { buildRequest(wsUrl, config.apiToken).build() }.getOrElse { err ->
            _liveState.update {
                it.copy(
                    connectionStatus = KioskConnectionStatus.ERROR,
                    statusMessage = err.message ?: "Invalid Swonal Kiosk URL"
                )
            }
            return
        }

        _liveState.update {
            it.copy(
                connectionStatus = KioskConnectionStatus.CONNECTING,
                statusMessage = "Connecting to Kiosk…"
            )
        }

        // Refresh exercise catalog, users, templates, and live HR asynchronously
        scope.launch {
            fetchState(config.baseUrl, config.apiToken)
                .onSuccess { state ->
                    _liveState.update { current ->
                        current.copy(
                            users = state.users,
                            exercises = state.exercises,
                            templates = state.templates,
                            liveHeartRate = state.heartRate ?: current.liveHeartRate
                        )
                    }
                    applySessionState(state.sessionState, state.daemonConnected)
                }
                .onFailure { err ->
                    val isStillCurrent = synchronized(socketLock) {
                        !manuallyClosed && currentConfig?.baseUrl == config.baseUrl
                    }
                    if (!isStillCurrent) return@onFailure
                    if (err is UnauthorizedException) {
                        val socketToCancel = synchronized(socketLock) {
                            reconnectJob?.cancel()
                            reconnectJob = null
                            handshakeTimeoutJob?.cancel()
                            handshakeTimeoutJob = null
                            activeSocketOpened = false
                            val s = activeSocket
                            activeSocket = null
                            s
                        }
                        socketToCancel?.cancel()
                        _liveState.update {
                            it.copy(
                                connectionStatus = KioskConnectionStatus.AUTH_REQUIRED,
                                statusMessage = "Passcode / API token required"
                            )
                        }
                    } else if (_liveState.value.connectionStatus == KioskConnectionStatus.CONNECTING) {
                        val detail = err.message?.takeIf { it.isNotBlank() } ?: "Kiosk unreachable"
                        _liveState.update { current ->
                            if (current.connectionStatus == KioskConnectionStatus.CONNECTING) {
                                current.copy(statusMessage = "Connecting… ($detail)")
                            } else {
                                current
                            }
                        }
                    }
                }
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val shouldFlushDisable: Boolean
                synchronized(socketLock) {
                    if (activeSocket !== webSocket) {
                        webSocket.close(1000, "Stale socket")
                        return
                    }
                    activeSocketOpened = true
                    handshakeTimeoutJob?.cancel()
                    handshakeTimeoutJob = null
                    reconnectAttempt = 0
                    shouldFlushDisable = pendingDisableWeight
                    if (shouldFlushDisable) pendingDisableWeight = false
                }
                if (shouldFlushDisable) {
                    webSocket.send("""{"type":"disable_weight"}""")
                }
                _liveState.update {
                    it.copy(
                        connectionStatus = KioskConnectionStatus.CONNECTED,
                        statusMessage = "Connected",
                        lastUpdatedEpochMs = clockMs()
                    )
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val isCurrent = synchronized(socketLock) { activeSocket === webSocket }
                if (!isCurrent) return
                handleWsMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketDrop(webSocket, authFailed = false, message = "Connection closed")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val authFailed = response?.code == 401 || response?.code == 403
                val msg = if (authFailed) {
                    "Passcode / API token required"
                } else {
                    t.message ?: "Connection lost"
                }
                handleSocketDrop(webSocket, authFailed = authFailed, message = msg)
            }
        }

        synchronized(socketLock) {
            if (manuallyClosed) return
            handshakeTimeoutJob?.cancel()
            activeSocketOpened = false
            val socket = wsHttpClient.newWebSocket(req, listener)
            activeSocket = socket
            handshakeTimeoutJob = scope.launch {
                delay(handshakeTimeoutMs)
                if (!isActive) return@launch
                val timedOut = synchronized(socketLock) {
                    activeSocket === socket && !activeSocketOpened && !manuallyClosed
                }
                if (timedOut) {
                    handleSocketDrop(
                        webSocket = socket,
                        authFailed = false,
                        message = "WebSocket handshake timed out — retrying…"
                    )
                    socket.cancel()
                }
            }
        }
    }

    private fun handleSocketDrop(webSocket: WebSocket, authFailed: Boolean, message: String) {
        val shouldReconnect: Boolean
        val cfg: WearConnectionConfig?
        synchronized(socketLock) {
            if (activeSocket !== webSocket) return
            activeSocket = null
            activeSocketOpened = false
            handshakeTimeoutJob?.cancel()
            handshakeTimeoutJob = null
            shouldReconnect = !manuallyClosed && !authFailed
            cfg = currentConfig
        }
        _liveState.update {
            it.copy(
                connectionStatus = if (authFailed) KioskConnectionStatus.AUTH_REQUIRED else KioskConnectionStatus.ERROR,
                statusMessage = message
            )
        }
        if (shouldReconnect && cfg != null) {
            scheduleReconnect(cfg)
        }
    }

    private fun scheduleReconnect(config: WearConnectionConfig) {
        synchronized(socketLock) {
            reconnectJob?.cancel()
            val delayMs = min(15_000L, 1_000L shl min(reconnectAttempt, 4))
            reconnectAttempt++
            reconnectJob = scope.launch {
                delay(delayMs)
                if (!isActive) return@launch
                val activeCfg = synchronized(socketLock) {
                    if (manuallyClosed) null else currentConfig
                }
                if (activeCfg != null) {
                    openWebSocketInternal(activeCfg)
                }
            }
        }
    }

    private fun handleWsMessage(rawText: String) {
        val obj = runCatching { SwonalWearJson.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return
        when (type) {
            "daemon_status" -> {
                val connected = obj["connected"]?.jsonPrimitive?.booleanOrNull ?: false
                _liveState.update {
                    it.copy(
                        daemonConnected = connected,
                        lastUpdatedEpochMs = clockMs()
                    )
                }
            }
            "session_state" -> {
                val stateEl = obj["state"] as? JsonObject ?: return
                val session = runCatching {
                    SwonalWearJson.decodeFromJsonElement<SwonalSessionState>(stateEl)
                }.getOrNull() ?: return
                applySessionState(session, null)
            }
            "heart_rate" -> {
                val hrEl = obj["heartRate"]
                val hr = if (hrEl is JsonObject) {
                    runCatching { SwonalWearJson.decodeFromJsonElement<SwonalHeartRateLive>(hrEl) }.getOrNull()
                } else {
                    null
                }
                _liveState.update {
                    it.copy(
                        liveHeartRate = hr,
                        lastUpdatedEpochMs = clockMs()
                    )
                }
            }
            "telemetry" -> {
                val frame = runCatching {
                    SwonalWearJson.decodeFromJsonElement<SwonalTelemetryFrame>(obj)
                }.getOrNull() ?: return
                _liveState.update {
                    it.copy(
                        weightEnabled = frame.weightEnabled,
                        targetWeightLb = frame.targetWeightLb,
                        appliedResistanceLb = frame.appliedResistanceLb,
                        repCount = frame.repCount,
                        profileMode = frame.profileMode,
                        modifierPct = frame.modifierPct,
                        accessory = frame.accessory,
                        linkLost = frame.linkLost,
                        lastTelemetryWasSnapshot = frame.snapshot,
                        lastUpdatedEpochMs = clockMs()
                    )
                }
            }
        }
    }

    private fun applySessionState(session: SwonalSessionState, daemonConnected: Boolean?) {
        val exerciseName = session.activeExerciseId?.let { exerciseNamesById[it] }
        _liveState.update { current ->
            current.copy(
                daemonConnected = daemonConnected ?: current.daemonConnected,
                activeUserId = session.activeUserId.ifBlank { current.activeUserId },
                activeSessionId = session.activeSessionId,
                activeExerciseId = session.activeExerciseId,
                activeExerciseName = exerciseName ?: current.activeExerciseName
                    .takeIf { session.activeExerciseId == current.activeExerciseId },
                restTimerEndsAt = session.restTimerEndsAt,
                lastUpdatedEpochMs = clockMs()
            )
        }
    }

    private fun buildRequest(url: String, apiToken: String): Request.Builder {
        val trimmedToken = apiToken.trim()
        if (trimmedToken.isNotEmpty() && !isSafeForBearerToken(url)) {
            throw IllegalArgumentException(
                "Refusing to send API token over cleartext HTTP to a public host; use HTTPS or a LAN address."
            )
        }
        val builder = Request.Builder().url(url)
        if (trimmedToken.isNotEmpty()) {
            builder.header("Authorization", "Bearer $trimmedToken")
        }
        return builder
    }

    class UnauthorizedException(message: String) : IllegalStateException(message)

    companion object {
        const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 10_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // Required for long-lived WebSocket
            .writeTimeout(5, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
