package com.swonal.kiosk.ui.dialogs

import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.achievements.AwardText
import com.swonal.kiosk.db.achievements.LifterAwards
import com.swonal.kiosk.db.achievements.awardsEarnedInWorkout
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.TimeZone

/**
 * The post-workout summary's "AWARDS EARNED" card: the awards each lifter earned in the finished
 * workout, with their points, score and weekly streak as of that workout. Computed when the summary
 * shows ([awardsEarnedInWorkout]); nothing is stored or added to the dialog's arguments, so a summary
 * shown again reads them again.
 */
internal object AwardsSummaryCard {

    /**
     * How long the summary waits for the awards before leaving the card hidden. The read first waits its
     * turn for the database (any other read or write holding it goes first) and then reads every lifter's
     * whole history: well under 100 ms for 30,000 sets on a desktop JVM (#205's benchmark), many times that
     * on the kiosk's MT8173. Past this, the card would pop in long after the lifter started reading the
     * summary.
     *
     * The limit ends the wait, not the database work: a read that already holds the database lock
     * finishes its queries (nothing interrupts them), and its result is then dropped.
     */
    internal const val LOAD_TIMEOUT_MS = 5_000L

    private const val LOG_TAG = "SwonalAwards"

    private const val CARD_RADIUS_DP = 14f
    private const val CARD_PADDING_H_DP = 14
    private const val CARD_PADDING_V_DP = 12
    private const val CARD_MARGIN_TOP_DP = 6
    private const val CARD_MARGIN_BOTTOM_DP = 10
    private const val LINE_GAP_DP = 5
    private const val SECTION_GAP_DP = 10
    private const val POINTS_GAP_DP = 8
    private const val HEADER_SP = 11.5f
    private const val NAME_SP = 12f
    private const val AWARD_SP = 12.5f
    private const val DETAIL_SP = 11.5f

    /** The totals line may wrap once on a narrow dialog rather than cut its score. */
    private const val TOTALS_MAX_LINES = 2

    /**
     * Adds the card to [content], hidden, and fills it in when the awards of [session] arrive. It stays
     * hidden when the read fails, takes longer than [LOAD_TIMEOUT_MS] or finds nothing earned. The load
     * runs in the dialog's view scope, so a result that arrives after the view is gone is dropped.
     *
     * Called from `onCreateView`, before the fragment's view is set. The load is therefore posted with
     * [Dispatchers.Main], not the scope's `Main.immediate`: an immediate start runs inline here, and a read
     * that finishes before `withContext` suspends would carry on inline too, reaching the `fragment.view`
     * check while it is still null and leaving the card hidden.
     */
    fun attach(fragment: Fragment, content: LinearLayout, session: WorkoutSession, repo: SwonalRepository, palette: SwonalPalette) {
        val card = LinearLayout(content.context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        content.addView(card)
        val db = repo.localDb
        // Main, not Main.immediate: start only after onCreateView has returned and the view is set (see KDoc).
        fragment.viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            try {
                val sections = awardsCardContent(
                    LOAD_TIMEOUT_MS,
                    // The query switches threads itself; IO here keeps the call site off Main by construction.
                    read = {
                        withContext(Dispatchers.IO) {
                            db.awardsEarnedInWorkout(session.id, System.currentTimeMillis(), TimeZone.getDefault())
                        }
                    },
                    stillWanted = { fragment.isAdded && fragment.view != null }
                ) { lifters ->
                    val ui = repo.uiStateFlow.value
                    awardsCardSections(lifters, session.userId, ui.users, ui.activeUnit)
                }
                if (sections.isEmpty()) return@launch
                fill(card, sections, palette)
                card.visibility = View.VISIBLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never let the card break the summary: it stays hidden. Class name only, no ids.
                runCatching { android.util.Log.w(LOG_TAG, "awards card: failed (${e.javaClass.simpleName})") }
            }
        }
    }

    private fun fill(card: LinearLayout, sections: List<AwardsCardSection>, p: SwonalPalette) {
        val ctx = card.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        card.background = p.elevatedPillDrawable(d, CARD_RADIUS_DP, interactive = false)
        card.setPadding(dp(CARD_PADDING_H_DP), dp(CARD_PADDING_V_DP), dp(CARD_PADDING_H_DP), dp(CARD_PADDING_V_DP))
        card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(CARD_MARGIN_TOP_DP); bottomMargin = dp(CARD_MARGIN_BOTTOM_DP) }
        fun label(value: String, sp: Float, color: Int, heading: Boolean, topDp: Int): TextView = TextView(ctx).apply {
            text = value
            textSize = sp
            typeface = if (heading) SwonalFonts.interExtraBold(ctx) else SwonalFonts.monoBold(ctx)
            setTextColor(color)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(topDp) }
        }
        card.addView(label(AWARDS_CARD_HEADER, HEADER_SP, p.accentInk, heading = true, topDp = 0))
        sections.forEach { section ->
            section.name?.let { card.addView(label(it, NAME_SP, p.textPrimary, heading = true, topDp = SECTION_GAP_DP)) }
            section.awards.forEach { award ->
                // Only the title ellipsizes: the points always show in full.
                card.addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    contentDescription = award.spoken
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                        .apply { topMargin = dp(LINE_GAP_DP) }
                    addView(label(award.title, AWARD_SP, p.textPrimary, heading = false, topDp = 0).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    addView(label(award.points, AWARD_SP, p.accentInk, heading = false, topDp = 0).apply {
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        ellipsize = null
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                            .apply { marginStart = dp(POINTS_GAP_DP) }
                    })
                })
            }
            card.addView(label(section.totals, DETAIL_SP, p.textMuted, heading = false, topDp = LINE_GAP_DP).apply { maxLines = TOTALS_MAX_LINES })
            section.streak?.let { card.addView(label(it, DETAIL_SP, p.textMuted, heading = false, topDp = 0)) }
        }
    }
}

internal const val AWARDS_CARD_HEADER = "AWARDS EARNED"

/** Shown for a partner whose profile the kiosk doesn't have (deleted, or not synced yet), or whose name is blank. */
internal const val UNKNOWN_LIFTER_NAME = "Partner"

/** Shown for the workout's owner when a partner is listed too and the owner's profile is unknown or has a blank name. */
internal const val UNKNOWN_OWNER_NAME = "Lifter"

/** One earned award as the card shows it: [title] (ellipsized if long), [points] (always whole), and what TalkBack reads. */
internal data class AwardsCardLine(val title: String, val points: String, val spoken: String)

/** One lifter's part of the card. [name] is null for the workout's owner when no one else is listed. */
internal data class AwardsCardSection(
    val name: String?,
    val awards: List<AwardsCardLine>,
    /** "+N points · Score S after this workout". */
    val totals: String,
    /** "N-week streak" as of this workout; null when there is none. */
    val streak: String?
)

/**
 * [read] with a time limit: its result, or empty when it took longer than [timeoutMs] or failed (the
 * card then stays hidden; it never shows zeros). Any cancellation propagates: the caller's, and a
 * closed database's ([com.swonal.kiosk.db.DatabaseClosedException] is one).
 */
internal suspend fun loadAwards(timeoutMs: Long, read: suspend () -> List<LifterAwards>): List<LifterAwards> = try {
    withTimeoutOrNull(timeoutMs) { read() }.orEmpty()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    emptyList()
}

/**
 * What the card shows once loaded: [build] over what [loadAwards] read, or nothing (the card stays
 * hidden) when [stillWanted] says no by then, e.g. the dialog's view is gone.
 */
internal suspend fun awardsCardContent(
    timeoutMs: Long,
    read: suspend () -> List<LifterAwards>,
    stillWanted: () -> Boolean,
    build: (List<LifterAwards>) -> List<AwardsCardSection>
): List<AwardsCardSection> {
    val lifters = loadAwards(timeoutMs, read)
    return if (stillWanted()) build(lifters) else emptyList()
}

/**
 * The card's text: one section per lifter of [lifters] who earned something, in the order given (the
 * workout's owner first). Each lifter's awards use their own weight unit, or [fallbackUnit] when their
 * profile is unknown. A lifter other than [ownerId] is listed under their name ([UNKNOWN_LIFTER_NAME]
 * when unknown); the owner is named only when someone else is listed too ([UNKNOWN_OWNER_NAME] when
 * unknown). Empty when nobody earned anything: the card stays hidden.
 */
internal fun awardsCardSections(
    lifters: List<LifterAwards>,
    ownerId: String,
    users: List<User>,
    fallbackUnit: String
): List<AwardsCardSection> {
    val earning = lifters.filter { it.earned.isNotEmpty() }
    val othersListed = earning.any { it.userId != ownerId }
    return earning.map { lifter ->
        val user = users.firstOrNull { it.id == lifter.userId }
        val knownName = user?.name?.takeIf { it.isNotBlank() }
        val unit = user?.weightUnit ?: fallbackUnit
        AwardsCardSection(
            name = when {
                lifter.userId != ownerId -> knownName ?: UNKNOWN_LIFTER_NAME
                othersListed -> knownName ?: UNKNOWN_OWNER_NAME
                else -> null
            },
            awards = lifter.earned.map { award ->
                val title = AwardText.title(award, unit)
                AwardsCardLine(title, AwardText.pointsText(award.points), "$title, ${pointsWord(award.points)}")
            },
            totals = "+${pointsWord(lifter.pointsGained)} · Score ${grouped(lifter.scoreAfter)} after this workout",
            streak = lifter.streak.current.takeIf { it > 0 }?.let { "${grouped(it)}-week streak" }
        )
    }
}

/** "1 point", "1,250 points". */
private fun pointsWord(n: Int): String = "${grouped(n)} ${if (n == 1) "point" else "points"}"

private fun grouped(n: Int): String = String.format(Locale.US, "%,d", n)
