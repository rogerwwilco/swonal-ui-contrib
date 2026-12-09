package com.swonal.kiosk.ui.history

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.SwonalApp
import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.dialogs.BaseSwonalDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Opens the History screen. */
object HistoryEntry {
    const val TAG = "history"

    internal enum class Open { SKIP, BLOCKED_BY_WEIGHT, SHOW }

    /** Shows History once; it is never presented over the dial while weight is engaged. */
    fun show(fm: FragmentManager, app: SwonalApp) {
        val open = decide(
            stateSaved = fm.isStateSaved,
            alreadyShown = fm.findFragmentByTag(TAG) != null,
        ) { app.repository.isWeightCurrentlyEngaged() }
        when (open) {
            Open.SKIP -> Unit
            Open.BLOCKED_BY_WEIGHT -> Toast.makeText(app, "Turn weight off to open History", Toast.LENGTH_SHORT).show()
            Open.SHOW -> HistoryScreen().show(fm, TAG)
        }
    }

    /** Weight is only read when History would otherwise open. */
    internal fun decide(stateSaved: Boolean, alreadyShown: Boolean, weightEngaged: () -> Boolean): Open = when {
        stateSaved || alreadyShown -> Open.SKIP
        weightEngaged() -> Open.BLOCKED_BY_WEIGHT
        else -> Open.SHOW
    }
}

/** The tab bar, left to right. History opens on the first tab (Summary) unless a saved tab is restored. */
internal fun historyTabs(): List<HistoryPage> = listOf(SummaryTab(), CalendarTab(), ExercisesTab(), PrsTab(), LifetimeTab(), AwardsTab())

/**
 * New full-screen History (design §4): lifter pills that apply to every tab, the tab bar, and a
 * stack of sub-screens opened through [HistoryNavigator]. Tabs and sub-screens are [HistoryPage]s.
 *
 * Safety: the header always has a WEIGHT OFF button that calls `disableWeight()` unconditionally,
 * and the screen closes itself as soon as either telemetry stream reports weight engaged.
 */
class HistoryScreen : BaseSwonalDialog(), HistoryNavigator {

    override val isFullScreen: Boolean = true

    private val tabs: List<HistoryPage> = historyTabs()
    private val backStack = HistoryBackStack()
    private var selectedLifterId = ""
    private var selectedTab = 0

    private lateinit var headerContainer: LinearLayout
    private lateinit var navBar: LinearLayout
    private lateinit var content: FrameLayout
    private lateinit var undoBar: HistoryUndoBar
    private lateinit var editor: HistoryEditor

    /** The lock and active workout the page shown was rendered with (its edit controls follow them). */
    private var renderedGate: HistoryEditGate? = null

    private val pageScopes = PageScopes()

    /** A host per rendered page, carrying that page's own scope. */
    private fun hostFor(pageScope: CoroutineScope): HistoryHost = object : HistoryHost {
        override val context: Context get() = requireContext()
        override val palette: SwonalPalette get() = this@HistoryScreen.palette
        override val repo: SwonalRepository get() = this@HistoryScreen.repo
        override val scope: CoroutineScope = pageScope
        override val navigator: HistoryNavigator get() = this@HistoryScreen
        override fun dp(value: Int): Int = this@HistoryScreen.dp(value)
        override fun showDialog(dialog: DialogFragment, tag: String) = this@HistoryScreen.showChildDialog(dialog, tag)
    }

    private fun showChildDialog(dialog: DialogFragment, tag: String) {
        if (!isAdded || isRemoving) return
        val fm = childFragmentManager
        if (fm.isStateSaved || fm.findFragmentByTag(tag) != null) return
        if (repo.isWeightCurrentlyEngaged()) {
            closeForWeight()
            return
        }
        dialog.show(fm, tag)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ui = repo.uiStateFlow.value
        val defaultLifter = ui.activeUser?.id ?: ui.users.firstOrNull()?.id.orEmpty()
        selectedLifterId = savedInstanceState?.getString(STATE_LIFTER) ?: defaultLifter
        selectedTab = (savedInstanceState?.getInt(STATE_TAB) ?: 0).coerceIn(0, tabs.lastIndex)
        backStack.restore(savedInstanceState?.getStringArrayList(STATE_STACK))

        val root = createFullScreenRoot()
        headerContainer = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        navBar = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(14), dp(24), dp(14))
        }
        content = FrameLayout(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(headerContainer)
        root.addView(navBar)
        root.addView(content)
        undoBar = HistoryUndoBar(requireContext(), palette, ::dp)
        root.addView(undoBar.view)
        editor = HistoryEditor(
            repo,
            undoBar,
            message = { msg -> if (isAdded) Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show() },
            onChanged = ::afterEdit
        )
        renderHeader()
        renderPage()
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.setOnKeyListener { _, keyCode, event ->
            keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && back()
        }
        // Safety: never cover the WEIGHT OFF dial while weight is engaged (watch both telemetry streams).
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.telemetryFlow.collect { if (it.weightEnabled) closeForWeight() } }
                launch { repo.localDaemon.localTelemetry.collect { if (it.weightEnabled) closeForWeight() } }
                if (repo.isWeightCurrentlyEngaged()) closeForWeight()
                // A workout page's edit controls follow the lock and the active workout while it is shown.
                launch {
                    repo.uiStateFlow
                        .map { HistoryEditGate(it.authRequired, it.sessionState.activeSessionId) }
                        .distinctUntilChanged()
                        .collect { gate ->
                            if (backStack.top is HistoryRoute.Workout && renderedGate != null && gate != renderedGate) refreshPage()
                        }
                }
            }
        }
        // Edits confirmed in a HistoryModalDialog (a child dialog, so only while this screen is shown).
        childFragmentManager.setFragmentResultListener(HistoryEditor.REQUEST_KEY, viewLifecycleOwner) { _, result ->
            editor.handle(viewLifecycleOwner.lifecycleScope, result)
        }
    }

    /**
     * After a change or undo: a deleted workout's page closes ([closeWorkout]); otherwise the page
     * shown is read again (totals, PR badges) at the same scroll position.
     */
    private fun afterEdit(closeWorkout: String?) {
        if (!isAdded || view == null) return
        if (closeWorkout != null && backStack.top == HistoryRoute.Workout(closeWorkout)) {
            back()
            return
        }
        refreshPage()
    }

    /** Renders the page shown again, read afresh, at the same scroll position. */
    private fun refreshPage() {
        renderPage() // the page keeps its own scroll position (ScrollMemory)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_LIFTER, selectedLifterId)
        outState.putInt(STATE_TAB, selectedTab)
        outState.putStringArrayList(STATE_STACK, backStack.encode())
    }

    /** Closes even after state is saved, so a close is never dropped while weight is engaged. */
    private fun closeForWeight() {
        if (!isAdded || isRemoving) return
        Toast.makeText(requireContext(), "Weight engaged — History closed", Toast.LENGTH_SHORT).show()
        dismissAllowingStateLoss()
    }

    override fun openWorkout(sessionId: String) = open(HistoryRoute.Workout(sessionId))
    override fun openExercise(exerciseId: String) = open(HistoryRoute.Exercise(exerciseId))
    override fun openPeriod(kind: PeriodKind, anchorMs: Long) = open(HistoryRoute.Period(kind, anchorMs))

    override fun back(): Boolean {
        if (backStack.pop() == null) return false
        renderPage()
        return true
    }

    private fun open(route: HistoryRoute) {
        if (backStack.push(route) && isAdded) renderPage()
    }

    private fun renderHeader() {
        val ui = repo.uiStateFlow.value
        val p = palette
        val d = resources.displayMetrics.density
        // WEIGHT OFF stays fixed and always visible; only the lifter pills scroll when there are many.
        val right = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        // Always-reachable stop, whatever telemetry says (stale, missing or an engage still pending).
        right.addView(makePillButton("WEIGHT OFF") {
            repo.disableWeight()
            dismissAllowingStateLoss()
        }.apply {
            textSize = 14f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(p.criticalText)
            background = p.criticalBannerDrawable(d, 12f, interactive = true)
            setPadding(dp(18), dp(9), dp(18), dp(9))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
                .apply { marginEnd = dp(8) }
        })
        var selectedPill: View? = null
        val pills = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            ui.users.forEach { u ->
                val isSelected = u.id == selectedLifterId
                addView(TextView(requireContext()).apply {
                    text = u.name
                    textSize = 14f
                    typeface = SwonalFonts.interBold(requireContext())
                    gravity = Gravity.CENTER
                    setPadding(dp(18), dp(9), dp(18), dp(9))
                    if (isSelected) {
                        val accent = runCatching { Color.parseColor(u.accentColor) }.getOrDefault(p.accentPrimary)
                        background = GradientDrawable().apply { setColor(accent); cornerRadius = 999f }
                        setTextColor(SwonalThemeTokens.resolve(ui.activeThemeMode, u.accentColor, !p.isDark).accentTextColor)
                    } else {
                        background = p.elevatedPillDrawable(d, 999f)
                        setTextColor(p.textPrimary)
                        alpha = 0.8f
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { selectLifter(u.id) }
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
                        .apply { marginStart = dp(8) }
                }.also { if (isSelected) selectedPill = it })
            }
        }
        val pillScroll = HorizontalScrollView(requireContext()).apply {
            isHorizontalScrollBarEnabled = false
            addView(pills)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        right.addView(pillScroll)
        // The header is rebuilt on every lifter change: keep the selected pill in view.
        selectedPill?.let { pill -> pillScroll.post { pillScroll.scrollTo((pill.left - dp(8)).coerceAtLeast(0), 0) } }
        val name = ui.users.firstOrNull { it.id == selectedLifterId }?.name
        headerContainer.removeAllViews()
        headerContainer.addView(createFullScreenHeader(name?.let { "$it's History" } ?: "History", rightContent = right))
    }

    /** A new lifter applies to every tab; sub-screens belong to the old lifter, so they close. */
    private fun selectLifter(id: String) {
        if (id == selectedLifterId) return
        selectedLifterId = id
        backStack.clear()
        renderHeader()
        renderPage()
    }

    private fun renderPage() {
        val page = backStack.topPage(::pageFor) ?: tabs[selectedTab]
        if (backStack.isEmpty) renderTabBar() else renderBackBar(page.title)
        content.removeAllViews()
        repo.uiStateFlow.value.let { renderedGate = HistoryEditGate(it.authRequired, it.sessionState.activeSessionId) }
        // Cancels the previous page's loads (other tab, sub-screen or lifter) before building this one.
        val pageScope = pageScopes.next(viewLifecycleOwner.lifecycleScope)
        content.addView(page.createView(hostFor(pageScope), selectedLifterId))
    }

    private fun pageFor(route: HistoryRoute): HistoryPage = when (route) {
        is HistoryRoute.Workout -> WorkoutDetailScreen(route.sessionId)
        is HistoryRoute.Exercise -> ExerciseHistoryScreen(route.exerciseId)
        is HistoryRoute.Period -> PeriodSummaryScreen(route.kind, route.anchorMs)
    }

    private fun renderTabBar() {
        navBar.removeAllViews()
        tabs.forEachIndexed { idx, tab ->
            navBar.addView(makePillButton(tab.title, active = idx == selectedTab) {
                if (selectedTab != idx) {
                    selectedTab = idx
                    renderPage()
                }
            }.apply {
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (idx < tabs.lastIndex) marginEnd = dp(10)
                }
            })
        }
    }

    private fun renderBackBar(title: String) {
        navBar.removeAllViews()
        navBar.addView(makePillButton("← Back") { back() }.apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
                .apply { marginEnd = dp(16) }
        })
        navBar.addView(TextView(requireContext()).apply {
            text = title
            textSize = 18f
            typeface = SwonalFonts.interBlack(requireContext())
            setTextColor(palette.textPrimary)
        })
    }

    private companion object {
        const val STATE_LIFTER = "history_lifter"
        const val STATE_TAB = "history_tab"
        const val STATE_STACK = "history_stack"
    }
}
