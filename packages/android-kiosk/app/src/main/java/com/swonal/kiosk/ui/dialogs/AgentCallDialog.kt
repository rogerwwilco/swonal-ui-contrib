package com.swonal.kiosk.ui.dialogs

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.agent.AgentCallManager
import com.swonal.kiosk.agent.AgentCallPhase
import com.swonal.kiosk.agent.AgentCallUiState
import com.swonal.kiosk.agent.HermesConduitTransport
import com.swonal.kiosk.agent.ResolvedAgentCallConfig
import com.swonal.kiosk.audio.OfflineVoiceRecognizer
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.MainActivity
import com.swonal.kiosk.ui.PressFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Conduit-style "Converse with Agent" full-screen call interface.
 *
 * Connects over WebSocket (`/api/ws`) to a Hermes Agent Gateway for persistent multi-turn memory,
 * tool visibility (`tool.start` / `tool.complete`), sentence-chunked spoken output (`/v1/audio/speech`
 * with Android `TextToSpeech` fallback), and hands-free offline Vosk STT with barge-in.
 */
class AgentCallDialog : BaseSwonalDialog() {

    override val isFullScreen: Boolean = true
    override val cancelableOnOutside: Boolean = false

    private var transport: HermesConduitTransport? = null
    private var manager: AgentCallManager? = null
    private var voiceRecognizer: OfflineVoiceRecognizer? = null
    private var voiceJob: Job? = null
    private var speechJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var activeSpeakCallback: (() -> Unit)? = null
    private var audioManager: AudioManager? = null
    private var resolvedConfig: ResolvedAgentCallConfig? = null
    private var lastTranscriptKey: String = ""

    private lateinit var rootView: LinearLayout
    private lateinit var phaseBadge: TextView
    private lateinit var timerBadge: TextView
    private lateinit var toolBadge: TextView
    private lateinit var errorBanner: TextView
    private lateinit var setupCard: LinearLayout
    private lateinit var transcriptScroll: ScrollView
    private lateinit var transcriptContainer: LinearLayout
    private lateinit var muteBtn: TextView
    private lateinit var interruptBtn: TextView
    private lateinit var textInput: EditText

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val st = manager?.uiState?.value
            if (st != null && st.phase == AgentCallPhase.LISTENING && !st.isMuted) {
                startVoiceLoop()
            }
        } else {
            Toast.makeText(
                requireContext(),
                "Microphone permission denied — you can still type messages below",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val d = resources.displayMetrics.density
        audioManager = requireContext().getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        rootView = createFullScreenRoot()

        timerBadge = TextView(requireContext()).apply {
            text = "00:00"
            textSize = 13f
            typeface = SwonalFonts.monoBold(requireContext())
            fontFeatureSettings = "tnum"
            setTextColor(p.accentInk)
            background = p.accentMutedDrawable(d, 10f, 1f, interactive = false)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val weightOffBtn = TextView(requireContext()).apply {
            text = "WEIGHT OFF"
            textSize = 12.5f
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = SwonalFonts.interBlack(requireContext())
            setTextColor(p.criticalText)
            background = p.criticalBannerDrawable(d, 10f, interactive = true)
            setPadding(dp(14), 0, dp(14), 0)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                repo.disableWeight()
                Toast.makeText(requireContext(), "Weight off requested", Toast.LENGTH_SHORT).show()
            }
            minWidth = dp(48)
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                marginStart = dp(10)
            }
        }.also { PressFeedback.attachSingle(it) }
        val settingsBtn = makePillButton("Settings") {
            manager?.endCall()
            dismiss()
            AppSettingsDialog.newInstance(initialTab = 1)
                .show(parentFragmentManager, "app_settings")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                marginStart = dp(10)
            }
        }
        val headerRight = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(timerBadge)
            addView(weightOffBtn)
            addView(settingsBtn)
        }
        rootView.addView(
            createFullScreenHeader(
                titleText = "Converse with Agent",
                subtitleText = "Conduit-style live voice session (Hermes Gateway)",
                rightContent = headerRight
            )
        )

        val contentCol = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(20))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // Status & Tool Bar
        val statusRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = p.surfaceCardDrawable(d, 16f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        phaseBadge = TextView(requireContext()).apply {
            text = "CONNECTING"
            textSize = 13f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.accentTextColor)
            background = p.accentPillDrawable(d, 10f, interactive = false)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        statusRow.addView(phaseBadge)

        toolBadge = TextView(requireContext()).apply {
            text = ""
            textSize = 12f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.warningText)
            background = p.warningPillDrawable(d, 8f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) }
        }
        statusRow.addView(toolBadge)
        statusRow.addView(View(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        })
        statusRow.addView(TextView(requireContext()).apply {
            text = "Safety: \"Weight off\" always cuts locally"
            textSize = 11.5f
            setTextColor(p.textMuted)
        })
        contentCol.addView(statusRow)

        errorBanner = TextView(requireContext()).apply {
            textSize = 13f
            setTextColor(p.criticalText)
            background = p.criticalBannerDrawable(d, 12f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        contentCol.addView(errorBanner)

        // Setup prompt card if Hermes URL not configured yet
        setupCard = createSurfaceCard(20).apply {
            visibility = View.GONE
            addView(makeCardHeading(
                "Connect Your Hermes Gateway",
                "Enter your Hermes Gateway URL & optional Bearer token in AI Coach Settings to start a live Conduit-style call."
            ))
            addView(makeAccentButton("Open Agent Call Settings") {
                manager?.endCall()
                dismiss()
                AppSettingsDialog.newInstance(initialTab = 1)
                    .show(parentFragmentManager, "app_settings")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
            })
        }
        contentCol.addView(setupCard)

        // Transcript Stream
        transcriptContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        transcriptScroll = ScrollView(requireContext()).apply {
            isFillViewport = true
            background = p.recessedStripDrawable(d, 16f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = dp(12)
            }
            addView(transcriptContainer)
        }
        contentCol.addView(transcriptScroll)

        // Text input row (always available alongside hands-free mic)
        val inputRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        textInput = makeInput("Say or type anything to your agent...").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) }
        }
        val sendBtn = makeAccentButton("Send") {
            val txt = textInput.text.toString().trim()
            if (txt.isNotEmpty()) {
                textInput.setText("")
                sendWithWorkoutContext(txt)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46))
        }
        inputRow.addView(textInput)
        inputRow.addView(sendBtn)
        contentCol.addView(inputRow)

        // Call Action Deck: Mute | Interrupt / Speak | Hang Up
        val controlsRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        muteBtn = makePillButton("Mute Mic") {
            manager?.toggleMute()
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(10) }
        }
        interruptBtn = makePillButton("Tap to Speak", active = true) {
            ensureMicOrRequestAndListen()
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1.3f).apply { marginEnd = dp(10) }
        }
        val hangUpBtn = TextView(requireContext()).apply {
            text = "End Call"
            textSize = 14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            typeface = SwonalFonts.interBlack(requireContext())
            setTextColor(p.criticalText)
            background = p.criticalBannerDrawable(d, 12f, interactive = true)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                manager?.endCall()
                dismiss()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f)
        }.also { PressFeedback.attachSingle(it) }

        controlsRow.addView(muteBtn)
        controlsRow.addView(interruptBtn)
        controlsRow.addView(hangUpBtn)
        contentCol.addView(controlsRow)

        rootView.addView(contentCol)

        initTts()
        initCallSession()

        return rootView
    }

    private fun initTts() {
        tts = TextToSpeech(requireContext()) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                tts?.language = Locale.US
                tts?.setSpeechRate(1.04f)
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
            }
        }
    }

    private fun initCallSession() {
        (activity as? MainActivity)?.pauseInlineVoiceForCall()
        val hermesTransport = HermesConduitTransport(app.tlsConfig)
        transport = hermesTransport
        val callManager = AgentCallManager(
            transport = hermesTransport,
            onLocalSafeDisengage = {
                repo.disableWeight()
            },
            onRequestSpeak = { sentence, onFinished ->
                speakSentence(sentence, onFinished)
            },
            onStopSpeaking = {
                stopAllAudioPlayback()
            },
            onListeningStateRequested = { shouldListen ->
                if (!isAdded) return@AgentCallManager
                if (shouldListen) {
                    ensureMicOrRequestAndListen()
                } else {
                    stopVoiceLoop()
                }
            }
        )
        manager = callManager

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                callManager.uiState.collect { st ->
                    renderCallUi(st)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            val cfg = repo.agentCallConfigStore.getResolvedConfig()
            resolvedConfig = cfg
            if (!isAdded) return@launch
            if (!cfg.isConfigured) {
                setupCard.visibility = View.VISIBLE
                phaseBadge.text = "SETUP NEEDED"
            } else {
                setupCard.visibility = View.GONE
                callManager.startCall(cfg)
            }
        }
    }

    private fun renderCallUi(st: AgentCallUiState) {
        if (!isAdded) return
        val p = palette
        val d = resources.displayMetrics.density

        val mins = st.elapsedSeconds / 60
        val secs = st.elapsedSeconds % 60
        timerBadge.text = String.format(Locale.US, "%02d:%02d", mins, secs)

        when (st.phase) {
            AgentCallPhase.IDLE -> {
                phaseBadge.text = "IDLE"
                phaseBadge.background = p.elevatedPillDrawable(d, 10f, interactive = false)
                phaseBadge.setTextColor(p.textMuted)
            }
            AgentCallPhase.CONNECTING -> {
                phaseBadge.text = "CONNECTING..."
                phaseBadge.background = p.warningPillDrawable(d, 10f)
                phaseBadge.setTextColor(p.warningText)
            }
            AgentCallPhase.LISTENING -> {
                phaseBadge.text = if (st.isMuted) "MUTED" else "LISTENING"
                phaseBadge.background = if (st.isMuted) {
                    p.elevatedPillDrawable(d, 10f, interactive = false)
                } else {
                    p.successPillDrawable(d, 10f, interactive = false)
                }
                phaseBadge.setTextColor(if (st.isMuted) p.textMuted else p.successText)
            }
            AgentCallPhase.THINKING -> {
                phaseBadge.text = "THINKING"
                phaseBadge.background = p.accentMutedDrawable(d, 10f, 1f, interactive = false)
                phaseBadge.setTextColor(p.accentInk)
            }
            AgentCallPhase.SPEAKING -> {
                phaseBadge.text = "SPEAKING"
                phaseBadge.background = p.accentPillDrawable(d, 10f, interactive = false)
                phaseBadge.setTextColor(p.accentTextColor)
            }
            AgentCallPhase.ERROR -> {
                phaseBadge.text = "DISCONNECTED"
                phaseBadge.background = p.criticalBannerDrawable(d, 10f)
                phaseBadge.setTextColor(p.criticalText)
            }
        }

        if (!st.activeTool.isNullOrBlank()) {
            toolBadge.text = "Tool: ${st.activeTool}"
            toolBadge.visibility = View.VISIBLE
        } else {
            toolBadge.visibility = View.GONE
        }

        if (!st.errorMessage.isNullOrBlank()) {
            errorBanner.text = st.errorMessage
            errorBanner.visibility = View.VISIBLE
        } else {
            errorBanner.visibility = View.GONE
        }

        muteBtn.text = if (st.isMuted) "Unmute Mic" else "Mute Mic"
        muteBtn.background = if (st.isMuted) p.warningPillDrawable(d, 12f) else p.elevatedPillDrawable(d, 12f)
        muteBtn.setTextColor(if (st.isMuted) p.warningText else p.textPrimary)

        interruptBtn.text = if (st.phase == AgentCallPhase.SPEAKING || st.phase == AgentCallPhase.THINKING) {
            "Interrupt & Speak"
        } else {
            "Tap to Speak"
        }

        val tKey = st.transcript.joinToString("|") { "${it.id}:${it.text.length}:${it.isStreaming}" }
        if (tKey != lastTranscriptKey) {
            lastTranscriptKey = tKey
            renderTranscript(st)
        }
    }

    private fun renderTranscript(st: AgentCallUiState) {
        val p = palette
        val d = resources.displayMetrics.density
        transcriptContainer.removeAllViews()
        if (st.transcript.isEmpty()) {
            transcriptContainer.addView(TextView(requireContext()).apply {
                text = "Connected to ${st.backend.displayName}. Start speaking or send a message below."
                textSize = 14f
                setTextColor(p.textMuted)
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            return
        }
        st.transcript.forEach { entry ->
            val isUser = entry.role == "user"
            val card = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = if (isUser) {
                    p.accentMutedDrawable(d, 12f, 1f, interactive = false)
                } else {
                    p.elevatedPillDrawable(d, 12f, interactive = false)
                }
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(8)
                    if (isUser) marginStart = dp(48) else marginEnd = dp(48)
                }
            }
            card.addView(TextView(requireContext()).apply {
                text = if (isUser) "YOU" else st.backend.displayName.uppercase(Locale.US)
                textSize = 10.5f
                typeface = SwonalFonts.monoBold(requireContext())
                setTextColor(if (isUser) p.accentInk else p.textMuted)
            })
            card.addView(TextView(requireContext()).apply {
                text = entry.text + if (entry.isStreaming) " ▍" else ""
                textSize = 14.5f
                setTextColor(p.textPrimary)
                setLineSpacing(dpf(2f), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3) }
            })
            transcriptContainer.addView(card)
        }
        transcriptScroll.post {
            transcriptScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun sendWithWorkoutContext(text: String) {
        val ui = repo.uiStateFlow.value
        val unit = ui.activeUnit
        val ctxString = if (resolvedConfig?.injectWorkoutContext != false) {
            val t = repo.telemetryFlow.value
            val vbt = repo.vbtFlow.value
            listOfNotNull(
                ui.activeUser?.let { "Lifter ${it.name} ($unit)" },
                ui.activeExercise?.let { "Exercise ${it.name}" },
                "Target ${Units.formatCompactWeight(t.targetWeightLb, unit)} $unit",
                "Mode ${t.profileMode}",
                if (t.weightEnabled) "Weight ENGAGED" else "Weight OFF",
                if (t.repCount > 0) "Reps ${t.repCount}" else null,
                if (vbt.velocityDropPct > 0) "Velocity drop ${vbt.velocityDropPct.toInt()}%" else null
            ).joinToString(", ")
        } else {
            null
        }
        manager?.sendSpokenText(text, ctxString, unit)
    }

    private fun ensureMicOrRequestAndListen() {
        val st = manager?.uiState?.value
        if (st?.phase == AgentCallPhase.SPEAKING || st?.phase == AgentCallPhase.THINKING) {
            manager?.interruptAndListen()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startVoiceLoop()
    }

    private fun startVoiceLoop() {
        if (!isAdded || manager?.uiState?.value?.isMuted == true) return
        val recognizer = voiceRecognizer ?: OfflineVoiceRecognizer(
            requireContext().applicationContext,
            app.tlsConfig
        ).also { voiceRecognizer = it }
        if (recognizer.isListening) return

        voiceJob?.cancel()
        voiceJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                recognizer.startListening(
                    onProgress = { msg ->
                        activity?.runOnUiThread {
                            if (isAdded) {
                                toolBadge.text = msg
                                toolBadge.visibility = View.VISIBLE
                                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onUtterance = { spoken ->
                        activity?.runOnUiThread {
                            if (isAdded) {
                                sendWithWorkoutContext(spoken)
                            }
                        }
                    },
                    onError = { err ->
                        activity?.runOnUiThread {
                            if (isAdded) {
                                errorBanner.text = "Mic error: $err"
                                errorBanner.visibility = View.VISIBLE
                                Toast.makeText(requireContext(), "Mic: $err", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                )
                if (isAdded && manager?.uiState?.value?.activeTool.isNullOrBlank()) {
                    toolBadge.visibility = View.GONE
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                activity?.runOnUiThread {
                    if (isAdded) {
                        val msg = "Mic error: ${t.message ?: t.javaClass.simpleName}"
                        errorBanner.text = msg
                        errorBanner.visibility = View.VISIBLE
                        Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun stopVoiceLoop() {
        voiceJob?.cancel()
        voiceJob = null
        runCatching { voiceRecognizer?.stopListening() }
    }

    private fun speakSentence(sentence: String, onFinished: () -> Unit) {
        val ctx = context ?: run {
            onFinished()
            return
        }
        if (repo.uiStateFlow.value.soundMuted) {
            onFinished()
            return
        }

        val completed = AtomicBoolean(false)
        fun finishOnce() {
            if (completed.compareAndSet(false, true)) {
                activeSpeakCallback = null
                abandonFocusAndUnduck()
                onFinished()
            }
        }
        activeSpeakCallback = { finishOnce() }

        requestTransientDuckFocus()

        speechJob?.cancel()
        speechJob = viewLifecycleOwner.lifecycleScope.launch {
            val mp3Bytes = runCatching { transport?.synthesizeSpeech(sentence) }.getOrNull()
            if (!isAdded) {
                finishOnce()
                return@launch
            }
            if (mp3Bytes != null && mp3Bytes.isNotEmpty()) {
                val played = playMp3Bytes(ctx, mp3Bytes) { finishOnce() }
                if (played) return@launch
            }
            speakViaAndroidTts(ctx, sentence) { finishOnce() }
        }
    }

    private suspend fun playMp3Bytes(ctx: Context, bytes: ByteArray, onDone: () -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            val tmpFile = File.createTempFile("hermes_tts_", ".mp3", ctx.cacheDir)
            runCatching {
                tmpFile.writeBytes(bytes)
            }.onFailure {
                tmpFile.delete()
                return@withContext false
            }

            withContext(Dispatchers.Main) {
                runCatching {
                    releaseMediaPlayer()
                    val mp = MediaPlayer().apply {
                        setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        setDataSource(tmpFile.absolutePath)
                        setOnCompletionListener {
                            releaseMediaPlayer()
                            tmpFile.delete()
                            onDone()
                        }
                        setOnErrorListener { _, _, _ ->
                            releaseMediaPlayer()
                            tmpFile.delete()
                            onDone()
                            true
                        }
                        prepare()
                        start()
                    }
                    mediaPlayer = mp
                    true
                }.getOrElse {
                    tmpFile.delete()
                    false
                }
            }
        }

    private fun speakViaAndroidTts(ctx: Context, text: String, onDone: () -> Unit) {
        val engine = tts
        if (!ttsReady || engine == null) {
            onDone()
            return
        }
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                am.mode = AudioManager.MODE_NORMAL
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol * 0.6f).toInt().coerceAtLeast(1), 0)
                }
            }
        }
        val uttId = "agent_call_${System.currentTimeMillis()}"
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                if (utteranceId == uttId) onDone()
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId == uttId) onDone()
            }
        })
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val res = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId)
        if (res != TextToSpeech.SUCCESS) {
            onDone()
        }
    }

    private fun stopAllAudioPlayback() {
        speechJob?.cancel()
        speechJob = null
        releaseMediaPlayer()
        runCatching { tts?.stop() }
        activeSpeakCallback?.invoke()
        activeSpeakCallback = null
        abandonFocusAndUnduck()
    }

    private fun releaseMediaPlayer() {
        runCatching {
            mediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        }
        mediaPlayer = null
    }

    @Suppress("DEPRECATION")
    private fun requestTransientDuckFocus() {
        runCatching { app.librespotAudioBridge.setCoachTtsDucked(true) }
        runCatching {
            audioManager?.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonFocusAndUnduck() {
        runCatching { app.librespotAudioBridge.setCoachTtsDucked(false) }
        runCatching { audioManager?.abandonAudioFocus(null) }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        stopVoiceLoop()
        runCatching { voiceRecognizer?.close() }
        voiceRecognizer = null
        stopAllAudioPlayback()
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
        manager?.destroy()
        manager = null
        transport = null
    }
}
