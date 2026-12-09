package com.swonal.kiosk.agent

import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HermesConduitTransportTest {

    private lateinit var server: MockWebServer
    private lateinit var transport: HermesConduitTransport
    private val receivedRpcMethods = CopyOnWriteArrayList<String>()
    private val receivedPromptTexts = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun setUp() {
        receivedRpcMethods.clear()
        receivedPromptTexts.clear()
        server = MockWebServer()
        server.start()
        val testClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
        transport = HermesConduitTransport(httpClientOverride = testClient)
    }

    @AfterEach
    fun tearDown() {
        runBlocking { transport.disconnect() }
        transport.close()
        runCatching { server.shutdown() }
    }

    @Test
    fun `codec builds expected ws url and parses hermes frames`() {
        assertEquals(
            "wss://hermes.example.com/api/ws",
            HermesRpcCodec.buildWsUrl("https://hermes.example.com/")
        )
        assertEquals(
            "ws://192.168.1.10:8765/api/ws",
            HermesRpcCodec.buildWsUrl("http://192.168.1.10:8765")
        )
        assertEquals(
            "wss://10.0.0.10:9119/api/ws?ticket=tkt%201",
            HermesRpcCodec.buildWsUrlWithTicket("https://10.0.0.10:9119/", "tkt 1")
        )
        assertEquals("admin" to "p@ss:word", HermesRpcCodec.parseBasicCredentials("admin:p@ss:word"))
        assertNull(HermesRpcCodec.parseBasicCredentials("plain-bearer-token"))
        assertNull(HermesRpcCodec.parseBasicCredentials(":missing-user"))
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4),
            HermesRpcCodec.decodeAudioDataUrl("data:audio/mpeg;base64,AQIDBA==")
        )
        assertNull(HermesRpcCodec.decodeAudioDataUrl("not-a-data-url"))

        val ready = HermesRpcCodec.parseIncomingFrame(
            """{"jsonrpc":"2.0","method":"gateway.ready","params":{"status":"ok","version":"0.16.4"}}""",
            null
        )
        assertEquals(AgentCallEvent.Connected("0.16.4"), ready)

        val delta = HermesRpcCodec.parseIncomingFrame(
            """{"jsonrpc":"2.0","method":"message.delta","params":{"delta":"Push hard! "}}""",
            "turn-7"
        )
        assertEquals(AgentCallEvent.TextDelta("turn-7", "Push hard! "), delta)

        val toolStart = HermesRpcCodec.parseIncomingFrame(
            """{"jsonrpc":"2.0","method":"tool.start","params":{"name":"get_user_strength_history"}}""",
            "turn-7"
        )
        assertEquals(AgentCallEvent.ToolActivity("get_user_strength_history", true), toolStart)

        val toolGenerating = HermesRpcCodec.parseIncomingFrame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"tool.generating","payload":{"name":"terminal"}}}""",
            "turn-7"
        )
        assertEquals(AgentCallEvent.ToolActivity("terminal", true), toolGenerating)

        val statusUpdate = HermesRpcCodec.parseIncomingFrame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"status.update","payload":{"kind":"process","text":"Loading skill"}}}""",
            "turn-7"
        )
        assertEquals(AgentCallEvent.ToolActivity("Loading skill", true), statusUpdate)

        val interimUnstreamed = HermesRpcCodec.parseIncomingFrame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.interim","payload":{"text":"Checking orders...","already_streamed":false}}}""",
            "turn-7"
        )
        assertEquals(AgentCallEvent.TextDelta("turn-7", "Checking orders..."), interimUnstreamed)

        val interimAlreadyStreamed = HermesRpcCodec.parseIncomingFrame(
            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.interim","payload":{"text":"Checking orders...","already_streamed":true}}}""",
            "turn-7"
        )
        assertNull(interimAlreadyStreamed)

        val done = HermesRpcCodec.parseIncomingFrame(
            """{"jsonrpc":"2.0","method":"message.complete","params":{"text":"Push hard! You hit a PR."}}""",
            "turn-7"
        )
        assertEquals(AgentCallEvent.TurnCompleted("turn-7", "Push hard! You hit a PR."), done)

        assertNull(HermesRpcCodec.parseIncomingFrame("""{"jsonrpc":"2.0","method":{"nested":true}}""", "turn-7"))
        assertNull(HermesRpcCodec.parseIncomingFrame("""{"jsonrpc":"2.0","method":[1,2,3]}""", "turn-7"))
        assertNull(HermesRpcCodec.parseIncomingFrame("""{"jsonrpc":"2.0","method":"event","params":{"type":123}}""", "turn-7"))

        assertThrows(IllegalArgumentException::class.java) {
            HermesRpcCodec.buildWsUrl("https://hermes.example.com?region=west")
        }
        assertThrows(IllegalArgumentException::class.java) {
            HermesRpcCodec.buildWsUrl("https://hermes.example.com/#frag")
        }
        assertThrows(IllegalArgumentException::class.java) {
            HermesRpcCodec.buildWsUrl("http://hermes.example.com")
        }
    }

    @Test
    fun `websocket handshake streams turns, supports cancel, and synthesizes speech`() = runBlocking {
        val observedAuthHeaders = CopyOnWriteArrayList<String>()
        val interruptLatch = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (path.startsWith("/api/ws")) {
                    assertEquals("/api/ws", path)
                    observedAuthHeaders.add(request.getHeader("Authorization").orEmpty())
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"jsonrpc":"2.0","method":"gateway.ready","params":{"version":"0.16.4"}}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = SwonalJson.parseToJsonElement(text).jsonObject
                            val id = obj["id"]?.jsonPrimitive?.content.orEmpty()
                            val method = obj["method"]?.jsonPrimitive?.content.orEmpty()
                            receivedRpcMethods.add(method)
                            if (method == "session.resume" || method == "session.create") {
                                webSocket.send("""{"jsonrpc":"2.0","id":"$id","result":{"session_id":"lift-1"}}""")
                            } else if (method == "prompt.submit") {
                                val promptText = obj["params"]?.jsonObject?.get("text")?.jsonPrimitive?.content.orEmpty()
                                receivedPromptTexts.add(promptText)
                                webSocket.send("""{"jsonrpc":"2.0","method":"tool.start","params":{"name":"get_prs"}}""")
                                webSocket.send("""{"jsonrpc":"2.0","method":"message.delta","params":{"delta":"Looking good! "}}""")
                                webSocket.send("""{"jsonrpc":"2.0","method":"tool.complete","params":{"name":"get_prs"}}""")
                                webSocket.send("""{"jsonrpc":"2.0","method":"message.complete","params":{"text":"Looking good! Add 5 lb."}}""")
                            } else if (method == "session.interrupt") {
                                interruptLatch.countDown()
                                webSocket.close(1000, "cancelled")
                            }
                        }
                    })
                }
                if (path == "/v1/audio/speech") {
                    val bodyStr = request.body.readUtf8()
                    return if (bodyStr.contains("Looking good")) {
                        MockResponse().setResponseCode(200).setBody(Buffer().write(byteArrayOf(1, 2, 3, 4)))
                    } else {
                        MockResponse().setResponseCode(404)
                    }
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().removeSuffix("/")
        val cfg = ResolvedAgentCallConfig(
            backend = AgentBackendType.HERMES,
            hermesBaseUrl = baseUrl,
            hermesToken = "tok-123",
            hermesSessionId = "lift-1",
            ttsMode = StoredAgentCallConfig.TTS_MODE_HERMES_AUDIO,
            handsFree = true,
            injectWorkoutContext = true
        )

        val collected = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000L) {
                transport.events.take(7).toList()
            }
        }

        transport.connect(cfg)
        transport.sendUserText("How did that set look?", "Bench Press, Target 135 lb")
        val events = collected.await()
        transport.cancelActiveTurn()
        assertTrue(interruptLatch.await(3, TimeUnit.SECONDS))
        assertTrue(events.any { it == AgentCallEvent.Connected("0.16.4") })
        assertTrue(events.any { it is AgentCallEvent.ToolActivity && it.toolName == "get_prs" && it.active })
        assertTrue(events.any { it is AgentCallEvent.TextDelta && it.delta == "Looking good! " })
        assertTrue(events.any { it is AgentCallEvent.TurnCompleted && it.fullText == "Looking good! Add 5 lb." })

        assertTrue(receivedRpcMethods.contains("client.capabilities"))
        assertTrue(receivedRpcMethods.contains("session.resume"))
        assertTrue(receivedRpcMethods.contains("prompt.submit"))
        assertTrue(receivedRpcMethods.contains("session.interrupt"))
        assertTrue(receivedPromptTexts.first().contains("Bench Press, Target 135 lb"))
        assertTrue(observedAuthHeaders.contains("Bearer tok-123"))

        val audioOk = transport.synthesizeSpeech("Looking good!")
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), audioOk)

        val audioFallback = transport.synthesizeSpeech("Fallback sentence")
        assertNull(audioFallback)
    }

    @Test
    fun `authenticates basic user pass via password-login and ws-ticket and decodes api audio speak`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/auth/password-login" -> {
                        val body = request.body.readUtf8()
                        if (body.contains("\"username\":\"admin\"") && body.contains("\"password\":\"s3cret\"")) {
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Set-Cookie", "hermes_session=sess123; Path=/; HttpOnly")
                                .setBody("""{"ok":true,"next":"/"}""")
                        } else {
                            MockResponse().setResponseCode(401).setBody("""{"detail":"Invalid credentials"}""")
                        }
                    }
                    path == "/api/auth/ws-ticket" -> {
                        if (request.getHeader("Cookie")?.contains("hermes_session=sess123") == true) {
                            MockResponse().setResponseCode(200).setBody("""{"ticket":"tkt-999","ttl_seconds":30}""")
                        } else {
                            MockResponse().setResponseCode(401)
                        }
                    }
                    path == "/api/ws?ticket=tkt-999" -> {
                        if (request.getHeader("Cookie")?.contains("hermes_session=sess123") != true) {
                            MockResponse().setResponseCode(403)
                        } else {
                            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                                override fun onOpen(webSocket: WebSocket, response: Response) {
                                    webSocket.send(
                                        """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"change_events":true,"heartbeat":true}}}"""
                                    )
                                }

                                override fun onMessage(webSocket: WebSocket, text: String) {
                                    val obj = SwonalJson.parseToJsonElement(text).jsonObject
                                    val id = obj["id"]?.jsonPrimitive?.content.orEmpty()
                                    val method = obj["method"]?.jsonPrimitive?.content.orEmpty()
                                    receivedRpcMethods.add(method)
                                    if (method == "session.create") {
                                        webSocket.send("""{"jsonrpc":"2.0","id":"$id","result":{"session_id":"sess-created-42"}}""")
                                    } else if (method == "prompt.submit") {
                                        val sid = obj["params"]?.jsonObject?.get("session_id")?.jsonPrimitive?.content.orEmpty()
                                        assertEquals("sess-created-42", sid)
                                        webSocket.send(
                                            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"$sid","payload":{"text":"Great lift! "}}}"""
                                        )
                                        webSocket.send(
                                            """{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"$sid","payload":{"text":"Great lift! Keep going."}}}"""
                                        )
                                    }
                                }

                                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                    webSocket.close(1000, null)
                                }
                            })
                        }
                    }
                    path == "/api/audio/speak" -> {
                        if (request.getHeader("Cookie")?.contains("hermes_session=sess123") == true) {
                            MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"ok":true,"data_url":"data:audio/mpeg;base64,AQIDBA==","mime_type":"audio/mpeg"}""")
                        } else {
                            MockResponse().setResponseCode(401)
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().removeSuffix("/")
        val cfg = ResolvedAgentCallConfig(
            backend = AgentBackendType.HERMES,
            hermesBaseUrl = baseUrl,
            hermesToken = "admin:s3cret",
            hermesSessionId = "current",
            ttsMode = StoredAgentCallConfig.TTS_MODE_HERMES_AUDIO,
            handsFree = true,
            injectWorkoutContext = true
        )

        val (ok, msg) = transport.testConnection(cfg)
        assertTrue(ok, msg)
        assertTrue(msg.contains("Connected to Hermes Gateway"), msg)

        val collected = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000L) {
                transport.events.take(5).toList()
            }
        }
        transport.connect(cfg)
        transport.sendUserText("How was that set?", null)
        val events = collected.await()
        assertTrue(events.any { it is AgentCallEvent.Connected })
        assertTrue(events.any { it is AgentCallEvent.TextDelta && it.delta == "Great lift! " })
        assertTrue(events.any { it is AgentCallEvent.TurnCompleted && it.fullText == "Great lift! Keep going." })
        assertTrue(receivedRpcMethods.contains("session.create"))

        val audio = transport.synthesizeSpeech("Great lift!")
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), audio)
    }

    @Test
    fun `testConnection returns failure when ws upgrade fails even if voice-config succeeds`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when (path) {
                    "/api/audio/voice-config" -> MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val baseUrl = server.url("").toString().removeSuffix("/")
        val cfg = ResolvedAgentCallConfig(
            backend = AgentBackendType.HERMES,
            hermesBaseUrl = baseUrl,
            hermesToken = "tok-123",
            hermesSessionId = "current",
            ttsMode = StoredAgentCallConfig.TTS_MODE_HERMES_AUDIO,
            handsFree = true,
            injectWorkoutContext = true
        )
        val (ok, msg) = transport.testConnection(cfg)
        assertFalse(ok)
        assertTrue(msg.contains("Hermes HTTP reachable"), msg)
    }

    @Test
    fun `late correlated and uncorrelated frames from cancelled turn do not corrupt replacement turn`() = runBlocking {
        val promptCount = java.util.concurrent.atomic.AtomicInteger(0)
        val interruptCount = java.util.concurrent.atomic.AtomicInteger(0)
        val turnBReadyLatch = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.startsWith("/api/ws") == true) {
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"jsonrpc":"2.0","method":"gateway.ready","params":{"version":"0.16.4"}}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val obj = SwonalJson.parseToJsonElement(text).jsonObject
                            val id = obj["id"]?.jsonPrimitive?.content.orEmpty()
                            val method = obj["method"]?.jsonPrimitive?.content.orEmpty()
                            when (method) {
                                "session.create" -> {
                                    webSocket.send("""{"jsonrpc":"2.0","id":"$id","result":{"session_id":"sess-race"}}""")
                                }
                                "prompt.submit" -> {
                                    val n = promptCount.incrementAndGet()
                                    if (n == 1) {
                                        // Turn A starts with server-generated turn id "srv-A"
                                        webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"sess-race","payload":{"turn_id":"srv-A"}}}""")
                                    } else if (n == 2) {
                                        // Late frames from cancelled turn A arrive AFTER turn B is submitted:
                                        // 1) correlated late delta + completion for srv-A
                                        webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"sess-race","payload":{"turn_id":"srv-A","text":"STALE-A "}}}""")
                                        webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"sess-race","payload":{"turn_id":"srv-A","text":"STALE-A DONE"}}}""")
                                        // 2) valid turn B stream
                                        webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.start","session_id":"sess-race","payload":{"turn_id":"srv-B"}}}""")
                                        webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","session_id":"sess-race","payload":{"turn_id":"srv-B","text":"Fresh B! "}}}""")
                                        webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"message.complete","session_id":"sess-race","payload":{"turn_id":"srv-B","text":"Fresh B! Complete."}}}""")
                                        turnBReadyLatch.countDown()
                                    }
                                }
                                "session.interrupt" -> {
                                    interruptCount.incrementAndGet()
                                }
                            }
                        }
                    })
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("").toString().removeSuffix("/")
        val cfg = ResolvedAgentCallConfig(
            backend = AgentBackendType.HERMES,
            hermesBaseUrl = baseUrl,
            hermesToken = "tok-123",
            hermesSessionId = "current",
            ttsMode = StoredAgentCallConfig.TTS_MODE_DEVICE_TTS,
            handsFree = true,
            injectWorkoutContext = false
        )

        val collected = CopyOnWriteArrayList<AgentCallEvent>()
        val collectJob = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000L) {
                transport.events.collect { ev ->
                    collected.add(ev)
                    if (ev is AgentCallEvent.TurnCompleted && ev.fullText == "Fresh B! Complete.") {
                        throw kotlinx.coroutines.CancellationException("done")
                    }
                }
            }
        }

        transport.connect(cfg)
        transport.sendUserText("first question", null)
        // Wait briefly for srv-A message.start to bind, then interrupt and send turn B
        kotlinx.coroutines.delay(150L)
        transport.cancelActiveTurn()
        val turnBId = transport.sendUserText("second question", null)

        assertTrue(turnBReadyLatch.await(3, TimeUnit.SECONDS))
        runCatching { collectJob.await() }

        assertFalse(collected.any { it is AgentCallEvent.TextDelta && it.delta.contains("STALE-A") })
        assertFalse(collected.any { it is AgentCallEvent.TurnCompleted && it.fullText.contains("STALE-A") })
        assertTrue(collected.any { it is AgentCallEvent.TextDelta && it.turnId == turnBId && it.delta == "Fresh B! " })
        assertTrue(collected.any { it is AgentCallEvent.TurnCompleted && it.turnId == turnBId && it.fullText == "Fresh B! Complete." })
    }
}
