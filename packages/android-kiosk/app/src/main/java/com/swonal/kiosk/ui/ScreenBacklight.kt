package com.swonal.kiosk.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.swonal.kiosk.util.BacklightCoordinator
import com.swonal.kiosk.util.BacklightOff
import com.swonal.kiosk.util.BacklightRestoreStore
import com.swonal.kiosk.util.RootBacklightIo
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs [BacklightCoordinator] for [ScreenSleepController] on Android: one process-wide worker
 * thread (root commands never run on the main thread), the main looper, and the restore marker in
 * shared preferences. Process-wide because more than one activity hosts a sleep controller.
 *
 * Call [sleep], [wake], [started] and [stopped] on the main thread.
 */
object ScreenBacklight {
    private const val TAG = "ScreenBacklight"

    private val worker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "screen-backlight").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var coordinator: BacklightCoordinator? = null

    private fun coordinator(context: Context): BacklightCoordinator =
        coordinator ?: synchronized(this) {
            coordinator ?: create(context.applicationContext).also { coordinator = it }
        }

    private fun create(app: Context): BacklightCoordinator {
        val power = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        return BacklightCoordinator(
            backlight = BacklightOff(
                io = RootBacklightIo(),
                store = PrefsRestoreStore(app),
                log = { Log.w(TAG, it) }
            ),
            worker = { delayMs, task -> worker.schedule(task, delayMs, TimeUnit.MILLISECONDS) },
            main = { delayMs, task -> mainHandler.postDelayed(task, delayMs) },
            clock = { SystemClock.elapsedRealtime() },
            displayOn = { power.isInteractive },
            log = { msg, t -> Log.w(TAG, msg, t) }
        )
    }

    /** The sleep overlay is up: after it settles, turn the backlight off (if [enabled] and possible). */
    fun sleep(context: Context, enabled: Boolean) = coordinator(context).sleep(enabled)

    /** See [BacklightCoordinator.wake]: restores the backlight if needed, then runs [then]. */
    fun wake(then: () -> Unit) {
        val c = coordinator
        if (c == null) then() else c.wake(then)
    }

    /** A host activity is in the foreground: starts the awake watchdog (no root while the node reads on). */
    fun started(context: Context, enabled: Boolean) = coordinator(context).started(enabled)

    fun stopped() {
        coordinator?.stopped()
    }

    /** The restore value, kept across a kiosk crash or force-stop while the backlight is off. */
    private class PrefsRestoreStore(context: Context) : BacklightRestoreStore {
        private val prefs = context.getSharedPreferences("swonal_screen_backlight", Context.MODE_PRIVATE)

        override fun load(): Int? = prefs.getInt(KEY, -1).takeIf { it > 0 }

        override fun save(value: Int?): Boolean =
            // commit(): this runs on the worker thread, and the value must be on disk before going dark.
            if (value == null) prefs.edit().remove(KEY).commit() else prefs.edit().putInt(KEY, value).commit()

        private companion object {
            const val KEY = "restore_value"
        }
    }
}
