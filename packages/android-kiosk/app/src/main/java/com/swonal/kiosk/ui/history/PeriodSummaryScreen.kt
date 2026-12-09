package com.swonal.kiosk.ui.history

import android.util.Log
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.db.history.HistoryRules
import com.swonal.kiosk.db.history.PeriodStats
import com.swonal.kiosk.db.history.PeriodSummary
import com.swonal.kiosk.db.history.SummaryRules
import com.swonal.kiosk.db.history.historyPeriodSummary
import com.swonal.kiosk.db.history.historyWeeklyStreakFor
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** Summary sub-screen (design §6): one week/month opened from elsewhere in History, with arrows to step. */
class PeriodSummaryScreen(private var kind: PeriodKind, private var anchorMs: Long?) : HistoryPage {
    override val title: String = when (kind) {
        PeriodKind.WEEK -> "Week summary"
        PeriodKind.MONTH -> "Month summary"
        PeriodKind.YEAR -> "Year summary"
        // Rolling windows are only on the Summary tab; Calendar and Lifetime open calendar periods.
        PeriodKind.LAST_7_DAYS, PeriodKind.LAST_30_DAYS -> "${kind.rollingDays}-day summary"
    }

    /** The last panel shown; Back returns to this same object, so its period and scroll come back too. */
    private var panel: PeriodSummaryPanel? = null

    override fun createView(host: HistoryHost, lifterId: String): View =
        PeriodSummaryPanel(host, lifterId, kind, anchorMs, showKindToggle = false, restoreScrollY = panel?.scrollY ?: 0) { k, a ->
            kind = k
            anchorMs = a
        }.also { panel = it }.root
}

/**
 * The body shared by [SummaryTab] and [PeriodSummaryScreen]: optional 7 days/30 days/Week/Month toggle, arrows,
 * the period's numbers with their change vs the previous period, sets per muscle group, and the
 * weekly streak. Data loads on Dispatchers.IO; a newer load (or a closed view) drops older results.
 *
 * [anchorMs] is any instant in the period shown (see [HistoryCalendar.anchorOf]); null means "the
 * period holding now", which for a rolling window is the one ending today.
 * [onChange] reports the kind/anchor the user moved to, so a tab can keep them.
 */
internal class PeriodSummaryPanel(
    private val host: HistoryHost,
    private val lifterId: String,
    private var kind: PeriodKind,
    private var anchorMs: Long?,
    private val showKindToggle: Boolean,
    /** Scroll position to restore once the first load has drawn (0 = top). */
    private var restoreScrollY: Int = 0,
    private val onChange: (PeriodKind, Long?) -> Unit = { _, _ -> }
) {
    private val ctx = host.context
    private val p = host.palette
    private val density = ctx.resources.displayMetrics.density
    private val tz: TimeZone = TimeZone.getDefault()
    private var generation = 0

    /** The week start the shown summary was built with; compared on every emission, so no change is missed. */
    private var loadedWeekStart = 0

    // The state refresh() writes. It must stay above `init`, which calls refresh(): Kotlin runs
    // initializers in source order, so a property declared below would be unset while init runs
    // (refreshDue null -> crash) and then reset, undoing the first refresh (InitOrderSourceTest).

    /** The period currently displayed on screen; navigation steps relative to this period until refreshed. */
    private var displayedPeriod: HistoryCalendar.Period? = null

    /** Whether the period shown, when it was built, could step forward (it was already over). */
    private var canGoForwardShown = false

    /**
     * When the period shown must be reloaded, or null when it never goes stale (a past period).
     * A flow, so the watcher follows it as the user steps between past and current periods.
     */
    private val refreshDue = MutableStateFlow<Long?>(null)

    /** The clock time the period shown was built at. */
    private var loadedAtMs = 0L

    /** The lifter's week start as the repository has it now (sync can change it while History is open). */
    private val weekStart: Int
        get() = HistoryCalendar.resolveWeekStart(host.repo.uiStateFlow.value.users.firstOrNull { it.id == lifterId }?.weekStart)

    private val unit: String
        get() = host.repo.uiStateFlow.value.let { ui -> ui.users.firstOrNull { it.id == lifterId }?.weightUnit ?: ui.activeUnit }

    private val controls = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    private val scroller = ScrollView(ctx)

    /**
     * Where the user has scrolled to, so a page shown again can come back to the same place. Still
     * the position to restore if this panel was replaced before its first load drew.
     */
    val scrollY: Int get() = if (restoreScrollY > 0) restoreScrollY else scroller.scrollY

    val root: View = scroller.apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        isFillViewport = true
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(32))
            addView(controls)
            addView(body)
        })
    }

    init {
        refresh()
        watchWeekStart()
    }

    /**
     * Reloads (same kind and anchor) when the lifter's week start differs from the one shown, e.g.
     * after a sync pull. Runs only while the panel is on screen, so tab and lifter switches don't
     * pile up collectors, and only while the screen is STARTED (lifecycle-aware, AGENTS.md §4). The
     * StateFlow replays its value on every (re)start, so a change made while the panel was detached or
     * stopped, or between a load and the collector starting, is still caught.
     */
    private fun watchWeekStart() {
        var job: Job? = null
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                job?.cancel()
                val owner = v.findViewTreeLifecycleOwner()
                job = host.scope.launch {
                    val watch: suspend CoroutineScope.() -> Unit = {
                        // Catch a period boundary crossed while stopped/detached without triggering on unchanged weekStart.
                        val nowOnStart = System.currentTimeMillis()
                        val shown = displayedPeriod
                        // Also a date change within the same period while the screen was off: "Dec 1 – 6" on Dec 7.
                        if (shown != null && ((anchorMs == null && currentPeriod(nowOnStart) != shown) ||
                                (shown.endMs <= nowOnStart && !canGoForwardShown) || SummaryPanelRules.isStale(shown, loadedAtMs, nowOnStart, tz))
                        ) {
                            refresh()
                        }
                        launch {
                            host.repo.uiStateFlow
                                .map { ui -> HistoryCalendar.resolveWeekStart(ui.users.firstOrNull { it.id == lifterId }?.weekStart) }
                                .distinctUntilChanged()
                                .collect { if (it != loadedWeekStart) refresh() }
                        }
                        launch {
                            // Wakes when the shown period's numbers or label go stale (SummaryPanelRules.refreshAt).
                            SummaryPanelRules.runAtDueTimes(refreshDue, System::currentTimeMillis) { refresh() }
                        }
                    }
                    if (owner != null) owner.repeatOnLifecycle(Lifecycle.State.STARTED) { watch() } else watch()
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                job?.cancel()
                job = null
            }
        })
    }

    private fun currentPeriod(nowMs: Long, ws: Int = weekStart): HistoryCalendar.Period =
        HistoryCalendar.periodContaining(kind, anchorMs ?: nowMs, tz, ws)

    private fun refresh() {
        val now = System.currentTimeMillis()
        // The periods and the streak use this one week start, not a separate DB read.
        val ws = weekStart
        loadedWeekStart = ws
        val period = currentPeriod(now, ws)
        displayedPeriod = period
        canGoForwardShown = SummaryPanelRules.canGoForward(period, now)
        loadedAtMs = now
        refreshDue.value = SummaryPanelRules.refreshAt(period, now, tz)
        renderControls(period, now)
        body.removeAllViews()
        body.addView(mutedText("Loading…", 14f).apply { setPadding(0, host.dp(24), 0, 0) })
        val gen = ++generation
        val db = host.repo.localDb
        host.scope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) {
                    db.historyPeriodSummary(lifterId, period, now, tz) to db.historyWeeklyStreakFor(lifterId, now, tz, ws)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "summary load failed", e)
                null
            }
            if (gen != generation) return@launch
            body.removeAllViews()
            if (loaded == null) {
                body.addView(mutedText("Couldn't load this summary.", 14f).apply { setPadding(0, host.dp(24), 0, 0) })
            } else {
                renderBody(loaded.first, loaded.second)
                val y = restoreScrollY
                restoreScrollY = 0
                if (y > 0) scroller.post { scroller.scrollTo(0, y) }
            }
        }
    }

    private fun step(by: Int) {
        val now = System.currentTimeMillis()
        val base = displayedPeriod ?: currentPeriod(now)
        anchorMs = SummaryPanelRules.anchorAfterStep(base, by, now, tz)
        onChange(kind, anchorMs)
        refresh()
    }

    private fun selectKind(k: PeriodKind) {
        if (k == kind) return
        val now = System.currentTimeMillis()
        val shown = displayedPeriod ?: currentPeriod(now)
        val wasAnchored = anchorMs != null
        kind = k
        anchorMs = SummaryPanelRules.anchorAfterKindChange(shown, wasAnchored, k, now, tz, weekStart)
        onChange(kind, anchorMs)
        refresh()
    }

    private fun renderControls(period: HistoryCalendar.Period, now: Long) {
        controls.removeAllViews()
        // Two rows: the four toggle pills share the full width (as the six History tabs above them do),
        // and the arrows leave the label the rest of its row, wrapping to two lines only if it must.
        if (showKindToggle) {
            val toggle = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            SummaryPanelRules.TOGGLE.forEachIndexed { i, t ->
                // One height for all four, so "LAST / 7 Days" and the one-line "Week" line up.
                toggle.addView(togglePill(t, active = t.kind == kind), LinearLayout.LayoutParams(0, host.dp(56), 1f).apply {
                    if (i < SummaryPanelRules.TOGGLE.lastIndex) marginEnd = host.dp(8)
                })
            }
            controls.addView(toggle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = host.dp(8)
            })
        }
        val nav = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val noun = SummaryPanelRules.noun(kind)
        nav.addView(pill("‹") { step(-1) }.apply {
            contentDescription = "Previous $noun"
        }, LinearLayout.LayoutParams(host.dp(56), host.dp(48)))
        nav.addView(TextView(ctx).apply {
            text = periodLabel(period, now)
            textSize = 17f
            typeface = SwonalFonts.interBlack(ctx)
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            maxLines = 2
            setPadding(host.dp(12), 0, host.dp(12), 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val canGoForward = SummaryPanelRules.canGoForward(period, now)
        nav.addView(pill("›") { if (canGoForward) step(1) }.apply {
            contentDescription = "Next $noun"
            isEnabled = canGoForward
            alpha = if (canGoForward) 1f else 0.35f
        }, LinearLayout.LayoutParams(host.dp(56), host.dp(48)))
        controls.addView(nav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun renderBody(summary: PeriodSummary, streak: HistoryCalendar.Streak) {
        val cur = summary.current
        val prev = summary.previous
        val shownKind = summary.period.kind
        body.addView(mutedText(SummaryPanelRules.comparisonNote(shownKind, summary.window.partial), 13f)
            .apply { setPadding(0, host.dp(14), 0, host.dp(10)) })
        if (cur.isEmpty) {
            body.addView(mutedText(SummaryPanelRules.emptyNote(shownKind), 15f).apply { setPadding(0, 0, 0, host.dp(10)) })
        }

        val tiles = listOf(
            Tile("Workouts", cur.totals.workouts.toString(), SummaryRules.percentChange(cur.totals.workouts, prev.totals.workouts)),
            Tile("Total time", formatDuration(cur.totals.durationMs), SummaryRules.percentChange(cur.totals.durationMs, prev.totals.durationMs)),
            Tile("Volume", formatVolume(cur.totals.volumeLb), SummaryRules.percentChange(cur.totals.volumeLb, prev.totals.volumeLb)),
            Tile("Sets", cur.totals.sets.toString(), SummaryRules.percentChange(cur.totals.sets, prev.totals.sets)),
            Tile("PRs", cur.prs.toString(), SummaryRules.percentChange(cur.prs, prev.prs)),
            Tile("Weekly streak", weeks(streak.current), null, "Longest: ${weeks(streak.longest)}")
        )
        tiles.chunked(3).forEach { row ->
            body.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                row.forEachIndexed { i, t ->
                    addView(tileView(t), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i < 2) marginEnd = host.dp(10)
                        bottomMargin = host.dp(10)
                    })
                }
            })
        }
        body.addView(muscleGroupCard(cur, prev))
    }

    private data class Tile(val label: String, val value: String, val change: Int?, val note: String? = null)

    private fun tileView(t: Tile): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = p.surfaceCardDrawable(density, 16f)
        setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))
        addView(mutedText(t.label.uppercase(Locale.US), 11f).apply { typeface = SwonalFonts.interBold(ctx) })
        addView(TextView(ctx).apply {
            text = t.value
            textSize = 26f
            typeface = SwonalFonts.interBlack(ctx)
            setTextColor(p.textPrimary)
            setPadding(0, host.dp(4), 0, host.dp(2))
        })
        addView(t.note?.let { mutedText(it, 13f) } ?: changeText(t.change))
    }

    private fun changeText(pct: Int?): TextView = TextView(ctx).apply {
        text = SummaryRules.formatChange(pct)
        textSize = 13f
        typeface = SwonalFonts.interBold(ctx)
        setTextColor(if (pct != null && pct > 0) p.successText else p.textMuted)
    }

    private fun muscleGroupCard(cur: PeriodStats, prev: PeriodStats): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = p.surfaceCardDrawable(density, 16f)
        setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(8))
        addView(mutedText("SETS PER MUSCLE GROUP", 11f).apply {
            typeface = SwonalFonts.interBold(ctx)
            setPadding(0, 0, 0, host.dp(6))
        })
        val groups = HistoryRules.MUSCLE_GROUP_ORDER.filter { (cur.setsPerGroup[it] ?: 0) > 0 || (prev.setsPerGroup[it] ?: 0) > 0 }
        if (groups.isEmpty()) {
            addView(mutedText("No sets yet.", 14f).apply { setPadding(0, host.dp(4), 0, host.dp(8)) })
        }
        val max = groups.maxOfOrNull { cur.setsPerGroup[it] ?: 0 }?.coerceAtLeast(1) ?: 1
        groups.forEach { g ->
            val n = cur.setsPerGroup[g] ?: 0
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = host.dp(40)
                addView(TextView(ctx).apply {
                    text = g
                    textSize = 15f
                    typeface = SwonalFonts.interSemiBold(ctx)
                    setTextColor(p.textPrimary)
                }, LinearLayout.LayoutParams(host.dp(140), ViewGroup.LayoutParams.WRAP_CONTENT))
                // Proportional bar: a filled part weighted by this group's sets, the rest empty.
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    if (n > 0) addView(View(ctx).apply { background = p.accentPillDrawable(density, 4f, interactive = false) },
                        LinearLayout.LayoutParams(0, host.dp(10), n.toFloat()))
                    if (max - n > 0) addView(View(ctx), LinearLayout.LayoutParams(0, host.dp(10), (max - n).toFloat()))
                }, LinearLayout.LayoutParams(0, host.dp(10), 1f))
                addView(TextView(ctx).apply {
                    text = n.toString()
                    textSize = 15f
                    typeface = SwonalFonts.monoBold(ctx)
                    setTextColor(p.textPrimary)
                    gravity = Gravity.END
                }, LinearLayout.LayoutParams(host.dp(48), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(changeText(SummaryRules.percentChange(n, prev.setsPerGroup[g] ?: 0)).apply { gravity = Gravity.END },
                    LinearLayout.LayoutParams(host.dp(72), ViewGroup.LayoutParams.WRAP_CONTENT))
            })
        }
    }

    private fun pill(label: String, active: Boolean = false, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 16f
        gravity = Gravity.CENTER
        includeFontPadding = false
        typeface = SwonalFonts.interBold(ctx)
        setTextColor(if (active) p.accentTextColor else p.textPrimary)
        background = if (active) p.accentPillDrawable(density, 10f) else p.elevatedPillDrawable(density, 10f)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }.also { PressFeedback.attachSingle(it) }

    /** A toggle pill: one line, or a small "LAST" line above "7 Days" for a rolling window. */
    private fun togglePill(t: SummaryPanelRules.Toggle, active: Boolean): TextView = pill(t.label, active) { selectKind(t.kind) }.apply {
        val over = t.overline ?: return@apply
        text = SpannableStringBuilder().apply {
            append(over)
            setSpan(RelativeSizeSpan(0.62f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            // Muted on the plain pill; on the selected (accent) pill the accent text color keeps its contrast.
            if (!active) setSpan(ForegroundColorSpan(p.textMuted), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("\n")
            append(t.label)
        }
        contentDescription = "Last ${t.kind.rollingDays} days"
    }

    private fun mutedText(value: String, size: Float): TextView = TextView(ctx).apply {
        text = value
        textSize = size
        setTextColor(p.textMuted)
    }

    private fun periodLabel(period: HistoryCalendar.Period, nowMs: Long): String =
        formatPeriodLabel(period, tz, Locale.getDefault(), nowMs)

    private fun weeks(n: Int) = if (n == 1) "1 week" else "$n weeks"

    private fun formatVolume(lb: Double): String {
        val shown = Units.formatDisplayWeight(lb, unit)
        val label = if (Units.isKg(unit)) "kg" else "lb"
        val number = if (shown >= 1000) String.format(Locale.US, "%,d", Math.round(shown)) else Units.formatCompactWeight(lb, unit)
        return "$number $label"
    }

    private companion object {
        const val TAG = "PeriodSummary"

        fun formatDuration(ms: Long): String {
            val totalMin = ms / 60_000L
            val h = totalMin / 60
            val m = totalMin % 60
            return if (h > 0) String.format(Locale.US, "%dh %02dm", h, m) else "${m}m"
        }
    }
}

/** Pure rules for the Summary panel's controls and wording, kept apart from the views for tests. */
internal object SummaryPanelRules {

    /** A toggle button: [label], with a smaller [overline] on its own line above it when set. */
    data class Toggle(val kind: PeriodKind, val label: String, val overline: String? = null)

    /** The Summary tab's toggle, left to right. [SummaryTab] opens on the first. */
    val TOGGLE: List<Toggle> = listOf(
        Toggle(PeriodKind.LAST_7_DAYS, "7 Days", overline = "LAST"),
        Toggle(PeriodKind.LAST_30_DAYS, "30 Days", overline = "LAST"),
        Toggle(PeriodKind.WEEK, "Week"),
        Toggle(PeriodKind.MONTH, "Month")
    )

    /**
     * When a panel showing [shown] at [nowMs] must reload: for a current period, the next local
     * midnight (its "so far" label and numbers move on a day; a rolling window moves) or its end if
     * sooner; null for a period already over, which never changes.
     */
    fun refreshAt(shown: HistoryCalendar.Period, nowMs: Long, tz: TimeZone): Long? =
        if (shown.endMs <= nowMs) null else minOf(shown.endMs, HistoryCalendar.startOfNextDay(nowMs, tz))

    /**
     * Whether a panel that built [shown] at [loadedAtMs] is out of date at [nowMs], e.g. when the
     * screen starts again after the kiosk slept overnight with History open.
     */
    fun isStale(shown: HistoryCalendar.Period, loadedAtMs: Long, nowMs: Long, tz: TimeZone): Boolean =
        refreshAt(shown, loadedAtMs, tz)?.let { nowMs >= it } ?: false

    /**
     * Calls [onDue] each time the instant in [due] arrives (by [now]), until cancelled. [onDue] is
     * expected to set the next instant; null (a past period on screen) waits for one.
     */
    suspend fun runAtDueTimes(due: StateFlow<Long?>, now: () -> Long, onDue: () -> Unit) {
        // collectLatest: a new time (or null) replaces the wait in progress, and the collector never ends.
        due.collectLatest { at ->
            if (at == null) return@collectLatest
            do {
                // Steps of at most an hour, so a wall-clock change is noticed within the hour.
                while (true) {
                    val waitMs = at - now()
                    if (waitMs <= 0L) break
                    delay(waitMs.coerceAtMost(60L * 60L * 1000L) + 100L)
                }
                onDue()
                // A StateFlow doesn't re-emit an equal value: if the clock stepped back and onDue set the
                // same time again, keep waiting for it here. (Otherwise the new value restarts this block.)
            } while (due.value == at && now() < at)
        }
    }

    /** Forward goes no further than the current period (the rolling window ending today). */
    fun canGoForward(shown: HistoryCalendar.Period, nowMs: Long): Boolean = shown.endMs <= nowMs

    /**
     * The anchor after stepping [by] periods from [shown]: null (follow the clock) once the target
     * reaches the current period, so a step forward never lands past the window ending today.
     */
    fun anchorAfterStep(shown: HistoryCalendar.Period, by: Int, nowMs: Long, tz: TimeZone): Long? {
        val target = HistoryCalendar.shift(shown, by, tz)
        return if (target.endMs > nowMs) null else HistoryCalendar.anchorOf(target)
    }

    /**
     * The anchor after switching to [kind] while [shown] is on screen. A current period stays
     * current. A past one keeps roughly the same point in time: a calendar period holds the old
     * period's start, except that a rolling window on either side lines up with the old period's
     * last day (last week -> the 7 days ending last Sunday; a 30-day window -> the month it ends in).
     */
    fun anchorAfterKindChange(
        shown: HistoryCalendar.Period,
        wasAnchored: Boolean,
        kind: PeriodKind,
        nowMs: Long,
        tz: TimeZone,
        weekStart: Int
    ): Long? {
        if (!wasAnchored) return null
        val keep = if (kind.isRolling || shown.kind.isRolling) shown.endMs - 1 else shown.startMs
        return keep.takeUnless { HistoryCalendar.periodContaining(kind, it, tz, weekStart).endMs > nowMs }
    }

    /** "week", "month", "year", "7 days", for the arrows' descriptions. */
    fun noun(kind: PeriodKind): String = when (kind) {
        PeriodKind.WEEK -> "week"
        PeriodKind.MONTH -> "month"
        PeriodKind.YEAR -> "year"
        PeriodKind.LAST_7_DAYS, PeriodKind.LAST_30_DAYS -> "${kind.rollingDays} days"
    }

    /** The line above the numbers saying what they're compared with. */
    fun comparisonNote(kind: PeriodKind, partial: Boolean): String = when {
        kind.isRolling && partial -> "Compared with the ${kind.rollingDays} days before, up to this time of day"
        kind.isRolling -> "Compared with the ${kind.rollingDays} days before"
        partial -> "So far, compared with the same point last ${noun(kind)}"
        else -> "Compared with the previous ${noun(kind)}"
    }

    fun emptyNote(kind: PeriodKind): String =
        if (kind.isRolling) "No workouts in these ${kind.rollingDays} days." else "No workouts this ${noun(kind)}."
}

/**
 * The period's label in [locale]'s language, always on the Gregorian calendar the periods are
 * computed on (a th_TH device would otherwise label 2026 as 2569). A past period shows its whole
 * range: "Nov 23 – Nov 29, 2026", "November 2026", "2026". A current period runs from its start to
 * today's date, never a date still to come: "This week so far · Dec 6" (began today), "This week so
 * far · Dec 6 – 9", "This month so far · Dec 1 – 6", "Last 7 days · Nov 30 – Dec 6"; a range
 * across a year end names both years.
 */
internal fun formatPeriodLabel(period: HistoryCalendar.Period, tz: TimeZone, locale: Locale, nowMs: Long): String {
    fun fmt(pattern: String, ms: Long) = SimpleDateFormat(pattern, locale).apply {
        calendar = GregorianCalendar(tz, locale)
        timeZone = tz
    }.format(Date(ms))
    val last = period.endMs - 1
    val current = nowMs in period
    /** Start through today: "Dec 6", "Dec 1 – 6", "Nov 30 – Dec 6", "Dec 28, 2026 – Jan 3, 2027". */
    fun soFar(): String {
        val start = period.startMs
        return when {
            fmt("yyyyMMdd", start) == fmt("yyyyMMdd", nowMs) -> fmt("MMM d", start)
            fmt("yyyyMM", start) == fmt("yyyyMM", nowMs) -> "${fmt("MMM d", start)} – ${fmt("d", nowMs)}"
            fmt("yyyy", start) == fmt("yyyy", nowMs) -> "${fmt("MMM d", start)} – ${fmt("MMM d", nowMs)}"
            else -> "${fmt("MMM d, yyyy", start)} – ${fmt("MMM d, yyyy", nowMs)}"
        }
    }
    fun range() =
        if (fmt("yyyy", period.startMs) == fmt("yyyy", last)) "${fmt("MMM d", period.startMs)} – ${fmt("MMM d, yyyy", last)}"
        else "${fmt("MMM d, yyyy", period.startMs)} – ${fmt("MMM d, yyyy", last)}"
    return when (period.kind) {
        PeriodKind.WEEK -> if (current) "This week so far · ${soFar()}" else range()
        PeriodKind.MONTH -> if (current) "This month so far · ${soFar()}" else fmt("MMMM yyyy", period.startMs)
        PeriodKind.YEAR -> fmt("yyyy", period.startMs)
        PeriodKind.LAST_7_DAYS, PeriodKind.LAST_30_DAYS ->
            if (current) "Last ${period.kind.rollingDays} days · ${soFar()}" else range()
    }
}
