package com.swonal.kiosk.ui.dialogs

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.heartrate.DEFAULT_MAX_HR_BPM
import com.swonal.kiosk.heartrate.HeartRateConnection
import com.swonal.kiosk.heartrate.HeartRateDevice
import com.swonal.kiosk.heartrate.HeartRateLiveSnapshot
import com.swonal.kiosk.heartrate.HeartRateStatus
import com.swonal.kiosk.heartrate.HeartRateZones
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.launch

/**
 * Wearable-first Heart Rate pairing, live BPM/zone monitor, and per-profile zone configuration dialog.
 *
 * Safety invariant: refuses to stay open while weight is engaged — observes both `repo.telemetryFlow`
 * and `repo.localDaemon.localTelemetry` (via `repo.isWeightCurrentlyEngaged()`) and auto-dismisses
 * immediately if resistance turns on so `WEIGHT OFF` is never obstructed.
 */
class HeartRateDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 520

    private var pendingAutoReconnect: Pair<String, String>? = null
    private var displayedUserId: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (!isAdded) return@registerForActivityResult
        val monitor = app.bleHeartRateMonitor
        if (monitor.missingPermissions().isEmpty()) {
            val target = pendingAutoReconnect
            pendingAutoReconnect = null
            monitor.scan(target?.first, target?.second, displayedUserId)
        } else {
            pendingAutoReconnect = null
            Toast.makeText(requireContext(), "Bluetooth scan permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val p = palette
        val d = resources.displayMetrics.density
        val monitor = app.bleHeartRateMonitor
        val userId = activeUserId()
        displayedUserId = userId

        val root = createCardRoot(20)
        root.addView(createDialogHeader("Heart Rate & Wearables"))

        if (repo.isWeightCurrentlyEngaged()) {
            root.post { if (isAdded) dismissAllowingStateLoss() }
            return root
        }

        val content = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }

        // --- Live BPM + Zone Hero Card ---
        val liveCard = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = p.elevatedPillDrawable(d, 14f, interactive = false)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val bpmText = TextView(requireContext()).apply {
            text = "— BPM"
            textSize = 26f
            typeface = SwonalFonts.monoExtraBold(requireContext())
            fontFeatureSettings = "tnum"
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val zoneBadge = TextView(requireContext()).apply {
            text = "NO SIGNAL"
            textSize = 12f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = 999f * d
                setColor(Color.parseColor("#64748B"))
            }
        }
        liveCard.addView(bpmText)
        liveCard.addView(zoneBadge)
        content.addView(liveCard)

        val statusText = TextView(requireContext()).apply {
            textSize = 13f
            typeface = SwonalFonts.interSemiBold(requireContext())
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        content.addView(statusText)

        // --- Wearable Quick-Start Tip ---
        val tipText = TextView(requireContext()).apply {
            text = "Pixel Watch: open Connected Fitness and turn on heart-rate sharing.\n" +
                "Apple Watch: start a BLE broadcaster (HeartCast / ECHO / BlueHeart) or push via POST /api/heart-rate."
            textSize = 11.5f
            typeface = SwonalFonts.interRegular(requireContext())
            setTextColor(p.textMuted)
            setLineSpacing(0f, 1.25f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        content.addView(tipText)

        // --- Primary BLE Action Row ---
        val actionRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val scanBtn = makeAccentButton("Scan Wearables") {
            startScanWithPermissions(null)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }
        }
        val disconnectBtn = makePillButton("Disconnect") {
            monitor.disconnect()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        actionRow.addView(scanBtn)
        actionRow.addView(disconnectBtn)
        content.addView(actionRow)

        // --- Remembered Wearable Quick Reconnect ---
        val savedSensor = userId?.let { repo.prefs.getHeartRateSensor(it) }
        val reconnectRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = if (savedSensor != null) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val reconnectBtn = makePillButton(
            if (savedSensor != null) "Reconnect ${savedSensor.second}" else "Reconnect"
        ) {
            val target = userId?.let { repo.prefs.getHeartRateSensor(it) } ?: return@makePillButton
            startScanWithPermissions(target)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        reconnectRow.addView(reconnectBtn)
        content.addView(reconnectRow)

        // --- Discovered Devices Container ---
        val devicesContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        content.addView(devicesContainer)

        // --- Training Zones Configuration ---
        val zonesSectionHeader = TextView(requireContext()).apply {
            text = "HEART RATE ZONES (5-ZONE MODEL)"
            textSize = 11f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(6)
            }
        }
        content.addView(zonesSectionHeader)

        val currentZones = repo.heartRateZonesForUser(userId)
        val currentMaxHr = userId?.let { repo.prefs.getHeartRateMaxHr(it) } ?: DEFAULT_MAX_HR_BPM

        val zoneSummaryText = TextView(requireContext()).apply {
            text = formatZoneSummary(currentZones)
            textSize = 12f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textMuted)
            setLineSpacing(0f, 1.25f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        content.addView(zoneSummaryText)

        val maxHrRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val maxHrLabel = TextView(requireContext()).apply {
            text = "Max HR (BPM)"
            textSize = 13f
            typeface = SwonalFonts.interSemiBold(requireContext())
            setTextColor(p.textPrimary)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val maxHrInput = EditText(requireContext()).apply {
            setText(currentMaxHr.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            textSize = 14f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textPrimary)
            setHintTextColor(p.textMuted)
            background = p.elevatedPillDrawable(d, 10f, interactive = false)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(48)).apply { marginEnd = dp(8) }
        }
        val saveMaxHrBtn = makePillButton("Apply") {
            val uid = displayedUserId ?: return@makePillButton
            val parsed = maxHrInput.text?.toString()?.trim()?.toIntOrNull()
            if (parsed == null || parsed !in 110..230) {
                Toast.makeText(requireContext(), "Enter Max HR between 110 and 230", Toast.LENGTH_SHORT).show()
                return@makePillButton
            }
            repo.prefs.setHeartRateMaxHr(uid, parsed)
            repo.prefs.setHeartRateZonesCsv(uid, null)
            val updated = repo.heartRateZonesForUser(uid)
            zoneSummaryText.text = formatZoneSummary(updated)
            Toast.makeText(requireContext(), "Updated zones for Max HR $parsed", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(48))
        }
        maxHrRow.addView(maxHrLabel)
        maxHrRow.addView(maxHrInput)
        maxHrRow.addView(saveMaxHrBtn)
        content.addView(maxHrRow)

        val scroll = MaxHeightScrollView(requireContext(), dp(480)).apply {
            addView(content)
        }
        root.addView(scroll)

        val closeBtn = makePillButton("Done") {
            dismissAllowingStateLoss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(12) }
        }
        root.addView(closeBtn)

        // Observe live HR, BLE state, and BOTH telemetry streams for safety auto-dismiss
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repo.telemetryFlow.collect {
                        if (repo.isWeightCurrentlyEngaged() && isAdded) dismissAllowingStateLoss()
                    }
                }
                launch {
                    repo.localDaemon.localTelemetry.collect {
                        if (repo.isWeightCurrentlyEngaged() && isAdded) dismissAllowingStateLoss()
                    }
                }
                launch {
                    repo.liveHeartRateFlow.collect { live ->
                        renderLiveCard(live, bpmText, zoneBadge, d)
                    }
                }
                launch {
                    monitor.status.collect { st ->
                        renderBleStatus(st, statusText, scanBtn, disconnectBtn, devicesContainer)
                    }
                }
            }
        }

        return root
    }

    override fun onDestroyView() {
        app.bleHeartRateMonitor.cancelScan()
        super.onDestroyView()
    }

    private fun activeUserId(): String? =
        repo.uiStateFlow.value.activeUser?.id ?: repo.localEngine.getSessionState().activeUserId

    private fun startScanWithPermissions(autoReconnect: Pair<String, String>?) {
        val monitor = app.bleHeartRateMonitor
        val missing = monitor.missingPermissions()
        if (missing.isNotEmpty()) {
            pendingAutoReconnect = autoReconnect
            permissionLauncher.launch(missing)
        } else {
            monitor.scan(autoReconnect?.first, autoReconnect?.second, displayedUserId)
        }
    }

    private fun renderLiveCard(
        live: HeartRateLiveSnapshot?,
        bpmText: TextView,
        zoneBadge: TextView,
        density: Float
    ) {
        if (live == null) {
            bpmText.text = "— BPM"
            zoneBadge.text = "NO SIGNAL"
            zoneBadge.setTextColor(Color.WHITE)
            (zoneBadge.background as? GradientDrawable)?.setColor(Color.parseColor("#64748B"))
        } else {
            val srcTag = if (live.source == "api") " · API" else ""
            bpmText.text = "♥ ${live.bpm} BPM$srcTag"
            zoneBadge.text = "Z${live.zone} · ${live.zoneName.uppercase()}"
            val badgeTextColor = if (live.zone == 3 || live.zone == 4) {
                Color.parseColor("#0F172A")
            } else {
                Color.WHITE
            }
            zoneBadge.setTextColor(badgeTextColor)
            (zoneBadge.background as? GradientDrawable)?.setColor(
                Color.parseColor(HeartRateZones.zoneColorHex(live.zone))
            )
        }
    }

    private fun renderBleStatus(
        st: HeartRateStatus,
        statusText: TextView,
        scanBtn: TextView,
        disconnectBtn: TextView,
        devicesContainer: LinearLayout
    ) {
        statusText.text = st.message
        scanBtn.text = when (st.connection) {
            HeartRateConnection.SCANNING -> "Scanning…"
            HeartRateConnection.CONNECTING -> "Connecting…"
            HeartRateConnection.BONDING -> "Pairing…"
            HeartRateConnection.STREAMING -> "Rescan"
            HeartRateConnection.IDLE -> "Scan Wearables"
        }
        val isBusyOrConnected = st.connection != HeartRateConnection.IDLE
        disconnectBtn.isEnabled = isBusyOrConnected
        disconnectBtn.alpha = if (isBusyOrConnected) 1f else 0.45f

        devicesContainer.removeAllViews()
        val p = palette
        val d = resources.displayMetrics.density
        st.devices.forEach { dev: HeartRateDevice ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = p.elevatedPillDrawable(d, 12f, interactive = true)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                minimumHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                setOnClickListener {
                    app.bleHeartRateMonitor.connect(dev, displayedUserId)
                }
            }
            val label = TextView(requireContext()).apply {
                text = "${dev.name}  (${dev.address.takeLast(5)})"
                textSize = 14f
                typeface = SwonalFonts.interSemiBold(requireContext())
                setTextColor(p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val connectCue = TextView(requireContext()).apply {
                text = "Connect"
                textSize = 12f
                typeface = SwonalFonts.interExtraBold(requireContext())
                setTextColor(p.accentInk)
            }
            row.addView(label)
            row.addView(connectCue)
            devicesContainer.addView(row)
        }
    }

    private fun formatZoneSummary(z: HeartRateZones): String {
        val b = z.lowerBounds
        return "Z1 <${b[0]}  •  Z2 ${b[0]}–${b[1] - 1}  •  Z3 ${b[1]}–${b[2] - 1}\n" +
            "Z4 ${b[2]}–${b[3] - 1}  •  Z5 ${b[3]}+ BPM"
    }

    companion object {
        const val TAG = "HeartRateDialog"
        fun newInstance(): HeartRateDialog = HeartRateDialog()
    }
}
