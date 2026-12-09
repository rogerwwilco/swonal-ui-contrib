package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.theme.SwonalFonts

/**
 * Shared exact-number keypad (draft display, range hint, quick presets, 3x4 keypad, submit CTA).
 * Subclasses: [WeightKeypadDialog] (target weight), [AutoCompleteTimerDialog] (timer seconds),
 * [DefaultRestDialog] (rest seconds) and [RoutineStepKeypadDialog] (a routine step's weight, sets or reps).
 */
abstract class NumericKeypadDialog : BaseSwonalDialog() {

    protected data class Preset(val label: String, val value: Double)

    override val maxDialogWidthDp: Int = 350

    private var draftText: String = ""
    private var keyPressed = false
    private lateinit var draftDisplay: TextView

    protected abstract val headerTitle: String
    protected abstract val unitLabel: String
    protected abstract val rangeHint: String
    protected abstract val submitLabel: String
    protected abstract val presets: List<Preset>
    protected open val presetColumns: Int = 3
    /** Height of a quick-preset button (and its row filler), in dp. */
    protected open val presetHeightDp: Int = 42
    /** Height of the Clear button next to the display (shown when [allowDecimal]), in dp. */
    protected open val clearHeightDp: Int = 34

    /** Allows one decimal digit (adds a "." key; Clear moves next to the display). */
    protected open val allowDecimal: Boolean = false
    protected open val maxDigits: Int = 5

    /** Called before the view is built; subclasses read repo state here. */
    protected open fun prepare() = Unit
    protected abstract fun initialDraft(): String

    /** Highlights the preset matching the current value. */
    protected open fun isPresetActive(preset: Preset): Boolean = false

    /** Whether [preset] can be picked; one that can't stays in the grid, greyed out and disabled. */
    protected open fun isPresetEnabled(preset: Preset): Boolean = true

    /** Optional content between the range hint and the quick presets (e.g. an AUTO choice). */
    protected open fun addAbovePresets(root: LinearLayout) = Unit

    /**
     * When true, the first digit (or ".") typed starts a new number instead of adding to the value the
     * keypad opened on; Clear and ⌫ edit that value as usual and count as the first key.
     */
    protected open val replaceDraftOnFirstKey: Boolean = false

    /** A preset was tapped or the draft submitted. Return true to close the dialog. */
    protected abstract fun onValueChosen(value: Double): Boolean

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        prepare()
        draftText = initialDraft()

        val p = palette
        val d = resources.displayMetrics.density
        val root = createCardRoot(20)
        root.addView(createDialogHeader(headerTitle))

        // Draft display box (+ inline Clear button when "." takes the bottom-left key)
        val displayBox = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = p.elevatedPillDrawable(d, 14f, p.borderTopHighlight, interactive = false)
            setPadding(dp(16), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        val centerNumWrap = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        draftDisplay = TextView(requireContext()).apply {
            text = draftText
            textSize = 36f
            typeface = SwonalFonts.monoExtraBold(requireContext())
            fontFeatureSettings = "tnum"
            setTextColor(p.textPrimary)
        }
        val unitView = TextView(requireContext()).apply {
            text = " $unitLabel"
            textSize = 15f
            typeface = SwonalFonts.interBold(requireContext())
            setTextColor(p.textMuted)
        }
        centerNumWrap.addView(draftDisplay)
        centerNumWrap.addView(unitView)
        displayBox.addView(centerNumWrap)

        if (allowDecimal) {
            displayBox.addView(makePillButton(KeypadDraft.CLEAR) { handleKey(KeypadDraft.CLEAR) }.apply {
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(clearHeightDp))
            })
        }
        root.addView(displayBox)

        // Valid range hint
        root.addView(TextView(requireContext()).apply {
            text = rangeHint
            textSize = 11f
            typeface = SwonalFonts.monoMedium(requireContext())
            gravity = Gravity.CENTER
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        })

        addAbovePresets(root)

        // Quick presets grid
        val cols = presetColumns.coerceAtLeast(1)
        presets.chunked(cols).forEach { rowPresets ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            rowPresets.forEachIndexed { colIdx, preset ->
                val isNumeric = preset.label.all { it.isDigit() || it == '.' }
                val btn = makePillButton(preset.label, active = isPresetActive(preset), mono = isNumeric) {
                    if (onValueChosen(preset.value)) dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, dp(presetHeightDp), 1f).apply {
                        if (colIdx < cols - 1) marginEnd = dp(8)
                    }
                    if (!isPresetEnabled(preset)) {
                        isEnabled = false
                        alpha = 0.35f
                    }
                }
                row.addView(btn)
            }
            // Keep a short last row's buttons the same width as the full rows above.
            repeat(cols - rowPresets.size) {
                row.addView(View(requireContext()).apply {
                    layoutParams = LinearLayout.LayoutParams(0, dp(presetHeightDp), 1f)
                })
            }
            root.addView(row)
        }

        // 3x4 Numeric Keypad
        val bottomRow = if (allowDecimal) {
            listOf(KeypadDraft.DOT, "0", KeypadDraft.BACKSPACE)
        } else {
            listOf(KeypadDraft.CLEAR, "0", KeypadDraft.BACKSPACE)
        }
        val keys = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            bottomRow
        )
        keys.forEach { keyRow ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            keyRow.forEachIndexed { idx, key ->
                val isMonoKey = key.length == 1 && (key[0].isDigit() || key == KeypadDraft.DOT)
                val btn = makePillButton(key, mono = isMonoKey) {
                    handleKey(key)
                }.apply {
                    textSize = if (key == KeypadDraft.CLEAR) 13f else 18f
                    layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                        if (idx < 2) marginEnd = dp(8)
                    }
                }
                row.addView(btn)
            }
            root.addView(row)
        }

        // Submit CTA
        root.addView(
            makeAccentButton(submitLabel) {
                val parsed = draftText.toDoubleOrNull()
                if (parsed != null && onValueChosen(parsed)) {
                    dismiss()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(48)
                ).apply { topMargin = dp(6) }
            }
        )

        return root
    }

    private fun handleKey(key: String) {
        draftText = KeypadDraft.next(
            draft = draftText,
            key = key,
            allowDecimal = allowDecimal,
            maxDigits = maxDigits,
            startNew = replaceDraftOnFirstKey && !keyPressed
        )
        keyPressed = true
        draftDisplay.text = draftText
    }
}
