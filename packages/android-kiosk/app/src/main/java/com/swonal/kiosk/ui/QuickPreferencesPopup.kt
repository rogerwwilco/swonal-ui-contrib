package com.swonal.kiosk.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.media.AudioManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlin.math.roundToInt

object KioskPopups {

    fun showQuickPreferences(
        context: Context,
        anchor: View,
        palette: SwonalPalette,
        developerMode: Boolean,
        stockTonalDisabled: Boolean = false,
        initialBrightnessPct: Int = com.swonal.kiosk.util.ScreenBrightnessControl.DEFAULT_PERCENT,
        onBrightnessChanged: (Int) -> Unit = {},
        onBrightnessCommitted: (Int) -> Unit = {},
        onOpenApplicationSettings: () -> Unit,
        onEditWorkoutLayout: () -> Unit,
        onLaunchStockTonal: () -> Unit,
        onOpenBugReport: () -> Unit,
        onOpenDeveloperTools: () -> Unit,
        onSleep: () -> Unit,
        onRestart: () -> Unit,
        onShutDown: () -> Unit
    ) {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        lateinit var popup: PopupWindow

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = palette.solidSurfaceDrawable(d, 16f, palette.borderTopHighlight)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            addView(TextView(context).apply {
                text = "SETTINGS"
                textSize = 10.5f
                letterSpacing = 0.08f
                typeface = SwonalFonts.interExtraBold(context)
                setTextColor(palette.textMuted)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(context).apply {
                text = "✕"
                textSize = 14f
                setTextColor(palette.textMuted)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnClickListener { popup.dismiss() }
            }.also { PressFeedback.attachSingle(it) })
        }
        root.addView(header)

        fun addIconRow(label: String, iconRes: Int, bottomMarginDp: Int = 6, onClick: () -> Unit) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = palette.elevatedPillDrawable(d, 10f)
                setPadding(dp(14), 0, dp(14), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(48)
                ).apply { bottomMargin = dp(bottomMarginDp) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    popup.dismiss()
                    onClick()
                }
                addView(android.widget.ImageView(context).apply {
                    setImageResource(iconRes)
                    setColorFilter(palette.accentInk)
                    layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                        marginEnd = dp(10)
                    }
                })
                addView(TextView(context).apply {
                    text = label
                    textSize = 12.5f
                    typeface = SwonalFonts.interBold(context)
                    setTextColor(palette.textPrimary)
                })
            }.also { PressFeedback.attachSingle(it) }
            root.addView(row)
        }

        addIconRow("Edit workout layout", com.swonal.kiosk.R.drawable.ic_settings) {
            onEditWorkoutLayout()
        }
        addIconRow("Application Settings", com.swonal.kiosk.R.drawable.ic_settings) {
            onOpenApplicationSettings()
        }
        if (!stockTonalDisabled) {
            addIconRow("Stock Tonal UI", com.swonal.kiosk.R.drawable.ic_apps) {
                onLaunchStockTonal()
            }
        }
        addIconRow(
            "Send Bug Report",
            com.swonal.kiosk.R.drawable.ic_alert_triangle,
            bottomMarginDp = if (developerMode) 6 else 8
        ) {
            onOpenBugReport()
        }
        if (developerMode) {
            addIconRow("Developer Tools", com.swonal.kiosk.R.drawable.ic_gauge, bottomMarginDp = 8) {
                onOpenDeveloperTools()
            }
        }

        // Compact Screen Brightness slider (5%..100%)
        val minPct = com.swonal.kiosk.util.ScreenBrightnessControl.MIN_PERCENT
        val maxPct = com.swonal.kiosk.util.ScreenBrightnessControl.MAX_PERCENT
        val startPct = com.swonal.kiosk.util.ScreenBrightnessControl.clampPercent(initialBrightnessPct)
        val brightnessBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = palette.elevatedPillDrawable(d, 10f)
            setPadding(dp(12), dp(8), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(2) }
        }
        val brightnessTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(TextView(context).apply {
                text = "Brightness"
                textSize = 11.5f
                typeface = SwonalFonts.interBold(context)
                setTextColor(palette.textMuted)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
        val brightnessVal = TextView(context).apply {
            text = "$startPct%"
            textSize = 11.5f
            typeface = SwonalFonts.monoBold(context)
            setTextColor(palette.accentInk)
        }
        brightnessTop.addView(brightnessVal)
        brightnessBox.addView(brightnessTop)
        brightnessBox.addView(SeekBar(context).apply {
            max = maxPct - minPct
            progress = (startPct - minPct).coerceIn(0, maxPct - minPct)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            )
            progressTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
            thumbTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val pct = com.swonal.kiosk.util.ScreenBrightnessControl.clampPercent(progress + minPct)
                    brightnessVal.text = "$pct%"
                    if (fromUser) onBrightnessChanged(pct)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val pct = com.swonal.kiosk.util.ScreenBrightnessControl.clampPercent((sb?.progress ?: 0) + minPct)
                    onBrightnessCommitted(pct)
                }
            })
        })
        root.addView(brightnessBox)

        addPowerSection(context, root, palette, d, { popup.dismiss() }, onSleep, onRestart, onShutDown)

        popup = PopupWindow(root, dp(264), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 16f * d
            isOutsideTouchable = true
            setTouchInterceptor { _, _ ->
                com.swonal.kiosk.util.IdleActivityTracker.noteActivity()
                false
            }
        }
        popup.showAsDropDown(anchor, -dp(194), dp(8))
    }

    private class PowerTile(
        val view: LinearLayout,
        val icon: ImageView,
        val label: TextView,
        val idleLabel: String,
        val idleIconTint: Int,
        val needsConfirm: Boolean
    )

    /**
     * POWER section at the bottom of Quick Preferences: Sleep · Restart · Shut Down.
     * Sleep is instant (a touch wakes it). Restart and Shut Down need a second tap within
     * [POWER_CONFIRM_WINDOW_MS] so a stray touch can never take the Tonal down.
     */
    private fun addPowerSection(
        context: Context,
        root: LinearLayout,
        palette: SwonalPalette,
        d: Float,
        dismiss: () -> Unit,
        onSleep: () -> Unit,
        onRestart: () -> Unit,
        onShutDown: () -> Unit
    ) {
        fun dp(v: Int) = (v * d).toInt()

        root.addView(View(context).apply {
            setBackgroundColor(palette.borderSubtle)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1).coerceAtLeast(1)
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(10)
            }
        })
        // Confirm hint sits on the POWER label row, so arming a tile never resizes the popup.
        val hint = TextView(context).apply {
            text = "Tap again to confirm"
            textSize = 10.5f
            typeface = SwonalFonts.interBold(context)
            setTextColor(palette.criticalText)
            visibility = View.INVISIBLE
        }
        root.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(TextView(context).apply {
                text = "POWER"
                textSize = 10.5f
                letterSpacing = 0.08f
                typeface = SwonalFonts.interExtraBold(context)
                setTextColor(palette.textMuted)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(hint)
        })

        val tilesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(62))
        }

        // Always shown (so arming a tile never resizes the popup); turns critical while Restart is armed.
        val retractWarning = TextView(context).apply {
            text = com.swonal.kiosk.util.DevicePower.RETRACT_WARNING
            textSize = 10.5f
            typeface = SwonalFonts.interBold(context)
            setTextColor(palette.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        var armed: PowerTile? = null
        var armGeneration = 0

        fun style(tile: PowerTile, confirming: Boolean) {
            if (confirming) {
                tile.view.background = GradientDrawable().apply {
                    setColor(palette.criticalBg)
                    cornerRadius = 10f * d
                    setStroke(dp(1).coerceAtLeast(1), palette.criticalBorder)
                }
                tile.label.text = "${tile.idleLabel}?"
                tile.label.setTextColor(palette.criticalText)
                tile.icon.setColorFilter(palette.criticalText)
            } else {
                tile.view.background = palette.elevatedPillDrawable(d, 10f)
                tile.label.text = tile.idleLabel
                tile.label.setTextColor(palette.textPrimary)
                tile.icon.setColorFilter(tile.idleIconTint)
            }
        }

        fun disarm() {
            armed?.let { style(it, false) }
            armed = null
            armGeneration++
            hint.visibility = View.INVISIBLE
            retractWarning.setTextColor(palette.textMuted)
        }

        fun addTile(
            label: String,
            iconRes: Int,
            iconTint: Int,
            needsConfirm: Boolean,
            isLast: Boolean,
            retracts: Boolean = false,
            onConfirmed: () -> Unit
        ) {
            val icon = ImageView(context).apply {
                setImageResource(iconRes)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { bottomMargin = dp(5) }
            }
            val labelView = TextView(context).apply {
                textSize = 11f
                typeface = SwonalFonts.interBold(context)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val view = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                contentDescription = label
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (!isLast) marginEnd = dp(6)
                }
                addView(icon)
                addView(labelView)
            }
            val tile = PowerTile(view, icon, labelView, label, iconTint, needsConfirm)
            style(tile, confirming = false)
            view.setOnClickListener {
                if (!tile.needsConfirm || armed === tile) {
                    disarm()
                    dismiss()
                    onConfirmed()
                    return@setOnClickListener
                }
                disarm()
                armed = tile
                style(tile, confirming = true)
                hint.visibility = View.VISIBLE
                if (retracts) retractWarning.setTextColor(palette.criticalText)
                val generation = armGeneration
                view.postDelayed({ if (armGeneration == generation) disarm() }, POWER_CONFIRM_WINDOW_MS)
            }
            PressFeedback.attachSingle(view)
            tilesRow.addView(view)
        }

        addTile("Sleep", com.swonal.kiosk.R.drawable.ic_moon, palette.accentInk, needsConfirm = false, isLast = false) {
            onSleep()
        }
        addTile("Restart", com.swonal.kiosk.R.drawable.ic_rotate_cw, palette.accentInk, needsConfirm = true, isLast = false, retracts = true) {
            onRestart()
        }
        addTile("Shut Down", com.swonal.kiosk.R.drawable.ic_power, palette.criticalText, needsConfirm = true, isLast = true) {
            onShutDown()
        }

        root.addView(tilesRow)
        root.addView(retractWarning)
    }

    private const val POWER_CONFIRM_WINDOW_MS = 4_000L

    fun showArmPositionGuide(
        context: Context,
        anchor: View,
        palette: SwonalPalette,
        telemetry: com.swonal.kiosk.model.TelemetryFrame? = null,
        exercise: com.swonal.kiosk.model.Exercise? = null,
        isMockMode: Boolean = false,
        onSyncMockArms: (() -> Unit)? = null,
        liveTelemetryProvider: (() -> com.swonal.kiosk.model.TelemetryFrame)? = null
    ) {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        lateinit var popup: PopupWindow

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = palette.solidSurfaceDrawable(d, 14f, palette.borderTopHighlight)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(TextView(context).apply {
                text = "ARM POSITION & SENSORS (LIVE)"
                textSize = 10.5f
                letterSpacing = 0.08f
                typeface = SwonalFonts.interExtraBold(context)
                setTextColor(palette.accentInk)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(context).apply {
                text = "✕"
                textSize = 13f
                setTextColor(palette.textMuted)
                setPadding(dp(6), dp(2), dp(4), dp(2))
                setOnClickListener { popup.dismiss() }
            }.also { PressFeedback.attachSingle(it) })
        }
        root.addView(header)

        if (isMockMode && onSyncMockArms != null) {
            root.addView(makePopupButton(context, "Simulate Aligned Arms (Mock)", palette, d) {
                onSyncMockArms()
                popup.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(36)
                ).apply { bottomMargin = dp(8) }
            })
        }

        listOf(
            "H (Height): Rail notch (1 bottom – 9 top)",
            "R (Rotation): Arm swing latch (2 – 6, 1 = stowed)",
            "A (Angle): Arm pivot (1 down – 5 up, 0 = folded)"
        ).forEach { line ->
            root.addView(TextView(context).apply {
                text = line
                textSize = 11.5f
                setTextColor(palette.textPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3); bottomMargin = dp(3) }
            })
        }

        popup = PopupWindow(root, dp(304), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 16f * d
            isOutsideTouchable = true
            setTouchInterceptor { _, _ ->
                com.swonal.kiosk.util.IdleActivityTracker.noteActivity()
                false
            }
        }
        popup.showAsDropDown(anchor, -dp(250), dp(6))
    }

    private fun makePopupButton(
        context: Context,
        label: String,
        palette: SwonalPalette,
        d: Float,
        mono: Boolean = false,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            typeface = if (mono) SwonalFonts.monoBold(context) else SwonalFonts.interBold(context)
            setTextColor(palette.textPrimary)
            background = palette.elevatedPillDrawable(d, 10f)
            setOnClickListener { onClick() }
        }.also { PressFeedback.attachSingle(it) }
    }

    private fun makeToggleRow(
        context: Context,
        title: String,
        value: String,
        palette: SwonalPalette,
        d: Float
    ): Pair<LinearLayout, TextView> {
        fun dp(v: Int) = (v * d).toInt()
        val valTv = TextView(context).apply {
            text = value
            textSize = 11.5f
            typeface = SwonalFonts.monoBold(context)
            setTextColor(palette.accentInk)
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = palette.elevatedPillDrawable(d, 10f)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            addView(TextView(context).apply {
                text = title
                textSize = 12f
                typeface = SwonalFonts.interBold(context)
                setTextColor(palette.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(valTv)
        }.also { PressFeedback.attachSingle(it) }
        return row to valTv
    }

    private fun createSliderTrack(trackColor: Int, fillColor: Int, heightPx: Float): LayerDrawable {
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
        val insetY = (heightPx * 0.9f).roundToInt().coerceAtLeast(4)
        return LayerDrawable(arrayOf(bg, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
            setLayerInset(0, 0, insetY, 0, insetY)
            setLayerInset(1, 0, insetY, 0, insetY)
        }
    }

    /**
     * Fast inline speaker selector anchored directly above the Music Dock's speaker pill.
     * Sorts the on-device Tonal `librespot` speaker first so it's always 1 tap away.
     */
    fun showSpeakerPicker(
        context: Context,
        anchor: View,
        ui: KioskUiState,
        palette: SwonalPalette,
        onSelectDevice: (String) -> Unit,
        onRefresh: () -> Unit,
        onOpenMusicLibrary: () -> Unit
    ) {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        lateinit var popup: PopupWindow
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = palette.solidSurfaceDrawable(d, 16f, palette.borderTopHighlight)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(TextView(context).apply {
                text = "ACTIVE SPEAKER"
                textSize = 10.5f
                letterSpacing = 0.08f
                typeface = SwonalFonts.interExtraBold(context)
                setTextColor(palette.textMuted)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(context).apply {
                text = "Refresh"
                textSize = 11f
                typeface = SwonalFonts.interBold(context)
                setTextColor(palette.accentInk)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                setOnClickListener {
                    onRefresh()
                    popup.dismiss()
                }
            }.also { PressFeedback.attachSingle(it) })
            addView(TextView(context).apply {
                text = "✕"
                textSize = 14f
                setTextColor(palette.textMuted)
                setPadding(dp(6), dp(2), dp(4), dp(2))
                setOnClickListener { popup.dismiss() }
            }.also { PressFeedback.attachSingle(it) })
        }
        root.addView(header)

        val localLibrespot = SwonalRepository.findLibrespotDevice(ui.musicDevices)
        val sortedDevices = ui.musicDevices.sortedWith(
            compareByDescending<com.swonal.kiosk.model.MusicDevice> { it.id == localLibrespot?.id }
                .thenByDescending { it.isActive || it.id == ui.musicState.activeDeviceId }
                .thenBy { it.name.lowercase() }
        )

        if (sortedDevices.isEmpty()) {
            root.addView(TextView(context).apply {
                text = "No Spotify Connect speakers discovered yet. Open Spotify or select Tonal Speakers."
                textSize = 11.5f
                setTextColor(palette.textMuted)
                setPadding(dp(4), dp(4), dp(4), dp(10))
            })
        } else {
            sortedDevices.forEach { dev ->
                val isLocal = dev.id == localLibrespot?.id
                val needsPairing = dev.id == "tonal-gym-librespot"
                val isActive = dev.isActive || dev.id == ui.musicState.activeDeviceId
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = if (isActive) {
                        palette.accentMutedDrawable(d, 10f, 1.6f)
                    } else {
                        palette.elevatedPillDrawable(d, 10f)
                    }
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        popup.dismiss()
                        if (needsPairing) {
                            val uid = ui.activeUser?.id.orEmpty()
                            val app = context.applicationContext as? com.swonal.kiosk.SwonalApp
                            val url = app?.repository?.buildSpeakerPairingUrl(uid)
                                ?: "${ui.serverUrl.trimEnd('/')}/api/spotify/speaker-auth/start?userId=$uid"
                            InAppWebLauncher.open(context, url, "Pair Tonal Speakers", palette)
                        } else {
                            onSelectDevice(dev.id)
                        }
                    }
                }.also { PressFeedback.attachSingle(it) }

                val info = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val cleanDevName = dev.name
                    .replace(Regex("\\(?librespot\\)?", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("\\s{2,}"), " ")
                    .trim()
                    .ifBlank { "Tonal Speakers" }
                info.addView(TextView(context).apply {
                    text = if (isLocal && !cleanDevName.contains("Tonal", ignoreCase = true)) {
                        "$cleanDevName (Tonal)"
                    } else {
                        cleanDevName
                    }
                    textSize = 12.5f
                    typeface = SwonalFonts.interBold(context)
                    setTextColor(if (isActive) palette.accentInk else palette.textPrimary)
                })
                info.addView(TextView(context).apply {
                    text = if (needsPairing) {
                        "Tap to Pair with Spotify →"
                    } else {
                        buildString {
                            append(dev.type)
                            if (isLocal) append(" • Default")
                        }
                    }
                    textSize = 10.5f
                    setTextColor(if (needsPairing) palette.accentInk else palette.textMuted)
                })
                row.addView(info)

                if (isActive) {
                    row.addView(TextView(context).apply {
                        text = "ACTIVE"
                        textSize = 9.5f
                        typeface = SwonalFonts.monoBold(context)
                        setTextColor(palette.accentTextColor)
                        background = palette.accentPillDrawable(d, 6f, interactive = false)
                        setPadding(dp(7), dp(3), dp(7), dp(3))
                    })
                }
                root.addView(row)
            }
        }

        root.addView(makePopupButton(context, "Browse Playlists & Library →", palette, d) {
            popup.dismiss()
            onOpenMusicLibrary()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                topMargin = dp(4)
            }
        })

        val widthPx = dp(310)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val measuredHeight = root.measuredHeight

        popup = PopupWindow(root, widthPx, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 18f * d
            isOutsideTouchable = true
            setTouchInterceptor { _, _ ->
                com.swonal.kiosk.util.IdleActivityTracker.noteActivity()
                false
            }
        }
        // Open directly above the speaker pill so it stays inside the viewport
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val popupY = (loc[1] - measuredHeight - dp(8)).coerceAtLeast(dp(16))
        val popupX = loc[0].coerceAtLeast(dp(16))
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, popupX, popupY)
    }
}
