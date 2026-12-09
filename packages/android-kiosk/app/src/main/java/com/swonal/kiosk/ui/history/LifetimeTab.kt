package com.swonal.kiosk.ui.history

import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.db.history.LifetimeRules
import com.swonal.kiosk.db.history.LifetimeStats
import com.swonal.kiosk.db.history.YearInReview
import com.swonal.kiosk.db.history.historyLifetime
import com.swonal.kiosk.db.history.historyYearInReview
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Lifetime tab (design §11): all-time totals, then a year in review with a year picker. */
class LifetimeTab : HistoryPage {
    override val title: String = "Lifetime"

    /** The year shown in the review, kept while History is open; null = the current year. */
    private var selectedYear: Int? = null

    override fun createView(host: HistoryHost, lifterId: String): View =
        LifetimePanel(host, lifterId, selectedYear) { selectedYear = it }.root
}

/**
 * The Lifetime tab's body. The lifetime section loads once; the year section reloads when the year
 * changes. Data loads on Dispatchers.IO; a newer load (or a closed view) drops older results.
 */
private class LifetimePanel(
    private val host: HistoryHost,
    private val lifterId: String,
    initialYear: Int?,
    private val onYearChange: (Int?) -> Unit
) {
    private val ctx = host.context
    private val p = host.palette
    private val density = ctx.resources.displayMetrics.density
    private val tz: TimeZone = TimeZone.getDefault()
    private val lifter = host.repo.uiStateFlow.value.users.firstOrNull { it.id == lifterId }
    private val unit = lifter?.weightUnit ?: host.repo.uiStateFlow.value.activeUnit
    private val currentYear = Calendar.getInstance(tz, Locale.US).get(Calendar.YEAR)
    private var year: Int = initialYear ?: currentYear
    private var firstYear: Int = currentYear
    private var yearGeneration = 0

    private val lifetimeBody = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val yearControls = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val yearBody = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    val root: View = ScrollView(ctx).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        isFillViewport = true
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(32))
            addView(sectionTitle("Lifetime"))
            addView(lifetimeBody)
            addView(sectionTitle("Year in review").apply { setPadding(0, host.dp(24), 0, host.dp(8)) })
            addView(yearControls)
            addView(yearBody)
        })
    }

    init {
        loadLifetime()
        loadYear()
    }

    private fun loadLifetime() {
        lifetimeBody.addView(loadingText())
        val db = host.repo.localDb
        val now = System.currentTimeMillis()
        host.scope.launch {
            val stats = try {
                withContext(Dispatchers.IO) { db.historyLifetime(lifterId, now, tz) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "lifetime load failed", e)
                null
            }
            lifetimeBody.removeAllViews()
            if (stats == null) {
                lifetimeBody.addView(mutedText("Couldn't load lifetime totals.", 14f))
                return@launch
            }
            renderLifetime(stats)
            LifetimeAwardsLine.attach(host, lifetimeBody, lifterId, now, tz, stats.longestStreakWeeks) { label, value -> infoRow(label, value) }
            // The picker reaches back to the first year with a workout.
            firstYear = LifetimeRules.firstPickerYear(stats.years, currentYear)
            // A year kept from another lifter can be before this lifter's first workout: clamp it.
            val clamped = LifetimeRules.clampYear(year, firstYear, currentYear)
            if (clamped != year) {
                year = clamped
                onYearChange(if (year == currentYear) null else year)
                loadYear()
            } else {
                renderYearControls()
            }
        }
    }

    private fun loadYear() {
        renderYearControls()
        yearBody.removeAllViews()
        yearBody.addView(loadingText())
        val gen = ++yearGeneration
        val shown = year
        val db = host.repo.localDb
        host.scope.launch {
            val review = try {
                withContext(Dispatchers.IO) { db.historyYearInReview(lifterId, shown, tz) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "year load failed", e)
                null
            }
            if (gen != yearGeneration) return@launch
            yearBody.removeAllViews()
            if (review == null) {
                yearBody.addView(mutedText("Couldn't load this year.", 14f))
            } else {
                renderYear(review)
            }
        }
    }

    private fun stepYear(by: Int) {
        val target = (year + by).coerceIn(minOf(firstYear, year), currentYear)
        if (target == year) return
        year = target
        onYearChange(if (year == currentYear) null else year)
        loadYear()
    }

    private fun renderLifetime(s: LifetimeStats) {
        if (s.totals.workouts == 0) {
            lifetimeBody.addView(mutedText("No workouts yet.", 15f).apply { setPadding(0, host.dp(4), 0, host.dp(10)) })
        }
        addTiles(
            lifetimeBody,
            listOf(
                Tile("Workouts", s.totals.workouts.toString()),
                Tile("Total time", formatDuration(s.totals.durationMs)),
                Tile("Volume", formatVolume(s.totals.volumeLb)),
                Tile("Sets", grouped(s.totals.sets)),
                Tile("Reps", grouped(s.totals.reps)),
                Tile("Longest streak", weeks(s.longestStreakWeeks))
            )
        )
        lifetimeBody.addView(infoRow("First workout", s.firstWorkoutMs?.let { formatDate(it, "MMM d, yyyy") } ?: "—"))
        val most = s.mostDone
        lifetimeBody.addView(
            infoRow(
                "Most-done exercise",
                most?.let { "${it.name ?: "Unknown exercise"} · ${workoutsLabel(it.workouts)}" } ?: "—",
                onClick = most?.let { m -> { host.navigator.openExercise(m.exerciseId) } }
            )
        )
    }

    private fun renderYearControls() {
        yearControls.removeAllViews()
        val canBack = year > firstYear
        val canForward = year < currentYear
        yearControls.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        yearControls.addView(arrow("‹", "Previous year", canBack) { stepYear(-1) })
        yearControls.addView(TextView(ctx).apply {
            text = year.toString()
            textSize = 17f
            typeface = SwonalFonts.interBlack(ctx)
            setTextColor(p.textPrimary)
            gravity = Gravity.CENTER
            minWidth = host.dp(120)
        })
        yearControls.addView(arrow("›", "Next year", canForward) { stepYear(1) })
        yearControls.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
    }

    private fun renderYear(r: YearInReview) {
        if (r.totals.workouts == 0) {
            yearBody.addView(mutedText("No workouts in ${r.year}.", 15f).apply { setPadding(0, host.dp(12), 0, 0) })
            return
        }
        yearBody.addView(View(ctx), LinearLayout.LayoutParams(1, host.dp(12)))
        addTiles(
            yearBody,
            listOf(
                Tile("Workouts", r.totals.workouts.toString()),
                Tile("Total time", formatDuration(r.totals.durationMs)),
                Tile("Volume", formatVolume(r.totals.volumeLb)),
                Tile("Sets", grouped(r.totals.sets)),
                Tile("Reps", grouped(r.totals.reps)),
                Tile("PRs", r.prs.toString())
            )
        )
        yearBody.addView(
            infoRow(
                "Best month",
                r.bestMonth?.let { "${formatDate(it.startMs, "MMMM")} · ${workoutsLabel(it.totals.workouts)} · ${formatVolume(it.totals.volumeLb)}" }
                    ?: "—"
            )
        )
        val imp = r.mostImproved
        yearBody.addView(
            infoRow(
                "Most improved",
                imp?.let {
                    "${it.name ?: "Unknown exercise"} · ${weight(it.fromLb)} → ${weight(it.toLb)} (+${Units.formatCompactWeight(it.gainLb, unit)})"
                } ?: "—",
                onClick = imp?.let { m -> { host.navigator.openExercise(m.exerciseId) } }
            )
        )
    }

    private data class Tile(val label: String, val value: String)

    private fun addTiles(into: LinearLayout, tiles: List<Tile>) {
        tiles.chunked(3).forEach { row ->
            into.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                row.forEachIndexed { i, t ->
                    addView(tileView(t), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i < 2) marginEnd = host.dp(10)
                        bottomMargin = host.dp(10)
                    })
                }
            })
        }
    }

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
            setPadding(0, host.dp(4), 0, 0)
        })
    }

    /** A labelled line in a card; tappable (with a chevron) when [onClick] is given. */
    private fun infoRow(label: String, value: String, onClick: (() -> Unit)? = null): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = host.dp(56)
        background = p.surfaceCardDrawable(density, 16f)
        setPadding(host.dp(16), host.dp(10), host.dp(16), host.dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = host.dp(10) }
        addView(mutedText(label.uppercase(Locale.US), 11f).apply { typeface = SwonalFonts.interBold(ctx) },
            LinearLayout.LayoutParams(host.dp(170), ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(TextView(ctx).apply {
            text = value
            textSize = 16f
            typeface = SwonalFonts.interSemiBold(ctx)
            setTextColor(p.textPrimary)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (onClick != null) {
            addView(mutedText("›", 22f))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            PressFeedback.attachSingle(this)
        }
    }

    private fun arrow(label: String, description: String, enabled: Boolean, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 16f
        gravity = Gravity.CENTER
        includeFontPadding = false
        typeface = SwonalFonts.interBold(ctx)
        setTextColor(p.textPrimary)
        background = p.elevatedPillDrawable(density, 10f)
        contentDescription = description
        isClickable = true
        isFocusable = true
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.35f
        layoutParams = LinearLayout.LayoutParams(host.dp(56), host.dp(48))
        setOnClickListener { if (enabled) onClick() }
    }.also { PressFeedback.attachSingle(it) }

    private fun sectionTitle(value: String): TextView = TextView(ctx).apply {
        text = value
        textSize = 20f
        typeface = SwonalFonts.interBlack(ctx)
        setTextColor(p.textPrimary)
        setPadding(0, host.dp(8), 0, host.dp(10))
    }

    private fun loadingText(): TextView = mutedText("Loading…", 14f).apply { setPadding(0, host.dp(8), 0, host.dp(8)) }

    private fun mutedText(value: String, size: Float): TextView = TextView(ctx).apply {
        text = value
        textSize = size
        setTextColor(p.textMuted)
    }

    private fun formatDate(ms: Long, pattern: String): String =
        SimpleDateFormat(pattern, Locale.getDefault()).apply { timeZone = tz }.format(Date(ms))

    private fun weight(lb: Double): String = "${Units.formatCompactWeight(lb, unit)} ${if (Units.isKg(unit)) "kg" else "lb"}"

    private fun formatVolume(lb: Double): String {
        val shown = Units.formatDisplayWeight(lb, unit)
        val label = if (Units.isKg(unit)) "kg" else "lb"
        val number = if (shown >= 1000) String.format(Locale.US, "%,d", Math.round(shown)) else Units.formatCompactWeight(lb, unit)
        return "$number $label"
    }

    private companion object {
        const val TAG = "LifetimeTab"

        fun grouped(n: Int): String = String.format(Locale.US, "%,d", n)

        fun weeks(n: Int) = if (n == 1) "1 week" else "$n weeks"

        fun workoutsLabel(n: Int) = if (n == 1) "1 workout" else "$n workouts"

        fun formatDuration(ms: Long): String {
            val totalMin = ms / 60_000L
            val h = totalMin / 60
            val m = totalMin % 60
            return if (h > 0) String.format(Locale.US, "%,dh %02dm", h, m) else "${m}m"
        }
    }
}
