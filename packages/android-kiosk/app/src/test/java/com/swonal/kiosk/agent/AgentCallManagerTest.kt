package com.swonal.kiosk.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AgentCallManagerTest {

    private class FakeTransport : AgentCallTransport {
        override val backend: AgentBackendType = AgentBackendType.HERMES
        val mutableEvents = MutableSharedFlow<AgentCallEvent>(extraBufferCapacity = 32)
        override val events: SharedFlow<AgentCallEvent> = mutableEvents.asSharedFlow()
        var turnCounter = 0
        var cancelCalls = 0

        override suspend fun connect(config: ResolvedAgentCallConfig) {
            mutableEvents.tryEmit(AgentCallEvent.Connected("0.16.4"))
        }

        override suspend fun sendUserText(text: String, workoutContext: String?): String {
            val id = "turn-${++turnCounter}"
            mutableEvents.tryEmit(AgentCallEvent.TurnStarted(id))
            return id
        }

        override suspend fun cancelActiveTurn() {
            cancelCalls++
        }

        override suspend fun synthesizeSpeech(text: String): ByteArray? = null
        override suspend fun testConnection(config: ResolvedAgentCallConfig): Pair<Boolean, String> = true to "ok"
        override suspend fun disconnect() = Unit
    }

    private val testConfig = ResolvedAgentCallConfig(
        backend = AgentBackendType.HERMES,
        hermesBaseUrl = "http://192.168.1.50:9119",
        hermesToken = "tok",
        hermesSessionId = "current",
        ttsMode = StoredAgentCallConfig.TTS_MODE_DEVICE_TTS,
        handsFree = true,
        injectWorkoutContext = false
    )

    @Test
    fun `local weight off requests disengage truthfully and resumes hands-free listening`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val transport = FakeTransport()
        var disengageCount = 0
        val spoken = mutableListOf<String>()
        val pendingSpeechCallbacks = mutableListOf<() -> Unit>()
        val listeningStates = mutableListOf<Boolean>()

        val manager = AgentCallManager(
            transport = transport,
            onLocalSafeDisengage = { disengageCount++ },
            onRequestSpeak = { sentence, onDone ->
                spoken += sentence
                pendingSpeechCallbacks += onDone
            },
            onStopSpeaking = {},
            onListeningStateRequested = { listeningStates += it },
            scope = scope
        )

        try {
            manager.startCall(testConfig)
            assertEquals(AgentCallPhase.LISTENING, manager.uiState.value.phase)
            assertEquals(listOf(true), listeningStates)

            manager.sendSpokenText("weight off", null, "LB")
            assertEquals(1, disengageCount)
            assertEquals(AgentCallPhase.SPEAKING, manager.uiState.value.phase)
            assertEquals(listOf("Weight off requested."), spoken)
            assertTrue(manager.uiState.value.transcript.any { it.text == "Weight off requested locally." })
            assertFalse(manager.uiState.value.transcript.any { it.text.contains("turned off", ignoreCase = true) })
            assertEquals(false, listeningStates.last())

            // Finish speaking the local acknowledgement -> mic should automatically resume.
            pendingSpeechCallbacks.removeAt(0).invoke()
            assertEquals(AgentCallPhase.LISTENING, manager.uiState.value.phase)
            assertEquals(true, listeningStates.last())
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }

    @Test
    fun `interrupt while muted transitions to listening so unmuting resumes mic`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val transport = FakeTransport()
        val listeningStates = mutableListOf<Boolean>()

        val manager = AgentCallManager(
            transport = transport,
            onLocalSafeDisengage = {},
            onRequestSpeak = { _, _ -> },
            onStopSpeaking = {},
            onListeningStateRequested = { listeningStates += it },
            scope = scope
        )

        try {
            manager.startCall(testConfig)
            manager.sendSpokenText("How is my form?", null, "LB")
            assertEquals(AgentCallPhase.THINKING, manager.uiState.value.phase)

            manager.toggleMute()
            assertTrue(manager.uiState.value.isMuted)

            manager.interruptAndListen()
            assertEquals(AgentCallPhase.LISTENING, manager.uiState.value.phase)
            assertEquals(1, transport.cancelCalls)
            assertEquals(false, listeningStates.last())

            manager.toggleMute()
            assertFalse(manager.uiState.value.isMuted)
            assertEquals(true, listeningStates.last())
        } finally {
            manager.destroy()
            scope.cancel()
        }
    }
}
