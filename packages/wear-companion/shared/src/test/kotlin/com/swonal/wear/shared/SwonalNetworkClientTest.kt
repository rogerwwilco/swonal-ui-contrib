package com.swonal.wear.shared

import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SwonalNetworkClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: SwonalNetworkClient

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = SwonalNetworkClient()
    }

    @AfterEach
    fun tearDown() {
        client.close()
        server.shutdown()
    }

    @Test
    fun `pushHeartRate sends wear_os payload and Bearer token in Authorization header`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))

        val baseUrl = server.url("/").toString().trimEnd('/')
        val res = client.pushHeartRate(
            baseUrl = baseUrl,
            apiToken = "secret-token-123",
            bpm = 148,
            sensorName = "Pixel Watch 5"
        )
        assertTrue(res.isSuccess)

        val recorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/api/heart-rate", recorded.path)
        assertEquals("POST", recorded.method)
        assertEquals("Bearer secret-token-123", recorded.getHeader("Authorization"))
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"bpm\":148"))
        assertTrue(body.contains("\"source\":\"wear_os\""))
        assertTrue(body.contains("\"sensorName\":\"Pixel Watch 5\""))
    }

    @Test
    fun `webSocket receives telemetry and sendDisableWeight sends emergency disable_weight`() {
        val receivedByServer = AtomicReference<String>()
        val msgLatch = CountDownLatch(1)
        val openLatch = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/state" -> MockResponse().setResponseCode(200).setBody(
                    """{"daemonConnected":true,"sessionState":{"activeSessionId":"sess-1","activeExerciseId":"ex-bench"},"exercises":[{"id":"ex-bench","name":"Bench Press"}]}"""
                )
                "/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send("""{"type":"daemon_status","connected":true}""")
                        webSocket.send("""{"type":"session_state","state":{"activeSessionId":"sess-1","activeExerciseId":"ex-bench"}}""")
                        webSocket.send(
                            """{"type":"telemetry","weight_enabled":true,"target_weight_lb":85.0,"applied_resistance_lb":85.0,"rep_count":6,"profile_mode":"eccentric","accessory":"BAR"}"""
                        )
                        openLatch.countDown()
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        receivedByServer.set(text)
                        msgLatch.countDown()
                    }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("/").toString().trimEnd('/')
        client.connect(WearConnectionConfig(baseUrl = baseUrl, apiToken = "tok"))

        assertTrue(openLatch.await(5, TimeUnit.SECONDS))
        // Wait briefly for client listener to process frames
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline && !client.liveState.value.weightEnabled) {
            Thread.sleep(25)
        }

        val state = client.liveState.value
        assertEquals(KioskConnectionStatus.CONNECTED, state.connectionStatus)
        assertTrue(state.weightEnabled)
        assertEquals(85.0, state.appliedResistanceLb)
        assertEquals(6, state.repCount)
        assertEquals("sess-1", state.activeSessionId)

        assertTrue(client.sendDisableWeight())
        assertTrue(msgLatch.await(3, TimeUnit.SECONDS))
        assertEquals("""{"type":"disable_weight"}""", receivedByServer.get())
    }

    @Test
    fun `URL normalization and WebSocket conversion work for http https bare host paths and IPv6`() {
        assertEquals("http://192.168.1.50:53013", normalizeSwonalBaseUrl("192.168.1.50:53013/companion?x=1"))
        assertEquals("ws://192.168.1.50:53013/ws", toSwonalWebSocketUrl("http://192.168.1.50:53013/companion?x=1"))
        assertEquals("wss://tonal.local:53443/ws", toSwonalWebSocketUrl("https://tonal.local:53443"))
        assertEquals("http://[fe80::1]:53013", normalizeSwonalBaseUrl("http://[fe80::1]:53013/"))
        assertEquals("", normalizeSwonalBaseUrl("not a valid url :// ???"))
    }

    @Test
    fun `refuses Bearer token over cleartext HTTP to public internet host`() = runBlocking {
        assertTrue(isSafeForBearerToken("http://192.168.1.10:53013"))
        assertTrue(isSafeForBearerToken("http://tonal.local:53013"))
        assertTrue(isSafeForBearerToken("https://swonal.example.com"))
        assertTrue(!isSafeForBearerToken("http://swonal.example.com"))

        val res = client.pushHeartRate(
            baseUrl = "http://swonal.example.com",
            apiToken = "secret-token",
            bpm = 140
        )
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun `pushHeartRate returns UnauthorizedException on 401`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val baseUrl = server.url("/").toString().trimEnd('/')
        val res = client.pushHeartRate(baseUrl = baseUrl, apiToken = "bad", bpm = 135)
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull() is SwonalNetworkClient.UnauthorizedException)
    }

    @Test
    fun `connect transitions to AUTH_REQUIRED on 401 WebSocket rejection`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(401)
        }
        val baseUrl = server.url("/").toString().trimEnd('/')
        client.connect(WearConnectionConfig(baseUrl = baseUrl, apiToken = "bad"))

        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline &&
            client.liveState.value.connectionStatus != KioskConnectionStatus.AUTH_REQUIRED
        ) {
            Thread.sleep(25)
        }
        assertEquals(KioskConnectionStatus.AUTH_REQUIRED, client.liveState.value.connectionStatus)
    }

    @Test
    fun `sendDisableWeight returns false when disconnected`() {
        assertTrue(!client.sendDisableWeight())
    }

    @Test
    fun `gzip compress and decompress round trip`() {
        val original = """{"workoutId":"w-1","hrSamples":[{"epochMs":1000,"bpm":142}]}""".toByteArray()
        val compressed = gzipCompress(original)
        val restored = gzipDecompress(compressed)
        assertEquals(original.decodeToString(), restored.decodeToString())
    }

    @Test
    fun `stalled WebSocket handshake times out to ERROR and schedules reconnect`() {
        val wsAttempts = AtomicInteger(0)
        val secondAttemptOpened = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/state" -> MockResponse().setResponseCode(200).setBody(
                    """{"daemonConnected":true,"sessionState":{}}"""
                )
                "/ws" -> {
                    val attempt = wsAttempts.incrementAndGet()
                    if (attempt == 1) {
                        // Stall the upgrade handshake indefinitely (simulates half-open LAN TCP / Doze)
                        MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    } else {
                        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                secondAttemptOpened.countDown()
                            }
                        })
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val fastTimeoutClient = SwonalNetworkClient(handshakeTimeoutMs = 250L)
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            fastTimeoutClient.connect(WearConnectionConfig(baseUrl = baseUrl))

            // Must transition from CONNECTING -> ERROR after handshakeTimeoutMs instead of hanging forever
            val errorDeadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < errorDeadline &&
                fastTimeoutClient.liveState.value.connectionStatus != KioskConnectionStatus.ERROR
            ) {
                Thread.sleep(20)
            }
            assertEquals(KioskConnectionStatus.ERROR, fastTimeoutClient.liveState.value.connectionStatus)
            assertTrue(
                fastTimeoutClient.liveState.value.statusMessage.contains("timed out", ignoreCase = true),
                "Expected timeout status message, got: ${fastTimeoutClient.liveState.value.statusMessage}"
            )

            // Scheduled reconnect should fire and establish the WebSocket on attempt 2
            assertTrue(secondAttemptOpened.await(5, TimeUnit.SECONDS), "Expected scheduled reconnect to succeed")
            val connectedDeadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < connectedDeadline &&
                fastTimeoutClient.liveState.value.connectionStatus != KioskConnectionStatus.CONNECTED
            ) {
                Thread.sleep(20)
            }
            assertEquals(KioskConnectionStatus.CONNECTED, fastTimeoutClient.liveState.value.connectionStatus)
            assertTrue(wsAttempts.get() >= 2)
        } finally {
            fastTimeoutClient.close()
        }
    }

    @Test
    fun `ensureConnected reconnects when not CONNECTED and is a no-op when already CONNECTED`() {
        val wsAttempts = AtomicInteger(0)
        val openLatch = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/state" -> MockResponse().setResponseCode(200).setBody(
                    """{"daemonConnected":true,"sessionState":{}}"""
                )
                "/ws" -> {
                    val attempt = wsAttempts.incrementAndGet()
                    if (attempt == 1) {
                        // Fail first attempt immediately so client enters ERROR with backoff
                        MockResponse().setResponseCode(503)
                    } else {
                        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                openLatch.countDown()
                            }
                        })
                    }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val baseUrl = server.url("/").toString().trimEnd('/')
        client.connect(WearConnectionConfig(baseUrl = baseUrl))

        val errorDeadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < errorDeadline &&
            client.liveState.value.connectionStatus != KioskConnectionStatus.ERROR
        ) {
            Thread.sleep(20)
        }
        assertEquals(KioskConnectionStatus.ERROR, client.liveState.value.connectionStatus)

        // Calling ensureConnected() while in ERROR should immediately trigger reconnect without waiting for backoff
        client.ensureConnected()
        assertTrue(openLatch.await(3, TimeUnit.SECONDS), "Expected ensureConnected() to reconnect")

        val connectedDeadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < connectedDeadline &&
            client.liveState.value.connectionStatus != KioskConnectionStatus.CONNECTED
        ) {
            Thread.sleep(20)
        }
        assertEquals(KioskConnectionStatus.CONNECTED, client.liveState.value.connectionStatus)

        // Calling ensureConnected() while already CONNECTED must be a no-op
        val attemptsWhileConnected = wsAttempts.get()
        client.ensureConnected()
        Thread.sleep(150)
        assertEquals(attemptsWhileConnected, wsAttempts.get())
        assertEquals(KioskConnectionStatus.CONNECTED, client.liveState.value.connectionStatus)
    }
}
