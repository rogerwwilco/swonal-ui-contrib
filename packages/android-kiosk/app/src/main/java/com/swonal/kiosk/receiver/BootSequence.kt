package com.swonal.kiosk.receiver

import com.swonal.kiosk.util.BoundedShell

/**
 * The boot hook's steps, in order, after [BootReceiver] has opened the kiosk once. Every Android
 * and root shell call goes through [Host], so the order is unit-tested on the JVM; [BootReceiver]
 * is the real host.
 *
 * Why the kiosk is launched more than once: `EXIT_KIOSK` is handled by Tonal's launcher, whose exit
 * flow opens Android's home screen about half a second later. Seen on a V1: the kiosk relaunched
 * right after the broadcast, then Android's home screen opened on top of it and stayed there. So the
 * sequence waits [BootPlanner.KIOSK_EXIT_SETTLE_MS] before relaunching, and launches the kiosk again
 * once everything else is done (also when a step throws), so the kiosk is the last thing opened.
 *
 * The final launch happens whatever the user did in the meantime. Stock Tonal is refused while the
 * boot work runs ([BootMotorGate]), so the only thing it can pull back is another app opened in the
 * first seconds after boot, which is the kiosk's job at boot anyway.
 */
class BootSequence(private val host: Host) {

    /** What the boot sequence needs from Android. */
    interface Host {
        val takeOverMotor: Boolean
        val keepWifiAdb: Boolean
        val stockTonalDisabled: Boolean get() = false

        /** Opens (or brings to the front) the kiosk's MainActivity. Must not throw. */
        fun launchKiosk()

        /** Runs one root shell command, bounded at [BootPlanner.ROOT_COMMAND_TIMEOUT_MS]. */
        fun su(command: String): BoundedShell.Result

        fun pause(ms: Long)
        fun clearBootMotorOutcome()
        fun recordBootMotorOutcome(outcome: MotorBootOutcome, daemon: DaemonPresence)
        fun info(message: String)
        fun warn(message: String)
        fun error(message: String)
    }

    /** Runs the boot steps, then launches the kiosk, even if a step throws (the exception still propagates). */
    fun run() {
        try {
            runSteps()
        } finally {
            host.launchKiosk()
        }
    }

    private fun runSteps() {
        host.clearBootMotorOutcome()
        val takeOverMotor = host.takeOverMotor
        val keepWifiAdb = host.keepWifiAdb
        val stockTonalDisabled = host.stockTonalDisabled

        // Release any leftover LockTaskMode from TonalLauncher, then launch again in case Tonal's
        // lock-task mode blocked the first launch. Wait first: Tonal's launcher opens Android's
        // home screen shortly after handling the broadcast, and a launch before that ends up under it.
        val exitKiosk = runRoot(BootPlanner.EXIT_TONAL_KIOSK)
        if (exitKiosk.isSuccess) {
            host.pause(BootPlanner.KIOSK_EXIT_SETTLE_MS)
            host.launchKiosk()
        }

        val probe = host.su(BootPlanner.daemonProbeCommand())
        val daemon = BootPlanner.parseDaemonProbe(probe.exitCode, probe.stdout, probe.timedOut)
        if (daemon == DaemonPresence.UNKNOWN) {
            host.error(
                "Root shell probe for the Swonal daemon failed (timedOut=${probe.timedOut} after " +
                    "${BootPlanner.ROOT_COMMAND_TIMEOUT_MS} ms limit, exit=${probe.exitCode}, " +
                    "stdout='${probe.stdout}', stderr='${probe.stderr}'). " +
                    if (takeOverMotor) "Not taking over the motor." else "Take over is off: still re-enabling stock."
            )
        } else {
            host.info("Swonal daemon probe: $daemon (${probe.stdout})")
        }

        val plan = BootPlanner.plan(daemon, takeOverMotor, keepWifiAdb, stockTonalDisabled)
        host.info(
            "Boot plan: takeOverMotor=$takeOverMotor keepWifiAdb=$keepWifiAdb stockTonalDisabled=$stockTonalDisabled daemon=$daemon " +
                "-> motor ${plan.motorOutcome}"
        )
        for (command in plan.afterKioskExit) {
            runRoot(command)
        }
        val outcome = if (plan.motorCommand == null) plan.motorOutcome else confirmMotorState(plan.motorOutcome)
        host.recordBootMotorOutcome(outcome, daemon)
    }

    /** Records what the motor state is after the motor command, not what the plan intended. */
    private fun confirmMotorState(planned: MotorBootOutcome): MotorBootOutcome {
        val result = host.su(BootPlanner.motorStateCheckCommand())
        val check = BootPlanner.parseMotorStateCheck(result.exitCode, result.stdout, result.timedOut)
        val confirmed = BootPlanner.confirmOutcome(planned, check)
        val detail = "planned=$planned check=$check (timedOut=${result.timedOut}, exit=${result.exitCode}, " +
            "stdout='${result.stdout}', stderr='${result.stderr}') -> motor $confirmed"
        if (confirmed == planned) host.info("Motor state confirmed: $detail") else host.error("Motor state NOT confirmed: $detail")
        return confirmed
    }

    private fun runRoot(command: String): BoundedShell.Result {
        val result = host.su(command)
        when {
            result.timedOut -> host.warn(
                "Boot command timed out after ${BootPlanner.ROOT_COMMAND_TIMEOUT_MS} ms (Magisk may still run it): $command"
            )
            !result.isSuccess -> host.warn("Boot command exited ${result.exitCode}: $command (${result.stderr})")
        }
        return result
    }
}
