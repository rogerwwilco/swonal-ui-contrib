package com.swonal.kiosk.ui

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.PopupWindow
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.util.IdleActivityTracker

/**
 * The audio bar's DEVICE volume + Voice row in a small popup under the top bar, for lifters whose
 * audio layout is "Speaker button". The row itself (with its listeners and styling) moves from the
 * dock into the popup while it is open and back when it closes, so there is one volume control.
 *
 * The popup is not focusable: a tap outside it closes it and still reaches the screen underneath
 * (the WEIGHT OFF dial included). It closes after [AUTO_CLOSE_MS] without a touch, when the caller
 * reports the weight on, or via [dismiss]. It never covers any of [keepClear] (the load stage and the
 * safety banners): it isn't shown if it would, and closes if a layout change (a banner appearing)
 * makes it overlap one.
 */
internal class AudioControlsPopup(
    private val dock: ViewGroup,
    private val row: View,
    private val keepClear: List<View>
) {
    enum class ShowResult { SHOWN, CLOSED, NO_ROOM }

    private var popup: PopupWindow? = null
    private var rowIndex = -1
    private var rowParams: ViewGroup.LayoutParams? = null
    private var rowVisibility = View.VISIBLE
    private var lastDismissAtMs = 0L
    private var layoutWatcher: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var watchedAnchor: View? = null
    private val autoClose = Runnable { dismiss() }

    val isShowing: Boolean get() = popup?.isShowing == true

    /**
     * Opens or closes the popup from its top-bar button. A tap on the button while the popup is open
     * first closes it as an outside touch; the click that follows must not open it again.
     */
    fun toggle(anchor: View, palette: SwonalPalette): ShowResult {
        if (isShowing) {
            dismiss()
            return ShowResult.CLOSED
        }
        if (SystemClock.uptimeMillis() - lastDismissAtMs < REOPEN_GUARD_MS) return ShowResult.CLOSED
        return show(anchor, palette)
    }

    fun show(anchor: View, palette: SwonalPalette): ShowResult {
        if (isShowing) return ShowResult.SHOWN
        if (!anchor.isAttachedToWindow) return ShowResult.NO_ROOM
        val ctx = anchor.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = palette.solidSurfaceDrawable(d, 16f, palette.borderTopHighlight)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val widthPx = minOf(dp(560), ctx.resources.displayMetrics.widthPixels - dp(32))

        // Move the row from the dock into the popup.
        rowIndex = dock.indexOfChild(row)
        rowParams = row.layoutParams
        rowVisibility = row.visibility
        dock.removeView(row)
        row.visibility = View.VISIBLE
        container.addView(
            row,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Never over the load stage or a safety banner: measure first and refuse if it would cover one.
        container.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val popupHeight = container.measuredHeight
        if (coversKeepClear(anchor, dp(GAP_DP), popupHeight)) {
            restoreRow(container)
            return ShowResult.NO_ROOM
        }

        popup = PopupWindow(container, widthPx, ViewGroup.LayoutParams.WRAP_CONTENT, false).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 16f * d
            isOutsideTouchable = true
            setTouchInterceptor { _, _ ->
                IdleActivityTracker.noteActivity()
                scheduleAutoClose()
                false
            }
            setOnDismissListener {
                lastDismissAtMs = SystemClock.uptimeMillis()
                stopWatchingLayout()
                restoreRow(container)
                popup = null
            }
        }
        popup?.showAsDropDown(anchor, 0, dp(GAP_DP), Gravity.END)
        // A banner appearing (or a card coming back) moves things down under the popup: close it.
        val watcher = ViewTreeObserver.OnGlobalLayoutListener {
            if (isShowing && coversKeepClear(anchor, dp(GAP_DP), popupHeight)) dismiss()
        }
        anchor.viewTreeObserver.addOnGlobalLayoutListener(watcher)
        watchedAnchor = anchor
        layoutWatcher = watcher
        scheduleAutoClose()
        return ShowResult.SHOWN
    }

    fun dismiss() {
        popup?.dismiss()
    }

    /** Whether a popup of [popupHeight] dropped [gapPx] under [anchor] would overlap a visible keep-clear view. */
    private fun coversKeepClear(anchor: View, gapPx: Int, popupHeight: Int): Boolean {
        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        val top = loc[1] + anchor.height + gapPx
        val bottom = top + popupHeight
        return keepClear.any { v ->
            if (!v.isShown || v.height <= 0) return@any false
            v.getLocationInWindow(loc)
            loc[1] < bottom && loc[1] + v.height > top
        }
    }

    private fun stopWatchingLayout() {
        val watcher = layoutWatcher ?: return
        watchedAnchor?.viewTreeObserver?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(watcher)
        layoutWatcher = null
        watchedAnchor = null
    }

    private fun scheduleAutoClose() {
        row.removeCallbacks(autoClose)
        row.postDelayed(autoClose, AUTO_CLOSE_MS)
    }

    private fun restoreRow(container: ViewGroup) {
        row.removeCallbacks(autoClose)
        if (row.parent === container) container.removeView(row)
        if (row.parent == null) {
            val index = rowIndex.takeIf { it in 0..dock.childCount } ?: dock.childCount
            dock.addView(row, index, rowParams ?: row.layoutParams)
            row.visibility = rowVisibility
        }
    }

    companion object {
        const val AUTO_CLOSE_MS = 8_000L
        private const val REOPEN_GUARD_MS = 600L
        private const val GAP_DP = 8
    }
}
