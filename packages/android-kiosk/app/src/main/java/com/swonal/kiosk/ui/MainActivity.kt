package com.swonal.kiosk.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Outline
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import com.swonal.kiosk.model.User
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import coil.load
import com.swonal.kiosk.BuildConfig
import com.swonal.kiosk.R
import com.swonal.kiosk.SwonalApp
import com.swonal.kiosk.audio.SwonalSoundEngine
import com.swonal.kiosk.databinding.ActivityKioskBinding
import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.ArmAlignmentHelper
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.AutoCompleteSetTimer
import com.swonal.kiosk.model.ArmAlignmentStatus
import com.swonal.kiosk.model.ArmPositions
import com.swonal.kiosk.model.ArmSetupDiagram
import com.swonal.kiosk.model.ArmSetupDiagramState
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.SymmetryStatus
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.VbtMetrics
import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.ui.dialogs.StockLayoutDialog
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayout
import com.swonal.kiosk.model.WeightOffGate
import com.swonal.kiosk.model.WorkoutLayoutGate
import com.swonal.kiosk.model.PrHit
import com.swonal.kiosk.model.RepAdjustPolicy
import com.swonal.kiosk.model.SidesLabel
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutSession
import kotlinx.serialization.encodeToString
import com.swonal.kiosk.net.KioskEffect
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.net.MISSING_EXERCISE_HINT
import com.swonal.kiosk.net.MISSING_EXERCISE_TITLE
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.net.TelemetryDisplayMode
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.dialogs.AppDrawerDialog
import com.swonal.kiosk.ui.dialogs.AuthLockDialog
import com.swonal.kiosk.ui.dialogs.CoachPromptDialog
import com.swonal.kiosk.ui.dialogs.CompanionQrDialog
import com.swonal.kiosk.ui.dialogs.DiagnosticsDialog
import com.swonal.kiosk.ui.dialogs.MusicPickerDialog
import com.swonal.kiosk.ui.dialogs.PostWorkoutSummaryDialog
import com.swonal.kiosk.ui.dialogs.RepCountDialog
import com.swonal.kiosk.ui.dialogs.showRepPromptClosedNotice
import com.swonal.kiosk.ui.dialogs.SafetyDisclaimerDialog
import com.swonal.kiosk.ui.dialogs.SwocialDialog
import com.swonal.kiosk.ui.dialogs.WeightKeypadDialog
import com.swonal.kiosk.ui.dialogs.WorkoutLibraryDialog
import com.swonal.kiosk.ui.history.PrCelebrationOverlay
import com.swonal.kiosk.ui.history.SummaryQueue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/** [MainActivity.renderArmAlignmentBadgeIfChanged] target key while there is no active exercise. */
private const val NO_ARM_TARGET_KEY = "no-exercise"

class MainActivity : AppCompatActivity() {

    internal lateinit var stockElements: StockWorkoutElements
        private set
    private var editingLayout: StockLayoutDialog? = null
    private lateinit var binding: ActivityKioskBinding
    private lateinit var app: SwonalApp

    private var currentPalette: SwonalPalette = SwonalThemeTokens.resolve("dark", "#00F0FF")
    private var prCelebration: PrCelebrationOverlay? = null
    /**
     * Workout summaries waiting to show (locked, weight on, or another summary still up) and the one
     * on screen, so a lock can take it back. Saved state.
     */
    private var workoutSummaries = SummaryQueue<KioskEffect.ShowWorkoutSummary>()
    private var lastPaletteKey: String = ""
    private var profileMenu: PopupWindow? = null
    private var lastUsersKey: String = ""
    private var lastMediaUrl: String? = null
    private var lastAlbumArtUrl: String? = null
    private var exoPlayer: ExoPlayer? = null
    private var seekingVolume: Boolean = false
    private var seekingDeviceVolume: Boolean = false
    private lateinit var audioManager: AudioManager
    private var statusDotAnimator: ObjectAnimator? = null
    private var inlineVoiceActive: Boolean = false
    private var inlineVoiceLoading: Boolean = false
    private var offlineVoiceRecognizer: com.swonal.kiosk.audio.OfflineVoiceRecognizer? = null
    private var inlineVoiceJob: kotlinx.coroutines.Job? = null
    private val inlineMicPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startInlineVoiceControl()
        } else {
            Toast.makeText(this, "Microphone permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    // 30Hz hot-path state caches (eliminates per-frame Drawable allocations & requestLayout() storms!)
    private var lastRepCount: Int = Int.MIN_VALUE
    /** The −1 / +1 buttons' last rendered state (see [renderRepAdjust]); null forces a render. */
    private var lastRepAdjustButtons: RepAdjustPolicy.Buttons? = null
    private var lastWeightCenterInfo: String = ""
    private var lastArmSyncKey: String = ""
    private var lastArmExerciseId: String? = null
    private var lastArmStatus: ArmAlignmentStatus? = null
    private var lastArmDiagram: ArmSetupDiagramState? = null
    private var lastArmDiagramArms: ArmPositions? = null
    private var lastAccessory: String = ""
    private var confirmedAccessoryExerciseId: String? = null
    private var confirmedAccessoryName: String? = null
    /** Lifter who confirmed the attachment: another lifter (Work-In handover, profile switch) confirms again. */
    private var confirmedAccessoryUserId: String? = null
    private var lastModeKey: String = ""
    private var lastSymStatus: SymmetryStatus? = null
    private var lastSymBadgeText: String = ""
    private var lastLeftPct: Int = Int.MIN_VALUE
    private var lastRightPct: Int = Int.MIN_VALUE
    private var lastVelCurrentStr: String = ""
    private var lastVelUnitStr: String = ""
    private var lastVelPeakStr: String = ""
    private var lastVelDropStr: String = ""
    private var lastVelDropWarn: Boolean? = null
    private var lastFatigueAlert: Boolean? = null
    private var lastHardwareStatusKey: String = ""
    private var lastPartnerKey: String = ""
    private var bootMotorOutcomeListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null
    private lateinit var screenSleepController: ScreenSleepController

    /** Startup release of a stale daemon maintenance lock; a power action waits for it before locking. */
    private var startupLockReleaseJob: kotlinx.coroutines.Job? = null
    private var pendingAutoUpdateInfo: com.swonal.kiosk.net.AppUpdateInfo? = null
    private var stockHandoffInProgress: Boolean = false
    private var lastObservedWeightEngaged: Boolean = false
    private var lastObservedAuthRequired: Boolean = false

    /**
     * The lifter's workout-screen layout as shown. [layoutGate] only lets it change while the weight
     * is off, so cards never appear, shrink or vanish under a lifter mid-set.
     */
    private val layoutGate = WorkoutLayoutGate()
    private val shownLayout: WorkoutLayout get() = layoutGate.applied
    /** Whether the AI coach bar can show ([KioskUiState.coachConfigured]), held like [layoutGate]. */
    private val coachBarGate = WeightOffGate(false)
    private var layoutShowsSymmetry = true
    private var layoutShowsVelocity = true
    private var lastTimeText: String? = null
    private var audioPopup: AudioControlsPopup? = null

    // Auto-Complete Set countdown on the Complete & Log Set button
    private var completeSetIdleBg: Drawable? = null
    private var completeSetCountdownBg: LayerDrawable? = null
    private var lastAutoCompleteActive: Boolean = false
    private var lastAutoCompleteLabel: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let {
            workoutSummaries = SummaryQueue(
                pending = restoreWorkoutSummaries(it, STATE_PENDING_SUMMARY),
                shown = restoreWorkoutSummaries(it, STATE_SHOWN_SUMMARY).firstOrNull()
            )
        }
        // A summary closed: the next waiting one (if any) may show now.
        supportFragmentManager.registerFragmentLifecycleCallbacks(object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentDestroyed(fm: androidx.fragment.app.FragmentManager, f: androidx.fragment.app.Fragment) {
                if (f.tag == SUMMARY_TAG && !isFinishing && !isDestroyed && !isChangingConfigurations) {
                    window.decorView.post { if (!isFinishing && !isDestroyed) maybeShowPendingWorkoutSummary() }
                }
            }
        }, false)
        volumeControlStream = AudioManager.STREAM_MUSIC
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveFullscreen()
        @Suppress("DEPRECATION")
        window.decorView.setOnSystemUiVisibilityChangeListener { visibility ->
            if ((visibility and View.SYSTEM_UI_FLAG_HIDE_NAVIGATION) == 0) {
                window.decorView.postDelayed({
                    if (!isFinishing && !isDestroyed) applyImmersiveFullscreen()
                }, 1200L)
            }
        }

        app = application as SwonalApp
        screenSleepController = ScreenSleepController(this).also { it.attach() }
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        binding = ActivityKioskBinding.inflate(layoutInflater)
        setContentView(binding.root)
        audioPopup = AudioControlsPopup(
            dock = binding.musicDock,
            row = binding.deviceVolumeRow,
            keepClear = listOf(
                binding.queuedWorkoutBanner,
                binding.safetyCutoutBanner,
                binding.bootMotorNoticeBanner,
                binding.centerLoadStage
            )
        )
        // PR 13: touch-through celebration layer that keeps clear of the WEIGHT OFF dial; under the
        // auth-lock scrim so a locked kiosk shows nothing.
        prCelebration = PrCelebrationOverlay(this, listOf(binding.loadDialView, binding.restTimerOverlay))
            .also { it.attachTo(binding.rootContainer, below = binding.authLockScrim) }

        handleLaunchIntent(intent)

        binding.leftCableBar.label = "LEFT"
        binding.rightCableBar.label = "RIGHT"
        applyTypographyAndClipping()
        wireClickListeners()
        stockElements = StockWorkoutElements(binding.mainColumn) { app.repository.workoutScreenMayChange() }
        syncDeviceVolumeSlider()

        app.repository.start()
        supportFragmentManager.setFragmentResultListener(
            SafetyDisclaimerDialog.RESULT_KEY_ACCEPTED,
            this
        ) { _, _ ->
            maybeShowPendingAutoUpdate()
        }
        observeStateFlows()
        renderBootMotorNotice()
        // The boot hook records its result after its root commands finish, which can be long after
        // this activity opened: refresh the notice when it lands.
        bootMotorOutcomeListener = app.prefs.registerBootMotorOutcomeListener {
            runOnUiThread { if (!isFinishing && !isDestroyed) renderBootMotorNotice() }
        }

        // A Restart / Shut Down that didn't take the device down keeps the motor locked until reboot,
        // even across a kiosk process restart.
        if (com.swonal.kiosk.util.DevicePower.restoreLockedUntilReboot(applicationContext)) {
            app.repository.holdEngageBlockForPowerAction()
            // The daemon may have restarted (and dropped its in-memory lock), or not be reachable
            // yet: keep re-taking the lock until reboot.
            com.swonal.kiosk.util.DevicePower.keepLockedUntilReboot(app.prefs.localDaemonUrl)
        }
        // Release any stale daemon maintenance lock left over from a completed update on fresh launch
        startupLockReleaseJob = lifecycleScope.launch {
            // A pending Restart / Shut Down (even from before this activity was recreated) owns the lock.
            if (!com.swonal.kiosk.net.AppUpdateManager.isUpdateInProgress.get() &&
                !com.swonal.kiosk.util.DevicePower.actionInProgress.get()
            ) {
                com.swonal.kiosk.net.AppUpdateManager.setDaemonMaintenanceLock(
                    app.prefs.localDaemonUrl,
                    locked = false
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveFullscreen()
        com.swonal.kiosk.util.ScreenBrightnessControl.applyToWindow(window, app.prefs.screenBrightnessPct)
        syncDeviceVolumeSlider()
        renderBootMotorNotice()
        // If the user returned after cancelling or dismissing the fallback system installer,
        // release the maintenance lock and clear update ownership.
        if (com.swonal.kiosk.net.AppUpdateManager.pendingFallbackInstall.compareAndSet(true, false)) {
            lifecycleScope.launch {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    com.swonal.kiosk.net.AppUpdateManager.setDaemonMaintenanceLock(
                        app.prefs.localDaemonUrl,
                        locked = false
                    )
                    com.swonal.kiosk.net.AppUpdateManager.isUpdateInProgress.set(false)
                }
            }
        }
        scheduleAutoUpdateCheck()
        maybeShowSafetyDisclaimer()
    }

    private fun maybeShowSafetyDisclaimer() {
        if (
            !app.prefs.hasAcceptedSafetyDisclaimer &&
            !app.repository.isWeightCurrentlyEngaged() &&
            !app.repository.uiStateFlow.value.authRequired &&
            !isFinishing &&
            !isDestroyed
        ) {
            showDialogOnce("safety_disclaimer") {
                SafetyDisclaimerDialog.newInstance(requireAcceptance = true)
            }
        }
    }

    private fun scheduleAutoUpdateCheck() {
        lifecycleScope.launch {
            kotlinx.coroutines.delay(8_000L)
            val result = com.swonal.kiosk.net.AppUpdateManager.checkForUpdate()
            if (result is com.swonal.kiosk.net.UpdateCheckResult.UpdateAvailable) {
                pendingAutoUpdateInfo = result.info
                maybeShowPendingAutoUpdate()
            }
        }
    }

    private fun maybeShowPendingAutoUpdate() {
        val info = pendingAutoUpdateInfo ?: return
        if (
            app.prefs.hasAcceptedSafetyDisclaimer &&
            com.swonal.kiosk.net.AppUpdateManager.dismissedVersionInSession != info.versionName &&
            !app.repository.isWeightCurrentlyEngaged() &&
            !app.repository.uiStateFlow.value.authRequired &&
            !isFinishing &&
            !isDestroyed
        ) {
            pendingAutoUpdateInfo = null
            showDialogOnce("app_update") {
                com.swonal.kiosk.ui.dialogs.UpdateDialog.newInstance(info)
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        com.swonal.kiosk.util.IdleActivityTracker.noteActivity()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            binding.root.post { syncDeviceVolumeSlider() }
        }
        return handled
    }

    override fun onStart() {
        super.onStart()
        app.repository.markUiHeartbeat(true)
        // Re-sync video player if Form Demo card was active before backgrounding
        val ui = app.repository.uiStateFlow.value
        val mediaUrl = resolveMediaUrl(ui.serverUrl, ui.activeExercise?.mediaUrl)
        if (ui.showDemoPip && !mediaUrl.isNullOrBlank()) {
            loadFormDemoMedia(mediaUrl)
        }
    }

    override fun onStop() {
        profileMenu?.dismiss()
        super.onStop()
        audioPopup?.dismiss()
        app.repository.markUiHeartbeat(false)
        // Physical safety: disengage live resistance if user switches away from kiosk
        if (app.repository.isWeightCurrentlyEngaged()) {
            app.repository.disableWeight()
        }
        releaseFormDemoVideo()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLaunchIntent(intent)
        renderBootMotorNotice()
    }

    /**
     * Shows why the boot hook did not hand the motor to the swonal daemon (daemon not found,
     * setting off, no root, or the result could not be confirmed), until dismissed. [com.swonal.kiosk.receiver.BootReceiver]
     * records the outcome and relaunches this activity, so onNewIntent/onResume refresh it.
     */
    private fun renderBootMotorNotice() {
        val prefs = app.prefs
        val outcome = prefs.lastBootMotorOutcome
        val notice = outcome?.let {
            com.swonal.kiosk.receiver.BootPlanner.notice(it, prefs.lastBootDaemonPresence)
        }
        if (notice == null || prefs.bootMotorNoticeDismissed) {
            binding.bootMotorNoticeBanner.visibility = View.GONE
            return
        }
        binding.tvBootMotorNoticeTitle.text = notice.title
        binding.tvBootMotorNoticeBody.text = notice.body
        binding.bootMotorNoticeBanner.visibility = View.VISIBLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveFullscreen()
    }

    private fun toggleInlineVoiceControl() {
        if (inlineVoiceActive) {
            stopInlineVoiceControl()
            return
        }
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            inlineMicPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
            return
        }
        startInlineVoiceControl()
    }

    private fun startInlineVoiceControl() {
        val recognizer = offlineVoiceRecognizer
            ?: com.swonal.kiosk.audio.OfflineVoiceRecognizer(applicationContext, app.tlsConfig).also {
                offlineVoiceRecognizer = it
            }
        inlineVoiceJob?.cancel()
        inlineVoiceActive = true
        inlineVoiceLoading = !recognizer.isModelCached()
        updateVoiceButtonStyle()
        if (inlineVoiceLoading) {
            Toast.makeText(
                this,
                "Preparing bundled offline voice model...",
                Toast.LENGTH_SHORT
            ).show()
        }
        inlineVoiceJob = lifecycleScope.launch {
            try {
                recognizer.startListening(
                    onProgress = { msg ->
                        runOnUiThread {
                            if (inlineVoiceActive) {
                                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onUtterance = { spoken ->
                        runOnUiThread {
                            if (inlineVoiceActive) {
                                Toast.makeText(this@MainActivity, "Voice: \"$spoken\"", Toast.LENGTH_SHORT).show()
                                app.repository.askCoach(spoken)
                            }
                        }
                    },
                    onError = { err ->
                        runOnUiThread {
                            stopInlineVoiceControl()
                            Toast.makeText(this@MainActivity, "Voice error: $err", Toast.LENGTH_LONG).show()
                        }
                    }
                )
                inlineVoiceLoading = false
                updateVoiceButtonStyle()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (ex: Throwable) {
                stopInlineVoiceControl()
                Toast.makeText(
                    this@MainActivity,
                    "Offline voice unavailable: ${ex.message ?: ex.javaClass.simpleName}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun pauseInlineVoiceForCall() {
        if (inlineVoiceActive) {
            stopInlineVoiceControl()
        }
    }

    fun openAgentCallDialog() {
        pauseInlineVoiceForCall()
        showDialogOnce("agent_call") { com.swonal.kiosk.ui.dialogs.AgentCallDialog() }
    }

    private fun stopInlineVoiceControl() {
        inlineVoiceActive = false
        inlineVoiceLoading = false
        inlineVoiceJob?.cancel()
        inlineVoiceJob = null
        runCatching { offlineVoiceRecognizer?.stopListening() }
        updateVoiceButtonStyle()
    }

    private fun updateVoiceButtonStyle() {
        val p = currentPalette
        val d = resources.displayMetrics.density
        binding.btnVoiceControl.background = if (inlineVoiceActive && !inlineVoiceLoading) {
            p.successPillDrawable(d, 10f)
        } else {
            p.elevatedPillDrawable(d, 10f)
        }
        binding.ivVoiceControl.setImageResource(
            if (inlineVoiceActive) R.drawable.ic_mic else R.drawable.ic_mic_off
        )
        binding.ivVoiceControl.setColorFilter(
            when {
                inlineVoiceActive && !inlineVoiceLoading -> p.successText
                inlineVoiceLoading -> p.accentInk
                else -> p.textMuted
            }
        )
        binding.tvVoiceControl.setTextColor(
            if (inlineVoiceActive && !inlineVoiceLoading) p.successText else p.textPrimary
        )
        binding.tvVoiceControl.text = if (inlineVoiceLoading) "..." else "Voice"
        // The top-bar speaker button (audio layout "Speaker button") shows when Voice is listening.
        val listening = inlineVoiceActive && !inlineVoiceLoading
        // Inset 4dp: a 48dp touch target that looks like the 40dp top-bar buttons beside it.
        binding.btnAudioControls.background = InsetDrawable(
            if (listening) p.successPillDrawable(d, 12f) else p.elevatedPillDrawable(d, 12f),
            (4 * d).toInt()
        )
        binding.ivAudioControls.setColorFilter(if (listening) p.successText else p.accentInk)
    }

    /**
     * Shows a summary held while the kiosk was locked, once it is unlocked and the weight is off: never
     * a modal over the WEIGHT OFF dial. Re-checked on unlock and on every engaged-to-off transition.
     */
    private fun maybeShowPendingWorkoutSummary() {
        val next = workoutSummaries.next() ?: return
        val ui = app.repository.uiStateFlow.value
        if (ui.authRequired || ui.authChecking || app.repository.isWeightCurrentlyEngaged()) return
        // Stays queued while it can't open (another summary still showing, state saved): retried on
        // the next render, unlock, weight-off transition or when the open summary closes.
        if (supportFragmentManager.isStateSaved || supportFragmentManager.findFragmentByTag(SUMMARY_TAG) != null) return
        // showNow: added synchronously, so findFragmentByTag sees it before any other call here can
        // open a second summary (show() would only queue the addition).
        PostWorkoutSummaryDialog.newInstance(next.session, next.prHits).showNow(supportFragmentManager, SUMMARY_TAG)
        // Recorded as shown only now that its dialog opened.
        workoutSummaries.opened(next)
    }

    /** The lock engaged: a summary on screen sits in its own window above the scrim, so it goes back to pending. */
    private fun hideWorkoutSummaryForLock() {
        val open = supportFragmentManager.findFragmentByTag(SUMMARY_TAG) as? androidx.fragment.app.DialogFragment
        workoutSummaries.takeBackForLock(dialogOpen = open != null)
        open?.dismissAllowingStateLoss()
    }

    /** Safety: resistance engaged — return any open summary to the queue and dismiss it so WEIGHT OFF is exposed. */
    private fun dismissWorkoutSummaryForWeight() {
        val open = supportFragmentManager.findFragmentByTag(SUMMARY_TAG) as? androidx.fragment.app.DialogFragment ?: return
        workoutSummaries.takeBackForLock(dialogOpen = true)
        open.dismissAllowingStateLoss()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveWorkoutSummaries(outState, STATE_PENDING_SUMMARY, workoutSummaries.pending)
        saveWorkoutSummaries(outState, STATE_SHOWN_SUMMARY, listOfNotNull(workoutSummaries.shown))
    }

    private fun saveWorkoutSummaries(out: Bundle, key: String, effects: List<KioskEffect.ShowWorkoutSummary>) {
        out.putInt("$key.count", effects.size)
        effects.forEachIndexed { i, effect ->
            out.putString("$key.$i.session", SwonalJson.encodeToString(effect.session))
            out.putString("$key.$i.prs", SwonalJson.encodeToString(effect.prHits))
        }
    }

    private fun restoreWorkoutSummaries(state: Bundle, key: String): List<KioskEffect.ShowWorkoutSummary> =
        (0 until state.getInt("$key.count", 0)).mapNotNull { i ->
            val session = state.getString("$key.$i.session")
                ?.let { runCatching { SwonalJson.decodeFromString<WorkoutSession>(it) }.getOrNull() }
                ?: return@mapNotNull null
            val prs = state.getString("$key.$i.prs")
                ?.let { runCatching { SwonalJson.decodeFromString<List<PrHit>>(it) }.getOrNull() }.orEmpty()
            KioskEffect.ShowWorkoutSummary(session, prs)
        }

    override fun onDestroy() {
        if (::stockElements.isInitialized) stockElements.stopCheckingFit()
        audioPopup?.dismiss()
        audioPopup = null
        bootMotorOutcomeListener?.let { app.prefs.unregisterBootMotorOutcomeListener(it) }
        bootMotorOutcomeListener = null
        stopInlineVoiceControl()
        runCatching { offlineVoiceRecognizer?.close() }
        offlineVoiceRecognizer = null
        super.onDestroy()
        statusDotAnimator?.cancel()
        releaseFormDemoVideo()
    }

    /**
     * Only accept `server_url` Intent extras in debug builds to prevent malicious local apps
     * from hijacking the exported MainActivity in production.
     */
    private fun handleLaunchIntent(intent: Intent?) {
        if (!BuildConfig.DEBUG) return
        val modeExtra = intent?.getStringExtra("sync_mode")?.trim()?.lowercase()
        if (modeExtra == "standalone") {
            app.repository.updateSyncConfiguration(
                com.swonal.kiosk.net.SyncMode.STANDALONE,
                "",
                app.prefs.localDaemonUrl
            )
            return
        }
        val urlExtra = intent?.getStringExtra("server_url")?.trim()
        if (!urlExtra.isNullOrBlank()) {
            val normalized = com.swonal.kiosk.net.SwonalPreferences.normalizeBaseUrl(urlExtra, "")
            if (normalized.isNotBlank() && normalized != app.prefs.syncServerUrl) {
                app.repository.updateConnectionEndpoints(normalized, app.prefs.localDaemonUrl)
            }
        }
    }

    fun reapplyImmersiveFullscreen() {
        applyImmersiveFullscreen()
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            )
    }

    private fun applyTypographyAndClipping() {
        val interBold = SwonalFonts.interBold(this)
        val interExtraBold = SwonalFonts.interExtraBold(this)
        val interBlack = SwonalFonts.interBlack(this)
        val monoBold = SwonalFonts.monoBold(this)
        val monoExtraBold = SwonalFonts.monoExtraBold(this)

        // Display & label Inter weights
        binding.tvExerciseTitle.typeface = interBlack
        binding.tvRoutinePill.typeface = interExtraBold
        binding.tvMuscleGroup.typeface = interBold
        binding.tvSidesTag.typeface = interExtraBold
        binding.tvExerciseSubtitle.typeface = interBold
        binding.tvLastTime.typeface = interBold
        binding.btnCompleteSet.typeface = interBlack
        binding.btnFinishWorkout.typeface = interBold
        binding.tvUpNextTitle.typeface = interExtraBold
        binding.tvTrackTitle.typeface = interExtraBold
        binding.tvActiveSpeaker.typeface = interBold
        binding.tvSymmetryHeader.typeface = interBlack
        binding.tvVelocityHeader.typeface = interBlack
        listOf(
            binding.btnModeStandard,
            binding.btnModeEccentric,
            binding.btnModeChains,
            binding.btnModeSpotter,
            binding.btnModeBurnout,
            binding.btnModeSmartFlex
        ).forEach { it.typeface = interExtraBold }

        // JetBrains Mono + tabular-nums (`tnum`) across all live numeric readouts & steppers
        listOf(
            binding.tvCompletedReps,
            binding.tvTargetReps,
            binding.btnRepMinus,
            binding.btnRepPlus,
            binding.tvRestCountdown,
            binding.btnStepMinusLarge,
            binding.btnStepMinusSmall,
            binding.btnStepPlusSmall,
            binding.btnStepPlusLarge,
            binding.tvVelocityCurrent
        ).forEach {
            it.typeface = monoExtraBold
            it.fontFeatureSettings = "tnum"
        }

        listOf(
            binding.tvWeightCenterInfo,
            binding.tvPrBadge,
            binding.tvSymmetryBadge,
            binding.tvSymLeftPct,
            binding.tvSymRightPct,
            binding.tvVelocityDrop,
            binding.tvVelocityPeak,
            binding.tvVelocityUnit,
            binding.tvDeviceVolLabel,
            binding.tvDeviceVolumePct,
            binding.tvSpotifyVolLabel,
            binding.tvVolumePct,
            binding.tvUpNextMeta,
            binding.tvCenteredStepStatus,
            binding.tvHardwareStatus,
            binding.btnAccHandles,
            binding.btnAccBar,
            binding.btnAccRope,
            binding.btnAccStraps,
            binding.tvModifierModeLabel,
            binding.btnModifierMinus,
            binding.tvModifierValue,
            binding.btnModifierPlus
        ).forEach {
            it.typeface = monoBold
            it.fontFeatureSettings = "tnum"
        }

        // Clip rounded corners on album art & Form Demo video/image frame
        val d = resources.displayMetrics.density
        applyRoundedClip(binding.albumArtFrame, 10f * d)
        applyRoundedClip(binding.formDemoMediaFrame, 10f * d)
    }

    private fun applyRoundedClip(view: View, radiusPx: Float) {
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
            }
        }
        view.clipToOutline = true
    }

    private fun wireClickListeners() {
        val repo = app.repository

        // Top Bar Controls
        binding.btnPartnerMode.setOnClickListener { anchor ->
            val ui = repo.uiStateFlow.value
            if (ui.sessionState.partnerModeEnabled) {
                repo.setPartnerMode(false)
            } else if (ui.users.size > 2) {
                val activeId = ui.activeUser?.id ?: return@setOnClickListener
                showProfileMenu(anchor, ui.users.filter { it.id != activeId }, null) { partner ->
                    repo.setPartnerMode(true, partner.id, activeId)
                }
            } else {
                repo.setPartnerMode(true)
            }
        }
        binding.btnCompanionQr.setOnClickListener {
            showDialogOnce("qr") { CompanionQrDialog() }
        }
        binding.btnSwocial.setOnClickListener {
            showDialogOnce("swocial") { SwocialDialog() }
        }
        binding.btnHistory.setOnClickListener {
            com.swonal.kiosk.ui.history.HistoryEntry.show(supportFragmentManager, app)
        }
        binding.btnQuickPrefs.setOnClickListener { anchor ->
            KioskPopups.showQuickPreferences(
                context = this,
                anchor = anchor,
                palette = currentPalette,
                developerMode = repo.uiStateFlow.value.developerMode,
                stockTonalDisabled = app.prefs.stockTonalDisabled,
                initialBrightnessPct = app.prefs.screenBrightnessPct,
                onBrightnessChanged = { pct ->
                    app.prefs.screenBrightnessPct = pct
                    com.swonal.kiosk.util.ScreenBrightnessControl.applyToWindow(window, pct)
                },
                onBrightnessCommitted = { pct ->
                    app.prefs.screenBrightnessPct = pct
                    lifecycleScope.launch {
                        com.swonal.kiosk.util.ScreenBrightnessControl.persistSystemBrightness(pct)
                    }
                },
                onOpenApplicationSettings = {
                    showDialogOnce("app_settings") { com.swonal.kiosk.ui.dialogs.AppSettingsDialog() }
                },
                onEditWorkoutLayout = { openWorkoutLayoutEditor() },
                onLaunchStockTonal = { launchStockTonalUi() },
                onOpenBugReport = {
                    showDialogOnce("bug_report") { com.swonal.kiosk.ui.dialogs.BugReportDialog() }
                },
                onOpenDeveloperTools = {
                    showDialogOnce("app_drawer") { AppDrawerDialog() }
                },
                onSleep = {
                    lifecycleScope.launch {
                        screenSleepController.sleepNow()?.let { reason ->
                            Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                        }
                    }
                },
                onRestart = { runPowerAction(com.swonal.kiosk.util.DevicePower.Action.RESTART) },
                onShutDown = { runPowerAction(com.swonal.kiosk.util.DevicePower.Action.SHUT_DOWN) }
            )
        }
        binding.btnHardwareStatus.setOnClickListener {
            showDialogOnce("diagnostics") { DiagnosticsDialog() }
        }
        binding.btnAudioControls.setOnClickListener { anchor ->
            // Only while live telemetry confirms the weight off: it closes as the weight comes on,
            // so it is never up mid-set.
            if (audioPopup?.isShowing != true && !repo.workoutScreenMayChange()) {
                val msg = if (repo.isWeightCurrentlyEngaged()) {
                    "Turn the weight off to change the volume"
                } else {
                    "Waiting for the Tonal to report the weight off"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            syncDeviceVolumeSlider()
            if (audioPopup?.toggle(anchor, currentPalette) == AudioControlsPopup.ShowResult.NO_ROOM) {
                Toast.makeText(this, "No room for the volume popup while a banner is showing", Toast.LENGTH_SHORT).show()
            }
        }

        // Banners
        binding.btnDismissQueued.setOnClickListener { repo.clearQueuedWorkout() }
        binding.btnStartQueued.setOnClickListener { repo.startQueuedWorkout() }
        binding.btnAckSafety.setOnClickListener { repo.acknowledgeSafetyEvent() }
        binding.btnDismissBootMotorNotice.setOnClickListener {
            app.prefs.bootMotorNoticeDismissed = true
            renderBootMotorNotice()
        }

        // Exercise Header Action Column
        binding.btnWorkoutLibrary.setOnClickListener {
            showDialogOnce("library") { WorkoutLibraryDialog() }
        }
        binding.btnTodayRoutine.setOnClickListener {
            val tpl = findTodayScheduledRoutine(repo.uiStateFlow.value)
            if (tpl != null) {
                repo.startWorkoutTemplate(tpl)
            }
        }
        val openArmGuide: (View) -> Unit = { anchor ->
            val ui = repo.uiStateFlow.value
            KioskPopups.showArmPositionGuide(
                context = this,
                anchor = anchor,
                palette = currentPalette,
                telemetry = repo.telemetryFlow.value,
                exercise = ui.activeExercise,
                isMockMode = ui.isMockMode,
                onSyncMockArms = if (ui.isMockMode) { { repo.syncMockArmsToActiveExercise() } } else null,
                liveTelemetryProvider = { repo.telemetryFlow.value }
            )
        }
        binding.btnArmSync.setOnClickListener { openArmGuide(binding.btnArmInfo) }
        binding.btnArmInfo.setOnClickListener { anchor -> openArmGuide(anchor) }
        val confirmAttachment: (String) -> Unit = { acc ->
            val curUi = repo.uiStateFlow.value
            confirmedAccessoryExerciseId = curUi.activeExercise?.id
            confirmedAccessoryName = acc
            confirmedAccessoryUserId = curUi.activeUser?.id
            lastAccessory = ""
            repo.setAccessory(acc)
            renderAccessoryButtonsIfChanged(acc)
        }
        binding.btnAccHandles.setOnClickListener { confirmAttachment("HANDLES") }
        binding.btnAccBar.setOnClickListener { confirmAttachment("BAR") }
        binding.btnAccRope.setOnClickListener { confirmAttachment("ROPE") }
        binding.btnAccStraps.setOnClickListener { confirmAttachment(AccessoryCatalog.ANKLE_STRAPS) }

        // Docked Stepper & Form Demo Row
        binding.btnPrevExercise.setOnClickListener { repo.stepRoutine(-1) }
        binding.btnNextExercise.setOnClickListener { repo.stepRoutine(1) }
        binding.btnCloseFormDemo.setOnClickListener { repo.setShowDemoPip(false) }
        binding.btnRestoreFormDemo.setOnClickListener { repo.setShowDemoPip(true) }

        // Load Dial Interactions
        binding.loadDialView.onToggleWeight = { repo.toggleWeight() }
        binding.loadDialView.onEditWeightClick = {
            if (!repo.isWeightCurrentlyEngaged()) {
                showDialogOnce("weight_keypad") { WeightKeypadDialog() }
            }
        }

        // Rest Timer Controls
        binding.btnRestAdd15.setOnClickListener { repo.addRestSeconds(15) }
        binding.btnRestSkip.setOnClickListener { repo.skipRestTimer() }

        // Weight Stepper Strip
        binding.btnStepMinusLarge.setOnClickListener {
            val step = if (Units.isKg(repo.uiStateFlow.value.activeUnit)) -2.5 else -5.0
            repo.stepWeight(step)
        }
        binding.btnStepMinusSmall.setOnClickListener {
            val step = if (Units.isKg(repo.uiStateFlow.value.activeUnit)) -0.5 else -1.0
            repo.stepWeight(step)
        }
        binding.btnStepPlusSmall.setOnClickListener {
            val step = if (Units.isKg(repo.uiStateFlow.value.activeUnit)) 0.5 else 1.0
            repo.stepWeight(step)
        }
        binding.btnStepPlusLarge.setOnClickListener {
            val step = if (Units.isKg(repo.uiStateFlow.value.activeUnit)) 2.5 else 5.0
            repo.stepWeight(step)
        }

        // PR & Progressive Overload
        binding.prBadgePill.setOnClickListener { openServerWebPath("/history", "History & PRs") }
        binding.overloadReadyPill.setOnClickListener {
            val sug = repo.uiStateFlow.value.overloadSuggestion ?: return@setOnClickListener
            if (sug.ready && sug.recommendedWeightLb >= Units.MIN_WEIGHT_LB) {
                repo.setWeight(sug.recommendedWeightLb, allowWhileEngaged = false, byLifter = true)
            }
        }

        // VBT Fatigue Spotter Alert
        binding.btnEnableSpotterAlert.setOnClickListener { repo.setDynamicMode("spotter") }

        // Set Control Deck
        binding.btnCompleteSet.setOnClickListener { repo.logCompletedSet() }
        // Correct the count by hand (a rep the board missed, or one it miscounted); never touches the motor.
        binding.btnRepMinus.setOnClickListener { repo.adjustSetReps(-1) }
        binding.btnRepPlus.setOnClickListener { repo.adjustSetReps(+1) }
        binding.btnCancelAutoComplete.setOnClickListener { repo.cancelAutoComplete() }
        binding.btnFinishWorkout.setOnClickListener { repo.finishWorkout() }
        binding.btnModeStandard.setOnClickListener { repo.setDynamicMode("standard") }
        binding.btnModeEccentric.setOnClickListener { repo.setDynamicMode("eccentric") }
        binding.btnModeChains.setOnClickListener { repo.setDynamicMode("chains") }
        binding.btnModeSpotter.setOnClickListener { repo.setDynamicMode("spotter") }
        binding.btnModeBurnout.setOnClickListener { repo.setDynamicMode("burnout") }
        binding.btnModeSmartFlex.setOnClickListener { repo.setDynamicMode("smart_flex") }
        binding.btnModeBellEccentric.setOnClickListener { repo.setDynamicMode("bell_eccentric") }
        binding.btnModeRevChainsEcc.setOnClickListener { repo.setDynamicMode("reverse_chains_eccentric") }
        binding.btnModeChainsEcc.setOnClickListener { repo.setDynamicMode("chains_eccentric") }
        binding.btnModeQuadEcc.setOnClickListener { repo.setDynamicMode("quadratic_eccentric") }
        binding.btnModePerturbation.setOnClickListener { repo.setDynamicMode("perturbation") }
        binding.btnModeRevChains.setOnClickListener { repo.setDynamicMode("reverse_chains") }
        binding.btnModeEccReduction.setOnClickListener { repo.setDynamicMode("eccentric_reduction") }
        binding.btnModifierMinus.setOnClickListener { repo.stepModifierPct(-5) }
        binding.btnModifierPlus.setOnClickListener { repo.stepModifierPct(5) }

        // Heart Rate & Wearables
        binding.btnHeartRatePill.setOnClickListener {
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(this, "Turn weight off before opening Heart Rate settings", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showDialogOnce(com.swonal.kiosk.ui.dialogs.HeartRateDialog.TAG) {
                com.swonal.kiosk.ui.dialogs.HeartRateDialog.newInstance()
            }
        }

        // Voice Coach
        binding.btnOpenCoachModal.setOnClickListener {
            showDialogOnce("coach") { CoachPromptDialog() }
        }
        binding.btnVoiceControl.setOnClickListener {
            toggleInlineVoiceControl()
        }
        binding.btnCallAgent.setOnClickListener {
            openAgentCallDialog()
        }
        binding.btnCoachSuggestedAction.setOnClickListener {
            val act = repo.uiStateFlow.value.coachAction ?: return@setOnClickListener
            repo.executeCoachAction(act)
        }

        // Music Dock
        binding.btnDismissMusicError.setOnClickListener { repo.clearMusicError() }
        binding.btnMusicPrev.setOnClickListener { repo.musicPrevious() }
        binding.btnMusicPlayPause.setOnClickListener { repo.toggleMusicPlayPause() }
        binding.btnMusicNext.setOnClickListener { repo.musicNext() }
        binding.btnMuteChimes.setOnClickListener {
            repo.toggleSoundMuted()
            app.soundEngine.muted = repo.uiStateFlow.value.soundMuted
        }
        binding.btnMusicPicker.setOnClickListener {
            showDialogOnce("music_picker") { MusicPickerDialog() }
        }
        binding.btnSelectSpeaker.setOnClickListener { anchor ->
            repo.refreshMusicNow()
            KioskPopups.showSpeakerPicker(
                context = this,
                anchor = anchor,
                ui = repo.uiStateFlow.value,
                palette = currentPalette,
                onSelectDevice = { devId -> repo.transferMusicDevice(devId) },
                onRefresh = { repo.refreshMusicNow() },
                onOpenMusicLibrary = { showDialogOnce("music_picker") { MusicPickerDialog() } }
            )
        }
        binding.deviceVolumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvDeviceVolumePct.text = "$progress%"
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val target = ((progress / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                    val sysMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_SYSTEM).coerceAtLeast(1)
                    val sysTarget = ((progress / 100f) * sysMax).roundToInt().coerceIn(0, sysMax)
                    audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, sysTarget, 0)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                seekingDeviceVolume = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekingDeviceVolume = false
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val target = ((binding.deviceVolumeSeek.progress / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                val sysMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_SYSTEM).coerceAtLeast(1)
                val sysTarget = ((binding.deviceVolumeSeek.progress / 100f) * sysMax).roundToInt().coerceIn(0, sysMax)
                audioManager.setStreamVolume(AudioManager.STREAM_SYSTEM, sysTarget, 0)
                app.soundEngine.play(SwonalSoundEngine.Cue.COUNTDOWN_TICK)
                syncDeviceVolumeSlider()
            }
        })
        binding.musicVolumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.tvVolumePct.text = "$progress%"
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                seekingVolume = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekingVolume = false
                seekBar?.let { repo.setMusicVolume(it.progress) }
            }
        })

        // Tactile press-scale, opacity dip & haptic/click feedback on all interactive kiosk buttons
        PressFeedback.attach(
            binding.btnPartnerMode,
            binding.btnAudioControls,
            binding.btnCompanionQr,
            binding.btnSwocial,
            binding.btnHistory,
            binding.btnQuickPrefs,
            binding.btnHardwareStatus,
            binding.btnDismissQueued,
            binding.btnStartQueued,
            binding.btnAckSafety,
            binding.btnDismissBootMotorNotice,
            binding.btnWorkoutLibrary,
            binding.btnTodayRoutine,
            binding.btnArmSync,
            binding.btnArmInfo,
            binding.btnAccHandles,
            binding.btnAccBar,
            binding.btnAccRope,
            binding.btnAccStraps,
            binding.btnPrevExercise,
            binding.btnNextExercise,
            binding.btnCloseFormDemo,
            binding.btnRestoreFormDemo,
            binding.btnRestAdd15,
            binding.btnRestSkip,
            binding.btnStepMinusLarge,
            binding.btnStepMinusSmall,
            binding.btnStepPlusSmall,
            binding.btnStepPlusLarge,
            binding.prBadgePill,
            binding.overloadReadyPill,
            binding.btnEnableSpotterAlert,
            binding.btnRepMinus,
            binding.btnRepPlus,
            binding.btnCompleteSet,
            binding.btnCancelAutoComplete,
            binding.btnFinishWorkout,
            binding.btnModeStandard,
            binding.btnModeEccentric,
            binding.btnModeChains,
            binding.btnModeSpotter,
            binding.btnModeBurnout,
            binding.btnModeSmartFlex,
            binding.btnModifierMinus,
            binding.btnModifierPlus,
            binding.btnOpenCoachModal,
            binding.btnCoachSuggestedAction,
            binding.btnDismissMusicError,
            binding.btnMusicPrev,
            binding.btnMusicPlayPause,
            binding.btnMusicNext,
            binding.btnMuteChimes,
            binding.btnMusicPicker,
            binding.btnSelectSpeaker,
            binding.btnCallAgent
        )
    }

    private fun syncDeviceVolumeSlider() {
        if (seekingDeviceVolume || !::audioManager.isInitialized) return
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val pct = ((curVol.toFloat() / maxVol.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
        binding.deviceVolumeSeek.progress = pct
        binding.tvDeviceVolumePct.text = "$pct%"
    }

    private fun observeStateFlows() {
        val repo = app.repository
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // 0. Main-thread watchdog heartbeat (stops automatically if UI thread freezes or stops)
                launch {
                    while (isActive) {
                        repo.markUiHeartbeat(true)
                        delay(500L)
                    }
                }

                // 1. High-Frequency 30Hz Telemetry Hot Path (Canvas + strictly diffed discrete labels)
                launch {
                    repo.telemetryFlow.collect { frame ->
                        renderTelemetryHotPath(frame, repo.uiStateFlow.value)
                        val engagedNow = frame.weightEnabled || repo.isWeightCurrentlyEngaged()
                        onWeightObserved(engagedNow)
                        if (engagedNow) {
                            profileMenu?.dismiss()
                            dismissWorkoutSummaryForWeight()
                        } else if (lastObservedWeightEngaged) {
                            if (!app.prefs.hasAcceptedSafetyDisclaimer) {
                                maybeShowSafetyDisclaimer()
                            }
                            maybeShowPendingAutoUpdate()
                            maybeShowPendingWorkoutSummary()
                        }
                        lastObservedWeightEngaged = engagedNow
                    }
                }

                // 1a. Local fail-safe telemetry disengagement re-check for safety disclaimer & pending updates
                launch {
                    repo.localDaemon.localTelemetry.collect { frame ->
                        val engagedNow = frame.weightEnabled || repo.isWeightCurrentlyEngaged()
                        onWeightObserved(engagedNow)
                        if (engagedNow) {
                            profileMenu?.dismiss()
                            dismissWorkoutSummaryForWeight()
                        } else if (lastObservedWeightEngaged) {
                            if (!app.prefs.hasAcceptedSafetyDisclaimer) {
                                maybeShowSafetyDisclaimer()
                            }
                            maybeShowPendingAutoUpdate()
                            maybeShowPendingWorkoutSummary()
                        }
                        lastObservedWeightEngaged = engagedNow
                    }
                }

                // 1a'. A server frame's "off" counts only once the repository has stamped it, after
                // telemetryFlow published it (and a same frame after it doesn't emit): check a held
                // layout or coach bar change again then, instead of waiting for a frame that differs.
                launch {
                    repo.serverFrameReconciledFlow.collect {
                        onWeightObserved(repo.isWeightCurrentlyEngaged())
                    }
                }

                // 1b. COMPLETED REPS: the held set count (kept after weight off, when the V1 board zeroes
                // its counter). A StateFlow, so this only runs when the count changes.
                launch {
                    repo.setRepCountFlow.collect { reps ->
                        renderCompletedReps(reps)
                        // With the count: the repository publishes both together, so the label
                        // never names a correction the count shown no longer has.
                        binding.tvRepsLabel.text = RepAdjustPolicy.label(repo.setRepAdjustmentFlow.value)
                        renderRepAdjust()
                    }
                }

                // 1b'. The lifter's −1 / +1 correction: named in the label, and it can enable −1 at 0 reps.
                launch {
                    repo.setRepAdjustmentFlow.collect { adjustment ->
                        binding.tvRepsLabel.text = RepAdjustPolicy.label(adjustment)
                        renderRepAdjust()
                    }
                }

                // 1b''. Whether the set is held (a tap made for it keeps +1 usable at 0 with the weight off).
                launch { repo.setRepHeldFlow.collect { renderRepAdjust() } }

                // 1b'''. A weight-off auto-log in flight for the set shown: −1 / +1 disabled until it ends.
                launch { repo.setRepReleaseLogPendingFlow.collect { renderRepAdjust() } }

                // 1c. "Last time" line under the exercise: looked up off the main thread when the
                // lifter, exercise, workout or logged-set count changes; a newer lookup drops an older one.
                launch {
                    LastTimeLine.texts(repo.localDb, repo.uiStateFlow, repo.setsLoggedFlow)
                        .collect { text ->
                            lastTimeText = text
                            renderLastTime()
                        }
                }

                // 1d. Live Heart Rate & Wearable status pill (filtered to active lifter)
                fun visibleHeartRate(live: com.swonal.kiosk.heartrate.HeartRateLiveSnapshot?): com.swonal.kiosk.heartrate.HeartRateLiveSnapshot? {
                    val activeId = repo.uiStateFlow.value.activeUser?.id
                    return if (live != null && activeId != null && live.userId != null && live.userId != activeId) null else live
                }
                launch {
                    repo.liveHeartRateFlow.collect { live ->
                        renderHeartRatePill(visibleHeartRate(live), app.bleHeartRateMonitor.status.value)
                    }
                }
                launch {
                    app.bleHeartRateMonitor.status.collect { st ->
                        renderHeartRatePill(visibleHeartRate(repo.liveHeartRateFlow.value), st)
                    }
                }
                launch {
                    repo.uiStateFlow.map { it.activeUser?.id }.distinctUntilChanged().collect {
                        renderHeartRatePill(visibleHeartRate(repo.liveHeartRateFlow.value), app.bleHeartRateMonitor.status.value)
                    }
                }

                // 2. High-Frequency 30Hz VBT & Symmetry Metrics
                launch {
                    repo.vbtFlow.collect { vbt ->
                        renderVbtHotPath(vbt, repo.uiStateFlow.value)
                    }
                }

                // 3. Discrete UI / Session / Music / Theme State
                launch {
                    repo.uiStateFlow.collect { ui ->
                        val frame = repo.telemetryFlow.value
                        renderDiscreteUiState(ui, frame)
                        renderDynamicModeButtonsIfChanged(
                            frame.profileMode,
                            frame.modifierPct,
                            frame.targetWeightLb,
                            ui.activeUnit,
                            ui.experimentalModesEnabled
                        )
                        if (lastObservedAuthRequired && !ui.authRequired) {
                            if (!app.prefs.hasAcceptedSafetyDisclaimer) {
                                maybeShowSafetyDisclaimer()
                            }
                            maybeShowPendingAutoUpdate()
                        }
                        lastObservedAuthRequired = ui.authRequired
                    }
                }

                // 4. One-shot Effects (SoundPool chimes, Workout Summary, Toasts)
                launch {
                    repo.effectsFlow.collect { effect ->
                        when (effect) {
                            is KioskEffect.PlayCue -> {
                                app.soundEngine.muted = repo.uiStateFlow.value.soundMuted
                                app.soundEngine.play(effect.cue)
                            }
                            is KioskEffect.ShowWorkoutSummary -> {
                                // Queued, then shown at once if it can be. Locked: its own window would
                                // sit above the scrim with the PRs, so it waits for the unlock
                                // (renderDiscreteUiState); it also waits for weight off and for a summary
                                // still on screen to close. Kept in saved state across recreation.
                                workoutSummaries.enqueue(effect)
                                maybeShowPendingWorkoutSummary()
                            }
                            is KioskEffect.ShowMessage -> {
                                Toast.makeText(this@MainActivity, effect.message, Toast.LENGTH_SHORT).show()
                            }
                            is KioskEffect.ConfirmReps -> {
                                val open = supportFragmentManager.findFragmentByTag("rep_count") as? RepCountDialog
                                if (open != null && open.promptId != effect.promptId) {
                                    // An older prompt's dialog is still up (its close is posted but
                                    // hasn't run): refuse this newer prompt, as a second dialog
                                    // can't be shown over it. The old dialog then closes itself
                                    // (it is no longer the open prompt) and logs nothing.
                                    repo.closeRepPrompt(effect.promptId)
                                } else {
                                    showDialogOnce("rep_count") {
                                        RepCountDialog.newInstance(effect.suggestedReps, effect.promptId)
                                    }
                                }
                            }
                            // Locked: nothing shown or announced (the scrim hides PRs; announcements would not be).
                            is KioskEffect.CelebratePr -> if (!repo.uiStateFlow.value.authRequired) {
                                val accent = effect.event.accentHex
                                    ?.let { ColorMath.parseHexColor(it, currentPalette.accentPrimary) }
                                    ?: currentPalette.accentPrimary
                                prCelebration?.show(effect.event, currentPalette, accent)
                            }
                            is KioskEffect.DismissRepPrompt -> {
                                // Its set ended elsewhere (a phone's log, the workout's end), or the
                                // weight may be coming on: it is modal and must not cover WEIGHT OFF.
                                // A show() just queued (ConfirmReps right before) is committed first,
                                // so the lookup finds it. Posted, never run inline: this collector
                                // runs on Main.immediate, so an effect emitted from inside a fragment
                                // transaction (the dialog's own safety close in onStart, while its
                                // show() is executing) would otherwise flush the FragmentManager
                                // re-entrantly, which throws. A posted message runs after the
                                // transaction (and after the show() commit already queued). Only
                                // this prompt's dialog: a newer prompt's (another id) is left open.
                                val promptId = effect.promptId
                                window.decorView.post { dismissRepPromptDialog(promptId) }
                            }
                        }
                    }
                }

                // 5. Auto-Complete countdown label and drain. With the cables still, telemetry frames
                // repeat and the StateFlow drops them, so nothing else redraws it: tick it while a
                // countdown is showing. Display only; the repository decides when it runs out.
                launch {
                    repo.uiStateFlow
                        .map { it.autoCompleteCountdown != null && it.hardwareConnected }
                        .distinctUntilChanged()
                        .collectLatest { showing ->
                            while (showing) {
                                renderAutoCompleteCountdown(repo.uiStateFlow.value)
                                delay(AUTO_COMPLETE_REFRESH_MS)
                            }
                        }
                }

                // 6. Weekly streak flame on the active lifter's pill ("Try new History" only): read on IO
                // when the lifter, week start, logged-set count, local day, time zone or switch changes.
                launch {
                    val pills = binding.profilePillsContainer
                    StreakFlame.streaks(this@MainActivity, pills, repo.localDb, repo.uiStateFlow, repo.setsLoggedFlow, app.prefs)
                        .collect { shown -> StreakFlame.show(pills, shown, currentPalette) }
                }
            }
        }
    }

    private fun resetHotPathCaches() {
        lastRepCount = Int.MIN_VALUE
        lastRepAdjustButtons = null
        lastWeightCenterInfo = ""
        lastArmSyncKey = ""
        lastAccessory = ""
        lastModeKey = ""
        lastSymStatus = null
        lastSymBadgeText = ""
        lastLeftPct = Int.MIN_VALUE
        lastRightPct = Int.MIN_VALUE
        lastVelCurrentStr = ""
        lastVelUnitStr = ""
        lastVelPeakStr = ""
        lastVelDropStr = ""
        lastVelDropWarn = null
        lastFatigueAlert = null
        lastHardwareStatusKey = ""
        lastPartnerKey = ""
    }

    private fun renderCompletedReps(reps: Int) {
        if (reps != lastRepCount) {
            lastRepCount = reps
            binding.tvCompletedReps.text = reps.toString()
        }
    }

    /**
     * Enables the −1 / +1 buttons while a set is live or its count is held ([RepAdjustPolicy]). Runs
     * on every telemetry frame (the weight state) and count change; does nothing unless it changed.
     * Disabled shows as dimmed text, not view alpha, which PressFeedback animates back to 1.
     */
    private fun renderRepAdjust(weightOn: Boolean = app.repository.telemetryFlow.value.weightEnabled) {
        val repo = app.repository
        val ui = repo.uiStateFlow.value
        val buttons = RepAdjustPolicy.buttons(
            locked = ui.authRequired || ui.authChecking,
            weightOn = weightOn,
            setReps = repo.setRepCountFlow.value,
            held = repo.setRepHeldFlow.value,
            releaseLogPending = repo.setRepReleaseLogPendingFlow.value
        )
        if (buttons == lastRepAdjustButtons) return
        lastRepAdjustButtons = buttons
        styleRepAdjustButton(binding.btnRepMinus, buttons.minus)
        styleRepAdjustButton(binding.btnRepPlus, buttons.plus)
    }

    private fun styleRepAdjustButton(button: TextView, enabled: Boolean) {
        button.isEnabled = enabled
        val p = currentPalette
        button.setTextColor(if (enabled) p.textPrimary else ColorMath.withAlpha(p.textMuted, 0.45f))
    }

    /** 30Hz hot path: updates custom Canvas views directly; skips all unchanged Drawables & text! */
    private fun renderTelemetryHotPath(frame: TelemetryFrame, ui: KioskUiState) {
        renderRepAdjust(frame.weightEnabled)
        val unit = ui.activeUnit
        binding.loadDialView.updateTelemetry(
            enabled = frame.weightEnabled,
            targetLb = frame.targetWeightLb,
            appliedLb = frame.appliedResistanceLb,
            unit = unit,
            maxLb = ui.weightLimits.maxLb
        )
        binding.leftCableBar.updateCable(frame.leftCable, unit)
        binding.rightCableBar.updateCable(frame.rightCable, unit)

        val pr1Rm = ui.activeExercisePr?.oneRepMaxEst
        val centerInfo = when {
            pr1Rm != null && pr1Rm > 0 -> "${((frame.targetWeightLb / pr1Rm) * 100.0).roundToInt()}% 1RM"
            frame.modifierPct > 0 -> "+${frame.modifierPct}% ${frame.profileMode.uppercase(Locale.US)}"
            else -> ui.weightLimits.rangeLabel(unit)
        }
        if (centerInfo != lastWeightCenterInfo) {
            lastWeightCenterInfo = centerInfo
            binding.tvWeightCenterInfo.text = centerInfo
        }

        // Kiosk-wide VBT & Symmetry switch, then the lifter's layout (both halves hidden = no strip)
        val showTelemetry = ui.telemetryDisplayMode == TelemetryDisplayMode.ALWAYS &&
            (layoutShowsSymmetry || layoutShowsVelocity)
        val targetVis = if (showTelemetry) View.VISIBLE else View.GONE
        if (binding.telemetryStrip.visibility != targetVis) {
            binding.telemetryStrip.visibility = targetVis
            if (targetVis == View.VISIBLE) {
                renderVbtHotPath(app.repository.vbtFlow.value, ui)
            }
        }

        renderArmAlignmentBadgeIfChanged(frame, ui)
        renderAccessoryButtonsIfChanged(frame.accessory)
        renderDynamicModeButtonsIfChanged(
            frame.profileMode,
            frame.modifierPct,
            frame.targetWeightLb,
            unit,
            ui.experimentalModesEnabled
        )
        renderAutoCompleteCountdown(ui)
    }

    /**
     * Auto-Complete Set countdown: the Complete & Log Set button drains (a dark overlay grows from
     * the right) and reads "Logging set in Ns"; the ✕ next to it cancels. Driven from the 30Hz hot
     * path and a short tick while it shows (progress) and discrete state (start/stop), with diffed
     * text/background writes.
     */
    private fun renderAutoCompleteCountdown(ui: KioskUiState) {
        val cd = ui.autoCompleteCountdown?.takeIf { ui.hardwareConnected }
        val active = cd != null
        if (active != lastAutoCompleteActive) {
            lastAutoCompleteActive = active
            if (active && binding.btnCompleteSet.width > 0) {
                // Keep the button from changing width as the label changes.
                binding.btnCompleteSet.minWidth = binding.btnCompleteSet.width
            }
            binding.btnCompleteSet.background = if (active) completeSetCountdownBg else completeSetIdleBg
            binding.btnCancelAutoComplete.visibility = if (active) View.VISIBLE else View.GONE
            if (!active) {
                binding.btnCompleteSet.text = COMPLETE_SET_LABEL
                lastAutoCompleteLabel = ""
            }
        }
        if (cd == null) return
        val now = AutoCompleteSetTimer.nowMs()
        completeSetCountdownBg?.setLevel((cd.elapsedFraction(now) * 10000f).roundToInt())
        val label = "Logging set in ${cd.secondsRemaining(now)}s"
        if (label != lastAutoCompleteLabel) {
            lastAutoCompleteLabel = label
            binding.btnCompleteSet.text = label
        }
    }

    private fun createCountdownButtonDrawable(p: SwonalPalette, d: Float, radiusDp: Float): LayerDrawable {
        val base = p.accentPillDrawable(d, radiusDp, interactive = false)
        val overlay = GradientDrawable().apply {
            setColor(0x59000000)
            cornerRadius = radiusDp * d
        }
        // Drains from the right as the countdown runs.
        val drain = ClipDrawable(overlay, Gravity.RIGHT, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(base, drain))
    }

    private fun renderVbtHotPath(vbt: VbtMetrics, ui: KioskUiState) {
        if (binding.telemetryStrip.visibility != View.VISIBLE) return
        val unit = ui.activeUnit
        val sym = vbt.symmetry
        val p = currentPalette
        val d = resources.displayMetrics.density

        binding.symmetrySliderView.updateSymmetry(sym)
        binding.velocityGaugeView.updateFillPercent(vbt.gaugeFillPercent)

        if (sym.leftLoadPct != lastLeftPct) {
            lastLeftPct = sym.leftLoadPct
            binding.tvSymLeftPct.text = "L ${sym.leftLoadPct}%"
        }
        if (sym.rightLoadPct != lastRightPct) {
            lastRightPct = sym.rightLoadPct
            binding.tvSymRightPct.text = "R ${sym.rightLoadPct}%"
        }

        val badgeStr = String.format(Locale.US, "%s • Δ %.1f", sym.status.name, sym.positionDelta)
        if (badgeStr != lastSymBadgeText) {
            lastSymBadgeText = badgeStr
            binding.tvSymmetryBadge.text = badgeStr
        }
        if (sym.status != lastSymStatus) {
            lastSymStatus = sym.status
            when (sym.status) {
                SymmetryStatus.CRITICAL -> {
                    binding.tvSymmetryBadge.background = p.criticalBannerDrawable(d, 8f)
                    binding.tvSymmetryBadge.setTextColor(p.criticalText)
                }
                SymmetryStatus.DRIFT -> {
                    binding.tvSymmetryBadge.background = p.warningPillDrawable(d, 8f)
                    binding.tvSymmetryBadge.setTextColor(p.warningText)
                }
                SymmetryStatus.BALANCED -> {
                    binding.tvSymmetryBadge.background = p.accentMutedDrawable(d, 8f, 1f, interactive = false)
                    binding.tvSymmetryBadge.setTextColor(p.accentInk)
                }
            }
        }

        val velStr = Units.formatVelocityValue(vbt.currentVelocityCmSec, unit)
        if (velStr != lastVelCurrentStr) {
            lastVelCurrentStr = velStr
            binding.tvVelocityCurrent.text = velStr
        }
        val velUnit = Units.velocityUnitLabel(unit)
        if (velUnit != lastVelUnitStr) {
            lastVelUnitStr = velUnit
            binding.tvVelocityUnit.text = velUnit
        }
        val peakStr = "Peak ${Units.formatVelocity(vbt.peakSetVelocityCmSec, unit)}"
        if (peakStr != lastVelPeakStr) {
            lastVelPeakStr = peakStr
            binding.tvVelocityPeak.text = peakStr
        }
        val dropStr = String.format(Locale.US, "-%.0f%% Velocity Drop", vbt.velocityDropPct)
        if (dropStr != lastVelDropStr) {
            lastVelDropStr = dropStr
            binding.tvVelocityDrop.text = dropStr
        }
        val dropWarn = vbt.velocityDropPct >= 25.0
        if (dropWarn != lastVelDropWarn) {
            lastVelDropWarn = dropWarn
            binding.tvVelocityDrop.setTextColor(if (dropWarn) p.warningText else p.accentInk)
        }
        if (vbt.fatigueAlert != lastFatigueAlert) {
            lastFatigueAlert = vbt.fatigueAlert
            binding.btnEnableSpotterAlert.visibility = if (vbt.fatigueAlert) View.VISIBLE else View.GONE
            binding.tvVelocityPeak.visibility = if (vbt.fatigueAlert) View.GONE else View.VISIBLE
        }
    }

    private fun findTodayScheduledRoutine(ui: KioskUiState): com.swonal.kiosk.model.WorkoutTemplate? {
        val todayDow = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) - 1 // 0=Sun..6=Sat
        val activeUserId = ui.activeUser?.id
        // Archived routines keep their schedule (for when they're restored) but are never today's pick.
        val matchingForUser = ui.templates.firstOrNull { tpl ->
            tpl.archivedAt == null && todayDow in tpl.scheduleDays && (activeUserId == null || tpl.userId == activeUserId)
        }
        return matchingForUser ?: ui.templates.firstOrNull { tpl -> tpl.archivedAt == null && todayDow in tpl.scheduleDays }
    }

    private fun renderDiscreteUiState(ui: KioskUiState, telemetry: TelemetryFrame) {
        // 1. Opaque Auth Lock Privacy Scrim + Dialog
        binding.authLockScrim.visibility = if (ui.authRequired) View.VISIBLE else View.GONE
        if (ui.authRequired) {
            profileMenu?.dismiss()
            prCelebration?.dismiss()
            audioPopup?.dismiss()
            hideWorkoutSummaryForLock()
        } else {
            maybeShowPendingWorkoutSummary()
        }
        if (ui.authRequired) {
            showDialogOnce("auth_lock") { AuthLockDialog() }
        }

        // 2. Theme & Accent Palette (honors "dark" | "light" | "system")
        val sysNight = SwonalThemeTokens.isSystemNight(this)
        val paletteKey = "${ui.activeThemeMode}|${ui.activeAccentHex}|$sysNight"
        if (paletteKey != lastPaletteKey) {
            lastPaletteKey = paletteKey
            currentPalette = SwonalThemeTokens.resolve(ui.activeThemeMode, ui.activeAccentHex, sysNight)
            resetHotPathCaches()
            applyPaletteToAllViews(currentPalette)
        }
        val p = currentPalette
        val d = resources.displayMetrics.density

        // 2b. The lifter's workout-screen layout (applied only while live telemetry confirms the weight off)
        val mayChange = !telemetry.weightEnabled && app.repository.workoutScreenMayChange()
        syncWorkoutLayout(ui, mayChange)
        if (mayChange) refreshElementLayout(ui)
        editingLayout?.let { if (it.isAdded && !it.allowed()) it.dismissAllowingStateLoss() }

        // 3. Household Profile Pills
        val usersKey = ui.users.joinToString("|") { "${it.id}:${it.name}:${it.accentColor}" } +
            "::active=${ui.activeUser?.id}::dark=${p.isDark}"
        if (usersKey != lastUsersKey) {
            lastUsersKey = usersKey
            rebuildProfilePills(ui)
            StreakFlame.onPillsRebuilt(binding.profilePillsContainer, ui, currentPalette)
        }

        // 4. Partner Work-In Toggle (diffed to avoid per-second drawable reallocations)
        val todayScheduled = findTodayScheduledRoutine(ui)
        if (todayScheduled != null && ui.activeTemplateName != todayScheduled.name) {
            binding.btnTodayRoutine.visibility = View.VISIBLE
            binding.tvTodayRoutine.text = "Today: ${todayScheduled.name} ▶"
        } else {
            binding.btnTodayRoutine.visibility = View.GONE
        }

        val partnerKey = "${ui.users.size >= 2}|${ui.sessionState.partnerModeEnabled}|${ui.activeUser?.name}|${ui.partnerUser?.name}"
        if (partnerKey != lastPartnerKey) {
            lastPartnerKey = partnerKey
            if (ui.users.size >= 2) {
                binding.btnPartnerMode.visibility = View.VISIBLE
                val enabled = ui.sessionState.partnerModeEnabled
                binding.tvPartnerLabel.text = if (enabled) {
                    "Work In: ${ui.activeUser?.name ?: "A"} ⇄ ${ui.partnerUser?.name ?: "B"}"
                } else {
                    "Work In"
                }
                binding.btnPartnerMode.background = if (enabled) p.accentPillDrawable(d, 12f) else p.elevatedPillDrawable(d, 12f)
                val fg = if (enabled) p.accentTextColor else p.textPrimary
                binding.tvPartnerLabel.setTextColor(fg)
                binding.ivPartnerIcon.setColorFilter(if (enabled) fg else p.accentInk)
            } else {
                binding.btnPartnerMode.visibility = View.GONE
            }
        }

        // 5. Hardware Telemetry Status Pill + Pulsing Connected Dot
        val hwKey = "${ui.syncMode}|${ui.syncConnected}|${ui.pendingSyncCount}|${ui.localFailSafeConnected}|${ui.wsConnected}|${ui.daemonConnected}|${ui.isMockMode}"
        if (hwKey != lastHardwareStatusKey) {
            lastHardwareStatusKey = hwKey
            val dotDrawable = GradientDrawable().apply { shape = GradientDrawable.OVAL }
            val connectedLive = ui.hardwareConnected
            when {
                connectedLive && ui.syncMode == com.swonal.kiosk.net.SyncMode.STANDALONE -> {
                    binding.btnHardwareStatus.background = p.accentMutedDrawable(d, 12f, 1.5f)
                    binding.tvHardwareStatus.text = if (ui.isMockMode) "MOCK 30Hz" else "STANDALONE 30Hz"
                    binding.tvHardwareStatus.setTextColor(p.accentInk)
                    dotDrawable.setColor(if (p.isDark) p.accentPrimary else p.accentInk)
                }
                connectedLive && ui.syncMode == com.swonal.kiosk.net.SyncMode.SERVER_SYNC -> {
                    binding.btnHardwareStatus.background = p.accentMutedDrawable(d, 12f, 1.5f)
                    val base = if (ui.isMockMode) "MOCK 30Hz" else "TONAL CDC 30Hz"
                    binding.tvHardwareStatus.text = if (ui.syncConnected) {
                        "$base • SYNC"
                    } else if (ui.pendingSyncCount > 0) {
                        "STANDALONE • Q${ui.pendingSyncCount}"
                    } else {
                        "$base • LOCAL"
                    }
                    binding.tvHardwareStatus.setTextColor(p.accentInk)
                    dotDrawable.setColor(if (p.isDark) p.accentPrimary else p.accentInk)
                }
                else -> {
                    binding.btnHardwareStatus.background = p.warningPillDrawable(d, 12f, interactive = true)
                    binding.tvHardwareStatus.text = "DAEMON WAIT"
                    binding.tvHardwareStatus.setTextColor(p.warningText)
                    dotDrawable.setColor(0xFFFBBF24.toInt())
                }
            }
            binding.statusDot.background = dotDrawable
            updateStatusDotPulse(connectedLive)
        }

        // 6. Queued Workout & Safety Cutout Banners
        val queued = ui.sessionState.queuedWorkout
        if (queued != null) {
            binding.queuedWorkoutBanner.visibility = View.VISIBLE
            binding.tvQueuedTitle.text = queued.templateName
        } else {
            binding.queuedWorkoutBanner.visibility = View.GONE
        }

        val safety = ui.safetyEvent
        if (safety != null) {
            binding.safetyCutoutBanner.visibility = View.VISIBLE
            binding.tvSafetyTitle.text = "SAFETY CUTOUT: ${safety.reason}"
            val deltaStr = safety.delta?.let { String.format(Locale.US, " (Bar Δ %.1f)", it) } ?: ""
            binding.tvSafetyBody.text = "Resistance safely disabled$deltaStr. Level cables before re-engaging."
        } else {
            binding.safetyCutoutBanner.visibility = View.GONE
        }

        // 7. Exercise Header Card
        val ex = ui.activeExercise
        val step = ui.currentStep
        binding.tvRoutinePill.text = if (ui.activeTemplateName != null && step != null) {
            "${ui.activeTemplateName} • ${step.blockType.replace('_', ' ')} • Step ${ui.currentStepIdx + 1}/${ui.routineSteps.size}"
        } else {
            "FREE LIFT MODE"
        }
        val exerciseMissing = ex == null && ui.missingExerciseId != null
        binding.tvMuscleGroup.text = ex?.muscleGroup ?: ""
        val sides = SidesLabel.sidesOf(ex)
        val sidesTag = SidesLabel.tag(sides)
        binding.tvSidesTag.text = sidesTag ?: ""
        binding.tvSidesTag.visibility = if (sidesTag != null) View.VISIBLE else View.GONE
        binding.tvExerciseTitle.text = ex?.name ?: if (exerciseMissing) MISSING_EXERCISE_TITLE else "Select Movement"
        binding.tvExerciseSubtitle.text = if (exerciseMissing) {
            MISSING_EXERCISE_HINT
        } else if (step != null) {
            SidesLabel.setLine(step, sides)
        } else {
            ex?.notes ?: "Tap weight gauge or use handle click to engage"
        }

        // 8. Docked Stepper & Form Demo Row (Fixed height = zero layout jump)
        val inRoutine = ui.routineSteps.isNotEmpty()
        binding.tvPrevLabel.text = if (inRoutine) "Prev Step" else "Prev Exercise"
        binding.tvNextLabel.text = if (inRoutine) "Next Step" else "Next Exercise"

        val mediaUrl = resolveMediaUrl(ui.serverUrl, ex?.mediaUrl)
        if (ui.showDemoPip && !mediaUrl.isNullOrBlank() && ex != null) {
            binding.formDemoCard.visibility = View.VISIBLE
            binding.tvCenteredStepStatus.visibility = View.GONE
            binding.btnRestoreFormDemo.visibility = View.GONE
            binding.tvFormDemoName.text = ex.name
            loadFormDemoMedia(mediaUrl)
        } else {
            binding.formDemoCard.visibility = View.GONE
            releaseFormDemoVideo()
            if (ui.activeTemplateName != null && ui.routineSteps.isNotEmpty()) {
                binding.tvCenteredStepStatus.visibility = View.VISIBLE
                binding.tvCenteredStepStatus.text = "${ui.activeTemplateName} • Step ${ui.currentStepIdx + 1} / ${ui.routineSteps.size}"
            } else {
                binding.tvCenteredStepStatus.visibility = View.GONE
            }
            binding.btnRestoreFormDemo.visibility =
                if (!mediaUrl.isNullOrBlank() && !ui.showDemoPip) View.VISIBLE else View.GONE
        }

        // 9. Weight Stepper Labels (LB vs KG)
        if (Units.isKg(ui.activeUnit)) {
            binding.btnStepMinusLarge.text = "-2.5"
            binding.btnStepMinusSmall.text = "-0.5"
            binding.btnStepPlusSmall.text = "+0.5"
            binding.btnStepPlusLarge.text = "+2.5"
        } else {
            binding.btnStepMinusLarge.text = "-5"
            binding.btnStepMinusSmall.text = "-1"
            binding.btnStepPlusSmall.text = "+1"
            binding.btnStepPlusLarge.text = "+5"
        }

        // 10. Rest Timer Overlay & Atmospheric Edge Glow
        val restSec = ui.restSecondsRemaining
        binding.backdropView.setRestTimerActive(restSec > 0)
        if (restSec > 0) {
            binding.restTimerOverlay.visibility = View.VISIBLE
            binding.tvRestCountdown.text = Units.formatCountdown(restSec)
        } else {
            binding.restTimerOverlay.visibility = View.GONE
        }

        // 11. PR 1RM, PR Celebration & Progressive Overload Badges
        val pr = ui.activeExercisePr
        if (pr != null && pr.oneRepMaxEst > 0) {
            val est = Units.formatCompactWeight(pr.oneRepMaxEst, ui.activeUnit)
            val maxW = Units.formatCompactWeight(pr.maxWeightLb, ui.activeUnit)
            binding.tvPrBadge.text = "PR 1RM: $est ${ui.activeUnit} (Max $maxW ${ui.activeUnit})"
            binding.tvPrBadge.setTextColor(p.accentInk)
            binding.ivPrTrophy.setColorFilter(p.accentInk)
        } else {
            binding.tvPrBadge.text = "PR 1RM: Baseline Pending"
            binding.tvPrBadge.setTextColor(p.textMuted)
            binding.ivPrTrophy.setColorFilter(p.textMuted)
        }

        if (!ui.lastPrBanner.isNullOrBlank()) {
            binding.prCelebrationPill.visibility = View.VISIBLE
            binding.tvPrCelebration.text = "NEW PR! ${ui.lastPrBanner}"
        } else {
            binding.prCelebrationPill.visibility = View.GONE
        }

        val overload = ui.overloadSuggestion
        // On AUTO routine steps Auto-Adjust Weights already handles progression and the older +5 lb hint
        // could contradict it. Everywhere else (Free Lift, fixed-weight steps) Auto-Adjust doesn't apply.
        val autoAdjustHandles = ui.autoAdjustWeights && step?.autoWeight == true
        if (overload != null && overload.ready && !autoAdjustHandles && !shownLayout.isHidden(WorkoutCard.PR_LINE)) {
            binding.overloadReadyPill.visibility = View.VISIBLE
            val bump = Units.formatCompactWeight(overload.recommendedBumpLb, ui.activeUnit)
            binding.tvOverloadReady.text = "+$bump ${ui.activeUnit} Ready"
        } else {
            binding.overloadReadyPill.visibility = View.GONE
        }

        // 12. Set Control Deck
        if (step != null) {
            binding.tvTargetReps.visibility = View.VISIBLE
            binding.tvTargetReps.text = "/ ${step.targetReps}"
        } else {
            binding.tvTargetReps.visibility = View.GONE
        }
        binding.btnFinishWorkout.visibility =
            if (ui.sessionState.activeSessionId != null) View.VISIBLE else View.GONE
        renderAutoCompleteCountdown(ui)

        val nextStep = ui.nextStep
        // In Work-In the next set is the next partner's, so preview their attachment.
        val nextEx = ui.nextExercise?.let { ex -> ex.copy(accessory = ui.accessoryFor(ex, nextStep, ui.nextLifterId)) }
        val upNextMode = shownLayout.modeOf(WorkoutCard.UP_NEXT)
        binding.upNextCard.visibility = if (upNextMode == CardMode.HIDDEN) View.GONE else View.VISIBLE
        if (nextStep != null && nextEx != null) {
            val nextSides = SidesLabel.sidesOf(nextEx)
            // The sides word goes in the heading: the one-line meta is cut off at the end. Compact shows
            // the title line only (no heading), so the word goes at the start of that line instead.
            binding.tvUpNextLabel.text = SidesLabel.upNextLabel(nextSides)
            binding.tvUpNextTitle.text =
                if (upNextMode == CardMode.COMPACT) SidesLabel.compactUpNextTitle(nextEx.name, nextSides) else nextEx.name
            binding.tvUpNextMeta.visibility = if (upNextMode == CardMode.SHOWN) View.VISIBLE else View.GONE
            binding.tvUpNextMeta.text =
                "${nextEx.accessory} • ${ArmPositionSets.targetCoords(nextEx)} • ${nextStep.targetReps} reps"
        } else {
            binding.tvUpNextLabel.text = SidesLabel.upNextLabel(null)
            binding.tvUpNextMeta.visibility = View.GONE
            binding.tvUpNextTitle.text = if (inRoutine) {
                "Final Step in Routine"
            } else {
                "Free Lift — Tap Routines to Load"
            }
        }

        val coachCfg = ui.coachConfig
        // A coach set up or removed mid-set shows or hides the bar once the weight is off (syncWorkoutLayout).
        val showCoach = coachBarGate.applied
        binding.inlineCoachRow.visibility =
            if (showCoach && !shownLayout.isHidden(WorkoutCard.COACH)) View.VISIBLE else View.GONE
        if (showCoach) {
            binding.tvCoachPreview.text = ui.coachReply
                ?: "Ask AI Coach (${coachCfg?.provider?.uppercase()}) about PRs, form, or say 'Add 5 lbs'..."
            val act = ui.coachAction
            if (act != null && act.label.isNotBlank()) {
                binding.btnCoachSuggestedAction.visibility = View.VISIBLE
                binding.btnCoachSuggestedAction.text = act.label
            } else {
                binding.btnCoachSuggestedAction.visibility = View.GONE
            }
        }

        // 13. Music Dock
        renderMusicDock(ui)

        // 14. Re-sync telemetry & VBT-coupled highlights (cheap due to diff caches)
        renderTelemetryHotPath(telemetry, ui)
        renderVbtHotPath(app.repository.vbtFlow.value, ui)
    }

    /**
     * Offers the lifter's layout to [layoutGate] and, if it changed, lays the optional cards out
     * again. Only hides or shrinks optional cards ([WorkoutCard]). Also offers whether a coach is set
     * up to [coachBarGate] (the bar itself is shown by the render). Returns true when either changed.
     */
    private fun syncWorkoutLayout(ui: KioskUiState, mayChange: Boolean): Boolean {
        val coachChanged = coachBarGate.offer(ui.coachConfigured, weightEngaged = !mayChange)
        if (!layoutGate.offer(ui.workoutLayout, weightEngaged = !mayChange)) return coachChanged
        applyWorkoutLayout(layoutGate.applied)
        return true
    }

    internal fun layoutPicker(onPick: (String) -> Unit) = WorkoutElementPicker(binding.mainColumn, onPick)

    internal fun layoutEditorStarted(editor: StockLayoutDialog) { editingLayout = editor }
    internal fun layoutEditorStopped(editor: StockLayoutDialog) {
        if (editingLayout === editor) editingLayout = null
    }

    private fun refreshElementLayout(ui: KioskUiState) {
        stockElements.apply(ui.workoutLayout.elements(ui.activeThemeMode))
    }

    /** Apply held changes once live telemetry permits the workout screen to change. */
    private fun onWeightObserved(engagedNow: Boolean) {
        editingLayout?.let { if (it.isAdded && (engagedNow || !it.allowed())) it.dismissAllowingStateLoss() }
        if (!engagedNow && app.repository.workoutScreenMayChange()) refreshElementLayout(app.repository.uiStateFlow.value)
        if (engagedNow) {
            if (audioPopup?.isShowing == true) audioPopup?.dismiss()
        } else if (layoutGate.pending != null || coachBarGate.pending != null) {
            val repo = app.repository
            if (!repo.workoutScreenMayChange()) return
            val ui = repo.uiStateFlow.value
            if (syncWorkoutLayout(ui, mayChange = true)) renderDiscreteUiState(ui, repo.telemetryFlow.value)
        }
    }

    /** The parts of a layout that don't depend on other state; the rest is read by the render functions. */
    private fun applyWorkoutLayout(layout: WorkoutLayout) {
        audioPopup?.dismiss()
        layoutShowsSymmetry = layout.isShown(WorkoutCard.SYMMETRY)
        layoutShowsVelocity = layout.isShown(WorkoutCard.VELOCITY)
        binding.symmetryColumn.visibility = if (layoutShowsSymmetry) View.VISIBLE else View.GONE
        binding.velocityColumn.visibility = if (layoutShowsVelocity) View.VISIBLE else View.GONE
        binding.telemetryDivider.visibility =
            if (layoutShowsSymmetry && layoutShowsVelocity) View.VISIBLE else View.GONE
        binding.tvUpNextLabel.visibility =
            if (layout.modeOf(WorkoutCard.UP_NEXT) == CardMode.SHOWN) View.VISIBLE else View.GONE
        binding.prBadgePill.visibility = if (layout.isHidden(WorkoutCard.PR_LINE)) View.GONE else View.VISIBLE
        if (layout.isHidden(WorkoutCard.AUDIO) && inlineVoiceActive) stopInlineVoiceControl()
        renderLastTime()
    }

    /** The "Last time" line: gone when the lifter hid it, otherwise as [LastTimeLine.render] shows it. */
    private fun renderLastTime() {
        if (shownLayout.isHidden(WorkoutCard.LAST_TIME)) {
            if (binding.tvLastTime.visibility != View.GONE) binding.tvLastTime.visibility = View.GONE
        } else {
            LastTimeLine.render(binding.tvLastTime, lastTimeText)
        }
    }

    private fun updateStatusDotPulse(shouldPulse: Boolean) {
        if (shouldPulse) {
            if (statusDotAnimator == null) {
                statusDotAnimator = ObjectAnimator.ofFloat(binding.statusDot, View.ALPHA, 1f, 0.30f).apply {
                    duration = 900L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
            }
        } else {
            statusDotAnimator?.cancel()
            statusDotAnimator = null
            binding.statusDot.alpha = 1f
        }
    }

    private fun renderMusicDock(ui: KioskUiState) {
        // The lifter's audio layout: the DEVICE volume + Voice row in the dock (today), behind a
        // top-bar speaker button (popup), or hidden. A music error still shows in the dock.
        val audioMode = shownLayout.modeOf(WorkoutCard.AUDIO)
        val showAudioButton = ui.musicConfigured && audioMode == CardMode.BUTTON
        binding.btnAudioControls.visibility = if (showAudioButton) View.VISIBLE else View.GONE
        if (!showAudioButton) audioPopup?.dismiss()
        // The device controls are available without a music provider, as on the stock screen.
        val showRow = !ui.musicConfigured || audioMode == CardMode.SHOWN
        val hasError = ui.musicConfigured && !ui.musicError.isNullOrBlank()
        binding.musicDock.visibility = if (showRow || hasError) View.VISIBLE else View.GONE
        if (audioPopup?.isShowing != true) {
            binding.deviceVolumeRow.visibility = if (showRow) View.VISIBLE else View.GONE
        }
        if (!ui.musicConfigured) {
            binding.musicErrorRow.visibility = View.GONE
            binding.ivMuteChimes.setImageResource(if (ui.soundMuted) R.drawable.ic_volume_x else R.drawable.ic_activity)
            binding.ivMuteChimes.setColorFilter(if (ui.soundMuted) currentPalette.textMuted else currentPalette.accentInk)
            syncDeviceVolumeSlider()
            return
        }
        val ms = ui.musicState

        if (!ui.musicError.isNullOrBlank()) {
            binding.musicErrorRow.visibility = View.VISIBLE
            binding.tvMusicError.text = ui.musicError
        } else {
            binding.musicErrorRow.visibility = View.GONE
        }

        binding.tvTrackTitle.text = ms.trackName.ifBlank { "Not Playing" }
        val activeDev = ui.musicDevices.firstOrNull { it.isActive || it.id == ms.activeDeviceId }
        val defaultLibrespot = SwonalRepository.findLibrespotDevice(ui.musicDevices)
        val rawSpeaker = activeDev?.name ?: defaultLibrespot?.name ?: "Select Speaker"
        val speakerDisplayName = rawSpeaker
            .replace(Regex("\\(?librespot\\)?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
            .ifBlank { "Tonal Speakers" }
        binding.tvActiveSpeaker.text = speakerDisplayName

        binding.tvTrackSubtitle.text = if (ms.isConnected) {
            ms.artistName.ifBlank { "Spotify Connect" }
        } else {
            "Connect a music service to play"
        }
        binding.tvDuckedBadge.visibility = if (ms.isDucked) View.VISIBLE else View.GONE
        (application as? SwonalApp)?.librespotAudioBridge?.setDucked(ms.isDucked)

        val pct = if (ms.durationMs > 0) ((ms.progressMs * 1000L) / ms.durationMs).toInt().coerceIn(0, 1000) else 0
        binding.musicProgressBar.progress = pct

        val artUrl = ms.artworkUrl
        if (artUrl != lastAlbumArtUrl) {
            lastAlbumArtUrl = artUrl
            if (!artUrl.isNullOrBlank()) {
                binding.ivAlbumArt.visibility = View.VISIBLE
                binding.ivAlbumArt.load(artUrl) { crossfade(true) }
            } else {
                binding.ivAlbumArt.visibility = View.GONE
            }
        }

        binding.ivMusicPlayPause.setImageResource(if (ms.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        val transportAlpha = if (ms.isConnected) 1.0f else 0.40f
        binding.btnMusicPrev.alpha = transportAlpha
        binding.btnMusicPlayPause.alpha = transportAlpha
        binding.btnMusicNext.alpha = transportAlpha
        binding.btnMusicPrev.isEnabled = ms.isConnected
        binding.btnMusicPlayPause.isEnabled = ms.isConnected
        binding.btnMusicNext.isEnabled = ms.isConnected

        val vol = (ms.volumePct ?: 70).coerceIn(0, 100)
        if (!seekingVolume) {
            binding.musicVolumeSeek.progress = vol
            binding.tvVolumePct.text = "$vol%"
        }
        syncDeviceVolumeSlider()

        binding.ivMuteChimes.setImageResource(if (ui.soundMuted) R.drawable.ic_volume_x else R.drawable.ic_activity)
        binding.ivMuteChimes.setColorFilter(if (ui.soundMuted) currentPalette.textMuted else currentPalette.accentInk)
    }

    private fun renderArmAlignmentBadgeIfChanged(frame: TelemetryFrame, ui: KioskUiState) {
        // No exercise (e.g. a routine step whose exercise is missing): the diagram drops the previous
        // movement's target and shows the live arms in neutral colours.
        // Judge the attachment against the routine item's / lifter's pick, not just the catalog default.
        val ex = ui.activeExercise?.let { it.copy(accessory = ui.accessoryFor(it, ui.currentStep)) }
        val alignment = ex?.let { ArmAlignmentHelper.evaluate(frame, it) }
        val arms = frame.armPositions

        // Reset chime transition state & attachment confirmation whenever the active exercise changes
        if (ex == null || alignment == null) {
            lastArmExerciseId = null
            lastArmStatus = null
        } else if (lastArmExerciseId != ex.id) {
            lastArmExerciseId = ex.id
            lastArmStatus = alignment.status
            lastAccessory = ""
        } else if (lastArmStatus != null &&
            lastArmStatus != ArmAlignmentStatus.ALIGNED &&
            alignment.status == ArmAlignmentStatus.ALIGNED
        ) {
            app.soundEngine.muted = ui.soundMuted
            app.soundEngine.play(SwonalSoundEngine.Cue.ARM_ALIGNED)
            lastArmStatus = alignment.status
        } else {
            lastArmStatus = alignment.status
        }

        val key = if (ex == null) NO_ARM_TARGET_KEY else "${ArmSetupDiagram.targetKey(ex)}|${alignment?.status}"
        if (key == lastArmSyncKey && arms == lastArmDiagramArms) return
        lastArmSyncKey = key

        val diagram = ArmSetupDiagram.build(frame, ex, lastArmDiagram)
        lastArmDiagram = diagram
        lastArmDiagramArms = arms
        binding.armSetupDiagram.update(diagram)

        val p = currentPalette
        val d = resources.displayMetrics.density
        when {
            alignment?.status == ArmAlignmentStatus.UNLOCKED -> {
                binding.btnArmSync.background = p.warningPillDrawable(d, 10f, interactive = true)
                binding.btnArmInfo.setColorFilter(p.warningText)
            }
            diagram.allMatched -> {
                binding.btnArmSync.background = p.successPillDrawable(d, 10f, interactive = true)
                binding.btnArmInfo.setColorFilter(p.successText)
            }
            else -> {
                binding.btnArmSync.background = p.elevatedPillDrawable(d, 10f, interactive = true)
                binding.btnArmInfo.setColorFilter(p.textMuted)
            }
        }
    }

    private fun renderAccessoryButtonsIfChanged(activeAccessory: String) {
        val ui = app.repository.uiStateFlow.value
        val exId = ui.activeExercise?.id.orEmpty()
        val targetAcc = ui.activeAccessory ?: "HANDLES"
        val norm = activeAccessory.uppercase(Locale.US)
        // A confirmation is the confirming lifter's own: the next lifter has to confirm again
        if (confirmedAccessoryExerciseId != null && confirmedAccessoryUserId != ui.activeUser?.id) {
            confirmedAccessoryExerciseId = null
            confirmedAccessoryName = null
            confirmedAccessoryUserId = null
        }
        val isConfirmed = confirmedAccessoryExerciseId == exId && confirmedAccessoryName == targetAcc
        val cacheKey = "$exId|$targetAcc|$norm|$isConfirmed"
        if (cacheKey == lastAccessory) return
        lastAccessory = cacheKey

        val p = currentPalette
        val d = resources.displayMetrics.density
        val mapping = listOf(
            "HANDLES" to binding.btnAccHandles,
            "BAR" to binding.btnAccBar,
            "ROPE" to binding.btnAccRope,
            AccessoryCatalog.ANKLE_STRAPS to binding.btnAccStraps
        )
        mapping.forEach { (acc, view) ->
            // Only the attachment that is actually selected is highlighted. The exercise's
            // recommended attachment gets the amber/green confirm colors only while it is
            // the selected one, so picking another attachment turns it off like the rest.
            val isSelected = norm == acc
            val isTarget = acc == targetAcc
            val isSelectedTarget = isSelected && isTarget
            val isConfirmedTarget = isSelectedTarget && isConfirmed
            val isSelectedNonTarget = isSelected && !isTarget
            when {
                isConfirmedTarget -> {
                    view.background = p.successPillDrawable(d, 9f, interactive = true)
                    view.setTextColor(p.successText)
                    view.alpha = 1f
                }
                isSelectedTarget -> {
                    view.background = p.warningPillDrawable(d, 9f, interactive = true)
                    view.setTextColor(p.warningText)
                    view.alpha = 1f
                }
                isSelectedNonTarget -> {
                    view.background = p.accentMutedDrawable(d, 9f, 1.8f)
                    view.setTextColor(p.accentInk)
                    view.alpha = 1f
                }
                else -> {
                    view.background = p.elevatedPillDrawable(d, 9f)
                    view.setTextColor(p.textMuted)
                    view.alpha = 0.72f
                }
            }
        }
    }

    private fun renderDynamicModeButtonsIfChanged(
        activeMode: String,
        modifierPct: Int,
        targetWeightLb: Double,
        unit: String,
        experimentalEnabled: Boolean
    ) {
        val norm = activeMode.lowercase(Locale.US)
        val effPct = Units.effectiveModifierPct(norm, modifierPct)
        val key = "$norm|$effPct|$targetWeightLb|$unit|$experimentalEnabled"
        if (key == lastModeKey) return
        lastModeKey = key

        val p = currentPalette
        val d = resources.displayMetrics.density
        val modes = listOf(
            Triple("standard", "Standard", binding.btnModeStandard),
            Triple("spotter", "Spotter", binding.btnModeSpotter),
            Triple("burnout", "Burnout", binding.btnModeBurnout),
            Triple("eccentric", "Eccentric", binding.btnModeEccentric),
            Triple("chains", "Chains", binding.btnModeChains),
            Triple("smart_flex", "Smart Flex", binding.btnModeSmartFlex)
        )
        modes.forEach { (id, label, view) ->
            val selected = norm == id
            view.text = label
            view.background = if (selected) p.accentPillDrawable(d, 12f) else p.elevatedPillDrawable(d, 12f)
            view.setTextColor(if (selected) p.accentTextColor else p.textPrimary)
        }

        binding.experimentalModesRow.visibility = if (experimentalEnabled) View.VISIBLE else View.GONE
        if (experimentalEnabled) {
            binding.tvExperimentalModesBadge.background = GradientDrawable().apply {
                setColor(ColorMath.withAlpha(0xFFF59E0B.toInt(), if (p.isDark) 0.18f else 0.15f))
                cornerRadius = 8f * d
                setStroke((1f * d).toInt(), ColorMath.withAlpha(0xFFF59E0B.toInt(), 0.7f))
            }
            binding.tvExperimentalModesBadge.setTextColor(if (p.isDark) 0xFFFBBF24.toInt() else 0xFFB45309.toInt())

            val expModes = listOf(
                Triple("bell_eccentric", "Bell + Ecc", binding.btnModeBellEccentric),
                Triple("reverse_chains_eccentric", "Rev Chains + Ecc", binding.btnModeRevChainsEcc),
                Triple("chains_eccentric", "Chains + Ecc", binding.btnModeChainsEcc),
                Triple("quadratic_eccentric", "Quad + Ecc", binding.btnModeQuadEcc),
                Triple("perturbation", "Perturbation", binding.btnModePerturbation),
                Triple("reverse_chains", "Rev Chains", binding.btnModeRevChains),
                Triple("eccentric_reduction", "Ecc Reduction", binding.btnModeEccReduction)
            )
            expModes.forEach { (id, label, view) ->
                val selected = norm == id
                view.text = label
                view.background = if (selected) p.accentPillDrawable(d, 10f) else p.elevatedPillDrawable(d, 10f)
                view.setTextColor(if (selected) p.accentTextColor else p.textPrimary)
            }
        }

        val showModifierRow = Units.modeSupportsModifier(norm)
        binding.modifierControlRow.visibility = if (showModifierRow) View.VISIBLE else View.GONE
        if (showModifierRow) {
            val addedLb = Units.calculateDynamicAddedWeightLb(targetWeightLb, norm, effPct)
            val addedDisp = Units.formatCompactWeight(addedLb, unit)
            binding.tvModifierModeLabel.text = "${norm.replace('_', ' ').uppercase(Locale.US)} EXTRA LOAD"
            binding.tvModifierValue.text = "+$effPct% (+$addedDisp $unit)"
        }
        binding.tvModeDescription.text = when (norm) {
            "eccentric" -> "Eccentric — Adds +$effPct% extra load during the lowering phase"
            "chains" -> "Chains — Progressively adds up to +$effPct% as you extend the cables"
            "spotter" -> "Spotter — Automatically reduces weight if you slow down or stall mid-rep"
            "burnout" -> "Burnout — Gradually drops weight as you fatigue so you can push further"
            "smart_flex" -> "Smart Flex — Dynamically adds up to +$effPct% at your strongest point"
            "bell_eccentric" -> "Experimental: Bell + Eccentric — Bell curve resistance with +$effPct% eccentric load"
            "reverse_chains_eccentric" -> "Experimental: Rev Chains + Ecc — Heavier at start with +$effPct% eccentric load"
            "chains_eccentric" -> "Experimental: Chains + Ecc — Progressive chains with +$effPct% eccentric load"
            "quadratic_eccentric" -> "Experimental: Quad + Ecc — Quadratic ascending curve with +$effPct% eccentric load"
            "perturbation" -> "Experimental: Perturbation — Oscillating stability load up to +$effPct%"
            "reverse_chains" -> "Experimental: Reverse Chains — Heavier at the bottom (+$effPct%), lighter at full extension"
            "eccentric_reduction" -> "Experimental: Eccentric Reduction — Reduces resistance during the lowering phase ($effPct%)"
            else -> "Standard — Constant resistance through the full range of motion"
        }
    }

    private fun rebuildProfilePills(ui: KioskUiState) {
        profileMenu?.dismiss()
        val container = binding.profilePillsContainer
        container.removeAllViews()
        if (ui.users.size > 2) {
            val user = ui.users.firstOrNull { it.id == ui.activeUser?.id } ?: ui.users.first()
            container.addView(profilePill(user, user.id == ui.activeUser?.id, isTrigger = true) { anchor ->
                showProfileMenu(anchor, ui.users, ui.activeUser?.id) { app.repository.switchUser(it.id) }
            })
        } else {
            ui.users.forEach { user ->
                container.addView(profilePill(user, user.id == ui.activeUser?.id) { app.repository.switchUser(user.id) })
            }
        }
    }

    private fun profilePill(user: User, isActive: Boolean, isTrigger: Boolean = false, onClick: (View) -> Unit): View {
        val p = currentPalette
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val userAccent = ColorMath.parseHexColor(user.accentColor)
        // Use darkened accentInk border in Light Mode so Volt Lime/Cyan remain crisp on white
        val ringBorderColor = if (p.isDark) userAccent else ColorMath.mixAccentInkLight(userAccent)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (isActive) {
                GradientDrawable().apply {
                    setColor(ColorMath.withAlpha(userAccent, 0.16f))
                    cornerRadius = 12f * d
                    setStroke(dp(2), ringBorderColor)
                }
            } else {
                p.elevatedPillDrawable(d, 12f)
            }
            alpha = if (isActive) 1f else 0.75f
            setPadding(dp(8), dp(5), dp(12), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(48)
            ).apply { marginEnd = dp(8) }
            isClickable = true
            isFocusable = true
            if (isTrigger) {
                contentDescription = "Switch profile, current profile: ${if (isActive) user.name else "none"}"
            }
            setOnClickListener(onClick)

            addView(TextView(this@MainActivity).apply {
                text = user.name.take(1).uppercase(Locale.US)
                textSize = 12f
                gravity = Gravity.CENTER
                typeface = SwonalFonts.interBlack(this@MainActivity)
                setTextColor(ColorMath.getContrastTextColor(userAccent))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(userAccent)
                }
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(8) }
            })

            addView(TextView(this@MainActivity).apply {
                text = if (isTrigger && !isActive) "Select profile ▾" else if (isTrigger) "${user.name} ▾" else user.name
                textSize = 13f
                typeface = SwonalFonts.interBold(this@MainActivity)
                setTextColor(p.textPrimary)
            })
        }.also { PressFeedback.attachSingle(it) }
    }

    private fun showProfileMenu(anchor: View, users: List<User>, activeId: String?, onSelect: (User) -> Unit) {
        val repo = app.repository
        if (repo.uiStateFlow.value.authRequired || repo.isWeightCurrentlyEngaged()) return
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        val scroll = ScrollView(this).apply { addView(rows) }
        val popup = PopupWindow(scroll, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        users.forEach { user ->
            val row = profilePill(user, user.id == activeId) {
                popup.dismiss()
                if (!repo.isWeightCurrentlyEngaged()) onSelect(user)
            }
            rows.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            })
        }
        rows.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        popup.width = maxOf(rows.measuredWidth, anchor.width)
        popup.height = minOf(rows.measuredHeight, binding.rootContainer.height / 2)
        popup.setBackgroundDrawable(currentPalette.surfaceCardDrawable(density, 14f))
        popup.elevation = dp(6).toFloat()
        popup.isOutsideTouchable = true
        popup.setTouchInterceptor { _, _ ->
            com.swonal.kiosk.util.IdleActivityTracker.noteActivity()
            false
        }
        popup.setOnDismissListener { profileMenu = null }
        profileMenu = popup
        popup.showAsDropDown(anchor)
    }

    private fun applyPaletteToAllViews(p: SwonalPalette) {
        val d = resources.displayMetrics.density
        binding.rootContainer.setBackgroundColor(p.bgCanvas)
        binding.authLockScrim.setBackgroundColor(p.bgCanvas)
        binding.backdropView.applyPalette(p)
        binding.loadDialView.applyPalette(p)
        binding.leftCableBar.applyPalette(p)
        binding.rightCableBar.applyPalette(p)
        binding.symmetrySliderView.applyPalette(p)
        binding.armSetupDiagram.applyPalette(p)
        binding.velocityGaugeView.applyPalette(p)

        // Surface Cards + Material Elevations (gives Light Mode crisp diffused depth)
        // Zero elevation on translucent cards prevents Android 6.0 (API 23) Mali-T860 sharp rectangular
        // shadow bleed behind rounded corners (especially visible in Light mode).
        val floatElev = 14f * d
        binding.topStatusBar.background = p.surfaceCardDrawable(d, 18f)
        binding.exerciseHeaderCard.background = p.surfaceCardDrawable(d, 18f)
        binding.formDemoCard.background = p.surfaceCardDrawable(d, 14f)
        binding.setControlDeck.background = p.surfaceCardDrawable(d, 18f)
        binding.musicDock.background = p.secondaryBarDrawable(d, 18f)
        binding.telemetryStrip.background = p.recessedStripDrawable(d, 18f)
        binding.restTimerOverlay.background = p.surfaceCardDrawable(d, 18f, p.accentPrimary, 2f)

        listOf(
            binding.topStatusBar,
            binding.exerciseHeaderCard,
            binding.formDemoCard,
            binding.setControlDeck,
            binding.musicDock
        ).forEach { ViewCompat.setElevation(it, 0f) }
        ViewCompat.setElevation(binding.restTimerOverlay, floatElev)

        // Banners
        binding.queuedWorkoutBanner.background = p.surfaceCardDrawable(d, 14f, p.accentPrimary, 2f)
        binding.ivQueuedIcon.setColorFilter(p.accentInk)
        binding.tvQueuedSubtitle.setTextColor(p.accentInk)
        binding.tvQueuedTitle.setTextColor(p.textPrimary)
        binding.btnDismissQueued.background = p.elevatedPillDrawable(d, 10f)
        binding.btnDismissQueued.setTextColor(p.textPrimary)
        binding.btnStartQueued.background = p.accentPillDrawable(d, 10f)
        binding.btnStartQueued.setTextColor(p.accentTextColor)

        binding.safetyCutoutBanner.background = p.criticalBannerDrawable(d, 14f)
        binding.ivSafetyIcon.setColorFilter(p.criticalBorder)
        binding.tvSafetyTitle.setTextColor(p.criticalText)
        binding.tvSafetyBody.setTextColor(p.criticalText)
        binding.btnAckSafety.background = p.criticalBannerDrawable(d, 10f, interactive = true)
        binding.btnAckSafety.setTextColor(p.textPrimary)

        binding.bootMotorNoticeBanner.background = p.warningPillDrawable(d, 14f)
        binding.ivBootMotorNoticeIcon.setColorFilter(p.warningText)
        binding.tvBootMotorNoticeTitle.setTextColor(p.warningText)
        binding.tvBootMotorNoticeBody.setTextColor(p.textPrimary)
        binding.btnDismissBootMotorNotice.background = p.elevatedPillDrawable(d, 10f)
        binding.btnDismissBootMotorNotice.setTextColor(p.textPrimary)

        // Top Bar Icon Pills
        binding.btnCompanionQr.background = p.elevatedPillDrawable(d, 12f)
        binding.ivCompanionQr.setColorFilter(p.accentInk)
        binding.tvCompanionQr.setTextColor(p.textPrimary)
        binding.btnSwocial.background = p.elevatedPillDrawable(d, 12f)
        binding.ivSwocial.setColorFilter(p.accentInk)
        binding.btnHistory.background = p.elevatedPillDrawable(d, 12f)
        binding.ivHistory.setColorFilter(p.accentInk)
        binding.btnQuickPrefs.background = p.elevatedPillDrawable(d, 12f)
        binding.ivQuickPrefs.setColorFilter(p.accentInk)
        audioPopup?.dismiss()

        // Exercise Header
        binding.tvRoutinePill.background = p.accentPillDrawable(d, 99f, interactive = false)
        binding.tvRoutinePill.setTextColor(p.accentTextColor)
        binding.tvMuscleGroup.setTextColor(p.textMuted)
        binding.tvSidesTag.background = p.accentMutedDrawable(d, 99f, strokeWidthDp = 1f, interactive = false)
        binding.tvSidesTag.setTextColor(p.accentInk)
        binding.tvExerciseTitle.setTextColor(p.textPrimary)
        binding.tvExerciseSubtitle.setTextColor(p.textMuted)
        binding.tvLastTime.setTextColor(p.textMuted)
        binding.btnWorkoutLibrary.background = p.elevatedPillDrawable(d, 10f)
        binding.ivWorkoutLibrary.setColorFilter(p.accentInk)
        binding.tvWorkoutLibrary.setTextColor(p.textPrimary)
        binding.btnTodayRoutine.background = p.accentPillDrawable(d, 10f)
        binding.tvTodayRoutine.setTextColor(p.accentTextColor)

        // Stepper & Form Demo Row
        binding.btnPrevExercise.background = p.elevatedPillDrawable(d, 12f)
        binding.ivPrev.setColorFilter(p.accentInk)
        binding.tvPrevLabel.setTextColor(p.textPrimary)
        binding.btnNextExercise.background = p.elevatedPillDrawable(d, 12f)
        binding.ivNext.setColorFilter(p.accentInk)
        binding.tvNextLabel.setTextColor(p.textPrimary)
        binding.tvFormDemoLabel.setTextColor(p.textMuted)
        binding.tvFormDemoName.setTextColor(p.textPrimary)
        binding.btnCloseFormDemo.setColorFilter(p.textMuted)
        binding.tvCenteredStepStatus.setTextColor(p.textMuted)
        binding.btnRestoreFormDemo.background = p.elevatedPillDrawable(d, 10f)
        binding.btnRestoreFormDemo.setTextColor(p.accentInk)

        // Rest Timer
        binding.tvRestLabel.setTextColor(p.textMuted)
        binding.tvRestCountdown.setTextColor(p.accentInk)
        binding.btnRestAdd15.background = p.elevatedPillDrawable(d, 10f)
        binding.btnRestAdd15.setTextColor(p.textPrimary)
        binding.btnRestSkip.background = p.accentPillDrawable(d, 10f)
        binding.ivRestSkip.setColorFilter(p.accentTextColor)
        binding.tvRestSkip.setTextColor(p.accentTextColor)

        // Weight Stepper Strip
        listOf(
            binding.btnStepMinusLarge,
            binding.btnStepMinusSmall,
            binding.btnStepPlusSmall,
            binding.btnStepPlusLarge
        ).forEach {
            it.background = p.elevatedPillDrawable(d, 12f)
            it.setTextColor(p.textPrimary)
        }
        binding.tvWeightCenterInfo.setTextColor(p.textMuted)

        // PR & Overload Pills
        binding.prBadgePill.background = p.elevatedPillDrawable(d, 10f)
        binding.prCelebrationPill.background = p.accentPillDrawable(d, 10f, interactive = false)
        binding.ivPrSparkle.setColorFilter(p.accentTextColor)
        binding.tvPrCelebration.setTextColor(p.accentTextColor)
        binding.overloadReadyPill.background = p.accentMutedDrawable(d, 10f, 1.2f)
        binding.ivOverload.setColorFilter(p.accentInk)
        binding.tvOverloadReady.setTextColor(p.accentInk)

        // Telemetry Strip
        binding.ivSymmetry.setColorFilter(p.accentInk)
        binding.tvSymmetryHeader.setTextColor(p.textPrimary)
        binding.tvSymLeftPct.setTextColor(p.textMuted)
        binding.tvSymCenterLabel.setTextColor(p.textMuted)
        binding.tvSymRightPct.setTextColor(p.textMuted)
        binding.telemetryDivider.setBackgroundColor(p.borderSubtle)
        binding.ivVelocity.setColorFilter(p.accentInk)
        binding.tvVelocityHeader.setTextColor(p.textPrimary)
        binding.tvVelocityPeak.setTextColor(p.textMuted)
        binding.tvVelocityCurrent.setTextColor(p.textPrimary)
        binding.tvVelocityUnit.setTextColor(p.textMuted)
        binding.btnEnableSpotterAlert.background = p.warningPillDrawable(d, 8f, interactive = true)
        binding.ivZapSpotter.setColorFilter(p.warningText)
        binding.tvZapSpotter.setTextColor(p.warningText)

        // Set Control Deck
        binding.tvRepsLabel.setTextColor(p.textMuted)
        binding.tvCompletedReps.setTextColor(p.textPrimary)
        binding.tvTargetReps.setTextColor(p.textMuted)
        binding.btnRepMinus.background = p.elevatedPillDrawable(d, 12f)
        binding.btnRepPlus.background = p.elevatedPillDrawable(d, 12f)
        lastRepAdjustButtons = null
        renderRepAdjust()
        completeSetIdleBg = p.accentPillDrawable(d, 14f)
        completeSetCountdownBg = createCountdownButtonDrawable(p, d, 14f)
        binding.btnCompleteSet.background =
            if (lastAutoCompleteActive) completeSetCountdownBg else completeSetIdleBg
        binding.btnCompleteSet.setTextColor(p.accentTextColor)
        binding.btnCancelAutoComplete.background = p.elevatedPillDrawable(d, 14f)
        binding.btnCancelAutoComplete.setColorFilter(p.textPrimary)
        binding.btnFinishWorkout.background = p.elevatedPillDrawable(d, 14f)
        binding.btnFinishWorkout.setTextColor(p.textPrimary)
        binding.upNextCard.background = p.elevatedPillDrawable(d, 12f, interactive = false)
        binding.tvUpNextLabel.setTextColor(p.textMuted)
        binding.tvUpNextTitle.setTextColor(p.textPrimary)
        binding.tvUpNextMeta.setTextColor(p.accentInk)
        binding.deckDivider.setBackgroundColor(p.borderSubtle)
        binding.tvModeDescription.setTextColor(p.textMuted)
        binding.tvModifierModeLabel.setTextColor(p.textMuted)
        binding.btnModifierMinus.background = p.elevatedPillDrawable(d, 9f)
        binding.btnModifierMinus.setTextColor(p.textPrimary)
        binding.tvModifierValue.setTextColor(p.accentInk)
        binding.btnModifierPlus.background = p.elevatedPillDrawable(d, 9f)
        binding.btnModifierPlus.setTextColor(p.textPrimary)

        // Inline Coach (uses emerald successPillDrawable matching web bg-emerald-500/25)
        binding.inlineCoachRow.background = p.elevatedPillDrawable(d, 12f, interactive = false)
        renderHeartRatePill(app.repository.liveHeartRateFlow.value, app.bleHeartRateMonitor.status.value)
        binding.ivCoachBot.setColorFilter(p.accentInk)
        binding.tvCoachPreview.setTextColor(p.textPrimary)
        binding.btnCoachSuggestedAction.background = p.successPillDrawable(d, 8f)
        binding.btnCoachSuggestedAction.setTextColor(p.successText)
        binding.btnOpenCoachModal.background = p.accentPillDrawable(d, 10f)
        binding.ivCoachMic.setColorFilter(p.accentTextColor)
        binding.tvOpenCoachLabel.setTextColor(p.accentTextColor)

        // Music Dock + Custom Rounded ProgressBar & swonal-range SeekBar
        binding.musicErrorRow.background = p.criticalBannerDrawable(d, 8f)
        binding.tvMusicError.setTextColor(p.criticalText)
        binding.btnDismissMusicError.setColorFilter(p.criticalText)
        binding.albumArtFrame.background = p.accentMutedDrawable(d, 10f, 1f, interactive = false)
        binding.ivAlbumFallback.setColorFilter(p.accentInk)
        binding.tvTrackTitle.setTextColor(p.textPrimary)
        binding.tvTrackSubtitle.setTextColor(p.textMuted)
        binding.tvDuckedBadge.background = p.warningPillDrawable(d, 6f)
        binding.tvDuckedBadge.setTextColor(p.warningText)

        val barFillColor = if (p.isDark) p.accentPrimary else p.accentInk
        val makeSeekThumb = {
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(barFillColor)
                setSize((14f * d).toInt(), (14f * d).toInt())
                setStroke((2f * d).toInt().coerceAtLeast(1), p.bgSurfaceSolid)
            }
        }
        binding.musicProgressBar.progressDrawable = createRoundedTrackDrawable(p.bgElevated, barFillColor, 4f * d)
        binding.deviceVolumeSeek.progressDrawable = createRoundedTrackDrawable(p.bgElevated, barFillColor, 6f * d)
        binding.deviceVolumeSeek.thumb = makeSeekThumb()
        binding.musicVolumeSeek.progressDrawable = createRoundedTrackDrawable(p.bgElevated, barFillColor, 6f * d)
        binding.musicVolumeSeek.thumb = makeSeekThumb()

        binding.btnMusicPrev.background = p.elevatedPillDrawable(d, 10f)
        binding.ivMusicPrev.setColorFilter(p.textPrimary)
        binding.btnMusicPlayPause.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(p.accentPrimary)
        }
        binding.ivMusicPlayPause.setColorFilter(p.accentTextColor)
        binding.btnMusicNext.background = p.elevatedPillDrawable(d, 10f)
        binding.ivMusicNext.setColorFilter(p.textPrimary)

        binding.btnSelectSpeaker.background = p.accentMutedDrawable(d, 10f, 1.2f)
        binding.ivSpeakerIcon.setColorFilter(p.accentInk)
        binding.tvActiveSpeaker.setTextColor(p.textPrimary)
        binding.tvSpeakerChevron.setTextColor(p.accentInk)

        binding.deviceVolumePill.background = p.elevatedPillDrawable(d, 10f, interactive = false)
        binding.ivDeviceVolume.setColorFilter(p.accentInk)
        binding.tvDeviceVolLabel.setTextColor(p.textMuted)
        binding.tvDeviceVolumePct.setTextColor(p.textPrimary)

        updateVoiceButtonStyle()
        binding.btnCallAgent.background = p.accentMutedDrawable(d, 10f, 1.2f)
        binding.ivCallAgent.setColorFilter(p.accentInk)
        binding.tvCallAgent.setTextColor(p.textPrimary)

        binding.volumePill.background = p.elevatedPillDrawable(d, 10f, interactive = false)
        binding.ivVolume.setColorFilter(p.accentInk)
        binding.tvSpotifyVolLabel.setTextColor(p.textMuted)
        binding.tvVolumePct.setTextColor(p.textPrimary)
        binding.btnMuteChimes.background = p.elevatedPillDrawable(d, 10f)
        binding.btnMusicPicker.background = p.elevatedPillDrawable(d, 10f)
        binding.ivMusicPicker.setColorFilter(p.accentInk)
        binding.tvMusicPicker.setTextColor(p.textPrimary)

        lastUsersKey = ""
    }

    private fun createRoundedTrackDrawable(trackColor: Int, fillColor: Int, heightPx: Float): LayerDrawable {
        val radius = heightPx * 0.5f
        val bg = GradientDrawable().apply {
            setColor(trackColor)
            cornerRadius = radius
            setSize(-1, heightPx.toInt().coerceAtLeast(4))
        }
        val fg = GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = radius
            setSize(-1, heightPx.toInt().coerceAtLeast(4))
        }
        val clip = ClipDrawable(fg, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(bg, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    private fun resolveMediaUrl(serverUrl: String, mediaUrl: String?): String? {
        if (mediaUrl.isNullOrBlank()) return null
        val trimmed = mediaUrl.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("file://")) {
            return trimmed
        }
        val rel = trimmed.trimStart('/')
        // 1. Check custom uploaded media stored on-device
        val localFile = java.io.File(filesDir, rel)
        if (localFile.exists() && localFile.isFile) {
            return android.net.Uri.fromFile(localFile).toString()
        }
        // 2. Check bundled offline APK assets (`assets/media/*.svg`)
        if (rel.startsWith("media/") && !rel.contains("..")) {
            val fileName = rel.removePrefix("media/")
            val bundledExists = runCatching {
                assets.open("media/$fileName").use { true }
            }.getOrDefault(false)
            if (bundledExists) {
                return "file:///android_asset/media/$fileName"
            }
        }
        // 3. Fallback to active web host (:3000)
        return "${serverUrl.trimEnd('/')}/$rel"
    }

    private fun loadFormDemoMedia(fullUrl: String) {
        if (fullUrl == lastMediaUrl) return
        lastMediaUrl = fullUrl
        val isVideo = fullUrl.matches(Regex(".*\\.(mp4|webm)(\\?.*)?$", RegexOption.IGNORE_CASE))
        if (isVideo) {
            binding.ivFormDemo.visibility = View.GONE
            binding.pvFormDemo.visibility = View.VISIBLE
            val player = exoPlayer ?: ExoPlayer.Builder(this).build().also {
                exoPlayer = it
                binding.pvFormDemo.player = it
                it.repeatMode = Player.REPEAT_MODE_ONE
                it.volume = 0f
            }
            player.setMediaItem(MediaItem.fromUri(fullUrl))
            player.prepare()
            player.playWhenReady = true
        } else {
            // Pause any active ExoPlayer WITHOUT resetting lastMediaUrl (prevents Coil reload loop!)
            exoPlayer?.pause()
            binding.pvFormDemo.visibility = View.GONE
            binding.ivFormDemo.visibility = View.VISIBLE
            binding.ivFormDemo.load(fullUrl) {
                crossfade(true)
            }
        }
    }

    private fun releaseFormDemoVideo() {
        lastMediaUrl = null
        binding.pvFormDemo.player = null
        exoPlayer?.release()
        exoPlayer = null
    }

    private fun openServerWebPath(path: String, title: String = "Swonal") {
        val url = "${app.repository.uiStateFlow.value.serverUrl.trimEnd('/')}$path"
        InAppWebLauncher.open(this, url, title, currentPalette)
    }

    /**
     * Hardware-safe handoff to Stock Tonal UI from Quick Preferences:
     * refuses while locked, while weight is engaged, or during boot motor takeover, confirms
     * resistance is disengaged, hands off tonal-daemon, starts the Return-to-Swonal overlay,
     * and launches the stock Tonal package.
     */
    private fun openWorkoutLayoutEditor() {
        val repo = app.repository
        val ui = repo.uiStateFlow.value
        val profile = ui.activeUser?.id
        if (profile == null || ui.authRequired || ui.authChecking || !repo.workoutScreenMayChange()) {
            Toast.makeText(this, "Select a profile and turn weight off to edit the layout.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!stockElements.hasReachableWeightDial()) {
            Toast.makeText(this, "The weight dial needs more space before editing the layout.", Toast.LENGTH_SHORT).show()
            return
        }
        showDialogOnce(StockLayoutDialog.TAG) {
            StockLayoutDialog.newInstance(profile, ui.activeThemeMode)
        }
    }

    private fun launchStockTonalUi() {
        val repo = app.repository
        if (repo.uiStateFlow.value.authRequired) {
            Toast.makeText(this, "Unlock Swonal before switching to Stock Tonal UI", Toast.LENGTH_SHORT).show()
            return
        }
        if (repo.isWeightCurrentlyEngaged()) {
            Toast.makeText(this, "Disengage weight before switching to Stock Tonal UI", Toast.LENGTH_LONG).show()
            return
        }
        if (stockHandoffInProgress) return
        stockHandoffInProgress = true
        repo.setEngageBlockedForStockHandoff(true)
        lifecycleScope.launch {
            try {
                if (repo.stockHandoffBlockedByBoot()) return@launch
                if (repo.isWeightCurrentlyEngaged()) {
                    Toast.makeText(
                        applicationContext,
                        "Disengage weight before switching to Stock Tonal UI",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val confirmResult = repo.disableWeightAndConfirmOff()
                if (confirmResult != com.swonal.kiosk.util.WeightOffConfirmation.Result.CONFIRMED_OFF ||
                    repo.isWeightCurrentlyEngaged()
                ) {
                    Toast.makeText(
                        applicationContext,
                        "Could not confirm weight disengage — aborting Stock Tonal launch",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val switched = repo.switchToStockMode()
                if (!switched) {
                    Toast.makeText(
                        applicationContext,
                        "Stock mode handoff failed — check tonal-daemon before launching Tonal",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                // Launch escape hatch overlay so user is never trapped in stock mode
                com.swonal.kiosk.service.StockOverlayService.start(applicationContext)
                if (isFinishing || isDestroyed) return@launch
                val intent = packageManager.getLaunchIntentForPackage("com.tonal.apps.machineclient2.beta")
                if (intent != null) {
                    startActivity(intent)
                } else {
                    Toast.makeText(applicationContext, "Stock Tonal UI is not installed", Toast.LENGTH_SHORT).show()
                }
            } finally {
                repo.setEngageBlockedForStockHandoff(false)
                stockHandoffInProgress = false
            }
        }
    }

    /**
     * Restart / Shut Down from Quick Preferences. Kiosk engage requests are blocked and the
     * daemon's motor maintenance lock is held for the whole attempt (the lock also refuses handle
     * buttons and other clients that reach the daemon directly), and the device only goes down
     * once fresh telemetry confirms weight is off. The daemon starts unlocked after boot.
     */
    private fun runPowerAction(action: com.swonal.kiosk.util.DevicePower.Action) {
        val power = com.swonal.kiosk.util.DevicePower
        // Locked until reboot after an earlier attempt: the lock stays held, so retrying is safe.
        val retryWhileLocked = power.lockedUntilReboot.get()
        if (retryWhileLocked) {
            // Not while the first attempt is still running: it may yet fail quickly and release.
            if (power.primaryInFlight.get()) return
            if (!power.retryInFlight.compareAndSet(false, true)) return
            if (power.primaryInFlight.get()) {
                power.retryInFlight.set(false)
                return
            }
        } else {
            if (!power.actionInProgress.compareAndSet(false, true)) return
            power.primaryInFlight.set(true)
            // The update owns the maintenance lock while it installs; releasing it here would drop
            // that lock. Checked after claiming actionInProgress (the update checks it the other
            // way round), so an update and a power action can never both own the lock.
            if (com.swonal.kiosk.net.AppUpdateManager.isUpdateInProgress.get()) {
                power.primaryInFlight.set(false)
                power.actionInProgress.set(false)
                Toast.makeText(this, "Can't ${action.failureVerb} while an update is installing", Toast.LENGTH_LONG).show()
                return
            }
        }
        val ctx = applicationContext
        val repo = app.repository
        val daemonUrl = app.prefs.localDaemonUrl
        // No expiry while confirming weight is off (that has its own timeout).
        repo.holdEngageBlockForPowerAction()
        // Not lifecycleScope: recreating the activity must not cancel the attempt mid-way.
        power.scope.launch {
            var lockAttempted = false
            // Once the command may still take the device down, nothing is released.
            var lockedUntilReboot = retryWhileLocked
            try {
                if (retryWhileLocked) {
                    // The daemon holds its lock in memory only, so a daemon restart drops it. Take it
                    // again (it's idempotent) before issuing another command; stay locked if that fails.
                    if (!com.swonal.kiosk.net.AppUpdateManager.setDaemonMaintenanceLock(daemonUrl, locked = true)) {
                        showPowerActionNotConfirmedOff(ctx, action, com.swonal.kiosk.util.WeightOffConfirmation.Result.NO_RESPONSE)
                        return@launch
                    }
                } else {
                    // A late startup release must not clear the lock taken below.
                    startupLockReleaseJob?.join()
                    // Daemon-enforced: disengages and refuses every engage path until released or
                    // reboot. Attempted counts too: the daemon may have applied it even if the
                    // response was lost.
                    lockAttempted = true
                    if (!com.swonal.kiosk.net.AppUpdateManager.setDaemonMaintenanceLock(daemonUrl, locked = true)) {
                        showPowerActionNotConfirmedOff(ctx, action, com.swonal.kiosk.util.WeightOffConfirmation.Result.NO_RESPONSE)
                        return@launch
                    }
                }
                val confirmation = repo.disableWeightAndConfirmOff()
                if (confirmation != com.swonal.kiosk.util.WeightOffConfirmation.Result.CONFIRMED_OFF) {
                    showPowerActionNotConfirmedOff(ctx, action, confirmation)
                    return@launch
                }
                // Last check right before going down: the separate server app can reach the daemon directly.
                if (repo.isWeightCurrentlyEngaged()) {
                    showPowerActionNotConfirmedOff(ctx, action, com.swonal.kiosk.util.WeightOffConfirmation.Result.STILL_ENGAGED)
                    return@launch
                }
                Toast.makeText(ctx, action.progressMessage, Toast.LENGTH_LONG).show()
                // From here the command may take the device down even if we stop waiting for it (a
                // timed-out su client doesn't stop it: Magisk runs it in a shell of its own). Record
                // that first, synchronously, so even a crash mid-command keeps the motor locked.
                lockedUntilReboot = true
                power.markLockedUntilReboot(ctx)
                power.keepLockedUntilReboot(daemonUrl)
                val startedMs = android.os.SystemClock.elapsedRealtime()
                val res = power.perform(action)
                // Only a real non-zero exit (or su not starting at all) proves nothing is pending; if
                // the outcome couldn't be read, the command may still be running.
                val quickFailure = res != null && !res.isSuccess &&
                    res.exitCode != com.swonal.kiosk.util.RootShell.OUTCOME_UNKNOWN &&
                    android.os.SystemClock.elapsedRealtime() - startedMs < power.QUICK_FAILURE_MS
                if (quickFailure && !retryWhileLocked) {
                    // su refused or the command was rejected outright: nothing is pending. Stop the
                    // lock keeper (and wait for its in-flight request) before releasing below.
                    power.clearLockedUntilReboot(ctx)
                    power.stopLockKeeper()
                    lockedUntilReboot = false
                    val reason = res!!.stderr.ifBlank { "root access denied" }
                    Toast.makeText(ctx, "Couldn't ${action.failureVerb}: $reason", Toast.LENGTH_LONG).show()
                } else {
                    // Timed out, failed late, returned while still up, or a retry (an earlier command
                    // may still be pending): keep the motor locked until a reboot.
                    Toast.makeText(
                        ctx,
                        "Tonal didn't ${action.failureVerb}. " + power.LOCKED_UNTIL_REBOOT_MESSAGE,
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                if (retryWhileLocked) power.retryInFlight.set(false) else power.primaryInFlight.set(false)
                if (lockedUntilReboot) {
                    // Keep the daemon lock, the engage block and actionInProgress until reboot.
                    repo.holdEngageBlockForPowerAction()
                    return@launch
                }
                // Aborted before the command, or the command failed quickly: engaging is allowed again.
                if (lockAttempted) {
                    val released = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        releaseDaemonLockAfterPowerAction(daemonUrl)
                    }
                    // Warn after any attempt: the daemon may have applied the lock even if its
                    // response was lost.
                    if (!released) {
                        Toast.makeText(
                            ctx,
                            "Couldn't confirm the motor lock was released, so weight may not engage until Tonal restarts.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                repo.clearPowerActionEngageBlock()
                power.actionInProgress.set(false)
            }
        }
    }

    /** Releases the daemon maintenance lock, retrying briefly; true once the daemon confirms. */
    private suspend fun releaseDaemonLockAfterPowerAction(daemonUrl: String): Boolean {
        repeat(3) { attempt ->
            if (com.swonal.kiosk.net.AppUpdateManager.setDaemonMaintenanceLock(daemonUrl, locked = false)) return true
            if (attempt < 2) kotlinx.coroutines.delay(250L)
        }
        return false
    }

    private fun showPowerActionNotConfirmedOff(
        ctx: Context,
        action: com.swonal.kiosk.util.DevicePower.Action,
        result: com.swonal.kiosk.util.WeightOffConfirmation.Result
    ) {
        val message = if (result == com.swonal.kiosk.util.WeightOffConfirmation.Result.STILL_ENGAGED) {
            "Tonal still reports weight engaged, so it won't ${action.failureVerb}. Press WEIGHT OFF and try again."
        } else {
            "Couldn't confirm weight is off (the motor isn't reporting), so Tonal won't ${action.failureVerb}. " +
                "Press WEIGHT OFF, check the motor connection, and try again."
        }
        Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
    }

    /**
     * Closes the "No reps counted" dialog of prompt [promptId] ([KioskEffect.DismissRepPrompt]), if it
     * is open; never call it inside a fragment transaction.
     */
    private fun dismissRepPromptDialog(promptId: String) {
        if (isDestroyed) return
        val fm = supportFragmentManager
        if (!fm.isStateSaved && !fm.isDestroyed) fm.executePendingTransactions()
        val open = fm.fragments.filterIsInstance<RepCountDialog>().filter { it.promptId == promptId }
        if (open.isEmpty()) return
        open.forEach { it.dismissAllowingStateLoss() }
        // Only when it dismissed one: a dialog that closed itself first already told the lifter.
        showRepPromptClosedNotice(this)
    }

    private fun renderHeartRatePill(
        live: com.swonal.kiosk.heartrate.HeartRateLiveSnapshot?,
        ble: com.swonal.kiosk.heartrate.HeartRateStatus
    ) {
        val p = currentPalette ?: return
        val d = resources.displayMetrics.density
        val text: String
        val accentHex: String?
        if (live != null) {
            text = "♥ ${live.bpm} BPM  ·  Z${live.zone} ${live.zoneName}"
            accentHex = com.swonal.kiosk.heartrate.HeartRateZones.zoneColorHex(live.zone)
        } else {
            accentHex = null
            text = when (ble.connection) {
                com.swonal.kiosk.heartrate.HeartRateConnection.SCANNING -> "♥ Scanning for wearable…"
                com.swonal.kiosk.heartrate.HeartRateConnection.CONNECTING -> "♥ Connecting to ${ble.sensorName ?: "wearable"}…"
                com.swonal.kiosk.heartrate.HeartRateConnection.BONDING -> "♥ Confirm pairing on ${ble.sensorName ?: "watch"}…"
                com.swonal.kiosk.heartrate.HeartRateConnection.STREAMING -> "♥ ${ble.sensorName ?: "Wearable"} · Waiting for BPM"
                com.swonal.kiosk.heartrate.HeartRateConnection.IDLE -> "♥ Heart Rate · Connect Wearable"
            }
        }
        if (binding.btnHeartRatePill.text?.toString() != text) {
            binding.btnHeartRatePill.text = text
        }
        val tagKey = "${accentHex ?: "idle"}_${p.bgElevated}_${p.textPrimary}"
        if (binding.btnHeartRatePill.tag != tagKey) {
            binding.btnHeartRatePill.tag = tagKey
            if (accentHex != null) {
                val zoneColor = android.graphics.Color.parseColor(accentHex)
                val bg = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 12f * d
                    setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(zoneColor, 36))
                    setStroke((1.5f * d).toInt().coerceAtLeast(1), zoneColor)
                }
                binding.btnHeartRatePill.background = bg
                binding.btnHeartRatePill.setTextColor(p.textPrimary)
            } else {
                binding.btnHeartRatePill.background = p.elevatedPillDrawable(d, 12f, interactive = true)
                binding.btnHeartRatePill.setTextColor(p.textMuted)
            }
        }
    }

    private fun showDialogOnce(tag: String, factory: () -> androidx.fragment.app.DialogFragment) {
        if (supportFragmentManager.isStateSaved) return
        if (supportFragmentManager.findFragmentByTag(tag) != null) return
        factory().show(supportFragmentManager, tag)
    }

    private companion object {
        const val SUMMARY_TAG = "summary"
        const val STATE_PENDING_SUMMARY = "pr13.pendingSummary"
        const val STATE_SHOWN_SUMMARY = "pr13.shownSummary"
        const val COMPLETE_SET_LABEL = "Complete & Log Set"
        /** How often the Auto-Complete countdown label/drain is redrawn while it shows. */
        const val AUTO_COMPLETE_REFRESH_MS = 100L
    }
}
