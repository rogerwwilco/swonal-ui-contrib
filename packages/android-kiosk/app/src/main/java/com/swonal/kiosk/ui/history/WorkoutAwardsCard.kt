package com.swonal.kiosk.ui.history

import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.swonal.kiosk.db.achievements.LifterAwards
import com.swonal.kiosk.db.achievements.awardsEarnedInWorkout
import com.swonal.kiosk.model.User
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.dialogs.AWARDS_CARD_HEADER
import com.swonal.kiosk.ui.dialogs.AwardsCardSection
import com.swonal.kiosk.ui.dialogs.AwardsSummaryCard
import com.swonal.kiosk.ui.dialogs.awardsCardContent
import com.swonal.kiosk.ui.dialogs.awardsCardSections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.TimeZone

/**
 * Workout detail's "AWARDS EARNED" card: what the selected lifter earned in this workout, worded as the
 * post-workout summary's card ([awardsCardSections]). Not tappable: the lifter is already on that workout.
 *
 * One instance per workout page: it keeps the section it showed last, so a page rebuilt after an edit (or
 * shown again on Back) shows the card at once, keeping its height for the scroll position it restores,
 * while the awards are read again. When they arrive the card appears, changes height or goes, and if it
 * sits above the part of the page in view, the page scrolls by that change so the content stays put.
 */
internal class WorkoutAwardsCard {

    private class Shown(val lifterId: String, val section: AwardsCardSection)

    private var lastShown: Shown? = null

    /**
     * Adds the card to [body], right under the header, and fills it in once the awards of [sessionId] arrive.
     * Call it after the page is built: the read runs on IO in the page's scope ([HistoryHost.scope]), so it
     * never delays the page, and a page that is replaced or rebuilt cancels it. Until then the card shows
     * what it showed last for [lifterId] on this page, if anything. Nothing is read or shown while the
     * workout is the active one ([active]); the card is hidden when the read fails, takes longer than
     * [AwardsSummaryCard.LOAD_TIMEOUT_MS] (at the limit, even while the read still runs) or finds nothing
     * [lifterId] earned.
     */
    fun attach(host: HistoryHost, body: LinearLayout, sessionId: String, lifterId: String, active: Boolean) {
        if (active) {
            lastShown = null
            return
        }
        val card = LinearLayout(host.context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        body.addView(card, UNDER_HEADER)
        lastShown?.takeIf { it.lifterId == lifterId }?.let { show(host, card, it.section) }
        val db = host.repo.localDb
        host.scope.launch {
            try {
                val section = workoutAwardsSection(
                    readScope = host.scope,
                    timeoutMs = AwardsSummaryCard.LOAD_TIMEOUT_MS,
                    read = { db.awardsEarnedInWorkout(sessionId, System.currentTimeMillis(), TimeZone.getDefault()) },
                    // A workout that became the active one meanwhile shows no awards (the page is rebuilt then too).
                    stillWanted = { showsWorkoutAwards(sessionId, host.repo.uiStateFlow.value.sessionState.activeSessionId) }
                ) { lifters ->
                    val ui = host.repo.uiStateFlow.value
                    workoutAwardsSections(lifters, lifterId, ui.users, ui.activeUnit)
                }
                lastShown = section?.let { Shown(lifterId, it) }
                changeInPlace(card) {
                    if (section == null) {
                        // Nothing earned, the read failed or timed out, or the workout became the active one: a
                        // card kept from before goes too, never stale.
                        card.visibility = View.GONE
                    } else {
                        show(host, card, section)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                changeInPlace(card) { hide(card, e) }
            }
        }
    }

    /**
     * Runs [change] on the card, then keeps the content the lifter is looking at in place ([keepContentInPlace]):
     * the card appeared, or a card kept from before changed height or went. A card not laid out yet waits
     * ([View.post]): on a page just rebuilt, its first layout and then the scroll restore queued before this
     * ([WorkoutDetailScreen]) run first, so the change is measured from the restored place. (The page's body
     * may have been laid out already, around "Loading…": only the card's own layout tells.) A hidden card is
     * never laid out, so its change waits one turn of the main thread too, which changes nothing else.
     */
    private fun changeInPlace(card: View, change: () -> Unit) {
        if (!card.isLaidOut) {
            card.post { changeNow(card, change) }
        } else {
            changeNow(card, change)
        }
    }

    private fun changeNow(card: View, change: () -> Unit) {
        val before = placementOf(card)
        change()
        before?.let { keepContentInPlace(card, it) }
    }

    /** Fills [card] with [section] and shows it; hidden ([hide]) when that failed. */
    private fun show(host: HistoryHost, card: LinearLayout, section: AwardsCardSection) {
        try {
            card.removeAllViews()
            fill(host, card, section)
            card.visibility = View.VISIBLE
        } catch (e: Exception) {
            hide(card, e)
        }
    }

    /** Never lets the card break the page: it is hidden and not shown again from [lastShown]. Class name only, no ids. */
    private fun hide(card: View, e: Exception) {
        lastShown = null
        card.visibility = View.GONE
        runCatching { android.util.Log.w(LOG_TAG, "workout awards card: failed (${e.javaClass.simpleName})") }
    }

    private fun fill(host: HistoryHost, card: LinearLayout, section: AwardsCardSection) {
        val ctx = host.context
        val p = host.palette
        card.background = p.surfaceCardDrawable(ctx.resources.displayMetrics.density, CARD_RADIUS_DP)
        card.setPadding(host.dp(CARD_PADDING_H_DP), host.dp(CARD_PADDING_V_DP), host.dp(CARD_PADDING_H_DP), host.dp(CARD_PADDING_V_DP))
        card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = host.dp(CARD_MARGIN_TOP_DP) }
        fun label(value: String, sp: Float, color: Int, bold: Boolean, topDp: Int): TextView = TextView(ctx).apply {
            text = value
            textSize = sp
            typeface = if (bold) SwonalFonts.interExtraBold(ctx) else SwonalFonts.interSemiBold(ctx)
            includeFontPadding = false
            setTextColor(color)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = host.dp(topDp) }
        }
        card.addView(label(AWARDS_CARD_HEADER, HEADER_SP, p.accentInk, bold = true, topDp = 0))
        section.awards.forEach { award ->
            // Only the title ellipsizes: the points always show in full.
            card.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = host.dp(LINE_GAP_DP) }
                addView(label(award.title, AWARD_SP, p.textPrimary, bold = false, topDp = 0).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(label(award.points, AWARD_SP, p.accentInk, bold = true, topDp = 0).apply {
                    ellipsize = null
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { marginStart = host.dp(POINTS_GAP_DP) }
                })
            })
        }
        card.addView(label(section.totals, DETAIL_SP, p.textMuted, bold = false, topDp = LINE_GAP_DP).apply { maxLines = TOTALS_MAX_LINES })
        section.streak?.let { card.addView(label(it, DETAIL_SP, p.textMuted, bold = false, topDp = LINE_GAP_DP)) }
        readAsOneStop(card, workoutAwardsSpoken(section))
    }

    private companion object {
        /** The card goes right under the workout's header, the page body's first child. */
        const val UNDER_HEADER = 1

        const val LOG_TAG = "SwonalAwards"

        const val CARD_RADIUS_DP = 18f
        const val CARD_PADDING_H_DP = 20
        const val CARD_PADDING_V_DP = 16
        const val CARD_MARGIN_TOP_DP = 14
        const val LINE_GAP_DP = 6
        const val POINTS_GAP_DP = 8
        const val HEADER_SP = 12f
        const val AWARD_SP = 15f
        const val DETAIL_SP = 13f

        /** The totals line may wrap once rather than cut its score. */
        const val TOTALS_MAX_LINES = 2
    }
}

/**
 * The card's section, or null (the card is hidden) when [read] failed, found nothing, took longer than
 * [timeoutMs], or the card is no longer [stillWanted] once it is done ([awardsCardContent]). [read] runs on
 * [readDispatcher] (IO by default) in [readScope], not as a child of the caller: a blocking query can't be cut
 * short, so the wait ends at [timeoutMs] while the read may still run. The read is then cancelled, and its late
 * result is never used. [readScope] must be a supervisor scope, such as the page's ([HistoryHost.scope]), so
 * a failed read doesn't cancel the page's other work.
 */
internal suspend fun workoutAwardsSection(
    readScope: CoroutineScope,
    timeoutMs: Long,
    read: suspend () -> List<LifterAwards>,
    stillWanted: () -> Boolean,
    readDispatcher: CoroutineDispatcher = Dispatchers.IO,
    build: (List<LifterAwards>) -> List<AwardsCardSection>
): AwardsCardSection? {
    val pending = readScope.async(readDispatcher) { read() }
    return try {
        awardsCardContent(timeoutMs, read = { pending.await() }, stillWanted = stillWanted, build = build).singleOrNull()
    } finally {
        // Past the limit, or the caller was cancelled: the read's result is no longer wanted. A read that
        // already finished ignores it.
        pending.cancel()
    }
}

/** A workout shows its awards only once it isn't the one in progress ([activeSessionId]). */
internal fun showsWorkoutAwards(sessionId: String, activeSessionId: String?): Boolean = sessionId != activeSessionId

/**
 * The card's one section: [lifterId]'s awards in this workout, worded as the summary card words them for a
 * workout's owner (unnamed). Only [lifterId] is listed, as the page shows only their sets, so a partner
 * workout never shows the other lifter's awards. Empty (the card stays hidden) when they earned nothing.
 */
internal fun workoutAwardsSections(
    lifters: List<LifterAwards>,
    lifterId: String,
    users: List<User>,
    fallbackUnit: String
): List<AwardsCardSection> =
    awardsCardSections(lifters.filter { it.userId == lifterId }, ownerId = lifterId, users = users, fallbackUnit = fallbackUnit)

/** What TalkBack reads for the whole card, as one sentence per line. */
internal fun workoutAwardsSpoken(section: AwardsCardSection): String =
    (listOf("Awards earned") + section.awards.map { it.spoken } + spokenText(section.totals) + listOfNotNull(section.streak))
        .joinToString(". ", postfix = ".")
