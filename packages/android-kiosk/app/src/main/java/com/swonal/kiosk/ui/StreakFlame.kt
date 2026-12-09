package com.swonal.kiosk.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.swonal.kiosk.R
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.history.historyWeeklyStreakFor
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.model.User
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * The small flame + "N" on the active lifter's profile pill: their current weekly streak, read with
 * History's own [historyWeeklyStreakFor] (as History's Summary tile does) so the two always agree.
 * Shown only while "Try new History" is on and the streak is at least 1 week. No score on the main screen.
 *
 * The flame is added to the pill after the pills are built ([onPillsRebuilt]) and whenever a new
 * streak arrives ([show]); it never lives in the pill builder, which may also build menu rows.
 */
object StreakFlame {

    /**
     * What the streak depends on. The read uses the lifter, their week start (null = region default)
     * and the time zone [tzId]; [setsLogged] and [day] only trigger a fresh read. [setsLogged] also
     * moves after History edits, deletes and Undo, and after sync pulls (the repository bumps it).
     */
    internal data class Key(
        val lifterId: String,
        val weekStart: Int?,
        val setsLogged: Long,
        val day: Int,
        val tzId: String
    )

    /** The local day key [day] in the time zone [tzId]; a new zone on the same date is a new tick. */
    internal data class DayTick(val day: Int, val tzId: String)

    /** A streak to show for [lifterId] (weeks ≥ 1). */
    internal data class Shown(val lifterId: String, val weeks: Int)

    private const val HOUR_MS = 60L * 60 * 1000
    private const val MIN_TICK_MS = 1_000L

    private const val FLAME_VIEW_TAG = "streak_flame"
    private const val ICON_DP = 14
    private const val ICON_GAP_DP = 3
    private const val MARGIN_START_DP = 8
    private const val TEXT_SP = 12f

    internal fun keyOf(activeUser: User?, setsLogged: Long, tick: DayTick, enabled: Boolean): Key? =
        if (!enabled || activeUser == null) null
        else Key(activeUser.id, activeUser.weekStart, setsLogged, tick.day, tick.tzId)

    internal fun label(weeks: Int): String = weeks.toString()

    internal fun description(weeks: Int): String = "$weeks-week streak"

    /** The flame's tint: the theme's amber (bright on dark, deep on light; ≥ 3:1 on the active pill). */
    internal fun flameColor(palette: SwonalPalette): Int = palette.warningText

    /**
     * How long to wait before checking the local day again: until the next local midnight, but never
     * more than an hour (so a clock or time-zone change is picked up within the hour) and never less
     * than a second (so it never spins).
     */
    internal fun nextTickDelayMs(nowMs: Long, tz: TimeZone): Long {
        val midnight = Calendar.getInstance(tz, Locale.US).apply {
            timeInMillis = nowMs
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return (midnight - nowMs).coerceIn(MIN_TICK_MS, HOUR_MS)
    }

    /**
     * The local day and time zone, again after each local midnight and after a zone change (both
     * picked up within the hour). Repeats of the same day and zone are dropped.
     */
    internal fun dayTicks(
        now: () -> Long = { System.currentTimeMillis() },
        zone: () -> TimeZone = { TimeZone.getDefault() }
    ): Flow<DayTick> = flow {
        while (true) {
            val nowMs = now()
            val tz = zone()
            emit(DayTick(HistoryCalendar.dayKey(nowMs, tz), tz.id))
            delay(nextTickDelayMs(nowMs, tz))
        }
    }.distinctUntilChanged()

    /**
     * Which child of the pills container is the active lifter's pill, from the users the pills were
     * built for: one pill per user, or a single dropdown trigger (the active lifter) with more
     * than two users. Null when there is no active lifter or the layout is not one of those.
     */
    internal fun activePillIndex(childCount: Int, userIds: List<String>, activeId: String?): Int? {
        if (activeId == null) return null
        val index = userIds.indexOf(activeId)
        return when {
            index < 0 -> null
            childCount == userIds.size -> index
            childCount == 1 && userIds.size > 2 -> 0
            else -> null
        }
    }

    /**
     * The flame for each change of lifter, week start, logged-set count, local day, time zone or the switch.
     * Another lifter (or the switch going off) clears it at once, before the new read returns; a
     * refresh for the same lifter keeps the flame until the new value arrives. A new key cancels
     * the running read without waiting for it; collected on one thread (the main thread), a
     * cancelled read then never shows. A failed read hides the flame (never a false number).
     * [initiallyShownFor] is the lifter whose flame is already on screen (from before a stop), so a
     * restart refreshes it in place instead of blinking it off and on.
     */
    internal fun keyStreaks(
        keys: Flow<Key?>,
        initiallyShownFor: String? = null,
        lookup: suspend (Key) -> Int
    ): Flow<Shown?> = channelFlow {
        var shownFor: String? = initiallyShownFor
        var running: Job? = null
        keys.collect { key ->
            running?.cancel()
            if (key == null || key.lifterId != shownFor) {
                shownFor = null
                send(null)
            }
            if (key == null) return@collect
            running = launch {
                val weeks = try {
                    lookup(key)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    0
                }
                ensureActive()
                shownFor = key.lifterId
                send(if (weeks >= 1) Shown(key.lifterId, weeks) else null)
            }
        }
    }.distinctUntilChanged()

    /** The active lifter's streak to show on [container]'s pills; collect right away, in the activity's STARTED scope. */
    internal fun streaks(
        activity: FragmentActivity,
        container: ViewGroup,
        db: SwonalDatabase,
        uiState: StateFlow<KioskUiState>,
        setsLogged: StateFlow<Long>,
        prefs: SwonalPreferences
    ): Flow<Shown?> {
        // The switch is read at start, on resume and when a dialog (Settings) closes; only a flip makes a new key.
        val enabled = rechecks(activity).onStart { emit(Unit) }.map { awardsEnabled(prefs) }
        val keys = keys(uiState.map { it.activeUser }, setsLogged, dayTicks(), enabled)
        return keyStreaks(keys, initiallyShownFor = stateOf(container).shown?.lifterId) { key ->
            read(db, key, System.currentTimeMillis())
        }
    }

    /** The streak for [key], in the key's own time zone, so the key and the read always agree. */
    internal suspend fun read(db: SwonalDatabase, key: Key, nowMs: Long): Int =
        currentWeeks(db, key.lifterId, key.weekStart, nowMs, TimeZone.getTimeZone(key.tzId))

    /**
     * The keys from the active lifter, logged-set count, local day and zone, and switch. Only the
     * lifter's id and week start count (other profile edits don't re-read), and only a flip of the switch.
     */
    internal fun keys(lifter: Flow<User?>, setsLogged: Flow<Long>, days: Flow<DayTick>, enabled: Flow<Boolean>): Flow<Key?> =
        combine(
            lifter.distinctUntilChanged { a, b -> a?.id == b?.id && a?.weekStart == b?.weekStart },
            setsLogged,
            days,
            enabled.distinctUntilChanged()
        ) { user, n, tick, on -> keyOf(user, n, tick, on) }.distinctUntilChanged()

    /**
     * Awards (this streak flame included) are always enabled now that PR #200 made the new History
     * the only History and removed the preview switch.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun awardsEnabled(prefs: SwonalPreferences): Boolean = true

    /**
     * The lifter's current weekly streak exactly as History's Summary counts it, for [weekStart] (the
     * profile's, null = region default). One database read; the read and the week math run on IO.
     */
    internal suspend fun currentWeeks(db: SwonalDatabase, lifterId: String, weekStart: Int?, nowMs: Long, tz: TimeZone): Int =
        withContext(Dispatchers.IO) {
            db.historyWeeklyStreakFor(lifterId, nowMs, tz, HistoryCalendar.resolveWeekStart(weekStart)).current
        }

    /** A signal on every resume and whenever a top-level dialog (e.g. Settings) closes; not a dialog's inner screens. */
    private fun rechecks(activity: FragmentActivity): Flow<Unit> = callbackFlow {
        val fragments = object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentDetached(fm: FragmentManager, f: Fragment) {
                trySend(Unit)
            }
        }
        val resumes = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) trySend(Unit)
        }
        activity.supportFragmentManager.registerFragmentLifecycleCallbacks(fragments, false)
        activity.lifecycle.addObserver(resumes)
        awaitClose {
            activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(fragments)
            activity.lifecycle.removeObserver(resumes)
        }
    }.buffer(Channel.CONFLATED)

    /** What the pills were last built for, and the streak to show; kept on the pills container. */
    private class PillsState {
        var userIds: List<String> = emptyList()
        var activeId: String? = null
        var shown: Shown? = null
    }

    // The tag key must be an app resource id; the flame's own drawable id is unique to this use.
    private fun stateOf(container: ViewGroup): PillsState =
        container.getTag(R.drawable.ic_flame) as? PillsState
            ?: PillsState().also { container.setTag(R.drawable.ic_flame, it) }

    /** Call right after the pills in [container] were rebuilt from [ui]. */
    internal fun onPillsRebuilt(container: ViewGroup, ui: KioskUiState, palette: SwonalPalette) {
        val state = stateOf(container)
        state.userIds = ui.users.map { it.id }
        state.activeId = ui.activeUser?.id
        render(container, state, palette)
    }

    /**
     * Shows [shown] on the active lifter's pill (null: no flame). Called on the main thread by the
     * activity's STARTED-scoped collector, so the activity and its views are alive.
     */
    internal fun show(container: ViewGroup, shown: Shown?, palette: SwonalPalette) {
        val state = stateOf(container)
        state.shown = shown
        render(container, state, palette)
    }

    private fun render(container: ViewGroup, state: PillsState, palette: SwonalPalette) {
        val existing = container.findViewWithTag<TextView>(FLAME_VIEW_TAG)
        // Before the first rebuild activeId is null, so nothing shows; nor for any other lifter.
        val shown = state.shown?.takeIf { it.lifterId == state.activeId }
        val pill = activePillIndex(container.childCount, state.userIds, state.activeId)
            ?.let { container.getChildAt(it) as? LinearLayout }
        if (shown == null || pill == null) {
            (existing?.parent as? ViewGroup)?.removeView(existing)
            return
        }
        val flame = if (existing != null && existing.parent === pill) {
            existing
        } else {
            (existing?.parent as? ViewGroup)?.removeView(existing)
            newFlameView(pill.context).also { pill.addView(it) }
        }
        val text = label(shown.weeks)
        if (flame.text?.toString() != text) flame.text = text
        flame.contentDescription = description(shown.weeks)
        flame.setTextColor(palette.textPrimary)
        flame.compoundDrawablesRelative[0]?.setTint(flameColor(palette))
    }

    private fun newFlameView(context: Context): TextView {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val icon = ContextCompat.getDrawable(context, R.drawable.ic_flame)?.mutate()?.apply {
            setBounds(0, 0, dp(ICON_DP), dp(ICON_DP))
        }
        return TextView(context).apply {
            tag = FLAME_VIEW_TAG
            textSize = TEXT_SP
            typeface = SwonalFonts.interBold(context)
            maxLines = 1
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(ICON_GAP_DP)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(MARGIN_START_DP) }
        }
    }
}
