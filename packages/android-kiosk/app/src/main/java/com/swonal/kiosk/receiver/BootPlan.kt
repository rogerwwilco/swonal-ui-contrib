package com.swonal.kiosk.receiver

/**
 * Whether the Swonal tonal-daemon is installed on this Tonal, as seen by a root shell at boot.
 * [UNKNOWN] means the root shell itself failed or timed out, so we could not look.
 */
enum class DaemonPresence(val wireValue: String) {
    INSTALLED("installed"),
    NOT_FOUND("not_found"),
    UNKNOWN("unknown");

    companion object {
        fun fromWire(value: String?): DaemonPresence? = values().firstOrNull { it.wireValue == value }
    }
}

/** What the boot hook did with the motor serial port (`/dev/ttyACM0`). */
enum class MotorBootOutcome(val wireValue: String) {
    /** Stock motor service disabled and the port handed to the daemon (same as before this setting existed). */
    TAKEN_OVER("taken_over"),

    /** "Take over motor on boot" is on, but no daemon install was found: stock Tonal left alone. */
    SKIPPED_DAEMON_NOT_FOUND("daemon_not_found"),

    /** "Take over motor on boot" is on, but the root shell failed or timed out, so nothing was changed. */
    SKIPPED_ROOT_UNAVAILABLE("root_unavailable"),

    /** "Take over motor on boot" is off: the stock motor service was re-enabled (whatever the daemon probe found). */
    RETURNED_TO_STOCK("returned_to_stock"),

    /**
     * The takeover command ran, but the check afterwards did not find the stock motor service disabled
     * and the port root-only (or the check itself failed or timed out). Some steps may have run.
     */
    TAKEOVER_NOT_CONFIRMED("takeover_not_confirmed"),

    /** `pm enable` ran, but the check afterwards did not find the stock motor service enabled. */
    RETURN_TO_STOCK_NOT_CONFIRMED("return_to_stock_not_confirmed");

    companion object {
        fun fromWire(value: String?): MotorBootOutcome? = values().firstOrNull { it.wireValue == value }
    }
}

data class BootPlan(
    /** Root shell commands to run after [BootPlanner.EXIT_TONAL_KIOSK], in order, one `su -c` each. */
    val afterKioskExit: List<String>,
    val motorOutcome: MotorBootOutcome
) {
    /**
     * Every state-changing command the boot hook runs, in order. [BootSequence] runs the first one
     * (leave Tonal's lock-task mode) before the read-only daemon probe, then [afterKioskExit], then
     * the read-only [BootPlanner.motorStateCheckCommand] when there is a [motorCommand].
     */
    val commands: List<String> get() = listOf(BootPlanner.EXIT_TONAL_KIOSK) + afterKioskExit

    /** The command that changes who owns the motor (always last), or null when the motor is left alone. */
    val motorCommand: String? get() = when (motorOutcome) {
        MotorBootOutcome.TAKEN_OVER -> BootPlanner.TAKE_OVER_MOTOR
        MotorBootOutcome.RETURNED_TO_STOCK -> BootPlanner.RETURN_MOTOR_TO_STOCK
        else -> null
    }
}

enum class StockServiceState { ENABLED, DISABLED, UNKNOWN }

/** What a root shell saw after the boot motor command. */
data class MotorStateCheck(
    val stockService: StockServiceState,
    /** `/dev/ttyACM0` exists, is `crw-------` and owned by root:root (only root, i.e. the daemon, can open it). */
    val portRootOnly: Boolean
)

data class BootNotice(val title: String, val body: String)

/**
 * Pure decision logic for [BootReceiver] (no Android APIs, so it is unit-tested on the JVM).
 *
 * The boot hook decides who owns the 200 lb motor. With the daemon installed and
 * "Take over motor on boot" on (the default), [plan] returns exactly the shell commands
 * the hook has always run, in the same order.
 */
object BootPlanner {
    const val MCB_SERVICE_PACKAGE = "com.riptlabs.mcb.service"
    const val STOCK_APP_PACKAGE = "com.tonal.apps.machineclient2.beta"
    const val LEGACY_STOCK_APP_PACKAGE = "com.tonal.app"
    const val MOTOR_PORT = "/dev/ttyACM0"

    const val EXIT_TONAL_KIOSK = "am broadcast -a com.tonal.apps.machineclient2.EXIT_KIOSK"
    const val KEEP_WIFI_ADB =
        "setprop persist.adb.tcp.port 5555; setprop service.adb.tcp.port 5555; stop adbd; start adbd"
    /**
     * Disables and force-stops the stock Tonal app packages so Android cannot relaunch them in the
     * background while [MCB_SERVICE_PACKAGE] is disabled (which otherwise triggers repeated
     * "Unfortunately, Tonal has stopped." crash dialogs).
     */
    const val DISABLE_STOCK_APPS =
        "pm disable $STOCK_APP_PACKAGE 2>/dev/null || true; am force-stop $STOCK_APP_PACKAGE 2>/dev/null || true; " +
            "pm disable $LEGACY_STOCK_APP_PACKAGE 2>/dev/null || true; am force-stop $LEGACY_STOCK_APP_PACKAGE 2>/dev/null || true"
    const val ENABLE_STOCK_APPS =
        "pm enable $STOCK_APP_PACKAGE 2>/dev/null || true; pm enable $LEGACY_STOCK_APP_PACKAGE 2>/dev/null || true"
    const val TAKE_OVER_MOTOR =
        "pm disable $MCB_SERVICE_PACKAGE; am force-stop $MCB_SERVICE_PACKAGE; $DISABLE_STOCK_APPS; chown 0:0 /dev/ttyACM0; chmod 0600 /dev/ttyACM0"
    const val RETURN_MOTOR_TO_STOCK =
        "pm enable $MCB_SERVICE_PACKAGE; $ENABLE_STOCK_APPS"

    /**
     * Upper bound for each boot root command. On a V1, `su` right after BOOT_COMPLETED has been
     * seen blocking for over 60 s; a probe that times out counts as [DaemonPresence.UNKNOWN].
     */
    const val ROOT_COMMAND_TIMEOUT_MS = 30_000L

    /**
     * How long [BootSequence] waits after a successful [EXIT_TONAL_KIOSK] before it relaunches the
     * kiosk. Tonal's launcher opens Android's home screen about 0.5 s after handling the broadcast
     * (seen on a V1); a relaunch before that ends up underneath it. The kiosk is launched once more
     * at the end of the boot sequence either way, so this only has to cover the usual case.
     */
    const val KIOSK_EXIT_SETTLE_MS = 2_000L

    /**
     * Files that mean the daemon is installed. Any one is enough: a missed install would leave
     * the stock motor service running next to the daemon, so detection errs towards "installed".
     */
    val DAEMON_INSTALL_MARKERS = listOf(
        // scripts/install-device.sh: Magisk boot script (copy of start-daemon.sh) and the daemon itself
        "/data/adb/service.d/98-swonal-daemon.sh",
        "/data/swonal/packages/tonal-daemon/src/main.py",
        // RUNBOOK manual install (Phase 3/4): boot script and daemon directory
        "/data/adb/service.d/99-swonal.sh",
        "/data/local/swonal-daemon/src/main.py"
    )

    /** Magisk boot scripts that claim the motor (SECURITY.md lists them with full paths). */
    private const val DAEMON_BOOT_SCRIPTS_HINT =
        "every one that exists: /data/adb/service.d/98-swonal-daemon.sh, 99-swonal.sh and the 00-swonal-adbd.sh scripts"

    private const val CHECK_PREFIX = "swonal-motor-check:"
    private const val CHECK_STOCK = "${CHECK_PREFIX}stock="
    private const val CHECK_PORT = "${CHECK_PREFIX}port="
    private const val CHECK_DONE = "${CHECK_PREFIX}done"

    private const val PROBE_PREFIX = "swonal-daemon-probe:"
    private const val PROBE_FOUND = "${PROBE_PREFIX}found:"
    private const val PROBE_ABSENT = "${PROBE_PREFIX}absent"

    /**
     * Read-only root shell probe for [DAEMON_INSTALL_MARKERS]. It refuses to answer unless it
     * runs as uid 0, because a non-root shell cannot see /data/adb and would report "absent".
     */
    fun daemonProbeCommand(): String {
        val markers = DAEMON_INSTALL_MARKERS.joinToString(" ") { "'$it'" }
        return "if [ \"\$(id -u)\" != \"0\" ]; then echo '${PROBE_PREFIX}not-root'; exit 2; fi; " +
            "for f in $markers; do if [ -e \"\$f\" ]; then echo \"$PROBE_FOUND\$f\"; exit 0; fi; done; " +
            "echo '$PROBE_ABSENT'"
    }

    /**
     * Interprets the probe's result. Anything unexpected (su failed or timed out, not root) is
     * [DaemonPresence.UNKNOWN], never "not installed".
     */
    fun parseDaemonProbe(exitCode: Int, stdout: String, timedOut: Boolean = false): DaemonPresence {
        val lines = stdout.lineSequence().map { it.trim() }
        return when {
            timedOut -> DaemonPresence.UNKNOWN
            exitCode == 0 && lines.any { it.startsWith(PROBE_FOUND) } -> DaemonPresence.INSTALLED
            exitCode == 0 && lines.any { it == PROBE_ABSENT } -> DaemonPresence.NOT_FOUND
            else -> DaemonPresence.UNKNOWN
        }
    }

    /**
     * Read-only root shell check run after the motor command. The takeover command is
     * `;`-separated (unchanged since v2.3.3), so its exit code only reflects the last step, and old
     * `pm` can exit 0 on errors: the boot hook records the state it measures here instead.
     */
    fun motorStateCheckCommand(): String {
        val pkg = "'package:$MCB_SERVICE_PACKAGE'"
        return "if [ \"\$(id -u)\" != \"0\" ]; then echo '${CHECK_PREFIX}not-root'; exit 2; fi; " +
            "if pm list packages -d | grep -qx $pkg; then s=disabled; " +
            "elif pm list packages -e | grep -qx $pkg; then s=enabled; else s=unknown; fi; " +
            "echo \"${CHECK_STOCK}\$s\"; " +
            "if [ -c $MOTOR_PORT ]; then echo \"${CHECK_PORT}\$(ls -l $MOTOR_PORT)\"; " +
            "else echo '${CHECK_PORT}missing'; fi; " +
            "echo '$CHECK_DONE'"
    }

    /** Null when the check itself failed, timed out, was cut short or did not run as root. */
    fun parseMotorStateCheck(exitCode: Int, stdout: String, timedOut: Boolean = false): MotorStateCheck? {
        if (timedOut || exitCode != 0) return null
        val lines = stdout.lineSequence().map { it.trim() }.toList()
        if (CHECK_DONE !in lines) return null
        val stock = when (lines.firstOrNull { it.startsWith(CHECK_STOCK) }?.removePrefix(CHECK_STOCK)) {
            "disabled" -> StockServiceState.DISABLED
            "enabled" -> StockServiceState.ENABLED
            else -> StockServiceState.UNKNOWN
        }
        val port = lines.firstOrNull { it.startsWith(CHECK_PORT) }?.removePrefix(CHECK_PORT).orEmpty()
        return MotorStateCheck(stock, isRootOnlyCharDevice(port))
    }

    /** Reads an `ls -l` line in Android 6 toolbox (`perms owner group …`) or toybox (`perms links owner group …`) form. */
    private fun isRootOnlyCharDevice(lsLine: String): Boolean {
        val fields = lsLine.trim().split(Regex("\\s+"))
        if (fields.size < 3 || fields[0].take(10) != "crw-------") return false
        val rest = fields.drop(1).let { if (it.first().all(Char::isDigit)) it.drop(1) else it }
        return rest.size >= 2 && rest[0] == "root" && rest[1] == "root"
    }

    /**
     * The outcome to record: the planned one only when [check] confirms it. A takeover that can't
     * be confirmed is not undone (that could put a second owner on the motor); it is reported.
     */
    fun confirmOutcome(planned: MotorBootOutcome, check: MotorStateCheck?): MotorBootOutcome = when (planned) {
        MotorBootOutcome.TAKEN_OVER ->
            if (check?.stockService == StockServiceState.DISABLED && check.portRootOnly) planned
            else MotorBootOutcome.TAKEOVER_NOT_CONFIRMED
        MotorBootOutcome.RETURNED_TO_STOCK ->
            if (check?.stockService == StockServiceState.ENABLED) planned
            else MotorBootOutcome.RETURN_TO_STOCK_NOT_CONFIRMED
        else -> planned
    }

    /**
     * Precedence: the setting first, then the probe.
     * - Setting off: re-enable the stock motor service whatever the probe found, [DaemonPresence.UNKNOWN]
     *   included. Off is the user's choice to give the motor back to stock Tonal, `pm enable` only undoes
     *   an earlier `pm disable`, and the port is not touched, so it can't put a second owner on the motor.
     *   A probe that failed to answer is no reason to keep stock Tonal disabled against that choice.
     * - Setting on: take over only when the probe positively found the daemon; [DaemonPresence.NOT_FOUND]
     *   and [DaemonPresence.UNKNOWN] change nothing about the motor.
     */
    fun plan(
        daemon: DaemonPresence,
        takeOverMotor: Boolean,
        keepWifiAdb: Boolean,
        stockTonalDisabled: Boolean = false
    ): BootPlan {
        val commands = mutableListOf<String>()
        // ADB off: leave the adb props alone rather than actively turning ADB off, so a
        // setting change can never lock someone out of their recovery path.
        if (keepWifiAdb) commands += KEEP_WIFI_ADB

        val outcome = when {
            !takeOverMotor && !stockTonalDisabled -> {
                // pm disable persists across reboots, so turning the setting off has to undo it
                // unless the user explicitly disabled Stock Tonal at the system level.
                // Port permissions are left as they are; the stock service manages its own access.
                commands += RETURN_MOTOR_TO_STOCK
                MotorBootOutcome.RETURNED_TO_STOCK
            }
            daemon == DaemonPresence.INSTALLED -> {
                commands += TAKE_OVER_MOTOR
                MotorBootOutcome.TAKEN_OVER
            }
            daemon == DaemonPresence.NOT_FOUND -> MotorBootOutcome.SKIPPED_DAEMON_NOT_FOUND
            else -> MotorBootOutcome.SKIPPED_ROOT_UNAVAILABLE
        }
        return BootPlan(commands, outcome)
    }

    /** Kiosk banner text for a boot that did not hand the motor to the daemon; null when it did. */
    fun notice(outcome: MotorBootOutcome, daemon: DaemonPresence?): BootNotice? = when (outcome) {
        MotorBootOutcome.TAKEN_OVER -> null
        MotorBootOutcome.SKIPPED_DAEMON_NOT_FOUND -> BootNotice(
            "MOTOR LEFT WITH STOCK TONAL: SWONAL DAEMON NOT FOUND",
            "Swonal can't drive the motor until the daemon is installed (scripts/install-device.sh), then reboot. " +
                "If stock Tonal has no motor either, run 'pm enable $MCB_SERVICE_PACKAGE' as root and reboot."
        )
        MotorBootOutcome.SKIPPED_ROOT_UNAVAILABLE -> BootNotice(
            "MOTOR NOT CHECKED: NO ROOT ACCESS AT BOOT",
            "The kiosk's root shell failed or didn't answer within ${ROOT_COMMAND_TIMEOUT_MS / 1000} s, so it left " +
                "the motor as it was (the daemon's own boot scripts, if installed, still hand it the motor). " +
                "Make sure Magisk grants Swonal Kiosk root. Details: adb logcat -s BootReceiver."
        )
        MotorBootOutcome.TAKEOVER_NOT_CONFIRMED -> BootNotice(
            "MOTOR HANDOFF NOT CONFIRMED",
            "The kiosk ran the motor takeover at boot but could not confirm it: the stock motor service isn't " +
                "disabled, $MOTOR_PORT isn't root-only, or the root shell failed or didn't answer within " +
                "${ROOT_COMMAND_TIMEOUT_MS / 1000} s. Some steps may have run, and the kiosk does not undo them. " +
                "Keep the weight off until you've checked as root: 'pm list packages -d | grep riptlabs' and " +
                "'ls -l $MOTOR_PORT', then reboot. Details: adb logcat -s BootReceiver."
        )
        MotorBootOutcome.RETURN_TO_STOCK_NOT_CONFIRMED -> BootNotice(
            "STOCK MOTOR SERVICE NOT CONFIRMED",
            "'Take over motor on boot' is off, but after boot the stock motor service was not found enabled: " +
                "'pm enable' failed or didn't answer within ${ROOT_COMMAND_TIMEOUT_MS / 1000} s, or the daemon's " +
                "own boot scripts disabled it again. To go back to stock, keep this setting off, remove the daemon's " +
                "boot scripts ($DAEMON_BOOT_SCRIPTS_HINT; see SECURITY.md, \"Going back to stock Tonal by hand\"), " +
                "then run 'pm enable $MCB_SERVICE_PACKAGE' as root and reboot. Details: adb logcat -s BootReceiver."
        )
        MotorBootOutcome.RETURNED_TO_STOCK -> BootNotice(
            "MOTOR LEFT WITH STOCK TONAL",
            "'Take over motor on boot' is off (Settings → Admin & System), so the stock motor service and stock Tonal app were re-enabled. " +
                if (daemon == DaemonPresence.INSTALLED) {
                    "The Swonal daemon's own boot scripts still claim the motor while they are installed: " +
                        "to go fully back to stock, remove them ($DAEMON_BOOT_SCRIPTS_HINT; see SECURITY.md, " +
                        "\"Going back to stock Tonal by hand\"), or turn the setting on and reboot."
                } else {
                    "Turn it on and reboot to let the Swonal daemon drive the motor."
                }
        )
    }
}
