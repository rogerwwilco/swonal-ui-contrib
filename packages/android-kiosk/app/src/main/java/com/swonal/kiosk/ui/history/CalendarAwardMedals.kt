package com.swonal.kiosk.ui.history

import android.graphics.PorterDuff
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import com.swonal.kiosk.R
import com.swonal.kiosk.db.achievements.awardsFor
import com.swonal.kiosk.theme.AwardColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.TimeZone

/**
 * The Calendar tab's award reads, one per lifter, kept on the tab (it lives as long as History) so a
 * calendar shown again with nothing changed (a tab switch, a switch back to a lifter, Back from a
 * workout) reuses its medals without a read while the [CalendarAwardMarks.Key] still holds and the read
 * hasn't expired ([CalendarAwardMarks.isExpired]). An edit or Undo bumps `setsLoggedFlow` before
 * History re-renders, so it reads again.
 */
internal class CalendarAwardCache {
    /** One lifter's read: its key, the "now" it was made for, and its awards per day. */
    class Entry(val key: CalendarAwardMarks.Key, val readAtMs: Long, val marks: Map<Int, Int>)

    private val byLifter = HashMap<String, Entry>()

    /** The read for [key], or null when there is none or it expired at [nowMs]. */
    fun entryFor(key: CalendarAwardMarks.Key, nowMs: Long): Entry? =
        byLifter[key.lifterId]?.takeIf { it.key == key && !CalendarAwardMarks.isExpired(it.readAtMs, nowMs) }

    /** Replaces the lifter's entry with the read for [key] made at [readAtMs]. */
    fun store(key: CalendarAwardMarks.Key, readAtMs: Long, marks: Map<Int, Int>) {
        byLifter[key.lifterId] = Entry(key, readAtMs, marks)
    }
}

/**
 * Award medals on one calendar view's day cells: a small gold medal on a chip in the top-end corner
 * of each past or current day where the lifter earned an award ([CalendarAwardMarks]), and the
 * award count after the day's TalkBack description. Volume shading, the today ring, future dimming
 * and taps stay the grid's; the cell's size doesn't change (the medal is a layer of its background).
 *
 * The grid registers its workout days ([attach]) and calls [refresh] once it has rendered. [refresh]
 * reads [awardsFor] only when the key changed or the marks shown expired, and [cache] has no
 * unexpired result for the key, on Dispatchers.IO in the page's scope. It starts after the grid's own
 * read, so the grid it follows never waits for it (a later load, such as a quick month step, can wait
 * for the database lock while it reads). A result lands only while it is the latest read (its key is
 * still the wanted one and its time is [readAtMs]) and the view is still shown ([isShown]). A replaced
 * page (tab, lifter, workout opened) cancels the read with its scope; its result is not cached, so the
 * next calendar for that key reads again. A failed read leaves the days without medals and this view
 * doesn't retry it for the same key until it expires, so month steps within the hour don't read
 * again; a new view does. After an expiry the rebuilt grid shows no medals until the new read lands,
 * as on a first load.
 */
internal class CalendarAwardMedals(
    private val host: HistoryHost,
    private val lifterId: String,
    private val tz: TimeZone,
    private val weekStart: Int,
    private val cache: CalendarAwardCache,
    private val isShown: () -> Boolean
) {
    /** A workout day of the grid shown, as the grid built it; cells start without a medal. */
    private class Cell(val view: View, val dayKey: Int, val todayKey: Int, val description: CharSequence?, val background: Drawable) {
        var marked = false
    }

    private val cells = ArrayList<Cell>()

    /** The key of the marks shown or being read; null before the first [refresh]. */
    private var wantedKey: CalendarAwardMarks.Key? = null

    /** Awards per day for [wantedKey]; null while reading or after a failed read (no medals). */
    private var marks: Map<Int, Int>? = null

    /** The "now" of the read behind [marks] (or of the read running or failed for [wantedKey]). */
    private var readAtMs = 0L

    /** The grid is about to be rebuilt: its old cells are gone. */
    fun forgetCells() {
        cells.clear()
    }

    /**
     * Registers a day cell the grid just built, with its description and background as the grid made
     * them; [refresh] marks it. Days without a workout never get a medal.
     */
    fun attach(cell: View, dayKey: Int, todayKey: Int, hasWorkout: Boolean) {
        if (!hasWorkout) return
        val background = cell.background ?: return
        cells += Cell(cell, dayKey, todayKey, cell.contentDescription, background)
    }

    /** After the grid rendered for [nowMs]: shows the marks for the current key, reading them if needed. */
    fun refresh(nowMs: Long) {
        val key = CalendarAwardMarks.key(lifterId, weekStart, host.repo.setsLoggedFlow.value, nowMs, tz)
        if (key != wantedKey || CalendarAwardMarks.isExpired(readAtMs, nowMs)) {
            wantedKey = key
            val cached = cache.entryFor(key, nowMs)
            marks = cached?.marks
            readAtMs = cached?.readAtMs ?: nowMs
            if (cached == null) read(key, nowMs)
        }
        cells.forEach(::showMarks)
    }

    private fun read(key: CalendarAwardMarks.Key, nowMs: Long) {
        val db = host.repo.localDb
        host.scope.launch {
            // awardsFor already returns null on failure; the catch also covers byDay, so nothing here
            // can crash History.
            val read = try {
                withContext(Dispatchers.IO) { db.awardsFor(lifterId, nowMs, tz)?.let { CalendarAwardMarks.byDay(it, tz) } }
            } catch (e: CancellationException) {
                throw e // History closed or the page was replaced: stop
            } catch (_: Exception) {
                null
            }
            // Null (failed or no lifter): no medals. A newer key, a newer read for the same key (after
            // an expiry) or a removed view drops a late result.
            if (read == null || key != wantedKey || nowMs != readAtMs || !isShown()) return@launch
            cache.store(key, nowMs, read)
            marks = read
            cells.forEach(::showMarks)
        }
    }

    /**
     * Gives [cell] its medal and spoken count. Marks only ever arrive for cells without one: [marks]
     * changes in [refresh], right after the grid built new cells, or when the latest read lands while it
     * was null.
     */
    private fun showMarks(cell: Cell) {
        val count = CalendarAwardMarks.medalCount(marks, cell.dayKey, cell.todayKey)
        cell.view.contentDescription = cell.description?.let { "$it${CalendarAwardMarks.spokenSuffix(count)}" }
        if (count == 0 || cell.marked) return
        cell.view.background = withMedal(cell.background)
        cell.marked = true
    }

    /**
     * [base] with the medal on top in the top-end corner, on an opaque chip in an empty day's colour
     * ringed in award gold, so it reads the same on every shading level and inside the today ring.
     * The medal is drawn in greys and multiplied by gold, as its drawable intends: [AwardColors.goldInk],
     * which is plain [AwardColors.GOLD] on dark and darkened for contrast on light (AGENTS.md §4), since
     * plain gold on the light chip is too faint at this size.
     */
    private fun withMedal(base: Drawable): Drawable {
        val medal = AppCompatResources.getDrawable(host.context, R.drawable.ic_award_medal)?.mutate() ?: return base
        val p = host.palette
        val gold = AwardColors.goldInk(p.isDark)
        medal.setTint(gold)
        medal.setTintMode(PorterDuff.Mode.MULTIPLY)
        val chip = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            // bgElevated is translucent: settle it on the canvas so shading never shows through.
            setColor(ColorUtils.compositeColors(p.bgElevated, p.bgCanvas))
            setStroke(host.dp(CHIP_STROKE_DP), gold)
        }
        return LayerDrawable(arrayOf(base, chip, medal)).apply {
            corner(CHIP_LAYER, CHIP_DP, CORNER_INSET_DP)
            corner(MEDAL_LAYER, MEDAL_DP, CORNER_INSET_DP + (CHIP_DP - MEDAL_DP) / 2)
        }
    }

    /** A [sizeDp] square layer in the top-end corner, [insetDp] in from both edges (API 23 layer gravity). */
    private fun LayerDrawable.corner(index: Int, sizeDp: Int, insetDp: Int) {
        setLayerGravity(index, Gravity.TOP or Gravity.END)
        setLayerSize(index, host.dp(sizeDp), host.dp(sizeDp))
        setLayerInsetRelative(index, 0, host.dp(insetDp), host.dp(insetDp), 0)
    }

    private companion object {
        const val MEDAL_DP = 14
        const val CHIP_DP = 18
        const val CHIP_STROKE_DP = 1

        /** Clear of the 12 dp rounded corner and 3 dp today ring that CalendarTab.dayCell draws. */
        const val CORNER_INSET_DP = 5
        const val CHIP_LAYER = 1
        const val MEDAL_LAYER = 2
    }
}
