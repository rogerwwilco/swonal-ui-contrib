package com.swonal.kiosk.ui.history

import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.achievements.AwardState
import com.swonal.kiosk.db.achievements.awardsFor
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.TimeZone

/**
 * Awards tab: the lifter's score, current and longest weekly streak, what this week still needs, and
 * the awards closest to done ("Next up"). Everything is computed from History data by [awardsFor]; a
 * failed read shows an error row, never zeros.
 */
class AwardsTab : HistoryPage {
    override val title: String = "Awards"

    /** Kept on the tab, so a tab switch, a lifter switch or a re-render after an edit comes back to the same place. */
    private val awardsScroll = ScrollMemory()

    /** The last result shown, so coming back to the tab with nothing changed shows it again without a read. */
    private var lastLoaded: AwardsLoaded? = null

    override fun createView(host: HistoryHost, lifterId: String): View =
        AwardsPanel(host, lifterId, awardsScroll, lastLoaded) { lastLoaded = it }.root
}

/**
 * A result and everything it was read with; reusable while the key and the logged-sets count are
 * unchanged and it hasn't expired ([AwardsTabModel.isStale]).
 */
private data class AwardsLoaded(
    val key: AwardsTabModel.LoadKey,
    val setsVersion: Long,
    val loadedAtMs: Long,
    val state: AwardState
)

/**
 * The Awards tab's body for one lifter. One loader ([load]) reads on Dispatchers.IO in the page's
 * scope, one read at a time: a reload asked for while a read runs waits for it, drops its result and
 * then reads the latest state once, however many were asked for (on the page's next start if it has
 * stopped meanwhile, so nothing is read unseen). A replaced page cancels its scope.
 * A panel built while [cached] still matches shows it without reading. While the panel is on screen and
 * STARTED it reloads when anything the load read changes ([AwardsTabModel.LoadKey]): a set logged,
 * edited or undone (`setsLoggedFlow`, which History edits and sync pulls also bump), the lifter's week
 * start or weight unit, and the local day or time zone (checked just after local midnight, at least
 * hourly, and on every start). A result also expires an hour after its read, or when the clock steps
 * back before it ([AwardsTabModel.isStale]): week-based awards count only workouts started by "now", so
 * a workout stamped ahead by a skewed clock becomes eligible mid-day with nothing else changing. The
 * same expiry retries a failed read hourly. A reload keeps the content and scroll on screen until its
 * result arrives, and a result equal to the one shown leaves the views untouched.
 *
 * After an edit or Undo, History re-renders the page itself. When the edit's `setsLoggedFlow` bump
 * reaches this panel first, it starts a read that the re-render then cancels, and the new panel reads
 * once more; the cancelled read's result is never shown.
 */
private class AwardsPanel(
    private val host: HistoryHost,
    private val lifterId: String,
    private val memory: ScrollMemory,
    cached: AwardsLoaded?,
    private val onLoaded: (AwardsLoaded?) -> Unit
) {
    private val ctx = host.context
    private val p = host.palette
    private val density = ctx.resources.displayMetrics.density

    /** The read in flight, if any; the panel never runs two, so stale reads don't queue on the database lock. */
    private var loadJob: Job? = null

    /**
     * A reload was asked for while [loadJob] ran. It runs once that read ends if the panel is still
     * watched ([watchers] > 0); otherwise it waits for the panel's next start.
     */
    private var reloadPending = false

    /**
     * Running watcher sets: above 0 while the panel is attached and STARTED. A count, not a flag, so a
     * stopped set that finishes after its replacement started can't mark the panel unwatched.
     */
    private var watchers = 0

    /** What the content shown (or loading) was read with; null before the first load. */
    private var loadedKey: AwardsTabModel.LoadKey? = null
    private var loadedSetsVersion = 0L

    /** The "now" that read used. */
    private var loadedAtMs = 0L

    /** Content is on screen (not just "Loading…"), so a reload keeps it until the new result arrives. */
    private var hasContent = false

    /** What the content on screen was rendered from, while [hasContent]. */
    private var shownState: AwardState? = null
    private var shownKey: AwardsTabModel.LoadKey? = null

    private val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    private val scroller = ScrollView(ctx)

    val root: View = scroller.apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        isFillViewport = true
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(32))
            addView(body)
        })
        setOnScrollChangeListener { _, _, y, _, _ -> memory.onScrolled(y) }
    }

    init {
        memory.beginView()
        val now = System.currentTimeMillis()
        val reusable = cached?.takeIf {
            !AwardsTabModel.isStale(it.key, it.loadedAtMs, currentKey(now, TimeZone.getDefault()), now) &&
                it.setsVersion == host.repo.setsLoggedFlow.value
        }
        when {
            // An empty lifter is no one (awardsFor returns null for it): nothing to load or retry.
            lifterId.isEmpty() -> showMessage("No profile selected.", retry = false)
            reusable != null -> {
                loadedKey = reusable.key
                loadedSetsVersion = reusable.setsVersion
                loadedAtMs = reusable.loadedAtMs
                if (!show(reusable.state, reusable.key)) load()
            }
            else -> load()
        }
        if (lifterId.isNotEmpty()) watch()
    }

    private fun currentKey(nowMs: Long, tz: TimeZone): AwardsTabModel.LoadKey {
        val ui = host.repo.uiStateFlow.value
        val lifter = ui.users.firstOrNull { it.id == lifterId }
        return AwardsTabModel.loadKey(lifterId, lifter?.weekStart, unitOf(ui), nowMs, tz)
    }

    private fun unitOf(ui: KioskUiState): String = ui.users.firstOrNull { it.id == lifterId }?.weightUnit ?: ui.activeUnit

    /**
     * Reads the lifter's awards as of now and renders them; the only place the tab reads. While a read
     * runs, a call only marks a reload pending (see [loadJob]).
     */
    private fun load() {
        if (loadJob?.isActive == true) {
            reloadPending = true
            return
        }
        reloadPending = false
        val tz = TimeZone.getDefault()
        val now = System.currentTimeMillis()
        val key = currentKey(now, tz)
        loadedKey = key
        loadedSetsVersion = host.repo.setsLoggedFlow.value
        loadedAtMs = now
        if (!hasContent) showMessage("Loading…", retry = false)
        val setsVersion = loadedSetsVersion
        val db = host.repo.localDb
        loadJob = host.scope.launch {
            val state = try {
                withContext(Dispatchers.IO) { db.awardsFor(lifterId, now, tz) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logFailure("load", e)
                null
            }
            loadJob = null
            if (reloadPending) {
                // A stopped page keeps the reread pending for its next start instead of reading unseen.
                if (watchers > 0) load()
                return@launch
            }
            val shown = state != null && show(state, key)
            if (!shown) showMessage("Couldn't load awards.", retry = true)
            onLoaded(if (shown && state != null) AwardsLoaded(key, setsVersion, now, state) else null)
        }
    }

    /** Logs the exception's class only (no ids, names or messages). */
    private fun logFailure(what: String, e: Exception) {
        runCatching { Log.w(TAG, "awards $what failed: ${e.javaClass.simpleName}") }
    }

    /**
     * Reloads while the panel is on screen and STARTED (lifecycle-aware, AGENTS.md §4), as
     * [PeriodSummaryPanel] watches its week start. Both flows are StateFlows that replay their value
     * on every (re)start, and the day loop checks at once, so a change made while the panel was
     * detached or stopped is still caught; a value equal to the one loaded doesn't reload again.
     */
    private fun watch() {
        var job: Job? = null
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                job?.cancel()
                val owner = v.findViewTreeLifecycleOwner()
                job = host.scope.launch {
                    val runWatchers: suspend CoroutineScope.() -> Unit = {
                        watchers++
                        launch {
                            try {
                                awaitCancellation()
                            } finally {
                                watchers--
                            }
                        }
                        // A reread held back while stopped runs first; it records what it reads, so the
                        // replayed flows below don't start a second one.
                        if (reloadPending) load()
                        launch {
                            host.repo.uiStateFlow
                                .map { ui -> ui.users.firstOrNull { it.id == lifterId }?.weekStart to unitOf(ui) }
                                .distinctUntilChanged()
                                .combine(host.repo.setsLoggedFlow) { _, sets -> sets }
                                .collect { sets -> if (sets != loadedSetsVersion || isStale()) load() }
                        }
                        launch {
                            while (true) {
                                if (isStale()) load()
                                val tz = TimeZone.getDefault()
                                delay(AwardsTabModel.reloadWaitMs(System.currentTimeMillis(), tz, loadedAtMs))
                            }
                        }
                    }
                    if (owner != null) owner.repeatOnLifecycle(Lifecycle.State.STARTED) { runWatchers() } else runWatchers()
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                job?.cancel()
                job = null
            }
        })
    }

    /** What was loaded differs from now (lifter, week start, unit, day, zone), or it expired ([AwardsTabModel.isStale]). */
    private fun isStale(): Boolean {
        val now = System.currentTimeMillis()
        return AwardsTabModel.isStale(loadedKey, loadedAtMs, currentKey(now, TimeZone.getDefault()), now)
    }

    /**
     * Renders [state]; false (logged) if building the views failed, so the kiosk never crashes on it.
     * A result equal to the one on screen (an hourly re-read with nothing new) leaves the views as they
     * are, so focus and scroll aren't disturbed.
     */
    private fun show(state: AwardState, key: AwardsTabModel.LoadKey): Boolean {
        if (hasContent && state == shownState && key == shownKey) return true
        return try {
            render(state, key)
            shownState = state
            shownKey = key
            true
        } catch (e: Exception) {
            logFailure("render", e)
            false
        }
    }

    private fun render(state: AwardState, key: AwardsTabModel.LoadKey) {
        memory.beginView()
        body.removeAllViews()
        renderHeader(AwardsTabModel.header(state, key.weekStart))
        renderNextUp(AwardsTabModel.nextUp(state.progress, key.unit))
        hasContent = true
        // After layout, so the content is tall enough to scroll back to where it was.
        scroller.post {
            scroller.scrollTo(0, memory.restoreTarget())
            memory.restored()
        }
    }

    private fun renderHeader(h: AwardsTabModel.Header) {
        body.addView(sectionTitle("Awards"))
        body.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            val tiles = listOf("Score" to h.score, "Current streak" to h.currentStreak, "Longest streak" to h.longestStreak)
            tiles.forEachIndexed { i, (label, value) ->
                addView(tile(label, value), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i < tiles.lastIndex) marginEnd = host.dp(10)
                    bottomMargin = host.dp(10)
                })
            }
        })
        body.addView(TextView(ctx).apply {
            text = h.thisWeek
            textSize = 16f
            typeface = SwonalFonts.interSemiBold(ctx)
            setTextColor(if (h.thisWeekDone) p.successText else p.textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            minimumHeight = host.dp(56)
            gravity = Gravity.CENTER_VERTICAL
            background = p.surfaceCardDrawable(density, 16f)
            setPadding(host.dp(16), host.dp(10), host.dp(16), host.dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = host.dp(10) }
        })
    }

    private fun renderNextUp(rows: List<AwardsTabModel.NextUp>) {
        if (rows.isEmpty()) return
        body.addView(sectionTitle("Next up").apply { setPadding(0, host.dp(16), 0, host.dp(10)) })
        rows.forEach { body.addView(nextUpRow(it)) }
    }

    /** Name and points on top, the progress bar under them, the numbers at the end of the bar. */
    private fun nextUpRow(r: AwardsTabModel.NextUp): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = p.surfaceCardDrawable(density, 16f)
        setPadding(host.dp(16), host.dp(12), host.dp(16), host.dp(12))
        minimumHeight = host.dp(56)
        // One TalkBack stop that reads as a sentence. Not D-pad focusable: it isn't clickable, and the
        // card has no focused state to show.
        contentDescription = r.description
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = host.dp(10) }
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(TextView(ctx).apply {
                text = r.name
                textSize = 16f
                typeface = SwonalFonts.interBold(ctx)
                setTextColor(p.textPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(mutedText(r.pointsText, 14f).apply {
                typeface = SwonalFonts.interBold(ctx)
                maxLines = 1
            })
        })
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, host.dp(8), 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(progressBar(r.fraction), LinearLayout.LayoutParams(0, host.dp(BAR_HEIGHT_DP), 1f))
            addView(TextView(ctx).apply {
                text = r.progressText
                textSize = 14f
                typeface = SwonalFonts.monoBold(ctx)
                setTextColor(p.textPrimary)
                gravity = Gravity.END
                maxLines = 1
                setPadding(host.dp(12), 0, 0, 0)
            })
        })
    }

    /** A track with its filled share: the fill weighted by [fraction], the rest empty. */
    private fun progressBar(fraction: Float): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        background = p.elevatedPillDrawable(density, BAR_RADIUS_DP, interactive = false)
        if (fraction > 0f) {
            addView(View(ctx).apply { background = p.accentPillDrawable(density, BAR_RADIUS_DP, interactive = false) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, fraction))
        }
        if (fraction < 1f) addView(View(ctx), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f - fraction))
    }

    private fun tile(label: String, value: String): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = p.surfaceCardDrawable(density, 16f)
        setPadding(host.dp(16), host.dp(14), host.dp(16), host.dp(14))
        contentDescription = "$label: $value"
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        addView(mutedText(label.uppercase(Locale.US), 11f).apply {
            typeface = SwonalFonts.interBold(ctx)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        addView(TextView(ctx).apply {
            text = value
            textSize = 26f
            typeface = SwonalFonts.interBlack(ctx)
            setTextColor(p.textPrimary)
            setPadding(0, host.dp(4), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
    }

    /** Loading or the error row (with Try again); replaces whatever was shown. */
    private fun showMessage(message: String, retry: Boolean) {
        hasContent = false
        body.removeAllViews()
        body.addView(mutedText(message, 14f).apply { setPadding(0, host.dp(24), 0, host.dp(12)) })
        if (retry) {
            body.addView(TextView(ctx).apply {
                text = "Try again"
                textSize = 16f
                gravity = Gravity.CENTER
                includeFontPadding = false
                typeface = SwonalFonts.interBold(ctx)
                setTextColor(p.textPrimary)
                background = p.elevatedPillDrawable(density, 10f)
                isClickable = true
                isFocusable = true
                setOnClickListener { load() }
                setPadding(host.dp(20), 0, host.dp(20), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48))
            }.also { PressFeedback.attachSingle(it) })
        }
    }

    private fun sectionTitle(value: String): TextView = TextView(ctx).apply {
        text = value
        textSize = 20f
        typeface = SwonalFonts.interBlack(ctx)
        setTextColor(p.textPrimary)
        setPadding(0, host.dp(8), 0, host.dp(10))
    }

    private fun mutedText(value: String, size: Float): TextView = TextView(ctx).apply {
        text = value
        textSize = size
        setTextColor(p.textMuted)
    }

    private companion object {
        const val TAG = "AwardsTab"
        const val BAR_HEIGHT_DP = 10
        const val BAR_RADIUS_DP = 5f
    }
}
