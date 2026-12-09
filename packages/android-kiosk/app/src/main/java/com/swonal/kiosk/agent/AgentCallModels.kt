package com.swonal.kiosk.agent

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.Serializable

enum class AgentBackendType(
    val wireId: String,
    val displayName: String,
    val availableNow: Boolean,
    val roadmapNote: String
) {
    HERMES(
        wireId = "hermes",
        displayName = "Hermes",
        availableNow = true,
        roadmapNote = "Conduit-style WebSocket JSON-RPC (/api/ws) + /v1/audio/speech"
    ),
    OPENAI_LIVE(
        wireId = "openai_live",
        displayName = "OpenAI Live",
        availableNow = false,
        roadmapNote = "OpenAI Realtime / gpt-live-1 WebSocket speech-to-speech"
    ),
    XAI_GROK_LIVE(
        wireId = "xai_grok_live",
        displayName = "Grok Live",
        availableNow = false,
        roadmapNote = "xAI Grok Voice Agent WebSocket (grok-voice-think-fast-1.0)"
    ),
    GEMINI_LIVE(
        wireId = "gemini_live",
        displayName = "Gemini Live",
        availableNow = false,
        roadmapNote = "Gemini Multimodal Live API bidirectional WebSocket audio"
    ),
    ANTHROPIC_CASCADED(
        wireId = "anthropic_cascaded",
        displayName = "Claude",
        availableNow = false,
        roadmapNote = "Cascaded streaming STT -> Claude Messages API -> streaming TTS"
    );

    companion object {
        fun fromWire(wireId: String?): AgentBackendType =
            entries.firstOrNull { it.wireId.equals(wireId?.trim(), ignoreCase = true) } ?: HERMES
    }
}

@Serializable
data class StoredAgentCallConfig(
    val backend: String = AgentBackendType.HERMES.wireId,
    val hermesBaseUrl: String = "",
    val hermesTokenEnc: String? = null,
    val hermesSessionId: String = "current",
    val ttsMode: String = TTS_MODE_HERMES_AUDIO,
    val handsFree: Boolean = true,
    val injectWorkoutContext: Boolean = true
) {
    companion object {
        const val TTS_MODE_HERMES_AUDIO = "hermes_audio"
        const val TTS_MODE_DEVICE_TTS = "device_tts"
    }
}

data class ResolvedAgentCallConfig(
    val backend: AgentBackendType,
    val hermesBaseUrl: String,
    val hermesToken: String,
    val hermesSessionId: String,
    val ttsMode: String,
    val handsFree: Boolean,
    val injectWorkoutContext: Boolean
) {
    val isConfigured: Boolean
        get() = when (backend) {
            AgentBackendType.HERMES -> hermesBaseUrl.isNotBlank()
            else -> false
        }
}

data class PublicAgentCallConfig(
    val backend: AgentBackendType,
    val hermesBaseUrl: String,
    val hasToken: Boolean,
    val tokenHint: String?,
    val hermesSessionId: String,
    val ttsMode: String,
    val handsFree: Boolean,
    val injectWorkoutContext: Boolean
) {
    val isConfigured: Boolean
        get() = backend == AgentBackendType.HERMES && hermesBaseUrl.isNotBlank()
}

enum class AgentCallPhase {
    IDLE,
    CONNECTING,
    LISTENING,
    THINKING,
    SPEAKING,
    ERROR
}

data class CallTranscriptEntry(
    val id: String,
    val role: String,
    val text: String,
    val timestampMs: Long,
    val isStreaming: Boolean = false
)

sealed class AgentCallEvent {
    data object Connecting : AgentCallEvent()
    data class Connected(val serverVersion: String? = null) : AgentCallEvent()
    data class TurnStarted(val turnId: String) : AgentCallEvent()
    data class TextDelta(val turnId: String, val delta: String) : AgentCallEvent()
    data class ToolActivity(val toolName: String, val active: Boolean) : AgentCallEvent()
    data class TurnCompleted(val turnId: String, val fullText: String) : AgentCallEvent()
    data class Error(val message: String, val recoverable: Boolean = true) : AgentCallEvent()
    data class Disconnected(val reason: String? = null) : AgentCallEvent()
}

/**
 * Transport contract shared across Conduit-style Hermes Gateway and upcoming live voice backends
 * (OpenAI Realtime / Live, xAI Grok Voice Agent, Gemini Live, Anthropic cascaded streaming).
 */
interface AgentCallTransport {
    val backend: AgentBackendType
    val events: SharedFlow<AgentCallEvent>

    suspend fun connect(config: ResolvedAgentCallConfig)
    suspend fun sendUserText(text: String, workoutContext: String?): String
    suspend fun cancelActiveTurn()
    suspend fun synthesizeSpeech(text: String): ByteArray?
    suspend fun testConnection(config: ResolvedAgentCallConfig): Pair<Boolean, String>
    suspend fun disconnect()
    fun close() {}
}
