# Converse with Agent (`AgentCallTransport`) Architecture

Swonal's **Call Agent** feature (`com.swonal.kiosk.agent`) implements a Conduit-style live voice session directly inside `android-kiosk` (Android 6.0 / API 23+) with a pluggable transport interface so additional real-time agent backends can be added cleanly.

## 1. Core Abstraction (`AgentCallTransport`)

All conversational call backends implement `AgentCallTransport` (`AgentCallModels.kt`):

- `connect(config)` — authenticates and opens the live session
- `sendUserText(text, workoutContext)` — submits a user turn (with optional live Tonal telemetry snapshot)
- `cancelActiveTurn()` — supports voice barge-in / interruption
- `synthesizeSpeech(text): ByteArray?` — optional backend TTS audio (returns `null` to fall back to Android `TextToSpeech`)
- `testConnection(config)` — validates reachability from Settings
- `disconnect()` — tears down the session cleanly

`AgentCallManager` consumes `events: SharedFlow<AgentCallEvent>` (`Connecting`, `Connected`, `TurnStarted`, `TextDelta`, `ToolActivity`, `TurnCompleted`, `Error`, `Disconnected`), chunks streamed deltas into sentences via `SentenceChunker`, manages audio ducking (`AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` + `LibrespotAudioBridge.setCoachTtsDucked`), and automatically pauses/resumes offline Vosk STT to avoid echo loops.

### Hardware Safety Boundary
- Before forwarding any spoken utterance to a remote agent, `AgentCallManager` checks `LocalAiCoachEngine.detectVoiceCommand(text)`.
- Explicit motor disengage phrases (`"weight off"`, `"rack it"`, `"kill weight"`, `"emergency stop"`) execute locally against `SwonalRepository.disableWeight()` with zero network latency.
- Remote agents have **no** motor-engagement or weight-setting authority inside a call session.

## 2. Hermes Conduit Transport (`HermesConduitTransport`)

Targets Nous Research **Hermes Agent** gateways over `/api/ws` WebSocket JSON-RPC 2.0:

1. **Authentication (two paths):**
   - **Bearer token:** Connects to `ws(s)://<host>/api/ws` with `Authorization: Bearer <token>` in the HTTP upgrade header (never placed in URL query parameters).
   - **Basic `username:password`:** Signs in via `POST /auth/password-login` (receiving session cookies), mints a single-use ticket via `POST /api/auth/ws-ticket`, and upgrades `ws(s)://<host>/api/ws?ticket=<ticket>` with the session cookie.
   - Public (non-LAN) gateways require `https://` (`wss://`); `http://` is permitted only on RFC1918 LAN / `.local` hosts, and URL query strings/fragments are rejected on base URLs.
2. **Handshake & Session Confirmation:** Waits for `gateway.ready`, sends `client.capabilities` (`server_requests: false`), confirms `session.create` / `session.resume` (`activeSessionId`), and emits `Connected`.
3. **Turns & Barge-In:** Submits turns via `prompt.submit` (`session_id`, `text`) and interrupts on barge-in via `session.interrupt`.
4. **Streaming & Live Tool Status:** Streams `message.delta`, `message.interim`, `tool.start` / `tool.generating` / `tool.complete`, `status.update`, and `message.complete` events into the live transcript and sentence speech queue.
5. **Spoken Output:** Speaks each sentence via `POST /api/audio/speak` (base64 `data_url`) or `POST /v1/audio/speech` (`response_format: "mp3"`) played through `MediaPlayer` (`STREAM_MUSIC`), falling back automatically to Android `TextToSpeech` when server audio is unavailable or `Device TTS` is selected.

## 3. Multi-Vendor Roadmap (Next `AgentCallTransport` Adapters)

| Backend | API / Protocol | Notes |
| :--- | :--- | :--- |
| **OpenAI Live (`openai_live`)** | OpenAI Realtime / Live WebSocket (`gpt-live-1` / `gpt-realtime-*`) | Native full-duplex PCM16 audio + server VAD + tool calling (API key separate from consumer ChatGPT Dots) |
| **xAI Grok Live (`xai_grok_live`)** | xAI Grok Voice Agent WebSocket (`grok-voice-think-fast-1.0`) | Native speech-to-speech with ephemeral client secrets & tool execution |
| **Gemini Live (`gemini_live`)** | Google Gemini Multimodal Live WebSocket | Bidirectional PCM audio streaming + function declarations |
| **Anthropic Claude (`anthropic_cascaded`)** | Cascaded pipeline (Vosk/Deepgram STT → streaming Claude Messages API → streaming TTS) | Anthropic has no native third-party speech-to-speech Realtime API yet |
