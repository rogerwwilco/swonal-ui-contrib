package com.swonal.kiosk.agent

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.util.Base64Compat
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * JSON-RPC 2.0 wire encoder/decoder for the Hermes Gateway WebSocket protocol (`hermes-gateway-v1`).
 */
object HermesRpcCodec {

    fun validateBaseUrl(rawUrl: String, allowLoopback: Boolean = true): String {
        val sanitized = UrlSecurity.sanitizeExternalUrl(rawUrl, allowLoopback = allowLoopback)
        if (sanitized.isEmpty()) {
            throw IllegalArgumentException("Hermes Gateway URL is required")
        }
        val parsed = runCatching { URL(sanitized) }.getOrNull()
            ?: throw IllegalArgumentException("Hermes Gateway URL must be a valid http:// or https:// URL")
        if (parsed.query != null || parsed.ref != null || sanitized.contains('?') || sanitized.contains('#')) {
            throw IllegalArgumentException("Hermes Gateway URL must not contain query parameters or fragments")
        }
        val proto = parsed.protocol.lowercase(Locale.US)
        val host = parsed.host.orEmpty()
        if (proto != "https" && !SwonalPreferences.isLoopbackOrPrivateHost(host)) {
            throw IllegalArgumentException("Public Hermes Gateway URLs must use https:// (http:// is allowed only on LAN/private hosts)")
        }
        return sanitized
    }

    fun buildWsUrl(baseUrl: String): String {
        val validated = validateBaseUrl(baseUrl, allowLoopback = true)
        val wsBase = when {
            validated.startsWith("https://", ignoreCase = true) -> "wss://" + validated.substring(8)
            validated.startsWith("http://", ignoreCase = true) -> "ws://" + validated.substring(7)
            else -> validated
        }
        return "$wsBase/api/ws"
    }

    fun buildWsUrlWithTicket(baseUrl: String, ticket: String): String {
        val validated = validateBaseUrl(baseUrl, allowLoopback = true)
        val wsBase = when {
            validated.startsWith("https://", ignoreCase = true) -> "wss://" + validated.substring(8)
            validated.startsWith("http://", ignoreCase = true) -> "ws://" + validated.substring(7)
            else -> validated
        }
        val encoded = URLEncoder.encode(ticket, "UTF-8").replace("+", "%20")
        return "$wsBase/api/ws?ticket=$encoded"
    }

    fun parseBasicCredentials(rawToken: String): Pair<String, String>? {
        val trimmed = rawToken.trim()
        val idx = trimmed.indexOf(':')
        if (idx <= 0 || idx >= trimmed.length - 1) return null
        val user = trimmed.substring(0, idx).trim()
        val pass = trimmed.substring(idx + 1)
        if (user.isEmpty() || pass.isEmpty()) return null
        return user to pass
    }

    fun decodeAudioDataUrl(dataUrl: String?): ByteArray? {
        val raw = dataUrl?.trim()?.takeIf { it.startsWith("data:", ignoreCase = true) } ?: return null
        val commaIdx = raw.indexOf(',')
        if (commaIdx <= 0 || commaIdx >= raw.length - 1) return null
        val header = raw.substring(0, commaIdx).lowercase()
        if (!header.contains(";base64")) return null
        val payload = raw.substring(commaIdx + 1)
        return runCatching { Base64Compat.decode(payload) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun buildCapabilitiesRequest(id: String): String =
        SwonalJson.encodeToString(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "client.capabilities")
                put(
                    "params",
                    buildJsonObject {
                        put("server_requests", false)
                    }
                )
            }
        )

    fun buildSessionCreateRequest(id: String): String =
        SwonalJson.encodeToString(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "session.create")
                put(
                    "params",
                    buildJsonObject {
                        put("source", "swonal")
                    }
                )
            }
        )

    fun buildSessionResumeRequest(id: String, sessionId: String): String =
        SwonalJson.encodeToString(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "session.resume")
                put(
                    "params",
                    buildJsonObject {
                        put("session_id", sessionId)
                    }
                )
            }
        )

    fun buildSessionInterruptRequest(id: String, sessionId: String): String =
        SwonalJson.encodeToString(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "session.interrupt")
                put(
                    "params",
                    buildJsonObject {
                        put("session_id", sessionId.ifBlank { "current" })
                    }
                )
            }
        )

    fun extractSessionIdFromResult(raw: String, expectedId: String?): String? {
        if (expectedId.isNullOrBlank()) return null
        return runCatching {
            val obj = SwonalJson.parseToJsonElement(raw) as? JsonObject ?: return null
            if (obj["id"].asStringOrNull() != expectedId) return null
            val res = obj["result"] as? JsonObject ?: return null
            res["session_id"].asStringOrNull()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun isRpcErrorForId(raw: String, expectedId: String?): Boolean {
        if (expectedId.isNullOrBlank()) return false
        return runCatching {
            val obj = SwonalJson.parseToJsonElement(raw) as? JsonObject ?: return false
            obj["id"].asStringOrNull() == expectedId && obj["error"] is JsonObject
        }.getOrDefault(false)
    }

    fun buildPromptSubmitRequest(id: String, sessionId: String, text: String): String =
        SwonalJson.encodeToString(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "prompt.submit")
                put(
                    "params",
                    buildJsonObject {
                        put("session_id", sessionId.ifBlank { "current" })
                        put("text", text)
                    }
                )
            }
        )

    fun buildPromptCancelRequest(id: String, sessionId: String): String =
        SwonalJson.encodeToString(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "prompt.cancel")
                put(
                    "params",
                    buildJsonObject {
                        put("session_id", sessionId.ifBlank { "current" })
                    }
                )
            }
        )

    fun extractExplicitTurnId(raw: String): String? = runCatching {
        val obj = SwonalJson.parseToJsonElement(raw) as? JsonObject ?: return null
        val method = obj["method"].asStringOrNull() ?: return null
        val params = obj["params"] as? JsonObject
        val paramsType = params?.get("type").asStringOrNull()
        val eventData = if (method == "event" && paramsType != null) {
            (params?.get("payload") as? JsonObject) ?: params
        } else {
            params
        }
        eventData?.get("turn_id").asStringOrNull()
            ?: eventData?.get("id").asStringOrNull()
    }.getOrNull()

    fun parseIncomingFrame(raw: String, currentTurnId: String?): AgentCallEvent? = runCatching {
        val obj = SwonalJson.parseToJsonElement(raw) as? JsonObject ?: return null

        val errObj = obj["error"] as? JsonObject
        if (errObj != null) {
            val msg = errObj["message"].asStringOrNull()?.takeIf { it.isNotBlank() }
                ?: "Hermes gateway error"
            return AgentCallEvent.Error(msg, recoverable = true)
        }

        val method = obj["method"].asStringOrNull() ?: return null
        val params = obj["params"] as? JsonObject

        // Hermes wraps all server notifications inside `method: "event"` with `params.type` and `params.payload`.
        val eventName: String
        val eventData: JsonObject?
        val wrappedSessionId: String?
        val paramsType = params?.get("type").asStringOrNull()
        if (method == "event" && paramsType != null) {
            eventName = paramsType
            eventData = (params?.get("payload") as? JsonObject) ?: params
            wrappedSessionId = params?.get("session_id").asStringOrNull()
        } else {
            eventName = method
            eventData = params
            wrappedSessionId = params?.get("session_id").asStringOrNull()
        }

        when (eventName) {
            "gateway.ready" -> {
                val version = eventData?.get("version").asStringOrNull()
                AgentCallEvent.Connected(serverVersion = version)
            }

            "message.start", "turn.start", "prompt.started" -> {
                val turnId = extractTurnId(eventData, wrappedSessionId ?: currentTurnId)
                AgentCallEvent.TurnStarted(turnId)
            }

            "message.delta", "assistant.delta", "text.delta" -> {
                val delta = eventData?.get("delta").asStringOrNull()
                    ?: eventData?.get("text").asStringOrNull()
                    ?: eventData?.get("content").asStringOrNull()
                    ?: return null
                if (delta.isEmpty()) return null
                val turnId = extractTurnId(eventData, wrappedSessionId ?: currentTurnId)
                AgentCallEvent.TextDelta(turnId = turnId, delta = delta)
            }

            "tool.start", "tool.generating" -> {
                val tool = eventData?.get("name").asStringOrNull()
                    ?: eventData?.get("tool").asStringOrNull()
                    ?: "tool"
                AgentCallEvent.ToolActivity(toolName = tool, active = true)
            }

            "tool.complete", "tool.end" -> {
                val tool = eventData?.get("name").asStringOrNull()
                    ?: eventData?.get("tool").asStringOrNull()
                    ?: "tool"
                AgentCallEvent.ToolActivity(toolName = tool, active = false)
            }

            "status.update" -> {
                val statusText = eventData?.get("text").asStringOrNull()?.trim().orEmpty()
                if (statusText.isEmpty()) null
                else AgentCallEvent.ToolActivity(toolName = statusText, active = true)
            }

            "message.interim" -> {
                val alreadyStreamed = eventData?.get("already_streamed").asBooleanOrNull() == true
                val text = eventData?.get("text").asStringOrNull()?.takeIf { it.isNotBlank() }
                if (alreadyStreamed || text == null) null
                else AgentCallEvent.TextDelta(
                    turnId = extractTurnId(eventData, wrappedSessionId ?: currentTurnId),
                    delta = text
                )
            }

            "message.complete", "turn.complete", "prompt.complete" -> {
                val fullText = eventData?.get("text").asStringOrNull()
                    ?: eventData?.get("content").asStringOrNull()
                    ?: ""
                val turnId = extractTurnId(eventData, wrappedSessionId ?: currentTurnId)
                AgentCallEvent.TurnCompleted(turnId = turnId, fullText = fullText)
            }

            "error", "gateway.error" -> {
                val msg = eventData?.get("message").asStringOrNull() ?: "Hermes gateway error"
                AgentCallEvent.Error(message = msg, recoverable = true)
            }

            else -> null
        }
    }.getOrNull()

    private fun extractTurnId(params: JsonObject?, fallback: String?): String =
        params?.get("turn_id").asStringOrNull()
            ?: params?.get("id").asStringOrNull()
            ?: fallback
            ?: "turn"

    private fun JsonElement?.asStringOrNull(): String? {
        val prim = this as? JsonPrimitive ?: return null
        return if (prim.isString) prim.content else null
    }

    private fun JsonElement?.asBooleanOrNull(): Boolean? {
        val prim = this as? JsonPrimitive ?: return null
        return prim.booleanOrNull
    }
}
