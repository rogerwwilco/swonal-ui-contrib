package com.swonal.kiosk.ui.dialogs

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.BuildConfig
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.AutoCompleteSetTimer
import com.swonal.kiosk.model.RestTimerSettings
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayout
import com.swonal.kiosk.net.AppUpdateManager
import com.swonal.kiosk.net.BugReportContext
import com.swonal.kiosk.net.BugReportSender
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.net.SyncMode
import com.swonal.kiosk.net.UpdateCheckResult
import com.swonal.kiosk.server.EmbeddedSwonalServer
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.MainActivity
import com.swonal.kiosk.ui.PressFeedback
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.ScreenSleepPolicy
import kotlinx.coroutines.launch
import java.text.DateFormatSymbols
import java.util.Calendar
import java.util.Locale

/**
 * Full-page native Kiosk Application Settings & Hardware Admin screen
 * (replaces GeckoView /settings and /admin on-device with zero nested modal jumps):
 *   - Tab 0: Profiles (Active lifter Units, Theme, VBT & Symmetry, Accent swatches, Workout Screen cards, Household roster)
 *   - Tab 1: AI Coach (Local Offline or BYOK OpenAI / Anthropic / Gemini / Ollama + Vosk info)
 *   - Tab 2: Network & TLS (Embedded :53013 HTTP, opt-in :53443 HTTPS + /api/tls/ca.crt)
 *   - Tab 3: Admin & System (Latest main release check, Boot & Motor Handoff, embedded Hardware Diagnostics & Motor Controls,
 *            embedded Cloud & Home Server Sync, embedded Exercise Catalog, embedded Send Bug Report)
 */
open class AppSettingsDialog : BaseSwonalDialog() {

    override val isFullScreen: Boolean = true

    protected open val defaultInitialTab: Int = 0
    private var activeTab = 0
    private var selectedMuscle: String = "All"
    private var exerciseSearchQuery: String = ""
    private var expandedExerciseId: String? = null

    private lateinit var rootView: LinearLayout
    private lateinit var headerContainer: LinearLayout
    private lateinit var tabBar: LinearLayout
    private lateinit var tabDivider: View
    private lateinit var bodyContainer: LinearLayout

    // Live-updating text views for embedded diagnostics & sync on Tab 3
    private var liveDiagStatusTv: TextView? = null
    private var liveSyncStatusTv: TextView? = null
    private var latestVersionTv: TextView? = null
    private var liveOutdatedDaemonBanner: TextView? = null
    // Live value of the active profile's Auto-Complete Set timer row (Tab 0)
    private var liveAutoCompleteTimerTv: TextView? = null
    private var liveAutoAdjustTv: TextView? = null
    // The Workout Screen card's Coach row (Tab 0): follows a coach saved while Settings is open
    private var liveCoachRow: CoachRowSync? = null
    // Live values of the active profile's Rest Timer and Default Rest rows (Tab 0)
    private var liveRestTimerTv: TextView? = null
    private var liveDefaultRestTv: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeTab = arguments?.getInt(ARG_INITIAL_TAB, defaultInitialTab) ?: defaultInitialTab
    }

    override fun onDestroyView() {
        // A save finishing later must not sync the row of a view that is gone.
        weekStartRow = null
        super.onDestroyView()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        rootView = createFullScreenRoot()

        headerContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        rootView.addView(headerContainer)

        tabBar = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(p.bgDialog)
            setPadding(dp(24), dp(12), dp(24), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        rootView.addView(tabBar)

        tabDivider = View(requireContext()).apply {
            setBackgroundColor(p.borderSubtle)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        }
        rootView.addView(tabDivider)

        val (scroll, body) = createFullScreenScrollBody()
        bodyContainer = body
        rootView.addView(scroll)

        refreshChromeAndBody()
        observeLiveAdminTelemetry()
        parentFragmentManager.setFragmentResultListener(
            SafetyDisclaimerDialog.RESULT_KEY_SAFETY_DISMISSED,
            viewLifecycleOwner
        ) { _, _ ->
            if (isAdded) dismissAllowingStateLoss()
        }
        parentFragmentManager.clearFragmentResult(UpdateDialog.RESULT_KEY_SAFETY_DISMISSED)
        parentFragmentManager.setFragmentResultListener(
            UpdateDialog.RESULT_KEY_SAFETY_DISMISSED,
            viewLifecycleOwner
        ) { _, _ ->
            if (isAdded) dismissAllowingStateLoss()
        }
        return rootView
    }

    private fun refreshChromeAndBody() {
        if (!isAdded) return
        val p = palette
        val d = resources.displayMetrics.density
        dialog?.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(p.bgCanvas))
        rootView.setBackgroundColor(p.bgCanvas)

        val versionBadge = TextView(requireContext()).apply {
            text = "v${BuildConfig.VERSION_NAME}"
            textSize = 13f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.accentInk)
            background = p.accentMutedDrawable(d, 10f, 1f, interactive = false)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        headerContainer.removeAllViews()
        headerContainer.addView(createFullScreenHeader(
            "Application Settings",
            "Profiles, AI Coach, Network & TLS, Hardware Admin & System",
            versionBadge
        ))

        tabBar.setBackgroundColor(p.bgDialog)
        tabDivider.setBackgroundColor(p.borderSubtle)
        renderTabs()
        renderBody()
    }

    /** The Default Accessory row on screen: its profile, label, shown value and saves in flight. */
    private class AccessoryRow(val userId: String?, val label: TextView, var value: String?) {
        var latestRequest = 0
        var saving = 0
    }

    private var accessoryRow: AccessoryRow? = null

    /** The Week Starts On row on screen: its label, shown day and saves in flight. */
    private class WeekStartRow(val label: TextView, var value: Int) {
        var saving = 0
    }

    private var weekStartRow: WeekStartRow? = null

    private fun weekStartLabel(day: Int): String = DateFormatSymbols(Locale.US).weekdays[day]

    /** Shows the active profile's saved week start (e.g. changed by a sync) unless a save is running. */
    private fun syncWeekStartRow(st: com.swonal.kiosk.net.KioskUiState) {
        val row = weekStartRow ?: return
        if (row.saving > 0) return
        val saved = HistoryCalendar.resolveWeekStart(st.activeUser?.weekStart)
        if (saved != row.value) {
            row.value = saved
            row.label.text = weekStartLabel(saved)
        }
    }

    /** The Add Household Lifter inputs on screen, so a redraw can keep what was typed. */
    private var addNameInput: android.widget.EditText? = null
    private var addColorInput: android.widget.EditText? = null

    /** Shows the saved default for the row's profile, unless the row's own save is still running. */
    private fun syncAccessoryRow(st: com.swonal.kiosk.net.KioskUiState) {
        val row = accessoryRow ?: return
        // A lifter switch landed after this card was drawn: redraw it for the new lifter (the
        // repository refuses saves from the stale card meanwhile).
        if (row.userId != st.activeUser?.id) {
            val nameDraft = addNameInput?.text?.toString()
            val colorDraft = addColorInput?.text?.toString()
            renderBody()
            nameDraft?.let { addNameInput?.setText(it) }
            colorDraft?.let { addColorInput?.setText(it) }
            return
        }
        if (row.saving > 0) return
        val saved = row.userId?.let { st.preferredAccessories[it] }
        if (saved != row.value) {
            row.value = saved
            row.label.text = com.swonal.kiosk.model.Accessories.defaultLabel(saved)
        }
    }

    private fun autoAdjustLabel(on: Boolean) = if (on) "On" else "Off"

    private fun observeLiveAdminTelemetry() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repo.uiStateFlow.collect { st ->
                        updateLiveSyncCard(st)
                        updateLiveDiagCard(st)
                        liveOutdatedDaemonBanner?.visibility =
                            if (st.daemonExperimentalModesUnsupported) View.VISIBLE else View.GONE
                        liveAutoCompleteTimerTv?.let { tv ->
                            val label = AutoCompleteSetTimer.label(st.autoCompleteTimerSec)
                            if (tv.text.toString() != label) tv.text = label
                        }
                        // Follows the stored value too, e.g. back to it after a save that failed
                        liveAutoAdjustTv?.let { tv ->
                            val label = autoAdjustLabel(st.autoAdjustWeights)
                            if (tv.text.toString() != label) tv.text = label
                        }
                        liveRestTimerTv?.let { tv ->
                            val label = RestTimerSettings.enabledLabel(st.restTimerPrefs.enabled)
                            if (tv.text.toString() != label) tv.text = label
                        }
                        liveDefaultRestTv?.let { tv ->
                            val label = RestTimerSettings.label(st.restTimerPrefs.defaultSec)
                            if (tv.text.toString() != label) tv.text = label
                        }
                        syncAccessoryRow(st)
                        syncWeekStartRow(st)
                        liveCoachRow?.sync(st.coachConfigured)
                    }
                }
            }
        }
    }

    private fun updateLiveDiagCard(st: com.swonal.kiosk.net.KioskUiState) {
        val tv = liveDiagStatusTv ?: return
        val t = repo.telemetryFlow.value
        val hwStatus = if (st.daemonConnected) {
            if (st.isMockMode) "CONNECTED (MOCK MODE)" else "CONNECTED (TONAL CDC 30Hz)"
        } else {
            "DISCONNECTED"
        }
        tv.text = buildString {
            append("Motor Bridge:  ").append(hwStatus).append('\n')
            append("Weight State:  ").append(if (t.weightEnabled) "ENGAGED (${t.targetWeightLb.toInt()} lb)" else "OFF (Target ${t.targetWeightLb.toInt()} lb)").append('\n')
            append("Cable Load:    L ${String.format("%.1f", t.leftCable.loadLb)} lb  •  R ${String.format("%.1f", t.rightCable.loadLb)} lb\n")
            append("Arm Position:  L(H${t.armPositions.height.left} R${t.armPositions.rotation.left} A${t.armPositions.angle.left})  •  R(H${t.armPositions.height.right} R${t.armPositions.rotation.right} A${t.armPositions.angle.right})\n")
            append("Active Mode:   ").append(t.profileMode.uppercase()).append("  •  Reps: ").append(t.repCount)
        }
    }

    private fun updateLiveSyncCard(st: com.swonal.kiosk.net.KioskUiState) {
        val tv = liveSyncStatusTv ?: return
        val lanPrimary = st.networkInfo?.ips?.firstOrNull()
        val lastSync = st.lastSyncedAtMs?.let { IsoTime.formatUtc(it) } ?: "Never"
        tv.text = buildString {
            append("Mode:         ").append(if (st.syncMode == SyncMode.STANDALONE) "STANDALONE (OFFLINE-FIRST)" else "HOME / CLOUD SYNC").append('\n')
            append("Local Web:    ").append(lanPrimary?.let { "http://$it:${repo.embeddedServerPort.takeIf { p -> p > 0 } ?: 53013}" } ?: st.localWebServerUrl).append('\n')
            append("Sync Link:    ").append(
                when {
                    st.syncMode == SyncMode.STANDALONE -> "NOT NEEDED (100% LOCAL)"
                    st.syncConnected -> "CONNECTED (${st.syncServerUrl})"
                    else -> "OFFLINE — LOCAL FALLBACK ACTIVE"
                }
            ).append('\n')
            append("Pending Push: ").append(st.pendingSyncCount).append(" changes\n")
            append("Last Synced:  ").append(lastSync)
            if (!st.syncError.isNullOrBlank()) {
                append("\nLast Error:   ").append(st.syncError)
            }
        }
    }

    private fun renderTabs() {
        val p = palette
        val d = resources.displayMetrics.density
        val labels = listOf("Profiles", "AI Coach", "Network & TLS", "Admin & System")
        tabBar.removeAllViews()
        labels.forEachIndexed { idx, label ->
            val isSel = activeTab == idx
            tabBar.addView(makePillButton(label, active = isSel) {
                activeTab = idx
                renderTabs()
                renderBody()
            }.apply {
                textSize = 14f
                background = if (isSel) p.accentPillDrawable(d, 12f) else p.elevatedPillDrawable(d, 12f)
                setTextColor(if (isSel) p.accentTextColor else p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (idx < labels.lastIndex) marginEnd = dp(10)
                }
            })
        }
    }

    private fun renderBody() {
        accessoryRow = null
        weekStartRow = null
        addNameInput = null
        addColorInput = null
        liveDiagStatusTv = null
        liveSyncStatusTv = null
        latestVersionTv = null
        liveOutdatedDaemonBanner = null
        liveAutoCompleteTimerTv = null
        liveAutoAdjustTv = null
        liveCoachRow = null
        liveRestTimerTv = null
        liveDefaultRestTv = null
        bodyContainer.removeAllViews()
        when (activeTab) {
            0 -> renderProfilesTab()
            1 -> renderAiCoachTab()
            2 -> renderNetworkTlsTab()
            else -> renderAdminSystemTab()
        }
    }

    // -------------------------------------------------------------------------
    // TAB 0: PROFILES (All Personal Prefs: Units, Theme, Form Demo, VBT, Accent + Roster)
    // -------------------------------------------------------------------------

    private fun renderProfilesTab() {
        val p = palette
        val d = resources.displayMetrics.density
        val ui = repo.uiStateFlow.value
        val activeUser = ui.activeUser
        val currentHex = (activeUser?.accentColor ?: "#00F0FF").uppercase()

        // 1. Personal Preferences Card for Active Profile
        val prefsCard = createSurfaceCard()
        prefsCard.addView(makeCardHeading(
            "Personal Preferences — ${activeUser?.name ?: "Active Lifter"}",
            "Units, theme, default accessory, VBT/symmetry telemetry, auto-complete set timer, rest timer, auto-adjust weights, and accent color"
        ))

        // Toggle rows: Theme, Units, VBT & Symmetry (Form Demo Video is in the Workout Screen card)
        var localDark = p.isDark
        var localUnit = ui.activeUnit
        var localDemoPip = ui.showDemoPip
        var localTelemetry = ui.telemetryDisplayMode
        val localAccessory = ui.preferredAccessory
        val cardUserId = ui.activeUser?.id

        val (themeRow, themeValTv) = makeLargeToggleRow("Theme", if (localDark) "Dark" else "Light")
        themeRow.setOnClickListener {
            localDark = !localDark
            themeValTv.text = if (localDark) "Dark" else "Light"
            repo.toggleTheme()
            bodyContainer.postDelayed({ if (isAdded) refreshChromeAndBody() }, 150L)
        }
        prefsCard.addView(themeRow)

        val (unitRow, unitValTv) = makeLargeToggleRow("Weight Units", localUnit)
        unitRow.setOnClickListener {
            localUnit = if (localUnit.equals("KG", ignoreCase = true)) "LB" else "KG"
            unitValTv.text = localUnit
            repo.toggleUnit()
            bodyContainer.postDelayed({ if (isAdded) renderBody() }, 120L)
        }
        prefsCard.addView(unitRow)

        // History calendars and weekly totals start on this day (Sunday / Monday).
        // A region default other than Sunday/Monday (e.g. Saturday) shows by name until changed.
        val shownWeekStart = HistoryCalendar.resolveWeekStart(ui.activeUser?.weekStart)
        val (weekRow, weekValTv) = makeLargeToggleRow("Week Starts On", weekStartLabel(shownWeekStart))
        val weekRowState = WeekStartRow(weekValTv, shownWeekStart)
        weekStartRow = weekRowState
        weekRow.setOnClickListener {
            weekRowState.value = if (weekRowState.value == Calendar.SUNDAY) Calendar.MONDAY else Calendar.SUNDAY
            weekValTv.text = weekStartLabel(weekRowState.value)
            // Keeps the optimistic label while saves run, then shows what is actually saved.
            weekRowState.saving++
            repo.setWeekStart(cardUserId, weekRowState.value) {
                weekValTv.post {
                    weekRowState.saving--
                    // The save can finish after Settings closed; `repo` would then throw (no activity).
                    if (!isAdded || view == null) return@post
                    if (weekStartRow === weekRowState) syncWeekStartRow(repo.uiStateFlow.value)
                }
            }
        }
        prefsCard.addView(weekRow)

        // Used by routine items left on "Default" and by free lifts; bodyweight moves are unaffected.
        val accessories = com.swonal.kiosk.model.Accessories
        val (accRow, accValTv) = makeLargeToggleRow("Default Accessory", accessories.defaultLabel(localAccessory))
        accessoryRow = AccessoryRow(cardUserId, accValTv, localAccessory)
        accRow.setOnClickListener {
            val row = accessoryRow ?: return@setOnClickListener
            row.value = accessories.cycle(row.value)
            accValTv.text = accessories.defaultLabel(row.value)
            // Saved for the profile this card shows (refused if another lifter is active now). Once
            // the latest tap's save is done, show what is actually saved, whatever the order the
            // saves finished in, so the next tap cycles on from the saved value. While a save runs
            // the row keeps its optimistic label; otherwise it follows the saved value (see
            // [syncAccessoryRow]), so a row drawn while an earlier save ran still catches up.
            val request = ++row.latestRequest
            row.saving++
            repo.setPreferredAccessory(cardUserId, row.value) { _ ->
                accValTv.post {
                    row.saving--
                    if (request == row.latestRequest) {
                        row.value = cardUserId?.let { repo.uiStateFlow.value.preferredAccessories[it] }
                        accValTv.text = accessories.defaultLabel(row.value)
                    }
                }
            }
        }
        prefsCard.addView(accRow)

        val (vbtRow, vbtValTv) = makeLargeToggleRow("VBT & Symmetry Telemetry", localTelemetry.label)
        vbtRow.setOnClickListener {
            localTelemetry = localTelemetry.next()
            vbtValTv.text = localTelemetry.label
            repo.cycleTelemetryDisplayMode()
        }
        prefsCard.addView(vbtRow)

        // Auto-Complete Set timer (per profile, Off by default): Off / 5 / 10 / 20 s or exact seconds
        val (autoRow, autoValTv) = makeLargeToggleRow(
            "Auto-Complete Set Timer",
            AutoCompleteSetTimer.label(ui.autoCompleteTimerSec)
        )
        liveAutoCompleteTimerTv = autoValTv
        autoRow.setOnClickListener {
            val fm = parentFragmentManager
            if (!fm.isStateSaved && fm.findFragmentByTag("auto_complete_timer") == null) {
                AutoCompleteTimerDialog().show(fm, "auto_complete_timer")
            }
        }
        prefsCard.addView(autoRow)
        prefsCard.addView(TextView(requireContext()).apply {
            text = "After at least 1 rep, logs the set automatically once you stop (handles back at rest) or turn the weight off. Tap ✕ on the countdown to cancel."
            textSize = 12f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = -dp(4)
                bottomMargin = dp(10)
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        })
        // Rest timer (per profile, On with 60 s by default): Off = no rest countdown after a logged set.
        val (restRow, restValTv) = makeLargeToggleRow(
            "Rest Timer",
            RestTimerSettings.enabledLabel(ui.restTimerPrefs.enabled)
        )
        liveRestTimerTv = restValTv
        restRow.setOnClickListener {
            // Flips what is shown for the active lifter (the repository publishes the tap at once)
            repo.setRestTimerEnabled(!repo.uiStateFlow.value.restTimerPrefs.enabled)
            restValTv.text = RestTimerSettings.enabledLabel(repo.uiStateFlow.value.restTimerPrefs.enabled)
        }
        prefsCard.addView(restRow)
        val (defRestRow, defRestValTv) = makeLargeToggleRow(
            "Default Rest",
            RestTimerSettings.label(ui.restTimerPrefs.defaultSec)
        )
        liveDefaultRestTv = defRestValTv
        defRestRow.setOnClickListener {
            // Safety: the picker would cover WEIGHT OFF (it also closes, with Settings, if weight engages while open).
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(requireContext(), "Disengage weight before changing Default Rest", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val fm = parentFragmentManager
            if (!fm.isStateSaved && fm.findFragmentByTag("default_rest") == null) {
                DefaultRestDialog.newInstance(cardUserId).show(fm, "default_rest")
            }
        }
        prefsCard.addView(defRestRow)
        prefsCard.addView(TextView(requireContext()).apply {
            text = "Rest Timer Off: no rest countdown after a logged set, in Free Lift or routines. Default Rest is the rest after a Free Lift set and for new blocks in this kiosk's routine builder. While the timer is On, a routine block's own rest still wins. In Work-In, the setting of the lifter who logged the set applies."
            textSize = 12f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = -dp(4)
                bottomMargin = dp(10)
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        })
        val (autoAdjRow, autoAdjValTv) = makeLargeToggleRow(
            "Auto-Adjust Weights",
            autoAdjustLabel(ui.autoAdjustWeights)
        )
        liveAutoAdjustTv = autoAdjValTv
        autoAdjRow.setOnClickListener {
            // The shown lifter's current value: the repository publishes a tap at once and the stored value
            // again if the save fails, so the next tap always flips what is on screen
            val enabled = !repo.uiStateFlow.value.autoAdjustWeights
            repo.setAutoAdjustWeights(enabled)
            autoAdjValTv.text = autoAdjustLabel(repo.uiStateFlow.value.autoAdjustWeights)
        }
        prefsCard.addView(autoAdjRow)

        // Accent Color Swatches
        prefsCard.addView(makeSectionLabel("Accent Color"))
        SwonalThemeTokens.ACCENT_SWATCHES.chunked(4).forEach { rowSwatches ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            rowSwatches.forEach { swatch ->
                val colorInt = ColorMath.parseHexColor(swatch.hex)
                val isSelected = currentHex.equals(swatch.hex, ignoreCase = true)
                val item = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        repo.updateUserAccent(swatch.hex)
                        bodyContainer.postDelayed({ if (isAdded) refreshChromeAndBody() }, 150L)
                    }
                    addView(View(requireContext()).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                        background = p.circleSwatchDrawable(colorInt, d, isSelected)
                    })
                    addView(TextView(requireContext()).apply {
                        text = swatch.name.substringBefore(" ")
                        textSize = 12f
                        setTextColor(p.textMuted)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(5) }
                    })
                }
                row.addView(item)
            }
            prefsCard.addView(row)
        }

        val hexRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hexInput = makeInput("#00F0FF", currentHex).apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) }
        }
        hexRow.addView(hexInput)
        hexRow.addView(makePillButton("Apply Hex") {
            val raw = hexInput.text.toString().trim()
            val normalized = if (raw.startsWith("#")) raw else "#$raw"
            if (normalized.matches(Regex("^#[0-9A-Fa-f]{6}$"))) {
                repo.updateUserAccent(normalized.uppercase())
                bodyContainer.postDelayed({ if (isAdded) refreshChromeAndBody() }, 150L)
            } else {
                Toast.makeText(requireContext(), "Enter a valid 6-digit hex like #1A5FB4", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        })
        prefsCard.addView(hexRow)
        bodyContainer.addView(prefsCard)

        // 1b. Workout Screen Card: which optional cards this lifter sees (kiosk-local)
        val screenCard = createSurfaceCard()
        screenCard.addView(makeCardHeading(
            "Workout Screen — ${activeUser?.name ?: "Active Lifter"}",
            "Show, shrink or hide the optional cards. WEIGHT OFF, the cable bars, ±weight, rest timer, safety banners, Complete & Log Set and the modes always stay. Changes show once the weight is off."
        ))
        val (demoRow, demoValTv) = makeLargeToggleRow("Form Demo Video (PiP)", if (localDemoPip) "Shown" else "Hidden")
        demoRow.setOnClickListener {
            localDemoPip = !localDemoPip
            demoValTv.text = if (localDemoPip) "Shown" else "Hidden"
            repo.setShowDemoPip(localDemoPip)
        }
        screenCard.addView(demoRow)
        val layoutValueViews = mutableMapOf<WorkoutCard, TextView>()
        fun shownLayout(): WorkoutLayout =
            cardUserId?.let { repo.uiStateFlow.value.workoutLayoutByUser[it] } ?: WorkoutLayout.DEFAULT
        WorkoutCard.values().forEach { card ->
            val (row, valueTv) = makeLargeToggleRow(card.title, card.label(shownLayout().modeOf(card)))
            layoutValueViews[card] = valueTv
            row.setOnClickListener {
                val next = shownLayout().cycle(card)
                repo.setWorkoutLayout(cardUserId, next)
                valueTv.text = card.label(shownLayout().modeOf(card))
            }
            screenCard.addView(row)
            if (card == WorkoutCard.COACH) {
                // Without an AI coach the bar never shows: dim the row and say why, but keep it
                // tappable and keep the stored choice, so it applies once a coach is set up. Kept
                // live, since a save from the AI Coach tab or the embedded API can land meanwhile.
                val coachNote = makeRowNote("Shown only when an AI coach is set up in the AI Coach tab.")
                screenCard.addView(coachNote)
                liveCoachRow = CoachRowSync { configured ->
                    row.alpha = if (configured) 1f else 0.55f
                    coachNote.visibility = if (configured) View.GONE else View.VISIBLE
                }.also { it.sync(ui.coachConfigured) }
            }
            val note = when (card) {
                WorkoutCard.VELOCITY ->
                    "Symmetry and Velocity show only while VBT & Symmetry Telemetry is On. Hiding Velocity also hides its fatigue prompt to switch on Spotter."
                WorkoutCard.AUDIO -> if (!ui.musicConfigured) {
                    "Shown only when an audio provider is set up."
                } else {
                    "Speaker button: a top-bar button opens the volume and Voice while the weight is off; it closes on its own, on a tap elsewhere or when the weight comes on. Hidden: no volume control on screen."
                }
                else -> null
            }
            if (note != null) screenCard.addView(makeRowNote(note))
        }
        val (resetRow, _) = makeLargeToggleRow("Reset Workout Screen", "Default")
        resetRow.setOnClickListener {
            repo.setWorkoutLayout(cardUserId, WorkoutLayout.DEFAULT)
            layoutValueViews.forEach { (card, tv) -> tv.text = card.label(shownLayout().modeOf(card)) }
        }
        screenCard.addView(resetRow)
        bodyContainer.addView(screenCard)

        // 2. Household Lifters Card
        val rosterCard = createSurfaceCard()
        rosterCard.addView(makeCardHeading("Household Lifters", "Tap any lifter to switch active profile"))

        ui.users.forEach { u ->
            val isActive = u.id == ui.activeUser?.id
            val userColor = runCatching { Color.parseColor(u.accentColor) }.getOrDefault(p.accentPrimary)
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = if (isActive) p.accentMutedDrawable(d, 16f, 1.5f) else p.elevatedPillDrawable(d, 16f)
                setPadding(dp(18), dp(14), dp(18), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            row.addView(View(requireContext()).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(userColor)
                }
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(14) }
            })
            val info = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    repo.switchUser(u.id)
                    bodyContainer.postDelayed({ if (isAdded) refreshChromeAndBody() }, 150L)
                }
                addView(TextView(requireContext()).apply {
                    text = if (isActive) "${u.name}  •  Active" else u.name
                    textSize = 16.5f
                    typeface = SwonalFonts.interExtraBold(requireContext())
                    setTextColor(if (isActive) p.accentInk else p.textPrimary)
                })
                addView(TextView(requireContext()).apply {
                    text = "${u.weightUnit}  •  ${u.themeMode} theme  •  ${u.accentColor}"
                    textSize = 13f
                    setTextColor(p.textMuted)
                })
            }
            row.addView(info)

            if (ui.users.size > 1) {
                row.addView(makePillButton("Remove") {
                    viewLifecycleOwner.lifecycleScope.launch {
                        runCatching { repo.localEngine.deleteUser(u.id) }.onSuccess {
                            repo.refreshAppState()
                            repo.notifyDirtySync()
                            renderBody()
                        }.onFailure { err ->
                            Toast.makeText(requireContext(), err.message ?: "Could not remove lifter", Toast.LENGTH_SHORT).show()
                        }
                    }
                }.apply {
                    textSize = 13f
                    setTextColor(p.criticalText)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
                })
            }
            rosterCard.addView(row)
        }
        bodyContainer.addView(rosterCard)

        // 3. Add Household Lifter Card
        val addCard = createSurfaceCard()
        addCard.addView(makeCardHeading("Add Household Lifter", "Create a new profile with custom accent theme"))
        val nameInput = makeInput("Lifter name").apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(12)
            }
        }
        addCard.addView(nameInput)
        addNameInput = nameInput

        val colorInput = makeInput("#00F0FF", "#00F0FF").apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(10) }
        }
        addColorInput = colorInput
        val addRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(colorInput)
            addView(makeAccentButton("+ Add Profile") {
                val name = nameInput.text.toString().trim()
                val hex = colorInput.text.toString().trim().let {
                    if (it.matches(Regex("^#[0-9A-Fa-f]{6}$"))) it.uppercase() else "#00F0FF"
                }
                if (name.isNotEmpty()) {
                    repo.createHouseholdUser(name, hex)
                    nameInput.setText("")
                    Toast.makeText(requireContext(), "Added profile $name", Toast.LENGTH_SHORT).show()
                    bodyContainer.postDelayed({ if (isAdded) renderBody() }, 250L)
                }
            }.apply {
                textSize = 14.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(50))
            })
        }
        addCard.addView(addRow)
        bodyContainer.addView(addCard)
    }

    /** A muted note under a settings row. */
    private fun makeRowNote(text: String): TextView = TextView(requireContext()).apply {
        this.text = text
        textSize = 12f
        setTextColor(palette.textMuted)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = -dp(4)
            bottomMargin = dp(10)
            marginStart = dp(4)
            marginEnd = dp(4)
        }
    }

    private fun makeLargeToggleRow(label: String, initialValue: String): Pair<LinearLayout, TextView> {
        val p = palette
        val d = resources.displayMetrics.density
        val valueTv = TextView(requireContext()).apply {
            text = initialValue
            textSize = 14.5f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.accentInk)
            background = p.accentMutedDrawable(d, 10f, 1f, interactive = false)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = p.elevatedPillDrawable(d, 14f)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            isClickable = true
            isFocusable = true
            addView(TextView(requireContext()).apply {
                text = label
                textSize = 15.5f
                typeface = SwonalFonts.interBold(requireContext())
                setTextColor(p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(valueTv)
        }.also { PressFeedback.attachSingle(it) }
        return row to valueTv
    }

    // -------------------------------------------------------------------------
    // TAB 1: AI COACH
    // -------------------------------------------------------------------------

    private fun renderAiCoachTab() {
        val p = palette
        val d = resources.displayMetrics.density
        val providers = listOf("local", "openai", "anthropic", "gemini", "ollama")
        var selectedProvider = "local"

        val coachCard = createSurfaceCard()
        coachCard.addView(makeCardHeading(
            "AI Voice Coach & BYOK LLM",
            "Works 100% offline with Local mode, or connect your own API key (encrypted with Android Keystore AES-256-GCM)"
        ))

        val providerRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val modelInput = makeInput("Model (e.g. gpt-4o-mini, gemini-2.5-flash)", "").apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(10)
            }
        }
        val apiKeyInput = makeInput("API Key (leave blank to keep existing)", "").apply {
            textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(10)
            }
        }
        val baseUrlInput = makeInput("Custom Base URL (optional / Ollama)", "").apply {
            textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(16)
            }
        }

        fun renderProviderPills() {
            providerRow.removeAllViews()
            providers.forEachIndexed { idx, prov ->
                val active = prov == selectedProvider
                providerRow.addView(makePillButton(prov.uppercase(), active = active) {
                    selectedProvider = prov
                    renderProviderPills()
                }.apply {
                    textSize = 13f
                    background = if (active) p.accentPillDrawable(d, 10f) else p.elevatedPillDrawable(d, 10f)
                    setTextColor(if (active) p.accentTextColor else p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                        if (idx < providers.lastIndex) marginEnd = dp(8)
                    }
                })
            }
        }

        coachCard.addView(providerRow)
        coachCard.addView(modelInput)
        coachCard.addView(apiKeyInput)
        coachCard.addView(baseUrlInput)

        viewLifecycleOwner.lifecycleScope.launch {
            val cfg = runCatching { repo.localAiCoach.getPublicConfig() }.getOrNull()
            if (!isAdded) return@launch
            if (cfg != null) {
                selectedProvider = cfg.provider.lowercase().ifBlank { "local" }
                modelInput.setText(cfg.model)
                baseUrlInput.setText(cfg.baseUrl)
            }
            renderProviderPills()
        }

        coachCard.addView(makeAccentButton("Save AI Coach Settings") {
            val prov = selectedProvider
            val model = modelInput.text.toString().trim()
            val key = apiKeyInput.text.toString().trim().takeIf { it.isNotEmpty() }
            val baseUrl = baseUrlInput.text.toString().trim()
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    repo.updateCoachConfig(
                        provider = prov,
                        apiKey = key,
                        model = model,
                        baseUrl = baseUrl
                    )
                }.onSuccess {
                    apiKeyInput.setText("")
                    Toast.makeText(requireContext(), "AI Coach saved ($prov)", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(requireContext(), "Failed to save AI config: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
        })
        bodyContainer.addView(coachCard)

        // Live Agent Call (Conduit / Hermes + Multi-Provider Roadmap) Card
        val callCard = createSurfaceCard()
        callCard.addView(makeCardHeading(
            "Converse with Agent (Conduit / Hermes)",
            "Open a live hands-free call during workouts. Starts with Hermes Gateway; OpenAI Live, Grok Live, Gemini Live & Claude share the pluggable transport."
        ))

        val backends = com.swonal.kiosk.agent.AgentBackendType.entries
        var selectedBackend = com.swonal.kiosk.agent.AgentBackendType.HERMES
        val backendRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        fun renderBackendPills() {
            backendRow.removeAllViews()
            backends.forEachIndexed { idx, b ->
                val active = b == selectedBackend
                val label = if (b.availableNow) b.displayName else "${b.displayName} (Soon)"
                backendRow.addView(makePillButton(label, active = active) {
                    if (!b.availableNow) {
                        Toast.makeText(
                            requireContext(),
                            "${b.displayName}: ${b.roadmapNote} (coming next)",
                            Toast.LENGTH_LONG
                        ).show()
                        return@makePillButton
                    }
                    selectedBackend = b
                    renderBackendPills()
                }.apply {
                    textSize = 11.5f
                    alpha = if (b.availableNow) 1.0f else 0.55f
                    minHeight = dp(48)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        if (idx < backends.lastIndex) marginEnd = dp(6)
                    }
                })
            }
        }
        callCard.addView(backendRow)

        val hermesUrlInput = makeInput("Hermes Gateway URL (e.g. http://10.0.0.10:9119)", "").apply {
            textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(10)
            }
        }
        val hermesTokenInput = makeInput("Hermes Token or user:pass (e.g. admin:password)", "").apply {
            textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(10)
            }
        }
        val hermesSessionInput = makeInput("Session ID (default: current)", "current").apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(10)
            }
        }
        callCard.addView(hermesUrlInput)
        callCard.addView(hermesTokenInput)
        callCard.addView(hermesSessionInput)

        var ttsMode = com.swonal.kiosk.agent.StoredAgentCallConfig.TTS_MODE_HERMES_AUDIO
        val ttsModeRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        fun renderTtsPills() {
            ttsModeRow.removeAllViews()
            val opts = listOf(
                com.swonal.kiosk.agent.StoredAgentCallConfig.TTS_MODE_HERMES_AUDIO to "Hermes Voice (/v1/audio/speech + Fallback)",
                com.swonal.kiosk.agent.StoredAgentCallConfig.TTS_MODE_DEVICE_TTS to "On-Device Android TTS Only"
            )
            opts.forEachIndexed { idx, (wire, title) ->
                val isSel = ttsMode == wire
                ttsModeRow.addView(makePillButton(title, active = isSel) {
                    ttsMode = wire
                    renderTtsPills()
                }.apply {
                    textSize = 12f
                    minHeight = dp(48)
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        if (idx == 0) marginEnd = dp(8)
                    }
                })
            }
        }
        callCard.addView(ttsModeRow)

        val handsFreeCheck = CheckBox(requireContext()).apply {
            text = "Hands-free continuous listening (auto-resumes mic after agent finishes speaking)"
            textSize = 13.5f
            setTextColor(p.textPrimary)
            isChecked = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        val workoutCtxCheck = CheckBox(requireContext()).apply {
            text = "Include live Tonal workout context (exercise, weight, mode, reps, VBT)"
            textSize = 13.5f
            setTextColor(p.textPrimary)
            isChecked = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        callCard.addView(handsFreeCheck)
        callCard.addView(workoutCtxCheck)

        val callStatusTv = TextView(requireContext()).apply {
            textSize = 13f
            setTextColor(p.textMuted)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        callCard.addView(callStatusTv)

        viewLifecycleOwner.lifecycleScope.launch {
            val cfg = runCatching { repo.agentCallConfigStore.getPublicConfig() }.getOrNull()
            if (!isAdded) return@launch
            if (cfg != null) {
                selectedBackend = cfg.backend
                hermesUrlInput.setText(cfg.hermesBaseUrl)
                hermesSessionInput.setText(cfg.hermesSessionId)
                if (cfg.hasToken && cfg.tokenHint != null) {
                    hermesTokenInput.hint = "Hermes Auth Token (saved ${cfg.tokenHint})"
                }
                ttsMode = cfg.ttsMode
                handsFreeCheck.isChecked = cfg.handsFree
                workoutCtxCheck.isChecked = cfg.injectWorkoutContext
            }
            renderBackendPills()
            renderTtsPills()
        }

        val callBtnRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        suspend fun persistCallConfig(): Result<com.swonal.kiosk.agent.PublicAgentCallConfig> = runCatching {
            repo.agentCallConfigStore.saveConfig(
                backend = selectedBackend.wireId,
                hermesBaseUrl = hermesUrlInput.text.toString().trim(),
                hermesToken = hermesTokenInput.text.toString().trim().takeIf { it.isNotEmpty() },
                hermesSessionId = hermesSessionInput.text.toString().trim().ifEmpty { "current" },
                ttsMode = ttsMode,
                handsFree = handsFreeCheck.isChecked,
                injectWorkoutContext = workoutCtxCheck.isChecked
            )
        }

        val testBtn = makePillButton("Test Hermes") {
            viewLifecycleOwner.lifecycleScope.launch {
                val saved = persistCallConfig()
                saved.onFailure { err ->
                    callStatusTv.visibility = View.VISIBLE
                    callStatusTv.setTextColor(p.criticalText)
                    callStatusTv.text = err.message ?: "Invalid URL"
                }.onSuccess {
                    hermesTokenInput.setText("")
                    callStatusTv.visibility = View.VISIBLE
                    callStatusTv.setTextColor(p.textMuted)
                    callStatusTv.text = "Testing Hermes Gateway..."
                    val resolved = repo.agentCallConfigStore.getResolvedConfig()
                    val (ok, msg) = com.swonal.kiosk.agent.HermesConduitTransport(app.tlsConfig)
                        .testConnection(resolved)
                    if (!isAdded) return@launch
                    callStatusTv.setTextColor(if (ok) p.successText else p.criticalText)
                    callStatusTv.text = msg
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(8) }
        }
        val saveCallBtn = makeAccentButton("Save Agent Call") {
            viewLifecycleOwner.lifecycleScope.launch {
                persistCallConfig().onSuccess {
                    hermesTokenInput.setText("")
                    callStatusTv.visibility = View.VISIBLE
                    callStatusTv.setTextColor(p.successText)
                    callStatusTv.text = "Saved (${selectedBackend.displayName})"
                    Toast.makeText(requireContext(), "Agent Call settings saved", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    callStatusTv.visibility = View.VISIBLE
                    callStatusTv.setTextColor(p.criticalText)
                    callStatusTv.text = err.message ?: "Failed to save"
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(8) }
        }
        val startCallBtn = makePillButton("Start Call", active = true) {
            viewLifecycleOwner.lifecycleScope.launch {
                persistCallConfig().onSuccess {
                    hermesTokenInput.setText("")
                    if (!isAdded || isStateSaved || parentFragmentManager.isStateSaved) return@launch
                    val fm = parentFragmentManager
                    val hostActivity = activity as? MainActivity
                    dismiss()
                    if (hostActivity != null) {
                        hostActivity.openAgentCallDialog()
                    } else if (!fm.isStateSaved && fm.findFragmentByTag("agent_call") == null) {
                        AgentCallDialog().show(fm, "agent_call")
                    }
                }.onFailure { err ->
                    callStatusTv.visibility = View.VISIBLE
                    callStatusTv.setTextColor(p.criticalText)
                    callStatusTv.text = err.message ?: "Enter a valid Hermes Gateway URL first"
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f)
        }
        callBtnRow.addView(testBtn)
        callBtnRow.addView(saveCallBtn)
        callBtnRow.addView(startCallBtn)
        callCard.addView(callBtnRow)
        bodyContainer.addView(callCard)

        val voiceInfoCard = createSurfaceCard()
        voiceInfoCard.addView(makeCardHeading("On-Device Offline Voice (Vosk)"))
        voiceInfoCard.addView(TextView(requireContext()).apply {
            text = "Tap the Voice button beside Device Volume on the main Kiosk screen for 100% offline speech-to-text over Android AudioRecord (no Google Play Services required). Commands like \"add 5 pounds\", \"weight off\", or \"next exercise\" execute locally."
            textSize = 14f
            setTextColor(p.textMuted)
            setLineSpacing(dpf(3f), 1f)
            background = p.elevatedPillDrawable(d, 14f, interactive = false)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        })
        bodyContainer.addView(voiceInfoCard)

        // MCP Server Info Card
        val ui = repo.uiStateFlow.value
        val mcpBase = ui.syncServerUrl.trim().trimEnd('/').ifEmpty { "http://<HOME_SERVER_IP>:3000" }
        val mcpCard = createSurfaceCard()
        mcpCard.addView(makeCardHeading(
            "Model Context Protocol (MCP) Server",
            "Connect Claude Desktop, Cursor, or Gemini CLI to inspect history/PRs and queue workouts 24/7"
        ))
        mcpCard.addView(TextView(requireContext()).apply {
            text = "Streamable HTTP (2025-03-26):  $mcpBase/mcp\n" +
                "Legacy SSE (2024-11-05):       $mcpBase/mcp/sse\n" +
                "Host Status:                   ${if (ui.syncServerUrl.isNotBlank()) (if (ui.syncConnected) "Paired & Online" else "Paired (Offline)") else "Set Home Server URL in Admin & System"}"
            textSize = 13.5f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textPrimary)
            setLineSpacing(dpf(4f), 1f)
            background = p.elevatedPillDrawable(d, 14f, interactive = false)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        })
        bodyContainer.addView(mcpCard)
    }

    // -------------------------------------------------------------------------
    // TAB 2: NETWORK & TLS
    // -------------------------------------------------------------------------

    private fun renderNetworkTlsTab() {
        val p = palette
        val d = resources.displayMetrics.density
        val ui = repo.uiStateFlow.value
        val lanIp = EmbeddedSwonalServer.discoverLanIpv4s().firstOrNull()
        val port = app.prefs.embeddedPort
        val httpsPort = SwonalPreferences.DEFAULT_EMBEDDED_HTTPS_PORT

        val tlsCard = createSurfaceCard()
        tlsCard.addView(makeCardHeading(
            "Embedded LAN Companion & On-Device HTTPS",
            "Enable HTTPS (:53443) so mobile browsers allow Phone Companion microphone/voice commands without a reverse proxy"
        ))

        tlsCard.addView(TextView(requireContext()).apply {
            text = "Companion HTTP:  ${lanIp?.let { "http://$it:$port/companion" } ?: ui.localWebServerUrl}\n" +
                "Companion HTTPS: ${if (app.prefs.localHttpsEnabled) (lanIp?.let { "https://$it:$httpsPort/companion" } ?: "Enabled (:$httpsPort)") else "Off (opt-in)"}\n" +
                (if (app.prefs.localHttpsEnabled && lanIp != null) "Root CA Cert:    http://$lanIp:$port/api/tls/ca.crt\n" else "") +
                "Passcode Lock:   ${if (app.prefs.lastKnownAuthEnabled) "Enabled" else "Off"}"
            textSize = 14f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textPrimary)
            setLineSpacing(dpf(4f), 1f)
            background = p.elevatedPillDrawable(d, 16f, interactive = false)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        })

        tlsCard.addView(makeAccentButton(
            if (app.prefs.localHttpsEnabled) "Disable On-Device HTTPS (:$httpsPort)" else "Enable On-Device HTTPS (:$httpsPort)"
        ) {
            val next = !app.prefs.localHttpsEnabled
            app.reconfigureLocalHttps(next)
            Toast.makeText(
                requireContext(),
                if (next) "Starting local HTTPS on :$httpsPort..." else "Local HTTPS disabled",
                Toast.LENGTH_SHORT
            ).show()
            renderBody()
        }.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply {
                bottomMargin = dp(12)
            }
        })

        if (app.prefs.localHttpsEnabled) {
            tlsCard.addView(TextView(requireContext()).apply {
                text = "One-time phone setup: Visit the Root CA Cert URL above on your phone to install Swonal Local Root CA. " +
                    "On iOS, also enable it under Settings → General → About → Certificate Trust Settings. Then open the Companion HTTPS URL."
                textSize = 13f
                setTextColor(p.textMuted)
                setLineSpacing(dpf(3f), 1f)
            })
        }
        bodyContainer.addView(tlsCard)

        // 2. Public / Reverse Proxy URL Override Card
        val overrideCard = createSurfaceCard()
        overrideCard.addView(makeCardHeading(
            "Companion QR Public URL Override",
            "Optional custom domain or reverse-proxy URL (e.g. https://swonal.lan) shown in Companion QR codes"
        ))
        val overrideInput = makeInput("Leave blank for automatic LAN IP", "").apply {
            textSize = 14.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(10)
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val saved = runCatching { repo.localDb.getSetting("public_url_override") }.getOrNull().orEmpty()
            if (isAdded) overrideInput.setText(saved)
        }
        overrideCard.addView(overrideInput)
        overrideCard.addView(makePillButton("Save Public URL Override") {
            val raw = overrideInput.text.toString().trim()
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    if (raw.isEmpty()) {
                        repo.localDb.deleteSetting("public_url_override")
                    } else {
                        val safe = com.swonal.kiosk.util.UrlSecurity.sanitizeExternalUrl(raw, allowLoopback = true)
                        repo.localDb.setSetting("public_url_override", safe)
                    }
                    repo.refreshAppState()
                    repo.notifyDirtySync()
                }.onSuccess {
                    Toast.makeText(requireContext(), if (raw.isEmpty()) "Cleared Public URL override" else "Saved Public URL override", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(requireContext(), err.message ?: "Invalid URL", Toast.LENGTH_LONG).show()
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46))
        })
        bodyContainer.addView(overrideCard)

        // 3. Home Assistant Direct Integration Card
        val haCard = createSurfaceCard()
        haCard.addView(makeCardHeading(
            "Home Assistant Integration",
            "Publish workout & weight events directly from the Tonal over LAN/HTTPS (works without server-app)"
        ))
        val haWebhookIn = makeInput("Webhook URL (http://homeassistant.local:8123/api/webhook/...)", "").apply {
            textSize = 14.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(8) }
        }
        val haBaseIn = makeInput("HA Base URL (optional, e.g. http://homeassistant.local:8123)", "").apply {
            textSize = 14.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(8) }
        }
        val haTokenIn = makeInput("HA Long-Lived Access Token (leave blank to keep existing)", "").apply {
            textSize = 14.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(10) }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val cfg = runCatching { repo.localHaClient.loadConfig() }.getOrNull()
            if (isAdded && cfg != null) {
                haWebhookIn.setText(cfg.webhookUrl)
                haBaseIn.setText(cfg.haUrl)
            }
        }
        haCard.addView(haWebhookIn)
        haCard.addView(haBaseIn)
        haCard.addView(haTokenIn)
        haCard.addView(makePillButton("Save Home Assistant Settings") {
            val wh = haWebhookIn.text.toString().trim()
            val base = haBaseIn.text.toString().trim()
            val tok = haTokenIn.text.toString().trim().takeIf { it.isNotEmpty() }
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    repo.localHaClient.updateConfig(webhookUrl = wh, haUrl = base, haToken = tok)
                }.onSuccess {
                    haTokenIn.setText("")
                    Toast.makeText(requireContext(), "Home Assistant settings saved", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(requireContext(), err.message ?: "Failed to save Home Assistant config", Toast.LENGTH_LONG).show()
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46))
        })
        bodyContainer.addView(haCard)

        // 4. LAN Security Passcode Lock Card
        val secCard = createSurfaceCard()
        secCard.addView(makeCardHeading(
            "LAN Companion Security Lock",
            "Require a passcode for phones/browsers connecting to :$port / :$httpsPort on your Wi-Fi (on-device Kiosk stays unlocked)"
        ))
        val passcodeIn = makeInput("Passcode (4+ characters, leave blank to keep current)", "").apply {
            textSize = 14.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { bottomMargin = dp(10) }
        }
        secCard.addView(passcodeIn)
        val secBtnRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        secBtnRow.addView(makeAccentButton(if (app.prefs.lastKnownAuthEnabled) "Update Passcode" else "Enable Passcode Lock") {
            val code = passcodeIn.text.toString().trim()
            if (!app.prefs.lastKnownAuthEnabled && code.length < 4) {
                Toast.makeText(requireContext(), "Enter at least a 4-character passcode", Toast.LENGTH_SHORT).show()
                return@makeAccentButton
            }
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    repo.localEngine.configureAuth(enabled = true, passcode = code.ifEmpty { null }, trustLocalhost = true)
                    app.prefs.lastKnownAuthEnabled = true
                    repo.refreshAppState()
                }.onSuccess {
                    passcodeIn.setText("")
                    Toast.makeText(requireContext(), "LAN Passcode Lock enabled", Toast.LENGTH_SHORT).show()
                    renderBody()
                }.onFailure { err ->
                    Toast.makeText(requireContext(), err.message ?: "Failed to enable lock", Toast.LENGTH_LONG).show()
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) }
        })
        if (app.prefs.lastKnownAuthEnabled) {
            secBtnRow.addView(makePillButton("Disable Lock") {
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching {
                        repo.localEngine.configureAuth(enabled = false, passcode = null, trustLocalhost = true)
                        app.prefs.lastKnownAuthEnabled = false
                        repo.refreshAppState()
                    }.onSuccess {
                        Toast.makeText(requireContext(), "LAN Passcode Lock disabled", Toast.LENGTH_SHORT).show()
                        renderBody()
                    }
                }
            }.apply {
                textSize = 14f
                setTextColor(p.criticalText)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46))
            })
        }
        secCard.addView(secBtnRow)
        bodyContainer.addView(secCard)
    }

    // -------------------------------------------------------------------------
    // TAB 3: ADMIN & SYSTEM (ALL EMBEDDED INLINE — NO MODAL JUMPS!)
    //   1. App Version & Latest GitHub Release (main)
    //   2. Display & Screen Sleep
    //   3. Boot & Motor Handoff (take over motor / keep Wi-Fi ADB on boot)
    //   4. Embedded Hardware Diagnostics & Motor Controls
    //   5. Embedded Cloud & Home Server Sync
    //   6. Embedded Exercise Catalog
    //   7. Embedded Send Bug Report
    // -------------------------------------------------------------------------

    private fun renderAdminSystemTab() {
        repo.refreshDiagnostics()
        renderVersionUpdateCard()
        renderScreenSleepCard()
        renderBootHandoffCard()
        renderExperimentalModesCard()
        renderEmbeddedHardwareDiagnosticsCard()
        renderEmbeddedCloudSyncCard()
        renderEmbeddedExerciseCatalogCard()
        renderEmbeddedBugReportCard()
        renderSafetyDisclaimerCard()
    }

    private fun renderVersionUpdateCard() {
        val p = palette
        val d = resources.displayMetrics.density
        val card = createSurfaceCard()
        card.addView(makeCardHeading(
            "App Version & Latest Release (main)",
            "Check GitHub Releases for the latest signed Swonal Kiosk build"
        ))

        val statusTv = TextView(requireContext()).apply {
            text = "Installed:      v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\nLatest on main: Checking GitHub Releases..."
            textSize = 14f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textPrimary)
            setLineSpacing(dpf(4f), 1f)
            background = p.elevatedPillDrawable(d, 16f, interactive = false)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        latestVersionTv = statusTv
        card.addView(statusTv)

        var latestInfo: com.swonal.kiosk.net.AppUpdateInfo? = AppUpdateManager.latestAvailableUpdate
        lateinit var checkBtn: TextView

        fun openUpdateDialog(info: com.swonal.kiosk.net.AppUpdateInfo) {
            if (!isAdded) return
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(
                    requireContext(),
                    "Disengage weight before installing updates",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            if (AppUpdateManager.isUpdateInProgress.get()) {
                Toast.makeText(
                    requireContext(),
                    "An update is already installing",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            val fm = parentFragmentManager
            if (fm.isStateSaved) {
                Toast.makeText(
                    requireContext(),
                    "Please try again in a moment",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            val existing = fm.findFragmentByTag("app_update")
            if (existing != null) {
                runCatching { fm.beginTransaction().remove(existing).commitNowAllowingStateLoss() }
            }
            UpdateDialog.newInstance(info).show(fm, "app_update")
        }

        fun applyAvailableUi(info: com.swonal.kiosk.net.AppUpdateInfo) {
            latestInfo = info
            statusTv.text = "Installed:      v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\nLatest on main: v${info.versionName} (UPDATE AVAILABLE — tap to install)"
            statusTv.isClickable = true
            statusTv.setOnClickListener { openUpdateDialog(info) }
            checkBtn.text = "Install Update v${info.versionName}"
            checkBtn.background = p.accentMutedDrawable(d, 14f, 1.2f, interactive = true)
            checkBtn.setTextColor(p.accentInk)
        }

        fun runVersionCheck(openIfAvailable: Boolean) {
            if (latestInfo == null) {
                statusTv.text = "Installed:      v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\nLatest on main: Checking..."
            }
            viewLifecycleOwner.lifecycleScope.launch {
                val res = AppUpdateManager.checkForUpdate()
                if (!isAdded) return@launch
                when (res) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        applyAvailableUi(res.info)
                        if (openIfAvailable) {
                            openUpdateDialog(res.info)
                        }
                    }
                    is UpdateCheckResult.UpToDate -> {
                        latestInfo = null
                        statusTv.isClickable = false
                        statusTv.setOnClickListener(null)
                        statusTv.text = "Installed:      v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\nLatest on main: v${res.currentVersion} (Up to date)"
                        checkBtn.text = "Check for Updates"
                        checkBtn.background = p.elevatedPillDrawable(d, 14f, interactive = true)
                        checkBtn.setTextColor(p.textPrimary)
                    }
                    is UpdateCheckResult.Error -> {
                        if (latestInfo == null) {
                            statusTv.text = "Installed:      v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})\nLatest on main: ${res.message}"
                        }
                    }
                }
            }
        }

        checkBtn = makePillButton("Check for Updates") {
            val info = latestInfo ?: AppUpdateManager.latestAvailableUpdate
            if (info != null) {
                openUpdateDialog(info)
            } else {
                runVersionCheck(openIfAvailable = true)
            }
        }.apply {
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        }
        latestInfo?.let { applyAvailableUi(it) }
        card.addView(checkBtn)
        bodyContainer.addView(card)

        // Auto-check latest release on main when opening Admin & System
        runVersionCheck(openIfAvailable = false)
    }

    private fun renderScreenSleepCard() {
        val p = palette
        val d = resources.displayMetrics.density
        val card = createSurfaceCard()
        card.addView(makeCardHeading(
            "Display & Screen Sleep",
            "Adjust screen brightness and blank the screen after a period of inactivity. A 30-second countdown appears first — " +
                "tap anywhere to stay awake. Tap the dark screen to wake it. " +
                "Never sleeps while weight is engaged or a rest timer is running."
        ))

        // Screen Brightness slider (5%..100%)
        val initialPct = app.prefs.screenBrightnessPct
        val brightnessBox = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            background = p.elevatedPillDrawable(d, 14f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val brightnessHeader = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        brightnessHeader.addView(TextView(requireContext()).apply {
            text = "Screen brightness"
            textSize = 15f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val brightnessValueTv = TextView(requireContext()).apply {
            text = "$initialPct%"
            textSize = 14f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.accentInk)
        }
        brightnessHeader.addView(brightnessValueTv)
        brightnessBox.addView(brightnessHeader)

        val minPct = com.swonal.kiosk.util.ScreenBrightnessControl.MIN_PERCENT
        val maxPct = com.swonal.kiosk.util.ScreenBrightnessControl.MAX_PERCENT
        val seekBar = android.widget.SeekBar(requireContext()).apply {
            max = maxPct - minPct
            progress = (initialPct - minPct).coerceIn(0, maxPct - minPct)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            )
            progressTintList = android.content.res.ColorStateList.valueOf(p.accentPrimary)
            thumbTintList = android.content.res.ColorStateList.valueOf(p.accentPrimary)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    val pct = com.swonal.kiosk.util.ScreenBrightnessControl.clampPercent(progress + minPct)
                    brightnessValueTv.text = "$pct%"
                    if (fromUser) {
                        app.prefs.screenBrightnessPct = pct
                        com.swonal.kiosk.util.ScreenBrightnessControl.applyToWindow(activity?.window, pct)
                        com.swonal.kiosk.util.ScreenBrightnessControl.applyToWindow(dialog?.window, pct)
                    }
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                    val pct = com.swonal.kiosk.util.ScreenBrightnessControl.clampPercent((sb?.progress ?: 0) + minPct)
                    app.prefs.screenBrightnessPct = pct
                    viewLifecycleOwner.lifecycleScope.launch {
                        com.swonal.kiosk.util.ScreenBrightnessControl.persistSystemBrightness(pct)
                    }
                }
            })
        }
        brightnessBox.addView(seekBar)
        card.addView(brightnessBox)

        var minutes = app.prefs.screenSleepTimeoutMinutes
        val (row, valueTv) = makeLargeToggleRow(
            "Sleep screen after inactivity",
            ScreenSleepPolicy.label(minutes)
        )
        row.setOnClickListener {
            minutes = ScreenSleepPolicy.nextTimeout(minutes)
            app.prefs.screenSleepTimeoutMinutes = minutes
            valueTv.text = ScreenSleepPolicy.label(minutes)
        }
        card.addView(row)

        fun onOff(value: Boolean) = if (value) "On" else "Off"
        var backlightOff = app.prefs.screenSleepBacklightOff
        val (offRow, offValueTv) = makeLargeToggleRow("Turn the screen fully off while sleeping", onOff(backlightOff))
        offRow.setOnClickListener {
            backlightOff = !backlightOff
            app.prefs.screenSleepBacklightOff = backlightOff
            offValueTv.text = onOff(backlightOff)
        }
        card.addView(offRow)
        card.addView(TextView(requireContext()).apply {
            text = "Needs root. On: Sleep switches the backlight off completely, so the screen is fully black " +
                "(Android otherwise stops at its lowest brightness, which still glows). Tap the screen to wake it as before. " +
                "Off, or without root: the screen dims to its lowest brightness. Applies to the inactivity timeout " +
                "and to Quick Preferences → Sleep."
            textSize = 13f
            setTextColor(palette.textMuted)
            setLineSpacing(dpf(3f), 1f)
        })
        bodyContainer.addView(card)
    }

    private fun renderExperimentalModesCard() {
        val p = palette
        val d = resources.displayMetrics.density
        val card = createSurfaceCard()
        card.addView(makeCardHeading(
            "Experimental Resistance Modes",
            "Opt in to unexposed Tonal V1 firmware ROM curve modes (0x0013 flags 1-3, 5-8). Off by default."
        ))

        // Prominent EXPERIMENTAL warning callout
        val warningBg = android.graphics.drawable.GradientDrawable().apply {
            setColor(ColorMath.withAlpha(0xFFF59E0B.toInt(), if (p.isDark) 0.14f else 0.12f))
            cornerRadius = 14f * d
            setStroke(dp(1), ColorMath.withAlpha(0xFFF59E0B.toInt(), 0.65f))
        }
        val warningBox = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            background = warningBg
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        warningBox.addView(TextView(requireContext()).apply {
            text = "EXPERIMENTAL — UNVERIFIED FIRMWARE MODES"
            textSize = 12f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(if (p.isDark) 0xFFFBBF24.toInt() else 0xFFB45309.toInt())
        })
        warningBox.addView(TextView(requireContext()).apply {
            text = "Enables 7 additional Tonal V1 motor-controller ROM curves not exposed by the stock app " +
                "(Bell + Eccentric, Reverse Chains + Eccentric, Chains + Eccentric, Quadratic + Eccentric, " +
                "Perturbation, Reverse Chains, and Eccentric Reduction). These curves are unverified in swolectl " +
                "and may produce unexpected cable feel. Always test at low weight (5–15 lb) first."
            textSize = 12.5f
            setTextColor(p.textPrimary)
            setLineSpacing(dpf(2f), 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })
        card.addView(warningBox)

        val outdatedBanner = TextView(requireContext()).apply {
            text = "Motor daemon (tonal-daemon) update required: the running daemon on this Tonal does not yet support experimental resistance profiles. Install the latest App Update above (which now syncs tonal-daemon) or run ./scripts/install-device.sh --sync."
            textSize = 13f
            setTextColor(p.criticalText)
            setLineSpacing(dpf(2f), 1f)
            background = p.criticalBannerDrawable(d, 12f, interactive = false)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = if (repo.uiStateFlow.value.daemonExperimentalModesUnsupported) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        liveOutdatedDaemonBanner = outdatedBanner
        card.addView(outdatedBanner)

        fun statusText(enabled: Boolean) = if (enabled) "Enabled (Opted In)" else "Disabled"
        var enabled = app.prefs.experimentalModesEnabled
        val (toggleRow, valueTv) = makeLargeToggleRow(
            "Enable experimental firmware modes",
            statusText(enabled)
        )
        toggleRow.setOnClickListener {
            if (!enabled) {
                if (repo.isWeightCurrentlyEngaged()) {
                    Toast.makeText(
                        requireContext(),
                        "Disengage weight before enabling experimental resistance modes",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                val confirmDialog = android.app.AlertDialog.Builder(requireContext())
                    .setTitle("Enable Experimental Resistance Modes?")
                    .setMessage(
                        "You are opting into 7 unverified Tonal V1 firmware ROM curve modes:\n\n" +
                            "• Bell + Eccentric\n" +
                            "• Reverse Chains + Eccentric\n" +
                            "• Chains + Eccentric\n" +
                            "• Quadratic + Eccentric\n" +
                            "• Perturbation\n" +
                            "• Reverse Chains\n" +
                            "• Eccentric Reduction\n\n" +
                            "These modes are not exposed by the stock Tonal app and lack established safety bounds in swolectl. " +
                            "Peak load remains capped at your configured maximum weight and modifier is limited to 60%, " +
                            "but resistance feel may be abrupt or unexpected. Always start at low weight (5–15 lb)."
                    )
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("I Understand — Enable") { _, _ ->
                        if (repo.setExperimentalModesEnabled(true)) {
                            enabled = true
                            valueTv.text = statusText(true)
                            Toast.makeText(
                                requireContext(),
                                "Experimental resistance modes enabled",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                    .create()

                // Safety invariant: observe BOTH telemetry streams while confirmation is open;
                // if weight engages, dismiss BOTH the confirmation and parent AppSettingsDialog
                // so the main WEIGHT OFF dial is immediately unobstructed.
                val safetyWatchJob = viewLifecycleOwner.lifecycleScope.launch {
                    fun unwindForSafety() {
                        if (confirmDialog.isShowing) confirmDialog.dismiss()
                        if (isAdded) dismissAllowingStateLoss()
                    }
                    launch {
                        repo.telemetryFlow.collect { frame ->
                            if (frame.weightEnabled) unwindForSafety()
                        }
                    }
                    launch {
                        repo.localDaemon.localTelemetry.collect { frame ->
                            if (frame.weightEnabled) unwindForSafety()
                        }
                    }
                }
                confirmDialog.setOnDismissListener { safetyWatchJob.cancel() }
                if (repo.isWeightCurrentlyEngaged()) {
                    safetyWatchJob.cancel()
                    if (isAdded) dismissAllowingStateLoss()
                    return@setOnClickListener
                }
                confirmDialog.show()
            } else {
                if (!repo.setExperimentalModesEnabled(false)) {
                    Toast.makeText(
                        requireContext(),
                        "Unlock Swonal before changing experimental modes",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                enabled = false
                valueTv.text = statusText(false)
                Toast.makeText(
                    requireContext(),
                    "Experimental resistance modes disabled",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        card.addView(toggleRow)
        bodyContainer.addView(card)
    }

    private fun renderBootHandoffCard() {
        val p = palette
        val card = createSurfaceCard()
        card.addView(makeCardHeading(
            "Boot & Motor Handoff",
            "What the kiosk does as root each time the Tonal starts. Changes take effect at the next reboot."
        ))

        fun onOff(value: Boolean) = if (value) "On" else "Off"
        fun addDescription(text: String) {
            card.addView(TextView(requireContext()).apply {
                this.text = text
                textSize = 13f
                setTextColor(p.textMuted)
                setLineSpacing(dpf(3f), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14) }
            })
        }

        var stockDisabled = com.swonal.kiosk.util.StockTonalControl.isStockTonalDisabled(
            requireContext(),
            app.prefs.stockTonalDisabled
        )
        var stockBusy = false
        fun stockLabel(disabled: Boolean) = if (disabled) "Disabled" else "Enabled"
        val (stockRow, stockValueTv) = makeLargeToggleRow(
            "Disable Stock Tonal (System)",
            stockLabel(stockDisabled)
        )
        stockRow.setOnClickListener {
            if (stockBusy) return@setOnClickListener
            if (repo.uiStateFlow.value.authRequired) {
                Toast.makeText(requireContext(), "Unlock Swonal before changing Stock Tonal state", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(requireContext(), "Disengage weight before changing Stock Tonal state", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val nextDisabled = !stockDisabled
            stockBusy = true
            stockValueTv.text = if (nextDisabled) "Disabling..." else "Enabling..."
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val result = com.swonal.kiosk.util.StockTonalControl.applyDisabled(nextDisabled)
                    if (!isAdded) return@launch
                    if (result.exitCode == 0) {
                        stockDisabled = nextDisabled
                        app.prefs.stockTonalDisabled = nextDisabled
                        stockValueTv.text = stockLabel(nextDisabled)
                        Toast.makeText(
                            requireContext(),
                            if (nextDisabled) {
                                "Stock Tonal disabled system-wide (persists across reboots)"
                            } else {
                                "Stock Tonal re-enabled"
                            },
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        stockValueTv.text = stockLabel(stockDisabled)
                        val detail = result.stderr.ifBlank { result.stdout }.trim().take(120)
                        Toast.makeText(
                            requireContext(),
                            if (detail.isNotEmpty()) "Root command failed: $detail" else "Root command failed — grant Superuser access first",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } finally {
                    stockBusy = false
                }
            }
        }
        card.addView(stockRow)
        addDescription(
            "Immediately runs `pm disable` / `pm enable` as root on Stock Tonal (machineclient2, launcher, and mcb.service). " +
                "Persists across reboots and hides the Stock Tonal UI shortcut while disabled."
        )

        var takeOver = app.prefs.takeOverMotorOnBoot
        val (motorRow, motorValueTv) = makeLargeToggleRow("Take over motor on boot", onOff(takeOver))
        motorRow.setOnClickListener {
            takeOver = !takeOver
            app.prefs.takeOverMotorOnBoot = takeOver
            motorValueTv.text = onOff(takeOver)
        }
        card.addView(motorRow)
        addDescription(
            "On: if the Swonal daemon is installed, disable the stock motor service (com.riptlabs.mcb.service) " +
                "and stock Tonal app, and make /dev/ttyACM0 root-only so the daemon drives the motor without background " +
                "stock-app crash popups. Without the daemon, stock Tonal is left alone. " +
                "Off: re-enable the stock motor service and stock Tonal app, and leave /dev/ttyACM0 as it is, giving " +
                "the motor back to stock Tonal. " +
                "The daemon's own boot scripts also claim the motor while the daemon is installed."
        )

        var keepAdb = app.prefs.keepWifiAdbOnBoot
        val (adbRow, adbValueTv) = makeLargeToggleRow("Keep Wi-Fi ADB enabled on boot", onOff(keepAdb))
        adbRow.setOnClickListener {
            keepAdb = !keepAdb
            app.prefs.keepWifiAdbOnBoot = keepAdb
            adbValueTv.text = onOff(keepAdb)
        }
        card.addView(adbRow)
        addDescription(
            "On: turn on ADB over Wi-Fi (port 5555) at every boot for cable-free recovery and updates. " +
                "Off: the kiosk stops re-enabling ADB at boot but never turns it off (so you can't be locked out). " +
                "The port setting persists and the daemon's boot scripts also set it, so Wi-Fi ADB usually stays on. See SECURITY.md."
        )

        val outcome = app.prefs.lastBootMotorOutcome
        val lastBoot = when (outcome) {
            null -> "Not recorded (boot hook still running, or no reboot since install)"
            com.swonal.kiosk.receiver.MotorBootOutcome.TAKEN_OVER -> "Motor handed to the Swonal daemon"
            else -> com.swonal.kiosk.receiver.BootPlanner.notice(outcome, app.prefs.lastBootDaemonPresence)?.title
                ?: outcome.wireValue
        }
        card.addView(TextView(requireContext()).apply {
            text = "Last boot: $lastBoot"
            textSize = 13f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        card.addView(makeDivider())
        card.addView(makeSectionLabel("Superuser (Magisk) Access"))
        val d = resources.displayMetrics.density
        val rootStatusTv = TextView(requireContext()).apply {
            text = "Superuser (Magisk): Checking..."
            textSize = 13f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textMuted)
            background = p.elevatedPillDrawable(d, 12f, interactive = false)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(rootStatusTv)

        fun renderRootStatus(status: com.swonal.kiosk.util.RootShell.RootAccessStatus) {
            rootStatusTv.text = "Superuser (Magisk): ${status.summaryLabel}"
            rootStatusTv.setTextColor(
                if (status.isGranted) p.accentInk else p.criticalText
            )
        }

        val rootBtnRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        lateinit var requestRootBtn: TextView
        requestRootBtn = makePillButton("Request / Test Superuser") {
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(
                    requireContext(),
                    "Disengage weight before requesting Superuser",
                    Toast.LENGTH_SHORT
                ).show()
                return@makePillButton
            }
            requestRootBtn.isEnabled = false
            requestRootBtn.text = "Requesting root..."
            rootStatusTv.text = "Superuser (Magisk): Requesting via su (approve prompt if shown)..."
            rootStatusTv.setTextColor(p.textMuted)
            viewLifecycleOwner.lifecycleScope.launch {
                val status = com.swonal.kiosk.util.RootShell.checkRootAccess(timeoutMs = 15_000L)
                if (!isAdded) return@launch
                requestRootBtn.isEnabled = true
                requestRootBtn.text = "Request / Test Superuser"
                renderRootStatus(status)
                val toastMsg = when (status.state) {
                    com.swonal.kiosk.util.RootShell.RootAccessState.GRANTED ->
                        "Superuser access granted (uid=0)"
                    com.swonal.kiosk.util.RootShell.RootAccessState.DENIED ->
                        "Superuser denied — open Magisk Manager → Superuser and enable Swonal Kiosk"
                    com.swonal.kiosk.util.RootShell.RootAccessState.TIMED_OUT ->
                        "Superuser request timed out — check Magisk Manager"
                    com.swonal.kiosk.util.RootShell.RootAccessState.UNAVAILABLE ->
                        "su binary not found — is Magisk installed?"
                }
                Toast.makeText(requireContext(), toastMsg, Toast.LENGTH_LONG).show()
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1.2f).apply { marginEnd = dp(8) }
        }
        rootBtnRow.addView(requestRootBtn)

        rootBtnRow.addView(makePillButton("Open Magisk Manager") {
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(
                    requireContext(),
                    "Disengage weight before opening Magisk Manager",
                    Toast.LENGTH_SHORT
                ).show()
                return@makePillButton
            }
            val launchIntent = requireContext().packageManager.getLaunchIntentForPackage("com.topjohnwu.magisk")
            if (launchIntent != null) {
                launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
            } else {
                Toast.makeText(requireContext(), "Magisk Manager is not installed", Toast.LENGTH_LONG).show()
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        })
        card.addView(rootBtnRow)
        addDescription(
            "Triggers a Magisk Superuser grant prompt if Swonal Kiosk has no saved policy yet. " +
                "If root was previously denied, Magisk won't re-prompt automatically — tap Open Magisk Manager → Superuser and toggle Swonal Kiosk on."
        )

        if (repo.isWeightCurrentlyEngaged()) {
            rootStatusTv.text = "Superuser (Magisk): Not checked while weight is engaged"
            rootStatusTv.setTextColor(p.textMuted)
        } else {
            viewLifecycleOwner.lifecycleScope.launch {
                val status = com.swonal.kiosk.util.RootShell.checkRootAccess(timeoutMs = 3_000L)
                if (!isAdded) return@launch
                renderRootStatus(status)
            }
        }
        bodyContainer.addView(card)
    }

    private fun renderEmbeddedHardwareDiagnosticsCard() {
        val p = palette
        val d = resources.displayMetrics.density
        val ui = repo.uiStateFlow.value
        val card = createSurfaceCard()
        card.addView(makeCardHeading(
            "Hardware Diagnostics & Motor Bridge",
            "Live Tonal CDC telemetry, strain-gauge zeroing, and Stock/Custom mode switching"
        ))

        val diagTv = TextView(requireContext()).apply {
            textSize = 13.5f
            typeface = SwonalFonts.monoBold(requireContext())
            fontFeatureSettings = "tnum"
            setTextColor(p.textPrimary)
            setLineSpacing(dpf(4f), 1f)
            background = p.elevatedPillDrawable(d, 16f, interactive = false)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        liveDiagStatusTv = diagTv
        updateLiveDiagCard(ui)
        card.addView(diagTv)

        val row1 = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        row1.addView(makePillButton("Emergency Weight OFF") {
            repo.disableWeight()
            Toast.makeText(requireContext(), "Weight OFF sent", Toast.LENGTH_SHORT).show()
        }.apply {
            textSize = 14f
            setTextColor(p.criticalText)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }
        })
        row1.addView(makePillButton("Reset Reps") {
            repo.resetReps()
            Toast.makeText(requireContext(), "Rep counter reset", Toast.LENGTH_SHORT).show()
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }
        })
        row1.addView(makePillButton("Zero Calibration") {
            repo.zeroCalibration()
            Toast.makeText(requireContext(), "Zero-offset calibration sent to tonal-daemon", Toast.LENGTH_SHORT).show()
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        })
        card.addView(row1)

        val row2 = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        row2.addView(makePillButton("Switch to Stock Tonal UI (shows floating Return to Swonal button)") {
            viewLifecycleOwner.lifecycleScope.launch {
                if (repo.stockHandoffBlockedByBoot()) return@launch
                val safe = repo.disableWeightAndAwait()
                if (!safe) {
                    Toast.makeText(requireContext(), "Disengage weight before switching to Stock mode", Toast.LENGTH_LONG).show()
                } else {
                    com.swonal.kiosk.service.StockOverlayService.start(requireContext())
                    repo.switchToStockMode()
                    Toast.makeText(requireContext(), "Launching Stock Tonal with Return-to-Swonal pill...", Toast.LENGTH_SHORT).show()
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        })
        card.addView(row2)
        bodyContainer.addView(card)
    }

    private fun renderEmbeddedCloudSyncCard() {
        val p = palette
        val d = resources.displayMetrics.density
        val ui = repo.uiStateFlow.value
        var selectedMode = ui.syncMode

        val card = createSurfaceCard()
        card.addView(makeCardHeading(
            "Cloud & Home Server Sync",
            "Run 100% Standalone offline, or pair an optional Home/Cloud server for 24/7 MCP & always-on web history"
        ))

        val statusTv = TextView(requireContext()).apply {
            textSize = 13.5f
            typeface = SwonalFonts.monoBold(requireContext())
            fontFeatureSettings = "tnum"
            setTextColor(p.textPrimary)
            setLineSpacing(dpf(4f), 1f)
            background = p.elevatedPillDrawable(d, 16f, interactive = false)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        liveSyncStatusTv = statusTv
        updateLiveSyncCard(ui)
        card.addView(statusTv)

        val modeRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        lateinit var btnStandalone: TextView
        lateinit var btnServerSync: TextView
        lateinit var syncFieldsBox: LinearLayout

        fun refreshModeButtons() {
            val stand = selectedMode == SyncMode.STANDALONE
            btnStandalone.background = if (stand) p.accentPillDrawable(d, 12f) else p.elevatedPillDrawable(d, 12f)
            btnStandalone.setTextColor(if (stand) p.accentTextColor else p.textPrimary)
            btnServerSync.background = if (!stand) p.accentPillDrawable(d, 12f) else p.elevatedPillDrawable(d, 12f)
            btnServerSync.setTextColor(if (!stand) p.accentTextColor else p.textPrimary)
            syncFieldsBox.visibility = if (stand) View.GONE else View.VISIBLE
        }

        btnStandalone = makePillButton("Standalone (Offline-First)", active = selectedMode == SyncMode.STANDALONE) {
            selectedMode = SyncMode.STANDALONE
            refreshModeButtons()
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(10) }
        }
        btnServerSync = makePillButton("Home / Cloud Sync", active = selectedMode == SyncMode.SERVER_SYNC) {
            selectedMode = SyncMode.SERVER_SYNC
            refreshModeButtons()
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        modeRow.addView(btnStandalone)
        modeRow.addView(btnServerSync)
        card.addView(modeRow)

        syncFieldsBox = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (selectedMode == SyncMode.SERVER_SYNC) View.VISIBLE else View.GONE
        }
        val serverUrlInput = makeInput("Sync Server URL (e.g. http://192.168.0.21:3000)", ui.syncServerUrl).apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(10)
            }
        }
        val hasSavedToken = !app.prefs.apiToken.isNullOrBlank()
        val tokenInput = makeInput(
            if (hasSavedToken) "API Bearer Token saved (leave blank to keep)" else "Optional API Bearer Token",
            "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        ).apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply {
                bottomMargin = dp(12)
            }
        }
        syncFieldsBox.addView(serverUrlInput)
        syncFieldsBox.addView(tokenInput)

        fun normalizeSyncUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }

        fun ensureSyncModeSavedBeforeAction(): Boolean {
            val syncUrl = normalizeSyncUrl(serverUrlInput.text.toString())
            if (syncUrl.isEmpty()) {
                Toast.makeText(requireContext(), "Enter a Home/Cloud Server URL first (e.g. http://192.168.0.21:3000)", Toast.LENGTH_SHORT).show()
                return false
            }
            serverUrlInput.setText(syncUrl)
            selectedMode = SyncMode.SERVER_SYNC
            repo.updateSyncConfiguration(
                newSyncMode = SyncMode.SERVER_SYNC,
                newSyncServerUrl = syncUrl,
                newLocalDaemonUrl = SwonalPreferences.normalizeLoopbackDaemonUrl(ui.localDaemonUrl),
                newApiToken = tokenInput.text.toString().trim().ifEmpty { null }
            )
            return true
        }

        val syncActionRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        syncActionRow.addView(makePillButton("Sync Now") {
            if (!ensureSyncModeSavedBeforeAction()) return@makePillButton
            viewLifecycleOwner.lifecycleScope.launch {
                val res = repo.triggerSyncNow()
                if (!isAdded) return@launch
                res.onSuccess {
                    Toast.makeText(requireContext(), "Synced cleanly with Home Server", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(requireContext(), err.message ?: "Sync failed (saved offline)", Toast.LENGTH_LONG).show()
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(10) }
        })
        syncActionRow.addView(makePillButton("Pull / Restore from Server") {
            if (!ensureSyncModeSavedBeforeAction()) return@makePillButton
            viewLifecycleOwner.lifecycleScope.launch {
                val res = repo.restoreFromSyncServer()
                if (!isAdded) return@launch
                res.onSuccess {
                    Toast.makeText(requireContext(), "Restored routines & history from server", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(requireContext(), err.message ?: "Restore failed", Toast.LENGTH_LONG).show()
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1.3f)
        })
        syncFieldsBox.addView(syncActionRow)
        card.addView(syncFieldsBox)

        val saveRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        saveRow.addView(makeAccentButton("Save Mode & Reconnect") {
            val normalizedDaemon = SwonalPreferences.normalizeLoopbackDaemonUrl(ui.localDaemonUrl)
            val syncUrl = normalizeSyncUrl(serverUrlInput.text.toString())
            if (selectedMode == SyncMode.SERVER_SYNC && syncUrl.isEmpty()) {
                Toast.makeText(requireContext(), "Enter a Home/Cloud Server URL or choose Standalone", Toast.LENGTH_SHORT).show()
                return@makeAccentButton
            }
            if (syncUrl.isNotEmpty()) serverUrlInput.setText(syncUrl)
            repo.updateSyncConfiguration(
                newSyncMode = selectedMode,
                newSyncServerUrl = if (selectedMode == SyncMode.SERVER_SYNC) syncUrl else "",
                newLocalDaemonUrl = normalizedDaemon,
                newApiToken = tokenInput.text.toString().trim().ifEmpty { null }
            )
            Toast.makeText(requireContext(), "Sync configuration saved", Toast.LENGTH_SHORT).show()
        }.apply {
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f)
        })
        if (hasSavedToken) {
            saveRow.addView(makePillButton("Clear Token") {
                repo.updateSyncConfiguration(
                    newSyncMode = selectedMode,
                    newSyncServerUrl = serverUrlInput.text.toString().trim(),
                    newLocalDaemonUrl = SwonalPreferences.normalizeLoopbackDaemonUrl(ui.localDaemonUrl),
                    clearToken = true
                )
                Toast.makeText(requireContext(), "Cleared saved token", Toast.LENGTH_SHORT).show()
                renderBody()
            }.apply {
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(50)).apply {
                    marginStart = dp(10)
                }
            })
        }
        card.addView(saveRow)
        bodyContainer.addView(card)
    }

    private fun renderEmbeddedExerciseCatalogCard() {
        val p = palette
        val d = resources.displayMetrics.density
        val card = createSurfaceCard()
        card.addView(makeCardHeading(
            "Exercise Catalog & Form Media (${repo.uiStateFlow.value.exercises.size})",
            "Tap any exercise to edit its Form Demo Video/Image URL, or create a custom exercise"
        ))

        // Collapsible + Add Custom Exercise form
        val addFormBox = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = p.elevatedPillDrawable(d, 16f, interactive = false)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val toggleAddBtn = makePillButton("+ Add Custom Exercise") {
            addFormBox.visibility = if (addFormBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                bottomMargin = dp(12)
            }
        }
        card.addView(toggleAddBtn)

        val newNameIn = makeInput("Exercise Name (e.g. Cable Face Pull)").apply {
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                bottomMargin = dp(8)
            }
        }
        val newMuscleIn = makeInput("Muscle Group (Chest, Back, Shoulders, Legs, Arms, Core)", "Back").apply {
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) }
        }
        val newAccIn = makeInput("Accessory (HANDLES, BAR, ROPE, ANKLE_STRAPS)", "ROPE").apply {
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
        }
        val metaRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
            addView(newMuscleIn)
            addView(newAccIn)
        }
        val newMediaIn = makeInput("Form Media URL (/media/foo.svg or https://.../demo.mp4)", "").apply {
            textSize = 14.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                bottomMargin = dp(10)
            }
        }
        addFormBox.addView(newNameIn)
        addFormBox.addView(metaRow)
        addFormBox.addView(newMediaIn)

        val filterRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        val listBox = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun renderCatalog() {
            val all = repo.uiStateFlow.value.exercises
            val muscles = listOf("All") + all.map { it.muscleGroup }.distinct().sorted()
            filterRow.removeAllViews()
            muscles.take(8).forEachIndexed { idx, m ->
                val active = m == selectedMuscle
                filterRow.addView(makePillButton(m, active = active) {
                    selectedMuscle = m
                    renderCatalog()
                }.apply {
                    textSize = 12.5f
                    background = if (active) p.accentPillDrawable(d, 10f) else p.elevatedPillDrawable(d, 10f)
                    setTextColor(if (active) p.accentTextColor else p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                        if (idx < muscles.take(8).lastIndex) marginEnd = dp(6)
                    }
                })
            }

            val q = exerciseSearchQuery.trim().lowercase()
            val filtered = all.filter { ex ->
                (selectedMuscle == "All" || ex.muscleGroup == selectedMuscle) &&
                    (q.isEmpty() || ex.name.lowercase().contains(q) || ex.muscleGroup.lowercase().contains(q) || ex.accessory.lowercase().contains(q))
            }
            listBox.removeAllViews()
            filtered.forEach { ex ->
                val isExpanded = expandedExerciseId == ex.id
                val rowCard = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    background = if (isExpanded) p.accentMutedDrawable(d, 14f, 1.5f) else p.elevatedPillDrawable(d, 14f)
                    setPadding(dp(18), dp(14), dp(18), dp(14))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }

                val topRow = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        expandedExerciseId = if (isExpanded) null else ex.id
                        renderCatalog()
                    }
                }
                val mediaSummary = ex.mediaUrl?.takeIf { it.isNotBlank() }?.let { "Media: $it" } ?: "No form media — tap to configure"
                topRow.addView(LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(TextView(requireContext()).apply {
                        text = ex.name
                        textSize = 15.5f
                        typeface = SwonalFonts.interExtraBold(requireContext())
                        setTextColor(p.textPrimary)
                    })
                    addView(TextView(requireContext()).apply {
                        text = "${ex.muscleGroup}  •  ${ex.accessory}${if (ex.unilateral) "  •  Unilateral" else ""}"
                        textSize = 13f
                        setTextColor(p.textMuted)
                    })
                    addView(TextView(requireContext()).apply {
                        text = mediaSummary
                        textSize = 12f
                        typeface = SwonalFonts.monoBold(requireContext())
                        setTextColor(if (ex.mediaUrl.isNullOrBlank()) p.textMuted else p.accentInk)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(2) }
                    })
                })
                topRow.addView(TextView(requireContext()).apply {
                    text = ArmPositionSets.targetCoords(ex, sep = "  ")
                    textSize = 14f
                    typeface = SwonalFonts.monoBold(requireContext())
                    setTextColor(p.accentInk)
                    background = p.accentMutedDrawable(d, 10f, 1f, interactive = false)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                })
                rowCard.addView(topRow)

                if (isExpanded) {
                    rowCard.addView(makeDivider())
                    rowCard.addView(makeSectionLabel("Form Demo Media URL (/media/... or https://...)"))
                    val mediaInput = makeInput("/media/chest-press.svg or https://.../demo.mp4", ex.mediaUrl.orEmpty()).apply {
                        textSize = 14.5f
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                            bottomMargin = dp(10)
                        }
                    }
                    rowCard.addView(mediaInput)

                    val btnRow = LinearLayout(requireContext()).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    }
                    btnRow.addView(makeAccentButton("Save Media URL") {
                        val nextUrl = mediaInput.text.toString().trim().ifEmpty { null }
                        viewLifecycleOwner.lifecycleScope.launch {
                            runCatching {
                                repo.localEngine.updateExercise(
                                    exerciseId = ex.id,
                                    mediaUrl = nextUrl,
                                    updateMediaUrl = true
                                )
                            }.onSuccess {
                                repo.refreshAppState()
                                repo.notifyDirtySync()
                                Toast.makeText(requireContext(), "Updated media for ${ex.name}", Toast.LENGTH_SHORT).show()
                                expandedExerciseId = null
                                renderCatalog()
                            }.onFailure { err ->
                                Toast.makeText(requireContext(), err.message ?: "Invalid media URL", Toast.LENGTH_LONG).show()
                            }
                        }
                    }.apply {
                        textSize = 14f
                        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) }
                    })
                    btnRow.addView(makePillButton("Clear Media") {
                        viewLifecycleOwner.lifecycleScope.launch {
                            runCatching {
                                repo.localEngine.updateExercise(
                                    exerciseId = ex.id,
                                    mediaUrl = null,
                                    updateMediaUrl = true
                                )
                            }.onSuccess {
                                repo.refreshAppState()
                                repo.notifyDirtySync()
                                Toast.makeText(requireContext(), "Cleared media for ${ex.name}", Toast.LENGTH_SHORT).show()
                                expandedExerciseId = null
                                renderCatalog()
                            }
                        }
                    }.apply {
                        textSize = 14f
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44))
                    })
                    rowCard.addView(btnRow)
                }

                listBox.addView(rowCard)
            }
        }

        addFormBox.addView(makeAccentButton("Create Exercise") {
            val name = newNameIn.text.toString().trim()
            val muscle = newMuscleIn.text.toString().trim().ifEmpty { "Full Body" }
            val acc = AccessoryCatalog.normalizeOrNull(newAccIn.text.toString())
                ?.takeIf { it in AccessoryCatalog.ATTACHMENT_BUTTONS } ?: "HANDLES"
            val media = newMediaIn.text.toString().trim().ifEmpty { null }
            if (name.isEmpty()) {
                Toast.makeText(requireContext(), "Enter an exercise name", Toast.LENGTH_SHORT).show()
                return@makeAccentButton
            }
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    repo.localEngine.createExercise(
                        name = name,
                        muscleGroup = muscle,
                        accessory = acc,
                        mediaUrl = media
                    )
                }.onSuccess {
                    repo.refreshAppState()
                    repo.notifyDirtySync()
                    newNameIn.setText("")
                    newMediaIn.setText("")
                    addFormBox.visibility = View.GONE
                    Toast.makeText(requireContext(), "Created exercise $name", Toast.LENGTH_SHORT).show()
                    renderCatalog()
                }.onFailure { err ->
                    Toast.makeText(requireContext(), err.message ?: "Could not create exercise", Toast.LENGTH_LONG).show()
                }
            }
        }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46))
        })
        card.addView(addFormBox)

        val searchInput = makeInput("Search exercises by name, muscle, or accessory...", exerciseSearchQuery).apply {
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(10)
            }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    exerciseSearchQuery = s?.toString().orEmpty()
                    renderCatalog()
                }
            })
        }
        card.addView(searchInput)

        card.addView(filterRow)
        card.addView(listBox)
        renderCatalog()
        bodyContainer.addView(card)
    }

    private fun renderEmbeddedBugReportCard() {
        val p = palette
        val ui = repo.uiStateFlow.value
        val prefs = app.prefs
        val builtInWebhook = BuildConfig.BUG_REPORT_WEBHOOK_URL.trim()
        val resolvedWebhook = BugReportSender.resolveWebhookUrl(prefs)

        val card = createSurfaceCard()
        card.addView(makeCardHeading(
            "Send PII-Scrubbed Bug Report",
            "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · v${BuildConfig.VERSION_NAME}"
        ))

        val noteInput = makeInput("Describe what happened (e.g. button didn't respond, weight mode reset)...", "").apply {
            textSize = 15f
            isSingleLine = false
            minLines = 3
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(noteInput)

        val includeLogsCheck = CheckBox(requireContext()).apply {
            text = "Attach anonymized diagnostic logs (app logcat, daemon log, root & boot status — IPs, tokens, emails & profile names stripped)"
            isChecked = true
            textSize = 14f
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(includeLogsCheck)

        var webhookInput: EditText? = null
        if (builtInWebhook.isEmpty() || !prefs.bugReportWebhookUrl.isNullOrBlank()) {
            webhookInput = makeInput(
                "Discord Webhook URL (https://discord.com/api/webhooks/...)",
                prefs.bugReportWebhookUrl.orEmpty()
            ).apply {
                textSize = 14.5f
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(50)
                ).apply { bottomMargin = dp(12) }
            }
            card.addView(webhookInput)
        }

        val statusText = TextView(requireContext()).apply {
            textSize = 13.5f
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        card.addView(statusText)

        lateinit var sendBtn: TextView
        sendBtn = makeAccentButton("Send Bug Report to Discord") {
            val enteredWebhook = webhookInput?.text?.toString()?.trim().orEmpty()
            if (webhookInput != null && enteredWebhook.isNotEmpty()) {
                prefs.bugReportWebhookUrl = enteredWebhook
            }
            val targetWebhook = enteredWebhook.ifEmpty { resolvedWebhook }
            if (targetWebhook.isEmpty()) {
                statusText.visibility = View.VISIBLE
                statusText.setTextColor(p.criticalText)
                statusText.text = "No Discord webhook configured. Paste a Discord webhook URL above."
                return@makeAccentButton
            }

            sendBtn.isEnabled = false
            sendBtn.text = "Sanitizing & Sending..."
            statusText.visibility = View.VISIBLE
            statusText.setTextColor(p.textMuted)
            statusText.text = "Collecting & scrubbing diagnostic logs..."

            val t = repo.telemetryFlow.value
            val latestUi = repo.uiStateFlow.value
            val ctx = BugReportContext(
                userNote = noteInput.text.toString(),
                includeLogs = includeLogsCheck.isChecked,
                syncModeLabel = latestUi.syncMode.label,
                daemonConnected = latestUi.daemonConnected,
                daemonState = "${t.mode}/${t.profileMode}, weightOn=${t.weightEnabled}",
                pendingSyncCount = latestUi.pendingSyncCount,
                redactNames = latestUi.users.map { it.name },
                localDaemonUrl = latestUi.localDaemonUrl,
                localDaemonConnected = repo.localDaemon.connected.value,
                lastBootMotorOutcome = prefs.lastBootMotorOutcome?.wireValue,
                lastBootDaemonPresence = prefs.lastBootDaemonPresence?.wireValue,
                takeOverMotorOnBoot = prefs.takeOverMotorOnBoot
            )

            viewLifecycleOwner.lifecycleScope.launch {
                val res = BugReportSender.sendReport(targetWebhook, ctx, app.tlsConfig)
                if (!isAdded) return@launch
                sendBtn.isEnabled = true
                sendBtn.text = "Send Bug Report to Discord"
                res.onSuccess {
                    noteInput.setText("")
                    statusText.setTextColor(p.accentInk)
                    statusText.text = "Bug report sent to Discord (v${BuildConfig.VERSION_NAME})!"
                    Toast.makeText(requireContext(), "Bug report sent to Discord", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    statusText.setTextColor(p.criticalText)
                    statusText.text = err.message ?: "Failed to send bug report"
                }
            }
        }.apply {
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
        }
        card.addView(sendBtn)
        bodyContainer.addView(card)
    }

    private fun renderSafetyDisclaimerCard() {
        val p = palette
        val card = createSurfaceCard()
        val acceptedVersion = app.prefs.safetyDisclaimerAcceptedVersion
        val statusLabel = if (app.prefs.hasAcceptedSafetyDisclaimer) {
            "Acknowledged (v$acceptedVersion) · Provided \"AS IS\" under the MIT License"
        } else {
            "Not yet acknowledged · Provided \"AS IS\" under the MIT License"
        }
        card.addView(makeCardHeading(
            "Safety & Liability Notice",
            "Review Swonal's motorized resistance safety warning, hardware risk notice, and non-affiliation disclaimer"
        ))
        card.addView(TextView(requireContext()).apply {
            text = statusLabel
            textSize = 13f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })
        card.addView(makePillButton("View Safety & Liability Notice") {
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(
                    requireContext(),
                    "Disengage weight before viewing the Safety Notice",
                    Toast.LENGTH_SHORT
                ).show()
                return@makePillButton
            }
            val fm = parentFragmentManager
            if (!fm.isStateSaved && fm.findFragmentByTag("safety_disclaimer") == null) {
                SafetyDisclaimerDialog.newInstance(requireAcceptance = false).show(fm, "safety_disclaimer")
            }
        }.apply {
            textSize = 14.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        })
        bodyContainer.addView(card)
    }

    companion object {
        private const val ARG_INITIAL_TAB = "initial_tab"

        fun newInstance(initialTab: Int = 0): AppSettingsDialog = AppSettingsDialog().apply {
            arguments = Bundle().apply { putInt(ARG_INITIAL_TAB, initialTab) }
        }
    }
}

/**
 * Keeps the Workout Screen card's Coach row (its dimming and note) in step with whether an AI
 * coach is set up while Settings stays open. [show] runs once with the first value, then only when
 * it changes.
 */
internal class CoachRowSync(private val show: (configured: Boolean) -> Unit) {
    private var shown: Boolean? = null

    fun sync(configured: Boolean) {
        if (configured == shown) return
        shown = configured
        show(configured)
    }
}
