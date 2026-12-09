package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.os.bundleOf
import com.swonal.kiosk.model.ElementAppearance
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayoutCodec
import com.swonal.kiosk.model.editElement
import com.swonal.kiosk.ui.MainActivity
import com.swonal.kiosk.ui.StockWorkoutElements

class StockLayoutDialog : BaseSwonalDialog() {
    override val isFullScreen = true
    private val host get() = requireActivity() as MainActivity
    private val profile get() = requireArguments().getString("profile").orEmpty()
    private val theme get() = requireArguments().getString("theme").orEmpty()
    private var choices = emptyMap<String, ElementAppearance>()
    private var section: String? = null
    private var selected: String? = null
    private var picking = false
    private lateinit var list: LinearLayout

    internal fun allowed(): Boolean {
        val ui = repo.uiStateFlow.value
        return ui.activeUser?.id == profile && ui.activeThemeMode == theme &&
            !ui.authRequired && !ui.authChecking && !repo.isWeightCurrentlyEngaged() && repo.workoutScreenMayChange() &&
            host.stockElements.hasReachableWeightDial()
    }

    override fun onStart() {
        super.onStart()
        host.layoutEditorStarted(this)
        observePermission.run()
    }

    private val observePermission = object : Runnable {
        override fun run() {
            if (!isAdded) return
            if (!allowed()) dismissAllowingStateLoss() else view?.postDelayed(this, 250L)
        }
    }

    override fun onStop() {
        view?.removeCallbacks(observePermission)
        host.layoutEditorStopped(this)
        super.onStop()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val current = repo.uiStateFlow.value.workoutLayout
        choices = savedInstanceState?.getString("draft")?.let { WorkoutLayoutCodec.decode(it).elements(theme) }
            ?: current.elements(theme)
        section = savedInstanceState?.getString("section")
        selected = savedInstanceState?.getString("selected")
        val root = createFullScreenRoot()
        root.addView(createFullScreenHeader("Edit workout layout", repo.uiStateFlow.value.activeUser?.name))
        val (scroll, body) = createFullScreenScrollBody()
        list = body
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(requireContext())
        fun action(label: String, click: () -> Unit) {
            actions.addView(makePillButton(label) { click() }.apply { minHeight = dp(48) },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        action("Reset theme elements") {
            if (allowed()) {
                choices = emptyMap()
                render()
            } else dismissAllowingStateLoss()
        }
        action("Save layout") {
            if (allowed()) {
                val updated = repo.uiStateFlow.value.workoutLayout.withElements(theme, choices)
                repo.setWorkoutLayout(profile, updated)
            }
            dismissAllowingStateLoss()
        }
        root.addView(actions)
        render()
        return root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val draft = com.swonal.kiosk.model.WorkoutLayout.DEFAULT.withElements(theme, choices)
        outState.putString("draft", WorkoutLayoutCodec.encode(draft))
        outState.putString("section", section)
        outState.putString("selected", selected)
    }

    private fun render() {
        list.removeAllViews()
        val entries = host.stockElements.entries.filter { it.key != "mainColumn" }
        fun group(entry: StockWorkoutElements.Entry) = entry.ancestors.firstOrNull { it != "mainColumn" } ?: entry.key
        list.addView(makePillButton(if (picking) "Browse all elements" else "Pick on workout screen") {
            picking = !picking
            renderKeepingFocus("picker")
        }.apply { tag = "picker"; minHeight = dp(48) })
        if (picking) {
            val preview = host.layoutPicker { key ->
                val entry = entries.firstOrNull { it.key == key } ?: return@layoutPicker
                selected = key
                section = group(entry)
                picking = false
                render()
                val target = list.findViewWithTag<View>("size:$key")
                    ?: list.findViewWithTag<View>("section:$section")
                target?.post {
                    target.requestFocus()
                    target.requestRectangleOnScreen(android.graphics.Rect(0, 0, target.width, target.height))
                }
            }
            list.addView(preview, LinearLayout.LayoutParams(-1, resources.displayMetrics.heightPixels * 2 / 3))
            return
        }
        list.addView(TextView(requireContext()).apply {
            text = "Sizes and minimized elements apply to this theme. Change profile-wide card visibility in Profiles → Workout Screen. 125% uses stock size when space is limited."
            setTextColor(palette.textPrimary)
            textSize = 14f
        })
        for ((key, members) in entries.groupBy(::group)) {
            val title = members.first().label
            list.addView(makePillButton(if (section == key) "▾  $title" else "▸  $title") {
                section = if (section == key) null else key
                renderKeepingFocus("section:$key")
            }.apply { tag = "section:$key"; minHeight = dp(48) })
            if (section != key) continue
            for (entry in members) addEntry(entry)
        }
    }

    private fun renderKeepingFocus(tag: String) {
        val previous = list.findViewWithTag<View>(tag)
        val keyboard = previous?.isFocused == true
        val accessibility = previous?.isAccessibilityFocused == true
        render()
        val target = list.findViewWithTag<View>(tag) ?: return
        if (keyboard) target.requestFocus()
        if (accessibility) {
            target.post { target.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
        }
    }

    private fun addEntry(entry: StockWorkoutElements.Entry) {
        val inherited = entry.ancestors.asReversed().firstNotNullOfOrNull { choices[it]?.percent } ?: 100
        val style = choices[entry.key] ?: ElementAppearance(inherited)
        val path = entry.ancestors + entry.key
        val cards = WorkoutCard.values().filter { c -> path.any { it in c.views } }
        val hiddenCard = cards.any { repo.uiStateFlow.value.workoutLayout.isHidden(it) }
        val minimized = path.any { choices[it]?.minimized == true }
        val row = LinearLayout(requireContext()).apply {
            tag = entry.key
            gravity = android.view.Gravity.CENTER_VERTICAL
            if (selected == entry.key) setBackgroundColor(palette.bgDialog)
        }
        row.addView(TextView(requireContext()).apply {
            text = when {
                entry.fixed -> "${entry.label} · Fixed"
                hiddenCard -> "${entry.label} · Hidden for this profile"
                else -> entry.label
            }
            setTextColor(palette.textPrimary)
            textSize = 15f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (!entry.fixed) {
            fun update(next: ElementAppearance, tag: String, restore: Boolean) {
                if (!allowed()) { dismissAllowingStateLoss(); return }
                choices = choices.editElement(entry.key, next, entry.ancestors, restore)
                renderKeepingFocus(tag)
            }
            val sizeTag = "size:${entry.key}"
            val size = makePillButton("${style.percent}%") {
                val sizes = ElementAppearance.SIZES
                // Resizing a minimized descendant updates its size without opening its ancestors.
                update(style.copy(percent = sizes[(sizes.indexOf(style.percent) + 1) % sizes.size]), sizeTag, restore = false)
            }.apply {
                tag = sizeTag
                minWidth = dp(48)
                minHeight = dp(48)
                contentDescription = "Requested size of ${entry.label}, ${style.percent} percent"
            }
            row.addView(size, LinearLayout.LayoutParams(-2, -2))
            val verb = if (minimized) "Restore" else "Minimize"
            val toggleTag = "minimize:${entry.key}"
            row.addView(makePillButton(verb) {
                update(style.copy(minimized = !minimized), toggleTag, restore = minimized)
            }.apply {
                tag = toggleTag
                minWidth = dp(48)
                minHeight = dp(48)
                contentDescription = "$verb ${entry.label}"
            }, LinearLayout.LayoutParams(-2, -2))
        }
        list.addView(row)
    }

    companion object {
        internal const val TAG = "stock_workout_layout"
        fun newInstance(profile: String, theme: String) = StockLayoutDialog().apply {
            arguments = bundleOf("profile" to profile, "theme" to theme)
        }
    }
}
