package com.swonal.kiosk.ui.history

import android.content.Context
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.swonal.kiosk.db.history.ExerciseComparison
import com.swonal.kiosk.db.history.HistorySet
import com.swonal.kiosk.db.history.Trend
import com.swonal.kiosk.db.history.WorkoutDetail
import com.swonal.kiosk.db.history.WorkoutDetailExercise
import com.swonal.kiosk.db.history.WorkoutDetailRules
import com.swonal.kiosk.db.history.workoutDetail
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.swonal.kiosk.ui.history.WorkoutDetailFormat.compact
import com.swonal.kiosk.ui.history.WorkoutDetailFormat.formatDuration
import com.swonal.kiosk.ui.history.WorkoutDetailFormat.formatVolume
import com.swonal.kiosk.ui.history.WorkoutDetailFormat.full
import com.swonal.kiosk.ui.history.WorkoutDetailFormat.joinNames
import com.swonal.kiosk.ui.history.WorkoutDetailFormat.unitLabel
import kotlin.math.roundToLong

/**
 * Workout sub-screen (design §7): header with the workout's totals, then one card per exercise in
 * the order done. Only the selected lifter's sets show, so a partner workout is labelled as one.
 * Edit/delete controls (design §13) sit after the title and at the end of each set row; a workout
 * in progress (or a locked kiosk) shows none. After a change the page is rebuilt at
 * the same scroll position ([ScrollMemory]).
 */
class WorkoutDetailScreen(private val sessionId: String) : HistoryPage {
    override val title: String = "Workout"

    private companion object {
        const val TAG = "WorkoutDetail"
    }

    /** This page lives on the back stack, so Back from an exercise returns to where the lifter had scrolled. */
    private val scroll = ScrollMemory()
    private val awards = WorkoutAwardsCard()

    override fun createView(host: HistoryHost, lifterId: String): View {
        val ctx = host.context
        scroll.beginView()
        val scroller = ScrollView(ctx)
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(host.dp(24), host.dp(8), host.dp(24), host.dp(32))
        }
        body.addView(message(host, "Loading…"))
        host.scope.launch {
            val detail = try {
                withContext(Dispatchers.IO) { host.repo.localDb.workoutDetail(sessionId, lifterId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't load workout detail", e)
                body.removeAllViews()
                body.addView(message(host, "Couldn't load this workout."))
                return@launch
            }
            body.removeAllViews()
            if (detail == null) {
                body.addView(message(host, "This workout has no sets for this lifter."))
                return@launch
            }
            val ui = host.repo.uiStateFlow.value
            val unit = ui.users.firstOrNull { it.id == lifterId }?.weightUnit ?: ui.activeUnit
            val active = ui.sessionState.activeSessionId == sessionId
            val editable = HistoryEditGate(ui.authRequired, ui.sessionState.activeSessionId).canEdit(sessionId)
            body.addView(header(host, detail, unit, editable, active))
            detail.exercises.forEach { body.addView(exerciseCard(host, it, unit, editable)) }
            awards.attach(host, body, sessionId, lifterId, active)
            // After layout, so the content is tall enough to scroll back to where it was.
            scroller.post { scroller.scrollTo(0, scroll.restoreTarget()); scroll.restored() }
        }
        return scroller.apply {
            isFillViewport = true
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(body)
            setOnScrollChangeListener { _, _, y, _, _ -> scroll.onScrolled(y) }
        }
    }

    private fun header(host: HistoryHost, detail: WorkoutDetail, unit: String, editable: Boolean, active: Boolean): View {
        val ctx = host.context
        val p = host.palette
        val s = detail.summary
        return card(host, p.surfaceCardDrawable(density(ctx))).apply {
            val started = Date(s.startMs)
            val date = SimpleDateFormat("EEEE, MMM d, yyyy", Locale.getDefault()).format(started)
            // Title row, then the workout's delete action.
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(text(ctx, s.routineName ?: "Free Lift", 24f, SwonalFonts.interBlack(ctx), p.textPrimary).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (editable) {
                    addView(actionButton(host, "Delete workout", destructive = true, description = "Delete this workout") {
                        val partners = if (detail.partnerNames.isEmpty()) "" else ", ${joinNames(detail.partnerNames)}'s included"
                        val name = s.routineName ?: "Free Lift"
                        host.showDialog(
                            HistoryDeleteDialog.forWorkout(sessionId, "$name · $date. Every set in it is deleted$partners."),
                            HistoryDeleteDialog.TAG
                        )
                    })
                }
            })
            addView(text(ctx, "$date · ${DateFormat.getTimeFormat(ctx).format(started)}", 15f, SwonalFonts.interSemiBold(ctx), p.textMuted).apply {
                setPadding(0, host.dp(4), 0, 0)
            })
            if (detail.partnerNames.isNotEmpty()) {
                addView(text(ctx, "Partner workout with ${joinNames(detail.partnerNames)}", 14f, SwonalFonts.interBold(ctx), p.accentPrimary).apply {
                    setPadding(0, host.dp(6), 0, 0)
                })
            }
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, host.dp(16), 0, 0)
                addView(stat(host, "Duration", (if (s.approximate) "~" else "") + formatDuration(s.durationMs)))
                addView(stat(host, "Volume", "${formatVolume(s.volumeLb, unit)} ${unitLabel(unit)}"))
                addView(stat(host, "Sets", s.sets.toString()))
                addView(stat(host, "PRs", detail.prCount.toString()))
            })
            if (active) {
                addView(text(ctx, "In progress: finish this workout to edit it.", 14f, SwonalFonts.interSemiBold(ctx), p.textMuted).apply {
                    setPadding(0, host.dp(12), 0, 0)
                })
            }
        }
    }

    private fun stat(host: HistoryHost, label: String, value: String): View {
        val ctx = host.context
        val p = host.palette
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(text(ctx, value, 20f, SwonalFonts.monoBold(ctx), p.textPrimary).apply { fontFeatureSettings = "tnum" })
            addView(text(ctx, label.uppercase(Locale.getDefault()), 11f, SwonalFonts.interBold(ctx), p.textMuted))
        }
    }

    private fun exerciseCard(host: HistoryHost, ex: WorkoutDetailExercise, unit: String, editable: Boolean): View {
        val ctx = host.context
        val p = host.palette
        return card(host, p.elevatedPillDrawable(density(ctx), 18f, interactive = true)).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { host.navigator.openExercise(ex.exerciseId) }
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = host.dp(48)
                addView(text(ctx, ex.name ?: "Unknown exercise", 18f, SwonalFonts.interExtraBold(ctx), p.textPrimary).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (ex.firstTime) addView(tag(host, "FIRST TIME", p.accentMutedDrawable(density(ctx), 8f, interactive = false), p.textPrimary))
                addView(text(ctx, "›", 26f, SwonalFonts.interBold(ctx), p.textMuted).apply { setPadding(host.dp(12), 0, 0, 0) })
            })
            ex.comparison?.let { cmp -> ex.best?.let { addView(comparisonLine(host, cmp, it.weightLb, it.reps, ex.bodyweight, unit)) } }
            ex.sets.forEachIndexed { i, set -> addView(setRow(host, i + 1, set, ex, unit, editable)) }
        }
    }

    private fun comparisonLine(
        host: HistoryHost,
        cmp: ExerciseComparison,
        todayWeight: Double,
        todayReps: Int,
        bodyweight: Boolean,
        unit: String
    ): View {
        val ctx = host.context
        val p = host.palette
        val (arrow, color) = when (cmp.trend) {
            Trend.UP -> "▲" to p.successText
            Trend.SAME -> "=" to p.textMuted
            Trend.DOWN -> "▼" to p.warningText
        }
        val last = compact(cmp.last.weightLb, cmp.last.reps, bodyweight, unit)
        val today = compact(todayWeight, todayReps, bodyweight, unit)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, host.dp(2), 0, host.dp(8))
            addView(text(ctx, "Last: $last → Today: $today ", 14f, SwonalFonts.monoMedium(ctx), p.textMuted))
            addView(text(ctx, arrow, 14f, SwonalFonts.monoBold(ctx), color))
        }
    }

    private fun setRow(host: HistoryHost, index: Int, set: HistorySet, ex: WorkoutDetailExercise, unit: String, editable: Boolean): View {
        val ctx = host.context
        val p = host.palette
        val d = density(ctx)
        val isBest = set.id == ex.best?.setId
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = host.dp(44)
            setPadding(host.dp(12), host.dp(4), host.dp(12), host.dp(4))
            if (isBest) background = p.accentMutedDrawable(d, 10f, interactive = false)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = host.dp(4) }
            addView(text(ctx, "Set $index", 13f, SwonalFonts.monoMedium(ctx), p.textMuted).apply {
                layoutParams = LinearLayout.LayoutParams(host.dp(64), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            addView(text(ctx, full(set.weightLb, set.reps, ex.bodyweight, unit), 17f, SwonalFonts.monoBold(ctx), p.textPrimary).apply {
                fontFeatureSettings = "tnum"
            })
            WorkoutDetailRules.modeTag(set.mode)?.let { addView(tag(host, it, p.elevatedPillDrawable(d, 8f, interactive = false), p.textMuted)) }
            if (isBest) addView(tag(host, "BEST", null, p.textPrimary))
            if (set.id in ex.prSetIds) addView(tag(host, "PR", p.successPillDrawable(d, 8f, interactive = false), p.successText))
            addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            if (editable) {
                val label = "${ex.name ?: "Unknown exercise"} · Set $index"
                addView(actionButton(host, "Edit", destructive = false, description = "Edit set $index") {
                    host.showDialog(
                        SetEditDialog.newInstance(set.id, set.weightLb, set.reps, ex.bodyweight, unit, label),
                        SetEditDialog.TAG
                    )
                })
                addView(actionButton(host, "Delete", destructive = true, description = "Delete set $index") {
                    host.showDialog(
                        HistoryDeleteDialog.forSet(set.id, "$label · ${full(set.weightLb, set.reps, ex.bodyweight, unit)}"),
                        HistoryDeleteDialog.TAG
                    )
                })
            }
        }
    }

    /** A 48dp-tall action pill. */
    private fun actionButton(host: HistoryHost, label: String, destructive: Boolean, description: String, onClick: () -> Unit): View {
        val ctx = host.context
        val p = host.palette
        val d = density(ctx)
        return text(ctx, label, 14f, SwonalFonts.interExtraBold(ctx), if (destructive) p.criticalText else p.textPrimary).apply {
            gravity = Gravity.CENTER
            background = if (destructive) p.criticalBannerDrawable(d, 10f, interactive = true) else p.elevatedPillDrawable(d, 10f)
            setPadding(host.dp(16), 0, host.dp(16), 0)
            minimumWidth = host.dp(64)
            isClickable = true
            isFocusable = true
            contentDescription = description
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, host.dp(48))
                .apply { marginStart = host.dp(8) }
        }
    }

    private fun card(host: HistoryHost, bg: android.graphics.drawable.Drawable) = LinearLayout(host.context).apply {
        orientation = LinearLayout.VERTICAL
        background = bg
        setPadding(host.dp(20), host.dp(16), host.dp(20), host.dp(16))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = host.dp(14) }
    }

    private fun tag(host: HistoryHost, label: String, bg: android.graphics.drawable.Drawable?, color: Int): View =
        text(host.context, label, 11f, SwonalFonts.interExtraBold(host.context), color).apply {
            if (bg != null) background = bg
            setPadding(host.dp(8), host.dp(3), host.dp(8), host.dp(3))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = host.dp(8) }
        }

    private fun message(host: HistoryHost, msg: String): View =
        text(host.context, msg, 15f, SwonalFonts.interSemiBold(host.context), host.palette.textMuted).apply {
            gravity = Gravity.CENTER
            setPadding(0, host.dp(48), 0, host.dp(48))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    private fun text(ctx: Context, value: String, size: Float, face: android.graphics.Typeface, color: Int) = TextView(ctx).apply {
        text = value
        textSize = size
        typeface = face
        includeFontPadding = false
        setTextColor(color)
    }

    private fun density(ctx: Context): Float = ctx.resources.displayMetrics.density
}

/** Pure text formatting for the workout detail screen (unit-tested). */
internal object WorkoutDetailFormat {
    fun unitLabel(unit: String): String = if (Units.isKg(unit)) "kg" else "lb"

    /** "65 lb × 10", or "15 reps" for bodyweight. */
    fun full(weightLb: Double, reps: Int, bodyweight: Boolean, unit: String): String =
        if (bodyweight) "$reps reps" else "${Units.formatCompactWeight(weightLb, unit)} ${unitLabel(unit)} × $reps"

    /** "65×10" as in the comparison line, or "15 reps" for bodyweight. */
    fun compact(weightLb: Double, reps: Int, bodyweight: Boolean, unit: String): String =
        if (bodyweight) "$reps reps" else "${Units.formatCompactWeight(weightLb, unit)}×$reps"

    /** Volume in the lifter's unit with thousands separators. */
    fun formatVolume(volumeLb: Double, unit: String): String {
        val value = if (Units.isKg(unit)) volumeLb * Units.LB_TO_KG else volumeLb
        return String.format(Locale.US, "%,d", value.roundToLong())
    }

    /** "45 min" or "1h 05m". */
    fun formatDuration(durationMs: Long): String {
        val totalMin = (durationMs.coerceAtLeast(0L) + 30_000L) / 60_000L
        return if (totalMin < 60) "$totalMin min" else String.format(Locale.US, "%dh %02dm", totalMin / 60, totalMin % 60)
    }

    /** "Taylor", "Taylor and Sam", "Taylor, Sam and Jo". */
    fun joinNames(names: List<String>): String =
        if (names.size <= 1) names.joinToString() else names.dropLast(1).joinToString(", ") + " and " + names.last()
}

/**
 * The scroll offset of a page that is rebuilt when shown again. While a rebuilt view is still loading
 * (and too short to scroll), its scroll events don't overwrite the offset waiting to be restored.
 */
internal class ScrollMemory {
    var y: Int = 0
        private set
    private var restoring = false

    /** A new view was built: hold [y] until [restored]. */
    fun beginView() {
        restoring = true
    }

    fun restoreTarget(): Int = y

    fun restored() {
        restoring = false
    }

    fun onScrolled(newY: Int) {
        if (!restoring) y = newY
    }
}
