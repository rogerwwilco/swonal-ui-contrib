package com.swonal.kiosk.receiver

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the boot motor handoff and a switch to Stock Tonal from both taking effect in one boot.
 *
 * [BootReceiver] opens the kiosk before its root commands run, and those can take a minute or two
 * (each `su` is bounded at [BootPlanner.ROOT_COMMAND_TIMEOUT_MS]). If a stock handoff (daemon
 * releases the port, `pm enable` the stock motor service, launch Tonal) landed in that window, the
 * pending boot takeover would then `pm disable` the stock service and lock the port again, leaving
 * the motor with nobody. So the rule is: while the boot work runs, the stock handoff is refused and
 * the user retries once it is done. The boot takeover itself is never skipped or interleaved.
 *
 * In-process only: it covers every stock handoff the kiosk starts (quick preferences, settings,
 * diagnostics, the embedded `/api/daemon/mode/stock` route). A boot command that timed out may still
 * be run by Magisk after the gate reopens; the kiosk can't see that. Its motor state check runs
 * right after the motor command, so a takeover that hadn't landed yet is recorded as not confirmed.
 */
class BootMotorGate {
    private val bootWorkRunning = AtomicBoolean(false)

    /** Called synchronously in [BootReceiver.onReceive], before the kiosk opens. */
    fun begin() = bootWorkRunning.set(true)

    /** Runs the boot sequence and reopens the gate when it ends, even if it throws. */
    fun <T> runBootWork(block: () -> T): T =
        try {
            block()
        } finally {
            bootWorkRunning.set(false)
        }

    fun stockHandoffAllowed(): Boolean = !bootWorkRunning.get()

    /**
     * False while the boot motor handoff runs. Automatic motor settings the kiosk loads on its own at
     * launch (the lifter's remembered Free Lift settings) wait for this, so they are never sent while
     * the motor is still being handed to the daemon; the lifter's own commands are not gated.
     */
    fun launchMotorSettingsAllowed(): Boolean = !bootWorkRunning.get()

    companion object {
        /** The kiosk process's gate (BootReceiver and the repository live in the same process). */
        val shared = BootMotorGate()

        const val STOCK_HANDOFF_REFUSED_MESSAGE =
            "Swonal is still handing the motor over after boot. Try Stock Tonal again in a minute."
    }
}
