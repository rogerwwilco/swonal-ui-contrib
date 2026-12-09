package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.Units
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * What the kiosk shows right after a set is logged (docs/history-design.md §14), decided from the PR
 * log's verdict on that set and, once the awards check reports, the awards it earned ([withAwards]).
 * Pure logic: no Android types, so it is covered by JVM tests. The overlay that draws it is
 * [PrCelebrationOverlay].
 *
 * The message never names the mode (Spotter, Eccentric, ...): a PR counts from any mode, and the
 * celebration is about the lift, not how it was loaded.
 */
object PrCelebration {

    sealed interface Event {
        /** Spoken / announced text (accessibility); the overlay draws the parts separately. */
        val announcement: String
        /** The lifter's accent color ("#RRGGBB"), or null for the current theme accent. */
        val accentHex: String?
        /**
         * Identity for in-place updates (the logged set's id once awards are wired up): a second event
         * with the same key updates the celebration still playing instead of starting a new one
         * ([updateAction]). Null: every show is a fresh celebration, as before keys existed.
         */
        val key: String?
        /** This event with [key] set. */
        fun withKey(key: String?): Event
    }

    /** A new best set: trophy, confetti and "New PR! Bench Press · 110 lb × 8 · +10 lb". */
    data class Celebrate(
        val headline: String,
        val detail: String,
        override val accentHex: String?,
        /** The award the same set also earned, shown as a third card line ([awardLine]). */
        val award: AwardSummary? = null,
        override val key: String? = null
    ) : Event {
        /** "Award unlocked: 50 PRs set · +75 pts · +1 more", or null without an award. */
        val awardLine: String? get() = award?.let { AWARD_LINE_PREFIX + it.text }
        override val announcement: String
            get() = if (awardLine == null) "$headline $detail" else "$headline $detail. $awardLine"
        override fun withKey(key: String?): Event = copy(key = key)
    }

    /** The lifter's first counted set of this exercise: a small note, not a celebration. */
    data class FirstTime(
        val note: String,
        override val accentHex: String?,
        override val key: String? = null
    ) : Event {
        override val announcement: String get() = note
        override fun withKey(key: String?): Event = copy(key = key)
    }

    /**
     * A set earned one or more awards (and no PR): medal, gold confetti and "Award unlocked" with the
     * top award, its points, "+K more" and the score counting up from [scoreFrom] to [scoreTo].
     * [big] (the top award is worth [AWARD_BIG_POINTS] or more) plays the full ~3 s show; otherwise a
     * small card for [AWARD_SMALL_DURATION_MS]. [lifterName] is set only in partner mode.
     */
    data class Award(
        val title: String,
        val points: Int,
        val moreCount: Int,
        val scoreFrom: Int,
        val scoreTo: Int,
        val big: Boolean,
        val lifterName: String?,
        override val accentHex: String?,
        override val key: String? = null
    ) : Event {
        private val lifter: String? get() = lifterName?.trim()?.takeIf { it.isNotEmpty() }
        val headline: String get() = lifter?.let { "$it: $AWARD_UNLOCKED" } ?: AWARD_UNLOCKED
        /** The detail line in parts: the title (the overlay shortens only this) and its suffix. */
        val summary: AwardSummary get() = AwardSummary(title, points, moreCount)
        /** "Big day · +5 pts · +2 more" */
        val detail: String get() = summary.text
        override val announcement: String
            get() = (lifter?.let { "$AWARD_UNLOCKED for $it: " } ?: "$AWARD_UNLOCKED: ") +
                "$title, plus ${if (points == 1) "1 point" else "$points points"}" +
                (if (moreCount > 0) ", and $moreCount more ${if (moreCount == 1) "award" else "awards"}" else "") +
                ". ${scoreText(scoreTo)}."
        override fun withKey(key: String?): Event = copy(key = key)
    }

    /**
     * The top award as a card line shows it, in parts: [title] (which the overlay ellipsizes to fit)
     * and [suffix] (points and "+K more", always shown whole).
     */
    data class AwardSummary(val title: String, val points: Int, val moreCount: Int) {
        /** " · +25 pts · +2 more" */
        val suffix: String
            get() = SEPARATOR + pointsText(points) + (if (moreCount > 0) "$SEPARATOR+$moreCount more" else "")
        /** "Big day · +25 pts · +2 more" */
        val text: String get() = title + suffix
    }

    /** One award a set earned, as the awards check reports it ([title] already in the lifter's unit). */
    data class AwardLine(val title: String, val points: Int)

    /**
     * The celebration for a set that earned [awards] on top of what the PR log decided ([pr]):
     *  - no awards: [pr] unchanged;
     *  - a PR: the same PR card with an award line for the biggest award ("+K more" for the rest).
     *    The PR card has no score line and already names the lifter, so [scoreFrom], [scoreTo] and
     *    [lifterName] are not used;
     *  - otherwise (an ordinary or first-time set): the award card. A first-time note gives way to it.
     * Awards are ordered by points, highest first (ties keep their order). In both cards [pr]'s own
     * key wins over [key], so the update matches the celebration already playing; [accentHex] wins
     * over [pr]'s accent on the award card.
     */
    fun withAwards(
        pr: Event?,
        awards: List<AwardLine>,
        scoreFrom: Int,
        scoreTo: Int,
        lifterName: String?,
        accentHex: String?,
        key: String?
    ): Event? {
        if (awards.isEmpty()) return pr
        val ordered = awards.sortedWith(compareByDescending<AwardLine> { it.points })
        val top = ordered.first()
        val more = ordered.size - 1
        return when (pr) {
            is Celebrate -> pr.copy(
                award = AwardSummary(top.title, top.points, more),
                key = pr.key ?: key
            )
            is FirstTime, is Award, null -> Award(
                title = top.title,
                points = top.points,
                moreCount = more,
                scoreFrom = scoreFrom,
                scoreTo = scoreTo,
                big = top.points >= AWARD_BIG_POINTS,
                lifterName = lifterName?.trim()?.takeIf { it.isNotEmpty() },
                accentHex = accentHex ?: pr?.accentHex,
                key = pr?.key ?: key
            )
        }
    }

    /** How the overlay draws an event. Every `when` over it is exhaustive, so a new kind can't be missed. */
    enum class Style { PR, FIRST_TIME, AWARD_BIG, AWARD_SMALL }

    fun styleOf(event: Event): Style = when (event) {
        is Celebrate -> Style.PR
        is FirstTime -> Style.FIRST_TIME
        is Award -> if (event.big) Style.AWARD_BIG else Style.AWARD_SMALL
    }

    fun durationOf(style: Style): Long = when (style) {
        Style.PR -> CELEBRATE_DURATION_MS
        Style.FIRST_TIME -> FIRST_TIME_DURATION_MS
        Style.AWARD_BIG -> AWARD_BIG_DURATION_MS
        Style.AWARD_SMALL -> AWARD_SMALL_DURATION_MS
    }

    /** What the overlay does with a new event, given the one it showed last. */
    enum class UpdateAction {
        /** Start a fresh celebration (replacing anything playing): today's behavior for every event. */
        SHOW,
        /** Same key and style, still playing: swap the text and keep the animation running. */
        UPDATE_IN_PLACE,
        /**
         * Same key and style, but its celebration already ended, fades out or was dismissed; or a key
         * whose celebration a newer one replaced: show nothing.
         */
        DROP
    }

    /**
     * [lastKey] is the key of the last event shown (null if none or unkeyed) and [lastStyle] its style,
     * kept after it ends; [playing] is whether it is still on screen and not yet fading. [earlierKeys]
     * are keys shown before [lastKey]: their celebrations were replaced, so a late event for one is
     * dropped rather than replaying an older set's card over a newer one.
     *
     * Null keys always [UpdateAction.SHOW], exactly as before keys existed. A same-key event in the
     * same style updates in place while playing and is dropped after (a PR card's late award line).
     * One in a different style always shows (a first-time note becoming the award card, D8), even after
     * the note ended: it is a celebration of its own.
     */
    fun updateAction(
        lastKey: String?,
        playing: Boolean,
        lastStyle: Style?,
        event: Event,
        earlierKeys: Collection<String> = emptyList()
    ): UpdateAction {
        val key = event.key ?: return UpdateAction.SHOW
        if (key != lastKey) return if (key in earlierKeys) UpdateAction.DROP else UpdateAction.SHOW
        if (lastStyle != styleOf(event)) return UpdateAction.SHOW
        return if (playing) UpdateAction.UPDATE_IN_PLACE else UpdateAction.DROP
    }

    /**
     * Top of the icon + card block (height [blockHeight]) in the free band [bandTop]..[bandBottom].
     * A fresh layout centers it, never above `bandTop + margin`. With [anchorTop] (an in-place update)
     * the block stays where it is while it fits inside the band's margins; if the band moved (a
     * keep-clear view appeared or moved) or the taller card no longer fits, it is placed afresh.
     */
    fun blockTop(bandTop: Float, bandBottom: Float, margin: Float, blockHeight: Float, anchorTop: Float? = null): Float {
        if (anchorTop != null && anchorTop >= bandTop + margin && anchorTop + blockHeight <= bandBottom - margin) {
            return anchorTop
        }
        return max(bandTop + margin, (bandTop + bandBottom) / 2f - blockHeight / 2f)
    }

    /**
     * Records that a celebration keyed [key] replaced the one keyed [previous]: [previous] joins
     * [earlierKeys] (oldest first, at most [limit]). Returns the new last key.
     */
    fun rememberKey(earlierKeys: ArrayDeque<String>, previous: String?, key: String?, limit: Int): String? {
        if (previous != null && previous != key) {
            earlierKeys.remove(previous)
            while (earlierKeys.size >= limit && earlierKeys.isNotEmpty()) earlierKeys.removeFirst()
            if (limit > 0) earlierKeys.addLast(previous)
        }
        return key
    }

    /**
     * The new total duration when a line is added in place at [elapsedMs] of a [durationMs] show, so it
     * stays readable for [minVisibleMs] before the [fadeMs] fade-out; null when the show is long enough.
     */
    fun extendedDurationMs(elapsedMs: Float, durationMs: Long, minVisibleMs: Float, fadeMs: Float): Long? {
        val end = ceil(elapsedMs + minVisibleMs + fadeMs).toLong()
        return if (end > durationMs) end else null
    }

    /** Announced when an event updates one in place: only the new award line, not the whole PR again. */
    fun updateAnnouncement(event: Event): String =
        (event as? Celebrate)?.awardLine ?: event.announcement

    /** "+25 pts" */
    fun pointsText(points: Int): String = if (points == 1) "+1 pt" else "+$points pts"

    /** "Score 1,250" */
    fun scoreText(score: Int): String {
        val buf = CharArray(SCORE_BUFFER_CHARS)
        val start = writeScore(score, buf)
        return String(buf, start, buf.size - start)
    }

    /**
     * Writes "Score 1,250" right-aligned into [buf] and returns where it starts. Allocation-free, so
     * the overlay can redraw the counting score every frame from one preallocated buffer.
     */
    fun writeScore(score: Int, buf: CharArray): Int {
        var i = buf.size
        var n = abs(score.toLong())
        var digits = 0
        do {
            if (digits > 0 && digits % 3 == 0) buf[--i] = ','
            buf[--i] = '0' + (n % 10).toInt()
            n /= 10
            digits++
        } while (n > 0)
        if (score < 0) buf[--i] = '-'
        for (k in SCORE_PREFIX.length - 1 downTo 0) buf[--i] = SCORE_PREFIX[k]
        return i
    }

    /** The score shown [progress] (0..1) of the way through the count-up; eases out, ends on [to]. */
    fun countedScore(from: Int, to: Int, progress: Float): Int {
        val p = progress.coerceIn(0f, 1f)
        if (p >= 1f) return to
        val eased = 1f - (1f - p) * (1f - p) * (1f - p)
        return from + ((to - from).toLong() * eased).toInt()
    }

    /**
     * One logged set, as the PR log judged it. [previousBestWeightLb] / [previousBestReps] are the best
     * set it beat (null when there was none). [lifterName] is set only in partner mode.
     */
    data class LoggedSet(
        val exerciseName: String,
        /** A bodyweight exercise: its PR is the most reps, whatever the load (PR log rule). */
        val bodyweight: Boolean = false,
        val weightLb: Double,
        val reps: Int,
        val unit: String,
        val newPr: Boolean,
        val firstTime: Boolean,
        val previousBestWeightLb: Double? = null,
        val previousBestReps: Int? = null,
        val lifterName: String? = null,
        val accentHex: String? = null
    )

    /** Null: an ordinary set, nothing to show. A PR wins over "first" if both were ever reported. */
    fun eventFor(set: LoggedSet): Event? {
        val lifter = set.lifterName?.trim()?.takeIf { it.isNotEmpty() }
        val exercise = set.exerciseName.trim().ifEmpty { "Exercise" }
        return when {
            set.newPr -> Celebrate(
                headline = if (lifter != null) "New PR for $lifter!" else "New PR!",
                detail = listOfNotNull(
                    exercise,
                    if (set.bodyweight) repsText(set.reps) else liftText(set.weightLb, set.reps, set.unit),
                    if (set.bodyweight) repGainText(set.previousBestReps, set.reps)
                    else gainText(set.previousBestWeightLb, set.previousBestReps, set.weightLb, set.reps, set.unit)
                ).joinToString(SEPARATOR),
                accentHex = set.accentHex
            )
            set.firstTime -> FirstTime(
                note = (if (lifter != null) "First time for $lifter! " else "First time! ") + exercise,
                accentHex = set.accentHex
            )
            else -> null
        }
    }

    /** "110 lb × 8"; a bodyweight set (no load) is "15 reps". */
    fun liftText(weightLb: Double, reps: Int, unit: String): String =
        if (isUnloaded(weightLb)) repsText(reps)
        else "${Units.formatCompactWeight(weightLb, unit)} ${unitLabel(unit)} × $reps"

    /**
     * How much the set beat the old best: "+10 lb" when heavier, "+2 reps" at the same weight, null when
     * there was no old best or the gain doesn't show at display precision (e.g. 1 lb in kg).
     * Weight gains are the difference of the two displayed weights, so the numbers on screen add up.
     */
    fun gainText(previousWeightLb: Double?, previousReps: Int?, weightLb: Double, reps: Int, unit: String): String? {
        if (previousWeightLb == null || previousReps == null) return null
        val shownNow = Units.formatDisplayWeight(weightLb, unit)
        val shownBefore = Units.formatDisplayWeight(previousWeightLb, unit)
        val weightGain = shownNow - shownBefore
        return when {
            weightGain > WEIGHT_EPSILON ->
                "+${formatGain(weightGain)} ${unitLabel(unit)}"
            abs(weightLb - previousWeightLb) <= WEIGHT_EPSILON && reps > previousReps ->
                "+${repsText(reps - previousReps)}"
            else -> null
        }
    }

    /** A bodyweight PR's gain: "+3 reps" over the old best, whatever either set's load. */
    fun repGainText(previousReps: Int?, reps: Int): String? =
        previousReps?.takeIf { reps > it }?.let { "+${repsText(reps - it)}" }

    /**
     * The PR log's bodyweight test: the exercise's attachment is BODYWEIGHT, ignoring case and the
     * spaces, tabs and line breaks the PR log trims (`PrLog.isBodyweightSql`).
     */
    fun isBodyweight(accessory: String?): Boolean =
        accessory?.trim(' ', '\t', '\n', '\r').equals(Accessories.BODYWEIGHT, ignoreCase = true)

    private fun formatGain(value: Double): String =
        String.format(Locale.US, "%.1f", value).removeSuffix(".0")

    private fun repsText(reps: Int): String = if (reps == 1) "1 rep" else "$reps reps"

    private fun unitLabel(unit: String): String = if (Units.isKg(unit)) "kg" else "lb"

    private fun isUnloaded(weightLb: Double): Boolean = weightLb <= WEIGHT_EPSILON

    const val SEPARATOR = " · "
    private const val WEIGHT_EPSILON = 1e-6

    /** Timings shared by the overlay; ~3 s for a PR, shorter for the "first time" note. */
    const val CELEBRATE_DURATION_MS = 3000L
    const val FIRST_TIME_DURATION_MS = 1800L
    /** Awards: as long as a PR for one worth [AWARD_BIG_POINTS] or more, a short card below that. */
    const val AWARD_BIG_DURATION_MS = CELEBRATE_DURATION_MS
    const val AWARD_SMALL_DURATION_MS = FIRST_TIME_DURATION_MS
    const val AWARD_BIG_POINTS = 25

    const val AWARD_UNLOCKED = "Award unlocked"
    /** Starts a PR card's award line. */
    const val AWARD_LINE_PREFIX = "$AWARD_UNLOCKED: "
    private const val SCORE_PREFIX = "Score "
    /** Fits "Score " and any Int with grouping commas and a sign. */
    const val SCORE_BUFFER_CHARS = 24

    /**
     * The trophy / medal pop's overshoot tension, and the scale the medal bitmap is rasterized at: at
     * least the pop's peak (about 1.154 for this tension), so the pop only ever scales it down.
     */
    const val POP_TENSION = 2.2f
    const val MEDAL_RASTER_SCALE = 1.2f
}
