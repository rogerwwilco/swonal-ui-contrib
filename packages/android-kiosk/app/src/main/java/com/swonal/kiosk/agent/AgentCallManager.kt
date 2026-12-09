package com.swonal.kiosk.agent

import com.swonal.kiosk.engine.LocalAiCoachEngine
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
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

data class AgentCallUiState(
    val phase: AgentCallPhase = AgentCallPhase.IDLE,
    val backend: AgentBackendType = AgentBackendType.HERMES,
    val sessionId: String = "current",
    val serverVersion: String? = null,
    val activeTool: String? = null,
    val isMuted: Boolean = false,
    val handsFree: Boolean = true,
    val elapsedSeconds: Int = 0,
    val errorMessage: String? = null,
    val transcript: List<CallTranscriptEntry> = emptyList()
)

/**
 * Coordinates a Conduit-style live voice session over an [AgentCallTransport]:
 * - Manages lifecycle, call timer, streaming transcript, and sentence-chunked speech queue
 * - Intercepts explicit safety disengage phrases ("weight off", "rack it", etc.) locally in 0ms
 *   before sending anything over the network; remote agents can never auto-engage motor weight.
 */
class AgentCallManager(
    private val transport: AgentCallTransport,
    private val onLocalSafeDisengage: () -> Unit,
    private val onRequestSpeak: (sentence: String, onFinished: () -> Unit) -> Unit,
    private val onStopSpeaking: () -> Unit,
    private val onListeningStateRequested: (shouldListen: Boolean) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {
    private val _uiState = MutableStateFlow(AgentCallUiState(backend = transport.backend))
    val uiState: StateFlow<AgentCallUiState> = _uiState.asStateFlow()

    private val chunker = SentenceChunker()
    private val speechQueue = ArrayDeque<String>()
    private val entryCounter = AtomicInteger(1)
    private var isSpeakingSentence = false
    private var activeAssistantEntryId: String? = null
    private var activeAssistantTurnId: String? = null
    private var eventJob: Job? = null
    private var connectJob: Job? = null
    private var timerJob: Job? = null
    private var turnCompletedWaitingSpeech = false
    private var resumeListeningAfterLocalSpeech = false
    private var callActive = false
    private val turnEpoch = AtomicInteger(0)
    @Volatile
    private var activeTurnId: String? = null
    @Volatile
    private var acceptingTurnEvents = false

    fun startCall(config: ResolvedAgentCallConfig) {
        if (!config.isConfigured) {
            _uiState.update {
                it.copy(
                    phase = AgentCallPhase.ERROR,
                    backend = config.backend,
                    errorMessage = "${config.backend.displayName} is not configured yet."
                )
            }
            return
        }
        callActive = true
        chunker.clear()
        speechQueue.clear()
        isSpeakingSentence = false
        turnCompletedWaitingSpeech = false
        resumeListeningAfterLocalSpeech = false
        activeAssistantEntryId = null
        activeAssistantTurnId = null
        activeTurnId = null
        acceptingTurnEvents = false
        turnEpoch.incrementAndGet()

        _uiState.value = AgentCallUiState(
            phase = AgentCallPhase.CONNECTING,
            backend = config.backend,
            sessionId = config.hermesSessionId,
            handsFree = config.handsFree
        )

        eventJob?.cancel()
        eventJob = scope.launch {
            transport.events.collect { handleEvent(it) }
        }

        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive && callActive) {
                delay(1000L)
                if (callActive && _uiState.value.phase != AgentCallPhase.CONNECTING) {
                    _uiState.update { it.copy(elapsedSeconds = it.elapsedSeconds + 1) }
                }
            }
        }

        connectJob?.cancel()
        connectJob = scope.launch {
            transport.connect(config)
        }
    }

    fun sendSpokenText(rawText: String, workoutContext: String?, unit: String = "LB") {
        val text = rawText.trim()
        if (text.isEmpty() || !callActive) return

        // Motor safety fast-path: explicit disengage commands execute locally with zero network wait.
        val localCmd = LocalAiCoachEngine.detectVoiceCommand(text, defaultUnit = unit)
        if (localCmd != null && localCmd.type == "set_weight_enabled" && localCmd.enabled == false) {
            onLocalSafeDisengage()
            appendEntry("user", text)
            appendEntry("assistant", "Weight off requested locally.")
            if (!acceptingTurnEvents && _uiState.value.phase == AgentCallPhase.LISTENING) {
                resumeListeningAfterLocalSpeech = true
            }
            enqueueSentence("Weight off requested.")
            return
        }

        // Barge-in if user sends a new utterance while the agent is still speaking
        if (isSpeakingSentence || speechQueue.isNotEmpty()) {
            interruptSpeechAndTurn()
        }

        val myEpoch = turnEpoch.incrementAndGet()
        activeTurnId = null
        acceptingTurnEvents = true
        resumeListeningAfterLocalSpeech = false
        appendEntry("user", text)
        chunker.clear()
        activeAssistantEntryId = null
        activeAssistantTurnId = null
        turnCompletedWaitingSpeech = false
        onListeningStateRequested(false)
        _uiState.update { it.copy(phase = AgentCallPhase.THINKING, activeTool = null, errorMessage = null) }

        scope.launch {
            runCatching {
                transport.sendUserText(text, workoutContext)
            }.onSuccess { sentTurnId ->
                if (turnEpoch.get() == myEpoch && callActive) {
                    activeTurnId = sentTurnId
                }
            }.onFailure { err ->
                if (turnEpoch.get() == myEpoch) {
                    acceptingTurnEvents = false
                    activeTurnId = null
                    _uiState.update {
                        it.copy(
                            phase = AgentCallPhase.ERROR,
                            errorMessage = err.message ?: "Failed to send message"
                        )
                    }
                }
            }
        }
    }

    fun interruptAndListen() {
        if (!callActive) return
        interruptSpeechAndTurn()
        _uiState.update { it.copy(phase = AgentCallPhase.LISTENING, activeTool = null) }
        if (!_uiState.value.isMuted) {
            onListeningStateRequested(true)
        }
    }

    fun toggleMute() {
        val nextMuted = !_uiState.value.isMuted
        _uiState.update { it.copy(isMuted = nextMuted) }
        if (nextMuted) {
            onListeningStateRequested(false)
        } else if (callActive && _uiState.value.phase == AgentCallPhase.LISTENING) {
            onListeningStateRequested(true)
        }
    }

    fun endCall() {
        callActive = false
        acceptingTurnEvents = false
        activeTurnId = null
        turnEpoch.incrementAndGet()
        connectJob?.cancel()
        connectJob = null
        eventJob?.cancel()
        eventJob = null
        timerJob?.cancel()
        timerJob = null
        speechQueue.clear()
        chunker.clear()
        isSpeakingSentence = false
        turnCompletedWaitingSpeech = false
        resumeListeningAfterLocalSpeech = false
        onStopSpeaking()
        onListeningStateRequested(false)
        scope.launch {
            runCatching { transport.disconnect() }
        }
        _uiState.update { it.copy(phase = AgentCallPhase.IDLE, activeTool = null) }
    }

    fun destroy() {
        endCall()
        runCatching { transport.close() }
        scope.cancel()
    }

    private fun interruptSpeechAndTurn() {
        turnEpoch.incrementAndGet()
        acceptingTurnEvents = false
        activeTurnId = null
        speechQueue.clear()
        chunker.clear()
        isSpeakingSentence = false
        turnCompletedWaitingSpeech = false
        resumeListeningAfterLocalSpeech = false
        onStopSpeaking()
        scope.launch {
            runCatching { transport.cancelActiveTurn() }
        }
    }

    private fun handleEvent(ev: AgentCallEvent) {
        if (!callActive) return
        when (ev) {
            is AgentCallEvent.Connecting -> {
                _uiState.update { it.copy(phase = AgentCallPhase.CONNECTING, errorMessage = null) }
            }

            is AgentCallEvent.Connected -> {
                _uiState.update {
                    it.copy(
                        phase = AgentCallPhase.LISTENING,
                        serverVersion = ev.serverVersion,
                        errorMessage = null
                    )
                }
                if (!_uiState.value.isMuted && _uiState.value.handsFree) {
                    onListeningStateRequested(true)
                }
            }

            is AgentCallEvent.TurnStarted -> {
                if (!acceptingTurnEvents) return
                val expected = activeTurnId
                if (expected != null && ev.turnId != expected) return
                activeAssistantTurnId = ev.turnId
                _uiState.update { it.copy(phase = AgentCallPhase.THINKING) }
            }

            is AgentCallEvent.ToolActivity -> {
                if (!acceptingTurnEvents) return
                _uiState.update {
                    it.copy(activeTool = if (ev.active) ev.toolName else null)
                }
            }

            is AgentCallEvent.TextDelta -> {
                if (!acceptingTurnEvents) return
                val expected = activeTurnId
                if (expected != null && ev.turnId != expected) return
                activeAssistantTurnId = ev.turnId
                appendAssistantDelta(ev.delta)
                val sentences = chunker.append(ev.delta)
                sentences.forEach { enqueueSentence(it) }
            }

            is AgentCallEvent.TurnCompleted -> {
                if (!acceptingTurnEvents) return
                val expected = activeTurnId
                if (expected != null && ev.turnId != expected) return
                acceptingTurnEvents = false
                activeTurnId = null
                val entryId = activeAssistantEntryId
                if (entryId != null) {
                    finalizeAssistantEntry(entryId, ev.fullText)
                } else if (ev.fullText.isNotBlank()) {
                    appendEntry("assistant", ev.fullText)
                    chunker.append(ev.fullText).forEach { enqueueSentence(it) }
                }
                chunker.flush()?.let { enqueueSentence(it) }
                activeAssistantEntryId = null
                activeAssistantTurnId = null
                _uiState.update { it.copy(activeTool = null) }

                if (!isSpeakingSentence && speechQueue.isEmpty()) {
                    finishTurnAndResumeMic()
                } else {
                    turnCompletedWaitingSpeech = true
                }
            }

            is AgentCallEvent.Error -> {
                _uiState.update {
                    it.copy(
                        phase = AgentCallPhase.ERROR,
                        activeTool = null,
                        errorMessage = ev.message
                    )
                }
                onListeningStateRequested(false)
            }

            is AgentCallEvent.Disconnected -> {
                if (callActive) {
                    _uiState.update {
                        it.copy(
                            phase = AgentCallPhase.ERROR,
                            activeTool = null,
                            errorMessage = ev.reason ?: "Disconnected from Hermes Gateway"
                        )
                    }
                    onListeningStateRequested(false)
                }
            }
        }
    }

    private fun enqueueSentence(sentence: String) {
        val cleaned = sentence.trim()
        if (cleaned.isEmpty()) return
        speechQueue.addLast(cleaned)
        drainSpeechQueue()
    }

    private fun drainSpeechQueue() {
        if (!callActive || isSpeakingSentence) return
        val next = speechQueue.pollFirst()
        if (next == null) {
            if (turnCompletedWaitingSpeech) {
                turnCompletedWaitingSpeech = false
                resumeListeningAfterLocalSpeech = false
                finishTurnAndResumeMic()
            } else if (resumeListeningAfterLocalSpeech && !acceptingTurnEvents) {
                resumeListeningAfterLocalSpeech = false
                finishTurnAndResumeMic()
            }
            return
        }
        isSpeakingSentence = true
        onListeningStateRequested(false)
        _uiState.update { it.copy(phase = AgentCallPhase.SPEAKING) }
        onRequestSpeak(next) {
            scope.launch {
                isSpeakingSentence = false
                drainSpeechQueue()
            }
        }
    }

    private fun finishTurnAndResumeMic() {
        if (!callActive) return
        _uiState.update { it.copy(phase = AgentCallPhase.LISTENING, activeTool = null) }
        if (!_uiState.value.isMuted && _uiState.value.handsFree) {
            onListeningStateRequested(true)
        }
    }

    private fun appendEntry(role: String, text: String) {
        val entry = CallTranscriptEntry(
            id = "e-${entryCounter.getAndIncrement()}",
            role = role,
            text = text,
            timestampMs = System.currentTimeMillis(),
            isStreaming = false
        )
        _uiState.update { it.copy(transcript = it.transcript + entry) }
    }

    private fun appendAssistantDelta(delta: String) {
        val id = activeAssistantEntryId
        if (id == null) {
            val newId = "e-${entryCounter.getAndIncrement()}"
            activeAssistantEntryId = newId
            val entry = CallTranscriptEntry(
                id = newId,
                role = "assistant",
                text = delta,
                timestampMs = System.currentTimeMillis(),
                isStreaming = true
            )
            _uiState.update { it.copy(transcript = it.transcript + entry) }
            return
        }
        _uiState.update { st ->
            st.copy(
                transcript = st.transcript.map { item ->
                    if (item.id == id) item.copy(text = item.text + delta) else item
                }
            )
        }
    }

    private fun finalizeAssistantEntry(id: String, fullText: String) {
        _uiState.update { st ->
            st.copy(
                transcript = st.transcript.map { item ->
                    if (item.id == id) {
                        item.copy(
                            text = if (fullText.isNotBlank()) fullText else item.text,
                            isStreaming = false
                        )
                    } else {
                        item
                    }
                }
            )
        }
    }
}
