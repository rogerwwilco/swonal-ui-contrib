package com.swonal.kiosk.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.SwonalApp
import com.swonal.kiosk.model.ArmPositions
import com.swonal.kiosk.net.AppUpdateManager
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.ScreenSleepPolicy
import com.swonal.kiosk.util.SleepEngageGate
import com.swonal.kiosk.util.WeightOffConfirmation
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Optional "Sleep screen after inactivity" (Application Settings → Admin & System).
 *
 * While the host activity is started, ticks once a second and asks [ScreenSleepPolicy]
 * whether to warn or sleep. Never sleeps while weight is engaged, a rest timer is running,
 * or an app update is installing.
 *
 * "Sleep" blanks the screen instead of turning the display off: a black full-screen overlay
 * with the backlight forced to its minimum. The display stays on, so a touch anywhere wakes
 * it. A real screen-off isn't used: on a Tonal V1 it also cuts power to the USB hub in front
 * of the motor board, so the motor link would drop for the whole sleep. Android 6 won't take
 * a window's brightness below its minimum (10/255 on a V1), so with root and "Turn the screen
 * fully off while sleeping" on, [ScreenBacklight] also writes 0 to the backlight node and
 * restores it before the overlay goes away on wake.
 * Because the kiosk never leaves the foreground, the UI heartbeat stays alive. Any activity
 * while blanked (Companion command, voice, cable or arm movement) or a blocking condition
 * wakes the screen within one tick.
 *
 * Weight is always off while asleep, so the screen always wakes with weight off: kiosk engage
 * requests are refused while blanked, and if anything still reports weight engaged (e.g. the
 * separate server app talking to the daemon directly) it is turned off and the screen wakes.
 *
 * [sleepNow] (Quick Preferences → Power → Sleep) turns weight off and blanks the screen the
 * same way on demand, whatever the timeout setting is, and wakes on the same rules.
 */
class ScreenSleepController(private val activity: AppCompatActivity) {

    private val app: SwonalApp
        get() = activity.application as SwonalApp

    private val powerManager =
        activity.getSystemService(Context.POWER_SERVICE) as PowerManager

    private var warningDialog: ScreenSleepWarningDialog? = null

    /** Keeps engaging blocked while an overlay is on screen, including while it waits to go on wake. */
    private val engageGate = SleepEngageGate { app.repository.setEngageBlockedWhileAsleep(it) }
    private var blankOverlay: ScreenBlankOverlay? = null
    private var cableBaselineLeft: Double? = null
    private var cableBaselineRight: Double? = null
    private var lastArmPositions: ArmPositions? = null
    private var lastTickMs: Long? = null
    private var screenWasOn = true

    /** [IdleActivityTracker.clock] time when [sleepNow] blanked the screen, or null when not manually asleep. */
    private var manualSleepStartedMs: Long? = null

    /** Bumped each time the kiosk stops, so a [sleepNow] that was waiting through a stop gives up. */
    private var stopGeneration = 0

    /**
     * Turns weight off (waiting for fresh telemetry to confirm it), then blanks the screen (touch
     * anywhere to wake). Returns null on success, or a message saying why it didn't sleep:
     * a rest timer is running, an update is installing, or weight couldn't be confirmed off.
     */
    suspend fun sleepNow(): String? {
        if (activity.isFinishing || activity.isDestroyed) return "Can't sleep right now"
        val repo = app.repository
        if (repo.uiStateFlow.value.restSecondsRemaining > 0) return "Can't sleep while a rest timer is running"
        if (AppUpdateManager.isUpdateInProgress.get()) return "Can't sleep while an update is installing"

        // Refuse new engage requests first, then turn weight off and wait for confirmation.
        val generation = stopGeneration
        repo.setEngageBlockedWhileAsleep(true)
        val confirmation = repo.disableWeightAndConfirmOff()
        // The confirm can take seconds. If the kiosk was stopped meanwhile (even if it has started
        // again since), its tick loop has already run wake() and released the engage block, so this
        // request is stale: give up instead of blanking or touching the block again.
        if (generation != stopGeneration) return "Can't sleep right now"
        if (confirmation != WeightOffConfirmation.Result.CONFIRMED_OFF) {
            if (blankOverlay == null) engageGate.releaseWithoutOverlay()
            return if (confirmation == WeightOffConfirmation.Result.STILL_ENGAGED) {
                "Tonal still reports weight engaged, so it won't sleep. Press WEIGHT OFF and try again."
            } else {
                "Couldn't confirm weight is off (the motor isn't reporting), so Tonal won't sleep. " +
                    "Press WEIGHT OFF, check the motor connection, and try again."
            }
        }
        if (activity.isFinishing || activity.isDestroyed ||
            !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        ) {
            engageGate.releaseWithoutOverlay()
            return "Can't sleep right now"
        }
        dismissWarning()
        if (blankOverlay == null) blankScreen()
        if (blankOverlay == null) {
            engageGate.releaseWithoutOverlay()
            return "Couldn't turn the screen off"
        }
        // The tap on "Sleep" was the last activity; anything noted after this point wakes up.
        IdleActivityTracker.noteActivity()
        manualSleepStartedMs = IdleActivityTracker.clock()
        return null
    }

    fun attach() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Returning to (or waking up into) the kiosk always starts a fresh countdown.
                resetIdleState()
                // Watches for a backlight left at 0 while awake (e.g. a kiosk killed while dark).
                ScreenBacklight.started(activity, enabled = app.prefs.screenSleepBacklightOff)
                try {
                    while (isActive) {
                        tick()
                        delay(TICK_MS)
                    }
                } finally {
                    stopGeneration++
                    dismissWarning()
                    wake()
                    ScreenBacklight.stopped()
                }
            }
        }
    }

    private fun isScreenOn(): Boolean = powerManager.isInteractive

    private fun resetIdleState() {
        IdleActivityTracker.noteActivity()
        cableBaselineLeft = null
        cableBaselineRight = null
        lastArmPositions = null
        lastTickMs = null
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        val gap = ScreenSleepPolicy.isTickGap(lastTickMs, now)
        lastTickMs = now

        if (!isScreenOn()) {
            // Display turned off with the power button: nothing to do until it's back on.
            screenWasOn = false
            dismissWarning()
            return
        }
        if (!screenWasOn || gap) {
            // Just woke up (or the CPU was suspended between ticks). elapsedRealtime kept counting
            // through deep sleep, so the idle clock is stale: start a fresh countdown instead of
            // blanking again immediately.
            screenWasOn = true
            resetIdleState()
            lastTickMs = now
        }

        trackCableMovement()

        // Weight is never left on while asleep (e.g. engaged by the server app straight at the
        // daemon): turn it off; the blocking check below then wakes the screen. The same holds while
        // a waking overlay still covers WEIGHT OFF (waiting for the backlight restore): a handle or
        // bar button press reaches the daemon without passing the kiosk's engage block.
        if ((blankOverlay != null || engageGate.overlayOnScreen) && app.repository.isWeightCurrentlyEngaged()) {
            app.repository.disableWeight()
        }

        val blocked = isBlocked()

        val manualStart = manualSleepStartedMs
        if (manualStart != null) {
            if (blankOverlay == null) {
                manualSleepStartedMs = null
            } else if (
                ScreenSleepPolicy.shouldWakeFromManualSleep(
                    sleepStartedMs = manualStart,
                    nowMs = IdleActivityTracker.clock(),
                    idleMs = IdleActivityTracker.idleMs(),
                    blocked = blocked
                )
            ) {
                wake()
            } else {
                // Manually asleep: the timeout setting (maybe Off) must not wake the screen.
                return
            }
        }

        val decision = ScreenSleepPolicy.decide(
            timeoutMinutes = app.prefs.screenSleepTimeoutMinutes,
            idleMs = IdleActivityTracker.idleMs(),
            blocked = blocked
        )
        // While blanked, anything other than "still asleep" (fresh activity, a blocking
        // condition such as weight engaged from a phone, or the setting turned off) wakes up.
        if (blankOverlay != null && decision != ScreenSleepPolicy.Decision.Sleep) wake()

        when (decision) {
            ScreenSleepPolicy.Decision.Disabled,
            ScreenSleepPolicy.Decision.Awake -> dismissWarning()
            ScreenSleepPolicy.Decision.Blocked -> {
                IdleActivityTracker.noteActivity()
                dismissWarning()
            }
            is ScreenSleepPolicy.Decision.Warning -> showWarning(decision.secondsLeft)
            ScreenSleepPolicy.Decision.Sleep -> {
                if (blankOverlay != null) return
                val warned = warningDialog?.isShowing == true
                dismissWarning()
                if (warned) {
                    blankScreen()
                } else {
                    // Never blank the screen without the countdown having been on screen
                    // (e.g. the dialog failed to show, or the main thread stalled through it).
                    IdleActivityTracker.noteActivity()
                }
            }
        }
    }

    private fun trackCableMovement() {
        val frame = app.repository.telemetryFlow.value
        val left = frame.leftCable.position
        val right = frame.rightCable.position
        val moved = ScreenSleepPolicy.cableMoved(
            cableBaselineLeft,
            cableBaselineRight,
            left,
            right,
            frame.leftCable.velocity,
            frame.rightCable.velocity
        )
        if (moved) IdleActivityTracker.noteActivity()
        if (moved || cableBaselineLeft == null || cableBaselineRight == null) {
            cableBaselineLeft = left
            cableBaselineRight = right
        }

        // Raising/lowering/rotating the arms (or pulling a lock pin) is also someone at the machine.
        val arms = frame.armPositions
        val previousArms = lastArmPositions
        if (previousArms != null && previousArms != arms) IdleActivityTracker.noteActivity()
        lastArmPositions = arms
    }

    private fun isBlocked(): Boolean {
        val repo = app.repository
        return repo.isWeightCurrentlyEngaged() ||
            repo.uiStateFlow.value.restSecondsRemaining > 0 ||
            AppUpdateManager.isUpdateInProgress.get()
    }

    private fun showWarning(secondsLeft: Int) {
        if (activity.isFinishing || activity.isDestroyed) return
        val existing = warningDialog
        if (existing != null && existing.isShowing) {
            existing.update(secondsLeft)
            return
        }
        val st = app.repository.uiStateFlow.value
        val palette = SwonalThemeTokens.resolve(
            st.activeThemeMode,
            st.activeAccentHex,
            SwonalThemeTokens.isSystemNight(activity)
        )
        warningDialog = ScreenSleepWarningDialog(activity, palette) {
            IdleActivityTracker.noteActivity()
            dismissWarning()
        }.also {
            it.update(secondsLeft)
            runCatching { it.show() }
        }
    }

    private fun dismissWarning() {
        val dlg = warningDialog ?: return
        warningDialog = null
        runCatching { if (dlg.isShowing) dlg.dismiss() }
    }

    private fun blankScreen() {
        if (blankOverlay != null || activity.isFinishing || activity.isDestroyed) return
        val overlay = ScreenBlankOverlay(activity) { wake() }
        blankOverlay = overlay
        if (runCatching { overlay.show() }.isFailure) {
            blankOverlay = null
            IdleActivityTracker.noteActivity()
            return
        }
        engageGate.overlayShown()
        ScreenBacklight.sleep(activity, enabled = app.prefs.screenSleepBacklightOff)
    }

    /**
     * Restores the backlight (if Sleep turned it off), then removes the blank overlay (restoring
     * brightness), and restarts the idle countdown. The overlay stays up, swallowing touches,
     * until the backlight is back (at most [com.swonal.kiosk.util.BacklightOffPolicy.RESTORE_WAIT_MS]),
     * and engaging stays blocked until it's gone: the overlay hides WEIGHT OFF.
     */
    private fun wake() {
        manualSleepStartedMs = null
        val overlay = blankOverlay
        if (overlay == null) {
            engageGate.releaseWithoutOverlay()
            return
        }
        blankOverlay = null
        val token = engageGate.wakeStarted()
        ScreenBacklight.wake {
            runCatching { if (overlay.isShowing) overlay.dismiss() }
            engageGate.overlayDismissed(token)
        }
        IdleActivityTracker.noteActivity()
    }

    private companion object {
        const val TICK_MS = 1_000L
    }
}

/**
 * Full-screen "Going to sleep" countdown. Tapping anywhere keeps the screen awake.
 * Not focusable, so it never steals focus or breaks the kiosk's immersive mode.
 */
private class ScreenSleepWarningDialog(
    context: Context,
    palette: SwonalPalette,
    private val onStayAwake: () -> Unit
) : Dialog(context, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {

    private val countdownTv: TextView

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        countdownTv = TextView(context).apply {
            textSize = 72f
            typeface = SwonalFonts.monoExtraBold(context)
            setTextColor(palette.accentInk)
            gravity = Gravity.CENTER
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(40), dp(32), dp(40), dp(32))
            background = GradientDrawable().apply {
                setColor(palette.bgDialog)
                cornerRadius = 24f * d
                setStroke(dp(1), palette.borderSubtle)
            }
            addView(TextView(context).apply {
                text = "Going to sleep"
                textSize = 26f
                typeface = SwonalFonts.interBold(context)
                setTextColor(palette.textPrimary)
                gravity = Gravity.CENTER
            })
            addView(countdownTv)
            addView(TextView(context).apply {
                text = "Tap anywhere to stay awake"
                textSize = 17f
                typeface = SwonalFonts.interSemiBold(context)
                setTextColor(palette.textMuted)
                gravity = Gravity.CENTER
            })
        }

        val root = FrameLayout(context).apply {
            setBackgroundColor(0xB3000000.toInt())
            isClickable = true
            setOnClickListener { onStayAwake() }
            addView(card, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
        }
        setContentView(root)
        setCancelable(true)
        setOnCancelListener { onStayAwake() }
        window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        }
    }

    fun update(secondsLeft: Int) {
        countdownTv.text = secondsLeft.toString()
    }
}

/**
 * The "asleep" screen: solid black, backlight at its minimum (or off, see [ScreenBacklight]),
 * display still on so touch works.
 * The first touch wakes it and is swallowed, so it never presses whatever is underneath.
 * Not focusable, so it never steals focus or breaks the kiosk's immersive mode.
 */
@SuppressLint("ClickableViewAccessibility")
private class ScreenBlankOverlay(
    context: Context,
    private val onWake: () -> Unit
) : Dialog(context, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = View(context).apply {
            setBackgroundColor(Color.BLACK)
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) onWake()
                true
            }
        }
        setContentView(root)
        setCancelable(false)
        window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
            attributes = attributes.apply {
                screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
            }
        }
    }
}
