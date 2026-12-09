package com.swonal.kiosk.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * How one optional card on the workout screen is shown. [footprint] orders the modes by how much
 * room they take: a layout may only keep a card at its default size or make it smaller (see
 * [WorkoutCard]), so no setting can take room away from the load dial.
 */
enum class CardMode(val wire: String, val footprint: Int) {
    SHOWN("shown", 2),
    COMPACT("compact", 1),

    /** The card is gone from the screen and opens from a small top-bar button instead. */
    BUTTON("button", 1),
    HIDDEN("hidden", 0);

    companion object {
        fun fromWire(value: String?): CardMode? = values().firstOrNull { it.wire == value }
    }
}

/**
 * The optional cards a lifter can show, shrink or hide. This list is the whole allow-list: the load
 * dial (WEIGHT ON/OFF), cable bars, ±weight buttons, rest timer, safety/queued/boot banners,
 * Complete & Log Set, Finish and the mode buttons have no entry, so no stored layout, sync payload
 * or bug can reach them. [views] names the layout ids each card controls (checked against
 * [SAFETY_SPINE_VIEWS] and `activity_kiosk.xml` by unit tests). The first of [modes] is today's
 * layout and the default.
 */
enum class WorkoutCard(
    val wire: String,
    val title: String,
    val modes: List<CardMode>,
    val views: Set<String>
) {
    LAST_TIME("lastTime", "\"Last time\" line", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("tvLastTime")),
    PR_LINE("prLine", "PR & overload line", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("prBadgePill", "overloadReadyPill")),
    SYMMETRY("symmetry", "Form symmetry", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("symmetryColumn")),
    VELOCITY("velocity", "Velocity (VBT)", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("velocityColumn")),
    UP_NEXT("upNext", "Up Next", listOf(CardMode.SHOWN, CardMode.COMPACT, CardMode.HIDDEN), setOf("upNextCard")),
    COACH("coach", "AI coach bar", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("inlineCoachRow")),
    AUDIO("audio", "Audio bar (volume + Voice)", listOf(CardMode.SHOWN, CardMode.BUTTON, CardMode.HIDDEN), setOf("deviceVolumeRow"));

    val defaultMode: CardMode get() = modes.first()

    fun label(mode: CardMode): String = when (mode) {
        CardMode.SHOWN -> "Shown"
        CardMode.COMPACT -> "Compact"
        CardMode.BUTTON -> "Speaker button"
        CardMode.HIDDEN -> "Hidden"
    }

    companion object {
        fun fromWire(value: String?): WorkoutCard? = values().firstOrNull { it.wire == value }

        /**
         * Layout ids that must stay exactly as they are, whatever the lifter's layout: WEIGHT OFF
         * and everything needed to run or stop a set. No [WorkoutCard] may name one of them.
         */
        val SAFETY_SPINE_VIEWS: Set<String> = setOf(
            "mainColumn",
            "topStatusBar",
            "btnHardwareStatus",
            "queuedWorkoutBanner",
            "safetyCutoutBanner",
            "bootMotorNoticeBanner",
            "centerLoadStage",
            "loadDialView",
            "leftCableBar",
            "rightCableBar",
            "btnStepMinusLarge",
            "btnStepMinusSmall",
            "btnStepPlusSmall",
            "btnStepPlusLarge",
            "restTimerOverlay",
            "setControlDeck",
            "btnRepMinus",
            "btnRepPlus",
            "btnCompleteSet",
            "btnCancelAutoComplete",
            "btnFinishWorkout",
            "btnModeStandard",
            "btnModeSpotter",
            "btnModeBurnout",
            "btnModeEccentric",
            "btnModeChains",
            "btnModeSmartFlex",
            "experimentalModesRow",
            "modifierControlRow",
            "authLockScrim"
        )
    }
}

/**
 * One lifter's workout-screen layout: a mode per [WorkoutCard]. Only cards set away from their
 * default are kept, so two layouts that look the same are equal, and [DEFAULT] (today's screen)
 * is the empty layout.
 */
class WorkoutLayout private constructor(
    private val modes: Map<WorkoutCard, CardMode>,
    internal val themes: Map<String, Map<String, ElementAppearance>> = emptyMap()
) {

    fun modeOf(card: WorkoutCard): CardMode = modes[card] ?: card.defaultMode

    fun isShown(card: WorkoutCard): Boolean = modeOf(card) == CardMode.SHOWN
    fun isHidden(card: WorkoutCard): Boolean = modeOf(card) == CardMode.HIDDEN

    val isDefault: Boolean get() = modes.isEmpty() && themes.isEmpty()

    /** This layout with [card] set to [mode]; a mode the card doesn't offer is refused. */
    fun with(card: WorkoutCard, mode: CardMode): WorkoutLayout {
        require(mode in card.modes) { "${card.wire} has no ${mode.wire} mode" }
        return of(modes + (card to mode), themes)
    }

    /** The next mode in [card]'s list (wrapping round to the default), as the Settings row cycles. */
    fun cycle(card: WorkoutCard): WorkoutLayout {
        val list = card.modes
        val next = list[(list.indexOf(modeOf(card)) + 1) % list.size]
        return with(card, next)
    }

    /** Cards set away from their default, in [WorkoutCard] order. */
    fun changedCards(): List<WorkoutCard> = WorkoutCard.values().filter { it in modes }

    internal fun elements(theme: String) = themes[theme].orEmpty()

    internal fun withElements(theme: String, entries: Map<String, ElementAppearance>): WorkoutLayout {
        val updated = if (entries.isEmpty()) themes - theme else themes + (theme to entries.toMap())
        return of(modes, updated)
    }

    override fun equals(other: Any?): Boolean = other is WorkoutLayout && other.modes == modes && other.themes == themes
    override fun hashCode(): Int = 31 * modes.hashCode() + themes.hashCode()
    override fun toString(): String =
        "WorkoutLayout(" + changedCards().joinToString { "${it.wire}=${modes.getValue(it).wire}" } + ")"

    companion object {
        val DEFAULT = WorkoutLayout(emptyMap())

        /** Builds a layout, dropping default modes and any mode a card doesn't offer (it stays default). */
        fun of(modes: Map<WorkoutCard, CardMode>, themes: Map<String, Map<String, ElementAppearance>> = emptyMap()): WorkoutLayout {
            val kept = modes.filter { (card, mode) -> mode != card.defaultMode && mode in card.modes }
            return if (kept.isEmpty() && themes.isEmpty()) DEFAULT else WorkoutLayout(kept, themes)
        }
    }
}

/**
 * Stored form of a [WorkoutLayout]: `{"v":1,"cards":{"upNext":{"mode":"hidden"}}}`, only non-default
 * cards. [decode] never throws: anything it can't read (corrupt JSON, wrong shape, an unknown
 * version, an oversized value) is today's layout, and an unknown card or mode leaves that card at
 * its default, so an older kiosk reading a newer layout still shows a safe screen.
 */
object WorkoutLayoutCodec {
    const val VERSION = 1

    /** A full layout is well under 1 KiB; anything far bigger isn't one of ours. */
    const val MAX_CHARS = 65536

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(layout: WorkoutLayout): String = buildJsonObject {
        put("v", VERSION)
        if (layout.themes.isNotEmpty()) put("elements", buildJsonObject {
            for ((theme, entries) in layout.themes) put(theme, buildJsonObject {
                for ((id, style) in entries) put(id, if (style.minimized) -style.percent else style.percent)
            })
        })
        put("cards", buildJsonObject {
            layout.changedCards().forEach { card ->
                put(card.wire, buildJsonObject { put("mode", layout.modeOf(card).wire) })
            }
        })
    }.toString()

    fun decode(raw: String?): WorkoutLayout {
        if (raw.isNullOrBlank() || raw.length > MAX_CHARS) return WorkoutLayout.DEFAULT
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return WorkoutLayout.DEFAULT
        val version = (root["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (version != VERSION) return WorkoutLayout.DEFAULT
        val cards = root["cards"] as? JsonObject ?: return WorkoutLayout.DEFAULT
        val modes = LinkedHashMap<WorkoutCard, CardMode>()
        for ((key, value) in cards) {
            val card = WorkoutCard.fromWire(key) ?: continue
            val modeWire = ((value as? JsonObject)?.get("mode") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
            val mode = CardMode.fromWire(modeWire) ?: continue
            modes[card] = mode
        }
        val themes = mutableMapOf<String, Map<String, ElementAppearance>>()
        for ((theme, rawTheme) in (root["elements"] as? JsonObject).orEmpty()) {
            val entries = mutableMapOf<String, ElementAppearance>()
            for ((key, value) in (rawTheme as? JsonObject).orEmpty()) {
                val number = (value as? JsonPrimitive)?.intOrNull ?: continue
                val size = kotlin.math.abs(number)
                if (size in ElementAppearance.SIZES) {
                    entries[key] = ElementAppearance(size, minimized = number < 0)
                }
            }
            if (entries.isNotEmpty()) themes[theme] = entries
        }
        return WorkoutLayout.of(modes, themes)
    }
}

/**
 * Holds layout changes back while the weight is on: the screen only re-lays itself out with the
 * weight off, so nothing moves under a lifter mid-set. [offer] is called with the lifter's current
 * layout on every state update and on every weight-off; while the weight is engaged (callers pass
 * the kiosk's own check, `frame.weightEnabled || repo.isWeightCurrentlyEngaged()`, which counts stale
 * live telemetry as engaged) it keeps [applied] and remembers the newest wish in [pending].
 */
class WorkoutLayoutGate(initial: WorkoutLayout = WorkoutLayout.DEFAULT) : WeightOffGate<WorkoutLayout>(initial)

/**
 * [WorkoutLayoutGate]'s rule for any shown state of the workout screen: [applied] changes only when
 * [offer] is told the weight is off; with it engaged (or not confirmed off) the newest wish waits
 * in [pending]. MainActivity also holds whether the AI coach bar shows in one, so a coach set up or
 * removed mid-set adds or removes the bar only once the weight is off.
 */
open class WeightOffGate<T>(initial: T) {
    var applied: T = initial
        private set
    var pending: T? = null
        private set

    /** Returns true when [applied] changed and the screen should re-render. */
    fun offer(desired: T, weightEngaged: Boolean): Boolean {
        if (desired == applied) {
            pending = null
            return false
        }
        if (weightEngaged) {
            pending = desired
            return false
        }
        applied = desired
        pending = null
        return true
    }
}
