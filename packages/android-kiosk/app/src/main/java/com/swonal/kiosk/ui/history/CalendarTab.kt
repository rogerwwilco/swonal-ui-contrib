package com.swonal.kiosk.ui.history

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.format.DateFormat
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.db.history.CalendarDay
import com.swonal.kiosk.db.history.CalendarMonth
import com.swonal.kiosk.db.history.CalendarShading
import com.swonal.kiosk.db.history.WorkoutSummary
import com.swonal.kiosk.db.history.calendarMonth
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormatSymbols
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Calendar tab (design §5): a month grid starting on the lifter's week start, today highlighted,
 * future days greyed, workout days shaded by volume, and days with an award earned marked with a
 * medal ([CalendarAwardMedals]). Tapping a day with one workout opens it; with several, a short
 * list opens over the grid. The list lives inside the History screen's own view, so it closes
 * together with History when weight engages (WEIGHT OFF rule) — it is never a separate window that
 * could outlive the screen.
 */
class CalendarTab : HistoryPage {
    override val title: String = "Calendar"

    /** Any instant in the month shown; null = the current month. Kept across tab and lifter switches. */
    private var monthAnchorMs: Long? = null

    /** The calendar's scroll position, so Back from a workout returns to the same place. */
    private var scrollY = 0

    /** Award medals already read, per lifter (CalendarAwardMedals.kt). */
    private val awardCache = CalendarAwardCache()

    override fun createView(host: HistoryHost, lifterId: String): View = CalendarView(host, lifterId).root

    private inner class CalendarView(private val host: HistoryHost, private val lifterId: String) {
        private val ctx = host.context
        private val p = host.palette
        private val density = ctx.resources.displayMetrics.density
        private val tz: TimeZone = TimeZone.getDefault()
        private val user = host.repo.uiStateFlow.value.users.firstOrNull { it.id == lifterId }
        private val weekStart = HistoryCalendar.resolveWeekStart(user?.weekStart)
        private val unit = user?.weightUnit ?: host.repo.uiStateFlow.value.activeUnit

        val root = FrameLayout(ctx).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        private val monthTitle = text("", 22f, SwonalFonts.interBlack(ctx), p.textPrimary)
        private val prevBtn = button("‹") { step(-1) }
        private val nextBtn = button("›") { step(1) }
        private val todayBtn = button("Today") { monthAnchorMs = null; load() }
        private val grid = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        private val footnote = text("", 13f, null, p.textMuted)
        private var overlay: View? = null
        private val scroller = ScrollView(ctx).apply {
            // View.setOnScrollChangeListener is API 23, the kiosk's minSdk.
            setOnScrollChangeListener { _, _, y, _, _ -> this@CalendarTab.scrollY = y }
        }
        private val restoreScrollY = this@CalendarTab.scrollY

        /** Bumped on every load so a slow, stale result never paints over a newer month. */
        private var loadToken = 0

        /** The load whose month the grid shows; taps are ignored until it matches [loadToken]. */
        private var renderedToken = 0

        /** The local date the last load took as today (outline, future days, month arrows). */
        private var shownDayKey = 0

        private val medals = CalendarAwardMedals(host, lifterId, tz, weekStart, awardCache) { root.parent != null }

        init {
            val column = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(24))
            }
            column.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(prevBtn, LinearLayout.LayoutParams(host.dp(64), host.dp(56)))
                addView(monthTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = host.dp(12); marginEnd = host.dp(12)
                })
                addView(todayBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(56)).apply { marginEnd = host.dp(10) })
                addView(nextBtn, LinearLayout.LayoutParams(host.dp(64), host.dp(56)))
            })
            column.addView(weekdayHeader(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = host.dp(16)
            })
            column.addView(grid)
            column.addView(footnote, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = host.dp(12)
            })
            root.addView(scroller.apply { addView(column) })
            load()
            // Left open past midnight, redraw for the new today; the page scope stops this with the page.
            host.scope.launch { CalendarGrid.refreshOnNewDay(tz, System::currentTimeMillis, { shownDayKey }) { load() } }
        }

        private fun step(months: Int) {
            val c = Calendar.getInstance(tz, Locale.US).apply {
                timeInMillis = HistoryCalendar.startOfMonth(monthAnchorMs ?: System.currentTimeMillis(), tz)
                add(Calendar.MONTH, months)
            }
            monthAnchorMs = c.timeInMillis
            load()
        }

        private fun load() {
            closeOverlay()
            // The old month stays visible (no layout jump) but dimmed and inert until the new one renders.
            grid.alpha = 0.4f
            val now = System.currentTimeMillis()
            shownDayKey = HistoryCalendar.dayKey(now, tz)
            val anchor = monthAnchorMs ?: now
            val thisMonth = HistoryCalendar.startOfMonth(now, tz)
            val shownMonth = HistoryCalendar.startOfMonth(anchor, tz)
            monthTitle.text = SimpleDateFormat(DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMMMyyyy"), Locale.getDefault())
                .apply { timeZone = tz }.format(Date(shownMonth))
            // No point paging into months that haven't happened.
            setEnabled(nextBtn, shownMonth < thisMonth)
            setEnabled(todayBtn, shownMonth != thisMonth)
            val token = ++loadToken
            host.scope.launch {
                // calendarMonth's queries run on Dispatchers.IO (withDb); the result is posted back here.
                val month = try {
                    host.repo.localDb.calendarMonth(lifterId, anchor, now, tz)
                } catch (e: CancellationException) {
                    throw e // History closed: stop, don't treat it as a load failure
                } catch (e: Exception) {
                    null
                }
                // A lifter or tab switch removes this view; its late result is dropped.
                if (token != loadToken || root.parent == null) return@launch
                renderGrid(month, shownMonth, now)
                if (month != null) medals.refresh(now)
                val firstRender = renderedToken == 0
                renderedToken = token
                grid.alpha = 1f
                // Back to this tab (or a new lifter): put the calendar where it was once the grid has its height.
                if (firstRender && restoreScrollY > 0) scroller.post { scroller.scrollTo(0, restoreScrollY) }
            }
        }

        private fun weekdayHeader(): View = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            val names = DateFormatSymbols.getInstance(Locale.getDefault()).shortWeekdays
            for (i in 0 until 7) {
                val dow = (weekStart - 1 + i) % 7 + 1
                addView(text(names[dow], 13f, SwonalFonts.interBold(ctx), p.textMuted).apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }

        private fun renderGrid(month: CalendarMonth?, shownMonth: Long, now: Long) {
            grid.removeAllViews()
            medals.forgetCells()
            val todayKey = HistoryCalendar.dayKey(now, tz)
            val cells = CalendarGrid.cells(shownMonth, tz, weekStart)
            for (week in cells.chunked(7)) {
                val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                for (dayKey in week) {
                    row.addView(dayCell(dayKey, month?.days?.get(dayKey), todayKey),
                        LinearLayout.LayoutParams(0, host.dp(76), 1f).apply { setMargins(host.dp(3), host.dp(3), host.dp(3), host.dp(3)) })
                }
                grid.addView(row)
            }
            footnote.text = CalendarGrid.footnote(month)
        }

        private fun dayCell(dayKey: Int?, day: CalendarDay?, todayKey: Int): View {
            if (dayKey == null) return View(ctx)
            val isToday = dayKey == todayKey
            val isFuture = dayKey > todayKey
            val level = day?.level ?: 0
            val label = text((dayKey % 100).toString(), 18f,
                if (isToday || level > 0) SwonalFonts.interExtraBold(ctx) else SwonalFonts.interBold(ctx),
                if (level == CalendarShading.LEVELS) p.accentTextColor else p.textPrimary)
            label.gravity = Gravity.CENTER
            label.background = GradientDrawable().apply {
                cornerRadius = 12f * density
                setColor(if (level > 0) shade(level) else p.bgElevated)
                if (isToday) setStroke((3f * density).toInt(), p.accentPrimary)
            }
            if (isFuture) label.alpha = 0.35f
            if (day != null) {
                val date = SimpleDateFormat(DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEMMMMd"), Locale.getDefault())
                    .apply { timeZone = tz }.format(Date(day.workouts[0].startMs))
                val n = day.workouts.size
                label.contentDescription = "$date, $n ${if (n == 1) "workout" else "workouts"}"
                label.isClickable = true
                label.isFocusable = true
                label.setOnClickListener { openDay(day) }
            }
            medals.attach(label, dayKey, todayKey, hasWorkout = day != null)
            return label
        }

        /** The accent at four strengths; level 4 is the full accent. */
        private fun shade(level: Int): Int {
            val alpha = when (level) { 1 -> 0.25f; 2 -> 0.45f; 3 -> 0.7f; else -> 1f }
            val a = p.accentPrimary
            return Color.argb((alpha * 255).toInt(), Color.red(a), Color.green(a), Color.blue(a))
        }

        private fun openDay(day: CalendarDay) {
            if (renderedToken != loadToken) return // a tap on the previous month while the next one loads
            if (day.workouts.size == 1) {
                host.navigator.openWorkout(day.workouts[0].sessionId)
                return
            }
            closeOverlay()
            val panel = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = p.surfaceCardDrawable(density)
                setPadding(host.dp(20), host.dp(20), host.dp(20), host.dp(20))
                isClickable = true // taps on the panel don't fall through to the scrim
            }
            val dateLabel = SimpleDateFormat(DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEMMMMd"), Locale.getDefault())
                .apply { timeZone = tz }.format(Date(day.workouts[0].startMs))
            panel.addView(text("$dateLabel · ${day.workouts.size} workouts", 18f, SwonalFonts.interBlack(ctx), p.textPrimary))
            val rows = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            day.workouts.forEach { w ->
                rows.addView(workoutRow(w), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = host.dp(10)
                })
            }
            // Many workouts scroll inside the panel; capped so the title and Close always stay on screen.
            val maxRowsHeight = (root.height * 0.6f).toInt().coerceAtLeast(host.dp(240))
            panel.addView(object : ScrollView(ctx) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxRowsHeight, View.MeasureSpec.AT_MOST))
                }
            }.apply { addView(rows) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            panel.addView(button("Close") { closeOverlay() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, host.dp(52)).apply {
                topMargin = host.dp(16)
            })
            val scrim = object : FrameLayout(ctx) {
                // Intercept Back for the scrim and every focused descendant (workout rows, Close button)
                // so Back closes only this day picker rather than dismissing all of History.
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                        if (event.action == KeyEvent.ACTION_UP) closeOverlay()
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }
            }.apply {
                setBackgroundColor(Color.argb(140, 0, 0, 0))
                isClickable = true
                setOnClickListener { closeOverlay() }
                isFocusable = true
                isFocusableInTouchMode = true
                addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                    setMargins(host.dp(48), host.dp(24), host.dp(48), host.dp(24))
                })
            }
            overlay = scrim
            root.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            scrim.requestFocus()
        }

        private fun workoutRow(w: WorkoutSummary): View {
            val time = DateFormat.getTimeFormat(ctx).apply { timeZone = tz }.format(Date(w.startMs))
            val volume = NumberFormat.getIntegerInstance().format(Units.formatDisplayWeight(w.volumeLb, unit).toLong())
            val unitLabel = if (Units.isKg(unit)) "kg" else "lb"
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = p.elevatedPillDrawable(density, 14f)
                setPadding(host.dp(16), host.dp(12), host.dp(16), host.dp(12))
                minimumHeight = host.dp(56)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    closeOverlay()
                    host.navigator.openWorkout(w.sessionId)
                }
                addView(text("$time · ${w.routineName ?: "Free Lift"}", 16f, SwonalFonts.interBold(ctx), p.textPrimary))
                addView(text("${w.sets} sets · $volume $unitLabel", 13f, null, p.textMuted))
            }
        }

        private fun closeOverlay() {
            overlay?.let { root.removeView(it) }
            overlay = null
        }

        private fun text(value: String, sizeSp: Float, face: Typeface?, color: Int) = TextView(ctx).apply {
            text = value
            textSize = sizeSp
            face?.let { typeface = it }
            setTextColor(color)
        }

        private fun button(label: String, onClick: () -> Unit) = TextView(ctx).apply {
            text = label
            textSize = 18f
            typeface = SwonalFonts.interBold(ctx)
            gravity = Gravity.CENTER
            setTextColor(p.textPrimary)
            setPadding(host.dp(18), 0, host.dp(18), 0)
            background = p.elevatedPillDrawable(density, 14f)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        private fun setEnabled(v: View, enabled: Boolean) {
            v.isEnabled = enabled
            v.alpha = if (enabled) 1f else 0.35f
        }
    }
}

/** Month grid layout and text (pure, unit-tested). */
internal object CalendarGrid {
    /** How often a shown calendar checks whether the local date has moved on. */
    const val DAY_CHECK_MS = 60_000L

    /**
     * Calls [reload] whenever the local date by [clock] differs from the day the calendar was drawn
     * for ([shownDayKey]), checking every [DAY_CHECK_MS]. Polls the wall clock, so a clock
     * correction is picked up too. Runs until its scope is cancelled.
     */
    suspend fun refreshOnNewDay(tz: TimeZone, clock: () -> Long, shownDayKey: () -> Int, reload: () -> Unit) {
        while (true) {
            delay(DAY_CHECK_MS)
            if (HistoryCalendar.dayKey(clock(), tz) != shownDayKey()) reload()
        }
    }

    /** The line under the grid: load failure, empty month, or how (or why not) days are shaded. */
    fun footnote(month: CalendarMonth?): String {
        val days = CalendarShading.BASELINE_DAYS
        return when {
            month == null -> "Couldn't load this month."
            month.days.isEmpty() -> "No workouts this month."
            month.graded -> "Darker days had more volume than your usual day over the last $days days."
            month.baselineDays < CalendarShading.MIN_BASELINE_DAYS ->
                "Shading by volume starts once you have a few more workouts in the last $days days."
            else -> "Your workout days over the last $days days all had the same volume, so they share one shade."
        }
    }

    /**
     * The grid cells for the month starting at [monthStartMs], whole weeks starting on [weekStart]:
     * day keys for the month's days, null for the padding before the 1st and after the last day.
     */
    fun cells(monthStartMs: Long, tz: TimeZone, weekStart: Int): List<Int?> {
        val c = Calendar.getInstance(tz, Locale.US).apply { timeInMillis = monthStartMs }
        val lead = (c.get(Calendar.DAY_OF_WEEK) - weekStart + 7) % 7
        val days = c.getActualMaximum(Calendar.DAY_OF_MONTH)
        val base = c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100
        val out = ArrayList<Int?>()
        repeat(lead) { out += null }
        for (d in 1..days) out += base + d
        while (out.size % 7 != 0) out += null
        return out
    }
}
