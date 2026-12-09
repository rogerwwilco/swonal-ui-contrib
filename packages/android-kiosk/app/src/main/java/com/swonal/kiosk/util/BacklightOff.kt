package com.swonal.kiosk.util

/**
 * "Turn the screen fully off while sleeping": while the sleep overlay is up, write 0 to the
 * backlight's sysfs node as root, and put the old value back on wake.
 *
 * Why: the sleep overlay asks Android for brightness 0, but Android 6 clamps a window brightness
 * override to `config_screenBrightnessSettingMinimum` (10/255 on a Tonal V1), so the "asleep"
 * screen still glows. A real screen-off (SLEEP key, `lockNow`, `goToSleep`) isn't an option: on a
 * Tonal V1 it also switches off the 5 V rail of the USB hub in front of the motor board, so the
 * motor link drops for the whole sleep. Writing the backlight node directly keeps Android awake
 * (touch keeps working, the overlay swallows the waking tap) and the motor link up.
 *
 * Pure logic, no android.* imports, so it runs in JVM unit tests. Every method blocks on the root
 * shell, so call them from one worker thread (see [BacklightCoordinator]).
 * When anything fails (no root, no node, the driver ignores 0) it gives up quietly and the
 * overlay's dimmed screen stays as it was before this feature.
 */
class BacklightOff(
    private val io: BacklightIo,
    private val store: BacklightRestoreStore,
    private val log: (String) -> Unit
) {
    private var node: BacklightNode? = null
    private var nodeSearched = false
    private var consecutiveRootFailures = 0
    private val warned = mutableSetOf<String>()

    /**
     * Value to write back if the node reads 0. Non-null from the moment this class may have put the
     * backlight at 0 (a zero write that worked, or one whose outcome is unknown, e.g. a timed-out
     * `su`) until a read-back shows the backlight on again. The saved marker follows the same rule.
     * Recovery doesn't depend on it alone: while awake, [watch] fixes a 0 whether or not a restore
     * is owed (with the node readable without root, as on a Tonal V1).
     */
    @Volatile
    var restoreValue: Int? = null
        private set

    /** Set once turning the backlight off can't work in this process (no root, no node, driver ignores 0). */
    @Volatile
    var unavailable: Boolean = false
        private set

    /** Whether the node can be read without root (null until tried). Decides how often [recheck] runs. */
    @Volatile
    var directReadable: Boolean? = null
        private set

    /** True while a confirmed zero write holds the backlight off (from [turnOff] until [restore] or [watch]). */
    var isHoldingOff: Boolean = false
        private set

    /** The last level above 0 read from the node (a restore value when nothing better is known). */
    private var lastLit: Int? = null

    /** The node [watch] reads without root before root has listed one (null: none readable). */
    private var directPath: String? = null
    private var directSearched = false

    /** Turns the backlight off. True when the node now reads 0 and [restore] will put it back. */
    fun turnOff(): Boolean {
        if (unavailable) return false
        if (isHoldingOff) return true
        val n = findNode() ?: return false
        val planned = restoreValue ?: BacklightOffPolicy.restoreValue(n.value, n.max)
        // Marker first, so a kiosk killed right after the write still restores on its next start.
        // Without it on disk, don't go dark at all.
        if (!store.save(planned)) {
            warnOnce("couldn't save the backlight restore value; keeping the dimmed screen")
            return false
        }
        restoreValue = planned
        val r = io.writeZero(n.path)
        if (r == null) {
            // Unknown outcome: the write may have run before the timeout. Keep the marker and the
            // restore value; restoring only writes when the node reads 0.
            rootFailed("couldn't write the backlight node ${n.path}")
            return false
        }
        consecutiveRootFailures = 0
        if (r.before != null && r.before > 0) lastLit = r.before
        if (r.after != 0) {
            // The driver ignored 0 (or the node can't be read back): don't leave it in an unknown state.
            val back = BacklightOffPolicy.restoreValue(r.before, n.max)
            if (r.after == null) {
                restoreValue = back
                store.save(back)
                confirmRestored(io.restoreIfZero(n.path, back))
            } else {
                clearRestore()
            }
            giveUp("${n.path} reads ${r.after} after writing 0; keeping the dimmed screen")
            return false
        }
        // Prefer the level read just now; a node already at 0 (left dark earlier) keeps the planned value.
        val value = if (r.before != null && r.before > 0) BacklightOffPolicy.restoreValue(r.before, n.max) else planned
        restoreValue = value
        store.save(value)
        isHoldingOff = true
        return true
    }

    /**
     * Puts the backlight back if [turnOff] may have turned it off. Only writes when the node still
     * reads 0, so it never overrides a value Android has written since. Keeps the restore value and
     * the marker until a read-back shows the backlight on. True if there was something to restore.
     */
    fun restore(): Boolean {
        val value = restoreValue ?: return false
        isHoldingOff = false
        val n = node ?: return false
        val after = io.restoreIfZero(n.path, value)
        if (after == null) {
            // Keep the marker: the awake watchdog and the next kiosk start try again.
            rootFailed("couldn't restore the backlight node ${n.path}")
        } else {
            consecutiveRootFailures = 0
            if (!confirmRestored(after)) warnOnce("${n.path} still reads $after after restoring it")
        }
        return true
    }

    /**
     * While still asleep, writes 0 again if something (Android) has rewritten the backlight.
     * Does nothing once awake. True when it had to re-assert 0.
     */
    fun recheck(stillAsleep: Boolean): Boolean {
        if (!BacklightOffPolicy.shouldRecheck(stillAsleep, isHoldingOff)) return false
        val n = node ?: return false
        if (directReadable != false) {
            val v = io.readDirect(n.path)
            directReadable = v != null
            if (v != null && !BacklightOffPolicy.needsReassert(v)) return false
        }
        val r = io.writeZero(n.path) ?: return false
        val reasserted = r.before != null && BacklightOffPolicy.needsReassert(r.before)
        if (reasserted) log("backlight was rewritten to ${r.before} while asleep; set it to 0 again")
        return reasserted
    }

    /**
     * The awake watchdog (see [BacklightCoordinator]): call it only while no sleep overlay is up and
     * the display is on. While the kiosk is awake a backlight at 0 is always wrong, whoever wrote it
     * (a zero write that ran late, an earlier sleep's turn-off that finished after a wake, a failed
     * restore), so this doesn't track which write it was: it reads the node and fixes a 0.
     *
     * Reads the node without root. Above 0: confirms any owed restore (clears the marker) with no
     * root call. At 0: restores it as root to the owed value, else the last level seen, else
     * max_brightness, if the setting is on ([featureEnabled]) or a restore is owed. When the node
     * can't be read without root, it falls back to a root restore-if-0 only while a restore is owed.
     */
    fun watch(asleep: Boolean, featureEnabled: Boolean): WatchResult {
        if (asleep) return WatchResult.CANT_READ
        // Awake: nothing holds the backlight off any more, whatever an earlier sleep left behind.
        isHoldingOff = false
        val owed = restoreOwed()
        val path = node?.path ?: findDirectPath()
        val direct = path?.let { io.readDirect(it) }
        directReadable = direct != null
        if (direct != null && direct > 0) {
            lastLit = direct
            if (owed) clearRestore()
            return WatchResult.LIT
        }
        val useRoot = if (direct == 0) featureEnabled || owed else owed
        if (!useRoot) return if (direct == 0) WatchResult.LIT else WatchResult.CANT_READ
        val n = findNode()
        if (n == null) {
            // Only a node list that worked and found nothing means there's nothing to restore.
            if (nodeSearched) {
                if (owed) clearRestore()
                return WatchResult.CANT_READ
            }
            return WatchResult.DARK
        }
        val value = BacklightOffPolicy.restoreValue(restoreValue ?: store.load() ?: lastLit, n.max)
        val after = io.restoreIfZero(n.path, value)
        if (after == null) {
            rootFailed("couldn't restore the backlight node ${n.path}")
            return WatchResult.DARK
        }
        consecutiveRootFailures = 0
        if (after <= 0) {
            warnOnce("${n.path} still reads $after after restoring it")
            return WatchResult.DARK
        }
        lastLit = after
        if (owed) clearRestore()
        if (direct == 0) log("backlight read 0 while awake; restored it to $after")
        return WatchResult.RESTORED
    }

    /** A restore may be owed: in memory, or a marker on disk (also one left by an earlier process). */
    fun restoreOwed(): Boolean = restoreValue != null || store.load() != null

    /** Clears the restore value and the marker when [after] (a read-back) shows the backlight on. */
    private fun confirmRestored(after: Int?): Boolean {
        if (after == null || after <= 0) return false
        clearRestore()
        return true
    }

    private fun clearRestore() {
        restoreValue = null
        store.save(null)
    }

    private fun findDirectPath(): String? {
        if (!directSearched) {
            directSearched = true
            directPath = BacklightOffPolicy.selectNode(io.listDirect())?.path
        }
        return directPath
    }

    private fun findNode(): BacklightNode? {
        if (nodeSearched) return node
        val listing = io.listNodes()
        if (listing == null) {
            rootFailed("root shell unavailable")
            return null
        }
        consecutiveRootFailures = 0
        nodeSearched = true
        node = BacklightOffPolicy.selectNode(listing)
        if (node == null) giveUp("no backlight node found")
        return node
    }

    private fun rootFailed(reason: String) {
        consecutiveRootFailures++
        if (consecutiveRootFailures >= BacklightOffPolicy.ROOT_FAILURES_BEFORE_GIVING_UP) {
            giveUp("$reason; keeping the dimmed screen")
        } else {
            warnOnce(reason)
        }
    }

    private fun giveUp(reason: String) {
        unavailable = true
        warnOnce(reason)
    }

    private fun warnOnce(reason: String) {
        if (warned.add(reason)) log(reason)
    }
}

/** A backlight brightness file and its values when listed (null when unreadable). */
data class BacklightNode(val path: String, val value: Int?, val max: Int?)

/** What the node read just before and just after writing 0 (null when unreadable). */
data class BacklightWrite(val before: Int?, val after: Int?)

/** Device access for [BacklightOff]. Every method returns null when the shell failed or timed out. */
interface BacklightIo {
    /** Existing [BacklightOffPolicy.CANDIDATES] nodes, in candidate order. Root. */
    fun listNodes(): List<BacklightNode>?

    /** Reads the node, writes 0, reads it again. Root. */
    fun writeZero(path: String): BacklightWrite?

    /** Writes [value] only if the node reads 0, then returns what it reads. Root. */
    fun restoreIfZero(path: String, value: Int): Int?

    /** Reads the node without root; null if this app isn't allowed to. */
    fun readDirect(path: String): Int?

    /** The existing candidates this app can read without root (value set), in candidate order. */
    fun listDirect(): List<BacklightNode>
}

/** What one [BacklightOff.watch] found. */
enum class WatchResult {
    /** The node reads on (or reads 0 with the setting off and nothing owed): nothing to do. No root. */
    LIT,

    /** The node was (or may have been) at 0 and a root restore-if-0 now reads it on. */
    RESTORED,

    /** A root restore failed or read back 0: the screen may still be dark. */
    DARK,

    /** Can't read the node without root and no restore is owed (or there is no node): stop watching. */
    CANT_READ
}

/** Survives a kiosk crash: the value to restore while the backlight may be at 0, else null. */
interface BacklightRestoreStore {
    fun load(): Int?

    /** True once [value] is on disk (or removed, for null). */
    fun save(value: Int?): Boolean
}

object BacklightOffPolicy {
    /** The usual LED-class backlight (Tonal V1 / MediaTek), then any backlight-class device. */
    const val LED_BACKLIGHT = "/sys/class/leds/lcd-backlight/brightness"
    const val BACKLIGHT_CLASS_GLOB = "/sys/class/backlight/*/brightness"
    val CANDIDATES: List<String> = listOf(LED_BACKLIGHT, BACKLIGHT_CLASS_GLOB)

    /** Used when the node's max_brightness can't be read. */
    const val DEFAULT_MAX_BRIGHTNESS = 255

    /**
     * Wait after the overlay appears before writing 0: Android 6 ramps the backlight down to its
     * clamped minimum (about 1.2 s from full), and a write during the ramp would be overwritten.
     */
    const val SETTLE_MS = 1_500L

    /**
     * On wake, the overlay waits at most this long for the restore before it goes anyway (and the
     * engage block with it). Removing the overlay drops its brightness override, and Android then
     * writes its own brightness to the backlight, so the overlay never waits on root for longer.
     */
    const val RESTORE_WAIT_MS = 2_500L

    /**
     * The awake watchdog's direct (no root) reads: every [WATCH_FAST_MS] while a restore is owed or
     * for [WATCH_SOON_MS] after a wake or a kiosk start, then every [WATCH_SLOW_MS] while the kiosk
     * is in the foreground. Zero writes only run while asleep and are dropped by the root shell if it
     * starts them more than [ZERO_WRITE_DEADLINE_MS] late, so one that still lands after a wake (a
     * shell paused between its clock check and its write) lands right after it: the fast reads bound
     * that to about 5 s of dark screen. The slow reads are a backstop for anything later. A sysfs
     * read is a few microseconds, so neither costs anything that matters.
     */
    const val WATCH_FAST_MS = 5_000L
    const val WATCH_SOON_MS = 60_000L
    const val WATCH_SLOW_MS = 30_000L

    /** Bound for each root command. */
    const val ROOT_TIMEOUT_MS = 2_000L

    /**
     * A zero write that the root shell starts later than this after it was sent writes nothing
     * (see [RootBacklightIo.writeZeroCommand]). Well inside [ROOT_TIMEOUT_MS], so a zero write has
     * landed or been dropped by the time its `su` times out.
     */
    const val ZERO_WRITE_DEADLINE_MS = 1_000L

    /** Re-check interval while asleep when the node can be read without root (cheap file read). */
    const val DIRECT_RECHECK_MS = 5_000L

    /**
     * Gaps between root calls that repeat: re-checks while asleep when only root can read the node,
     * and the watchdog's root restores (a failed one, or every one when the node can only be read
     * as root). Back off, then every 5 min.
     */
    val ROOT_BACKOFF_MS: List<Long> = listOf(2_000L, 5_000L, 15_000L, 60_000L, 300_000L)

    const val ROOT_FAILURES_BEFORE_GIVING_UP = 2

    /** The LED backlight if listed, else the first backlight-class node; only nodes that could be read. */
    fun selectNode(listing: List<BacklightNode>): BacklightNode? {
        val readable = listing.filter { it.value != null }
        return readable.firstOrNull { it.path == LED_BACKLIGHT }
            ?: readable.firstOrNull { isBacklightClassNode(it.path) }
    }

    private fun isBacklightClassNode(path: String): Boolean {
        val prefix = "/sys/class/backlight/"
        val suffix = "/brightness"
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) return false
        val device = path.substring(prefix.length, path.length - suffix.length)
        return device.isNotEmpty() && '/' !in device && '*' !in device
    }

    /** The value read before sleeping when it's a real level, else max_brightness (or 255). */
    fun restoreValue(before: Int?, max: Int?): Int {
        val m = max?.takeIf { it > 0 } ?: DEFAULT_MAX_BRIGHTNESS
        return if (before != null && before in 1..m) before else m
    }

    fun shouldRecheck(stillAsleep: Boolean, holdingOff: Boolean): Boolean = stillAsleep && holdingOff

    /**
     * Whether a wake has to go through the restore: this sleep may have turned the backlight off,
     * or an earlier sleep still owes a restore (a later sleep with the setting off or root given up
     * doesn't cancel that).
     */
    fun restoreOnWake(armed: Boolean, restoreOwed: Boolean): Boolean = armed || restoreOwed

    private fun rootBackoffMs(index: Int): Long = ROOT_BACKOFF_MS[index.coerceIn(0, ROOT_BACKOFF_MS.size - 1)]

    /**
     * The next watchdog run after one that returned [result], or null to stop until the next wake
     * or start. [rootStreak] counts the root calls in a row that didn't end with a direct read of
     * the node lit (including this one); [owed]: a restore is still owed; [soon]: within
     * [WATCH_SOON_MS] of a wake or start; [foreground]: the kiosk is in the foreground.
     */
    fun watchDelayMs(
        result: WatchResult,
        directReadable: Boolean,
        rootStreak: Int,
        owed: Boolean,
        soon: Boolean,
        foreground: Boolean
    ): Long? = when {
        result == WatchResult.CANT_READ -> null
        result == WatchResult.DARK -> rootBackoffMs(rootStreak - 1)
        !directReadable -> if (owed) rootBackoffMs(rootStreak - 1) else null
        owed || soon -> WATCH_FAST_MS
        foreground -> WATCH_SLOW_MS
        else -> null
    }

    fun needsReassert(value: Int): Boolean = value != 0

    /** Delay before re-check number [index] (0-based) while asleep. */
    fun recheckDelayMs(index: Int, directReadable: Boolean?): Long =
        if (directReadable == true) {
            DIRECT_RECHECK_MS
        } else {
            rootBackoffMs(index)
        }
}
