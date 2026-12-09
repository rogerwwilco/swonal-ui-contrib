package com.swonal.kiosk.agent

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.SecretCipher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString

/**
 * Persists Agent Call settings in local SQLite (`agent_call_config_json`) with Android Keystore
 * AES-256-GCM encryption for auth tokens and SSRF-safe URL validation.
 */
class AgentCallConfigStore(
    private val db: SwonalDatabase,
    private val cipher: SecretCipher
) {
    private val configMutex = Mutex()

    suspend fun loadStored(): StoredAgentCallConfig = configMutex.withLock {
        loadStoredLocked()
    }

    private suspend fun loadStoredLocked(): StoredAgentCallConfig {
        val raw = db.getSetting(SETTING_AGENT_CALL) ?: return StoredAgentCallConfig()
        return runCatching { SwonalJson.decodeFromString<StoredAgentCallConfig>(raw) }
            .getOrDefault(StoredAgentCallConfig())
    }

    suspend fun getResolvedConfig(): ResolvedAgentCallConfig = configMutex.withLock {
        resolveLocked(loadStoredLocked())
    }

    private fun resolveLocked(st: StoredAgentCallConfig): ResolvedAgentCallConfig {
        val token = st.hermesTokenEnc?.takeIf { it.isNotBlank() }?.let { cipher.decrypt(it).orEmpty() }.orEmpty()
        return ResolvedAgentCallConfig(
            backend = AgentBackendType.fromWire(st.backend),
            hermesBaseUrl = st.hermesBaseUrl.trim().removeSuffix("/"),
            hermesToken = token,
            hermesSessionId = st.hermesSessionId.trim().ifEmpty { "current" },
            ttsMode = normalizeTtsMode(st.ttsMode),
            handsFree = st.handsFree,
            injectWorkoutContext = st.injectWorkoutContext
        )
    }

    suspend fun getPublicConfig(): PublicAgentCallConfig = configMutex.withLock {
        publicLocked(loadStoredLocked())
    }

    private fun publicLocked(st: StoredAgentCallConfig): PublicAgentCallConfig {
        val resolved = resolveLocked(st)
        return PublicAgentCallConfig(
            backend = resolved.backend,
            hermesBaseUrl = resolved.hermesBaseUrl,
            hasToken = resolved.hermesToken.isNotBlank(),
            tokenHint = if (resolved.hermesToken.length > 4) "••••${resolved.hermesToken.takeLast(4)}" else null,
            hermesSessionId = resolved.hermesSessionId,
            ttsMode = resolved.ttsMode,
            handsFree = resolved.handsFree,
            injectWorkoutContext = resolved.injectWorkoutContext
        )
    }

    suspend fun saveConfig(
        backend: String? = null,
        hermesBaseUrl: String? = null,
        hermesToken: String? = null,
        clearToken: Boolean = false,
        hermesSessionId: String? = null,
        ttsMode: String? = null,
        handsFree: Boolean? = null,
        injectWorkoutContext: Boolean? = null
    ): PublicAgentCallConfig = configMutex.withLock {
        val cur = loadStoredLocked()
        val nextBackend = backend?.let { AgentBackendType.fromWire(it).wireId } ?: cur.backend
        val nextUrl = if (hermesBaseUrl != null) {
            val trimmed = hermesBaseUrl.trim()
            if (trimmed.isEmpty()) "" else HermesRpcCodec.validateBaseUrl(trimmed, allowLoopback = false)
        } else {
            cur.hermesBaseUrl
        }
        val currentNormalizedUrl = cur.hermesBaseUrl.trim().removeSuffix("/")
        val gatewayChanged = hermesBaseUrl != null && nextUrl != currentNormalizedUrl
        val nextTokenEnc = when {
            clearToken -> null
            !hermesToken.isNullOrBlank() -> cipher.encrypt(hermesToken.trim())
            gatewayChanged -> null
            else -> cur.hermesTokenEnc
        }
        val nextSession = hermesSessionId?.trim()?.take(120)?.ifEmpty { "current" } ?: cur.hermesSessionId
        val nextTts = ttsMode?.let(::normalizeTtsMode) ?: normalizeTtsMode(cur.ttsMode)
        val updated = StoredAgentCallConfig(
            backend = nextBackend,
            hermesBaseUrl = nextUrl,
            hermesTokenEnc = nextTokenEnc,
            hermesSessionId = nextSession,
            ttsMode = nextTts,
            handsFree = handsFree ?: cur.handsFree,
            injectWorkoutContext = injectWorkoutContext ?: cur.injectWorkoutContext
        )
        db.setSetting(SETTING_AGENT_CALL, SwonalJson.encodeToString(updated))
        publicLocked(updated)
    }

    private fun normalizeTtsMode(raw: String?): String =
        if (raw == StoredAgentCallConfig.TTS_MODE_DEVICE_TTS) {
            StoredAgentCallConfig.TTS_MODE_DEVICE_TTS
        } else {
            StoredAgentCallConfig.TTS_MODE_HERMES_AUDIO
        }

    companion object {
        const val SETTING_AGENT_CALL = "agent_call_config_json"
    }
}
