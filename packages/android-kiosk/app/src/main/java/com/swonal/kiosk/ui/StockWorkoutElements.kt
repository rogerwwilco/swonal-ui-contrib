package com.swonal.kiosk.ui

import android.graphics.Rect
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.R
import com.swonal.kiosk.model.ElementAppearance
import com.swonal.kiosk.model.WorkoutCard
import kotlin.math.roundToInt

/** Captures stock measurements once. Workout logic keeps ownership of visibility and listeners. */
internal class StockWorkoutElements(
    private val root: ViewGroup,
    private val mayGrow: () -> Boolean
) {
    data class Entry(val key: String, val label: String, val ancestors: List<String>, val fixed: Boolean)

    private val entriesByKey = linkedMapOf<String, Entry>()
    val entries: Collection<Entry> get() = entriesByKey.values
    private val measurements = mutableListOf<Measurement>()
    private val observedViews: List<View>
    private var requested: Map<String, ElementAppearance> = emptyMap()
    private var fitObserver: ViewTreeObserver? = null
    private var layoutDirty = true
    private val growth = StockLayoutGrowth()
    private val changedLayout = ViewTreeObserver.OnGlobalLayoutListener { layoutDirty = true }
    private val protectedViews = mutableListOf<View>()
    private val bounds = Rect()
    private val weightDial = root.findViewById<View>(R.id.loadDialView)
    private val fitCheck = ViewTreeObserver.OnPreDrawListener {
        if (!layoutDirty || !root.isShown || root.width == 0 || root.height == 0) return@OnPreDrawListener true
        layoutDirty = false
        when (growth.afterLayout(mayGrow, { protectedViews.all(::fitsOnScreen) }, ::fitSpace)) {
            StockLayoutGrowth.Change.NONE -> return@OnPreDrawListener true
            StockLayoutGrowth.Change.GROW -> render(allowGrowth = true)
            StockLayoutGrowth.Change.FALL_BACK -> render(allowGrowth = false)
        }
        // Reflow before drawing so a trial that clips a required control never reaches the screen.
        false
    }

    /** Compare layouts at fallback size, so resizing itself never triggers another retry. */
    private fun fitSpace(): IntArray {
        val space = IntArray(3 + observedViews.size * 5)
        space[0] = root.width
        space[1] = root.height
        space[2] = root.resources.configuration.fontScale.toBits()
        observedViews.forEachIndexed { index, view ->
            if (view.isShown) {
                val start = 3 + index * 5
                space[start] = 1
                space[start + 1] = view.width
                space[start + 2] = view.height
                space[start + 3] = view.left
                space[start + 4] = view.top
            }
        }
        return space
    }

    private fun fitsOnScreen(view: View): Boolean {
        if (!view.isShown) return view.id != R.id.loadDialView && view.id != R.id.btnQuickPrefs
        bounds.set(0, 0, view.width, view.height)
        root.offsetDescendantRectToMyCoords(view, bounds)
        val touch = (48 * view.resources.displayMetrics.density).roundToInt()
        if (view.id == R.id.loadDialView && minOf(bounds.height(), bounds.width()) < touch) return false
        return !bounds.isEmpty && bounds.left >= 0 && bounds.top >= 0 &&
            bounds.right <= root.width && bounds.bottom <= root.height &&
            view.getLocalVisibleRect(bounds) && bounds.width() == view.width && bounds.height() == view.height
    }

    /** The dial's central touch area must already fit before an editor can cover the workout. */
    fun hasReachableWeightDial(): Boolean {
        val dial = weightDial ?: return false
        val touchSize = (48 * dial.resources.displayMetrics.density).roundToInt()
        if (!dial.isShown || dial.width < touchSize || dial.height < touchSize) return false
        val left = (dial.width - touchSize) / 2
        val top = (dial.height - touchSize) / 2
        return dial.getLocalVisibleRect(bounds) && bounds.contains(left, top, left + touchSize, top + touchSize)
    }

    fun stopCheckingFit() {
        val observer = fitObserver ?: return
        val alive = if (observer.isAlive) observer else root.viewTreeObserver
        alive.removeOnGlobalLayoutListener(changedLayout)
        alive.removeOnPreDrawListener(fitCheck)
        fitObserver = null
    }

    init {
        fun visit(view: View, ancestors: List<String>, inheritedLock: Boolean) {
            val key = if (view.id == View.NO_ID) null else
                runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
            val locked = inheritedLock || key in PROTECTED_SUBTREES
            val path = if (key != null) ancestors + key else ancestors
            if (key != null) {
                val raw = key.replace(Regex("^(?:btn|tv|iv|pv)(?=[A-Z])"), "")
                    .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
                val label = LABELS[key] ?: raw.replaceFirstChar { it.uppercaseChar() }
                entriesByKey[key] = Entry(key, label, ancestors, locked || key in STRUCTURAL_VIEWS)
            }
            if (key in PROTECTED_SUBTREES || (locked && view.isClickable)) protectedViews.add(view)
            if (view !== root && !locked) measurements.add(Measurement(view, path))
            // Media widgets own their internal hierarchy. The mode scroller is checked as a
            // single viewport: its off-screen buttons are deliberately reachable by scrolling.
            if (view is ViewGroup && key != "pvFormDemo" && key != "experimentalModesRow") {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), path, locked)
            }
        }
        visit(root, emptyList(), false)
        val fixedAncestors = protectedAncestors(entries.associate { it.key to it.ancestors })
        fixedAncestors.forEach { key -> entriesByKey[key]?.let { entriesByKey[key] = it.copy(fixed = true) } }
        observedViews = measurements.map { it.view } + protectedViews
    }

    fun apply(choices: Map<String, ElementAppearance>) {
        if (requested == choices) {
            if (growth.waitingForPermission && !layoutDirty) {
                layoutDirty = true
                root.invalidate()
            }
            return
        }
        stopCheckingFit()
        requested = choices
        growth.reset()
        val grow = choices.any { (key, style) -> style.percent > 100 && entriesByKey[key]?.fixed == false }
        if (grow) {
            fitObserver = root.viewTreeObserver.also {
                it.addOnGlobalLayoutListener(changedLayout)
                it.addOnPreDrawListener(fitCheck)
            }
        }
        render(allowGrowth = false)
    }

    private fun render(allowGrowth: Boolean) {
        layoutDirty = true
        val allowed = requested.filterKeys { entriesByKey[it]?.fixed == false }
        for (node in measurements) node.apply(allowed, allowGrowth)
        if (fitObserver != null) root.invalidate()
    }

    private class Measurement(val view: View, val path: List<String>) {
        private val original = view.layoutParams
        private val width = original.width
        private val height = original.height
        private val weight = (original as? LinearLayout.LayoutParams)?.weight
        private val textPx = (view as? TextView)?.textSize
        private val padding = intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        private val margins = (original as? ViewGroup.MarginLayoutParams)?.let {
            intArrayOf(it.leftMargin, it.topMargin, it.rightMargin, it.bottomMargin, it.marginStart, it.marginEnd)
        }
        private val relativeMargins = (original as? ViewGroup.MarginLayoutParams)?.isMarginRelative == true
        private val accessible = view.importantForAccessibility
        private val focusable = view.isFocusable
        private val touchFocusable = view.isFocusableInTouchMode
        private val touchFloor = (48 * view.resources.displayMetrics.density).roundToInt()
        private var lastPercent = 100
        private var wasHidden = false

        fun apply(choices: Map<String, ElementAppearance>, allowGrowth: Boolean) {
            // A child override controls its own size, while minimizing a parent hides the subtree.
            val requested = path.asReversed().firstNotNullOfOrNull { choices[it]?.percent } ?: 100
            val percent = if (allowGrowth) requested else minOf(requested, 100)
            val hidden = path.any { choices[it]?.minimized == true }
            if (percent == lastPercent && hidden == wasHidden) return
            val params = view.layoutParams
            fun scaled(n: Int) = (n * percent / 100f).roundToInt()
            fun dimension(n: Int): Int {
                if (hidden) return 0
                if (n <= 0) return n
                val minimum = if (view.isClickable || view.isFocusable) minOf(touchFloor, n) else 1
                return scaled(n).coerceAtLeast(minimum)
            }
            params.width = dimension(width)
            params.height = dimension(height)
            if (params is LinearLayout.LayoutParams && weight != null) {
                params.weight = when {
                    hidden -> 0f
                    (view.parent as? LinearLayout)?.orientation == LinearLayout.HORIZONTAL -> weight * percent / 100f
                    else -> weight
                }
            }
            if (params is ViewGroup.MarginLayoutParams && margins != null) {
                fun margin(i: Int) = if (hidden) 0 else scaled(margins[i])
                params.setMargins(margin(0), margin(1), margin(2), margin(3))
                if (relativeMargins) {
                    params.marginStart = margin(4)
                    params.marginEnd = margin(5)
                }
            }
            if (view is TextView && textPx != null && lastPercent != percent) {
                view.setTextSize(TypedValue.COMPLEX_UNIT_PX, textPx * percent / 100f)
            }
            if (lastPercent != percent) {
                view.setPadding(scaled(padding[0]), scaled(padding[1]), scaled(padding[2]), scaled(padding[3]))
            }
            view.importantForAccessibility = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else accessible
            if (hidden != wasHidden) {
                view.isFocusableInTouchMode = !hidden && touchFocusable
                view.isFocusable = !hidden && focusable
            }
            view.layoutParams = params
            lastPercent = percent
            wasHidden = hidden
        }
    }

    companion object {
        // Fix these containers without locking their optional children.
        internal val STRUCTURAL_VIEWS = setOf("mainColumn", "topStatusBar", "centerLoadStage", "setControlDeck")
        internal val PROTECTED_SUBTREES = WorkoutCard.SAFETY_SPINE_VIEWS - STRUCTURAL_VIEWS +
            setOf("tvWeightCenterInfo", "btnQuickPrefs", "musicErrorRow")

        internal fun protectedAncestors(ancestorsByKey: Map<String, List<String>>): Set<String> =
            PROTECTED_SUBTREES.flatMap { ancestorsByKey[it].orEmpty() }.toSet()

        private val LABELS = mapOf(
            "mainColumn" to "Workout screen", "exerciseHeaderCard" to "Exercise header",
            "centerLoadStage" to "Weight controls", "topStatusBar" to "Status bar",
            "stepperDemoRow" to "Navigation and demo", "telemetryStrip" to "Live telemetry",
            "setControlDeck" to "Set controls", "musicDock" to "Music and audio",
            "pvFormDemo" to "Demo video", "ivFormDemo" to "Demo image",
            "tvCompletedReps" to "Completed reps", "tvTargetReps" to "Target reps"
        )
    }
}
