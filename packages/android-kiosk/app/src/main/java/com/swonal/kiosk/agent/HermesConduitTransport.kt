package com.swonal.kiosk.agent

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Conduit-style client for Nous Research Hermes Agent Gateway:
 * - Connects over WebSocket (`/api/ws`) using basic `password-login` + short-lived `ws-ticket`
 *   or an `Authorization: Bearer ...` header
 * - Waits for `gateway.ready`, sends `client.capabilities`, confirms `session.create`/`session.resume`,
 *   submits `prompt.submit`, streams `message.delta` / `tool.start` / `tool.complete` / `message.complete`,
 *   and supports `session.interrupt` for voice barge-in.
 * - Synthesizes speech via `POST /api/audio/speak` or `POST /v1/audio/speech`, returning
 *   `null` when unavailable so the call screen falls back smoothly to Android TTS.
 */
class HermesConduitTransport(
    tlsConfig: SwonalTlsConfig? = null,
    httpClientOverride: OkHttpClient? = null
) : AgentCallTransport {

    override val backend: AgentBackendType = AgentBackendType.HERMES

    private val transportScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queueLock = Any()
    private val pendingEvents = ArrayDeque<AgentCallEvent>()
    private val queueSignal = Channel<Unit>(Channel.CONFLATED)
    private val _events = MutableSharedFlow<AgentCallEvent>(extraBufferCapacity = 128)
    override val events: SharedFlow<AgentCallEvent> = _events.asSharedFlow()

    @Volatile
    private var pumpJob: Job? = null

    private fun ensureEventPump() {
        synchronized(socketLock) {
            if (pumpJob?.isActive == true) return
            pumpJob = transportScope.launch {
                for (@Suppress("UNUSED_VARIABLE") signal in queueSignal) {
                    while (true) {
                        val next = synchronized(queueLock) { pendingEvents.pollFirst() } ?: break
                        _events.emit(next)
                    }
                }
            }
        }
    }

    private fun publishEvent(ev: AgentCallEvent) {
        synchronized(queueLock) {
            when (ev) {
                is AgentCallEvent.TextDelta -> {
                    val last = pendingEvents.peekLast()
                    if (last is AgentCallEvent.TextDelta && last.turnId == ev.turnId) {
                        val merged = last.delta + ev.delta
                        val bounded = if (merged.length > MAX_COALESCED_DELTA_CHARS) {
                            merged.takeLast(MAX_COALESCED_DELTA_CHARS)
                        } else {
                            merged
                        }
                        pendingEvents.removeLast()
                        pendingEvents.addLast(AgentCallEvent.TextDelta(ev.turnId, bounded))
                        queueSignal.trySend(Unit)
                        return
                    }
                    evictOldestStreamEventsLocked()
                }
                is AgentCallEvent.ToolActivity -> {
                    if (pendingEvents.peekLast() is AgentCallEvent.ToolActivity) {
                        pendingEvents.removeLast()
                    }
                    evictOldestStreamEventsLocked()
                }
                else -> {
                    // Terminal / lifecycle events (Connected, TurnCompleted, Error, Disconnected) are never dropped.
                    evictOldestStreamEventsLocked()
                }
            }
            pendingEvents.addLast(ev)
        }
        queueSignal.trySend(Unit)
    }

    private fun evictOldestStreamEventsLocked() {
        while (pendingEvents.size >= MAX_PENDING_EVENTS) {
            var evicted = false
            val iter = pendingEvents.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (item is AgentCallEvent.TextDelta || item is AgentCallEvent.ToolActivity) {
                    iter.remove()
                    evicted = true
                    break
                }
            }
            if (!evicted) break
        }
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val seq = AtomicInteger(1)

    private val client: OkHttpClient = httpClientOverride ?: OkHttpClient.Builder().apply {
        connectTimeout(6, TimeUnit.SECONDS)
        readTimeout(0, TimeUnit.SECONDS) // Long-lived WebSocket
        writeTimeout(10, TimeUnit.SECONDS)
        pingInterval(20, TimeUnit.SECONDS)
        dns(UrlSecurity.createSafeDns(allowLoopback = false))
        followRedirects(false)
        followSslRedirects(false)
        if (tlsConfig != null) {
            sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
        }
    }.build()

    private val restClient: OkHttpClient = httpClientOverride ?: client.newBuilder()
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(18, TimeUnit.SECONDS)
        .pingInterval(0, TimeUnit.SECONDS)
        .build()

    private val socketLock = Any()
    private var activeSocket: WebSocket? = null
    private var connectGeneration: Long = 0L

    @Volatile
    private var activeConfig: ResolvedAgentCallConfig? = null

    @Volatile
    private var currentTurnId: String? = null

    private var currentServerTurnId: String? = null
    private val cancelledTurnIds = LinkedHashSet<String>()
    private var awaitingCancelledTurnBarrier: Boolean = false

    @Volatile
    private var sessionCookieHeader: String? = null

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var pendingSessionRpcId: String? = null

    @Volatile
    private var resumeAttemptedFallback: Boolean = false

    private fun recordCancelledTurnLocked(turnId: String?) {
        if (turnId.isNullOrBlank()) return
        cancelledTurnIds.add(turnId)
        while (cancelledTurnIds.size > MAX_CANCELLED_TURN_IDS) {
            val iter = cancelledTurnIds.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            } else {
                break
            }
        }
    }

    private fun authenticateBasicIfNeeded(config: ResolvedAgentCallConfig): Pair<String?, String?> {
        val creds = HermesRpcCodec.parseBasicCredentials(config.hermesToken) ?: return null to null
        val (username, password) = creds
        val loginPayload = SwonalJson.encodeToString(
            buildJsonObject {
                put("provider", "basic")
                put("username", username)
                put("password", password)
            }
        )
        val loginReq = Request.Builder()
            .url("${config.hermesBaseUrl}/auth/password-login")
            .post(loginPayload.toRequestBody(jsonMediaType))
            .build()
        val cookieHeader = restClient.newCall(loginReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Hermes login failed (HTTP ${resp.code}): ${raw.take(120)}")
            }
            val cookies = resp.headers("Set-Cookie")
                .mapNotNull { it.substringBefore(';').trim().takeIf { nv -> nv.contains('=') } }
            if (cookies.isEmpty()) {
                throw IllegalStateException("Hermes login succeeded without a session cookie")
            }
            cookies.joinToString("; ")
        }
        sessionCookieHeader = cookieHeader

        val ticketReq = Request.Builder()
            .url("${config.hermesBaseUrl}/api/auth/ws-ticket")
            .header("Cookie", cookieHeader)
            .post("{}".toRequestBody(jsonMediaType))
            .build()
        val ticket = restClient.newCall(ticketReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Hermes ws-ticket failed (HTTP ${resp.code}): ${raw.take(120)}")
            }
            val obj = runCatching { SwonalJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            obj?.get("ticket")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Hermes ws-ticket response missing ticket")
        }
        return cookieHeader to ticket
    }

    override suspend fun connect(config: ResolvedAgentCallConfig) {
        if (config.hermesBaseUrl.isBlank()) {
            publishEvent(AgentCallEvent.Error("Hermes Gateway URL is not configured", recoverable = false))
            return
        }
        ensureEventPump()
        val safeBaseUrl = runCatching {
            HermesRpcCodec.validateBaseUrl(config.hermesBaseUrl, allowLoopback = true)
        }.getOrElse { err ->
            publishEvent(AgentCallEvent.Error(err.message ?: "Invalid Hermes Gateway URL", recoverable = false))
            return
        }
        val safeConfig = config.copy(hermesBaseUrl = safeBaseUrl)

        val prevToClose: WebSocket?
        val myGen: Long
        synchronized(socketLock) {
            connectGeneration++
            myGen = connectGeneration
            prevToClose = activeSocket
            activeSocket = null
            currentTurnId = null
            currentServerTurnId = null
            cancelledTurnIds.clear()
            awaitingCancelledTurnBarrier = false
            activeSessionId = null
            pendingSessionRpcId = null
            resumeAttemptedFallback = false
            sessionCookieHeader = null
            activeConfig = safeConfig
            publishEvent(AgentCallEvent.Connecting)
        }
        runCatching { prevToClose?.close(1000, "reconnect") }

        val (cookieHeader, ticket) = runCatching {
            withContext(Dispatchers.IO) { authenticateBasicIfNeeded(safeConfig) }
        }.getOrElse { err ->
            synchronized(socketLock) {
                if (connectGeneration == myGen) {
                    publishEvent(AgentCallEvent.Error(err.message ?: "Hermes authentication failed", recoverable = false))
                }
            }
            return
        }

        val wsUrl = if (!ticket.isNullOrBlank()) {
            HermesRpcCodec.buildWsUrlWithTicket(safeConfig.hermesBaseUrl, ticket)
        } else {
            HermesRpcCodec.buildWsUrl(safeConfig.hermesBaseUrl)
        }
        val reqBuilder = Request.Builder().url(wsUrl)
        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        } else if (safeConfig.hermesToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${safeConfig.hermesToken}")
        }

        val readyDeferred = CompletableDeferred<Boolean>()
        val sessionReadyDeferred = CompletableDeferred<String?>()
        var sessionCommitted = false

        val ws = synchronized(socketLock) {
            if (connectGeneration != myGen) {
                return
            }
            @Suppress("TooGenericExceptionCaught")
            var gatewayVersion: String? = null
            client.newWebSocket(
                reqBuilder.build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val isCurrent = synchronized(socketLock) {
                            connectGeneration == myGen && activeSocket === webSocket
                        }
                        if (!isCurrent) return

                        val pendingId = pendingSessionRpcId
                        val resolvedSid = HermesRpcCodec.extractSessionIdFromResult(text, pendingId)
                        if (resolvedSid != null) {
                            synchronized(socketLock) {
                                if (connectGeneration != myGen || activeSocket !== webSocket) return
                                activeSessionId = resolvedSid
                                pendingSessionRpcId = null
                                sessionCommitted = true
                                publishEvent(AgentCallEvent.Connected(serverVersion = gatewayVersion))
                            }
                            if (!sessionReadyDeferred.isCompleted) sessionReadyDeferred.complete(resolvedSid)
                            return
                        }
                        if (HermesRpcCodec.isRpcErrorForId(text, pendingId)) {
                            if (!resumeAttemptedFallback) {
                                resumeAttemptedFallback = true
                                val createId = "sess-${seq.getAndIncrement()}"
                                pendingSessionRpcId = createId
                                webSocket.send(HermesRpcCodec.buildSessionCreateRequest(createId))
                                return
                            }
                            pendingSessionRpcId = null
                            if (!sessionReadyDeferred.isCompleted) sessionReadyDeferred.complete(null)
                            return
                        }

                        val explicitTurnId = HermesRpcCodec.extractExplicitTurnId(text)
                        val event = HermesRpcCodec.parseIncomingFrame(text, currentTurnId) ?: return
                        if (event is AgentCallEvent.Connected) {
                            gatewayVersion = event.serverVersion
                            val capId = "init-${seq.getAndIncrement()}"
                            webSocket.send(HermesRpcCodec.buildCapabilitiesRequest(capId))
                            val sessId = "sess-${seq.getAndIncrement()}"
                            pendingSessionRpcId = sessId
                            val requestedSid = safeConfig.hermesSessionId.trim()
                            if (requestedSid.isEmpty() || requestedSid.equals("current", ignoreCase = true)) {
                                resumeAttemptedFallback = true
                                webSocket.send(HermesRpcCodec.buildSessionCreateRequest(sessId))
                            } else {
                                webSocket.send(HermesRpcCodec.buildSessionResumeRequest(sessId, requestedSid))
                            }
                            if (!readyDeferred.isCompleted) readyDeferred.complete(true)
                            return
                        }

                        val isTurnStreamEvent = event is AgentCallEvent.TurnStarted ||
                            event is AgentCallEvent.TextDelta ||
                            event is AgentCallEvent.ToolActivity ||
                            event is AgentCallEvent.TurnCompleted

                        synchronized(socketLock) {
                            if (connectGeneration != myGen || activeSocket !== webSocket) return
                            if (!isTurnStreamEvent) {
                                publishEvent(event)
                                return
                            }

                            val activeTurn = currentTurnId
                            if (explicitTurnId != null) {
                                if (explicitTurnId in cancelledTurnIds) {
                                    if (event is AgentCallEvent.TurnCompleted) {
                                        cancelledTurnIds.remove(explicitTurnId)
                                        awaitingCancelledTurnBarrier = false
                                    }
                                    return
                                }
                                if (activeTurn == null) return
                                val matchesActive = explicitTurnId == activeTurn || explicitTurnId == currentServerTurnId
                                if (!matchesActive) {
                                    if (awaitingCancelledTurnBarrier && event !is AgentCallEvent.TurnStarted) {
                                        if (event is AgentCallEvent.TurnCompleted) {
                                            recordCancelledTurnLocked(explicitTurnId)
                                            awaitingCancelledTurnBarrier = false
                                        }
                                        return
                                    }
                                    if (currentServerTurnId != null) {
                                        // Belongs to a different turn; do not relabel to activeTurn.
                                        return
                                    }
                                    currentServerTurnId = explicitTurnId
                                    awaitingCancelledTurnBarrier = false
                                }
                            } else {
                                // Uncorrelated gateway frame (no explicit turn_id).
                                if (awaitingCancelledTurnBarrier) {
                                    when (event) {
                                        is AgentCallEvent.TurnStarted -> {
                                            awaitingCancelledTurnBarrier = false
                                            if (activeTurn == null) return
                                        }
                                        is AgentCallEvent.TurnCompleted -> {
                                            // Late completion from the cancelled turn; clear barrier without completing replacement turn.
                                            awaitingCancelledTurnBarrier = false
                                            return
                                        }
                                        else -> return
                                    }
                                } else if (activeTurn == null) {
                                    return
                                }
                            }

                            val correlatedTurnId = activeTurn ?: return
                            val normalized = when (event) {
                                is AgentCallEvent.TurnStarted -> AgentCallEvent.TurnStarted(correlatedTurnId)
                                is AgentCallEvent.TextDelta -> AgentCallEvent.TextDelta(correlatedTurnId, event.delta)
                                is AgentCallEvent.TurnCompleted -> {
                                    currentTurnId = null
                                    currentServerTurnId = null
                                    AgentCallEvent.TurnCompleted(correlatedTurnId, event.fullText)
                                }
                                else -> event
                            }
                            publishEvent(normalized)
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val codeHint = response?.code?.let { " (HTTP $it)" }.orEmpty()
                        val msg = "Hermes connection failed$codeHint: ${t.message ?: t.javaClass.simpleName}"
                        synchronized(socketLock) {
                            val wasCurrent = connectGeneration == myGen && activeSocket === webSocket
                            if (!wasCurrent) return
                            activeSocket = null
                            connectGeneration++
                            publishEvent(AgentCallEvent.Error(msg, recoverable = false))
                            publishEvent(AgentCallEvent.Disconnected(msg))
                        }
                        if (!readyDeferred.isCompleted) readyDeferred.complete(false)
                        if (!sessionReadyDeferred.isCompleted) sessionReadyDeferred.complete(null)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        synchronized(socketLock) {
                            val wasCurrent = connectGeneration == myGen && activeSocket === webSocket
                            if (!wasCurrent) return
                            activeSocket = null
                            connectGeneration++
                            publishEvent(AgentCallEvent.Disconnected(reason.takeIf { it.isNotBlank() }))
                        }
                        if (!readyDeferred.isCompleted) readyDeferred.complete(false)
                        if (!sessionReadyDeferred.isCompleted) sessionReadyDeferred.complete(null)
                    }
                }
            ).also { activeSocket = it }
        }

        val readyOk = withTimeoutOrNull(8_000L) { readyDeferred.await() } ?: false
        if (!readyOk) {
            val shouldCancel = synchronized(socketLock) {
                if (connectGeneration == myGen && activeSocket === ws) {
                    activeSocket = null
                    connectGeneration++
                    publishEvent(AgentCallEvent.Error("Timed out waiting for Hermes gateway.ready", recoverable = false))
                    true
                } else {
                    false
                }
            }
            if (shouldCancel) runCatching { ws.cancel() }
            return
        }

        val confirmedSession = withTimeoutOrNull(6_000L) { sessionReadyDeferred.await() }
        if (confirmedSession.isNullOrBlank()) {
            val shouldClose = synchronized(socketLock) {
                if (connectGeneration == myGen && activeSocket === ws && !sessionCommitted) {
                    activeSocket = null
                    connectGeneration++
                    publishEvent(AgentCallEvent.Error("Hermes session setup failed or timed out", recoverable = false))
                    true
                } else {
                    false
                }
            }
            if (shouldClose) runCatching { ws.close(1000, "session-timeout") }
        }
    }

    override suspend fun sendUserText(text: String, workoutContext: String?): String {
        val turnId = "turn-${seq.getAndIncrement()}"
        val (ws, sid) = synchronized(socketLock) {
            val sock = activeSocket ?: throw IllegalStateException("Not connected to Hermes Gateway")
            val confirmedSid = activeSessionId?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Hermes session is not confirmed yet")
            currentTurnId = turnId
            currentServerTurnId = null
            sock to confirmedSid
        }
        val fullPrompt = if (!workoutContext.isNullOrBlank()) {
            "[Live Tonal Workout Context: $workoutContext]\n\n$text"
        } else {
            text
        }
        val frame = HermesRpcCodec.buildPromptSubmitRequest(
            id = turnId,
            sessionId = sid,
            text = fullPrompt
        )
        val sent = ws.send(frame)
        if (!sent) {
            synchronized(socketLock) {
                if (currentTurnId == turnId) {
                    currentTurnId = null
                    currentServerTurnId = null
                }
            }
            throw IllegalStateException("Failed to transmit message over Hermes WebSocket")
        }
        publishEvent(AgentCallEvent.TurnStarted(turnId))
        return turnId
    }

    override suspend fun cancelActiveTurn() {
        val (ws, sid) = synchronized(socketLock) {
            val sock = activeSocket ?: return
            val confirmedSid = activeSessionId?.takeIf { it.isNotBlank() } ?: return
            if (currentTurnId != null || currentServerTurnId != null) {
                recordCancelledTurnLocked(currentTurnId)
                recordCancelledTurnLocked(currentServerTurnId)
                awaitingCancelledTurnBarrier = true
            }
            currentTurnId = null
            currentServerTurnId = null
            sock to confirmedSid
        }
        val frame = HermesRpcCodec.buildSessionInterruptRequest(
            id = "cancel-${seq.getAndIncrement()}",
            sessionId = sid
        )
        ws.send(frame)
    }

    override suspend fun synthesizeSpeech(text: String): ByteArray? = withContext(Dispatchers.IO) {
        val cfg = activeConfig ?: return@withContext null
        if (cfg.ttsMode == StoredAgentCallConfig.TTS_MODE_DEVICE_TTS) return@withContext null
        val cleaned = text.trim()
        if (cleaned.isEmpty() || cfg.hermesBaseUrl.isBlank()) return@withContext null
        val safeBase = runCatching {
            HermesRpcCodec.validateBaseUrl(cfg.hermesBaseUrl, allowLoopback = true)
        }.getOrNull() ?: return@withContext null

        val cookie = sessionCookieHeader

        // 1. Hermes dashboard native TTS route (`POST /api/audio/speak` -> base64 data_url)
        val speakBytes = runCatching {
            val payload = SwonalJson.encodeToString(buildJsonObject { put("text", cleaned) })
            val reqBuilder = Request.Builder()
                .url("$safeBase/api/audio/speak")
                .post(payload.toRequestBody(jsonMediaType))
            if (!cookie.isNullOrBlank()) {
                reqBuilder.header("Cookie", cookie)
            } else if (cfg.hermesToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${cfg.hermesToken}")
            }
            restClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty()
                val obj = SwonalJson.parseToJsonElement(raw).jsonObject
                HermesRpcCodec.decodeAudioDataUrl(obj["data_url"]?.jsonPrimitive?.contentOrNull)
            }
        }.getOrNull()
        if (speakBytes != null) return@withContext speakBytes

        // 2. OpenAI-compatible audio speech fallback (`POST /v1/audio/speech`)
        runCatching {
            val payload = SwonalJson.encodeToString(
                buildJsonObject {
                    put("input", cleaned)
                    put("response_format", "mp3")
                }
            )
            val reqBuilder = Request.Builder()
                .url("$safeBase/v1/audio/speech")
                .post(payload.toRequestBody(jsonMediaType))
            if (!cookie.isNullOrBlank()) {
                reqBuilder.header("Cookie", cookie)
            } else if (cfg.hermesToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${cfg.hermesToken}")
            }
            restClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.bytes()?.takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }

    override suspend fun testConnection(config: ResolvedAgentCallConfig): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (config.hermesBaseUrl.isBlank()) {
                return@withContext false to "Enter your Hermes Gateway URL first."
            }
            val safeBaseUrl = runCatching {
                HermesRpcCodec.validateBaseUrl(config.hermesBaseUrl, allowLoopback = true)
            }.getOrElse { err ->
                return@withContext false to (err.message ?: "Invalid Hermes Gateway URL")
            }
            val safeConfig = config.copy(hermesBaseUrl = safeBaseUrl)
            val (cookieHeader, ticket) = runCatching {
                authenticateBasicIfNeeded(safeConfig)
            }.getOrElse { err ->
                return@withContext false to (err.message ?: "Hermes authentication failed")
            }

            val wsUrl = if (!ticket.isNullOrBlank()) {
                HermesRpcCodec.buildWsUrlWithTicket(safeConfig.hermesBaseUrl, ticket)
            } else {
                HermesRpcCodec.buildWsUrl(safeConfig.hermesBaseUrl)
            }
            val reqBuilder = Request.Builder().url(wsUrl)
            if (!cookieHeader.isNullOrBlank()) {
                reqBuilder.header("Cookie", cookieHeader)
            } else if (safeConfig.hermesToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${safeConfig.hermesToken}")
            }

            val resultDeferred = CompletableDeferred<Pair<Boolean, String>>()
            val probeWs = client.newWebSocket(
                reqBuilder.build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val ev = HermesRpcCodec.parseIncomingFrame(text, null)
                        if (ev is AgentCallEvent.Connected) {
                            val ver = ev.serverVersion?.let { " (v$it)" }.orEmpty()
                            if (!resultDeferred.isCompleted) {
                                resultDeferred.complete(true to "Connected to Hermes Gateway$ver")
                            }
                            webSocket.close(1000, "test-ok")
                        } else if (ev is AgentCallEvent.Error && !resultDeferred.isCompleted) {
                            resultDeferred.complete(false to ev.message)
                            webSocket.close(1000, "test-err")
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (!resultDeferred.isCompleted) {
                            val code = response?.code?.let { "HTTP $it — " }.orEmpty()
                            resultDeferred.complete(false to "$code${t.message ?: t.javaClass.simpleName}")
                        }
                    }
                }
            )

            val wsResult = try {
                withTimeoutOrNull(5_000L) { resultDeferred.await() }
            } finally {
                if (!resultDeferred.isCompleted) {
                    runCatching { probeWs.cancel() }
                } else {
                    runCatching { probeWs.close(1000, null) }
                }
            }
            if (wsResult != null && wsResult.first) {
                return@withContext wsResult
            }

            // Fallback probe for voice-config REST route so operators know HTTP works even if /api/ws failed.
            val restProbe = runCatching {
                val rBuilder = Request.Builder()
                    .url("${safeConfig.hermesBaseUrl}/api/audio/voice-config")
                    .get()
                if (!cookieHeader.isNullOrBlank()) {
                    rBuilder.header("Cookie", cookieHeader)
                } else if (safeConfig.hermesToken.isNotBlank()) {
                    rBuilder.header("Authorization", "Bearer ${safeConfig.hermesToken}")
                }
                restClient.newCall(rBuilder.build()).execute().use { resp ->
                    if (resp.isSuccessful) {
                        false to "Hermes HTTP reachable (voice-config HTTP ${resp.code}), but /api/ws handshake did not emit gateway.ready"
                    } else {
                        false to (wsResult?.second ?: "HTTP ${resp.code} from Hermes Gateway")
                    }
                }
            }.getOrNull()

            restProbe ?: (wsResult ?: (false to "Timed out reaching Hermes Gateway"))
        }

    override suspend fun disconnect() {
        val prev = synchronized(socketLock) {
            connectGeneration++
            val old = activeSocket
            activeSocket = null
            currentTurnId = null
            currentServerTurnId = null
            cancelledTurnIds.clear()
            awaitingCancelledTurnBarrier = false
            old
        }
        activeSessionId = null
        pendingSessionRpcId = null
        sessionCookieHeader = null
        runCatching { prev?.close(1000, "hangup") }
    }

    override fun close() {
        synchronized(socketLock) {
            connectGeneration++
            val old = activeSocket
            activeSocket = null
            currentTurnId = null
            currentServerTurnId = null
            cancelledTurnIds.clear()
            awaitingCancelledTurnBarrier = false
            runCatching { old?.close(1000, "close") }
        }
        synchronized(queueLock) {
            pendingEvents.clear()
        }
        queueSignal.close()
        transportScope.cancel()
    }

    companion object {
        private const val MAX_PENDING_EVENTS = 128
        private const val MAX_COALESCED_DELTA_CHARS = 32_768
        private const val MAX_CANCELLED_TURN_IDS = 32
    }
}
