package com.swonal.kiosk.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.swonal.kiosk.net.SwonalPreferences
import com.swonal.kiosk.ui.MainActivity
import com.swonal.kiosk.util.BoundedShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Ensures Swonal Kiosk takes priority on tablet boot: leaves Tonal's lock-task mode, optionally
 * keeps Wi-Fi ADB on, and hands the motor to the Swonal daemon only when it is installed and
 * "Take over motor on boot" is on. The decision itself lives in [BootPlanner], the step order in
 * [BootSequence].
 *
 * The broadcast is deliberately NOT held open (no goAsync) for the root work: on a Tonal V1 the
 * first `su` after BOOT_COMPLETED can block for over 60 s while Magisk finishes boot, which
 * exceeds the background broadcast timeout and gets the process killed (ANR) before the kiosk
 * opens. Instead the kiosk is launched first, which keeps the process in the foreground, and the
 * root commands run afterwards with a time limit each. [BootSequence] launches the kiosk again
 * when they are done, so Tonal's launcher can't leave Android's home screen in front. While they
 * run, [BootMotorGate] refuses any switch to Stock Tonal, so the boot takeover and a stock handoff
 * can't both take effect.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Log.i(TAG, "BOOT_COMPLETED received. Launching Swonal, then clearing the Kiosk lock in the background.")
            val appContext = context.applicationContext
            // Before the kiosk opens: no stock handoff may start until the boot motor work is done.
            BootMotorGate.shared.begin()
            launchKiosk(appContext)

            CoroutineScope(Dispatchers.IO).launch {
                BootMotorGate.shared.runBootWork {
                    try {
                        BootSequence(AndroidHost(appContext)).run()
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to initialize Swonal on boot", e)
                    }
                }
            }
        }
    }

    /** The real [BootSequence.Host]: preferences, `su`, the activity launch and logcat. */
    private class AndroidHost(private val context: Context) : BootSequence.Host {
        private val prefs = SwonalPreferences(context)

        override val takeOverMotor: Boolean get() = prefs.takeOverMotorOnBoot
        override val keepWifiAdb: Boolean get() = prefs.keepWifiAdbOnBoot
        override val stockTonalDisabled: Boolean get() = prefs.stockTonalDisabled

        override fun launchKiosk() = launchKiosk(context)

        override fun su(command: String): BoundedShell.Result =
            BoundedShell.su(command, BootPlanner.ROOT_COMMAND_TIMEOUT_MS)

        override fun pause(ms: Long) = Thread.sleep(ms)

        override fun clearBootMotorOutcome() = prefs.clearBootMotorOutcome()

        override fun recordBootMotorOutcome(outcome: MotorBootOutcome, daemon: DaemonPresence) =
            prefs.recordBootMotorOutcome(outcome, daemon)

        override fun info(message: String) {
            Log.i(TAG, message)
        }

        override fun warn(message: String) {
            Log.w(TAG, message)
        }

        override fun error(message: String) {
            Log.e(TAG, message)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"

        private fun launchKiosk(context: Context) {
            try {
                val launchIntent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(launchIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch Swonal MainActivity on boot", e)
            }
        }
    }
}
