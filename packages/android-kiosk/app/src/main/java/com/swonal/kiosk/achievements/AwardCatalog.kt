package com.swonal.kiosk.achievements

import com.swonal.kiosk.db.history.HistoryRules

/**
 * Every achievements number in one place: ladder tiers, points and badge rules. Weights are in pounds
 * (the storage unit); labels convert at display time. Nothing here is stored, so changing a number
 * re-derives every lifter's awards the next time they are computed.
 */
object AwardCatalog {

    /**
     * A ladder of [tierCount] fixed tiers: tier `t` (1-based) is reached at `thresholds[t - 1]` and is
     * worth `points[t - 1]`. After the top tier, an [endlessStep] ladder repeats every [endlessStep] for
     * [ENDLESS_POINTS] each, up to [MAX_ENDLESS_REPEATS] repeats. Both arrays are copied and validated on
     * construction and never exposed, so no caller can change the catalog; read it with [thresholdOf]
     * and [pointsOf].
     */
    class Ladder(val id: AwardId, thresholds: LongArray, points: IntArray, val endlessStep: Long?) {
        private val thresholds: LongArray = thresholds.copyOf()
        private val points: IntArray = points.copyOf()

        /** Number of fixed tiers; tier `tierCount + k` is the k-th endless repeat. */
        val tierCount: Int = this.thresholds.size

        init {
            val t = this.thresholds
            val p = this.points
            require(t.isNotEmpty() && t.size == p.size) { "tiers and points must match" }
            require((1 until t.size).all { t[it] > t[it - 1] }) { "thresholds must rise" }
            require(p.all { it >= 0 }) { "points can't be negative" }
            require(endlessStep == null || endlessStep > 0) { "the endless step must be positive" }
        }

        /**
         * The threshold of [tier] (1-based; tier `tierCount + k` is the k-th endless repeat), or null
         * when the ladder has no such tier (below 1, past the top without an endless step, or past the cap).
         */
        fun thresholdOf(tier: Int): Long? {
            if (tier < 1) return null
            if (tier <= thresholds.size) return thresholds[tier - 1]
            val step = endlessStep ?: return null
            val repeat = tier - thresholds.size
            return if (repeat > MAX_ENDLESS_REPEATS) null else thresholds.last() + repeat * step
        }

        /** Points for [tier]: its own points, [ENDLESS_POINTS] for an endless repeat, null when [thresholdOf] is null. */
        fun pointsOf(tier: Int): Int? = when {
            thresholdOf(tier) == null -> null
            tier <= points.size -> points[tier - 1]
            else -> ENDLESS_POINTS
        }
    }

    /** Points for each endless repeat after a ladder's top tier. */
    const val ENDLESS_POINTS = 250

    /**
     * Guard against corrupt values (e.g. a 1e15 lb set): no ladder awards more endless repeats than this.
     * Far above anything reachable (1,000 repeats = 1 billion lb or 50 million reps).
     */
    const val MAX_ENDLESS_REPEATS = 1_000

    val TOTAL_WEIGHT = Ladder(
        AwardId.TOTAL_WEIGHT,
        longArrayOf(10_000, 100_000, 500_000, 1_000_000, 2_500_000, 5_000_000),
        intArrayOf(10, 25, 75, 100, 150, 250),
        endlessStep = 1_000_000
    )
    val WORKOUTS = Ladder(
        AwardId.WORKOUTS,
        longArrayOf(1, 10, 50, 100, 250, 500),
        intArrayOf(10, 25, 75, 100, 150, 250),
        endlessStep = 100
    )

    /** Longest run of consecutive weeks with a workout. */
    val WEEKLY_STREAK = Ladder(AwardId.WEEKLY_STREAK, longArrayOf(4, 12, 26, 52), intArrayOf(25, 75, 150, 250), endlessStep = 26)
    val PRS_SET = Ladder(AwardId.PRS_SET, longArrayOf(10, 50, 100, 250), intArrayOf(25, 75, 150, 250), endlessStep = 100)
    val EXERCISES_TRIED = Ladder(AwardId.EXERCISES_TRIED, longArrayOf(5, 15, 30, 50), intArrayOf(10, 25, 75, 150), endlessStep = null)
    val REPS = Ladder(AwardId.REPS, longArrayOf(1_000, 10_000, 50_000, 100_000), intArrayOf(25, 75, 150, 250), endlessStep = 50_000)

    /** Heaviest single set (lb), bodyweight exercises and 0-rep sets excluded. */
    val HEAVY_HITTER = Ladder(AwardId.HEAVY_HITTER, longArrayOf(100, 150, 200), intArrayOf(25, 50, 100), endlessStep = null)

    /** Every ladder, in [AwardId] declaration order (for screens that list them all). */
    val LADDERS: List<Ladder> = listOf(TOTAL_WEIGHT, WORKOUTS, WEEKLY_STREAK, PRS_SET, EXERCISES_TRIED, REPS, HEAVY_HITTER)

    // Badges.
    const val PR_HAUL_POINTS = 15
    const val BIG_DAY_POINTS = 5
    const val WORK_IN_POINTS = 50
    const val FULL_BODY_WEEK_POINTS = 15
    const val COMEBACK_POINTS = 25
    const val STRONG_WEEK_POINTS = 10
    const val MODE_EXPLORER_POINTS = 50

    /** PR haul: this many PRs in one workout. */
    const val PR_HAUL_PRS = 3

    /** Big day: this much volume (lb) in one workout. */
    const val BIG_DAY_LB = 10_000.0

    /** Work-in: this many workouts shared with another lifter. */
    const val WORK_IN_WORKOUTS = 10

    /** Comeback: the previous workout week started at least this many days earlier (≥ 4 empty weeks between). */
    const val COMEBACK_GAP_DAYS = 35L

    /** Strong week: workouts on this many different days of one week. */
    const val STRONG_WEEK_DAYS = 2

    /** Mode explorer: a set in each of these built-in modes (stored lowercase; experimental modes never count). */
    val EXPLORER_MODES: Set<String> = setOf("eccentric", "chains", "smart_flex", "spotter", "burnout")

    /** Full-body week: every named display group in one week (custom exercises map to Other, which doesn't count). */
    val FULL_BODY_GROUPS: Set<String> = (HistoryRules.MUSCLE_GROUP_ORDER - HistoryRules.OTHER).toSet()

    /** Badge points by id (ladders use [Ladder.pointsOf]). */
    fun badgePoints(id: AwardId): Int = when (id) {
        AwardId.PR_HAUL -> PR_HAUL_POINTS
        AwardId.BIG_DAY -> BIG_DAY_POINTS
        AwardId.WORK_IN -> WORK_IN_POINTS
        AwardId.FULL_BODY_WEEK -> FULL_BODY_WEEK_POINTS
        AwardId.COMEBACK -> COMEBACK_POINTS
        AwardId.STRONG_WEEK -> STRONG_WEEK_POINTS
        AwardId.MODE_EXPLORER -> MODE_EXPLORER_POINTS
        AwardId.TOTAL_WEIGHT, AwardId.WORKOUTS, AwardId.WEEKLY_STREAK, AwardId.PRS_SET,
        AwardId.EXERCISES_TRIED, AwardId.REPS, AwardId.HEAVY_HITTER -> throw IllegalArgumentException("$id is a ladder")
    }

    /** Float noise allowance when a value (summed weight, heaviest set, count) is compared with a threshold. */
    internal const val EPS = 1e-6
}
