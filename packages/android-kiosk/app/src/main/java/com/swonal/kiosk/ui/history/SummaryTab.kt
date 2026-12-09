package com.swonal.kiosk.ui.history

import android.view.View
import com.swonal.kiosk.history.HistoryCalendar.PeriodKind

/**
 * Summary tab (design §6): Last 7 Days / Last 30 Days / Week / Month toggle, arrows to step through periods,
 * and the period's numbers vs the previous one, plus the weekly streak. Opens on the last 7 days
 * (today and the 6 days before), which never looks empty just because a new week began. The kind
 * and period shown are kept on the tab instance, so they survive tab and lifter switches while
 * History is open.
 */
class SummaryTab : HistoryPage {
    override val title: String = "Summary"

    /** The toggle choice shown; starts on the first one, the last 7 days. */
    internal var kind: PeriodKind = SummaryPanelRules.TOGGLE.first().kind
        private set

    /** Any instant in the period shown; null = the current window/week/month (follows the clock). */
    private var anchorMs: Long? = null

    /** The last panel shown, so switching back to this tab returns to the same scroll position. */
    private var panel: PeriodSummaryPanel? = null

    override fun createView(host: HistoryHost, lifterId: String): View =
        PeriodSummaryPanel(host, lifterId, kind, anchorMs, showKindToggle = true, restoreScrollY = panel?.scrollY ?: 0) { k, a ->
            kind = k
            anchorMs = a
        }.also { panel = it }.root
}
