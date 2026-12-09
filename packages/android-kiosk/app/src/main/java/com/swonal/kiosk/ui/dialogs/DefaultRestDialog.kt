package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.model.RestTimerSettings
import kotlinx.coroutines.launch

/**
 * Picker for a profile's Default Rest: the rest after a Free Lift set and for new routine-builder
 * blocks. Quick choices, or exact seconds on the shared keypad.
 *
 * Opened from Settings for the profile it shows ([newInstance]); a choice made after another lifter
 * became active is not saved. Safety: it covers WEIGHT OFF together with Settings, so as soon as
 * either telemetry stream reports weight engaged it closes itself and Settings.
 */
class DefaultRestDialog : NumericKeypadDialog() {

    private var currentSec: Int = RestTimerSettings.DEFAULT_SECONDS
    private val openedForUserId: String? get() = arguments?.getString(ARG_USER_ID)

    override val headerTitle: String = "Default Rest"
    override val unitLabel: String = "SEC"
    // The shared keypad shows no range error: a longer value is saved as the maximum, so say so.
    override val rangeHint: String =
        "0 – ${RestTimerSettings.MAX_SECONDS} seconds  •  0 = no rest  •  more is saved as ${RestTimerSettings.MAX_SECONDS}"
    override val submitLabel: String = "Set Rest"
    override val presets: List<Preset> = RestTimerSettings.QUICK_CHOICES_SECONDS.map { sec ->
        Preset(if (sec == 0) "None" else "$sec s", sec.toDouble())
    }
    override val presetColumns: Int = 4
    override val presetHeightDp: Int = 48
    override val maxDigits: Int = 3

    override fun prepare() {
        val ui = repo.uiStateFlow.value
        val uid = openedForUserId ?: ui.activeUser?.id
        currentSec = uid?.let { ui.restTimerPrefsByUser[it]?.defaultSec } ?: RestTimerSettings.DEFAULT_SECONDS
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { repo.telemetryFlow.collect { if (it.weightEnabled || repo.isWeightCurrentlyEngaged()) closeWithSettings() } }
                launch { repo.localDaemon.localTelemetry.collect { if (it.weightEnabled || repo.isWeightCurrentlyEngaged()) closeWithSettings() } }
                if (repo.isWeightCurrentlyEngaged()) closeWithSettings()
            }
        }
    }

    /** Closes this picker and Settings under it (shown in the same fragment manager), so WEIGHT OFF is exposed. */
    private fun closeWithSettings() {
        if (!isAdded || isRemoving) return
        val fm = parentFragmentManager
        dismissAllowingStateLoss()
        fm.fragments.filterIsInstance<AppSettingsDialog>()
            .filter { it.isAdded && !it.isRemoving }
            .forEach { it.dismissAllowingStateLoss() }
    }

    override fun initialDraft(): String = currentSec.toString()

    override fun isPresetActive(preset: Preset): Boolean = preset.value.toInt() == currentSec

    override fun onValueChosen(value: Double): Boolean {
        val forUserId = openedForUserId
        if (!repo.setDefaultRestSec(value.toInt(), forUserId) &&
            forUserId != null && forUserId != repo.uiStateFlow.value.activeUser?.id
        ) {
            Toast.makeText(
                requireContext(),
                "Another lifter is active now, so Default Rest wasn't changed",
                Toast.LENGTH_LONG
            ).show()
        }
        return true
    }

    companion object {
        private const val ARG_USER_ID = "user_id"

        /** [userId]: the profile Settings shows; null = whoever is active when a value is chosen. */
        fun newInstance(userId: String?): DefaultRestDialog = DefaultRestDialog().apply {
            arguments = Bundle().apply { putString(ARG_USER_ID, userId) }
        }
    }
}
